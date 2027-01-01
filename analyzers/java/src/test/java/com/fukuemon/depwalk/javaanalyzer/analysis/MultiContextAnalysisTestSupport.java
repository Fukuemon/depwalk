package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.Main;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.IncompleteAnalysisException;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner;
import com.fukuemon.depwalk.javaanalyzer.discovery.model.DepwalkGradleModel;
import com.fukuemon.depwalk.javaanalyzer.discovery.model.DepwalkProjectModel;
import com.fukuemon.depwalk.javaanalyzer.io.ProtocolObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.io.RecordWriter;
import com.fukuemon.depwalk.javaanalyzer.preflight.PreflightValidator;
import com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 依存し合う project の context を複数要する test のための補助。
 * 実際の Gradle と Tooling API を起動せず、メモリの上の偽の build model から
 * {@link AnalysisContextFactory#discoveredContexts} で context を組み立て、{@link AnalysisRunner#run} を動かす。
 * model の取得 (Tooling API、daemon、provider の配布) は範囲の外で、実際の Gradle を使う E2E のテストが確かめる。
 */
public final class MultiContextAnalysisTestSupport {

    private MultiContextAnalysisTestSupport() {
    }

    /**
     * fake model 上の 1 project。path は絶対・実在を要求する
     * ({@code discoveredContexts} の root 検証をそのまま通すため)。
     *
     * @param projectPath Gradle project path (例: {@code :lib})
     * @param projectDirectory workspace 配下の project directory
     * @param sourceDirectories main source root (実在する directory)
     * @param compileClasspath 解決済み compile classpath (依存 project の classes output を含める)
     * @param classesOutputDirectories 自 project の classes output
     * @param projectDependencyPaths compile classpath 上の project 依存 (例: {@code :lib})
     */
    public record Project(
            String projectPath,
            Path projectDirectory,
            List<Path> sourceDirectories,
            List<Path> compileClasspath,
            List<Path> classesOutputDirectories,
            List<String> projectDependencyPaths) implements DepwalkProjectModel {

        @Override
        public String getProjectPath() {
            return projectPath;
        }

        @Override
        public File getProjectDirectory() {
            return projectDirectory.toFile();
        }

        @Override
        public List<File> getMainJavaSourceDirectories() {
            return toFiles(sourceDirectories);
        }

        @Override
        public List<File> getMainCompileClasspath() {
            return toFiles(compileClasspath);
        }

        @Override
        public List<File> getMainClassesOutputDirectories() {
            return toFiles(classesOutputDirectories);
        }

        @Override
        public List<String> getProjectDependencyPaths() {
            return projectDependencyPaths;
        }

        @Override
        public String getSourceLanguageLevel() {
            return "25";
        }

        @Override
        public boolean isPreviewEnabled() {
            return false;
        }

        private static List<File> toFiles(List<Path> paths) {
            return paths.stream().map(Path::toFile).toList();
        }
    }

    private record FakeGradleModel(Path buildRoot, List<Project> projects) implements DepwalkGradleModel {

        @Override
        public File getBuildRootDirectory() {
            return buildRoot.toFile();
        }

        @Override
        public List<? extends DepwalkProjectModel> getProjects() {
            return projects;
        }

        @Override
        public List<String> getExcludedSourceSetNames() {
            return List.of();
        }

        @Override
        public int getExcludedSourceSetCount() {
            return 0;
        }
    }

    /**
     * fake model の discovery 経路で解析を実行する。exit code / record 出力の
     * 契約は {@code Main} の discovery 成功・完全性 gate 失敗経路と同じ形に揃える
     * (成功 0、{@code JAVA_INCOMPLETE_ANALYSIS} は error record + 1)。
     * 返す {@link AnalysisTestSupport.Ran} の第 3 要素は stderr 全文ではなく
     * {@code callSiteSummary} のみ (失敗時は空文字。{@code Main} 経由なら stderr に
     * 加わる MetricsReporter 出力は含まない)。
     *
     * @param workspaceRoot fake build の root (= workspace)
     * @param projects fake model に載せる project (1 件以上)
     * @param metadata request metadata (null 可。discovery 経路のため
     *     {@code javaLanguageLevel} / {@code javaPreview} は指定不可)
     */
    public static AnalysisTestSupport.Ran run(
            Path workspaceRoot, List<Project> projects, Map<String, Object> metadata) throws Exception {
        return run(workspaceRoot, projects, metadata, null);
    }

    /**
     * {@link #run(Path, List, Map)} に、workspace 相対の exclude glob を足した形で解析を実行する。
     *
     * @param exclude request の exclude (null 可)
     */
    public static AnalysisTestSupport.Ran run(
            Path workspaceRoot, List<Project> projects, Map<String, Object> metadata, List<String> exclude)
            throws Exception {
        return run(workspaceRoot, projects, metadata, exclude, JavacCallIndex::buildDefault);
    }

    /**
     * {@link #run(Path, List, Map, List)} の javac の索引の構築を差し替えて解析を実行する。
     *
     * @param javacIndexBuilder context と依存の source root ごとの索引を作る
     */
    public static AnalysisTestSupport.Ran run(
            Path workspaceRoot, List<Project> projects, Map<String, Object> metadata, List<String> exclude,
            JavacCallIndex.Builder javacIndexBuilder)
            throws Exception {
        AnalysisRequest request = new AnalysisRequest(
                "1",
                "analysisRequest",
                "multi-context-test-request",
                workspaceRoot.toAbsolutePath().toString(),
                null,
                "java",
                null,
                exclude,
                null,
                null,
                metadata == null ? new LinkedHashMap<>() : metadata);

        PreflightValidator.Validated validated = PreflightValidator.validate(request);
        AnalysisContextFactory.rejectLanguageMetadataOnDiscovery(request.metadata());
        DepwalkGradleModel model = new FakeGradleModel(workspaceRoot, projects);
        AnalysisContextFactory.Result contexts = AnalysisContextFactory.discoveredContexts(
                workspaceRoot.toRealPath(), model, validated.classpath());

        ObjectMapper mapper = ProtocolObjectMapper.create();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        String summary;
        int exitCode;
        try (RecordWriter writer = new RecordWriter(stdout, mapper)) {
            try {
                AnalysisRunner.RunStats stats =
                        AnalysisRunner.runWithJavacIndexBuilder(
                        request, contexts, writer, validated.allowIncompleteAnalysis(), javacIndexBuilder);
                summary = stats.callSiteSummary();
                exitCode = 0;
            } catch (IncompleteAnalysisException e) {
                writer.write(Main.incompleteAnalysisRecord(e));
                summary = "";
                exitCode = 1;
            }
        }

        List<Map<String, Object>> records = new ArrayList<>();
        for (String line : stdout.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                records.add(mapper.readValue(line, AnalysisTestSupport.JSON_OBJECT));
            }
        }
        return new AnalysisTestSupport.Ran(exitCode, records, summary);
    }
}
