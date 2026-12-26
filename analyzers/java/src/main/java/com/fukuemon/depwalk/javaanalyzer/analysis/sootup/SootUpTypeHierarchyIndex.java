package com.fukuemon.depwalk.javaanalyzer.analysis.sootup;

import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.model.MethodModifier;
import sootup.core.model.SourceType;
import sootup.core.typehierarchy.TypeHierarchy;
import sootup.core.typehierarchy.ViewTypeHierarchy;
import sootup.core.types.ClassType;
import sootup.core.types.Type;
import sootup.java.bytecode.frontend.inputlocation.PathBasedAnalysisInputLocation;
import sootup.java.core.JavaSootClass;
import sootup.java.core.JavaSootMethod;
import sootup.java.core.views.JavaView;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * SootUp の bytecode view を使い、interface / abstract / virtual dispatch の実装候補と
 * bytecode 上の constructor を引くための run-local index。
 *
 * <p>view と type hierarchy は最初の問い合わせまで生成しない。SootUp の
 * {@link ViewTypeHierarchy} 自体も最初の階層問い合わせまで classpath を走査しない。static call
 * だけの解析では SootUp の class scan は発生しない。classpath entry の path 名から project
 * classes dir を推測せず、JavaParser で解決した binary name と {@code .class} の一致だけで
 * 問い合わせる。
 */
public final class SootUpTypeHierarchyIndex {

    /**
     * bytecode 上で実在するメソッドまたは constructor の識別情報。
     *
     * @param declaringType メソッドを実際に宣言する型の binary name
     * @param methodName メソッド名。constructor は {@code <init>}
     * @param parameterTypes erasure 済み引数型の binary name 配列
     * @param returnType erasure 済み戻り値型の binary name。constructor / void は {@code void}
     */
    public record MethodCandidate(
            String declaringType,
            String methodName,
            List<String> parameterTypes,
            String returnType,
            boolean isStatic) {
        public MethodCandidate {
            parameterTypes = List.copyOf(parameterTypes);
        }

        /** 戻り値型と static 性を使わない照会のための constructor。戻り値型は void、static でないものとして扱う。 */
        public MethodCandidate(String declaringType, String methodName, List<String> parameterTypes) {
            this(declaringType, methodName, parameterTypes, "void", false);
        }
    }

    /**
     * 型階層問い合わせの結果。問い合わせ自体の成否と候補0件を区別する。
     *
     * @param candidates 決定的順序に並べた実装候補。候補がなければ空
     * @param unavailableReason classpath または class file を利用できなかった理由。正常なら {@code null}
     */
    public record Resolution(List<MethodCandidate> candidates, String unavailableReason) {
        public Resolution {
            candidates = List.copyOf(candidates);
        }

        /** 正常に完了した問い合わせ結果を生成する (候補 0 件も正常な結果として許容する)。 */
        public static Resolution available(List<MethodCandidate> candidates) {
            return new Resolution(candidates, null);
        }

        /** classpath または bytecode を利用できなかった問い合わせ結果を生成する (候補は常に空)。 */
        public static Resolution unavailable(String reason) {
            return new Resolution(List.of(), reason);
        }

        /** 候補件数にかかわらず、問い合わせ自体が正常に完了したかを返す。 */
        public boolean isAvailable() {
            return unavailableReason == null;
        }
    }

    private record MethodKey(String declaringType, String methodName, List<String> parameterTypes) {
        private MethodKey {
            parameterTypes = List.copyOf(parameterTypes);
        }
    }

    private record DispatchKey(
            String declaringType,
            String receiverType,
            String methodName,
            List<String> parameterTypes) {
        private DispatchKey {
            parameterTypes = List.copyOf(parameterTypes);
        }

        private MethodKey methodKey() {
            return new MethodKey(declaringType, methodName, parameterTypes);
        }
    }

    /** receiver が同時に満たす複数の上限型 (交差境界) を鍵にした照会。receiverTypes は重複排除済み。 */
    private record IntersectionKey(
            String declaringType,
            List<String> receiverTypes,
            String methodName,
            List<String> parameterTypes) {
        private IntersectionKey {
            receiverTypes = List.copyOf(receiverTypes);
            parameterTypes = List.copyOf(parameterTypes);
        }

        private MethodKey methodKey() {
            return new MethodKey(declaringType, methodName, parameterTypes);
        }
    }

