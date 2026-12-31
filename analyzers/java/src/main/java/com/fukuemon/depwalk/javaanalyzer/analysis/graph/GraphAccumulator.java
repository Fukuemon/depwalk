package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.protocol.CallEdge;
import com.fukuemon.depwalk.javaanalyzer.protocol.Diagnostic;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSymbol;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 1 回の解析実行で構築する node / edge / diagnostic の最小限のインメモリ集計。
 * AST 自体 (CompilationUnit) は保持しない (ファイル単位で逐次破棄する)。
 * node は {@code methodId} で重複排除する (宣言列挙と call site 由来の引き上げが同じ node を
 * 指すことがあるため)。
 *
 * <p>first-wins ({@code putIfAbsent}) で情報が失われない根拠: 同一 {@code methodId} の node を生成する
 * 全経路 (宣言列挙 / call site 由来 SCOPE_INTERNAL / synthetic default constructor / lift) は同一内容の
 * {@link MethodSymbol} を生成する。synthetic default constructor は {@code CallGraphBuilder} が宣言型の
 * AST 位置へフォールバックすることで synthetic node と call site 由来 node の内容が一致し、LIFTED node の
 * methodId は subtype 側の名前で構成されるため宣言列挙とは衝突しない。このため後着を捨てても内容は
 * 不変であり、fullGraph streaming で flush 済みの node と後続ファイル由来の同一 methodId が衝突しても
 * 出力の劣化は起きない。
 *
 * <p>1 回の {@link com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner} 実行の中で単一
 * thread から呼び出される前提であり、並行アクセスに対する保護は行わない。
 */
public final class GraphAccumulator {

    private final Map<String, MethodSymbol> nodesByMethodId = new LinkedHashMap<>();
    /** {@code nodesByMethodId} と同じ登録順の node 列 (streaming の進捗を index で追うため)。 */
    private final List<MethodSymbol> nodes = new ArrayList<>();
    private final List<CallEdge> edges = new ArrayList<>();
    private final List<Diagnostic> diagnostics = new ArrayList<>();
    private long edgeSequence = 0;
    private long unresolvedCount = 0;
    /** 線が出ている呼び出し元。名前で引く要素と、線の呼び出し位置の file で引く要素の両方を持つ。 */
    private final Set<Initializer> callersWithEdges = new HashSet<>();
    /** ソースに constructor が無いクラスの、初期化子を置いた {@code <init>()}。 */
    private final Set<Initializer> initializers = new HashSet<>();
    /** 初期化子ごとの、その初期化子を実行する呼び出し。登録順が線の出力順になる。 */
    private final Map<Initializer, List<InitializerRun>> initializerRuns = new LinkedHashMap<>();
    /** 呼び出し式ごとの、{@code <init>()} に出した線。同じ式の同じ相手に線を足さないために持つ。 */
    private final Set<InitializerEdge> initializerEdges = new HashSet<>();
    /** ソースに constructor があるクラスの、初期化子が出した線。key は {@code <init>} の引数より前の部分。 */
    private final Map<String, InitializerCalls> initializerCallsByClass = new HashMap<>();
    /** 走査中の初期化子が出した線の控え先。初期化子の外では null。 */
    private InitializerCalls collecting;
    /** 呼び出し先になった、{@code .class} にだけある constructor。登録順が線の出力順になる。 */
    private final Set<String> classOnlyConstructors = new LinkedHashSet<>();

    /**
     * 1 つのクラスのインスタンス初期化子が出した線。どのソースの constructor からも同じ線が出るので、
     * {@code representativeId} の分だけを持つ。
     */
    static final class InitializerCalls {
        private final String representativeId;
        private final Set<String> sourceConstructorIds;
        private final List<CallEdge> edges = new ArrayList<>();

        private InitializerCalls(List<String> sourceConstructorIds) {
            this.representativeId = sourceConstructorIds.getFirst();
            this.sourceConstructorIds = new HashSet<>(sourceConstructorIds);
        }
    }

