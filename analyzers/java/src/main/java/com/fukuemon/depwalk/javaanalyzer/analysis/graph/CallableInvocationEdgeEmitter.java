package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSymbol;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedParameterDeclaration;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * functional interface の SAM を呼ぶ call site から、receiver に入っている callable の実体への edge を足す。
 *
 * <p>receiver の実体は、使う位置から見える local 変数の initializer と、workspace のメソッドの parameter
 * への引数渡し 1 段からだけ決める。実体を決められない SAM の呼び出しは advisory 診断に残す。
 * SAM の呼び出しそのものの解決、宣言型への edge の出力、call site の終端の ledger への記録はしない。
 * それは {@link CallGraphBuilder} が受け持つ。
 */
final class CallableInvocationEdgeEmitter {

    private final GraphAccumulator accumulator;
    private final MethodSymbolFactory methodSymbols;
    private final SourceLocations sourceLocations;
    private final CallablePassIndex callablePassIndex;
    private final ReachableOwners reachableOwners;
    private final UnresolvedDiagnostics diagnostics;
    /** edge 出力に使える caller の解決。caller 不在時に {@code <clinit>} node を保証する副作用を含む。 */
    private final BiFunction<Node, CallGraphBuilder.WalkContext, List<String>> edgeCallers;

    CallableInvocationEdgeEmitter(
            GraphAccumulator accumulator,
            MethodSymbolFactory methodSymbols,
            SourceLocations sourceLocations,
            CallablePassIndex callablePassIndex,
            ReachableOwners reachableOwners,
            UnresolvedDiagnostics diagnostics,
            BiFunction<Node, CallGraphBuilder.WalkContext, List<String>> edgeCallers) {
        this.accumulator = accumulator;
        this.methodSymbols = methodSymbols;
        this.sourceLocations = sourceLocations;
        this.callablePassIndex = callablePassIndex;
        this.reachableOwners = reachableOwners;
        this.diagnostics = diagnostics;
        this.edgeCallers = edgeCallers;
    }

    /**
     * local 変数は、再代入がなく initializer が lambda か method reference のものだけを追う。field を
     * 経由する receiver は追わない。callee は、method reference なら参照先、lambda なら定義した側の
     * 囲みメソッドとし、edge に {@code viaCallableInvocation: true} を付ける。到達可能な context に
     * ない callee へは edge を出さない。
     *
     * @param invoked {@code mce} の解決結果。resolve は呼び出し側が 1 回だけ行い、ここでは
     *     再び resolve しない
     */
    void emit(MethodCallExpr mce, CallGraphBuilder.WalkContext ctx, ResolvedMethodDeclaration invoked) {
        Expression scope = mce.getScope().orElse(null);
        // 無修飾の `stored.run()` と `this.stored.run()` は同じ呼び出しなので、
        // 片方だけ advisory 診断から漏らさない。`this` 以外を挟む多段 scope
        // (`other.field.run()` 等) は receiver の実体を name だけで決められないため
        // 対象にしない。
        NameExpr receiver = null;
        boolean thisQualifiedField = false;
        if (scope instanceof NameExpr nameScope) {
            receiver = nameScope;
        } else if (scope instanceof FieldAccessExpr fieldScope
                && fieldScope.getScope() instanceof ThisExpr) {
            thisQualifiedField = true;
        } else {
            return;
        }
        // SAM invocation として扱うのは functional interface の単一 abstract method の
        // 呼び出しだけ。普通の interface 呼び出し (注入された Spring bean 等) を追跡や
        // 下の advisory 診断へ流さない。合成宣言 (enum の values() 等) は isAbstract()
        // が throw することがあり、その場合は「SAM でない」とみなす。
        try {
            // equals などの Object 再宣言は SAM ではないため、その呼び出し自体も
            // callable invocation として扱わない。
            if (!invoked.isAbstract() || redeclaresObjectMethod(invoked) || !isFunctionalInterfaceSam(invoked)) {
                return;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return;
        }
        emitForSamInvocation(mce, ctx, receiver, thisQualifiedField);
    }

    /** javac 解決経路から SAM 判定結果を受け取って callable invocation edge を出力する。 */
    void emitForJavac(MethodCallExpr mce, CallGraphBuilder.WalkContext ctx, boolean functionalInterfaceSam) {
        if (!functionalInterfaceSam) {
            return;
        }
        Expression scope = mce.getScope().orElse(null);
        if (scope instanceof NameExpr nameScope) {
            emitForSamInvocation(mce, ctx, nameScope, false);
        } else if (scope instanceof FieldAccessExpr fieldScope
                && fieldScope.getScope() instanceof ThisExpr) {
            emitForSamInvocation(mce, ctx, null, true);
        }
    }

    private void emitForSamInvocation(
            MethodCallExpr mce, CallGraphBuilder.WalkContext ctx, NameExpr receiver, boolean thisQualifiedField) {
        List<CallablePassIndex.CallableTarget> callables;
        if (thisQualifiedField) {
            // `this.` 修飾は必ず field を指すので、追跡範囲外として空にする。
            callables = List.of();
        } else {
            Object receiverDecl;
            try {
                receiverDecl = receiver.resolve();
            } catch (RuntimeException | LinkageError | StackOverflowError e) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                return;
            }
            if (receiverDecl instanceof ResolvedParameterDeclaration) {
                callables = callablesForParameter(receiver.getNameAsString(), mce, ctx);
            } else if (receiverDecl
                    instanceof ResolvedFieldDeclaration) {
                callables = List.of();
            } else {
                callables = callablesForLocal(receiver);
            }
        }
        // constructor body の callable は対象外 (symbol の形が method と異なる)。
        // ここで落とすことで first-wins の node 内容不変条件を保つ。
        callables = callables.stream()
                .filter(callable -> !MethodIds.CONSTRUCTOR_TOKEN.equals(callable.methodName()))
                .filter(callable -> reachableOwners.find(callable.declaringType()).isPresent())
                .toList();
        if (callables.isEmpty()) {
            // 追跡できなかった SAM invocation (field 格納・対応付かない parameter・追跡
            // 不能な local) は対称に advisory 診断として可視化し、追跡の穴を観測可能に
            // 保つ。advisory のみで ledger には触れない。
            diagnostics.reportCallableUnresolved(mce, ctx.callerMethodIds());
            return;
        }
        List<String> callers = edgeCallers.apply(mce, ctx);
        if (callers.isEmpty()) {
            return;
        }

        SourceLocation callSite = sourceLocations.sourceLocationOf(mce);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("viaCallableInvocation", true);
        if (ctx.viaLambda()) {
            metadata.put("viaLambda", true);
        }
        LinkedHashSet<String> emitted = new LinkedHashSet<>();
        for (CallablePassIndex.CallableTarget callable : callables) {
            MethodSymbol calleeSymbol = methodSymbols.buildCandidateMethodSymbol(
                    new SootUpTypeHierarchyIndex.MethodCandidate(
                            callable.declaringType(), callable.methodName(), callable.parameterTypes()));
            if (!emitted.add(calleeSymbol.methodId())) {
                continue;
            }
            accumulator.addNode(calleeSymbol);
            for (String callerId : callers) {
                accumulator.addEdge(callerId, calleeSymbol.methodId(), callSite, metadata);
            }
        }
    }