    private final List<Path> classpath;
    private final Map<MethodKey, Resolution> methodCache = new LinkedHashMap<>();
    private final Map<DispatchKey, Resolution> receiverMethodCache = new LinkedHashMap<>();
    private final Map<IntersectionKey, Resolution> intersectionMethodCache = new LinkedHashMap<>();
    private final Map<MethodKey, Resolution> implementationMethodCache = new LinkedHashMap<>();
    private final Map<String, Resolution> constructorCache = new LinkedHashMap<>();
    private JavaView view;
    private TypeHierarchy hierarchy;

    private SootUpTypeHierarchyIndex(List<Path> classpath) {
        this.classpath = List.copyOf(classpath);
    }

    /**
     * classpath entry を絶対 path へ正規化し、遅延初期化される型階層索引を生成する
     * (この時点では bytecode を読み込まない)。
     */
    public static SootUpTypeHierarchyIndex fromClasspath(List<String> classpath) {
        return new SootUpTypeHierarchyIndex(classpath.stream()
                .map(Path::of)
                .map(path -> path.toAbsolutePath().normalize())
                .toList());
    }

    /**
     * 宣言メソッドに対する具象 subtype の実装候補を型階層から返す。
     *
     * @param declaringType interface、abstract class、または基底 class の binary name
     * @param parameterTypes erasure 済み引数型の binary name 配列
     */
    public Resolution resolveMethod(String declaringType, String methodName, List<String> parameterTypes) {
        MethodKey key = new MethodKey(declaringType, methodName, parameterTypes);
        return methodCache.computeIfAbsent(key, this::resolveMethodUncached);
    }

    /**
     * 宣言メソッドに対する実装候補を、call siteで観測した静的receiver型のsubtypeに限定して返す。
     * 親interfaceから継承したメソッドを子interface型で呼ぶ場合に、子interfaceを実装しない
     * 親interfaceだけの実装を候補へ混入させないため、宣言型と探索起点を別々に受け取る。
     *
     * @param declaringType 解決済みメソッドを宣言する型のbinary name
     * @param receiverType call siteにおけるreceiverの静的型のbinary name (探索起点)
     * @param parameterTypes erasure済み引数型のbinary name配列
     */
    public Resolution resolveMethod(
            String declaringType,
            String receiverType,
            String methodName,
            List<String> parameterTypes) {
        if (declaringType.equals(receiverType)) {
            return resolveMethod(declaringType, methodName, parameterTypes);
        }
        DispatchKey key = new DispatchKey(declaringType, receiverType, methodName, parameterTypes);
        return receiverMethodCache.computeIfAbsent(key, this::resolveReceiverMethodUncached);
    }

    /**
     * 宣言メソッドに対する実装候補を、receiverが満たすすべての上限型の積集合に限定して返す。
     * {@code T extends A & B} のような交差境界で、先頭境界だけを実装する型が候補へ混入することを防ぐ。
     * いずれかの境界をclasspathから解決できない場合は、境界を無視して誤候補を返さず利用不能とする。
     *
     * <p>重複排除後の上限が1件なら積集合を取る余地がないため単一receiver版へ委譲する。これにより
     * 呼び出し経路によらず結果キャッシュとinterface defaultの実効候補判定が共有される。
     *
     * @param declaringType 解決済みメソッドを宣言する型のbinary name
     * @param receiverTypes call siteのreceiverが同時に満たす静的型のbinary name配列 (全型の積集合を取る)
     * @param parameterTypes erasure済み引数型のbinary name配列
     */
    public Resolution resolveMethod(
            String declaringType,
            List<String> receiverTypes,
            String methodName,
            List<String> parameterTypes) {
        List<String> bounds = receiverTypes.stream().distinct().toList();
        if (bounds.size() == 1) {
            return resolveMethod(declaringType, bounds.get(0), methodName, parameterTypes);
        }
        IntersectionKey key = new IntersectionKey(declaringType, bounds, methodName, parameterTypes);
        return intersectionMethodCache.computeIfAbsent(key, this::resolveIntersectionMethodUncached);
    }