    /**
     * 初期化子を置いた {@code <init>()} を区別する値。
     *
     * @param anonymousPath 匿名クラスを宣言した file。匿名クラスの番号は file をまたいで重なるので、
     *     匿名クラスは file でも区別する。名前のあるクラスでは null
     */
    record Initializer(String methodId, String anonymousPath) {
    }

    private record InitializerRun(CallSiteId site, SourceLocation callSite, Map<String, Object> metadata,
            MethodSymbol callerSymbol, InitializerCalls collectedBy) {
    }

    private record InitializerEdge(CallSiteId site, String calleeId) {
    }

    public GraphAccumulator() {
    }

    /** node を追加する。同一 {@code methodId} が既にあれば最初の登録を保持する。 */
    public void addNode(MethodSymbol symbol) {
        if (nodesByMethodId.putIfAbsent(symbol.methodId(), symbol) == null) {
            nodes.add(symbol);
        }
    }

    public boolean hasNode(String methodId) {
        return nodesByMethodId.containsKey(methodId);
    }

    /** 呼び出し関係を追加し、解析実行内で一意な edge ID ({@code java-edge-<連番>}) を採番する。 */
    public void addEdge(String callerMethodId, String calleeMethodId, SourceLocation callSite,
            Map<String, Object> metadata) {
        callersWithEdges.add(new Initializer(callerMethodId, null));
        if (callSite != null) {
            callersWithEdges.add(new Initializer(callerMethodId, callSite.path()));
        }
        edgeSequence++;
        String edgeId = "java-edge-" + edgeSequence;
        CallEdge edge = CallEdge.of(edgeId, callerMethodId, calleeMethodId, callSite, metadata);
        edges.add(edge);
        if (collecting != null && collecting.representativeId.equals(callerMethodId)) {
            collecting.edges.add(edge);
        }
    }

    /**
     * ソースに constructor があるクラスの、インスタンス初期化子の走査を始める。
     * 走査の中の初期化子は入れ子になるので、戻り値を {@link #endInitializerCalls} に渡して元に戻す。
     *
     * @param sourceConstructorIds 初期化子の呼び出し元になる constructor。空でないこと
     */
    InitializerCalls beginInitializerCalls(List<String> sourceConstructorIds) {
        InitializerCalls previous = collecting;
        String first = sourceConstructorIds.getFirst();
        collecting = initializerCallsByClass.computeIfAbsent(
                classOf(first), key -> new InitializerCalls(sourceConstructorIds));
        return previous;
    }

    void endInitializerCalls(InitializerCalls previous) {
        collecting = previous;
    }

    /**
     * 呼び出し先になった、{@code .class} にだけある constructor を登録する。{@code this(...)} で移る
     * constructor も、移った先で初期化子を実行するので、区別せずに登録する。
     */
    void addClassOnlyConstructor(String methodId) {
        classOnlyConstructors.add(methodId);
    }

    private static String classOf(String constructorId) {
        return constructorId.substring(0, constructorId.indexOf('('));
    }

    /** 初期化子を置いた {@code <init>()} を登録する。 */
    void addInitializer(Initializer initializer) {
        initializers.add(initializer);
    }

    /** {@code site} の呼び出し式が、{@code calleeId} の {@code <init>()} への線を出したことを登録する。 */
    void addInitializerEdge(CallSiteId site, String calleeId) {
        initializerEdges.add(new InitializerEdge(site, calleeId));
    }

    /**
     * {@code site} の呼び出し式が {@code initializer} の初期化子を実行することを登録する。
     * 線は {@link #linkInitializerRuns} が足す。
     *
     * @param callerSymbol 線を足すときに一緒に登録する呼び出し元の node。登録済みのときは null
     */
    void addInitializerRun(CallSiteId site, Initializer initializer, SourceLocation callSite,
            Map<String, Object> metadata, MethodSymbol callerSymbol) {
        InitializerCalls collectedBy =
                collecting != null && collecting.representativeId.equals(site.callerMethodId()) ? collecting : null;
        initializerRuns.computeIfAbsent(initializer, key -> new ArrayList<>())
                .add(new InitializerRun(site, callSite, metadata, callerSymbol, collectedBy));
    }

