package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import com.fukuemon.depwalk.javaanalyzer.analysis.context.ContextScope;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;

import java.io.IOException;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * {@code JAVA_INCOMPLETE_ANALYSIS} の失敗後に、不足している入力と次の操作を調べて案内文を作る。
 *
 * <p>調べるのは次の 3 点に限る (解析の成功経路には入らない):
 * <ul>
 *   <li>コンパイル済み classes ディレクトリの有無</li>
 *   <li>存在する classes ディレクトリ内の {@code .class} ファイルの有無</li>
 *   <li>ソースが import した package が、ソース・classpath・JDK のいずれにも存在しないこと</li>
 * </ul>
 *
 * <p>表示する文言はこのクラスの末尾のフォーマットメソッドへ集約し、言語や表現の調整を 1 か所で
 * 行えるようにする。絶対パスは workspace 相対パスかディレクトリ名へ落とし、外部へ漏らさない。
 */
public final class IncompleteAnalysisHints {

    private static final int MAX_LISTED_ITEMS = 3;
    private static final int MAX_LISTED_PACKAGES = 5;
    private static final List<String> STANDARD_CLASSES_DIRS = List.of(
            "build/classes/java/main",
            "target/classes");
    private static final Set<String> SYSTEM_PACKAGES = loadSystemPackages();

    private IncompleteAnalysisHints() {
    }

    /**
     * 失敗した解析の context と scope を調べ、当てはまる案内文を順序付きで返す。
     *
     * @param workspaceRoot real path 化済みの workspace root
     * @param contexts 解析に使った context 一覧
     * @param scope 列挙済みの解析対象ファイル
     * @param reachableDependencies context ごとの到達可能な依存 context id
     * @param discovered 自動 discovery 経路なら {@code true}、明示 {@code sourceRoots} なら {@code false}
     * @return 追加する案内文の一覧 (該当なしなら空)
     */
    public static List<String> diagnose(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            Map<String, Set<String>> reachableDependencies,
            boolean discovered) {
        List<String> hints = new ArrayList<>();
        diagnoseClassesOutputs(workspaceRoot, contexts, scope, discovered, hints);
        diagnoseMissingImportedPackages(contexts, scope, reachableDependencies, hints);
        return List.copyOf(hints);
    }

    private static void diagnoseClassesOutputs(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            boolean discovered,
            List<String> hints) {
        String compileCmd = compileCommand(workspaceRoot, discovered);
        if (discovered) {
            diagnoseDiscoveredClasses(workspaceRoot, contexts, scope, compileCmd, hints);
            return;
        }
        diagnoseExplicitClasses(workspaceRoot, contexts, compileCmd, hints);
    }

    private static void diagnoseDiscoveredClasses(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            String compileCmd,
            List<String> hints) {
        List<String> missingModules = new ArrayList<>();
        Set<String> emptyDirs = new LinkedHashSet<>();
        for (SourceSetAnalysisContext context : contexts) {
            if (scope.filesByContext().getOrDefault(context.id(), List.of()).isEmpty()) {
                continue;
            }
            if (context.classesOutputs().isEmpty()) {
                missingModules.add(moduleDisplayName(context.id()));
                continue;
            }
            if (!anyHasClassFile(context.classesOutputs())) {
                for (Path dir : context.classesOutputs()) {
                    emptyDirs.add(displayRelativePath(workspaceRoot, dir));
                }
            }
        }
        if (!missingModules.isEmpty()) {
            hints.add(formatMissingClassesForModules(missingModules, compileCmd));
        }
        if (!emptyDirs.isEmpty()) {
            hints.add(formatEmptyClassesDirectories(List.copyOf(emptyDirs), compileCmd));
        }
    }

    private static void diagnoseExplicitClasses(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            String compileCmd,
            List<String> hints) {
        List<Path> classesOutputs = new ArrayList<>();
        for (SourceSetAnalysisContext context : contexts) {
            classesOutputs.addAll(context.classesOutputs());
        }
        if (!classesOutputs.isEmpty()) {
            if (!anyHasClassFile(classesOutputs)) {
                Set<String> emptyDirs = new LinkedHashSet<>();
                for (Path dir : classesOutputs) {
                    emptyDirs.add(displayRelativePath(workspaceRoot, dir));
                }
                hints.add(formatEmptyClassesDirectories(List.copyOf(emptyDirs), compileCmd));
            }
            return;
        }

        List<String> existingNonEmpty = new ArrayList<>();
        List<String> existingEmpty = new ArrayList<>();
        for (String rel : STANDARD_CLASSES_DIRS) {
            Path candidate = workspaceRoot.resolve(rel);
            if (!Files.isDirectory(candidate)) {
                continue;
            }
            if (hasClassFile(candidate)) {
                existingNonEmpty.add(rel);
            } else {
                existingEmpty.add(rel);
            }
        }
        if (!existingNonEmpty.isEmpty()) {
            for (String rel : existingNonEmpty) {
                hints.add(formatUnpassedClassesDirectory(rel));
            }
        } else if (!existingEmpty.isEmpty()) {
            hints.add(formatEmptyClassesDirectories(existingEmpty, compileCmd));
        }
    }

