package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** javac の解決結果を JavaParser より先に使うことと、使えないときに JavaParser へ戻ることを確認する。 */
class JavacPriorityTest {

    /** 修飾付き new の匿名クラス本体で、JavaParser は外側の型の同名の field を選ぶ。 */
    private static final String SHADOWED_FIELD = """
            package com.example;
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

    private static final String SHADOWED_CALLER = "java:com.example.Outer$1#work()";

    private static final JavacCallIndex.Builder UNAVAILABLE =
            (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("test unavailable");

    @Test
    @DisplayName("JavaParser と javac が違う呼び出し先を選ぶとき、javac の呼び出し先への線だけを出す")
    void javacTargetReplacesJavaParserTarget(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, "com/example/Outer.java", SHADOWED_FIELD);

        assertEquals(Set.of("java:com.example.Outer$B#hit()"), callees(ran, SHADOWED_CALLER, "hit"));
    }

    @Test
    @DisplayName("javac が使えないときは JavaParser の線を出し、診断で分かる")
    void unavailableJavacKeepsJavaParserTarget(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, "com/example/Outer.java", SHADOWED_FIELD, UNAVAILABLE);

        assertEquals(Set.of("java:com.example.Outer$A#hit()"), callees(ran, SHADOWED_CALLER, "hit"));
        assertTrue(ran.byType("diagnostic").stream()
                        .anyMatch(d -> "JAVA_JAVAC_UNAVAILABLE".equals(d.get("code"))),
                () -> ran.records().toString());
    }

    @Test
    @DisplayName("呼び出しの位置が合わないときは JavaParser の線を出し、javacMismatch に数える")
    void mismatchedSiteKeepsJavaParserTarget(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, "com/example/Outer.java", SHADOWED_FIELD,
                (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.forTesting(Set.of(), Map.of()));

        assertEquals(Set.of("java:com.example.Outer$A#hit()"), callees(ran, SHADOWED_CALLER, "hit"));
        assertTrue(ran.stderr().matches("(?s).*javacMismatch=[1-9].*"), ran::stderr);
    }

    @Test
    @DisplayName("外部の型から継承した型変数の引数の method は、型変数を消した methodId への線にする")
    void inheritedGenericMethodUsesErasedParameterType(@TempDir Path temp) throws Exception {
        Path apiJar = AnalysisTestSupport.buildJar(temp, "api", Map.of(
                "api/Crud.java", "package api; public interface Crud<T, I> { <S extends T> S save(S entity); }",
                "api/Paged.java", "package api; public interface Paged<T, I> extends Crud<T, I> {}"));
        String source = """
                package com.example;
                public class Service {
                    interface Repo extends api.Paged<String, Long> {}
                    void create(Repo repo) { repo.save("x"); }
                }
                """;
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/Service.java", source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(apiJar),
                Map.of("com/example/Service.java", source));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(apiJar.toString(), classes.toString()));

        assertEquals(Set.of("java:com.example.Service$Repo#save(java.lang.Object)"),
                callees(ran, "java:com.example.Service#create(com.example.Service$Repo)", "save"),
                () -> ran.records().toString());
    }

    @Test
    @DisplayName("複数の constructor がある型の Foo::new は、javac が型で選ぶ constructor への線にする")
    void constructorReferenceUsesJavacOverload(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, "com/example/S.java", """
                package com.example;
                public class S {
                    static class Foo {
                        Foo(String... s) {}
                        Foo(Object a, Integer b) {}
                    }
                    void run() {
                        java.util.function.BiFunction<String, String, Foo> make = Foo::new;
                    }
                }
                """);

        assertEquals(Set.of("java:com.example.S$Foo#<init>(java.lang.String[])"),
                callees(ran, "java:com.example.S#run()", "<init>"), () -> ran.records().toString());
    }

    @Test
    @DisplayName("定数の本体と enum に型の違う同名の method があるとき、this.f(...) と f(...) は javac が選ぶ宣言への線にする")
    void constantBodyCallsUseJavacDeclaration(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = runStrict(temp, "com/example/E.java", """
                package com.example;
                public enum E {
                    A {
                        void f(int i) {}
                        void run() {
                            this.f(1);
                            f(1);
                        }
                    };
                    void f(Object o) {}
                }
                """);

        List<String> calls = ran.byType("callEdge").stream()
                .filter(edge -> "java:com.example.E$1#run()".equals(edge.get("callerMethodId")))
                .map(edge -> AnalysisTestSupport.<Map<String, Object>>field(edge, "callSite").get("startLine")
                        + " " + edge.get("calleeMethodId"))
                .sorted()
                .toList();
        assertEquals(List.of("6 java:com.example.E$1#f(int)", "7 java:com.example.E$1#f(int)"), calls,
                () -> ran.records().toString());
    }

    @Test
    @DisplayName("javac が不採用にした文の呼び出しは、JavaParser が解決した線を出す")
    void rejectedStatementKeepsJavaParserTarget(@TempDir Path temp) throws Exception {
        String source = """
                package com.example;
                public class S {
                    String known() { return ""; }
                    void use(String a, int b) {}
                    void run() {
                        use(known(), undefinedName);
                    }
                }
                """;
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "com/example/S.java", source);
        Map<String, Object> metadata = incompleteMetadata(temp.resolve("classes"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);
        AnalysisTestSupport.Ran unavailable =
                AnalysisTestSupport.runWithJavacIndexBuilder(workspace, metadata, UNAVAILABLE);

        assertEquals(Set.of("java:com.example.S#known()"),
                callees(ran, "java:com.example.S#run()", "known"), () -> ran.records().toString());
        assertEquals(edges(unavailable), edges(ran));
    }

    @Test
    @DisplayName("匿名クラスの生成は、外部の class を継承するときは線を出さず、interface を実装するときは匿名クラスの constructor への線を出す")
    void anonymousClassConstructorEdges(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, "com/example/S.java", """
                package com.example;
                public class S {
                    interface I {}
                    void run() {
                        new Thread() {};
                        new I() {};
                        new Object() {};
                    }
                }
                """);

        assertEquals(Set.of("java:com.example.S$2#<init>()"),
                callees(ran, "java:com.example.S#run()", "<init>"), () -> ran.records().toString());
    }

    @Test
    @DisplayName("interface の呼び出しと関数型 interface の呼び出しは、javac の有無によらず候補の線と呼び出し追跡の線を出す")
    void candidateAndCallableEdgesDoNotDependOnJavac(@TempDir Path temp) throws Exception {
        String source = """
                package com.example;
                public class S {
                    interface Greeter { void greet(); }
                    static class Hello implements Greeter { public void greet() {} }
                    static void target() {}
                    void call(Greeter greeter) { greeter.greet(); }
                    void use(Runnable task) { task.run(); }
                    void run() { use(S::target); }
                }
                """;
        AnalysisTestSupport.Ran ran = run(temp.resolve("javac"), "com/example/S.java", source);
        AnalysisTestSupport.Ran unavailable =
                run(temp.resolve("unavailable"), "com/example/S.java", source, UNAVAILABLE);

        assertAll(
                () -> assertEquals(
                        Set.of("java:com.example.S$Greeter#greet()", "java:com.example.S$Hello#greet()"),
                        callees(ran, "java:com.example.S#call(com.example.S$Greeter)", "greet")),
                () -> assertTrue(
                        callees(ran, "java:com.example.S#use(java.lang.Runnable)", "target")
                                .contains("java:com.example.S#target()"),
                        () -> ran.records().toString()),
                () -> assertEquals(edges(unavailable), edges(ran)));
    }

    @Test
    @DisplayName("内側のクラスから外側のクラスが継承した外部の method を呼ぶとき、外側のクラスに引き上げる")
    void inheritedMethodCalledFromInnerClassIsLiftedToOuterClass(@TempDir Path temp) throws Exception {
        Path apiJar = AnalysisTestSupport.buildJar(temp, "api", Map.of(
                "api/Base.java", "package api; public class Base { public void touch() {} }"));
        String source = """
                package com.example;
                public class Outer extends api.Base {
                    class Inner {
                        void run() { touch(); }
                    }
                }
                """;
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(apiJar),
                Map.of("com/example/Outer.java", source));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(apiJar.toString(), classes.toString()));

        // 宣言型の線は候補の線として残る。
        assertEquals(Set.of("java:api.Base#touch()", "java:com.example.Outer#touch()"),
                callees(ran, "java:com.example.Outer$Inner#run()", "touch"), () -> ran.records().toString());
    }

    @Test
    @DisplayName("record の accessor と hashCode() と enum の values() の node は、型の宣言の行を持つ")
    void implicitMemberNodesKeepTypeLine(@TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = run(temp, "com/example/S.java", """
                package com.example;
                public class S {
                    record R(int a) {}
                    enum K { X }
                    void run() {
                        new R(1).a();
                        new R(1).hashCode();
                        K.values();
                    }
                }
                """);

        assertEquals(3, startLine(ran, "java:com.example.S$R#a()"));
        assertEquals(3, startLine(ran, "java:com.example.S$R#hashCode()"));
        assertEquals(4, startLine(ran, "java:com.example.S$K#values()"));
    }

    /** 欠落を許さずに解析する。 */
    private static AnalysisTestSupport.Ran runStrict(Path temp, String path, String source) throws Exception {
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, path, source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of(path, source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        return ran;
    }

    private static AnalysisTestSupport.Ran run(Path temp, String path, String source) throws Exception {
        return run(temp, path, source, null);
    }

    private static AnalysisTestSupport.Ran run(
            Path temp, String path, String source, JavacCallIndex.Builder builder) throws Exception {
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, path, source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of(path, source));
        // constraint: 修飾付き new の匿名クラスの生成は JavaParser が解決できないので、javac を差し替える実行は欠落を許す。
        Map<String, Object> metadata = incompleteMetadata(classes);
        AnalysisTestSupport.Ran ran = builder == null
                ? AnalysisTestSupport.run(workspace, metadata)
                : AnalysisTestSupport.runWithJavacIndexBuilder(workspace, metadata, builder);
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        return ran;
    }

    private static Map<String, Object> incompleteMetadata(Path classes) throws Exception {
        java.nio.file.Files.createDirectories(classes);
        Map<String, Object> metadata = new HashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        return metadata;
    }

    private static Set<String> callees(AnalysisTestSupport.Ran ran, String caller, String name) {
        Set<String> callees = new TreeSet<>();
        for (Map<String, Object> edge : ran.byType("callEdge")) {
            String callee = (String) edge.get("calleeMethodId");
            if (caller.equals(edge.get("callerMethodId")) && callee.contains("#" + name + "(")) {
                callees.add(callee);
            }
        }
        return callees;
    }

    private static Set<String> edges(AnalysisTestSupport.Ran ran) {
        Set<String> edges = new TreeSet<>();
        for (Map<String, Object> edge : ran.byType("callEdge")) {
            edges.add(edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId") + " "
                    + new java.util.TreeMap<>(AnalysisTestSupport.metadataOf(edge)));
        }
        return edges;
    }

    private static int startLine(AnalysisTestSupport.Ran ran, String methodId) {
        Map<String, Object> node = ran.byType("methodSymbol").stream()
                .filter(symbol -> methodId.equals(symbol.get("methodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(methodId + " not found in " + ran.records()));
        Map<String, Object> location = AnalysisTestSupport.field(node, "sourceLocation");
        return ((Number) location.get("startLine")).intValue();
    }
}
