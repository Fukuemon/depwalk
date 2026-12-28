package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("constructor の methodId の引数の表し方（匿名クラス、enum、内部クラス、ローカルクラス、record）")
class ConstructorParameterRepresentationTest {

    private static final String ANONYMOUS_PATH = "example/Forms.java";

    private static final String ANONYMOUS_SOURCE = """
            package example;

            public class Forms {
                static int helper() { return 1; }

                static class Base {
                    Base(int a, String b) {}
                    Base() {}
                }

                class Inner {
                    Inner() {}
                    Inner(int a) {}
                }

                void instanceMethod() {
                    new Object() {
                        final int x = helper();
                    };
                }

                static void staticMethod() {
                    new Object() {
                        final int x = helper();
                    };
                }

                void superArgs() {
                    new Base(1, "a") {
                        final int x = helper();
                    };
                }

                static void superArgsStatic() {
                    new Base(1, "a") {
                        final int x = helper();
                    };
                }

                void capture(int k, long m) {
                    new Object() {
                        final long x = helper() + k + m;
                    };
                }

                void captureWithSuperArgs(int k) {
                    new Base(1, "a") {
                        final int x = helper() + k;
                    };
                }

                void iface() {
                    new Runnable() {
                        final int x = helper();
                        public void run() {}
                    };
                }

                enum Color {
                    RED {
                        final int x = helper();
                    }
                }

                static void qualified(Forms outer) {
                    outer.new Inner() {
                        final int x = helper();
                    };
                }

                static void qualifiedArgs(Forms outer) {
                    outer.new Inner(1) {
                        final int x = helper();
                    };
                }

                void unqualifiedInnerSuper() {
                    new Inner() {
                        final int x = helper();
                    };
                }
            }
            """;

    private static final Set<String> ANONYMOUS_INITIALIZERS = Set.of(
            "java:example.Forms$1#<init>()",
            "java:example.Forms$2#<init>()",
            "java:example.Forms$3#<init>()",
            "java:example.Forms$4#<init>()",
            "java:example.Forms$5#<init>()",
            "java:example.Forms$6#<init>()",
            "java:example.Forms$7#<init>()",
            "java:example.Forms$Color$1#<init>()",
            "java:example.Forms$8#<init>()",
            "java:example.Forms$9#<init>()",
            "java:example.Forms$10#<init>()");

    private static final Set<String> ANONYMOUS_DECLARED = Set.of(
            "java:example.Forms$Base#<init>(int,java.lang.String)",
            "java:example.Forms$Base#<init>()",
            "java:example.Forms$Inner#<init>()",
            "java:example.Forms$Inner#<init>(int)");

    private static final String NAMED_PATH = "example/Plain.java";

    private static final String NAMED_SOURCE = """
            package example;

            public class Plain {
                static int helper() { return 1; }

                class Member {
                    final int x = helper();
                }

                static class Nested {
                    final int x = helper();
                }

                enum Simple {
                    A;
                    final int x = helper();
                }

                record Rec(int a) {
                    Rec {
                        helper();
                    }
                }

                record Bare(int a, String b) {}

                class ExplicitInner {
                    final int x = helper();
                    ExplicitInner(int a) {}
                }

                enum ExplicitEnum {
                    A(1);
                    final int x = helper();
                    ExplicitEnum(int a) {}
                }

                void locals(int k) {
                    class Local {
                        final int x = helper();
                    }
                    class Capturing {
                        final int x = helper() + k;
                    }
                    class ExplicitCapturing {
                        final int x = helper();
                        ExplicitCapturing(int a) {
                            System.out.println(k);
                        }
                    }
                    new Local();
                    new Capturing();
                    new ExplicitCapturing(1);
                    new Member();
                    new Nested();
                    new ExplicitInner(1);
                    new Bare(1, "a");
                }

                static void staticLocals(int k) {
                    class SLocal {
                        final int x = helper();
                    }
                    class SCapturing {
                        final int x = helper() + k;
                    }
                    new SLocal();
                    new SCapturing();
                }
            }
            """;

    private static final Set<String> NAMED_INITIALIZERS = Set.of(
            "java:example.Plain$Member#<init>()",
            "java:example.Plain$Nested#<init>()",
            "java:example.Plain$Simple#<init>()",
            "java:example.Plain$Rec#<init>(int)",
            "java:example.Plain$ExplicitInner#<init>(int)",
            "java:example.Plain$ExplicitEnum#<init>(int)",
            "java:example.Plain$1Local#<init>()",
            "java:example.Plain$1Capturing#<init>()",
            "java:example.Plain$1ExplicitCapturing#<init>(int)",
            "java:example.Plain$1SLocal#<init>()",
            "java:example.Plain$1SCapturing#<init>()");

    /** field を書けない record は初期化子の呼び出しを持たないため、生成の呼び出し先としてだけ現れる。 */
    private static final Set<String> NAMED_DECLARED = Set.of(
            "java:example.Plain$Bare#<init>(int,java.lang.String)");

    @TempDir
    Path temp;

    @Test
    @DisplayName("匿名クラスと enum の定数の本体の初期化子は、親の引数や捕捉した変数によらず引数なしの constructor になる")
    void anonymousClassInitializersUseNoArgumentConstructor() throws Exception {
        assertRepresentation(true, ANONYMOUS_PATH, ANONYMOUS_SOURCE, ANONYMOUS_INITIALIZERS, ANONYMOUS_DECLARED);
    }

