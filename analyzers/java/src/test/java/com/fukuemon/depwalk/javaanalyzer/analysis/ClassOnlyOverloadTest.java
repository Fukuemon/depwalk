package com.fukuemon.depwalk.javaanalyzer.analysis;

import lombok.AllArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ソースと引数の数が競合する、.class にだけある overload の呼び出し")
class ClassOnlyOverloadTest {

    @TempDir
    Path temp;

    @ParameterizedTest(name = "{0}")
    @MethodSource("callsSourceCannotAccept")
    @DisplayName("ソースの overload が引数を受け取れない呼び出しは、通常の設定で .class の側へ線がつながる")
    void linksClassOnlyOverload(String name, Map<String, String> sources, Map<String, String> generated,
            String expectedEdge) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(sources, generated, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).contains(expectedEdge), () -> edges(ran).toString()),
                () -> assertEquals(List.of(), ran.byType("diagnostic"), () -> ran.records().toString()));
    }

    static Stream<Arguments> callsSourceCannotAccept() {
        String toString = "a.Use#run() -> a.Svc#<init>(java.lang.String)";
        String method = "a.Use#run() -> a.Svc#m(java.lang.String)";
        String intM = "Svc m(int a) { return this; }";
        String stringM = "Svc m(String s) { return this; }";
        return Stream.of(
                ctor("クラスの外の new", "Svc(int a) {}", "Svc(String s) {}", "new Svc(\"s\");", toString),
                ctor("null を int に渡せない", "Svc(int a) {}", "Svc(String s) {}", "new Svc(null);", toString),
                ctor("型の上限に合わない", "<T extends Number> Svc(T t) {}", "Svc(String s) {}",
                        "new Svc(\"s\");", toString),
                ctor("ソースが可変長引数", "Svc(int... a) {}", "Svc(String s) {}", "new Svc(\"s\");", toString),
                ctor(".class が可変長引数", "Svc(int a) {}", "Svc(String... s) {}", "new Svc(\"s\", \"t\");",
                        "a.Use#run() -> a.Svc#<init>(java.lang.String[])"),
                ctor("method reference", "Svc(int a) {}", "Svc(String s) {}",
                        "java.util.function.Function<String, Svc> f = Svc::new;", toString),
                ctor("総称型のクラス", "Svc(int a) {}", "Svc(java.util.List<String> l) {}",
                        "java.util.List<String> l = null; new Svc(l);",
                        "a.Use#run() -> a.Svc#<init>(java.util.List)"),
                ctor("メソッド", intM, stringM, "new Svc().m(\"s\");", method),
                Arguments.of("継承した型を受け手にする",
                        Map.of("Svc", type("Svc", intM), "Sub", "package a; public class Sub extends Svc {}",
                                "Use", use("new Sub().m(\"s\");")),
                        Map.of("Svc", type("Svc", intM, stringM)), method),
                Arguments.of("super(...)",
                        Map.of("Svc", type("Svc", "Svc(int a) {}"),
                                "Use", "package a; public class Use extends Svc { Use() { super(\"s\"); } }"),
                        Map.of("Svc", type("Svc", "Svc(int a) {}", "Svc(String s) {}")),
                        "a.Use#<init>() -> a.Svc#<init>(java.lang.String)"),
                Arguments.of("static でない内部クラス",
                        Map.of("Use", type("Use", "class Svc { Svc(int a) {} }", "void run() { new Svc(\"s\"); }")),
                        Map.of("Use", type("Use", "class Svc { Svc(int a) {} Svc(String s) {} }",
                                "void run() { new Svc(\"s\"); }")),
                        "a.Use#run() -> a.Use$Svc#<init>(java.lang.String)"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callsSourceMayAccept")
    @DisplayName("ソースの overload も引数を受け取れる呼び出しは、ソースの側への線のままになる")
    void keepsSourceOverload(String name, Map<String, String> sources, Map<String, String> generated,
            String expectedEdge) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(sources, generated, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(List.of(expectedEdge), edges(ran), () -> ran.records().toString()));
    }

    static Stream<Arguments> callsSourceMayAccept() {
        return Stream.of(
                ctor("Object の仮引数", "Svc(Object o) {}", "Svc(String s) {}", "new Svc(\"s\");",
                        "a.Use#run() -> a.Svc#<init>(java.lang.Object)"),
                ctor("数値の拡大変換", "Svc(long a) {}", "Svc(int a) {}", "new Svc(1);",
                        "a.Use#run() -> a.Svc#<init>(long)"),
                Arguments.of("on-demand の static import にある、受け取れる overload",
                        Map.of("Svc", type("Svc", "static void m(int a) {}"),
                                "Other", type("Other", "public static void m(Object o) {}"),
                                "Use", "package a; import static a.Svc.*; import static a.Other.*;"
                                        + " public class Use { void run() { m(\"s\"); } }"),
                        Map.of("Svc", type("Svc", "static void m(int a) {}", "static void m(String a) {}")),
                        "a.Use#run() -> a.Other#m(java.lang.Object)"));
    }

    @Test
    @DisplayName("this(...) で呼ぶ形と、Lombok が生成する constructor の形も、通常の設定で線がつながる")
    void linksThisInvocationOfLombokConstructor() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("Util", "package a; public class Util { static int helper() { return 1; } }");
        sources.put("Use", use("new Svc(1);"));
        sources.put("Svc", """
                package a;
                @lombok.AllArgsConstructor
                public class Svc {
                  private String name;
                  private final int x = Util.helper();
                  Svc(int a) { this("s"); }
                }
                """);
        Path workspace = writeWorkspace(sources);
        Path classes = temp.resolve("classes");
        String lombokJar = lombokJar();
        compileWithProcessor(classes, lombokJar, qualified(sources));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString(), lombokJar));

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(List.of(
                        "a.Svc#<init>(int) -> a.Svc#<init>(java.lang.String)",
                        "a.Svc#<init>(int) -> a.Util#helper()",
                        "a.Use#run() -> a.Svc#<init>(int)"), edges(ran), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("ソースの overload も引数を受け取れる呼び出しを lambda の中に書くと、線を出さず診断に残す")
    void keepsDiagnosticInsideLambda() throws Exception {
        String svc = type("Svc", "Svc(Object o) {}");
        String opt = type("Opt", "public String s() { return \"\"; }");
        String use = type("Use", "java.util.function.Function<Opt, Object> run("
                + "java.util.function.Function<Opt, Object> g) { return g != null ? g : o -> new Svc(o.s()); }");

        AnalysisTestSupport.Ran ran = analyze(
                Map.of("Svc", svc, "Opt", opt, "Use", use),
                Map.of("Svc", type("Svc", "Svc(Object o) {}", "Svc(String s) {}")),
                false);

        assertNoSvcEdgeAndDiagnostic(ran);
    }

    @Test
    @DisplayName("引数の型が解決できない呼び出しは、線を出さず診断に残す")
    void keepsDiagnosticForUnresolvedArgument() throws Exception {
        Map<String, String> sources = Map.of(
                "Svc", type("Svc", "Svc(int a) { this(Missing.value()); }"),
                "Use", use("new Svc(1);"));
        Map<String, String> generated = Map.of(
                "Svc", type("Svc", "Svc(int a) { this(Missing.value()); }", "Svc(String s) {}"),
                "Missing", type("Missing", "static String value() { return null; }"));
        Path workspace = writeWorkspace(sources);
        Path classes = compile(sources, generated);
        Files.delete(classes.resolve("a/Missing.class"));
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(List.of("a.Use#run() -> a.Svc#<init>(int)"), edges(ran)),
                () -> assertTrue(ran.byType("diagnostic").stream()
                        .anyMatch(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("名前に $ を含む型を受け取る宣言は、.class の同じ宣言と重ねて足さず、ソースの側への線になる")
    void comparesDollarNameAsWhole() throws Exception {
        String use = type("Use", "java.util.function.Function<String, Object> run("
                + "java.util.function.Function<String, Object> g) { return g != null ? g : o -> new Svc(new My$T()); }");

        AnalysisTestSupport.Ran ran = analyze(
                Map.of("My$T", type("My$T"), "Svc", type("Svc", "Svc(My$T t) {}"), "Use", use), Map.of(), true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith("-> a.Svc#<init>(a.My$T)")),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("制約: 引数の型を決める .class も古いと、ソースの overload が受け取れない型とみなし .class の側へ線を出す")
    void limitationStaleArgumentTypeLinksClassOnlyOverload() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("Bean", "package a; public class Bean { int getX() { return 0; } }");
        sources.put("Svc", type("Svc", "Svc(int a) {}"));
        sources.put("Use", use("new Svc(new Bean().getX());"));
        Map<String, String> stale = Map.of(
                "Bean", "package a; public class Bean { String getX() { return null; } }",
                "Svc", type("Svc", "Svc(int a) {}", "Svc(String s) {}"));
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "a/Svc.java", sources.get("Svc"));
        AnalysisTestSupport.writeSource(workspace, "a/Use.java", sources.get("Use"));
        Path classes = compile(sources, stale);

        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).contains("a.Use#run() -> a.Svc#<init>(java.lang.String)"),
                        () -> ran.records().toString()));
    }

    private AnalysisTestSupport.Ran analyze(
            Map<String, String> sources, Map<String, String> generated, boolean strict) throws Exception {
        Path workspace = writeWorkspace(sources);
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(compile(sources, generated));
        if (!strict) {
            metadata.put("allowIncompleteAnalysis", List.of("true"));
        }
        return AnalysisTestSupport.run(workspace, metadata);
    }

    private Path writeWorkspace(Map<String, String> sources) throws Exception {
        Path workspace = temp.resolve("workspace");
        for (Map.Entry<String, String> source : qualified(sources).entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        return workspace;
    }

    /** {@code generated} で差し替えた source を compile した classes を返す。 */
    private Path compile(Map<String, String> sources, Map<String, String> generated) throws Exception {
        Map<String, String> compiled = new LinkedHashMap<>(sources);
        compiled.putAll(generated);
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), qualified(compiled));
        return classes;
    }

    private void compileWithProcessor(Path classes, String processorJar, Map<String, String> sources)
            throws Exception {
        Path build = temp.resolve("build");
        List<String> args = new ArrayList<>(List.of("--release", AnalysisTestSupport.FIXTURE_RELEASE,
                "-classpath", processorJar, "-processorpath", processorJar, "-d", classes.toString()));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(build, source.getKey(), source.getValue());
            args.add(build.resolve(source.getKey()).toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    private static Map<String, String> qualified(Map<String, String> sources) {
        Map<String, String> result = new LinkedHashMap<>();
        sources.forEach((name, source) -> result.put("a/" + name + ".java", source));
        return result;
    }

    private static Arguments ctor(
            String name, String declared, String generated, String body, String expectedEdge) {
        return Arguments.of(name,
                Map.of("Svc", type("Svc", declared), "Use", use(body)),
                Map.of("Svc", type("Svc", declared, generated)),
                expectedEdge);
    }

    private static String type(String name, String... members) {
        return "package a; public class " + name + " { " + String.join(" ", members) + " }";
    }

    private static String use(String body) {
        return type("Use", "void run() { " + body + " }");
    }

    private static void assertNoSvcEdgeAndDiagnostic(AnalysisTestSupport.Ran ran) {
        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("-> a.Svc#")),
                        () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").stream()
                        .anyMatch(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))),
                        () -> ran.records().toString()));
    }

    private static List<String> edges(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(edge -> (edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId")).replace("java:", ""))
                .sorted()
                .toList();
    }

    private static String lombokJar() throws URISyntaxException {
        return Path.of(AllArgsConstructor.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
    }
}
