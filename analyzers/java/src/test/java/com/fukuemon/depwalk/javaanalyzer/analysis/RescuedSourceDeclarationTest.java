package com.fukuemon.depwalk.javaanalyzer.analysis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ソースに宣言があるメソッドへの bytecode の救済")
class RescuedSourceDeclarationTest {

    @TempDir
    Path workspace;

    @TempDir
    Path build;

    @TempDir
    Path classes;

    @Test
    @DisplayName("呼び出しが宣言より前にあるとき、node は宣言の行を持ち、edge は通常の dispatch を持つ")
    void callBeforeDeclarationBindsToSourceDeclaration() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    void run() { helper(Missing.value()); }
                    void helper(Object value) {}
                }
                """);

        String callee = "java:com.example.Caller#helper(java.lang.Object)";
        assertSourceNode(ran, callee, 4);
        assertEquals(Map.of("dispatch", "virtual"), edge(ran, callee).get("metadata"));
    }

    @Test
    @DisplayName("呼び出しが宣言より後にあるときも、edge は通常の dispatch を持つ")
    void callAfterDeclarationGetsOrdinaryEdge() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    static void helper(Object value) {}
                    void run() { helper(Missing.value()); }
                }
                """);

        String callee = "java:com.example.Caller#helper(java.lang.Object)";
        assertSourceNode(ran, callee, 3);
        assertEquals(Map.of("dispatch", "static"), edge(ran, callee).get("metadata"));
    }

    @Test
    @DisplayName("同じ名前で引数の数が違うメソッドがあるとき、引数の型まで一致する宣言に結び付く")
    void overloadBindsToDeclarationWithSameParameterTypes() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    void run() { helper(Missing.value(), 1); }
                    void helper(Object value) {}
                    void helper(String value, int count) {}
                }
                """);

        String callee = "java:com.example.Caller#helper(java.lang.String,int)";
        assertSourceNode(ran, callee, 5);
        assertEquals(List.of(callee), callees(ran));
    }

    @Test
    @DisplayName("同じ名前で引数の数が同じメソッドがあるとき、どの宣言にも線を出さず、未解決の診断になる")
    void overloadWithSameArityIsNotRescued() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    void run() { helper(Missing.value()); }
                    void helper(Object value) {}
                    void helper(String value) {}
                }
                """);

        assertEquals(List.of(), callees(ran));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(diagnostic ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(diagnostic.get("code"))),
                () -> ran.records().toString());
    }

    @Test
    @DisplayName("引数が配列、可変長、型変数、入れ子の型のとき、ソースの宣言に結び付く")
    void parameterTypeShapesBindToSourceDeclaration() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    static class Item {}
                    void run() {
                        array(Missing.value(), new int[0][0]);
                        varargs(Missing.value(), new String[0]);
                        generic(Missing.value(), 1);
                        nested(Missing.value(), new Item[0]);
                    }
                    void array(Object a, int[][] b) {}
                    void varargs(Object a, String... b) {}
                    <T extends Number> void generic(Object a, T b) {}
                    void nested(Object a, Item[] b) {}
                }
                """);

        Map<String, Integer> expected = Map.of(
                "java:com.example.Caller#array(java.lang.Object,int[][])", 10,
                "java:com.example.Caller#varargs(java.lang.Object,java.lang.String[])", 11,
                "java:com.example.Caller#generic(java.lang.Object,java.lang.Number)", 12,
                "java:com.example.Caller#nested(java.lang.Object,com.example.Caller$Item[])", 13);
        expected.forEach((callee, line) -> {
            assertSourceNode(ran, callee, line);
            assertEquals(Map.of("dispatch", "virtual"), edge(ran, callee).get("metadata"), callee);
        });
        for (Map<String, Object> node : ran.byType("methodSymbol")) {
            assertEquals(null, AnalysisTestSupport.metadataOf(node).get("declarationOrigin"), node.toString());
        }
    }

    @Test
    @DisplayName("interface のメソッドに結び付くとき、実装の候補の edge も出る")
    void interfaceMethodGetsDispatchCandidates() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    interface Port { void send(Object value); }
                    static class Adapter implements Port {
                        public void send(Object value) {}
                    }
                    void run(Port port) { port.send(Missing.value()); }
                }
                """);

        String declared = "java:com.example.Caller$Port#send(java.lang.Object)";
        assertSourceNode(ran, declared, 3);
        assertEquals(Map.of("dispatch", "interface"), edge(ran, declared).get("metadata"));
        assertEquals(
                Map.of("resolution", "unique", "provenance", List.of("sootup")),
                edge(ran, "java:com.example.Caller$Adapter#send(java.lang.Object)").get("metadata"));
    }

    @Test
    @DisplayName("ソースに宣言が無いメソッドと暗黙の constructor は、project-bytecode のまま変わらない")
    void membersWithoutSourceDeclarationStayBytecodeOnly() throws Exception {
        String source = """
                package com.example;
                public class Caller {
                    enum Color { RED }
                    record Point(Object x) {}
                    void run() {
                        Color.valueOf(Missing.value());
                        new Point(Missing.value());
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = run(source);

        for (String callee : List.of(
                "java:com.example.Caller$Color#valueOf(java.lang.String)",
                "java:com.example.Caller$Point#<init>(java.lang.Object)")) {
            assertEquals(Map.of("calleeOrigin", "project-bytecode-member"), edge(ran, callee).get("metadata"));
            assertEquals("project-bytecode",
                    AnalysisTestSupport.metadataOf(node(ran, callee)).get("declarationOrigin"), callee);
            assertEquals(null, node(ran, callee).get("sourceLocation"), callee);
        }
    }

    @Test
    @DisplayName("new、this()、super() が明示の constructor に救済されるとき、ソースの宣言の node になる")
    void constructorCallsBindToSourceDeclaration() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                public class Caller {
                    static class Base {
                        Base(Object value) {}
                    }
                    static class Child extends Base {
                        Child() { this(Missing.value()); }
                        Child(Object a) { this(Missing.value(), 1); }
                        Child(Object a, int b) { super(Missing.value()); }
                    }
                    void run() { new Target(Missing.value()); }
                    static class Target {
                        Target(Object value) {}
                    }
                }
                """);

        Map<String, Integer> expected = Map.of(
                "java:com.example.Caller$Child#<init>(java.lang.Object)", 8,
                "java:com.example.Caller$Child#<init>(java.lang.Object,int)", 9,
                "java:com.example.Caller$Base#<init>(java.lang.Object)", 4,
                "java:com.example.Caller$Target#<init>(java.lang.Object)", 13);
        expected.forEach((callee, line) -> {
            assertSourceNode(ran, callee, line);
            assertEquals(null, edge(ran, callee).get("metadata"), callee);
        });
    }

    @Test
    @DisplayName("Foo::new の参照先がソースに明示した constructor のとき、ソースの宣言の node になる")
    void constructorReferenceBindsToSourceDeclaration() throws Exception {
        AnalysisTestSupport.Ran ran = run("""
                package com.example;
                import java.util.function.Function;
                public class Caller {
                    void run() {
                        Object made = take(Target::new, Missing.value());
                    }
                    Object take(Function<Object, Target> factory, Object value) { return null; }
                    static class Target {
                        Target(Object value) {}
                    }
                }
                """);

        String callee = "java:com.example.Caller$Target#<init>(java.lang.Object)";
        assertSourceNode(ran, callee, 9);
        assertEquals(Map.of("viaMethodReference", true), edge(ran, callee).get("metadata"));
    }

    private AnalysisTestSupport.Ran run(String source) throws Exception {
        Path library = build.resolve("library");
        AnalysisTestSupport.compileFixture(
                build.resolve("library-source"), library, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/Missing.java",
                        "package com.example; public class Missing { public static String value() { return \"\"; } }"));
        AnalysisTestSupport.writeSource(workspace, "com/example/Caller.java", source);
        AnalysisTestSupport.compileFixture(
                build.resolve("source"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(library),
                Map.of("com/example/Caller.java", source));
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        return ran;
    }

    private static void assertSourceNode(AnalysisTestSupport.Ran ran, String methodId, int line) {
        Map<String, Object> node = node(ran, methodId);
        assertEquals(null, AnalysisTestSupport.metadataOf(node).get("declarationOrigin"), node.toString());
        Map<String, Object> location = AnalysisTestSupport.field(node, "sourceLocation");
        assertTrue(location != null && ((Number) location.get("startLine")).intValue() == line, node.toString());
    }

    private static Map<String, Object> node(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("methodSymbol").stream()
                .filter(node -> methodId.equals(node.get("methodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(methodId + " not found in " + ran.records()));
    }

    private static Map<String, Object> edge(AnalysisTestSupport.Ran ran, String callee) {
        return ran.byType("callEdge").stream()
                .filter(edge -> callee.equals(edge.get("calleeMethodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(callee + " not found in " + ran.records()));
    }

    private static List<Object> callees(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream().map(edge -> edge.get("calleeMethodId")).toList();
    }
}
