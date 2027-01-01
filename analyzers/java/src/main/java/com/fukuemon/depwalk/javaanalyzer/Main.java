package com.fukuemon.depwalk.javaanalyzer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.IncompleteAnalysisException;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceStackOverflowError;
import com.fukuemon.depwalk.javaanalyzer.discovery.DiscoveryFailure;
import com.fukuemon.depwalk.javaanalyzer.discovery.GradleModelDiscovery;
import com.fukuemon.depwalk.javaanalyzer.discovery.GradleToolingClient;
import com.fukuemon.depwalk.javaanalyzer.discovery.model.DepwalkGradleModel;
import com.fukuemon.depwalk.javaanalyzer.io.MetricsReporter;
import com.fukuemon.depwalk.javaanalyzer.io.MetricsSummary;
import com.fukuemon.depwalk.javaanalyzer.io.ProtocolObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.io.RecordWriter;
import com.fukuemon.depwalk.javaanalyzer.io.RequestReader;
import com.fukuemon.depwalk.javaanalyzer.preflight.AnalyzerFatalException;
import com.fukuemon.depwalk.javaanalyzer.preflight.PreflightValidator;
import com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest;
import com.fukuemon.depwalk.javaanalyzer.protocol.ErrorRecord;
import com.fukuemon.depwalk.javaanalyzer.protocol.ProtocolSchema;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Java Analyzer process の entry point。
 * process contract: stdin から {@code analysisRequest} を 1 件受け取り、
 * stdout へ JSONL record を逐次出力し、stderr へ計測ログを出す。exit code 0 = 成功、非ゼロ = fatal。
 *
 * <p>AST 解析 / 型解決 / {@code methodSymbol} ・ {@code callEdge} の生成は {@link AnalysisRunner} が担う。
 */
public final class Main {

    /** 解析の thread の stack の大きさ。構文木を再帰でたどる処理が、JVM の既定の大きさでは足りないことがある。 */
    private static final long ANALYSIS_STACK_BYTES = 16L * 1024 * 1024;

    private Main() {
    }

