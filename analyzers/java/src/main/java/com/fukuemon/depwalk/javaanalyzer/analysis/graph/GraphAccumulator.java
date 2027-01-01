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
    /** {@code @Builder.Default} の field ごとの初期化子の線。登録順が線の出力順になる。 */
    private final Map<DefaultField, DefaultInitializer> defaultInitializers = new LinkedHashMap<>();
    /** 走査中の {@code @Builder.Default} の初期化子。その外では null。 */
    private DefaultInitializer currentDefault;
    /** 呼び出し元からの線を足さず、{@code .class} の constructor から直接つなぐ {@code <init>()}。 */
    private final Set<String> splitInitializerIds = new HashSet<>();
    /** {@code @Builder.Default} の初期化子を実行する builder の method の呼び出し。登録順が線の出力順になる。 */
    private final List<BuildCall> buildCalls = new ArrayList<>();
    /**
     * 呼び出しの有無によらず {@code @Builder.Default} の初期化子の線を出す、builder の method と、生成される
     * {@code <init>()}。key は methodId で、登録順が線の出力順になる。
     */
    private final Map<String, RunnerMethod> runnerMethods = new LinkedHashMap<>();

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

    /**
     * 走査の後に足す呼び出し 1 件。
     *
     * @param defaultInitializer この呼び出しを書いた {@code @Builder.Default} の初期化子。その外では null
     */
    private record InitializerRun(CallSiteId site, SourceLocation callSite, Map<String, Object> metadata,
            MethodSymbol callerSymbol, InitializerCalls collectedBy, DefaultInitializer defaultInitializer) {
    }

    /**
     * builder の method の呼び出し。
     *
     * @param addsCallerEdge 呼び出し元から {@code callee} への線を、通常の経路が出していないか
     */
    private record BuildCall(InitializerRun run, MethodSymbol callee, String ownerBinaryName,
            List<String> fields, boolean addsCallerEdge) {
    }

    private record RunnerMethod(MethodSymbol symbol, String ownerBinaryName, List<String> fields) {
    }

    private record DefaultField(String ownerBinaryName, String field) {
    }

    private record EdgeTemplate(String calleeId, SourceLocation callSite, Map<String, Object> metadata) {
    }

    /**
     * 1 つの {@code @Builder.Default} の初期化子。線は {@code runnerIds} の呼び出し元からだけ出し、
     * {@code representativeId} の分を控えて、ほかの実行元に写す。
     */
    static final class DefaultInitializer {
        private final String representativeId;
        private final Set<String> callerIds;
        private final Set<String> runnerIds;
        private final List<EdgeTemplate> edges = new ArrayList<>();

        private DefaultInitializer(List<String> callerIds, Set<String> runnerIds) {
            this.representativeId = callerIds.getFirst();
            this.callerIds = new HashSet<>(callerIds);
            this.runnerIds = runnerIds;
        }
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
        boolean fromDefault = currentDefault != null && currentDefault.callerIds.contains(callerMethodId);
        if (fromDefault) {
            if (currentDefault.representativeId.equals(callerMethodId)) {
                currentDefault.edges.add(new EdgeTemplate(calleeMethodId, callSite, metadata));
            }
            if (!currentDefault.runnerIds.contains(callerMethodId)) {
                return;
            }
        }
        callersWithEdges.add(new Initializer(callerMethodId, null));
        if (callSite != null) {
            callersWithEdges.add(new Initializer(callerMethodId, callSite.path()));
        }
        edgeSequence++;
        String edgeId = "java-edge-" + edgeSequence;
        CallEdge edge = CallEdge.of(edgeId, callerMethodId, calleeMethodId, callSite, metadata);
        edges.add(edge);
        if (!fromDefault && collecting != null && collecting.representativeId.equals(callerMethodId)) {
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
     * {@code @Builder.Default} の field の初期化子の走査を始める。戻り値を
     * {@link #endDefaultInitializer} に渡して元に戻す。
     *
     * @param callerIds 初期化子の呼び出し元になる constructor。空でないこと
     * @param runnerIds 初期化子を実行する constructor
     */
    DefaultInitializer beginDefaultInitializer(
            String ownerBinaryName, String field, List<String> callerIds, Set<String> runnerIds) {
        DefaultInitializer previous = currentDefault;
        currentDefault = defaultInitializers.computeIfAbsent(
                new DefaultField(ownerBinaryName, field), key -> new DefaultInitializer(callerIds, runnerIds));
        return previous;
    }

    void endDefaultInitializer(DefaultInitializer previous) {
        currentDefault = previous;
    }

    /**
     * 引数のある constructor の呼び出しから {@code initializerId} への線を足さないようにする。
     * 呼び出し側は、この {@code <init>()} の初期化子も {@link #beginInitializerCalls} で控えること。
     */
    void addSplitInitializer(String initializerId) {
        splitInitializerIds.add(initializerId);
    }

    /**
     * builder の method の呼び出しを登録する。線は {@link #linkInitializerRuns} が、{@code fields} の
     * 初期化子に呼び出しがあるときだけ足す。
     */
    void addBuildCall(CallSiteId site, SourceLocation callSite, Map<String, Object> metadata,
            MethodSymbol callerSymbol, MethodSymbol callee, String ownerBinaryName, List<String> fields,
            boolean addsCallerEdge) {
        buildCalls.add(new BuildCall(runOf(site, callSite, metadata, callerSymbol), callee, ownerBinaryName,
                fields, addsCallerEdge));
    }

    /**
     * {@code fields} の初期化子を実行する builder の method か、生成される {@code <init>()} を登録する。
     * {@link #linkInitializerRuns} が、呼び出しの有無によらず、この method から初期化子の呼び出し先への線を足す。
     */
    void addRunnerMethod(MethodSymbol method, String ownerBinaryName, List<String> fields) {
        runnerMethods.putIfAbsent(method.methodId(), new RunnerMethod(method, ownerBinaryName, fields));
    }

    private InitializerRun runOf(CallSiteId site, SourceLocation callSite, Map<String, Object> metadata,
            MethodSymbol callerSymbol) {
        InitializerCalls collectedBy =
                collecting != null && collecting.representativeId.equals(site.callerMethodId()) ? collecting : null;
        DefaultInitializer defaultInitializer =
                currentDefault != null && currentDefault.callerIds.contains(site.callerMethodId())
                        ? currentDefault
                        : null;
        return new InitializerRun(site, callSite, metadata, callerSymbol, collectedBy, defaultInitializer);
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
        initializerRuns.computeIfAbsent(initializer, key -> new ArrayList<>())
                .add(runOf(site, callSite, metadata, callerSymbol));
    }

    /**
     * 登録した呼び出しのうち、初期化子から線が 1 本以上出ているものについて、初期化子の {@code <init>()}
     * への線を足す。同じ呼び出し式が同じ相手に出した線があれば足さない。
     * builder の method の呼び出しには、呼び出し元からの線を足す。{@link #addRunnerMethod} の method からは、
     * {@code @Builder.Default} の初期化子の呼び出し先への線を足す。
     * ソースに constructor があるクラスと、{@link #addSplitInitializer} のクラスの初期化子の線は、
     * {@code .class} にだけある constructor からも出す。
     * すべての file の走査の後に 1 回だけ呼ぶ。
     */
    public void linkInitializerRuns() {
        Set<Initializer> queued = new HashSet<>();
        Deque<Initializer> queue = new ArrayDeque<>();
        for (Initializer initializer : initializerRuns.keySet()) {
            enqueueIfLinkable(initializer, queued, queue);
        }
        linkQueued(queued, queue);
        linkBuildCalls(queued, queue);
        linkClassOnlyConstructors();
        linkDefaultRunners();
        linkRunnerMethods();
    }

    private void linkQueued(Set<Initializer> queued, Deque<Initializer> queue) {
        while (!queue.isEmpty()) {
            Initializer initializer = queue.remove();
            if (splitInitializerIds.contains(initializer.methodId())) {
                continue;
            }
            for (InitializerRun run : initializerRuns.get(initializer)) {
                if (initializerEdges.add(new InitializerEdge(run.site(), initializer.methodId()))) {
                    linkRun(run, initializer.methodId(), queued, queue);
                }
            }
        }
    }

    private void linkRun(
            InitializerRun run, String calleeId, Set<Initializer> queued, Deque<Initializer> queue) {
        if (run.callerSymbol() != null) {
            addNode(run.callerSymbol());
        }
        String callerId = run.site().callerMethodId();
        currentDefault = run.defaultInitializer();
        addEdge(callerId, calleeId, run.callSite(), run.metadata());
        currentDefault = null;
        if (run.collectedBy() != null && run.defaultInitializer() == null) {
            run.collectedBy().edges.add(edges.getLast());
        }
        // constraint: 呼び出し元も初期化子のときは、この線で条件を満たすようになる。
        enqueueIfLinkable(new Initializer(callerId, null), queued, queue);
        enqueueIfLinkable(new Initializer(callerId, run.site().path()), queued, queue);
    }

    /**
     * {@code build()} を別の {@code @Builder.Default} の初期化子に書くと、足した線でその初期化子に
     * 呼び出しが現れるので、足せる呼び出しが無くなるまで繰り返す。
     */
    private void linkBuildCalls(Set<Initializer> queued, Deque<Initializer> queue) {
        List<BuildCall> pending = new ArrayList<>(buildCalls);
        boolean progressed = true;
        while (progressed) {
            List<BuildCall> ready = pending.stream()
                    .filter(call -> runsCalls(call.ownerBinaryName(), call.fields()))
                    .toList();
            progressed = !ready.isEmpty();
            for (BuildCall call : ready) {
                pending.remove(call);
                if (call.addsCallerEdge()) {
                    addNode(call.callee());
                    linkRun(call.run(), call.callee().methodId(), queued, queue);
                }
            }
            linkQueued(queued, queue);
        }
    }

    private boolean runsCalls(String ownerBinaryName, List<String> fields) {
        return fields.stream()
                .map(field -> defaultInitializers.get(new DefaultField(ownerBinaryName, field)))
                .anyMatch(initializer -> initializer != null && !initializer.edges.isEmpty());
    }

    /** {@code .class} にだけある、{@code @Builder.Default} の初期化子を実行する constructor からの線を足す。 */
    private void linkDefaultRunners() {
        for (String constructorId : classOnlyConstructors) {
            for (DefaultInitializer initializer : defaultInitializers.values()) {
                if (initializer.runnerIds.contains(constructorId) && !initializer.callerIds.contains(constructorId)) {
                    addTemplates(constructorId, initializer);
                }
            }
        }
    }

    private void linkRunnerMethods() {
        for (RunnerMethod method : runnerMethods.values()) {
            if (!runsCalls(method.ownerBinaryName(), method.fields())) {
                continue;
            }
            addNode(method.symbol());
            for (String field : method.fields()) {
                DefaultInitializer initializer =
                        defaultInitializers.get(new DefaultField(method.ownerBinaryName(), field));
                if (initializer != null) {
                    addTemplates(method.symbol().methodId(), initializer);
                }
            }
        }
    }

    private void addTemplates(String callerId, DefaultInitializer initializer) {
        for (EdgeTemplate edge : List.copyOf(initializer.edges)) {
            addEdge(callerId, edge.calleeId(), edge.callSite(), edge.metadata());
        }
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
