package com.fukuemon.depwalk.javaanalyzer.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code p2 -> p1 -> p0} の build で、{@code p2} の compile classpath に無い {@code p0} の型を呼び出し先にしないことを確かめる。 */
class HiddenProjectTypeTest {

    @TempDir
    Path workspace;

    private static final String OWN_D = "package d; class Own0 { static void h() {} void g() {} }";
    private static final String OWN_EXT =
            "package ext; public class Own0 { public static void h() {} public void g() {} }";
    private static final String BASE =
            "package q; public class Base { public void base() {} public void run() {} }";
    private static final String FOO = "package q; public class Foo { public void foo() {} }";

    /** {@code p1} の {@code p0} への依存の指定。{@code API} は {@code p2} の compile classpath に {@code p0} を足す。 */
    private enum P1Dependency {
        IMPLEMENTATION,
        API
    }

    /** {@code compiledP0} は、ビルド済みの {@code p0} の {@code .class} を作るソース。 */
    private record Build(
            Map<String, String> p0, Map<String, String> p1, Map<String, String> p2, Map<String, String> compiledP0) {

        Build(Map<String, String> p0, Map<String, String> p1, Map<String, String> p2) {
            this(p0, p1, p2, p0);
        }
    }

    private static Build own(String p2Use) {
        return new Build(
                Map.of("d/Own0.java", OWN_D),
                Map.of("ext/Own0.java", OWN_EXT),
                Map.of("d/Use.java", p2Use));
    }

    private static String use(String imports, String declaration, String body) {
        return "package d; " + imports + " " + declaration + " { " + body + " }";
    }

    private static String importing(String body) {
        return use("import ext.*;", "public class Use", body);
    }

