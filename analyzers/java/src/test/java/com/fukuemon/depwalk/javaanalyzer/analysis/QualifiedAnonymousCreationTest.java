package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.fukuemon.depwalk.javaanalyzer.analysis.AnalysisTestSupport.metadataOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("修飾付き new の匿名クラス生成における StackOverflowError の隔離")
class QualifiedAnonymousCreationTest {

    private static final String QUALIFIED_ANONYMOUS = """
            package example;

            public class Outer {
                class Inner {}
                Outer make() { return this; }
                void run() {
                    make().new Inner() {};
                }
            }
            """;

    @Test
    @DisplayName("修飾付き new の匿名クラス生成を通常モードで解析するとき、StackOverflowError で落ちず JAVA_INCOMPLETE_ANALYSIS に未解決の呼び出しが載る")
    void qualifiedAnonymousCreationReportsIncompleteAnalysisInsteadOfCrashing(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", QUALIFIED_ANONYMOUS));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records());
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size(), () -> "expected fatal error record: " + ran.records());
        assertEquals("JAVA_INCOMPLETE_ANALYSIS", errors.get(0).get("code"),
                () -> "must not fail with JAVA_INTERNAL_ERROR: " + errors);
        List<Map<String, Object>> details = AnalysisTestSupport.field(errors.get(0), "details");
        assertTrue(details != null && details.stream().anyMatch(d ->
                        "unresolved-constructor-call".equals(metadataOf(d).get("reason"))
                                && "Inner".equals(metadataOf(d).get("target"))
                                && StackOverflowError.class.getName().equals(metadataOf(d).get("exceptionClass"))),
                () -> "expected unresolved-constructor-call with StackOverflowError: " + details);
    }

    @Test
    @DisplayName("修飾付き new の匿名クラス生成を allowIncompleteAnalysis=true で解析するとき、異常終了せず make への edge と抜けの診断が出る")
    void qualifiedAnonymousCreationReportsGapWhenAllowingIncomplete(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", QUALIFIED_ANONYMOUS));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer#make()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer#make(): " + ran.byType("callEdge"));
        List<Map<String, Object>> callOmissions = ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                        && "call".equals(d.get("omission"))
                        && "java:example.Outer#run()".equals(d.get("relatedMethodId")))
                .toList();
        assertEquals(1, callOmissions.size(), () -> "expected 1 call omission: " + ran.byType("diagnostic"));
        assertEquals(StackOverflowError.class.getName(),
                metadataOf(callOmissions.get(0)).get("exceptionClass"),
                () -> "expected StackOverflowError in diagnostic metadata: " + callOmissions.get(0));
    }

    @Test
    @DisplayName("classes が無い状態で修飾付き new の匿名クラス生成を解析するとき、StackOverflowError で落ちず 2 件の呼び出しがどちらも抜けとして残る")
    void qualifiedAnonymousCreationWithoutClassesRecordsBothGaps(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        long callOmissions = ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                        && "call".equals(d.get("omission"))
                        && "java:example.Outer#run()".equals(d.get("relatedMethodId")))
                .count();
        assertEquals(2, callOmissions,
                () -> "expected both make() and make().new Inner() {} as omissions: " + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("修飾付き new の匿名クラスの引数と本体にメソッド呼び出しがあるとき、StackOverflowError で落ちず抜けを黙って消さない")
    void qualifiedAnonymousCreationWithBodyMembersDoesNotCrash(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                public class Outer {
                    class Inner {
                        Inner(int v) {}
                        void base() {}
                    }
                    Outer make() { return this; }
                    int arg() { return 1; }
                    void helper() {}
                    void run() {
                        make().new Inner(arg()) {
                            void work() {
                                helper();
                                base();
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", source));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer#make()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer#make(): " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer#arg()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer#arg(): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run()".equals(d.get("relatedMethodId"))),
                () -> "expected omission diagnostic for qualified anonymous creation: " + ran.byType("diagnostic"));
    }
}
