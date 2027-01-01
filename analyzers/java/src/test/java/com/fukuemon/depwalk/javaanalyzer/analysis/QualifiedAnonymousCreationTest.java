package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;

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
    @DisplayName("修飾付き new の匿名クラス生成を通常モードで解析するとき、javac 利用時は親コンストラクタまで解決し、javac 不可時は StackOverflowError を隔離して JAVA_INCOMPLETE_ANALYSIS に載せる")
    void qualifiedAnonymousCreationResolvesWithJavacAndIsolatesStackOverflowWhenJavacUnavailable(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", QUALIFIED_ANONYMOUS));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Inner#<init>()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer$Inner#<init>(): " + ran.byType("callEdge"));

        AnalysisTestSupport.Ran withoutJavac = runWithoutJavac(
                workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(1, withoutJavac.exitCode(), () -> withoutJavac.stderr() + withoutJavac.records());
        List<Map<String, Object>> errors = withoutJavac.byType("error");
        assertEquals(1, errors.size(), () -> "expected fatal error record: " + withoutJavac.records());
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
    @DisplayName("解析の thread の中でも、javac を使えない修飾付き new の匿名クラス生成の StackOverflowError は呼び出しごとに隔離する")
    void qualifiedAnonymousCreationIsIsolatedOnAnalysisThread(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        // javac の --release が対応しない level にして、javac の索引を使えなくする。
        metadata.put("javaLanguageLevel", List.of("7"));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && StackOverflowError.class.getName().equals(metadataOf(d).get("exceptionClass"))),
                () -> "expected isolated StackOverflowError: " + ran.records());
    }

    @Test
    @DisplayName("javac 不可で修飾付き new の匿名クラス生成を allowIncompleteAnalysis=true で解析するとき、異常終了せず make への edge と抜けの診断が出る")
    void qualifiedAnonymousCreationReportsGapWhenAllowingIncompleteWithoutJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", QUALIFIED_ANONYMOUS));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = runWithoutJavac(workspace, metadata);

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
    @DisplayName("classes が無い状態で修飾付き new の匿名クラス生成を解析するとき、javac 利用時は解決し、javac 不可時は 2 件が抜けとして残る")
    void qualifiedAnonymousCreationWithoutClassesResolvesWithJavacAndRecordsBothGapsWithoutJavac(@TempDir Path workspace)
            throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", QUALIFIED_ANONYMOUS);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Inner#<init>()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer$Inner#<init>() via javac: " + ran.byType("callEdge"));

        AnalysisTestSupport.Ran withoutJavac = runWithoutJavac(workspace, metadata);
        assertEquals(0, withoutJavac.exitCode(), () -> withoutJavac.stderr() + withoutJavac.records());
        assertTrue(withoutJavac.stderr().contains("silentOmission=0"), withoutJavac.stderr());
        long callOmissions = withoutJavac.byType("diagnostic").stream()
                .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                        && "call".equals(d.get("omission"))
                        && "java:example.Outer#run()".equals(d.get("relatedMethodId")))
                .count();
        assertEquals(2, callOmissions,
                () -> "expected both make() and make().new Inner() {} as omissions: " + withoutJavac.byType("diagnostic"));
    }

    @Test
    @DisplayName("修飾付き new の匿名クラスの引数と本体にメソッド呼び出しがあるとき、javac 利用時は全件解決し、抜けを黙って消さない")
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
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Inner#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer$Inner#<init>(int): " + ran.byType("callEdge"));
        assertCallAccountedFor(ran, "java:example.Outer$1#work()", "java:example.Outer#helper()", 14);
        assertCallAccountedFor(ran, "java:example.Outer$1#work()", "java:example.Outer$Inner#base()", 15);
    }

    private static void assertCallAccountedFor(
            AnalysisTestSupport.Ran ran, String callerMethodId, String expectedCalleeMethodId, int line) {
        List<Map<String, Object>> edgesAtLine = ran.byType("callEdge").stream()
                .filter(e -> {
                    Map<String, Object> callSite = AnalysisTestSupport.field(e, "callSite");
                    int startLine = callSite != null ? ((Number) callSite.get("startLine")).intValue() : -1;
                    return callerMethodId.equals(e.get("callerMethodId")) && startLine == line;
                })
                .toList();
        List<Map<String, Object>> unexpectedEdges = edgesAtLine.stream()
                .filter(e -> !expectedCalleeMethodId.equals(e.get("calleeMethodId")))
                .toList();
        assertTrue(unexpectedEdges.isEmpty(),
                () -> "unexpected edge(s) for " + callerMethodId + " at line " + line
                        + " (expected only " + expectedCalleeMethodId + "): " + unexpectedEdges);
        boolean hasEdge = !edgesAtLine.isEmpty();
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
        String anonAnnotated = "java:example.Outer$1#annotated()";
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer#make()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer#make(): " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Inner#<init>()".equals(e.get("calleeMethodId"))),
                () -> "expected Outer#run() -> Outer$Inner#<init>(): " + ran.byType("callEdge"));
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$1#localMethod()", 20);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer#helper()", 21);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$Box#<init>()", 22);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$Box#ping()", 23);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$1#localMethod()", 24);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$Box#ping()", 25);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$Box#<init>()", 26);
        assertCallAccountedFor(ran, anonAnnotated, "java:example.Outer$Inner#<init>()", 27);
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
        String caller = "java:example.Outer$1#withMissingAnno(java.lang.String)";
        // 本体の未解決アノテーションは同じ文の ERROR なので、修飾式と生成の呼び出しも javac の結果を使わない。
        assertCallAccountedFor(ran, "java:example.Outer#run()", "java:example.Outer#make()", 11);
        assertCallAccountedFor(ran, "java:example.Outer#run()", "java:example.Outer$Inner#<init>()", 11);
        assertCallAccountedFor(ran, caller, "java:example.Outer$1$1Local#<init>()", 21);
        assertCallAccountedFor(ran, caller, "java:example.Outer$1$1Local#<init>(example.Outer$Inner)", 22);
        assertCallAccountedFor(ran, caller, "java:example.Outer$1$1Local#take(example.Outer$Inner)", 23);
        assertCallAccountedFor(ran, caller, "java:example.Outer$1$1Local#stat(example.Outer$Inner)", 24);
        assertCallAccountedFor(ran, caller, "java:example.Outer$1$1Local#<init>()", 25);
        assertCallAccountedFor(ran, caller, "java:example.Outer$1$1Local#<init>(example.Outer$Inner)", 26);
    }

    @Test
    @DisplayName("must 1 再現 1: 2 段以上の chain の修飾式で先頭メソッドに継承 overload があるとき、誤った型へ解決して偽 edge を出さない")
    void chainAfterStackOverflowDoesNotEmitFalseEdgeFromWrongOverload(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class Alpha { Outer next() { return new Outer(); } }
                class Beta { Outer next() { return new Outer(); } }
                class Base { Alpha make(int i) { return new Alpha(); } }
                public class Outer extends Base {
                    class Inner {}
                    Beta make(String s) { return new Beta(); }
                    void run() { make(1).next().new Inner() {}; }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Beta#next()".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Beta#next(): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream()
                        .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run()".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodCallExpr".equals(d.get("message")))
                        .count() >= 2,
                () -> "expected both make(1) and next() to remain as call omissions: " + ran.byType("diagnostic"));

        // javac 利用時は正確な型 (Base#make(int) -> Alpha#next()) へ解決し、Beta#next() へ誤結しない。
        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Alpha#next()".equals(e.get("calleeMethodId"))),
                () -> "expected Alpha#next() via javac: " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Beta#next()".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Beta#next(): " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("must 1 再現 2: 2 段以上の chain で競合 overload の戻り値が外部型でも、後続呼び出しを external-target として黙って除外しない")
    void chainAfterStackOverflowDoesNotSilentlyExcludeNextWhenRivalReturnsExternalType(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class Alpha { Outer next() { return new Outer(); } }
                class Base { Alpha make(int i) { return new Alpha(); } }
                public class Outer extends Base {
                    class Inner {}
                    String make(String s) { return ""; }
                    void run() { make(1).next().new Inner() {}; }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.stderr().contains("excluded[external-target]=0") || !ran.stderr().contains("excluded[external-target]"),
                () -> "next() must not be silently excluded as external-target: " + ran.stderr());
        assertEquals(2, ran.byType("diagnostic").stream()
                        .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run()".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodCallExpr".equals(d.get("message")))
                        .count(),
                () -> "expected both make(1) and next() as call omissions: " + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Alpha#next()".equals(e.get("calleeMethodId"))),
                () -> "expected Alpha#next() via javac: " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("must 1 再現 3: generic の戻り値の連鎖でも継承 overload の競合があれば誤った型へ進まない")
    void genericChainAfterStackOverflowDoesNotEmitFalseEdgeFromWrongOverload(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                import java.util.List;
                class Alpha { Outer next() { return null; } }
                class Beta { Outer next() { return null; } }
                class PBase { List<Alpha> pick(Object o) { return null; } }
                class P extends PBase { List<Beta> pick(String s) { return null; } }
                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    void run(P o) { o.pick(make()).get(0).next().new Inner() {}; }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run(example.P)".equals(e.get("callerMethodId"))
                                && "java:example.Beta#next()".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Beta#next(): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run(example.P)".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodCallExpr".equals(d.get("message"))),
                () -> "expected next() to remain as call omission: " + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Alpha#next()".equals(e.get("calleeMethodId"))),
                () -> "expected Alpha#next() via javac: " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Beta#next()".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Beta#next(): " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("must 1 補完: 修飾式内の 2 段 chain に未解決引数があっても競合 overload へ誤って解決しない")
    void chainWithUnresolvedArgumentDoesNotEmitFalseEdge(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String missingSource = """
                package example;
                public class Missing { public static Object val() { return null; } }
                """;
        String source = """
                package example;
                class Alpha { Outer next(Object x) { return new Outer(); } }
                class Beta { Outer next(Object x) { return new Outer(); } }
                class Base { Alpha make(int i) { return new Alpha(); } }
                public class Outer extends Base {
                    class Inner {}
                    Beta make(String s) { return new Beta(); }
                    void run() { make(1).next(Missing.val()).new Inner() {}; }
                }
                """;
        Path libClasses = build.resolve("lib");
        AnalysisTestSupport.compileFixture(
                build.resolve("lib-src"), libClasses, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Missing.java", missingSource));
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                build.resolve("src"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(libClasses),
                Map.of("example/Outer.java", source));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Beta#next(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Beta#next(Object): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run()".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodCallExpr".equals(d.get("message"))),
                () -> "expected next(Missing.val()) to remain as call omission: " + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("must 2 再現 1: 匿名クラス内のフィールド初期化子・初期化ブロック・lambda 内に 1 引数アノテーション付きメソッドがあっても異常終了しない")
    void annotatedMethodsInAnonymousFieldInitializerBlockAndLambdaDoNotCrash(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    void run() {
                        make().new Inner() {
                            Comparable<String> c = new Comparable<String>() {
                                @Override public int compareTo(String o) { return 0; }
                            };
                            Runnable r = () -> {
                                class InLambda {
                                    @Deprecated void h(String s) {}
                                }
                                new InLambda().h("x");
                            };
                            {
                                class InInit {
                                    @Deprecated void h(String s) {}
                                }
                                new InInit().h("x");
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncomplete(workspace, build, classes, source);

        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "declaration".equals(d.get("omission"))
                                && "failed to resolve method declaration: compareTo".equals(d.get("message")))
                        || ran.byType("methodSymbol").stream().anyMatch(n ->
                                "java:example.Outer$1$1#compareTo(java.lang.String)".equals(n.get("methodId"))),
                () -> "expected compareTo to be emitted or recorded as declaration omission: " + ran.records());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "declaration".equals(d.get("omission"))
                                && "failed to resolve method declaration: h".equals(d.get("message")))
                        || ran.byType("methodSymbol").stream().anyMatch(n ->
                                String.valueOf(n.get("methodId")).endsWith("#h(java.lang.String)")),
                () -> "expected local h(String) to be emitted or recorded as declaration omission: " + ran.records());
    }

    @Test
    @DisplayName("must 2 再現 2: 匿名クラスの初期化ブロック内のローカルクラスでコンストラクタ参照・new・メソッド呼び出しがあっても異常終了しない")
    void constructorReferenceAndCallsInAnonymousInitializerBlockDoNotCrash(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                import java.util.function.Consumer;
                import java.util.function.Function;
                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    void run() {
                        make().new Inner() {
                            {
                                class L {
                                    L(Inner i) {}
                                    void take(Inner i) {}
                                    void f() {
                                        Object o = (Function<Inner, L>) L::new;
                                        L x = new L(null);
                                        x.take(null);
                                        Consumer<Inner> c = this::take;
                                    }
                                }
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "failed to resolve MethodReferenceExpr".equals(d.get("message"))),
                () -> "expected unresolved diagnostic for L::new: " + ran.byType("diagnostic"));

        // javac 利用時も L::new を正しいローカルクラスのコンストラクタへ解決するか未解決診断を残し、silentOmission=0 を保つ。
        AnalysisTestSupport.Ran withJavac = compileAndRunAllowingIncomplete(workspace, build, classes, source);
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.stderr().contains("silentOmission=0"), withJavac.stderr());
        assertTrue(
                withJavac.byType("callEdge").stream().anyMatch(e ->
                        String.valueOf(e.get("calleeMethodId")).endsWith("$1L#<init>(example.Outer$Inner)")
                                && Boolean.TRUE.equals(AnalysisTestSupport.metadataOf(e).get("viaMethodReference")))
                        || withJavac.byType("diagnostic").stream().anyMatch(d ->
                                "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                        && "call".equals(d.get("omission"))
                                        && "failed to resolve MethodReferenceExpr".equals(d.get("message"))),
                () -> "expected L::new edge to $1L#<init>(example.Outer$Inner) or unresolved diagnostic: "
                        + withJavac.records());
    }

    @Test
    @DisplayName("must 3 再現: StackOverflowError 後のコンストラクタ救済は可変長引数の競合があるコンストラクタへ誤って edge を出さない")
    void constructorRescueAfterStackOverflowDoesNotBindWhenVarargsOverloadRivals(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class Fac {
                    Fac(int i) {}
                    Fac(Object a, Object... b) {}
                }
                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    String str() { return ""; }
                    void run() {
                        make().new Inner() {
                            void w() {
                                new Fac(str());
                                class Sub extends Fac {
                                    Sub() { super(str()); }
                                }
                                class Self {
                                    Self(int i) {}
                                    Self(Object a, Object... b) {}
                                    Self() { this(str()); }
                                }
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Fac#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Fac#<init>(int): " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer$1$1Self#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Self#<init>(int): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer$1#w()".equals(d.get("relatedMethodId"))
                                && "failed to resolve ObjectCreationExpr".equals(d.get("message"))),
                () -> "expected unresolved ObjectCreationExpr for new Fac(str()): " + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Fac#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Fac#<init>(int): " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Fac#<init>(java.lang.Object,java.lang.Object[])".equals(e.get("calleeMethodId"))),
                () -> "expected Fac#<init>(Object, Object[]) via javac: " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("must 3 補完: 匿名クラスの初期化ブロック内の super(...) と this(...) でも可変長引数の競合があるコンストラクタへ誤救済しない")
    void explicitConstructorInvocationsInAnonymousInitializerBlockDoNotMisrescueVarargs(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class Fac {
                    Fac(int i) {}
                    Fac(Object a, Object... b) {}
                }
                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    String str() { return ""; }
                    void run() {
                        make().new Inner() {
                            {
                                class Sub extends Fac {
                                    Sub() { super(str()); }
                                }
                                class Self {
                                    Self(int i) {}
                                    Self(Object a, Object... b) {}
                                    Self() { this(str()); }
                                }
                                new Sub();
                                new Self();
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Fac#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Fac#<init>(int): " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer$1$1Self#<init>()".equals(e.get("callerMethodId"))
                                && String.valueOf(e.get("calleeMethodId")).startsWith("java:example.Outer$1$1Self#<init>(")),
                () -> "must not emit false edge from Self#<init>() to any Self constructor: " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "failed to resolve ExplicitConstructorInvocationStmt".equals(d.get("message"))),
                () -> "expected unresolved ExplicitConstructorInvocationStmt diagnostics: " + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = compileAndRunAllowingIncomplete(workspace, build, classes, source);
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Fac#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Fac#<init>(int): " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer$1$1Self#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Self#<init>(int): " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("3 回目レビュー must 1 再現 1: 非 static 内部クラスの new で隠れた enclosing 引数を数えて別コンストラクタへ誤救済しない")
    void nonStaticInnerClassNewDoesNotMisrescueUsingHiddenEnclosingParameter(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                public class Outer {
                    class Inner {}
                    class Box {
                        Box() {}
                        Box(String s) {}
                    }
                    class VarBox {
                        VarBox() {}
                        VarBox(String s, Object... rest) {}
                    }
                    Outer make() { return this; }
                    String str() { return ""; }
                    void run() {
                        make().new Inner() {
                            void w() {
                                new Box(str());
                                new VarBox(str());
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer$1#w()".equals(e.get("callerMethodId"))
                                && (String.valueOf(e.get("calleeMethodId")).startsWith("java:example.Outer$Box#<init>(")
                                        || String.valueOf(e.get("calleeMethodId"))
                                                .startsWith("java:example.Outer$VarBox#<init>("))),
                () -> "must not misrescue inner class constructors using hidden enclosing param: "
                        + ran.byType("callEdge"));
        assertEquals(2, ran.byType("diagnostic").stream()
                        .filter(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer$1#w()".equals(d.get("relatedMethodId"))
                                && "failed to resolve ObjectCreationExpr".equals(d.get("message")))
                        .count(),
                () -> "expected both inner class new calls as call omissions: " + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer$1#w()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Box#<init>(java.lang.String)".equals(e.get("calleeMethodId"))),
                () -> "expected Outer$Box#<init>(String) via javac: " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer$1#w()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Box#<init>()".equals(e.get("calleeMethodId"))),
                () -> "must not bind to 0-arg Box#<init>(): " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("3 回目レビュー must 1 再現 3: enum の this(...) と匿名クラス外の非 static 内部クラス new で隠れた引数を数えて誤救済しない")
    void enumThisAndOuterInnerClassNewDoNotMisrescueUsingHiddenParameters(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                public class Outer {
                    class Inner {}
                    class Box {
                        Box() {}
                        Box(String s) {}
                    }
                    Outer make() { return this; }
                    void run() {
                        new Box(make().new Inner() { String up() { return ""; } }.up());
                        make().new Inner() {
                            {
                                enum E {
                                    A(1, 2);
                                    E() {}
                                    E(Inner i, int b) {}
                                    E(int a, int b) { this(null, 1); }
                                }
                            }
                        };
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && String.valueOf(e.get("calleeMethodId")).startsWith("java:example.Outer$Box#<init>(")),
                () -> "must not misrescue Outer$Box#<init> outside anonymous class: " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        String.valueOf(e.get("calleeMethodId")).contains("$1E#<init>(")),
                () -> "must not misrescue enum E#<init>(String,int): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run()".equals(d.get("relatedMethodId"))
                                && "failed to resolve ObjectCreationExpr".equals(d.get("message"))),
                () -> "expected unresolved ObjectCreationExpr for new Box(...): " + ran.byType("diagnostic"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "failed to resolve ExplicitConstructorInvocationStmt".equals(d.get("message"))),
                () -> "expected unresolved ExplicitConstructorInvocationStmt for enum this(...): "
                        + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = compileAndRunAllowingIncomplete(workspace, build, classes, source);
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Box#<init>(java.lang.String)".equals(e.get("calleeMethodId"))),
                () -> "expected Outer$Box#<init>(String) via javac: " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && "java:example.Outer$Box#<init>()".equals(e.get("calleeMethodId"))),
                () -> "must not bind to 0-arg Box#<init>(): " + withJavac.byType("callEdge"));
    }

    @Test
    @DisplayName("3 回目レビュー must 1 再現 4: StackOverflowError 以外の失敗でも非 static 内部クラスのコンストラクタ参照を誤救済しない")
    void nonStaticInnerClassConstructorReferenceDoesNotMisrescueOnNonStackOverflowFailure(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String missingSource = """
                package example;
                public class Missing {}
                """;
        String outerSource = """
                package example;
                import java.util.function.Function;
                class Sub extends Missing {}
                public class Outer {
                    class Box {
                        Box() {}
                        Box(Missing m) {}
                    }
                    void run() {
                        Function<Sub, Box> f = Box::new;
                    }
                }
                """;
        Path libClasses = build.resolve("lib");
        AnalysisTestSupport.compileFixture(
                build.resolve("lib-src"), libClasses, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Missing.java", missingSource));
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", outerSource);
        AnalysisTestSupport.compileFixture(
                build.resolve("src"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(libClasses),
                Map.of("example/Outer.java", outerSource));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                && String.valueOf(e.get("calleeMethodId")).startsWith("java:example.Outer$Box#<init>(")),
                () -> "must not misrescue Box::new to Outer$Box#<init>(Outer): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#run()".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodReferenceExpr".equals(d.get("message"))),
                () -> "expected unresolved MethodReferenceExpr for Box::new: " + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("3 回目レビュー must 1 補完: 隠れた引数を持たない型（最上位・static 入れ子・interface メンバー・入れ子/ローカル record）のコンストラクタ救済は維持される")
    void typesWithoutHiddenConstructorParametersKeepConstructorRescue(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class TopBox {
                    TopBox(String s) {}
                }
                interface Holder {
                    class IfaceMember {
                        IfaceMember(String s) {}
                    }
                }
                @interface AnnoHolder {
                    class AnnoMember {
                        AnnoMember(String s) {}
                    }
                }
                public class Outer {
                    class Inner {}
                    static class StaticBox {
                        StaticBox(String s) {}
                    }
                    record NestedRec(String s) {}
                    Outer make() { return this; }
                    String arg() { return make().new Inner() { String up() { return ""; } }.up(); }
                    void run() {
                        record LocalRec(String s) {}
                        new TopBox(make().new Inner() { String up() { return ""; } }.up());
                        new StaticBox(make().new Inner() { String up() { return ""; } }.up());
                        new Holder.IfaceMember(make().new Inner() { String up() { return ""; } }.up());
                        new AnnoHolder.AnnoMember(make().new Inner() { String up() { return ""; } }.up());
                        new NestedRec(make().new Inner() { String up() { return ""; } }.up());
                        new LocalRec(make().new Inner() { String up() { return ""; } }.up());
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        List<String> expectedCallees = List.of(
                "java:example.TopBox#<init>(java.lang.String)",
                "java:example.Outer$StaticBox#<init>(java.lang.String)",
                "java:example.Holder$IfaceMember#<init>(java.lang.String)",
                "java:example.AnnoHolder$AnnoMember#<init>(java.lang.String)",
                "java:example.Outer$NestedRec#<init>(java.lang.String)",
                "java:example.Outer$1LocalRec#<init>(java.lang.String)");
        for (String callee : expectedCallees) {
            assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                            "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                    && callee.equals(e.get("calleeMethodId"))
                                    // record の暗黙の constructor だけがソースに宣言を持たない。
                                    && (callee.contains("Rec#")
                                            ? "project-bytecode-member".equals(metadataOf(e).get("calleeOrigin"))
                                            : metadataOf(e).isEmpty())),
                    () -> "expected constructor rescue edge to " + callee + ": " + ran.byType("callEdge"));
        }

        // javac 利用時はソース宣言の通常コンストラクタ edge として解決される。
        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        for (String callee : expectedCallees) {
            assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                            "java:example.Outer#run()".equals(e.get("callerMethodId"))
                                    && callee.equals(e.get("calleeMethodId"))),
                    () -> "expected source constructor edge via javac to " + callee + ": " + withJavac.byType("callEdge"));
        }
    }

    @Test
    @DisplayName("3 回目レビュー テスト補完: 最上位クラスの super(...) と this(...) で StackOverflowError 後の可変長引数競合検査が動く")
    void topLevelSuperAndThisCheckVarargsConstructorRivalsAfterStackOverflow(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class Fac {
                    Fac(int i) {}
                    Fac(Object a, Object... b) {}
                }
                class FacUnique {
                    FacUnique(Object o) {}
                }
                class SuperRival extends Fac {
                    class Inner {}
                    static SuperRival make() { return null; }
                    SuperRival() {
                        super(make().new Inner() {});
                    }
                }
                class SuperUnique extends FacUnique {
                    class Inner {}
                    static SuperUnique make() { return null; }
                    SuperUnique() {
                        super(make().new Inner() {});
                    }
                }
                public class Outer {
                    class Inner {}
                    static Outer make() { return null; }
                    Outer(int i) {}
                    Outer(Object a, Object... b) {}
                    Outer() {
                        this(make().new Inner() {});
                    }
                }
                class ThisUnique {
                    class Inner {}
                    static ThisUnique make() { return null; }
                    ThisUnique(Object o) {}
                    ThisUnique() {
                        this(make().new Inner() {});
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = compileAndRunAllowingIncompleteWithoutJavac(workspace, build, classes, source);

        // 対照群: 競合が無い場合は super(...) と this(...) が実際に constructorRescueWithOwner に到達して救済される
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.SuperUnique#<init>()".equals(e.get("callerMethodId"))
                                && "java:example.FacUnique#<init>(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "control case must prove super(...) reaches constructorRescueWithOwner: "
                        + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.ThisUnique#<init>()".equals(e.get("callerMethodId"))
                                && "java:example.ThisUnique#<init>(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "control case must prove this(...) reaches constructorRescueWithOwner: "
                        + ran.byType("callEdge"));

        // 本番検証: 可変長引数の競合がある super(...) と this(...) は StackOverflowError 後に誤救済せず診断に残る
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.SuperRival#<init>()".equals(e.get("callerMethodId"))
                                && String.valueOf(e.get("calleeMethodId")).startsWith("java:example.Fac#<init>(")),
                () -> "super(...) must not misrescue to Fac#<init>(int): " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Outer#<init>()".equals(e.get("callerMethodId"))
                                && String.valueOf(e.get("calleeMethodId")).startsWith("java:example.Outer#<init>(")),
                () -> "this(...) must not misrescue to Outer#<init>(int): " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.SuperRival#<init>()".equals(d.get("relatedMethodId"))
                                && "failed to resolve ExplicitConstructorInvocationStmt".equals(d.get("message"))
                                && StackOverflowError.class.getName().equals(metadataOf(d).get("exceptionClass"))),
                () -> "expected StackOverflowError unresolved ExplicitConstructorInvocationStmt for SuperRival: "
                        + ran.byType("diagnostic"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:example.Outer#<init>()".equals(d.get("relatedMethodId"))
                                && "failed to resolve ExplicitConstructorInvocationStmt".equals(d.get("message"))
                                && StackOverflowError.class.getName().equals(metadataOf(d).get("exceptionClass"))),
                () -> "expected StackOverflowError unresolved ExplicitConstructorInvocationStmt for Outer: "
                        + ran.byType("diagnostic"));

        AnalysisTestSupport.Ran withJavac = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, withJavac.exitCode(), () -> withJavac.stderr() + withJavac.records());
        assertTrue(withJavac.byType("callEdge").stream().anyMatch(e ->
                        "java:example.SuperRival#<init>()".equals(e.get("callerMethodId"))
                                && "java:example.Fac#<init>(java.lang.Object,java.lang.Object[])"
                                        .equals(e.get("calleeMethodId"))),
                () -> "expected Fac#<init>(Object, Object[]) via javac: " + withJavac.byType("callEdge"));
        assertTrue(withJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.Fac#<init>(int)".equals(e.get("calleeMethodId"))),
                () -> "must not emit false edge to Fac#<init>(int): " + withJavac.byType("callEdge"));
    }

    private static AnalysisTestSupport.Ran runWithoutJavac(Path workspace, Map<String, Object> metadata)
            throws Exception {
        return AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace, metadata,
                (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("test unavailable"));
    }

    private static AnalysisTestSupport.Ran compileAndRunAllowingIncompleteWithoutJavac(
            Path workspace, Path build, Path classes, String source) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", source));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = runWithoutJavac(workspace, metadata);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        return ran;
    }

    private static AnalysisTestSupport.Ran compileAndRunAllowingIncomplete(
            Path workspace, Path build, Path classes, String source) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("example/Outer.java", source));
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classesDirMetadata(classes));
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        return ran;
    }
}
