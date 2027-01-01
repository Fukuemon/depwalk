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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Lombok の {@code @Builder.Default} を付けたフィールドの初期化子を、どの method が実行するかを判定する。
 * Lombok は初期化子を static の {@code $default$<フィールド名>} に移すので、これを呼ぶ method が実行する。
 * {@code @Builder} を constructor か method に付けた形と {@code @SuperBuilder} のクラスは対象にしない。
 */
final class BuilderDefaults {

    private static final String DEFAULT_PREFIX = "$default$";
    private static final String BUILDER = "lombok.Builder";
    private static final String BUILDER_DEFAULT = "lombok.Builder.Default";
    private static final String NO_ARGS_CONSTRUCTOR = "lombok.NoArgsConstructor";
    private static final String REQUIRED_ARGS_CONSTRUCTOR = "lombok.RequiredArgsConstructor";
    private static final String NON_NULL = "lombok.NonNull";

    private final ProjectBytecodeMemberIndex bytecodeIndex;

    BuilderDefaults(ProjectBytecodeMemberIndex bytecodeIndex) {
        this.bytecodeIndex = bytecodeIndex;
    }

    /** 初期化子を実行する builder の method と、その初期化子を持つ class の field。 */
    record BuildMethod(String builderBinaryName, String name, List<String> parameterTypes,
            String ownerBinaryName, List<String> fields) {
    }

    /** {@code type} の field {@code declaration} の初期化子を、Lombok が {@code $default$} に移すか。 */
    boolean isDefault(Node type, FieldDeclaration declaration, VariableDeclarator variable) {
        if (!annotated(declaration, BUILDER_DEFAULT)
                || !(type instanceof NodeWithAnnotations<?> annotatedType)
                || !annotated(annotatedType, BUILDER)) {
            return false;
        }
        return bytecodeIndex.classfileMethods(BinaryNames.forTypeLikeNode(type))
                .map(methods -> methods.stream()
                        .anyMatch(method -> method.name().equals(DEFAULT_PREFIX + variable.getNameAsString())))
                .orElse(true);
    }

    /**
     * {@code field} の初期化子を実行する constructor の methodId。classfile が無いときは、
     * {@code @NoArgsConstructor} か、必須の field が無い {@code @RequiredArgsConstructor} が生成する
     * 引数なしの constructor だけを返す。
     */
    Set<String> runnerConstructorIds(Node type, String field) {
        String owner = BinaryNames.forTypeLikeNode(type);
        Set<String> result = new LinkedHashSet<>();
        Optional<List<ClassfileMethod>> methods = bytecodeIndex.classfileMethods(owner);
        if (methods.isEmpty()) {
            if (generatesDefaultConstructor(type)) {
                result.add(constructorId(owner, List.of()));
            }
            return result;
        }
        ClassfileMethod.StaticCall initializer = new ClassfileMethod.StaticCall(owner, DEFAULT_PREFIX + field);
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
        return annotated(annotatedType, NO_ARGS_CONSTRUCTOR)
                || annotatedType.getAnnotations().stream()
                        .filter(annotation -> names(annotation, REQUIRED_ARGS_CONSTRUCTOR))
                        .anyMatch(annotation -> !deniesAccess(annotation))
                && BinaryNames.membersOf(type).stream().noneMatch(BuilderDefaults::isRequiredField);
    }

    /** {@code access = AccessLevel.NONE} は constructor を生成しない。 */
    private static boolean deniesAccess(AnnotationExpr annotation) {
        return annotation.isNormalAnnotationExpr() && annotation.asNormalAnnotationExpr().getPairs().stream()
                .anyMatch(pair -> pair.getNameAsString().equals("access")
                        && (pair.getValue().toString().equals("NONE")
                        || pair.getValue().toString().endsWith(".NONE")));
    }

    /**
     * {@code @RequiredArgsConstructor} が引数にする field か。Lombok は {@code @Builder.Default} の初期化子を
     * 移すので、この annotation がある field は初期化子が無いものとして扱う。
     */
    private static boolean isRequiredField(BodyDeclaration<?> member) {
        if (!(member instanceof FieldDeclaration field) || field.isStatic()
                || !(field.isFinal() || annotated(field, NON_NULL))) {
            return false;
        }
        return annotated(field, BUILDER_DEFAULT)
                || field.getVariables().stream().anyMatch(variable -> variable.getInitializer().isEmpty());
    }

    /** {@code type} の引数なしの constructor が、いずれかの {@code @Builder.Default} の初期化子を実行するか。 */
    boolean runsInDefaultConstructor(Node type) {
        String defaultConstructor = null;
        for (BodyDeclaration<?> member : BinaryNames.membersOf(type)) {
            if (!(member instanceof FieldDeclaration declaration)) {
                continue;
            }
            for (VariableDeclarator variable : declaration.getVariables()) {
                if (!isDefault(type, declaration, variable)) {
                    continue;
                }
                if (defaultConstructor == null) {
                    defaultConstructor = constructorId(BinaryNames.forTypeLikeNode(type), List.of());
                }
                if (runnerConstructorIds(type, variable.getNameAsString()).contains(defaultConstructor)) {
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
            return annotation.resolve().getQualifiedName().replace('$', '.').equals(fqn);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return writtenNames(annotation, fqn);
        }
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
        return imports.stream()
                .anyMatch(i -> !i.isStatic() && i.isAsterisk() && (i.getNameAsString() + "." + written).equals(fqn));
    }
}
