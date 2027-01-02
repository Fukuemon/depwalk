package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodLikeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 同じ位置の呼び出しを、見える範囲と依存をたどった範囲の AST で比べる。型の一致は、型の名前と、
 * 同じ単純名の親が同じ型に結び付くかで判定する。
 */
final class ScopeAgreement {

    private ScopeAgreement() {
    }

    /** 受け手 (書いていなければ囲みの型) の型が、2 つの範囲で食い違うと分かるかを返す。 */
    static boolean receiverMistyped(Node visible, Node reachable) {
        Optional<Expression> scope = scopeOf(visible);
        if (scope.isPresent()) {
            return scopeOf(reachable).map(other -> mistyped(scope.get(), other)).orElse(false);
        }
        boolean implicit = visible instanceof MethodCallExpr || visible instanceof ExplicitConstructorInvocationStmt;
        return implicit && enclosingMistyped(visible, reachable);
    }

    /**
     * 依存をたどった範囲で選んだ method の宣言元が、見える範囲の受け手の型か、その親にあるかを返す。
     * 判定できないときは {@code true}。
     */
    static boolean declaredInReceiver(Node visible, Node reachable) {
        if (!(visible instanceof MethodCallExpr call) || !(reachable instanceof MethodCallExpr other)) {
            return true;
        }
        String declaring = attempt(() -> other.resolve().declaringType().getQualifiedName());
        if (declaring == null) {
            return true;
        }
        if (call.getScope().isPresent()) {
            ResolvedReferenceTypeDeclaration receiver = attempt(() -> call.getScope().get()
                    .calculateResolvedType().asReferenceType().getTypeDeclaration().orElseThrow());
            // constraint: 見える範囲の parser は、境界を読めない型変数の受け手を Object として返す。
            return receiver == null || receiver.getQualifiedName().equals("java.lang.Object")
                    || !Boolean.FALSE.equals(attempt(() -> isSubtype(receiver, declaring)));
        }
        Node node = visible.getParentNode().orElse(null);
        while (node != null) {
            if (node instanceof TypeDeclaration<?> type
                    && !Boolean.FALSE.equals(attempt(() -> isSubtype(type.resolve(), declaring)))) {
                return true;
            }
            node = node.getParentNode().orElse(null);
        }
        return false;
    }

    private static boolean isSubtype(ResolvedReferenceTypeDeclaration type, String name) {
        return type.getQualifiedName().equals(name) || ancestorNames(type).contains(name);
    }

