package com.fukuemon.depwalk.javaanalyzer.analysis;

import lombok.AllArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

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
            List<String> expectedSvcEdges) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(sources, generated, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(expectedSvcEdges, svcEdges(ran), () -> edges(ran).toString()),
                () -> assertEquals(List.of(), ran.byType("diagnostic"), () -> ran.records().toString()));
    }

    static Stream<Arguments> callsSourceCannotAccept() {
        String toString = "a.Use#run() -> a.Svc#<init>(java.lang.String)";
        String method = "a.Use#run() -> a.Svc#m(java.lang.String)";
        List<String> methodEdges = List.of("a.Use#run() -> a.Svc#<init>()", method);
        String intM = "Svc m(int a) { return this; }";
        String intKey = "static int key(int a) { return 0; }";
        String stringKey = "static int key(String s) { return 0; }";
        String keyEdge = "a.Use#run() -> a.Svc#key(java.lang.String)";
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
                Arguments.of("メソッド",
                        Map.of("Svc", type("Svc", intM), "Use", use("new Svc().m(\"s\");")),
                        Map.of("Svc", type("Svc", intM, stringM)), methodEdges),
                Arguments.of("継承した型を受け手にする",
                        Map.of("Svc", type("Svc", intM), "Sub", "package a; public class Sub extends Svc {}",
                                "Use", use("new Sub().m(\"s\");")),
                        Map.of("Svc", type("Svc", intM, stringM)), List.of(method)),
                Arguments.of("super(...)",
                        Map.of("Svc", type("Svc", "Svc(int a) {}"),
                                "Use", "package a; public class Use extends Svc { Use() { super(\"s\"); } }"),
                        Map.of("Svc", type("Svc", "Svc(int a) {}", "Svc(String s) {}")),
                        List.of("a.Use#<init>() -> a.Svc#<init>(java.lang.String)")),
                Arguments.of("static でない内部クラス",
                        Map.of("Use", type("Use", "class Svc { Svc(int a) {} }", "void run() { new Svc(\"s\"); }")),
                        Map.of("Use", type("Use", "class Svc { Svc(int a) {} Svc(String s) {} }",
                                "void run() { new Svc(\"s\"); }")),
                        List.of("a.Use#run() -> a.Use$Svc#<init>(java.lang.String)")),
                call("Stream の map に渡す method reference", intKey, stringKey,
                        "java.util.stream.Stream.of(\"s\").map(Svc::key);", keyEdge),
                call("型引数を明示した呼び出しに渡す method reference", intKey, stringKey,
                        "Use.<String>take(Svc::key);", keyEdge,
                        "static <T> void take(java.util.function.Consumer<T> c) {}"),
                call("return する method reference", intKey, stringKey, "", "a.Use#get() -> a.Svc#key(java.lang.String)",
                        "java.util.function.Consumer<String> get() { return Svc::key; }"),
                call("代入する method reference", intKey, stringKey, "sink = Svc::key;", keyEdge,
                        "java.util.function.Consumer<String> sink;"),
                Arguments.of("総称型の親のメソッドを override した引数",
                        Map.of("Svc", type("Svc", intKey), "P",
                                "package a; public class P<T> { void take(java.util.function.Consumer<T> c) {} }",
                                "Q", "package a; public class Q extends P<String> {"
                                        + " @Override void take(java.util.function.Consumer<String> c) {} }",
                                "Use", use("new Q().take(Svc::key);")),
                        Map.of("Svc", type("Svc", intKey, stringKey)), List.of(keyEdge)),
                call("cast する method reference", intKey, stringKey,
                        "Object o = (java.util.function.Consumer<String>) (Svc::key);", keyEdge),
                call("constructor に渡す method reference", intKey, stringKey, "new Use(Svc::key);", keyEdge,
                        "Use() {}", "Use(java.util.function.Consumer<String> c) {}"),
                call("可変長引数の仮引数に渡す method reference", intKey, stringKey, "take(Svc::key);", keyEdge,
                        "@SafeVarargs static void take(java.util.function.Consumer<String>... c) {}"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callsSourceMayAccept")
    @DisplayName("ソースの overload も引数を受け取れる呼び出しは、ソースの側への線のままになる")
    void keepsSourceOverload(String name, Map<String, String> sources, Map<String, String> generated,
            List<String> expectedEdges) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(sources, generated, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(expectedEdges, edges(ran), () -> ran.records().toString()));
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
                        List.of("a.Use#run() -> a.Other#m(java.lang.Object)")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callsResolvedToSource")
    @DisplayName("ソースの overload が受け取れるかもしれない呼び出しは、探す型と式の形によらずソースの側への線になる")
    void keepsSourceEdges(String name, Map<String, String> sources, Map<String, String> generated,
            List<String> expectedEdges) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(sources, generated, true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(expectedEdges, edges(ran), () -> ran.records().toString()));
    }

    static Stream<Arguments> callsResolvedToSource() {
        String intM = "void m(int a) {}";
        String stringM = "void m(String a) {}";
        String iface = "package a; public interface I { default void m(Object a) {} }";
        String sub = "package a; public class Sub extends Svc implements I {}";
        String stringKey = "static int key(String s) { return 0; }";
        String objectKey = "static int key(Object s) { return 0; }";
        String consumer = "static <T> void take(java.util.function.Consumer<T> c) {}";
        String take = "a.Use#run() -> a.Use#take(java.util.function.Consumer)";
        String keyEdge = "a.Use#run() -> a.Svc#key(java.lang.String)";
        return Stream.of(
                Arguments.of("受け手の型の overload",
                        Map.of("Svc", type("Svc", intM), "I", iface, "Sub", sub, "Use", use("new Sub().m(\"s\");")),
                        Map.of("Svc", type("Svc", intM, stringM)),
                        List.of("a.Use#run() -> a.I#m(java.lang.Object)", "a.Use#run() -> a.Sub#<init>()")),
                Arguments.of("supertype の overload",
                        Map.of("Svc", "package a; public class Svc extends P { void m(int a) {} }",
                                "P", type("P", "void m(Object a) {}"), "Use", use("new Svc().m(\"s\");")),
                        Map.of("Svc", "package a; public class Svc extends P { void m(int a) {} void m(String a) {} }"),
                        List.of("a.Use#run() -> a.P#m(java.lang.Object)", "a.Use#run() -> a.Svc#<init>()")),
                Arguments.of("囲むクラスの overload",
                        Map.of("Svc", type("Svc", intM), "Use", type("Use",
                                "void run() { class L extends Svc { void m(Object a) {} void r() { m(\"s\"); } } }")),
                        Map.of("Svc", type("Svc", intM, stringM)),
                        List.of("a.Use$1L#r() -> a.Use$1L#m(java.lang.Object)")),
                Arguments.of("lambda と method reference の引数",
                        Map.of("Svc", type("Svc", "static void m(java.util.function.Consumer<String> a) {}"),
                                "C2", "package a; public interface C2 extends java.util.function.Consumer<String> {}",
                                "Use", type("Use", "static void id(Object o) {}", "void run() { Svc.m(Use::id); }")),
                        Map.of("Svc", type("Svc", "static void m(java.util.function.Consumer<String> a) {}",
                                "static void m(C2 a) {}")),
                        List.of("a.Use#run() -> a.Svc#m(java.util.function.Consumer)",
                                "a.Use#run() -> a.Use#id(java.lang.Object)")),
                generic("総称型の仮引数に渡す method reference", stringKey, objectKey, "take(Svc::key);",
                        List.of(keyEdge, take), consumer),
                generic("総称型の仮引数に渡す constructor reference", "Svc(String s) {}", "Svc(Object o) {}",
                        "take(Svc::new);",
                        List.of("a.Use#run() -> a.Svc#<init>(java.lang.String)",
                                "a.Use#run() -> a.Use#take(java.util.function.Function)"),
                        "static <T> void take(java.util.function.Function<T, Svc> f) {}"),
                generic("総称型の仮引数に渡す、式を受け手にした method reference",
                        "int key(String s) { return 0; }", "int key(Object s) { return 0; }", "take(new Svc()::key);",
                        List.of("a.Use#run() -> a.Svc#<init>()", keyEdge, take), consumer),
                generic("上限のある型引数の仮引数に渡す method reference",
                        "static int key(Integer s) { return 0; }", "static int key(Number s) { return 0; }",
                        "take(Svc::key);", List.of("a.Use#run() -> a.Svc#key(java.lang.Integer)", take),
                        "static <T extends Number> void take(java.util.function.Consumer<T> c) {}"),
                Arguments.of("diamond の constructor に渡す method reference",
                        Map.of("Svc", type("Svc", stringKey),
                                "Box", "package a; public class Box<T> { Box(java.util.function.Consumer<T> c) {} }",
                                "Use", use("new Box<>(Svc::key);")),
                        Map.of("Svc", type("Svc", stringKey, objectKey)),
                        List.of("a.Use#run() -> a.Box#<init>(java.util.function.Consumer)", keyEdge)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callsLeftUnresolved")
    @DisplayName("型の推論や外側の呼び出しで結果が変わり得る呼び出しは、.class の側へ線を出さず診断に残す")
    void keepsDiagnostic(String name, String declared, String generated, String body, String member,
            String forbiddenCallee) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                Map.of("Svc", type("Svc", declared), "Util", type("Util", "static <T> T id(T t) { return t; }"),
                        "Use", type("Use", member, "void run() { " + body + " }")),
                Map.of("Svc", type("Svc", declared, generated)),
                false);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).stream().noneMatch(edge -> edge.endsWith("-> " + forbiddenCallee)
                        || edge.endsWith("-> a.Use#pr(java.lang.Object)")), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").stream()
                        .anyMatch(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))),
                        () -> ran.records().toString()));
    }

    static Stream<Arguments> callsLeftUnresolved() {
        String stringKey = "static int key(String s) { return 0; }";
        String objectKey = "static int key(Object s) { return 0; }";
        String intKey = "static int key(int a) { return 0; }";
        String byObject = "a.Svc#key(java.lang.Object)";
        String byString = "a.Svc#key(java.lang.String)";
        String consumer = "static <T> void take(java.util.function.Consumer<T> c) {}";
        String first = "static <T> T first(java.util.function.Consumer<T> c) { return null; }"
                + " static void pr(Object o) {} static void pr(String o) {}";
        return Stream.of(
                Arguments.of("型引数を持つメソッドの結果", "Svc(int a) {}", "Svc(String s) {}",
                        "new Svc(Util.id(\"s\"));", "", "a.Svc#<init>(java.lang.String)"),
                Arguments.of("comparing の結果をつなぐ", stringKey, objectKey,
                        "java.util.Comparator.comparing(Svc::key).reversed();", "", byObject),
                Arguments.of("var に受ける groupingBy", stringKey, objectKey,
                        "var c = java.util.stream.Collectors.groupingBy(Svc::key);", "", byObject),
                Arguments.of("lambda が返す", stringKey, objectKey, "sup(() -> Svc::key);",
                        "static <T> void sup(java.util.function.Supplier<java.util.function.Consumer<T>> c) {}",
                        byObject),
                Arguments.of("lambda の block が return する", stringKey, objectKey, "sup(() -> { return Svc::key; });",
                        "static <T> void sup(java.util.function.Supplier<java.util.function.Consumer<T>> c) {}",
                        byObject),
                Arguments.of("括弧で囲む", stringKey, objectKey, "take((Svc::key));", consumer, byObject),
                Arguments.of("条件式の側", stringKey, objectKey, "take(Math.random() > 1 ? Svc::key : null);",
                        consumer, byObject),
                Arguments.of("var に受けた結果を渡す", stringKey, objectKey, "var x = first(Svc::key); pr(x);", first,
                        byObject),
                Arguments.of("var を 2 段通す", stringKey, objectKey,
                        "var x = first(Svc::key); var y = x; pr(y);", first, byObject),
                Arguments.of("外側のメソッドに overload がある", intKey, stringKey, "take(Svc::key);",
                        "static void take(java.util.function.Consumer<String> c) {}"
                                + " static void take(java.util.function.Supplier<String> c) {}", byString),
                Arguments.of("別の引数が型引数を決める", intKey, stringKey, "take(Svc::key, \"s\");",
                        "static <T> void take(java.util.function.Consumer<T> c, T t) {}", byString),
                Arguments.of("switch 式の側", intKey, stringKey,
                        "java.util.function.Consumer<String> c = switch (1) { default -> Svc::key; };", "", byString));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("referencesChoosingSource")
    @DisplayName("method reference がソースの宣言を選ぶ形でも、型の推論がスタブの有無で変わるなら、周りの線は誤らない")
    void keepsSurroundingEdges(String name, String use, List<String> forbiddenCallees) throws Exception {
        String byObject = "static String a(Object o) { return null; }";
        String key = "static int key(String s) { return 0; }";

        AnalysisTestSupport.Ran ran = analyze(
                Map.of("Svc", type("Svc", byObject, key), "Use", use),
                Map.of("Svc", type("Svc", byObject, key, "static Integer a(Integer o) { return null; }",
                        "static int key(Object s) { return 0; }")),
                false);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).stream()
                        .noneMatch(edge -> forbiddenCallees.stream().anyMatch(edge::endsWith)),
                        () -> ran.records().toString()));
    }

    static Stream<Arguments> referencesChoosingSource() {
        String first = "static <T> T first(java.util.function.UnaryOperator<T> c) { return null; }";
        String pr = "static void pr(Object o) {} static void pr(String o) {}";
        String mk = "static <T> H<T> mk(java.util.function.UnaryOperator<T> c) { return null; }";
        List<String> wrongPr = List.of("-> a.Use#pr(java.lang.Object)");
        List<String> wrongKey = List.of("-> a.Svc#key(java.lang.Object)");
        return Stream.of(
                Arguments.of("var に受ける", type("Use", first, pr, "void run() { var x = first(Svc::a); pr(x); }"),
                        wrongPr),
                Arguments.of("受け手の型が前の method reference で決まるつなぎ",
                        type("Use", "static class H<T> { void go(java.util.function.Consumer<T> c) {} }", mk,
                                "void run() { mk(Svc::a).go(Svc::key); }"), wrongKey),
                Arguments.of("lambda の中の var",
                        type("Use", first, pr, "void run() { Runnable r = () -> { var x = first(Svc::a); pr(x); }; }"),
                        wrongPr),
                Arguments.of("拡張 for の var",
                        type("Use", "static <T> java.util.List<T> list(java.util.function.Function<T, T> c)"
                                + " { return null; }", pr, "void run() { for (var x : list(Svc::a)) { pr(x); } }"),
                        wrongPr),
                Arguments.of("別の lambda の引数",
                        type("Use", "static <T> void two(java.util.function.UnaryOperator<T> c,"
                                + " java.util.function.Consumer<T> d) {}", pr,
                                "void run() { two(Svc::a, y -> pr(y)); }"), wrongPr),
                Arguments.of("var に受けた受け手の field への代入",
                        type("Use", "static class H<T> { java.util.function.Consumer<T> f; }", mk,
                                "void run() { var h = mk(Svc::a); h.f = Svc::key; }"), wrongKey));
    }

    @Test
    @DisplayName("親から継いだソースの宣言を method reference が選んでも、子のスタブで推論が変わるなら、周りの線は誤らない")
    void keepsSurroundingEdgesOfInheritedSource() throws Exception {
        String own = "static String a(CharSequence o) { return null; }";
        String use = type("Use", "static <T> T first(java.util.function.UnaryOperator<T> c) { return null; }",
                "static void pr(Object o) {}", "static void pr(CharSequence o) {}",
                "void run() { var x = first(Svc::a); pr(x); }");

        AnalysisTestSupport.Ran ran = analyze(
                Map.of("Svc", "package a; public class Svc extends P { " + own + " }",
                        "P", type("P", "static String a(Object o) { return null; }"), "Use", use),
                Map.of("Svc", "package a; public class Svc extends P { " + own
                        + " static Integer a(Integer o) { return null; } }"),
                false);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(edges(ran).stream().noneMatch(edge -> edge.endsWith("-> a.Use#pr(java.lang.Object)")),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"import static a.A.*; import static a.B.*;",
            "import static a.A.take; import static a.B.take;"})
    @DisplayName("仮引数の erasure が同じ別のメソッドは別の候補に数え、外側の呼び出し先と参照先を誤らない")
    void countsMethodsWithSameErasureSeparately(String imports) throws Exception {
        String key = "static int key(int s) { return 0; }";

        AnalysisTestSupport.Ran ran = analyze(
                Map.of("Svc", type("Svc", key),
                        "A", type("A", "static <T> void take(java.util.function.Consumer<T> c) {}"),
                        "B", type("B", "static void take(java.util.function.Consumer<String> c) {}"),
                        "Use", "package a; " + imports + " public class Use { void run() { take(Svc::key); } }"),
                Map.of("Svc", type("Svc", key, "static int key(String s) { return 0; }")),
                true);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertEquals(List.of(
                        "a.Use#run() -> a.A#take(java.util.function.Consumer)",
                        "a.Use#run() -> a.Svc#key(int)"), edges(ran), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("method reference の最初の引数を受け手にする解釈でソースの overload が受け取れると、.class の側へ線を出さない")
    void keepsDiagnosticForUnboundReference() throws Exception {
        String intM = "void m(int a) {}";

        AnalysisTestSupport.Ran ran = analyze(
                Map.of("Svc", type("Svc", intM),
                        "I", "package a; public interface I { default void m(Object a) {} }",
                        "Sub", "package a; public class Sub extends Svc implements I {}",
                        "Use", use("java.util.function.BiConsumer<Sub, String> c = Sub::m;")),
                Map.of("Svc", type("Svc", intM, "void m(String a) {}")),
                false);

        assertNoSvcEdgeAndDiagnostic(ran);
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
                        "a.Svc#<init>(java.lang.String) -> a.Util#helper()",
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

        Map<String, Object> strictMetadata = AnalysisTestSupport.classesDirMetadata(classes);
        AnalysisTestSupport.Ran strict = AnalysisTestSupport.run(workspace, strictMetadata);
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertAll(
                () -> assertEquals(1, strict.exitCode(), () -> strict.records().toString()),
                () -> assertTrue(strict.byType("error").stream()
                        .flatMap(error -> AnalysisTestSupport.<List<Map<String, Object>>>field(error, "details")
                                .stream())
                        .anyMatch(detail -> "this".equals(AnalysisTestSupport.metadataOf(detail).get("target"))
                                && "unresolved-constructor-call".equals(
                                        AnalysisTestSupport.metadataOf(detail).get("reason"))),
                        () -> strict.records().toString()),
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
                List.of(expectedEdge));
    }

    private static Arguments call(
            String name, String declared, String generated, String body, String expectedEdge, String... members) {
        List<String> use = new ArrayList<>(List.of(members));
        use.add("void run() { " + body + " }");
        return Arguments.of(name,
                Map.of("Svc", type("Svc", declared), "Use", type("Use", use.toArray(String[]::new))),
                Map.of("Svc", type("Svc", declared, generated)),
                Stream.of(expectedEdge).toList());
    }

    private static Arguments generic(String name, String declared, String generated, String body,
            List<String> expectedEdges, String member) {
        return Arguments.of(name,
                Map.of("Svc", type("Svc", declared),
                        "Use", type("Use", member, "void run() { " + body + " }")),
                Map.of("Svc", type("Svc", declared, generated)),
                expectedEdges);
    }

    private static List<String> svcEdges(AnalysisTestSupport.Ran ran) {
        return edges(ran).stream()
                .filter(edge -> edge.contains("-> a.Svc#") || edge.contains("-> a.Use$Svc#"))
                .toList();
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
