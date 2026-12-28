package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("宣言元より上の型に .class が無い呼び出し")
class UnknownOverloadAboveDeclaringTypeTest {

    private static final String GUARD = "generated-member-guard";
    private static final String DECLARED_W = "java:a.A#w(java.lang.Object)";
    private static final String GENERATED_W = "java:a.B#w(java.lang.String)";

    @ParameterizedTest
    @ValueSource(strings = {
        "o -> a.w(o.s())",
        "o -> a.w(\"x\")",
        "a::w",
        "o -> A.st(\"x\")",
        "o -> a.self().w(\"x\")",
        "o -> a.v()",
        "o -> new A() { }.w(\"x\")",
        "o -> new A() { public Object w(Object x) { return x; } }.w(\"x\")",
        "o -> a.w(\"x\").toString()"
    })
    @DisplayName("上の型の .class が無いとき、引数のある呼び出しと method reference は、線を出さず診断に残る")
    void missingSupertypeLeavesDiagnostic(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of("a/B.class"), List.of());

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(!hasEdgeTo(ran, DECLARED_W), () -> ran.records().toString()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#st(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#v(java.lang.Object[])"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains(GUARD), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "o -> a.make(\"x\").go(\"y\")",
        "o -> a.make(\"x\").next.go(\"y\")",
        "o -> { var r = a.make(\"x\"); return r.go(\"y\"); }",
        "o -> apply(a.make(\"x\")::go)",
        "o -> A.smake(\"x\").go(\"y\")",
        "o -> smake(\"x\").go(\"y\")"
    })
    @DisplayName("疑わしい呼び出しの戻り値を受け手にする呼び出しも、診断に残る")
    void callOnSuspectedReturnValueLeavesDiagnostic(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of("a/B.class"), List.of());

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.F#go(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertEquals(2, phases(ran).stream().filter(GUARD::equals).count(),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "o -> A.st(\"x\")",
        "A::st",
        "o -> st(\"x\")",
        "o -> A.smake(\"x\").go(\"y\")",
        "o -> smake(\"x\").go(\"y\")"
    })
    @DisplayName("上の interface だけが欠けるとき、型名と import static で呼ぶ static は疑わない")
    void staticCallByTypeNameKeepsEdgeWhenOnlyInterfaceIsMissing(String expression, @TempDir Path temp)
            throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of("a/J.class"), List.of());

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("callEdge").stream()
                                .anyMatch(e -> String.valueOf(e.get("calleeMethodId")).startsWith("java:a.A#s")),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            a/B.class | A::st
            a/B.class | o -> st("x")
            a/C.class | o -> A.st("x")
            a/J.class | o -> a.st("x")
            a/J.class | o -> new A() { Object r() { return st("x"); } }.r()
            """)
    @DisplayName("superclass が欠けるときと、式やクラスの中から呼ぶ static は疑う")
    void otherStaticCallsAreStillSuspected(String deleted, String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of(deleted), List.of());

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#st(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains(GUARD), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            a/S.class | o -> new S() { Object r() { return st("x"); } }.r()
            a/K.class | o -> new K() { Object r() { return st("x"); } }.r()
            a/S.class | o -> new S() { Object r() { return new Object() { Object q() { return st("x"); } }.q(); } }.r()
            """)
    @DisplayName("囲むクラスか継承元が欠けるときは、import static の呼び出しも疑う")
    void staticImportUnderIncompleteEnclosingTypeIsStillSuspected(
            String deleted, String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of(deleted, "a/J.class"), List.of());

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#st(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains(GUARD), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            a/M.class | o -> D.mid("x")
            a/M.class | D::mid
            a/M.class | o -> mid("x")
            a/D.class | o -> D.mid("x")
            a/M.class | o -> D.smake("x").go("y")
            """)
    @DisplayName("書いた型から宣言元までの class が欠けるときは、static の呼び出しも疑う")
    void staticCallThroughIncompleteSubclassIsStillSuspected(
            String deleted, String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of(deleted, "a/J.class"), List.of());

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#mid(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#smake(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(!hasEdgeTo(ran, "java:a.F#go(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains(GUARD), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"o -> D.mid(\"x\")", "D::mid", "o -> mid(\"x\")"})
    @DisplayName("子のクラスの名前で呼んでも、上の interface だけが欠けるときは疑わない")
    void staticCallThroughCompleteSubclassKeepsEdge(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of("a/J.class"), List.of());

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.M#mid(java.lang.String)"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("名前を指定した import static が当てはまるときは、* の import の型を調べない")
    void namedStaticImportHidesOnDemandImport(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "o -> mid(\"x\")", List.of("a/M.class", "a/J.class"),
                "import static a.A.mid; import static a.D.*;");

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, "java:a.A#mid(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("名前を指定した import static が子の型を指すときは、その型を調べる")
    void namedStaticImportOfSubclassIsStillSuspected(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "o -> mid(\"x\")", List.of("a/M.class", "a/J.class"),
                "import static a.D.mid; import static a.A.*;");

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, "java:a.A#mid(java.lang.Object)"), () -> ran.records().toString()),
                () -> assertTrue(phases(ran).contains(GUARD), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("文が先に不採用になっていても、疑わしい呼び出しは後段に渡さない")
    void outerCallInRejectedStatementIsAlsoStopped(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran =
                analyze(temp, "o -> a.w(new A().w(o.s()))", List.of("a/B.class"), List.of());

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, DECLARED_W), () -> ran.records().toString()),
                () -> assertEquals(2, phases(ran).stream().filter(GUARD::equals).count(),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a/C.class", "a/J.class"})
    @DisplayName("上の型の上の class と interface に .class が無いときも、診断に残る")
    void missingGrandSupertypeLeavesDiagnostic(String deleted, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "o -> a.w(\"x\")", List.of(deleted), List.of());

        assertAll(
                () -> assertTrue(!hasEdgeTo(ran, DECLARED_W), () -> ran.records().toString()),
                () -> assertEquals(List.of(GUARD), phases(ran), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "o -> a.z()",
        "o -> a.field.go(\"x\")"
    })
    @DisplayName("引数の無い呼び出しと、宣言元の field の参照は疑わない")
    void zeroArgumentCallAndFieldAreNotSuspected(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of("a/B.class"), List.of());

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(phases(ran).isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("呼び出し先のクラス自身に .class が無いときは疑わない")
    void declaringTypeWithoutClassFileIsNotSuspected(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran =
                analyze(temp, "o -> a.w(\"x\")", List.of("a/A.class", "a/B.class"), List.of());

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, DECLARED_W), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a/B.class", "a/C.class", "a/J.class"})
    @DisplayName("生成されるメソッドが無く、上の型の .class が依存の jar にあるときは疑わない")
    void supertypeInDependencyJarIsNotSuspected(String inJar, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, "o -> a.w(\"x\")", List.of(), List.of(inJar), "");

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, DECLARED_W), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"o -> a.w(o.s())", "o -> a.w(\"x\")", "a::w"})
    @DisplayName(".class がそろうとき、生成されるメソッドへの線になる")
    void completeClassFilesProduceGeneratedMethodEdge(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression, List.of(), List.of());

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, GENERATED_W), () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"o -> a.w(\"x\")", "a::w", "o -> a.v()"})
    @DisplayName(".class が全く無いとき、宣言元への線が残る")
    void withoutClassFilesKeepsEdge(String expression, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, expression,
                List.of("a/A.class", "a/B.class", "a/C.class", "a/J.class", "a/F.class", "a/Opt.class", "a/T.class"),
                List.of());

        assertAll(
                () -> assertTrue(!phases(ran).contains(GUARD), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("callEdge").stream()
                                .anyMatch(e -> String.valueOf(e.get("calleeMethodId")).startsWith("java:a.A#")),
                        () -> ran.records().toString()));
    }

    /**
     * {@code B} に {@code w(String)} と {@code v()} が生成される状態でコンパイルする。{@code deleted} の
     * class file を消し、{@code moved} の class file を依存の jar に移して解析する。
     */
    private static AnalysisTestSupport.Ran analyze(
            Path temp, String expression, List<String> deleted, List<String> moved) throws Exception {
        return analyze(temp, expression, deleted, moved,
                "public Object w(String o) { return o; } public Object v() { return null; }");
    }

    private static AnalysisTestSupport.Ran analyze(
            Path temp, String expression, List<String> deleted, List<String> moved, String generated)
            throws Exception {
        return analyze(temp, expression, deleted, moved, generated,
                "import static a.A.smake; import static a.A.st; import static a.D.mid;");
    }

    private static AnalysisTestSupport.Ran analyze(
            Path temp, String expression, List<String> deleted, String staticImports) throws Exception {
        return analyze(temp, expression, deleted, List.of(),
                "public Object w(String o) { return o; } public Object v() { return null; }", staticImports);
    }

    private static AnalysisTestSupport.Ran analyze(
            Path temp, String expression, List<String> deleted, List<String> moved, String generated,
            String staticImports) throws Exception {
        String parameter = expression.contains("::") ? "String" : "Opt";
        String parent = "package a; public class B extends C { /*generated*/ }";
        Map<String, String> sources = new HashMap<>(Map.of(
                "a/J.java", "package a; public interface J {}",
                "a/C.java", "package a; public class C implements J {}",
                "a/F.java", "package a; public class F { public F next; public Object go(Object o) { return o; } }",
                "a/A.java", "package a; public class A extends B { public F field; "
                        + "public Object w(Object o) { return o; } public Object z() { return null; } "
                        + "public Object v(Object... o) { return null; } public A self() { return this; } "
                        + "public static Object st(Object o) { return o; } public F make(Object o) { return null; } "
                        + "public static F smake(Object o) { return null; } "
                        + "public static Object mid(Object o) { return o; } }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        %3$s
                        public class T {
                            static Object apply(Function<Object, Object> f) {
                                return f;
                            }
                            Function<%1$s, Object> run(Function<%1$s, Object> g, A a) {
                                return g != null ? g : %2$s;
                            }
                        }
                        """.formatted(parameter, expression, staticImports)));
        sources.put("a/B.java", parent.replace("/*generated*/", generated));
        sources.put("a/S.java", "package a; public class S { public static Object st(Object o) { return o; } }");
        sources.put("a/M.java", "package a; public class M extends A { public static Object mid(String o) { return o; } }");
        sources.put("a/D.java", "package a; public class D extends M { }");
        sources.put("a/K.java", "package a; public interface K { default Object st(Object o) { return o; } }");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        for (String file : deleted) {
            Files.delete(classes.resolve(file));
        }
        List<String> classpath = new ArrayList<>(List.of(classes.toString()));
        if (!moved.isEmpty()) {
            Path jar = temp.resolve("dependency.jar");
            writeJar(jar, classes, moved);
            classpath.add(jar.toString());
        }
        sources.put("a/B.java", parent);
        sources.put("a/S.java", "package a; public class S { }");
        sources.put("a/M.java", "package a; public class M extends A { }");
        sources.put("a/K.java", "package a; public interface K { }");
        Path workspace = temp.resolve("workspace");
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
        metadata.put("classpath", classpath);
        return AnalysisTestSupport.run(workspace, metadata);
    }

    private static void writeJar(Path jar, Path classes, List<String> entries) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (String entry : entries) {
                out.putNextEntry(new JarEntry(entry));
                out.write(Files.readAllBytes(classes.resolve(entry)));
                out.closeEntry();
                Files.delete(classes.resolve(entry));
            }
        }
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
