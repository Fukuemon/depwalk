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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Writer;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

        // .class が無いと、明示の constructor を持つクラスの constructor 呼び出しは解決しない。
        Path classes = Files.createDirectories(temp.resolve("pos-classes")).toRealPath();
        compile(temp.resolve("pos-build"), classes, List.of(), Map.of("example/Pos.java", source));
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(), List.of(classes), "25", false);
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(classes));

        assertTrue(index.isAvailable(), () -> "unavailable: " + index.unavailableReason());
        CallSiteInventory inventory = new CallSiteInventory(workspace);
        CompilationUnit cu = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25))
                .parse(file).getResult().orElseThrow();
        inventory.accept(cu);

        assertFalse(inventory.ids().isEmpty());
        Map<String, List<String>> targetsByLineAndKind = new LinkedHashMap<>();
        for (CallSiteId id : inventory.ids()) {
            JavacCallIndex.SiteKey key = new JavacCallIndex.SiteKey(
                    id.path(), id.beginLine(), id.beginColumn(), id.endLine(), id.endColumn(), id.callKind());
            index.observeSite(key);
            JavacCallIndex.ResolvedCall resolved = index.find(key)
                    .orElseThrow(() -> new AssertionError("missing resolved call for " + key));
            String sig = resolved.declaringTypeBinaryName() + "#" + resolved.methodName()
                    + "(" + String.join(",", resolved.erasedParameterTypes()) + ")";
            targetsByLineAndKind.computeIfAbsent(id.beginLine() + ":" + id.callKind(), ignored -> new ArrayList<>())
                    .add(sig);
        }
        assertEquals(0, index.mismatchCount(), () -> "mismatched sites: " + index.mismatchedSites());
        assertEquals(List.of("example.Pos$Sub#<init>(int)"),
                targetsByLineAndKind.get("11:EXPLICIT_CONSTRUCTOR_INVOCATION"));
        assertEquals(List.of("example.Pos$Base#<init>(int)"),
                targetsByLineAndKind.get("12:EXPLICIT_CONSTRUCTOR_INVOCATION"));
        assertEquals(List.of("example.Pos$Base$Inner#<init>(int)"),
                targetsByLineAndKind.get("15:EXPLICIT_CONSTRUCTOR_INVOCATION"));
        assertEquals(Set.of("example.Pos#a()", "example.Pos#b(example.Pos)", "example.Pos#c()"),
                Set.copyOf(targetsByLineAndKind.get("21:METHOD_CALL")));
        assertEquals(List.of("example.Pos#c()"),
                targetsByLineAndKind.get("22:METHOD_REFERENCE"));
        assertEquals(List.of("example.Pos$Base#<init>(int)"),
                targetsByLineAndKind.get("23:OBJECT_CREATION"));
        assertEquals(List.of("example.Pos$Base$Inner#<init>(int)"),
                targetsByLineAndKind.get("24:OBJECT_CREATION"));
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
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(classes));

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
                workspace, ctx, List.of(ownerFile, callerFile),
                JavacCallIndex.pathsByReal(List.of(ownerFile, callerFile)), List.of(), List.of(), List.of(classes));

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
        JavacCallIndex index = JavacCallIndex.buildDefault(workspace, ctx, List.of(sampleFile), JavacCallIndex.pathsByReal(List.of(sampleFile)), List.of(), List.of(), List.of());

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
        Path classes = Files.createDirectories(temp.resolve("anon-classes")).toRealPath();
        compile(temp.resolve("anon-build"), classes, List.of(), Map.of("example/Anon.java", Files.readString(file)));
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(classes), List.of(classes), "25", false);
        JavacCallIndex index =
                JavacCallIndex.buildDefault(workspace, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(classes));

        assertTrue(index.isAvailable());
        JavacCallIndex.SiteKey newKey = new JavacCallIndex.SiteKey(
                "example/Anon.java", 5, 16, 7, 9, CallSiteId.CallKind.OBJECT_CREATION);
        JavacCallIndex.ResolvedCall resolved = index.find(newKey).orElseThrow();
        assertTrue(resolved.constructor());
        assertEquals("java.util.HashMap", resolved.declaringTypeBinaryName());
        assertNull(resolved.declaringSourceFile());
    }

    @ParameterizedTest(name = "wrapped={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("索引の構築中の StackOverflowError は、包まれていてもいなくても JAVA_JAVAC_UNAVAILABLE の warning で解析を続ける")
    void stackOverflowWhileIndexingContinuesWithWarning(boolean wrapped) throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("overflow-ws")).toRealPath();
        write(workspace, "example/A.java", "package example; class A { void run() { target(); } void target() {} }");
        JavaCompiler real = ToolProvider.getSystemJavaCompiler();
        JavaCompiler overflowing = (JavaCompiler) Proxy.newProxyInstance(
                JavaCompiler.class.getClassLoader(), new Class<?>[] {JavaCompiler.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getTask")) {
                        // 包んだ形は、javac の API が自分の中の StackOverflowError を返す形と同じである。
                        if (wrapped) {
                            throw new IllegalStateException(new StackOverflowError());
                        }
                        throw new StackOverflowError();
                    }
                    return method.invoke(real, args);
                });
        Map<String, Object> metadata = new LinkedHashMap<>(AnalysisTestSupport.classpathMetadata());

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace, metadata,
                (root, context, files, pathsByReal, dependencyRoots, relocatedRoots, outputs) ->
                        JavacCallIndex.buildWithCompiler(root, context, files, pathsByReal, dependencyRoots,
                                relocatedRoots, outputs, () -> overflowing));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_JAVAC_UNAVAILABLE".equals(d.get("code")) && "warning".equals(d.get("severity"))),
                () -> "expected JAVA_JAVAC_UNAVAILABLE: " + ran.byType("diagnostic"));
        assertTrue(ran.byType("callEdge").stream().anyMatch(e ->
                        "java:example.A#target()".equals(e.get("calleeMethodId"))),
                () -> "expected run() -> target(): " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName("JavaCompiler が null または例外を投げるとき、および非対応 release のときは fatal にせず利用不可の索引を返す")
    void unavailableCompilerOrUnsupportedReleaseReturnsUnavailableIndex() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("unavail-ws")).toRealPath();
        Path file = write(workspace, "example/A.java", "package example; class A {}");

        SourceSetAnalysisContext ctx25 = contextFor(workspace, List.of(), List.of(), "25", false);
        JavacCallIndex nullCompiler = JavacCallIndex.buildWithCompiler(
                workspace, ctx25, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(), () -> null);
        assertFalse(nullCompiler.isAvailable());
        assertNotNull(nullCompiler.unavailableReason());

        JavacCallIndex throwingCompiler = JavacCallIndex.buildWithCompiler(
                workspace, ctx25, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(),
                () -> { throw new IllegalStateException("boom"); });
        assertFalse(throwingCompiler.isAvailable());
        assertNotNull(throwingCompiler.unavailableReason());

        SourceSetAnalysisContext ctx7 = contextFor(workspace, List.of(), List.of(), "7", false);
        JavacCallIndex oldRelease = JavacCallIndex.buildDefault(workspace, ctx7, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of());
        assertFalse(oldRelease.isAvailable());
        assertNotNull(oldRelease.unavailableReason());

        SourceSetAnalysisContext ctx21Preview = contextFor(workspace, List.of(), List.of(), "21", true);
        JavacCallIndex mismatchedPreview = JavacCallIndex.buildDefault(
                workspace, ctx21Preview, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of());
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

                    class Inner {}
                    SourceDecls self() { return this; }

                    void invokeAll(Function<SourceDecls, Void> given) {
                        Function<SourceDecls, Void> f = given != null ? given : s -> {
                            s.scheduledTask();
                            new Explicit("a", 1L);
                            new Box("b");
                            return null;
                        };
                        // 修飾付き new 匿名クラス本体内の呼び出しは JavaParser が StackOverflowError で失敗し、
                        // javac 経路で SourceMethodIndex を経由して解決される。
                        Object anon = self().new Inner() {
                            void go() { helper(); }
                            void helper() {}
                        };
                    }
                }
                """;
        write(workspace, "org/springframework/scheduling/annotation/Scheduled.java", scheduledAnno);
        write(workspace, "example/SourceDecls.java", source);

        // javac 無しでは匿名クラス本体内の helper() が JavaParser で解決できないことを確認し、
        // 下の通常実行で確実に javac 経路を通ることを担保する。
        Map<String, Object> allowIncompleteMeta = AnalysisTestSupport.classpathMetadata();
        allowIncompleteMeta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran withoutJavac = AnalysisTestSupport.runWithJavacIndexBuilder(
                workspace,
                allowIncompleteMeta,
                (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("test"));
        assertTrue(withoutJavac.byType("callEdge").stream().noneMatch(e ->
                        "java:example.SourceDecls$1#helper()".equals(e.get("calleeMethodId"))),
                () -> "expected JavaParser alone not to resolve qualified-anon helper(): " + withoutJavac.records());

        // .class が無いと、明示の constructor を持つクラスの constructor 呼び出しは解決しない。
        Path classes = Files.createDirectories(temp.resolve("decls-classes")).toRealPath();
        compile(temp.resolve("decls-build"), classes, List.of(), Map.of(
                "org/springframework/scheduling/annotation/Scheduled.java", scheduledAnno,
                "example/SourceDecls.java", source));
        AnalysisTestSupport.Ran ran =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));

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
        assertNull(AnalysisTestSupport.metadataOf(anonHelper).get("declarationOrigin"), anonHelper.toString());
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
                (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.unavailable("simulated JRE without javac"));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:example.Simple#a()", "java:example.Simple#b()");
        List<Map<String, Object>> javacWarnings = ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_JAVAC_UNAVAILABLE".equals(d.get("code")))
                .toList();
        assertEquals(1, javacWarnings.size(), () -> "expected 1 JAVA_JAVAC_UNAVAILABLE warning: " + ran.byType("diagnostic"));
        assertEquals("warning", javacWarnings.get(0).get("severity"));
        assertNull(javacWarnings.get(0).get("omission"), "JAVA_JAVAC_UNAVAILABLE must not set omission");
        assertTrue(ran.stderr().contains("javacMismatch=unavailable"),
                () -> "unavailable javac must report javacMismatch=unavailable: " + ran.stderr());
        assertFalse(ran.stderr().contains("javacMismatch=0"),
                () -> "unavailable javac must not report javacMismatch=0: " + ran.stderr());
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
                (ws, ctx, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.forTesting(Set.of(), Map.of()));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:example.Mismatch#a()", "java:example.Mismatch#b()");
        assertEdge(ran, "java:example.Mismatch#a()", "java:example.Mismatch#c()");
        assertTrue(ran.stderr().contains("javacMismatch=2"), () -> "expected javacMismatch=2 in stderr: " + ran.stderr());
    }

    @Test
    @DisplayName("マルチモジュール構成で依存 module の呼び出しは javac 経路で解決され、非依存 module の同名クラスには結び付かず、自動 discovery と明示指定で同値になる")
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
        String libDup = """
                package com.example.shared;
                public class Dup {
                    public String fromLib() { return "lib"; }
                }
                """;
        String otherSource = """
                package com.example.other;
                public class Unrelated {
                    public String fromOther() { return "other"; }
                }
                """;
        String appSource = """
                package com.example.app;
                import com.example.lib.Item;
                import com.example.shared.Dup;
                import java.util.function.Function;
                public class App {
                    Function<Item, String> resolve(Function<Item, String> given) {
                        return given != null ? given : item -> item.pick("ok");
                    }
                    Function<Dup, String> callShared(Function<Dup, String> given) {
                        return given != null ? given : dup -> dup.fromLib();
                    }
                }
                """;

        write(libSrc, "com/example/lib/Item.java", libSource);
        write(libSrc, "com/example/shared/Dup.java", libDup);
        write(appSrc, "com/example/app/App.java", appSource);
        write(otherSrc, "com/example/other/Unrelated.java", otherSource);

        compile(temp.resolve("v11-lib-build"), libClasses, List.of(), Map.of(
                "com/example/lib/Item.java", libCompiled,
                "com/example/shared/Dup.java", libDup));
        compile(temp.resolve("v11-app-build"), appClasses, List.of(libClasses), Map.of(
                "com/example/app/App.java", appSource));
        compile(temp.resolve("v11-other-build"), otherClasses, List.of(), Map.of(
                "com/example/other/Unrelated.java", otherSource));

        // 1. 自動 discovery (lib + app + 非依存 other): app は依存先 lib へ解決し、非依存 other は混入しない。
        List<MultiContextAnalysisTestSupport.Project> projectsWithOther = List.of(
                new MultiContextAnalysisTestSupport.Project(":lib", libDir, List.of(libSrc), List.of(), List.of(libClasses), List.of()),
                new MultiContextAnalysisTestSupport.Project(":app", appDir, List.of(appSrc), List.of(libClasses), List.of(appClasses), List.of(":lib")),
                new MultiContextAnalysisTestSupport.Project(":other", otherDir, List.of(otherSrc), List.of(), List.of(otherClasses), List.of()));
        AnalysisTestSupport.Ran ranWithOther = MultiContextAnalysisTestSupport.run(workspace, projectsWithOther, new LinkedHashMap<>());

        assertEquals(0, ranWithOther.exitCode(), () -> ranWithOther.stderr() + ranWithOther.records());
        assertTrue(ranWithOther.stderr().contains("silentOmission=0"), ranWithOther.stderr());
        assertTrue(ranWithOther.stderr().contains("javacMismatch=0"), ranWithOther.stderr());
        assertEdge(ranWithOther, "java:com.example.app.App#resolve(java.util.function.Function)",
                "java:com.example.lib.Item#pick(java.lang.String)");
        assertEdge(ranWithOther, "java:com.example.app.App#callShared(java.util.function.Function)",
                "java:com.example.shared.Dup#fromLib()");
        assertTrue(ranWithOther.byType("callEdge").stream()
                        .noneMatch(e -> String.valueOf(e.get("calleeMethodId")).contains("Unrelated")),
                () -> "must not bind to unrelated module: " + ranWithOther.byType("callEdge"));

        // 2. 非依存 module (other) にあるクラスを app が呼んだ場合、隔離により解決されず未解決になる
        // (隔離を外すと other の Dup#fromOther() に結び付いて exitCode=0 になりこの検証が失敗する)。
        Path isoWorkspace = Files.createDirectories(temp.resolve("v11-iso-ws")).toRealPath();
        Path isoAppDir = Files.createDirectories(isoWorkspace.resolve("app"));
        Path isoAppSrc = Files.createDirectories(isoAppDir.resolve("src/main/java"));
        Path isoOtherDir = Files.createDirectories(isoWorkspace.resolve("other"));
        Path isoOtherSrc = Files.createDirectories(isoOtherDir.resolve("src/main/java"));
        Path isoOtherClasses = Files.createDirectories(isoOtherDir.resolve("build/classes/java/main"));
        String otherDup = """
                package com.example.shared;
                public class Dup {
                    public String fromOther() { return "other"; }
                }
                """;
        write(isoAppSrc, "com/example/app/BadApp.java", """
                package com.example.app;
                import com.example.shared.Dup;
                import java.util.function.Function;
                public class BadApp {
                    Function<Dup, String> bad(Function<Dup, String> given) {
                        return given != null ? given : dup -> dup.fromOther();
                    }
                }
                """);
        write(isoOtherSrc, "com/example/shared/Dup.java", otherDup);
        compile(temp.resolve("v11-iso-other-build"), isoOtherClasses, List.of(), Map.of(
                "com/example/shared/Dup.java", otherDup));
        List<MultiContextAnalysisTestSupport.Project> isoProjects = List.of(
                new MultiContextAnalysisTestSupport.Project(":app", isoAppDir, List.of(isoAppSrc), List.of(), List.of(), List.of()),
                new MultiContextAnalysisTestSupport.Project(":other", isoOtherDir, List.of(isoOtherSrc), List.of(), List.of(isoOtherClasses), List.of()));
        AnalysisTestSupport.Ran isoRan = MultiContextAnalysisTestSupport.run(isoWorkspace, isoProjects, new LinkedHashMap<>());
        assertEquals(1, isoRan.exitCode(), () -> "call to unrelated module must fail strict analysis: " + isoRan.records());
        assertTrue(isoRan.byType("error").stream().anyMatch(e -> "JAVA_INCOMPLETE_ANALYSIS".equals(e.get("code"))),
                () -> "expected JAVA_INCOMPLETE_ANALYSIS: " + isoRan.records());

        // 3. 同じ依存モジュール構成 (lib + app) で、自動 discovery と明示 sourceRoots 指定が同値の callEdge になる。
        List<MultiContextAnalysisTestSupport.Project> discoveredProjects = List.of(
                new MultiContextAnalysisTestSupport.Project(":lib", libDir, List.of(libSrc), List.of(), List.of(libClasses), List.of()),
                new MultiContextAnalysisTestSupport.Project(":app", appDir, List.of(appSrc), List.of(libClasses), List.of(appClasses), List.of(":lib")));
        AnalysisTestSupport.Ran discovered = MultiContextAnalysisTestSupport.run(workspace, discoveredProjects, new LinkedHashMap<>());
        AnalysisTestSupport.Ran explicit = AnalysisTestSupport.run(
                workspace,
                List.of("lib/src/main/java", "app/src/main/java"),
                AnalysisTestSupport.classpathMetadata(libClasses.toString(), appClasses.toString()));

        assertEquals(0, discovered.exitCode(), () -> discovered.stderr() + discovered.records());
        assertEquals(0, explicit.exitCode(), () -> explicit.stderr() + explicit.records());
        Set<String> discoveredEdges = edgeSignatures(discovered);
        Set<String> explicitEdges = edgeSignatures(explicit);
        assertEquals(discoveredEdges, explicitEdges,
                () -> "discovered vs explicit edges diverged: " + discoveredEdges + " vs " + explicitEdges);
    }

    @Test
    @DisplayName("観点 5: 外部 jar にのみ存在する同名クラスのメソッド呼び出しはスタブ注入や偽 edge を行わず JAVA_INCOMPLETE_ANALYSIS になる")
    void externalJarOnlySameNameClassIsNotStubbedAndFailsIncompleteAnalysis() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("v5-ext-ws")).toRealPath();
        Path extClasses = Files.createDirectories(temp.resolve("v5-ext-classes")).toRealPath();
        compile(temp.resolve("v5-ext-build"), extClasses, List.of(), Map.of(
                "example/Target.java", """
                        package example;
                        public class Target {
                            public String extOnly() { return "ext"; }
                        }
                        """));
        Path extJar = packJar(extClasses, temp.resolve("v5-ext.jar"));

        // ソースの Target は extOnly() を持たず、projectOutputs は空で、同名クラスは外部 jar にのみある。
        write(workspace, "example/Target.java", "package example; public class Target {}");
        write(workspace, "example/Caller.java", """
                package example;
                import java.util.function.Function;
                public class Caller {
                    Function<Target, String> run(Function<Target, String> given) {
                        return given != null ? given : t -> t.extOnly();
                    }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(extJar.toString()));
        assertEquals(1, ran.exitCode(), () -> "external jar only member must not be stubbed: " + ran.records());
        assertTrue(ran.byType("error").stream().anyMatch(e -> "JAVA_INCOMPLETE_ANALYSIS".equals(e.get("code"))),
                () -> "expected JAVA_INCOMPLETE_ANALYSIS: " + ran.records());
    }

    @Test
    @DisplayName("must-5 / 観点 6: 副作用のある javac Plugin を含む jar が classpath にあっても、static 初期化・autoStart・init のどれも実行されない")
    void javacPluginOnClasspathIsNotExecuted() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("plugin-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("plugin-project-classes")).toRealPath();
        Path marker = temp.resolve("plugin-executed.marker").toAbsolutePath();
        Path pluginClasses = Files.createDirectories(temp.resolve("plugin-classes"));

        String pluginSource = """
                package plug;
                import com.sun.source.util.JavacTask;
                import com.sun.source.util.Plugin;
                import java.io.IOException;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.nio.file.StandardOpenOption;

                public class SideEffectPlugin implements Plugin {
                    static { mark("static-init"); }
                    private static void mark(String phase) {
                        try {
                            Files.writeString(Path.of("%s"), phase + "\\n",
                                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }
                    @Override public String getName() { return "SideEffectPlugin"; }
                    @Override public boolean autoStart() { mark("autoStart"); return true; }
                    @Override public void init(JavacTask task, String... args) { mark("init"); }
                }
                """.formatted(marker.toString().replace("\\", "\\\\"));
        compile(temp.resolve("plugin-build"), pluginClasses, List.of(),
                Map.of("plug/SideEffectPlugin.java", pluginSource));

        Path pluginJar = temp.resolve("side-effect-plugin.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(pluginJar))) {
            jar.putNextEntry(new JarEntry("plug/SideEffectPlugin.class"));
            jar.write(Files.readAllBytes(pluginClasses.resolve("plug/SideEffectPlugin.class")));
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("META-INF/services/com.sun.source.util.Plugin"));
            jar.write("plug.SideEffectPlugin\n".getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }

        String sampleSource = """
                package example;
                public class Sample {
                    void a() { b(); }
                    void b() {}
                }
                """;
        write(workspace, "example/Sample.java", sampleSource);
        // projectOutputs を非空にして GeneratedMemberStubber の javac 起動経路も確実に通す。
        compile(temp.resolve("plugin-sample-build"), classes, List.of(),
                Map.of("example/Sample.java", sampleSource));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(classes.toString(), pluginJar.toString()));

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertFalse(Files.exists(marker),
                () -> "javac plugin must not run (found marker: " + safeRead(marker) + ")");
    }

    @Test
    @DisplayName("must-1: 引数の型の継承元が欠けているとき (直接・配列・型引数・型変数境界・交差型)、誤った overload edge を出さず未解決になる")
    void argumentWithBrokenSupertypeHierarchyIsRejectedAcrossTypeForms() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("must1-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("must1-lib-classes")).toRealPath();
        compile(temp.resolve("must1-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/Missing.java", "package lib; public class Missing extends Base {}",
                "lib/Mid.java", "package lib; public class Mid extends Missing {}"));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("must1-lib.jar"));

        write(workspace, "a/Derived.java", "package a; public class Derived extends lib.Mid {}");
        write(workspace, "a/A.java", """
                package a;
                import java.util.List;
                public class A {
                    void f(Object o) {}
                    void f(lib.Base b) {}
                    void fArr(Object[] o) {}
                    void fArr(lib.Base[] b) {}
                    void fList(Object o) {}
                    void fList(List<? extends lib.Base> b) {}
                    void direct() { f(new Derived()); }
                    void array() { fArr(new Derived[0]); }
                    void typeArg(List<Derived> xs) { fList(xs); }
                    <T extends Derived> void typeVar(T t) { f(t); }
                    void intersection(Object raw) { f((Derived & Runnable) raw); }
                }
                """);

        // strict モードでは JAVA_INCOMPLETE_ANALYSIS で失敗する。
        AnalysisTestSupport.Ran strict = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(libJar.toString()));
        assertEquals(1, strict.exitCode(), () -> "must fail strict analysis: " + strict.records());
        assertTrue(strict.byType("error").stream().anyMatch(e -> "JAVA_INCOMPLETE_ANALYSIS".equals(e.get("code"))),
                () -> "expected JAVA_INCOMPLETE_ANALYSIS: " + strict.records());

        // allowIncompleteAnalysis=true でも誤った Object 系 overload への edge を 1 件も出さない。
        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran allowed = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, allowed.exitCode(), () -> allowed.stderr() + allowed.records());
        assertTrue(allowed.byType("callEdge").stream().noneMatch(e ->
                        "java:a.A#f(java.lang.Object)".equals(e.get("calleeMethodId"))
                                || "java:a.A#fArr(java.lang.Object[])".equals(e.get("calleeMethodId"))
                                || "java:a.A#fList(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "must not emit wrong Object overload edge: " + allowed.byType("callEdge"));
        assertTrue(allowed.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")) && "call".equals(d.get("omission"))),
                () -> "expected unresolved call diagnostics: " + allowed.byType("diagnostic"));
    }

    @Test
    @DisplayName("must-2: 引数の lambda 本体や method reference にエラーがあるとき、誤った overload edge を出さず未解決になる")
    void lambdaBodyOrMethodRefWithErrorRejectsWrongOverload() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("must2-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("must2-lib-classes")).toRealPath();
        compile(temp.resolve("must2-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/Missing.java", "package lib; public class Missing extends Base { public void foo() {} }"));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("must2-lib.jar"));

        write(workspace, "a/A.java", """
                package a;
                public class A {
                    interface VoidOp { void go(); }
                    interface ObjOp { Object go(); }
                    void f(VoidOp o) {}
                    void f(ObjOp o) {}
                    lib.Missing m;
                    void viaLambda() { f(() -> m.foo()); }
                    void viaMethodRef() { f(m::foo); }
                }
                """);

        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:a.A#f(a.A$ObjOp)".equals(e.get("calleeMethodId"))
                                || "java:a.A#f(a.A$VoidOp)".equals(e.get("calleeMethodId"))),
                () -> "must not emit guessed overload edge when lambda/mref arg has error: " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:a.A#viaLambda()".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodCallExpr".equals(d.get("message"))),
                () -> "expected unresolved diagnostic for viaLambda f(...): " + ran.byType("diagnostic"));
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && "java:a.A#viaMethodRef()".equals(d.get("relatedMethodId"))
                                && "failed to resolve MethodCallExpr".equals(d.get("message"))),
                () -> "expected unresolved diagnostic for viaMethodRef f(...): " + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("must-3: 内側の囲みクラスや static import 側の囲みクラスの継承元が欠けているとき、無修飾呼び出しで外側メソッドへ誤った edge を出さない")
    void unqualifiedCallWithBrokenEnclosingHierarchyIsRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("must3-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("must3-lib-classes")).toRealPath();
        compile(temp.resolve("must3-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/Missing.java", "package lib; public class Missing extends Base { public Object foo(String s) { return s; } }",
                "lib/Mid.java", "package lib; public class Mid extends Missing {}"));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("must3-lib.jar"));

        write(workspace, "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }");
        write(workspace, "a/U.java", "package a; public class U { public static Object bar(String s) { return s; } }");
        write(workspace, "a/A.java", """
                package a;
                import static a.U.bar;
                import java.util.function.Function;
                public class A {
                    Object foo(String s) { return s; }
                    class In extends lib.Mid {
                        Function<Opt, Object> innerCall(Function<Opt, Object> g) {
                            return g != null ? g : o -> foo(o.s());
                        }
                    }
                    class StaticImportHolder extends lib.Mid {
                        Function<Opt, Object> staticImportCall(Function<Opt, Object> g) {
                            return g != null ? g : o -> bar(o.s());
                        }
                    }
                }
                """);

        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);

        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:a.A#foo(java.lang.String)".equals(e.get("calleeMethodId"))
                                || "java:a.U#bar(java.lang.String)".equals(e.get("calleeMethodId"))),
                () -> "must not bind unqualified call across broken enclosing hierarchy: " + ran.byType("callEdge"));
        assertTrue(ran.byType("diagnostic").stream().filter(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code")) && "call".equals(d.get("omission"))).count() >= 2,
                () -> "expected unresolved diagnostics for innerCall and staticImportCall: " + ran.byType("diagnostic"));
    }

    @Test
    @DisplayName("must-4 (1): 生成入れ子型の superclass・interfaces・型種別 (class/interface/enum) がスタブへ反映され正しい overload へ解決される")
    void generatedNestedTypeStubPreservesSuperclassInterfacesAndKinds() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("must4-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("must4-classes")).toRealPath();

        String opt = "package a; public class Opt { public String s() { return \"\"; } }";
        String base = "package a; public class Base {}";
        String baseIface = "package a; public interface BaseIface { String ping(); }";
        String marker = "package a; public interface Marker { int code(); }";
        String xSource = "package a; public class X {}";
        String xCompiled = """
                package a;
                public class X {
                    public static class Gen extends Base {}
                    public static interface GenIface extends BaseIface { String extra(); }
                    public static enum GenEnum implements Marker {
                        ONE;
                        @Override public int code() { return 1; }
                    }
                    public static Gen gen(Opt o) { return null; }
                    public static GenIface iface(Opt o) { return null; }
                    public static GenEnum kind(Opt o) { return GenEnum.ONE; }
                }
                """;
        String tSource = """
                package a;
                import java.util.function.Function;
                public class T {
                    static Object f(Object o) { return o; }
                    static Object f(Base b) { return b; }
                    static Object g(Object o) { return o; }
                    static Object g(BaseIface i) { return i; }
                    static Object h(Object o) { return o; }
                    static Object h(Marker m) { return m; }
                    Function<Opt, Object> runClass(Function<Opt, Object> fn) {
                        return fn != null ? fn : o -> f(X.gen(o));
                    }
                    Function<Opt, Object> runIface(Function<Opt, Object> fn) {
                        return fn != null ? fn : o -> g(X.iface(o));
                    }
                    Function<Opt, Object> runEnum(Function<Opt, Object> fn) {
                        return fn != null ? fn : o -> h(X.kind(o));
                    }
                }
                """;

        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/Base.java", base);
        write(workspace, "a/BaseIface.java", baseIface);
        write(workspace, "a/Marker.java", marker);
        write(workspace, "a/X.java", xSource);
        write(workspace, "a/T.java", tSource);

        compile(temp.resolve("must4-build"), classes, List.of(), Map.of(
                "a/Opt.java", opt,
                "a/Base.java", base,
                "a/BaseIface.java", baseIface,
                "a/Marker.java", marker,
                "a/X.java", xCompiled,
                "a/T.java", tSource));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertEdge(ran, "java:a.T#runClass(java.util.function.Function)", "java:a.T#f(a.Base)");
        assertEdge(ran, "java:a.T#runIface(java.util.function.Function)", "java:a.T#g(a.BaseIface)");
        assertEdge(ran, "java:a.T#runEnum(java.util.function.Function)", "java:a.T#h(a.Marker)");
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:a.T#f(java.lang.Object)".equals(e.get("calleeMethodId"))
                                || "java:a.T#g(java.lang.Object)".equals(e.get("calleeMethodId"))
                                || "java:a.T#h(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "must not degrade generated nested subtype to Object overload: " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName("must-4 (1): 正しくスタブに書けない生成入れ子型を使う呼び出しは javac 索引で採用しない")
    void unwritableGeneratedNestedTypeIsNotAdoptedByJavac() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("must4-bad-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("must4-bad-classes")).toRealPath();

        String opt = "package a; public class Opt {}";
        String xSource = "package a; public class X {}";
        String xCompiled = """
                package a;
                public class X {
                    public @interface GenAnno {}
                    public static GenAnno make(Opt o) { return null; }
                }
                """;
        String tSource = """
                package a;
                import java.util.function.Function;
                public class T {
                    static Object f(Object o) { return o; }
                    static Object f(java.lang.annotation.Annotation a) { return a; }
                    Function<Opt, Object> run(Function<Opt, Object> fn) {
                        return fn != null ? fn : o -> f(X.make(o));
                    }
                }
                """;
        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/X.java", xSource);
        write(workspace, "a/T.java", tSource);
        compile(temp.resolve("must4-bad-build"), classes, List.of(), Map.of(
                "a/Opt.java", opt,
                "a/X.java", xCompiled,
                "a/T.java", tSource));

        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        "java:a.T#f(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> "must not adopt call using unwritable generated nested type: " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName("imo-2: 引数あり生成 constructor をスタブに追加するときは、引数なしの生成 constructor も追加して new P() と P::new を解決する")
    void generatedNoArgsConstructorIsStubbedAlongsideParameterizedConstructor() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("imo2-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("imo2-classes")).toRealPath();

        String opt = "package a; public class Opt {}";
        String pSource = """
                package a;
                public class P {
                    private String n;
                }
                """;
        String pCompiled = """
                package a;
                public class P {
                    private String n;
                    public P() {}
                    public P(String n) { this.n = n; }
                    public P with(Opt o) { return this; }
                }
                """;
        String tSource = """
                package a;
                import java.util.function.Function;
                import java.util.function.Supplier;
                public class T {
                    Function<Opt, Object> run(Function<Opt, Object> g) {
                        return g != null ? g : o -> new P().with(o);
                    }
                    Supplier<P> ref(boolean c) {
                        return c ? () -> new P("a") : P::new;
                    }
                }
                """;

        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/P.java", pSource);
        write(workspace, "a/T.java", tSource);
        compile(temp.resolve("imo2-build"), classes, List.of(), Map.of(
                "a/Opt.java", opt,
                "a/P.java", pCompiled,
                "a/T.java", tSource));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertEdge(ran, "java:a.T#run(java.util.function.Function)", "java:a.P#<init>()");
        assertEdge(ran, "java:a.T#run(java.util.function.Function)", "java:a.P#with(a.Opt)");
        assertEdge(ran, "java:a.T#ref(boolean)", "java:a.P#<init>()");
        assertEdge(ran, "java:a.T#ref(boolean)", "java:a.P#<init>(java.lang.String)");
    }

    @Test
    @DisplayName("観点 9 / nits-1: javac の task.analyze 途中の RuntimeException や StackOverflowError で fatal にせず JAVA_JAVAC_UNAVAILABLE と javacMismatch=unavailable で継続する")
    void analyzeRuntimeExceptionAndStackOverflowFallBackWithWarning() throws Exception {
        // 1. task.analyze() 途中の RuntimeException をシミュレート。
        Path wsRuntime = Files.createDirectories(temp.resolve("v9-rt-ws")).toRealPath();
        Path file = write(wsRuntime, "example/Simple.java", """
                package example;
                public class Simple {
                    void a() { b(); }
                    void b() {}
                }
                """);
        SourceSetAnalysisContext ctx = contextFor(wsRuntime, List.of(), List.of(), "25", false);
        JavaCompiler delegate = ToolProvider.getSystemJavaCompiler();
        JavaCompiler failingAnalyzeCompiler = new FailingTaskCompiler(delegate, new IllegalStateException("analyze boom"));
        JavacCallIndex failedIndex = JavacCallIndex.buildWithCompiler(
                wsRuntime, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(), () -> failingAnalyzeCompiler);
        assertFalse(failedIndex.isAvailable());
        assertTrue(failedIndex.unavailableReason().contains("IllegalStateException"),
                () -> "expected failure class in reason: " + failedIndex.unavailableReason());

        // 2. task.analyze() 内で StackOverflowError (JDK が IllegalStateException でラップ) が起きたとき、
        // warning を出して JavaParser 経路で継続し javacMismatch=unavailable を出す。
        JavaCompiler soeAnalyzeCompiler = new FailingTaskCompiler(
                delegate, new IllegalStateException(new StackOverflowError("simulated javac stack overflow")));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.runWithJavacIndexBuilder(
                wsRuntime,
                AnalysisTestSupport.classpathMetadata(),
                (ws, context, files, all, depRoots, scanRoots, outputs) -> JavacCallIndex.buildWithCompiler(
                        ws, context, files, all, depRoots, scanRoots, outputs, () -> soeAnalyzeCompiler));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertEdge(ran, "java:example.Simple#a()", "java:example.Simple#b()");
        List<Map<String, Object>> warnings = ran.byType("diagnostic").stream()
                .filter(d -> "JAVA_JAVAC_UNAVAILABLE".equals(d.get("code")))
                .toList();
        assertEquals(1, warnings.size(), () -> "expected 1 JAVA_JAVAC_UNAVAILABLE warning: " + ran.byType("diagnostic"));
        assertNull(warnings.get(0).get("omission"));
        assertTrue(String.valueOf(warnings.get(0).get("message")).contains("StackOverflowError"),
                () -> "expected StackOverflowError in warning message: " + warnings.get(0));
        assertTrue(ran.stderr().contains("javacMismatch=unavailable"),
                () -> "expected javacMismatch=unavailable: " + ran.stderr());
    }

    @Test
    @DisplayName("imo-4: task.analyze が OutOfMemoryError を RuntimeException にラップして投げたとき、握りつぶさず OutOfMemoryError を再送出する")
    void wrappedOutOfMemoryErrorIsUnwrappedAndRethrown() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("imo4-ws")).toRealPath();
        Path file = write(workspace, "example/A.java", "package example; class A {}");
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(), List.of(), "25", false);
        JavaCompiler delegate = ToolProvider.getSystemJavaCompiler();
        JavaCompiler oomCompiler = new FailingTaskCompiler(
                delegate, new IllegalStateException(new OutOfMemoryError("simulated Java heap space")));

        OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, () -> JavacCallIndex.buildWithCompiler(
                workspace, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of(), () -> oomCompiler));
        assertTrue(thrown.getMessage().contains("simulated Java heap space"));
    }

    @Test
    @DisplayName("must-A: 継承元欠落の内側クラスからの無修飾 field・継承入れ子型・引数内無修飾呼び出しを外側へ誤解決せず、局所変数と引数は解決する")
    void unqualifiedFieldAndInheritedNestedTypeFromBrokenInnerClassAreRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("mustA-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("mustA-lib-classes")).toRealPath();
        compile(temp.resolve("mustA-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/P2.java", "package lib; public class P2 { public void go() {} }",
                "lib/Missing.java", """
                        package lib;
                        public class Missing extends Base {
                            public P2 x;
                            public static class Helper { public static Object go(String s) { return s; } }
                            public Object foo(String s) { return s; }
                        }
                        """,
                "lib/Mid.java", "package lib; public class Mid extends Missing {}"));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("mustA-lib.jar"));

        write(workspace, "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }");
        write(workspace, "a/A.java", """
                package a;
                import java.util.function.Function;
                public class A {
                    static class R1 { void go() {} }
                    public static class Helper { public static Object go(String s) { return s; } }
                    R1 x;
                    static Object h(Object o) { return o; }
                    static Object h(R1 o) { return o; }
                    Object foo(String s) { return s; }
                    class In extends lib.Mid {
                        void fieldRecv() { x.go(); }
                        void fieldArg() { h(x); }
                        Runnable fieldRef() { return x::go; }
                        Function<Opt, Object> nestedTypeCall(Function<Opt, Object> g) {
                            return g != null ? g : o -> Helper.go(o.s());
                        }
                        Function<String, Object> nestedTypeRef(Function<String, Object> g) {
                            return g != null ? g : Helper::go;
                        }
                        Function<Opt, Object> argUnqualifiedCall(Function<Opt, Object> g) {
                            return g != null ? g : o -> h(foo(o.s()));
                        }
                        void localAndParam(R1 param) {
                            R1 local = param;
                            local.go();
                            param.go();
                        }
                    }
                }
                """);

        // strict モードでは誤った edge を出して成功してはならない。
        AnalysisTestSupport.Ran strict = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(libJar.toString()));
        assertEquals(1, strict.exitCode(), () -> "must fail strict analysis: " + strict.records());
        assertTrue(strict.byType("error").stream().anyMatch(e -> "JAVA_INCOMPLETE_ANALYSIS".equals(e.get("code"))),
                () -> "expected JAVA_INCOMPLETE_ANALYSIS: " + strict.records());

        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        // 外側 A の field / Helper / foo へ誤って結び付かず、診断と silentOmission=0 が残ること (nits-E)。
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#fieldRecv()", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#fieldArg()", "java:a.A#h(a.A$R1)");
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#fieldRef()", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#nestedTypeCall(java.util.function.Function)", "java:a.A$Helper#go(java.lang.String)");
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#nestedTypeRef(java.util.function.Function)", "java:a.A$Helper#go(java.lang.String)");
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#argUnqualifiedCall(java.util.function.Function)", "java:a.A#foo(java.lang.String)");
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#argUnqualifiedCall(java.util.function.Function)", "java:a.A#h(java.lang.Object)");

        // 一方、局所変数・メソッド引数・lambda 引数は対象外であり正しく解決される。
        // 不採用の呼び出しと同じ文にある o.s() も診断に残る。
        assertNoEdgeAndUnresolved(ran, "java:a.A$In#nestedTypeCall(java.util.function.Function)", "java:a.Opt#s()");
        assertEdge(ran, "java:a.A$In#localAndParam(a.A$R1)", "java:a.A$R1#go()");
    }

    @Test
    @DisplayName("must-B: 不採用呼び出しの戻り値を使う次呼び出し (6 形式・拡張 for の var・stale 由来) を不採用にし、型明示変数は対象外にする")
    void callsUsingReturnTypeOfRejectedCallAreRejectedAcrossAllForms() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("mustB-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("mustB-lib-classes")).toRealPath();
        compile(temp.resolve("mustB-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/Missing.java", "package lib; public class Missing extends Base { public void foo() {} }",
                "lib/Mid.java", "package lib; public class Mid extends Missing {}"));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("mustB-lib.jar"));

        Path staleClasses = Files.createDirectories(temp.resolve("mustB-stale-classes")).toRealPath();
        String staleSource = """
                package a;
                public class Stale {
                    public static A.R1 pick(Object o) { return null; }
                }
                """;
        String staleCompiled = """
                package a;
                public class Stale {
                    public static A.R1 pick(Object o) { return null; }
                    public static A.R2 pick(String o) { return null; }
                }
                """;
        String optSource = "package a; public class Opt { public String s() { return \"\"; } }";
        String derivedSource = "package a; public class Derived extends lib.Mid {}";
        String aSource = """
                package a;
                import java.util.List;
                import java.util.function.Function;
                public class A {
                    public interface VoidOp { void go(); }
                    public interface ObjOp { Object go(); }
                    public static class R1 {
                        public void go() {}
                        public void with(Function<String, Object> k) {}
                        public class In {}
                    }
                    public static class R2 {
                        public void go() {}
                        public void with(Function<Integer, Object> k) {}
                        public class In {}
                    }
                    static R1 f(Object o) { return null; }
                    static R2 f(lib.Base b) { return null; }
                    static List<R1> listOf(Object o) { return List.of(); }
                    static List<R2> listOf(lib.Base b) { return List.of(); }
                    static R1 fl(VoidOp o) { return null; }
                    static R2 fl(ObjOp o) { return null; }
                    static Object g(String s) { return null; }
                    static Object g(Integer i) { return null; }
                    lib.Missing m;

                    // 1. f(new Derived()).go()
                    void form1DirectRecv() { f(new Derived()).go(); }
                    // 2. var r = f(new Derived()); r.go();
                    void form2VarRecv() { var r = f(new Derived()); r.go(); }
                    // 3. f(new Derived()).with(v -> g(v))
                    void form3LambdaParam() { f(new Derived()).with(v -> g(v)); }
                    // 4. f(new Derived()).new In()
                    void form4QualifiedNew() { f(new Derived()).new In(); }
                    // 5. f(new Derived())::go
                    Runnable form5MethodRef() { return f(new Derived())::go; }
                    // 6. var r = fl(() -> m.foo()); r.go();
                    void form6VarOfLambdaError() { var r = fl(() -> m.foo()); r.go(); }
                    // 7. 拡張 for の var
                    void form7EnhancedForVar() { for (var r : listOf(new Derived())) { r.go(); } }
                    // 8. 型を明示した変数は対象外
                    void explicitTypedVar() { R1 r = f(new Derived()); r.go(); }
                    // 9. 古い .class (UnresolvableMember) で不採用になった呼び出しの戻り値連鎖
                    Function<Opt, Object> staleChain(Function<Opt, Object> given) {
                        return given != null ? given : o -> {
                            Stale.pick(o.s()).go();
                            var u = Stale.pick(o.s());
                            u.go();
                            return null;
                        };
                    }
                }
                """;
        write(workspace, "a/Opt.java", optSource);
        write(workspace, "a/Derived.java", derivedSource);
        write(workspace, "a/Stale.java", staleSource);
        write(workspace, "a/A.java", aSource);

        // Stale.class のみコンパイル済み projectOutputs に置く (A は Stale コンパイル用の最小定義でビルド)。
        compile(temp.resolve("mustB-stale-build"), staleClasses, List.of(), Map.of(
                "a/A.java", "package a; public class A { public static class R1 {} public static class R2 {} }",
                "a/Stale.java", staleCompiled));
        Files.delete(staleClasses.resolve("a/A.class"));
        Files.delete(staleClasses.resolve("a/A$R1.class"));
        Files.delete(staleClasses.resolve("a/A$R2.class"));

        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(staleClasses.toString(), libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        assertNoEdgeAndUnresolved(ran, "java:a.A#form1DirectRecv()", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form2VarRecv()", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form3LambdaParam()", "java:a.A$R1#with(java.util.function.Function)");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form3LambdaParam()", "java:a.A#g(java.lang.String)");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form4QualifiedNew()", "java:a.A$R1$In#<init>()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form5MethodRef()", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form6VarOfLambdaError()", "java:a.A$R2#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#form7EnhancedForVar()", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#staleChain(java.util.function.Function)", "java:a.A$R1#go()");
        assertNoEdgeAndUnresolved(ran, "java:a.A#staleChain(java.util.function.Function)", "java:a.Stale#pick(java.lang.Object)");
        // 型を明示した変数 R1 r は対象外であり R1#go() が解決される。
        assertEdge(ran, "java:a.A#explicitTypedVar()", "java:a.A$R1#go()");
    }

    @Test
    @DisplayName("古い .class (案 A)・must-C・nits-B: 同名・競合引数数や同単純名重複や書けないメンバーだけ不採用にし、同型の無関係メンバーは維持する")
    void staleOverloadSameSimpleNameAndUnwritableMembersAreRejectedSelectively() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("stale-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("stale-classes")).toRealPath();

        String opt = """
                package a;
                public class Opt {
                    public String s() { return ""; }
                    public b.D d() { return null; }
                }
                """;
        String aD = "package a; public class D {}";
        String bD = "package b; public class D {}";
        String sSource = """
                package a;
                public class S {
                    public S() {}
                    public S(Object o) {}
                    public static Object f(Object o) { return o; }
                    public static Object f(Object a, Object b) { return a; }
                    public static Object other(String s) { return s; }
                    public static Object v(Object... args) { return args; }
                    public Object inst(Object o) { return o; }
                }
                """;
        String sCompiled = """
                package a;
                public class S {
                    public S() {}
                    public S(Object o) {}
                    public S(String s) {}
                    public static Object f(Object o) { return o; }
                    public static Object f(String s) { return s; }
                    public static Object f(Object a, Object b) { return a; }
                    public static Object other(String s) { return s; }
                    public static Object v(Object... args) { return args; }
                    public static Object v(String... args) { return args; }
                    public Object inst(Object o) { return o; }
                    public Object inst(String s) { return s; }
                }
                """;
        String subSource = "package a; public class SubS extends S {}";
        String xSource = """
                package a;
                public class X {
                    public static Object m(D o) { return o; }
                    public static Object m(Object o) { return o; }
                    public static Object ok(String s) { return s; }
                }
                """;
        String xCompiled = """
                package a;
                public class X {
                    public static Object m(D o) { return o; }
                    public static Object m(b.D o) { return o; }
                    public static Object m(Object o) { return o; }
                    public static Object ok(String s) { return s; }
                }
                """;
        String tSource = """
                package a;
                import java.util.function.Function;
                import java.util.function.Supplier;
                public class T {
                    // JavaParser 経路の stale-overload は develop と同じ S#f(Object) のまま
                    Runnable jpPath(boolean c) { return c ? () -> S.f("x") : null; }
                    // stale-overload2: 競合 arity=1 は不採用、無関係な other / arity=2 は解決
                    Function<Opt, Object> staleMethod(Function<Opt, Object> g) {
                        return g != null ? g : o -> S.f(o.s());
                    }
                    Function<Opt, Object> unrelatedMembers(Function<Opt, Object> g) {
                        return g != null ? g : o -> {
                            S.other(o.s());
                            S.f(o.s(), o.s());
                            return new S();
                        };
                    }
                    // constructor と constructor reference
                    Function<Opt, Object> staleCtor(Function<Opt, Object> g) {
                        return g != null ? g : o -> new S(o.s());
                    }
                    Function<String, S> staleCtorRef(Function<String, S> g) {
                        return g != null ? g : S::new;
                    }
                    Supplier<S> okZeroCtorRef(Supplier<S> g) {
                        return g != null ? g : S::new;
                    }
                    // 可変長引数
                    Function<Opt, Object> staleVarargs(Function<Opt, Object> g) {
                        return g != null ? g : o -> S.v(o.s(), o.s());
                    }
                    // 継承した型からの呼び出しと method reference
                    Function<Opt, Object> inheritedStale(Function<Opt, Object> g) {
                        return g != null ? g : o -> new SubS().inst(o.s());
                    }
                    Function<String, Object> inheritedStaleRef(SubS sub, Function<String, Object> g) {
                        return g != null ? g : sub::inst;
                    }
                    // must-C: same-simple-name と method reference
                    Function<Opt, Object> sameSimple(Function<Opt, Object> g) {
                        return g != null ? g : o -> X.m(o.d());
                    }
                    Function<b.D, Object> sameSimpleRef(Function<b.D, Object> g) {
                        return g != null ? g : X::m;
                    }
                    Function<Opt, Object> sameTypeUnrelated(Function<Opt, Object> g) {
                        return g != null ? g : o -> X.ok(o.s());
                    }
                }
                """;
        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/D.java", aD);
        write(workspace, "b/D.java", bD);
        write(workspace, "a/S.java", sSource);
        write(workspace, "a/SubS.java", subSource);
        write(workspace, "a/X.java", xSource);
        write(workspace, "a/T.java", tSource);

        compile(temp.resolve("stale-build"), classes, List.of(), Map.of(
                "a/Opt.java", opt,
                "a/D.java", aD,
                "b/D.java", bD,
                "a/S.java", sCompiled,
                "a/SubS.java", subSource,
                "a/X.java", xCompiled,
                "a/T.java", tSource));

        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        // JavaParser 経路の stale-overload は develop と同じ S#f(Object)
        assertEdge(ran, "java:a.T#jpPath(boolean)", "java:a.S#f(java.lang.Object)");
        // 競合する呼び出しは誤った Object overload に結び付かず不採用となり、診断と silentOmission=0 が残る
        assertNoEdgeAndUnresolved(ran, "java:a.T#staleMethod(java.util.function.Function)", "java:a.S#f(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#staleMethod(java.util.function.Function)", "java:a.S#f(java.lang.String)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#staleCtor(java.util.function.Function)", "java:a.S#<init>(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#staleCtorRef(java.util.function.Function)", "java:a.S#<init>(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#staleVarargs(java.util.function.Function)", "java:a.S#v(java.lang.Object[])");
        assertNoEdgeAndUnresolved(ran, "java:a.T#inheritedStale(java.util.function.Function)", "java:a.S#inst(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#inheritedStaleRef(a.SubS,java.util.function.Function)", "java:a.S#inst(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#sameSimple(java.util.function.Function)", "java:a.X#m(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#sameSimpleRef(java.util.function.Function)", "java:a.X#m(java.lang.Object)");

        // 同じ型にある無関係なメンバーや競合しない引数数は正常に解決される
        assertEdge(ran, "java:a.T#unrelatedMembers(java.util.function.Function)", "java:a.S#other(java.lang.String)");
        assertEdge(ran, "java:a.T#unrelatedMembers(java.util.function.Function)", "java:a.S#f(java.lang.Object,java.lang.Object)");
        assertEdge(ran, "java:a.T#unrelatedMembers(java.util.function.Function)", "java:a.S#<init>()");
        assertEdge(ran, "java:a.T#okZeroCtorRef(java.util.function.Supplier)", "java:a.S#<init>()");
        assertEdge(ran, "java:a.T#sameTypeUnrelated(java.util.function.Function)", "java:a.X#ok(java.lang.String)");
    }

    @Test
    @DisplayName("nits-B: 書けない型シグネチャでスキップされた生成メソッドと生成フィールドが、別 overload や親フィールドへ誤解決されない")
    void unwritableStubMethodAndFieldAreRecordedAndRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("nitsB-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("nitsB-classes")).toRealPath();

        String opt = "package a; public class Opt { public Object any() { return null; } }";
        String r1 = "package a; public class R1 { public void go() {} }";
        String base = "package a; public class Base { public R1 f; }";
        String subSource = """
                package a;
                public class Sub extends Base {
                    public static Object take(Object o) { return o; }
                    public void run() { f.go(); }
                }
                """;
        String callerSource = """
                package a;
                import java.util.function.Function;
                public class Caller {
                    Function<Opt, Object> callTake(Function<Opt, Object> g) {
                        return g != null ? g : o -> Sub.take(o.any());
                    }
                    Function<Sub, Object> accessField(Function<Sub, Object> g) {
                        return g != null ? g : s -> { s.f.go(); return null; };
                    }
                }
                """;
        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/R1.java", r1);
        write(workspace, "a/Base.java", base);
        write(workspace, "a/Sub.java", subSource);
        write(workspace, "a/Caller.java", callerSource);

        compile(temp.resolve("nitsB-build"), classes, List.of(), Map.of(
                "a/Opt.java", opt,
                "a/R1.java", r1,
                "a/Base.java", base,
                "a/Sub.java", subSource,
                "a/Caller.java", callerSource));

        // Sub.class に、匿名クラス型 (La/Holder$1;) のフィールド f とメソッド take(La/Holder$1;) を追加する。
        // どちらもソース構文に書けずスタブがスキップされるため、UnresolvableField / UnresolvableMember に記録される。
        Path subClass = classes.resolve("a/Sub.class");
        ClassDesc anonType = ClassDesc.ofDescriptor("La/Holder$1;");
        byte[] transformed = ClassFile.of().build(ClassDesc.of("a", "Sub"), cb -> {
            cb.withSuperclass(ClassDesc.of("a", "Base"));
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withField("f", anonType, ClassFile.ACC_PUBLIC);
            cb.withMethodBody(
                    "take",
                    MethodTypeDesc.of(ClassDesc.of("java.lang", "Object"), anonType),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                    code -> code.aconst_null().areturn());
            cb.withMethodBody(
                    "take",
                    MethodTypeDesc.of(ClassDesc.of("java.lang", "Object"), ClassDesc.of("java.lang", "Object")),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                    code -> code.aconst_null().areturn());
        });
        Files.write(subClass, transformed);

        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertNoEdgeAndUnresolved(ran, "java:a.Caller#callTake(java.util.function.Function)", "java:a.Sub#take(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.Caller#accessField(java.util.function.Function)", "java:a.R1#go()");
    }

    @Test
    @DisplayName("imo-A: 検査例外の未処理 (sneaky3) と抽象メソッドの未実装 (class-range) で、正しい呼び出し解決が不採用にならない")
    void sneakyThrowsAndMissingAbstractImplErrorsDoNotRejectValidCalls() throws Exception {
        // 1. sneaky3: @SneakyThrows + 生成同名同 arity overload
        Path wsSneaky = Files.createDirectories(temp.resolve("imoA-sneaky-ws")).toRealPath();
        Path sneakyClasses = Files.createDirectories(temp.resolve("imoA-sneaky-classes")).toRealPath();
        Path lombokClasses = Files.createDirectories(temp.resolve("imoA-lombok-classes")).toRealPath();
        compile(temp.resolve("imoA-lombok-build"), lombokClasses, List.of(), Map.of(
                "lombok/SneakyThrows.java", "package lombok; public @interface SneakyThrows {}"));
        Path lombokJar = packJar(lombokClasses, temp.resolve("imoA-lombok.jar"));

        String pSrc = "package a; public class P {}";
        String pFull = """
                package a;
                public class P {
                    public P with(String s) { return this; }
                    public String with(Integer i) { return null; }
                }
                """;
        String ioSrc = """
                package a;
                import java.io.IOException;
                public class IO {
                    static void w(P s) throws IOException {}
                    static void w(Object s) throws IOException {}
                    static void q(P s) {}
                    static void q(Object s) {}
                }
                """;
        String tSrc = """
                package a;
                public class T {
                    @lombok.SneakyThrows
                    void run(P p) {
                        IO.w(p.with("a"));
                        IO.q(p.with("a"));
                    }
                }
                """;
        write(wsSneaky, "a/P.java", pSrc);
        write(wsSneaky, "a/IO.java", ioSrc);
        write(wsSneaky, "a/T.java", tSrc);
        compile(temp.resolve("imoA-sneaky-build"), sneakyClasses, List.of(lombokJar), Map.of(
                "a/P.java", pFull,
                "a/IO.java", ioSrc,
                "a/T.java", tSrc.replace("void run(P p)", "void run(P p) throws Exception")));

        AnalysisTestSupport.Ran ranSneaky = AnalysisTestSupport.run(
                wsSneaky, AnalysisTestSupport.classpathMetadata(sneakyClasses.toString(), lombokJar.toString()));
        assertEquals(0, ranSneaky.exitCode(), () -> ranSneaky.stderr() + ranSneaky.records());
        assertTrue(ranSneaky.stderr().contains("javacMismatch=0"), ranSneaky.stderr());
        assertEdge(ranSneaky, "java:a.T#run(a.P)", "java:a.P#with(java.lang.String)");
        assertEdge(ranSneaky, "java:a.T#run(a.P)", "java:a.IO#w(a.P)");
        assertEdge(ranSneaky, "java:a.T#run(a.P)", "java:a.IO#q(a.P)");

        // 2. class-range: interface メソッド未実装のクラス内にある無関係な呼び出し o.s()
        Path wsClassRange = Files.createDirectories(temp.resolve("imoA-cr-ws")).toRealPath();
        write(wsClassRange, "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }");
        write(wsClassRange, "a/HasN.java", "package a; public interface HasN { String getN(); }");
        write(wsClassRange, "a/T.java", """
                package a;
                import java.util.function.Function;
                public class T implements HasN {
                    private String n;
                    Function<Opt, Object> run(Function<Opt, Object> g) {
                        return g != null ? g : o -> o.s();
                    }
                }
                """);
        AnalysisTestSupport.Ran ranCr = AnalysisTestSupport.run(wsClassRange, AnalysisTestSupport.classpathMetadata());
        assertEquals(0, ranCr.exitCode(), () -> ranCr.stderr() + ranCr.records());
        assertTrue(ranCr.stderr().contains("javacMismatch=0"), ranCr.stderr());
        assertEdge(ranCr, "java:a.T#run(java.util.function.Function)", "java:a.Opt#s()");
    }

    @Test
    @DisplayName("nits-D: 一部の context だけ javac が利用不可のとき、callSites= 行に javacMismatch と javacUnavailableContexts の両方を出力する")
    void partialJavacUnavailableContextsAreReportedInCallSitesSummary() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("nitsD-ws")).toRealPath();
        Path libDir = Files.createDirectories(workspace.resolve("lib"));
        Path libSrc = Files.createDirectories(libDir.resolve("src/main/java"));
        Path appDir = Files.createDirectories(workspace.resolve("app"));
        Path appSrc = Files.createDirectories(appDir.resolve("src/main/java"));

        write(libSrc, "com/example/lib/Lib.java", "package com.example.lib; public class Lib { public void ping() {} }");
        write(appSrc, "com/example/app/App.java", """
                package com.example.app;
                import com.example.lib.Lib;
                public class App {
                    void run(Lib lib) { lib.ping(); }
                }
                """);

        // :lib を非対応言語レベル "7" にして :lib だけ javac 利用不可にし、:app は "25" で利用可能にする。
        SourceSetAnalysisContext libCtx = new SourceSetAnalysisContext(
                ":lib|main", List.of(libSrc), List.of(), List.of(), List.of(),
                ParserConfiguration.LanguageLevel.JAVA_25, "7", false);
        SourceSetAnalysisContext appCtx = new SourceSetAnalysisContext(
                ":app|main", List.of(appSrc), List.of(), List.of(), List.of(":lib|main"),
                ParserConfiguration.LanguageLevel.JAVA_25, "25", false);

        com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest request =
                new com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest(
                        "1", "analysisRequest", "nitsD-req", workspace.toString(),
                        null, "java", null, null, null, null, Map.of());
        com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory.Result ctxResult =
                new com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory.Result(
                        List.of(libCtx, appCtx), List.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                com.fukuemon.depwalk.javaanalyzer.io.ProtocolObjectMapper.create();
        com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner.RunStats stats;
        try (com.fukuemon.depwalk.javaanalyzer.io.RecordWriter writer =
                     new com.fukuemon.depwalk.javaanalyzer.io.RecordWriter(out, mapper)) {
            stats = com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner.run(
                    request, ctxResult, writer, false);
        }

        assertTrue(stats.callSiteSummary().contains("javacMismatch=0"), stats.callSiteSummary());
        assertTrue(stats.callSiteSummary().contains("javacUnavailableContexts=1"), stats.callSiteSummary());
    }

    @Test
    @DisplayName("must-D / nits-F: 不採用呼び出しの引数にある型省略 lambda・method reference・enum 定数・未評価引数内呼び出しを統一規則で不採用にする")
    void inferredLambdaAndMethodReferenceInsideRejectedCallArgsAreRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("mustD-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("mustD-lib-classes")).toRealPath();
        compile(temp.resolve("mustD-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/Missing.java", "package lib; public class Missing extends Base {}",
                "lib/Mid.java", "package lib; public class Mid extends Missing {}"));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("mustD-lib.jar"));

        write(workspace, "a/Derived.java", "package a; public class Derived extends lib.Mid {}");
        write(workspace, "a/A.java", """
                package a;
                import java.util.function.*;
                public class A {
                    static Object f(Object o, Function<? extends Number, Object> k) { return null; }
                    static Object f(lib.Base b, Function<Integer, Object> k) { return null; }
                    static Object rev(Function<? extends Number, Object> k, Object o) { return null; }
                    static Object rev(Function<Integer, Object> k, lib.Base b) { return null; }
                    static Object s(Object o, Supplier<? extends Function<? extends Number, Object>> k) { return null; }
                    static Object s(lib.Base b, Supplier<Function<Integer, Object>> k) { return null; }
                    static <T> Function<T, Object> wrap(Function<T, Object> k) { return k; }
                    static Function<Integer, Object> passThrough(Object bad, Function<Integer, Object> k) { return k; }
                    static class Box<T> implements Function<T, Object> {
                        Box(Function<T, Object> k) {}
                        public Object apply(T t) { return null; }
                    }
                    static Object g(Number s) { return null; }
                    static Object g(Integer s) { return null; }
                    static void ok() {}

                    void bLambda() { f(new Derived(), v -> g(v)); }
                    void bMref() { f(new Derived(), A::g); }
                    void bCondMref(boolean c) { f(new Derived(), c ? A::g : null); }
                    void bSwitch(int c) {
                        f(new Derived(), switch (c) {
                            case 1 -> v -> g(v);
                            default -> null;
                        });
                    }
                    void bYield(int c) {
                        f(new Derived(), switch (c) {
                            case 1: yield v -> g(v);
                            default: yield null;
                        });
                    }
                    void bYieldBlock(int c) {
                        f(new Derived(), switch (c) {
                            case 1 -> { yield v -> g(v); }
                            default -> null;
                        });
                    }
                    void bCurried() { s(new Derived(), () -> v -> g(v)); }
                    void bCurriedBlock() { s(new Derived(), () -> { return v -> g(v); }); }
                    void bCurriedMref() { s(new Derived(), () -> A::g); }
                    void bWrap() { f(new Derived(), wrap(v -> g(v))); }
                    void bWrapMref() { f(new Derived(), wrap(A::g)); }
                    void bDiamond() { f(new Derived(), new Box<>(v -> g(v))); }
                    void bCastParen(boolean c) { f(new Derived(), (c ? (v -> g(v)) : null)); }
                    // 後に回した第 1 引数の後に不採用原因の第 2 引数が来るケース
                    void deferredBeforeBadArg() { rev(wrap(v -> g(v)), new Derived()); }
                    // 後に回した引数内の未評価呼び出し自体が不採用原因になり、外側も不採用になるケース
                    void unvisitedCallInsideDeferredArg() {
                        f(new Object(), passThrough(new Derived(), v -> g(v)));
                    }
                    // ClassTree の中には降りず、匿名クラス内の無関係な呼び出しを壊さないこと
                    void anonClassNotTainted() {
                        f(new Derived(), new Box<>(v -> {
                            Runnable r = new Runnable() {
                                @Override public void run() { ok(); }
                            };
                            r.run();
                            return g(v);
                        }));
                    }
                }
                """);
        write(workspace, "a/C.java", """
                package a;
                import java.util.function.*;
                public class C {
                    C(Object o, Function<? extends Number, Object> k) {}
                    C(lib.Base o, Function<Integer, Object> k) {}
                    static void run() { new C(new Derived(), v -> A.g(v)); }
                    static void ref() { new C(new Derived(), A::g); }
                }
                """);
        write(workspace, "a/E.java", """
                package a;
                import java.util.function.*;
                public enum E {
                    X(new Derived(), v -> E.g(v)),
                    Y(new Derived(), E::g),
                    Z(new Derived(), v -> E.g(v)) {
                        void inBody() { E.ping(); }
                    };
                    E(Object o, Function<? extends Number, Object> k) {}
                    E(lib.Base o, Function<Integer, Object> k) {}
                    static Object g(Number s) { return null; }
                    static Object g(Integer s) { return null; }
                    static void ping() {}
                }
                """);

        // enum 定数のみの strict 実行でも誤った edge で成功 (exitCode=0) してはならない。
        Path enumWs = Files.createDirectories(temp.resolve("mustD-enum-ws")).toRealPath();
        write(enumWs, "a/Derived.java", "package a; public class Derived extends lib.Mid {}");
        write(enumWs, "a/E.java", Files.readString(workspace.resolve("a/E.java"), StandardCharsets.UTF_8));
        AnalysisTestSupport.Ran strictEnum = AnalysisTestSupport.run(
                enumWs, AnalysisTestSupport.classpathMetadata(libJar.toString()));
        assertEquals(1, strictEnum.exitCode(), () -> "enum-strict must fail with exit 1: " + strictEnum.records());
        assertTrue(strictEnum.byType("error").stream().anyMatch(e -> "JAVA_INCOMPLETE_ANALYSIS".equals(e.get("code"))),
                () -> "expected JAVA_INCOMPLETE_ANALYSIS: " + strictEnum.records());

        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        for (String caller : List.of(
                "java:a.A#bLambda()",
                "java:a.A#bMref()",
                "java:a.A#bCondMref(boolean)",
                "java:a.A#bSwitch(int)",
                "java:a.A#bYield(int)",
                "java:a.A#bYieldBlock(int)",
                "java:a.A#bCurried()",
                "java:a.A#bCurriedBlock()",
                "java:a.A#bCurriedMref()",
                "java:a.A#bWrap()",
                "java:a.A#bWrapMref()",
                "java:a.A#bDiamond()",
                "java:a.A#bCastParen(boolean)",
                "java:a.A#deferredBeforeBadArg()",
                "java:a.A#unvisitedCallInsideDeferredArg()",
                "java:a.A#anonClassNotTainted()",
                "java:a.C#run()",
                "java:a.C#ref()")) {
            assertNoEdgeAndUnresolved(ran, caller, "java:a.A#g(java.lang.Number)");
        }
        assertNoEdge(ran, "java:a.E#<clinit>()", "java:a.E#g(java.lang.Number)");
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        for (Map.Entry<Integer, String> expected : Map.of(
                4, "MethodCallExpr", 5, "MethodReferenceExpr", 6, "MethodCallExpr").entrySet()) {
            assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                            "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                    && "call".equals(d.get("omission"))
                                    && d.get("sourceLocation") instanceof Map<?, ?> loc
                                    && "a/E.java".equals(loc.get("path"))
                                    && expected.getKey().equals(loc.get("startLine"))
                                    && ("failed to resolve " + expected.getValue()).equals(d.get("message"))),
                    () -> "expected " + expected + " diagnostic in a/E.java: " + ran.byType("diagnostic"));
        }
        assertEdge(ran, "java:a.E$1#inBody()", "java:a.E#ping()");
        assertTrue(ran.byType("callEdge").stream().anyMatch(e -> "java:a.A#ok()".equals(e.get("calleeMethodId"))),
                () -> "unrelated call inside anonymous ClassTree must remain resolved: " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName("must-E: interface・annotation・同単純名の別型置換の古い .class を記録し、通常コードの正しい線は失わない")
    void staleInterfaceSimpleReplacedAndAnnotationAreRecordedWithoutFalsePositivesOnNormalCode() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("mustE-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("mustE-classes")).toRealPath();

        String opt = """
                package a;
                public class Opt {
                    public String s() { return ""; }
                    public b.D d() { return null; }
                    public I i() { return null; }
                    public Anno anno() { return null; }
                }
                """;
        String aD = "package a; public class D {}";
        String bD = "package b; public class D {}";
        String iSrc = "package a; public interface I { Object f(Object o); Object ok(String s); }";
        String iFull = "package a; public interface I { Object f(Object o); Object f(String o); Object ok(String s); }";
        String jSrc = "package a; public interface J { static Object f(Object o) { return o; } }";
        String jFull = """
                package a;
                public interface J {
                    static Object f(Object o) { return o; }
                    static Object f(String o) { return o; }
                }
                """;
        String xSrc = """
                package a;
                public class X {
                    public static Object m(D o) { return o; }
                    public static Object m(Object o) { return o; }
                }
                """;
        String xFull = """
                package a;
                public class X {
                    public static Object m(b.D o) { return o; }
                    public static Object m(Object o) { return o; }
                }
                """;
        String annoSrc = "package a; public @interface Anno { String value() default \"\"; }";
        // 普通のコード (ワイルドカード import・同パッケージ・java.lang・入れ子型・型変数・$付き型名)
        String myDollar = "package a; public class My$T {}";
        String normalSrc = """
                package a;
                import java.util.*;
                public class Normal<T extends Comparable<T>> {
                    public class In {
                        public In(T t, String s) {}
                        public In(List<T> t) {}
                    }
                    public <E extends T> Object m(E e, Map<String, ? super T>[] m, int[][] i, String s) { return e; }
                    public Object n(Normal<T>.In in, String... s) { return in; }
                    public static Object dollar(My$T a, String s) { return s; }
                    public static Object samePkg(D d, String s) { return s; }
                }
                """;
        String staleCaller = """
                package a;
                import java.util.function.Function;
                public class StaleCaller {
                    Function<Opt, Object> iface(Function<Opt, Object> g) { return g != null ? g : o -> o.i().f(o.s()); }
                    Function<Opt, Object> ifaceOk(Function<Opt, Object> g) { return g != null ? g : o -> o.i().ok(o.s()); }
                    Function<Opt, Object> ifaceStatic(Function<Opt, Object> g) { return g != null ? g : o -> J.f(o.s()); }
                    Function<Opt, Object> simpleReplaced(Function<Opt, Object> g) { return g != null ? g : o -> X.m(o.d()); }
                    Function<Opt, Object> annoCall(Function<Opt, Object> g) { return g != null ? g : o -> o.anno().value(); }
                }
                """;
        String normalCaller = """
                package a;
                import java.util.*;
                import java.util.function.Function;
                public class NormalCaller {
                    Function<Opt, Object> run(Function<Opt, Object> g) {
                        return g != null ? g : o -> List.of(
                                new Normal<String>().m("", null, null, o.s()),
                                new Normal<String>().n(null, o.s()),
                                new Normal<String>().new In("", o.s()),
                                Normal.dollar(new My$T(), o.s()),
                                Normal.samePkg(new D(), o.s()));
                    }
                }
                """;

        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/D.java", aD);
        write(workspace, "b/D.java", bD);
        write(workspace, "a/I.java", iSrc);
        write(workspace, "a/J.java", jSrc);
        write(workspace, "a/X.java", xSrc);
        write(workspace, "a/Anno.java", annoSrc);
        write(workspace, "a/My$T.java", myDollar);
        write(workspace, "a/Normal.java", normalSrc);
        write(workspace, "a/StaleCaller.java", staleCaller);
        write(workspace, "a/NormalCaller.java", normalCaller);

        compile(temp.resolve("mustE-build"), classes, List.of(), Map.ofEntries(
                Map.entry("a/Opt.java", opt),
                Map.entry("a/D.java", aD),
                Map.entry("b/D.java", bD),
                Map.entry("a/I.java", iFull),
                Map.entry("a/J.java", jFull),
                Map.entry("a/X.java", xFull),
                Map.entry("a/Anno.java", annoSrc),
                Map.entry("a/My$T.java", myDollar),
                Map.entry("a/Normal.java", normalSrc),
                Map.entry("a/StaleCaller.java", staleCaller),
                Map.entry("a/NormalCaller.java", normalCaller)));

        // Anno.class に、古い interface 時代の value(Object...) 競合メソッドを追加して @interface でも記録されることを確認する。
        byte[] staleAnno = ClassFile.of().build(ClassDesc.of("a", "Anno"), cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT | ClassFile.ACC_ANNOTATION);
            cb.withInterfaceSymbols(ClassDesc.of("java.lang.annotation", "Annotation"));
            cb.withMethod(
                    "value",
                    MethodTypeDesc.of(ClassDesc.of("java.lang", "String")),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT,
                    mb -> { });
            cb.withMethod(
                    "value",
                    MethodTypeDesc.of(ClassDesc.of("java.lang", "String"), ClassDesc.of("java.lang", "Object").arrayType()),
                    ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT | ClassFile.ACC_VARARGS,
                    mb -> { });
        });
        Files.write(classes.resolve("a/Anno.class"), staleAnno);

        // 1. strict モードで古い .class があるケースが失敗 (exit 1) すること
        AnalysisTestSupport.Ran strict = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(1, strict.exitCode(), () -> "stale interface / simple-replaced must fail strict: " + strict.records());

        // 2. 緩和モードで誤った Object overload 等が出ず診断と silentOmission=0 が残ること
        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        assertNoEdgeAndUnresolved(ran, "java:a.StaleCaller#iface(java.util.function.Function)", "java:a.I#f(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.StaleCaller#ifaceStatic(java.util.function.Function)", "java:a.J#f(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.StaleCaller#simpleReplaced(java.util.function.Function)", "java:a.X#m(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.StaleCaller#annoCall(java.util.function.Function)", "java:a.Anno#value()");

        // 無関係な interface メソッドと通常コード (wildcard import / 同 pkg / java.lang / 入れ子 / 型変数 / $型) はすべて解決される
        assertEdge(ran, "java:a.StaleCaller#ifaceOk(java.util.function.Function)", "java:a.I#ok(java.lang.String)");
        assertEdge(ran, "java:a.NormalCaller#run(java.util.function.Function)",
                "java:a.Normal#m(T,java.util.Map[],int[][],java.lang.String)");
        assertEdge(ran, "java:a.NormalCaller#run(java.util.function.Function)",
                "java:a.Normal#n(a.Normal$In,java.lang.String[])");
        assertEdge(ran, "java:a.NormalCaller#run(java.util.function.Function)",
                "java:a.Normal$In#<init>(java.lang.Comparable,java.lang.String)");
        assertEdge(ran, "java:a.NormalCaller#run(java.util.function.Function)",
                "java:a.Normal#dollar(a.My$T,java.lang.String)");
        assertEdge(ran, "java:a.NormalCaller#run(java.util.function.Function)",
                "java:a.Normal#samePkg(a.D,java.lang.String)");
    }

    @Test
    @DisplayName("must-F: 抽象メソッド未実装クラスと下位型では全ての未実装抽象メソッド名の呼び出しと method reference を不採用にし、無関係な呼び出しは維持する")
    void unimplementedAbstractMethodsRejectMatchingReceiverCallsOnly() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("mustF-ws")).toRealPath();
        write(workspace, "a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }");
        write(workspace, "a/AbsW.java", """
                package a;
                public abstract class AbsW {
                    abstract Object w1(Object o);
                    abstract Object w2(Object o);
                    Object impl(Object o) { return o; }
                    Object helper(String s) { return s; }
                }
                """);
        write(workspace, "a/T.java", """
                package a;
                import java.util.function.Function;
                public class T extends AbsW {
                    @Override Object impl(Object o) { return o; }
                    Function<Opt, Object> callW1(Function<Opt, Object> g) { return g != null ? g : o -> w1(o.s()); }
                    Function<Opt, Object> callW2(Function<Opt, Object> g) { return g != null ? g : o -> w2(o.s()); }
                    Function<Opt, Object> callThisW1(Function<Opt, Object> g) { return g != null ? g : o -> this.w1(o.s()); }
                    Function<String, Object> refThisW1(Function<String, Object> g) { return g != null ? g : this::w1; }
                    Function<Opt, Object> unrelated(Function<Opt, Object> g) {
                        return g != null ? g : o -> {
                            impl(o.s());
                            return helper(o.s());
                        };
                    }
                }
                """);
        write(workspace, "a/SubT.java", """
                package a;
                import java.util.function.Function;
                public class SubT extends T {
                    Function<Opt, Object> subCallW1(Function<Opt, Object> g) { return g != null ? g : o -> w1(o.s()); }
                    Function<Opt, Object> subCallW2(SubT sub, Function<Opt, Object> g) { return g != null ? g : o -> sub.w2(o.s()); }
                    Function<String, Object> subRefW2(SubT sub, Function<String, Object> g) { return g != null ? g : sub::w2; }
                }
                """);

        // 生成メソッドの無い .class を置く。抽象クラスとしてコンパイルすると、未実装のままの .class が得られる。
        Path classes = Files.createDirectories(temp.resolve("mustF-classes")).toRealPath();
        Map<String, String> compiled = new HashMap<>();
        for (String name : List.of("Opt", "AbsW", "T", "SubT")) {
            String source = Files.readString(workspace.resolve("a/" + name + ".java"));
            compiled.put("a/" + name + ".java", name.endsWith("T")
                    ? source.replace("public class " + name, "public abstract class " + name)
                    : source);
        }
        compile(temp.resolve("mustF-build"), classes, List.of(), compiled);

        // strict モードで失敗 (exitCode=1) すること
        AnalysisTestSupport.Ran strict =
                AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(1, strict.exitCode(), () -> "abstract-super must fail strict: " + strict.records());
        assertTrue(strict.byType("error").stream().anyMatch(e -> "JAVA_INCOMPLETE_ANALYSIS".equals(e.get("code"))),
                () -> "expected JAVA_INCOMPLETE_ANALYSIS: " + strict.records());

        // 緩和モード: w1・w2 (2 つ以上の未実装抽象メソッド) とも、無修飾・this・下位型・method reference すべて不採用
        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        assertNoEdgeAndUnresolved(ran, "java:a.T#callW1(java.util.function.Function)", "java:a.AbsW#w1(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#callW2(java.util.function.Function)", "java:a.AbsW#w2(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#callThisW1(java.util.function.Function)", "java:a.AbsW#w1(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#refThisW1(java.util.function.Function)", "java:a.AbsW#w1(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.SubT#subCallW1(java.util.function.Function)", "java:a.AbsW#w1(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.SubT#subCallW2(a.SubT,java.util.function.Function)", "java:a.AbsW#w2(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.SubT#subRefW2(a.SubT,java.util.function.Function)", "java:a.AbsW#w2(java.lang.Object)");

        // クラス内の無関係な文はそのまま採用され、不採用の呼び出しと同じ文にある o.s() は診断に残る
        assertNoEdgeAndUnresolved(ran, "java:a.T#callW1(java.util.function.Function)", "java:a.Opt#s()");
        assertEdge(ran, "java:a.T#unrelated(java.util.function.Function)", "java:a.T#impl(java.lang.Object)");
        assertEdge(ran, "java:a.T#unrelated(java.util.function.Function)", "java:a.AbsW#helper(java.lang.String)");
    }

    @Test
    @DisplayName("imo-C: TYPE_USE アノテーション付き引数型が .class と一致するとき古い .class と誤認せず解決する")
    void typeUseAnnotatedParametersMatchClassFileAndResolveWithoutStaleFalsePositive() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("imoC-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("imoC-classes")).toRealPath();

        String opt = "package a; public class Opt { public String s() { return \"\"; } }";
        String anno = """
                package a;
                import java.lang.annotation.*;
                @Target(ElementType.TYPE_USE)
                public @interface N {}
                """;
        String xSrc = """
                package a;
                import java.util.Map;
                public class X {
                    static Map.Entry<String, String> e() { return null; }
                    static String[] a() { return null; }
                    public static Object ent(Map.@N Entry<String, String> a, String b) { return a; }
                    public static Object ent(Integer a, String b) { return a; }
                    public static Object arr(String @N [] a, String b) { return a; }
                    public static Object arr(Integer a, String b) { return a; }
                    public static Object qual(java.lang.@N String b) { return b; }
                    public static Object qual(Integer b) { return b; }
                    public static Object var(String b, String @N ... a) { return a; }
                    public static Object var(Integer b, String... a) { return a; }
                }
                """;
        String tSrc = """
                package a;
                import java.util.List;
                import java.util.function.Function;
                public class T {
                    Function<Opt, Object> run(Function<Opt, Object> g) {
                        return g != null ? g : o -> List.of(
                                X.ent(X.e(), o.s()),
                                X.arr(X.a(), o.s()),
                                X.qual(o.s()),
                                X.var(o.s(), o.s()));
                    }
                }
                """;
        write(workspace, "a/Opt.java", opt);
        write(workspace, "a/N.java", anno);
        write(workspace, "a/X.java", xSrc);
        write(workspace, "a/T.java", tSrc);
        compile(temp.resolve("imoC-build"), classes, List.of(), Map.of(
                "a/Opt.java", opt,
                "a/N.java", anno,
                "a/X.java", xSrc,
                "a/T.java", tSrc));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classesDirMetadata(classes));
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertEdge(ran, "java:a.T#run(java.util.function.Function)", "java:a.X#ent(java.util.Map$Entry,java.lang.String)");
        assertEdge(ran, "java:a.T#run(java.util.function.Function)", "java:a.X#arr(java.lang.String[],java.lang.String)");
        assertEdge(ran, "java:a.T#run(java.util.function.Function)", "java:a.X#qual(java.lang.String)");
        assertEdge(ran, "java:a.T#run(java.util.function.Function)", "java:a.X#var(java.lang.String,java.lang.String[])");
    }

    @Test
    @DisplayName("imo-D: 長いメソッド連鎖を時間内に解決できる")
    void longMethodChainIsFast() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("imoD-ws")).toRealPath();
        StringBuilder chain = new StringBuilder("this");
        for (int i = 0; i < 300; i++) {
            chain.append(".b()");
        }
        write(workspace, "a/Chain.java", """
                package a;
                public class Chain {
                    Chain b() { return this; }
                    void run() {
                        %s;
                    }
                }
                """.formatted(chain));

        long startNanos = System.nanoTime();
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, AnalysisTestSupport.classpathMetadata());
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("javacMismatch=0"), ran.stderr());
        assertEdge(ran, "java:a.Chain#run()", "java:a.Chain#b()");
        assertTrue(elapsedMs < 15_000L, () -> "300-step chain took too long: " + elapsedMs + "ms");
    }

    @Test
    @DisplayName("imo-F: ERROR があるファイルで、変数から始まる長い連鎖が遅くならない")
    void longChainFromVariableInFileWithErrorIsFast() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("imoF-ws")).toRealPath();
        Path file = write(workspace, "a/Chain.java", """
                package a;
                public class Chain {
                    Chain b() { return this; }
                    void run(Chain v) {
                        v%s;
                    }
                    void broken() { missing(); }
                }
                """.formatted(".b()".repeat(1200)));
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(), List.of(), "25", false);

        // 深い連鎖はスレッドの既定のスタックの大きさに左右されるので、大きいスタックで時間だけを測る。
        AtomicReference<JavacCallIndex> index = new AtomicReference<>();
        Thread thread = new Thread(null, () -> index.set(
                JavacCallIndex.buildDefault(workspace, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)), List.of(), List.of(), List.of())), "chain", 64L << 20);
        long startNanos = System.nanoTime();
        thread.start();
        thread.join();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(index.get() != null && index.get().isAvailable());
        // 連鎖の 1200 件は解決し、ERROR のある文の呼び出しは解決しない。
        assertEquals(1201, index.get().indexedSiteCount());
        assertEquals(1200, index.get().resolvedCallCount());
        assertTrue(elapsedMs < 8_000L, () -> "1200-step chain took too long: " + elapsedMs + "ms");
    }

    @Test
    @DisplayName("不採用や型の欠落がある文は、推論が伝わる先を含めて javac の結果を使わない")
    void statementWithRejectedInferenceSourceIsNotAdopted() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("stmt-ws")).toRealPath();
        Path libClasses = Files.createDirectories(temp.resolve("stmt-lib-classes")).toRealPath();
        compile(temp.resolve("stmt-lib-build"), libClasses, List.of(), Map.of(
                "lib/Base.java", "package lib; public class Base {}",
                "lib/Missing.java", "package lib; public class Missing extends Base {}",
                "lib/Mid.java", "package lib; public class Mid extends Missing {}"));

        String derived = "package a; public class Derived extends lib.Mid {}";
        String cases = """
                package a;
                import java.util.*;
                import java.util.function.*;
                public class Cases {
                    record Box<T>(T v) {}
                    static abstract class H<T> { T get() { return null; } abstract void m(); }
                    static class K<T> { K(Box<T> b) {} T get() { return null; } void m() {} }
                    static Box<? extends Number> pick(Object o) { return null; }
                    static Box<Integer> pick(lib.Base o) { return null; }
                    static List<Box<? extends Number>> list(Object o) { return null; }
                    static List<Box<Integer>> list(lib.Base o) { return null; }
                    static Object f(Object o, Function<? extends Number, Object> k) { return null; }
                    static Object f(lib.Base b, Function<Integer, Object> k) { return null; }
                    static Object h(Object o, H<? extends Number> k) { return null; }
                    static Object h(lib.Base b, H<Integer> k) { return null; }
                    static Object g(Number s) { return null; }
                    static Object g(Integer s) { return null; }
                    void patIf() { if (pick(new Derived()) instanceof Box(var v)) g(v); }
                    void patSwitch() { switch (pick(new Derived())) { case Box(var v) -> g(v); } }
                    void patBody() { f(new Derived(), v -> { if (new Box<>(v) instanceof Box(var z)) return g(z); return null; }); }
                    void patLater() { if (!(pick(new Derived()) instanceof Box(var v))) return; g(v); }
                    void varLater() { var b = pick(new Derived()); var c = b.v(); g(c); }
                    void forLater() { var xs = list(new Derived()); for (var x : xs) g(x.v()); }
                    void anonDiamondArg() { h(new Derived(), new H<>() { void m() { g(get()); } }); }
                    void anonDiamondCtor() { new K<>(pick(new Derived())) { void m() { g(get()); } }; }
                    void anonVar() { var k = new K<>(pick(new Derived())) {}; g(k.get()); }
                    void anonExplicit() { new K<Integer>(null) { void m() { g(get()); } }; }
                }
                """;
        write(workspace, "a/Derived.java", derived);
        write(workspace, "a/Cases.java", cases);
        Path classes = Files.createDirectories(temp.resolve("stmt-classes")).toRealPath();
        compile(temp.resolve("stmt-build"), classes, List.of(libClasses),
                Map.of("a/Derived.java", derived, "a/Cases.java", cases));
        Files.delete(libClasses.resolve("lib/Missing.class"));
        Path libJar = packJar(libClasses, temp.resolve("stmt-lib.jar"));

        Map<String, Object> meta = AnalysisTestSupport.classpathMetadata(classes.toString(), libJar.toString());
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        // どの形でも正しい呼び出し先は g(Integer) なので、g(Number) への線は 1 本も出てはならない。
        assertTrue(ran.byType("callEdge").stream()
                        .noneMatch(e -> "java:a.Cases#g(java.lang.Number)".equals(e.get("calleeMethodId"))),
                () -> "unexpected g(Number) edge: " + ran.byType("callEdge"));
        assertTrue(ran.byType("callEdge").stream()
                        .anyMatch(e -> "java:a.Cases#g(java.lang.Integer)".equals(e.get("calleeMethodId"))),
                () -> "control with explicit type argument must resolve: " + ran.byType("callEdge"));
    }

    @Test
    @DisplayName(".class が無いクラスで継承したメソッドを選んだ呼び出しは不採用にする")
    void inheritedMethodSelectedWithoutClassFileIsRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("noclass-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("noclass-classes")).toRealPath();
        Map<String, String> sources = new HashMap<>();
        sources.put("a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }");
        sources.put("a/B.java", "package a; public class B { Object w(Object o) { return o; } }");
        String body = """
                package a;
                import java.util.function.Function;
                public class %s extends %s {
                %s    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                    Function<String, Object> ref(Function<String, Object> g) { return g != null ? g : this::w; }
                }
                """;
        String generated = "    Object w(String o) { return o; }\n";
        sources.put("a/T.java", body.formatted("T", "B", ""));
        sources.put("a/Mid.java", "package a; public class Mid extends B {}");
        sources.put("a/Leaf.java", body.formatted("Leaf", "Mid", ""));
        sources.put("a/Ok.java", body.formatted("Ok", "B", ""));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            write(workspace, e.getKey(), e.getValue());
        }
        Map<String, String> full = new HashMap<>(sources);
        full.put("a/T.java", body.formatted("T", "B", generated));
        full.put("a/Mid.java", "package a; public class Mid extends B {\n" + generated + "}");
        compile(temp.resolve("noclass-build"), classes, List.of(), full);
        Files.delete(classes.resolve("a/T.class"));
        Files.delete(classes.resolve("a/Mid.class"));

        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        for (String owner : List.of("T", "Leaf")) {
            assertNoEdgeAndUnresolved(ran, "java:a." + owner + "#run(java.util.function.Function)",
                    "java:a.B#w(java.lang.Object)");
            assertNoEdgeAndUnresolved(ran, "java:a." + owner + "#ref(java.util.function.Function)",
                    "java:a.B#w(java.lang.Object)");
        }
        assertEdge(ran, "java:a.Ok#run(java.util.function.Function)", "java:a.B#w(java.lang.Object)");
        assertEdge(ran, "java:a.Ok#ref(java.util.function.Function)", "java:a.B#w(java.lang.Object)");
    }

    @Test
    @DisplayName("依存モジュールのクラスに .class が無いとき、継承元の overload を選んだ呼び出しは不採用にする")
    void inheritedMethodFromDependencyModuleWithoutClassFileIsRejected() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("mm-ws")).toRealPath();
        Path depSrc = Files.createDirectories(workspace.resolve("dep"));
        Path appSrc = Files.createDirectories(workspace.resolve("app"));
        Path depClasses = Files.createDirectories(temp.resolve("mm-dep-classes")).toRealPath();
        Path appClasses = Files.createDirectories(temp.resolve("mm-app-classes")).toRealPath();
        String opt = "package d; public class Opt { public String s() { return \"\"; } }";
        String abs = "package d; public abstract class AbsW { public abstract Object w(Object o); }";
        String t = "package d; public class T extends AbsW {}";
        String tFull = """
                package d;
                public class T extends AbsW {
                    public Object w(Object o) { return o; }
                    public Object w(String o) { return o; }
                }
                """;
        String byReceiver = """
                package a;
                import java.util.function.Function;
                public class U {
                    Function<d.Opt, Object> run(Function<d.Opt, Object> g, d.T t) { return g != null ? g : o -> t.w(o.s()); }
                }
                """;
        String bySubclass = """
                package a;
                import java.util.function.Function;
                public class S extends d.T {
                    Function<d.Opt, Object> run(Function<d.Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                }
                """;
        write(depSrc, "d/Opt.java", opt);
        write(depSrc, "d/AbsW.java", abs);
        write(depSrc, "d/T.java", t);
        write(appSrc, "a/U.java", byReceiver);
        write(appSrc, "a/S.java", bySubclass);
        compile(temp.resolve("mm-dep-build"), depClasses, List.of(),
                Map.of("d/Opt.java", opt, "d/AbsW.java", abs, "d/T.java", tFull));
        compile(temp.resolve("mm-app-build"), appClasses, List.of(depClasses),
                Map.of("a/U.java", byReceiver, "a/S.java", bySubclass));
        Files.delete(depClasses.resolve("d/T.class"));

        SourceSetAnalysisContext depCtx = new SourceSetAnalysisContext(
                ":dep|main", List.of(depSrc), List.of(depClasses), List.of(depClasses), List.of(),
                ParserConfiguration.LanguageLevel.JAVA_25, "25", false);
        SourceSetAnalysisContext appCtx = new SourceSetAnalysisContext(
                ":app|main", List.of(appSrc), List.of(appClasses, depClasses), List.of(appClasses),
                List.of(":dep|main"), ParserConfiguration.LanguageLevel.JAVA_25, "25", false);
        var request = new com.fukuemon.depwalk.javaanalyzer.protocol.AnalysisRequest(
                "1", "analysisRequest", "mm-req", workspace.toString(), null, "java", null, null, null, null, Map.of());
        var contexts = new com.fukuemon.depwalk.javaanalyzer.analysis.context.AnalysisContextFactory.Result(
                List.of(depCtx, appCtx), List.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var mapper = com.fukuemon.depwalk.javaanalyzer.io.ProtocolObjectMapper.create();
        com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner.RunStats stats;
        try (var writer = new com.fukuemon.depwalk.javaanalyzer.io.RecordWriter(out, mapper)) {
            stats = com.fukuemon.depwalk.javaanalyzer.analysis.pipeline.AnalysisRunner.run(
                    request, contexts, writer, true);
        }

        String records = out.toString(StandardCharsets.UTF_8);
        assertTrue(stats.callSiteSummary().contains("silentOmission=0"), stats.callSiteSummary());
        assertTrue(!records.contains("\"calleeMethodId\":\"java:d.AbsW#w(java.lang.Object)\""), records);
        for (String caller : List.of("java:a.U#run(java.util.function.Function,d.T)",
                "java:a.S#run(java.util.function.Function)")) {
            assertTrue(records.lines().anyMatch(line -> line.contains("\"recordType\":\"diagnostic\"")
                    && line.contains("JAVA_UNRESOLVED_SYMBOL") && line.contains(caller)), records);
        }
    }

    @Test
    @DisplayName("古い .class と書けない型の記録は、static import と交差型の全ての上限でも調べる")
    void staleMembersAreCheckedThroughStaticImportAndEveryBound() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("import-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve("import-classes")).toRealPath();
        Map<String, String> sources = new HashMap<>();
        sources.put("a/Opt.java", """
                package a;
                public class Opt {
                    public String s() { return ""; }
                    public b.D d() { return null; }
                    public $G g() { return null; }
                }
                """);
        sources.put("a/D.java", "package a; public class D {}");
        sources.put("b/D.java", "package b; public class D {}");
        sources.put("a/$G.java", "package a; public class $G { public void s() {} }");
        sources.put("a/XB.java",
                "package a; public class XB { public static Opt F; public static Object m(Object o) { return o; } }");
        String x = "package a; public class %s extends XB {\n%s}\n";
        Map<String, String> full = new HashMap<>();
        for (String name : List.of("X1", "X2")) {
            sources.put("a/" + name + ".java", x.formatted(name, "  public static Object m(D o) { return o; }\n"));
            full.put("a/" + name + ".java", x.formatted(name, "  public static Object m(b.D o) { return o; }\n"));
        }
        for (String name : List.of("X3", "X4")) {
            sources.put("a/" + name + ".java", x.formatted(name, ""));
            full.put("a/" + name + ".java", x.formatted(name,
                    "  public static $G F;\n  public static Object m($G o) { return o; }\n"
                            + "  public static Object ok(String s) { return s; }\n"));
        }
        String caller = """
                package a;
                import static a.%s;
                import java.util.function.Function;
                public class %s {
                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> %s; }
                }
                """;
        sources.put("a/C1.java", caller.formatted("X1.m", "C1", "m(o.d())"));
        sources.put("a/C2.java", caller.formatted("X2.*", "C2", "m(o.d())"));
        sources.put("a/C3.java", caller.formatted("X3.m", "C3", "m(o.g())"));
        sources.put("a/C4.java", caller.formatted("X4.*", "C4", "m(o.g())"));
        sources.put("a/Ok.java", """
                package a;
                import java.util.function.Function;
                public class Ok {
                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> X3.ok(o.s()); }
                }
                """);
        sources.put("a/C5.java", """
                package a;
                import static a.X3.F;
                public class C5 {
                    Runnable run(Runnable g) { return g != null ? g : F::s; }
                }
                """);
        sources.put("a/Fine.java", "package a; public class Fine { public Object f(Object o) { return o; } }");
        sources.put("a/I2.java", "package a; public interface I2 { Object f(Integer o); }");
        full.put("a/I2.java", "package a; public interface I2 { Object f(Integer o); Object f(String o); }");
        sources.put("a/Z.java", """
                package a;
                import java.util.function.Function;
                public class Z {
                    <Y extends Fine & I2> Function<String, Object> ref(boolean c, Y y) { return c ? null : y::f; }
                }
                """);
        for (Map.Entry<String, String> e : sources.entrySet()) {
            write(workspace, e.getKey(), e.getValue());
        }
        Map<String, String> compiled = new HashMap<>(sources);
        compiled.putAll(full);
        compile(temp.resolve("import-build"), classes, List.of(), compiled);

        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());

        for (String name : List.of("C1", "C2", "C3", "C4")) {
            assertNoEdgeAndUnresolved(ran, "java:a." + name + "#run(java.util.function.Function)",
                    "java:a.XB#m(java.lang.Object)");
        }
        assertNoEdgeAndUnresolved(ran, "java:a.C5#run(java.lang.Runnable)", "java:a.Opt#s()");
        assertNoEdgeAndUnresolved(ran, "java:a.Z#ref(boolean,a.Fine)", "java:a.Fine#f(java.lang.Object)");
        // $ で始まる型の名前を書けないメンバーがあっても、同じクラスの他の生成メンバーは解決できる。
        assertEdge(ran, "java:a.Ok#run(java.util.function.Function)", "java:a.X3#ok(java.lang.String)");
    }

    @Test
    @DisplayName("スタブを差し込まないローカルクラスと interface は、.class にだけあるメソッドと同じ名前の呼び出しを不採用にする")
    void classOnlyMethodsOfLocalClassesAndInterfacesAreRejected() throws Exception {
        String base = "package a; public class B { public Object w(Object o) { return o; } }";
        String local = """
                package a;
                import java.util.function.Function;
                public class T {
                    void m() {
                        class L extends B {
                            %s
                            Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                        }
                    }
                }
                """;
        String generated = "public Object w(String o) { return o; }";
        assertRejected(analyzeWithout("local", Map.of("a/B.java", base, "a/T.java", local.formatted("")),
                Map.of("a/T.java", local.formatted(generated))), "java:a.B#w(java.lang.Object)");

        String outside = """
                package a;
                import java.util.function.Function;
                public class T {
                    Function<Opt, Object> m(Function<Opt, Object> g) {
                        class L extends B {
                            %s
                        }
                        L l = new L();
                        return g != null ? g : o -> l.w(o.s());
                    }
                }
                """;
        assertRejected(analyzeWithout("local-outside", Map.of("a/B.java", base, "a/T.java", outside.formatted("")),
                Map.of("a/T.java", outside.formatted(generated))), "java:a.B#w(java.lang.Object)");

        String enclosing = """
                package a;
                import java.util.function.Function;
                public class T {
                    Object w(Object o) { return o; }
                    void m() {
                        class L {
                            %s
                            Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                        }
                    }
                }
                """;
        assertRejected(analyzeWithout("local-enclosing", Map.of("a/T.java", enclosing.formatted("")),
                Map.of("a/T.java", enclosing.formatted(generated))), "java:a.T#w(java.lang.Object)");

        String i1 = "package a; public interface I1 { default Object w(Object o) { return o; } }";
        String i2 = "package a; public interface I2 extends I1 { %s }";
        String defaultW = "default Object w(String o) { return o; }";
        String caller = """
                package a;
                import java.util.function.Function;
                public class T {
                    Function<Opt, Object> run(Function<Opt, Object> g, I2 c) { return g != null ? g : o -> c.w(o.s()); }
                    Function<String, Object> ref(boolean b, I2 c) { return b ? null : c::w; }
                }
                """;
        AnalysisTestSupport.Ran ran = analyzeWithout("iface-extra",
                Map.of("a/I1.java", i1, "a/I2.java", i2.formatted(""), "a/T.java", caller),
                Map.of("a/I2.java", i2.formatted(defaultW)));
        assertNoEdgeAndUnresolved(ran, "java:a.T#run(java.util.function.Function,a.I2)", "java:a.I1#w(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#ref(boolean,a.I2)", "java:a.I1#w(java.lang.Object)");
    }

    @Test
    @DisplayName("生成した入れ子の型を受け手にしても、その先の superclass に .class が無ければ不採用にする")
    void missingClassFileBeyondGeneratedReceiverIsRejected() throws Exception {
        String c = "package a; public class C { %s }";
        String a = "package a; public class A { public Object w(Object o) { return o; } }";
        String b = "package a; public class B extends A { %s }";
        String t = """
                package a;
                import java.util.function.Function;
                public class T {
                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> C.n().w(o.s()); }
                }
                """;
        assertRejected(analyzeWithout("stub-receiver",
                Map.of("a/A.java", a, "a/B.java", b.formatted(""), "a/C.java", c.formatted(""), "a/T.java", t),
                Map.of("a/B.java", b.formatted("public Object w(String o) { return o; }"),
                        "a/C.java", c.formatted("public static class N extends B {} public static N n() { return null; }")),
                "a/B.class"), "java:a.A#w(java.lang.Object)");
    }

    @Test
    @DisplayName("無修飾の呼び出しは、選んだクラスより内側のクラスに .class が無ければ不採用にし、匿名クラスは親の型を調べる")
    void unqualifiedCallPastEnclosingClassWithoutClassFileIsRejected() throws Exception {
        String generated = "Object w(String o) { return o; }";
        String enclosing = """
                package a;
                import java.util.function.Function;
                public class T {
                    Object w(Object o) { return o; }
                    class In {
                        %s
                        Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                    }
                }
                """;
        assertRejected(analyzeWithout("enc-inner-only", Map.of("a/T.java", enclosing.formatted("")),
                Map.of("a/T.java", enclosing.formatted(generated)), "a/T$In.class"), "java:a.T#w(java.lang.Object)");

        String x = "package a; public class X { public static Object w(Object o) { return o; } }";
        String imported = """
                package a;
                import static a.X.w;
                import java.util.function.Function;
                public class T {
                    %s
                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                }
                """;
        assertRejected(analyzeWithout("import-hidden", Map.of("a/X.java", x, "a/T.java", imported.formatted("")),
                Map.of("a/T.java", imported.formatted(generated)), "a/T.class"), "java:a.X#w(java.lang.Object)");

        Map<String, String> anonymous = Map.of(
                "a/B.java", "package a; public class B { Object w(Object o) { return o; } }",
                "a/P.java", "package a; public class P {}",
                "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        public class T {
                            Object w(Object o) { return o; }
                            Object outer() {
                                return new P() {
                                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                                };
                            }
                            Object inherited() {
                                return new B() {
                                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                                };
                            }
                        }
                        """);
        // 匿名クラス自身の .class が無くても、親の型に .class があれば解決する。
        AnalysisTestSupport.Ran own = analyzeWithout("anon-own", anonymous, Map.of(), "a/T$1.class", "a/T$2.class");
        assertTrue(own.byType("callEdge").stream()
                        .anyMatch(e -> "java:a.T#w(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> own.byType("callEdge").toString());
        assertTrue(own.byType("callEdge").stream()
                        .anyMatch(e -> "java:a.B#w(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> own.byType("callEdge").toString());
        assertRejected(analyzeWithout("anon-parent", anonymous, Map.of(), "a/P.class"), "java:a.T#w(java.lang.Object)");
    }

    @Test
    @DisplayName("enum の定数の本体は、自分の .class が無くても親の型があれば解決する")
    void enumConstantBodyWithoutOwnClassFileIsResolved() throws Exception {
        AnalysisTestSupport.Ran ran = analyzeWithout("enum-body", Map.of("a/E.java", """
                package a;
                import java.util.function.Function;
                public enum E {
                    A {
                        Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> w(o.s()); }
                    };
                    Object w(Object o) { return o; }
                }
                """), Map.of(), "a/E$1.class");
        assertTrue(ran.byType("callEdge").stream()
                        .anyMatch(e -> "java:a.E#w(java.lang.Object)".equals(e.get("calleeMethodId"))),
                () -> ran.byType("callEdge").toString());
    }

    @Test
    @DisplayName(".class が無い interface・交差型の上限・constructor の型を通る呼び出しは不採用にし、自分のメソッドは変えない")
    void missingClassFileOfInterfaceBoundOrConstructorIsRejected() throws Exception {
        String i1 = "package a; public interface I1 { default Object w(Object o) { return o; } }";
        String i2 = "package a; public interface I2 extends I1 { %s }";
        String defaultW = "default Object w(String o) { return o; }";
        String caller = """
                package a;
                import java.util.function.Function;
                public class T {
                    Function<Opt, Object> mid(Function<Opt, Object> g, I3 c) { return g != null ? g : o -> c.w(o.s()); }
                    Function<Opt, Object> impl(Function<Opt, Object> g, C c) { return g != null ? g : o -> c.w(o.s()); }
                }
                """;
        AnalysisTestSupport.Ran iface = analyzeWithout("iface-noclass",
                Map.of("a/I1.java", i1, "a/I2.java", i2.formatted(""), "a/T.java", caller,
                        "a/I3.java", "package a; public interface I3 extends I2 {}",
                        "a/C.java", "package a; public class C implements I2 {}"),
                Map.of("a/I2.java", i2.formatted(defaultW)), "a/I2.class");
        assertNoEdgeAndUnresolved(iface, "java:a.T#mid(java.util.function.Function,a.I3)", "java:a.I1#w(java.lang.Object)");
        assertNoEdgeAndUnresolved(iface, "java:a.T#impl(java.util.function.Function,a.C)", "java:a.I1#w(java.lang.Object)");

        String fine = "package a; public class Fine { public Object f(Object o) { return o; } }";
        String second = "package a; public interface I2 { Object f(Integer o); %s }";
        AnalysisTestSupport.Ran intersection = analyzeWithout("inter-noclass",
                Map.of("a/Fine.java", fine, "a/I2.java", second.formatted(""), "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        public class T {
                            <Z extends Fine & I2> Function<String, Object> run(boolean c, Z z) { return c ? null : z::f; }
                        }
                        """),
                Map.of("a/I2.java", second.formatted("Object f(String o);")), "a/I2.class");
        assertRejected(intersection, "java:a.Fine#f(java.lang.Object)");

        String c = "package a; public class C { C(Object o) {} %s }";
        AnalysisTestSupport.Ran constructor = analyzeWithout("ctor-noclass",
                Map.of("a/C.java", c.formatted(""), "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        public class T {
                            Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> new C(o.s()); }
                        }
                        """),
                Map.of("a/C.java", c.formatted("C(String o) {}")), "a/C.class");
        assertRejected(constructor, "java:a.C#<init>(java.lang.Object)");

        // 呼び出し先のクラス自身に .class が無い形は、生成されるメソッドがあっても変えない。
        String own = "package a; public class C { Object w(Object o) { return o; } %s }";
        AnalysisTestSupport.Ran ownMethod = analyzeWithout("own-noclass",
                Map.of("a/C.java", own.formatted(""), "a/T.java", """
                        package a;
                        import java.util.function.Function;
                        public class T {
                            Function<Opt, Object> run(Function<Opt, Object> g, C c) { return g != null ? g : o -> c.w(o.s()); }
                        }
                        """),
                Map.of("a/C.java", own.formatted("Object w(String o) { return o; }")), "a/C.class");
        assertEdge(ownMethod, "java:a.T#run(java.util.function.Function,a.C)", "java:a.C#w(java.lang.Object)");
    }

    @Test
    @DisplayName(".class が無いクラスで継承した field を使う文は javac の結果を使わない")
    void inheritedFieldWithoutClassFileIsRejected() throws Exception {
        Map<String, String> fields = new HashMap<>();
        fields.put("a/Lg.java", "package a; public class Lg { Object go(Object o) { return o; } }");
        fields.put("a/Lg2.java", "package a; public class Lg2 { Object go(Object o) { return o; } }");
        fields.put("a/B.java", "package a; public class B { Lg log; }");
        fields.put("a/C.java", "package a; public class C extends B {}");
        String t = """
                package a;
                import java.util.function.Function;
                public class T extends B {
                    %s
                    Function<Opt, Object> run(Function<Opt, Object> g) { return g != null ? g : o -> log.go(o.s()); }
                    Function<Opt, Object> other(Function<Opt, Object> g, C c) { return g != null ? g : o -> c.log.go(o.s()); }
                }
                """;
        fields.put("a/T.java", t.formatted(""));
        AnalysisTestSupport.Ran ran = analyzeWithout("field-noclass", fields,
                Map.of("a/T.java", t.formatted("Lg2 log;"), "a/C.java", "package a; public class C extends B { Lg2 log; }"),
                "a/T.class", "a/C.class");
        assertNoEdgeAndUnresolved(ran, "java:a.T#run(java.util.function.Function)", "java:a.Opt#s()");
        assertNoEdgeAndUnresolved(ran, "java:a.T#other(java.util.function.Function,a.C)", "java:a.Opt#s()");
    }

    @Test
    @DisplayName("ローカルの型の .class にソースより多い constructor があれば、引数の数によらず constructor の呼び出しを不採用にする")
    void generatedConstructorOfLocalClassIsRejected() throws Exception {
        String t = """
                package a;
                import java.util.function.Function;
                public class T {
                    void same(Function<Opt, Object> g) {
                        class L {
                            L(Object o) {}
                            %s
                        }
                        g = g != null ? g : o -> new L(o.s());
                    }
                    void other(Function<Opt, Object> g) {
                        class M {
                            class N {
                                N(Object o) {}
                                %s
                            }
                        }
                        M m = new M();
                        g = g != null ? g : o -> m.new N(o.s());
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = analyzeWithout("local-ctor",
                Map.of("a/T.java", t.formatted("", "")),
                Map.of("a/T.java", t.formatted("L(String o) {}", "N(String a, String b) {}")));
        assertRejected(ran, "java:a.T$1L#<init>(java.lang.Object)");
        assertNoEdgeAndUnresolved(ran, "java:a.T#other(java.util.function.Function)",
                "java:a.T$1M$N#<init>(java.lang.Object)");
    }

    @Test
    @DisplayName("生成された constructor が無いローカルの型は、値の捕捉と暗黙の canonical constructor があっても解決する")
    void explicitConstructorOfCompleteLocalTypeIsResolved() throws Exception {
        String t = """
                package a;
                import java.util.function.Function;
                public class T {
                    void captured(Function<Opt, Object> g, String cap) {
                        class L {
                            L(Object o) { cap.trim(); }
                        }
                        g = g != null ? g : o -> new L(o.s());
                    }
                    void records(Function<Opt, Object> g) {
                        record R(String a) {
                            R(Object o, int n) { this(o.toString()); }
                        }
                        g = g != null ? g : o -> new R(o.s(), 1);
                        g = g != null ? g : o -> new R(o.s());
                    }
                }
                """;
        AnalysisTestSupport.Ran ran = analyzeWithout("local-ctor-complete", Map.of("a/T.java", t), Map.of());
        String captured = "java:a.T#captured(java.util.function.Function,java.lang.String)";
        String records = "java:a.T#records(java.util.function.Function)";
        assertEdge(ran, captured, "java:a.T$1L#<init>(java.lang.Object)");
        assertEdge(ran, captured, "java:a.Opt#s()");
        assertEdge(ran, records, "java:a.T$1R#<init>(java.lang.Object,int)");
        assertEdge(ran, records, "java:a.T$1R#<init>(java.lang.String)");
        assertEdge(ran, records, "java:a.Opt#s()");
    }

    /**
     * {@code sources} を解析する。{@code .class} は {@code generated} で上書きしたソースからコンパイルし、
     * {@code dropped} を消す。{@code a.Opt} は共通で足す。
     */
    private AnalysisTestSupport.Ran analyzeWithout(
            String name, Map<String, String> sources, Map<String, String> generated, String... dropped)
            throws Exception {
        Path workspace = Files.createDirectories(temp.resolve(name + "-ws")).toRealPath();
        Path classes = Files.createDirectories(temp.resolve(name + "-classes")).toRealPath();
        Map<String, String> analyzed = new HashMap<>(sources);
        analyzed.put("a/Opt.java", "package a; public class Opt { public String s() { return \"\"; } }");
        for (Map.Entry<String, String> e : analyzed.entrySet()) {
            write(workspace, e.getKey(), e.getValue());
        }
        Map<String, String> compiled = new HashMap<>(analyzed);
        compiled.putAll(generated);
        compile(temp.resolve(name + "-build"), classes, List.of(), compiled);
        for (String file : dropped) {
            Files.delete(classes.resolve(file));
        }
        Map<String, Object> meta = AnalysisTestSupport.classesDirMetadata(classes);
        meta.put("allowIncompleteAnalysis", List.of("true"));
        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, meta);
        assertEquals(0, ran.exitCode(), () -> ran.stderr() + ran.records());
        return ran;
    }

    private static void assertRejected(AnalysisTestSupport.Ran ran, String wrongCallee) {
        assertTrue(ran.byType("callEdge").stream().noneMatch(e -> wrongCallee.equals(e.get("calleeMethodId"))),
                () -> "unexpected edge to " + wrongCallee + " in " + ran.byType("callEdge"));
        assertTrue(ran.stderr().contains("silentOmission=0"), ran.stderr());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d -> "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                        && "call".equals(d.get("omission"))),
                () -> "expected unresolved call diagnostic: " + ran.byType("diagnostic"));
    }

    private static void assertNoEdgeAndUnresolved(AnalysisTestSupport.Ran ran, String caller, String callee) {
        assertNoEdge(ran, caller, callee);
        assertTrue(ran.stderr().contains("silentOmission=0"),
                () -> "expected silentOmission=0 in stderr: " + ran.stderr());
        assertTrue(ran.byType("diagnostic").stream().anyMatch(d ->
                        "JAVA_UNRESOLVED_SYMBOL".equals(d.get("code"))
                                && "call".equals(d.get("omission"))
                                && caller.equals(d.get("relatedMethodId"))),
                () -> "expected JAVA_UNRESOLVED_SYMBOL diagnostic for " + caller + ": " + ran.byType("diagnostic"));
    }

    private static void assertNoEdge(AnalysisTestSupport.Ran ran, String caller, String callee) {
        assertTrue(ran.byType("callEdge").stream().noneMatch(e ->
                        caller.equals(e.get("callerMethodId")) && callee.equals(e.get("calleeMethodId"))),
                () -> "unexpected edge " + caller + " -> " + callee + " in " + ran.byType("callEdge"));
    }

    private static Set<String> edgeSignatures(AnalysisTestSupport.Ran ran) {
        return ran.byType("callEdge").stream()
                .map(e -> e.get("callerMethodId") + " -> " + e.get("calleeMethodId"))
                .collect(Collectors.toSet());
    }

    private static String safeRead(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "<unreadable: " + e + ">";
        }
    }

    @Test
    @DisplayName("型の名前と違うファイルにある型を調べる処理が失敗しても、呼び出しの索引を作る")
    void failureWhileFindingRelocatedTypes() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("find-ws")).toRealPath();
        Path file = write(workspace, "example/Simple.java", """
                package example;
                public class Simple {
                    void a() { b(); }
                    void b() {}
                }
                """);
        Path dependencyRoot = Files.createDirectories(temp.resolve("find-dependency")).toRealPath();
        write(dependencyRoot, "zzz/Relocated.java", "package zzz; class Relocated {}");
        SourceSetAnalysisContext ctx = contextFor(workspace, List.of(), List.of(), "25", false);
        JavaCompiler delegate = ToolProvider.getSystemJavaCompiler();
        AtomicBoolean thrown = new AtomicBoolean();
        JavaCompiler failingFindCompiler = (JavaCompiler) Proxy.newProxyInstance(
                JavaCompiler.class.getClassLoader(), new Class<?>[] {JavaCompiler.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getTask")) {
                        for (Object unit : (Iterable<?>) args[5]) {
                            if (((JavaFileObject) unit).toUri().getPath().endsWith("/Relocated.java")) {
                                thrown.set(true);
                                throw new IllegalStateException("find boom");
                            }
                        }
                    }
                    return method.invoke(delegate, args);
                });

        JavacCallIndex index = JavacCallIndex.buildWithCompiler(
                workspace, ctx, List.of(file), JavacCallIndex.pathsByReal(List.of(file)),
                List.of(dependencyRoot), List.of(dependencyRoot), List.of(), () -> failingFindCompiler);

        assertTrue(thrown.get());
        assertTrue(index.isAvailable(), index::unavailableReason);
    }

    /** {@code getTask} で返した {@link com.sun.source.util.JavacTask} の {@code analyze()} 時に指定例外を投げるテスト用コンパイラ。 */
    private static final class FailingTaskCompiler implements JavaCompiler {
        private final JavaCompiler delegate;
        private final RuntimeException toThrowOnAnalyze;

        FailingTaskCompiler(JavaCompiler delegate, RuntimeException toThrowOnAnalyze) {
            this.delegate = delegate;
            this.toThrowOnAnalyze = toThrowOnAnalyze;
        }

        @Override
        public CompilationTask getTask(
                Writer out,
                JavaFileManager fileManager,
                DiagnosticListener<? super JavaFileObject> diagnosticListener,
                Iterable<String> options,
                Iterable<String> classes,
                Iterable<? extends JavaFileObject> compilationUnits) {
            com.sun.source.util.JavacTask realTask = (com.sun.source.util.JavacTask) delegate.getTask(
                    out, fileManager, diagnosticListener, options, classes, compilationUnits);
            return new com.sun.source.util.JavacTask() {
                @Override
                public Iterable<? extends com.sun.source.tree.CompilationUnitTree> parse() throws IOException {
                    return realTask.parse();
                }

                @Override
                public Iterable<? extends javax.lang.model.element.Element> analyze() {
                    throw toThrowOnAnalyze;
                }

                @Override
                public Iterable<? extends JavaFileObject> generate() throws IOException {
                    return realTask.generate();
                }

                @Override
                public void setTaskListener(com.sun.source.util.TaskListener taskListener) {
                    realTask.setTaskListener(taskListener);
                }

                @Override
                public void addTaskListener(com.sun.source.util.TaskListener taskListener) {
                    realTask.addTaskListener(taskListener);
                }

                @Override
                public void removeTaskListener(com.sun.source.util.TaskListener taskListener) {
                    realTask.removeTaskListener(taskListener);
                }

                @Override
                public javax.lang.model.type.TypeMirror getTypeMirror(
                        Iterable<? extends com.sun.source.tree.Tree> path) {
                    return realTask.getTypeMirror(path);
                }

                @Override
                public javax.lang.model.util.Elements getElements() {
                    return realTask.getElements();
                }

                @Override
                public javax.lang.model.util.Types getTypes() {
                    return realTask.getTypes();
                }

                @Override
                public void addModules(Iterable<String> moduleNames) {
                    realTask.addModules(moduleNames);
                }

                @Override
                public void setProcessors(Iterable<? extends javax.annotation.processing.Processor> processors) {
                    realTask.setProcessors(processors);
                }

                @Override
                public void setLocale(Locale locale) {
                    realTask.setLocale(locale);
                }

                @Override
                public Boolean call() {
                    return realTask.call();
                }
            };
        }

        @Override
        public StandardJavaFileManager getStandardFileManager(
                DiagnosticListener<? super JavaFileObject> diagnosticListener,
                Locale locale,
                java.nio.charset.Charset charset) {
            return delegate.getStandardFileManager(diagnosticListener, locale, charset);
        }

        @Override
        public int isSupportedOption(String option) {
            return delegate.isSupportedOption(option);
        }

        @Override
        public int run(InputStream in, OutputStream out, OutputStream err, String... arguments) {
            return delegate.run(in, out, err, arguments);
        }

        @Override
        public Set<javax.lang.model.SourceVersion> getSourceVersions() {
            return delegate.getSourceVersions();
        }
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
