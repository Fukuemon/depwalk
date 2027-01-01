package com.fukuemon.depwalk.javaanalyzer.analysis;

import lombok.Builder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Lombok の @Builder.Default の初期化子の呼び出し先への線")
class BuilderDefaultEdgeTest {

    private static final String UTIL = "public class Util { static int helper() { return 1; } "
            + "static int plain() { return 2; } static int other() { return 3; } }";

    private static final String DEFAULT_AND_PLAIN =
            "@lombok.Builder.Default int x = Util.helper(); int p = Util.plain();";

    private static final String BUILD = "void build() { Svc.builder().build(); }";

    @TempDir
    Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"25", "8"})
    @DisplayName("ソースの constructor と全引数の constructor からは出ず、builder の build() から出る")
    void linksFromBuildInsteadOfConstructors(String release) throws Exception {
        AnalysisTestSupport.Ran ran = built(release, sources(
                "@lombok.Builder @lombok.AllArgsConstructor public class Svc {"
                        + " @lombok.Builder.Default private int x = Util.helper(); public Svc() {} }",
                "void run() { new Svc(1); }", BUILD));

        assertEdges(ran,
                "a.Use#run() -> a.Svc#<init>(int)",
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()");
        Map<String, Object> node = ran.byType("methodSymbol").stream()
                .filter(record -> "java:a.Svc$SvcBuilder#build()".equals(record.get("methodId")))
                .findFirst()
                .orElseThrow();
        assertAll(
                () -> assertEquals(
                        Map.of("declarationOrigin", "project-bytecode", "sourceAnchor", "owner-type",
                                "ownerSourceLocation", Map.of("path", "a/Svc.java", "startLine", 2)),
                        node.get("metadata")),
                () -> assertEquals(
                        Map.of("calleeOrigin", "project-bytecode-member"),
                        metadata(ran, "a.Use#build() -> a.Svc$SvcBuilder#build()")),
                () -> assertEquals(false, ran.records().toString().contains("$default$")));
    }

    @Test
    @DisplayName("ソースに constructor が無いクラスでは、全引数の new から初期化子の呼び出し先に届かない")
    void doesNotLinkAllArgsNewThroughDefaultConstructor() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder public class Svc { @lombok.Builder.Default private int x = Util.helper(); }",
                "void run() { new Svc(1); }", BUILD));

        assertEdges(ran,
                "a.Use#run() -> a.Svc#<init>(int)",
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()");
    }

    @ParameterizedTest
    @ValueSource(strings = {"@lombok.NoArgsConstructor", "@lombok.Data @lombok.NoArgsConstructor"})
    @DisplayName("引数なしの生成 constructor からは出て、引数のある new は普通の初期化子の呼び出し先にだけ届く")
    void splitsDefaultConstructorFromParameterizedNew(String annotations) throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder @lombok.AllArgsConstructor " + annotations + " public class Svc { "
                        + DEFAULT_AND_PLAIN + " }",
                BUILD, "void noArgs() { new Svc(); }", "void all() { new Svc(1, 2); }"));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Use#noArgs() -> a.Svc#<init>()",
                "a.Svc#<init>() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Util#plain()",
                "a.Use#all() -> a.Svc#<init>(int,int)",
                "a.Svc#<init>(int,int) -> a.Util#plain()");
    }

    @Test
    @DisplayName("@RequiredArgsConstructor の constructor からは出る")
    void linksRequiredArgsConstructor() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder @lombok.AllArgsConstructor @lombok.RequiredArgsConstructor public class Svc {"
                        + " final int f; @lombok.Builder.Default int x = Util.helper();"
                        + " final int g = Util.plain(); }",
                BUILD, "void req() { new Svc(1); }", "void all() { new Svc(1, 2); }"));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Use#req() -> a.Svc#<init>(int)",
                "a.Svc#<init>(int) -> a.Util#helper()",
                "a.Use#req() -> a.Svc#<init>()",
                "a.Use#all() -> a.Svc#<init>()",
                "a.Svc#<init>() -> a.Util#plain()",
                "a.Use#all() -> a.Svc#<init>(int,int)");
    }

    @Test
    @DisplayName("ソースに書いた複数の constructor からは、普通の初期化子の呼び出し先にだけ出る")
    void keepsPlainCallsOfSourceConstructors() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder @lombok.AllArgsConstructor public class Svc { " + DEFAULT_AND_PLAIN
                        + " public Svc() {} Svc(String s) { this(); } Svc(long l) { super(); } }",
                BUILD, "void str() { new Svc(\"a\"); }", "void all() { new Svc(1, 2); }"));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Util#plain()",
                "a.Svc#<init>(java.lang.String) -> a.Util#plain()",
                "a.Svc#<init>(long) -> a.Util#plain()",
                "a.Svc#<init>(java.lang.String) -> a.Svc#<init>()",
                "a.Use#str() -> a.Svc#<init>(java.lang.String)",
                "a.Use#all() -> a.Svc#<init>(int,int)",
                "a.Svc#<init>(int,int) -> a.Util#plain()");
    }

    @Test
    @DisplayName("値を指定した build() と toBuilder().build() からも出る")
    void linksEveryBuildCall() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder(toBuilder = true) public class Svc { " + DEFAULT_AND_PLAIN + " }",
                "void with() { Svc.builder().x(5).build(); }",
                "void copy(Svc s) { s.toBuilder().build(); }"));

        assertEdges(ran,
                "a.Use#with() -> a.Svc#builder()",
                "a.Use#with() -> a.Svc$SvcBuilder#build()",
                "a.Use#copy(a.Svc) -> a.Svc#toBuilder()",
                "a.Use#copy(a.Svc) -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Util#plain()");
    }

    @Test
    @DisplayName("builder の名前を変えても出る")
    void linksRenamedBuildMethod() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder(builderMethodName = \"b\", buildMethodName = \"make\", builderClassName = \"Bld\")"
                        + " public class Svc { @lombok.Builder.Default int x = Util.helper(); }",
                "void make() { Svc.b().make(); }"));

        assertEdges(ran,
                "a.Use#make() -> a.Svc#b()",
                "a.Use#make() -> a.Svc$Bld#make()",
                "a.Svc$Bld#make() -> a.Util#helper()");
    }

    @Test
    @DisplayName("単純名で import した annotation と、lambda、method reference、匿名クラスの初期化子でも出る")
    void linksLambdaMethodReferenceAndAnonymousClass() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; import lombok.*; @Builder public class Svc {"
                        + " @Builder.Default Runnable r = () -> Util.helper();"
                        + " @Builder.Default java.util.function.IntSupplier m = Util::other;"
                        + " @Builder.Default Object o = new Object() { int y = Util.plain(); }; }",
                "a/Use.java", "package a; public class Use { " + BUILD + " }"));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Svc$SvcBuilder#build() -> a.Util#other()",
                "a.Svc$SvcBuilder#build() -> a.Svc$1#<init>()",
                "a.Svc$1#<init>() -> a.Util#plain()");
    }

    @Test
    @DisplayName("build() を呼ぶ線の経由の標識は、build() を呼ぶ側の値になる")
    void marksBuildEdgeByCallSite() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder public class Svc { @lombok.Builder.Default int x = Util.helper(); }",
                "void lambda() { Runnable r = () -> Svc.builder().build(); }",
                "void ref() { java.util.function.Function<Svc.SvcBuilder, Svc> f = Svc.SvcBuilder::build; }"));

        assertAll(
                () -> assertEquals(
                        Map.of("calleeOrigin", "project-bytecode-member", "viaLambda", true),
                        metadata(ran, "a.Use#lambda() -> a.Svc$SvcBuilder#build()")),
                () -> assertEquals(
                        Map.of("calleeOrigin", "project-bytecode-member", "viaMethodReference", true),
                        metadata(ran, "a.Use#ref() -> a.Svc$SvcBuilder#build()")));
    }

    @Test
    @DisplayName("1 つの宣言の 2 つの変数と、入れ子のクラスでも出る")
    void linksEachVariableOfNestedClass() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/O.java", "package a; public class O { @lombok.Builder public static class Inner {"
                        + " @lombok.Builder.Default int x = Util.helper(), y = Util.other(); } }",
                "a/Use.java", "package a; public class Use { void build() { O.Inner.builder().build(); } }"));

        assertEdges(ran,
                "a.Use#build() -> a.O$Inner#builder()",
                "a.Use#build() -> a.O$Inner$InnerBuilder#build()",
                "a.O$Inner$InnerBuilder#build() -> a.Util#helper()",
                "a.O$Inner$InnerBuilder#build() -> a.Util#other()");
    }

    @Test
    @DisplayName("builder のクラスをソースに書いても、build() を呼ぶ線は 1 本になる")
    void linksSourceDeclaredBuilderOnce() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.Builder public class Svc { @lombok.Builder.Default int x = Util.helper();"
                        + " public static class SvcBuilder {} }",
                BUILD));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()");
    }

    @Test
    @DisplayName("build() を呼ぶ線は、初期化子と、別の @Builder.Default の初期化子の中からもつながる")
    void linksBuildCallsInsideInitializers() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; @lombok.Builder public class Svc {"
                        + " @lombok.Builder.Default int x = Util.helper(); }",
                "a/Wrap.java", "package a; public class Wrap { Object o = Svc.builder().build(); }",
                "a/Outer.java", "package a; @lombok.Builder public class Outer {"
                        + " @lombok.Builder.Default Svc s = Svc.builder().build(); }",
                "a/Use.java", "package a; public class Use { void wrap() { new Wrap(); }"
                        + " void outer() { Outer.builder().build(); } }"));

        assertEdges(ran,
                "a.Use#wrap() -> a.Wrap#<init>()",
                "a.Wrap#<init>() -> a.Svc#builder()",
                "a.Wrap#<init>() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Use#outer() -> a.Outer#builder()",
                "a.Use#outer() -> a.Outer$OuterBuilder#build()",
                "a.Outer$OuterBuilder#build() -> a.Svc#builder()",
                "a.Outer$OuterBuilder#build() -> a.Svc$SvcBuilder#build()");
    }

    @Test
    @DisplayName("reachableFromEntrypoints でも、build() の先の呼び出し先まで届く")
    void reachableModeFollowsBuildEdge() throws Exception {
        Map<String, String> sources = sources(
                "@lombok.Builder public class Svc { @lombok.Builder.Default int x = Util.helper(); }", BUILD);
        Path workspace = write(sources);
        Path classes = compile("25", sources);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString(), lombokJar()), null, null,
                List.of(Map.of("qualifiedName", "a.Use.build")), "reachableFromEntrypoints");

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()");
    }

    @Test
    @DisplayName("@Builder を constructor に付けた形は、全ての constructor から出る")
    void keepsEdgesWhenBuilderIsOnConstructor() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "public class Svc { @lombok.Builder.Default int x = Util.helper(); Svc() {}"
                        + " @lombok.Builder Svc(int y) {} }",
                "void build() { Svc.builder().y(1).build(); }"));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Svc#<init>() -> a.Util#helper()",
                "a.Svc#<init>(int) -> a.Util#helper()");
    }

    @Test
    @DisplayName(".class が無いときは、@NoArgsConstructor がある <init>() にだけ出る")
    void decidesByAnnotationWithoutClassFiles() throws Exception {
        AnalysisTestSupport.Ran withNoArgs = unbuilt(temp.resolve("with"), sources(
                "@lombok.Builder @lombok.AllArgsConstructor @lombok.NoArgsConstructor public class Svc { "
                        + DEFAULT_AND_PLAIN + " }",
                "void noArgs() { new Svc(); }"));
        AnalysisTestSupport.Ran withoutNoArgs = unbuilt(temp.resolve("without"), sources(
                "@lombok.Builder public class Svc { " + DEFAULT_AND_PLAIN + " }", BUILD));
        AnalysisTestSupport.Ran sourceConstructor = unbuilt(temp.resolve("source"), sources(
                "@lombok.Builder @lombok.AllArgsConstructor public class Svc { " + DEFAULT_AND_PLAIN
                        + " public Svc() {} }",
                BUILD));

        assertAll(
                () -> assertEdges(withNoArgs,
                        "a.Use#noArgs() -> a.Svc#<init>()",
                        "a.Svc#<init>() -> a.Util#helper()",
                        "a.Svc#<init>() -> a.Util#plain()"),
                () -> assertEdges(withoutNoArgs, "a.Svc#<init>() -> a.Util#plain()"),
                () -> assertEdges(sourceConstructor, "a.Svc#<init>() -> a.Util#plain()"));
    }

    @Test
    @DisplayName("@SuperBuilder のクラスの線は変えない")
    void keepsEdgesOfSuperBuilder() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; import lombok.experimental.*; import lombok.*;"
                        + " @SuperBuilder(toBuilder = true) @NoArgsConstructor public class Svc { "
                        + "@Builder.Default int x = Util.helper(); Svc(int y) { super(); } }",
                "a/Use.java", "package a; public class Use { " + BUILD + " void noArgs() { new Svc(); }"
                        + " void copy(Svc s) { s.toBuilder().build(); } }");

        AnalysisTestSupport.Ran built = built("25", sources);
        AnalysisTestSupport.Ran unbuilt = unbuilt(temp.resolve("unbuilt"), sources);

        assertAll(
                () -> assertEdges(built,
                        "a.Use#build() -> a.Svc#builder()",
                        "a.Use#noArgs() -> a.Svc#<init>()",
                        "a.Use#copy(a.Svc) -> a.Svc#toBuilder()",
                        "a.Svc#<init>(int) -> a.Util#helper()",
                        "a.Svc#<init>() -> a.Util#helper()"),
                () -> assertEdges(unbuilt,
                        "a.Svc#<init>(int) -> a.Util#helper()"));
    }

    @Test
    @DisplayName("依存先の module の @Builder のクラスでも、build() の先の呼び出し先まで届く")
    void linksBuildAcrossModules() throws Exception {
        Path workspace = temp.resolve("workspace");
        Path libSource = workspace.resolve("lib/src");
        Path appSource = workspace.resolve("app/src");
        Path libClasses = Files.createDirectories(workspace.resolve("lib/classes"));
        Path appClasses = Files.createDirectories(workspace.resolve("app/classes"));
        Map<String, String> lib = Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; @lombok.Builder public class Svc {"
                        + " @lombok.Builder.Default int x = Util.helper(); }");
        Map<String, String> app = Map.of("b/Use.java", "package b; public class Use { void build() {"
                + " a.Svc.builder().build(); } }");
        for (Map.Entry<String, String> source : lib.entrySet()) {
            AnalysisTestSupport.writeSource(libSource, source.getKey(), source.getValue());
        }
        AnalysisTestSupport.writeSource(appSource, "b/Use.java", app.get("b/Use.java"));
        compile("25", lib, libClasses, List.of(Path.of(lombokJar())));
        compile("25", app, appClasses, List.of(libClasses, Path.of(lombokJar())));

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(
                new MultiContextAnalysisTestSupport.Project(":lib", workspace.resolve("lib"), List.of(libSource),
                        List.of(Path.of(lombokJar())), List.of(libClasses), List.of()),
                new MultiContextAnalysisTestSupport.Project(":app", workspace.resolve("app"), List.of(appSource),
                        List.of(libClasses, Path.of(lombokJar())), List.of(appClasses), List.of(":lib"))), null);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdges(ran,
                "b.Use#build() -> a.Svc#builder()",
                "b.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Svc", "I$X"})
    @DisplayName("build() の呼び出しが無くても、builder の build() からは出る")
    void linksBuildMethodWithoutCall(String name) throws Exception {
        AnalysisTestSupport.Ran ran = built("25", Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/" + name + ".java", "package a; @lombok.Builder public class " + name + " {"
                        + " @lombok.Builder.Default int x = Util.helper();"
                        + " @lombok.Builder.Default int y = Util.other(); }"));

        String build = "a." + name + "$" + name + "Builder#build() -> a.Util#";
        assertEquals(
                List.of(build + "helper()", build + "other()"),
                ran.byType("callEdge").stream().map(BuilderDefaultEdgeTest::edgeText).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'' | '' | true",
        "'' | 'final int f = 1;' | true",
        "'' | '@a.NonNull String s;' | true",
        "'' | 'final int f;' | false",
        "'' | '@lombok.NonNull String s;' | false",
        "'' | '@lombok.Builder.Default final int z = 1;' | false",
        "'(access = lombok.AccessLevel.NONE)' | '' | false",
    })
    @DisplayName(".class が無いときは、必須の field が無い @RequiredArgsConstructor の <init>() からも出る")
    void decidesRequiredArgsWithoutClassFiles(String arguments, String member, boolean linked) throws Exception {
        AnalysisTestSupport.Ran ran = unbuilt(temp, Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/NonNull.java", "package a; public @interface NonNull {}",
                "a/Svc.java", "package a; @lombok.Builder @lombok.AllArgsConstructor"
                        + " @lombok.RequiredArgsConstructor" + arguments + " public class Svc {"
                        + " @lombok.Builder.Default int x = Util.helper(); " + member + " }"));

        assertEquals(
                linked ? List.of("a.Svc#<init>() -> a.Util#helper()") : List.of(),
                ran.byType("callEdge").stream().map(BuilderDefaultEdgeTest::edgeText).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"@lombok.NoArgsConstructor", "@lombok.RequiredArgsConstructor"})
    @DisplayName(".class が無く、ソースの constructor もあるときは、生成される <init>() から出る")
    void linksGeneratedConstructorBesideSourceConstructor(String annotation) throws Exception {
        AnalysisTestSupport.Ran ran = unbuilt(temp, sources(
                "@lombok.Builder @lombok.AllArgsConstructor " + annotation + " public class Svc { "
                        + DEFAULT_AND_PLAIN + " Svc(String s) {} }",
                "void str() { new Svc(\"a\"); }"));

        assertEdges(ran,
                "a.Use#str() -> a.Svc#<init>(java.lang.String)",
                "a.Svc#<init>(java.lang.String) -> a.Util#plain()",
                "a.Svc#<init>() -> a.Util#helper()");
        assertEquals(1, ran.byType("methodSymbol").stream()
                .filter(record -> "java:a.Svc#<init>()".equals(record.get("methodId")))
                .count());
    }

    @Test
    @DisplayName("accessors の prefix で $default$ の名前がフィールド名と違っても、build() から出る")
    void matchesDefaultNameWithoutAccessorPrefix() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.experimental.Accessors(prefix = {\"m\", \"_\"}) @lombok.Builder public class Svc {"
                        + " @lombok.Builder.Default int mX = Util.helper();"
                        + " @lombok.Builder.Default int _y = Util.other();"
                        + " @lombok.Builder.Default int mlow = Util.plain(); }",
                BUILD, "void all() { new Svc(1, 2, 3); }"));

        assertEdges(ran,
                "a.Use#all() -> a.Svc#<init>(int,int,int)",
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Svc$SvcBuilder#build() -> a.Util#other()",
                "a.Svc$SvcBuilder#build() -> a.Util#plain()");
    }

    @Test
    @DisplayName("prefix を除いた名前が重なっても、1 対 1 の組が 1 つなら対応させる")
    void pairsDefaultNamesThatOverlapAfterRemovingPrefix() throws Exception {
        AnalysisTestSupport.Ran ran = built("25", sources(
                "@lombok.experimental.Accessors(prefix = \"m\") @lombok.Builder"
                        + " @lombok.NoArgsConstructor @lombok.AllArgsConstructor public class Svc {"
                        + " @lombok.Builder.Default int mXOffset = Util.helper();"
                        + " @lombok.Builder.Default int mOffset = Util.plain(); }",
                BUILD));

        assertEdges(ran,
                "a.Use#build() -> a.Svc#builder()",
                "a.Use#build() -> a.Svc$SvcBuilder#build()",
                "a.Svc#<init>() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Util#plain()",
                "a.Svc$SvcBuilder#build() -> a.Util#helper()",
                "a.Svc$SvcBuilder#build() -> a.Util#plain()");
    }

    @Test
    @DisplayName("$default$ の名前に当たるフィールドが 2 つあるときは、対応を推測しない")
    void doesNotGuessAmbiguousDefaultName() throws Exception {
        Path classes = compile("25", sources(
                "@lombok.Builder public class Svc { @lombok.Builder.Default int x = Util.helper(); }"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                write(sources("@lombok.Builder public class Svc {"
                        + " @lombok.Builder.Default int mX = Util.helper();"
                        + " @lombok.Builder.Default int aX = Util.other(); }")),
                AnalysisTestSupport.classpathMetadata(classes.toString(), lombokJar()));

        assertEdges(ran,
                "a.Svc#<init>() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Util#other()");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'' | '@org.springframework.lang.NonNull String s;' | false",
        "'' | '@org.jetbrains.annotations.NotNull String s;' | false",
        "'' | '@lombok.NonNull String $s;' | true",
        "'' | 'final int $f;' | true",
        "'@lombok.Value' | '' | false",
        "'@lombok.experimental.FieldDefaults(makeFinal = true)' | 'String s;' | false",
        "'@lombok.experimental.FieldDefaults(makeFinal = false)' | 'String s;' | true",
        "'@lombok.Value @lombok.experimental.FieldDefaults(makeFinal = false)' | 'String s;' | true",
        "'@lombok.Value @lombok.experimental.FieldDefaults(level = lombok.AccessLevel.PRIVATE)' | 'String s;' | true",
        "'@lombok.Value @lombok.experimental.FieldDefaults(makeFinal = true)' | 'String s;' | false",
    })
    @DisplayName(".class が無いときの必須の field は、Lombok と同じに数える")
    void countsRequiredFieldsLikeLombok(String annotation, String member, boolean linked) throws Exception {
        AnalysisTestSupport.Ran ran = unbuilt(temp, Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; @lombok.Builder @lombok.AllArgsConstructor"
                        + " @lombok.RequiredArgsConstructor " + annotation + " public class Svc {"
                        + (annotation.contains("Value") ? " @lombok.Builder.Default int x = Util.helper(); "
                                : " @lombok.Builder.Default @lombok.experimental.NonFinal int x = Util.helper(); ")
                        + member + " }"));

        assertEquals(
                linked ? List.of("a.Svc#<init>() -> a.Util#helper()") : List.of(),
                ran.byType("callEdge").stream().map(BuilderDefaultEdgeTest::edgeText).toList());
    }

    @Test
    @DisplayName(".class が無く、@NoArgsConstructor の access が NONE のときは、<init>() から出ない")
    void ignoresNoArgsConstructorWithoutAccess() throws Exception {
        AnalysisTestSupport.Ran ran = unbuilt(temp, sources(
                "@lombok.Builder @lombok.AllArgsConstructor"
                        + " @lombok.NoArgsConstructor(access = lombok.AccessLevel.NONE) public class Svc { "
                        + "@lombok.Builder.Default int x = Util.helper(); }"));

        assertEdges(ran);
    }

    @Test
    @DisplayName("Lombok が classpath に無くても、static import した Default を判定する")
    void readsStaticImportOfDefault() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; import lombok.Builder; import static lombok.Builder.Default;"
                        + " @Builder public class Svc { @Default int x = Util.helper(); }",
                "a/Use.java", "package a; public class Use { " + BUILD + " }");
        Path workspace = write(sources).toRealPath();
        Path classes = compile("25", sources);

        assertEquals(
                List.of("a.Svc$SvcBuilder#build() -> a.Util#helper()",
                        "a.Use#build() -> a.Svc#builder()",
                        "a.Use#build() -> a.Svc$SvcBuilder#build()"),
                edgesFromJar(workspace, classes));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "import static lombok.Builder.*;",
        "import static lombok.Builder.*; import static miss.O.Default;",
    })
    @DisplayName("Lombok が classpath に無く、static の * の import だけでは Default と判定しない")
    void ignoresStaticWildcardImportWithoutLombok(String imports) throws Exception {
        Path workspace = write(starSources(imports)).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("classes"));

        assertEquals(List.of("a.Svc#<init>() -> a.Util#helper()"), edgesFromJar(workspace, classes));
    }

    @Test
    @DisplayName("Lombok が classpath にあっても、static の * の import だけでは Default と判定しない")
    void ignoresStaticWildcardImportResolvedByLombok() throws Exception {
        AnalysisTestSupport.Ran ran = unbuilt(temp, starSources("import static lombok.Builder.*;"));

        assertEdges(ran, "a.Svc#<init>() -> a.Util#helper()");
    }

    private static Map<String, String> starSources(String imports) {
        return Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a; import lombok.Builder; " + imports
                        + " @Builder public class Svc { @Default int x = Util.helper(); }");
    }

    /** test の JVM には Lombok があるので、Lombok が無い解析は実 jar を子 process で起動する。 */
    private List<String> edgesFromJar(Path workspace, Path classes) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path request = Files.writeString(temp.resolve("request.jsonl"), mapper.writeValueAsString(Map.of(
                "schemaVersion", "1", "recordType", "analysisRequest", "requestId", "static-import",
                "workspaceRoot", workspace.toString(), "sourceRoots", List.of("."), "language", "java",
                "metadata", Map.of("javaLanguageLevel", List.of("21"), "classpath", List.of(classes.toString()))))
                + "\n");
        Path stdout = temp.resolve("stdout.jsonl");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", Path.of("build", "libs", "java-analyzer.jar").toAbsolutePath().toString())
                .redirectInput(request.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("analyzer process timed out");
        }
        assertEquals(0, process.exitValue());
        List<String> edges = new ArrayList<>();
        for (String line : Files.readAllLines(stdout)) {
            Map<String, Object> record = mapper.readValue(line, AnalysisTestSupport.JSON_OBJECT);
            if ("callEdge".equals(record.get("recordType"))) {
                edges.add(edgeText(record));
            }
        }
        return edges.stream().sorted().toList();
    }

    private static Map<String, String> sources(String svc, String... useMembers) {
        return Map.of(
                "a/Util.java", "package a; " + UTIL,
                "a/Svc.java", "package a;\n" + svc,
                "a/Use.java", "package a; public class Use { " + String.join(" ", useMembers) + " }");
    }

    private Path write(Map<String, String> sources) throws Exception {
        return write(temp, sources);
    }

    private static Path write(Path directory, Map<String, String> sources) throws Exception {
        Path workspace = directory.resolve("workspace");
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        return workspace;
    }

    private Path compile(String release, Map<String, String> sources) throws Exception {
        Path classes = Files.createDirectories(temp.resolve("classes"));
        compile(release, sources, classes, List.of(Path.of(lombokJar())));
        return classes;
    }

    private void compile(String release, Map<String, String> sources, Path classes, List<Path> classpath)
            throws Exception {
        Path build = Files.createTempDirectory(temp, "build");
        String joined = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        List<String> args = new ArrayList<>(List.of("--release", release, "-nowarn", "-proc:full",
                "-classpath", joined, "-processorpath", lombokJar(), "-d", classes.toString()));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(build, source.getKey(), source.getValue());
            args.add(build.resolve(source.getKey()).toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    private AnalysisTestSupport.Ran built(String release, Map<String, String> sources) throws Exception {
        Path workspace = write(sources);
        Path classes = compile(release, sources);
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString(), lombokJar()));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        return ran;
    }

    private static AnalysisTestSupport.Ran unbuilt(Path directory, Map<String, String> sources) throws Exception {
        Map<String, Object> metadata = AnalysisTestSupport.classpathMetadata(lombokJar());
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(write(directory, sources), metadata);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        return ran;
    }

    private static String lombokJar() throws URISyntaxException {
        return Path.of(Builder.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static void assertEdges(AnalysisTestSupport.Ran ran, String... expected) {
        assertEquals(
                Stream.of(expected).sorted().toList(),
                ran.byType("callEdge").stream().map(BuilderDefaultEdgeTest::edgeText).sorted().toList(),
                () -> ran.records().toString());
    }

    private static Map<String, Object> metadata(AnalysisTestSupport.Ran ran, String text) {
        Map<String, Object> edge = ran.byType("callEdge").stream()
                .filter(candidate -> edgeText(candidate).equals(text))
                .findFirst()
                .orElseThrow(() -> new AssertionError("edge not found: " + text + " in " + ran.records()));
        return new LinkedHashMap<>(AnalysisTestSupport.metadataOf(edge));
    }

    private static String edgeText(Map<String, Object> edge) {
        return (edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId")).replace("java:", "");
    }
}
