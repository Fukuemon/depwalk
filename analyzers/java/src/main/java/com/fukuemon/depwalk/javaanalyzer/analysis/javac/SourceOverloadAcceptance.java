package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * {@code .class} にだけある宣言を javac が選んだ呼び出しで、ソースの overload も引数を受け取れるかを判定する。
 *
 * <p>受け取れるなら、{@code .class} が古いときの呼び出し先はソースの overload になり、生成されたメンバーと区別できない。
 * どれも受け取れなければ、{@code .class} の宣言が無いとソースをコンパイルできないので、javac の選択を採用できる。
 * これが言えるのは、判定に使う型がスタブの有無で変わらないときだけである。
 * method reference は、スタブで overload が増えると型の推論に使われなくなる。そのため、渡し先の型が推論で決まるなら、
 * javac がソースの宣言を選んでいても採用しない。受け取れないと言い切れない式と型は、受け取れるとみなす。
 */
final class SourceOverloadAcceptance {

    private final Trees trees;
    private final Elements elements;
    private final Types types;
    private final Predicate<ExecutableElement> isStub;
    private final Predicate<TypeMirror> isBroken;
    private final Function<TypeMirror, Set<TypeElement>> upperBounds;

    /**
     * @param isStub 宣言が {@code .class} から差し込んだスタブかを返す
     * @param isBroken 型か、その継承元が欠けているかを返す
     * @param upperBounds 型の全ての上限の型を返す
     */
    SourceOverloadAcceptance(
            Trees trees,
            Elements elements,
            Types types,
            Predicate<ExecutableElement> isStub,
            Predicate<TypeMirror> isBroken,
            Function<TypeMirror, Set<TypeElement>> upperBounds) {
        this.trees = trees;
        this.elements = elements;
        this.types = types;
        this.isStub = isStub;
        this.isBroken = isBroken;
        this.upperBounds = upperBounds;
    }

    /**
     * {@code call} の呼び出し先に {@code selected} を採用すると誤り得るときに真を返す。次のどちらかが当たる。
     *
     * <ul>
     *   <li>method reference の渡し先の型が推論で決まり、探す型のどれかで、同じ名前のスタブが
     *       ソースの overload と引数の数で競合する。{@code selected} がソースの宣言でも当たる。
     *   <li>{@code selected} がスタブで、引数の数が競合するソースの overload が引数を受け取れるかもしれない。
     *       宣言する型のソースに競合する overload が無いスタブは、引数の型を見ない。
     * </ul>
     *
     * @param call 呼び出し、{@code new}、method reference のいずれか
     */
    boolean mayAccept(TreePath call, ExecutableElement selected) {
        if (!(selected.getEnclosingElement() instanceof TypeElement declaringType)) {
            return false;
        }
        // ソースに overload が 1 つだけの method reference は、仮引数と戻り値の型を型の推論に使える。
        // スタブで 2 つになると使えなくなるので、javac がどちらを選んでも、周りの型がスタブの有無で変わる。
        if (call.getLeaf() instanceof MemberReferenceTree
                && candidateOwners(call, declaringType, selected).stream()
                        .anyMatch(owner -> hasCompetingStub(owner, selected))
                && !hasTargetFixedWithoutReference(call)) {
            return true;
        }
        if (!isStub.test(selected)
                || sourceOverloads(declaringType, selected).stream()
                        .noneMatch(source -> aritiesOverlap(source, selected))) {
            return false;
        }
        return candidateOwners(call, declaringType, selected).stream()
                .flatMap(owner -> sourceOverloads(owner, selected).stream())
                .anyMatch(source -> call.getLeaf() instanceof MemberReferenceTree
                        ? mayAcceptReference(call, source)
                        : mayAcceptArguments(call, source));
    }

    private boolean hasCompetingStub(TypeElement owner, ExecutableElement selected) {
        List<ExecutableElement> sources = sourceOverloads(owner, selected);
        return !sources.isEmpty() && members(owner, selected).stream()
                .anyMatch(stub -> isStub.test(stub)
                        && sources.stream().anyMatch(source -> aritiesOverlap(source, stub)));
    }

    private static boolean aritiesOverlap(ExecutableElement first, ExecutableElement second) {
        return GeneratedMemberStubber.aritiesOverlap(
                first.getParameters().size(), first.isVarArgs(), second.getParameters().size(), second.isVarArgs());
    }

