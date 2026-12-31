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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** 複数の project が同じ package の {@code package-info.java} を持つ形を確認する。 */
@DisplayName("複数の project の package-info.java と、呼び出しグラフ")
class PackageDeclarationTest {

    private static final String BASE = "package d; public class Base { public Base self() { return this; } }";

    /** {@code generated()} はソースに無く、{@code .class} にだけある。 */
    private static final String BASE_COMPILED =
            "package d; public class Base { public Base self() { return this; } public Base generated() { return this; } }";

    private static final String MID =
            "package d; public class Mid { public Object call(Base b) { return b.generated().self(); } }";

    /** 条件式の中の lambda の引数の型は、JavaParser では解決できず、javac の索引でだけ解決する。 */
    private static final String LAMBDA = " java.util.function.Function<Base, Object> run("
            + "java.util.function.Function<Base, Object> g) { return g != null ? g : o -> o.generated().self(); }";

    private static final String APP = "package d; public class App {"
            + " Object near(Mid m, Base b) { return m.call(b); }"
            + LAMBDA + " }";

    private static final String APP_OF_TWO = "package d; public class App {" + LAMBDA + " }";

    static Stream<Arguments> declarations() {
        return Stream.of(
                Arguments.of("2 つの project", 2, List.of(0, 1)),
                Arguments.of("3 つの project", 3, List.of(0, 1, 2)),
                Arguments.of("依存される 2 つの project だけ", 3, List.of(0, 1)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("declarations")
    @DisplayName("package-info.java が複数の project にあっても、record は無いときと同じになる")
    void declarationDoesNotChangeTheResult(String shape, int count, List<Integer> declared, @TempDir Path temp)
            throws Exception {
        Chain chain = chain(temp, count);

        AnalysisTestSupport.Ran without = chain.run();
        for (int i : declared) {
            chain.write(i, "package-info.java", "/** p" + i + ". */\n@Deprecated\npackage d;\n");
        }
        AnalysisTestSupport.Ran with = chain.run();

        assertAll(
                () -> assertTrue(edges(with).contains("java:d.App#run(java.util.function.Function) -> java:d.Base#self()"),
                        () -> with.records().toString()),
                () -> assertTrue(
                        edges(with).contains("java:d.App#run(java.util.function.Function) -> java:d.Base#generated()"),
                        () -> with.records().toString()),
                () -> assertTrue(with.byType("diagnostic").isEmpty(), () -> with.records().toString()),
                () -> assertEquals(without.records(), with.records()),
                () -> assertEquals(0, with.exitCode()));
    }

    @Test
    @DisplayName("classes output に package-info.class があっても、record は無いときと同じになる")
    void declarationClassFileDoesNotChangeTheResult(@TempDir Path temp) throws Exception {
        Chain chain = chain(temp, 2);

        AnalysisTestSupport.Ran without = chain.run();
        for (int i = 0; i < 2; i++) {
            String declaration = "/** p" + i + ". */\n@Deprecated\npackage d;\n";
            chain.write(i, "package-info.java", declaration);
            Path classes = chain.projects().get(i).classesOutputDirectories().get(0);
            AnalysisTestSupport.compileFixture(temp.resolve("build-info-p" + i), classes,
                    AnalysisTestSupport.FIXTURE_RELEASE, List.of(), Map.of("d/package-info.java", declaration));
            assertTrue(Files.exists(classes.resolve("d/package-info.class")));
        }
        AnalysisTestSupport.Ran with = chain.run();

        assertAll(
                () -> assertEquals(without.records(), with.records()),
                () -> assertEquals(0, with.exitCode()));
    }

    @Test
    @DisplayName("2 つの project の package-info.java が違う名前の型を持つとき、それぞれの型へ線を出す")
    void differentTypesInDeclarations(@TempDir Path temp) throws Exception {
        Chain chain = chain(temp, 2);
        for (int i = 0; i < 2; i++) {
            chain.write(i, "package-info.java", "package d;\nclass Own" + i + " { static void h() {} }\n");
            chain.write(i, "Use" + i + ".java", "package d; public class Use" + i + " { void u() { Own" + i + ".h(); } }");
        }

        AnalysisTestSupport.Ran ran = chain.run();

        assertAll(
                () -> assertTrue(edges(ran).contains("java:d.Use0#u() -> java:d.Own0#h()"),
                        () -> ran.records().toString()),
                () -> assertTrue(edges(ran).contains("java:d.Use1#u() -> java:d.Own1#h()"),
                        () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.records().toString()),
                () -> assertEquals(0, ran.exitCode()));
    }

    static Stream<Arguments> duplicateTypes() {
        String declaring = "package d;\nclass Hidden {}\n";
        return Stream.of(
                Arguments.of("両方の package-info.java", "package-info.java", declaring, "package-info.java", declaring),
                Arguments.of("依存の側が package-info.java", "package-info.java", declaring, "Hidden.java", declaring),
                Arguments.of("依存する側が package-info.java", "Hidden.java", declaring, "package-info.java", declaring));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("duplicateTypes")
    @DisplayName("package-info.java に書いた型の名前が project の間で重なるとき、JAVA_INVALID_SOURCE_ROOTS で失敗する")
    void duplicateTypeInDeclarationFails(
            String shape, String dependencyFile, String dependencySource, String file, String source,
            @TempDir Path temp) throws Exception {
        Chain chain = chain(temp, 2);
        chain.write(0, dependencyFile, dependencySource);
        chain.write(1, file, source);

        AnalyzerFatalException e = assertThrows(AnalyzerFatalException.class, chain::run);

        assertAll(
                () -> assertEquals(JavaErrorCode.JAVA_INVALID_SOURCE_ROOTS, e.errorCode()),
                // constraint: 型の名前で終わる message は、parse の後の確認が出したことを示す。
                () -> assertTrue(e.getMessage().endsWith(": d.Hidden"), e::getMessage));
    }

    @Test
    @DisplayName("依存の関係が無い 2 つの project で型の名前が重なるとき、JAVA_INVALID_SOURCE_ROOTS で失敗する")
    void duplicateTypeInIndependentProjectsFails(@TempDir Path temp) throws Exception {
        Chain chain = chain(temp, 2);
        for (int i = 0; i < 2; i++) {
            chain.write(i, "package-info.java", "package d;\nclass Hidden {}\n");
        }
        List<MultiContextAnalysisTestSupport.Project> independent = chain.projects().stream()
                .map(project -> new MultiContextAnalysisTestSupport.Project(project.projectPath(),
                        project.projectDirectory(), project.sourceDirectories(), List.of(),
                        project.classesOutputDirectories(), List.of()))
                .toList();

        AnalyzerFatalException e = assertThrows(
                AnalyzerFatalException.class, () -> new Chain(chain.workspace(), independent).run());

        assertAll(
                () -> assertEquals(JavaErrorCode.JAVA_INVALID_SOURCE_ROOTS, e.errorCode()),
                () -> assertTrue(e.getMessage().endsWith(": d.Hidden"), e::getMessage));
    }

    /** p0 から順に前の project の全てに依存し、同じ package {@code d} を持つ project の列。 */
    private record Chain(Path workspace, List<MultiContextAnalysisTestSupport.Project> projects) {
        AnalysisTestSupport.Ran run() throws Exception {
            return MultiContextAnalysisTestSupport.run(workspace, projects, null);
        }

        void write(int project, String file, String source) throws Exception {
            AnalysisTestSupport.writeSource(workspace, "p" + project + "/src/d/" + file, source);
        }
    }

    private static Chain chain(Path temp, int count) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace")).toRealPath();
        List<String> names = count == 2 ? List.of("Base", "App") : List.of("Base", "Mid", "App");
        List<String> sources = count == 2 ? List.of(BASE, APP_OF_TWO) : List.of(BASE, MID, APP);
        List<MultiContextAnalysisTestSupport.Project> projects = new ArrayList<>();
        List<Path> outputs = new ArrayList<>();
        List<String> dependencies = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String file = "d/" + names.get(i) + ".java";
            AnalysisTestSupport.writeSource(workspace, "p" + i + "/src/" + file, sources.get(i));
            Path classes = workspace.resolve("p" + i + "/build/classes");
            AnalysisTestSupport.compileFixture(temp.resolve("build-p" + i), classes,
                    AnalysisTestSupport.FIXTURE_RELEASE, List.copyOf(outputs),
                    Map.of(file, i == 0 ? BASE_COMPILED : sources.get(i)));
            projects.add(new MultiContextAnalysisTestSupport.Project(":p" + i, workspace.resolve("p" + i),
                    List.of(workspace.resolve("p" + i + "/src")), List.copyOf(outputs), List.of(classes),
                    List.copyOf(dependencies)));
            outputs.add(classes);
            dependencies.add(":p" + i);
        }
        return new Chain(workspace, projects);
    }

    private static List<String> edges(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(edge -> edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId"))
                .toList();
    }
}
