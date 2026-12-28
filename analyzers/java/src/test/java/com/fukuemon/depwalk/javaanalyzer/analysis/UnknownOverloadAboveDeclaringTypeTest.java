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
        String parameter = expression.contains("::") ? "String" : "Opt";
        String parent = "package a; public class B extends C { /*generated*/ }";
        Map<String, String> sources = new HashMap<>(Map.of(
                "a/J.java", "package a; public interface J {}",
                "a/C.java", "package a; public class C implements J {}",
                "a/F.java", "package a; public class F { public Object go(Object o) { return o; } }",
                "a/A.java", "package a; public class A extends B { public F field; "
                        + "public Object w(Object o) { return o; } public Object z() { return null; } "
                        + "public Object v(Object... o) { return null; } public A self() { return this; } "
                        + "public static Object st(Object o) { return o; } }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        public class T {
                            Function<%1$s, Object> run(Function<%1$s, Object> g, A a) {
                                return g != null ? g : %2$s;
                            }
                        }
                        """.formatted(parameter, expression)));
        sources.put("a/B.java", parent.replace("/*generated*/", generated));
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
