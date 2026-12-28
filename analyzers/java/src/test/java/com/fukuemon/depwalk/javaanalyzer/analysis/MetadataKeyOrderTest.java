package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 出力の metadata のキーの順が、JVM の起動に左右されないことの確認。
 * {@code Map} の比較は順を見ないので、キーの並びを列にして比べる。
 */
@DisplayName("出力の metadata のキーの順")
class MetadataKeyOrderTest {

    private static List<String> keysOf(Map<?, ?> metadata) {
        return metadata.keySet().stream().map(String::valueOf).toList();
    }

    @Test
    @DisplayName("lambda の中の callable の呼び出しの edge は、viaCallableInvocation、viaLambda の順で出る")
    void callableInvocationEdgeInLambda(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "p/B.java", """
                package p;
                public class B {
                  void cb(Runnable r) { go(() -> r.run()); }
                  void go(Runnable r) { r.run(); }
                  void use() { cb(() -> {}); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        List<List<String>> keys = ran.byType("callEdge").stream()
                .map(AnalysisTestSupport::metadataOf)
                .filter(m -> m.containsKey("viaCallableInvocation") && m.containsKey("viaLambda"))
                .map(MetadataKeyOrderTest::keysOf)
                .toList();
        assertEquals(List.of(List.of("viaCallableInvocation", "viaLambda")), keys);
    }

    @Test
    @DisplayName("引き上げた methodSymbol は、declaringType、inherited の順で出る")
    void liftedMethodSymbol() throws Exception {
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                Path.of("src/test/resources/fixtures/attribution"),
                AnalysisTestSupport.classpathMetadata(),
                null,
                List.of("com/example/lib/**", "com/example/libx/**"),
                null,
                null);

        List<String> keys = ran.byType("methodSymbol").stream()
                .filter(n -> "java:com.example.UserRepository#find(java.lang.Long)".equals(n.get("methodId")))
                .map(n -> keysOf(AnalysisTestSupport.metadataOf(n)))
                .findFirst()
                .orElseThrow();
        assertEquals(List.of("declaringType", "inherited"), keys);
    }

    @Test
    @DisplayName("解析が失敗した error は、error.metadata と details[].metadata のキーを決まった順で出す")
    void incompleteAnalysisError(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "p/C.java", """
                package p;
                public class C {
                  void f() { missing.go(); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        Map<String, Object> error = ran.byType("error").getFirst();
        assertEquals(
                List.of("total", "reasonCounts", "sootUpUnavailableContexts"),
                keysOf(AnalysisTestSupport.metadataOf(error)));
        List<Map<String, Object>> details = AnalysisTestSupport.field(error, "details");
        assertEquals(
                List.of("callKind", "reason", "target",
                        "resolutionPhase", "exceptionClass", "receiverKind", "receiverTypeResolved"),
                keysOf(AnalysisTestSupport.metadataOf(details.getFirst())));
    }

    @Test
    @DisplayName("Gradle の model の取得に失敗した error は、reason、phase の順で出る")
    void gradleModelError(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "settings.gradle", "rootProject.name = 'broken'\n");
        AnalysisTestSupport.writeSource(workspace, "build.gradle", "this is not groovy {{{\n");

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace.toRealPath(), null, Map.of());

        assertEquals(
                List.of("reason", "phase"),
                keysOf(AnalysisTestSupport.metadataOf(ran.byType("error").getFirst())));
    }
}
