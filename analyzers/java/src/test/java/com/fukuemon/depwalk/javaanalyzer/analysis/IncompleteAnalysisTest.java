package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.fukuemon.depwalk.javaanalyzer.analysis.AnalysisTestSupport.metadataOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("未解決の scope 内呼び出しの fatal 化 (JAVA_INCOMPLETE_ANALYSIS)")
class IncompleteAnalysisTest {

    @TempDir
    Path workspace;

    @Test
    @DisplayName("未解決の呼び出しがあるとき、全件を決定順・自己完結の details に載せて解析を fatal にする")
    void unresolvedCallsFailTheRequestWithOrderedSelfContainedDetails() throws Exception {
        write("com/example/A.java", """
                package com.example;
                public class A {
                    void first() { MissingOne.go(); }
                }
                """);
        write("com/example/B.java", """
                package com.example;
                public class B {
                    void second() { MissingTwo.go(); new MissingThree(); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size());
        Map<String, Object> error = errors.get(0);
        assertEquals("JAVA_INCOMPLETE_ANALYSIS", error.get("code"));

        List<Map<String, Object>> details = AnalysisTestSupport.field(error, "details");
        assertEquals(3, details.size(), "all primary diagnostics must be reported without truncation");
        // 決定順 (workspace 相対 path → 位置)。
        assertEquals("com/example/A.java",
                ((Map<?, ?>) details.get(0).get("sourceLocation")).get("path"));
        assertEquals("com/example/B.java",
                ((Map<?, ?>) details.get(1).get("sourceLocation")).get("path"));
        for (Map<String, Object> detail : details) {
            assertEquals("JAVA_UNRESOLVED_SYMBOL", detail.get("code"));
            Map<String, Object> metadata = AnalysisTestSupport.field(detail, "metadata");
            assertTrue(metadata.containsKey("callKind"));
            assertTrue(metadata.containsKey("reason"));
            // 診断 metadata (解決段階 / 例外クラス名 / receiver 式種別 /
            // receiver 型取得成否) は call 解決の失敗段階を表すため、caller 宣言側の
            // 失敗 (unresolved-caller) には載らない。exceptionClass はクラス名のみで、
            // message や source 断片を含む自由文であってはならない (他 field は
            // 安定値の契約 (reason / target / callKind) が sanitize を担保する)。
            if (!"unresolved-caller".equals(metadata.get("reason"))) {
                assertTrue(metadata.containsKey("resolutionPhase"), () -> "resolutionPhase missing: " + metadata);
                assertTrue(metadata.containsKey("receiverKind"), () -> "receiverKind missing: " + metadata);
                assertTrue(metadata.containsKey("receiverTypeResolved"), () -> "receiverTypeResolved missing: " + metadata);
            }
            Object exceptionClass = metadata.get("exceptionClass");
            if (exceptionClass != null) {
                assertTrue(((String) exceptionClass).matches("[\\w.$]+"),
                        () -> "exceptionClass must be a bare class name: " + exceptionClass);
            }
            String serialized = detail.toString();
            assertFalse(serialized.contains(workspace.toString()), "no absolute paths in details");
        }

        Map<String, Object> metadata = AnalysisTestSupport.field(error, "metadata");
        assertEquals(3, ((Number) metadata.get("total")).intValue());
        Map<String, Object> reasonCounts = AnalysisTestSupport.field(metadata, "reasonCounts");
        int sum = reasonCounts.values().stream().mapToInt(v -> ((Number) v).intValue()).sum();
        assertEquals(3, sum, "reasonCounts must agree with total");
        // fatal は先行 warning を無効化するため、SootUp 未利用 (source-only) の
        // context 数を upstream cause として error metadata で自己完結に保持する。
        assertEquals(1, ((Number) metadata.get("sootUpUnavailableContexts")).intValue());

        // serialized byte 数 metric: details が空でなく、全 detail が payload に載る。
        byte[] serialized = new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsBytes(error);
        assertTrue(serialized.length > 200, "serialized error record bytes = " + serialized.length);

        // ledger summary (集計行) は成功経路だけの出力。fatal 経路では出力しない。
        assertFalse(ran.stderr().contains("silentOmission"),
                "fatal path must not print the ledger summary: " + ran.stderr());
    }

    @Test
    @DisplayName("caller の宣言自体が解決できないとき、その配下の呼び出しも完全性 gate に残って fatal になる")
    void callsUnderUnresolvableCallerDeclarationsRemainInTheCompletenessGate() throws Exception {
        // caller 宣言 (parameter 型が未解決) が placeholder へ落ちる場合、その配下の
        // call site は edge を出せないため emitted でなく primary diagnostic として
        // fatal に残る。
        write("com/example/C.java", """
                package com.example;
                public class C {
                    void broken(Missing param) { helper(); }
                    void helper() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size());
        assertEquals("JAVA_INCOMPLETE_ANALYSIS", errors.get(0).get("code"));
        List<Map<String, Object>> details = AnalysisTestSupport.field(errors.get(0), "details");
        assertTrue(details.stream().anyMatch(d ->
                        "unresolved-caller".equals(metadataOf(d).get("reason"))),
                () -> "expected an unresolved-caller primary diagnostic: " + details);
    }

    @Test
    @DisplayName("callKind ごとに、失敗した解決段階と receiver の情報が診断 metadata に載る")
    void diagnosticMetadataIdentifiesFailedStagePerCallKind() throws Exception {
        write("com/example/D.java", """
                package com.example;
                public class D {
                    void methodCall() { MissingType.go(); }
                    Runnable methodReference() { return MissingRef::run; }
                    Object objectCreation() { return new MissingCtor(); }
                }
                """);
        write("com/example/E.java", """
                package com.example;
                public class E extends MissingBase {
                    E() { super(1); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size());
        List<Map<String, Object>> details = AnalysisTestSupport.field(errors.get(0), "details");

        Map<String, Object> methodCall = detailByCallKind(details, "method-call");
        assertEquals("bytecode-rescue", metadataOf(methodCall).get("resolutionPhase"));
        assertEquals("NameExpr", metadataOf(methodCall).get("receiverKind"));
        assertEquals(Boolean.FALSE, metadataOf(methodCall).get("receiverTypeResolved"));
        assertTrue(((String) metadataOf(methodCall).get("exceptionClass")).matches("[\\w.$]+"));

        // method reference と explicit super も、diagnostic にする前に bytecode の救済を試みるので、
        // phase は bytecode-rescue になる。
        Map<String, Object> methodReference = detailByCallKind(details, "method-reference");
        assertEquals("bytecode-rescue", metadataOf(methodReference).get("resolutionPhase"));
        assertEquals("TypeExpr", metadataOf(methodReference).get("receiverKind"));
        assertEquals(Boolean.FALSE, metadataOf(methodReference).get("receiverTypeResolved"));

        Map<String, Object> objectCreation = detailByCallKind(details, "object-creation");
        assertEquals("bytecode-rescue", metadataOf(objectCreation).get("resolutionPhase"));
        assertEquals("none", metadataOf(objectCreation).get("receiverKind"));

        Map<String, Object> explicitSuper = detailByCallKind(details, "explicit-constructor-invocation");
        assertEquals("bytecode-rescue", metadataOf(explicitSuper).get("resolutionPhase"));
        assertEquals("super", metadataOf(explicitSuper).get("receiverKind"));
    }

    private static Map<String, Object> detailByCallKind(List<Map<String, Object>> details, String callKind) {
        return details.stream()
                .filter(d -> callKind.equals(metadataOf(d).get("callKind")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no detail for callKind " + callKind + ": " + details));
    }

    @Test
    @DisplayName("allowIncompleteAnalysis を有効にしたとき、fatal にせず解決済みの graph と残った診断を公開する")
    void allowIncompleteAnalysisPublishesPartialGraphInsteadOfFatal() throws Exception {
        write("com/example/A.java", """
                package com.example;
                public class A {
                    void first() { MissingOne.go(); }
                    void ok() { helper(); }
                    void helper() {}
                }
                """);

        Map<String, Object> metadata = new java.util.LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(0, ran.exitCode(), () -> ran.records().toString() + ran.stderr());
        assertTrue(ran.byType("error").isEmpty(), () -> "no fatal error expected: " + ran.byType("error"));

        List<Map<String, Object>> edges = ran.byType("callEdge");
        assertTrue(edges.stream().anyMatch(e -> e.get("calleeMethodId").toString().endsWith("#helper()")),
                () -> "resolved call must still be published: " + edges);

        List<Map<String, Object>> diagnostics = ran.byType("diagnostic");
        Map<String, Object> unresolvedDiagnostic = diagnostics.stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "the remaining unresolved call must stay visible as a diagnostic: " + diagnostics));

        // allowIncompleteAnalysis で成功したときも要因を分類できるように、診断の 4 項目
        // (resolutionPhase、exceptionClass、receiverKind、receiverTypeResolved) を
        // streaming する diagnostic record に載せる。
        Map<String, Object> diagnosticMetadata = AnalysisTestSupport.field(unresolvedDiagnostic, "metadata");
        assertTrue(diagnosticMetadata != null && diagnosticMetadata.containsKey("resolutionPhase"),
                () -> "diagnostic metadata must carry resolutionPhase even in the opt-in success path: "
                        + unresolvedDiagnostic);
        assertTrue(diagnosticMetadata.containsKey("receiverKind"), () -> "receiverKind missing: " + diagnosticMetadata);
        assertTrue(diagnosticMetadata.containsKey("receiverTypeResolved"),
                () -> "receiverTypeResolved missing: " + diagnosticMetadata);

        assertTrue(ran.stderr().contains("diagnostic[JAVA_UNRESOLVED_SYMBOL:unresolved-method-call]=1"),
                () -> "callSiteSummary must report the remaining diagnostic count: " + ran.stderr());
    }

    @Test
    @DisplayName("allowIncompleteAnalysis の値が不正のとき、JAVA_INVALID_REQUEST として要求を拒否する")
    void allowIncompleteAnalysisRejectsMalformedValue() throws Exception {
        write("com/example/Ok.java", """
                package com.example;
                public class Ok {
                    void run() { helper(); }
                    void helper() {}
                }
                """);

        Map<String, Object> metadata = new java.util.LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("yes"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size());
        assertEquals("JAVA_INVALID_REQUEST", errors.get(0).get("code"));
    }

    @Test
    @DisplayName("未解決の呼び出しが無いとき、silentOmission=0 の集計とともに解析が成功する")
    void cleanWorkspaceSucceedsWithZeroSilentOmission() throws Exception {
        write("com/example/Ok.java", """
                package com.example;
                public class Ok {
                    void run() { helper(); }
                    void helper() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(0, ran.exitCode(), ran.stderr());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.stderr().contains("emitted="), ran.stderr());
    }

    @Test
    @DisplayName("抜けを許すとき、呼び出しと宣言の抜けの diagnostic に omission を付け、呼び出し元を解決できない呼び出しも call にする")
    void omissionKindsAreReportedForCallsAndDeclarations() throws Exception {
        write("com/example/C.java", """
                package com.example;
                public class C {
                    void broken(Missing param) { helper(); }
                    void first() { MissingOne.go(); }
                    void helper() {}
                }
                """);

        AnalysisTestSupport.Ran ran = runAllowingIncomplete();

        assertEquals(0, ran.exitCode(), ran.stderr());
        assertEquals(List.of("call@3", "call@4", "declaration@3"), omissionsOf(ran));
    }

    @Test
    @DisplayName("呼び出し元の宣言を解決できない呼び出しは、失敗の案内でも呼び出しの箇所として数える")
    void failureMessageCountsDeclarationsAndCallsAsPlaces() throws Exception {
        write("com/example/C.java", """
                package com.example;
                public class C {
                    void broken(Missing param) { helper(); }
                    void helper() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        assertEquals("failed to analyze 2 locations. Pass --analyzer-meta allowIncompleteAnalysis=true"
                        + " to output a result with omissions.",
                ran.byType("error").get(0).get("message"));
    }

    @Test
    @DisplayName("呼び出し元と呼び出し先がどちらも未解決のとき、diagnostic の relatedMethodId に仮の ID を載せず省略する")
    void placeholderCallerIdIsOmittedFromRelatedMethodId() throws Exception {
        write("com/example/BothBroken.java", """
                package com.example;
                public class BothBroken {
                    void broken(Missing param) { MissingOne.go(); }
                }
                """);

        AnalysisTestSupport.Ran ran = runAllowingIncomplete();

        assertEquals(0, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> callOmissions = ran.byType("diagnostic").stream()
                .filter(d -> "call".equals(d.get("omission")))
                .toList();
        assertEquals(1, callOmissions.size(), () -> "expected 1 call omission: " + ran.byType("diagnostic"));
        assertFalse(callOmissions.get(0).containsKey("relatedMethodId"),
                () -> "placeholder caller id must not be exposed as relatedMethodId: " + callOmissions.get(0));
    }

    @Test
    @DisplayName("複数の constructor の先頭が解決できず後ろに解決できる constructor があるとき、relatedMethodId には実在の ID が残る")
    void firstResolvedCallerIdIsUsedWhenLeadingConstructorIsUnresolvable() throws Exception {
        write("com/example/MixedConstructors.java", """
                package com.example;
                public class MixedConstructors {
                    Object value = MissingOne.go();
                    MixedConstructors(Missing param) {}
                    MixedConstructors(int size) {}
                }
                """);

        AnalysisTestSupport.Ran ran = runAllowingIncomplete();

        assertEquals(0, ran.exitCode(), ran.stderr());
        List<Map<String, Object>> callOmissions = ran.byType("diagnostic").stream()
                .filter(d -> "call".equals(d.get("omission")))
                .toList();
        assertEquals(1, callOmissions.size(), () -> "expected 1 call omission: " + ran.byType("diagnostic"));
        assertEquals("java:com.example.MixedConstructors#<init>(int)", callOmissions.get(0).get("relatedMethodId"),
                () -> "expected the resolved constructor id as relatedMethodId: " + callOmissions.get(0));
    }

    @Test
    @DisplayName("複数の constructor が呼び出し元になる呼び出しは、明細が呼び出し元ごとでも、件数は箇所の数にする")
    void fieldInitializerCallIsCountedOncePerPlace() throws Exception {
        write("com/example/F.java", """
                package com.example;
                public class F {
                    Object value = MissingOne.go();
                    F() {}
                    F(int size) {}
                }
                """);

        AnalysisTestSupport.Ran fatal = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        Map<String, Object> error = fatal.byType("error").get(0);
        assertEquals(2, AnalysisTestSupport.<List<?>>field(error, "details").size());
        assertEquals("failed to resolve 1 call. Pass --analyzer-meta allowIncompleteAnalysis=true"
                + " to output a result with omissions.", error.get("message"));
        assertEquals(List.of("call@3"), omissionsOf(runAllowingIncomplete()));
    }

    @Test
    @DisplayName("未解決の呼び出しが複数箇所あるとき、失敗の案内の文が複数形になる")
    void failureMessageUsesPluralForMultipleUnresolvedCalls() throws Exception {
        write("com/example/Multi.java", """
                package com.example;
                public class Multi {
                    void first() { MissingOne.go(); }
                    void second() { MissingTwo.go(); }
                }
                """);

        AnalysisTestSupport.Ran fatal = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, fatal.exitCode(), fatal.stderr());
        assertEquals("failed to resolve 2 calls. Pass --analyzer-meta allowIncompleteAnalysis=true"
                        + " to output a result with omissions.",
                fatal.byType("error").get(0).get("message"));
    }

    @Test
    @DisplayName("field 初期化子が複数あっても、解決できない constructor の宣言の抜けは 1 回だけ出す")
    void unresolvableConstructorDeclarationIsReportedOnce() throws Exception {
        write("com/example/G.java", """
                package com.example;
                public class G {
                    Object first = helper();
                    Object second = helper();
                    G(Missing param) {}
                    static Object helper() { return null; }
                }
                """);

        AnalysisTestSupport.Ran ran = runAllowingIncomplete();

        assertEquals(List.of("call@3", "call@4", "declaration@5"), omissionsOf(ran));
    }

    @Test
    @DisplayName("Bean の候補が 0 件の diagnostic には omission を付けない")
    void missingBeanCandidateIsNotAnOmission() throws Exception {
        write("org/springframework/stereotype/Component.java", """
                package org.springframework.stereotype;
                public @interface Component {}
                """);
        write("com/example/Port.java", """
                package com.example;
                public interface Port {}
                """);
        write("com/example/Consumer.java", """
                package com.example;
                @org.springframework.stereotype.Component
                public class Consumer {
                    Consumer(Port port) {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(0, ran.exitCode(), ran.stderr());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        String.valueOf(d.get("message")).startsWith("no Spring Bean candidate")),
                () -> "expected the Bean diagnostic: " + ran.byType("diagnostic"));
        assertEquals(List.of(), omissionsOf(ran));
    }

    private AnalysisTestSupport.Ran runAllowingIncomplete() throws Exception {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        return AnalysisTestSupport.run(workspace, metadata, null, null, null, null);
    }

    /** omission を持つ diagnostic を、"種類@行" の辞書順で返す。 */
    private static List<String> omissionsOf(AnalysisTestSupport.Ran ran) {
        return ran.byType("diagnostic").stream()
                .filter(d -> d.containsKey("omission"))
                .map(d -> d.get("omission") + "@" + ((Map<?, ?>) d.get("sourceLocation")).get("startLine"))
                .sorted()
                .toList();
    }

    private void write(String relative, String source) throws Exception {
        Path file = workspace.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }
}