    /** constructor は継承されないので宣言する型だけ、メソッドは javac が探す型の全てを返す。 */
    private Set<TypeElement> candidateOwners(TreePath call, TypeElement declaringType, ExecutableElement selected) {
        Set<TypeElement> owners = new LinkedHashSet<>();
        if (selected.getKind() == ElementKind.CONSTRUCTOR) {
            owners.add(declaringType);
            return owners;
        }
        collectTypeAndSupertypes(declaringType, owners);
        TreePath receiver = receiverOf(call);
        if (receiver != null) {
            TypeMirror mirror = trees.getTypeMirror(receiver);
            if (mirror != null) {
                upperBounds.apply(mirror).forEach(type -> collectTypeAndSupertypes(type, owners));
            }
            return owners;
        }
        for (TreePath path = call.getParentPath(); path != null; path = path.getParentPath()) {
            if (path.getLeaf() instanceof ClassTree && trees.getElement(path) instanceof TypeElement enclosing) {
                collectTypeAndSupertypes(enclosing, owners);
            }
        }
        for (TypeElement imported : staticImportOwners(call, selected)) {
            collectTypeAndSupertypes(imported, owners);
        }
        return owners;
    }

    private static TreePath receiverOf(TreePath call) {
        if (call.getLeaf() instanceof MemberReferenceTree reference) {
            return new TreePath(call, reference.getQualifierExpression());
        }
        if (call.getLeaf() instanceof MethodInvocationTree invocation
                && invocation.getMethodSelect() instanceof MemberSelectTree select) {
            return new TreePath(new TreePath(call, select), select.getExpression());
        }
        return null;
    }

    /** 修飾しない呼び出しは、{@code import static} した型のメソッドも候補になる。 */
    private List<TypeElement> staticImportOwners(TreePath call, ExecutableElement selected) {
        List<TypeElement> owners = new ArrayList<>();
        for (ImportTree imported : call.getCompilationUnit().getImports()) {
            if (imported.isStatic() && imported.getQualifiedIdentifier() instanceof MemberSelectTree select
                    && (select.getIdentifier().contentEquals("*")
                            || select.getIdentifier().equals(selected.getSimpleName()))) {
                TypeElement owner = elements.getTypeElement(select.getExpression().toString());
                if (owner != null) {
                    owners.add(owner);
                }
            }
        }
        return owners;
    }

    private void collectTypeAndSupertypes(TypeElement type, Set<TypeElement> out) {
        if (!out.add(type)) {
            return;
        }
        for (TypeMirror supertype : types.directSupertypes(type.asType())) {
            if (supertype instanceof DeclaredType declared && declared.asElement() instanceof TypeElement element) {
                collectTypeAndSupertypes(element, out);
            }
        }
    }

    private List<ExecutableElement> sourceOverloads(TypeElement owner, ExecutableElement selected) {
        return members(owner, selected).stream().filter(method -> !isStub.test(method)).toList();
    }

    /** {@code owner} が宣言する、{@code selected} と同じ種類と名前のメンバーを返す。 */
    private static List<ExecutableElement> members(TypeElement owner, ExecutableElement selected) {
        List<ExecutableElement> members = new ArrayList<>();
        for (Element member : owner.getEnclosedElements()) {
            if (member instanceof ExecutableElement method && method.getKind() == selected.getKind()
                    && method.getSimpleName().contentEquals(selected.getSimpleName())) {
                members.add(method);
            }
        }
        return members;
    }

    private boolean mayAcceptArguments(TreePath call, ExecutableElement source) {
        List<? extends ExpressionTree> arguments = call.getLeaf() instanceof NewClassTree creation
                ? creation.getArguments()
                : ((MethodInvocationTree) call.getLeaf()).getArguments();
        return mayAccept(source, arguments.size(),
                (index, parameter) -> mayAcceptExpression(new TreePath(call, arguments.get(index)), parameter));
    }

