package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.fukuemon.depwalk.javaanalyzer.analysis.AnalysisTestSupport;
import com.fukuemon.depwalk.javaanalyzer.analysis.MultiContextAnalysisTestSupport;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteInventory;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("javac 呼び出し先索引の構築・位置合わせ・生成 member スタブ注入")
class JavacCallIndexTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("タブ・CRLF・同一行の複数呼び出し・明示 this/super・expr.super を含むファイルで、JavaParser の全 call site と位置不一致が 0 件になる")
    void positionsMatchJavaParserForTabsCrlfSameLineCallsAndExplicitConstructorInvocations() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("pos-ws")).toRealPath();
        String source = String.join("\r\n",
                "package example;",
                "",
                "public class Pos {",
                "\tstatic class Base {",
                "\t\tBase(int x) {}",
                "\t\tclass Inner {",
                "\t\t\tInner(int y) {}",
                "\t\t}",
                "\t}",
                "\tstatic class Sub extends Base {",
                "\t\tSub() { this(1); }",
                "\t\tSub(int x) { super(x); }",
                "\t}",
                "\tstatic class SubInner extends Base.Inner {",
                "\t\tSubInner(Base b) { b.super(2); }",
                "\t}",
                "\tPos a() { return this; }",
                "\tPos b(Pos p) { return p; }",
                "\tPos c() { return this; }",
                "\tvoid run(Base b) {",
                "\t\ta().b(c());",
                "\t\tRunnable r = this::c;",
                "\t\tBase x = new Base(1);",
                "\t\tBase.Inner y = b.new Inner(2) {};",
                "\t}",
                "}") + "\r\n";
        Path file = write(workspace, "example/Pos.java", source);

        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(), List.of(), "25", false);
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(file), List.of(), List.of());

        assertTrue(index.isAvailable(), () -> "unavailable: " + index.unavailableReason());
        CallSiteInventory inventory = new CallSiteInventory(workspace);
        CompilationUnit cu = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25))
                .parse(file).getResult().orElseThrow();
        inventory.accept(cu);

        assertFalse(inventory.ids().isEmpty());
        for (CallSiteId id : inventory.ids()) {
            JavacCallIndex.SiteKey key = new JavacCallIndex.SiteKey(
                    id.path(), id.beginLine(), id.beginColumn(), id.endLine(), id.endColumn(), id.callKind());
            index.observeSite(key);
            assertTrue(index.find(key).isPresent(), () -> "missing resolved call for " + key);
        }
        assertEquals(0, index.mismatchCount(), () -> "mismatched sites: " + index.mismatchedSites());
    }

    @Test
    @DisplayName("生成 member に同名・同 arity の overload があるとき、スタブ注入後の javac が引数型で正しい overload を選び元ソースの行・列をずらさない")
    void stubbedGeneratedOverloadsResolveByArgumentTypeWithoutShiftingOriginalPositions() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("overload-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("overload-classes")).toRealPath();

        // コンパイル済み class には同名・同 arity の 2 overload がある。
        compile(temp.resolve("overload-build"), classes, List.of(), Map.of(
                "example/Holder.java", """
                        package example;
                        public class Holder {
                            public String pick(String value) { return value; }
                            public String pick(Object value) { return String.valueOf(value); }
                            public void use() { pick("x"); pick(Integer.valueOf(1)); }
                        }
                        """));

        // ソースは 1 行に 2 クラスを並べ、生成 member の宣言を持たない。
        String source = """
                package example;
                public class Holder { public void use() { pick("x"); pick(Integer.valueOf(1)); } }
                """;
        Path file = write(workspace, "example/Holder.java", source);

        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(classes), List.of(classes), "25", false);
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(file), List.of(), List.of(classes));

        assertTrue(index.isAvailable(), () -> index.unavailableReason());
        CallSiteInventory inventory = new CallSiteInventory(workspace);
        CompilationUnit cu = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25))
                .parse(file).getResult().orElseThrow();
        inventory.accept(cu);

        List<JavacCallIndex.ResolvedCall> pickCalls = new ArrayList<>();
        for (CallSiteId id : inventory.ids()) {
            JavacCallIndex.SiteKey key = new JavacCallIndex.SiteKey(
                    id.path(), id.beginLine(), id.beginColumn(), id.endLine(), id.endColumn(), id.callKind());
            index.observeSite(key);
            Optional<JavacCallIndex.ResolvedCall> resolved = index.find(key);
            assertTrue(resolved.isPresent(), () -> "missing resolved call for " + key);
            if ("pick".equals(resolved.get().methodName())) {
                pickCalls.add(resolved.get());
            }
        }
        assertEquals(0, index.mismatchCount(), () -> "mismatched: " + index.mismatchedSites());
        assertEquals(2, pickCalls.size());
        assertTrue(pickCalls.stream().allMatch(JavacCallIndex.ResolvedCall::generatedStub));
        assertTrue(pickCalls.stream().anyMatch(c -> List.of("java.lang.String").equals(c.erasedParameterTypes())));
        assertTrue(pickCalls.stream().anyMatch(c -> List.of("java.lang.Object").equals(c.erasedParameterTypes())));
    }

    @Test
    @DisplayName("型名経由で生成 instance メソッドを呼ぶとき、javac 索引は偽の解決結果を返さない")
    void staticCallToGeneratedInstanceMethodIsRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("static-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("static-classes")).toRealPath();
        compile(temp.resolve("static-build"), classes, List.of(), Map.of(
                "example/Owner.java", "package example; public class Owner { public void ping() {} }"));

        Path ownerFile = write(workspace, "example/Owner.java", "package example; public class Owner {}");
        Path callerFile = write(workspace, "example/Caller.java", """
                package example;
                public class Caller {
                    static void use() { Owner.ping(); }
                }
                """);

        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(classes), List.of(classes), "25", false);
        JavacCallIndex index = JavacCallIndex.buildDefault(
                workspace, ctx, List.of(ownerFile, callerFile), List.of(), List.of(classes));

        assertTrue(index.isAvailable());
        JavacCallIndex.SiteKey pingKey = new JavacCallIndex.SiteKey(
                "example/Caller.java", 3, 25, 3, 36, CallSiteId.CallKind.METHOD_CALL);
        index.observeSite(pingKey);
        assertEquals(0, index.mismatchCount());
        assertTrue(index.find(pingKey).isEmpty(), () -> "must not resolve static call to instance method");
    }

    @Test
    @DisplayName("副作用のある annotation processor を含む jar が classpath にあっても、-proc:none により実行されない")
    void annotationProcessorOnClasspathIsNotExecuted() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("ap-ws")).toRealPath();
        Path marker = temp.resolve("ap-executed.marker").toAbsolutePath();
        Path apClasses = Files.createDirectories(temp.resolve("ap-classes"));
        String processorSource = """
                package proc;
                import java.io.IOException;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.util.Set;
                import javax.annotation.processing.AbstractProcessor;
                import javax.annotation.processing.RoundEnvironment;
                import javax.annotation.processing.SupportedAnnotationTypes;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.TypeElement;

                @SupportedAnnotationTypes("*")
                public class SideEffectProcessor extends AbstractProcessor {
                    @Override
                    public SourceVersion getSupportedSourceVersion() {
                        return SourceVersion.latestSupported();
                    }

                    @Override
                    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                        try {
                            Files.writeString(Path.of("%s"), "executed");
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                        return false;
                    }
                }
                """.formatted(marker.toString().replace("\\", "\\\\"));
        compile(temp.resolve("ap-build"), apClasses, List.of(), Map.of("proc/SideEffectProcessor.java", processorSource));

        Path processorJar = temp.resolve("side-effect-processor.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(processorJar))) {
            jar.putNextEntry(new JarEntry("proc/SideEffectProcessor.class"));
            jar.write(Files.readAllBytes(apClasses.resolve("proc/SideEffectProcessor.class")));
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("META-INF/services/javax.annotation.processing.Processor"));
            jar.write("proc.SideEffectProcessor\n".getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }

        Path sampleFile = write(workspace, "example/Sample.java", """
                package example;
                public class Sample {
                    void a() { b(); }
                    void b() {}
                }
                """);
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(processorJar), List.of(), "25", false);
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(sampleFile), List.of(), List.of());

        assertTrue(index.isAvailable());
        assertFalse(Files.exists(marker), "annotation processor must not be executed with -proc:none");
    }

    @Test
    @DisplayName("外部型を継承する匿名クラス生成では、親型の constructor が外部型として返される")
    void anonymousClassExtendingExternalTypeResolvesToParentConstructor() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("anon-ws")).toRealPath();
        Path file = write(workspace, "example/Anon.java", """
                package example;
                import java.util.HashMap;
                public class Anon {
                    Object make() {
                        return new HashMap<String, String>() {
                            { put("a", "b"); }
                        };
                    }
                }
                """);
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(), List.of(), "25", false);
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(file), List.of(), List.of());

        assertTrue(index.isAvailable());
        JavacCallIndex.SiteKey newKey = new JavacCallIndex.SiteKey(
                "example/Anon.java", 5, 16, 7, 9, CallSiteId.CallKind.OBJECT_CREATION);
        JavacCallIndex.ResolvedCall resolved = index.find(newKey).orElseThrow();
        assertTrue(resolved.constructor());
        assertEquals("java.util.HashMap", resolved.declaringTypeBinaryName());
        assertNull(resolved.declaringSourceFile());
    }

    @Test
    @DisplayName("JavaCompiler が null または例外を投げるとき、および非対応 release のときは fatal にせず利用不可の索引を返す")
    void unavailableCompilerOrUnsupportedReleaseReturnsUnavailableIndex() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("unavail-ws")).toRealPath();
        Path file = write(workspace, "example/A.java", "package example; class A {}");

        SourceSetAnalysisContext ctx25 = contextFor(workspace, List.of(), List.of(), "25", false);
        JavacCallIndex nullCompiler = JavacCallIndex.buildWithCompiler(
                workspace, ctx25, List.of(file), List.of(), List.of(), () -> null);
        assertFalse(nullCompiler.isAvailable());
        assertNotNull(nullCompiler.unavailableReason());

        JavacCallIndex throwingCompiler = JavacCallIndex.buildWithCompiler(
                workspace, ctx25, List.of(file), List.of(), List.of(),
                () -> { throw new IllegalStateException("boom"); });
        assertFalse(throwingCompiler.isAvailable());
        assertNotNull(throwingCompiler.unavailableReason());

        SourceSetAnalysisContext ctx7 = contextFor(workspace, List.of(), List.of(), "7", false);
        JavacCallIndex oldRelease = JavacCallIndex.buildDefault(workspace, ctx7, List.of(file), List.of(), List.of());
        assertFalse(oldRelease.isAvailable());
        assertNotNull(oldRelease.unavailableReason());

        SourceSetAnalysisContext ctx21Preview = contextFor(workspace, List.of(), List.of(), "21", true);
        JavacCallIndex mismatchedPreview = JavacCallIndex.buildDefault(
                workspace, ctx21Preview, List.of(file), List.of(), List.of());
        assertFalse(mismatchedPreview.isAvailable());
        assertNotNull(mismatchedPreview.unavailableReason());
    }

    @Test
    @DisplayName("11 パターンの未解決原因 (A〜K) と enum constructor の this(null) が、未解決 0 件・silentOmission=0・位置不一致 0 件で期待する edge になる")
    void resolvesAllElevenFailurePatternsAndEnumThisNull() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("p11-ws")).toRealPath();
        Path extClasses = Files.createDirectories(temp.resolve("p11-ext-classes")).toRealPath();
        compile(temp.resolve("p11-ext-build"), extClasses, List.of(), Map.of(
                "ext/Ext.java", """
                        package ext;
                        import java.lang.annotation.Annotation;
                        import java.util.Set;
                        public final class Ext {
                            public interface Desc<A extends Annotation> { A annotation(); }
                            public interface Violation<T> { Desc<?> descriptor(); }
                            public static class Failure extends RuntimeException {
                                public Set<Violation<?>> violations() { return Set.of(); }
                            }
                        }
                        """));
        Path extJar = packJar(extClasses, temp.resolve("ext.jar"));

        // パターン J: ソースに getter が無く、compile 済み .class にだけ getter がある型 (Lombok 相当)。
        String pagerSource = """
                package r;
                import java.util.List;
                public class Pager<T extends HasCursor> {
                    private List<T> data;
                }
                """;
        String pagerCompiled = """
                package r;
                import java.util.List;
                public class Pager<T extends HasCursor> {
                    private List<T> data;
                    public List<T> getData() { return data; }
                }
                """;
        String hasCursor = "package r; public interface HasCursor { Cursor getCursor(); }";
        String cursor = "package r; public class Cursor { @Override public String toString() { return \"c\"; } }";
        String item = "package r; public class Item implements HasCursor { @Override public Cursor getCursor() { return new Cursor(); } }";

        String patterns = """
                package r;
                import ext.Ext;
                import java.nio.charset.CharsetEncoder;
                import java.util.ArrayList;
                import java.util.Collection;
                import java.util.List;
                import java.util.function.BiConsumer;
                import java.util.function.Function;
                import java.util.stream.Collector;
                import java.util.stream.Collectors;

                public class Patterns {
                    // A: enum の定数の本体 + enum constructor の this(null)
                    public enum EnumBody {
                        A {
                            @Override boolean process(int x) { return helper(x); }
                            private boolean helper(int x) { return x > 0; }
                        };
                        EnumBody() { this(null); }
                        EnumBody(String label) {}
                        abstract boolean process(int x);
                    }

                    // B: Collector.of の lambda
                    static class Joiner {
                        Joiner add(Object s) { return this; }
                        String complete() { return ""; }
                    }
                    static Collector<CharSequence, ?, String> joining() {
                        return Collector.of(
                                () -> new Joiner(),
                                Joiner::add,
                                (a, b) -> { a.add(b.complete()); return a; },
                                Joiner::complete);
                    }

                    // C: switch 内の定数と同名引数
                    enum Kind { ascii, fallback }
                    static boolean can(Kind kind, char c, CharsetEncoder fallback) {
                        switch (kind) {
                            case ascii: return c < 128;
                            default: return fallback.canEncode(c);
                        }
                    }

                    // D: 可変長引数の constructor + primitive
                    static class Err { Err(String format, Object... args) {} }
                    long line() { return 1L; }
                    Object makeErr() { return new Err("%d %d", line(), line()); }

                    // E: overload 付き method reference
                    static class Node {
                        Node before(String html) { return this; }
                        Node before(Node node) { return this; }
                    }
                    void insert(BiConsumer<Node, Node> inserter) {}
                    void runOverloadRef() { insert(Node::before); }

                    // F: 三項演算子内の method reference
                    void handleA(Object o) {}
                    void handleB(Object o) {}
                    void runTernaryRef(List<Object> list, boolean flag) {
                        list.forEach(flag ? this::handleA : this::handleB);
                    }

                    // G: 三項演算子内の lambda
                    static class Opt { String name() { return "n"; } }
                    Function<Opt, String> ternaryLambda(Function<Opt, String> given) {
                        return given != null ? given : o -> o.name();
                    }

                    // H & I: Collection#forEach + method reference と型省略 lambda 内 new
                    static class Group {}
                    Collection<Opt> opts() { return new ArrayList<>(); }
                    Collection<Group> groups() { return new ArrayList<>(); }
                    void addGroup(Group g) {}
                    void addAll(Patterns other) {
                        other.opts().forEach(o -> { throw new IllegalArgumentException(o.name()); });
                        other.groups().forEach(this::addGroup);
                    }

                    // J: Lombok getter 起点 stream
                    Pager<Item> load() { return new Pager<>(); }
                    List<String> streamFromGeneratedGetter() {
                        Pager<Item> pager;
                        pager = load();
                        return pager.getData().stream()
                                .map(a -> a.getCursor().toString())
                                .collect(Collectors.toList());
                    }

                    // K: 依存 jar の Desc<?> 連鎖
                    void externalWildcardChain(Ext.Failure failure) {
                        for (Ext.Violation<?> v : failure.violations()) {
                            v.descriptor().annotation().annotationType().getSimpleName();
                        }
                    }
                }
                """;

        write(workspace, "r/Pager.java", pagerSource);
        write(workspace, "r/HasCursor.java", hasCursor);
        write(workspace, "r/Cursor.java", cursor);
        write(workspace, "r/Item.java", item);
        write(workspace, "r/Patterns.java", patterns);

        Path classes = Files.createDirectories(temp.resolve("p11-classes")).toRealPath();
        compile(temp.resolve("p11-build"), classes, List.of(extJar), Map.of(
                "r/Pager.java", pagerCompiled,
                "r/HasCursor.java", hasCursor,
                "r/Cursor.java", cursor,
                "r/Item.java", item,
                "r/Patterns.java", patterns));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString(), extJar.toString()));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("diagnostic").stream()
                        .noneMatch(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")) || d.get("omission") != null),
                () -> "expected 0 unresolved/omission diagnostics: " + ran.byType("diagnostic"));
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());

        assertEdge(ran, "java:r.Patterns$EnumBody$1#process(int)", "java:r.Patterns$EnumBody$1#helper(int)");
        assertEdge(ran, "java:r.Patterns$EnumBody#<init>()", "java:r.Patterns$EnumBody#<init>(java.lang.String)");
        assertEdge(ran, "java:r.Patterns#joining()", "java:r.Patterns$Joiner#add(java.lang.Object)");
        assertEdge(ran, "java:r.Patterns#joining()", "java:r.Patterns$Joiner#complete()");
        assertEdge(ran, "java:r.Patterns#makeErr()", "java:r.Patterns$Err#<init>(java.lang.String,java.lang.Object[])");
        assertEdge(ran, "java:r.Patterns#runOverloadRef()", "java:r.Patterns$Node#before(r.Patterns$Node)");
        assertEdge(ran, "java:r.Patterns#runTernaryRef(java.util.List,boolean)", "java:r.Patterns#handleA(java.lang.Object)");
        assertEdge(ran, "java:r.Patterns#runTernaryRef(java.util.List,boolean)", "java:r.Patterns#handleB(java.lang.Object)");
        assertEdge(ran, "java:r.Patterns#ternaryLambda(java.util.function.Function)", "java:r.Patterns$Opt#name()");
        assertEdge(ran, "java:r.Patterns#addAll(r.Patterns)", "java:r.Patterns#addGroup(r.Patterns$Group)");
        assertEdge(ran, "java:r.Patterns#streamFromGeneratedGetter()", "java:r.Pager#getData()");
        assertEdge(ran, "java:r.Patterns#streamFromGeneratedGetter()", "java:r.Item#getCursor()");
    }

    @Test
    @DisplayName("ソース内の通常メソッド・constructor・compact constructor・匿名クラス・enum 定数本体へ javac 経路で解決するとき、SourceMethodIndex 経由で sourceLocation と entryPoint が付き BinaryNames と一致する")
    void javacPathResolvesSourceDeclarationsThroughSourceMethodIndexWithEntryPointAndBinaryNames() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v3-ws")).toRealPath();
        String scheduledAnno = """
                package org.springframework.scheduling.annotation;
                public @interface Scheduled {}
                """;
        String source = """
                package example;
                import java.util.function.Function;
                import org.springframework.scheduling.annotation.Scheduled;

                public class SourceDecls {
                    public record Box(String name) {
                        public Box {
                            if (name == null) {
                                throw new IllegalArgumentException();
                            }
                        }
                    }

                    static class Explicit {
                        Explicit(String s, Object... rest) {}
                    }

                    @Scheduled
                    public void scheduledTask() {}

                    public enum Kind {
                        FIRST {
                            @Override void run() { inner(); }
                            private void inner() {}
                        };
                        abstract void run();
                    }

                    void invokeAll(Function<SourceDecls, Void> given) {
                        Function<SourceDecls, Void> f = given != null ? given : s -> {
                            s.scheduledTask();
                            new Explicit("a", 1L);
                            new Box("b");
                            return null;
                        };
                        Object anon = new Object() {
                            void go() { helper(); }
                            void helper() {}
                        };
                    }
                }
                """;
        write(workspace, "org/springframework/scheduling/annotation/Scheduled.java", scheduledAnno);
        write(workspace, "example/SourceDecls.java", source);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());

        Map<String, Object> scheduledNode = node(ran, "java:example.SourceDecls#scheduledTask()");
        assertNotNull(scheduledNode.get("sourceLocation"), scheduledNode.toString());
        assertEquals(List.of("org.springframework.scheduling.annotation.Scheduled"),
                AnalysisTestSupport.metadataOf(scheduledNode).get("entryPoint"), scheduledNode.toString());

        Map<String, Object> explicitCtor = node(ran, "java:example.SourceDecls$Explicit#<init>(java.lang.String,java.lang.Object[])");
        assertNotNull(explicitCtor.get("sourceLocation"), explicitCtor.toString());
        assertNull(AnalysisTestSupport.metadataOf(explicitCtor).get("declarationOrigin"), explicitCtor.toString());

        Map<String, Object> compactCtor = node(ran, "java:example.SourceDecls$Box#<init>(java.lang.String)");
        assertNotNull(compactCtor.get("sourceLocation"), compactCtor.toString());
        assertEquals(7, ((Number) AnalysisTestSupport.<Map<String, Object>>field(compactCtor, "sourceLocation")
                .get("startLine")).intValue());

        Map<String, Object> enumHelper = node(ran, "java:example.SourceDecls$Kind$1#inner()");
        assertNotNull(enumHelper.get("sourceLocation"), enumHelper.toString());
        assertEdge(ran, "java:example.SourceDecls$Kind$1#run()", "java:example.SourceDecls$Kind$1#inner()");

        Map<String, Object> anonHelper = node(ran, "java:example.SourceDecls$1#helper()");
        assertNotNull(anonHelper.get("sourceLocation"), anonHelper.toString());
        assertEdge(ran, "java:example.SourceDecls$1#go()", "java:example.SourceDecls$1#helper()");
    }

    @Test
    @DisplayName("外部の型を継承する匿名クラス (new HashMap<>() {}) を解析するとき、親 constructor が外部型として除外され不要な constructor edge が出ない")
    void externalAnonymousClassDoesNotEmitConstructorEdgeInFullPipeline() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v7-ws")).toRealPath();
        write(workspace, "example/AnonExt.java", """
                package example;
                import java.util.HashMap;
                import java.util.Map;
                public class AnonExt {
                    Map<String, String> build() {
                        return new HashMap<String, String>() {
                            { put("k", "v"); }
                        };
                    }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertTrue(ran.byType("callEdge").stream()
                        .noneMatch(e -> String.valueOf(e.get("calleeMethodId")).contains("#<init>")),
                () -> "must not emit constructor edge for external anonymous class: " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName("JavaParser 失敗・javac 解決の interface 呼び出しで、宣言 edge に加えて SootUp と Spring DI の実装候補 edge が出る")
    void javacResolvedInterfaceCallEmitsSootUpAndSpringDiCandidateEdges() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v8-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("v8-classes")).toRealPath();

        String serviceAnno = """
                package org.springframework.stereotype;
                public @interface Service { String value() default ""; }
                """;
        String qualifierAnno = """
                package org.springframework.beans.factory.annotation;
                public @interface Qualifier { String value() default ""; }
                """;
        String greetingIface = """
                package example;
                public interface GreetingService {
                    String greet();
                }
                """;
        String primaryImpl = """
                package example;
                import org.springframework.stereotype.Service;
                @Service("primary")
                public class PrimaryGreeting implements GreetingService {
                    @Override public String greet() { return "hi"; }
                }
                """;
        String secondaryImpl = """
                package example;
                import org.springframework.stereotype.Service;
                @Service("secondary")
                public class SecondaryGreeting implements GreetingService {
                    @Override public String greet() { return "hello"; }
                }
                """;
        // JavaParser が解決できない三項演算子内 lambda 経由 (SootUp 候補) と、
        // 修飾付き new 匿名クラス本体内の注入フィールド呼び出し (Spring DI + SootUp 候補) の両方を検証する。
        String caller = """
                package example;
                import java.util.function.Function;
                import org.springframework.beans.factory.annotation.Qualifier;
                import org.springframework.stereotype.Service;
                @Service
                public class GreetingController {
                    @Qualifier("primary")
                    private final GreetingService greetingService;

                    public GreetingController(@Qualifier("primary") GreetingService greetingService) {
                        this.greetingService = greetingService;
                    }

                    class Inner {}
                    GreetingController self() { return this; }

                    public Function<GreetingService, String> viaTernaryLambda(Function<GreetingService, String> given) {
                        return given != null ? given : s -> s.greet();
                    }

                    public void viaQualifiedAnonField() {
                        self().new Inner() {
                            void invoke() {
                                greetingService.greet();
                            }
                        };
                    }
                }
                """;

        Map<String, String> files = Map.of(
                "org/springframework/stereotype/Service.java", serviceAnno,
                "org/springframework/beans/factory/annotation/Qualifier.java", qualifierAnno,
                "example/GreetingService.java", greetingIface,
                "example/PrimaryGreeting.java", primaryImpl,
                "example/SecondaryGreeting.java", secondaryImpl,
                "example/GreetingController.java", caller);
        for (Map.Entry<String, String> entry : files.entrySet()) {
            write(workspace, entry.getKey(), entry.getValue());
        }
        compile(temp.resolve("v8-build"), classes, List.of(), files);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        String lambdaCaller = "java:example.GreetingController#viaTernaryLambda(java.util.function.Function)";
        assertEdge(ran, lambdaCaller, "java:example.GreetingService#greet()");
        assertEdge(ran, lambdaCaller, "java:example.PrimaryGreeting#greet()");
        assertEdge(ran, lambdaCaller, "java:example.SecondaryGreeting#greet()");
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        lambdaCaller.equals(e.get("callerMethodId"))
                                && "java:example.PrimaryGreeting#greet()".equals(e.get("calleeMethodId"))
                                && List.of("sootup").equals(AnalysisTestSupport.metadataOf(e).get("provenance"))),
                () -> "expected sootup candidate edge from javac-resolved interface call: " + ran.byType("callEdge"));

        // Spring DI 注入点 (GreetingController.greetingService) に対しても宣言 edge + 候補 edge が出る。
        assertEdge(ran, "java:example.GreetingController$1#invoke()", "java:example.GreetingService#greet()");
        assertEdge(ran, "java:example.GreetingController$1#invoke()", "java:example.PrimaryGreeting#greet()");
    }

    @Test
    @DisplayName("javac が利用できないとき、fatal にせず omission の無い JAVA_JAVAC_UNAVAILABLE warning を出して既存の JavaParser 経路で継続する")
    void unavailableJavacEmitsAdvisoryWarningWithoutOmissionAndContinuesWithJavaParser() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v9-ws")).toRealPath();
        write(workspace, "example/Simple.java", """
                package example;
                public class Simple {
                    void a() { b(); }
                    void b() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace,
                AnalysisTestSupport.classpathMetadata(),
                (ws, ctx, files, depRoots, outputs) -> JavacCallIndex.unavailable("simulated JRE without javac"));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:example.Simple#a()", "java:example.Simple#b()");
        List<Map<String, Object>> javacWarnings = ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_JAVAC_UNAVAILABLE".equals(d.get("code")))
                .toList();
        assertEquals(1, javacWarnings.size(), () -> "expected 1 JAVA_JAVAC_UNAVAILABLE warning: " + ran.byType("diagnostic"));
        assertEquals("warning", javacWarnings.get(0).get("severity"));
        assertNull(javacWarnings.get(0).get("omission"), "JAVA_JAVAC_UNAVAILABLE must not set omission");
    }

    @Test
    @DisplayName("javac 索引と位置が一致しない call site があるとき、fatal にせず既存経路へフォールバックし callSites= 行に不一致件数を出力する")
    void positionMismatchFallsBackToExistingPathAndReportsCountInCallSitesSummary() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v10-ws")).toRealPath();
        write(workspace, "example/Mismatch.java", """
                package example;
                public class Mismatch {
                    void a() { b(); c(); }
                    void b() {}
                    void c() {}
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace,
                AnalysisTestSupport.classpathMetadata(),
                (ws, ctx, files, depRoots, outputs) -> JavacCallIndex.forTesting(Set.of(), Map.of()));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:example.Mismatch#a()", "java:example.Mismatch#b()");
        assertEdge(ran, "java:example.Mismatch#a()", "java:example.Mismatch#c()");
        assertTrue(ran.stderr().contains("javacMismatch=2"), () -> "expected javacMismatch=2 in stderr: " + ran.stderr());
    }

    @Test
    @DisplayName("マルチモジュール構成で依存 module の呼び出しは javac 経路で解決され、非依存 module には誤って結び付かない")
    void multiModuleJavacResolvesDependentModuleAndDoesNotBindUnrelatedModule() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v11-ws")).toRealPath();
        Path libDir = Files.createDirectories(workspace.resolve("lib"));
        Path libSrc = Files.createDirectories(libDir.resolve("src/main/java"));
        Path libClasses = Files.createDirectories(libDir.resolve("build/classes/java/main"));

        Path appDir = Files.createDirectories(workspace.resolve("app"));
        Path appSrc = Files.createDirectories(appDir.resolve("src/main/java"));
        Path appClasses = Files.createDirectories(appDir.resolve("build/classes/java/main"));

        Path otherDir = Files.createDirectories(workspace.resolve("other"));
        Path otherSrc = Files.createDirectories(otherDir.resolve("src/main/java"));
        Path otherClasses = Files.createDirectories(otherDir.resolve("build/classes/java/main"));

        String libSource = """
                package com.example.lib;
                public class Item {
                    private String code;
                }
                """;
        String libCompiled = """
                package com.example.lib;
                public class Item {
                    private String code;
                    public String pick(String s) { return s; }
                    public String pick(Object o) { return String.valueOf(o); }
                }
                """;
        String appSource = """
                package com.example.app;
                import com.example.lib.Item;
                import java.util.function.Function;
                public class App {
                    Function<Item, String> resolve(Function<Item, String> given) {
                        return given != null ? given : item -> item.pick("ok");
                    }
                }
                """;
        String otherSource = """
                package com.example.other;
                public class Unrelated {
                    public void isolated() {}
                }
                """;

        write(libSrc, "com/example/lib/Item.java", libSource);
        write(appSrc, "com/example/app/App.java", appSource);
        write(otherSrc, "com/example/other/Unrelated.java", otherSource);

        compile(temp.resolve("v11-lib-build"), libClasses, List.of(), Map.of("com/example/lib/Item.java", libCompiled));
        compile(temp.resolve("v11-app-build"), appClasses, List.of(libClasses), Map.of("com/example/app/App.java", appSource));
        compile(temp.resolve("v11-other-build"), otherClasses, List.of(), Map.of("com/example/other/Unrelated.java", otherSource));

        List<MultiContextAnalysisTestSupport.Project> projects = List.of(
                new MultiContextAnalysisTestSupport.Project(":lib", libDir, List.of(libSrc), List.of(), List.of(libClasses), List.of()),
                new MultiContextAnalysisTestSupport.Project(":app", appDir, List.of(appSrc), List.of(libClasses), List.of(appClasses), List.of(":lib")),
                new MultiContextAnalysisTestSupport.Project(":other", otherDir, List.of(otherSrc), List.of(), List.of(otherClasses), List.of()));

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, projects, new LinkedHashMap<>());

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertEdge(ran, "java:com.example.app.App#resolve(java.util.function.Function)",
                "java:com.example.lib.Item#pick(java.lang.String)");
        assertTrue(ran.byType("callEdge").stream()
                        .noneMatch(e -> String.valueOf(e.get("calleeMethodId")).contains("Unrelated")),
                () -> "must not bind to unrelated module: " + ran.byType("callEdge"));
    }

    private static Path packJar(Path classesDir, Path jarPath) throws Exception {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(jarPath));
             Stream<Path> files = Files.walk(classesDir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String entryName = classesDir.relativize(file).toString().replace('\\', '/');
                jar.putNextEntry(new JarEntry(entryName));
                Files.copy(file, jar);
                jar.closeEntry();
            }
        }
        return jarPath;
    }

    private static void assertEdge(AnalysisTestSupport.Ran ran, String caller, String callee) {
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        caller.equals(e.get("callerMethodId")) && callee.equals(e.get("calleeMethodId"))),
                () -> "missing edge " + caller + " -> " + callee + " in " + ran.byType("callEdge"));
    }

    private static Map<String, Object> node(AnalysisTestSupport.Ran ran, String methodId) {
        return ran.byType("methodSymbol").stream()
                .filter(n -> methodId.equals(n.get("methodId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing node " + methodId + " in " + ran.byType("methodSymbol")));
    }

    private static SourceSetAnalysisContext contextFor(
            Path root, List<Path> classpath, List<Path> classesOutputs, String major, boolean preview) {
        return new SourceSetAnalysisContext(
                SourceSetAnalysisContext.EXPLICIT_CONTEXT_ID,
                List.of(root),
                classpath,
                classesOutputs,
                List.of(),
                ParserConfiguration.LanguageLevel.JAVA_25,
                major,
                preview);
    }

    private static Path write(Path root, String relative, String content) throws Exception {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file.toRealPath();
    }

    private static void compile(Path buildDir, Path classesDir, List<Path> classpath, Map<String, String> sources)
            throws Exception {
        List<String> args = new ArrayList<>(List.of("--release", "25", "-d", classesDir.toString()));
        if (!classpath.isEmpty()) {
            args.add("-cp");
            args.add(String.join(java.io.File.pathSeparator, classpath.stream().map(Path::toString).toList()));
        }
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = buildDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            args.add(file.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new));
        assertEquals(0, rc, () -> "compile failed: " + err.toString(StandardCharsets.UTF_8));
    }
}
