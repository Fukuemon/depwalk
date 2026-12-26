package com.fukuemon.depwalk.javaanalyzer.analysis.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.Main;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.IncompleteAnalysisException;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory;
import com.fukuemon.depwalk.javaanalyzer.io.ProtocolObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.io.RecordWriter;
import com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest;
import com.fukuemon.depwalk.javaanalyzer.protocol.ErrorRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AnalysisRunner が案内生成時の RuntimeException から元の JAVA_INCOMPLETE_ANALYSIS を守る境界")
class AnalysisRunnerHintFailureTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("案内の生成で RuntimeException が起きても、元の JAVA_INCOMPLETE_ANALYSIS の code、details、metadata が保たれる")
    void runtimeExceptionInHintDiagnoserPreservesOriginalIncompleteAnalysis() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("hint-exception-ws")).toRealPath();
        Path source = workspace.resolve("com/example/App.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package com.example;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);

        Map<String, Object> metadata = Map.of(
                "classpath", List.of(),
                "javaLanguageLevel", List.of("25"));
        AnalysisRequest request = new AnalysisRequest(
                "1",
                "analysisRequest",
                "hint-exception-req",
                workspace.toString(),
                List.of("."),
                "java",
                null,
                null,
                null,
                null,
                metadata);
        AnalysisContextFactory.Result contexts = AnalysisContextFactory.explicitContext(
                workspace, List.of("."), List.of(), metadata);

        ObjectMapper mapper = ProtocolObjectMapper.create();
        try (RecordWriter writer = new RecordWriter(new ByteArrayOutputStream(), mapper)) {
            IncompleteAnalysisException thrown = assertThrows(
                    IncompleteAnalysisException.class,
                    () -> AnalysisRunner.run(
                            request,
                            contexts,
                            writer,
                            false,
                            (root, ctxs, scope, deps, discovered) -> {
                                throw new IllegalStateException("unexpected hint failure");
                            }));

            ErrorRecord record = Main.incompleteAnalysisRecord(thrown);
            assertEquals("JAVA_INCOMPLETE_ANALYSIS", record.code());
            assertEquals(1, record.details().size());
            assertEquals(1L, record.metadata().get("total"));
            assertTrue(record.metadata().containsKey("reasonCounts"));
            assertEquals(1L, record.metadata().get("sootUpUnavailableContexts"));
            assertFalse(record.message().contains("unexpected hint failure"),
                    () -> "hint exception message must not leak: " + record.message());
        }
    }
}
