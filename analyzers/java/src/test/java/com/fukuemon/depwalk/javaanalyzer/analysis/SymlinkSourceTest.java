package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** ソースルートの中の symlink の {@code .java} を、symlink の path のまま解析することを確認する。 */
class SymlinkSourceTest {

    private static final String T = """
            package p;
            public class T { public void t() {} public static class N { public void n() {} } }
            """;

    private static final String U = """
            package p;
            public class U extends T { void u() { new T().t(); t(); new T.N().n(); Runnable r = new T()::t; } }
            """;

    private static final String SVC = """
            package p;
            public interface Svc { void go(); }
            """;

    private static final String IMPL = """
            package p;
            public class Impl implements Svc { public void go() {} void u(Svc s) { s.go(); } }
            """;

    /** 修飾付き new の匿名クラス本体で、JavaParser は外側の型の同名の field を選ぶ。 */
    private static final String SHADOWED_FIELD = """
            package p;
            public class Outer {
                static class A { void hit() {} }
                static class B { void hit() {} }
                A target = new A();
                class Inner { B target = new B(); }
                Outer make() { return this; }
                void run() {
                    make().new Inner() {
                        void work() { target.hit(); }
                    };
                }
            }
            """;

    private static final Set<String> T_CALLEES = Set.of(
            "java:p.T#<init>()", "java:p.T#t()", "java:p.T$N#<init>()", "java:p.T$N#n()");