    private static Build library(String aBody, String aHead, String p2Body, Map<String, String> moreP1) {
        Map<String, String> p1 = new LinkedHashMap<>(moreP1);
        p1.put("a/A.java", "package a; import q.*; public class A " + aHead + " { " + aBody + " }");
        return new Build(
                Map.of("q/Base.java", BASE, "q/Foo.java", FOO),
                p1,
                Map.of("d/Use.java", "package d; import a.*; public class Use { " + p2Body + " }"));
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("import * の型と同じ単純名の型が見えない project にあるとき、import * の型へ線が出る")
    void starImportWinsOverHiddenSamePackageType(boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(own(importing("void u() { Own0.h(); }")), built);

        assertEquals(List.of("d.Use#u() -> ext.Own0#h()"), edges(ran), ran.records().toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("api でつないで型が見えるとき、同じ package の型へ線が出る")
    void visibleThroughApiResolvesToSamePackageType(boolean built) throws Exception {
        AnalysisTestSupport.Ran ran =
                analyze(own(importing("void u() { Own0.h(); }")), built, P1Dependency.API, Map.of(), null);

        assertEquals(List.of("d.Use#u() -> d.Own0#h()"), edges(ran), ran.records().toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("継承元、引数と field の型、method 参照、new が、見えない型ではなく import * の型を指す")
    void everyReferenceKindUsesVisibleType(boolean built) throws Exception {
        String source = use("import ext.*;", "public class Use extends Own0",
                "Own0 f; void u(Own0 p) { h(); f.g(); p.g(); Runnable r = Own0::h; new Own0().g(); }");

        AnalysisTestSupport.Ran ran = analyze(own(source), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("d.Own0")), edges(ran).toString());
        assertTrue(edges(ran).contains("d.Use#u(ext.Own0) -> ext.Own0#g()"), edges(ran).toString());
        assertTrue(edges(ran).contains("d.Use#u(ext.Own0) -> ext.Own0#<init>()"), edges(ran).toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @Test
    @DisplayName("見えない型しか無い呼び出しは、線を出さずに解決できない呼び出しの診断にする")
    void hiddenOnlyTargetBecomesUnresolved() throws Exception {
        Build build = new Build(
                Map.of("d/Own0.java", OWN_D), Map.of(),
                Map.of("d/Use.java", "package d; public class Use { void u() { Own0.h(); } }"));

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertEquals(List.of(), edges(ran), ran.records().toString());
        assertEquals(1, ran.exitCode(), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("依存の署名に見えない型があっても、javac を使えるときは線が出る")
    void hiddenTypeInDependencySignatureKeepsEdges(boolean built) throws Exception {
        for (Signature signature : signatures()) {
            AnalysisTestSupport.Ran ran = analyze(signature.build(), built);

            assertTrue(edges(ran).contains(signature.edge()), signature.edge() + " in " + ran.records());
            assertEquals(0, ran.exitCode(), ran.records().toString());
        }
    }

    @Test
    @DisplayName("javac を使えない context は、依存をたどった範囲のままにして、直す前と同じ線を出す")
    void contextWithoutJavacKeepsReachableScope() throws Exception {
        for (Signature signature : signatures()) {
            AnalysisTestSupport.Ran ran = analyze(
                    signature.build(), false, P1Dependency.IMPLEMENTATION, Map.of(), unavailableWhen(roots -> true));

            assertTrue(edges(ran).contains(signature.edge()), signature.edge() + " in " + ran.records());
            assertEquals(0, ran.exitCode(), ran.records().toString());
        }
        AnalysisTestSupport.Ran own = analyze(
                own(importing("void u() { Own0.h(); }")), false, P1Dependency.IMPLEMENTATION, Map.of(),
                unavailableWhen(roots -> true));
        assertEquals(List.of("d.Use#u() -> d.Own0#h()"), edges(own), own.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("javac が 2 回とも解決できず、狭めた範囲でも見えない型しか選べない呼び出しは、見えない型へ線を出さない")
    void unresolvedByBothPassesNeverPointsToHiddenType(boolean built) throws Exception {
        Build build = new Build(
                Map.of("q/Foo.java", FOO,
                        "d/Own0.java", "package d; class Own0 { static void g(java.util.List<q.Foo> l) {} }"),
                Map.of("ext/Own0.java",
                        "package ext; public class Own0 { public static void g(java.util.List<q.Foo> l) {} }"),
                Map.of("d/Use.java", importing("void u() { Own0.g(null); }")));

        AnalysisTestSupport.Ran ran = analyze(build, built);

        List<String> expected = built ? List.of("d.Use#u() -> ext.Own0#g(java.util.List)") : List.of();
        assertEquals(expected, edges(ran), ran.records().toString());
        assertEquals(built ? 0 : 1, ran.exitCode(), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"IMPLEMENTATION", "API"})
    @DisplayName("javac の索引を 2 回作るのは、見えない依存がある context だけにする")
    void secondIndexIsBuiltOnlyForContextsWithHiddenDependencies(String p1Dependency) throws Exception {
        Map<String, Integer> builds = new TreeMap<>();
        JavacCallIndex.Builder counting = (root, context, files, byReal, roots, relocated, outputs) -> {
            builds.merge(context.id(), 1, Integer::sum);
            return JavacCallIndex.buildDefault(root, context, files, byReal, roots, relocated, outputs);
        };

        analyze(own(importing("void u() { Own0.h(); }")), false, P1Dependency.valueOf(p1Dependency), Map.of(),
                counting);

        int p2Builds = p1Dependency.equals("API") ? 1 : 2;
        assertEquals(Map.of(":p0|main", 1, ":p1|main", 1, ":p2|main", p2Builds), builds);
    }

    @Test
    @DisplayName("javac が 2 回とも解決できない呼び出しは、見えない型の overload があっても解決し直して線を出す")
    void retriesOverloadWithHiddenParameterType() throws Exception {
        Build build = library(
                "public int count(Foo f) { return 0; } public int count(int i, int j) { return 0; }", "",
                "void u(A a) { int n = a.count(1, 2) + Gen.V; }", Map.of());

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertEquals(List.of("d.Use#u(a.A) -> a.A#count(int,int)"), edges(ran), ran.records().toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @Test
    @DisplayName("解決し直すときも、見えない型ではなく import * の型へ線を出す")
    void retryNeverPointsToHiddenSamePackageType() throws Exception {
        Build build = new Build(
                Map.of("d/Own0.java", "package d; class Own0 { static int g() { return 0; } }"),
                Map.of("ext/Own0.java", "package ext; public class Own0 { public static int g() { return 0; } }"),
                Map.of("d/Use.java", importing("void u() { int n = Own0.g() + Gen.V; }")));

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertEquals(List.of("d.Use#u() -> ext.Own0#g()"), edges(ran), ran.records().toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @ParameterizedTest(name = "{1}")
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "int k = new A(1, 2).hashCode() + Gen.V; | a.A#<init>(int,int)",
            "int k = apply(a::count) + Gen.V; | a.A#count(int,int)",
            "int k = build(A::new) + Gen.V; | a.A#<init>(int,int)",
    })
    @DisplayName("constructor と method reference も、見えない型の overload があるときに線を出す")
    void retriesConstructorAndMethodReference(String statement, String callee) throws Exception {
        Build build = library(
                "public A(Foo f) {} public A(int i, int j) {}"
                        + " public int count(Foo f) { return 0; } public int count(int i, int j) { return 0; }",
                "",
                "static int apply(java.util.function.IntBinaryOperator o) { return 0; }"
                        + " static int build(java.util.function.BiFunction<Integer, Integer, A> o) { return 0; }"
                        + " void u(A a) { " + statement + " }",
                Map.of());

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertTrue(edges(ran).contains("d.Use#u(a.A) -> " + callee), ran.records().toString());
    }

    @ParameterizedTest(name = "argument={0}, built={1}")
    @org.junit.jupiter.params.provider.CsvSource({
            "Own0.x(), false", "Own0.F, false", "new Own0(), false", "(Own0) null, false", "Own0.class, false",
            "Own0.x(), true", "Own0.F, true", "new Own0(), true", "(Own0) null, true", "Own0.class, true",
    })
    @DisplayName("解決し直す呼び出しの引数が見えない型を直接指すときは、線を出さずに解決できない呼び出しにする")
    void retryDropsCallReadingHiddenType(String argument, boolean built) throws Exception {
        Build build = library(
                "public int m(Foo f, int n) { return 0; } public int m(Object o, int n) { return 0; }", "",
                "void u(A a) { int k = a.m(" + argument + ", 1) + Gen.V; }",
                Map.of("d/Own0.java",
                        "package d; public class Own0 { public static int F; public static int x() { return 0; } }"));
        Build hidden = new Build(
                Map.of("q/Base.java", BASE, "q/Foo.java", FOO,
                        "d/Own0.java", build.p1().get("d/Own0.java")),
                Map.of("a/A.java", build.p1().get("a/A.java")),
                build.p2());

        AnalysisTestSupport.Ran ran = analyze(hidden, built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("a.A#m(")), ran.records().toString());
        assertEquals(1, ran.exitCode(), ran.records().toString());
    }

    // constraint: super(...) の文に javac が解決できない式を置きつつ、parser には引数の型が分かるように cast する。
    @Test
    @DisplayName("super(...) も、見えない型の overload があるときに解決し直して線を出す")
    void retriesSuperInvocation() throws Exception {
        Build build = library(
                "public A(Foo f, int n) {} public A(int i, int j) {}", "",
                "", Map.of());
        Build subclass = new Build(build.p0(), build.p1(), Map.of("d/Use.java",
                "package d; import a.*; public class Use extends A { Use() { super(1, (int) Gen.V); } }"));

        AnalysisTestSupport.Ran ran = analyze(subclass, false);

        assertTrue(edges(ran).contains("d.Use#<init>() -> a.A#<init>(int,int)"), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "public class Use extends A { Use() { super(Own0.x(), (int) Gen.V); } }",
            "public class Use { Use(int i, int j) {} Use(Object o, int j) {}"
                    + " Use() { this(Own0.x(), (int) Gen.V); } }",
            "public class Use { void u() { new Own0((int) Gen.V); } }",
    })
    @DisplayName("constructor の解決し直しで見えない型を指すときは、線を出さずに解決できない呼び出しにする")
    void retryDropsHiddenConstructorCall(String declaration) throws Exception {
        String own = "package d; public class Own0 { public Own0(int n) {} public static int x() { return 0; } }";
        Build build = new Build(
                Map.of("q/Base.java", BASE, "q/Foo.java", FOO, "d/Own0.java", own),
                Map.of("a/A.java", "package a; public class A {"
                        + " public A(q.Foo f, int n) {} public A(Object o, int n) {} }"),
                Map.of("d/Use.java", "package d; import a.*; " + declaration));

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("-> a.A#<init>")
                || edge.contains("-> d.Own0#<init>") || edge.contains("-> d.Use#<init>")), ran.records().toString());
        assertEquals(1, ran.exitCode(), ran.records().toString());
    }

    @Test
    @DisplayName("javac を使える context と使えない context が混ざるとき、使える context だけ狭める")
    void narrowsOnlyContextsWithJavac() throws Exception {
        Build build = own(importing("void u() { Own0.h(); }"));
        Map<String, String> p3 = Map.of(
                "d/Use3.java", "package d; import ext.*; public class Use3 { void u() { Own0.h(); } }");
        JavacCallIndex.Builder builder = (root, context, files, byReal, dependencyRoots, relocated, outputs) ->
                context.id().startsWith(":p2")
                        ? JavacCallIndex.unavailable("disabled for test")
                        : JavacCallIndex.buildDefault(
                                root, context, files, byReal, dependencyRoots, relocated, outputs);

        AnalysisTestSupport.Ran ran =
                analyze(build, false, P1Dependency.IMPLEMENTATION, Map.of("p3", p3), builder);

        assertEquals(List.of("d.Use#u() -> d.Own0#h()", "d.Use3#u() -> ext.Own0#h()"), edges(ran),
                ran.records().toString());
    }

    @Test
    @DisplayName("見える範囲の索引だけが使えないときも、見えない型を指す結果は捨てる")
    void visibleIndexFailureStillDropsHiddenTargets() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                own(importing("void u() { Own0.h(); }")), false, P1Dependency.IMPLEMENTATION, Map.of(),
                unavailableWhen(roots -> !includesP0(roots)));

        assertEquals(List.of("d.Use#u() -> ext.Own0#h()"), edges(ran), ran.records().toString());
        List<Object> warnings = ran.byType("diagnostic").stream()
                .filter(diagnostic -> "JAVA_JAVAC_UNAVAILABLE".equals(diagnostic.get("code")))
                .map(diagnostic -> diagnostic.get("message"))
                .filter(message -> message.toString().contains(":p2|main"))
                .toList();
        assertEquals(1, warnings.size(), ran.records().toString());
        assertTrue(warnings.get(0).toString().contains("compile classpath"), warnings.toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @Test
    @DisplayName("依存をたどった範囲の索引だけが使えないときは、直す前と同じ結果にする")
    void wideIndexFailureKeepsReachableScope() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                own(importing("void u() { Own0.h(); }")), false, P1Dependency.IMPLEMENTATION, Map.of(),
                unavailableWhen(HiddenProjectTypeTest::includesP0));

        assertEquals(List.of("d.Use#u() -> d.Own0#h()"), edges(ran), ran.records().toString());
        assertEquals(1, ran.byType("diagnostic").stream()
                .filter(diagnostic -> "JAVA_JAVAC_UNAVAILABLE".equals(diagnostic.get("code")))
                .filter(diagnostic -> diagnostic.get("message").toString().contains(":p2|main"))
                .count(), ran.records().toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    @Test
    @DisplayName("見えない project の型が親にあっても、interface の実装の候補の線は残る")
    void runtimeDispatchCandidatesStayReachable() throws Exception {
        Build build = library("", "extends Base implements I", "void u(I i) { i.run(); }",
                Map.of("a/I.java", "package a; public interface I { void run(); }"));

        AnalysisTestSupport.Ran ran = analyze(build, true);

        assertTrue(edges(ran).contains("d.Use#u(a.I) -> q.Base#run()"), ran.records().toString());
    }

    @Test
    @DisplayName("見えない project の event listener への線は残る")
    void hiddenEventListenerStaysReachable() throws Exception {
        Build build = new Build(
                Map.of("org/springframework/context/event/EventListener.java",
                                "package org.springframework.context.event; public @interface EventListener {}",
                        "q/Listener.java",
                                "package q; public class Listener {"
                                        + " @org.springframework.context.event.EventListener"
                                        + " public void on(String event) {} }"),
                Map.of("org/springframework/context/ApplicationEventPublisher.java",
                        "package org.springframework.context; public interface ApplicationEventPublisher {"
                                + " void publishEvent(Object event); }"),
                Map.of("d/Use.java",
                        "package d; import org.springframework.context.ApplicationEventPublisher;"
                                + " public class Use { void u(ApplicationEventPublisher publisher) {"
                                + " publisher.publishEvent(\"x\"); } }"));

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertTrue(edges(ran).contains(
                        "d.Use#u(org.springframework.context.ApplicationEventPublisher)"
                                + " -> q.Listener#on(java.lang.String)"),
                ran.records().toString());
    }

    private static final String EVENT_LISTENER =
            "package org.springframework.context.event; public @interface EventListener {}";
    private static final String PUBLISHER =
            "package org.springframework.context; public interface ApplicationEventPublisher {"
                    + " void publishEvent(Object event); }";

    private static Build events(String p2Use) {
        return new Build(
                Map.of("org/springframework/context/event/EventListener.java", EVENT_LISTENER,
                        "q/EvI.java", "package q; public interface EvI {}",
                        "q/Marker.java", "package q; public interface Marker {}",
                        "q/L.java", "package q; import org.springframework.context.event.EventListener;"
                                + " public class L { @EventListener public void oi(EvI e) {}"
                                + " @EventListener public void ot(Thread e) {}"
                                + " @EventListener public void os(String e) {} }"),
                Map.of("org/springframework/context/ApplicationEventPublisher.java", PUBLISHER,
                        "a/Ei.java", "package a; public class Ei implements q.EvI {}",
                        "a/Ez.java", "package a; public class Ez extends Thread implements q.EvI {}",
                        "a/MyPub.java", "package a; public class MyPub implements q.Marker,"
                                + " org.springframework.context.ApplicationEventPublisher {"
                                + " public void publishEvent(Object event) {} }"),
                Map.of("d/Use.java", "package d; import a.*;"
                        + " import org.springframework.context.ApplicationEventPublisher; " + p2Use));
    }

    private static List<String> listenerEdges(AnalysisTestSupport.Ran ran) {
        return edges(ran).stream()
                .filter(edge -> edge.contains("-> q.L#"))
                .map(edge -> edge.substring(edge.indexOf("-> ") + 3))
                .toList();
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("event の型が見えない型を継承しても、listener への線は残る")
    void eventWithHiddenAncestorKeepsListeners(boolean built) throws Exception {
        String head = "public class Use { void u(ApplicationEventPublisher p, ";

        AnalysisTestSupport.Ran direct = analyze(events(head + "Ei e) { p.publishEvent(e); } }"), built);
        AnalysisTestSupport.Ran mixed = analyze(events(head + "Ez e) { p.publishEvent(e); } }"), built);

        assertEquals(List.of("q.L#oi(q.EvI)"), listenerEdges(direct), direct.records().toString());
        assertEquals(List.of("q.L#oi(q.EvI)", "q.L#ot(java.lang.Thread)"), listenerEdges(mixed),
                mixed.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "public class Use { void u(ApplicationEventPublisher p, X e) { p.publishEvent(e); } }",
            "public class Use { void u(ApplicationEventPublisher p) { p.publishEvent(new X()); } }",
    })
    @DisplayName("見えない同名の型の親は、event の型の親に混ぜない")
    void hiddenSameNamedParentIsNotAnEventAncestor(String use) throws Exception {
        Build base = events("");
        Map<String, String> p0 = new LinkedHashMap<>(base.p0());
        p0.put("d/Own0.java", "package d; public class Own0 implements q.EvI {}");
        Map<String, String> p1 = new LinkedHashMap<>(base.p1());
        p1.put("ext/Own0.java", "package ext; public class Own0 {}");
        p1.put("a/Mid2.java", "package a; public interface Mid2 extends q.Marker {}");
        Map<String, String> p2 = new LinkedHashMap<>();
        p2.put("d/X.java", "package d; import ext.*; public class X extends Own0 implements a.Mid2 {}");
        p2.put("d/Use.java", "package d; import a.*;"
                + " import org.springframework.context.ApplicationEventPublisher; " + use);

        AnalysisTestSupport.Ran ran = analyze(new Build(p0, p1, p2), false);

        assertEquals(List.of(), listenerEdges(ran), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "public class Use { void u(MyPub p) { p.publishEvent(\"x\"); } }",
            "public class Use extends MyPub { void u() { publishEvent(\"x\"); } }",
    })
    @DisplayName("publisher の型が見えない型を継承しても、listener への線は残る")
    void publisherWithHiddenAncestorKeepsListeners(String source) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(events(source), false);

        assertEquals(List.of("q.L#os(java.lang.String)"), listenerEdges(ran), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "@lombok.Getter class Own0 { int v; } | class Own0 { int v; public int getV() { return v; } }"
                    + " | new Own0().getV() | ext.Own0#getV()",
            "@lombok.Builder class Own0 { int v; }"
                    + " | class Own0 { int v; static Own0Builder builder() { return null; }"
                    + " static class Own0Builder { Own0Builder v(int v) { return this; } } }"
                    + " | Own0.builder().v(1).hashCode() | ext.Own0$B#v(int)",
    })
    @DisplayName("依存をたどった範囲の javac が選んだ、見えない型の生成 member へは線を出さない")
    void hiddenGeneratedMemberIsDropped(String own, String compiled, String argument, String callee)
            throws Exception {
        Build source = widened(
                Map.of("d/Own0.java", "package d; " + own,
                        "lombok/Getter.java", "package lombok; public @interface Getter {}",
                        "lombok/Builder.java", "package lombok; public @interface Builder {}"),
                "package ext; public class Own0 { public String getV() { return null; }"
                        + " public static B builder() { return null; }"
                        + " public static class B { public B v(int v) { return null; } } }",
                argument);
        Build build = new Build(source.p0(), source.p1(), source.p2(),
                Map.of("d/Own0.java", "package d; " + compiled, "q/Foo.java", FOO));

        AnalysisTestSupport.Ran ran = analyze(build, true);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("-> d.Own0")), edges(ran).toString());
        assertTrue(edges(ran).contains("d.Use#u(a.A) -> " + callee), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("見えない型を受け手にして外部の型の method を呼ぶ結果へは、線を出さない")
    void hiddenReceiverOfExternalMethodIsDropped(boolean built) throws Exception {
        Build build = widened(
                Map.of("d/Own0.java", "package d; class Own0 extends java.util.ArrayList<String> {}"),
                "package ext; public class Own0 { public int size() { return 0; } }",
                "new Own0().size()");

        AnalysisTestSupport.Ran ran = analyze(build, built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("-> d.Own0")), edges(ran).toString());
        assertTrue(edges(ran).contains("d.Use#u(a.A) -> ext.Own0#size()"), ran.records().toString());
    }

    private static final Map<String, String> SPRING = Map.of(
            "org/springframework/beans/factory/annotation/Autowired.java",
            "package org.springframework.beans.factory.annotation; public @interface Autowired {}",
            "org/springframework/context/annotation/Bean.java",
            "package org.springframework.context.annotation; public @interface Bean {}",
            "org/springframework/context/annotation/Configuration.java",
            "package org.springframework.context.annotation; public @interface Configuration {}",
            "org/springframework/stereotype/Service.java",
            "package org.springframework.stereotype; public @interface Service {}");

    /** {@code p1} の {@code a.Mid} が、{@code p2} から見えない {@code q.Hid} を経て {@code i.I} を実装する。 */
    private static Build beans(Map<String, String> p2) {
        Map<String, String> p1 = new LinkedHashMap<>(SPRING);
        String injected = "package i; public interface I { void run(); }";
        p1.put("i/I.java", injected);
        p1.put("a/Mid.java", "package a; public class Mid implements q.Hid { public void run() {} }");
        Map<String, String> use = new LinkedHashMap<>(p2);
        use.put("d/Use.java", "package d; import a.*; public class Use {"
                + " @org.springframework.beans.factory.annotation.Autowired i.I i; void u() { i.run(); } }");
        String hid = "package q; public interface Hid extends i.I {}";
        return new Build(Map.of("q/Hid.java", hid), p1, use, Map.of("q/Hid.java", hid, "i/I.java", injected));
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("@Bean の戻り値の型の親が見えない project を経るとき、Spring の Bean の候補に残る")
    void beanMethodTypeWithHiddenAncestorStaysCandidate(boolean built) throws Exception {
        Build build = beans(Map.of("d/Conf.java", "package d;"
                + " @org.springframework.context.annotation.Configuration public class Conf {"
                + " @org.springframework.context.annotation.Bean a.Mid mid() { return new a.Mid(); } }"));

        AnalysisTestSupport.Ran ran = analyze(build, built);

        assertNoMissingBean(ran);
        if (built) {
            assertSpringEdge(ran, "a.Mid#run()");
        }
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("stereotype のクラスの親が見えない project を経るとき、Spring の Bean の候補に残る")
    void stereotypeWithHiddenAncestorStaysCandidate(boolean built) throws Exception {
        Build build = beans(Map.of("d/Im.java",
                "package d; @org.springframework.stereotype.Service public class Im extends a.Mid {"
                        + " public void run() {} }"));

        assertNoMissingBean(analyze(build, built));
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("注入する型の親が見えない project を経て Repository を継ぐとき、実行時に用意する型のままにする")
    void injectedTypeWithHiddenAncestorStaysRuntimeProvided(boolean built) throws Exception {
        Build build = new Build(
                Map.of("org/springframework/data/repository/Repository.java",
                        "package org.springframework.data.repository; public interface Repository {}",
                        "q/Hid.java", "package q; public interface Hid"
                                + " extends org.springframework.data.repository.Repository {}"),
                Map.of("a/Repo.java", "package a; public interface Repo extends q.Hid {}",
                        "org/springframework/beans/factory/annotation/Autowired.java",
                        SPRING.get("org/springframework/beans/factory/annotation/Autowired.java")),
                Map.of("d/Own.java", "package d; public interface Own extends a.Repo {}",
                        "d/Use.java", "package d; import a.*; public class Use {"
                                + " @org.springframework.beans.factory.annotation.Autowired Own own; }"));

        AnalysisTestSupport.Ran ran = analyze(build, built);

        assertNoMissingBean(ran);
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("見えない同名の型の親は、Spring の Bean の型に混ぜない")
    void hiddenSameNamedParentIsNotAnAncestor(boolean built) throws Exception {
        Map<String, String> p1 = new LinkedHashMap<>(SPRING);
        p1.put("i/I.java", "package i; public interface I { void run(); }");
        p1.put("ext/Own0.java", "package ext; public class Own0 { public void run() {} }");
        p1.put("a/Mid2.java", "package a; public interface Mid2 extends q.Hid {}");
        Map<String, String> p0 = Map.of("q/Hid.java", "package q; public interface Hid {}",
                "d/Own0.java", "package d; public abstract class Own0 implements i.I {}");
        Build build = new Build(p0, p1,
                Map.of("d/X.java", "package d; import ext.*;"
                                + " @org.springframework.stereotype.Service public class X extends Own0"
                                + " implements a.Mid2 {}",
                        "d/Use.java", "package d; import a.*; public class Use {"
                                + " @org.springframework.beans.factory.annotation.Autowired i.I i; }"),
                Map.of("q/Hid.java", p0.get("q/Hid.java"), "i/I.java", p1.get("i/I.java"),
                        "d/Own0.java", p0.get("d/Own0.java")));

        AnalysisTestSupport.Ran ran = analyze(build, built);

        assertTrue(ran.byType("diagnostic").stream()
                .anyMatch(diagnostic -> diagnostic.get("message").toString().contains("no Spring Bean candidate")),
                ran.records().toString());
    }

    private static final String OVERLOADS = "package a; import q.*; public class A {"
            + " public java.util.List<Foo> list() { return null; }"
            + " public java.util.List<Foo> m(String s) { return null; } public java.util.List<Foo> m(int i) { return null; }"
            + " public int o(Foo f) { return 0; } public int o(ext.Own0 s, int n) { return 0; }"
            + " public int o(Object i, int n) { return 0; } public void take(java.util.List<Foo> f) {}"
            + " public int run() { return 0; } }";

    /** {@code p2} の {@code d.Use} は、{@code ext.Own0} を import し、同じ package に見えない {@code d.Own0} がある。 */
    private static Build shadowed(String p2Body, boolean classOnly) {
        String own = "package d; class Own0 { static int x() { return 0; } static b.B mk() { return null; } }";
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("q/Foo.java", FOO);
        sources.put("b/B.java", "package b; public class B { public int run() { return 0; } }");
        Map<String, String> compiled = new LinkedHashMap<>(sources);
        compiled.put("d/Own0.java", own);
        if (!classOnly) {
            sources.put("d/Own0.java", own);
        }
        return new Build(
                sources,
                Map.of("ext/Own0.java", "package ext; public class Own0 { public static String x() { return null; }"
                                + " public static a.A mk() { return null; } }",
                        "a/A.java", OVERLOADS),
                Map.of("d/Use.java", "package d; import ext.*; import a.*; public class Use { " + p2Body + " }"),
                compiled);
    }

    @ParameterizedTest(name = "classOnly={0}, built={1}")
    @org.junit.jupiter.params.provider.CsvSource({"false, false", "false, true", "true, true"})
    @DisplayName("見えない型の戻り値で選んだ overload への線は出さない")
    void overloadChosenByHiddenTypeIsNotEmitted(boolean classOnly, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(shadowed("void u(A a) { a.m(Own0.x()); }", classOnly), built);

        assertEquals(List.of("d.Use#u(a.A) -> a.A#m(java.lang.String)", "d.Use#u(a.A) -> ext.Own0#x()"),
                edges(ran), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "int r; void u(A a, Own0 p) { r = a.o(p, 1) + Gen.V; }",
            "int r; void u(A a) { Own0 p = null; r = a.o(p, 1) + Gen.V; }",
            "int r; Own0 f; void u(A a) { r = a.o(f, 1) + Gen.V; }",
            "int r; Own0 mine() { return null; } void u(A a) { r = a.o(mine(), 1) + Gen.V; }",
            "int r; void u(A a, Own0[] p) { r = a.o(p[0], 1) + Gen.V; }",
            "int r; void u(A a, java.util.List<Own0> p) { r = a.o(p.get(0), 1) + Gen.V; }",
    })
    @DisplayName("解決し直す呼び出しが見えない型の変数や配列を読むときは、線を出さない")
    void retryDropsCallReadingHiddenVariable(String body) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(shadowed(body, false), false);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("a.A#o(")), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("見えない型が member の署名にだけある式の線は残る")
    void hiddenTypeOnlyInSignatureKeepsEdges(boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                shadowed("void u(A a) { a.list().size(); a.take(a.list()); }", false), built);

        assertTrue(edges(ran).containsAll(List.of(
                        "d.Use#u(a.A) -> a.A#list()",
                        "d.Use#u(a.A) -> a.A#take(java.util.List)")),
                ran.records().toString());
    }

    @Test
    @DisplayName("見える範囲の索引だけが使えないときも、見えない型の戻り値を受け手にした線は出さない")
    void visibleIndexFailureDoesNotCallThroughHiddenType() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(
                shadowed("void u() { Own0.mk().run(); }", false), false, P1Dependency.IMPLEMENTATION, Map.of(),
                unavailableWhen(roots -> !includesP0(roots)));

        assertEquals(List.of("d.Use#u() -> a.A#run()", "d.Use#u() -> ext.Own0#mk()"),
                edges(ran), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("lambda の引数に見えない型と同じ単純名の型を書いても、別の overload へ線を出さない")
    void lambdaParameterNamedLikeHiddenTypeDoesNotPickOtherOverload(boolean built) throws Exception {
        Build build = new Build(
                Map.of("d/Own0.java", "package d; public class Own0 {}", "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; public class Own0 {}",
                        "a/F1.java", "package a; public interface F1 { void a(ext.Own0 o); }",
                        "a/F2.java", "package a; public interface F2 { void a(d.Own0 o); }",
                        "a/A.java", "package a; import q.*; public class A { public int m(Foo f) { return 0; }"
                                + " public void m(F1 f, int n) {} public void m(F2 f, int n) {} }"),
                Map.of("d/Use.java", "package d; import a.*; import ext.*; public class Use {"
                        + " void u(A a) { a.m((Own0 o) -> {}, 1); int k = Gen.V; } }"));

        AnalysisTestSupport.Ran ran = analyze(build, built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("a.A#m(a.F2")), ran.records().toString());
    }

    private static final String MARKER = "package q; public interface Marker {}";

    /**
     * {@code a.Y} の親の {@code a.Own0} は {@code p0} にあり、{@code p1} の {@code a.Y} は同じ単純名の
     * {@code ext.Own0} を持つ package を import できる。
     */
    private static Map<String, String> splitPackage(boolean importsExt, boolean markerVisible) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("ext/Own0.java", "package ext; public class Own0 {}");
        sources.put("a/Mid2.java", "package a; public interface Mid2 extends q.Marker {}");
        sources.put("a/Y.java", "package a; " + (importsExt ? "import ext.*; " : "")
                + "public class Y extends Own0 implements Mid2 {}");
        if (markerVisible) {
            sources.put("q/Marker.java", MARKER);
        }
        return sources;
    }

    @ParameterizedTest(name = "built={0}, importsExt={1}, markerVisible={2}")
    @CsvSource({
        "false, false, false", "false, false, true", "false, true, false", "false, true, true",
        "true, false, false", "true, false, true", "true, true, false", "true, true, true"
    })
    @DisplayName("依存の project の型の親は、同じ単純名の型を import していても listener の線になる")
    void dependencyParentKeepsListeners(boolean built, boolean importsExt, boolean markerVisible) throws Exception {
        Build base = events("");
        Map<String, String> p0 = new LinkedHashMap<>(base.p0());
        p0.put("a/Own0.java", "package a; public class Own0 implements q.EvI {}");
        if (markerVisible) {
            p0.remove("q/Marker.java");
        }
        Map<String, String> p1 = new LinkedHashMap<>(base.p1());
        p1.putAll(splitPackage(importsExt, markerVisible));
        Map<String, String> p2 = Map.of("d/Use.java", "package d; import a.*;"
                + " import org.springframework.context.ApplicationEventPublisher;"
                + " public class Use { void u(ApplicationEventPublisher p) { p.publishEvent(new Y()); } }");

        AnalysisTestSupport.Ran ran = analyze(new Build(p0, p1, p2), built);

        assertEquals(List.of("q.L#oi(q.EvI)"), listenerEdges(ran), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}, importsExt={1}, markerVisible={2}")
    @CsvSource({
        "false, false, false", "false, false, true", "false, true, false", "false, true, true",
        "true, false, false", "true, false, true", "true, true, false", "true, true, true"
    })
    @DisplayName("依存の project の型の親は、同じ単純名の型を import していても Spring の Bean の型に入れる")
    void dependencyParentStaysBeanType(boolean built, boolean importsExt, boolean markerVisible) throws Exception {
        String injected = "package i; public interface I { void run(); }";
        String own = "package a; public class Own0 implements i.I { public void run() {} }";
        Map<String, String> p0 = new LinkedHashMap<>(Map.of("a/Own0.java", own));
        Map<String, String> compiledP0 = new LinkedHashMap<>(Map.of("a/Own0.java", own, "i/I.java", injected));
        if (!markerVisible) {
            p0.put("q/Marker.java", MARKER);
            compiledP0.put("q/Marker.java", MARKER);
        }
        Map<String, String> p1 = new LinkedHashMap<>(SPRING);
        p1.put("i/I.java", injected);
        p1.putAll(splitPackage(importsExt, markerVisible));
        String use = "package d; import a.*; public class Use {"
                + " @org.springframework.beans.factory.annotation.Autowired i.I i; void u() { i.run(); } }";
        Map<String, String> returned = Map.of(
                "d/Conf.java", "package d; @org.springframework.context.annotation.Configuration public class Conf {"
                        + " @org.springframework.context.annotation.Bean a.Y y() { return new a.Y(); } }",
                "d/Use.java", use);
        Map<String, String> subclass = Map.of(
                "d/X.java", "package d; @org.springframework.stereotype.Service public class X extends a.Y {}",
                "d/Use.java", use);

        for (Map<String, String> p2 : List.of(returned, subclass)) {
            AnalysisTestSupport.Ran ran = analyze(new Build(p0, p1, p2, compiledP0), built);

            assertNoMissingBean(ran);
            // constraint: p2 はコンパイルしないので、候補の線が出るのは bytecode のある a.Y を返す形だけである。
            if (built && p2 == returned) {
                assertSpringEdge(ran, "a.Own0#run()");
            }
        }
    }

    private static void assertSpringEdge(AnalysisTestSupport.Ran ran, String callee) {
        assertNoMissingBean(ran);
        assertTrue(ran.byType("callEdge").stream()
                        .filter(edge -> edge.get("calleeMethodId").equals("java:" + callee))
                        .anyMatch(edge -> edge.get("metadata") instanceof Map<?, ?> metadata
                                && metadata.get("provenance") instanceof List<?> provenance
                                && provenance.contains("spring-di")),
                ran.records().toString());
    }

    private static void assertNoMissingBean(AnalysisTestSupport.Ran ran) {
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(diagnostic -> String.valueOf(diagnostic.get("message"))
                                .startsWith("no Spring Bean candidate")),
                ran.records().toString());
    }

    // constraint: overload の戻り値に見えない型を置くと、見える範囲の javac は文を不採用にする。
    /** {@code a.Hn} は、見えない型を署名に持つ overload で、見える範囲の parser が解決できない呼び出しを作る。 */
    private static Build overloadedEvents(String p2Method) {
        Build base = events("");
        Map<String, String> p0 = new LinkedHashMap<>(base.p0());
        p0.put("q/Foo.java", FOO);
        Map<String, String> p1 = new LinkedHashMap<>(base.p1());
        p1.put("a/Em.java", "package a; public class Em extends Ei {}");
        p1.put("a/Hn.java", "package a; import org.springframework.context.ApplicationEventPublisher;"
                + " public class Hn {"
                + " public ApplicationEventPublisher pub(java.util.List<q.Foo> l) { return null; }"
                + " public ApplicationEventPublisher pu2() { return null; }"
                + " public ApplicationEventPublisher pu2(q.Foo f) { return null; }"
                + " public Ei ev2() { return null; } public Ei ev2(q.Foo f) { return null; }"
                + " public Ei ev4(java.util.List<q.Foo> l) { return null; } }");
        Map<String, String> p2 = Map.of("d/Use.java", "package d; import a.*;"
                + " import org.springframework.context.ApplicationEventPublisher;"
                + " public class Use { " + p2Method + " }");
        return new Build(p0, p1, p2);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "void u(Hn h, Thread t) { h.pu2().publishEvent(t); }",
            "void u(Hn h, Thread t) { h.pub(null).publishEvent(t); }",
            "void u(Hn h, Thread t) { var p = h.pub(null); p.publishEvent(t); }",
    })
    @DisplayName("publisher の型を見える範囲で求められなくても、listener への線は残る")
    void publisherUnresolvedInVisibleScopeKeepsListeners(String method) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(overloadedEvents(method), false);

        assertEquals(List.of("q.L#ot(java.lang.Thread)"), listenerEdges(ran), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "void u(ApplicationEventPublisher p, Hn h) { p.publishEvent(h.ev2()); }",
            "void u(ApplicationEventPublisher p, Hn h) { p.publishEvent(h.ev4(null)); }",
            "void u(ApplicationEventPublisher p, Hn h) { var e = h.ev4(null); p.publishEvent(e); }",
            "void u(ApplicationEventPublisher p, Ei e, Em f, boolean b) { p.publishEvent(b ? e : f); }",
    })
    @DisplayName("event の型を見える範囲で求められなくても、listener への線は残る")
    void eventUnresolvedInVisibleScopeKeepsListeners(String method) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(overloadedEvents(method), false);

        assertEquals(List.of("q.L#oi(q.EvI)"), listenerEdges(ran), ran.records().toString());
    }

    @Test
    @DisplayName("親に同じ単純名の型が 2 つあっても、両方の先の listener へ線が出る")
    void parentsSharingSimpleNameAreBothFollowed() throws Exception {
        Build base = events("");
        Map<String, String> p1 = new LinkedHashMap<>(base.p1());
        p1.put("ah/I.java", "package ah; public interface I extends q.EvI {}");
        p1.put("b/I.java", "package b; public interface I extends q.Marker {}");
        Map<String, String> p2 = new LinkedHashMap<>();
        p2.put("d/E.java", "package d; public class E implements ah.I, b.I {}");
        p2.put("d/Use.java", "package d; import org.springframework.context.ApplicationEventPublisher;"
                + " public class Use { void u(ApplicationEventPublisher p, E e) { p.publishEvent(e); } }");

        AnalysisTestSupport.Ran ran = analyze(new Build(base.p0(), p1, p2), false);

        assertEquals(List.of("q.L#oi(q.EvI)"), listenerEdges(ran), ran.records().toString());
    }

    /** {@code a.C} の overload は見えない型を署名に持ち、{@code d.Use} の同名の method の呼び出しに関わる。 */
    private static Build inheritedOverload(String p2Body) {
        return new Build(
                Map.of("q/Foo.java", FOO),
                Map.of("a/C.java", "package a; public class C {"
                        + " public void cb(q.Foo f, int n, int m) {} }"),
                Map.of("d/Use.java", "package d; public class Use extends a.C { " + p2Body + " }"));
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("継承した overload に見えない型があっても、渡した lambda と method 参照への線は残る")
    void callablePassedToOverloadedMethodStaysTracked(boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(inheritedOverload(
                "void m() { cb(() -> u(), \"x\"); } void n() { cb(this::u, \"x\"); }"
                        + " void cb(Runnable r, String s) { r.run(); } void u() {}"), built);

        assertTrue(edges(ran).containsAll(List.of(
                "d.Use#cb(java.lang.Runnable,java.lang.String) -> d.Use#m()",
                "d.Use#cb(java.lang.Runnable,java.lang.String) -> d.Use#u()")), ran.records().toString());
    }

    private static Build typeVariableReturn(String p2Body) {
        String methods = " public void m(int i) {} public void m(String s) {} public void run() {} ";
        return new Build(
                Map.of("d/Own0.java", "package d; public class Own0 {}", "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; public class Own0 {}",
                        "a/Base.java", "package a; public class Base {" + methods + "}",
                        "a/Mk.java", "package a; public interface Mk {}",
                        "a/Only.java", "package a; public interface Only { "
                                + "default void m(int i) {} default void m(String s) {} }",
                        "a/Impl.java", "package a; public class Impl extends Base"
                                + " implements Mk, Only {" + methods + "}",
                        "a/Holder.java", "package a; public class Holder<T extends Base> {"
                                + " public T get(java.util.List<q.Foo> l) { return null; } }",
                        "a/Hb.java", "package a; import java.util.List; public class Hb {"
                                + " public <T extends Base & Mk> T both(List<q.Foo> l) { return null; }"
                                + " public <T extends Base> T one(List<q.Foo> l) { return null; }"
                                + " public <T extends Only> T face(List<q.Foo> l) { return null; } }"),
                Map.of("d/Use.java", "package d; import a.*; import ext.*; public class Use { " + p2Body + " }"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "void u(Hb h) { h.both(null).m(1); } | a.Base#m(int) | a.Impl#m(int)",
            "void u(Hb h, Own0 p) { h.both(null).m(p.hashCode()); } | a.Base#m(int) | a.Impl#m(int)",
            "void u(Hb h) { Runnable r = h.both(null)::run; r.run(); } | a.Base#run() | a.Impl#run()",
            "void u(Hb h) { h.one(null).m(1); } | a.Base#m(int) | a.Impl#m(int)",
            "void u(Hb h) { h.face(null).m(1); } | a.Only#m(int) | a.Impl#m(int)",
            "void u(Holder<?> h) { h.get(null).m(1); } | a.Base#m(int) | a.Impl#m(int)",
    })
    @DisplayName("署名に見えない型がある method の型変数の戻り値を受け手にしても、線が出る")
    void typeVariableReturnReceiverKeepsEdges(String use, String declared, String candidate) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(typeVariableReturn(use), true);

        assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith(declared)), ran.records().toString());
        assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith(candidate)), ran.records().toString());
    }

    private static Build referenceArgument(String p2Use) {
        return new Build(
                Map.of("d/Own0.java", "package d; public class Own0 {}", "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; public class Own0 {}",
                        "a/A.java", "package a; import java.util.List; import java.util.function.*; public class A {"
                                + " public void sup(Supplier<Integer> s, List<q.Foo> l) {}"
                                + " public void sf(Supplier<Object> s, List<q.Foo> l) {}"
                                + " public void fn(Function<ext.Own0, Integer> f, List<q.Foo> l) {} }"),
                Map.of("d/Use.java", "package d; import a.*; import ext.*; " + p2Use));
    }

    @ParameterizedTest(name = "{0}, built={1}")
    @CsvSource(delimiter = '|', value = {
            "public class Use { void u(A a, Own0 p) { a.sup(p::hashCode, null); } } | false",
            "public class Use { void u(A a, Own0 p) { a.sup(p::hashCode, null); } } | true",
            "public class Use { void u(A a, Own0 p) { a.sf(p::toString, null); } } | false",
            "public class Use { void u(A a) { a.fn(Own0::hashCode, null); } } | false",
            "public class Use { void u(A a) { a.fn(Own0::hashCode, null); } } | true",
            "public class Use extends Own0 { void u(A a) { a.sup(this::hashCode, null); } } | false",
            "public class Use extends Own0 { void u(A a) { a.sup(this::hashCode, null); } } | true",
    })
    @DisplayName("名前の合う method が 1 つの method 参照は、受け手の型の親が見えない型に変わっても解決できる")
    void singleCandidateReferenceIsResolved(String use, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(referenceArgument(use), built);

        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(record -> "JAVA_UNRESOLVED_SYMBOL".equals(record.get("code"))),
                ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("自分の method への参照は、自分の型の親が見えない型に変わっても線が出る")
    void referenceToOwnMethodKeepsEdge(boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(referenceArgument(
                "public class Use extends Own0 { int m() { return 0; } void u(A a) { a.sup(this::m, null); } }"),
                built);

        assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith("-> d.Use#m()")), ran.records().toString());
    }

    @ParameterizedTest(name = "built={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("自分の型の overload した method への参照は、自分の型の親が見えない型に変わっても線が出る")
    void referenceToOwnOverloadKeepsEdge(boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(referenceArgument(
                "public class Use extends Own0 { int m() { return 0; } int m(int i) { return 0; }"
                        + " void u(A a) { a.sup(this::m, null); } }"),
                built);

        assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith("-> d.Use#m()")), ran.records().toString());
    }

    private static Build referenceHandedToOverload(String p2Use, String extMembers, String dMembers) {
        return new Build(
                Map.of("d/Own0.java", "package d; public class Own0 { " + dMembers + " }", "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; public class Own0 { " + extMembers + " }",
                        "a/H.java", "package a; import java.util.List; public class H<T> {"
                                + " public void app(java.util.function.Function<T, Integer> f, List<q.Foo> l) {} }",
                        "a/A.java", "package a; import java.util.List; import java.util.function.*; public class A {"
                                + " public <T> void gk(Function<T, Integer> f, T t, List<q.Foo> l) {}"
                                + " public void sf(Supplier<Object> s, List<q.Foo> l) { s.get(); }"
                                + " public void fn(Function<ext.Own0, Integer> f, List<q.Foo> l) {} }"),
                Map.of("d/Use.java", "package d; import a.*; import ext.*; " + p2Use));
    }

    private static final String TWO_O = "Integer o(ext.Own0 x) { return 0; } Integer o(Object x) { return 0; } ";

    @ParameterizedTest(name = "{0}, built={1}")
    @CsvSource(delimiter = '|', value = {
            "public class Use extends Own0 { @ void u(A a, Own0 p) { a.gk(this::o, p, null); } } | false",
            "public class Use extends Own0 { @ void u(A a, Own0 p) { a.gk(this::o, p, null); } } | true",
            "public class Use { @ void u(A a, Own0 p) { a.gk(this::o, p, null); } } | false",
            "public class Use extends Own0 { @ void u(A a, Own0 p, boolean b) { a.gk(b ? this::o : null, p, null); } }"
                    + " | false",
            "public class Use extends Own0 { @ void u(H<Own0> h) { h.app(this::o, null); } } | false",
            "public class Use { Integer o(Own0 x) { return 0; } Integer o(Object x) { return 0; }"
                    + " void u(A a) { a.fn(this::o, null); } } | false",
    })
    @DisplayName("参照を渡す呼び出しの型が取り違えられているときは、別の overload への参照の線を出さない")
    void mistypedReferenceDoesNotPickOtherOverload(String use, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran =
                analyze(referenceHandedToOverload(use.replace("@ ", TWO_O), "", ""), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.endsWith("#o(java.lang.Object)")),
                ran.records().toString());
    }

