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
        assertCallAccountedFor(ran, "java:example.Outer$1#work()", "java:example.Outer#helper()", 14);
        assertCallAccountedFor(ran, "java:example.Outer$1#work()", "java:example.Outer$Inner#base()", 15);
    }

    private static void assertCallAccountedFor(
            AnalysisTestSupport.Ran ran, String callerMethodId, String expectedCalleeMethodId, int line) {
        boolean hasEdge = ran.byType("callEdge").stream().anyMatch(e -> {
            Map<String, Object> callSite = AnalysisTestSupport.field(e, "callSite");
            int startLine = callSite != null ? ((Number) callSite.get("startLine")).intValue() : -1;
            return callerMethodId.equals(e.get("callerMethodId"))
                    && expectedCalleeMethodId.equals(e.get("calleeMethodId"))
                    && startLine == line;
        });
        boolean hasOmission = ran.byType("diagnostic").stream().anyMatch(d -> {
            Map<String, Object> loc = AnalysisTestSupport.field(d, "sourceLocation");
            int startLine = loc != null ? ((Number) loc.get("startLine")).intValue() : -1;
            return "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                    && "call".equals(d.get("omission"))
                    && callerMethodId.equals(d.get("relatedMethodId"))
                    && startLine == line;
        });
        assertTrue(hasEdge || hasOmission,
                () -> "expected edge or call omission for " + callerMethodId + " -> " + expectedCalleeMethodId
                        + " at line " + line + "; edges=" + ran.byType("callEdge")
                        + " diagnostics=" + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("継承元に同名・同引数数の別型 overload があるとき、StackOverflowError 後の救済で子クラスの別型メソッドへ誤って edge を出さない")
    void stackOverflowRescueDoesNotBindToWrongOverloadWhenBaseDeclaresSameArityOverload(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;

                class Base {
                    Outer make(int i) { return new Outer(); }
                }

                public class Outer extends Base {
                    class Inner {}
                    Outer make(String s) { return this; }
                    void run() {
                        make(1).new Inner() {};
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
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer#make(java.lang.String)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Outer#make(String): " + ran.byType("callEdge"));
        boolean resolvedBaseMake = ran.byType("callEdge").stream().anyMatch(e ->
                "java:example.Outer#run()".equals(e.get("callerMethodId"))
                        && "java:example.Base#make(int)".equals(e.get("calleeMethodId")));
        boolean recordedUnresolvedMake = ran.byType("diagnostic").stream().anyMatch(d ->
                "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                        && "call".equals(d.get("omission"))
                        && "java:example.Outer#run()".equals(d.get("relatedMethodId"))
                        && "MethodCallExpr".equals(String.valueOf(d.get("message")).replace("failed to resolve ", "")));
        assertTrue(resolvedBaseMake || recordedUnresolvedMake,
                () -> "expected either Base#make(int) edge or unresolved-method-call gap: edges="
                        + ran.byType("callEdge") + " diagnostics=" + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("修飾付き new の匿名クラス本体にある EventListener は、publishEvent からの edge と entryPoint を失わない")
    void eventListenerInsideQualifiedAnonymousClassIsIndexedWithEdgeAndEntryPoint(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String eventListenerAnno = """
                package org.springframework.context.event;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface EventListener {}
                """;
        String publisherIface = """
                package org.springframework.context;
                public interface ApplicationEventPublisher {
                    void publishEvent(Object event);
                }
                """;
        String outerSource = """
                package example;
                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.context.event.EventListener;

                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    void register() {
                        make().new Inner() {
                            @EventListener
                            public void handle(String event) {}
                        };
                    }
                    void trigger(ApplicationEventPublisher publisher) {
                        publisher.publishEvent("hello");
                    }
                }
                """;
        AnalysisTestSupport.writeSource(
                workspace, "org/springframework/context/event/EventListener.java", eventListenerAnno);
        AnalysisTestSupport.writeSource(
                workspace, "org/springframework/context/ApplicationEventPublisher.java", publisherIface);
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", outerSource);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of(
                        "org/springframework/context/event/EventListener.java", eventListenerAnno,
                        "org/springframework/context/ApplicationEventPublisher.java", publisherIface,
                        "example/Outer.java", outerSource));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        String listenerId = "java:example.Outer$1#handle(java.lang.String)";
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#trigger(org.springframework.context.ApplicationEventPublisher)"
                                .equals(e.get("callerMethodId"))
                                && listenerId.equals(e.get("calleeMethodId"))),
                () -> "expected event edge to anonymous listener: " + ran.byType("callEdge"));
        Map<String, Object> listenerNode = ran.byType("methodSymbol").stream()
                .filter(n -> listenerId.equals(n.get("methodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("listener symbol missing: " + ran.byType("methodSymbol")));
        assertEquals(List.of("org.springframework.context.event.EventListener"),
                metadataOf(listenerNode).get("entryPoint"),
                () -> "expected entryPoint metadata on anonymous listener: " + listenerNode);
    }

    @Test
    @DisplayName("修飾付き new の匿名クラス本体にアノテーション付きメソッド・呼び出し・メソッド参照・new を置いても解析が止まらない")
    void qualifiedAnonymousCreationBodyWithAnnotationsCallsRefsAndNewCompletes(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String customAnno = """
                package example;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface Tag {}
                """;
        String outerSource = """
                package example;
                import java.util.function.Supplier;

                public class Outer {
                    class Inner {
                        Inner() {}
                    }
                    static class Box {
                        Box() {}
                        Box(int x) {}
                        void ping() {}
                    }
                    Outer make() { return this; }
                    void helper() {}
                    void run() {
                        make().new Inner() {
                            @Tag
                            @Deprecated
                            void annotated() {
                                localMethod();
                                helper();
                                Box b = new Box();
                                b.ping();
                                Runnable r1 = this::localMethod;
                                Runnable r2 = b::ping;
                                Supplier<Box> s = Box::new;
                                Supplier<Inner> si = Inner::new;
                                r1.run();
                                r2.run();
                                s.get();
                                si.get();
                            }
                            void localMethod() {}
                        };
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/Tag.java", customAnno);
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", outerSource);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Tag.java", customAnno, "example/Outer.java", outerSource));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
    }

    @Test
    @DisplayName("修飾付き new の匿名クラス本体に未解決アノテーション・ローカルクラスの new とメソッド呼び出しとコンストラクタ参照を置いても解析が止まらない")
    void qualifiedAnonymousCreationBodyWithUnresolvedAnnotationAndLocalTypeMembersCompletes(
            @TempDir Path workspace) throws Exception {
        String source = """
                package example;
                import java.util.function.Function;
                import java.util.function.Supplier;

                public class Outer {
                    class Inner {
                        Inner() {}
                    }
                    Outer make() { return this; }
                    void run() {
                        make().new Inner() {
                            @MissingAnno
                            void withMissingAnno(String arg) {
                                class Local {
                                    Local() {}
                                    Local(Inner i) {}
                                    Local(String a, int b) {}
                                    void take(Inner i) {}
                                    static void stat(Inner i) {}
                                }
                                Local l = new Local();
                                Local l2 = new Local(null);
                                l.take(null);
                                Local.stat(null);
                                Supplier<Local> s1 = Local::new;
                                Function<Inner, Local> s2 = Local::new;
                                s1.get();
                                s2.apply(null);
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
    }
}
