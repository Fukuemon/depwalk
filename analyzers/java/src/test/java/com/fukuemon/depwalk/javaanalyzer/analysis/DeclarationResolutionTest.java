package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.fukuemon.depwalk.javaanalyzer.analysis.AnalysisTestSupport.metadataOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("宣言列挙側の解決失敗の扱い")
class DeclarationResolutionTest {

    private static final Path FIXTURE = Path.of("src/test/resources/fixtures/declrecovery");

    @Test
    @DisplayName("解決できないメソッド / constructor 宣言があるとき、field の初期化子の caller としても失敗した constructor を含め、宣言ごとに 1 件の details を載せて解析を fatal にする")
    void unresolvableMethodAndConstructorDeclarationsFailTheRequest() throws Exception {
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                FIXTURE, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size());
        assertEquals("JAVA_INCOMPLETE_ANALYSIS", errors.get(0).get("code"));

        List<Map<String, Object>> details = AnalysisTestSupport.field(errors.get(0), "details");
        List<Map<String, Object>> declarationDetails = details.stream()
                .filter(d -> "unresolved-declaration".equals(metadataOf(d).get("reason")))
                .toList();
        assertEquals(List.of("broken", "BadDecl"), declarationDetails.stream()
                        .map(d -> metadataOf(d).get("target"))
                        .toList(),
                () -> "each unresolvable declaration must be reported once, in source order: " + details);
        for (Map<String, Object> detail : declarationDetails) {
            assertEquals("JAVA_UNRESOLVED_SYMBOL", detail.get("code"));
            assertEquals("com/example/BadDecl.java",
                    ((Map<?, ?>) detail.get("sourceLocation")).get("path"));
            Object exceptionClass = metadataOf(detail).get("exceptionClass");
            assertTrue(((String) exceptionClass).matches("[\\w.$]+"),
                    () -> "exceptionClass must be a bare class name: " + exceptionClass);
        }

