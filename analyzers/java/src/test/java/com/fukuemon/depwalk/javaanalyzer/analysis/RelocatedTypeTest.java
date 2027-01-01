package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** 型が、型の名前と違うファイルにある形を確認する。 */
@DisplayName("型の名前と違うファイルにある型と、呼び出し先")
class RelocatedTypeTest {

    private static final String EXT =
            "package ext; public class Own0 { public static void h() {} public static class In { public static void g() {} } }";

    private static final String OWN = "class Own0 { static void h() {} static class In { static void g() {} } }";

    private static final String SECONDARY = "p0/src/d/Zpkg.java";

    private static final String CALL = "Own0.h(); Runnable r = true ? () -> Own0.h() : null;";

    private static final String OWN_EDGE = "java:d.Use#u() -> java:d.Own0#h()";

    private static final String EXT_EDGE = "java:d.Use#u() -> java:ext.Own0#h()";

    private static final IntPredicate NONE_BUILT = project -> false;

    private static final IntPredicate ALL_BUILT = project -> true;

    private static final IntPredicate ONLY_DEPENDENTS_BUILT = project -> project > 0;

    /** 依存の順に並ぶ project の、ファイルと内容。 */
    private static Map<String, String> sources(String file, String declaration, String imports, String body) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("p0/src/ext/Own0.java", EXT);
        sources.put(file, "package d;\n" + (file.endsWith("Zpkg.java") ? "public class Zpkg {}\n" : "") + declaration);
        sources.put("p1/src/d/Use.java",
                "package d; " + imports + " public class Use { void u() { " + body + " } }");
        return sources;
    }

    private static Arguments shape(String name, Map<String, String> sources, String... edges) {
        return Arguments.of(name, sources, List.of(edges));
    }

    static Stream<Arguments> shapes() {
        Map<String, String> twoSteps = sources(SECONDARY, OWN, "import ext.*;", CALL);
        twoSteps.put("p1/src/d/Mid.java", "package d; public class Mid {}");
        twoSteps.put("p2/src/d/Use.java", twoSteps.remove("p1/src/d/Use.java"));
        Map<String, String> signature = sources(SECONDARY, OWN, "", "new Factory().make().h();");
        signature.put("p0/src/d/Factory.java",
                "package d; import ext.*; public class Factory { public Own0 make() { return null; } }");
        Map<String, String> sameProject = sources("p1/src/d/Zpkg.java", OWN, "import ext.*;", CALL);
        return Stream.of(
                shape("package-info.java の型", sources("p0/src/d/package-info.java", OWN, "import ext.*;", CALL),
                        OWN_EDGE),
                shape("別の名前のファイルの 2 番目の型", sources(SECONDARY, OWN, "import ext.*;", CALL), OWN_EDGE),
                shape("入れ子の型",
                        sources(SECONDARY, OWN, "import ext.*;",
                                "Own0.In.g(); Runnable r = true ? () -> Own0.In.g() : null;"),
                        "java:d.Use#u() -> java:d.Own0$In#g()"),
                shape("依存が 2 段", twoSteps, OWN_EDGE),
                shape("依存の signature の型", signature,
                        "java:d.Use#u() -> java:d.Factory#<init>()",
                        "java:d.Use#u() -> java:d.Factory#make()",
                        OWN_EDGE),
                shape("package の宣言とディレクトリが違う型",
                        sources("p0/src/other/Odd.java", OWN, "import ext.*;", CALL), OWN_EDGE),
                shape("java.lang と同じ名前の型",
                        sources(SECONDARY, "class Math { static int abs(int i) { return i; } }", "", "Math.abs(1);"),
                        "java:d.Use#u() -> java:d.Math#abs(int)"),
                shape("単一の import", sources(SECONDARY, OWN, "import ext.Own0;", CALL), EXT_EDGE),
                shape("import が無い", sources(SECONDARY, OWN, "", CALL), OWN_EDGE),
                shape("同じ project の型", sameProject, OWN_EDGE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    @DisplayName("依存が未ビルドでも、Java の優先の順の型へ線を出す")
    void unbuilt(String name, Map<String, String> sources, List<String> edges, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, sources, NONE_BUILT, null);

        assertEdges(edges, ran);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    @DisplayName("全てビルド済みなら、Java の優先の順の型へ線を出す")
    void built(String name, Map<String, String> sources, List<String> edges, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, sources, ALL_BUILT, null);

        assertEdges(edges, ran);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    @DisplayName("依存される p0 だけが未ビルドでも、Java の優先の順の型へ線を出す")
    void onlyDependencyUnbuilt(String name, Map<String, String> sources, List<String> edges, @TempDir Path temp)
            throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, sources, ONLY_DEPENDENTS_BUILT, null);

        assertEdges(edges, ran);
    }

    static Stream<Arguments> excluded() {
        return Stream.of(
                Arguments.of("型の名前のファイル", "p0/src/d/Own0.java", "public " + OWN),
                Arguments.of("別の名前のファイル", SECONDARY, OWN));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("excluded")
    @DisplayName("exclude で外したファイルの型は、import * の型に置き換えない")
    void excludedType(String name, String file, String declaration, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran =
                run(temp, sources(file, declaration, "import ext.*;", CALL), NONE_BUILT, List.of(file));

        assertEdges(List.of(), ran);
    }

    @Test
    @DisplayName(".class がある型は .class から読み、.class にだけあるメソッドの線を残す")
    void compiledTypeKeepsClassOnlyMember(@TempDir Path temp) throws Exception {
        // constraint: 型を別の名前のファイルに置くと、同じ入力でも実行ごとに線の数が変わるので、package-info.java に置く。
        String file = "p0/src/d/package-info.java";
        String member = "default Own0 %s() { return this; } ";
        Map<String, String> sources = sources(
                file, "interface Own0 { " + member.formatted("plain") + member.formatted("generated") + "}", "",
                "Own0 o = null; o.generated().plain();");
        Map<String, String> stale = new LinkedHashMap<>(sources);
        stale.put(file, stale.get(file).replace(member.formatted("generated"), ""));

        AnalysisTestSupport.Ran ran = run(temp, sources, new Layout(ALL_BUILT).rewritten(stale));

        assertEdges(List.of("java:d.Use#u() -> java:d.Own0#generated()", "java:d.Use#u() -> java:d.Own0#plain()"),
                ran);
    }

    @Test
    @DisplayName("依存に読めないファイルがあっても、ほかのファイルの型へ線を出す")
    void unreadableDependencyFile(@TempDir Path temp) throws Exception {
        // constraint: 条件式の中の lambda の引数の型は javac の索引でだけ解決するので、索引を使えないと線が出ない。
        Map<String, String> sources = sources(SECONDARY, "class Own0 { Own0 self() { return this; } }", "", "");
        // constraint: JavaParser は同じディレクトリの読めないファイルで型の解決に失敗する。呼び出し元の署名に型を書くと、
        // javac の索引を引く前に呼び出し元の解決で失敗するので、型は本体にだけ書く。
        sources.put("p1/src/d/Use.java", "package d; public class Use { Object run(boolean b) {"
                + " java.util.function.Function<Own0, Object> g = null;"
                + " return b ? g : (java.util.function.Function<Own0, Object>) o -> o.self(); } }");
        String broken = "p0/src/d/Broken.java";
        sources.put(broken, "package d; class Broken {}");
        // constraint: 解析の対象のファイルは JavaParser が先に読んで失敗するので、対象から外す。
        Layout layout = new Layout(NONE_BUILT).exclude(List.of(broken)).unreadable(broken);

        AnalysisTestSupport.Ran ran = run(temp, sources, layout);

        assertTrue(
                ran.byType("callEdge").stream()
                        .anyMatch(edge -> "java:d.Own0#self()".equals(edge.get("calleeMethodId"))),
                () -> ran.records().toString());
    }

    static Stream<Arguments> nonUtf8Dependency() {
        return Stream.of(
                Arguments.of("型の名前と違うファイル", SECONDARY, new Layout(NONE_BUILT), List.of(OWN_EDGE)),
                Arguments.of("型の名前のファイル", "p0/src/d/Own0.java", new Layout(NONE_BUILT), List.of(OWN_EDGE)),
                Arguments.of("exclude した型の名前と違うファイル", SECONDARY,
                        new Layout(NONE_BUILT).exclude(List.of(SECONDARY)), List.of()),
                Arguments.of("exclude した workspace の外への symlink", SECONDARY,
                        new Layout(NONE_BUILT).exclude(List.of(SECONDARY)).linkedOutside(SECONDARY), List.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonUtf8Dependency")
    @DisplayName("依存のファイルが UTF-8 でないときは、同じ単純名の別の型へ線を出さず、warning を 1 件出す")
    void nonUtf8DependencyFile(
            String name, String file, Layout layout, List<String> edges, @TempDir Path temp) throws Exception {
        Map<String, String> sources = sources(file, "// café\n" + OWN, "import ext.*;", CALL);

        AnalysisTestSupport.Ran ran = run(temp, sources, layout.latin1(file));

        List<Object> warned = ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_SOURCE_NOT_UTF8".equals(d.get("code")))
                .map(d -> AnalysisTestSupport.<Map<String, Object>>field(d, "sourceLocation").get("path"))
                .toList();
        assertAll(
                // constraint: exclude した型は解析の対象の外になるので、線を出さない。
                () -> assertEquals(edges,
                        ran.byType("callEdge").stream()
                                .map(edge -> edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId"))
                                .distinct()
                                .toList(),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of(file), warned, () -> ran.records().toString()),
                () -> assertEquals(0, ran.exitCode()));
    }

    @Test
    @DisplayName("ビルド済みの依存の UTF-8 でないファイルに生成されるメンバーがあるときは、そのメソッドへ線を出す")
    void generatedMemberInNonUtf8Dependency(@TempDir Path temp) throws Exception {
        String file = "p0/src/d/Opt.java";
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put(file, "package d;\n// café\npublic class Opt { public String s() { return \"\"; } }");
        sources.put("p1/src/d/Use.java", "package d; public class Use {"
                + " java.util.function.Function<Opt, Object> run(java.util.function.Function<Opt, Object> g) {"
                + " return g != null ? g : o -> o.s(); } }");
        Layout layout = new Layout(ALL_BUILT)
                .rewritten(Map.of(file, "package d;\n// café\npublic class Opt {}"))
                .latin1(file);

        AnalysisTestSupport.Ran ran = run(temp, sources, layout);

        assertAll(
                () -> assertTrue(
                        ran.byType("callEdge").stream()
                                .anyMatch(edge -> "java:d.Opt#s()".equals(edge.get("calleeMethodId"))),
                        () -> ran.records().toString()),
                () -> assertEquals(0, ran.exitCode()));
    }

    static Stream<Arguments> hiddenDependency() {
        return Stream.of(
                Arguments.of("同じ名前の型がある", OWN, CALL, List.of(EXT_EDGE)),
                Arguments.of("呼ぶメソッドが無い", "class Own0 {}", CALL, List.of(EXT_EDGE)),
                Arguments.of("java.lang の型と同じ名前", "class Math { static int abs(int i) { return i; } }",
                        "Math.abs(1);", List.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("hiddenDependency")
    @DisplayName("compile classpath に無い project の型は、呼び出し先にしない")
    void typeOfHiddenDependency(
            String name, String declaration, String body, List<String> edges, @TempDir Path temp) throws Exception {
        Map<String, String> sources = sources(SECONDARY, declaration, "", "");
        sources.remove("p1/src/d/Use.java");
        sources.put("p1/src/ext/Own0.java", sources.remove("p0/src/ext/Own0.java"));
        sources.put("p2/src/d/Use.java", "package d; import ext.*; public class Use { void u() { " + body + " } }");

        // p2 の compile classpath には p1 だけがある。p1 は p0 を implementation で参照する形にする。
        AnalysisTestSupport.Ran ran = run(temp, sources, new Layout(NONE_BUILT).dependencies(2, 1));

        assertEdges(edges, ran);
    }

    static Stream<Arguments> notCompiledByBuild() {
        return Stream.of(
                Arguments.of("exclude を指定しない", (Object) null),
                Arguments.of("同じファイルを exclude する", List.of(SECONDARY)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notCompiledByBuild")
    @DisplayName("ビルド済みの project で .class が無い型は、呼び出し先にしない")
    void typeWithoutClassInBuiltProject(String name, List<String> exclude, @TempDir Path temp) throws Exception {
        Map<String, String> sources = sources(SECONDARY, OWN, "import ext.*;", CALL);

        AnalysisTestSupport.Ran ran =
                run(temp, sources, new Layout(ALL_BUILT).exclude(exclude).notCompiled(SECONDARY));

        assertEdges(List.of(EXT_EDGE), ran);
    }

    @Test
    @DisplayName("依存の jar に同じ完全修飾名の型があれば、jar の型を呼び出し先にする")
    void typeAlsoInDependencyJar(@TempDir Path temp) throws Exception {
        Map<String, String> sources = sources(SECONDARY, OWN, "", "Own0.h(); Own0.jarOnly();");
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of(
                "d/Own0.java", "package d; public class Own0 { public static void h() {} public static void jarOnly() {} }"));

        AnalysisTestSupport.Ran ran = run(temp, sources, new Layout(NONE_BUILT).library(jar));

        assertEdges(List.of(OWN_EDGE, "java:d.Use#u() -> java:d.Own0#jarOnly()"), ran);
    }

    @Test
    @DisplayName("依存の classpath のディレクトリに同じ完全修飾名の型があれば、.class の型を呼び出し先にする")
    void typeAlsoInClasspathDirectory(@TempDir Path temp) throws Exception {
        Map<String, String> sources = sources(SECONDARY, OWN, "", "Own0.h(); Own0.jarOnly();");
        Path classes = temp.resolve("lib-classes");
        AnalysisTestSupport.compileFixture(temp.resolve("lib-src"), classes, AnalysisTestSupport.FIXTURE_RELEASE,
                List.of(), Map.of("d/Own0.java",
                        "package d; public class Own0 { public static void h() {} public static void jarOnly() {} }"));

        AnalysisTestSupport.Ran ran = run(temp, sources, new Layout(NONE_BUILT).library(classes));

        assertEdges(List.of(OWN_EDGE, "java:d.Use#u() -> java:d.Own0#jarOnly()"), ran);
    }

    @Test
    @DisplayName("1 つのファイルにある 2 つ以上の型へ線を出す")
    void severalTypesInOneFile(@TempDir Path temp) throws Exception {
        Map<String, String> sources = sources(
                SECONDARY, "class A { static void a() {} }\nclass B { static void b() {} }", "import ext.*;",
                "A.a(); B.b();");
        sources.put("p0/src/ext/A.java", "package ext; public class A { public static void a() {} }");
        sources.put("p0/src/ext/B.java", "package ext; public class B { public static void b() {} }");

        AnalysisTestSupport.Ran ran = run(temp, sources, new Layout(NONE_BUILT));

        assertEdges(List.of("java:d.Use#u() -> java:d.A#a()", "java:d.Use#u() -> java:d.B#b()"), ran);
    }

    private static void assertEdges(List<String> expected, AnalysisTestSupport.Ran ran) {
        List<String> edges = ran.byType("callEdge").stream()
                .map(edge -> edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId"))
                .distinct()
                .sorted()
                .toList();
        List<Object> problems = ran.byType("diagnostic").stream()
                .map(diagnostic -> diagnostic.get("code"))
                .filter(code -> !"JAVA_SOOTUP_UNAVAILABLE".equals(code))
                .toList();
        assertAll(
                () -> assertEquals(expected.stream().sorted().toList(), edges, () -> ran.records().toString()),
                () -> assertEquals(List.of(), problems, () -> ran.records().toString()),
                () -> assertEquals(0, ran.exitCode()));
    }

    private static AnalysisTestSupport.Ran run(
            Path temp, Map<String, String> sources, IntPredicate built, List<String> exclude) throws Exception {
        return run(temp, sources, new Layout(built).exclude(exclude));
    }

    /** build の形。既定では、p0 から順に前の project の全てに依存する。 */
    private static final class Layout {

        /** classes output を作る project の番号。 */
        private final IntPredicate built;
        private final Map<Integer, List<Integer>> dependencies = new LinkedHashMap<>();
        /** classes output を作った後に書き換えるファイル。 */
        private Map<String, String> rewritten = Map.of();
        /** build が classes output へコンパイルしないファイル。 */
        private List<String> notCompiled = List.of();
        /** 全ての project の compile classpath の先頭に置く jar かディレクトリ。 */
        private List<Path> libraries = List.of();
        private List<String> exclude;
        /** classes output を作った後に Latin-1 で書き直すファイル。 */
        private List<String> latin1 = List.of();
        /** workspace の外に置いて、symlink にするファイル。 */
        private List<String> linkedOutside = List.of();
        /** 読み取りの権限を外すファイル。 */
        private List<String> unreadable = List.of();

        Layout(IntPredicate built) {
            this.built = built;
        }

        Layout dependencies(int project, Integer... visible) {
            dependencies.put(project, List.of(visible));
            return this;
        }

        Layout rewritten(Map<String, String> files) {
            rewritten = files;
            return this;
        }

        Layout notCompiled(String... files) {
            notCompiled = List.of(files);
            return this;
        }

        Layout library(Path library) {
            libraries = List.of(library);
            return this;
        }

        Layout exclude(List<String> files) {
            exclude = files;
            return this;
        }

        Layout latin1(String... files) {
            latin1 = List.of(files);
            return this;
        }

        Layout linkedOutside(String... files) {
            linkedOutside = List.of(files);
            return this;
        }

        Layout unreadable(String... files) {
            unreadable = List.of(files);
            return this;
        }
    }

    private static AnalysisTestSupport.Ran run(Path temp, Map<String, String> sources, Layout layout)
            throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace")).toRealPath();
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        List<String> names = sources.keySet().stream().map(file -> file.substring(0, 2)).distinct().sorted().toList();
        List<MultiContextAnalysisTestSupport.Project> projects = new ArrayList<>();
        List<Path> references = new ArrayList<>();
        List<Path> outputs = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            Path classes = workspace.resolve(name + "/build/classes");
            Map<String, String> compiled = new LinkedHashMap<>();
            sources.forEach((file, source) -> {
                if (file.startsWith(name + "/")) {
                    compiled.put(file.substring((name + "/src/").length()), source);
                }
            });
            List<Integer> visible =
                    layout.dependencies.getOrDefault(i, IntStream.range(0, i).boxed().toList());
            List<Path> classpath = new ArrayList<>(layout.libraries);
            visible.forEach(dependency -> classpath.add(references.get(dependency)));
            // constraint: 未ビルドの project に依存する project も、ビルド済みの形を作れるように、workspace の外へコンパイルする。
            Path reference = temp.resolve("reference-" + name);
            AnalysisTestSupport.compileFixture(temp.resolve("build-" + name), reference,
                    AnalysisTestSupport.FIXTURE_RELEASE, classpath, compiled);
            references.add(reference);
            if (layout.built.test(i)) {
                layout.notCompiled.forEach(file -> compiled.remove(file.substring((name + "/src/").length())));
                AnalysisTestSupport.compileFixture(temp.resolve("output-" + name), classes,
                        AnalysisTestSupport.FIXTURE_RELEASE, classpath, compiled);
            }
            List<Path> compileClasspath = new ArrayList<>(layout.libraries);
            visible.forEach(dependency -> compileClasspath.add(outputs.get(dependency)));
            projects.add(new MultiContextAnalysisTestSupport.Project(":" + name, workspace.resolve(name),
                    List.of(workspace.resolve(name + "/src")), compileClasspath, List.of(classes),
                    visible.stream().map(dependency -> ":" + names.get(dependency)).toList()));
            outputs.add(classes);
        }
        for (Map.Entry<String, String> source : layout.rewritten.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        for (String file : layout.latin1) {
            Path path = workspace.resolve(file);
            Files.writeString(path, Files.readString(path), StandardCharsets.ISO_8859_1);
        }
        for (String file : layout.linkedOutside) {
            Path target = temp.resolve("outside/" + file);
            Files.createDirectories(target.getParent());
            Files.move(workspace.resolve(file), target);
            Files.createSymbolicLink(workspace.resolve(file), target);
        }
        for (String file : layout.unreadable) {
            Path path = workspace.resolve(file);
            Files.setPosixFilePermissions(path, Set.of());
            assertFalse(Files.isReadable(path), "読み取りの権限を外せない環境では、確かめられない");
        }
        return MultiContextAnalysisTestSupport.run(workspace, projects, null, layout.exclude);
    }
}
