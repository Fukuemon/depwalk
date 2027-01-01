package com.fukuemon.depwalk.javaanalyzer;

import com.fukuemon.depwalk.javaanalyzer.analysis.AnalysisTestSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("解析の thread の stack")
class AnalysisStackTest {

    @Test
    @DisplayName("文字列を 5000 個つなげた式のファイルと通常のファイルを解析するとき、成功して通常のファイルの線が出る")
    void deepExpressionIsAnalyzedWithOtherFiles(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "a/Deep.java", concatSource(5000));
        AnalysisTestSupport.writeSource(workspace, "a/Normal.java", """
                package a;
                public class Normal {
                    void run() { target(); }
                    void target() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.byType("error"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:a.Normal#run()".equals(e.get("callerMethodId"))
                                && "java:a.Normal#target()".equals(e.get("calleeMethodId"))),
                () -> "expected Normal#run() -> Normal#target(): " + ran.byType("callEdge"));
    }

    @ParameterizedTest(name = "allowIncompleteAnalysis={0}")
    @ValueSource(strings = {"false", "true"})
    @DisplayName("stack が足りないとき、JAVA_STACK_OVERFLOW の error record を 1 件だけ出し、stack trace を出さずに失敗する")
    void stackOverflowProducesSingleErrorRecord(String allowIncomplete, @TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "a/Deep.java", parensSource(20000));
        Map<String, Object> metadata = AnalysisTestSupport.classpathMetadata();
        metadata.put("allowIncompleteAnalysis", List.of(allowIncomplete));
        String request = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of(
                "schemaVersion", "1",
                "recordType", "analysisRequest",
                "requestId", "test-request",
                "workspaceRoot", workspace.toString(),
                "sourceRoots", List.of("."),
                "language", "java",
                "metadata", metadata));
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();

        int exitCode = Main.run(
                new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)), stdout, stderr, 1024 * 1024);

        assertEquals(1, exitCode);
        List<String> lines = stdout.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals(1, lines.size(), () -> "expected only the error record: " + lines);
        Map<String, Object> error = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(lines.get(0), AnalysisTestSupport.JSON_OBJECT);
        assertEquals("error", error.get("recordType"));
        assertEquals("JAVA_STACK_OVERFLOW", error.get("code"));
        assertEquals("the analyzer ran out of stack: an expression or syntax structure is nested too deeply "
                + "for the 1 MB analysis stack (a/Deep.java)", error.get("message"));
        assertEquals("", stderr.toString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("解析の thread で捕まえない Error が起きるとき、同じ Error が呼び出し元の thread に届く")
    void uncaughtErrorReachesTheCallingThread() {
        Error expected = new OutOfMemoryError("simulated");
        InputStream in = new InputStream() {
            @Override
            public int read() throws IOException {
                throw expected;
            }
        };

        Error actual = assertThrows(Error.class,
                () -> Main.run(in, new ByteArrayOutputStream(), new ByteArrayOutputStream()));

        assertSame(expected, actual);
    }

    private static String parensSource(int depth) {
        return "package a;\npublic class Deep {\n  int s() {\n    return "
                + "(".repeat(depth) + "1" + ")".repeat(depth) + ";\n  }\n}\n";
    }

    private static String concatSource(int terms) {
        return "package a;\npublic class Deep {\n  String s() {\n    return "
                + "\"x\" + ".repeat(terms - 1) + "\"x\";\n  }\n}\n";
    }
}
