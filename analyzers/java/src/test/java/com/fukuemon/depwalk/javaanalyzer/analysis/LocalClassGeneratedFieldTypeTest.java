package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ローカルクラスの生成 field の型と可視性で、隠される field を使う呼び出しの扱いを決める")
class LocalClassGeneratedFieldTypeTest {

    private static final String GO = "java:a.Lg#go(java.lang.Object)";

    /**
     * {@code members} は {@code T} の本体。{@code generated} はコンパイルするときだけ {@code @} に入る宣言で、{@code «»} で
     * 囲んだ宣言もコンパイルするときだけ残る。
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            継承した field と同じ型 | void m() { class L extends B { @ Object run() { return log.go("x"); } } } | Lg log;
            外側の field と同じ型 | static Lg log; void m() { class L { @ Object run() { return log.go("x"); } } } | Lg log;
            private static の同じ型 | static Lg log; void m() { record R(int n) { @ Object run() { return log.go("x"); } } } | private static final Lg log = null;
            同じ型の配列 | static Lg[] logs; void m() { class L { @ Object run() { return logs[0].go("x"); } } } | Lg[] logs;
            同じ型の基本型を使う条件式の lambda | int n; void m() { class L { @ Function<Opt, Object> run(Lg p, Function<Opt, Object> g) { return g != null ? g : o -> p.go(o.s() + n); } } } | int n;
            親のローカルクラスの private | Lg log; void m() { class L { @ } class M extends L { Object run() { return log.go("x"); } } } | private Lg2 log;
            親のローカルクラスの private static | static Lg log; void m() { class L { @ } class M extends L { Object run() { return log.go("x"); } } } | private static final Lg2 log = null;
            片方だけに生成される同じ名前のローカルクラス | static Lg log; void m() { class L { Object run() { return log.go("x"); } } } void n() { class L { @ } } | Lg2 log;
            private の親を打ち切り interface で継承する | void m() { class L implements J { «private Lg2 log;» } class M extends L implements J { Object run() { return log.go("x"); } } } |
            private の親を打ち切り子の interface で継承する | void m() { class L implements J { «private Lg2 log;» } class M extends L implements J2 { Object run() { return log.go("x"); } } } |
            private の親を打ち切り二つの interface で継承する | void m() { class L implements J { «private Lg2 log;» } class M extends L implements J, J2 { Object run() { return log.go("x"); } } } |
            private の親を打ち切り interface の順が逆 | void m() { class L implements J { «private Lg2 log;» } class M extends L implements J2, J { Object run() { return log.go("x"); } } } |
            private の親より上の生成 field は数えない | Lg log; void m() { class K { «Lg2 log;» } class L extends K { «private Lg2 log;» } class M extends L { Object run() { return log.go("x"); } } } |
            使う型が自分で宣言する | void m() { class L extends B { @ } class M extends L { Lg log; Object run() { return log.go("x"); } } } | Lg2 log;
            """)
    void keepsEdge(String name, String members, String generated, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, members, generated);

        assertAll(
                () -> assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertTrue(hasEdgeTo(ran, GO), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.records().toString()));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            型引数が違う field | java.util.List<String> xs; void m() { class L { @ Object run() { return xs.size(); } } } | java.util.List<Integer> xs;
            型引数が同じ field | java.util.List<String> xs; void m() { class L { @ Object run() { return xs.size(); } } } | java.util.List<String> xs;
            raw 型の field | java.util.List xs; void m() { class L { @ Object run() { return xs.size(); } } } | java.util.List xs;
            親のローカルクラスの private が継承を隠す | Lg log; void m() { class L extends B { @ } class M extends L { Object run() { return log.go("x"); } } } | private Lg2 log;
            親のローカルクラスの public | Lg log; void m() { class L { @ } class M extends L { Object run() { return log.go("x"); } } } | Lg2 log;
            private を持つクラスの内側の匿名クラス | Lg log; void m() { class L { @ Object f() { return new Object() { Object run() { return log.go("x"); } }.run(); } } } | private Lg2 log;
            打ち切った先の囲むクラスの生成 field | Lg log; void m() { class K { «Lg log;» } class L extends K { «private Lg log;» } class N { «Lg2 log;» class M extends L { Object run() { return log.go("x"); } } } } |
            親の private が同じ型でも継承を隠す | Lg log; void m() { class L extends B { @ } class M extends L { Object run() { return log.go("x"); } } } | private Lg log;
            型が違う static の field | static Lg log; void m() { class L { @ Object run() { return log.go("x"); } } } | Lg2 log;
            """)
    void leavesDiagnostic(String name, String members, String generated, @TempDir Path temp) throws Exception {
        AnalysisTestSupport.Ran ran = analyze(temp, members, generated);

        assertAll(
                () -> assertEquals(1, ran.exitCode(), () -> ran.stderr() + ran.records()),
                () -> assertFalse(hasEdgeTo(ran, GO), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("diagnostic").stream()
                                .anyMatch(d -> "generated-member-guard".equals(
                                        AnalysisTestSupport.metadataOf(d).get("resolutionPhase"))),
                        () -> ran.records().toString()));
    }

    private static AnalysisTestSupport.Ran analyze(Path temp, String members, String generated) throws Exception {
        String template = "package a; import java.util.function.Function; public class T { " + members + " }";
        String go = " { public Object go(Object o) { return o; } }";
        Map<String, String> sources = new HashMap<>(Map.of(
                "a/Lg.java", "package a; public class Lg" + go,
                "a/Lg2.java", "package a; public class Lg2" + go,
                "a/B.java", "package a; public class B { Lg log; }",
                "a/J.java", "package a; public interface J { Lg log = new Lg(); }",
                "a/J2.java", "package a; public interface J2 extends J { }",
                "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }",
                "a/T.java", template.replace("@", Objects.toString(generated, "")).replaceAll("[«»]", "")));
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
        sources.put("a/T.java", template.replace("@", "").replaceAll("«[^»]*»", ""));
        Path workspace = temp.resolve("workspace");
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        return AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
    }

    private static boolean hasEdgeTo(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("callEdge").stream().anyMatch(edge -> methodId.equals(edge.get("calleeMethodId")));
    }
}