    private static void diagnoseMissingImportedPackages(
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            Map<String, Set<String>> reachableDependencies,
            List<String> hints) {
        Map<String, SourceSetAnalysisContext> contextById = new LinkedHashMap<>();
        for (SourceSetAnalysisContext context : contexts) {
            contextById.put(context.id(), context);
        }

        Map<Path, Set<String>> classpathPackageCache = new HashMap<>();
        Map<String, Set<String>> sourcePackagesByContext = new HashMap<>();
        Map<ParserConfiguration.LanguageLevel, JavaParser> parsersByLevel = new HashMap<>();
        Map<String, Set<Path>> missingPackageFiles = new LinkedHashMap<>();

        for (SourceSetAnalysisContext context : contexts) {
            List<Path> files = scope.filesByContext().getOrDefault(context.id(), List.of());
            if (files.isEmpty()) {
                continue;
            }
            Set<String> availablePackages = new HashSet<>(SYSTEM_PACKAGES);
            availablePackages.addAll(sourcePackagesFor(context, sourcePackagesByContext));
            for (String depId : reachableDependencies.getOrDefault(context.id(), Set.of())) {
                SourceSetAnalysisContext dep = contextById.get(depId);
                if (dep != null) {
                    availablePackages.addAll(sourcePackagesFor(dep, sourcePackagesByContext));
                }
            }
            for (Path entry : context.classpath()) {
                availablePackages.addAll(packagesFromClasspathEntry(entry, classpathPackageCache));
            }
            for (Path output : context.classesOutputs()) {
                availablePackages.addAll(packagesFromClasspathEntry(output, classpathPackageCache));
            }

            JavaParser parser = parsersByLevel.computeIfAbsent(
                    context.languageLevel(),
                    level -> new JavaParser(new ParserConfiguration().setLanguageLevel(level)));

            List<CompilationUnit> units = new ArrayList<>(files.size());
            for (Path file : files) {
                CompilationUnit cu = parseQuietly(parser, file);
                if (cu == null) {
                    continue;
                }
                cu.getPackageDeclaration().ifPresent(pkg -> availablePackages.add(pkg.getNameAsString()));
                units.add(cu);
            }

            for (int i = 0; i < units.size(); i++) {
                CompilationUnit cu = units.get(i);
                Path file = cu.getStorage().map(CompilationUnit.Storage::getPath).orElse(files.get(i));
                for (ImportDeclaration imp : cu.getImports()) {
                    if (imp.isModule()) {
                        continue;
                    }
                    String missing = resolveMissingImportedPackage(imp, availablePackages);
                    if (missing != null) {
                        missingPackageFiles.computeIfAbsent(missing, ignored -> new LinkedHashSet<>()).add(file);
                    }
                }
            }
        }

        if (!missingPackageFiles.isEmpty()) {
            List<Map.Entry<String, Set<Path>>> ordered = missingPackageFiles.entrySet().stream()
                    .sorted(Comparator
                            .<Map.Entry<String, Set<Path>>>comparingInt(e -> e.getValue().size()).reversed()
                            .thenComparing(Map.Entry::getKey))
                    .toList();
            hints.add(formatMissingImportedPackages(ordered));
        }
    }

