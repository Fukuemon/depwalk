package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("隠され得る field を、変数、生成、switch 式、代入を通して使う呼び出し")
class GeneratedFieldHidingPathTest {

    private static final String VARIABLE = "var x = log; x.go(\"x\");";
    private static final String SECOND_VARIABLE = "var x = log; var y = x; y.go(\"x\");";
    private static final String FIELD_VARIABLE = "var x = log; var z = x.child; z.go(\"x\");";
    private static final String LOOP_OVER_VARIABLE = "var xs = logs; for (var l : xs) l.go(\"x\");";
    private static final String LOOP_VARIABLE = "for (var l : logs) l.go(\"x\");";
    private static final String VARIABLE_REFERENCE = "var x = log; java.util.function.Function<String, Object> f = x::go;";
    private static final String INNER_CREATION = "log.new Q();";
    private static final String ANONYMOUS_INNER_CREATION = "log.new Q() {};";
    private static final String SWITCH_ARROW = "(switch (k) { default -> log; }).go(\"x\");";
    private static final String SWITCH_YIELD =
            "(switch (k) { case 0 -> { yield log; } default -> { yield log; } }).go(\"x\");";
    private static final String SWITCH_OLD = "(switch (k) { default: yield log; }).go(\"x\");";
    private static final String ASSIGNMENT = "(log = null).go(\"x\");";

    @ParameterizedTest
    @ValueSource(strings = {
        VARIABLE, SECOND_VARIABLE, FIELD_VARIABLE, LOOP_OVER_VARIABLE, LOOP_VARIABLE, VARIABLE_REFERENCE, INNER_CREATION,
        ANONYMOUS_INNER_CREATION, SWITCH_ARROW, SWITCH_YIELD, SWITCH_OLD, ASSIGNMENT
    })
    @DisplayName("内側のクラスの .class が無いとき、外側の field の型で決まる線を出さず、診断に残る")
    void leavesDiagnostic(String body, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, body, "a/T$In.class");