    private Resolution resolveIntersectionMethodUncached(IntersectionKey key) {
        String declaringType = key.declaringType();
        return guardQuery(declaringType, () -> {
            MethodKey methodKey = key.methodKey();
            ClassType declaredType = view().getIdentifierFactory().getClassType(declaringType);
            Optional<JavaSootClass> declaredClass = view().getClass(declaredType);
            if (declaredClass.isEmpty()) {
                return unavailable(declaringType, "class was not found in the supplied classpath");
            }
            Optional<JavaSootMethod> declaredMethod = findDeclaredMethod(declaredClass.get(), methodKey);
            if (declaredMethod.isEmpty()) {
                return unavailable(declaringType, "method was not found in the matching class file");
            }
            if (declaredMethod.get().isPrivate() || declaredMethod.get().isFinal()) {
                return Resolution.available(List.of());
            }

            Map<String, ClassType> receiverIntersection = null;
            for (String receiverName : key.receiverTypes()) {
                ClassType receiverType = view().getIdentifierFactory().getClassType(receiverName);
                Optional<JavaSootClass> receiverClass = view().getClass(receiverType);
                if (receiverClass.isEmpty()) {
                    return unavailable(receiverName, "class was not found in the supplied classpath");
                }
                Stream<ClassType> receiverCandidates = receiverClass.get().isInterface()
                        ? hierarchy().implementersOf(receiverType)
                        : Stream.concat(
                                receiverClass.get().isConcrete() ? Stream.of(receiverType) : Stream.empty(),
                                hierarchy().subclassesOf(receiverType));
                Map<String, ClassType> concreteReceivers = new LinkedHashMap<>();
                receiverCandidates
                        .filter(type -> view().getClass(type).map(JavaSootClass::isConcrete).orElse(false))
                        .forEach(type -> concreteReceivers.put(type.getFullyQualifiedName(), type));
                if (receiverIntersection == null) {
                    receiverIntersection = concreteReceivers;
                } else {
                    receiverIntersection.keySet().retainAll(concreteReceivers.keySet());
                }
            }

            Map<String, MethodCandidate> candidates = new LinkedHashMap<>();
            if (receiverIntersection != null) {
                receiverIntersection.values().stream()
                        .sorted(Comparator.comparing(ClassType::getFullyQualifiedName))
                        .forEach(type -> findEffectiveMethod(type, methodKey).ifPresent(candidate ->
                                candidates.putIfAbsent(candidateKey(candidate), candidate)));
            }
            return Resolution.available(candidates.values().stream().sorted(candidateComparator()).toList());
        });
    }

    /**
     * 指定 class の constructor を bytecode から返す。
     *
     * <p>Lombok などが生成し source に現れない constructor も、コンパイル済み class に存在すれば
     * 候補へ含める。
     */
    public Resolution resolveConstructors(String declaringType) {
        return constructorCache.computeIfAbsent(declaringType, this::resolveConstructorsUncached);
    }

    /**
     * 具象 receiver から呼ばれる実効メソッドを返す。
     *
     * <p>receiver 自身、superclass、implemented interface の順に検索し、継承メソッドと interface
     * default method を含めて実際の宣言元を特定する。候補は最大 1 件。
     *
     * @param parameterTypes erasure 済み引数型の binary name 配列
     */
    public Resolution resolveImplementationMethod(
            String implementationType,
            String methodName,
            List<String> parameterTypes) {
        MethodKey key = new MethodKey(implementationType, methodName, parameterTypes);
        return implementationMethodCache.computeIfAbsent(key, this::resolveImplementationMethodUncached);
    }

    boolean isInitialized() {
        return view != null;
    }