    private static Set<String> sourcePackagesFor(
            SourceSetAnalysisContext context, Map<String, Set<String>> cache) {
        return cache.computeIfAbsent(context.id(), ignored -> {
            Set<String> packages = new HashSet<>();
            for (Path root : context.sourceRoots()) {
                if (!Files.isDirectory(root)) {
                    continue;
                }
                try (Stream<Path> stream = Files.walk(root)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".java"))
                            .forEach(file -> {
                                Path parent = root.relativize(file).getParent();
                                if (parent != null) {
                                    String pkg = RelativePaths.toRecordPath(parent.toString()).replace('/', '.');
                                    if (!pkg.isEmpty()) {
                                        packages.add(pkg);
                                    }
                                }
                            });
                } catch (IOException ignoredIo) {
                    // 補助診断のため、読めない root はスキップする。
                }
            }
            return packages;
        });
    }

    private static Set<String> packagesFromClasspathEntry(Path entry, Map<Path, Set<String>> cache) {
        return cache.computeIfAbsent(entry, path -> {
            Set<String> packages = new HashSet<>();
            if (Files.isDirectory(path)) {
                try (Stream<Path> stream = Files.walk(path)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".class"))
                            .forEach(file -> {
                                String rel = RelativePaths.toRecordPath(path.relativize(file).toString());
                                String pkg = packageFromClassEntryPath(rel);
                                if (pkg != null) {
                                    packages.add(pkg);
                                }
                            });
                } catch (IOException ignoredIo) {
                    // 補助診断のため読み取り失敗は無視する。
                }
                return packages;
            }
            if (Files.isRegularFile(path)
                    && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                try (ZipFile zip = new ZipFile(path.toFile())) {
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry zipEntry = entries.nextElement();
                        if (zipEntry.isDirectory() || !zipEntry.getName().endsWith(".class")) {
                            continue;
                        }
                        String pkg = packageFromClassEntryPath(zipEntry.getName());
                        if (pkg != null) {
                            packages.add(pkg);
                        }
                    }
                } catch (IOException ignoredIo) {
                    // 壊れた jar 等は補助診断で握り、元の失敗を覆さない。
                }
            }
            return packages;
        });
    }

    /**
     * {@code .class} entry path から package 名を返す。Multi-Release JAR の
     * {@code META-INF/versions/<N>/} 配下は prefix を除いて通常の package として扱う。
     */
    private static String packageFromClassEntryPath(String entryPath) {
        String normalized = entryPath.startsWith("/") ? entryPath.substring(1) : entryPath;
        if (normalized.startsWith("META-INF/versions/")) {
            int versionEnd = normalized.indexOf('/', "META-INF/versions/".length());
            if (versionEnd < 0) {
                return null;
            }
            normalized = normalized.substring(versionEnd + 1);
        }
        if (normalized.startsWith("META-INF/")) {
            return null;
        }
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash <= 0) {
            return null;
        }
        return normalized.substring(0, lastSlash).replace('/', '.');
    }

    private static String resolveMissingImportedPackage(ImportDeclaration imp, Set<String> availablePackages) {
        String fullName = imp.getNameAsString();
        String[] segments = fullName.split("\\.");
        if (segments.length == 0) {
            return null;
        }
        String lowercasePrefix = lowercasePackagePrefix(segments);

        if (imp.isAsterisk() && !imp.isStatic()) {
            if (availablePackages.contains(fullName)) {
                return null;
            }
            if (!lowercasePrefix.isEmpty() && availablePackages.contains(lowercasePrefix)) {
                return null;
            }
            return !lowercasePrefix.isEmpty() ? lowercasePrefix : fullName;
        }

        if (!imp.isStatic()) {
            if (segments.length < 2) {
                return null;
            }
            String parent = joinPrefix(segments, segments.length - 1);
            if (availablePackages.contains(parent)) {
                return null;
            }
            if (!lowercasePrefix.isEmpty() && availablePackages.contains(lowercasePrefix)) {
                return null;
            }
            return !lowercasePrefix.isEmpty() ? lowercasePrefix : parent;
        }

        // static import: `import static pkg.Type.member;` または `import static pkg.Type.*;`
        int fallbackLength = imp.isAsterisk() ? segments.length - 1 : segments.length - 2;
        String fallback = fallbackLength > 0 ? joinPrefix(segments, fallbackLength) : "";
        if (!lowercasePrefix.isEmpty() && availablePackages.contains(lowercasePrefix)) {
            return null;
        }
        if (!fallback.isEmpty() && availablePackages.contains(fallback)) {
            return null;
        }
        if (!lowercasePrefix.isEmpty()) {
            return lowercasePrefix;
        }
        return fallback.isEmpty() ? null : fallback;
    }

    private static String lowercasePackagePrefix(String[] segments) {
        int end = 0;
        while (end < segments.length) {
            String segment = segments[end];
            if (segment.isEmpty() || Character.isUpperCase(segment.charAt(0))) {
                break;
            }
            end++;
        }
        return end == 0 ? "" : joinPrefix(segments, end);
    }

    private static String joinPrefix(String[] segments, int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(segments[i]);
        }
        return sb.toString();
    }

    private static CompilationUnit parseQuietly(JavaParser parser, Path file) {
        try {
            ParseResult<CompilationUnit> result = parser.parse(file);
            return result.getResult().orElse(null);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean anyHasClassFile(List<Path> directories) {
        for (Path dir : directories) {
            if (hasClassFile(dir)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasClassFile(Path directory) {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> stream = Files.walk(directory)) {
            return stream.filter(Files::isRegularFile)
                    .anyMatch(p -> p.getFileName().toString().endsWith(".class"));
        } catch (IOException e) {
            return false;
        }
    }

    private static String compileCommand(Path workspaceRoot, boolean discovered) {
        if (discovered || hasGradleBuildFile(workspaceRoot)) {
            return Files.isRegularFile(workspaceRoot.resolve("gradlew"))
                    ? "./gradlew classes"
                    : "gradle classes";
        }
        if (Files.isRegularFile(workspaceRoot.resolve("pom.xml"))) {
            return Files.isRegularFile(workspaceRoot.resolve("mvnw"))
                    ? "./mvnw compile"
                    : "mvn compile";
        }
        return null;
    }

    private static boolean hasGradleBuildFile(Path workspaceRoot) {
        return Files.isRegularFile(workspaceRoot.resolve("settings.gradle"))
                || Files.isRegularFile(workspaceRoot.resolve("settings.gradle.kts"))
                || Files.isRegularFile(workspaceRoot.resolve("build.gradle"))
                || Files.isRegularFile(workspaceRoot.resolve("build.gradle.kts"));
    }

    private static String moduleDisplayName(String contextId) {
        String projectPath = contextId.endsWith("|main")
                ? contextId.substring(0, contextId.length() - "|main".length())
                : contextId;
        return ":".equals(projectPath) ? "root" : projectPath;
    }

    private static String displayRelativePath(Path workspaceRoot, Path path) {
        Path candidate;
        try {
            candidate = path.toRealPath();
        } catch (IOException e) {
            candidate = path.toAbsolutePath().normalize();
        }
        if (candidate.startsWith(workspaceRoot)) {
            String rel = RelativePaths.toRecordPath(workspaceRoot.relativize(candidate).toString());
            return rel.isEmpty() ? "." : rel;
        }
        Path name = candidate.getFileName();
        return name != null ? name.toString() : "classes";
    }

    private static Set<String> loadSystemPackages() {
        Set<String> packages = new HashSet<>();
        for (ModuleReference ref : ModuleFinder.ofSystem().findAll()) {
            packages.addAll(ref.descriptor().packages());
        }
        return Set.copyOf(packages);
    }

    private static String summarizeList(List<String> items, int limit) {
        if (items.size() <= limit) {
            return String.join(", ", items);
        }
        return items.subList(0, limit).stream().collect(Collectors.joining(", ")) + ", ...";
    }

    // -------------------------------------------------------------------------
    // 利用者向け案内文の組み立て (後で言語を統一しやすいよう 1 か所へ集約する)
    // -------------------------------------------------------------------------

    private static String formatMissingClassesForModules(List<String> modules, String compileCmd) {
        String unit = modules.size() == 1 ? "module" : "modules";
        String listed = summarizeList(modules, MAX_LISTED_ITEMS);
        return "No compiled classes for " + modules.size() + " " + unit + " (" + listed + ")."
                + " Run: " + compileCmd + ".";
    }

    private static String formatEmptyClassesDirectories(List<String> dirs, String compileCmd) {
        String listed = summarizeList(dirs, MAX_LISTED_ITEMS);
        String verb = dirs.size() == 1 ? "exists but contains" : "exist but contain";
        String nextStep = compileCmd != null
                ? "Run: " + compileCmd + ", and fix its errors first."
                : "Compile the project and fix its errors first.";
        return listed + " " + verb + " no class files; the last compilation probably failed. " + nextStep;
    }

    private static String formatUnpassedClassesDirectory(String relativeDir) {
        return relativeDir + " exists but is not on the classpath."
                + " Add: --analyzer-meta classpath=" + relativeDir + ".";
    }

    private static String formatMissingImportedPackages(List<Map.Entry<String, Set<Path>>> ordered) {
        List<String> formatted = new ArrayList<>();
        int count = Math.min(ordered.size(), MAX_LISTED_PACKAGES);
        for (int i = 0; i < count; i++) {
            Map.Entry<String, Set<Path>> entry = ordered.get(i);
            int fileCount = entry.getValue().size();
            String unit = fileCount == 1 ? "file" : "files";
            formatted.add(entry.getKey() + " (" + fileCount + " " + unit + ")");
        }
        String suffix = ordered.size() > MAX_LISTED_PACKAGES ? ", ..." : "";
        return "No class was found for these imported packages: "
                + String.join(", ", formatted) + suffix + "."
                + " Add the jar with --analyzer-meta classpath=<path>.";
    }
}
