package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** UTF-8 として読めないソースがあるときの、呼び出しの線と診断を確認する。 */
@DisplayName("UTF-8 でないソースファイル")
class NonUtf8SourceTest {

    private static final String WARNING = "JAVA_SOURCE_NOT_UTF8";

    private static final String OPT = "package a;\npublic class Opt {\n  public String s() { return \"\"; }\n}\n";

    // constraint: 条件式の中の lambda の引数の型は javac の索引でだけ解決するので、索引を使えないと線が出ない。
    private static final String T = "package a;\nimport java.util.function.Function;\npublic class T {\n"
            + "  Function<Opt, Object> run(Function<Opt, Object> g) {\n"
            + "    return g != null ? g : o -> o.s();\n  }\n}\n";

    private static final String T_EDGE = "java:a.T#run(java.util.function.Function) -> java:a.Opt#s()";

    private static final String LATIN = "package a;\n// café\nclass Latin {}\n";

    @Test
    @DisplayName("コメントに Latin-1 のバイトがあるファイルがあっても、ほかのファイルの線を出し、warning を 1 件出す")
    void latin1Comment(@TempDir Path temp) throws Exception {
        Fixture fixture = new Fixture(temp).file("a/Opt.java", OPT).file("a/T.java", T)
                .file("a/Latin.java", LATIN, StandardCharsets.ISO_8859_1);

        AnalysisTestSupport.Ran ran = fixture.run();

        assertReplaced(ran, List.of(T_EDGE), "a/Latin.java");
    }

