package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import java.util.ArrayList;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EventListenerIndex;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSymbol;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * publish → listener の candidate edge を生成する (broadcast 意味論)。
 *
 * <p>Spring イベントの突合規則 (publisher 判定・event 型階層の収集・listener 突合・
 * ambiguous 判定・イベント metadata の組み立て) をここへ集約する。graph package に
 * 置くのは、{@link CallGraphBuilder} の内部型 (WalkContext) と edge emit の基盤
 * (edgeCallers / {@link MethodSymbolFactory}) を使うため。
 */
final class EventEdgeEmitter {

    private static final String EVENT_PUBLISHER_TYPE = "org.springframework.context.ApplicationEventPublisher";

    private final GraphAccumulator accumulator;
    private final MethodSymbolFactory methodSymbols;
    private final SourceLocations sourceLocations;
    private final EventListenerIndex eventListenerIndex;
    private final ReachableOwners reachableOwners;
    private final UnresolvedDiagnostics diagnostics;
    private final WideResolution wide;
    private final Supplier<String> currentPath;
    /**
     * edge 出力に使える caller の解決 ({@link CallGraphBuilder} の edgeCallers)。
     * caller 不在時に {@code <clinit>} node を保証する副作用を含む。評価は突合結果の判定より
     * 先に行う (順序を変えると出力の node 集合が変わる)。
     */
    private final BiFunction<MethodCallExpr, CallGraphBuilder.WalkContext, List<String>> edgeCallers;

    EventEdgeEmitter(
            GraphAccumulator accumulator,
            MethodSymbolFactory methodSymbols,
            SourceLocations sourceLocations,
            EventListenerIndex eventListenerIndex,
            ReachableOwners reachableOwners,
            UnresolvedDiagnostics diagnostics,
            WideResolution wide,
            Supplier<String> currentPath,
            BiFunction<MethodCallExpr, CallGraphBuilder.WalkContext, List<String>> edgeCallers) {
        this.accumulator = accumulator;
        this.methodSymbols = methodSymbols;
        this.sourceLocations = sourceLocations;
        this.eventListenerIndex = eventListenerIndex;
        this.reachableOwners = reachableOwners;
        this.diagnostics = diagnostics;
        this.wide = wide;
        this.currentPath = currentPath;
        this.edgeCallers = edgeCallers;
    }

    /**
     * caller は call site の囲みメソッド、callee は引数の静的型とその型階層 (raw 近似)
     * に合致する listener。無条件 listener は複数でも各々 unique とし、実行時条件
     * (条件アノテーション / condition 属性 / transactional phase) を持つ listener と
     * raw 近似が過剰一致しうる listener (型変数・型引数付き param) は ambiguous とする。
     * 突合は candidate 再対応付けと同じく publisher context から到達可能な listener に
     * 限る。receiver が publisher と確認できない場合は対象外 (edge も診断も出さない保守側)。
     */
    void emit(MethodCallExpr mce, CallGraphBuilder.WalkContext ctx) {
        if (!"publishEvent".equals(mce.getNameAsString()) || mce.getArguments().size() != 1) {
            return;
        }
        Expression scope = mce.getScope().orElse(null);
        boolean publisherReceiver = scope != null
                ? isEventPublisher(scope)
                : enclosingTypeIsEventPublisher(ctx.enclosingTypeNode());
        if (!publisherReceiver) {
            return;
        }
        List<String> eventTypes;
        try {
            eventTypes = eventTypesOf(mce.getArgument(0));
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            eventTypes = wide.inReachable(currentPath.get(), mce.getArgument(0),
                    same -> ScopeAgreement.mistyped(mce.getArgument(0), same) ? null : eventTypesOf(same));
        }
        if (eventTypes == null) {
            // outcome ledger の外の advisory 診断。call site 自体の終端は通常経路が分類する。
            diagnostics.reportEventUnresolved(mce, ctx.callerMethodIds());
            return;
        }
        if (eventTypes.isEmpty() || eventListenerIndex.isEmpty()) {
            return;
        }

        Map<String, EventListenerIndex.Listener> matched = new LinkedHashMap<>();
        for (String eventType : eventTypes) {
            for (EventListenerIndex.Listener listener : eventListenerIndex.listenersFor(eventType)) {
                if (reachableOwners.find(listener.declaringType()).isEmpty()) {
                    // candidate 再対応付けと同じ制約: 到達可能 context の外の listener は
                    // 突合しない (合成の fallback node を作らない)。
                    continue;
                }
                matched.putIfAbsent(
                        listener.declaringType() + "#" + listener.methodName()
                                + "(" + String.join(",", listener.parameterTypes()) + ")",
                        listener);
            }
        }
        List<String> callers = edgeCallers.apply(mce, ctx);
        if (matched.isEmpty() || callers.isEmpty()) {
            return;
        }
        SourceLocation callSite = sourceLocations.sourceLocationOf(mce);
        for (EventListenerIndex.Listener listener : matched.values()) {
            MethodSymbol listenerSymbol = methodSymbols.buildCandidateMethodSymbol(
                    new SootUpTypeHierarchyIndex.MethodCandidate(
                            listener.declaringType(), listener.methodName(), listener.parameterTypes()));
            accumulator.addNode(listenerSymbol);
            boolean conditional = !listener.conditionTypes().isEmpty();
            boolean ambiguous = conditional || listener.rawApproximation();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("resolution", ambiguous ? "ambiguous" : "unique");
            metadata.put("provenance", List.of("spring-event"));
            if (conditional) {
                metadata.put("conditional", true);
                metadata.put("conditionTypes", listener.conditionTypes());
            }
            for (String callerId : callers) {
                accumulator.addEdge(callerId, listenerSymbol.methodId(), callSite, metadata);
            }
        }
    }

