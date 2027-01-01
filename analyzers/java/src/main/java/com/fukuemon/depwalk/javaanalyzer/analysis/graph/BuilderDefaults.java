package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ClassfileMethod;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ProjectBytecodeMemberIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Lombok の {@code @Builder.Default} を付けたフィールドの初期化子を、どの method が実行するかを判定する。
 * Lombok は初期化子を static の {@code $default$} で始まる method に移すので、これを呼ぶ method が実行する。
 * {@code $default$} の後ろは、フィールド名か、{@code accessors.prefix} を除いた名前である。
 * {@code @Builder} を constructor か method に付けた形と {@code @SuperBuilder} のクラスは対象にしない。
 */
final class BuilderDefaults {

    private static final String DEFAULT_PREFIX = "$default$";
    private static final String BUILDER = "lombok.Builder";
    private static final String BUILDER_DEFAULT = "lombok.Builder.Default";
    private static final String NO_ARGS_CONSTRUCTOR = "lombok.NoArgsConstructor";
    private static final String REQUIRED_ARGS_CONSTRUCTOR = "lombok.RequiredArgsConstructor";
    private static final String VALUE = "lombok.Value";
    private static final String FIELD_DEFAULTS = "lombok.experimental.FieldDefaults";
    private static final String NON_FINAL = "lombok.experimental.NonFinal";
    // constraint: Lombok 1.18.46 が @RequiredArgsConstructor で非 null とみなす annotation の一覧。
    private static final List<String> NON_NULL = List.of(
            "android.annotation.NonNull",
            "android.support.annotation.NonNull",
            "android.support.annotation.RecentlyNonNull",
            "androidx.annotation.NonNull",
            "androidx.annotation.RecentlyNonNull",
            "com.android.annotations.NonNull",
            "com.google.firebase.database.annotations.NotNull",
            "com.mongodb.lang.NonNull",
            "com.sun.istack.NotNull",
            "com.unboundid.util.NotNull",
            "edu.umd.cs.findbugs.annotations.NonNull",
            "io.micrometer.core.lang.NonNull",
            "io.reactivex.annotations.NonNull",
            "io.reactivex.rxjava3.annotations.NonNull",
            "jakarta.annotation.Nonnull",
            "javax.annotation.Nonnull",
            "libcore.util.NonNull",
            "lombok.NonNull",
            "org.checkerframework.checker.nullness.qual.NonNull",
            "org.checkerframework.checker.nullness.compatqual.NonNullDecl",
            "org.checkerframework.checker.nullness.compatqual.NonNullType",
            "org.codehaus.commons.nullanalysis.NotNull",
            "org.eclipse.jdt.annotation.NonNull",
            "org.jetbrains.annotations.NotNull",
            "org.jmlspecs.annotation.NonNull",
            "org.jspecify.annotations.NonNull",
            "org.netbeans.api.annotations.common.NonNull",
            "org.springframework.lang.NonNull",
            "reactor.util.annotation.NonNull");

    private final ProjectBytecodeMemberIndex bytecodeIndex;
    private final Map<Node, Map<VariableDeclarator, String>> defaultNamesByType = new IdentityHashMap<>();

    BuilderDefaults(ProjectBytecodeMemberIndex bytecodeIndex) {
        this.bytecodeIndex = bytecodeIndex;
    }

    /** 初期化子を実行する builder の method と、その初期化子を持つ class の field。 */
    record BuildMethod(String builderBinaryName, String name, List<String> parameterTypes,
            String ownerBinaryName, List<String> fields) {
    }

    /**
     * {@code type} の field {@code variable} の初期化子を Lombok が移す method の、{@code $default$} より後ろの名前。
     * 移さないときと、名前とフィールドの対応が 1 つに決まらないときは empty。classfile が無いときはフィールド名。
     */
    Optional<String> defaultName(Node type, FieldDeclaration declaration, VariableDeclarator variable) {
        if (!isAnnotatedDefault(type, declaration)) {
            return Optional.empty();
        }
        return Optional.ofNullable(defaultNamesByType.computeIfAbsent(type, this::defaultNames).get(variable));
    }