    /**
     * process の標準入出力を使って Analyzer を実行し、終了コードを process へ反映する。
     *
     * @param args command-line 引数。現在は使用しない
     */
    public static void main(String[] args) {
        // stdout は Protocol の JSONL 専用のため、RecordWriter には元の標準出力を渡し、
        // System.out は null sink へ差し替えて外部ライブラリの直接出力を防ぐ。
        // System.err は JVM の OutOfMemoryError 出力を残すため差し替えない。
        PrintStream protocolOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8));
        int exitCode = run(System.in, protocolOut, System.err);
        System.exit(exitCode);
    }

    /**
     * テスト容易性のため exit code を返す形にし、{@link System#exit(int)} を呼ばない実行本体。
     * 解析は専用の thread で実行し、その thread で捕まえなかった例外と error は、そのまま呼び出し元へ送出する。
     *
     * @param in analysis request JSON を1件受け取る入力
     * @param out protocol JSONL record の出力先
     * @param err metrics と process-level error の出力先
     * @return 成功なら {@code 0}、fatal error なら非ゼロ
     */
    public static int run(InputStream in, OutputStream out, OutputStream err) {
        return run(in, out, err, ANALYSIS_STACK_BYTES);
    }

    /** test が上限を超える動きを確認するため、解析の thread の stack の大きさを指定して実行する。 */
    static int run(InputStream in, OutputStream out, OutputStream err, long stackBytes) {
        int[] exitCode = new int[1];
        Throwable[] failure = new Throwable[1];
        Thread analysis = new Thread(
                null,
                () -> {
                    try {
                        exitCode[0] = analyze(in, out, err, stackBytes);
                    } catch (Throwable e) {
                        failure[0] = e;
                    }
                },
                "depwalk-analysis",
                stackBytes);
        analysis.start();
        joinUninterruptibly(analysis);
        if (failure[0] != null) {
            // constraint: 呼び出し元の thread で送出し直し、stderr の表示と終了コードを main thread で
            // 起きた場合と同じにする。Core は stderr の OutOfMemoryError を読む。
            Main.<RuntimeException>rethrow(failure[0]);
        }
        return exitCode[0];
    }

    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable e) throws T {
        throw (T) e;
    }

    private static int analyze(InputStream in, OutputStream out, OutputStream err, long stackBytes) {
        Instant start = Instant.now();
        ObjectMapper mapper = ProtocolObjectMapper.create();
        PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8);
        RecordWriter writer = new RecordWriter(out, mapper);

        try {
            AnalysisRequest request;
            try {
                request = new RequestReader(mapper).read(in);
            } catch (IOException e) {
                writer.write(ErrorRecord.of(
                        JavaErrorCode.JAVA_INVALID_REQUEST.code(),
                        "failed to read analysisRequest: " + e.getMessage()));
                return 1;
            }

            PreflightValidator.Validated validated;
            AnalysisContextFactory.Result contexts;
            try {
                validated = PreflightValidator.validate(request);
                contexts = buildContexts(request, validated, errStream);
            } catch (AnalyzerFatalException e) {
                writer.write(ErrorRecord.of(e.errorCode().code(), e.getMessage()));
                return 1;
            } catch (DiscoveryFailure e) {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("reason", e.category().reason());
                metadata.put("phase", e.phase().label());
                writer.write(ErrorRecord.of(
                        JavaErrorCode.JAVA_GRADLE_MODEL_ERROR.code(),
                        e.userMessage(),
                        null,
                        metadata));
                return 1;
            }

            try {
                AnalysisRunner.RunStats stats =
                        AnalysisRunner.run(request, contexts, writer, validated.allowIncompleteAnalysis());
                errStream.println(stats.callSiteSummary());
                Duration elapsed = Duration.between(start, Instant.now());
                MetricsSummary summary = new MetricsSummary(
                        stats.analyzedFileCount(),
                        elapsed.toMillis(),
                        stats.parsePreflightMillis(),
                        stats.contextBuildMillis(),
                        stats.unresolvedCount());
                MetricsReporter.report(errStream, summary);
                return 0;
            } catch (IncompleteAnalysisException e) {
                writer.write(incompleteAnalysisRecord(e));
                return 1;
            } catch (AnalyzerFatalException e) {
                writer.write(ErrorRecord.of(e.errorCode().code(), e.getMessage()));
                return 1;
            } catch (RuntimeException | LinkageError e) {
                // 解析中の未捕捉 RuntimeException と LinkageError (binary 非互換等) を
                // 継続不能な内部エラーとして扱う。他の Error は catch しない。
                return reportInternalError(writer, errStream, e);
            } catch (IOException e) {
                // pre-flight をすり抜けた読み取り失敗 (壊れた classpath jar 等) も RuntimeException と
                // 同様に継続不能な内部エラーとして扱う。record 書き出し自体の失敗は reportInternalError
                // 内で個別に catch し、その場合は stderr のメッセージのみが残る。
                return reportInternalError(writer, errStream, e);
            }
        } catch (IOException e) {
            // record の書き出し自体が失敗した場合 (stdout が壊れている等)。無言で 1 を返さず、
            // stderr へ理由を残す。
            return reportOutputFailure(errStream, e);
        } catch (StackOverflowError e) {
            // constraint: Analyzer の stderr には depwalk の決まった行だけを出すので、stack trace は書かない。
            try {
                writer.write(stackOverflowRecord(e, stackBytes));
            } catch (IOException writeFailure) {
                return reportOutputFailure(errStream, writeFailure);
            }
            return 1;
        } finally {
            try {
                writer.close();
            } catch (IOException ignored) {
                // exit code は上で確定済みのため、close 失敗は握りつぶす。
            }
        }
    }

    /**
     * 明示 {@code sourceRoots} なら synthetic context、省略なら Gradle build model
     * discovery から解析 context を構築する。
     * 明示 root は Tooling API runtime を完全 bypass する。
     */
    private static AnalysisContextFactory.Result buildContexts(
            AnalysisRequest request, PreflightValidator.Validated validated, PrintStream errStream)
            throws AnalyzerFatalException, DiscoveryFailure {
        Path workspaceRoot;
        try {
            // root 検証・相対化と同じ基準にするため real path を使う。
            workspaceRoot = Path.of(request.workspaceRoot()).toRealPath();
        } catch (IOException e) {
            throw new AnalyzerFatalException(
                    JavaErrorCode.JAVA_INVALID_REQUEST,
                    "failed to resolve the real path of analysisRequest.workspaceRoot");
        }
        if (GradleModelDiscovery.isExplicitOverride(request.sourceRoots())) {
            return AnalysisContextFactory.explicitContext(
                    workspaceRoot, request.sourceRoots(), validated.classpath(), request.metadata());
        }
        AnalysisContextFactory.rejectLanguageMetadataOnDiscovery(request.metadata());
        DepwalkGradleModel model = new GradleModelDiscovery(
                new GradleToolingClient(validated.gradleJavaHome()), errStream).discover(workspaceRoot);
        return AnalysisContextFactory.discoveredContexts(workspaceRoot, model, validated.classpath());
    }

    /**
     * 完全性 gate 失敗を protocol の {@code error} record へ写す。exit 契約を
     * 揃えるため、unit test の実行 helper とここで共有する (二重実装の drift 防止)。
     */
    public static ErrorRecord incompleteAnalysisRecord(IncompleteAnalysisException e) {
        return new ErrorRecord(
                ProtocolSchema.VERSION,
                ErrorRecord.RECORD_TYPE,
                JavaErrorCode.JAVA_INCOMPLETE_ANALYSIS.code(),
                e.getMessage(),
                null,
                e.metadata(),
                e.details());
    }

    private static int reportOutputFailure(PrintStream errStream, IOException e) {
        errStream.println("failed to write analyzer output: " + e.getClass().getName() + ": " + e.getMessage());
        return 1;
    }

    private static ErrorRecord stackOverflowRecord(StackOverflowError e, long stackBytes) {
        long megabytes = stackBytes / (1024 * 1024);
        // constraint: file が分からない段では、深い入れ子のほかに型の解決の再帰でも起きうるので、原因を言い切らない。
        String message = e instanceof SourceStackOverflowError source
                ? "the analyzer ran out of stack: an expression or syntax structure is nested too deeply for the "
                        + megabytes + " MB analysis stack (" + source.sourcePath() + ")"
                : "the analyzer ran out of the " + megabytes + " MB analysis stack, usually because an expression "
                        + "or syntax structure is nested too deeply";
        return ErrorRecord.of(JavaErrorCode.JAVA_STACK_OVERFLOW.code(), message);
    }

    private static int reportInternalError(RecordWriter writer, PrintStream errStream, Throwable e) {
        String detail = e.getClass().getName() + ": " + e.getMessage();
        errStream.println("internal error during analysis: " + detail);
        // 内部エラーの triage 用に stack trace を stderr へ出す (Protocol へは出さない)。
        e.printStackTrace(errStream);
        try {
            writer.write(ErrorRecord.of(JavaErrorCode.JAVA_INTERNAL_ERROR.code(), "internal error during analysis: " + detail));
        } catch (IOException ignored) {
            // stdout は既に使えない可能性があり、例外の詳細は stderr に出ている。
        }
        return 1;
    }
}