    @ParameterizedTest
    @ValueSource(strings = {"workspace/real/T.java", "outside/T.java"})
    @DisplayName("symlink の型への線は、実体が workspace の内でも外でも出て、node の path は symlink になる")
    void callsIntoSymlinkedType(String real, @TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        write(root, real, T);
        write(root, "workspace/src/p/U.java", U);
        link(root, "workspace/src/p/T.java", real);

        AnalysisTestSupport.Ran ran = analyze(root, List.of("src"), Map.of("p/T.java", T, "p/U.java", U));

        assertAll(
                () -> assertEquals(T_CALLEES, callees(ran), () -> ran.records().toString()),
                () -> assertEquals(Set.of("src/p/T.java"), nodePaths(ran, "java:p.T"),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("symlink の interface の呼び出しは、宣言への線と実装の候補の線を出す")
    void callsThroughSymlinkedInterface(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        write(root, "workspace/real/Svc.java", SVC);
        write(root, "workspace/src/p/Impl.java", IMPL);
        link(root, "workspace/src/p/Svc.java", "workspace/real/Svc.java");

        AnalysisTestSupport.Ran ran =
                analyze(root, List.of("src"), Map.of("p/Svc.java", SVC, "p/Impl.java", IMPL));

        assertAll(
                () -> assertEquals(Set.of("java:p.Svc#go()", "java:p.Impl#go()"), callees(ran),
                        () -> ran.records().toString()),
                () -> assertEquals(Set.of("src/p/Svc.java"), nodePaths(ran, "java:p.Svc"),
                        () -> ran.records().toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"workspace/real/Outer.java", "outside/Outer.java"})
    @DisplayName("symlink の file の中の呼び出しも javac の解決を使い、線の path は symlink になる")
    void callsInsideSymlinkedFileUseJavac(String real, @TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        write(root, real, SHADOWED_FIELD);
        link(root, "workspace/src/p/Outer.java", real);

        AnalysisTestSupport.Ran ran = analyze(root, List.of("src"), Map.of("p/Outer.java", SHADOWED_FIELD));

        List<Map<String, Object>> hits = ran.byType("callEdge").stream()
                .filter(edge -> ((String) edge.get("calleeMethodId")).endsWith("#hit()"))
                .toList();
        assertAll(
                () -> assertEquals(List.of("java:p.Outer$B#hit()"),
                        hits.stream().map(edge -> edge.get("calleeMethodId")).toList(),
                        () -> ran.records().toString()),
                () -> assertEquals(List.of("src/p/Outer.java"), hits.stream()
                        .map(edge -> path(edge, "callSite"))
                        .toList()),
                () -> assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr()));
    }

    @Test
    @DisplayName("実体と、それを指す symlink の両方が解析対象のとき、型への線を出す")
    void realFileAndSymlinkInScope(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        write(root, "workspace/lib/p/T.java", T);
        write(root, "workspace/src/p/U.java", U);
        link(root, "workspace/src/p/T.java", "workspace/lib/p/T.java");

        AnalysisTestSupport.Ran ran =
                analyze(root, List.of("src", "lib"), Map.of("p/T.java", T, "p/U.java", U));

        assertEquals(T_CALLEES, callees(ran), () -> ran.records().toString());
    }

    @Test
    @DisplayName("2 つの symlink が同じ実体を指すとき、型への線を出す")
    void twoSymlinksToOneFile(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        write(root, "workspace/real/T.java", T);
        write(root, "workspace/src/p/U.java", U);
        link(root, "workspace/src/p/T.java", "workspace/real/T.java");
        link(root, "workspace/src/q/T.java", "workspace/real/T.java");

        AnalysisTestSupport.Ran ran = analyze(root, List.of("src"), Map.of("p/T.java", T, "p/U.java", U));

        assertEquals(T_CALLEES, callees(ran), () -> ran.records().toString());
    }

    @Test
    @DisplayName("依存 module の symlink の型への線を出す")
    void callsIntoSymlinkedTypeOfDependencyModule(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        Path workspace = root.resolve("workspace");
        String app = "package q; public class App { void run() { new p.T().t(); } }";
        write(root, "workspace/real/T.java", T);
        write(root, "workspace/app/src/q/App.java", app);
        link(root, "workspace/lib/src/p/T.java", "workspace/real/T.java");
        Path libClasses = root.resolve("lib-classes");
        Path appClasses = root.resolve("app-classes");
        AnalysisTestSupport.compileFixture(
                root.resolve("lib-build"), libClasses, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("p/T.java", T));
        AnalysisTestSupport.compileFixture(
                root.resolve("app-build"), appClasses, AnalysisTestSupport.FIXTURE_RELEASE, List.of(libClasses),
                Map.of("q/App.java", app));

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(
                new MultiContextAnalysisTestSupport.Project(":lib", workspace.resolve("lib"),
                        List.of(workspace.resolve("lib/src")), List.of(), List.of(libClasses), List.of()),
                new MultiContextAnalysisTestSupport.Project(":app", workspace.resolve("app"),
                        List.of(workspace.resolve("app/src")), List.of(libClasses), List.of(appClasses),
                        List.of(":lib"))), null);

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEquals(Set.of("java:p.T#<init>()", "java:p.T#t()"), callees(ran), () -> ran.records().toString());
    }

    private static void write(Path root, String path, String source) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    private static void link(Path root, String link, String target) throws Exception {
        Path file = root.resolve(link);
        Files.createDirectories(file.getParent());
        Files.createSymbolicLink(file, file.getParent().relativize(root.resolve(target)));
    }

    /** {@code sources} を compile し、{@code root/workspace} を strict で解析する。 */
    private static AnalysisTestSupport.Ran analyze(Path root, List<String> sourceRoots, Map<String, String> sources)
            throws Exception {
        Path classes = root.resolve("classes");
        AnalysisTestSupport.compileFixture(
                root.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                root.resolve("workspace"), sourceRoots, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        return ran;
    }

    private static String path(Map<String, Object> record, String field) {
        Map<String, Object> location = AnalysisTestSupport.field(record, field);
        return (String) location.get("path");
    }

    private static Set<String> callees(AnalysisTestSupport.Ran ran) {
        Set<String> callees = new TreeSet<>();
        for (Map<String, Object> edge : ran.byType("callEdge")) {
            callees.add((String) edge.get("calleeMethodId"));
        }
        return callees;
    }

    private static Set<String> nodePaths(AnalysisTestSupport.Ran ran, String methodIdPrefix) {
        Set<String> paths = new TreeSet<>();
        for (Map<String, Object> symbol : ran.byType("methodSymbol")) {
            if (((String) symbol.get("methodId")).startsWith(methodIdPrefix)) {
                paths.add(path(symbol, "sourceLocation"));
            }
        }
        return paths;
    }
}
