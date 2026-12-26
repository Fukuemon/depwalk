package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * javac の採番の規則は次のとおりである。
 * <ul>
 *   <li>匿名クラス: 直近の enclosing class ごとに 1 始まりのソース出現順
 *       ({@code Outer$Nested} 内の最初の匿名クラスは、{@code Outer} 直下に先行する匿名クラスが
 *       あっても {@code Outer$Nested$1})。</li>
 *   <li>ローカルクラス: {@code Outer$<n><Name>} 形式。n は同名ローカルクラスの enclosing class 内
 *       出現順。</li>
 * </ul>
 */
@DisplayName("匿名クラス / ローカルクラスの binary name 採番の JVM 互換性")
class BinaryNameNumberingTest {

    private static final Path FIXTURE = Path.of("src/test/resources/fixtures/binarynames");

    private AnalysisTestSupport.Ran run() throws Exception {
        return AnalysisTestSupport.run(
                FIXTURE, AnalysisTestSupport.classpathMetadata(), null, null, null, null);
    }

    private static Set<String> methodIds(AnalysisTestSupport.Ran ran) {
        return ran.byType("methodSymbol").stream()
                .map(n -> (String) n.get("methodId"))
                .collect(Collectors.toSet());
    }

    @Test
    @DisplayName("入れ子クラス内の匿名クラスは、直近の囲みクラスごとに 1 から採番される")
    void anonymousClassInNestedTypeIsNumberedPerImmediateEnclosingClass() throws Exception {
        Set<String> ids = methodIds(run());
        // Nested 内の匿名クラスは、Outer 直下に先行する匿名クラス (first() 内) があっても $Nested$1。
        assertTrue(ids.contains("java:com.example.Outer$Nested$1#run()"), ids.toString());
    }

    @Test
    @DisplayName("外側クラス直下の匿名クラスは、入れ子クラス内の匿名クラスを数えずに独立して採番される")
    void anonymousClassesInOuterAreNumberedIndependentlyOfNestedOnes() throws Exception {
        Set<String> ids = methodIds(run());
        assertTrue(ids.contains("java:com.example.Outer$1#run()"), ids.toString());
        // second() 内の匿名クラスは Outer 直下の 2 個目 (Nested 内のものは数えない) なので $2。
        assertTrue(ids.contains("java:com.example.Outer$2#run()"), ids.toString());
    }

    @Test
    @DisplayName("同名のローカルクラスは、JVM 互換の Outer$<n><Name> 形式で出現順に採番される")
    void localClassesUseJvmCompatibleNumberedNameForm() throws Exception {
        Set<String> ids = methodIds(run());
        assertTrue(ids.contains("java:com.example.Outer$1Local#go()"), ids.toString());
        assertTrue(ids.contains("java:com.example.Outer$2Local#go()"), ids.toString());
    }

    @Test
    @DisplayName("ローカルクラス内からの呼び出しは、そのローカルクラスの binary name が呼び出し元として記録される")
    void callInsideLocalClassIsAttributedToTheLocalClassBinaryName() throws Exception {
        AnalysisTestSupport.Ran ran = run();
        List<Map<String, Object>> edges = ran.byType("callEdge");
        assertTrue(edges.stream().anyMatch(e ->
                        "java:com.example.Outer$1Local#go()".equals(e.get("callerMethodId"))
                                && "java:com.example.Outer#helper()".equals(e.get("calleeMethodId"))),
                "call from inside a local class must be attributed to the local class binary name: " + edges);
    }

    @Test
    @DisplayName("出力される全ての binary name が、javac が実際に生成する class ファイル名のいずれかと一致する")
    void everyEmittedBinaryNameMatchesAClassFileGeneratedByJavac(@TempDir Path classesDir) throws Exception {
        Set<String> javacBinaryNames = compileFixtureWithJavac(classesDir);

        AnalysisTestSupport.Ran ran = run();
        assertEquals(0, ran.exitCode());
        Set<String> emittedBinaryNames = methodIds(ran).stream()
                .map(BinaryNameNumberingTest::declaringBinaryNameOf)
                .collect(Collectors.toSet());

        for (String binaryName : emittedBinaryNames) {
            assertTrue(javacBinaryNames.contains(binaryName),
                    "analyzer-emitted binary name \"" + binaryName + "\" must match a javac-generated class file; "
                            + "javac produced: " + javacBinaryNames);
        }
    }

