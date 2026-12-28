package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("継承元が欠けたクラスが自分で宣言した field と入れ子の型")
class BrokenHierarchyDeclaredMemberTest {

    private static final String RECEIVER = """
            package a;
            public class R {
                Object x(String s) { return s; }
                Object x(Integer s) { return s; }
            }
            """;

    private static final String OPT = """
            package a;
            public class Opt {
                public String s() { return ""; }
            }
            """;

    @Test
    @DisplayName("自分で宣言した field と入れ子の型を使う呼び出しは、宣言した型のメソッドへの線になる")
    void declaredFieldAndNestedTypeProduceEdges(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, """
                package a;
                import java.util.function.Function;
                public class T extends lib.Mid {
                    R own = new R();
                    static class H {
                        static Object u(String s) { return s; }
                        static Object u(Integer s) { return s; }
                    }
                    Function<Opt, Object> field(Function<Opt, Object> g) {
                        return g != null ? g : o -> own.x(o.s());
                    }
                    Function<Opt, Object> nested(Function<Opt, Object> g) {
                        return g != null ? g : o -> H.u(o.s());
                    }
                }
                """);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.R#x(java.lang.String)"), () -> ran.records().toString()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.T$H#u(java.lang.String)"), () -> ran.records().toString()),
                () -> assertTrue(diagnosticLines(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("自分で宣言したメソッドの無修飾の呼び出しは、欠けた継承元に合う overload があり得るので診断に残る")
    void declaredMethodStaysUnresolved(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, """
                package a;
                import java.util.function.Function;
                public class T extends lib.Mid {
                    static Object u(String s) { return s; }
                    static Object u(Integer s) { return s; }
                    Function<Opt, Object> run(Function<Opt, Object> g) {
                        return g != null ? g : o -> u(o.s());
                    }
                }
                """);

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.T#u(java.lang.String)"), () -> ran.records().toString()),
                () -> assertTrue(diagnosticLines(ran).contains(7), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("field の使用位置と宣言元の間の内側のクラスの継承元が欠けるときは、診断に残る")
    void fieldAcrossBrokenInnerClassStaysUnresolved(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, """
                package a;
                import java.util.function.Function;
                public class T {
                    static R own = new R();
                    static class In extends lib.Mid {
                        Function<Opt, Object> run(Function<Opt, Object> g) {
                            return g != null ? g : o -> own.x(o.s());
                        }
                    }
                }
                """);

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.R#x(java.lang.String)"), () -> ran.records().toString()),
                () -> assertTrue(diagnosticLines(ran).contains(7), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("enum の case ラベルは欠けた継承元に隠されないので、同じ文の呼び出しは線になる")
    void enumCaseLabelProducesEdges(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, """
                package a;
                import java.util.function.Function;
                public class T extends lib.Mid {
                    enum E { A, B }
                    Function<Opt, Object> run(E e, Function<Opt, Object> g, R p) {
                        switch (e) {
                            case A: return g != null ? g : o -> p.x(o.s());
                            default: return null;
                        }
                    }
                }
                """);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.R#x(java.lang.String)"), () -> ran.records().toString()),
                () -> assertTrue(diagnosticLines(ran).isEmpty(), () -> ran.records().toString()));
    }

    /** {@code lib.Mid} の継承元の {@code lib.Missing} を classpath から消して、{@code a.T} を解析する。 */
    private static AnalysisTestSupport.Ran analyze(Path temp, String target) throws Exception {
        Path lib = temp.resolve("lib");
        AnalysisTestSupport.compileFixture(
                temp.resolve("lib-src"), lib, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), Map.of(
                        "lib/Base.java", "package lib; public class Base {}",
                        "lib/Missing.java", "package lib; public class Missing extends Base {}",
                        "lib/Mid.java", "package lib; public class Mid extends Missing {}"));
        Path workspace = temp.resolve("workspace");
        Map<String, String> sources = Map.of("a/R.java", RECEIVER, "a/Opt.java", OPT, "a/T.java", target);
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                workspace, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(lib), sources);
        Files.delete(lib.resolve("lib/Missing.class"));
        return AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(lib.toString(), classes.toString()));
    }

    private static boolean hasEdgeTo(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("callEdge").stream().anyMatch(edge -> methodId.equals(edge.get("calleeMethodId")));
    }

    private static List<Integer> diagnosticLines(AnalysisTestSupport.Ran ran) {
        return ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")))
                .map(d -> {
                    Map<String, Object> location = AnalysisTestSupport.field(d, "sourceLocation");
                    return (Integer) location.get("startLine");
                })
                .toList();
    }
}