    /** 解決できた非 reference の引数 (null literal / primitive) はイベントではないので、空を返す。 */
    private List<String> eventTypesOf(Expression argument) {
        ResolvedType type = argument.calculateResolvedType();
        return type.isReferenceType() ? typeAndAncestors(argument, type.asReferenceType()) : List.of();
    }

    /**
     * receiver の静的型が {@code ApplicationEventPublisher} またはその subtype かを判定する。見える範囲で型を
     * 求められないときは、依存をたどった範囲の同じ式で判定する。
     */
    private boolean isEventPublisher(Expression scope) {
        try {
            return isEventPublisherType(scope, scope.calculateResolvedType());
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return Boolean.TRUE.equals(wide.inReachable(currentPath.get(), scope,
                    same -> !ScopeAgreement.mistyped(scope, same)
                            && isEventPublisherType(same, same.calculateResolvedType())));
        }
    }

    /** 暗黙 this receiver: 囲み型が publisher subtype なら対象とする。 */
    private boolean enclosingTypeIsEventPublisher(Node enclosingTypeNode) {
        if (!(enclosingTypeNode instanceof TypeDeclaration<?> td)) {
            return false;
        }
        try {
            for (ResolvedReferenceType ancestor : ancestorsOf(td)) {
                if (EVENT_PUBLISHER_TYPE.equals(ancestor.getQualifiedName())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
    }

    private boolean isEventPublisherType(Expression scope, ResolvedType type) {
        if (!type.isReferenceType()) {
            return false;
        }
        ResolvedReferenceType reference = type.asReferenceType();
        if (EVENT_PUBLISHER_TYPE.equals(reference.getQualifiedName())) {
            return true;
        }
        try {
            for (ResolvedReferenceType ancestor : ancestorsOf(scope, reference)) {
                if (EVENT_PUBLISHER_TYPE.equals(ancestor.getQualifiedName())) {
                    return true;
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
        return false;
    }

    /** 引数の静的型とその型階層の raw binary name 列 (解決できた ancestor のみの best effort)。 */
    private List<String> typeAndAncestors(Expression argument, ResolvedReferenceType reference) {
        Set<String> types = new LinkedHashSet<>();
        types.add(BinaryNames.erasureOf(reference));
        try {
            for (ResolvedReferenceType ancestor : ancestorsOf(argument, reference)) {
                types.add(BinaryNames.erasureOf(ancestor));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(ignored);
            // 部分的にしか解決できない階層は、解決できた prefix だけを保持する (raw 近似)。
        }
        return List.copyOf(types);
    }

    /**
     * {@code expression} の型の親を返す。見える範囲で辿れないときと、依存の project の型を経るときは、
     * 依存をたどった範囲の同じ型で調べる。実行時の候補は、見えない project の親を経ても届くため。
     * どちらでも辿れないときは、見える範囲の例外を投げる。
     */
    private List<ResolvedReferenceType> ancestorsOf(Expression expression, ResolvedReferenceType type) {
        String name = BinaryNames.erasureOf(type);
        Function<ResolvedType, ResolvedReferenceTypeDeclaration> same = resolved ->
                resolved.isReferenceType() && BinaryNames.erasureOf(resolved.asReferenceType()).equals(name)
                        ? resolved.asReferenceType().getTypeDeclaration().orElse(null)
                        : null;
        return ancestorsOf(
                type::getAllAncestors,
                () -> type.getTypeDeclaration().orElseThrow(),
                expression,
                node -> same.apply(node.calculateResolvedType()));
    }

    /** {@link #ancestorsOf(Expression, ResolvedReferenceType)} の型宣言版。 */
    private List<ResolvedReferenceType> ancestorsOf(TypeDeclaration<?> declaration) {
        return ancestorsOf(
                () -> declaration.resolve().getAllAncestors(),
                declaration::resolve,
                declaration,
                node -> node.resolve());
    }

    private <N extends Node> List<ResolvedReferenceType> ancestorsOf(
            Supplier<List<ResolvedReferenceType>> visibleAncestors,
            Supplier<ResolvedReferenceTypeDeclaration> visible,
            N node,
            Function<N, ResolvedReferenceTypeDeclaration> reachable) {
        List<ResolvedReferenceType> found;
        try {
            found = visibleAncestors.get();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            List<ResolvedReferenceType> agreeing = wide.inReachable(currentPath.get(), node, counterpart -> {
                ResolvedReferenceTypeDeclaration declaration = reachable.apply(counterpart);
                return declaration == null ? null : agreeingAncestors(visible.get(), declaration);
            });
            if (agreeing == null) {
                throw e;
            }
            return agreeing;
        }
        if (!readsDependencySource(visible)) {
            return found;
        }
        List<ResolvedReferenceType> merged = wide.inReachable(currentPath.get(), node, counterpart -> {
            ResolvedReferenceTypeDeclaration declaration = reachable.apply(counterpart);
            return declaration == null ? null : wide.ancestorsReadingDependencies(visible.get(), declaration);
        });
        return merged == null ? found : merged;
    }

    private boolean readsDependencySource(Supplier<ResolvedReferenceTypeDeclaration> visible) {
        try {
            return wide.readsDependencySource(visible.get());
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
    }

    private List<ResolvedReferenceType> agreeingAncestors(
            ResolvedReferenceTypeDeclaration visible, ResolvedReferenceTypeDeclaration reachable) {
        // constraint: 依存をたどった範囲でも辿れない親があるときは、例外にして見える範囲の例外を返す。
        reachable.getAllAncestors();
        return wide.ancestorsAgreeingWith(visible, reachable);
    }
}
