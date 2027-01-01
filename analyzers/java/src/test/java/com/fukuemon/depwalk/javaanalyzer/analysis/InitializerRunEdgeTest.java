package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("クラスを作る呼び出しから、初期化子を置いた <init>() への線")
class InitializerRunEdgeTest {

    private static final String UTIL = "package a; public class Util { static int helper() { return 1; } }";

    @TempDir
    Path temp;

    @Test
    @DisplayName("クラス、Object、interface を親にする匿名クラスは、どれも new したメソッドから初期化子まで線がつながる")
    void linksAnonymousClasses() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(Map.of("a/T.java", """
                package a;
                public class T {
                  static class Base {}
                  interface Face {}
                  static int helper() { return 1; }
                  void viaClass() { new Base() { int x = helper(); }; }
                  void viaObject() { new Object() { int x = helper(); }; }
                  void viaInterface() { new Face() { int x = helper(); }; }
                }
                """));

        assertEdges(ran,
                "a.T#viaClass() -> a.T$Base#<init>()",
                "a.T#viaClass() -> a.T$1#<init>()",
                "a.T$1#<init>() -> a.T#helper()",
                "a.T#viaObject() -> a.T$2#<init>()",
                "a.T$2#<init>() -> a.T#helper()",
                "a.T#viaInterface() -> a.T$3#<init>()",
                "a.T$3#<init>() -> a.T#helper()");
    }

    @Test
    @DisplayName("外部の型を継承する匿名クラスは、初期化子がプロジェクトのメソッドを呼ぶときだけ線がつながる")
    void linksExternalSubclassOnlyWhenInitializerCallsProject() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(Map.of("a/T.java", """
                package a;
                public class T {
                  static class Base {}
                  static int helper() { return 1; }
                  void thread() { new Thread() { int x = helper(); }; }
                  void external() { new java.util.HashMap<String, String>() {{ put("a", "b"); }}; }
                  void empty() { new Base() {}; }
                }
                """));

        assertEdges(ran,
                "a.T#thread() -> a.T$1#<init>()",
                "a.T$1#<init>() -> a.T#helper()",
                "a.T#empty() -> a.T$Base#<init>()");
    }

    @Test
    @DisplayName("匿名クラスの初期化子の中の匿名クラスは、外側と内側の両方の線がつながる")
    void linksNestedAnonymousClasses() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(Map.of("a/Util.java", UTIL, "a/Use.java", """
                package a;
                public class Use {
                  void run() {
                    new Object() {
                      Object o = new Object() { int x = Util.helper(); };
                    };
                  }
                }
                """));

        assertEdges(ran,
                "a.Use#run() -> a.Use$1#<init>()",
                "a.Use$1#<init>() -> a.Use$1$1#<init>()",
                "a.Use$1$1#<init>() -> a.Util#helper()");
    }

    @Test
    @DisplayName("2 つの source root に同じ名前のクラスがあるとき、匿名クラスの線は同じ file の初期化子にだけつながる")
    void linksAnonymousClassOnlyWithinSameFile() throws Exception {
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "main/p/T.java", """
                package p;
                public class T {
                  void first() { new Object() {}; }
                  void nestedFirst() { new Object() { Object o = new Object() {}; }; }
                }
                """);
        AnalysisTestSupport.writeSource(workspace, "test/p/T.java", """
                package p;
                public class T {
                  void second() { new Object() { { hit(); } }; }
                  void nestedSecond() { new Object() { Object o = new Object() { { hit(); } }; }; }
                  static void hit() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, List.of("main", "test"), AnalysisTestSupport.classpathMetadata());

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdges(ran,
                "p.T#second() -> p.T$1#<init>()",
                "p.T$1#<init>() -> p.T#hit()",
                "p.T#nestedSecond() -> p.T$2#<init>()",
                "p.T$2#<init>() -> p.T$2$1#<init>()",
                "p.T$2$1#<init>() -> p.T#hit()");
    }

    @Test
    @DisplayName("同じ行に生成式が 2 つあるとき、式ごとに <init>() への線が 1 本出て、経由の標識は該当する式の線にだけ付く")
    void linksEachExpressionOnSameLine() throws Exception {
        String source = """
                package p;
                class T {
                  static int hit() { return 1; }
                  int x = hit();
                  void f() { Runnable r = () -> new T(1); new T(2); }
                  void g() { new T(2); Runnable r = () -> new T(1); }
                  void h() { java.util.function.IntFunction<T> r = T::new; new T(2); }
                }
                """;
        AnalysisTestSupport.Ran ran = analyze(
                Map.of("p/T.java", source),
                Map.of("p/T.java", source.replace("int x = hit();", "int x = hit();\n  T(int i) {}")));

        List<String> toInitializer = ran.byType("callEdge").stream()
                .filter(e -> edgeText(e).endsWith("-> p.T#<init>()"))
                .map(e -> edgeText(e) + " " + AnalysisTestSupport.metadataOf(e))
                .sorted()
                .toList();
        assertEquals(List.of(
                "p.T#f() -> p.T#<init>() {viaLambda=true}",
                "p.T#f() -> p.T#<init>() {}",
                "p.T#g() -> p.T#<init>() {viaLambda=true}",
                "p.T#g() -> p.T#<init>() {}",
                "p.T#h() -> p.T#<init>() {viaMethodReference=true}",
                "p.T#h() -> p.T#<init>() {}"), toInitializer, () -> ran.records().toString());
    }

    @Test
    @DisplayName("enum の定数の引数の匿名クラスは、enum の <clinit>() の node を足して線をつなぐ")
    void linksAnonymousClassInEnumConstantArgument() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(Map.of("a/Util.java", UTIL, "a/E.java", """
                package a;
                public enum E {
                  A(new Object() { int x = Util.helper(); });
                  E(Object o) {}
                }
                """));

        assertAll(
                () -> assertTrue(edges(ran).contains("a.E#<clinit>() -> a.E$1#<init>()"), () -> ran.records().toString()),
                () -> assertTrue(ran.byType("methodSymbol").stream()
                        .anyMatch(n -> "java:a.E#<clinit>()".equals(n.get("methodId"))),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("constructor が .class にだけあるクラスの new は、初期化子を置いた <init>() にもつながる")
    void linksClassOnlyConstructor() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", UTIL,
                "a/Use.java", "package a; public class Use { void run() { new Svc(\"n\"); } }",
                "a/Svc.java", "package a; public class Svc { private int x = Util.helper(); }");
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java",
                "package a; public class Svc { private int x = Util.helper(); public Svc(String n) {} }"));

        assertAll(
                () -> assertEdges(ran,
                        "a.Use#run() -> a.Svc#<init>(java.lang.String)",
                        "a.Use#run() -> a.Svc#<init>()",
                        "a.Svc#<init>() -> a.Util#helper()"),
                () -> assertEquals("project-bytecode-member",
                        edgeMetadata(ran, "a.Use#run() -> a.Svc#<init>(java.lang.String)").get("calleeOrigin")),
                () -> assertEquals(Map.of(), edgeMetadata(ran, "a.Use#run() -> a.Svc#<init>()")));
    }

    @Test
    @DisplayName("super(...) と ::new で .class にだけある constructor を呼ぶときも線がつながり、metadata の経由の標識は残る")
    void linksSuperAndConstructorReference() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", UTIL,
                "a/Use.java", """
                        package a;
                        public class Use {
                          static class Sub extends Svc { Sub() { super("n"); } }
                          void ref() { java.util.function.Function<String, Svc> f = Svc::new; }
                          void lambda() { Runnable r = () -> new Svc("n"); }
                        }
                        """,
                "a/Svc.java", "package a; public class Svc { private int x = Util.helper(); }");
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java",
                "package a; public class Svc { private int x = Util.helper(); public Svc(String n) {} }"));

        assertAll(
                () -> assertEdges(ran,
                        "a.Use$Sub#<init>() -> a.Svc#<init>(java.lang.String)",
                        "a.Use$Sub#<init>() -> a.Svc#<init>()",
                        "a.Use#ref() -> a.Svc#<init>(java.lang.String)",
                        "a.Use#ref() -> a.Svc#<init>()",
                        "a.Use#lambda() -> a.Svc#<init>(java.lang.String)",
                        "a.Use#lambda() -> a.Svc#<init>()",
                        "a.Svc#<init>() -> a.Util#helper()"),
                () -> assertEquals(Map.of("viaMethodReference", true),
                        edgeMetadata(ran, "a.Use#ref() -> a.Svc#<init>()")),
                () -> assertEquals(Map.of("viaLambda", true),
                        edgeMetadata(ran, "a.Use#lambda() -> a.Svc#<init>()")));
    }

    @Test
    @DisplayName("this(...) で .class にだけある constructor を呼ぶ形は、移り先の constructor からも初期化子の呼び出し先につながり、<init>() への線は足さない")
    void linksThisInvocationWithoutDefaultConstructorEdge() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", UTIL,
                "a/Use.java", "package a; public class Use { void run() { new Svc(1); } }",
                "a/Svc.java", """
                        package a;
                        public class Svc {
                          private int x = Util.helper();
                          Svc(int a) { this("s"); }
                        }
                        """);
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java", """
                package a;
                public class Svc {
                  private int x = Util.helper();
                  Svc(int a) { this("s"); }
                  Svc(String s) {}
                }
                """));

        assertEdges(ran,
                "a.Use#run() -> a.Svc#<init>(int)",
                "a.Svc#<init>(int) -> a.Svc#<init>(java.lang.String)",
                "a.Svc#<init>(int) -> a.Util#helper()",
                "a.Svc#<init>(java.lang.String) -> a.Util#helper()");
    }

    @Test
    @DisplayName("ソースに引数なしの constructor があるクラスの .class にだけある constructor は、初期化子の呼び出し先にだけつながる")
    void linksInitializerCallsFromClassOnlyConstructor() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", UTIL,
                "a/Audit.java", "package a; public class Audit { static void log() {} }",
                "a/Use.java", "package a; public class Use { void run() { new Svc(\"n\", 1); } }",
                "a/Svc.java", """
                        package a;
                        public class Svc {
                          private String name;
                          private int x = Util.helper();
                          public Svc() { Audit.log(); }
                        }
                        """);
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java", """
                package a;
                public class Svc {
                  private String name;
                  private int x = Util.helper();
                  public Svc() { Audit.log(); }
                  public Svc(String name, int x) {}
                }
                """));

        assertAll(
                () -> assertEdges(ran,
                        "a.Svc#<init>() -> a.Util#helper()",
                        "a.Svc#<init>() -> a.Audit#log()",
                        "a.Use#run() -> a.Svc#<init>(java.lang.String,int)",
                        "a.Svc#<init>(java.lang.String,int) -> a.Util#helper()"),
                () -> assertEquals(Map.of("dispatch", "static"),
                        edgeMetadata(ran, "a.Svc#<init>(java.lang.String,int) -> a.Util#helper()")));
    }

    @Test
    @DisplayName("ソースに引数のある constructor だけがあるクラスでも、new、super(...)、::new、匿名クラスから初期化子までつながる")
    void linksClassOnlyOverloadOfSourceConstructor() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", UTIL,
                "a/Use.java", """
                        package a;
                        public class Use {
                          static class Sub extends Svc { Sub() { super("n"); } }
                          void run() { new Svc("n"); }
                          void ref() { java.util.function.Function<String, Svc> f = Svc::new; }
                          void anonymous() { new Svc("n") {}; }
                        }
                        """,
                "a/Svc.java", "package a; public class Svc { private int x = Util.helper(); Svc(int a) {} }");
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java", """
                package a;
                public class Svc {
                  private int x = Util.helper();
                  Svc(int a) {}
                  Svc(String s) {}
                }
                """));

        assertEdges(ran,
                "a.Use$Sub#<init>() -> a.Svc#<init>(java.lang.String)",
                "a.Use#run() -> a.Svc#<init>(java.lang.String)",
                "a.Use#ref() -> a.Svc#<init>(java.lang.String)",
                "a.Use#anonymous() -> a.Svc#<init>(java.lang.String)",
                "a.Svc#<init>(int) -> a.Util#helper()",
                "a.Svc#<init>(java.lang.String) -> a.Util#helper()");
    }

    @Test
    @DisplayName("this(...) で移る .class の constructor からも初期化子の呼び出し先につながり、static の初期化子の呼び出し先にはつながらない")
    void linksDelegatingConstructorButNotStaticInitializer() throws Exception {
        String source = """
                package a;
                public class Svc {
                  static int s = Util.statics();
                  private int x = Util.helper();
                  Svc(int a) {}
                }
                """;
        Map<String, String> sources = Map.of(
                "a/Util.java",
                "package a; public class Util { static int helper() { return 1; } static int statics() { return 2; } }",
                "a/Use.java", """
                        package a;
                        public class Use {
                          void delegating() { new Svc("s"); }
                          void running() { new Svc(1L); }
                        }
                        """,
                "a/Svc.java", source);
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java", source.replace("Svc(int a) {}", """
                Svc(int a) {}
                  Svc(String s) { this(1); }
                  Svc(long a) {}
                """)));

        assertEdges(ran,
                "a.Use#delegating() -> a.Svc#<init>(java.lang.String)",
                "a.Use#running() -> a.Svc#<init>(long)",
                "a.Svc#<clinit>() -> a.Util#statics()",
                "a.Svc#<init>(int) -> a.Util#helper()",
                "a.Svc#<init>(java.lang.String) -> a.Util#helper()",
                "a.Svc#<init>(long) -> a.Util#helper()");
    }

    @Test
    @DisplayName("初期化子の dispatch の候補、lambda の中の呼び出し、走査の後に足す <init>() への線も、.class の constructor から出る")
    void linksEveryKindOfInitializerCall() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Face.java", "package a; public interface Face { void call(); }",
                "a/Impl.java", "package a; public class Impl implements Face { public void call() {} }",
                "a/Made.java", "package a; public class Made { int x = Util.helper(); Made(int a) {} }",
                "a/Lazy.java", "package a; public class Lazy { int x = Util.helper(); }",
                "a/Util.java", UTIL,
                "a/Use.java", "package a; public class Use { void run() { new Svc(\"s\"); } }",
                "a/Svc.java", """
                        package a;
                        public class Svc {
                          Face face = new Impl();
                          { face.call(); }
                          Runnable r = () -> Util.helper();
                          Object made = new Made(1);
                          Object lazy = new Lazy();
                          Object anonymous = new Object() { int y = Util.helper(); };
                          Object sub = new Made(2) { int y = Util.helper(); };
                          Svc() {}
                        }
                        """);
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java",
                sources.get("a/Svc.java").replace("Svc() {}", "Svc() {}\n  Svc(String s) {}")));

        List<String> fromSource = calls(ran, "a.Svc#<init>()");
        assertAll(
                () -> assertEquals(fromSource, calls(ran, "a.Svc#<init>(java.lang.String)"),
                        () -> ran.records().toString()),
                () -> assertTrue(fromSource.stream().anyMatch(c -> c.startsWith("a.Impl#call() ")),
                        () -> ran.records().toString()),
                () -> assertTrue(fromSource.stream().anyMatch(c -> c.startsWith("a.Util#helper() ") && c.contains("viaLambda=true")),
                        () -> ran.records().toString()),
                () -> assertTrue(fromSource.stream().anyMatch(c -> c.startsWith("a.Svc$1#<init>() ")),
                        () -> ran.records().toString()),
                () -> assertTrue(fromSource.stream().anyMatch(c -> c.startsWith("a.Svc$2#<init>() ")),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("使う側の file が宣言の file より前でも後でも、同じ線が出る")
    void linksSameEdgesRegardlessOfFileOrder() throws Exception {
        String svc = "package a; public class Svc { private int x = Util.helper(); Svc() {} }";
        for (String user : List.of("Aaa", "Zzz")) {
            Path directory = temp.resolve(user);
            Map<String, String> sources = Map.of(
                    "a/Util.java", UTIL,
                    "a/" + user + ".java", "package a; public class " + user + " { void run() { new Svc(1); } }",
                    "a/Svc.java", svc);
            AnalysisTestSupport.Ran ran = analyze(directory, sources,
                    Map.of("a/Svc.java", svc.replace("Svc() {}", "Svc() {} Svc(int a) {}")));

            assertEdges(ran,
                    "a." + user + "#run() -> a.Svc#<init>(int)",
                    "a.Svc#<init>() -> a.Util#helper()",
                    "a.Svc#<init>(int) -> a.Util#helper()");
        }
    }

    @Test
    @DisplayName("内部クラスの .class にだけある constructor からも、初期化子の呼び出し先につながる")
    void linksClassOnlyConstructorOfInnerClass() throws Exception {
        String source = """
                package a;
                public class Outer {
                  class Inner { int x = Util.helper(); Inner() {} }
                  void run() { new Inner("s"); }
                }
                """;
        AnalysisTestSupport.Ran ran = analyze(
                Map.of("a/Util.java", UTIL, "a/Outer.java", source),
                Map.of("a/Outer.java", source.replace("Inner() {}", "Inner() {} Inner(String s) {}")));

        assertEdges(ran,
                "a.Outer#run() -> a.Outer$Inner#<init>(java.lang.String)",
                "a.Outer$Inner#<init>() -> a.Util#helper()",
                "a.Outer$Inner#<init>(java.lang.String) -> a.Util#helper()");
    }

    @Test
    @DisplayName("初期化子の中にソースの constructor を持つローカルクラスがあっても、その後の初期化子の呼び出しは .class の constructor からも出る")
    void keepsCollectingAfterNestedInitializer() throws Exception {
        String source = """
                package a;
                public class Svc {
                  {
                    class Local {
                      int y = Util.helper();
                      Local() {}
                    }
                    new Local();
                    Util.helper();
                  }
                  int x = Util.helper();
                  Svc() {}
                }
                """;
        AnalysisTestSupport.Ran ran = analyze(
                Map.of("a/Util.java", UTIL, "a/Use.java",
                        "package a; public class Use { void run() { new Svc(\"s\"); } }", "a/Svc.java", source),
                Map.of("a/Svc.java", source.replace("Svc() {}", "Svc() {}\n  Svc(String s) {}")));

        List<String> fromSource = calls(ran, "a.Svc#<init>()");
        assertAll(
                () -> assertEquals(3, fromSource.size(), () -> ran.records().toString()),
                () -> assertEquals(fromSource, calls(ran, "a.Svc#<init>(java.lang.String)"),
                        () -> ran.records().toString()));
    }

    @Test
    @DisplayName("内部クラスの .class にだけある constructor は、引数の先頭が外側のクラスの型でも、単純名に $ があっても、初期化子の呼び出し先につながる")
    void linksClassOnlyConstructorOfInnerClassWithAmbiguousParameters() throws Exception {
        String source = """
                package a;
                public class O {
                  class I { int x = Util.helper(); I(int a) {} }
                  class J { int x = Util.helper(); J(int a) {} }
                  class I$X { int x = Util.helper(); I$X(int a) {} }
                  class G { private O parent; int x = Util.helper(); G() { this(null); } }
                  void run() {
                    new I(this, "s");
                    new I("s");
                    new J("s");
                    new J(this, "s");
                    new I$X("s");
                    new G(this);
                  }
                }
                """;
        AnalysisTestSupport.Ran ran = analyze(
                Map.of("a/Util.java", UTIL, "a/O.java", source),
                Map.of("a/O.java", source
                        .replace("I(int a) {}", "I(int a) {} I(String s) { this(1); } I(O o, String s) {}")
                        .replace("J(int a) {}", "J(int a) {} J(String s) {} J(O o, String s) { this(1); }")
                        .replace("I$X(int a) {}", "I$X(int a) {} I$X(String s) {}")
                        // constraint: 全引数の constructor を生成する形と同じ constructor を、ソースに書いて作る。
                        .replace("G() { this(null); }",
                                "G() { this(null); } G(O parent) { this.parent = parent; }")));

        assertEdges(ran,
                "a.O#run() -> a.O$I#<init>(a.O,java.lang.String)",
                "a.O#run() -> a.O$I#<init>(java.lang.String)",
                "a.O#run() -> a.O$J#<init>(java.lang.String)",
                "a.O#run() -> a.O$J#<init>(a.O,java.lang.String)",
                "a.O#run() -> a.O$I$X#<init>(java.lang.String)",
                "a.O#run() -> a.O$G#<init>(a.O)",
                "a.O$G#<init>() -> a.O$G#<init>(a.O)",
                "a.O$I#<init>(int) -> a.Util#helper()",
                "a.O$I#<init>(a.O,java.lang.String) -> a.Util#helper()",
                "a.O$I#<init>(java.lang.String) -> a.Util#helper()",
                "a.O$J#<init>(int) -> a.Util#helper()",
                "a.O$J#<init>(java.lang.String) -> a.Util#helper()",
                "a.O$J#<init>(a.O,java.lang.String) -> a.Util#helper()",
                "a.O$I$X#<init>(int) -> a.Util#helper()",
                "a.O$I$X#<init>(java.lang.String) -> a.Util#helper()",
                "a.O$G#<init>(a.O) -> a.Util#helper()",
                "a.O$G#<init>() -> a.Util#helper()");
    }

    @Test
    @DisplayName("同じ行の同じ呼び出しと、初期化子が自分のクラスの .class の constructor を呼ぶ線も、同じ本数で出る")
    void copiesRepeatedCallsAndSelfConstruction() throws Exception {
        String source = """
                package a;
                public class Svc {
                  int x = Util.helper() + Util.helper();
                  Object again = new Svc("s");
                  Svc() {}
                }
                """;
        AnalysisTestSupport.Ran ran = analyze(
                Map.of("a/Util.java", UTIL, "a/Svc.java", source),
                Map.of("a/Svc.java", source.replace("Svc() {}", "Svc() {}\n  Svc(String s) {}")));

        assertEdges(ran,
                "a.Svc#<init>() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Util#helper()",
                "a.Svc#<init>() -> a.Svc#<init>(java.lang.String)",
                "a.Svc#<init>(java.lang.String) -> a.Util#helper()",
                "a.Svc#<init>(java.lang.String) -> a.Util#helper()",
                "a.Svc#<init>(java.lang.String) -> a.Svc#<init>(java.lang.String)");
    }

    @Test
    @DisplayName("引数なしと引数ありの constructor が .class にだけあるとき、引数ありの new は両方につながり、引数なしの new の線は 1 本になる")
    void linksBothConstructorsOfGeneratedPair() throws Exception {
        Map<String, String> sources = Map.of(
                "a/Util.java", UTIL,
                "a/Use.java", """
                        package a;
                        public class Use { void none() { new Svc(); } void all() { new Svc("n", 1); } }
                        """,
                "a/Svc.java", "package a; public class Svc { private int x = Util.helper(); }");
        AnalysisTestSupport.Ran ran = analyze(sources, Map.of("a/Svc.java", """
                package a;
                public class Svc {
                  private int x = Util.helper();
                  public Svc() {}
                  public Svc(String n, int a) {}
                }
                """));

        assertEdges(ran,
                "a.Use#none() -> a.Svc#<init>()",
                "a.Use#all() -> a.Svc#<init>(java.lang.String,int)",
                "a.Use#all() -> a.Svc#<init>()",
                "a.Svc#<init>() -> a.Util#helper()");
        assertEquals(1, ran.byType("callEdge").stream()
                .filter(e -> edgeText(e).equals("a.Use#none() -> a.Svc#<init>()"))
                .count());
    }

    @Test
    @DisplayName("ソースに constructor を書いたクラスは、線が増えない")
    void sourceConstructorAddsNoEdge() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(Map.of("a/Util.java", UTIL, "a/Use.java", """
                package a;
                public class Use { void run() { new Svc("n"); } }
                """, "a/Svc.java", """
                package a;
                public class Svc { private int x = Util.helper(); Svc(String n) {} }
                """));

        assertEdges(ran,
                "a.Use#run() -> a.Svc#<init>(java.lang.String)",
                "a.Svc#<init>(java.lang.String) -> a.Util#helper()");
    }

    @Test
    @DisplayName("ソースにも .class にも引数のある constructor が無いクラスは、初期化子の呼び出し元が <init>() のままになる")
    void classWithoutParameterizedConstructorKeepsDefaultConstructor() throws Exception {
        AnalysisTestSupport.Ran ran = analyze(Map.of("a/Util.java", UTIL, "a/Use.java", """
                package a;
                public class Use { void run() { new Svc(); } }
                """, "a/Svc.java", "package a; public class Svc { private int x = Util.helper(); }"));

        assertEdges(ran,
                "a.Use#run() -> a.Svc#<init>()",
                "a.Svc#<init>() -> a.Util#helper()");
    }

    @Test
    @DisplayName("親の constructor が解決できない匿名クラスは、通常の設定では失敗し、不完全な解析を許すと線がつながる")
    void linksAnonymousClassWithUnresolvedSuperConstructor() throws Exception {
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "a/T.java", """
                package a;
                public class T {
                  static class Base {}
                  static int helper() { return 1; }
                  void run() { new Base("x") { int x = helper(); }; }
                }
                """);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());

        AnalysisTestSupport.Ran strict = AnalysisTestSupport.run(workspace, metadata);
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran lenient = AnalysisTestSupport.run(workspace, metadata);

        assertAll(
                () -> assertEquals(1, strict.exitCode(), () -> strict.records().toString()),
                () -> assertEquals(0, lenient.exitCode(), () -> lenient.records().toString()),
                () -> assertFalse(lenient.byType("diagnostic").isEmpty()),
                () -> assertEdges(lenient, "a.T#run() -> a.T$1#<init>()", "a.T$1#<init>() -> a.T#helper()"));
    }

    @Test
    @DisplayName("親のクラスが見つからない匿名クラスは、初期化子の呼び出しも解決できないので、線が出ない")
    void anonymousClassWithMissingSuperclassHasNoEdge() throws Exception {
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "a/Util.java", UTIL);
        AnalysisTestSupport.writeSource(workspace, "a/Use.java", """
                package a;
                public class Use { void run() { new g.Gone() { int x = Util.helper(); }; } }
                """);
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());

        AnalysisTestSupport.Ran strict = AnalysisTestSupport.run(workspace, metadata);
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran lenient = AnalysisTestSupport.run(workspace, metadata);

        assertAll(
                () -> assertEquals(1, strict.exitCode(), () -> strict.records().toString()),
                () -> assertEquals(0, lenient.exitCode(), () -> lenient.records().toString()),
                () -> assertEquals(Set.of(), edges(lenient)));
    }

    @Test
    @DisplayName("entrypoint からの到達の解析でも、足した線と初期化子の呼び出し先を出力する")
    void reachableModeFollowsAddedEdge() throws Exception {
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "a/T.java", """
                package a;
                public class T {
                  static int helper() { return 1; }
                  void run() { new Object() { int x = helper(); }; }
                  void other() { helper(); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null,
                List.of(Map.of("qualifiedName", "a.T.run")), "reachableFromEntrypoints");

        assertEdges(ran, "a.T#run() -> a.T$1#<init>()", "a.T$1#<init>() -> a.T#helper()");
    }

    private AnalysisTestSupport.Ran analyze(Map<String, String> sources) throws Exception {
        return analyze(sources, Map.of());
    }

    /** {@code overrides} で差し替えた source を compile した classes と、{@code sources} の workspace を解析する。 */
    private AnalysisTestSupport.Ran analyze(Map<String, String> sources, Map<String, String> overrides)
            throws Exception {
        return analyze(temp, sources, overrides);
    }

    private static AnalysisTestSupport.Ran analyze(
            Path directory, Map<String, String> sources, Map<String, String> overrides) throws Exception {
        Path workspace = directory.resolve("workspace");
        for (Map.Entry<String, String> source : sources.entrySet()) {
            AnalysisTestSupport.writeSource(workspace, source.getKey(), source.getValue());
        }
        Map<String, String> compiled = new LinkedHashMap<>(sources);
        compiled.putAll(overrides);
        Path classes = directory.resolve("classes");
        AnalysisTestSupport.compileFixture(
                directory.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), compiled);
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        return ran;
    }

    private static void assertEdges(AnalysisTestSupport.Ran ran, String... expected) {
        assertEquals(
                Stream.of(expected).sorted().toList(),
                ran.byType("callEdge").stream().map(InitializerRunEdgeTest::edgeText).sorted().toList(),
                () -> ran.records().toString());
    }

    /** {@code caller} から出る線を、呼び出し先と metadata の文字列にして並べる。 */
    private static List<String> calls(AnalysisTestSupport.Ran ran, String caller) {
        return ran.byType("callEdge").stream()
                .filter(edge -> edgeText(edge).startsWith(caller + " -> "))
                .map(edge -> edgeText(edge).substring(caller.length() + 4) + " " + AnalysisTestSupport.metadataOf(edge))
                .sorted()
                .toList();
    }

    private static Set<String> edges(AnalysisTestSupport.Ran ran) {
        Set<String> result = new TreeSet<>();
        ran.byType("callEdge").forEach(edge -> result.add(edgeText(edge)));
        return result;
    }

    private static String edgeText(Map<String, Object> edge) {
        return (edge.get("callerMethodId") + " -> " + edge.get("calleeMethodId")).replace("java:", "");
    }

    private static Map<String, Object> edgeMetadata(AnalysisTestSupport.Ran ran, String text) {
        return ran.byType("callEdge").stream()
                .filter(edge -> edgeText(edge).equals(text))
                .findFirst()
                .map(AnalysisTestSupport::metadataOf)
                .orElseThrow(() -> new AssertionError("edge not found: " + text + " in " + ran.records()));
    }
}
