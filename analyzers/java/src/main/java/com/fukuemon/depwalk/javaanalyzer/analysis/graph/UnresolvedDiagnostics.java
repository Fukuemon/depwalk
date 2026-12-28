package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.JavaDiagnosticCode;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteInventory;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.protocol.Diagnostic;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 解決に失敗した call site / 宣言と、SootUp が使えない解決要求を {@code diagnostic} として積む。
 * 添える診断 metadata は sanitize 済みの安定値だけで構成し、source 本文を含めない。
 */
final class UnresolvedDiagnostics {

    /** 診断 metadata の resolutionPhase 安定値。 */
    static final String PHASE_SOLVER_RESOLVE = "solver-resolve";
    static final String PHASE_BYTECODE_RESCUE = "bytecode-rescue";
    static final String PHASE_SYNTHESIS_STATIC_GUARD = "member-synthesis-static-guard";
    static final String PHASE_CONSTRUCTOR_REFERENCE_SELECTION = "constructor-reference-selection";
    static final String PHASE_GENERATED_MEMBER_GUARD = "generated-member-guard";

    private final GraphAccumulator accumulator;
    private final SourceLocations sourceLocations;

    UnresolvedDiagnostics(GraphAccumulator accumulator, SourceLocations sourceLocations) {
        this.accumulator = accumulator;
        this.sourceLocations = sourceLocations;
    }

    /**
     * primary diagnostic へ添える sanitize 済み診断 4 項目を構築する。
     * 含めるのは安定値だけ: 失敗した解決段階、resolver 例外のクラス名 (message は
     * 含めない)、receiver 式種別 (AST 型名)、receiver 静的型の取得成否。
     *
     * @param phase 失敗した解決段階 ({@code PHASE_*})
     * @param failure resolve 例外。例外を伴わない失敗 (候補選択の曖昧さ等) は null
     * @param scope receiver 式。暗黙 this / receiver を持たない call は null
     * @param implicitReceiverKind scope が null のときの receiver 種別表記。この場合の
     *     receiverTypeResolved は「receiver 式の型取得に失敗していない」ことを表す
     *     固定 true (取得対象の receiver 式が存在しないため、失敗ではない)
     */
    Map<String, Object> metadataOf(
            String phase, Throwable failure, Expression scope, String implicitReceiverKind) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("resolutionPhase", phase);
        if (failure != null) {
            metadata.put("exceptionClass", failure.getClass().getName());
        }
        metadata.put("receiverKind", scope != null ? scope.getClass().getSimpleName() : implicitReceiverKind);
        metadata.put("receiverTypeResolved", scope != null ? receiverTypeResolves(scope) : true);
        return metadata;
    }

    /** receiver 式の静的型を計算できるか (診断 metadata の receiverTypeResolved)。 */
    private static boolean receiverTypeResolves(Expression scope) {
        try {
            return scope.calculateResolvedType().isReferenceType();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
    }

    /**
     * 解決に失敗した call site を {@code diagnostic} として積み、呼び出し側が渡した診断の metadata を付ける。
     * 4 項目を ledger 経由の {@code error.details} (fatal 経路) だけに付けると、
     * {@code metadata.allowIncompleteAnalysis=true} で成功時に残る diagnostic
     * から 4 項目が欠落するため、streaming される diagnostic にも付ける。
     */
    void reportUnresolved(Node callNode, List<String> callerMethodIds, Map<String, Object> metadata) {
        accumulator.incrementUnresolved();
        String relatedMethodId = firstResolvedCallerId(callerMethodIds);
        accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.severity(),
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(),
                // callNode.toString() は JavaParser が再構築した source 断片
                // (literal を含む) であり、diagnostic record に source 本文を
                // 含めない sanitize 制約に違反しうる。安定な AST ノード種別名
                // だけを使い、位置は sourceLocation フィールドに委ねる。
                "failed to resolve " + callNode.getClass().getSimpleName(),
                sourceLocations.sourceLocationOf(callNode),
                relatedMethodId,
                metadata).withOmission(Diagnostic.OMISSION_CALL));
    }

    /**
     * 呼び出し先は解決できたが、呼び出し元の宣言を解決できず edge を出せない call site を積む。
     * 呼び出し先の解決の失敗ではないため、解決段階の metadata は付けない。
     */
    void reportUnresolvedCaller(Node callNode) {
        accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.severity(),
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(),
                "failed to resolve the caller of " + callNode.getClass().getSimpleName(),
                sourceLocations.sourceLocationOf(callNode),
                null,
                null).withOmission(Diagnostic.OMISSION_CALL));
    }

    /**
     * 宣言列挙側 ({@code md.resolve()} / {@code cd.resolve()}) の解決失敗。呼び出し式側の
     * {@link #reportUnresolved} と異なり、宣言そのものが対象のため
     * {@code relatedMethodId} は付けない。その宣言だけ skip する。完全性 gate の判定は ledger 側が担う。
     */
    void reportUnresolvedDeclaration(Node declNode, String message) {
        accumulator.incrementUnresolved();
        accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.severity(),
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(),
                message,
                sourceLocations.sourceLocationOf(declNode),
                null,
                null).withOmission(Diagnostic.OMISSION_DECLARATION));
    }

    /**
     * publishEvent の引数型が解決できずイベント edge を張れなかった advisory 診断。
     * outcome ledger には触れない (call site 自体の分類は通常経路が行う)。
     */
    void reportEventUnresolved(Node callNode, List<String> callerMethodIds) {
        String relatedMethodId = firstResolvedCallerId(callerMethodIds);
        accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_EVENT_UNRESOLVED.severity(),
                JavaDiagnosticCode.JAVA_EVENT_UNRESOLVED.code(),
                "failed to resolve the event argument type of publishEvent",
                sourceLocations.sourceLocationOf(callNode),
                relatedMethodId,
                null));
    }

    /**
     * functional interface の invocation だが callable が静的追跡範囲 (使う位置から見える
     * local / 引数渡し 1 段) の外にあり invocation edge を張れなかった advisory 診断 (info)。
     * 設計上の制約による対象外を表し、outcome ledger には触れない。
     */
    void reportCallableUnresolved(Node callNode, List<String> callerMethodIds) {
        String relatedMethodId = firstResolvedCallerId(callerMethodIds);
        accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_CALLABLE_UNRESOLVED.severity(),
                JavaDiagnosticCode.JAVA_CALLABLE_UNRESOLVED.code(),
                "the invoked callable is outside the static tracking scope",
                sourceLocations.sourceLocationOf(callNode),
                relatedMethodId,
                null));
    }

    void reportSootUnavailable(
            SootUpTypeHierarchyIndex.Resolution resolution,
            String targetType,
            Node callNode,
            List<String> callerMethodIds) {
        String relatedMethodId = firstResolvedCallerId(callerMethodIds);
        accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_SOOTUP_UNAVAILABLE.severity(),
                JavaDiagnosticCode.JAVA_SOOTUP_UNAVAILABLE.code(),
                resolution.unavailableReason(),
                sourceLocations.sourceLocationOf(callNode),
                relatedMethodId,
                Map.of("targetType", targetType)));
    }

    /**
     * 呼び出し元の宣言が解決できなかったときの仮の ID を除き、最初の解決済み caller ID を返す。
     * 解決済みの呼び出し元が 1 つも無ければ null を返し、実在しない ID を diagnostic に載せない。
     */
    private static String firstResolvedCallerId(List<String> callerMethodIds) {
        for (String callerId : callerMethodIds) {
            if (!CallSiteInventory.CallerIdentities.isPlaceholder(callerId)) {
                return callerId;
            }
        }
        return null;
    }
}
