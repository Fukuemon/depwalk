package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("enum の定数の本体で this を受け手にする呼び出し")
class EnumConstantBodyThisTest {

    private static final JavacCallIndex.Builder UNAVAILABLE =
            (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("test unavailable");

    private static final String CALLER = "java:com.example.E$1#run()";
    private static final String MISSING = "package com.example; class Missing { static String value() { return null; } }";

    private static final String OVERLOAD = """
            package com.example;
            public enum E {
                A {
                    void run() { %s; }
                    void f(String s) {}
                };
                void f(int i) {}
            }
            """;

    @Test
    @DisplayName("javac を使えないとき、this.f の呼び出しは enum の method に結び付けず未解決の診断にする")
    void thisCallWithoutJavac(@TempDir Path root) throws Exception {
        Run run = analyze(root, OVERLOAD.formatted("this.f(\"x\")"), false);

        assertEquals(Set.of(), run.callees());
        assertTrue(run.unresolvedOnLine(4), () -> run.ran().records().toString());
    }

    @Test
    @DisplayName("javac が不採用にした this.f の呼び出しは、enum の method に結び付けず未解決の診断にする")
    void thisCallRejectedByJavac(@TempDir Path root) throws Exception {
        Run run = analyze(root, OVERLOAD.formatted("this.f(\nMissing.value())"), true);

        assertEquals(Set.of(), run.callees());
        assertTrue(run.unresolvedOnLine(4), () -> run.ran().records().toString());
    }

    @Test
    @DisplayName("javac を使えないとき、this::f は enum の method に結び付けず未解決の診断にする")
    void thisReferenceWithoutJavac(@TempDir Path root) throws Exception {
        Run run = analyze(root, OVERLOAD.formatted("java.util.function.Consumer<String> c = this::f"), false);

        assertTrue(!run.callees().contains("java:com.example.E#f(int)"), () -> run.ran().records().toString());
        assertTrue(run.unresolvedOnLine(4), () -> run.ran().records().toString());
        assertEquals(0, run.referenceEdges(), () -> run.ran().records().toString());
    }

    @Test
    @DisplayName("javac が不採用にした this::f は、enum の method に結び付けない")
    void thisReferenceRejectedByJavac(@TempDir Path root) throws Exception {
        Run run = analyze(root, OVERLOAD.formatted("java.util.function.Consumer<String> c = this::f;\nc.accept(Missing.value())"), true);

        assertTrue(!run.callees().contains("java:com.example.E#f(int)"), () -> run.ran().records().toString());
        assertTrue(run.unresolvedOnLine(4), () -> run.ran().records().toString());
        assertEquals(0, run.referenceEdges(), () -> run.ran().records().toString());
    }

    private static final String SHADOWED = """
            package com.example;
            public enum E {
                A {
                    X r = new X();
                    void run() { %s; }
                };
                %s r;
                static class X {
                    void m(String s) {}
                    int length(String s) { return 0; }
                }
                static class B { void m(int i) {} }
            }
            """;

    @Test
    @DisplayName("定数の本体が同じ名前の field を持つ this.field の呼び出しは、enum の field の型に結び付けない")
    void shadowedFieldCall(@TempDir Path root) throws Exception {
        Run without = analyze(root.resolve("a"), SHADOWED.formatted("this.r.m(\"x\")", "B"), false);
        Run rejected = analyze(root.resolve("b"), SHADOWED.formatted("this.r.m(\nMissing.value())", "B"), true);

        for (Run run : List.of(without, rejected)) {
            assertTrue(!run.callees().contains("java:com.example.E$B#m(int)"), () -> run.ran().records().toString());
            assertTrue(run.unresolvedOnLine(5), () -> run.ran().records().toString());
        }
    }

    @Test
    @DisplayName("enum の同じ名前の field が外部の型でも、this.field の呼び出しは external の除外にしない")
    void shadowedFieldOfExternalTypeIsNotExcluded(@TempDir Path root) throws Exception {
        Run run = analyze(root, SHADOWED.formatted("this.r.length(\"x\")", "String"), false);

        assertTrue(run.unresolvedOnLine(5), () -> run.ran().records().toString());
    }

    @Test
    @DisplayName("定数の本体が同じ名前の field を持つ this.field::m は、enum の field の型に結び付けない")
    void shadowedFieldReference(@TempDir Path root) throws Exception {
        Run without = analyze(root.resolve("a"), SHADOWED.formatted("java.util.function.Consumer<String> c = this.r::m", "B"), false);
        Run rejected = analyze(
                root.resolve("b"), SHADOWED.formatted("java.util.function.Consumer<String> c = this.r::m;\nc.accept(Missing.value())", "B"), true);

        for (Run run : List.of(without, rejected)) {
            assertTrue(!run.callees().contains("java:com.example.E$B#m(int)"), () -> run.ran().records().toString());
            assertTrue(run.unresolvedOnLine(5), () -> run.ran().records().toString());
            assertEquals(0, run.referenceEdges(), () -> run.ran().records().toString());
        }
    }

    @Test
    @DisplayName("定数の本体に同じ名前の field が無い this.field の呼び出しは、enum の field の型へ救済する")
    void unshadowedFieldCallKeepsRescue(@TempDir Path root) throws Exception {
        Run run = analyze(root, """
                package com.example;
                public enum E {
                    A {
                        void run() { this.r.m(Missing.value()); }
                    };
                    B r;
                    static class B { void m(Object o) {} }
                }
                """, true);

        assertEquals(Set.of("java:com.example.E$B#m(java.lang.Object)"), run.callees());
    }

    private static final String OWN_FIELD = """
            package com.example;
            public enum E {
                A {
                    X only = new X();
                    void run() { %s; }
                };
                static class X { void m(String s) {} }
            }
            """;

    @Test
    @DisplayName("enum に同じ名前の field が無い this.field の呼び出しは、定数の本体の field の型へ救済する")
    void ownFieldCallKeepsRescue(@TempDir Path root) throws Exception {
        Run without = analyze(root.resolve("a"), OWN_FIELD.formatted("this.only.m(\"x\")"), false);
        Run rejected = analyze(root.resolve("b"), OWN_FIELD.formatted("this.only.m(Missing.value())"), true);

        for (Run run : List.of(without, rejected)) {
            assertEquals(Set.of("java:com.example.E$X#m(java.lang.String)"), run.callees(),
                    () -> run.ran().records().toString());
        }
    }

    @Test
    @DisplayName("enum に同じ名前の field が無くても、this.field::m は未解決の診断にする")
    void ownFieldReferenceStaysUnresolved(@TempDir Path root) throws Exception {
        Run run = analyze(root, OWN_FIELD.formatted("java.util.function.Consumer<String> c = this.only::m"), false);

        assertEquals(0, run.referenceEdges(), () -> run.ran().records().toString());
        assertTrue(run.unresolvedOnLine(5), () -> run.ran().records().toString());
    }

    private record Run(AnalysisTestSupport.Ran ran) {
        Set<String> callees() {
            return ran.byType("callEdge").stream()
                    .filter(edge -> CALLER.equals(edge.get("callerMethodId")))
                    .map(edge -> (String) edge.get("calleeMethodId"))
                    .collect(Collectors.toSet());
        }

        boolean unresolvedOnLine(int line) {
            return ran.byType("diagnostic").stream().anyMatch(diagnostic -> {
                Map<String, Object> location = AnalysisTestSupport.field(diagnostic, "sourceLocation");
                return "JAVA_UNRESOLVED_SYMBOL".equals(diagnostic.get("code"))
                        && CALLER.equals(diagnostic.get("relatedMethodId"))
                        && ((Number) location.get("startLine")).intValue() == line;
            });
        }

        long referenceEdges() {
            return ran.byType("callEdge").stream()
                    .filter(edge -> CALLER.equals(edge.get("callerMethodId")))
                    .filter(edge -> Boolean.TRUE.equals(AnalysisTestSupport.metadataOf(edge).get("viaMethodReference")))
                    .count();
        }
    }

    /** {@code rejected} が真なら javac を使い、classpath に無い {@code Missing} で呼び出しを不採用にさせる。 */
    private static Run analyze(Path root, String source, boolean rejected) throws Exception {
        Path workspace = root.resolve("workspace");
        Path classes = root.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        Map<String, String> compiled = rejected
                ? Map.of("com/example/E.java", source, "com/example/Missing.java", MISSING)
                : Map.of("com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                root.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), compiled);
        java.nio.file.Files.deleteIfExists(classes.resolve("com/example/Missing.class"));
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = rejected
                ? AnalysisTestSupport.run(workspace, metadata)
                : AnalysisTestSupport.runWithJavacIndexBuilder(workspace, metadata, UNAVAILABLE);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        return new Run(ran);
    }
}