    @Test
    @DisplayName("メソッド内で宣言したローカル record は番号付きの binary name になり、SootUp の警告が出ない")
    void localRecordUsesNumberedBinaryNameWithoutSootUpWarning(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                public class Outer {
                    void run() {
                        record LocalRec() {
                            void m() {}
                        }
                        new LocalRec().m();
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", source));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        Set<String> ids = methodIds(ran);
        assertTrue(ids.contains("java:example.Outer$1LocalRec#m()"), ids.toString());
        assertTrue(ids.contains("java:example.Outer$1LocalRec#<init>()"), ids.toString());
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(d -> "JAVA_SOOTUP_UNAVAILABLE".equals(d.get("code"))),
                () -> "must not emit JAVA_SOOTUP_UNAVAILABLE for local record: " + ran.byType("diagnostic"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$1LocalRec#m()".equals(e.get("calleeMethodId"))),
                () -> "expected edge to numbered local record method: " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName("同名のローカル class とローカル record や入れ子のローカル record は、javac のクラス名と同じ連番になる")
    void localRecordsShareNumberingWithSameNameLocalClassesAndMatchJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                public class LocalMix {
                    void first() {
                        class Same {
                            void a() {}
                        }
                        record Rec(int x) {
                            void m() {}
                        }
                        new Same().a();
                        new Rec(1).m();
                    }

                    void second() {
                        record Same() {
                            void b() {}
                        }
                        record Rec(String s) {
                            void m() {
                                record Deep() {
                                    void d() {}
                                }
                                new Deep().d();
                            }
                        }
                        new Same().b();
                        new Rec("x").m();
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/LocalMix.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/LocalMix.java", source));

        Set<String> javacBinaryNames;
        try (Stream<Path> walk = Files.walk(classes)) {
            javacBinaryNames = walk.filter(p -> p.toString().endsWith(".class"))
                    .map(p -> {
                        String relative = classes.relativize(p).toString().replace(java.io.File.separatorChar, '/');
                        return relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
                    })
                    .collect(Collectors.toSet());
        }

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        Set<String> ids = methodIds(ran);
        assertTrue(ids.contains("java:example.LocalMix$1Same#a()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalMix$2Same#b()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalMix$1Rec#m()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalMix$2Rec#m()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalMix$2Rec$1Deep#d()"), ids.toString());
        Set<String> emittedBinaryNames = ids.stream()
                .map(BinaryNameNumberingTest::declaringBinaryNameOf)
                .collect(Collectors.toSet());
        for (String binaryName : emittedBinaryNames) {
            assertTrue(javacBinaryNames.contains(binaryName),
                    "emitted binary name " + binaryName + " not in javac classes " + javacBinaryNames);
        }
    }

    @Test
    @DisplayName("メソッド内でローカル enum を 1 つ宣言するとき、番号付きの binary name になり SootUp の警告が出ない")
    void localEnumUsesNumberedBinaryNameWithoutSootUpWarning(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                public class Outer {
                    void run() {
                        enum LocalEnum {
                            A;
                            void m() {}
                        }
                        LocalEnum.A.m();
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", source));

        Set<String> javacBinaryNames = collectJavacBinaryNames(classes);
        assertTrue(javacBinaryNames.contains("example.Outer$1LocalEnum"), javacBinaryNames.toString());

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        Set<String> ids = methodIds(ran);
        assertTrue(ids.contains("java:example.Outer$1LocalEnum#m()"), ids.toString());
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(d -> "JAVA_SOOTUP_UNAVAILABLE".equals(d.get("code"))),
                () -> "must not emit JAVA_SOOTUP_UNAVAILABLE for local enum: " + ran.byType("diagnostic"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$1LocalEnum#m()".equals(e.get("calleeMethodId"))),
                () -> "expected edge to numbered local enum method: " + ran.byType("callEdge"));
        assertAllBinaryNamesInJavacOutput(ids, javacBinaryNames);
    }

    @Test
    @DisplayName("同じ名前のローカル enum を 2 つのメソッドで宣言するとき、javac のクラス名と同じ連番になる")
    void sameNameLocalEnumsInTwoMethodsReceiveSequentialNumbersMatchingJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                public class TwoEnums {
                    void first() {
                        enum LocalEnum {
                            A;
                            void a() {}
                        }
                        LocalEnum.A.a();
                    }

                    void second() {
                        enum LocalEnum {
                            B;
                            void b() {}
                        }
                        LocalEnum.B.b();
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/TwoEnums.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/TwoEnums.java", source));

        Set<String> javacBinaryNames = collectJavacBinaryNames(classes);
        assertTrue(javacBinaryNames.contains("example.TwoEnums$1LocalEnum"), javacBinaryNames.toString());
        assertTrue(javacBinaryNames.contains("example.TwoEnums$2LocalEnum"), javacBinaryNames.toString());

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        Set<String> ids = methodIds(ran);
        assertTrue(ids.contains("java:example.TwoEnums$1LocalEnum#a()"), ids.toString());
        assertTrue(ids.contains("java:example.TwoEnums$2LocalEnum#b()"), ids.toString());
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(d -> "JAVA_SOOTUP_UNAVAILABLE".equals(d.get("code"))),
                () -> "must not emit JAVA_SOOTUP_UNAVAILABLE for local enums: " + ran.byType("diagnostic"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.TwoEnums#first()".equals(e.get("callerMethodId"))
                                && "java:example.TwoEnums$1LocalEnum#a()".equals(e.get("calleeMethodId"))),
                () -> "expected edge to first local enum: " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.TwoEnums#second()".equals(e.get("callerMethodId"))
                                && "java:example.TwoEnums$2LocalEnum#b()".equals(e.get("calleeMethodId"))),
                () -> "expected edge to second local enum: " + ran.byType("callEdge"));
        assertAllBinaryNamesInJavacOutput(ids, javacBinaryNames);
    }

    @Test
    @DisplayName("ローカル enum がローカル class やローカル record と混ざるとき、同名の連番を共有し javac のクラス名と一致する")
    void localEnumsShareNumberingWithSameNameLocalClassesAndRecordsAndMatchJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                public class LocalEnumMix {
                    void first() {
                        class Same {
                            void a() {}
                        }
                        enum WithBody {
                            X {
                                void body() {}
                            };
                            void m() {}
                        }
                        new Same().a();
                        WithBody.X.m();
                    }

                    void second() {
                        record Same() {
                            void b() {}
                        }
                        new Same().b();
                    }

                    void third() {
                        enum Same {
                            C;
                            void c() {
                                enum Deep {
                                    D;
                                    void d() {}
                                }
                                Deep.D.d();
                            }
                        }
                        Same.C.c();
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/LocalEnumMix.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/LocalEnumMix.java", source));

        Set<String> javacBinaryNames = collectJavacBinaryNames(classes);
        assertTrue(javacBinaryNames.contains("example.LocalEnumMix$1Same"), javacBinaryNames.toString());
        assertTrue(javacBinaryNames.contains("example.LocalEnumMix$2Same"), javacBinaryNames.toString());
        assertTrue(javacBinaryNames.contains("example.LocalEnumMix$3Same"), javacBinaryNames.toString());
        assertTrue(javacBinaryNames.contains("example.LocalEnumMix$1WithBody"), javacBinaryNames.toString());
        assertTrue(javacBinaryNames.contains("example.LocalEnumMix$1WithBody$1"), javacBinaryNames.toString());
        assertTrue(javacBinaryNames.contains("example.LocalEnumMix$3Same$1Deep"), javacBinaryNames.toString());

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        Set<String> ids = methodIds(ran);
        assertTrue(ids.contains("java:example.LocalEnumMix$1Same#a()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalEnumMix$2Same#b()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalEnumMix$3Same#c()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalEnumMix$1WithBody#m()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalEnumMix$1WithBody$1#body()"), ids.toString());
        assertTrue(ids.contains("java:example.LocalEnumMix$3Same$1Deep#d()"), ids.toString());
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(d -> "JAVA_SOOTUP_UNAVAILABLE".equals(d.get("code"))),
                () -> "must not emit JAVA_SOOTUP_UNAVAILABLE for mixed local types: " + ran.byType("diagnostic"));
        assertAllBinaryNamesInJavacOutput(ids, javacBinaryNames);
    }

    private static Set<String> collectJavacBinaryNames(Path classesDir) throws IOException {
        try (Stream<Path> walk = Files.walk(classesDir)) {
            return walk.filter(p -> p.toString().endsWith(".class"))
                    .map(p -> {
                        String relative = classesDir.relativize(p).toString().replace(java.io.File.separatorChar, '/');
                        return relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
                    })
                    .collect(Collectors.toSet());
        }
    }

    private static void assertAllBinaryNamesInJavacOutput(Set<String> ids, Set<String> javacBinaryNames) {
        Set<String> emittedBinaryNames = ids.stream()
                .map(BinaryNameNumberingTest::declaringBinaryNameOf)
                .collect(Collectors.toSet());
        for (String binaryName : emittedBinaryNames) {
            assertTrue(javacBinaryNames.contains(binaryName),
                    "emitted binary name " + binaryName + " not in javac classes " + javacBinaryNames);
        }
    }

    /** methodId ({@code java:<binaryName>#<name>(<params>)}) から宣言型 binary name を取り出す。 */
    private static String declaringBinaryNameOf(String methodId) {
        String withoutPrefix = methodId.substring("java:".length());
        return withoutPrefix.substring(0, withoutPrefix.indexOf('#'));
    }

    private static Set<String> compileFixtureWithJavac(Path classesDir) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            fileManager.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classesDir.toFile()));
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(
                    List.of(FIXTURE.resolve("com/example/Outer.java")));
            boolean ok = compiler.getTask(null, fileManager, null, null, null, units).call();
            if (!ok) {
                throw new IllegalStateException("failed to compile fixture Outer.java with javac");
            }
        }
        try (Stream<Path> walk = Files.walk(classesDir)) {
            return walk.filter(p -> p.toString().endsWith(".class"))
                    .map(p -> {
                        String relative = classesDir.relativize(p).toString().replace(java.io.File.separatorChar, '/');
                        return relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
                    })
                    .collect(Collectors.toSet());
        }
    }
}
