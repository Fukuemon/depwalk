package com.fukuemon.depwalk.javaanalyzer.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fukuemon.depwalk.javaanalyzer.Main;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.IncompleteAnalysisException;
import com.fukuemon.depwalk.javaanalyzer.protocol.FailureDetail;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    @DisplayName("自動 discovery で classes ディレクトリが無いモジュールがあるとき、モジュール名と workspace ルートでの gradle classes 実行を案内し、未実装機能や絶対パスを出さない")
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
        assertTrue(message.contains(
                        "No compiled classes for 2 modules (:app, :lib). Run in the workspace root: gradle classes."),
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
        assertTrue(message.contains(
                        "No compiled classes for 1 module (:app). Run in the workspace root: ./gradlew classes."),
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
                        "<workspace-root>/app/build/classes/java/main exists but contains no class files;"
                                + " the last compilation probably failed."
                                + " Run in the workspace root: gradle classes, and fix its errors first."),
                () -> "unexpected message: " + message);
        assertFalse(message.contains("No compiled classes"), () -> "should not claim dir is missing: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        assertMetadataAndDetailsIntact(error, 1, 0);
    }

    @Test
    @DisplayName("明示 sourceRoots で workspace に target/classes があるのに classpath へ渡していないとき、<workspace-root>/target/classes の追加を案内する")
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
                        "<workspace-root>/target/classes exists but is not on the classpath."
                                + " Add: --analyzer-meta classpath=<workspace-root>/target/classes."),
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
                        "<workspace-root>/target/classes exists but contains no class files;"
                                + " the last compilation probably failed."
                                + " Run in the workspace root: mvn compile, and fix its errors first."),
                () -> "unexpected message: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("明示 classpath に複数ディレクトリがあり片方だけ空のときと、依存先だけを渡して自プロジェクトの target/classes を渡していないときの両方を見落とさずに案内する")
    void explicitChecksEachClasspathDirectoryAndUnpassedStandardOutputsSeparately() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("explicit-multi-dirs")).toRealPath();
        write(workspace.resolve("com/example/App.java"), """
                package com.example;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);
        Path depClasses = Files.createDirectories(tempDir.resolve("dep-classes"));
        Path depSrc = tempDir.resolve("dep-src/org/dep/Dep.java");
        write(depSrc, "package org.dep;\npublic class Dep {}\n");
        compile(depSrc, depClasses);

        Path ownEmpty = Files.createDirectories(workspace.resolve("extra-empty-classes"));
        Path targetClasses = Files.createDirectories(workspace.resolve("target/classes"));
        Path ownSrc = tempDir.resolve("own-src/com/example/Own.java");
        write(ownSrc, "package com.example;\npublic class Own {}\n");
        compile(ownSrc, targetClasses);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("classpath", List.of(depClasses.toString(), ownEmpty.toString()));
        metadata.put("javaLanguageLevel", List.of("25"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("<workspace-root>/extra-empty-classes exists but contains no class files"),
                () -> "empty dir should not be hidden by non-empty dep dir: " + message);
        assertTrue(message.contains(
                        "<workspace-root>/target/classes exists but is not on the classpath."
                                + " Add: --analyzer-meta classpath=<workspace-root>/target/classes."),
                () -> "unpassed target/classes should still be reported: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("明示 classpath で workspace 外の空ディレクトリを渡したとき、外部ディレクトリ名を文に出さず固定の呼称で案内する")
    void externalEmptyClassesDirectoryNameIsNeverExposed() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("external-dir-ws")).toRealPath();
        Path externalEmpty = Files.createDirectories(tempDir.resolve("token=DEPWALK_SECRET_MARKER")).toRealPath();
        write(workspace.resolve("com/example/App.java"), """
                package com.example;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("classpath", List.of(externalEmpty.toString()));
        metadata.put("javaLanguageLevel", List.of("25"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("An external classes directory exists but contains no class files"),
                () -> "unexpected message: " + message);
        assertFalse(message.contains("DEPWALK_SECRET_MARKER"), () -> "external marker leaked: " + message);
        assertFalse(message.contains("token="), () -> "external directory name leaked: " + message);
        assertFalse(message.contains(externalEmpty.toString()), () -> "external path leaked: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("target/classes 配下に読み取れない子ディレクトリがあっても、元の JAVA_INCOMPLETE_ANALYSIS の code、details、metadata が保たれ絶対パスが出ない")
    void unreadableChildDirectoryPreservesOriginalIncompleteAnalysisFailure() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("unreadable-child")).toRealPath();
        write(workspace.resolve("src/com/example/App.java"), """
                package com.example;
                public class App {
                    void run() { MissingHelper.call(); }
                }
                """);
        Path blockedDir = Files.createDirectories(workspace.resolve("target/classes/blocked"));
        Set<PosixFilePermission> originalPerms;
        try {
            originalPerms = Files.getPosixFilePermissions(blockedDir);
            Files.setPosixFilePermissions(blockedDir, EnumSet.noneOf(PosixFilePermission.class));
        } catch (UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "POSIX permissions are not supported on this filesystem");
            return;
        }
        try {
            // root 実行環境では 000 でも読めてしまうため前提を確認する。
            Assumptions.assumeFalse(Files.isReadable(blockedDir),
                    "current user bypasses POSIX 000 directory permissions");

            AnalysisTestSupport.Ran ran = runWithSourceRoots(
                    workspace, List.of("src"), AnalysisTestSupport.classpathMetadata());

            assertEquals(1, ran.exitCode(), ran.stderr());
            Map<String, Object> error = singleIncompleteError(ran);
            String message = (String) error.get("message");
            assertMetadataAndDetailsIntact(error, 1, 1);
            assertFalse(message.contains("contains no class files"),
                    () -> "unreadable directory must not be reported as empty: " + message);
            assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        } finally {
            Files.setPosixFilePermissions(blockedDir, originalPerms);
        }
    }

    @Test
    @DisplayName("jar が不足して import した package がどこにも無いとき、不足 package とファイル数およびライブラリと生成コード別の次の操作を案内する")
    void reportsMissingImportedPackagesWithoutFalsePositives() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("missing-jar")).toRealPath();
        Path compiledClasses = Files.createDirectories(workspace.resolve("classes"));
        // com.example.beta.Local はソースの照合だけで見つかるよう、compiledClasses には別 package を置く。
        Path compiledSrc = tempDir.resolve("compiled-src/com/example/compiled/CompiledMarker.java");
        write(compiledSrc, """
                package com.example.compiled;
                public class CompiledMarker {}
                """);
        compile(compiledSrc, compiledClasses);

        Path presentSrc = tempDir.resolve("present-src");
        Path presentClass = presentSrc.resolve("org/example/present/Present.java");
        Path parentPkgClass = presentSrc.resolve("org/example/Parent.java");
        Path mrClass = presentSrc.resolve("org/example/mr/MultiRelease.java");
        Path upperPkgClass = presentSrc.resolve("com/Acme/api/Outer.java");
        write(presentClass, "package org.example.present;\npublic class Present {}\n");
        write(parentPkgClass, "package org.example;\npublic class Parent {}\n");
        write(mrClass, "package org.example.mr;\npublic class MultiRelease {}\n");
        write(upperPkgClass, """
                package com.Acme.api;
                public class Outer {
                    public static class Inner {
                        public static void run() {}
                    }
                }
                """);
        Path jarClasses = Files.createDirectories(tempDir.resolve("jar-classes"));
        compile(presentClass, jarClasses);
        compile(parentPkgClass, jarClasses);
        compile(mrClass, jarClasses);
        compile(upperPkgClass, jarClasses);

        Path presentJar = tempDir.resolve("present.jar");
        writeJarWithCompiledEntries(presentJar, Map.of(
                "org/example/present/Present.class", jarClasses.resolve("org/example/present/Present.class"),
                "org/example/Parent.class", jarClasses.resolve("org/example/Parent.class"),
                "META-INF/versions/17/org/example/mr/MultiRelease.class",
                jarClasses.resolve("org/example/mr/MultiRelease.class"),
                "com/Acme/api/Outer.class", jarClasses.resolve("com/Acme/api/Outer.class"),
                "com/Acme/api/Outer$Inner.class", jarClasses.resolve("com/Acme/api/Outer$Inner.class")));

        // 同一 source root 内の別 package を import してソース照合も検証する。
        write(workspace.resolve("com/example/beta/Local.java"), """
                package com.example.beta;
                public class Local {
                    public void ok() {}
                }
                """);
        write(workspace.resolve("com/example/alpha/First.java"), """
                package com.example.alpha;
                import java.util.List;
                import com.example.beta.Local;
                import org.example.present.Present;
                import org.example.mr.MultiRelease;
                import com.Acme.api.Outer.Inner;
                import static com.Acme.api.Outer.Inner.run;
                import org.example.missing.Helper;
                import static org.example.missing.Util.call;
                public class First {
                    void invoke(List<String> items) {
                        new Local().ok();
                        Helper.go();
                    }
                }
                """);
        write(workspace.resolve("com/example/alpha/Second.java"), """
                package com.example.alpha;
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
                                + " org.example.other (1 file)."
                                + " For external libraries, add the jars with --analyzer-meta classpath=<path>."
                                + " For generated code or another language, build the project first."),
                () -> "unexpected message: " + message);
        assertFalse(message.contains("java.util"), () -> "JDK package must not be reported: " + message);
        assertFalse(message.contains("com.example.beta"), () -> "source package must not be reported: " + message);
        assertFalse(message.contains("org.example.present"), () -> "jar package must not be reported: " + message);
        assertFalse(message.contains("org.example.mr"), () -> "MR-JAR package must not be reported: " + message);
        assertFalse(message.contains("com.Acme"), () -> "uppercase package must not be reported: " + message);
        assertFalse(message.contains("No compiled classes"), () -> "classes exist: " + message);
        assertFalse(message.contains("no class files"), () -> "classes are non-empty: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        assertMetadataAndDetailsIntact(error, 2, 0);
    }

    @Test
    @DisplayName("依存先 context のソースがディレクトリ名と異なる package を宣言しているとき、依存元の import を不足と誤報しない")
    void dependencyDeclaredPackageIsRecognizedAcrossContexts() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("cross-ctx-pkg")).toRealPath();
        Path libSrc = workspace.resolve("lib/src/main/java");
        Path appSrc = workspace.resolve("app/src/main/java");
        write(libSrc.resolve("wrong/dir/Foo.java"), """
                package com.example.actual;
                public class Foo {
                    public void ok() {}
                }
                """);
        write(appSrc.resolve("com/example/app/App.java"), """
                package com.example.app;
                import com.example.actual.Foo;
                import org.example.trulymissing.TrulyMissing;
                public class App {
                    void run() {
                        new Foo().ok();
                        TrulyMissing.call();
                    }
                }
                """);

        MultiContextAnalysisTestSupport.Project lib = new MultiContextAnalysisTestSupport.Project(
                ":lib",
                workspace.resolve("lib"),
                List.of(libSrc),
                List.of(),
                List.of(workspace.resolve("lib/build/classes/java/main")),
                List.of());
        MultiContextAnalysisTestSupport.Project app = new MultiContextAnalysisTestSupport.Project(
                ":app",
                workspace.resolve("app"),
                List.of(appSrc),
                List.of(),
                List.of(workspace.resolve("app/build/classes/java/main")),
                List.of(":lib"));

        AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(app, lib), null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("org.example.trulymissing (1 file)"),
                () -> "truly missing package must still be reported: " + message);
        assertFalse(message.contains("com.example.actual"),
                () -> "dependency's declared package must not be reported missing: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("classes のルートが symlink で内部に循環 symlink を含むとき、リンク先の実体を調べて class を認識し無限ループしない")
    void symlinkClassesRootInspectsTargetWithoutFollowingChildSymlinks() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("symlink-classes-ws")).toRealPath();
        Path realClasses = Files.createDirectories(tempDir.resolve("real-classes-target")).toRealPath();
        Path helperSrc = tempDir.resolve("symlink-helper-src/org/sym/SymHelper.java");
        write(helperSrc, "package org.sym;\npublic class SymHelper {}\n");
        compile(helperSrc, realClasses);

        Path symlinkClasses = workspace.resolve("target/classes");
        Files.createDirectories(symlinkClasses.getParent());
        try {
            Files.createSymbolicLink(symlinkClasses, realClasses);
            Files.createSymbolicLink(realClasses.resolve("loop"), realClasses);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "symbolic links are not supported on this filesystem");
            return;
        }

        write(workspace.resolve("com/example/App.java"), """
                package com.example;
                import org.sym.SymHelper;
                import org.example.trulymissing.TrulyMissing;
                public class App {
                    void run() { TrulyMissing.call(); }
                }
                """);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("classpath", List.of(symlinkClasses.toString()));
        metadata.put("javaLanguageLevel", List.of("25"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("org.example.trulymissing (1 file)"),
                () -> "truly missing package must still be reported: " + message);
        assertFalse(message.contains("contains no class files"),
                () -> "symlinked non-empty classes root must not be reported as empty: " + message);
        assertFalse(message.contains("is not on the classpath"),
                () -> "already-passed symlinked target/classes must not be reported as unpassed: " + message);
        assertFalse(message.contains("org.sym"),
                () -> "package inside symlinked classes root must be recognized: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("読めない子ディレクトリを持つ classpath の context と正常な別 context の両方に不足 import があるとき、正常な context の不足 package だけを案内する")
    void unreadableClasspathInOneContextStillReportsMissingPackagesInHealthyContext() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("mixed-readability")).toRealPath();
        Path badSrc = workspace.resolve("bad/src/main/java");
        Path goodSrc = workspace.resolve("good/src/main/java");
        write(badSrc.resolve("com/example/bad/Bad.java"), """
                package com.example.bad;
                import org.example.badmissing.BadMissing;
                public class Bad {
                    void run() { BadMissing.go(); }
                }
                """);
        write(goodSrc.resolve("com/example/good/Good.java"), """
                package com.example.good;
                import org.example.goodmissing.GoodMissing;
                public class Good {
                    void run() { GoodMissing.go(); }
                }
                """);

        Path badClasses = Files.createDirectories(workspace.resolve("bad/build/classes/java/main"));
        Path goodClasses = Files.createDirectories(workspace.resolve("good/build/classes/java/main"));
        Path markerSrc = tempDir.resolve("mixed-marker-src/com/example/marker/Marker.java");
        write(markerSrc, "package com.example.marker;\npublic class Marker {}\n");
        compile(markerSrc, badClasses);
        compile(markerSrc, goodClasses);

        Path blockedSubdir = Files.createDirectories(badClasses.resolve("blocked"));
        Set<PosixFilePermission> originalPerms;
        try {
            originalPerms = Files.getPosixFilePermissions(blockedSubdir);
            Files.setPosixFilePermissions(blockedSubdir, EnumSet.noneOf(PosixFilePermission.class));
        } catch (UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "POSIX permissions are not supported on this filesystem");
            return;
        }
        try {
            Assumptions.assumeFalse(Files.isReadable(blockedSubdir),
                    "current user bypasses POSIX 000 directory permissions");

            MultiContextAnalysisTestSupport.Project bad = new MultiContextAnalysisTestSupport.Project(
                    ":bad",
                    workspace.resolve("bad"),
                    List.of(badSrc),
                    List.of(),
                    List.of(badClasses),
                    List.of());
            MultiContextAnalysisTestSupport.Project good = new MultiContextAnalysisTestSupport.Project(
                    ":good",
                    workspace.resolve("good"),
                    List.of(goodSrc),
                    List.of(),
                    List.of(goodClasses),
                    List.of());

            AnalysisTestSupport.Ran ran = MultiContextAnalysisTestSupport.run(workspace, List.of(bad, good), null);

            assertEquals(1, ran.exitCode(), ran.stderr());
            String message = (String) singleIncompleteError(ran).get("message");
            assertTrue(message.contains("org.example.goodmissing (1 file)"),
                    () -> "healthy context's missing package must be reported: " + message);
            assertFalse(message.contains("org.example.badmissing"),
                    () -> "unreadable context's missing package must not be reported: " + message);
            assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        } finally {
            Files.setPosixFilePermissions(blockedSubdir, originalPerms);
        }
    }

    @Test
    @DisplayName("拡張子の無い実体ファイルへの .jar symlink を classpath に渡したとき、中身を jar として読んで package を認識する")
    void extensionlessJarTargetThroughSymlinkIsReadAsJar() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("extless-jar-ws")).toRealPath();
        Path compiledClasses = Files.createDirectories(workspace.resolve("classes"));
        Path markerSrc = tempDir.resolve("extless-marker/com/example/marker/Marker.java");
        write(markerSrc, "package com.example.marker;\npublic class Marker {}\n");
        compile(markerSrc, compiledClasses);

        Path extlessSrc = tempDir.resolve("extless-lib/org/example/extless/Extless.java");
        write(extlessSrc, "package org.example.extless;\npublic class Extless {}\n");
        Path libClasses = Files.createDirectories(tempDir.resolve("extless-lib-classes"));
        compile(extlessSrc, libClasses);

        Path realBlob = tempDir.resolve("archive-blob-no-ext");
        writeJarWithCompiledEntries(realBlob, Map.of(
                "org/example/extless/Extless.class", libClasses.resolve("org/example/extless/Extless.class")));
        Path symlinkJar = tempDir.resolve("lib.jar");
        try {
            Files.createSymbolicLink(symlinkJar, realBlob);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "symbolic links are not supported on this filesystem");
            return;
        }

        write(workspace.resolve("com/example/App.java"), """
                package com.example;
                import org.example.extless.Extless;
                import org.example.trulymissing.TrulyMissing;
                public class App {
                    void run() { TrulyMissing.call(); }
                }
                """);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("classpath", List.of(compiledClasses.toString(), symlinkJar.toString()));
        metadata.put("javaLanguageLevel", List.of("25"));

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(workspace, metadata, null, null, null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        String message = (String) singleIncompleteError(ran).get("message");
        assertTrue(message.contains("org.example.trulymissing (1 file)"),
                () -> "truly missing package must be reported: " + message);
        assertFalse(message.contains("org.example.extless"),
                () -> "package inside extensionless jar symlink target must be recognized: " + message);
        assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
    }

    @Test
    @DisplayName("解析対象から外れたソースファイルが I/O 失敗で読めないとき、その context の package 不足案内を出さない")
    void unreadableExcludedSourceFileSuppressesMissingPackageHintForThatContext() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("unreadable-excluded-src")).toRealPath();
        Path compiledClasses = Files.createDirectories(workspace.resolve("classes"));
        Path markerSrc = tempDir.resolve("excluded-marker/com/example/marker/Marker.java");
        write(markerSrc, "package com.example.marker;\npublic class Marker {}\n");
        compile(markerSrc, compiledClasses);

        write(workspace.resolve("src/com/example/App.java"), """
                package com.example;
                import org.example.hidden.Hidden;
                public class App {
                    void run() { Hidden.call(); }
                }
                """);
        Path hiddenFile = workspace.resolve("src/excluded/Hidden.java");
        write(hiddenFile, "package org.example.hidden;\npublic class Hidden { public static void call() {} }\n");

        Set<PosixFilePermission> originalPerms;
        try {
            originalPerms = Files.getPosixFilePermissions(hiddenFile);
            Files.setPosixFilePermissions(hiddenFile, EnumSet.noneOf(PosixFilePermission.class));
        } catch (UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "POSIX permissions are not supported on this filesystem");
            return;
        }
        try {
            Assumptions.assumeFalse(Files.isReadable(hiddenFile),
                    "current user bypasses POSIX 000 file permissions");

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("classpath", List.of(compiledClasses.toString()));
            metadata.put("javaLanguageLevel", List.of("25"));

            AnalysisTestSupport.Ran ran = runWithSourceRootsAndExclude(
                    workspace, List.of("src"), List.of("src/excluded/**"), metadata);

            assertEquals(1, ran.exitCode(), ran.stderr());
            String message = (String) singleIncompleteError(ran).get("message");
            assertFalse(message.contains("org.example.hidden"),
                    () -> "unreadable excluded source must prevent false missing-package hint: " + message);
            assertNoUnimplementedHintsOrAbsolutePath(message, workspace);
        } finally {
            Files.setPosixFilePermissions(hiddenFile, originalPerms);
        }
    }

    @Test
    @DisplayName("IncompleteAnalysisException.withHints で案内を足しても、details と metadata は変わらない")
    void withHintsPreservesDetailsAndMetadata() {
        List<FailureDetail> details = List.of(new FailureDetail(
                "JAVA_UNRESOLVED_SYMBOL",
                "unresolved-method-call",
                SourceLocation.of("com/example/App.java", 3),
                Map.of("reason", "unresolved-method-call")));
        Map<String, Object> metadata = Map.of(
                "total", 1L,
                "reasonCounts", Map.of("JAVA_UNRESOLVED_SYMBOL:unresolved-method-call", 1L));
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
        assertTrue(message.contains(
                        "No compiled classes for 4 modules (:a, :b, :c, ...). Run in the workspace root: gradle classes."),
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

    @Test
    @DisplayName("exclude した深いファイルの parse で stack が足りないとき、構文の誤りと同じに扱い、元の失敗と無い package の案内を返す")
    void deeplyNestedExcludedFileKeepsIncompleteAnalysisAndMissingPackageHint() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("deep-excluded")).toRealPath();
        write(workspace.resolve("a/Deep.java"), "package a;\npublic class Deep { int s() { return "
                + "(".repeat(200_000) + "1" + ")".repeat(200_000) + "; } }\n");
        write(workspace.resolve("a/Normal.java"), """
                package a;
                import org.zed.Missing;
                public class Normal {
                    void run() { new Missing().go(); }
                }
                """);

        AnalysisTestSupport.Ran ran = AnalysisTestSupport.run(
                workspace, AnalysisTestSupport.classpathMetadata(), null, List.of("a/Deep.java"), null, null);

        assertEquals(1, ran.exitCode(), ran.stderr());
        Map<String, Object> error = singleIncompleteError(ran);
        String message = (String) error.get("message");
        assertTrue(message.contains("No class was found for these imported packages: org.zed"),
                () -> "unexpected message: " + message);
        assertEquals(2, ((List<?>) error.get("details")).size(), () -> "unexpected details: " + error);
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

    private static AnalysisTestSupport.Ran runWithSourceRoots(
            Path workspaceRoot, List<String> sourceRoots, Map<String, Object> metadata) throws Exception {
        return runWithSourceRootsAndExclude(workspaceRoot, sourceRoots, null, metadata);
    }

    private static AnalysisTestSupport.Ran runWithSourceRootsAndExclude(
            Path workspaceRoot, List<String> sourceRoots, List<String> exclude, Map<String, Object> metadata)
            throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("schemaVersion", "1");
        request.put("recordType", "analysisRequest");
        request.put("requestId", "hints-test-request");
        request.put("workspaceRoot", workspaceRoot.toAbsolutePath().toString());
        request.put("sourceRoots", sourceRoots);
        request.put("language", "java");
        if (exclude != null) {
            request.put("exclude", exclude);
        }
        request.put("metadata", metadata);

        ByteArrayInputStream stdin = new ByteArrayInputStream(
                mapper.writeValueAsBytes(request));
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exitCode = Main.run(stdin, stdout, stderr);

        List<Map<String, Object>> records = new ArrayList<>();
        for (String line : stdout.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                records.add(mapper.readValue(line, AnalysisTestSupport.JSON_OBJECT));
            }
        }
        return new AnalysisTestSupport.Ran(exitCode, records, stderr.toString(StandardCharsets.UTF_8));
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