    /**
     * method reference の渡し先の型が、参照自身を使う型の推論をせずに決まるかを返す。
     * 型を明示した変数、代入、cast、メソッドの {@code return} と、{@link #hasTargetFixedByParameter} の引数が当たる。
     */
    private boolean hasTargetFixedWithoutReference(TreePath reference) {
        TreePath expression = reference;
        while (expression.getParentPath().getLeaf() instanceof ParenthesizedTree
                || expression.getParentPath().getLeaf() instanceof ConditionalExpressionTree) {
            expression = expression.getParentPath();
        }
        TreePath parent = expression.getParentPath();
        return switch (parent.getLeaf()) {
            case VariableTree _, AssignmentTree _, TypeCastTree _, NewArrayTree _ -> true;
            case ReturnTree _ -> returnsFromMethod(parent);
            case MethodInvocationTree invocation -> hasTargetFixedByParameter(
                    parent, invocation.getArguments().indexOf(expression.getLeaf()), invocation.getArguments().size(),
                    !invocation.getTypeArguments().isEmpty(), false);
            case NewClassTree creation -> creation.getClassBody() == null && hasTargetFixedByParameter(
                    parent, creation.getArguments().indexOf(expression.getLeaf()), creation.getArguments().size(),
                    !creation.getTypeArguments().isEmpty(),
                    creation.getIdentifier() instanceof ParameterizedTypeTree type && type.getTypeArguments().isEmpty());
            default -> false;
        };
    }

    private static boolean returnsFromMethod(TreePath statement) {
        for (TreePath path = statement; path != null; path = path.getParentPath()) {
            if (path.getLeaf() instanceof LambdaExpressionTree) {
                return false;
            }
            if (path.getLeaf() instanceof MethodTree) {
                return true;
            }
        }
        return false;
    }

    /**
     * 呼び出し先の候補が 1 つだけで、{@code index} 番目の仮引数の関数型が受け取る型に、
     * 推論する型変数が現れないときに真を返す。
     */
    private boolean hasTargetFixedByParameter(
            TreePath call, int index, int argCount, boolean explicitTypeArguments, boolean diamond) {
        if (index < 0 || !(trees.getElement(call) instanceof ExecutableElement method)
                || !(method.getEnclosingElement() instanceof TypeElement declaringType)
                || !isOnlyCandidate(call, declaringType, method, argCount)) {
            return false;
        }
        List<? extends VariableElement> parameters = method.getParameters();
        TypeMirror parameter = parameters.get(Math.min(index, parameters.size() - 1)).asType();
        if (method.isVarArgs() && index >= parameters.size() - 1 && parameter instanceof ArrayType array) {
            parameter = array.getComponentType();
        }
        if (!(parameter instanceof DeclaredType functional)) {
            return false;
        }
        ExecutableType descriptor = descriptorOf(functional);
        if (descriptor == null) {
            return false;
        }
        Set<Element> inferred = new HashSet<>();
        if (!explicitTypeArguments) {
            inferred.addAll(method.getTypeParameters());
        }
        if (diamond) {
            inferred.addAll(declaringType.getTypeParameters());
        }
        return descriptor.getParameterTypes().stream().noneMatch(type -> mentions(type, inferred));
    }

    /**
     * 引数の数が合う候補が 1 つだけかを返す。override されたメソッドは、override する側と合わせて 1 つに数える。
     * 仮引数の型が同じでも、override の関係にないメソッドは別の候補である。
     */
    private boolean isOnlyCandidate(
            TreePath call, TypeElement declaringType, ExecutableElement selected, int argCount) {
        List<ExecutableElement> applicable = candidateOwners(call, declaringType, selected).stream()
                .flatMap(owner -> members(owner, selected).stream())
                .filter(method -> method.isVarArgs()
                        ? argCount >= method.getParameters().size() - 1
                        : argCount == method.getParameters().size())
                .toList();
        return applicable.stream()
                .filter(method -> applicable.stream().noneMatch(other -> other != method
                        && elements.overrides(other, method, (TypeElement) other.getEnclosingElement())))
                .count() == 1;
    }

    private static boolean mentions(TypeMirror type, Set<Element> variables) {
        return switch (type) {
            case TypeVariable variable -> variables.contains(variable.asElement());
            case ArrayType array -> mentions(array.getComponentType(), variables);
            case WildcardType wildcard ->
                    wildcard.getExtendsBound() != null && mentions(wildcard.getExtendsBound(), variables)
                            || wildcard.getSuperBound() != null && mentions(wildcard.getSuperBound(), variables);
            case DeclaredType declared -> mentions(declared.getEnclosingType(), variables)
                    || declared.getTypeArguments().stream().anyMatch(argument -> mentions(argument, variables));
            default -> false;
        };
    }

