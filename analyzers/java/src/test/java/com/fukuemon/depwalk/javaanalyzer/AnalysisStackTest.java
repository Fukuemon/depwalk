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
import static org.junit.jupiter.api.Assertions.fail;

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
        String request = request(workspace, metadata);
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
    @DisplayName("call site の一覧づくりで stack が足りないとき、message にそのファイルの相対パスを付ける")
    void stackOverflowInCallSiteInventoryNamesTheFile(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "a/Deep.java", concatSource(5000));
        String request = request(workspace, AnalysisTestSupport.classpathMetadata());

        // constraint: parse が通り一覧づくりで足りなくなる大きさは JVM の実行の形で動くので、小さい方から探す。
        for (long kilobytes = 1024; kilobytes <= 16 * 1024; kilobytes += 128) {
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            Main.run(new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)),
                    stdout, new ByteArrayOutputStream(), kilobytes * 1024);
            String records = stdout.toString(StandardCharsets.UTF_8);
            // この warning は parse の pre-flight が通った後にだけ出る。
            if (records.contains("JAVA_SOOTUP_UNAVAILABLE") && records.contains("JAVA_STACK_OVERFLOW")) {
                assertTrue(records.contains("analysis stack (a/Deep.java)"), records);
                return;
            }
        }
        fail("no stack size overflowed after the parse pre-flight");
    }

    @Test
    @DisplayName("callEdge を出した後に stack が足りないとき、パスを付けず原因を言い切らない message で失敗する")
    void stackOverflowAfterEdgesHasNoPath(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "a/Normal.java", """
                package a;
                public class Normal {
                    void run() { target(); }
                    void target() {}
                }
                """);
        String request = request(workspace, AnalysisTestSupport.classpathMetadata());
        ByteArrayOutputStream stdout = new ByteArrayOutputStream() {
            private boolean thrown;

            @Override
            public void flush() {
                // constraint: record を書き切った後の flush で投げ、続く error record が壊れないようにする。
                if (!thrown && toString(StandardCharsets.UTF_8).contains("callEdge")) {
                    thrown = true;
                    throw new StackOverflowError();
                }
            }
        };

        int exitCode = Main.run(
                new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)), stdout, new ByteArrayOutputStream());

        assertEquals(1, exitCode);
        List<String> lines = stdout.toString(StandardCharsets.UTF_8).lines().toList();
        Map<String, Object> error = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(lines.get(lines.size() - 1), AnalysisTestSupport.JSON_OBJECT);
        assertEquals("JAVA_STACK_OVERFLOW", error.get("code"));
        assertEquals("the analyzer ran out of the 16 MB analysis stack, usually because an expression "
                + "or syntax structure is nested too deeply", error.get("message"));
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

    private static String request(Path workspace, Map<String, Object> metadata) throws IOException {
        return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of(
                "schemaVersion", "1",
                "recordType", "analysisRequest",
                "requestId", "test-request",
                "workspaceRoot", workspace.toString(),
                "sourceRoots", List.of("."),
                "language", "java",
                "metadata", metadata));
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