        Map<String, Object> metadata = AnalysisTestSupport.field(errors.get(0), "metadata");
        Map<String, Object> reasonCounts = AnalysisTestSupport.field(metadata, "reasonCounts");
        // field の初期化子の呼び出しは、caller の constructor を resolve できないため unresolved-caller で残る。
        assertEquals(Map.of(
                        "JAVA_UNRESOLVED_SYMBOL:unresolved-caller", 1L,
                        "JAVA_UNRESOLVED_SYMBOL:unresolved-declaration", 2L),
                reasonCounts.entrySet().stream().collect(Collectors.toMap(
                        Map.Entry::getKey, e -> ((Number) e.getValue()).longValue())));
        assertEquals(3, ((Number) metadata.get("total")).intValue());
        assertEquals(details.size(), ((Number) metadata.get("total")).intValue());
    }

    @Test
    @DisplayName("allowIncompleteAnalysis を有効にしたとき、解決できない宣言だけを飛ばして warning (JAVA_UNRESOLVED_SYMBOL) を出し、解析全体は継続する")
    void allowIncompleteAnalysisSkipsUnresolvableDeclarationsAndContinues() throws Exception {
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(FIXTURE, metadata, null, null, null, null);

        assertEquals(0, ran.exitCode(), ran.stderr());

        List<Map<String, Object>> diagnostics = ran.byType("diagnostic");
        // constructor の resolve の失敗は field の初期化子と constructor 自身の両方の走査で起きるが、
        // 同じ宣言の diagnostic は重複を除いて 1 回だけ出す。初期化子の呼び出し自体は caller 未解決の call として出す。
        assertSingleOmissionDiagnostic(
                diagnostics, "failed to resolve constructor declaration: BadDecl", "declaration");
        assertSingleOmissionDiagnostic(
                diagnostics, "failed to resolve method declaration: broken", "declaration");
        assertSingleOmissionDiagnostic(
                diagnostics, "failed to resolve the caller of MethodCallExpr", "call");
        assertTrue(ran.stderr().contains("gap[JAVA_UNRESOLVED_SYMBOL:unresolved-declaration]=2"),
                () -> "callSiteSummary must report the unresolvable declarations: " + ran.stderr());

        List<Map<String, Object>> nodes = ran.byType("methodSymbol");
        assertFalse(nodes.stream().anyMatch(n -> "java:com.example.BadDecl#broken(UnknownParam)".equals(n.get("methodId"))),
                "the method whose declaration could not be resolved must not be enumerated: " + nodes);
        assertTrue(nodes.stream().anyMatch(n -> "java:com.example.BadDecl#safe()".equals(n.get("methodId"))),
                "other declarations in the same file must still be enumerated: " + nodes);

        List<Map<String, Object>> edges = ran.byType("callEdge");
        assertTrue(edges.stream().anyMatch(e ->
                        "java:com.example.Caller#run()".equals(e.get("callerMethodId"))
                                && "java:com.example.Caller#helper()".equals(e.get("calleeMethodId"))),
                "other files' declarations and call edges must still be produced: " + edges);
    }

    @Test
    @DisplayName("同じ行に並ぶ複数の未解決 constructor overload とフィールド初期化子の呼び出しがあっても、JAVA_INTERNAL_ERROR にならず未解決診断として報告される")
    void sameLineUnresolvedConstructorOverloadsDoNotCauseInternalError(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String missingSource = """
                package example;

                public class Missing {}
                """;
        String source = """
                package example;

                public class A {
                    int x = helper();
                    A(Missing a) {} A(Missing a, int b) {}
                    static int helper() { return 1; }
                }
                """;
        Path libClasses = build.resolve("lib");
        AnalysisTestSupport.compileFixture(
                build.resolve("lib-src"), libClasses, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Missing.java", missingSource));
        AnalysisTestSupport.writeSource(workspace, "example/A.java", source);
        AnalysisTestSupport.compileFixture(
                build.resolve("src"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(libClasses),
                Map.of("example/A.java", source));

        AnalysisTestSupport.Ran fatal = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(1, fatal.exitCode(), fatal.stderr());
        List<Map<String, Object>> errors = fatal.byType("error");
        assertEquals(1, errors.size());
        assertEquals("JAVA_INCOMPLETE_ANALYSIS", errors.get(0).get("code"),
                () -> "must not fail with JAVA_INTERNAL_ERROR: " + errors);
        Map<String, Object> errorMeta = AnalysisTestSupport.field(errors.get(0), "metadata");
        Map<String, Object> reasonCounts = AnalysisTestSupport.field(errorMeta, "reasonCounts");
        assertEquals(Map.of(
                        "JAVA_UNRESOLVED_SYMBOL:unresolved-caller", 2L,
                        "JAVA_UNRESOLVED_SYMBOL:unresolved-declaration", 2L),
                reasonCounts.entrySet().stream().collect(Collectors.toMap(
                        Map.Entry::getKey, e -> ((Number) e.getValue()).longValue())));

        Map<String, Object> allowIncomplete = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        allowIncomplete.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran partial = AnalysisTestSupport.run(workspace, allowIncomplete);

        assertEquals(0, partial.exitCode(), () -> partial.stderr() + partial.records());
        assertTrue(partial.stderr().contains("silentOmission=0"), partial.stderr());
        assertEquals(2, partial.byType("diagnostic").stream()
                        .filter(d -> "declaration".equals(d.get("omission"))
                                && "failed to resolve constructor declaration: A".equals(d.get("message")))
                        .count(),
                () -> "expected 2 declaration omission diagnostics: " + partial.byType("diagnostic"));
        assertSingleOmissionDiagnostic(
                partial.byType("diagnostic"), "failed to resolve the caller of MethodCallExpr", "call");
    }

    @Test
    @DisplayName("同じ行に並ぶ複数の未解決メソッド overload にも別々の仮 ID が割り当てられ、内部エラーにならない")
    void sameLineUnresolvedMethodOverloadsReceiveDistinctPlaceholderIds(@TempDir Path workspace) throws Exception {
        String source = """
                package example;

                public class B {
                    void f(Missing a) { helper(); } void f(Missing a, int b) { helper(); }
                    static void helper() {}
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/B.java", source);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertEquals(2, ran.byType("diagnostic").stream()
                        .filter(d -> "declaration".equals(d.get("omission"))
                                && "failed to resolve method declaration: f".equals(d.get("message")))
                        .count(),
                () -> "expected 2 method declaration omission diagnostics: " + ran.byType("diagnostic"));
        assertEquals(2, ran.byType("diagnostic").stream()
                        .filter(d -> "call".equals(d.get("omission"))
                                && "failed to resolve the caller of MethodCallExpr".equals(d.get("message")))
                        .count(),
                () -> "expected 2 call omission diagnostics: " + ran.byType("diagnostic"));
    }

    /** 同じ message の diagnostic が全部で 1 件であることを先に確認し、その 1 件の属性を検証する。 */
    private static void assertSingleOmissionDiagnostic(
            List<Map<String, Object>> diagnostics, String message, String expectedOmission) {
        List<Map<String, Object>> matched = diagnostics.stream()
                .filter(d -> message.equals(d.get("message")))
                .toList();
        assertEquals(1, matched.size(),
                () -> "expected exactly 1 diagnostic with message '" + message + "': " + diagnostics);
        Map<String, Object> diagnostic = matched.get(0);
        assertEquals("JAVA_UNRESOLVED_SYMBOL", diagnostic.get("code"), () -> "diagnostic: " + diagnostic);
        assertEquals("warning", diagnostic.get("severity"), () -> "diagnostic: " + diagnostic);
        assertEquals(expectedOmission, diagnostic.get("omission"), () -> "diagnostic: " + diagnostic);
    }
}