    /** 関数型の抽象メソッドの型を返す。抽象メソッドが 1 つに決まらなければ {@code null} を返す。 */
    private ExecutableType descriptorOf(DeclaredType functional) {
        List<ExecutableElement> abstracts = new ArrayList<>();
        for (Element member : elements.getAllMembers((TypeElement) functional.asElement())) {
            if (member instanceof ExecutableElement method && method.getModifiers().contains(Modifier.ABSTRACT)) {
                abstracts.add(method);
            }
        }
        return abstracts.size() == 1
                && types.asMemberOf(functional, abstracts.get(0)) instanceof ExecutableType descriptor
                ? descriptor
                : null;
    }

    /** method reference は、関数型の引数を順に渡す解釈と、最初の引数を受け手にする解釈の両方を調べる。 */
    private boolean mayAcceptReference(TreePath reference, ExecutableElement source) {
        if (!(trees.getTypeMirror(reference) instanceof DeclaredType functional)) {
            return true;
        }
        ExecutableType descriptor = descriptorOf(functional);
        if (descriptor == null) {
            return true;
        }
        List<? extends TypeMirror> arguments = descriptor.getParameterTypes();
        if (mayAccept(source, arguments.size(),
                (index, parameter) -> mayAcceptType(arguments.get(index), parameter))) {
            return true;
        }
        return source.getKind() == ElementKind.METHOD && !arguments.isEmpty()
                && mayAccept(source, arguments.size() - 1,
                        (index, parameter) -> mayAcceptType(arguments.get(index + 1), parameter));
    }

    /**
     * {@code source} の仮引数の数と、各位置の判定 {@code mayAcceptAt} から、引数 {@code argCount} 個を受け取れるかを返す。
     * 可変長の位置は要素の型で受け取るほか、引数の数が仮引数の数と同じなら配列の型でも受け取る。
     */
    private static boolean mayAccept(
            ExecutableElement source, int argCount, BiPredicate<Integer, TypeMirror> mayAcceptAt) {
        List<? extends VariableElement> parameters = source.getParameters();
        int fixed = source.isVarArgs() ? parameters.size() - 1 : parameters.size();
        if (source.isVarArgs() ? argCount < fixed : argCount != fixed) {
            return false;
        }
        for (int i = 0; i < argCount; i++) {
            TypeMirror parameter = parameters.get(Math.min(i, parameters.size() - 1)).asType();
            boolean accepted = i >= fixed && parameter instanceof ArrayType array
                    ? mayAcceptAt.test(i, array.getComponentType())
                            || argCount == parameters.size() && mayAcceptAt.test(i, parameter)
                    : mayAcceptAt.test(i, parameter);
            if (!accepted) {
                return false;
            }
        }
        return true;
    }

    /** 型が渡す先で決まる式は、javac がスタブの仮引数から型を付けるので、式の形で判定する。 */
    private boolean mayAcceptExpression(TreePath argument, TypeMirror parameter) {
        return switch (argument.getLeaf()) {
            case ParenthesizedTree tree -> mayAcceptExpression(
                    new TreePath(argument, tree.getExpression()), parameter);
            case ConditionalExpressionTree tree ->
                    mayAcceptExpression(new TreePath(argument, tree.getTrueExpression()), parameter)
                            || mayAcceptExpression(new TreePath(argument, tree.getFalseExpression()), parameter);
            case LambdaExpressionTree _, MemberReferenceTree _ -> parameter.getKind() == TypeKind.TYPEVAR
                    || parameter instanceof DeclaredType declared && declared.asElement().getKind().isInterface();
            case SwitchExpressionTree _ -> true;
            case MethodInvocationTree _ -> !(trees.getElement(argument) instanceof ExecutableElement method)
                    || !method.getTypeParameters().isEmpty()
                    || mayAcceptType(trees.getTypeMirror(argument), parameter);
            default -> mayAcceptType(trees.getTypeMirror(argument), parameter);
        };
    }

    private boolean mayAcceptType(TypeMirror argument, TypeMirror parameter) {
        if (argument == null || parameter.getKind() == TypeKind.ERROR || isBroken.test(argument)) {
            return true;
        }
        return switch (argument.getKind()) {
            case ERROR, WILDCARD, NONE, OTHER -> true;
            case DECLARED -> types.isAssignable(types.erasure(argument), types.erasure(parameter));
            default -> types.isAssignable(argument, types.erasure(parameter));
        };
    }
}
