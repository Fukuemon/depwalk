package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fukuemon.depwalk.javaanalyzer.JavaErrorCode;
import com.fukuemon.depwalk.javaanalyzer.preflight.AnalyzerFatalException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import org.junit.jupiter.params.provider.ValueSource;

/** {@code module-info.java} があっても、無いときと同じ呼び出しグラフを出すことを確認する。 */
@DisplayName("module-info.java のある context の javac の索引と、呼び出しグラフ")
class ModuleDeclarationTest {

    private static final String EXT = "package lib; public class Ext { public String s() { return null; } }";

    private static final String OPT = """
            package a;
            public class Opt {
              public lib.Ext s() { return null; }
            }
            """;

    /** 条件式の中の lambda の引数の型は、JavaParser では解決できず、javac の索引でだけ解決する。 */
    private static final String CALLER = """
            package a;
            import java.util.function.Function;
            public class T {
              Function<Opt, Object> run(Function<Opt, Object> g) {
                return g != null ? g : o -> o.s().s();
              }
            }
            """;

    private static final String SQL_CALLER = """
            package a;
            import java.util.function.Function;
            public class Q {
              Function<Opt, Object> run(Function<Opt, Object> g, java.sql.Date d) {
                return g != null ? o -> d.toLocalDate() : o -> o.s().s();
              }
            }
            """;

    private static final String CALL_EDGE = "java:a.T#run(java.util.function.Function) -> java:a.Opt#s()";

    static Stream<Arguments> declarations() {
        return Stream.of(
                Arguments.of("空の宣言", "module a { }"),
                Arguments.of("requires の先が classpath に無い", "module a { requires no.such.mod; }"),
                Arguments.of("requires の先が classpath の jar", "module a { requires lib; }"),
                Arguments.of("requires transitive と exports", "module a { requires transitive java.sql; exports a; }"),
                Arguments.of("requires の足りない宣言", "module a { exports a; }"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("declarations")
    @DisplayName("module-info.java があっても、record と終了コードは無いときと同じになる")
    void declarationDoesNotChangeTheResult(String shape, String declaration, @TempDir Path temp) throws Exception {
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of("lib/Ext.java", EXT));
        Map<String, String> sources = Map.of("a/Opt.java", OPT, "a/T.java", CALLER, "a/Q.java", SQL_CALLER);
        Fixture fixture = fixture(temp, jar, sources, sources);

        AnalysisTestSupport.Ran without = fixture.run(List.of("."));
        Files.writeString(fixture.workspace().resolve("module-info.java"), declaration);
        AnalysisTestSupport.Ran with = fixture.run(List.of("."));

        assertAll(
                () -> assertTrue(edges(with).contains(CALL_EDGE), () -> with.records().toString()),
                () -> assertEquals(without.records(), with.records()),
                () -> assertEquals(without.exitCode(), with.exitCode()));
    }

    @Test
    @DisplayName("複数の source root に module-info.java があっても、javac の索引で解決する")
    void declarationsInSeveralSourceRoots(@TempDir Path temp) throws Exception {
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of("lib/Ext.java", EXT));
        Map<String, String> sources = Map.of(
                "one/a/Opt.java", OPT,
                "one/a/T.java", CALLER,
                "two/b/B.java", "package b; public class B { void f() { g(); } void g() {} }");
        Fixture fixture = fixture(temp, jar, sources, sources);
        Files.writeString(fixture.workspace().resolve("one/module-info.java"), "module a { }");
        Files.writeString(fixture.workspace().resolve("two/module-info.java"), "module b { }");

        AnalysisTestSupport.Ran ran = fixture.run(List.of("one", "two"));

        assertResolvedByJavac(ran);
    }

    @Test
    @DisplayName("生成されるメンバーを持つ型があっても、module-info.java のある context を javac の索引で解決する")
    void declarationWithGeneratedMember(@TempDir Path temp) throws Exception {
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of("lib/Ext.java", EXT));
        Map<String, String> sources = Map.of(
                "a/Opt.java", "package a; public class Opt { private lib.Ext ext; }",
                "a/T.java", CALLER.replace("o.s().s()", "o.getExt().s()"));
        Map<String, String> generated = Map.of(
                "a/Opt.java",
                "package a; public class Opt { private lib.Ext ext; public lib.Ext getExt() { return ext; } }",
                "a/T.java", sources.get("a/T.java"));
        Fixture fixture = fixture(temp, jar, sources, generated);
        Files.writeString(fixture.workspace().resolve("module-info.java"), "module a { requires static lombok; }");

        AnalysisTestSupport.Ran ran = fixture.run(List.of("."));

        assertTrue(edges(ran).contains("java:a.T#run(java.util.function.Function) -> java:a.Opt#getExt()"),
                () -> ran.records().toString());
    }

