package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("javac の結果を使えないときの呼び出し")
class NoJavacRescueTest {

    private static final JavacCallIndex.Builder UNAVAILABLE =
            (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("test unavailable");

    @Test
    @DisplayName("bytecode にだけある member の呼び出しは、project-bytecode の edge になる")
    void generatedMemberKeepsBytecodeEdge(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/Owner.java",
                        "package com.example; public class Owner { public String getName() { return null; } }"));
        AnalysisTestSupport.writeSource(workspace, "com/example/Owner.java",
                "package com.example; public class Owner {}");
        AnalysisTestSupport.writeSource(workspace, "com/example/Caller.java", """
                package com.example;
                public class Caller {
                    String use(Owner owner) { return owner.getName(); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString()), UNAVAILABLE);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("callEdge").stream().anyMatch(edge ->
                        "java:com.example.Owner#getName()".equals(edge.get("calleeMethodId"))
                                && "project-bytecode-member".equals(
                                        AnalysisTestSupport.metadataOf(edge).get("calleeOrigin"))),
                () -> ran.records().toString());
    }

    @Test
    @DisplayName("受け手の型が連鎖の推論でしか決まらない呼び出しは、未解決の診断になる")
    void receiverKnownOnlyByChainInferenceIsUnresolved(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        Map<String, String> sources = Map.of(
                "com/example/Item.java", """
                        package com.example;
                        public class Item {
                            String getUlid() { return ""; }
                            String getCode() { return ""; }
                        }
                        """,
                "com/example/Caller.java", """
                        package com.example;
                        import java.util.List;
                        import java.util.Objects;
                        import java.util.stream.Collectors;
                        public class Caller {
                            List<String> run(List<Item> items, List<String> ids) {
                                final var byId = items.stream()
                                    .collect(Collectors.toMap(Item::getUlid, item -> item));
                                return ids.stream()
                                    .map(id -> byId.get(id))
                                    .filter(Objects::nonNull)
                                    .map(item -> item.getCode())
                                    .toList();
                            }
                        }
                        """);
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.runWithJavacIndexBuilder(workspace, metadata, UNAVAILABLE);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(diagnostic ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(diagnostic.get("code"))
                                && "java:com.example.Caller#run(java.util.List,java.util.List)"
                                        .equals(diagnostic.get("relatedMethodId"))),
                () -> ran.records().toString());
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.Item#getCode()".equals(edge.get("calleeMethodId"))),
                () -> ran.records().toString());
    }
}
