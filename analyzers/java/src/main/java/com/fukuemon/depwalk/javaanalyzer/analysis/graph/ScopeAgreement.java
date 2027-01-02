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
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeArguments;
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

    /**
     * 引数の型の食い違いで、overload の候補の絞り込みが変わり得るかを返す。食い違う引数を、どの候補の
     * parameter にも 2 つの範囲の型が同じように渡せるなら、選ばれる宣言は変わらない。判定できないときは
     * {@code true}。
     */
    static boolean argumentsChangeCandidates(Node visible, Node reachable) {
        List<Expression> arguments = argumentsOf(visible);
        List<Expression> others = argumentsOf(reachable);
        for (int i = 0; i < Math.min(arguments.size(), others.size()); i++) {
            if (!mistyped(arguments.get(i), others.get(i))) {
                continue;
            }
            int index = i;
            if (!Boolean.TRUE.equals(attempt(() -> sameChoice(
                    parametersAt(reachable, index), arguments.get(index), others.get(index))))) {
                return true;
            }
        }
        return false;
    }

    /** {@code call} の候補の {@code index} 番目の parameter の型。どの参照型も渡せる parameter は {@code null}。 */
    private static List<ResolvedType> parametersAt(Node call, int index) {
        boolean explicit = call instanceof NodeWithTypeArguments<?> typed && typed.getTypeArguments().isPresent();
        List<ResolvedType> parameters = new ArrayList<>();
        for (ResolvedMethodLikeDeclaration candidate : candidatesOf(call)) {
            if (candidate.getNumberOfParams() > 0 && candidate.getLastParam().isVariadic()) {
                throw new UnsupportedOperationException("variadic candidate");
            }
            parameters.add(!explicit && acceptsAnyReference(candidate, index)
                    ? null
                    : candidate.getParam(index).getType());
        }
        return parameters;
    }

    /** parameter が、境界が無くほかの parameter に出てこない、宣言自身の型変数かを返す。 */
    private static boolean acceptsAnyReference(ResolvedMethodLikeDeclaration method, int index) {
        ResolvedType type = method.getParam(index).getType();
        if (!type.isTypeVariable()) {
            return false;
        }
        String name = type.asTypeParameter().getName();
        if (method.getTypeParameters().stream().noneMatch(
                parameter -> parameter.getName().equals(name) && parameter.getBounds().isEmpty())) {
            return false;
        }
        Set<String> others = new HashSet<>();
        for (int i = 0; i < method.getNumberOfParams(); i++) {
            if (i != index) {
                collectVariables(method.getParam(i).getType(), others);
            }
        }
        return !others.contains(name);
    }

    /** 全ての {@code parameters} で、2 つの型の渡せるかどうかが同じと分かるかを返す。 */
    private static boolean sameChoice(List<ResolvedType> parameters, Expression visible, Expression reachable) {
        if (visible instanceof LambdaExpr || visible instanceof MethodReferenceExpr || parameters.isEmpty()) {
            return false;
        }
        ResolvedType type = visible.calculateResolvedType();
        ResolvedType other = reachable.calculateResolvedType();
        for (ResolvedType parameter : parameters) {
            if (parameter == null) {
                if (!type.isReferenceType() || !other.isReferenceType()) {
                    return false;
                }
                continue;
            }
            Boolean accepted = assignable(parameter, type);
            if (accepted == null || !accepted.equals(assignable(parameter, other))) {
                return false;
            }
        }
        return true;
    }

    /** 型の名前と親の名前で、{@code argument} を {@code parameter} に渡せるかを返す。判定できないときは {@code null}。 */
    private static Boolean assignable(ResolvedType parameter, ResolvedType argument) {
        if (!parameter.isReferenceType() || !argument.isReferenceType()) {
            return null;
        }
        ResolvedReferenceType target = parameter.asReferenceType();
        String name = target.getQualifiedName();
        Set<String> names = new HashSet<>();
        names.add(argument.asReferenceType().getQualifiedName());
        ArrayDeque<ResolvedReferenceType> queue = new ArrayDeque<>(List.of(argument.asReferenceType()));
        while (!queue.isEmpty()) {
            // constraint: 親を 1 つでも解決できないときは、例外にして判定できない扱いにする。
            for (ResolvedReferenceType parent :
                    queue.poll().getTypeDeclaration().orElseThrow().getAncestors(false)) {
                if (names.add(parent.getQualifiedName())) {
                    queue.add(parent);
                }
            }
        }
        boolean accepted = name.equals("java.lang.Object") || names.contains(name);
        boolean generic = target.typeParametersValues().stream()
                .anyMatch(value -> !value.isWildcard() || value.asWildcard().isBounded());
        return accepted && generic ? null : accepted;
    }

    /**
     * 参照の対象の型を決める型変数が、その型変数そのものの parameter に渡した 1 つの引数だけで決まり、
     * その引数の 2 つの型で参照先の候補の絞り込みが変わらないと分かるかを返す。
     */
    private static boolean keepsReferenceChoice(
            Node visible, Node reachable, MethodReferenceExpr reference,
            ResolvedMethodLikeDeclaration consumer, Set<String> variables) {
        if (variables.size() != 1
                || reachable instanceof MethodCallExpr call && call.getTypeArguments().isPresent()
                || consumer.getTypeParameters().stream().noneMatch(
                        parameter -> variables.contains(parameter.getName()) && parameter.getBounds().isEmpty())) {
            return false;
        }
        List<Expression> arguments = argumentsOf(visible);
        List<Expression> others = argumentsOf(reachable);
        int arity = -1;
        int deciding = -1;
        for (int i = 0; i < Math.min(arguments.size(), others.size()); i++) {
            ResolvedType parameter = parameterTypeOf(consumer, i);
            Set<String> bound = new HashSet<>();
            collectVariables(parameter, bound);
            if (others.get(i) == reference) {
                arity = functionArity(parameter);
            } else if (bound.stream().anyMatch(variables::contains)) {
                if (deciding >= 0 || !parameter.isTypeVariable()) {
                    return false;
                }
                deciding = i;
            }
        }
        if (arity < 0 || deciding < 0) {
            return false;
        }
        int count = arity;
        List<ResolvedType> parameters = new ArrayList<>();
        for (ResolvedMethodLikeDeclaration candidate : namedBy(reference)) {
            // constraint: 型を受け手にした instance method は、引数の数が 1 つずれる。(出典: https://docs.oracle.com/javase/specs/jls/se25/html/jls-15.html#jls-15.13.1)
            if (candidate.getNumberOfParams() > 0 && candidate.getLastParam().isVariadic()
                    || reference.getScope() instanceof TypeExpr
                            && candidate instanceof ResolvedMethodDeclaration method && !method.isStatic()) {
                return false;
            }
            if (candidate.getNumberOfParams() == count) {
                for (int i = 0; i < count; i++) {
                    parameters.add(candidate.getParam(i).getType());
                }
            }
        }
        return sameChoice(parameters, arguments.get(deciding), others.get(deciding));
    }

    private static int functionArity(ResolvedType type) {
        List<ResolvedMethodDeclaration> abstracts = type.asReferenceType().getTypeDeclaration().orElseThrow()
                .getAllMethods().stream()
                .map(MethodUsage::getDeclaration)
                .filter(ResolvedMethodDeclaration::isAbstract)
                .toList();
        return abstracts.size() == 1 ? abstracts.get(0).getNumberOfParams() : -1;
    }

    private static List<ResolvedMethodLikeDeclaration> namedBy(MethodReferenceExpr reference) {
        if (reference.getIdentifier().equals("new")) {
            return List.copyOf(reference.getScope().calculateResolvedType()
                    .asReferenceType().getTypeDeclaration().orElseThrow()
                    .getConstructors());
        }
        return List.copyOf(methodsNamedBy(reference));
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
                                && call.resolve().getReturnType().asReferenceType()
                                        .typeParametersValues().isEmpty()))) {
            return receiverMistyped(visible, reachable);
        }
        if (visible instanceof MethodCallExpr || visible instanceof ObjectCreationExpr) {
            return receiverMistyped(visible, reachable) || argumentsMistyped(visible, reachable);
        }
        return false;
    }

    /**
     * 受け手の型が 2 つの範囲で一致し、引数の型が一致するか、違っても overload の候補の絞り込みが
     * 変わらないと分かるかを返す。
     */
    static boolean agreesForChoice(Node visible, Node reachable) {
        Optional<Expression> scope = scopeOf(visible);
        Optional<Expression> other = scopeOf(reachable);
        if (scope.isPresent() && (other.isEmpty() || !agrees(scope.get(), other.get()))) {
            return false;
        }
        List<Expression> arguments = argumentsOf(visible);
        List<Expression> others = argumentsOf(reachable);
        if (arguments.size() != others.size()) {
            return false;
        }
        for (int i = 0; i < arguments.size(); i++) {
            int index = i;
            if (!agrees(arguments.get(i), others.get(i))
                    && !(mistyped(arguments.get(i), others.get(i)) && Boolean.TRUE.equals(attempt(() -> sameChoice(
                            parametersAt(reachable, index), arguments.get(index), others.get(index)))))) {
                return false;
            }
        }
        return true;
    }

    /** 受け手と引数の全ての型が 2 つの範囲で一致すると分かるかを返す。 */
    private static boolean agrees(Node visible, Node reachable) {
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
        // constraint: lambda の本体で overload の選択に関わるのは、戻り値の型だけである。(出典: https://docs.oracle.com/javase/specs/jls/se25/html/jls-15.html#jls-15.27.3)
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
            if (receiverMistyped(node, other) || argumentsChangeCandidates(node, other)) {
                return true;
            }
            if (!argumentsMistyped(node, other)) {
                return false;
            }
        }
        Node consumer = node;
        Node counterpart = other;
        return !Boolean.FALSE.equals(attempt(
                () -> targetTypeMistyped(consumer, counterpart, (MethodReferenceExpr) reachable)));
    }

    /**
     * overload の無い呼び出しで、参照を受ける parameter の型変数を決める受け手か引数が食い違うかを返す。
     * 型変数が無ければ、参照の対象の型はほかの型に左右されない。
     */
    private static boolean targetTypeMistyped(Node visible, Node reachable, MethodReferenceExpr reference) {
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
                return receiverMistyped(visible, reachable)
                        || !keepsReferenceChoice(visible, reachable, reference, consumer, variables);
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
        if (call instanceof ExplicitConstructorInvocationStmt) {
            return 0;
        }
        return candidatesOf(call).stream().map(ScopeAgreement::parameterTypesOf).distinct().count();
    }

    /** 呼び出しの名前と引数の数に合う宣言。 */
    private static List<ResolvedMethodLikeDeclaration> candidatesOf(Node call) {
        int arguments = argumentsOf(call).size();
        List<ResolvedMethodLikeDeclaration> candidates = new ArrayList<>();
        if (call instanceof MethodCallExpr method) {
            ResolvedType scope = method.getScope()
                    .map(expression -> attempt(expression::calculateResolvedType))
                    .orElse(null);
            ResolvedReferenceTypeDeclaration owner = scope != null && scope.isReferenceType()
                    ? scope.asReferenceType().getTypeDeclaration().orElseThrow()
                    : method.resolve().declaringType();
            for (MethodUsage usage : owner.getAllMethods()) {
                ResolvedMethodDeclaration declaration = usage.getDeclaration();
                if (declaration.getName().equals(method.getNameAsString())
                        && accepts(declaration, arguments)
                        && acceptsLambdas(declaration, method.getArguments())) {
                    candidates.add(declaration);
                }
            }
            return candidates;
        }
        ResolvedReferenceTypeDeclaration type = call instanceof ObjectCreationExpr creation
                ? creation.getType().resolve().asReferenceType().getTypeDeclaration().orElseThrow()
                : ((ExplicitConstructorInvocationStmt) call).resolve().declaringType();
        for (ResolvedConstructorDeclaration constructor : type.getConstructors()) {
            if (accepts(constructor, arguments)) {
                candidates.add(constructor);
            }
        }
        return candidates;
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
            // constraint: 文にできる式は、戻り値の無い関数にも渡せる。(出典: https://docs.oracle.com/javase/specs/jls/se25/html/jls-15.html#jls-15.27.3)
            Expression body = statement.getExpression();
            boolean statementExpression = body instanceof MethodCallExpr || body instanceof ObjectCreationExpr
                    || body.isAssignExpr() || body.isUnaryExpr();
            return statementExpression || !function.getReturnType().isVoid();
        }
        return resultsOf(lambda).isEmpty() || !function.getReturnType().isVoid();
    }

    private static boolean accepts(ResolvedMethodLikeDeclaration method, int arguments) {
        int parameters = method.getNumberOfParams();
        return parameters > 0 && method.getLastParam().isVariadic()
                ? arguments >= parameters - 1
                : arguments == parameters;
    }

    private static String parameterTypesOf(ResolvedMethodLikeDeclaration method) {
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
