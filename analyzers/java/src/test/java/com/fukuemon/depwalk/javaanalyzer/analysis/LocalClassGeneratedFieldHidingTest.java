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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ローカルクラスの .class にだけある field が外側の field を隠す呼び出し")
class LocalClassGeneratedFieldHidingTest {

    private static final String HIDDEN_GO = "java:a.Lg#go(java.lang.Object)";
    private static final String GUARD = "generated-member-guard";

    @ParameterizedTest
    @ValueSource(strings = {
        "return g != null ? g : o -> log.go(o.s());",
        "return o -> log.go(\"x\");",
        "return log::go;",
        "return o -> shared.go(\"x\");",
        "return o -> this.log.go(\"x\");",
        "return o -> L.this.log.go(\"x\");",
        "return o -> new L().log.go(\"x\");",
        "return o -> logs[0].go(\"x\");",
        "return o -> { var x = log; return x.go(\"x\"); };",
        "return o -> { for (var x : logs) { x.go(\"x\"); } return o; };",
        "return o -> (switch (1) { default -> log; }).go(\"x\");",
        "return o -> (log = null).go(\"x\");",
        "return o -> new Object() { Object f() { return log.go(\"x\"); } }.f();"
    })
    @DisplayName("隠される field を使う呼び出しは、線を出さず診断に残る")
    void hiddenFieldUseLeavesDiagnostic(String body, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, body, true);

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertFalse(hasEdgeTo(ran, HIDDEN_GO), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains(GUARD), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"return o -> super.log.go(\"x\");", "return o -> ((B) this).log.go(\"x\");"})
    @DisplayName("親の型を指定して使う field は隠されないので、線が残る")
    void superclassQualifiedFieldKeepsEdge(String body, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, body, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, HIDDEN_GO), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("static import した field を使う呼び出しは対象にせず、線が残る")
    void staticImportedFieldKeepsEdge(@TempDir Path temp) throws Exception {
        String target = """
                package a;
                import static a.Const.log;
                public class T {
                    void m() {
                        class L {
                            /*generated*/
                            Object run() { return log.go("x"); }
                        }
                    }
                }
                """;
        String go = " { Object go(Object o) { return o; } }";
        Map<String, String> sources = new HashMap<>(Map.of(
                "a/Lg.java", "package a; public class Lg" + go,
                "a/Lg2.java", "package a; public class Lg2" + go,
                "a/Const.java", "package a; public class Const { public static Lg log; }",
                "a/T.java", target.replace("/*generated*/", "Lg2 log;")));
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        sources.put("a/T.java", target);
        Path workspace = temp.resolve("workspace");
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, HIDDEN_GO), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("生成される field が無いとき、継承した field の型への線になる")
    void withoutGeneratedFieldKeepsEdge(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "return g != null ? g : o -> log.go(o.s());", false);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, HIDDEN_GO), () -> ran.records().toString()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.Opt#s()"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName(".class が全く無いとき、継承した field の型への線が残る")
    void withoutClassFilesKeepsEdge(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "return o -> log.go(\"x\");", true,
                "a/T.class", "a/T$1L.class", "a/B.class", "a/Lg.class", "a/Lg2.class", "a/Opt.class");

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, HIDDEN_GO), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("コンパイラが足す field しか無いローカルの型では、診断が出ない")
    void compilerAddedFieldsAreNotSuspected(@TempDir Path temp) throws Exception {
        String source = """
                package a;
                import java.util.function.Function;
                public class T {
                    static Lg log = new Lg();
                    void first(int captured) {
                        class L { Object run() { assert captured > 0; return log.go(captured); } }
                        record R(Lg own) { Object run() { return log.go(own.go("r")); } }
                        enum E { ONE; Object run() { assert ordinal() == 0; return log.go("e"); } }
                    }
                    void second() {
                        class L { Lg own; Object run() { return own.go(log.go("l")); } }
                    }
                    void third() {
                        Runnable r = () -> {
                            class L { Object run() { return log.go("lambda"); } }
                        };
                    }
                }
                """;
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(workspace, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("a/Lg.java", "package a; public class Lg { Object go(Object o) { return o; } }",
                        "a/T.java", source));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(7, ran.byType("callEdge").stream()
                        .filter(edge -> HIDDEN_GO.equals(edge.get("calleeMethodId"))).count(),
                        () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    /** {@code generated} なら、ローカルクラス {@code L} に field がある状態でコンパイルしてから解析する。 */
    private static AnalysisTestSupport.Ran analyze(Path temp, String body, boolean generated, String... deleted)
            throws Exception {
        String parameter = body.contains("::") ? "String" : "Opt";
        String target = """
                package a;
                import java.util.function.Function;
                public class T {
                    static Lg shared;
                    void m() {
                        class L extends B {
                            /*generated*/
                            Function<%1$s, Object> run(Function<%1$s, Object> g) {
                                %2$s
                            }
                        }
                    }
                }
                """.formatted(parameter, body);
        String go = " { Object go(Object o) { return o; } }";
        Map<String, String> sources = new HashMap<>(Map.of(
                "a/Lg.java", "package a; public class Lg" + go,
                "a/Lg2.java", "package a; public class Lg2" + go,
                "a/B.java", "package a; public class B { Lg log; Lg[] logs; }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", generated
                        ? target.replace("/*generated*/", "Lg2 log; Lg2[] logs; Lg2 shared;") : target));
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