    static Stream<Arguments> stringLiterals() {
        return Stream.of(
                Arguments.of("Latin-1", "café é".getBytes(StandardCharsets.ISO_8859_1)),
                Arguments.of("Windows-31J", "日本語".getBytes(Charset.forName("windows-31j"))),
                Arguments.of("途中で切れた UTF-8", new byte[] {(byte) 0xE3, (byte) 0x81}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stringLiterals")
    @DisplayName("呼び出しと同じ行の文字列が UTF-8 でなくても、javac の索引の位置が一致する")
    void stringOnTheCallLine(String name, byte[] literal, @TempDir Path temp) throws Exception {
        String caller = "package a;\nimport java.util.function.Function;\npublic class T {\n"
                + "  Function<Opt, Object> run(Function<Opt, Object> g) {\n"
                + "    String x = \"#\"; return g != null ? g : o -> o.s();\n  }\n}\n";
        Fixture fixture = new Fixture(temp).file("a/Opt.java", OPT).file("a/T.java", caller)
                .file("a/Latin.java", LATIN, StandardCharsets.ISO_8859_1)
                .replace("a/T.java", literal);

        AnalysisTestSupport.Ran ran = fixture.run();

        assertReplaced(ran, List.of(T_EDGE), "a/Latin.java", "a/T.java");
    }

    @Test
    @DisplayName("UTF-8 でないファイルの中のメソッド参照は、引数の無い overload に線を出す")
    void methodReference(@TempDir Path temp) throws Exception {
        String element = "package a;\npublic class Element {\n  public String html() { return \"\"; }\n"
                + "  public <T extends Appendable> T html(T a) { return a; }\n}\n";
        String elements = "package a;\nimport java.util.*;\nimport java.util.stream.Collectors;\n"
                + "public class Elements {\n  // café\n  List<Element> l = new ArrayList<>();\n"
                + "  public String html() {\n"
                + "    return l.stream().map(Element::html).collect(Collectors.joining());\n  }\n}\n";
        Fixture fixture = new Fixture(temp).file("a/Element.java", element)
                .file("a/Elements.java", elements, StandardCharsets.ISO_8859_1);

        AnalysisTestSupport.Ran ran = fixture.run();

        assertAll(
                () -> assertTrue(edges(ran).contains("java:a.Elements#html() -> java:a.Element#html()"),
                        () -> ran.records().toString()),
                () -> assertTrue(edges(ran).stream().noneMatch(e -> e.contains("java.lang.Appendable")),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of("a/Elements.java"), warnedPaths(ran), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("生成されるメンバーを持つ型のファイルが UTF-8 でなくても、生成されるメソッドへ線を出す")
    void generatedMember(@TempDir Path temp) throws Exception {
        Fixture fixture = new Fixture(temp)
                .file("a/Opt.java", "package a;\n// café\npublic class Opt {\n}\n", StandardCharsets.ISO_8859_1)
                .compiledAs("a/Opt.java", OPT)
                .file("a/T.java", T);

        AnalysisTestSupport.Ran ran = fixture.run();

        assertReplaced(ran, List.of(T_EDGE), "a/Opt.java");
    }

    @Test
    @DisplayName("workspace の外を指す symlink のファイルは、workspace の中の path で warning を出す")
    void symlinkOutsideWorkspace(@TempDir Path temp) throws Exception {
        Fixture fixture = new Fixture(temp).file("a/Opt.java", OPT).file("a/T.java", T);
        Path target = temp.resolve("outside/Latin.java");
        Files.createDirectories(target.getParent());
        Files.write(target, LATIN.getBytes(StandardCharsets.ISO_8859_1));
        Files.createSymbolicLink(temp.resolve("workspace/a/Latin.java"), target);

        AnalysisTestSupport.Ran ran = fixture.run();

        assertReplaced(ran, List.of(T_EDGE), "a/Latin.java");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("utf8")
    @DisplayName("ソースが全て UTF-8 のときは、BOM があっても warning を出さず線を出す")
    void utf8Source(String name, String prefix, @TempDir Path temp) throws Exception {
        String local = "package a;\n// café 表\npublic class U {\n  static void g() {}\n  void run() { g(); }\n}\n";
        Fixture fixture = new Fixture(temp).file("a/Opt.java", OPT).file("a/T.java", T)
                .file("a/U.java", prefix + local)
                // constraint: javac は BOM のあるソースをコンパイルできないので、classes は BOM の無い内容から作る。
                .compiledAs("a/U.java", local);

        AnalysisTestSupport.Ran ran = fixture.run();

        assertReplaced(ran, List.of(T_EDGE, "java:a.U#run() -> java:a.U#g()"));
    }

    static Stream<Arguments> utf8() {
        return Stream.of(Arguments.of("BOM なし", ""), Arguments.of("BOM あり", "\uFEFF"));
    }

    @Test
    @DisplayName("識別子に UTF-8 でないバイトがあるときは、JAVA_PARSE_ERROR で失敗する")
    void identifier(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.writeSource(temp, "a/T.java", "package a;\nclass T {}\n");
        Files.write(temp.resolve("a/T.java"),
                "package a;\nclass T { void café() {} }\n".getBytes(StandardCharsets.ISO_8859_1));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(temp, AnalysisTestSupport.classpathMetadata());

        assertEquals(List.of("JAVA_PARSE_ERROR"),
                ran.byType("error").stream().map(e -> e.get("code")).toList(), () -> ran.records().toString());
    }

    static Stream<Arguments> brokenAfterReplacing() {
        return Stream.of(
                Arguments.of("char のリテラルが閉じない",
                        "public A get(String s) { return null; }\n  char c = 'あ';\n"
                                + "  public B get(Object o) { return null; }",
                        "get(\"x\")"),
                Arguments.of("record の要素の名前が識別子にならない",
                        "public A a() { return null; }\n  public record R(String 名, int 数) {}", "a()"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("brokenAfterReplacing")
    @DisplayName("exclude したビルド済みのファイルが、置き換えると構文の誤りになるときは、呼び出しの線を残す")
    void brokenExcludedDependency(String name, String members, String call, @TempDir Path temp) throws Exception {
        String dependency = "package a;\npublic class Dep {\n  " + members + "\n}\n";
        Fixture fixture = new Fixture(temp)
                .file("a/A.java", "package a;\npublic class A { public void foo() {} }\n")
                .file("a/B.java", "package a;\npublic class B { public void foo() {} }\n")
                .file("a/Dep.java", dependency, Charset.forName("windows-31j"))
                .file("a/T.java", "package a;\npublic class T { void run() { new Dep()." + call + ".foo(); } }\n");

        AnalysisTestSupport.Ran ran = fixture.run(List.of("a/Dep.java"));

        assertAll(
                () -> assertTrue(edges(ran).contains("java:a.T#run() -> java:a.A#foo()"),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of("a/Dep.java"), warnedPaths(ran), () -> ran.records().toString()),
                () -> assertEquals(0, ran.exitCode()));
    }

    private static List<String> edges(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(edge -> edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId"))
                .sorted()
                .toList();
    }

    private static List<Object> warnedPaths(AnalysisTestSupport.Ran ran) {
        return ran.byType("diagnostic").stream()
                .filter(d -> WARNING.equals(d.get("code")))
                .map(d -> AnalysisTestSupport.<Map<String, Object>>field(d, "sourceLocation").get("path"))
                .toList();
    }

    private static void assertReplaced(AnalysisTestSupport.Ran ran, List<String> edges, String... paths) {
        assertAll(
                () -> assertEquals(edges, edges(ran), () -> ran.records().toString()),
                () -> assertEquals(List.of(paths), warnedPaths(ran), () -> ran.records().toString()),
                () -> assertEquals(List.of(),
                        ran.byType("diagnostic").stream().filter(d -> !WARNING.equals(d.get("code"))).toList()),
                () -> ran.byType("diagnostic").forEach(warning -> {
                    assertEquals("warning", warning.get("severity"));
                    assertNull(warning.get("omission"));
                    assertTrue(((String) warning.get("message")).contains(
                            (String) AnalysisTestSupport.<Map<String, Object>>field(warning, "sourceLocation")
                                    .get("path")));
                }),
                () -> assertTrue(ran.stderr().contains("javacMismatch=0"), ran::stderr),
                () -> assertEquals(0, ran.exitCode()));
    }

    /** workspace のソースと、それを UTF-8 としてコンパイルした classes の組。 */
    private static final class Fixture {

        private final Path temp;
        private final Map<String, String> compiled = new LinkedHashMap<>();

        Fixture(Path temp) {
            this.temp = temp;
        }

        Fixture file(String path, String source) throws Exception {
            return file(path, source, StandardCharsets.UTF_8);
        }

        Fixture file(String path, String source, Charset charset) throws Exception {
            compiled.put(path, source);
            AnalysisTestSupport.writeSource(temp.resolve("workspace"), path, source);
            Files.write(temp.resolve("workspace/" + path), source.getBytes(charset));
            return this;
        }

        /** {@code path} の {@code .class} を、ソースと違う内容から作る。 */
        Fixture compiledAs(String path, String source) {
            compiled.put(path, source);
            return this;
        }

        /** workspace の {@code path} の {@code #} を {@code bytes} に置き換える。 */
        Fixture replace(String path, byte[] bytes) throws Exception {
            Path file = temp.resolve("workspace/" + path);
            String[] parts = Files.readString(file).split("#", 2);
            var out = new java.io.ByteArrayOutputStream();
            out.write(parts[0].getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.write(parts[1].getBytes(StandardCharsets.UTF_8));
            Files.write(file, out.toByteArray());
            return this;
        }

        AnalysisTestSupport.Ran run() throws Exception {
            return run(null);
        }

        AnalysisTestSupport.Ran run(List<String> exclude) throws Exception {
            Path classes = temp.resolve("classes");
            AnalysisTestSupport.compileFixture(temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE,
                    List.of(), compiled);
            Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
            // constraint: classes があると SootUp の warning は出ないので、診断は UTF-8 の warning だけになる。
            return AnalysisTestSupport.run(temp.resolve("workspace"), metadata, null, exclude, null, null);
        }
    }
}
