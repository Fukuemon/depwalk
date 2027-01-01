package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * scope 内 source type の bytecode-only callable member を、source call site
 * からの照会に対して generator 非依存に解決する索引。
 * 所有 context の {@link SootUpTypeHierarchyIndex} (lazy) へ委譲し、annotation
 * 名や generator 名では一切分岐しない。JVM 内部 member (bridge / synthetic /
 * {@code lambda$...} / {@code access$...} / {@code <clinit>}) は候補にしない。
 */
public final class ProjectBytecodeMemberIndex {

    private final SootUpTypeHierarchyIndex sootUpIndex;
    private final GenericSignatureReader signatureReader;
    private final List<Path> projectOutputDirs;
    private final Map<String, Boolean> projectOutputCache = new HashMap<>();
    private final Map<String, List<SootUpTypeHierarchyIndex.MethodCandidate>> declaredCache = new HashMap<>();
    private final Map<String, Optional<List<ClassfileMethod>>> classfileCache = new HashMap<>();

    /**
     * @param classesOutputDirs この context から見える project 所有の classes
     *     output。member 救済の origin 検証と generic Signature 属性の読み取りに使う
     */
    public ProjectBytecodeMemberIndex(
            SootUpTypeHierarchyIndex sootUpIndex, List<Path> classesOutputDirs) {
        this.sootUpIndex = sootUpIndex;
        this.projectOutputDirs = List.copyOf(classesOutputDirs);
        this.signatureReader = new GenericSignatureReader(classesOutputDirs);
    }

    /**
     * owner class の classfile が project 所有の classes output に存在するかを
     * 検証する。
     * external artifact だけに存在する同名 class の member を
     * project bytecode として救済しない。
     */
    private boolean inProjectOutput(String ownerBinaryName) {
        return projectOutputCache.computeIfAbsent(ownerBinaryName, name -> {
            String relative = name.replace('.', '/') + ".class";
            for (Path dir : projectOutputDirs) {
                if (Files.isRegularFile(dir.resolve(relative))) {
                    return true;
                }
            }
            return false;
        });
    }

    /** project 所有の classfile が宣言する全 method。classfile が無いか読めないときは empty。 */
    public Optional<List<ClassfileMethod>> classfileMethods(String ownerBinaryName) {
        return classfileCache.computeIfAbsent(ownerBinaryName, name -> {
            String relative = name.replace('.', '/') + ".class";
            for (Path dir : projectOutputDirs) {
                if (Files.isRegularFile(dir.resolve(relative))) {
                    return ClassfileMethod.read(dir.resolve(relative));
                }
            }
            return Optional.empty();
        });
    }

    /** project 所有の classfile が member として持つ class の binary name。名前順。 */
    public List<String> memberClasses(String ownerBinaryName) {
        String relative = ownerBinaryName.replace('.', '/') + ".class";
        for (Path dir : projectOutputDirs) {
            if (Files.isRegularFile(dir.resolve(relative))) {
                return ClassfileMethod.memberClasses(dir.resolve(relative));
            }
        }
        return List.of();
    }

    /** 合成 member の generic 戻り値型 (Signature 属性が無ければ empty)。 */
    public Optional<GenericSignatureReader.BytecodeType> genericReturnType(
            SootUpTypeHierarchyIndex.MethodCandidate candidate) {
        return signatureReader.genericReturnType(
                candidate.declaringType(), candidate.methodName(), candidate.parameterTypes());
    }

    /**
     * 所有 class に同名・同 arity の callable method が一意に存在する場合だけ
     * その candidate を返す (曖昧なら救済しない)。
     */
    public Optional<SootUpTypeHierarchyIndex.MethodCandidate> uniqueMethod(
            String ownerBinaryName, String methodName, int arity) {
        if (isJvmInternalName(methodName) || !inProjectOutput(ownerBinaryName)) {
            return Optional.empty();
        }
        SootUpTypeHierarchyIndex.Resolution resolution =
                sootUpIndex.resolveDeclaredCallableMethods(ownerBinaryName, methodName);
        return uniqueByArity(resolution, arity);
    }

    /** 所有 class に同 arity の constructor が一意に存在する場合だけ返す。 */
    public Optional<SootUpTypeHierarchyIndex.MethodCandidate> uniqueConstructor(
            String ownerBinaryName, int arity) {
        if (!inProjectOutput(ownerBinaryName)) {
            return Optional.empty();
        }
        SootUpTypeHierarchyIndex.Resolution resolution = sootUpIndex.resolveConstructors(ownerBinaryName);
        return uniqueByArity(resolution, arity);
    }

    /** 所有 class 自身の全 constructor。AST 注入候補の列挙用。 */
    public List<SootUpTypeHierarchyIndex.MethodCandidate> declaredConstructors(String ownerBinaryName) {
        if (!inProjectOutput(ownerBinaryName)) {
            return List.of();
        }
        SootUpTypeHierarchyIndex.Resolution resolution = sootUpIndex.resolveConstructors(ownerBinaryName);
        return resolution.isAvailable() ? resolution.candidates() : List.of();
    }

    /** 所有 class 自身の全 callable method (JVM 内部 member 除外)。合成候補の列挙用。 */
    public List<SootUpTypeHierarchyIndex.MethodCandidate> declaredCallableMethods(String ownerBinaryName) {
        return declaredCache.computeIfAbsent(ownerBinaryName, this::declaredCallableMethodsUncached);
    }

    private List<SootUpTypeHierarchyIndex.MethodCandidate> declaredCallableMethodsUncached(String ownerBinaryName) {
        if (!inProjectOutput(ownerBinaryName)) {
            return List.of();
        }
        SootUpTypeHierarchyIndex.Resolution resolution = sootUpIndex.resolveDeclaredCallableMethods(ownerBinaryName);
        if (!resolution.isAvailable()) {
            return List.of();
        }
        return resolution.candidates().stream()
                .filter(candidate -> !isJvmInternalName(candidate.methodName()))
                .filter(candidate -> !MethodIds.CONSTRUCTOR_TOKEN.equals(candidate.methodName()))
                .toList();
    }

    /** bytecode-only field の型を receiver 解決の補完としてだけ返す (node 化しない)。 */
    public Optional<String> fieldType(String ownerBinaryName, String fieldName) {
        if (!inProjectOutput(ownerBinaryName)) {
            return Optional.empty();
        }
        return sootUpIndex.resolveDeclaredFieldType(ownerBinaryName, fieldName);
    }

    private static Optional<SootUpTypeHierarchyIndex.MethodCandidate> uniqueByArity(
            SootUpTypeHierarchyIndex.Resolution resolution, int arity) {
        if (!resolution.isAvailable()) {
            return Optional.empty();
        }
        List<SootUpTypeHierarchyIndex.MethodCandidate> matches = resolution.candidates().stream()
                .filter(candidate -> candidate.parameterTypes().size() == arity)
                .filter(candidate -> !isJvmInternalName(candidate.methodName()))
                .toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private static boolean isJvmInternalName(String methodName) {
        // `$` 始まりでも source に書ける正当な名前はあるため、一律には弾かず
        // 既知の合成 helper 名だけを除外する。
        return methodName.startsWith("lambda$")
                || methodName.startsWith("access$")
                || methodName.equals("$values")
                || methodName.startsWith("$SwitchMap$")
                || methodName.startsWith("$SWITCH_TABLE$")
                || methodName.startsWith("$jacoco")
                || methodName.startsWith("$deserializeLambda$")
                || methodName.equals(MethodIds.STATIC_INITIALIZER_TOKEN);
    }
}