        assertAll(
                () -> assertTrue(outerEdges(ran).isEmpty(), () -> ran.records().toString()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        VARIABLE, SECOND_VARIABLE, FIELD_VARIABLE, LOOP_OVER_VARIABLE, LOOP_VARIABLE, VARIABLE_REFERENCE, INNER_CREATION,
        ANONYMOUS_INNER_CREATION, SWITCH_ARROW, SWITCH_YIELD, SWITCH_OLD, ASSIGNMENT
    })
    @DisplayName(".class がそろうとき、生成される field の型への線になる")
    void completeClassFilesProduceEdge(String body, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, body);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(ran.byType("callEdge").stream().anyMatch(edge ->
                        String.valueOf(edge.get("calleeMethodId")).startsWith("java:a.Lg2")),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("変数を受け手にしない呼び出しは、同じ変数の宣言の後でも線になる")
    void callNotReceivingVariableKeepsEdge(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "var x = log; x.go(\"x\");\n new Opt().s();", "a/T$In.class");

        assertAll(
                () -> assertTrue(ran.byType("callEdge").stream()
                        .anyMatch(edge -> "java:a.Opt#s()".equals(edge.get("calleeMethodId"))),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("隠され得る field を入れた変数と同じ名前の別の変数は、止める対象にしない")
    void otherVariableWithSameNameKeepsEdge(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                temp, "{ var x = log; x.go(\"a\"); }\n{ var x = new Lg(); x.go(\"b\"); }", "a/T$In.class");

        assertAll(
                () -> assertTrue(outerEdges(ran).contains("java:a.Lg#go(java.lang.Object)"),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "(switch (k) { default -> { Object o = switch (k) { default -> { yield log; } }; yield new Lg(); } })"
                + ".go(\"x\");",
        "(switch (k) { default -> { java.util.function.Supplier<Object> s = () -> switch (k) { default -> { yield log; } };"
                + " yield new Lg(); } }).go(\"x\");"
    })
    @DisplayName("内側の switch 式か lambda の中だけで field を yield する switch 式は、止める対象にしない")
    void innerYieldIsNotSwitchResult(String body, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, body, "a/T$In.class");

        assertTrue(!phases(ran).contains("generated-member-guard"), () -> ran.records().toString());
    }

    @Test
    @DisplayName("内側のクラスの親の親の .class が依存の jar にだけあるとき、疑わずに線になる")
    void grandSuperclassInDependencyJarIsNotSuspected(@TempDir Path temp) throws Exception {
        Map<String, String> sources = Map.of(
                "a/Lg.java", "package a; public class Lg { Object go(Object o) { return o; } }",
                "a/Grand.java", "package a; public class Grand {}",
                "a/Base.java", "package a; public class Base extends Grand {}",
                "a/T.java", """
                        package a;
                        public class T {
                            Lg log = new Lg();
                            class In extends Base {
                                void run() {
                                    log.go("x");
                                }
                            }
                        }
                        """);
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                workspace, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        Path jar = temp.resolve("grand.jar");
        writeJar(jar, classes, "a/Grand.class");
        Files.delete(classes.resolve("a/Grand.class"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString(), jar.toString()));

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(outerEdges(ran).contains("java:a.Lg#go(java.lang.Object)"),
                        () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("内側のクラスの親の .class が依存の jar にだけあるとき、疑わずに線になる")
    void superclassInDependencyJarIsNotSuspected(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyzeInherited(temp, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(outerEdges(ran).contains("java:a.Lg#go(java.lang.Object)"),
                        () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("内側のクラスの親の .class がディレクトリにも jar にも無いとき、診断に残る")
    void superclassWithoutClassFileLeavesDiagnostic(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyzeInherited(temp, false);

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertFalse(outerEdges(ran).contains("java:a.Lg#go(java.lang.Object)"),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of("generated-member-guard"), phases(ran), () -> ran.records().toString()));
    }

    private static AnalysisTestSupport.Ran analyzeInherited(Path temp, boolean inJar) throws Exception {
        Map<String, String> sources = Map.of(
                "a/Lg.java", "package a; public class Lg { Object go(Object o) { return o; } }",
                "a/Base.java", "package a; public class Base {}",
                "a/T.java", """
                        package a;
                        public class T {
                            Lg log = new Lg();
                            class In extends Base {
                                void run() {
                                    log.go("x");
                                }
                            }
                        }
                        """);
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                workspace, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        Path jar = temp.resolve("base.jar");
        if (inJar) {
            writeJar(jar, classes, "a/Base.class");
        }
        Files.delete(classes.resolve("a/Base.class"));
        List<String> classpath = new ArrayList<>(List.of(classes.toString()));
        if (inJar) {
            classpath.add(jar.toString());
        }
        return AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classpath.toArray(String[]::new)));
    }

    private static void writeJar(Path jar, Path classes, String entry) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(entry));
            Files.copy(classes.resolve(entry), out);
            out.closeEntry();
        }
    }

    /** {@code In} に生成 field がある状態でコンパイルし、{@code deleted} の class file を消して解析する。 */
    private static AnalysisTestSupport.Ran analyze(Path temp, String body, String... deleted) throws Exception {
        String target = """
                package a;
                import java.util.List;
                public class T {
                    static Lg log;
                    static List<Lg> logs;
                    static class In {
                        /*generated*/
                        void run(int k) {
                            %s
                        }
                    }
                }
                """.formatted(body);
        Path classes = temp.resolve("classes");
        Map<String, String> sources = new java.util.HashMap<>(Map.of(
                "a/Lg.java", "package a; public class Lg { Lg child; Object go(Object o) { return o; } class Q {} }",
                "a/Lg2.java", "package a; public class Lg2 { Lg2 child; Object go(Object o) { return o; } class Q {} }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", target.replace("/*generated*/", "Lg2 log; List<Lg2> logs;")));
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

    /** 外側の field の型 {@code Lg} とその入れ子の型への線。 */
    private static List<Object> outerEdges(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(edge -> edge.get("calleeMethodId"))
                .filter(id -> String.valueOf(id).startsWith("java:a.Lg#")
                        || String.valueOf(id).startsWith("java:a.Lg$Q#"))
                .toList();
    }

    private static List<Object> phases(AnalysisTestSupport.Ran ran) {
        return ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")))
                .map(d -> AnalysisTestSupport.metadataOf(d).get("resolutionPhase"))
                .toList();
    }
}
