package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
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