    @Test
    @DisplayName("依存する project の source root の module-info.java は、依存する側の解決を変えない")
    void declarationInDependencyContext(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace")).toRealPath();
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of("lib/Ext.java", EXT));
        String base = "package d; public class Base {}";
        AnalysisTestSupport.writeSource(workspace, "dep/src/d/Base.java", base);
        AnalysisTestSupport.writeSource(workspace, "dep/src/module-info.java", "module dep { exports d; }");
        String opt = OPT.replace("class Opt {", "class Opt extends d.Base {");
        AnalysisTestSupport.writeSource(workspace, "app/src/a/Opt.java", opt);
        AnalysisTestSupport.writeSource(workspace, "app/src/a/T.java", CALLER);
        Path depClasses = workspace.resolve("dep/build/classes");
        Path appClasses = workspace.resolve("app/build/classes");
        AnalysisTestSupport.compileFixture(temp.resolve("build-dep"), depClasses,
                AnalysisTestSupport.FIXTURE_RELEASE, List.of(), Map.of("d/Base.java", base));
        AnalysisTestSupport.compileFixture(temp.resolve("build-app"), appClasses,
                AnalysisTestSupport.FIXTURE_RELEASE, List.of(jar, depClasses),
                Map.of("a/Opt.java", opt, "a/T.java", CALLER));
        List<MultiContextAnalysisTestSupport.Project> projects = List.of(
                new MultiContextAnalysisTestSupport.Project(":dep", workspace.resolve("dep"),
                        List.of(workspace.resolve("dep/src")), List.of(), List.of(depClasses), List.of()),
                new MultiContextAnalysisTestSupport.Project(":app", workspace.resolve("app"),
                        List.of(workspace.resolve("app/src")), List.of(depClasses, jar), List.of(appClasses),
                        List.of(":dep")));

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, projects, null);

        assertAll(
                () -> assertTrue(edges(ran).contains(CALL_EDGE), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.records().toString()));
    }

    @Test
    @DisplayName("module-info.java に構文エラーがあるときは、JAVA_PARSE_ERROR で失敗する")
    void brokenDeclarationFailsAsParseError(@TempDir Path temp) throws Exception {
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of("lib/Ext.java", EXT));
        Map<String, String> sources = Map.of("a/Opt.java", OPT, "a/T.java", CALLER);
        Fixture fixture = fixture(temp, jar, sources, sources);
        Files.writeString(fixture.workspace().resolve("module-info.java"), "module a { requires ; }");

        AnalysisTestSupport.Ran ran = fixture.run(List.of("."));

        assertAll(
                () -> assertEquals(1, ran.exitCode()),
                () -> assertTrue(ran.byType("error").stream().anyMatch(e -> "JAVA_PARSE_ERROR".equals(e.get("code"))),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest(name = "{0} つの project")
    @ValueSource(ints = {2, 3})
    @DisplayName("依存でつながる全ての project に module-info.java があるとき、record は無いときと同じになる")
    void declarationInEveryContext(int count, @TempDir Path temp) throws Exception {
        Chain chain = chain(temp, count);

        AnalysisTestSupport.Ran without = chain.run();
        for (int i = 0; i < count; i++) {
            AnalysisTestSupport.writeSource(chain.workspace(), "p" + i + "/src/module-info.java",
                    i == 0 ? "module p0 { exports p0; }" : "module p" + i + " { requires p" + (i - 1) + "; }");
        }
        AnalysisTestSupport.Ran with = chain.run();

        assertAll(
                () -> assertTrue(edges(with).contains("java:p1.C#call(p0.C) -> java:p0.C#self()"),
                        () -> with.records().toString()),
                () -> assertTrue(with.byType("diagnostic").isEmpty(), () -> with.records().toString()),
                () -> assertEquals(without.records(), with.records()),
                () -> assertEquals(0, with.exitCode()));
    }

    @Test
    @DisplayName("2 つの project が同じ相対 path の型のファイルを持つとき、JAVA_INVALID_SOURCE_ROOTS で失敗する")
    void duplicateTypeFileStillFails(@TempDir Path temp) throws Exception {
        Chain chain = chain(temp, 2);
        AnalysisTestSupport.writeSource(chain.workspace(), "p1/src/p0/C.java", "package p0; public class C {}");

        AnalyzerFatalException e = assertThrows(AnalyzerFatalException.class, chain::run);

        assertAll(
                () -> assertEquals(JavaErrorCode.JAVA_INVALID_SOURCE_ROOTS, e.errorCode()),
                // constraint: ファイルの path で終わる message は、parse の前の確認が出したことを示す。
                () -> assertTrue(e.getMessage().endsWith(": p0/C.java"), e::getMessage));
    }

    @Test
    @DisplayName("context のソースが module-info.java だけのとき、JAVA_JAVAC_UNAVAILABLE を出さない")
    void declarationOnlyContext(@TempDir Path temp) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Files.writeString(workspace.resolve("module-info.java"), "module a { }");

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, List.of("."), AnalysisTestSupport.classpathMetadata());

        assertAll(
                () -> assertTrue(ran.byType("diagnostic").stream()
                                .noneMatch(d -> "JAVA_JAVAC_UNAVAILABLE".equals(d.get("code"))),
                        () -> ran.records().toString()),
                () -> assertEquals(0, ran.exitCode()));
    }

    @Test
    @DisplayName("module-info.java が別の名前のファイルへの symlink のとき、javac の索引で解決する")
    void declarationAsSymlink(@TempDir Path temp) throws Exception {
        Path jar = AnalysisTestSupport.buildJar(temp, "lib", Map.of("lib/Ext.java", EXT));
        Map<String, String> sources = Map.of("src/a/Opt.java", OPT, "src/a/T.java", CALLER);
        Fixture fixture = fixture(temp, jar, sources, sources);
        Path real = temp.resolve("workspace/shared/mod-a.java");
        Files.createDirectories(real.getParent());
        Files.writeString(real, "module a { }");
        Files.createSymbolicLink(fixture.workspace().resolve("src/module-info.java"), real);

        AnalysisTestSupport.Ran ran = fixture.run(List.of("src"));

        assertResolvedByJavac(ran);
    }

    /** p0 から順に前の project に依存する、project の列。 */
    private record Chain(Path workspace, List<MultiContextAnalysisTestSupport.Project> projects) {
        AnalysisTestSupport.Ran run() throws Exception {
            return MultiContextAnalysisTestSupport.run(workspace, projects, null);
        }
    }

    private static Chain chain(Path temp, int count) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace")).toRealPath();
        List<MultiContextAnalysisTestSupport.Project> projects = new ArrayList<>();
        List<Path> outputs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String name = "p" + i;
            String source = i == 0
                    ? "package p0; public class C { public C self() { return this; } }"
                    : "package " + name + "; public class C { Object call(p" + (i - 1) + ".C c) { return "
                            + (i == 1 ? "c.self()" : "c") + "; } }";
            AnalysisTestSupport.writeSource(workspace, name + "/src/" + name + "/C.java", source);
            Path classes = workspace.resolve(name + "/build/classes");
            AnalysisTestSupport.compileFixture(temp.resolve("build-" + name), classes,
                    AnalysisTestSupport.FIXTURE_RELEASE, List.copyOf(outputs), Map.of(name + "/C.java", source));
            projects.add(new MultiContextAnalysisTestSupport.Project(":" + name, workspace.resolve(name),
                    List.of(workspace.resolve(name + "/src")), List.copyOf(outputs), List.of(classes),
                    i == 0 ? List.of() : List.of(":p" + (i - 1))));
            outputs.add(classes);
        }
        return new Chain(workspace, projects);
    }

    /** 解析する workspace と、compile 済みの classes と jar を載せた metadata。 */
    private record Fixture(Path workspace, Map<String, Object> metadata) {
        AnalysisTestSupport.Ran run(List<String> sourceRoots) throws Exception {
            return AnalysisTestSupport.run(workspace, sourceRoots, metadata);
        }
    }

    private static Fixture fixture(
            Path temp, Path jar, Map<String, String> sources, Map<String, String> compiled) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(jar), compiled);
        Map<String, Object> metadata = new LinkedHashMap<>(
                AnalysisTestSupport.classpathMetadata(jar.toString(), classes.toString()));
        return new Fixture(workspace, metadata);
    }

    private static void assertResolvedByJavac(AnalysisTestSupport.Ran ran) {
        assertAll(
                () -> assertTrue(edges(ran).contains(CALL_EDGE), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.records().toString()));
    }

    private static List<String> edges(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(edge -> edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId"))
                .toList();
    }
}
