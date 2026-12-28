package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 実 jar (shadowJar) を子 process で起動し、{@code jdk.compiler} の有無ごとの解析結果を検証する。 */
@DisplayName("jdk.compiler の有無と解析の継続")
class MissingJdkCompilerTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("jdk.compiler が無い実行環境では、JAVA_JAVAC_UNAVAILABLE の warning を出し、JavaParser の解決で線を出して正常終了する")
    void withoutJdkCompilerContinuesWithWarning() throws Exception {
        Run run = analyze("--limit-modules", "java.se,jdk.unsupported,jdk.zipfs");

        assertEquals(0, run.exit(), () -> run.stderr() + run.records());
        assertRunToHitEdge(run);
        List<Map<String, Object>> warnings = javacWarnings(run);
        assertEquals(1, warnings.size(), () -> run.records().toString());
        assertEquals("warning", warnings.get(0).get("severity"));
        assertNull(warnings.get(0).get("omission"));
        assertTrue(((String) warnings.get(0).get("message")).contains("jdk.compiler"), () -> warnings.toString());
        assertTrue(run.stderr().contains("javacMismatch=unavailable"), run::stderr);
    }

    @Test
    @DisplayName("jdk.compiler がある実行環境では、warning を出さず javac の索引を使う")
    void withJdkCompilerUsesJavacIndex() throws Exception {
        Run run = analyze();

        assertEquals(0, run.exit(), () -> run.stderr() + run.records());
        assertRunToHitEdge(run);
        assertEquals(List.of(), javacWarnings(run));
        assertTrue(run.stderr().contains("javacMismatch=0"), run::stderr);
    }

    private record Run(int exit, List<Map<String, Object>> records, String stderr) {
    }

    private static void assertRunToHitEdge(Run run) {
        assertTrue(run.records().stream().anyMatch(r -> "callEdge".equals(r.get("recordType"))
                        && "java:p.A#run()".equals(r.get("callerMethodId"))
                        && "java:p.A#hit()".equals(r.get("calleeMethodId"))),
                () -> run.records().toString());
    }

    private static List<Map<String, Object>> javacWarnings(Run run) {
        return run.records().stream()
                .filter(r -> "JAVA_JAVAC_UNAVAILABLE".equals(r.get("code")))
                .toList();
    }

    private Run analyze(String... jvmOptions) throws Exception {
        Path workspace = temp.toRealPath();
        Path source = workspace.resolve("src/p/A.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package p;
                public class A {
                  void run() { hit(); }
                  void hit() {}
                }
                """);
        Path classes = workspace.resolve("classes");
        assertEquals(0, ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "--release", "21", "-d", classes.toString(), source.toString()));

        ObjectMapper mapper = new ObjectMapper();
        String request = mapper.writeValueAsString(Map.of(
                "schemaVersion", "1",
                "recordType", "analysisRequest",
                "requestId", "missing-jdk-compiler",
                "workspaceRoot", workspace.toString(),
                "sourceRoots", List.of("src"),
                "language", "java",
                "metadata", Map.of(
                        "javaLanguageLevel", List.of("21"),
                        "classpath", List.of(classes.toString()),
                        "allowIncompleteAnalysis", List.of("true"))));

        Path jar = Path.of("build", "libs", "java-analyzer.jar").toAbsolutePath();
        assertTrue(Files.exists(jar), "run ./gradlew shadowJar first: " + jar);
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(jvmOptions));
        command.add("-jar");
        command.add(jar.toString());

        Path stdout = workspace.resolve("stdout.jsonl");
        Path stderr = workspace.resolve("stderr.log");
        Process process = new ProcessBuilder(command)
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        process.getOutputStream().write((request + "\n").getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("analyzer process timed out; stderr so far: " + Files.readString(stderr));
        }

        List<Map<String, Object>> records = new ArrayList<>();
        for (String line : Files.readAllLines(stdout)) {
            records.add(mapper.readValue(line, AnalysisTestSupport.JSON_OBJECT));
        }
        return new Run(process.exitValue(), records, Files.readString(stderr));
    }
}