    /** 型ごとの対応付けの結果を捨てて、走査した compilation unit の AST を参照し続けないようにする。 */
    void forgetTypes() {
        defaultNamesByType.clear();
    }

    private static boolean isAnnotatedDefault(Node type, FieldDeclaration declaration) {
        return annotated(declaration, BUILDER_DEFAULT)
                && type instanceof NodeWithAnnotations<?> annotatedType
                && annotated(annotatedType, BUILDER);
    }

    private Map<VariableDeclarator, String> defaultNames(Node type) {
        List<VariableDeclarator> variables = BinaryNames.membersOf(type).stream()
                .filter(member -> member instanceof FieldDeclaration field && isAnnotatedDefault(type, field))
                .flatMap(member -> ((FieldDeclaration) member).getVariables().stream())
                .toList();
        Map<VariableDeclarator, String> names = new IdentityHashMap<>();
        Optional<List<ClassfileMethod>> methods = bytecodeIndex.classfileMethods(BinaryNames.forTypeLikeNode(type));
        if (methods.isEmpty()) {
            variables.forEach(variable -> names.put(variable, variable.getNameAsString()));
            return names;
        }
        Set<String> unmatched = methods.get().stream()
                .map(ClassfileMethod::name)
                .filter(name -> name.startsWith(DEFAULT_PREFIX))
                .map(name -> name.substring(DEFAULT_PREFIX.length()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        // constraint: classfile がソースと合うときは本当の組も候補に含むので、1 つに決まる組は本当の組である。
        Optional<Map<VariableDeclarator, String>> paired = onlyPairing(variables, unmatched);
        if (paired.isPresent()) {
            return paired.get();
        }
        for (VariableDeclarator variable : variables) {
            if (unmatched.remove(variable.getNameAsString())) {
                names.put(variable, variable.getNameAsString());
            }
        }
        // constraint: prefix の設定は lombok.config にも書けるので読まず、名前から逆に対応させる。
        List<VariableDeclarator> rest = variables.stream().filter(variable -> !names.containsKey(variable)).toList();
        for (String name : unmatched) {
            List<VariableDeclarator> candidates = rest.stream()
                    .filter(variable -> removesPrefixTo(variable.getNameAsString(), name))
                    .toList();
            if (candidates.size() == 1 && unmatched.stream()
                    .filter(other -> removesPrefixTo(candidates.getFirst().getNameAsString(), other))
                    .count() == 1) {
                names.put(candidates.getFirst(), name);
            }
        }
        return names;
    }

    /**
     * すべての field と名前を 1 対 1 に結ぶ組がちょうど 1 つのときに、その組を返す。field と結べる名前は、
     * field 名か、prefix を除いた field 名である。組が無いときと 2 つ以上あるときは empty。
     */
    private static Optional<Map<VariableDeclarator, String>> onlyPairing(
            List<VariableDeclarator> variables, Set<String> names) {
        if (variables.size() != names.size()) {
            return Optional.empty();
        }
        Map<VariableDeclarator, String> pairs = new IdentityHashMap<>();
        Set<String> open = new LinkedHashSet<>(names);
        // constraint: 組が 1 つだけなら、残りの中に候補が 1 つの field が常にある。無くなったら決まらない。
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            for (VariableDeclarator variable : variables) {
                if (pairs.containsKey(variable)) {
                    continue;
                }
                String field = variable.getNameAsString();
                List<String> candidates = open.stream()
                        .filter(name -> name.equals(field) || removesPrefixTo(field, name))
                        .toList();
                if (candidates.size() == 1) {
                    pairs.put(variable, candidates.getFirst());
                    open.remove(candidates.getFirst());
                    progressed = true;
                }
            }
        }
        return pairs.size() == variables.size() ? Optional.of(pairs) : Optional.empty();
    }

    /**
     * Lombok がいずれかの prefix を除くと {@code field} が {@code name} になるか。prefix が文字で終わるときは、
     * 次の文字が小文字の位置では区切らない。除いた後の先頭の文字は小文字にする。
     */
    private static boolean removesPrefixTo(String field, String name) {
        for (int length = 1; length < field.length(); length++) {
            char next = field.charAt(length);
            if (Character.isLetter(field.charAt(length - 1)) && Character.isLowerCase(next)) {
                continue;
            }
            if (name.equals(Character.toLowerCase(next) + field.substring(length + 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * classfile が無い {@code type} で、生成される引数なしの constructor が実行する初期化子の名前。
     * その constructor が生成されないときは空。
     */
    List<String> generatedConstructorDefaults(Node type) {
        if (bytecodeIndex.classfileMethods(BinaryNames.forTypeLikeNode(type)).isPresent()
                || !generatesDefaultConstructor(type)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (BodyDeclaration<?> member : BinaryNames.membersOf(type)) {
            if (member instanceof FieldDeclaration declaration) {
                for (VariableDeclarator variable : declaration.getVariables()) {
                    defaultName(type, declaration, variable).ifPresent(result::add);
                }
            }
        }
        return result;
    }

    /**
     * {@code defaultName} の初期化子を実行する constructor の methodId。classfile が無いときは、
     * {@code @NoArgsConstructor} か、必須の field が無い {@code @RequiredArgsConstructor} が生成する
     * 引数なしの constructor だけを返す。
     */
    Set<String> runnerConstructorIds(Node type, String defaultName) {
        String owner = BinaryNames.forTypeLikeNode(type);
        Set<String> result = new LinkedHashSet<>();
        Optional<List<ClassfileMethod>> methods = bytecodeIndex.classfileMethods(owner);
        if (methods.isEmpty()) {
            if (generatesDefaultConstructor(type)) {
                result.add(constructorId(owner, List.of()));
            }
            return result;
        }
        ClassfileMethod.StaticCall initializer = new ClassfileMethod.StaticCall(owner, DEFAULT_PREFIX + defaultName);
        for (ClassfileMethod method : methods.get()) {
            if (method.name().equals(MethodIds.CONSTRUCTOR_TOKEN) && method.staticCalls().contains(initializer)) {
                result.add(constructorId(owner, method.parameterTypes()));
            }
        }
        return result;
    }

    private boolean generatesDefaultConstructor(Node type) {
        if (!(type instanceof NodeWithAnnotations<?> annotatedType)) {
            return false;
        }
        return hasAccessible(annotatedType, NO_ARGS_CONSTRUCTOR)
                || hasAccessible(annotatedType, REQUIRED_ARGS_CONSTRUCTOR) && !hasRequiredField(type, annotatedType);
    }

    private static boolean hasAccessible(NodeWithAnnotations<?> type, String constructorAnnotation) {
        return type.getAnnotations().stream()
                .filter(annotation -> names(annotation, constructorAnnotation))
                .anyMatch(annotation -> !deniesAccess(annotation));
    }

    /** {@code access = AccessLevel.NONE} は constructor を生成しない。 */
    private static boolean deniesAccess(AnnotationExpr annotation) {
        return annotation.isNormalAnnotationExpr() && annotation.asNormalAnnotationExpr().getPairs().stream()
                .anyMatch(pair -> pair.getNameAsString().equals("access")
                        && (pair.getValue().toString().equals("NONE")
                        || pair.getValue().toString().endsWith(".NONE")));
    }

    /**
     * {@code @RequiredArgsConstructor} が引数にする field があるか。Lombok は {@code @Builder.Default} の初期化子を
     * 移すので、この annotation がある field は初期化子が無いものとして扱う。{@code $} で始まる名前は数えない。
     */
    private static boolean hasRequiredField(Node type, NodeWithAnnotations<?> annotatedType) {
        List<AnnotationExpr> fieldDefaults = annotatedType.getAnnotations().stream()
                .filter(annotation -> names(annotation, FIELD_DEFAULTS))
                .toList();
        // constraint: 型に @FieldDefaults があると、Lombok は @Value によって field を final にしない。
        boolean finalByDefault = fieldDefaults.isEmpty()
                ? annotated(annotatedType, VALUE)
                : fieldDefaults.stream().anyMatch(BuilderDefaults::makesFinal);
        return BinaryNames.membersOf(type).stream().anyMatch(member -> isRequiredField(member, finalByDefault));
    }

    private static boolean makesFinal(AnnotationExpr annotation) {
        return annotation.isNormalAnnotationExpr() && annotation.asNormalAnnotationExpr().getPairs().stream()
                .anyMatch(pair -> pair.getNameAsString().equals("makeFinal")
                        && pair.getValue().toString().equals("true"));
    }

    private static boolean isRequiredField(BodyDeclaration<?> member, boolean finalByDefault) {
        if (!(member instanceof FieldDeclaration field) || field.isStatic()) {
            return false;
        }
        boolean isFinal = field.isFinal() || finalByDefault && !annotated(field, NON_FINAL);
        if (!isFinal && NON_NULL.stream().noneMatch(nonNull -> annotated(field, nonNull))) {
            return false;
        }
        return field.getVariables().stream()
                .filter(variable -> !variable.getNameAsString().startsWith("$"))
                .anyMatch(variable -> annotated(field, BUILDER_DEFAULT) || variable.getInitializer().isEmpty());
    }

    /** {@code type} の引数なしの constructor が、いずれかの {@code @Builder.Default} の初期化子を実行するか。 */
    boolean runsInDefaultConstructor(Node type) {
        String defaultConstructor = null;
        for (BodyDeclaration<?> member : BinaryNames.membersOf(type)) {
            if (!(member instanceof FieldDeclaration declaration)) {
                continue;
            }
            for (VariableDeclarator variable : declaration.getVariables()) {
                Optional<String> name = defaultName(type, declaration, variable);
                if (name.isEmpty()) {
                    continue;
                }
                if (defaultConstructor == null) {
                    defaultConstructor = constructorId(BinaryNames.forTypeLikeNode(type), List.of());
                }
                if (runnerConstructorIds(type, name.get()).contains(defaultConstructor)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** builder の method が {@code $default$} を呼ぶときだけ返す。 */
    Optional<BuildMethod> buildMethod(String builderBinaryName, String methodName, List<String> parameterTypes) {
        // constraint: builder は入れ子のクラスなので、top level の型の classfile は読まない。
        if (builderBinaryName == null || builderBinaryName.indexOf('$') < 0) {
            return Optional.empty();
        }
        String owner = null;
        Set<String> fields = new LinkedHashSet<>();
        for (ClassfileMethod method : bytecodeIndex.classfileMethods(builderBinaryName).orElse(List.of())) {
            if (method.synthetic() || !method.name().equals(methodName)
                    || !method.parameterTypes().equals(parameterTypes)) {
                continue;
            }
            for (ClassfileMethod.StaticCall call : method.staticCalls()) {
                ClassfileMethod.StaticCall initializer = initializerOf(call);
                if (initializer != null && !initializer.ownerBinaryName().equals(builderBinaryName)) {
                    owner = initializer.ownerBinaryName();
                    fields.add(initializer.methodName().substring(DEFAULT_PREFIX.length()));
                }
            }
        }
        return owner == null
                ? Optional.empty()
                : Optional.of(new BuildMethod(
                        builderBinaryName, methodName, parameterTypes, owner, List.copyOf(fields)));
    }

    /** {@code ownerBinaryName} の初期化子を実行する、member の builder の method。class 名順と宣言順で返す。 */
    List<BuildMethod> buildMethodsOf(String ownerBinaryName) {
        List<BuildMethod> result = new ArrayList<>();
        for (String member : bytecodeIndex.memberClasses(ownerBinaryName)) {
            for (ClassfileMethod method : bytecodeIndex.classfileMethods(member).orElse(List.of())) {
                buildMethod(member, method.name(), method.parameterTypes())
                        .filter(build -> build.ownerBinaryName().equals(ownerBinaryName))
                        .ifPresent(result::add);
            }
        }
        return result;
    }

    /**
     * {@code call} が実行する {@code $default$} の呼び出し。無ければ null。
     * nestmate の無い classfile (Java 10 以前) は、private の static を synthetic の accessor 経由で呼ぶ。
     */
    private ClassfileMethod.StaticCall initializerOf(ClassfileMethod.StaticCall call) {
        if (call.methodName().startsWith(DEFAULT_PREFIX)) {
            return call;
        }
        return bytecodeIndex.classfileMethods(call.ownerBinaryName()).orElse(List.of()).stream()
                .filter(method -> method.synthetic() && method.name().equals(call.methodName()))
                .flatMap(method -> method.staticCalls().stream())
                .filter(target -> target.methodName().startsWith(DEFAULT_PREFIX))
                .findFirst()
                .orElse(null);
    }

    private static String constructorId(String owner, List<String> parameterTypes) {
        return MethodIds.methodId(MethodIds.signature(owner, MethodIds.CONSTRUCTOR_TOKEN, parameterTypes));
    }

    private static boolean annotated(NodeWithAnnotations<?> node, String fqn) {
        String simpleName = fqn.substring(fqn.lastIndexOf('.') + 1);
        return node.getAnnotations().stream()
                .filter(annotation -> annotation.getName().getIdentifier().equals(simpleName))
                .anyMatch(annotation -> names(annotation, fqn));
    }

    private static boolean names(AnnotationExpr annotation, String fqn) {
        try {
            return annotation.resolve().getQualifiedName().replace('$', '.').equals(fqn)
                    && !importedOnlyByStaticWildcard(annotation, fqn);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return writtenNames(annotation, fqn);
        }
    }

    /**
     * 単純名の annotation を {@code fqn} として取り込むのが、static の {@code *} の import だけか。
     * javac はこの import で解決するが、Lombok は読まない。
     */
    private static boolean importedOnlyByStaticWildcard(AnnotationExpr annotation, String fqn) {
        String written = annotation.getNameAsString();
        if (written.indexOf('.') >= 0) {
            return false;
        }
        List<ImportDeclaration> matching = annotation.findCompilationUnit()
                .map(unit -> unit.getImports().stream()
                        .filter(i -> i.isAsterisk()
                                ? (i.getNameAsString() + "." + written).equals(fqn)
                                : i.getName().getIdentifier().equals(written))
                        .toList())
                .orElse(List.of());
        return !matching.isEmpty() && matching.stream().allMatch(i -> i.isStatic() && i.isAsterisk());
    }

    /** 型を解決できない annotation を、書かれた名前と import で判定する。 */
    private static boolean writtenNames(AnnotationExpr annotation, String fqn) {
        String written = annotation.getNameAsString();
        if (written.equals(fqn)) {
            return true;
        }
        int dot = written.indexOf('.');
        String head = dot < 0 ? written : written.substring(0, dot);
        String tail = written.substring(head.length());
        List<ImportDeclaration> imports = annotation.findCompilationUnit()
                .map(unit -> List.copyOf(unit.getImports()))
                .orElse(List.of());
        // constraint: 単一の import は、wildcard import より優先される。
        Optional<ImportDeclaration> single = imports.stream()
                .filter(i -> !i.isStatic() && !i.isAsterisk() && i.getName().getIdentifier().equals(head))
                .findFirst();
        if (single.isPresent()) {
            return (single.get().getNameAsString() + tail).equals(fqn);
        }
        // constraint: static import は入れ子の型も取り込める。同じ名前の method だけのこともあるので、他を打ち消さない。
        // constraint: Lombok は static の * の import を読まない。
        return imports.stream().anyMatch(i -> i.isAsterisk()
                ? !i.isStatic() && (i.getNameAsString() + "." + written).equals(fqn)
                : i.isStatic() && i.getName().getIdentifier().equals(head)
                        && (i.getNameAsString() + tail).equals(fqn));
    }
}
