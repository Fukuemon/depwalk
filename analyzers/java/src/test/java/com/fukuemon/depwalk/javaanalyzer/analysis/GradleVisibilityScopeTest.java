package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * {@code p2 -> p1 -> p0} の実際の Gradle の build で、{@code p1} の依存の指定により
 * {@code p2} の compile classpath に {@code p0} が入るかどうかが、呼び出し先に反映されることを実 jar で確かめる。
 */
class GradleVisibilityScopeTest {

    @TempDir
    Path workspace;

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "implementation, ext.Own0",
            "api, d.Own0",
            "compileOnly, ext.Own0",
            "compileOnlyApi, d.Own0",
    })
    @DisplayName("p1 の依存の指定で p0 が p2 の compile classpath に入るときだけ、p0 の型を呼び出し先にする")
    void calleeFollowsCompileClasspathOfTheBuild(String configuration, String expectedType) throws Exception {
        Path root = workspace.toRealPath();
        write(root, "settings.gradle", "rootProject.name = 'visibility'\ninclude 'p0', 'p1', 'p2'\n");
        write(root, "p0/build.gradle", "plugins { id 'java-library' }\n");
        write(root, "p1/build.gradle",
                "plugins { id 'java-library' }\ndependencies { " + configuration + " project(':p0') }\n");
        write(root, "p2/build.gradle",
                "plugins { id 'java-library' }\ndependencies { implementation project(':p1') }\n");
        write(root, "p0/src/main/java/d/Own0.java", "package d; class Own0 { static void h() {} }");
        write(root, "p1/src/main/java/ext/Own0.java",
                "package ext; public class Own0 { public static void h() {} }");
        write(root, "p2/src/main/java/d/Use.java",
                "package d; import ext.*; public class Use { void u() { Own0.h(); } }");

        List<String> edges = analyzeWithJar(root);

        assertEquals(List.of("java:d.Use#u() -> java:" + expectedType + "#h()"), edges);
    }

    private static List<String> analyzeWithJar(Path root) throws Exception {
        Path jar = Path.of("build", "libs", "java-analyzer.jar").toAbsolutePath().normalize();
        assertTrue(Files.exists(jar), "run ./gradlew shadowJar first: " + jar);
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        ObjectMapper mapper = new ObjectMapper();
        Path stdout = root.resolve("stdout.jsonl");
        Path stderr = root.resolve("stderr.log");
        Process process = new ProcessBuilder(javaBin.toString(), "-jar", jar.toString())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        process.getOutputStream().write(mapper.writeValueAsBytes(Map.of(
                "schemaVersion", "1",
                "recordType", "analysisRequest",
                "requestId", "visibility",
                "workspaceRoot", root.toString(),
                "language", "java")));
        process.getOutputStream().close();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("analyzer process timed out: " + Files.readString(stderr));
        }
        assertEquals(0, process.exitValue(), Files.readString(stderr));
        List<String> edges = new java.util.ArrayList<>();
        for (String line : Files.readAllLines(stdout, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> record = mapper.readValue(line, AnalysisTestSupport.JSON_OBJECT);
            if ("callEdge".equals(record.get("recordType"))) {
                edges.add(record.get("callerMethodId") + " -> " + record.get("calleeMethodId"));
            }
        }
        return edges.stream().distinct().sorted().toList();
    }

    private static void write(Path root, String file, String content) throws Exception {
        Path target = root.resolve(file);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }
}