    @Test
    @DisplayName("class file が無いとき、匿名クラスと enum の定数の本体の constructor は class file があるときと同じになる")
    void anonymousClassConstructorsAreTheSameWithoutClassFiles() throws Exception {
        assertRepresentation(false, ANONYMOUS_PATH, ANONYMOUS_SOURCE, ANONYMOUS_INITIALIZERS, ANONYMOUS_DECLARED);
    }

    @Test
    @DisplayName("内部クラス、enum、ローカルクラス、record の constructor は、ソースに書いた引数か record の成分になる")
    void namedTypeConstructorsUseSourceParameters() throws Exception {
        assertRepresentation(true, NAMED_PATH, NAMED_SOURCE, NAMED_INITIALIZERS, NAMED_DECLARED);
    }

    @Test
    @DisplayName("class file が無いとき、内部クラス、enum、ローカルクラス、record の constructor は class file があるときと同じになる")
    void namedTypeConstructorsAreTheSameWithoutClassFiles() throws Exception {
        assertRepresentation(false, NAMED_PATH, NAMED_SOURCE, NAMED_INITIALIZERS, NAMED_DECLARED);
    }

    @Test
    @DisplayName("class file にだけある constructor は、class file があるときは外側のインスタンスを除く引数になり、無いときは未解決になる")
    void bytecodeOnlyConstructorsUseClassFileParametersWithoutOuterInstance() throws Exception {
        String callers = """
                    void run() {
                        new Top("a");
                        new Nested("a");
                        new Inner("a");
                    }
                }
                """;
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, "example/Outer.java", """
                package example;

                public class Outer {
                    static class Nested {}
                    class Inner {}
                """ + callers);
        AnalysisTestSupport.writeSource(workspace, "example/Top.java", """
                package example;

                public class Top {}
                """);
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), Map.of(
                        "example/Outer.java", """
                                package example;

                                public class Outer {
                                    static class Nested { Nested(String s) {} }
                                    class Inner { Inner(String s) {} }
                                """ + callers,
                        "example/Top.java", """
                                package example;

                                public class Top { public Top(String s) {} }
                                """));

        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.records() + ran.stderr());
        Set<String> callees = ran.byType("callEdge").stream()
                .map(edge -> (String) edge.get("calleeMethodId"))
                .collect(Collectors.toSet());
        assertEquals(Set.of(
                "java:example.Top#<init>(java.lang.String)",
                "java:example.Outer$Nested#<init>(java.lang.String)",
                "java:example.Outer$Inner#<init>(java.lang.String)"), callees, () -> ran.records().toString());

        // 補う元の class file が無ければ、別の引数の methodId を出さず、未解決になる。
        AnalysisTestSupport.Ran sourceOnly =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());
        assertEquals(List.of("JAVA_INCOMPLETE_ANALYSIS"), sourceOnly.byType("error").stream()
                .map(error -> (String) error.get("code"))
                .toList(), () -> sourceOnly.records().toString());
        assertTrue(sourceOnly.byType("methodSymbol").stream()
                        .noneMatch(node -> "constructor".equals(node.get("symbolKind"))),
                () -> sourceOnly.records().toString());
    }

    /**
     * 初期化子にある {@code helper()} の呼び出し元と、constructor の node の全体を確かめる。
     * 匿名クラスを生成する側の線は見ない。
     */
    private void assertRepresentation(
            boolean withClassFiles,
            String path,
            String source,
            Set<String> initializers,
            Set<String> declared) throws Exception {
        Path workspace = temp.resolve("workspace");
        AnalysisTestSupport.writeSource(workspace, path, source);
        Map<String, Object> metadata = AnalysisTestSupport.classpathMetadata();
        if (withClassFiles) {
            Path classes = temp.resolve("classes");
            AnalysisTestSupport.compileFixture(temp.resolve("build"), classes,
                    AnalysisTestSupport.FIXTURE_RELEASE, List.of(), Map.of(path, source));
            assertTrue(Files.exists(classes.resolve(path.replace(".java", ".class"))));
            metadata = AnalysisTestSupport.classesDirMetadata(classes);
        }

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), () -> ran.records() + ran.stderr());
        // class file を読めたかを確かめる。読めていないと、2 つの状態を比べたことにならない。
        assertEquals(!withClassFiles, ran.byType("diagnostic").stream()
                        .anyMatch(d -> "JAVA_SOOTUP_UNAVAILABLE".equals(d.get("code"))),
                () -> ran.byType("diagnostic").toString());
        Set<String> helperCallers = ran.byType("callEdge").stream()
                .filter(edge -> String.valueOf(edge.get("calleeMethodId")).endsWith("#helper()"))
                .map(edge -> (String) edge.get("callerMethodId"))
                .collect(Collectors.toSet());
        assertEquals(initializers, helperCallers);
        Set<String> constructors = ran.byType("methodSymbol").stream()
                .filter(node -> "constructor".equals(node.get("symbolKind")))
                .map(node -> (String) node.get("methodId"))
                .collect(Collectors.toSet());
        Set<String> expected = new HashSet<>(initializers);
        expected.addAll(declared);
        assertEquals(expected, constructors);
    }
}