    @ParameterizedTest(name = "{0}, built={1}")
    @CsvSource(delimiter = '|', value = {
            "public class Use { void u(A a, Own0 p) { a.gk(Box::new, p, null); } } | false",
            "public class Use { void u(A a, Own0 p) { a.gk(Box::new, p, null); } } | true",
    })
    @DisplayName("参照を渡す呼び出しの型が取り違えられているときは、別の constructor への参照の線を出さない")
    void mistypedReferenceDoesNotPickOtherConstructor(String use, boolean built) throws Exception {
        Build build = referenceHandedToOverload(use, "", "");
        Map<String, String> p1 = new HashMap<>(build.p1());
        p1.put("a/A.java", "package a; import java.util.List; public class A {"
                + " public <T> void gk(java.util.function.Function<T, Object> f, T t, List<q.Foo> l) {} }");
        Map<String, String> p2 = new HashMap<>(build.p2());
        p2.put("d/Box.java", "package d; public class Box { Box(ext.Own0 x) {} Box(Object x) {} }");

        AnalysisTestSupport.Ran ran = analyze(new Build(build.p0(), p1, p2), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.endsWith("d.Box#<init>(java.lang.Object)")),
                ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "a.<Own0>gk(this::o, null, null);",
            "a.gb(this::o, p, null);",
    })
    @DisplayName("型引数か境界で決まる参照の対象の型が取り違えられているときは、別の overload への線を出さない")
    void mistypedTypeVariableDoesNotPickOtherOverload(String statement) throws Exception {
        Build build = referenceHandedToOverload(
                "public class Use extends Own0 { " + TWO_O + "void u(A a, Own0 p) { " + statement + " } }", "", "");
        Map<String, String> p1 = new HashMap<>(build.p1());
        p1.put("a/A.java", "package a; import java.util.List; import java.util.function.*; public class A {"
                + " public <T> void gk(Function<T, Integer> f, T t, List<q.Foo> l) {}"
                + " public <T, U extends T> void gb(Function<T, Integer> f, U u, List<q.Foo> l) {} }");

        AnalysisTestSupport.Ran ran = analyze(new Build(build.p0(), p1, build.p2()), false);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.endsWith("#o(java.lang.Object)")),
                ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "a.gs(this::m, p, null);",
            "a.gu(this::m, Integer.valueOf(1), p, null);",
    })
    @DisplayName("参照の対象の型を決めない引数が取り違えられていても、参照の線は出る")
    void unrelatedMistypedArgumentKeepsReferenceEdge(String statement) throws Exception {
        Build build = referenceHandedToOverload(
                "public class Use extends Own0 { int m() { return 0; } int m(int i) { return 0; }"
                        + " void u(A a, Own0 p) { " + statement + " } }", "", "");
        Map<String, String> p1 = new HashMap<>(build.p1());
        p1.put("a/A.java", "package a; import java.util.List; import java.util.function.*; public class A {"
                + " public <T> void gs(Supplier<Object> s, T t, List<q.Foo> l) {}"
                + " public <T, U> void gu(Supplier<T> s, T t, U u, List<q.Foo> l) {} }");

        AnalysisTestSupport.Ran ran = analyze(new Build(build.p0(), p1, build.p2()), false);

        assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith("-> d.Use#m()")), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}, built={1}")
    @CsvSource(delimiter = '|', value = {
            "public class Use { void u(A a) { a.sf(Own0::x, null); } } | false",
            "public class Use extends Own0 { void u(A a) { a.sf(this::toString, null); } } | false",
    })
    @DisplayName("参照を呼ぶ線は、見えない型の method へ出さない")
    void referencedCallableDoesNotReachHiddenType(String use, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(referenceHandedToOverload(
                use,
                "public static String x() { return null; }",
                "public static int x() { return 0; } public String toString() { return null; }"), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("-> d.Own0#")), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}, built={1}")
    @CsvSource(delimiter = '|', value = {
            "public class Use { void u(A a, Own0 p) { a.sf(p::toString, null); } } | false",
            "public class Use { void u(A a, Own0 p) { a.sf(p::toString, null); } } | true",
            "public class Use extends Own0 { void u(A a) { a.sf(this::toString, null); } } | false",
            "public class Use extends Own0 { void u(A a) { a.sf(this::toString, null); } } | true",
    })
    @DisplayName("見える型だけが override する Object の method への参照は、解決できないにしない")
    void referenceToObjectMethodOverriddenByVisibleTypeIsResolved(String use, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(referenceHandedToOverload(
                use, "public String toString() { return null; }", ""), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("#toString()")), ran.records().toString());
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(record -> "JAVA_UNRESOLVED_SYMBOL".equals(record.get("code"))),
                ran.records().toString());
    }

    /** {@code d.Own0} は見えず、{@code p2} の {@code Own0} は {@code ext.Own0} を指す。 */
    private static Build overloadedByOwn0(String p2Body) {
        return new Build(
                Map.of("d/Own0.java", "package d; public class Own0 {}", "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; public class Own0 {}",
                        "a/A.java", "package a; import java.util.List; public class A {"
                                + " public List<q.Foo> o(ext.Own0 o) { return null; }"
                                + " public List<q.Foo> o(Object o) { return null; }"
                                + " public void one(int i, List<q.Foo> l) {}"
                                + " public void sf(java.util.function.Supplier<ext.Own0> s, List<q.Foo> l) {}"
                                + " public void sf(Runnable s, List<q.Foo> l) {} }"),
                Map.of("d/Mine.java", "package d; import ext.*; class Mine extends Own0 {}",
                        "d/Use.java", "package d; import a.*; import ext.*; " + p2Body));
    }

    @ParameterizedTest(name = "{0}, built={1}")
    @CsvSource(delimiter = '|', value = {
            "public class Use extends Own0 { void u(A a) { a.o(this); } } | false",
            "public class Use extends Own0 { void u(A a) { a.o(this); } } | true",
            "public class Use { void u(A a, Mine m) { a.o(m); } } | false",
            "public class Use { void u(A a, Mine m) { a.o(m); } } | true",
    })
    @DisplayName("受け手か引数の型の親が見えない同名の型に変わるときは、別の overload へ線を出さない")
    void hiddenParentDoesNotPickOtherOverload(String use, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(overloadedByOwn0(use), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("a.A#o(java.lang.Object)")),
                ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "public class Use { void u(A a, Own0 p) { a.one(p.hashCode(), null); } }",
            "public class Use { void u(A a, Mine m) { a.sf(() -> { return m; }, null); } }",
    })
    @DisplayName("選べる overload が 1 つの呼び出しは、見えない型と同じ単純名の型の値を読んでも線が出る")
    void singleCandidateCallKeepsEdge(String use) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(overloadedByOwn0(use), false);

        assertTrue(edges(ran).stream().anyMatch(edge -> edge.contains("-> a.A#")), ran.records().toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "public class Use extends Own0 { void u() { f(1, null); } }",
            "public class Use { void u(Mine m) { m.f(1, null); } }",
    })
    @DisplayName("受け手の型の親が見えない同名の型に変わるときは、その親の method へ線を出さない")
    void hiddenParentMethodIsNotCalled(String use) throws Exception {
        Build build = new Build(
                Map.of("d/Own0.java", "package d; public class Own0 extends q.W {}",
                        "q/W.java", "package q; public class W { public void f(long i, Object o) {} }",
                        "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; public class Own0 extends a.V {}",
                        "a/V.java", "package a; public class V { public void f(int i, java.util.List<q.Foo> l) {} }"),
                Map.of("d/Mine.java", "package d; import ext.*; class Mine extends Own0 {}",
                        "d/Use.java", "package d; import a.*; import ext.*; " + use));

        AnalysisTestSupport.Ran ran = analyze(build, false);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("q.W#f(")), ran.records().toString());
    }

    @Test
    @DisplayName("event の式の型の親が見えない同名の型に変わるときは、その親の listener へ線を出さない")
    void hiddenParentIsNotAnEventAncestorOfInferredType() throws Exception {
        Build base = events("");
        Map<String, String> p0 = new LinkedHashMap<>(base.p0());
        p0.put("d/Own0.java", "package d; public class Own0 implements q.EvI {}");
        p0.put("q/Foo.java", FOO);
        Map<String, String> p1 = new LinkedHashMap<>(base.p1());
        p1.put("ext/Own0.java", "package ext; public class Own0 {}");
        p1.put("a/Hx.java", "package a; public class Hx {"
                + " public <T> T id(T t, java.util.List<q.Foo> l) { return t; } }");
        Map<String, String> p2 = new LinkedHashMap<>();
        p2.put("d/X.java", "package d; import ext.*; public class X extends Own0 {}");
        p2.put("d/Use.java", "package d; import a.*;"
                + " import org.springframework.context.ApplicationEventPublisher;"
                + " public class Use { void u(ApplicationEventPublisher p, Hx h, X x) {"
                + " p.publishEvent(h.id(x, null)); } }");

        AnalysisTestSupport.Ran ran = analyze(new Build(p0, p1, p2), false);

        assertEquals(List.of(), listenerEdges(ran), ran.records().toString());
    }

    /** {@code d.Own0} は見えず、{@code p2} の {@code Own0} は {@code ext.Own0} を指す。{@code use} は {@code Use} の宣言。 */
    private static Build choosing(String use, String dOwn, String extOwn, String aMembers, String kMembers) {
        String list = "java.util.List<q.Foo> l";
        return new Build(
                Map.of("d/Own0.java", "package d; " + dOwn, "q/Foo.java", FOO),
                Map.of("ext/Own0.java", "package ext; " + extOwn,
                        "a/A.java", ("package a; import java.util.function.*; public class A { " + aMembers + " }")
                                .replace("LL", list),
                        "a/K.java", ("package a; public class K { " + kMembers + " }").replace("LL", list)),
                Map.of("d/Box.java", "package d; public class Box { Box(Object x) {} Box(Object x, Object y) {} }",
                        "d/Use.java", "package d; import a.*; import ext.*; " + use));
    }

    private static final String PLAIN_OWN = "public class Own0 {}";
    private static final String SEQUENCE_OWN = "public abstract class Own0 implements CharSequence {}";
    private static final String OV = "public void ov(Object x, LL) {} public void ov(CharSequence x, LL) {}";
    private static final String KS = "public K(Object x, LL) {} public K(CharSequence x, LL) {}";
    private static final String GENERIC_F = "public <T> void f(T x, LL) {} public void f(CharSequence x, LL) {}";
    private static final String GK = "public <T> void gk(Function<T, Integer> f, T t, LL) {}"
            + " public <T> void gc(Function<T, Object> f, T t, LL) {}";
    private static final String TWO_ARITIES =
            "Integer o(Object x) { return 0; } Integer o(Object x, Object y) { return 0; } ";

    static Stream<Arguments> unchangedChoices() {
        String call = "public class Use { void u(A a, Own0 p) { a.ov(p, null); } }";
        String referenceTail = " void u(A a, Own0 p) { a.gk(this::o, p, null); } }";
        return Stream.of(
                Arguments.of(call, OV, "", "a.A#ov(java.lang.Object,java.util.List)"),
                Arguments.of("public class Use extends Own0 { void u(A a) { a.ov(this, null); } }",
                        OV, "", "a.A#ov(java.lang.Object,java.util.List)"),
                Arguments.of("public class Use { void u(Own0 p) { new K(p, null); } }",
                        "", KS, "a.K#<init>(java.lang.Object,java.util.List)"),
                Arguments.of("public class Use extends K { Use(Own0 p) { super(p, null); } }",
                        "", KS, "a.K#<init>(java.lang.Object,java.util.List)"),
                Arguments.of("public class Use { " + TWO_ARITIES + referenceTail,
                        GK, "", "d.Use#o(java.lang.Object)"),
                Arguments.of("public class Use extends Own0 { " + TWO_ARITIES + referenceTail,
                        GK, "", "d.Use#o(java.lang.Object)"),
                Arguments.of("public class Use { static Integer s(Object x) { return 0; }"
                                + " static Integer s(Object x, Object y) { return 0; }"
                                + " void u(A a, Own0 p) { a.gk(Use::s, p, null); } }",
                        GK, "", "d.Use#s(java.lang.Object)"),
                Arguments.of("public class Use { Integer o(Object x) { return 0; } Integer o(String x) { return 0; }"
                                + referenceTail,
                        GK, "", "d.Use#o(java.lang.Object)"),
                Arguments.of("public class Use { void u(A a, Own0 p) { a.gc(Box::new, p, null); } }",
                        GK, "", "d.Box#<init>(java.lang.Object)"),
                Arguments.of("public class Use { void u(A a, Own0 p) { a.f(p, null); } }",
                        GENERIC_F, "", "a.A#f(java.lang.Object,java.util.List)"),
                Arguments.of("public class Use { void u(A a, Own0 p) { a.f(p, null).hashCode(); } }",
                        "public <T> T f(T x, LL) { return x; } public String f(CharSequence x, LL) { return null; }",
                        "", "a.A#f(java.lang.Object,java.util.List)"),
                Arguments.of("public class Use { void u(Own0 p) { new K(p, null); } }",
                        "", "public <T> K(T x, LL) {} public K(CharSequence x, LL) {}",
                        "a.K#<init>(java.lang.Object,java.util.List)"))
                .flatMap(form -> Stream.of(false, true).map(built -> Arguments.of(
                        form.get()[0], form.get()[1], form.get()[2], form.get()[3], built)));
    }

    @ParameterizedTest(name = "{0} {1} {2}, built={4}")
    @MethodSource("unchangedChoices")
    @DisplayName("型が取り違えられていても overload の候補の絞り込みが変わらない呼び出しは、線が出る")
    void mistypedTypeWithUnchangedChoiceKeepsEdge(
            String use, String aMembers, String kMembers, String target, boolean built) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(choosing(use, PLAIN_OWN, PLAIN_OWN, aMembers, kMembers), built);

        assertTrue(edges(ran).stream().anyMatch(edge -> edge.endsWith("-> " + target)), ran.records().toString());
        assertEquals(0, ran.exitCode(), ran.records().toString());
    }

    static Stream<Arguments> changedChoices() {
        return Stream.of(
                Arguments.of("ov", SEQUENCE_OWN, PLAIN_OWN, OV),
                Arguments.of("ov", PLAIN_OWN, SEQUENCE_OWN, OV),
                Arguments.of("ov", PLAIN_OWN, PLAIN_OWN,
                        "public void ov(Object x, LL) {} public void ov(ext.Own0 x, LL) {}"),
                Arguments.of("f", SEQUENCE_OWN, PLAIN_OWN, GENERIC_F),
                Arguments.of("f", PLAIN_OWN, SEQUENCE_OWN, GENERIC_F),
                Arguments.of("f", PLAIN_OWN, PLAIN_OWN,
                        "public <T> void f(T x, LL) {} public void f(ext.Own0 x, LL) {}"))
                .flatMap(form -> Stream.of(false, true).map(built -> Arguments.of(
                        form.get()[0], form.get()[1], form.get()[2], form.get()[3], built)));
    }

    @ParameterizedTest(name = "{1} {2} {3}, built={4}")
    @MethodSource("changedChoices")
    @DisplayName("型の取り違えで overload の候補の絞り込みが変わる呼び出しは、線を出さない")
    void mistypedTypeWithChangedChoiceHasNoEdge(
            String method, String dOwn, String extOwn, String aMembers, boolean built) throws Exception {
        String use = "public class Use { void u(A a, Own0 p) { a." + method + "(p, null); } }";

        AnalysisTestSupport.Ran ran = analyze(choosing(use, dOwn, extOwn, aMembers, ""), built);

        assertTrue(edges(ran).stream().noneMatch(edge -> edge.contains("-> a.A#" + method + "(")),
                ran.records().toString());
    }

    private static Build widened(Map<String, String> p0, String visibleOwn, String argument) {
        Map<String, String> hidden = new LinkedHashMap<>(p0);
        hidden.put("q/Foo.java", FOO);
        return new Build(
                hidden,
                Map.of("ext/Own0.java", visibleOwn,
                        "a/A.java", "package a; public class A {"
                                + " public java.util.List<q.Foo> g(String s) { return null; }"
                                + " public java.util.List<q.Foo> g(int i) { return null; } }"),
                Map.of("d/Use.java", "package d; import a.*; import ext.*; public class Use {"
                        + " void u(A a) { a.g(" + argument + "); } }"));
    }

    private record Signature(Build build, String edge) {
    }

    private static List<Signature> signatures() {
        return List.of(
                new Signature(
                        library("public java.util.List<Foo> list() { return null; }", "",
                                "void u(A a) { a.list().size(); }", Map.of()),
                        "d.Use#u(a.A) -> a.A#list()"),
                new Signature(
                        library("public void take(java.util.List<Foo> f) {}", "",
                                "void u(A a) { a.take(null); }", Map.of()),
                        "d.Use#u(a.A) -> a.A#take(java.util.List)"),
                new Signature(
                        library("public void take(Foo f) {} public void take(int i, int j) {}", "",
                                "void u(A a) { a.take(1, 2); }", Map.of()),
                        "d.Use#u(a.A) -> a.A#take(int,int)"));
    }

    private static boolean includesP0(List<Path> dependencySourceRoots) {
        return dependencySourceRoots.stream().anyMatch(root -> root.toString().contains("/p0/"));
    }

    private static JavacCallIndex.Builder unavailableWhen(Predicate<List<Path>> dependencyRoots) {
        return (root, context, files, byReal, roots, relocated, outputs) -> dependencyRoots.test(roots)
                ? JavacCallIndex.unavailable("disabled for test")
                : JavacCallIndex.buildDefault(root, context, files, byReal, roots, relocated, outputs);
    }

    private AnalysisTestSupport.Ran analyze(Build build, boolean built) throws Exception {
        return analyze(build, built, P1Dependency.IMPLEMENTATION, Map.of(), null);
    }

    private AnalysisTestSupport.Ran analyze(
            Build build,
            boolean built,
            P1Dependency p1Dependency,
            Map<String, Map<String, String>> extraProjects,
            JavacCallIndex.Builder builder) throws Exception {
        Path root = Files.createTempDirectory(workspace, "build");
        Path p0 = root.resolve("p0");
        Path p1 = root.resolve("p1");
        Path p2 = root.resolve("p2");
        write(p0, build.p0());
        write(p1, build.p1());
        write(p2, build.p2());
        List<Path> p0Classes = built ? List.of(compile(root, "p0", build.compiledP0(), List.of())) : List.of();
        List<Path> p1Classes = built ? List.of(compile(root, "p1", build.p1(), p0Classes)) : List.of();
        List<Path> p2Visible = new ArrayList<>(p1Classes);
        List<String> p2Dependencies = new ArrayList<>(List.of(":p1"));
        if (p1Dependency == P1Dependency.API) {
            p2Visible.addAll(p0Classes);
            p2Dependencies.add(":p0");
        }
        // constraint: p1 の library を呼ぶ p2 は、見えない型の署名のためにコンパイルできない形がある。
        List<Path> p2Classes = built && build.p2().values().stream().noneMatch(source -> source.contains("import a.*"))
                ? List.of(compile(root, "p2", build.p2(), p2Visible))
                : List.of();
        List<MultiContextAnalysisTestSupport.Project> projects = new ArrayList<>(List.of(
                project(root, "p0", List.of(), p0Classes, List.of()),
                project(root, "p1", p0Classes, p1Classes, List.of(":p0")),
                project(root, "p2", p2Visible, p2Classes, p2Dependencies)));
        for (Map.Entry<String, Map<String, String>> extra : extraProjects.entrySet()) {
            write(root.resolve(extra.getKey()), extra.getValue());
            projects.add(project(root, extra.getKey(), p1Classes, List.of(), List.of(":p1")));
        }
        return MultiContextAnalysisTestSupport.run(
                root, projects, Map.of(), null, builder == null ? JavacCallIndex::buildDefault : builder);
    }

    private static MultiContextAnalysisTestSupport.Project project(
            Path root, String name, List<Path> classpath, List<Path> classes, List<String> dependencies) {
        Path directory = root.resolve(name);
        return new MultiContextAnalysisTestSupport.Project(
                ":" + name, directory, List.of(directory.resolve("src")), classpath, classes, dependencies);
    }

    private static void write(Path project, Map<String, String> sources) throws Exception {
        Files.createDirectories(project.resolve("src"));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(project.resolve("src"), source.getKey(), source.getValue());
        }
    }

    private static Path compile(Path root, String name, Map<String, String> sources, List<Path> classpath)
            throws Exception {
        Path classes = Files.createDirectories(root.resolve(name).resolve("classes"));
        if (!sources.isEmpty()) {
            AnalysisTestSupport.compileFixture(
                    root.resolve(name + "-compile"), classes, AnalysisTestSupport.FIXTURE_RELEASE, classpath, sources);
        }
        return classes;
    }

    private static List<String> edges(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(edge -> (edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId")).replace("java:", ""))
                .distinct()
                .sorted()
                .toList();
    }
}
