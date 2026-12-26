package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.IncompleteAnalysisException;
import com.fukuemon.depwalk.javaanalyzer.protocol.FailureDetail;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("JAVA_INCOMPLETE_ANALYSIS 失敗時の不足入力と次の操作の案内")
class IncompleteAnalysisHintsTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("自動 discovery で classes ディレクトリが無いモジュールがあるとき、モジュール名と gradle classes の案内を足し、未実装機能や絶対パスを出さない")
    void discoveryReportsMissingClassesDirectories() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("missing-classes")).toRealPath();
        Path appSrc = workspace.resolve("app/src/main/java");
        Path libSrc = workspace.resolve("lib/src/main/java");
        write(appSrc.resolve("com/example/app/App.java"), """
                package com.example.app;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);
        write(libSrc.resolve("com/example/lib/Lib.java"), """
                package com.example.lib;
                public class Lib {
                    public void ok() {}
                }
                """);

        MultiContextAnalysisTestSupport.Project app = new MultiContextAnalysisTestSupport.Project(
                ":app",
                workspace.resolve("app"),
                List.of(appSrc),
                List.of(),
                List.of(workspace.resolve("app/build/classes/java/main")),
                List.of(":lib"));
        MultiContextAnalysisTestSupport.Project lib = new MultiContextAnalysisTestSupport.Project(
                ":lib",
                workspace.resolve("lib"),
                List.of(libSrc),
                List.of(),
                List.of(workspace.resolve("lib/build/classes/java/main")),
                List.of());

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(app, lib), null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        Map<String, Object> error = singleIncompleteError(ran);
        String message = (String) error.get("message");
        assertTrue(message.contains("No compiled classes for 2 modules (:app, :lib). Run: gradle classes."),
                () -> "unexpected message: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        assertMetadataAndDetailsIntact(error, 1, 2);
    }

    @Test
    @DisplayName("自動 discovery で gradlew があり classes ディレクトリが無いとき、./gradlew classes を案内する")
    void discoveryPrefersGradleWrapperCommandWhenPresent() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("missing-classes-wrapper")).toRealPath();
        Files.writeString(workspace.resolve("gradlew"), "#!/bin/sh\n");
        Path appSrc = workspace.resolve("app/src/main/java");
        write(appSrc.resolve("com/example/app/App.java"), """
                package com.example.app;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);

        MultiContextAnalysisTestSupport.Project app = new MultiContextAnalysisTestSupport.Project(
                ":app",
                workspace.resolve("app"),
                List.of(appSrc),
                List.of(),
                List.of(workspace.resolve("app/build/classes/java/main")),
                List.of());

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(app), null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("No compiled classes for 1 module (:app). Run: ./gradlew classes."),
                () -> "unexpected message: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("自動 discovery で classes ディレクトリはあるが class ファイルが 0 件のとき、空である旨と gradle classes を案内する")
    void discoveryReportsEmptyClassesDirectory() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("empty-classes")).toRealPath();
        Path appSrc = workspace.resolve("app/src/main/java");
        Path emptyClasses = Files.createDirectories(workspace.resolve("app/build/classes/java/main"));
        write(emptyClasses.resolve("application.properties"), "key=value\n");
        write(appSrc.resolve("com/example/app/App.java"), """
                package com.example.app;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);

        MultiContextAnalysisTestSupport.Project app = new MultiContextAnalysisTestSupport.Project(
                ":app",
                workspace.resolve("app"),
                List.of(appSrc),
                List.of(),
                List.of(emptyClasses),
                List.of());

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(app), null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        Map<String, Object> error = singleIncompleteError(ran);
        String message = (String) error.get("message");
        assertTrue(message.contains(
                        "app/build/classes/java/main exists but contains no class files;"
                                + " the last compilation probably failed. Run: gradle classes, and fix its errors first."),
                () -> "unexpected message: " + message);
        assertFalse(message.contains("No compiled classes"), () -> "should not claim dir is missing: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        assertMetadataAndDetailsIntact(error, 1, 0);
    }

    @Test
    @DisplayName("明示 sourceRoots で workspace に target/classes があるのに classpath へ渡していないとき、classpath への追加を案内する")
    void explicitReportsExistingUnpassedClassesDirectory() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("unpassed-classes")).toRealPath();
        Path source = workspace.resolve("com/example/App.java");
        write(source, """
                package com.example;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);
        Path helperSource = tempDir.resolve("helper-src/com/example/Compiled.java");
        write(helperSource, """
                package com.example;
                public class Compiled {}
                """);
        Path targetClasses = Files.createDirectories(workspace.resolve("target/classes"));
        compile(helperSource, targetClasses);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains(
                        "target/classes exists but is not on the classpath."
                                + " Add: --analyzer-meta classpath=target/classes."),
                () -> "unexpected message: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("明示 sourceRoots で渡した classes ディレクトリが空のとき、空である旨を案内する")
    void explicitReportsEmptyClassesDirectoryOnClasspath() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("explicit-empty-classes")).toRealPath();
        Files.writeString(workspace.resolve("pom.xml"), "<project/>\n");
        Path emptyClasses = Files.createDirectories(workspace.resolve("target/classes"));
        write(workspace.resolve("com/example/App.java"), """
                package com.example;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("classpath", List.of(emptyClasses.toString()));
        metadata.put("javaLanguageLevel", List.of("25"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains(
                        "target/classes exists but contains no class files;"
                                + " the last compilation probably failed. Run: mvn compile, and fix its errors first."),
                () -> "unexpected message: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("jar が不足して import した package がどこにも無いとき、不足 package とファイル数および classpath 追加を案内する")
    void reportsMissingImportedPackagesWithoutFalsePositives() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("missing-jar")).toRealPath();
        Path compiledClasses = Files.createDirectories(workspace.resolve("classes"));
        Path compiledSrc = tempDir.resolve("compiled-src/com/example/Local.java");
        write(compiledSrc, """
                package com.example;
                public class Local {
                    public void ok() {}
                }
                """);
        compile(compiledSrc, compiledClasses);

        Path presentSrc = tempDir.resolve("present-src");
        Path presentClass = presentSrc.resolve("org/example/present/Present.java");
        Path mrClass = presentSrc.resolve("org/example/mr/MultiRelease.java");
        write(presentClass, "package org.example.present;\npublic class Present {}\n");
        write(mrClass, "package org.example.mr;\npublic class MultiRelease {}\n");
        Path jarClasses = Files.createDirectories(tempDir.resolve("jar-classes"));
        compile(presentClass, jarClasses);
        compile(mrClass, jarClasses);

        Path presentJar = tempDir.resolve("present.jar");
        writeJarWithCompiledEntries(presentJar, Map.of(
                "org/example/present/Present.class", jarClasses.resolve("org/example/present/Present.class"),
                "META-INF/versions/17/org/example/mr/MultiRelease.class",
                jarClasses.resolve("org/example/mr/MultiRelease.class")));

        write(workspace.resolve("com/example/Local.java"), """
                package com.example;
                public class Local {
                    public void ok() {}
                }
                """);
        write(workspace.resolve("com/example/First.java"), """
                package com.example;
                import java.util.List;
                import org.example.present.Present;
                import org.example.mr.MultiRelease;
                import org.example.missing.Helper;
                import static org.example.missing.Util.run;
                public class First {
                    void call(List<String> items) {
                        new Local().ok();
                        Helper.go();
                    }
                }
                """);
        write(workspace.resolve("com/example/Second.java"), """
                package com.example;
                import org.example.missing.Another;
                import org.example.other.*;
                public class Second {
                    void call() { Another.go(); }
                }
                """);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("classpath", List.of(compiledClasses.toString(), presentJar.toString()));
        metadata.put("javaLanguageLevel", List.of("25"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        Map<String, Object> error = singleIncompleteError(ran);
        String message = (String) error.get("message");
        assertTrue(message.contains(
                        "No class was found for these imported packages: org.example.missing (2 files),"
                                + " org.example.other (1 file). Add the jar with --analyzer-meta classpath=<path>."),
                () -> "unexpected message: " + message);
        assertFalse(message.contains("java.util"), () -> "JDK package must not be reported: " + message);
        assertFalse(message.contains("com.example"), () -> "source package must not be reported: " + message);
        assertFalse(message.contains("org.example.present"), () -> "jar package must not be reported: " + message);
        assertFalse(message.contains("org.example.mr"), () -> "MR-JAR package must not be reported: " + message);
        assertFalse(message.contains("No compiled classes"), () -> "classes exist: " + message);
        assertFalse(message.contains("no class files"), () -> "classes are non-empty: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        assertMetadataAndDetailsIntact(error, 2, 0);
    }

    @Test
    @DisplayName("IncompleteAnalysisException.withHints で案内を足しても、details と metadata は変わらない")
    void withHintsPreservesDetailsAndMetadata() {
        List<FailureDetail> details = List.of(new FailureDetail(
                "JAVA_UNRESOLVED_SYMBOL",
                "unresolved-method-call",
                SourceLocation.of("com/example/App.java", 3),
                Map.of("reason", "unresolved-method-call")));
        Map<String, Object> metadata = Map.of("total", 1L, "reasonCounts", Map.of("JAVA_UNRESOLVED_SYMBOL:unresolved-method-call", 1L));
        IncompleteAnalysisException base = new IncompleteAnalysisException("base message", details, metadata);

        IncompleteAnalysisException enriched = base.withHints(List.of("hint one", "hint two"));

        assertEquals("base message\nhint one\nhint two", enriched.getMessage());
        assertEquals(base.details(), enriched.details());
        assertEquals(base.metadata(), enriched.metadata());
    }

    @Test
    @DisplayName("classes が無いモジュールが 4 件以上あるとき、先頭 3 件に省略記号を付けて案内する")
    void missingModulesAreTruncatedAfterThree() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("many-modules")).toRealPath();
        List<MultiContextAnalysisTestSupport.Project> projects = new java.util.ArrayList<>();
        for (String name : List.of("a", "b", "c", "d")) {
            Path src = workspace.resolve(name + "/src/main/java");
            write(src.resolve("com/example/" + name + "/Main.java"),
                    "package com.example." + name + ";\npublic class Main { void run() { Missing.go(); } }\n");
            projects.add(new MultiContextAnalysisTestSupport.Project(
                    ":" + name,
                    workspace.resolve(name),
                    List.of(src),
                    List.of(),
                    List.of(workspace.resolve(name + "/build/classes/java/main")),
                    List.of()));
        }

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, projects, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("No compiled classes for 4 modules (:a, :b, :c, ...). Run: gradle classes."),
                () -> "unexpected message: " + message);
    }

    private static Map<String, Object> singleIncompleteError(AnalysisTestSupport.Ran ran) {
        List<Map<String, Object>> errors = ran.byType("error");
        assertEquals(1, errors.size(), () -> "expected 1 error record: " + errors);
        Map<String, Object> error = errors.get(0);
        assertEquals("JAVA_INCOMPLETE_ANALYSIS", error.get("code"));
        assertNotNull(error.get("message"));
        return error;
    }

    private static void assertMetadataAndDetailsIntact(
            Map<String, Object> error, int expectedDetailCount, int expectedSootUpUnavailableContexts) {
        List<Map<String, Object>> details = AnalysisTestSupport.field(error, "details");
        assertEquals(expectedDetailCount, details.size());
        Map<String, Object> metadata = AnalysisTestSupport.field(error, "metadata");
        assertEquals(expectedDetailCount, ((Number) metadata.get("total")).intValue());
        Map<String, Object> reasonCounts = AnalysisTestSupport.field(metadata, "reasonCounts");
        int sum = reasonCounts.values().stream().mapToInt(v -> ((Number) v).intValue()).sum();
        assertEquals(expectedDetailCount, sum);
        if (expectedSootUpUnavailableContexts > 0) {
            assertEquals(expectedSootUpUnavailableContexts,
                    ((Number) metadata.get("sootUpUnavailableContexts")).intValue());
        } else {
            assertFalse(metadata.containsKey("sootUpUnavailableContexts"));
        }
    }

    private static void assertNoUnimplementedHintsOrAbsolutePath(String message, Path workspace) {
        assertFalse(message.contains("compile=true"), () -> "unimplemented compile=true in message: " + message);
        assertFalse(message.contains("buildTool"), () -> "unimplemented buildTool in message: " + message);
        assertFalse(message.contains("mavenHome"), () -> "unimplemented mavenHome in message: " + message);
        assertFalse(message.contains(workspace.toString()), () -> "absolute path leaked in message: " + message);
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    private static void compile(Path sourceFile, Path outputDir) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK compiler is required");
        int rc = compiler.run(null, null, null,
                "--release", String.valueOf(Runtime.version().feature()),
                "-d", outputDir.toString(),
                sourceFile.toString());
        assertEquals(0, rc, "compilation of helper source must succeed");
    }

    private static void writeJarWithCompiledEntries(Path jarPath, Map<String, Path> entries) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jarPath))) {
            for (Map.Entry<String, Path> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(Files.readAllBytes(entry.getValue()));
                zip.closeEntry();
            }
        }
    }
}
