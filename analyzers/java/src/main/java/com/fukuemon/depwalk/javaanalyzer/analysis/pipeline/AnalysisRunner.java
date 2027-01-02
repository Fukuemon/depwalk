package com.fukuemon.depwalk.javaanalyzer.analysis.pipeline;

import com.github.javaparser.ast.Node;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.fukuemon.depwalk.javaanalyzer.JavaDiagnosticCode;
import com.fukuemon.depwalk.javaanalyzer.JavaErrorCode;
import com.fukuemon.depwalk.javaanalyzer.analysis.attribution.AttributionResolver;
import com.fukuemon.depwalk.javaanalyzer.analysis.augment.BytecodeMemberAstInjector;
import com.fukuemon.depwalk.javaanalyzer.analysis.attribution.LiftExcludePackages;
import com.fukuemon.depwalk.javaanalyzer.analysis.graph.CallGraphBuilder;
import com.fukuemon.depwalk.javaanalyzer.analysis.graph.CallablePassIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.graph.GraphAccumulator;
import com.fukuemon.depwalk.javaanalyzer.analysis.graph.ReachabilityFilter;
import com.fukuemon.depwalk.javaanalyzer.analysis.graph.SourceMethodIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.graph.WideResolution;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.HiddenSources;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteInventory;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.AnalysisGapLedger;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteOutcomeLedger;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.IncompleteAnalysisException;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ProjectBytecodeMemberIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.WorkspaceSourceDeclarationIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.ContextScope;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.ParsePreflight;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceStackOverflowError;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.TypeSolverFactory;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.preflight.AnalyzerFatalException;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EntryPointIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EventListenerIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.SpringDiagnosticEmitter;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.SpringDiIndex;
import com.fukuemon.depwalk.javaanalyzer.io.RecordWriter;
import com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest;
import com.fukuemon.depwalk.javaanalyzer.protocol.CallEdge;
import com.fukuemon.depwalk.javaanalyzer.protocol.Diagnostic;
import com.fukuemon.depwalk.javaanalyzer.protocol.FailureDetail;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSelector;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSymbol;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * 検証済みの解析要求を受け取り、Java の解析から protocol record 出力までをオーケストレーションする。
 *
 * <p>source file の列挙、AST 解析、型解決、Spring DI 索引化、呼び出し先候補の統合、帰属型決定、
 * 到達可能性フィルタ、{@link RecordWriter} への出力を1回の実行として調停する。
 *
 * <p>逐次破棄されるのは AST のみで (ファイル単位で parse し、処理後は参照を手放す)、
 * SymbolSolver の型解決キャッシュと {@link GraphAccumulator} が持つ node / edge / diagnostic は
 * 実行終了まで保持される。したがってモードを問わずグラフ本体はメモリ上に残り、モードによって
 * 変わるのは record を writer へ流す timing である:
 * <ul>
 *   <li>{@code fullGraph} (既定 / {@code reachableFromEntrypoints} かつ entrypoints 空の場合を含む):
 *       ファイル単位の解析が終わるごとに、その時点で新たに確定した node / edge / diagnostic を
 *       即座に {@link RecordWriter} へ flush する。母集合全体の解析完了を待たずに record を逐次出力
 *       できる (node / edge / diagnostic のいずれも登録順 list として追加のみされるため、
 *       出力済み件数を進捗 index として保持し、未出力分だけを書き出す)。</li>
 *   <li>{@code reachableFromEntrypoints} (entrypoints 指定あり): 到達可能性フィルタ
 *       ({@link ReachabilityFilter}) が母集合全体の adjacency を必要とするため、逐次 flush を行わず、
 *       node / edge / diagnostic のいずれも解析完了後に一括で書き出す (node / edge はフィルタ適用後の
 *       もの、diagnostic は {@link GraphAccumulator} に蓄積された全件)。即時 write は fullGraph モード
 *       のみである。</li>
 * </ul>
 */
public final class AnalysisRunner {

    private static final String ANALYSIS_MODE_REACHABLE = "reachableFromEntrypoints";

    private AnalysisRunner() {
    }

    /**
     * 1回の Analyzer 実行で集計した処理件数。
     *
     * @param analyzedFileCount AST 解析と graph 生成を完了した source file 数
     * @param unresolvedCount call edge または DI 候補を解決できなかった件数
     * @param parsePreflightMillis 全 file parse pre-flight の所要時間 (通常解析と分離して計測)
     * @param contextBuildMillis context 別 TypeSolver / parser 構築の所要時間
     *     (段階別計測として通常解析と分離する)
     * @param callSiteSummary call site ledger の総数と終端種別・理由別集計と、call site に属さない欠けの
     *     理由別集計 (stderr 用)
     */
    public record RunStats(
            long analyzedFileCount,
            long unresolvedCount,
            long parsePreflightMillis,
            long contextBuildMillis,
            String callSiteSummary) {
    }

    @FunctionalInterface
    interface HintDiagnoser {
        List<String> diagnose(
                Path workspaceRoot,
                List<SourceSetAnalysisContext> contexts,
                ContextScope.Scope scope,
                Map<String, Set<String>> reachableDependencies,
                boolean discovered);
    }

    /**
     * 解析要求を実行し、method symbol、call edge、diagnostic を writer へ出力する。
     *
     * @param request preflight 検証済みの解析要求 (未検証の要求を渡してはならない)
     * @param allowIncompleteAnalysis true のとき、全救済後も残る primary diagnostic があっても
     *     request を fatal にせず、解決済み graph と診断を公開する
     *     ({@code metadata.allowIncompleteAnalysis} に対応する)
     * @throws IOException source の列挙・読み込みまたは protocol record の出力に失敗した場合
     * @throws AnalyzerFatalException scope の binary name 衝突または parse pre-flight 失敗
     * @throws IncompleteAnalysisException {@code allowIncompleteAnalysis} が false のまま、
     *     全救済後も primary diagnostic として残る in-scope call site か、resolve できない宣言か、
     *     Spring DI の索引を見送った file があった場合 (完全性 gate)
     */
    public static RunStats run(
            AnalysisRequest request,
            AnalysisContextFactory.Result contextResult,
            RecordWriter writer,
            boolean allowIncompleteAnalysis) throws IOException, AnalyzerFatalException, IncompleteAnalysisException {
        return run(
                request,
                contextResult,
                writer,
                allowIncompleteAnalysis,
                IncompleteAnalysisHints::diagnose,
                JavacCallIndex::buildDefault);
    }

