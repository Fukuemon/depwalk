package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 同じ compilation unit の中の参照は TypeSolver を経由しないので、solver の側で member を合成しても
 * 救済できない。そのため AST へ member を注入して救済する。
 */
@DisplayName("同一 compilation unit 内の bytecode-only member 参照の解決")
class SameUnitBytecodeMemberTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("同一 unit 内から bytecode-only getter を呼ぶとき、chain 引数・暗黙 this・switch selector のどこでも呼び出し関係 (edge) になる")
    void sameUnitCallsToBytecodeOnlyGettersResolveEverywhere() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        write(workspace, "com/example/AssignType.java", """
                package com.example;
                public enum AssignType {
                    SPRAYING,
                    OTHER
                }
                """);
        // walk する source は getAssignDate を持たない (bytecode のみ)。
        // getAssignType は source にも宣言し、同名同 arity の source 宣言が
        // 注入より優先されること (dedup) をあわせて検証する。
        write(workspace, "com/example/Outer.java", """
                package com.example;
                public class Outer {
                    public static class Entry {
                        private java.time.LocalDate assignDate;
                        private AssignType assignType;

                        public AssignType getAssignType() { return assignType; }

                        public void viaChainArgument(StringBuilder message) {
                            message.append("x").append(this.getAssignDate()).append("y");
                        }

                        public void viaImplicitThis(StringBuilder message) {
                            message.append(getAssignDate());
                        }

                        public void viaSwitchSelector(StringBuilder message) {
                            switch (this.getAssignType()) {
                                case SPRAYING:
                                    message.append("z").append(this.getAssignDate());
                                    break;
                                default:
                                    break;
                            }
                        }
                    }
                }
                """);

        Path classes = Files.createDirectories(temp.resolve("classes"));
        compile("getter-compile-src", classes, Map.of(
                "com/example/AssignType.java", """
                        package com.example;
                        public enum AssignType {
                            SPRAYING,
                            OTHER
                        }
                        """,
                "com/example/Outer.java", """
                        package com.example;
                        public class Outer {
                            public static class Entry {
                                private java.time.LocalDate assignDate;
                                private AssignType assignType;

                                public java.time.LocalDate getAssignDate() { return assignDate; }
                                public AssignType getAssignType() { return assignType; }

                                public void viaChainArgument(StringBuilder message) { }
                                public void viaImplicitThis(StringBuilder message) { }
                                public void viaSwitchSelector(StringBuilder message) { }
                            }
                        }
                        """));

        AnalysisTestSupport.Ran ran = run(workspace, classes);

        assertEquals(0, ran.exitCode(), () -> "diagnostics: " + ran.byType("diagnostic")
                + "\nerrors: " + ran.byType("error") + "\nstderr: " + ran.stderr());
        assertTrue(ran.byType("diagnostic").isEmpty(),
                () -> "same-unit bytecode member calls must not leave diagnostics: " + ran.byType("diagnostic"));

        String getterId = "java:com.example.Outer$Entry#getAssignDate()";
        List<Map<String, Object>> getterEdges = ran.byType("callEdge").stream()
                .filter(edge -> getterId.equals(edge.get("calleeMethodId")))
                .toList();
        List<String> expectedCallers = List.of(
                "java:com.example.Outer$Entry#viaChainArgument(java.lang.StringBuilder)",
                "java:com.example.Outer$Entry#viaImplicitThis(java.lang.StringBuilder)",
                "java:com.example.Outer$Entry#viaSwitchSelector(java.lang.StringBuilder)");
        for (String caller : expectedCallers) {
            assertTrue(getterEdges.stream().anyMatch(edge -> caller.equals(edge.get("callerMethodId"))),
                    () -> "missing getter edge from " + caller + ": " + ran.byType("callEdge"));
        }
        for (Map<String, Object> edge : getterEdges) {
            Map<String, Object> edgeMetadata = AnalysisTestSupport.field(edge, "metadata");
            assertEquals("project-bytecode-member", edgeMetadata.get("calleeOrigin"), edgeMetadata.toString());
        }

        assertTrue(ran.byType("callEdge").stream().noneMatch(edge -> getterId.equals(edge.get("callerMethodId"))),
                () -> "injected member must not appear as a caller: " + ran.byType("callEdge"));

        // source の宣言が注入より優先されるので、switch selector の呼び出しは通常の edge になる。
        Map<String, Object> selectorEdge = ran.byType("callEdge").stream()
                .filter(edge -> "java:com.example.Outer$Entry#getAssignType()".equals(edge.get("calleeMethodId"))
                        && "java:com.example.Outer$Entry#viaSwitchSelector(java.lang.StringBuilder)"
                                .equals(edge.get("callerMethodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "switch selector edge missing: " + ran.byType("callEdge")));
        Map<String, Object> selectorMetadata = AnalysisTestSupport.field(selectorEdge, "metadata");
        assertNull(selectorMetadata == null ? null : selectorMetadata.get("calleeOrigin"),
                "source-declared getter must win over injection: " + selectorEdge);
        Map<String, Object> selectorNode = nodeOf(ran, "java:com.example.Outer$Entry#getAssignType()");
        assertNotNull(selectorNode.get("sourceLocation"),
                "source-declared getter must keep its source location: " + selectorNode);

        Map<String, Object> getterNode = nodeOf(ran, getterId);
        assertNull(getterNode.get("sourceLocation"), getterNode.toString());
        Map<String, Object> nodeMetadata = AnalysisTestSupport.field(getterNode, "metadata");
        assertEquals("project-bytecode", nodeMetadata.get("declarationOrigin"), nodeMetadata.toString());
        Map<String, Object> ownerLocation = AnalysisTestSupport.field(nodeMetadata, "ownerSourceLocation");
        assertNotNull(ownerLocation, nodeMetadata.toString());
        assertEquals("com/example/Outer.java", ownerLocation.get("path"), ownerLocation.toString());
    }

    @Test
    @DisplayName("enum の bytecode-only getter と生成 constructor を呼ぶとき、AST 注入で呼び出し関係 (edge) になる")
    void enumGetterAndGeneratedConstructorResolve() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("enum-workspace"));
        write(workspace, "com/example/SortColumn.java", """
                package com.example;
                public enum SortColumn {
                    NAME,
                    CODE;
                }
                """);
        write(workspace, "com/example/Holder.java", """
                package com.example;
                public class Holder {
                    private String name;
                    private String code;
                }
                """);
        write(workspace, "com/example/Caller.java", """
                package com.example;
                public class Caller {
                    public Holder use(StringBuilder message) {
                        message.append(SortColumn.NAME.getKey());
                        return new Holder("a", "b");
                    }
                }
                """);

        Path classes = Files.createDirectories(temp.resolve("enum-classes"));
        compile("enum-compile-src", classes, Map.of(
                "com/example/SortColumn.java", """
                        package com.example;
                        public enum SortColumn {
                            NAME,
                            CODE;
                            public String getKey() { return name(); }
                        }
                        """,
                "com/example/Holder.java", """
                        package com.example;
                        public class Holder {
                            private String name;
                            private String code;
                            public Holder(String name, String code) {
                                this.name = name;
                                this.code = code;
                            }
                        }
                        """,
                "com/example/Caller.java", """
                        package com.example;
                        public class Caller {
                            public Holder use(StringBuilder message) { return null; }
                        }
                        """));

        AnalysisTestSupport.Ran ran = run(workspace, classes);

        assertEquals(0, ran.exitCode(), () -> "diagnostics: " + ran.byType("diagnostic")
                + "\nerrors: " + ran.byType("error") + "\nstderr: " + ran.stderr());
        Map<String, Object> getterEdge = ran.byType("callEdge").stream()
                .filter(edge -> "java:com.example.SortColumn#getKey()".equals(edge.get("calleeMethodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("enum getter edge missing: " + ran.byType("callEdge")));
        Map<String, Object> getterMetadata = AnalysisTestSupport.field(getterEdge, "metadata");
        assertEquals("project-bytecode-member", getterMetadata.get("calleeOrigin"), getterMetadata.toString());
        Map<String, Object> ctorEdge = ran.byType("callEdge").stream()
                .filter(edge -> "java:com.example.Holder#<init>(java.lang.String,java.lang.String)"
                        .equals(edge.get("calleeMethodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "generated constructor edge missing: " + ran.byType("callEdge")));
        Map<String, Object> ctorMetadata = AnalysisTestSupport.field(ctorEdge, "metadata");
        assertEquals("project-bytecode-member", ctorMetadata.get("calleeOrigin"), ctorMetadata.toString());
    }

    @Test
    @DisplayName("暗黙 default constructor と内部 class constructor の呼び出しは、bytecode-only member として注入されず通常の呼び出し関係 (edge) のままになる")
    void implicitConstructorsAreNotInjectedAsBytecodeMembers() throws Exception {
        // javac の暗黙 default constructor と非 static 内部 class の constructor
        // (enclosing instance の引数で source と arity がずれる) は注入しない。
        Path workspace = Files.createDirectories(temp.resolve("implicit-workspace"));
        String source = """
                package com.example;
                public class Plain {
                    private String name;

                    public class Inner {
                    }

                    public Plain makePlain() {
                        return new Plain();
                    }

                    public Inner makeInner() {
                        return new Inner();
                    }
                }
                """;
        write(workspace, "com/example/Plain.java", source);
        Path classes = Files.createDirectories(temp.resolve("implicit-classes"));
        compile("implicit-compile-src", classes, Map.of("com/example/Plain.java", source));

        AnalysisTestSupport.Ran ran = run(workspace, classes);

        assertEquals(0, ran.exitCode(), () -> "diagnostics: " + ran.byType("diagnostic")
                + "\nerrors: " + ran.byType("error") + "\nstderr: " + ran.stderr());
        assertTrue(ran.byType("diagnostic").isEmpty(),
                () -> "implicit constructors must stay resolvable: " + ran.byType("diagnostic"));
        // 先に constructor edge の存在を固定する。存在検証なしで calleeOrigin 不在
        // だけを見ると、edge が 1 本も出ない退行でも成立してしまう。
        List<Map<String, Object>> ctorEdges = ran.byType("callEdge").stream()
                .filter(edge -> String.valueOf(edge.get("calleeMethodId")).contains("#<init>"))
                .toList();
        for (String callee : List.of(
                "java:com.example.Plain#<init>()", "java:com.example.Plain$Inner#<init>()")) {
            assertTrue(ctorEdges.stream().anyMatch(edge -> callee.equals(edge.get("calleeMethodId"))),
                    () -> "missing constructor edge to " + callee + ": " + ran.byType("callEdge"));
        }
        for (Map<String, Object> edge : ctorEdges) {
            Map<String, Object> metadata = AnalysisTestSupport.field(edge, "metadata");
            assertTrue(metadata == null || metadata.get("calleeOrigin") == null,
                    "implicit constructor must not be marked bytecode-only: " + edge);
        }
    }

    @Test
    @DisplayName("同名・同 arity の生成 member overload があるとき、javac が引数型で正しい overload を選び project-bytecode 契約で出力する")
    void ambiguousOverloadIsResolvedByJavacByArgumentType() throws Exception {
        // JavaParser の AST 注入は同名・同 arity overload を注入しないが、
        // javac のメモリ内スタブ注入は両 overload を注入して引数型で正しい呼び出し先を選ぶ。
        Path workspace = Files.createDirectories(temp.resolve("overload-workspace"));
        write(workspace, "com/example/Holder.java", """
                package com.example;
                public class Holder {
                    public void use(StringBuilder message) {
                        message.append(pick("x"));
                    }
                }
                """);
        Path classes = Files.createDirectories(temp.resolve("overload-classes"));
        compile("overload-compile-src", classes, Map.of("com/example/Holder.java", """
                package com.example;
                public class Holder {
                    public String pick(String value) { return value; }
                    public String pick(Object value) { return String.valueOf(value); }

                    public void use(StringBuilder message) { }
                }
                """));

        AnalysisTestSupport.Ran ran = run(workspace, classes);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        String expectedCallee = "java:com.example.Holder#pick(java.lang.String)";
        Map<String, Object> edge = ran.byType("callEdge").stream()
                .filter(e -> expectedCallee.equals(e.get("calleeMethodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected pick(String) edge: " + ran.byType("callEdge")));
        assertEquals("project-bytecode-member", AnalysisTestSupport.metadataOf(edge).get("calleeOrigin"));
        assertTrue(ran.byType("callEdge").stream()
                        .noneMatch(e -> "java:com.example.Holder#pick(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "must not bind to pick(Object): " + ran.byType("callEdge"));

        Map<String, Object> node = nodeOf(ran, expectedCallee);
        assertNull(node.get("sourceLocation"), node.toString());
        Map<String, Object> nodeMeta = AnalysisTestSupport.metadataOf(node);
        assertEquals("project-bytecode", nodeMeta.get("declarationOrigin"), nodeMeta.toString());
        Map<String, Object> ownerLoc = AnalysisTestSupport.field(nodeMeta, "ownerSourceLocation");
        assertNotNull(ownerLoc, nodeMeta.toString());
        assertEquals("com/example/Holder.java", ownerLoc.get("path"), ownerLoc.toString());

        // javac が利用できないときは既存の安全側フォールバックとして完全性 gate に残る。
        AnalysisTestSupport.Ran fallback = AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace,
                AnalysisTestSupport.classesDirMetadata(classes),
                (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("test unavailable"));
        assertEquals(1, fallback.exitCode(), fallback.stderr());
        assertTrue(fallback.byType("error").stream()
                        .anyMatch(error -> "JAVA_INCOMPLETE_ANALYSIS".equals(error.get("code"))),
                () -> "fallback without javac must still reach completeness gate: " + fallback.byType("error"));
    }

    private AnalysisTestSupport.Ran run(Path workspace, Path classes) throws Exception {
        return AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
    }

    private static Map<String, Object> nodeOf(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("methodSymbol").stream()
                .filter(node -> methodId.equals(node.get("methodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        methodId + " node missing: " + ran.byType("methodSymbol")));
    }

    private void compile(String buildDirName, Path classesDir, Map<String, String> sources) throws Exception {
        AnalysisTestSupport.compileFixture(
                temp.resolve(buildDirName), classesDir, AnalysisTestSupport.FIXTURE_RELEASE, List.of(), sources);
    }

    private void write(Path root, String relative, String source) throws Exception {
        AnalysisTestSupport.writeSource(root, relative, source);
    }
}
