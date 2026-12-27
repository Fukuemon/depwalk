package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("enum の定数の本体と匿名クラスの binary name")
class CompilerClassNameTest {

    private static final JavacCallIndex.Builder UNAVAILABLE =
            (ws, ctx, files, all, depRoots, outputs) -> JavacCallIndex.unavailable("test unavailable");

    private static final Path FIXTURE = Path.of("src/test/resources/fixtures/classnames");

    private static final String OPERATION = """
            package com.example;
            public enum Operation {
                PLUS {
                    int apply(int a) { return twice(a); }
                    private int twice(int a) { return a + a; }
                },
                MINUS {
                    int apply(int a) { return -a; }
                };
                abstract int apply(int a);
                static int use(Operation operation) { return operation.apply(1); }
            }
            """;

    @Test
    @DisplayName("class と method の組が、javac が生成する class file と一致する")
    void classAndMethodPairsMatchJavac(@TempDir Path build, @TempDir Path classes) throws Exception {
        String source = Files.readString(FIXTURE.resolve("com/example/Mix.java"));
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/Mix.java", source));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(FIXTURE, AnalysisTestSupport.classpathMetadata());

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.byType("diagnostic") + ran.byType("error"));
        assertEquals(declaredByJavac(classes), declaredByAnalyzer(ran));
    }

    @Test
    @DisplayName("定数の本体の中の呼び出しは、定数の本体の method を呼び出し元と呼び出し先にする")
    void callInsideConstantBodyBecomesAnEdge(@TempDir Path workspace, @TempDir Path build, @TempDir Path classes)
            throws Exception {
        AnalysisTestSupport.Ran ran = runOperation(workspace, build, classes);

        assertEdge(ran, "java:com.example.Operation$1#apply(int)", "java:com.example.Operation$1#twice(int)");
        Map<String, Object> callee = ran.byType("methodSymbol").stream()
                .filter(node -> "java:com.example.Operation$1#twice(int)".equals(node.get("methodId")))
                .findFirst()
                .orElseThrow();
        assertTrue(callee.get("sourceLocation") != null, callee.toString());
    }

    @Test
    @DisplayName("enum の method の呼び出しから、定数ごとの override への候補の edge が出る")
    void enumMethodCallHasCandidateEdgesToConstantOverrides(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runOperation(workspace, build, classes);

        String caller = "java:com.example.Operation#use(com.example.Operation)";
        assertEdge(ran, caller, "java:com.example.Operation#apply(int)");
        assertEdge(ran, caller, "java:com.example.Operation$1#apply(int)");
        assertEdge(ran, caller, "java:com.example.Operation$2#apply(int)");
    }

    @Test
    @DisplayName("compile 済みのクラスが無いときも、定数の本体の中の合法呼び出しは javac 索引でソース宣言の edge になる")
    void callInsideConstantBodyWithoutClassesResolvesViaJavac(@TempDir Path workspace) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "com/example/Operation.java", OPERATION);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.Operation$1#apply(int)", "java:com.example.Operation$1#twice(int)");
        Map<String, Object> callee = node(ran, "java:com.example.Operation$1#twice(int)");
        assertTrue(callee.get("sourceLocation") != null, callee.toString());
    }

    @Test
    @DisplayName("定数の本体に同じ名前と引数の数の overload があるとき、javac が引数型で正しい overload を選ぶ")
    void overloadsInConstantBodyResolveToMatchingOverloadViaJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runIncomplete(workspace, build, classes, """
                package com.example;
                public enum Operation {
                    PLUS {
                        void run() {
                            f("x");
                        }
                        private void f(int value) {}
                        private void f(String value) {}
                    };
                    abstract void run();
                }
                """);

        assertEdge(ran, "java:com.example.Operation$1#run()", "java:com.example.Operation$1#f(java.lang.String)");
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.Operation$1#f(int)".equals(edge.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
        assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.byType("diagnostic").toString());
    }

    @Test
    @DisplayName("定数の本体に可変長引数の overload があるとき、javac が引数型で正しい可変長 overload を選ぶ")
    void variadicOverloadInConstantBodyResolvesToMatchingOverloadViaJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runIncomplete(workspace, build, classes, """
                package com.example;
                public enum Operation {
                    PLUS {
                        void run() {
                            f("x");
                        }
                        private void f(int value) {}
                        private void f(String head, String... rest) {}
                    };
                    abstract void run();
                }
                """);

        assertEdge(ran, "java:com.example.Operation$1#run()",
                "java:com.example.Operation$1#f(java.lang.String,java.lang.String[])");
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.Operation$1#f(int)".equals(edge.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
        assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.byType("diagnostic").toString());
    }

    @Test
    @DisplayName("enum が持つ overload が候補になりうる呼び出しは、定数の本体の method に結び付けない")
    void overloadInheritedByConstantBodyIsNotGuessed(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runIncomplete(workspace, build, classes, """
                package com.example;
                public enum Operation {
                    PLUS {
                        void run() {
                            f("x");
                        }
                        private void f(int value) {}
                    };
                    abstract void run();
                    void f(String value) {}
                }
                """);

        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.Operation$1#f(int)".equals(edge.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
    }

    @Test
    @DisplayName("匿名クラスの解決できない呼び出しは、source の宣言が 1 つに決まるとき、その宣言への edge になる")
    void callInsideAnonymousClassBindsToTheSourceDeclaration(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runWithMissingType(workspace, build, classes, """
                package com.example;
                public class Caller {
                    Object anonymous = new Object() {
                        void run() { helper(Missing.value()); }
                        void helper(Object value) {}
                    };
                }
                """);

        String callee = "java:com.example.Caller$1#helper(java.lang.Object)";
        assertEdge(ran, "java:com.example.Caller$1#run()", callee);
        Map<String, Object> edge = edgeTo(ran, callee);
        assertEquals(Map.of("dispatch", "virtual"), edge.get("metadata"));
        assertTrue(node(ran, callee).get("sourceLocation") != null, () -> node(ran, callee).toString());
    }

    @Test
    @DisplayName("匿名クラスの同じ名前と引数の数の overload は、呼び出し先を選ばない")
    void overloadsInAnonymousClassAreNotGuessed(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runWithMissingType(workspace, build, classes, """
                package com.example;
                public class Caller {
                    Object anonymous = new Object() {
                        void run() {
                            helper(
                                    Missing.value());
                        }
                        void helper(Object value) {}
                        void helper(String value) {}
                    };
                }
                """);

        assertNoEdgeFrom(ran, "java:com.example.Caller$1#run()");
        assertGapAtLine(ran, "java:com.example.Caller$1#run()", 5);
    }

    @Test
    @DisplayName("名前付きのクラスの救済は、project-bytecode の node と calleeOrigin の edge のまま変えない")
    void rescueInNamedClassKeepsItsOutput(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        AnalysisTestSupport.Ran ran = runWithMissingType(workspace, build, classes, """
                package com.example;
                public class Caller {
                    void run() { helper(Missing.value()); }
                    void helper(Object value) {}
                }
                """);

        String callee = "java:com.example.Caller#helper(java.lang.Object)";
        assertEquals(Map.of("calleeOrigin", "project-bytecode-member"), edgeTo(ran, callee).get("metadata"));
        assertEquals("project-bytecode", AnalysisTestSupport.metadataOf(node(ran, callee)).get("declarationOrigin"));
    }

    @Test
    @DisplayName("定数の本体の overload メソッドの戻り値チェーンは、javac が正しい overload と後続の呼び出し先へ解決する")
    void overloadMethodReturnTypeInConstantBodyResolvesChainViaJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                class W { void hit() {} }
                class R { void hit() {} }
                public enum E {
                    A {
                        W f(int x) { return new W(); }
                        R f(String x, String... ys) { return new R(); }
                        void run() {
                            f("x")
                                    .hit();
                        }
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E$1#f(java.lang.String,java.lang.String[])");
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.R#hit()");
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.W#hit()".equals(edge.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
    }

    @Test
    @DisplayName("定数の本体の別 overload が外部型を返しても、javac が正しい overload を選び後続の呼び出しを解決する")
    void overloadReturningExternalTypeDoesNotPreventResolvingChainedCallViaJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                class R { void hit() {} }
                public enum E {
                    A {
                        String f(int x) { return ""; }
                        R f(String x, String... ys) { return new R(); }
                        void run() {
                            f("x")
                                    .hit();
                        }
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E$1#f(java.lang.String,java.lang.String[])");
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.R#hit()");
        assertTrue(ran.byType("diagnostic").isEmpty(), () -> ran.byType("diagnostic").toString());
    }

    @Test
    @DisplayName("定数の本体の this による呼び出しは、競合する enum のメソッドではなく定数本体のメソッドへ解決する")
    void explicitThisCallInConstantBodyResolvesToConstantBodyOverloadViaJavac(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                public enum E {
                    A {
                        void run() {
                            this.f("x");
                            (this).f("x");
                        }
                        void f(String s) {}
                    };
                    void f(int i) {}
                    class Inner {
                        void go() {
                            E.this.f(1);
                        }
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.E$1#run()".equals(edge.get("callerMethodId"))
                                && "java:com.example.E#f(int)".equals(edge.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E$1#f(java.lang.String)");
        assertEdge(ran, "java:com.example.E$Inner#go()", "java:com.example.E#f(int)");
    }

    @Test
    @DisplayName("定数の本体の解決できない this.field と入れ子の匿名・ローカルクラスの this は、それぞれの型に従う")
    void constantBodyThisFieldAndNestedClassThisRespectEnclosingType(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                class R { void hit() {} }
                public enum E {
                    A {
                        R field = new R();
                        void run() {
                            this.field.hit();
                            (this).field.hit();
                            Object inner = new Object() {
                                void go() { this.onlyInner(); }
                                void onlyInner() {}
                            };
                            class Local {
                                void go() { this.onlyLocal(); }
                                void onlyLocal() {}
                            }
                        }
                    };
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.R#hit()");
        assertEdge(ran, "java:com.example.E$1$1#go()", "java:com.example.E$1$1#onlyInner()");
        assertEdge(ran, "java:com.example.E$1$1Local#go()", "java:com.example.E$1$1Local#onlyLocal()");
    }

    @Test
    @DisplayName("定数の本体の this.f が enum の別型の宣言に解決できるとき、enum の宣言への edge が出て成功する")
    void explicitThisCallResolvingToEnumMethodSucceeds(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                public enum E {
                    A {
                        void run() { this.f("x"); }
                        void f(int i) {}
                    };
                    void f(String s) {}
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E#f(java.lang.String)");
    }

    @Test
    @DisplayName("定数の本体の this::f が enum の 0 引数宣言に解決できるとき、enum の宣言への edge が出て成功する")
    void explicitThisMethodReferenceResolvingToEnumMethodSucceeds(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                public enum E {
                    A {
                        void f(int i) {}
                        void run() { Runnable r = this::f; }
                    };
                    void f() {}
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E#f()");
    }

    @Test
    @DisplayName("定数の本体の (this.r).f が継承元の宣言に解決できるとき、継承元への edge が出て誤った子クラスへ結ばない")
    void parenthesizedThisFieldCallResolvesInheritedMethod(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                class B { void f(String s) {} }
                class R extends B { void f(int i) {} }
                public enum E {
                    A {
                        R r = new R();
                        void go() { (this.r).f("x"); }
                    };
                    R r;
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#go()", "java:com.example.B#f(java.lang.String)");
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        "java:com.example.R#f(int)".equals(edge.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
    }

    @Test
    @DisplayName("外部 interface の default メソッドを定数の本体から this.f() で呼ぶとき、宣言順によらず E への引き上げと位置のある E$1 の候補が出る")
    void explicitThisCallToExternalDefaultMethodPreservesOverrideLocationAndCandidate(
            @TempDir Path temp) throws Exception {
        Path apiJar = buildExternalApiJar(temp);
        assertExternalDefaultMethodResult(temp.resolve("run-first"), apiJar, """
                package com.example;
                public enum E implements api.I {
                    A {
                        void run() { this.f(); }
                        public void f() {}
                    }
                }
                """);
        assertExternalDefaultMethodResult(temp.resolve("override-first"), apiJar, """
                package com.example;
                public enum E implements api.I {
                    A {
                        public void f() {}
                        void run() { this.f(); }
                    }
                }
                """);
    }

    @Test
    @DisplayName("外部 interface の default メソッドを定数の本体から this なしの f() で呼ぶとき、宣言順によらず E への引き上げと位置のある E$1 の候補が出る")
    void unqualifiedCallToExternalDefaultMethodPreservesOverrideLocationAndCandidate(
            @TempDir Path temp) throws Exception {
        Path apiJar = buildExternalApiJar(temp);
        assertExternalDefaultMethodResult(temp.resolve("run-first"), apiJar, """
                package com.example;
                public enum E implements api.I {
                    A {
                        void run() { f(); }
                        public void f() {}
                    }
                }
                """);
        assertExternalDefaultMethodResult(temp.resolve("override-first"), apiJar, """
                package com.example;
                public enum E implements api.I {
                    A {
                        public void f() {}
                        void run() { f(); }
                    }
                }
                """);
    }

    @Test
    @DisplayName("本体に宣言が無い定数から外部 interface の default メソッドを this なしで呼ぶとき、this.f() と同じく E へ帰属する")
    void unqualifiedCallToExternalDefaultMethodWithoutOverrideAttributesToEnum(
            @TempDir Path temp) throws Exception {
        Path apiJar = buildExternalApiJar(temp);
        String source = """
                package com.example;
                public enum E implements api.I {
                    A {
                        void run() {
                            f();
                            this.f();
                        }
                    }
                }
                """;
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(apiJar),
                Map.of("com/example/E.java", source));
        Map<String, Object> metadata = AnalysisTestSupport.classpathMetadata(apiJar.toString(), classes.toString());
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        long liftedEdgesToEnum = ran.byType("callEdge").stream()
                .filter(edge -> "java:com.example.E$1#run()".equals(edge.get("callerMethodId"))
                        && "java:com.example.E#f()".equals(edge.get("calleeMethodId")))
                .count();
        assertEquals(2, liftedEdgesToEnum, () -> ran.byType("callEdge").toString());
        assertTrue(ran.byType("methodSymbol").stream()
                        .noneMatch(sym -> "java:com.example.E$1#f()".equals(sym.get("methodId"))),
                () -> ran.byType("methodSymbol").toString());
    }

    @Test
    @DisplayName("定数の本体に宣言が無い member を本体の中から呼ぶとき、帰属は E のまま、ほかの定数の override は候補にしない")
    void constantBodyReceiverExcludesOtherConstantsOverrides(@TempDir Path temp) throws Exception {
        Path apiJar = buildExternalApiJar(temp);
        String source = """
                package com.example;
                public enum E implements api.I {
                    A {
                        void run() {
                            f();
                            this.f();
                            var self = this;
                            self.f();
                            Runnable r = this::f;
                            new Object() { void z() {
                                f();
                            } }.z();
                            h();
                        }
                    },
                    B {
                        public void f() {}
                        void h() {}
                    };
                    void h() {}
                }
                """;
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(apiJar),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(apiJar.toString(), classes.toString()));

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        String run = "java:com.example.E$1#run()";
        String anonymous = "java:com.example.E$1$1#z()";
        // constraint: 定数の本体の this はほかの定数にならないので、実行される候補は api.I の default method だけである。
        Set<String> inherited = Set.of("java:api.I#f()");
        assertAll(
                Stream.of(
                                Map.entry(run, 5), Map.entry(run, 6), Map.entry(run, 8), Map.entry(run, 9),
                                Map.entry(anonymous, 11))
                        .map(site -> () -> {
                            assertEdgeAtLine(ran, site.getKey(), "java:com.example.E#f()", site.getValue());
                            assertEquals(inherited, candidateCalleesAtLine(ran, site.getKey(), site.getValue()),
                                    () -> "line " + site.getValue() + ": " + ran.byType("callEdge"));
                        }));
        assertAll(
                () -> assertEdgeAtLine(ran, run, "java:com.example.E#h()", 13),
                () -> assertEquals(Set.of(), candidateCalleesAtLine(ran, run, 13),
                        () -> ran.byType("callEdge").toString()));
    }

    @Test
    @DisplayName("定数の本体の this::f を local 実行と引数渡しに使うとき、viaMethodReference と viaCallableInvocation の edge が出る")
    void explicitThisMethodReferenceProducesMethodReferenceAndCallableInvocationEdges(
            @TempDir Path workspace, @TempDir Path build, @TempDir Path classes) throws Exception {
        String source = """
                package com.example;
                public enum E {
                    A {
                        void f(int i) {}
                        void use(int i) {}
                        void run() {
                            Runnable r = this::f;
                            r.run();
                            this.use(this::f);
                        }
                    };
                    void f() {}
                    void use(Runnable task) {
                        task.run();
                    }
                }
                """;
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/E.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEdgeWithFlagAtLine(
                ran, "java:com.example.E$1#run()", "java:com.example.E#f()", "viaMethodReference", 7);
        assertEdgeWithFlagAtLine(
                ran, "java:com.example.E$1#run()", "java:com.example.E#f()", "viaMethodReference", 9);
        assertEdgeWithFlagAtLine(
                ran, "java:com.example.E$1#run()", "java:com.example.E#f()", "viaCallableInvocation", 8);
        assertEdgeWithFlagAtLine(
                ran, "java:com.example.E#use(java.lang.Runnable)", "java:com.example.E#f()",
                "viaCallableInvocation", 14);
    }

    @Test
    @DisplayName("複数の定数が外部 interface の default メソッドを override するとき、this.f() と f() の各 call site から全 override への候補 edge が出る")
    void externalDefaultMethodCandidatesIncludeAllOverridingConstantsPerCallSite(
            @TempDir Path temp) throws Exception {
        Path apiJar = buildExternalApiJar(temp);
        String source = """
                package com.example;
                public enum E implements api.I {
                    A {
                        void run() {
                            this.f();
                            f();
                        }
                        public void f() {}
                    },
                    B {
                        public void f() {}
                    }
                }
                """;
        Path workspace = temp.resolve("workspace");
        Path classes = temp.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                temp.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(apiJar),
                Map.of("com/example/E.java", source));
        Map<String, Object> metadata = AnalysisTestSupport.classpathMetadata(apiJar.toString(), classes.toString());
        AnalysisTestSupport.Ran javac = AnalysisTestSupport.run(workspace, metadata);
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(workspace, metadata, UNAVAILABLE);

        assertEquals(0, javac.exitCode(), javac.stderr() + javac.records());
        assertAll(
                () -> assertEquals(Set.of(), candidateCalleesAtLine(javac, "java:com.example.E$1#run()", 5),
                        () -> javac.records().toString()),
                () -> assertEquals(Set.of(), candidateCalleesAtLine(javac, "java:com.example.E$1#run()", 6),
                        () -> javac.records().toString()),
                () -> assertEdge(javac, "java:com.example.E$1#run()", "java:com.example.E$1#f()"));
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        // constraint: abstract メソッドを持たない enum E は bytecode 上で具象型扱いになるため、継承元の api.I#f() も候補に入る。
        Set<String> expectedCandidates = Set.of(
                "java:api.I#f()", "java:com.example.E$1#f()", "java:com.example.E$2#f()");
        assertAll(
                () -> assertEquals(expectedCandidates, candidateCalleesAtLine(ran, "java:com.example.E$1#run()", 5),
                        () -> "this.f() at line 5: " + ran.byType("callEdge")),
                () -> assertEquals(expectedCandidates, candidateCalleesAtLine(ran, "java:com.example.E$1#run()", 6),
                        () -> "f() at line 6: " + ran.byType("callEdge")));
    }

    private static Path buildExternalApiJar(Path root) throws Exception {
        return AnalysisTestSupport.buildJar(
                root, "api", Map.of("api/I.java", "package api; public interface I { default void f() {} }"));
    }

    private static void assertExternalDefaultMethodResult(Path caseDir, Path apiJar, String source) throws Exception {
        Path workspace = caseDir.resolve("workspace");
        Path classes = caseDir.resolve("classes");
        AnalysisTestSupport.writeSource(workspace, "com/example/E.java", source);
        AnalysisTestSupport.compileFixture(
                caseDir.resolve("build"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(apiJar),
                Map.of("com/example/E.java", source));
        Map<String, Object> metadata = AnalysisTestSupport.classpathMetadata(apiJar.toString(), classes.toString());
        AnalysisTestSupport.Ran javac = AnalysisTestSupport.run(workspace, metadata);
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(workspace, metadata, UNAVAILABLE);

        assertEquals(0, javac.exitCode(), javac.stderr() + javac.records());
        assertEdge(javac, "java:com.example.E$1#run()", "java:com.example.E$1#f()");
        assertTrue(javac.byType("methodSymbol").stream()
                        .noneMatch(sym -> "java:com.example.E#f()".equals(sym.get("methodId"))),
                () -> javac.records().toString());
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E#f()");
        assertEdge(ran, "java:com.example.E$1#run()", "java:com.example.E$1#f()");
        Map<String, Object> liftedNode = node(ran, "java:com.example.E#f()");
        assertEquals(Boolean.TRUE, AnalysisTestSupport.metadataOf(liftedNode).get("inherited"), liftedNode::toString);
        Map<String, Object> overrideNode = node(ran, "java:com.example.E$1#f()");
        assertTrue(overrideNode.get("sourceLocation") != null, overrideNode::toString);
        assertNull(AnalysisTestSupport.metadataOf(overrideNode).get("inherited"), overrideNode::toString);
    }

    private static Set<String> candidateCalleesAtLine(AnalysisTestSupport.Ran ran, String caller, int line) {
        Set<String> callees = new TreeSet<>();
        for (Map<String, Object> edge : ran.byType("callEdge")) {
            if (!caller.equals(edge.get("callerMethodId"))) {
                continue;
            }
            Map<String, Object> callSite = AnalysisTestSupport.field(edge, "callSite");
            int startLine = callSite != null ? ((Number) callSite.get("startLine")).intValue() : -1;
            if (startLine != line) {
                continue;
            }
            if (AnalysisTestSupport.metadataOf(edge).containsKey("provenance")) {
                callees.add((String) edge.get("calleeMethodId"));
            }
        }
        return callees;
    }

    private static void assertEdgeAtLine(AnalysisTestSupport.Ran ran, String caller, String callee, int line) {
        assertTrue(ran.byType("callEdge").stream().anyMatch(edge ->
                        caller.equals(edge.get("callerMethodId"))
                                && callee.equals(edge.get("calleeMethodId"))
                                && ((Number) AnalysisTestSupport.<Map<String, Object>>field(edge, "callSite")
                                        .get("startLine")).intValue() == line),
                () -> caller + " -> " + callee + " at line " + line + " not found in " + ran.byType("callEdge"));
    }

    private static void assertEdgeWithFlagAtLine(
            AnalysisTestSupport.Ran ran, String caller, String callee, String flagKey, int line) {
        assertTrue(ran.byType("callEdge").stream().anyMatch(edge -> {
                    Map<String, Object> callSite = AnalysisTestSupport.field(edge, "callSite");
                    int startLine = callSite != null ? ((Number) callSite.get("startLine")).intValue() : -1;
                    return caller.equals(edge.get("callerMethodId"))
                            && callee.equals(edge.get("calleeMethodId"))
                            && startLine == line
                            && Boolean.TRUE.equals(AnalysisTestSupport.metadataOf(edge).get(flagKey));
                }),
                () -> caller + " -> " + callee + " with " + flagKey + "=true at line " + line
                        + " not found in " + ran.byType("callEdge"));
    }

    /** workspace と classpath のどちらにも無い型 {@code Missing} を引数に使う source を解析する。 */
    private static AnalysisTestSupport.Ran runWithMissingType(
            Path workspace, Path build, Path classes, String source) throws Exception {
        Path library = build.resolve("library");
        AnalysisTestSupport.compileFixture(
                build.resolve("library-source"), library, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/Missing.java",
                        "package com.example; public class Missing { public static String value() { return \"\"; } }"));
        AnalysisTestSupport.writeSource(workspace, "com/example/Caller.java", source);
        AnalysisTestSupport.compileFixture(
                build.resolve("source"), classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(library),
                Map.of("com/example/Caller.java", source));
        return analyzeAllowingGaps(workspace, classes);
    }

    private static AnalysisTestSupport.Ran runIncomplete(
            Path workspace, Path build, Path classes, String source) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "com/example/Operation.java", source);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/Operation.java", source));
        return analyzeAllowingGaps(workspace, classes);
    }

    private static AnalysisTestSupport.Ran analyzeAllowingGaps(Path workspace, Path classes) throws Exception {
        Map<String, Object> metadata = AnalysisTestSupport.classesDirMetadata(classes);
        metadata.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata);
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        return ran;
    }

    private static Map<String, Object> node(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("methodSymbol").stream()
                .filter(node -> methodId.equals(node.get("methodId")))
                .findFirst()
                .orElseThrow();
    }

    private static Map<String, Object> edgeTo(AnalysisTestSupport.Ran ran, String callee) {
        return ran.byType("callEdge").stream()
                .filter(edge -> callee.equals(edge.get("calleeMethodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(callee + " not found in " + ran.records()));
    }

    private static void assertNoEdgeFrom(AnalysisTestSupport.Ran ran, String caller) {
        assertTrue(ran.byType("callEdge").stream().noneMatch(edge ->
                        caller.equals(edge.get("callerMethodId"))
                                && String.valueOf(edge.get("calleeMethodId")).startsWith(
                                        caller.substring(0, caller.indexOf('#')))),
                () -> ran.byType("callEdge").toString());
    }

    private static void assertGapAtLine(AnalysisTestSupport.Ran ran, String caller, int line) {
        assertTrue(ran.byType("diagnostic").stream().anyMatch(diagnostic -> {
                    Map<String, Object> location = AnalysisTestSupport.field(diagnostic, "sourceLocation");
                    int startLine = location != null ? ((Number) location.get("startLine")).intValue() : -1;
                    return caller.equals(diagnostic.get("relatedMethodId"))
                            && "JAVA_UNRESOLVED_SYMBOL".equals(diagnostic.get("code"))
                            && startLine == line;
                }),
                () -> "expected JAVA_UNRESOLVED_SYMBOL for " + caller + " at line " + line + " in " + ran.records());
    }

    private static AnalysisTestSupport.Ran runOperation(Path workspace, Path build, Path classes) throws Exception {
        AnalysisTestSupport.writeSource(workspace, "com/example/Operation.java", OPERATION);
        AnalysisTestSupport.compileFixture(
                build, classes, AnalysisTestSupport.FIXTURE_RELEASE, List.of(),
                Map.of("com/example/Operation.java", OPERATION));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), ran.stderr() + ran.records());
        return ran;
    }

    private static void assertEdge(AnalysisTestSupport.Ran ran, String caller, String callee) {
        assertTrue(
                ran.byType("callEdge").stream().anyMatch(edge ->
                        caller.equals(edge.get("callerMethodId")) && callee.equals(edge.get("calleeMethodId"))),
                () -> caller + " -> " + callee + " not found in " + ran.byType("callEdge"));
    }

    /** fixture が宣言する method の {@code binaryName#name}。constructor と initializer は含めない。 */
    private static Set<String> declaredByAnalyzer(AnalysisTestSupport.Ran ran) {
        Set<String> declared = new TreeSet<>();
        for (Map<String, Object> node : ran.byType("methodSymbol")) {
            if ("method".equals(node.get("symbolKind")) && node.get("sourceLocation") != null) {
                String signature = (String) node.get("signature");
                declared.add(signature.substring(0, signature.indexOf('(')));
            }
        }
        return declared;
    }

    private static Set<String> declaredByJavac(Path classes) throws IOException, ClassNotFoundException {
        Set<String> declared = new TreeSet<>();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()});
                Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                String relative = classes.relativize(file).toString();
                String binaryName = relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
                Class<?> type = loader.loadClass(binaryName);
                for (Method method : type.getDeclaredMethods()) {
                    // constraint: enum の values と valueOf は javac が足す method で、source に宣言が無い。
                    boolean implicitEnumMethod = type.isEnum()
                            && (method.getName().equals("values") || method.getName().equals("valueOf"));
                    if (!method.isSynthetic() && !implicitEnumMethod) {
                        declared.add(binaryName + "#" + method.getName());
                    }
                }
            }
        }
        return declared;
    }
}
