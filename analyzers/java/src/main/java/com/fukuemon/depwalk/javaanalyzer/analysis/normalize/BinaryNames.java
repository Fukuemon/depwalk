package com.fukuemon.depwalk.javaanalyzer.analysis.normalize;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 型名を JVM binary name、generics erasure、配列・varargs の規則で正規化する。
 *
 * <p>JavaParser の {@code ResolvedReferenceTypeDeclaration#getQualifiedName()} は匿名クラスに対して
 * 呼び出しごとに異なるランダム UUID を返す (非決定的)。本クラスはこれに依存せず、
 * {@code toAst()} で得られる AST ノードからソース構造を辿って自前で binary name を計算することで、
 * 決定性を担保する。scope 外 (JDK reflection / jar 由来で AST を持たない) 宣言のみ、シンボルソルバの
 * {@code getPackageName()} / {@code getClassName()} にフォールバックする。
 *
 * <p>匿名クラスとローカルクラスの採番は javac の binary name と一致させる。
 * 本体を持つ enum の定数は匿名クラスとして数える。
 * <ul>
 *   <li>匿名クラス: 直近の enclosing class ごとに 1 始まりの連番 ({@code Outer$1})。</li>
 *   <li>ローカルクラス: {@code Outer$<n><Name>} 形式 (例: {@code Outer$1Local})。n は同名ローカル
 *       クラスの enclosing class 内の連番で、匿名クラスの採番とは独立している。</li>
 *   <li>番号の順は javac が型を付ける順で、ソースの順と異なることがある。呼び出しと {@code new} の引数の
 *       うち、lambda、method reference、括弧、条件式、switch 式、型引数を書かない method 呼び出し、
 *       diamond の {@code new} は後回しになる。</li>
 * </ul>
 * 採番はソース内容のみに依存するため、同じソースなら常に同じ名前になる。
 */
public final class BinaryNames {

    private BinaryNames() {
    }

    /**
     * 型 (型宣言、匿名クラスの {@link ObjectCreationExpr}、本体を持つ enum の定数) の JVM binary name を
     * 計算する。型でない node には、それを囲む型の binary name を返す。
     *
     * @return package 名と nested class segment ({@code $} 区切り) を含む JVM binary name
     * @throws IllegalArgumentException compilation unit または型を特定できない場合
     */
    public static String forTypeLikeNode(Node typeLikeNode) {
        CompilationUnit cu = typeLikeNode.findCompilationUnit()
                .orElseThrow(() -> new IllegalArgumentException("node has no enclosing CompilationUnit"));
        String packageName = cu.getPackageDeclaration()
                .map(pd -> pd.getNameAsString())
                .orElse("");

        List<String> segments = new ArrayList<>();
        Node current = isTypeLike(typeLikeNode) ? typeLikeNode : enclosingClass(typeLikeNode).orElse(null);
        while (current != null) {
            Optional<Node> enclosing = enclosingClass(current);
            segments.add(0, segmentOf(current, enclosing.orElse(null)));
            current = enclosing.orElse(null);
        }
        if (segments.isEmpty()) {
            throw new IllegalArgumentException("node is not a type declaration or anonymous class: " + typeLikeNode);
        }
        String joined = String.join("$", segments);
        return packageName.isEmpty() ? joined : packageName + "." + joined;
    }

    /** 型宣言、匿名クラス、本体を持つ enum の定数のどれかであるかを返す。 */
    public static boolean isTypeLike(Node node) {
        return node instanceof TypeDeclaration<?> || isAnonymousClass(node);
    }

    /**
     * 型の本体に直接書かれた member を返す。
     *
     * @param typeLikeNode {@link #isTypeLike} が真になる node。ほかの node には空を返す
     */
    public static List<BodyDeclaration<?>> membersOf(Node typeLikeNode) {
        NodeList<BodyDeclaration<?>> members = switch (typeLikeNode) {
            case TypeDeclaration<?> type -> type.getMembers();
            case ObjectCreationExpr creation -> creation.getAnonymousClassBody().orElseGet(NodeList::new);
            case EnumConstantDeclaration constant -> constant.getClassBody();
            default -> new NodeList<>();
        };
        return List.copyOf(members);
    }

    /**
     * enum の定数が本体を持つかを返す。本体を持つ定数は、空の本体でも匿名クラスになる。
     * JavaParser の AST は空の本体と本体なしを区別しないため、末尾の token で判定する。
     */
    public static boolean hasClassBody(EnumConstantDeclaration constant) {
        return !constant.getClassBody().isEmpty()
                || constant.getTokenRange().map(range -> "}".equals(range.getEnd().getText())).orElse(false);
    }

    /**
     * method を宣言する型の binary name を返す。
     *
     * <p>シンボルソルバは、enum の定数の本体にある method の宣言型を enum 自身として返すため、
     * AST から定数を辿る。
     */
    public static String declaringTypeOf(ResolvedMethodDeclaration method) {
        Node ast = method.toAst().orElse(null);
        if (ast instanceof MethodDeclaration declaration
                && declaration.getParentNode().orElse(null) instanceof EnumConstantDeclaration constant) {
            return forTypeLikeNode(constant);
        }
        return forResolvedDeclaration(method.declaringType());
    }

    /**
     * 解決済み参照型宣言の binary name。AST を持つ場合 ({@code toAst()} が非空) は
     * {@link #forTypeLikeNode(Node)} に委譲し、AST を持たない場合 (JDK reflection / jar 由来) は
     * シンボルソルバの qualified name を binary 表記 ({@code $} 区切り) に変換する。
     */
    public static String forResolvedDeclaration(ResolvedReferenceTypeDeclaration decl) {
        Node ast = decl.toAst().orElse(null);
        if (ast != null) {
            return forTypeLikeNode(ast);
        }
        String packageName = decl.getPackageName();
        String className = decl.getClassName().replace('.', '$');
        return packageName.isEmpty() ? className : packageName + "." + className;
    }

    /**
     * generics erasure と配列・varargs 正規化を適用した binary 表記を返す。
     * 配列は component type に {@code []} を付ける。
     */
    public static String erasureOf(ResolvedType type) {
        ResolvedType erased = type.erasure();
        return describe(erased);
    }

    private static String describe(ResolvedType type) {
        if (type.isArray()) {
            return describe(type.asArrayType().getComponentType()) + "[]";
        }
        if (type.isPrimitive()) {
            return type.asPrimitive().describe();
        }
        if (type.isVoid()) {
            return "void";
        }
        if (type.isReferenceType()) {
            ResolvedReferenceTypeDeclaration decl = type.asReferenceType().getTypeDeclaration()
                    .orElseThrow(() -> new IllegalStateException("reference type without declaration: " + type));
            return forResolvedDeclaration(decl);
        }
        // フォールバック (type variable の erasure 失敗など、通常到達しない)
        return type.describe();
    }

    private static boolean isAnonymousClass(Node node) {
        return (node instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isPresent())
                || (node instanceof EnumConstantDeclaration constant && hasClassBody(constant));
    }

    /** 型 1 つ分の binary name segment。 */
    private static String segmentOf(Node typeLikeNode, Node enclosing) {
        if (typeLikeNode instanceof TypeDeclaration<?> type) {
            return isLocalClass(type)
                    ? localOrdinal(type, enclosing) + type.getNameAsString()
                    : type.getNameAsString();
        }
        return String.valueOf(anonymousOrdinal(typeLikeNode, enclosing));
    }

    private static boolean isLocalClass(Node node) {
        return node instanceof ClassOrInterfaceDeclaration cid && cid.isLocalClassDeclaration();
    }

    private static int anonymousOrdinal(Node target, Node enclosing) {
        int ordinal = 0;
        for (Node candidate : classesInCompilerOrder(enclosing)) {
            if (isAnonymousClass(candidate)) {
                ordinal++;
            }
            if (candidate == target) {
                return ordinal;
            }
        }
        throw new IllegalStateException("anonymous class not found within its enclosing class: " + target);
    }

    private static int localOrdinal(TypeDeclaration<?> target, Node enclosing) {
        int ordinal = 0;
        for (Node candidate : classesInCompilerOrder(enclosing)) {
            if (isLocalClass(candidate)
                    && target.getNameAsString().equals(((ClassOrInterfaceDeclaration) candidate).getNameAsString())) {
                ordinal++;
            }
            if (candidate == target) {
                return ordinal;
            }
        }
        throw new IllegalStateException("local class not found within its enclosing class: " + target);
    }

    /**
     * 型の直近の enclosing class を返す。匿名クラスと enum の定数の引数の中の node は、その匿名クラスや
     * 定数ではなく外側の class に属するため、本体の member を通って到達した場合のみ enclosing とする。
     */
    private static Optional<Node> enclosingClass(Node node) {
        Node previous = node;
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> || (isAnonymousClass(current) && isMemberOf(current, previous))) {
                return Optional.of(current);
            }
            previous = current;
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    private static boolean isMemberOf(Node typeLikeNode, Node candidate) {
        return membersOf(typeLikeNode).stream().anyMatch(member -> member == candidate);
    }

    /** enclosing class に直接属する匿名クラスとローカルクラスを、javac が番号を振る順に返す。 */
    private static List<Node> classesInCompilerOrder(Node enclosing) {
        List<Node> classes = new ArrayList<>();
        if (enclosing instanceof EnumDeclaration enumDeclaration) {
            // JavaParser の子の順は member が定数より先になるため、定数を先に辿る。
            enumDeclaration.getEntries().forEach(constant -> collect(constant, classes));
        }
        membersOf(enclosing).forEach(member -> collect(member, classes));
        return classes;
    }

    private static void collect(Node node, List<Node> classes) {
        switch (node) {
            case TypeDeclaration<?> type -> {
                if (isLocalClass(type)) {
                    classes.add(type);
                }
            }
            case MethodCallExpr call -> collectInvocation(call.getArguments(), call.getScope().orElse(null), classes);
            case ExplicitConstructorInvocationStmt invocation -> collectInvocation(
                    invocation.getArguments(), invocation.getExpression().orElse(null), classes);
            case ObjectCreationExpr creation -> {
                creation.getScope().ifPresent(scope -> collect(scope, classes));
                boolean anonymous = creation.getAnonymousClassBody().isPresent();
                boolean diamond = creation.getType().isUsingDiamondOperator();
                collectImmediate(creation.getArguments(), classes);
                if (anonymous && !diamond) {
                    classes.add(creation);
                }
                collectDeferred(creation.getArguments(), classes);
                if (anonymous && diamond) {
                    classes.add(creation);
                    // constraint: javac は diamond の匿名クラスの後で後回しの引数にもう一度型を付け、
                    // その中の匿名クラスの数だけ番号を飛ばす。
                    collectDeferred(creation.getArguments(), classes);
                }
            }
            case EnumConstantDeclaration constant -> {
                collectImmediate(constant.getArguments(), classes);
                if (hasClassBody(constant)) {
                    classes.add(constant);
                }
                collectDeferred(constant.getArguments(), classes);
            }
            default -> node.getChildNodes().stream()
                    .sorted(Comparator.comparing(
                            (Node child) -> child.getBegin().orElse(null),
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .forEach(child -> collect(child, classes));
        }
    }

    private static void collectInvocation(NodeList<Expression> arguments, Expression receiver, List<Node> classes) {
        collectImmediate(arguments, classes);
        if (receiver != null) {
            collect(receiver, classes);
        }
        collectDeferred(arguments, classes);
    }

    private static void collectImmediate(NodeList<Expression> arguments, List<Node> classes) {
        arguments.stream()
                .filter(argument -> !isDeferredArgument(argument))
                .forEach(argument -> collect(argument, classes));
    }

    private static void collectDeferred(NodeList<Expression> arguments, List<Node> classes) {
        arguments.stream()
                .filter(BinaryNames::isDeferredArgument)
                .forEach(argument -> collect(argument, classes));
    }

    /** javac が、呼び出し先を選んだ後に型を付ける形の引数かを返す。 */
    private static boolean isDeferredArgument(Expression argument) {
        return switch (argument) {
            case LambdaExpr _, MethodReferenceExpr _, EnclosedExpr _, ConditionalExpr _, SwitchExpr _ -> true;
            case MethodCallExpr call -> call.getTypeArguments().isEmpty();
            case ObjectCreationExpr creation -> creation.getType().isUsingDiamondOperator();
            default -> false;
        };
    }
}