    /**
     * 登録した呼び出しのうち、初期化子から線が 1 本以上出ているものについて、初期化子の {@code <init>()}
     * への線を足す。同じ呼び出し式が同じ相手に出した線があれば足さない。
     * 次に、ソースに constructor があるクラスの初期化子の線を、{@code .class} にだけある constructor からも出す。
     * すべての file の走査の後に 1 回だけ呼ぶ。
     */
    public void linkInitializerRuns() {
        Set<Initializer> queued = new HashSet<>();
        Deque<Initializer> queue = new ArrayDeque<>();
        for (Initializer initializer : initializerRuns.keySet()) {
            enqueueIfLinkable(initializer, queued, queue);
        }
        while (!queue.isEmpty()) {
            Initializer initializer = queue.remove();
            for (InitializerRun run : initializerRuns.get(initializer)) {
                if (!initializerEdges.add(new InitializerEdge(run.site(), initializer.methodId()))) {
                    continue;
                }
                if (run.callerSymbol() != null) {
                    addNode(run.callerSymbol());
                }
                String callerId = run.site().callerMethodId();
                addEdge(callerId, initializer.methodId(), run.callSite(), run.metadata());
                if (run.collectedBy() != null) {
                    run.collectedBy().edges.add(edges.getLast());
                }
                // constraint: 呼び出し元も初期化子のときは、この線で条件を満たすようになる。
                enqueueIfLinkable(new Initializer(callerId, null), queued, queue);
                enqueueIfLinkable(new Initializer(callerId, run.site().path()), queued, queue);
            }
        }
        linkClassOnlyConstructors();
    }

    /** constraint: {@code <init>()} への線も写すので、その線を足した後に呼ぶ。 */
    private void linkClassOnlyConstructors() {
        for (String constructorId : classOnlyConstructors) {
            InitializerCalls calls = initializerCallsByClass.get(classOf(constructorId));
            if (calls == null || calls.sourceConstructorIds.contains(constructorId)) {
                continue;
            }
            for (CallEdge call : calls.edges) {
                addEdge(constructorId, call.calleeMethodId(), call.callSite(), call.metadata());
            }
        }
    }

    private void enqueueIfLinkable(Initializer initializer, Set<Initializer> queued, Deque<Initializer> queue) {
        if (initializers.contains(initializer) && initializerRuns.containsKey(initializer)
                && callersWithEdges.contains(initializer) && queued.add(initializer)) {
            queue.add(initializer);
        }
    }

    /** 継続可能な (解析を中断させない) 診断を追加する。 */
    public void addDiagnostic(Diagnostic diagnostic) {
        diagnostics.add(diagnostic);
    }

    public void incrementUnresolved() {
        unresolvedCount++;
    }

    public long unresolvedCount() {
        return unresolvedCount;
    }

    /** 登録済み node を method ID key の挿入順 map で返す (順序が出力の決定性の一部)。 */
    public Map<String, MethodSymbol> nodesByMethodId() {
        return nodesByMethodId;
    }

    /**
     * 登録済み node を登録順の list で返す。
     *
     * <p>{@link #nodesByMethodId()} の値と同一順序・同一内容で、要素は追加のみされる。
     * 逐次 flush 側は「どこまで書き出したか」を index で保持でき、既出判定に全件走査を要しない。
     */
    public List<MethodSymbol> nodes() {
        return nodes;
    }

    /** 登録済み call edge を挿入順で返す (順序が出力の決定性の一部)。 */
    public List<CallEdge> edges() {
        return edges;
    }

    /** 登録済み diagnostic を挿入順で返す (順序が出力の決定性の一部)。 */
    public List<Diagnostic> diagnostics() {
        return diagnostics;
    }
}
