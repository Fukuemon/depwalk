package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("内側のクラスに生成される field が外側のクラスの field を隠し得る呼び出し")
class GeneratedFieldHidingTest {

    private static final String LAMBDA = "o -> log.go(o.s())";
    private static final String LITERAL = "o -> log.go(\"x\")";
    private static final String REFERENCE = "log::go";

    private static final String OUTER_GO = "java:a.Lg#go(java.lang.Object)";
    private static final String GENERATED_GO = "java:a.Lg2#go(java.lang.Object)";

    @ParameterizedTest
    @ValueSource(strings = {LAMBDA, LITERAL, REFERENCE})
    @DisplayName("内側のクラスの .class が無いとき、外側の field の型への線を出さず、診断に残る")
    void innerClassWithoutClassFileLeavesDiagnostic(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, "a/T$In.class");

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(!hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains("generated-member-guard"), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("同じ文の疑わしくない呼び出しは、後段の解決が線を出す")
    void otherCallInSameStatementKeepsEdge(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "o -> log.go(new Opt().s())", "a/T$In.class");

        assertAll(
                () -> assertTrue(hasEdgeTo(ran, "java:a.Opt#s()"), () -> ran.records().toString()),
                () -> assertTrue(!hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("疑わしい field を受け手にした呼び出しの結果を受け手にする呼び出しも、診断に残る")
    void chainedCallLeavesDiagnostic(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "o -> log.self().go(\"x\")", "a/T$In.class");

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.Lg#self()"), () -> ran.records().toString()),
                () -> assertEquals(
                        List.of("generated-member-guard", "generated-member-guard"),
                        phases(ran),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "o -> (log).go(\"x\")",
        "o -> logs[0].go(\"x\")",
        "o -> (g == null ? log : log).go(\"x\")",
        "o -> log.child.go(\"x\")"
    })
    @DisplayName("括弧、配列、条件式、field の参照を通る受け手の呼び出しも、診断に残る")
    void otherReceiverShapesLeaveDiagnostic(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, "a/T$In.class");

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("enum の case ラベルは field に隠されないので、同じ文の呼び出しは線になる")
    void enumCaseLabelIsNotSuspected(@TempDir Path temp) throws Exception {
        Map<String, String> sources = Map.of(
                "a/Lg.java", "package a; public class Lg { Object go(Object o) { return o; } }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        public enum T {
                            A, B;
                            static class In {
                                Function<Opt, Object> run(T e, Function<Opt, Object> g, Lg p) {
                                    switch (e) {
                                        case A: return g != null ? g : o -> p.go(o.s());
                                        default: return null;
                                    }
                                }
                            }
                        }
                        """);
        Path classes = temp.resolve("classes");
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.compileFixture(
                workspace, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        Files.delete(classes.resolve("a/T$In.class"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.Opt#s()"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("内側のクラスの .class だけが無いとき、外側の外部の型の field を受け手にする呼び出しは診断になる")
    void externalReceiverWithoutInnerClassFileLeavesDiagnostic(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                workspace, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), Map.of("a/T.java", """
                        package a;
                        public class T {
                            static java.util.logging.Logger log;
                            static class In {
                                void run() {
                                    log.info("x");
                                }
                            }
                        }
                        """));
        Files.delete(classes.resolve("a/T$In.class"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {LAMBDA, LITERAL, REFERENCE})
    @DisplayName(".class がそろうとき、生成される field の型への線になる")
    void completeClassFilesProduceGeneratedFieldEdge(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, GENERATED_GO), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {LAMBDA, LITERAL, REFERENCE})
    @DisplayName(".class が全く無いとき、外側の field の型への線になる")
    void withoutClassFilesKeepsOuterFieldEdge(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                temp, expression, "a/T.class", "a/T$In.class", "a/Lg.class", "a/Lg2.class", "a/Opt.class");

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("外側のクラスの .class が無いとき、内側のクラスの .class が無くても線が残る")
    void outerClassWithoutClassFileIsNotSuspected(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, LAMBDA, "a/T.class", "a/T$In.class");

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, OUTER_GO), () -> ran.records().toString()));
    }

    @Test
    @DisplayName(".class が全く無いとき、外側の field が外部の型なら、呼び出しは除外されて解析が成功する")
    void withoutClassFilesExternalReceiverStaysExcluded(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "a/T.java", """
                package a;
                public class T {
                    static java.util.logging.Logger log;
                    static class In {
                        void run() {
                            log.info("x");
                        }
                    }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    /** {@code In} に生成 field がある状態でコンパイルし、{@code deleted} の class file を消して解析する。 */
    private static AnalysisTestSupport.Ran analyze(Path temp, String expression, String... deleted) throws Exception {
        String parameter = REFERENCE.equals(expression) ? "String" : "Opt";
        String target = """
                package a;
                import java.util.function.Function;
                public class T {
                    static Lg log;
                    static Lg[] logs;
                    static class In {
                        /*generated*/
                        Function<%1$s, Object> run(Function<%1$s, Object> g) {
                            return g != null ? g : %2$s;
                        }
                    }
                }
                """.formatted(parameter, expression);
        Map<String, String> sources = new HashMap<>(Map.of(
                "a/Lg.java", "package a; public class Lg { Object go(Object o) { return o; } "
                        + "Lg self() { return this; } Lg child; }",
                "a/Lg2.java", "package a; public class Lg2 { Object go(Object o) { return o; } "
                        + "Lg2 self() { return this; } Lg2 child; }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", target.replace("/*generated*/", "Lg2 log; Lg2[] logs;")));
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        for (String file : deleted) {
            Files.delete(classes.resolve(file));
        }
        sources.put("a/T.java", target);
        Path workspace = temp.resolve("workspace");
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        return AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
    }

    private static boolean hasEdgeTo(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("callEdge").stream().anyMatch(edge -> methodId.equals(edge.get("calleeMethodId")));
    }

    private static List<Object> phases(AnalysisTestSupport.Ran ran) {
        return ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")))
                .map(d -> AnalysisTestSupport.metadataOf(d).get("resolutionPhase"))
                .toList();
    }
}