    private Resolution resolveMethodUncached(MethodKey key) {
        return guardQuery(key.declaringType(), () -> {
            ClassType declaredType = view().getIdentifierFactory().getClassType(key.declaringType());
            Optional<JavaSootClass> declaredClass = view().getClass(declaredType);
            if (declaredClass.isEmpty()) {
                return unavailable(key.declaringType(), "class was not found in the supplied classpath");
            }

            Map<String, MethodCandidate> candidates = new LinkedHashMap<>();
            Optional<JavaSootMethod> declaredMethod = findDeclaredMethod(declaredClass.get(), key);
            if (declaredMethod.isEmpty()) {
                return unavailable(key.declaringType(), "method was not found in the matching class file");
            }
            if (declaredMethod.get().isPrivate() || declaredMethod.get().isFinal()) {
                return Resolution.available(List.of());
            }
            if (declaredClass.get().isInterface() && declaredMethod.get().isConcrete()) {
                MethodCandidate candidate = toCandidate(declaredMethod.get());
                candidates.put(candidateKey(candidate), candidate);
            }
            Stream<ClassType> subtypeStream = declaredClass.get().isInterface()
                    ? hierarchy().implementersOf(declaredType)
                    : hierarchy().subclassesOf(declaredType);
            List<ClassType> concreteSubtypes = subtypeStream
                    .filter(type -> view().getClass(type).map(JavaSootClass::isConcrete).orElse(false))
                    .sorted(Comparator.comparing(ClassType::getFullyQualifiedName))
                    .toList();

            for (ClassType subtype : concreteSubtypes) {
                findEffectiveMethod(subtype, key).ifPresent(candidate ->
                        candidates.putIfAbsent(candidateKey(candidate), candidate));
            }
            return Resolution.available(candidates.values().stream().sorted(candidateComparator()).toList());
        });
    }

    /**
     * 宣言 class 自身の指定名 callable method を bytecode から列挙する
     * (bridge / synthetic を除外)。bytecode-only member 救済の
     * 照会用で、型階層は辿らない。
     */
    public Resolution resolveDeclaredCallableMethods(String declaringType, String methodName) {
        return declaredCallableMethods(declaringType, methodName);
    }

    /**
     * owner とその継承階層 (superclass・interface を推移的に辿る) に、指定 candidate 以外の
     * 同名で呼び出し候補になりうる overload (同引数数で引数型が異なるもの、または可変長引数で
     * 引数数に合致しうるもの) が存在するかを返す。
     *
     * <p>{@code java.lang.Object} 以外の継承先を classpath から引けない場合や走査で例外が起きた場合は、
     * 競合が無いと証明できないため保守的に {@code true} を返す。
     */
    public boolean hasRivalOverloadInHierarchy(String ownerBinaryName, MethodCandidate candidate, int arity) {
        try {
            ArrayDeque<String> queue = new ArrayDeque<>();
            Set<String> visited = new LinkedHashSet<>();
            queue.add(ownerBinaryName);
            visited.add(ownerBinaryName);
            while (!queue.isEmpty()) {
                String currentName = queue.poll();
                if ("java.lang.Object".equals(currentName)) {
                    if (hasRivalObjectMethod(candidate, arity)) {
                        return true;
                    }
                    continue;
                }
                ClassType classType = view().getIdentifierFactory().getClassType(currentName);
                Optional<JavaSootClass> sootClass = view().getClass(classType);
                if (sootClass.isEmpty()) {
                    return true;
                }
                boolean isOwner = currentName.equals(ownerBinaryName);
                for (JavaSootMethod method : sootClass.get().getMethodsByName(candidate.methodName())) {
                    var modifiers = method.getModifiers();
                    if (MethodModifier.isBridge(modifiers) || MethodModifier.isSynthetic(modifiers)) {
                        continue;
                    }
                    if (!isOwner && method.isPrivate()) {
                        continue;
                    }
                    List<String> paramTypes = parameterTypesOf(method);
                    boolean arityMatches = paramTypes.size() == arity
                            || (MethodModifier.isVarargs(modifiers) && paramTypes.size() - 1 <= arity);
                    if (arityMatches && !paramTypes.equals(candidate.parameterTypes())) {
                        return true;
                    }
                }
                sootClass.get().getSuperclass().ifPresent(superClass -> {
                    String superName = superClass.getFullyQualifiedName();
                    if (visited.add(superName)) {
                        queue.add(superName);
                    }
                });
                for (ClassType iface : sootClass.get().getInterfaces()) {
                    String ifaceName = iface.getFullyQualifiedName();
                    if (visited.add(ifaceName)) {
                        queue.add(ifaceName);
                    }
                }
            }
            return false;
        } catch (RuntimeException | LinkageError e) {
            return true;
        }
    }