    /** テスト用に {@link JavacCallIndex.Builder} を差し替えて解析パイプラインを実行する。 */
    public static RunStats runWithJavacIndexBuilder(
            AnalysisRequest request,
            AnalysisContextFactory.Result contextResult,
            RecordWriter writer,
            boolean allowIncompleteAnalysis,
            JavacCallIndex.Builder javacIndexBuilder)
            throws IOException, AnalyzerFatalException, IncompleteAnalysisException {
        return run(
                request,
                contextResult,
                writer,
                allowIncompleteAnalysis,
                IncompleteAnalysisHints::diagnose,
                javacIndexBuilder);
    }

    static RunStats run(
            AnalysisRequest request,
            AnalysisContextFactory.Result contextResult,
            RecordWriter writer,
            boolean allowIncompleteAnalysis,
            HintDiagnoser hintDiagnoser) throws IOException, AnalyzerFatalException, IncompleteAnalysisException {
        return run(request, contextResult, writer, allowIncompleteAnalysis, hintDiagnoser, JavacCallIndex::buildDefault);
    }

    private static RunStats run(
            AnalysisRequest request,
            AnalysisContextFactory.Result contextResult,
            RecordWriter writer,
            boolean allowIncompleteAnalysis,
            HintDiagnoser hintDiagnoser,
            JavacCallIndex.Builder javacIndexBuilder)
            throws IOException, AnalyzerFatalException, IncompleteAnalysisException {
        // source root は real path で保持されるため、record path / glob の基準も
        // real path の workspaceRoot に揃える (symlink を含む workspace 対策)。
        Path workspaceRoot;
        try {
            workspaceRoot = Path.of(request.workspaceRoot()).toRealPath();
        } catch (IOException e) {
            throw new AnalyzerFatalException(
                    JavaErrorCode.JAVA_INVALID_REQUEST,
                    "failed to resolve the real path of analysisRequest.workspaceRoot");
        }
        List<SourceSetAnalysisContext> contexts = contextResult.contexts();
        ContextScope.Scope scope =
                ContextScope.enumerate(workspaceRoot, contexts, request.include(), request.exclude());

        Map<String, SourceSetAnalysisContext> contextById = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            contextById.put(context.id(), context);
        }
        Map<Path, SourceSetAnalysisContext> contextByFile = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            for (Path file : scope.filesByContext().get(context.id())) {
                contextByFile.put(file, context);
            }
        }

        Map<Path, String> classesOutputOwners = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            for (Path output : context.classesOutputs()) {
                classesOutputOwners.putIfAbsent(output, context.id());
            }
        }

        // Gradle project 依存の推移閉包は context ごとに一度だけ計算し、
        // solver / builder の各段で共有する (同じ結果を再計算しない)。
        // 型の解決は compile classpath の project (visible) に狭める。実行時の候補と bytecode の索引は、
        // 依存をたどった範囲 (reachable) を使う。
        Map<String, Set<String>> reachableDependencies = new LinkedHashMap<>();
        Map<String, Set<String>> visibleDependencies = new LinkedHashMap<>();
        Map<String, HiddenSources> hiddenByContext = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            Set<String> reachable = reachableDependencyIds(context, contextById);
            Set<String> visible = new LinkedHashSet<>(context.dependencyContextIds());
            visible.remove(context.id());
            reachableDependencies.put(context.id(), reachable);
            visibleDependencies.put(context.id(), visible);
            hiddenByContext.put(context.id(), hiddenSources(context, visible, reachable, contextById));
        }

        long contextBuildStart = System.nanoTime();
        BytecodeIndexes bytecodeIndexes =
                buildBytecodeIndexes(contexts, contextById, reachableDependencies, classesOutputOwners);
        Map<String, SootUpTypeHierarchyIndex> sootUpByContext = bytecodeIndexes.sootUpByContext();
        Map<String, ProjectBytecodeMemberIndex> bytecodeIndexByContext = bytecodeIndexes.bytecodeIndexByContext();
        Map<String, List<Path>> projectOutputsByContext = bytecodeIndexes.projectOutputsByContext();
        Map<String, BytecodeMemberAstInjector> injectorByContext = new LinkedHashMap<>();
        Map<String, JavaParser> parserByContext = buildParsers(
                contexts, contextById, visibleDependencies, false, bytecodeIndexByContext, injectorByContext);
        long contextBuildMillis = (System.nanoTime() - contextBuildStart) / 1_000_000;

        // graph record 出力前に全 file の parse を検証する。失敗は request 全体 fatal。
        long preflightMillis =
                ParsePreflight.verify(workspaceRoot, scope.allFiles(), contextByFile, parserByContext);

        // pre-flight 成功後に context 構築時の warning を出力する (fatal 時は 1 件も出さない)。
        for (Diagnostic warning : contextResult.warnings()) {
            writer.write(warning);
        }

        // pre-flight 成功後に context ごとの javac 呼び出し索引を作る。
        // 構築直後に JavacTask / CompilationUnitTree は解放され、軽量な位置→解決マップだけを保持する。
        Map<String, JavacCallIndex> javacIndexByContext = buildJavacIndexes(
                workspaceRoot,
                contexts,
                contextById,
                reachableDependencies,
                scope,
                projectOutputsByContext,
                javacIndexBuilder);
        Map<String, String> visibleJavacFailures = narrowToVisible(
                workspaceRoot, contexts, contextById, visibleDependencies, reachableDependencies, hiddenByContext,
                classesOutputOwners, scope, bytecodeIndexByContext, javacIndexByContext, javacIndexBuilder,
                parserByContext, injectorByContext);

        LiftExcludePackages liftExcludePackages = LiftExcludePackages.fromMetadata(request.metadata());
        AttributionResolver attributionResolver = new AttributionResolver(scope.membership(), liftExcludePackages);

        SpringDiIndex springDiIndex = createSpringDiIndex(contexts, scope);
        EntryPointIndex entryPointIndex = new EntryPointIndex();
        EventListenerIndex eventListenerIndex = new EventListenerIndex();
        CallablePassIndex callablePassIndex = new CallablePassIndex();
        SourceMethodIndex sourceMethodIndex = new SourceMethodIndex(workspaceRoot, entryPointIndex);
        GraphAccumulator accumulator = new GraphAccumulator();
        // resolver とは独立した call-site inventory と source 宣言索引。
        CallSiteInventory inventory = new CallSiteInventory(workspaceRoot);
        WorkspaceSourceDeclarationIndex declIndex = new WorkspaceSourceDeclarationIndex(workspaceRoot);
        CallSiteOutcomeLedger ledger = new CallSiteOutcomeLedger(inventory);
        AnalysisGapLedger gapLedger = new AnalysisGapLedger();

        Map<String, WideResolution> wideByContext = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            if (!scope.filesByContext().get(context.id()).isEmpty()) {
                wideByContext.put(context.id(), wideResolution(
                        workspaceRoot, context, contextById, reachableDependencies,
                        hiddenByContext.get(context.id()), javacIndexByContext.get(context.id()),
                        bytecodeIndexByContext));
            }
        }

        // Spring Bean/注入点と候補 method の source location は compact な first-pass index に落とす。
        // CompilationUnit は各 iteration で破棄し、fullGraph の AST 逐次破棄契約を維持する。
        for (Path file : scope.allFiles()) {
            CompilationUnit unit =
                    parseOrFail(parserByContext.get(contextByFile.get(file).id()), workspaceRoot, file);
            // inventory / 宣言索引の不変条件違反は diagnostic へ降格せず internal fatal のまま伝播させる。
            try {
                inventory.accept(unit);
            } catch (StackOverflowError e) {
                throw new SourceStackOverflowError(ContextScope.workspaceRelative(workspaceRoot, file), e);
            }
            declIndex.accept(unit, contextByFile.get(file).id());
            // アノテーション解決の失敗 (JavaParser 内部の StackOverflowError を含む) は
            // SpringAnnotations.fqn の内部で隔離されるため、この accept は新しい fatal 経路を作らない (try/catch 不要)。
            entryPointIndex.accept(unit);
            // 解決できない listener 宣言は accept 内で索引から漏れる (宣言自身の解決
            // 失敗は second pass の通常診断として現れる)。
            eventListenerIndex.accept(unit);
            WideResolution wide = wideByContext.get(contextByFile.get(file).id());
            String widePath = RelativePaths.toRecordPath(workspaceRoot.relativize(file).toString());
            callablePassIndex.accept(unit, wide, widePath);
            try {
                springDiIndex.accept(unit, reachableScope(wide, widePath));
            } catch (RuntimeException | LinkageError | StackOverflowError e) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                String recordPath = RelativePaths.toRecordPath(workspaceRoot.relativize(file).toString());
                accumulator.incrementUnresolved();
                accumulator.addDiagnostic(Diagnostic.of(
                        JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.severity(),
                        JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(),
                        "failed to index Spring DI metadata (" + e.getClass().getName() + ")",
                        SourceLocation.of(recordPath, 1),
                        null,
                        null).withOmission(Diagnostic.OMISSION_INDEX));
                gapLedger.recordSpringDiIndexFailure(JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(), recordPath, e);
                // Spring DI 索引に失敗した unit は source method 索引も見送る。
                continue;
            }
            // SourceMethodIndex は method 単位で解決失敗を自前で握る (未登録のまま second pass の
            // 診断へ委ねる) ため、Spring DI 索引の catch には含めない。含めると
            // SourceMethodIndex 由来の失敗まで "failed to index Spring DI metadata" として記録される。
            sourceMethodIndex.accept(unit);
        }
        SpringDiIndex.Result springResult = springDiIndex.build();

        SpringDiagnosticEmitter.emit(springResult, workspaceRoot, accumulator);
        for (Map.Entry<String, JavacCallIndex> entry : javacIndexByContext.entrySet()) {
            JavacCallIndex javacIndex = entry.getValue();
            if (!javacIndex.isAvailable()) {
                // JAVA_SOOTUP_UNAVAILABLE と同じ advisory warning とし、omission は付けない。
                accumulator.addDiagnostic(Diagnostic.of(
                        JavaDiagnosticCode.JAVA_JAVAC_UNAVAILABLE.severity(),
                        JavaDiagnosticCode.JAVA_JAVAC_UNAVAILABLE.code(),
                        javacIndex.unavailableReason() + " (context " + entry.getKey() + ")",
                        null,
                        null,
                        null));
            }
        }
        addVisibleJavacFailureDiagnostics(visibleJavacFailures, accumulator);
        addReplacedSourceDiagnostics(javacIndexByContext.values(), workspaceRoot, scope.allFiles(), accumulator);
        Map<String, CallGraphBuilder> builderByContext = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            if (scope.filesByContext().get(context.id()).isEmpty()) {
                continue;
            }
            Set<String> reachable = new LinkedHashSet<>();
            reachable.add(context.id());
            reachable.addAll(reachableDependencies.get(context.id()));
            builderByContext.put(context.id(), new CallGraphBuilder(
                    workspaceRoot,
                    attributionResolver,
                    accumulator,
                    sootUpByContext.get(context.id()),
                    sourceMethodIndex,
                    springResult,
                    ledger,
                    gapLedger,
                    declIndex,
                    bytecodeIndexByContext.get(context.id()),
                    reachable,
                    eventListenerIndex,
                    callablePassIndex,
                    javacIndexByContext.get(context.id()),
                    wideByContext.get(context.id())));
        }

        boolean reachableMode = ANALYSIS_MODE_REACHABLE.equals(request.analysisMode()) && hasEntrypoints(request);

        StreamProgress progress = new StreamProgress();

        long analyzedFileCount = 0;
        for (Path file : scope.allFiles()) {
            SourceSetAnalysisContext context = contextByFile.get(file);
            CompilationUnit cu = parseOrFail(parserByContext.get(context.id()), workspaceRoot, file);
            // 同一 unit 内参照は TypeSolver を経由しないため、walk する AST へ
            // bytecode-only member をここで注入する。first pass (上のループ) は
            // 注入前の AST を parse し直して索引化しており、source 宣言の意味論を
            // 注入で変えない (main parser の構成には injector を入れない)。
            injectorByContext.get(context.id()).inject(cu);
            builderByContext.get(context.id()).process(cu);
            analyzedFileCount++;
            // cu はここでスコープを抜け、以降 GC 対象になる (AST の逐次破棄)。

            if (!reachableMode) {
                flushNewRecords(accumulator, writer, progress);
            }
        }

        // constraint: 呼び出し先のクラスの走査が後になることがあるので、初期化子への線は全 file の走査の後に足す。
        accumulator.linkInitializerRuns();
        if (reachableMode) {
            writeReachableRecords(accumulator, request.entrypoints(), writer);
        } else {
            flushNewRecords(accumulator, writer, progress);
        }

        // 完全性 gate: 全 entry の分類を検査し、primary diagnostic か call site に属さない
        // 欠けが残れば全件 details 付きで request 全体を fatal にする。
        ledger.validateComplete();
        Map<CallSiteId, CallSiteOutcomeLedger.Outcome> primary = ledger.primaryDiagnostics();
        List<AnalysisGapLedger.AnalysisGap> gaps = gapLedger.gaps();
        if ((!primary.isEmpty() || !gaps.isEmpty()) && !allowIncompleteAnalysis) {
            // fatal は先行 warning record を無効化するため、SootUp を利用できず
            // source-only で解析した context 数を upstream cause として error
            // metadata へ自己完結に保持する (bytecode 救済欠如が原因の診断補助)。
            long sootUpUnavailableContexts = contexts.stream()
                    .filter(SourceSetAnalysisContext::sootUpUnavailable)
                    .count();
            IncompleteAnalysisException failure = incompleteAnalysis(primary, gaps, sootUpUnavailableContexts);
            List<String> hints;
            try {
                hints = hintDiagnoser.diagnose(
                        workspaceRoot,
                        contexts,
                        scope,
                        reachableDependencies,
                        request.sourceRoots() == null);
            } catch (RuntimeException ignored) {
                // 失敗後の補助案内で例外が起きても、元の JAVA_INCOMPLETE_ANALYSIS（code、details、
                // metadata）を JAVA_INTERNAL_ERROR へ置き換えない。解析の失敗を diagnostic へ降格する
                // 処理ではなく、元の fatal を案内なしでそのまま送出する。
                hints = List.of();
            }
            throw failure.withHints(hints);
        }
        // allowIncompleteAnalysis=true: primary diagnostic が残っても
        // request を fatal にせず success として完了する。解決済み edge / 明示除外は
        // 通常どおり公開され、残存 primary diagnostic は各 call site の検出時点で
        // 既に streaming 済みの diagnostic record (reportUnresolved 経由) と、
        // callSiteSummary の diagnostic[...] 集計で確認できる。call site に属さない欠けも、
        // 検出時点の diagnostic record と gap[...] 集計で確認できる。graph が部分的で
        // あることを隠さない。

        long totalJavacMismatches = 0;
        long availableJavacContexts = 0;
        long unavailableJavacContexts = 0;
        for (JavacCallIndex index : javacIndexByContext.values()) {
            if (index.isAvailable()) {
                availableJavacContexts++;
                totalJavacMismatches += index.mismatchCount();
            } else {
                unavailableJavacContexts++;
            }
        }
        return new RunStats(
                analyzedFileCount,
                accumulator.unresolvedCount(),
                preflightMillis,
                contextBuildMillis,
                callSiteSummary(
                        ledger, gapLedger, totalJavacMismatches, availableJavacContexts, unavailableJavacContexts));
    }

    /** context 別 bytecode 索引の組 (いずれも key は context id)。 */
    private record BytecodeIndexes(
            Map<String, SootUpTypeHierarchyIndex> sootUpByContext,
            Map<String, ProjectBytecodeMemberIndex> bytecodeIndexByContext,
            Map<String, List<Path>> projectOutputsByContext) {
    }

    /**
     * context ごとの SootUp 型階層索引と project bytecode member 索引を構築する。
     *
     * <p>SootUp index は lazy のため全 context 分を先に用意し、solver の bytecode member 合成と
     * builder の候補解決で同一 instance を共有する。
     * 合成は「呼出元 context の classpath 視点」で行う (依存 project の型も自 context の classpath に
     * 含まれる classes output から引く)。emit 時に declIndex + 到達可能 context の検査で owner を制約する。
     */
    private static BytecodeIndexes buildBytecodeIndexes(
            List<SourceSetAnalysisContext> contexts,
            Map<String, SourceSetAnalysisContext> contextById,
            Map<String, Set<String>> reachableDependencies,
            Map<Path, String> classesOutputOwners) {
        Map<String, SootUpTypeHierarchyIndex> sootUpByContext = new LinkedHashMap<>();
        Map<String, ProjectBytecodeMemberIndex> bytecodeIndexByContext = new LinkedHashMap<>();
        Map<String, List<Path>> projectOutputsByContext = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            // project 所有の classes output (自 context + 依存 project の output) を
            // external jar より先に登録し、同名 class は project bytecode を優先
            // する。member 救済の origin 検証にも同じ一覧を渡す。
            // 依存 project の output は classpath の形に依存せず model の project
            // 依存関係から解決する。classpath との照合だけで決める方法は採らない。
            // 理由は、Gradle model が依存 project を jar として classpath へ返すことがあり、
            // 依存 output が external artifact 扱いになって cross-module 救済が拒否されるため。
            // 登録順 (自 context の output → 依存 project の output → classpath 上の
            // project output) がそのまま SootUp の classpath 優先順になるため、
            // 重複排除しつつ挿入順を保つ set を使う。
            List<Path> projectOutputs = projectOutputs(
                    context, contextById, reachableDependencies.get(context.id()), classesOutputOwners);
            List<String> entries = new ArrayList<>();
            for (Path path : projectOutputs) {
                entries.add(path.toString());
            }
            for (Path path : context.classpath()) {
                if (!classesOutputOwners.containsKey(path)) {
                    entries.add(path.toString());
                }
            }
            SootUpTypeHierarchyIndex index = SootUpTypeHierarchyIndex.fromClasspath(entries);
            sootUpByContext.put(context.id(), index);
            bytecodeIndexByContext.put(context.id(),
                    new ProjectBytecodeMemberIndex(index, projectOutputs));
            projectOutputsByContext.put(context.id(), projectOutputs);
        }
        return new BytecodeIndexes(sootUpByContext, bytecodeIndexByContext, projectOutputsByContext);
    }

    /** 自 context、依存 project、classpath 上の project の classes output を、この順で重複なく返す。 */
    private static List<Path> projectOutputs(
            SourceSetAnalysisContext context,
            Map<String, SourceSetAnalysisContext> contextById,
            Set<String> dependencyIds,
            Map<Path, String> classesOutputOwners) {
        Set<Path> outputs = new LinkedHashSet<>(context.classesOutputs());
        for (String dependencyId : dependencyIds) {
            SourceSetAnalysisContext dependency = contextById.get(dependencyId);
            if (dependency != null) {
                outputs.addAll(dependency.classesOutputs());
            }
        }
        for (Path path : context.classpath()) {
            if (classesOutputOwners.containsKey(path)) {
                outputs.add(path);
            }
        }
        return List.copyOf(outputs);
    }

    private static HiddenSources hiddenSources(
            SourceSetAnalysisContext context,
            Set<String> visible,
            Set<String> reachable,
            Map<String, SourceSetAnalysisContext> contextById) {
        List<Path> hiddenRoots = new ArrayList<>();
        List<Path> visibleRoots = new ArrayList<>(context.sourceRoots());
        List<Path> hiddenOutputs = new ArrayList<>();
        List<Path> visibleOutputs = new ArrayList<>(context.classesOutputs());
        for (String id : reachable) {
            SourceSetAnalysisContext dependency = contextById.get(id);
            if (dependency != null) {
                (visible.contains(id) ? visibleRoots : hiddenRoots).addAll(dependency.sourceRoots());
                (visible.contains(id) ? visibleOutputs : hiddenOutputs).addAll(dependency.classesOutputs());
            }
        }
        return hiddenRoots.isEmpty() ? HiddenSources.NONE : new HiddenSources(hiddenRoots, visibleRoots, hiddenOutputs, visibleOutputs);
    }

    /**
     * 見えない project がある context の javac の索引を、compile classpath の project に狭めた索引を
     * 優先する形に置き換える。javac の索引を使えない context は、parser を依存をたどった範囲に戻し、
     * 狭めないときと同じ結果にする。
     *
     * @return 狭めた索引だけを使えなかった context の id と、その理由
     */
    private static Map<String, String> narrowToVisible(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            Map<String, SourceSetAnalysisContext> contextById,
            Map<String, Set<String>> visibleDependencies,
            Map<String, Set<String>> reachableDependencies,
            Map<String, HiddenSources> hiddenByContext,
            Map<Path, String> classesOutputOwners,
            ContextScope.Scope scope,
            Map<String, ProjectBytecodeMemberIndex> bytecodeIndexByContext,
            Map<String, JavacCallIndex> javacIndexByContext,
            JavacCallIndex.Builder javacIndexBuilder,
            Map<String, JavaParser> parserByContext,
            Map<String, BytecodeMemberAstInjector> injectorByContext) throws IOException {
        List<SourceSetAnalysisContext> narrowed = new ArrayList<>();
        List<SourceSetAnalysisContext> widened = new ArrayList<>();
        for (SourceSetAnalysisContext context : contexts) {
            if (hiddenByContext.get(context.id()).isEmpty()) {
                continue;
            }
            JavacCallIndex index = javacIndexByContext.get(context.id());
            if (index != null && index.isAvailable()) {
                narrowed.add(context);
            } else if (index != null) {
                widened.add(context);
            }
        }
        Map<String, String> visibleFailures = new LinkedHashMap<>();
        if (!narrowed.isEmpty()) {
            Map<String, List<Path>> visibleOutputs = new LinkedHashMap<>();
            for (SourceSetAnalysisContext context : narrowed) {
                visibleOutputs.put(context.id(), projectOutputs(
                        context, contextById, visibleDependencies.get(context.id()), classesOutputOwners));
            }
            Map<String, JavacCallIndex> visibleIndexes = buildJavacIndexes(
                    workspaceRoot, narrowed, contextById, visibleDependencies, scope, visibleOutputs,
                    javacIndexBuilder);
            visibleIndexes.forEach((id, visible) -> {
                if (!visible.isAvailable()) {
                    visibleFailures.put(id, visible.unavailableReason());
                }
                javacIndexByContext.put(
                        id, JavacCallIndex.merged(visible, javacIndexByContext.get(id), hiddenByContext.get(id)));
            });
        }
        for (SourceSetAnalysisContext context : widened) {
            parserByContext.putAll(buildParsers(
                    List.of(context), contextById, reachableDependencies, false, bytecodeIndexByContext, injectorByContext));
        }
        return visibleFailures;
    }

    /** compile classpath に狭めた javac の索引だけを使えなかった context を warning にする。 */
    private static void addVisibleJavacFailureDiagnostics(
            Map<String, String> failures, GraphAccumulator accumulator) {
        failures.forEach((contextId, reason) -> accumulator.addDiagnostic(Diagnostic.of(
                JavaDiagnosticCode.JAVA_JAVAC_UNAVAILABLE.severity(),
                JavaDiagnosticCode.JAVA_JAVAC_UNAVAILABLE.code(),
                "the javac call index limited to the compile classpath is unavailable; only the index following"
                        + " project dependencies is used, without targets in projects outside the compile classpath: "
                        + reason + " (context " + contextId + ")",
                null,
                null,
                null)));
    }

    private static SpringDiIndex.ReachableScope reachableScope(WideResolution wide, String path) {
        return new SpringDiIndex.ReachableScope() {
            @Override
            public Node counterpart(Node node) {
                return wide.counterpartOf(path, node);
            }

            @Override
            public boolean readsDependencySource(ResolvedReferenceTypeDeclaration visible) {
                return wide.readsDependencySource(visible);
            }

            @Override
            public List<ResolvedReferenceType> ancestors(
                    ResolvedReferenceTypeDeclaration visible, ResolvedReferenceTypeDeclaration reachable) {
                return wide.ancestorsReadingDependencies(visible, reachable);
            }
        };
    }

    /** 狭めた parser が解決できない呼び出しの解決し直し。parser は、使うときに初めて作る。 */
    private static WideResolution wideResolution(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            Map<String, SourceSetAnalysisContext> contextById,
            Map<String, Set<String>> reachableDependencies,
            HiddenSources hidden,
            JavacCallIndex javacIndex,
            Map<String, ProjectBytecodeMemberIndex> bytecodeIndexByContext) {
        if (hidden.isEmpty() || !javacIndex.isAvailable()) {
            return WideResolution.NONE;
        }
        return new WideResolution(workspaceRoot, hidden, context.sourceRoots(), () -> {
            Map<String, BytecodeMemberAstInjector> injectors = new LinkedHashMap<>();
            try {
                // constraint: 依存をたどった範囲の javac は、見えない project の .class を同じ package の型として読む。
                //   parser にも読ませないと、受け手と引数の名前が、javac と違う型に結び付く。
                Map<String, JavaParser> parsers = buildParsers(
                        List.of(context), contextById, reachableDependencies, true, bytecodeIndexByContext, injectors);
                return new WideResolution.WideParser(parsers.get(context.id()), injectors.get(context.id()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static Map<String, JavacCallIndex> buildJavacIndexes(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            Map<String, SourceSetAnalysisContext> contextById,
            Map<String, Set<String>> reachableDependencies,
            ContextScope.Scope scope,
            Map<String, List<Path>> projectOutputsByContext,
            JavacCallIndex.Builder javacIndexBuilder) {
        Map<String, JavacCallIndex> result = new LinkedHashMap<>();
        Map<Path, List<Path>> analysisPathsByReal = JavacCallIndex.pathsByReal(scope.allFiles());
        for (SourceSetAnalysisContext context : contexts) {
            List<Path> files = scope.filesByContext().get(context.id());
            if (files.isEmpty()) {
                continue;
            }
            List<Path> dependencySourceRoots = new ArrayList<>();
            for (String dependencyId : reachableDependencies.get(context.id())) {
                SourceSetAnalysisContext dependency = contextById.get(dependencyId);
                if (dependency != null) {
                    dependencySourceRoots.addAll(dependency.sourceRoots());
                }
            }
            JavacCallIndex index = javacIndexBuilder.build(
                    workspaceRoot,
                    context,
                    files,
                    analysisPathsByReal,
                    List.copyOf(dependencySourceRoots),
                    relocatedSourceRoots(context, contextById),
                    projectOutputsByContext.getOrDefault(context.id(), List.of()));
            result.put(context.id(), index);
        }
        return result;
    }

    /**
     * UTF-8 として読めず置き換えて読んだファイルごとに、diagnostic を 1 件、path の順に足す。
     * 複数の context が同じ実体を読んでも 1 件にする。
     */
    private static void addReplacedSourceDiagnostics(
            Collection<JavacCallIndex> indexes,
            Path workspaceRoot,
            List<Path> analyzedFiles,
            GraphAccumulator accumulator) {
        Map<Path, Set<Path>> observedByReal = new HashMap<>();
        for (JavacCallIndex index : indexes) {
            index.replacedSources().forEach((real, observed) ->
                    observedByReal.computeIfAbsent(real, key -> new HashSet<>()).addAll(observed));
        }
        Map<Path, List<Path>> analyzedByReal = JavacCallIndex.pathsByReal(analyzedFiles);
        Set<String> recordPaths = new TreeSet<>();
        observedByReal.forEach((real, observed) -> {
            // constraint: symlink の実体は workspace の外にあることがあり、Core は .. を含む path を拒否する。
            // 解析の対象のファイルは、ほかの診断と同じく解析の対象の path で示す。
            Collection<Path> candidates = analyzedByReal.containsKey(real) ? analyzedByReal.get(real) : observed;
            candidates.stream()
                    .filter(path -> path.startsWith(workspaceRoot))
                    .map(path -> RelativePaths.toRecordPath(workspaceRoot.relativize(path).toString()))
                    .sorted()
                    .findFirst()
                    .ifPresent(recordPaths::add);
        });
        for (String recordPath : recordPaths) {
            accumulator.addDiagnostic(Diagnostic.of(
                    JavaDiagnosticCode.JAVA_SOURCE_NOT_UTF8.severity(),
                    JavaDiagnosticCode.JAVA_SOURCE_NOT_UTF8.code(),
                    "read a source file that is not valid UTF-8 by replacing the invalid bytes with U+FFFD: "
                            + recordPath,
                    SourceLocation.of(recordPath, 1),
                    null,
                    null));
        }
    }

    /**
     * 型の名前と違うファイルにある型を調べる source root を返す。
     * context 自身と compile classpath で見える依存のうち、classes output が無いもの。
     */
    private static List<Path> relocatedSourceRoots(
            SourceSetAnalysisContext context, Map<String, SourceSetAnalysisContext> contextById) {
        return Stream.concat(
                        Stream.of(context),
                        context.dependencyContextIds().stream().map(contextById::get).filter(Objects::nonNull))
                // constraint: ビルド済みの context で .class が無い型は、build がコンパイルしないファイルのことがある。
                .filter(candidate -> candidate.classesOutputs().isEmpty())
                .flatMap(candidate -> candidate.sourceRoots().stream())
                .toList();
    }

    /**
     * context ごとの parser (TypeSolver 付き) を構築する。
     *
     * <p>solver には自 root、Gradle project 依存で到達可能な context の root、自 context の外部 entry
     * だけを登録し、非依存 module や異なる依存 version を混在させない。
     *
     * @throws IOException solver 用の source root / classpath entry を読み取れなかった場合
     */
    private static Map<String, JavaParser> buildParsers(
            List<SourceSetAnalysisContext> contexts,
            Map<String, SourceSetAnalysisContext> contextById,
            Map<String, Set<String>> reachableDependencies,
            boolean readDependencyOutputs,
            Map<String, ProjectBytecodeMemberIndex> bytecodeIndexByContext,
            Map<String, BytecodeMemberAstInjector> injectorByContext) throws IOException {
        Map<String, JavaParser> parserByContext = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            List<Path> solverRoots = new ArrayList<>(context.sourceRoots());
            List<Path> outputs = new ArrayList<>(context.classesOutputs());
            for (String dependencyId : reachableDependencies.get(context.id())) {
                SourceSetAnalysisContext dependency = contextById.get(dependencyId);
                if (dependency != null) {
                    solverRoots.addAll(dependency.sourceRoots());
                    if (readDependencyOutputs) {
                        outputs.addAll(dependency.classesOutputs());
                    }
                }
            }
            List<Path> solverEntries = new ArrayList<>(context.classpath());
            for (Path output : outputs) {
                if (!solverEntries.contains(output)) {
                    solverEntries.add(output);
                }
            }
            BytecodeMemberAstInjector injector =
                    new BytecodeMemberAstInjector(bytecodeIndexByContext.get(context.id()));
            CombinedTypeSolver typeSolver = TypeSolverFactory.createForRoots(
                    solverRoots, solverEntries, context.languageLevel(),
                    bytecodeIndexByContext.get(context.id()), injector);
            ParserConfiguration config = new ParserConfiguration()
                    .setSymbolResolver(new JavaSymbolSolver(typeSolver))
                    .setLanguageLevel(context.languageLevel());
            parserByContext.put(context.id(), new JavaParser(config));
            injectorByContext.put(context.id(), injector);
        }
        return parserByContext;
    }

    /**
     * 全 context の entry を統合した Spring DI 索引を作る。
     *
     * <p>SootUp index は context ごとに分離するが、
     * Spring DI の Bean 母集合は request 全体の意味論 (module 間 DI 解決が成功条件) のため、DI 索引だけは
     * 全 context の entry を統合した index を使う。union は file を持つ context の entry だけで構成する。
     */
    private static SpringDiIndex createSpringDiIndex(
            List<SourceSetAnalysisContext> contexts, ContextScope.Scope scope) {
        Set<String> unionEntries = new LinkedHashSet<>();
        for (SourceSetAnalysisContext context : contexts) {
            if (scope.filesByContext().get(context.id()).isEmpty()) {
                continue;
            }
            for (Path path : context.classpath()) {
                unionEntries.add(path.toString());
            }
            for (Path path : context.classesOutputs()) {
                unionEntries.add(path.toString());
            }
        }
        return SpringDiIndex.create(SootUpTypeHierarchyIndex.fromClasspath(List.copyOf(unionEntries)));
    }

    /**
     * pre-flight 済み source file を parse する。
     * 失敗はここへ到達しない前提のため internal error として送出する。
     */
    private static CompilationUnit parseOrFail(JavaParser parser, Path workspaceRoot, Path file) {
        ParseResult<CompilationUnit> result;
        try {
            result = parser.parse(file);
        } catch (IOException | ParseProblemException e) {
            throw new IllegalStateException("file failed to parse after a successful pre-flight: " + file, e);
        } catch (StackOverflowError e) {
            throw new SourceStackOverflowError(ContextScope.workspaceRelative(workspaceRoot, file), e);
        }
        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            throw new IllegalStateException("file failed to parse after a successful pre-flight: " + file);
        }
        return result.getResult().get();
    }

    /** fullGraph (streaming) で writer へ書き出した node / edge / diagnostic の件数。 */
    private static final class StreamProgress {
        private int nodes;
        private int edges;
        private int diagnostics;
    }

    /**
     * 前回 flush 以降に {@link GraphAccumulator} へ追加された record だけを writer へ書き出す。
     * node / edge / diagnostic はいずれも追加のみの登録順 list のため、進捗を index で保持できる。
     */
    private static void flushNewRecords(
            GraphAccumulator accumulator, RecordWriter writer, StreamProgress progress) throws IOException {
        List<MethodSymbol> allNodes = accumulator.nodes();
        for (int i = progress.nodes; i < allNodes.size(); i++) {
            writer.write(allNodes.get(i));
        }
        progress.nodes = allNodes.size();

        List<CallEdge> allEdges = accumulator.edges();
        for (int i = progress.edges; i < allEdges.size(); i++) {
            writer.write(allEdges.get(i));
        }
        progress.edges = allEdges.size();

        List<Diagnostic> allDiagnostics = accumulator.diagnostics();
        for (int i = progress.diagnostics; i < allDiagnostics.size(); i++) {
            writer.write(allDiagnostics.get(i));
        }
        progress.diagnostics = allDiagnostics.size();
    }

    /**
     * reachableFromEntrypoints モードの一括出力。到達可能性フィルタを適用した node / edge と、
     * 蓄積された全 diagnostic (未一致 selector の診断を含む) を書き出す。
     */
    private static void writeReachableRecords(
            GraphAccumulator accumulator, List<MethodSelector> entrypoints, RecordWriter writer) throws IOException {
        ReachabilityFilter.Result filtered = ReachabilityFilter.apply(accumulator, entrypoints);
        for (String unmatched : filtered.unmatchedSelectors()) {
            writer.write(Diagnostic.of(
                    JavaDiagnosticCode.JAVA_ENTRYPOINT_NOT_FOUND.severity(),
                    JavaDiagnosticCode.JAVA_ENTRYPOINT_NOT_FOUND.code(),
                    "no method found for entrypoint selector: " + unmatched,
                    null,
                    null,
                    null));
        }
        for (MethodSymbol node : filtered.nodes()) {
            writer.write(node);
        }
        for (CallEdge edge : filtered.edges()) {
            writer.write(edge);
        }
        for (Diagnostic diagnostic : accumulator.diagnostics()) {
            writer.write(diagnostic);
        }
    }

    private static IncompleteAnalysisException incompleteAnalysis(
            Map<CallSiteId, CallSiteOutcomeLedger.Outcome> primary,
            List<AnalysisGapLedger.AnalysisGap> gaps,
            long sootUpUnavailableContexts) {
        List<FailureDetail> details = new ArrayList<>();
        Map<String, Long> reasonCounts = new TreeMap<>();
        for (Map.Entry<CallSiteId, CallSiteOutcomeLedger.Outcome> entry : primary.entrySet()) {
            CallSiteId id = entry.getKey();
            CallSiteOutcomeLedger.Outcome outcome = entry.getValue();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("callKind", id.callKind().label());
            metadata.put("reason", outcome.reason());
            if (outcome.target() != null) {
                metadata.put("target", outcome.target());
            }
            if (outcome.candidates() != null && !outcome.candidates().isEmpty()) {
                metadata.put("candidates", outcome.candidates());
            }
            // primary diagnostic として終端した call だけが、sanitize 済み
            // 診断項目 (resolutionPhase / exceptionClass / receiverKind /
            // receiverTypeResolved) を details へ載せる。
            if (outcome.diagnosticMetadata() != null) {
                metadata.putAll(outcome.diagnosticMetadata());
            }
            details.add(new FailureDetail(
                    outcome.code(),
                    outcome.reason(),
                    SourceLocation.of(id.path(), id.beginLine()),
                    metadata));
            reasonCounts.merge(outcome.code() + ":" + outcome.reason(), 1L, Long::sum);
        }
        for (AnalysisGapLedger.AnalysisGap gap : gaps) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("reason", gap.reason());
            if (gap.target() != null) {
                metadata.put("target", gap.target());
            }
            metadata.putAll(gap.metadata());
            details.add(new FailureDetail(gap.code(), gap.reason(), gap.sourceLocation(), metadata));
            reasonCounts.merge(gap.code() + ":" + gap.reason(), 1L, Long::sum);
        }
        Map<String, Object> topMetadata = new LinkedHashMap<>();
        topMetadata.put("total", (long) details.size());
        topMetadata.put("reasonCounts", reasonCounts);
        if (sootUpUnavailableContexts > 0) {
            topMetadata.put("sootUpUnavailableContexts", sootUpUnavailableContexts);
        }
        return new IncompleteAnalysisException(incompleteMessage(primary.keySet(), gaps.size()), details, topMetadata);
    }

    /**
     * 失敗の案内の文。件数は箇所の数で、呼び出し元ごとに分かれる call site は 1 件にする。
     * そのため {@code details} の件数より少ないことがある。
     */
    private static String incompleteMessage(Set<CallSiteId> callSites, int gapCount) {
        long callPlaces = callSites.stream()
                .map(id -> new CallSiteId(id.path(), id.beginLine(), id.beginColumn(), id.endLine(), id.endColumn(),
                        id.callKind(), ""))
                .distinct()
                .count();
        String found;
        if (gapCount == 0) {
            found = callPlaces == 1
                    ? "failed to resolve 1 call."
                    : "failed to resolve " + callPlaces + " calls.";
        } else {
            long places = callPlaces + gapCount;
            found = places == 1
                    ? "failed to analyze 1 location."
                    : "failed to analyze " + places + " locations.";
        }
        return found + " Pass --analyzer-meta allowIncompleteAnalysis=true to output a result with omissions.";
    }

    /** call site の集計の後ろに、call site に属さない欠け ({@code gap[...]}) と javac 位置不一致件数を続ける。 */
    private static String callSiteSummary(
            CallSiteOutcomeLedger ledger,
            AnalysisGapLedger gapLedger,
            long javacMismatchCount,
            long availableJavacContexts,
            long unavailableJavacContexts) {
        StringBuilder summary = new StringBuilder(ledger.summary());
        String gapSummary = gapLedger.summary();
        if (!gapSummary.isEmpty()) {
            summary.append(' ').append(gapSummary);
        }
        if (availableJavacContexts == 0 && unavailableJavacContexts > 0) {
            summary.append(" javacMismatch=unavailable");
        } else {
            summary.append(" javacMismatch=").append(javacMismatchCount);
            if (unavailableJavacContexts > 0) {
                summary.append(" javacUnavailableContexts=").append(unavailableJavacContexts);
            }
        }
        return summary.toString();
    }

    private static boolean hasEntrypoints(AnalysisRequest request) {
        return request.entrypoints() != null && !request.entrypoints().isEmpty();
    }

    /** Gradle project 依存で推移的に到達可能な context id を返す (自身は含めない)。 */
    private static Set<String> reachableDependencyIds(
            SourceSetAnalysisContext context, Map<String, SourceSetAnalysisContext> contextById) {
        Set<String> reachable = new LinkedHashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>(context.dependencyContextIds());
        while (!queue.isEmpty()) {
            String id = queue.poll();
            if (id.equals(context.id()) || !reachable.add(id)) {
                continue;
            }
            SourceSetAnalysisContext dependency = contextById.get(id);
            if (dependency != null) {
                queue.addAll(dependency.dependencyContextIds());
            }
        }
        return reachable;
    }
}