    /**
     * declaring interface が functional interface (抽象メソッドがちょうど 1 個) かを判定する。
     * Object の public method と同 signature の abstract 再宣言 (Comparator の equals 等) は
     * JLS の functional interface 判定と同じく数から除外する。
     */
    private static boolean isFunctionalInterfaceSam(ResolvedMethodDeclaration invoked) {
        try {
            var declaringType = invoked.declaringType();
            if (!declaringType.isInterface()) {
                return false;
            }
            long abstractCount = declaringType.getDeclaredMethods().stream()
                    .filter(method -> method.isAbstract())
                    .filter(method -> !redeclaresObjectMethod(method))
                    .count();
            // 自身の宣言だけで判定する制約: SAM を親から継承した interface (宣言 0 件)
            // は対象外になり、逆に親にも abstract がある非 functional interface を
            // 1 件と数えて対象にしうる。継承まで辿る判定は解決コストが大きいため
            // 採らない。
            return abstractCount == 1;
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
    }

    /** Object の public method (equals(Object) / hashCode() / toString()) と同 signature か。 */
    private static boolean redeclaresObjectMethod(ResolvedMethodDeclaration method) {
        return switch (method.getName()) {
            case "hashCode", "toString" -> method.getNumberOfParams() == 0;
            case "equals" -> method.getNumberOfParams() == 1
                    && "java.lang.Object".equals(BinaryNames.erasureOf(method.getParam(0).getType()));
            default -> false;
        };
    }

    /** 引数渡し 1 段: 囲みメソッドの parameter へ渡された callable を索引から引く。 */
    private List<CallablePassIndex.CallableTarget> callablesForParameter(
            String parameterName, MethodCallExpr mce, CallGraphBuilder.WalkContext ctx) {
        if (callablePassIndex.isEmpty() || ctx.callerMethodIds().size() != 1) {
            return List.of();
        }
        MethodDeclaration enclosing = mce.findAncestor(MethodDeclaration.class).orElse(null);
        if (enclosing == null) {
            return List.of();
        }
        NodeList<Parameter> parameters = enclosing.getParameters();
        for (int i = 0; i < parameters.size(); i++) {
            if (parameters.get(i).getNameAsString().equals(parameterName)) {
                return callablePassIndex.callablesFor(ctx.callerMethodIds().get(0), i);
            }
        }
        return List.of();
    }

    /**
     * 使う位置から見える local の宣言が、lambda か method reference を initializer に直接持つときの実体。
     * callable の実体は呼び出す時点の値で決まるので、再代入のある変数は追跡しない。
     * 再代入を多く見積もっても、実体を決めずに advisory 診断に残すだけで済む。
     */
    private List<CallablePassIndex.CallableTarget> callablesForLocal(NameExpr receiver) {
        VariableDeclarator declarator = LocalDeclarations.visibleAt(receiver, receiver.getNameAsString());
        if (declarator == null || LocalDeclarations.reassigned(declarator)) {
            return List.of();
        }
        Expression initializer = LocalDeclarations.initializerOf(declarator);
        if (initializer == null) {
            return List.of();
        }
        try {
            CallablePassIndex.CallableTarget target = CallablePassIndex.targetOf(initializer);
            return target != null ? List.of(target) : List.<CallablePassIndex.CallableTarget>of();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return List.of();
        }
    }
}