    private static boolean hasRivalObjectMethod(MethodCandidate candidate, int arity) {
        for (java.lang.reflect.Method method : Object.class.getDeclaredMethods()) {
            if (!method.getName().equals(candidate.methodName()) || method.isBridge() || method.isSynthetic()) {
                continue;
            }
            List<String> paramTypes = java.util.Arrays.stream(method.getParameterTypes())
                    .map(SootUpTypeHierarchyIndex::reflectionBinaryName)
                    .toList();
            boolean arityMatches = paramTypes.size() == arity
                    || (method.isVarArgs() && paramTypes.size() - 1 <= arity);
            if (arityMatches && !paramTypes.equals(candidate.parameterTypes())) {
                return true;
            }
        }
        return false;
    }

    private static String reflectionBinaryName(Class<?> type) {
        if (type.isArray()) {
            return reflectionBinaryName(type.getComponentType()) + "[]";
        }
        return type.getName();
    }

    /**
     * owner 自身に、指定 constructor candidate 以外の呼び出し候補になりうる overload
     * (同引数数で引数型が異なるもの、または可変長引数で引数数に合致しうるもの) が存在するかを返す。
     * constructor は継承されないため、owner の宣言のみを調べる。
     *
     * <p>owner を classpath から引けない場合や走査で例外が起きた場合は、競合が無いと証明できないため
     * 保守的に {@code true} を返す。
     */
    public boolean hasRivalConstructorOverload(String ownerBinaryName, MethodCandidate candidate, int arity) {
        try {
            ClassType classType = view().getIdentifierFactory().getClassType(ownerBinaryName);
            Optional<JavaSootClass> sootClass = view().getClass(classType);
            if (sootClass.isEmpty()) {
                return true;
            }
            for (JavaSootMethod method : sootClass.get().getMethodsByName("<init>")) {
                var modifiers = method.getModifiers();
                if (MethodModifier.isBridge(modifiers) || MethodModifier.isSynthetic(modifiers)) {
                    continue;
                }
                List<String> paramTypes = parameterTypesOf(method);
                boolean arityMatches = paramTypes.size() == arity
                        || (MethodModifier.isVarargs(modifiers) && paramTypes.size() - 1 <= arity);
                if (arityMatches && !paramTypes.equals(candidate.parameterTypes())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | LinkageError e) {
            return true;
        }
    }

    /** 宣言 class 自身の全 callable method (bridge / synthetic 除外)。 */
    public Resolution resolveDeclaredCallableMethods(String declaringType) {
        return declaredCallableMethods(declaringType, null);
    }

    private Resolution declaredCallableMethods(String declaringType, String methodName) {
        return guardQuery(declaringType, () -> {
            ClassType classType = view().getIdentifierFactory().getClassType(declaringType);
            Optional<JavaSootClass> sootClass = view().getClass(classType);
            if (sootClass.isEmpty()) {
                return unavailable(declaringType, "class was not found in the supplied classpath");
            }
            List<MethodCandidate> methods = sootClass.get().getMethods().stream()
                    .filter(method -> methodName == null || method.getName().equals(methodName))
                    .filter(method -> !method.getModifiers().contains(MethodModifier.BRIDGE)
                            && !method.getModifiers().contains(MethodModifier.SYNTHETIC))
                    .map(this::toCandidate)
                    .sorted(candidateComparator())
                    .toList();
            return Resolution.available(methods);
        });
    }

    /**
     * 宣言 class 自身の bytecode field の型 (binary name) を返す。bytecode-only
     * field は receiver 型解決の補完にだけ使い、node 化しない。
     */
    public Optional<String> resolveDeclaredFieldType(String declaringType, String fieldName) {
        try {
            ClassType classType = view().getIdentifierFactory().getClassType(declaringType);
            Optional<JavaSootClass> sootClass = view().getClass(classType);
            if (sootClass.isEmpty()) {
                return Optional.empty();
            }
            return sootClass.get().getFields().stream()
                    .filter(field -> field.getName().equals(fieldName))
                    .map(field -> binaryNameOf(field.getType()))
                    .findFirst();
        } catch (RuntimeException | LinkageError e) {
            return Optional.empty();
        }
    }

    private Resolution resolveConstructorsUncached(String declaringType) {
        return guardQuery(declaringType, () -> {
            ClassType classType = view().getIdentifierFactory().getClassType(declaringType);
            Optional<JavaSootClass> sootClass = view().getClass(classType);
            if (sootClass.isEmpty()) {
                return unavailable(declaringType, "class was not found in the supplied classpath");
            }
            List<MethodCandidate> constructors = sootClass.get().getMethods().stream()
                    .filter(method -> "<init>".equals(method.getName()))
                    .map(this::toCandidate)
                    .sorted(candidateComparator())
                    .toList();
            return Resolution.available(constructors);
        });
    }

    private Resolution resolveReceiverMethodUncached(DispatchKey key) {
        return guardQuery(key.receiverType(), () -> {
            MethodKey methodKey = key.methodKey();
            ClassType declaredType = view().getIdentifierFactory().getClassType(key.declaringType());
            Optional<JavaSootClass> declaredClass = view().getClass(declaredType);
            if (declaredClass.isEmpty()) {
                return unavailable(key.declaringType(), "class was not found in the supplied classpath");
            }
            Optional<JavaSootMethod> declaredMethod = findDeclaredMethod(declaredClass.get(), methodKey);
            if (declaredMethod.isEmpty()) {
                return unavailable(key.declaringType(), "method was not found in the matching class file");
            }
            if (declaredMethod.get().isPrivate() || declaredMethod.get().isFinal()) {
                return Resolution.available(List.of());
            }

            ClassType receiverType = view().getIdentifierFactory().getClassType(key.receiverType());
            Optional<JavaSootClass> receiverClass = view().getClass(receiverType);
            if (receiverClass.isEmpty()) {
                return unavailable(key.receiverType(), "class was not found in the supplied classpath");
            }
            Stream<ClassType> receiverCandidates = receiverClass.get().isInterface()
                    ? hierarchy().implementersOf(receiverType)
                    : Stream.concat(
                            receiverClass.get().isConcrete() ? Stream.of(receiverType) : Stream.empty(),
                            hierarchy().subclassesOf(receiverType));
            Map<String, MethodCandidate> candidates = new LinkedHashMap<>();
            if (receiverClass.get().isInterface()) {
                findEffectiveInterfaceDefault(receiverType, methodKey).ifPresent(candidate ->
                        candidates.put(candidateKey(candidate), candidate));
            }
            receiverCandidates
                    .filter(type -> view().getClass(type).map(JavaSootClass::isConcrete).orElse(false))
                    .sorted(Comparator.comparing(ClassType::getFullyQualifiedName))
                    .forEach(type -> findEffectiveMethod(type, methodKey).ifPresent(candidate ->
                            candidates.putIfAbsent(candidateKey(candidate), candidate)));
            return Resolution.available(candidates.values().stream().sorted(candidateComparator()).toList());
        });
    }

    /**
     * interface receiverから継承される最も具体的なdefault methodを返す。
     *
     * <p>子interfaceが親のdefault methodをabstractとして再宣言した場合、親defaultは実効候補ではない。
     * そのためreceiverと全親interfaceの同一signature宣言を集め、より具体的な宣言に覆われたものを除外する。
     * 有効なJava bytecodeでは最も具体的な宣言は1件に定まるため、複数残る不整合時は誤候補を返さない
     * (abstract再宣言または不整合時は空)。
     */
    private Optional<MethodCandidate> findEffectiveInterfaceDefault(ClassType receiverType, MethodKey key) {
        List<Map.Entry<ClassType, JavaSootMethod>> declarations = Stream.concat(
                        Stream.of(receiverType),
                        hierarchy().implementedInterfacesOf(receiverType))
                .distinct()
                .map(type -> Map.entry(type, view().getClass(type)
                        .flatMap(owner -> findDeclaredMethod(owner, key))))
                .filter(entry -> entry.getValue().isPresent())
                .map(entry -> Map.entry(entry.getKey(), entry.getValue().orElseThrow()))
                .toList();
        List<JavaSootMethod> mostSpecific = declarations.stream()
                .filter(candidate -> declarations.stream().noneMatch(other ->
                        !candidate.getKey().equals(other.getKey())
                                && hierarchy().isSubtype(candidate.getKey(), other.getKey())))
                .map(Map.Entry::getValue)
                .toList();
        if (mostSpecific.size() != 1 || !mostSpecific.get(0).isConcrete()) {
            return Optional.empty();
        }
        return Optional.of(toCandidate(mostSpecific.get(0)));
    }

    private Resolution resolveImplementationMethodUncached(MethodKey key) {
        return guardQuery(key.declaringType(), () -> {
            ClassType receiverType = view().getIdentifierFactory().getClassType(key.declaringType());
            if (view().getClass(receiverType).isEmpty()) {
                return unavailable(key.declaringType(), "class was not found in the supplied classpath");
            }
            return findEffectiveMethod(receiverType, key)
                    .map(candidate -> Resolution.available(List.of(candidate)))
                    .orElseGet(() -> Resolution.available(List.of()));
        });
    }

    /**
     * SootUp問い合わせ中の入力不正と依存classのlink失敗を、解析全体を停止させない利用不能結果へ変換する。
     * {@link LinkageError}はJVM自体の回復不能errorではなく、対象classpathの不足・不整合として発生し得るため、
     * この外部ライブラリ境界に限って捕捉する。
     */
    static Resolution guardQuery(String binaryName, Supplier<Resolution> query) {
        try {
            return query.get();
        } catch (RuntimeException | LinkageError failure) {
            return unavailable(binaryName, describe(failure));
        }
    }

    private Optional<MethodCandidate> findEffectiveMethod(ClassType receiverType, MethodKey key) {
        List<ClassType> lookupOrder = new ArrayList<>();
        lookupOrder.add(receiverType);
        hierarchy().superClassesOf(receiverType).forEach(lookupOrder::add);
        Optional<MethodCandidate> inherited = firstConcreteMatch(lookupOrder, key);
        if (inherited.isPresent()) {
            return inherited;
        }
        return firstConcreteMatch(hierarchy().implementedInterfacesOf(receiverType).toList(), key);
    }

    /**
     * 与えた探索順で最初に見つかる具象宣言を返す。classpath から引けない owner は読み飛ばす。
     *
     * @param ownerTypes 探索順に並んだ owner 型 (順序が結果を決める)
     */
    private Optional<MethodCandidate> firstConcreteMatch(List<ClassType> ownerTypes, MethodKey key) {
        for (ClassType ownerType : ownerTypes) {
            Optional<JavaSootClass> owner = view().getClass(ownerType);
            if (owner.isEmpty()) {
                continue;
            }
            Optional<JavaSootMethod> match = owner.get().getMethodsByName(key.methodName()).stream()
                    .filter(method -> method.isConcrete() && parameterTypesOf(method).equals(key.parameterTypes()))
                    .findFirst();
            if (match.isPresent()) {
                return match.map(this::toCandidate);
            }
        }
        return Optional.empty();
    }

    private Optional<JavaSootMethod> findDeclaredMethod(JavaSootClass owner, MethodKey key) {
        return owner.getMethodsByName(key.methodName()).stream()
                .filter(method -> parameterTypesOf(method).equals(key.parameterTypes()))
                .findFirst();
    }

    private JavaView view() {
        if (view == null) {
            List<AnalysisInputLocation> locations = classpath.stream()
                    .map(path -> (AnalysisInputLocation) PathBasedAnalysisInputLocation.create(path, SourceType.Library))
                    .toList();
            view = new JavaView(locations);
        }
        return view;
    }

    private TypeHierarchy hierarchy() {
        if (hierarchy == null) {
            hierarchy = new ViewTypeHierarchy(view());
        }
        return hierarchy;
    }

    private MethodCandidate toCandidate(JavaSootMethod method) {
        return new MethodCandidate(
                method.getDeclClassType().getFullyQualifiedName(),
                method.getName(),
                parameterTypesOf(method),
                binaryNameOf(method.getReturnType()),
                method.isStatic());
    }

    private static List<String> parameterTypesOf(JavaSootMethod method) {
        return method.getParameterTypes().stream().map(SootUpTypeHierarchyIndex::binaryNameOf).toList();
    }

    private static String binaryNameOf(Type type) {
        return type.toString();
    }

    private static Comparator<MethodCandidate> candidateComparator() {
        return Comparator.comparing(MethodCandidate::declaringType)
                .thenComparing(MethodCandidate::methodName)
                .thenComparing(candidate -> String.join(",", candidate.parameterTypes()));
    }

    private static String candidateKey(MethodCandidate candidate) {
        return candidate.declaringType() + "#" + candidate.methodName() + "(" +
                String.join(",", candidate.parameterTypes()) + ")";
    }

    private static Resolution unavailable(String binaryName, String detail) {
        return Resolution.unavailable("SootUp could not index " + binaryName + ": " + detail);
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
}