    /** 引数の型が、2 つの範囲で食い違うと分かるかを返す。 */
    static boolean argumentsMistyped(Node visible, Node reachable) {
        List<Expression> arguments = argumentsOf(visible);
        List<Expression> others = argumentsOf(reachable);
        for (int i = 0; i < Math.min(arguments.size(), others.size()); i++) {
            if (mistyped(arguments.get(i), others.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** 式の型が 2 つの範囲で食い違うと分かるかを返す。型を求められない式は、その部分で調べる。 */
    static boolean mistyped(Expression visible, Expression reachable) {
        if (visible instanceof LambdaExpr lambda && reachable instanceof LambdaExpr other) {
            if (writtenParametersConflict(lambda, other)) {
                return true;
            }
            List<Expression> results = resultsOf(lambda);
            List<Expression> otherResults = resultsOf(other);
            for (int i = 0; i < Math.min(results.size(), otherResults.size()); i++) {
                if (mistyped(results.get(i), otherResults.get(i))) {
                    return true;
                }
            }
            return false;
        }
        if (visible instanceof MethodReferenceExpr) {
            return false;
        }
        ResolvedType type = attempt(visible::calculateResolvedType);
        ResolvedType other = attempt(reachable::calculateResolvedType);
        if (type != null && other != null && !unreadBound(type, other)) {
            return Boolean.TRUE.equals(attempt(() -> conflicts(type, other)));
        }
        // constraint: 候補が 1 つで型引数を返さない method は、引数の型を取り違えても戻り値の型が変わらない。
        if (hasSingleCandidate(reachable) && reachable instanceof MethodCallExpr call
                && Boolean.TRUE.equals(attempt(() -> call.resolve().getReturnType().isPrimitive()
                        || call.resolve().getReturnType().isReferenceType()
                                && call.resolve().getReturnType().asReferenceType().typeParametersValues().isEmpty()))) {
            return receiverMistyped(visible, reachable);
        }
        if (visible instanceof MethodCallExpr || visible instanceof ObjectCreationExpr) {
            return receiverMistyped(visible, reachable) || argumentsMistyped(visible, reachable);
        }
        return false;
    }

    /** 受け手と引数の全ての型が 2 つの範囲で一致すると分かるかを返す。 */
    static boolean agrees(Node visible, Node reachable) {
        Optional<Expression> scope = scopeOf(visible);
        if (scope.isPresent()) {
            Optional<Expression> other = scopeOf(reachable);
            if (other.isEmpty() || !agrees(scope.get(), other.get())) {
                return false;
            }
        }
        List<Expression> arguments = argumentsOf(visible);
        List<Expression> others = argumentsOf(reachable);
        if (arguments.size() != others.size()) {
            return false;
        }
        for (int i = 0; i < arguments.size(); i++) {
            if (!agrees(arguments.get(i), others.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean agrees(Expression visible, Expression reachable) {
        // constraint: lambda の本体で overload の選択に関わるのは、戻り値の型だけである。
        if (visible instanceof LambdaExpr lambda && reachable instanceof LambdaExpr other) {
            List<Expression> results = resultsOf(lambda);
            List<Expression> otherResults = resultsOf(other);
            if (writtenParametersConflict(lambda, other) || results.size() != otherResults.size()) {
                return false;
            }
            for (int i = 0; i < results.size(); i++) {
                if (!agrees(results.get(i), otherResults.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (visible instanceof MethodReferenceExpr reference && reachable instanceof MethodReferenceExpr other) {
            String signature = attempt(() -> signatureOf(reference.resolve()));
            return signature != null && signature.equals(attempt(() -> signatureOf(other.resolve())));
        }
        ResolvedType type = attempt(visible::calculateResolvedType);
        ResolvedType other = attempt(reachable::calculateResolvedType);
        if (type != null && other != null && !unreadBound(type, other)) {
            return Boolean.FALSE.equals(attempt(() -> conflicts(type, other)));
        }
        if (visible instanceof MethodCallExpr && reachable instanceof MethodCallExpr) {
            return agrees((Node) visible, (Node) reachable);
        }
        if (visible instanceof NameExpr name && reachable instanceof NameExpr otherName) {
            Expression source = initializerOfVar(name);
            Expression otherSource = initializerOfVar(otherName);
            return source != null && otherSource != null && agrees(source, otherSource);
        }
        return false;
    }

    // constraint: 見える範囲の parser は、署名を読めない method の型変数の戻り値を Object として返す。
    private static boolean unreadBound(ResolvedType visible, ResolvedType reachable) {
        return reachable.isTypeVariable() && visible.isReferenceType()
                && "java.lang.Object".equals(visible.asReferenceType().getQualifiedName());
    }

    /**
     * method 参照を依存をたどった範囲で解決した結果が、型の取り違えで別の method を指し得るかを返す。
     * {@code java.lang.Object} の宣言は {@code false}、名前の合う method の組が 2 つの範囲で違えば
     * {@code true}、組が同じで overload があれば参照を渡す呼び出しの型で決める。
     *
     * @return 組を求められず判定できないときは空
     */
    static Optional<Boolean> referenceMistaken(MethodReferenceExpr visible, MethodReferenceExpr reachable) {
        // constraint: java.lang.Object の method は scope の外なので、線を出さない。
        if (isObjectMethod(attempt(reachable::resolve))) {
            return Optional.of(false);
        }
        Set<String> candidates = attempt(() -> signaturesNamedBy(visible));
        Set<String> others = attempt(() -> signaturesNamedBy(reachable));
        if (candidates == null || others == null || candidates.isEmpty() || others.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(!candidates.equals(others)
                || candidates.size() > 1 && consumerMistyped(visible, reachable));
    }

    /**
     * 依存をたどった範囲が {@code java.lang.Object} の method を選んだ参照で、見える範囲の受け手の型が
     * ただ 1 つの override を持つときに、その宣言を返す。
     */
    static Optional<ResolvedMethodDeclaration> visibleOverride(
            MethodReferenceExpr visible, ResolvedMethodDeclaration reachable) {
        return isObjectMethod(reachable) ? soleOverride(visible) : Optional.empty();
    }

    /** 見える範囲の受け手の型で、参照の名前に合う method が {@code java.lang.Object} の override 1 つだけなら返す。 */
    static Optional<ResolvedMethodDeclaration> soleOverride(MethodReferenceExpr visible) {
        List<ResolvedMethodDeclaration> named = attempt(() -> methodsNamedBy(visible));
        return named != null && named.size() == 1 && !isObjectMethod(named.get(0))
                ? Optional.of(named.get(0))
                : Optional.empty();
    }

    private static boolean isObjectMethod(ResolvedMethodDeclaration method) {
        return method != null && Boolean.TRUE.equals(attempt(
                () -> method.declaringType().getQualifiedName().equals("java.lang.Object")));
    }

    /** 参照を引数に渡す呼び出しの、受け手か引数の型が 2 つの範囲で食い違うと分かるかを返す。 */
    private static boolean consumerMistyped(Node visible, Node reachable) {
        Node node = visible.getParentNode().orElse(null);
        Node other = reachable.getParentNode().orElse(null);
        while (node instanceof ConditionalExpr || node instanceof EnclosedExpr || node instanceof CastExpr) {
            node = node.getParentNode().orElse(null);
            other = other.getParentNode().orElse(null);
        }
        if (!(node instanceof MethodCallExpr || node instanceof ObjectCreationExpr
                || node instanceof ExplicitConstructorInvocationStmt)) {
            return false;
        }
        if (!hasSingleCandidate(other)) {
            return receiverMistyped(node, other) || argumentsMistyped(node, other);
        }
        Node consumer = node;
        Node counterpart = other;
        return !Boolean.FALSE.equals(attempt(() -> targetTypeMistyped(consumer, counterpart, reachable)));
    }

    /**
     * overload の無い呼び出しで、参照を受ける parameter の型変数を決める受け手か引数が食い違うかを返す。
     * 型変数が無ければ、参照の対象の型はほかの型に左右されない。
     */
    private static boolean targetTypeMistyped(Node visible, Node reachable, Node reference) {
        ResolvedMethodLikeDeclaration consumer = reachable instanceof MethodCallExpr call
                ? call.resolve()
                : reachable instanceof ObjectCreationExpr creation
                        ? creation.resolve()
                        : ((ExplicitConstructorInvocationStmt) reachable).resolve();
        List<Expression> arguments = argumentsOf(visible);
        List<Expression> others = argumentsOf(reachable);
        Set<String> variables = new HashSet<>();
        for (int i = 0; i < others.size(); i++) {
            if (others.get(i) == reference || others.get(i).isAncestorOf(reference)) {
                collectVariables(parameterTypeOf(consumer, i), variables);
            }
        }
        linkByBounds(consumer, variables);
        if (!variables.isEmpty() && typeArgumentsMistyped(visible, reachable)) {
            return true;
        }
        for (int i = 0; i < Math.min(arguments.size(), others.size()); i++) {
            Set<String> bound = new HashSet<>();
            collectVariables(parameterTypeOf(consumer, i), bound);
            if (bound.stream().anyMatch(variables::contains) && mistyped(arguments.get(i), others.get(i))) {
                return true;
            }
        }
        return !variables.isEmpty() && receiverMistyped(visible, reachable);
    }

    /** 境界で {@code names} の型変数とつながる型変数を足す。 */
    private static void linkByBounds(ResolvedMethodLikeDeclaration method, Set<String> names) {
        boolean added = true;
        while (added) {
            added = false;
            for (var parameter : method.getTypeParameters()) {
                Set<String> linked = new HashSet<>();
                parameter.getBounds().forEach(bound -> collectVariables(bound.getType(), linked));
                if (!linked.isEmpty()
                        && (names.contains(parameter.getName()) || linked.stream().anyMatch(names::contains))) {
                    linked.add(parameter.getName());
                    added |= names.addAll(linked);
                }
            }
        }
    }

    private static boolean typeArgumentsMistyped(Node visible, Node reachable) {
        if (!(visible instanceof MethodCallExpr call && reachable instanceof MethodCallExpr other)
                || call.getTypeArguments().isEmpty()) {
            return false;
        }
        var types = call.getTypeArguments().orElseThrow();
        var others = other.getTypeArguments().orElseThrow();
        for (int i = 0; i < types.size(); i++) {
            if (conflicts(types.get(i).resolve(), others.get(i).resolve())) {
                return true;
            }
        }
        return false;
    }

    private static ResolvedType parameterTypeOf(ResolvedMethodLikeDeclaration method, int argument) {
        return method.getParam(Math.min(argument, method.getNumberOfParams() - 1)).getType();
    }

    private static void collectVariables(ResolvedType type, Set<String> names) {
        if (type.isTypeVariable()) {
            names.add(type.asTypeParameter().getName());
        } else if (type.isArray()) {
            collectVariables(type.asArrayType().getComponentType(), names);
        } else if (type.isWildcard() && type.asWildcard().isBounded()) {
            collectVariables(type.asWildcard().getBoundedType(), names);
        } else if (type.isReferenceType()) {
            type.asReferenceType().typeParametersValues().forEach(value -> collectVariables(value, names));
        }
    }

    private static Set<String> signaturesNamedBy(MethodReferenceExpr reference) {
        if (reference.getIdentifier().equals("new")) {
            return reference.getScope().calculateResolvedType()
                    .asReferenceType().getTypeDeclaration().orElseThrow()
                    .getConstructors().stream()
                    .map(ResolvedConstructorDeclaration::getQualifiedSignature)
                    .collect(Collectors.toSet());
        }
        return methodsNamedBy(reference).stream()
                .map(ResolvedMethodDeclaration::getQualifiedSignature)
                .collect(Collectors.toSet());
    }

    private static List<ResolvedMethodDeclaration> methodsNamedBy(MethodReferenceExpr reference) {
        List<ResolvedMethodDeclaration> named = reference.getScope().calculateResolvedType()
                .asReferenceType().getTypeDeclaration().orElseThrow()
                .getAllMethods().stream()
                .map(MethodUsage::getDeclaration)
                .filter(method -> method.getName().equals(reference.getIdentifier()))
                .toList();
        return named.stream()
                .filter(method -> named.stream().noneMatch(other -> overrides(other, method)))
                .toList();
    }

    private static boolean overrides(ResolvedMethodDeclaration method, ResolvedMethodDeclaration overridden) {
        String owner = overridden.declaringType().getQualifiedName();
        return !method.declaringType().getQualifiedName().equals(owner)
                && parameterTypesOf(method).equals(parameterTypesOf(overridden))
                && isSubtype(method.declaringType(), owner);
    }

    /**
     * 呼び出しの名前と引数の数に合う宣言が 1 つだけかを返す。1 つなら、引数の型を取り違えても別の宣言を
     * 選ばない。判定できないときは {@code false}。
     */
    static boolean hasSingleCandidate(Node call) {
        return Boolean.TRUE.equals(attempt(() -> candidateCount(call) == 1));
    }

    private static long candidateCount(Node call) {
        if (call instanceof ObjectCreationExpr creation) {
            ResolvedReferenceTypeDeclaration type =
                    creation.getType().resolve().asReferenceType().getTypeDeclaration().orElseThrow();
            return type.getConstructors().stream()
                    .filter(constructor -> accepts(
                            constructor.getNumberOfParams(),
                            constructor.getNumberOfParams() > 0 && constructor.getLastParam().isVariadic(),
                            creation.getArguments().size()))
                    .count();
        }
        if (call instanceof MethodCallExpr method) {
            ResolvedType scope = method.getScope()
                    .map(expression -> attempt(expression::calculateResolvedType))
                    .orElse(null);
            ResolvedReferenceTypeDeclaration owner = scope != null && scope.isReferenceType()
                    ? scope.asReferenceType().getTypeDeclaration().orElseThrow()
                    : method.resolve().declaringType();
            Set<String> signatures = new HashSet<>();
            for (MethodUsage usage : owner.getAllMethods()) {
                ResolvedMethodDeclaration declaration = usage.getDeclaration();
                int parameters = declaration.getNumberOfParams();
                if (declaration.getName().equals(method.getNameAsString())
                        && accepts(parameters, parameters > 0 && declaration.getLastParam().isVariadic(),
                                method.getArguments().size())
                        && acceptsLambdas(declaration, method.getArguments())) {
                    signatures.add(parameterTypesOf(declaration));
                }
            }
            return signatures.size();
        }
        return 0;
    }

    /**
     * lambda の引数を受けられない parameter を持つ宣言は、javac も選ばない (JLS 15.12.2.1)。受けられないと
     * 判定できないときは {@code true}。
     */
    private static boolean acceptsLambdas(ResolvedMethodDeclaration method, List<Expression> arguments) {
        for (int i = 0; i < Math.min(arguments.size(), method.getNumberOfParams()); i++) {
            if (arguments.get(i) instanceof LambdaExpr lambda && !method.getParam(i).isVariadic()) {
                ResolvedType type = method.getParam(i).getType();
                if (type.isReferenceType() && Boolean.FALSE.equals(attempt(() -> accepts(type, lambda)))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean accepts(ResolvedType type, LambdaExpr lambda) {
        ResolvedReferenceTypeDeclaration declaration =
                type.asReferenceType().getTypeDeclaration().orElseThrow();
        if (!declaration.isInterface()) {
            return false;
        }
        List<ResolvedMethodDeclaration> abstracts = declaration.getAllMethods().stream()
                .map(MethodUsage::getDeclaration)
                .filter(ResolvedMethodDeclaration::isAbstract)
                .toList();
        if (abstracts.size() != 1) {
            return true;
        }
        ResolvedMethodDeclaration function = abstracts.get(0);
        if (function.getNumberOfParams() != lambda.getParameters().size()) {
            return false;
        }
        if (lambda.getBody() instanceof ExpressionStmt statement) {
            // constraint: 文にできる式は、戻り値の無い関数にも渡せる。
            Expression body = statement.getExpression();
            boolean statementExpression = body instanceof MethodCallExpr || body instanceof ObjectCreationExpr
                    || body.isAssignExpr() || body.isUnaryExpr();
            return statementExpression || !function.getReturnType().isVoid();
        }
        return resultsOf(lambda).isEmpty() || !function.getReturnType().isVoid();
    }

    private static boolean accepts(int parameters, boolean variadic, int arguments) {
        return variadic ? arguments >= parameters - 1 : arguments == parameters;
    }

    private static String parameterTypesOf(ResolvedMethodDeclaration method) {
        StringBuilder types = new StringBuilder();
        for (int i = 0; i < method.getNumberOfParams(); i++) {
            types.append(method.getParam(i).describeType()).append(',');
        }
        return types.toString();
    }

    private static String signatureOf(ResolvedMethodDeclaration method) {
        return method.getName() + "(" + parameterTypesOf(method) + ")" + method.getReturnType().describe();
    }

    private static boolean conflicts(ResolvedType visible, ResolvedType reachable) {
        if (visible.isArray() && reachable.isArray()) {
            return conflicts(visible.asArrayType().getComponentType(), reachable.asArrayType().getComponentType());
        }
        if (visible.isWildcard() && reachable.isWildcard()) {
            return visible.asWildcard().isBounded() && reachable.asWildcard().isBounded()
                    && conflicts(visible.asWildcard().getBoundedType(), reachable.asWildcard().getBoundedType());
        }
        if (!visible.isReferenceType() || !reachable.isReferenceType()) {
            return !visible.describe().equals(reachable.describe());
        }
        ResolvedReferenceType type = visible.asReferenceType();
        ResolvedReferenceType other = reachable.asReferenceType();
        if (!type.getQualifiedName().equals(other.getQualifiedName())) {
            return true;
        }
        List<ResolvedType> arguments = type.typeParametersValues();
        List<ResolvedType> others = other.typeParametersValues();
        for (int i = 0; i < Math.min(arguments.size(), others.size()); i++) {
            if (!arguments.get(i).isTypeVariable() && conflicts(arguments.get(i), others.get(i))) {
                return true;
            }
        }
        return ancestorsConflict(
                type.getTypeDeclaration().orElseThrow(), other.getTypeDeclaration().orElseThrow());
    }

    private static boolean ancestorsConflict(
            ResolvedReferenceTypeDeclaration visible, ResolvedReferenceTypeDeclaration reachable) {
        Set<String> names = ancestorNames(visible);
        Set<String> others = ancestorNames(reachable);
        return names.stream()
                .anyMatch(name -> !others.contains(name)
                        && others.stream().anyMatch(other -> simpleNameOf(other).equals(simpleNameOf(name))));
    }

    private static Set<String> ancestorNames(ResolvedReferenceTypeDeclaration declaration) {
        Set<String> names = new HashSet<>();
        ArrayDeque<ResolvedReferenceTypeDeclaration> queue = new ArrayDeque<>(List.of(declaration));
        while (!queue.isEmpty()) {
            for (ResolvedReferenceType parent : queue.poll().getAncestors(true)) {
                if (names.add(parent.getQualifiedName())) {
                    parent.getTypeDeclaration().ifPresent(queue::add);
                }
            }
        }
        return names;
    }

    private static String simpleNameOf(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static boolean enclosingMistyped(Node visible, Node reachable) {
        Node node = visible.getParentNode().orElse(null);
        Node other = reachable.getParentNode().orElse(null);
        while (node != null && other != null) {
            if (node instanceof TypeDeclaration<?> type && other instanceof TypeDeclaration<?> otherType
                    && Boolean.TRUE.equals(attempt(() -> ancestorsConflict(type.resolve(), otherType.resolve())))) {
                return true;
            }
            node = node.getParentNode().orElse(null);
            other = other.getParentNode().orElse(null);
        }
        return false;
    }

    private static Optional<Expression> scopeOf(Node call) {
        if (call instanceof MethodCallExpr method) {
            return method.getScope();
        }
        if (call instanceof MethodReferenceExpr reference) {
            return Optional.of(reference.getScope());
        }
        return Optional.empty();
    }

    private static List<Expression> argumentsOf(Node call) {
        if (call instanceof MethodCallExpr method) {
            return method.getArguments();
        }
        if (call instanceof ObjectCreationExpr creation) {
            return creation.getArguments();
        }
        if (call instanceof ExplicitConstructorInvocationStmt invocation) {
            return invocation.getArguments();
        }
        return List.of();
    }

    private static List<Expression> resultsOf(LambdaExpr lambda) {
        if (lambda.getBody() instanceof ExpressionStmt statement) {
            return List.of(statement.getExpression());
        }
        List<Expression> results = new ArrayList<>();
        for (ReturnStmt statement : lambda.getBody().findAll(ReturnStmt.class)) {
            Node owner = statement.getParentNode().orElse(null);
            while (owner != null && !(owner instanceof LambdaExpr)
                    && !(owner instanceof com.github.javaparser.ast.body.BodyDeclaration<?>)) {
                owner = owner.getParentNode().orElse(null);
            }
            if (owner == lambda) {
                statement.getExpression().ifPresent(results::add);
            }
        }
        return results;
    }

    private static boolean writtenParametersConflict(LambdaExpr visible, LambdaExpr reachable) {
        for (int i = 0; i < Math.min(visible.getParameters().size(), reachable.getParameters().size()); i++) {
            var type = visible.getParameter(i).getType();
            var other = reachable.getParameter(i).getType();
            if (!type.isUnknownType()
                    && Boolean.TRUE.equals(attempt(() -> conflicts(type.resolve(), other.resolve())))) {
                return true;
            }
        }
        return false;
    }

    private static Expression initializerOfVar(NameExpr name) {
        return attempt(() -> name.resolve().toAst()
                .flatMap(declaration -> declaration.findFirst(VariableDeclarator.class,
                        candidate -> candidate.getNameAsString().equals(name.getNameAsString())))
                .filter(variable -> variable.getType().isVarType())
                .flatMap(VariableDeclarator::getInitializer)
                .orElse(null));
    }

    /** 解決に失敗したら {@code null} を返す。 */
    private static <R> R attempt(Supplier<R> resolution) {
        try {
            return resolution.get();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return null;
        }
    }
}
