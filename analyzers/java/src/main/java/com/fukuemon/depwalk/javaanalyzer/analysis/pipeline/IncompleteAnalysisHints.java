package com.fukuemon.depwalk.javaanalyzer.analysis.pipeline;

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
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
 * <p>{@code analysis.completeness} から {@code analysis.context} への逆依存を作らないため、
 * 本クラスは {@code analysis.pipeline} の非公開クラスとして配置する。
 * 走査や読み取りに失敗した入力は「空」や「不在」の根拠にせず、表示する文言は末尾の
 * フォーマットメソッドへ 1 か所に集約する。
 */
final class IncompleteAnalysisHints {

    private static final int MAX_LISTED_ITEMS = 3;
    private static final int MAX_LISTED_PACKAGES = 5;
    private static final String WORKSPACE_ROOT_PLACEHOLDER = "<workspace-root>";
    private static final List<String> STANDARD_CLASSES_DIRS = List.of(
            "build/classes/java/main",
            "target/classes");
    private static final Set<String> SYSTEM_PACKAGES = loadSystemPackages();

    private IncompleteAnalysisHints() {
    }

    /** 1 ディレクトリの 1 回走査結果 (class 有無・読み取り失敗・package 一覧を同時に保持する)。 */
    private record DirectoryScan(boolean hasClassFiles, boolean unreadable, Set<String> packages) {
        private static final DirectoryScan UNREADABLE = new DirectoryScan(false, true, Set.of());
    }

    /** 1 classpath entry (jar またはディレクトリ) の package 走査結果。 */
    private record ClasspathScan(boolean unreadable, Set<String> packages) {
        private static final ClasspathScan UNREADABLE = new ClasspathScan(true, Set.of());
    }

    /** AST を即座に破棄するため、ファイル単位で抽出する import の軽量表現。 */
    private record ImportEntry(String name, boolean isStatic, boolean isAsterisk) {
    }

    private record FileImports(Path file, List<ImportEntry> imports) {
    }

    /** 1 context 分のソース走査結果 (宣言 package・import 一覧・解析済み実ファイル・読み取り失敗フラグ)。 */
    private record ContextSourceScan(
            Set<String> declaredPackages,
            List<FileImports> fileImports,
            Set<Path> analyzedRealFiles,
            boolean unreadable) {
    }

    /** 1 ファイルの parse 結果 (I/O 失敗と構文エラーを区別する)。 */
    private enum ParseOutcomeKind {
        SUCCESS,
        SYNTAX_ERROR,
        IO_FAILURE
    }

    private record ParseOutcome(ParseOutcomeKind kind, CompilationUnit unit) {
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
    static List<String> diagnose(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            Map<String, Set<String>> reachableDependencies,
            boolean discovered) {
        List<String> hints = new ArrayList<>();
        String compileCmd = compileCommand(workspaceRoot, discovered);
        Map<Path, DirectoryScan> directoryScanCache = new HashMap<>();
        diagnoseClassesOutputs(workspaceRoot, contexts, scope, discovered, compileCmd, directoryScanCache, hints);
        diagnoseMissingImportedPackages(
                contexts, scope, reachableDependencies, compileCmd, directoryScanCache, hints);
        return List.copyOf(hints);
    }

    private static void diagnoseClassesOutputs(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            boolean discovered,
            String compileCmd,
            Map<Path, DirectoryScan> directoryScanCache,
            List<String> hints) {
        if (discovered) {
            diagnoseDiscoveredClasses(workspaceRoot, contexts, scope, compileCmd, directoryScanCache, hints);
            return;
        }
        diagnoseExplicitClasses(workspaceRoot, contexts, compileCmd, directoryScanCache, hints);
    }

    private static void diagnoseDiscoveredClasses(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            String compileCmd,
            Map<Path, DirectoryScan> directoryScanCache,
            List<String> hints) {
        List<String> missingModules = new ArrayList<>();
        Set<String> workspaceEmptyDirs = new LinkedHashSet<>();
        int externalEmptyCount = 0;
        Set<Path> seenExternalEmptyDirs = new HashSet<>();

        for (SourceSetAnalysisContext context : contexts) {
            if (scope.filesByContext().getOrDefault(context.id(), List.of()).isEmpty()) {
                continue;
            }
            if (context.classesOutputs().isEmpty()) {
                missingModules.add(moduleDisplayName(context.id()));
                continue;
            }
            boolean anyHasClass = false;
            boolean anyUnreadable = false;
            for (Path dir : context.classesOutputs()) {
                DirectoryScan scan = scanClassesDirectory(dir, directoryScanCache);
                if (scan.hasClassFiles()) {
                    anyHasClass = true;
                }
                if (scan.unreadable()) {
                    anyUnreadable = true;
                }
            }
            // 読み取りに失敗したディレクトリを「空」とみなさない。
            if (!anyHasClass && !anyUnreadable) {
                for (Path dir : context.classesOutputs()) {
                    String rel = workspaceRelativePlaceholder(workspaceRoot, dir);
                    if (rel != null) {
                        workspaceEmptyDirs.add(rel);
                    } else if (seenExternalEmptyDirs.add(normalizeKey(dir))) {
                        externalEmptyCount++;
                    }
                }
            }
        }
        if (!missingModules.isEmpty()) {
            hints.add(formatMissingClassesForModules(missingModules, compileCmd));
        }
        if (!workspaceEmptyDirs.isEmpty() || externalEmptyCount > 0) {
            hints.add(formatEmptyClassesDirectories(List.copyOf(workspaceEmptyDirs), externalEmptyCount, compileCmd));
        }
    }

    private static void diagnoseExplicitClasses(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            String compileCmd,
            Map<Path, DirectoryScan> directoryScanCache,
            List<String> hints) {
        Set<Path> providedRealDirs = new HashSet<>();
        Set<String> workspaceEmptyProvided = new LinkedHashSet<>();
        int externalEmptyProvidedCount = 0;
        Set<Path> seenExternalEmptyDirs = new HashSet<>();

        // 明示 classpath に複数ディレクトリがある場合は、1 つずつ個別に空かどうかを調べる。
        for (SourceSetAnalysisContext context : contexts) {
            for (Path dir : context.classesOutputs()) {
                Path realDir = resolveDirectoryRealPath(dir);
                if (realDir != null) {
                    providedRealDirs.add(realDir);
                }
                DirectoryScan scan = scanClassesDirectory(dir, directoryScanCache);
                if (!scan.hasClassFiles() && !scan.unreadable()) {
                    String rel = workspaceRelativePlaceholder(workspaceRoot, dir);
                    if (rel != null) {
                        workspaceEmptyProvided.add(rel);
                    } else if (seenExternalEmptyDirs.add(realDir != null ? realDir : normalizeKey(dir))) {
                        externalEmptyProvidedCount++;
                    }
                }
            }
        }

        // 標準の出力先 (build/classes/java/main, target/classes) は、既に渡したものと
        // 実体が同じ場合だけ除外し、未指定の自プロジェクト出力先を見落とさない。
        List<String> unpassedNonEmpty = new ArrayList<>();
        List<String> unpassedEmpty = new ArrayList<>();
        for (String rel : STANDARD_CLASSES_DIRS) {
            Path candidate = workspaceRoot.resolve(rel);
            Path realCandidate = resolveDirectoryRealPath(candidate);
            if (realCandidate == null || providedRealDirs.contains(realCandidate)) {
                continue;
            }
            DirectoryScan scan = scanClassesDirectory(candidate, directoryScanCache);
            if (scan.unreadable()) {
                continue;
            }
            if (scan.hasClassFiles()) {
                unpassedNonEmpty.add(rel);
            } else {
                unpassedEmpty.add(rel);
            }
        }

        if (!workspaceEmptyProvided.isEmpty() || externalEmptyProvidedCount > 0) {
            hints.add(formatEmptyClassesDirectories(
                    List.copyOf(workspaceEmptyProvided), externalEmptyProvidedCount, compileCmd));
        }
        for (String rel : unpassedNonEmpty) {
            hints.add(formatUnpassedClassesDirectory(rel));
        }
        if (!unpassedEmpty.isEmpty()) {
            hints.add(formatUnpassedEmptyClassesDirectories(unpassedEmpty, compileCmd));
        }
    }

    private static void diagnoseMissingImportedPackages(
            List<SourceSetAnalysisContext> contexts,
            ContextScope.Scope scope,
            Map<String, Set<String>> reachableDependencies,
            String compileCmd,
            Map<Path, DirectoryScan> directoryScanCache,
            List<String> hints) {
        Map<String, SourceSetAnalysisContext> contextById = new LinkedHashMap<>();
        List<SourceSetAnalysisContext> activeContexts = new ArrayList<>();
        for (SourceSetAnalysisContext context : contexts) {
            contextById.put(context.id(), context);
            if (!scope.filesByContext().getOrDefault(context.id(), List.of()).isEmpty()) {
                activeContexts.add(context);
            }
        }
        if (activeContexts.isEmpty()) {
            return;
        }

        // まず解析対象ファイルを持つ context の解析対象ファイルだけを読み、AST を即座に破棄する。
        Map<ParserConfiguration.LanguageLevel, JavaParser> parsersByLevel = new HashMap<>();
        Map<String, ContextSourceScan> sourceScansByContext = new LinkedHashMap<>();
        Set<String> contextsWithImports = new LinkedHashSet<>();
        for (SourceSetAnalysisContext context : activeContexts) {
            JavaParser parser = parserFor(context, parsersByLevel);
            ContextSourceScan scan = scanAnalyzedFiles(
                    scope.filesByContext().getOrDefault(context.id(), List.of()), parser);
            sourceScansByContext.put(context.id(), scan);
            if (!scan.fileImports().isEmpty() && !scan.unreadable()) {
                contextsWithImports.add(context.id());
            }
        }
        // 解析対象ファイルに import が 1 つも無いときは、解析対象外のファイルや依存先を読まない。
        if (contextsWithImports.isEmpty()) {
            return;
        }

        // import を持つ context とそこから到達できる依存先だけを走査対象にし、無関係な context は読まない。
        Set<String> contextsNeedingSourceRoots = new LinkedHashSet<>(contextsWithImports);
        for (String contextId : contextsWithImports) {
            contextsNeedingSourceRoots.addAll(reachableDependencies.getOrDefault(contextId, Set.of()));
        }
        for (String contextId : contextsNeedingSourceRoots) {
            SourceSetAnalysisContext context = contextById.get(contextId);
            if (context == null) {
                continue;
            }
            JavaParser parser = parserFor(context, parsersByLevel);
            ContextSourceScan existing = sourceScansByContext.get(contextId);
            ContextSourceScan completed = scanExcludedSourceRoots(context, existing, parser);
            sourceScansByContext.put(contextId, completed);
        }

        Map<Path, ClasspathScan> classpathScanCache = new HashMap<>();
        Map<String, Set<Path>> missingPackageFiles = new LinkedHashMap<>();

        for (String contextId : contextsWithImports) {
            SourceSetAnalysisContext context = contextById.get(contextId);
            ContextSourceScan ownScan = sourceScansByContext.get(contextId);
            if (context == null || ownScan == null || ownScan.fileImports().isEmpty()) {
                continue;
            }
            boolean contextUnreadable = ownScan.unreadable();
            Set<String> availablePackages = new HashSet<>(SYSTEM_PACKAGES);
            availablePackages.addAll(ownScan.declaredPackages());

            for (String depId : reachableDependencies.getOrDefault(contextId, Set.of())) {
                ContextSourceScan depScan = sourceScansByContext.get(depId);
                if (depScan != null) {
                    availablePackages.addAll(depScan.declaredPackages());
                    if (depScan.unreadable()) {
                        contextUnreadable = true;
                    }
                }
            }
            for (Path entry : context.classpath()) {
                ClasspathScan scan = scanClasspathEntry(entry, directoryScanCache, classpathScanCache);
                availablePackages.addAll(scan.packages());
                if (scan.unreadable()) {
                    contextUnreadable = true;
                }
            }
            for (Path output : context.classesOutputs()) {
                ClasspathScan scan = scanClasspathEntry(output, directoryScanCache, classpathScanCache);
                availablePackages.addAll(scan.packages());
                if (scan.unreadable()) {
                    contextUnreadable = true;
                }
            }

            // 読めなかった入力がある context は、package がどこにも無い根拠にできないため報告しない。
            if (contextUnreadable) {
                continue;
            }

            for (FileImports fileImports : ownScan.fileImports()) {
                for (ImportEntry imp : fileImports.imports()) {
                    String missing = resolveMissingImportedPackage(imp, availablePackages);
                    if (missing != null) {
                        missingPackageFiles
                                .computeIfAbsent(missing, ignored -> new LinkedHashSet<>())
                                .add(fileImports.file());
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
            hints.add(formatMissingImportedPackages(ordered, compileCmd));
        }
    }

    private static JavaParser parserFor(
            SourceSetAnalysisContext context, Map<ParserConfiguration.LanguageLevel, JavaParser> parsersByLevel) {
        return parsersByLevel.computeIfAbsent(
                context.languageLevel(),
                level -> new JavaParser(new ParserConfiguration().setLanguageLevel(level)));
    }

    /**
     * 1 context の解析対象ファイルだけを 1 ファイルずつ処理し、AST を保持せずに
     * 宣言 package と import だけを抽出する。
     */
    private static ContextSourceScan scanAnalyzedFiles(List<Path> analyzedFiles, JavaParser parser) {
        Set<String> declaredPackages = new HashSet<>();
        List<FileImports> fileImports = new ArrayList<>(analyzedFiles.size());
        Set<Path> analyzedRealFiles = new HashSet<>();
        boolean unreadable = false;

        for (Path file : analyzedFiles) {
            analyzedRealFiles.add(normalizeKey(file));
            ParseOutcome outcome = parseUnit(parser, file);
            if (outcome.kind() != ParseOutcomeKind.SUCCESS) {
                unreadable = true;
                continue;
            }
            CompilationUnit cu = outcome.unit();
            cu.getPackageDeclaration().ifPresent(pkg -> declaredPackages.add(pkg.getNameAsString()));
            List<ImportEntry> imports = new ArrayList<>();
            for (ImportDeclaration imp : cu.getImports()) {
                if (imp.isModule()) {
                    continue;
                }
                imports.add(new ImportEntry(imp.getNameAsString(), imp.isStatic(), imp.isAsterisk()));
            }
            if (!imports.isEmpty()) {
                fileImports.add(new FileImports(file, List.copyOf(imports)));
            }
            // cu はここで参照を手放す (context 全ファイルの AST を同時保持しない)。
        }

        return new ContextSourceScan(
                Set.copyOf(declaredPackages), List.copyOf(fileImports), Set.copyOf(analyzedRealFiles), unreadable);
    }

    /**
     * 解析対象から外れた source root 配下の {@code .java} から package 宣言を補う。
     * I/O 失敗は {@code unreadable} として扱い、構文エラーと stack の不足のときだけディレクトリ名で補う。
     */
    private static ContextSourceScan scanExcludedSourceRoots(
            SourceSetAnalysisContext context, ContextSourceScan existing, JavaParser parser) {
        Set<String> declaredPackages = new HashSet<>(existing != null ? existing.declaredPackages() : Set.of());
        List<FileImports> fileImports = existing != null ? existing.fileImports() : List.of();
        Set<Path> analyzedRealFiles = existing != null ? existing.analyzedRealFiles() : Set.of();
        boolean[] unreadable = {existing != null && existing.unreadable()};

        for (Path root : context.sourceRoots()) {
            Path realRoot = resolveDirectoryRealPath(root);
            if (realRoot == null) {
                unreadable[0] = true;
                continue;
            }
            try {
                Files.walkFileTree(realRoot, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE,
                        new SimpleFileVisitor<>() {
                            @Override
                            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                                if (!attrs.isRegularFile() || !file.getFileName().toString().endsWith(".java")) {
                                    return FileVisitResult.CONTINUE;
                                }
                                if (analyzedRealFiles.contains(normalizeKey(file))) {
                                    return FileVisitResult.CONTINUE;
                                }
                                ParseOutcome outcome = parseUnit(parser, file);
                                if (outcome.kind() == ParseOutcomeKind.SUCCESS) {
                                    outcome.unit().getPackageDeclaration()
                                            .ifPresent(pkg -> declaredPackages.add(pkg.getNameAsString()));
                                    return FileVisitResult.CONTINUE;
                                }
                                if (outcome.kind() == ParseOutcomeKind.IO_FAILURE) {
                                    // 読めなかったファイルをディレクトリ名で推測すると、本当の package を
                                    // 見落として不足と誤報し得るため unreadable とする。
                                    unreadable[0] = true;
                                    return FileVisitResult.CONTINUE;
                                }
                                Path parent = realRoot.relativize(file).getParent();
                                if (parent != null) {
                                    String pkg = RelativePaths.toRecordPath(parent.toString()).replace('/', '.');
                                    if (!pkg.isEmpty()) {
                                        declaredPackages.add(pkg);
                                    }
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                                unreadable[0] = true;
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                                if (exc != null) {
                                    unreadable[0] = true;
                                }
                                return FileVisitResult.CONTINUE;
                            }
                        });
            } catch (IOException | RuntimeException e) {
                unreadable[0] = true;
            }
        }

        return new ContextSourceScan(Set.copyOf(declaredPackages), fileImports, analyzedRealFiles, unreadable[0]);
    }

    /**
     * classes ディレクトリを 1 回だけ走査し、{@code .class} の有無・読み取り失敗・package 一覧を返す。
     * ルートが symlink のときはリンク先の実体を辿り、子の symlink は辿らない。
     */
    private static DirectoryScan scanClassesDirectory(Path directory, Map<Path, DirectoryScan> cache) {
        Path realRoot = resolveDirectoryRealPath(directory);
        if (realRoot == null) {
            return DirectoryScan.UNREADABLE;
        }
        return cache.computeIfAbsent(realRoot, root -> {
            boolean[] hasClass = {false};
            boolean[] unreadable = {false};
            Set<String> packages = new HashSet<>();
            try {
                Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE,
                        new SimpleFileVisitor<>() {
                            @Override
                            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                                if (!attrs.isRegularFile() || !file.getFileName().toString().endsWith(".class")) {
                                    return FileVisitResult.CONTINUE;
                                }
                                hasClass[0] = true;
                                String rel = RelativePaths.toRecordPath(root.relativize(file).toString());
                                String pkg = packageFromClassEntryPath(rel);
                                if (pkg != null) {
                                    packages.add(pkg);
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                                unreadable[0] = true;
                                return FileVisitResult.CONTINUE;
                            }

                            @Override
                            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                                if (exc != null) {
                                    unreadable[0] = true;
                                }
                                return FileVisitResult.CONTINUE;
                            }
                        });
            } catch (IOException | RuntimeException e) {
                unreadable[0] = true;
            }
            return new DirectoryScan(hasClass[0], unreadable[0], Set.copyOf(packages));
        });
    }

    private static ClasspathScan scanClasspathEntry(
            Path entry, Map<Path, DirectoryScan> directoryScanCache, Map<Path, ClasspathScan> classpathScanCache) {
        if (Files.isDirectory(entry)) {
            DirectoryScan dirScan = scanClassesDirectory(entry, directoryScanCache);
            return new ClasspathScan(dirScan.unreadable(), dirScan.packages());
        }
        Path key = normalizeKey(entry);
        return classpathScanCache.computeIfAbsent(key, path -> {
            if (!Files.isRegularFile(path)) {
                return ClasspathScan.UNREADABLE;
            }
            // TypeSolverFactory と同じく拡張子に依らず通常ファイルを jar (zip) として開く。
            // 拡張子の無い実体への symlink (例: lib.jar -> blob) を見落とさないため。
            Set<String> packages = new HashSet<>();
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
                return new ClasspathScan(false, Set.copyOf(packages));
            } catch (IOException | RuntimeException e) {
                return ClasspathScan.UNREADABLE;
            }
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

    /**
     * import が参照する package が {@code availablePackages} に存在しない場合だけ、その package 名を返す。
     *
     * <p>小文字だけの先頭部分から取り得る最長 package prefix までの各 prefix を照合することで、
     * 大文字を含む package（例: {@code com.Acme.api}）を誤って不足と報告しない。
     * 一方、小文字だけの先頭部分より短い prefix は照合しないため、{@code org.example} があっても
     * {@code org.example.missing} の不足は正しく検出する。
     */
    private static String resolveMissingImportedPackage(ImportEntry imp, Set<String> availablePackages) {
        String[] segments = imp.name().split("\\.");
        if (segments.length == 0) {
            return null;
        }
        int maxPackageLen;
        if (imp.isAsterisk() && !imp.isStatic()) {
            maxPackageLen = segments.length;
        } else if (!imp.isStatic()) {
            maxPackageLen = segments.length - 1;
        } else {
            // static import: `import static pkg.Type.member;` または `import static pkg.Type.*;`
            maxPackageLen = imp.isAsterisk() ? segments.length - 1 : segments.length - 2;
        }
        if (maxPackageLen < 1) {
            return null;
        }

        int lowercaseLen = Math.min(lowercasePrefixLength(segments), maxPackageLen);
        int minCheckLen = Math.max(1, lowercaseLen);
        for (int len = maxPackageLen; len >= minCheckLen; len--) {
            if (availablePackages.contains(joinPrefix(segments, len))) {
                return null;
            }
        }

        int lastLowerIndex = lastLowercaseIndex(segments, maxPackageLen);
        int reportLen = lastLowerIndex >= 0 ? lastLowerIndex + 1 : maxPackageLen;
        return sanitizeInlineText(joinPrefix(segments, reportLen));
    }

    private static int lowercasePrefixLength(String[] segments) {
        int end = 0;
        while (end < segments.length) {
            String segment = segments[end];
            if (segment.isEmpty() || Character.isUpperCase(segment.charAt(0))) {
                break;
            }
            end++;
        }
        return end;
    }

    private static int lastLowercaseIndex(String[] segments, int maxExclusive) {
        for (int i = maxExclusive - 1; i >= 0; i--) {
            String segment = segments[i];
            if (!segment.isEmpty() && !Character.isUpperCase(segment.charAt(0))) {
                return i;
            }
        }
        return -1;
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

    private static ParseOutcome parseUnit(JavaParser parser, Path file) {
        try {
            ParseResult<CompilationUnit> result = parser.parse(file);
            if (!result.isSuccessful() || result.getResult().isEmpty()) {
                return new ParseOutcome(ParseOutcomeKind.SYNTAX_ERROR, null);
            }
            return new ParseOutcome(ParseOutcomeKind.SUCCESS, result.getResult().get());
        } catch (StackOverflowError ignored) {
            // constraint: 案内の途中で元の JAVA_INCOMPLETE_ANALYSIS を失わないように、構文の誤りと同じに扱う。
            return new ParseOutcome(ParseOutcomeKind.SYNTAX_ERROR, null);
        } catch (IOException | RuntimeException ignored) {
            return new ParseOutcome(ParseOutcomeKind.IO_FAILURE, null);
        }
    }

    private static Path resolveDirectoryRealPath(Path directory) {
        try {
            Path real = directory.toRealPath();
            return Files.isDirectory(real) ? real : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static Path normalizeKey(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return path.toAbsolutePath().normalize();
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
        return sanitizeInlineText(":".equals(projectPath) ? "root" : projectPath);
    }

    /**
     * workspace 配下のパスを {@code <workspace-root>/...} の形式で返す。
     * workspace の外にあるパスや実体を解決できないパスは {@code null} を返し、
     * 外部のディレクトリ名や絶対パスを出力しない。
     */
    private static String workspaceRelativePlaceholder(Path workspaceRoot, Path path) {
        Path real;
        try {
            real = path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return null;
        }
        if (!real.startsWith(workspaceRoot)) {
            return null;
        }
        String rel = sanitizeInlineText(RelativePaths.toRecordPath(workspaceRoot.relativize(real).toString()));
        return rel.isEmpty() ? WORKSPACE_ROOT_PLACEHOLDER : WORKSPACE_ROOT_PLACEHOLDER + "/" + rel;
    }

    private static String sanitizeInlineText(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString();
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
    // 利用者向け案内文の組み立て (文言は 1 か所へ集約する)
    // -------------------------------------------------------------------------

    private static String formatMissingClassesForModules(List<String> modules, String compileCmd) {
        String unit = modules.size() == 1 ? "module" : "modules";
        String listed = summarizeList(modules, MAX_LISTED_ITEMS);
        return "No compiled classes for " + modules.size() + " " + unit + " (" + listed + ")."
                + " Run in the workspace root: " + compileCmd + ".";
    }

    private static String formatEmptyClassesDirectories(
            List<String> workspaceDirs, int externalEmptyCount, String compileCmd) {
        List<String> labels = new ArrayList<>(workspaceDirs);
        if (externalEmptyCount == 1) {
            labels.add(labels.isEmpty() ? "An external classes directory" : "an external classes directory");
        } else if (externalEmptyCount > 1) {
            labels.add(externalEmptyCount + " external classes directories");
        }
        int totalDirCount = workspaceDirs.size() + externalEmptyCount;
        String listed = summarizeList(labels, MAX_LISTED_ITEMS);
        String verb = totalDirCount == 1 ? "exists but contains" : "exist but contain";
        String nextStep = compileCmd != null
                ? "Run in the workspace root: " + compileCmd + ", and fix its errors first."
                : "Compile the project and fix its errors first.";
        return listed + " " + verb + " no class files; the last compilation probably failed. " + nextStep;
    }

    private static String formatUnpassedClassesDirectory(String relativeDir) {
        String placeholder = WORKSPACE_ROOT_PLACEHOLDER + "/" + sanitizeInlineText(relativeDir);
        return placeholder + " exists but is not on the classpath."
                + " Add: --analyzer-meta classpath=" + placeholder + ".";
    }

    private static String formatUnpassedEmptyClassesDirectories(List<String> relativeDirs, String compileCmd) {
        List<String> placeholders = relativeDirs.stream()
                .map(rel -> WORKSPACE_ROOT_PLACEHOLDER + "/" + sanitizeInlineText(rel))
                .toList();
        String listed = summarizeList(placeholders, MAX_LISTED_ITEMS);
        String verb = placeholders.size() == 1 ? "exists but contains" : "exist but contain";
        String addArg = placeholders.size() == 1
                ? "--analyzer-meta classpath=" + placeholders.get(0)
                : "--analyzer-meta classpath=<path>";
        String nextStep = compileCmd != null
                ? "Run in the workspace root: " + compileCmd + ", fix its errors, and add " + addArg + "."
                : "Compile the project, fix its errors, and add " + addArg + ".";
        return listed + " " + verb + " no class files; the last compilation probably failed. " + nextStep;
    }

    private static String formatMissingImportedPackages(
            List<Map.Entry<String, Set<Path>>> ordered, String compileCmd) {
        List<String> formatted = new ArrayList<>();
        int count = Math.min(ordered.size(), MAX_LISTED_PACKAGES);
        for (int i = 0; i < count; i++) {
            Map.Entry<String, Set<Path>> entry = ordered.get(i);
            int fileCount = entry.getValue().size();
            String unit = fileCount == 1 ? "file" : "files";
            formatted.add(entry.getKey() + " (" + fileCount + " " + unit + ")");
        }
        String suffix = ordered.size() > MAX_LISTED_PACKAGES ? ", ..." : "";
        String buildHint = compileCmd != null
                ? "For generated code or another language, build the project first"
                        + " (in the workspace root: " + compileCmd + ")."
                : "For generated code or another language, build the project first.";
        return "No class was found for these imported packages: "
                + String.join(", ", formatted) + suffix + "."
                + " For external libraries, add the jars with --analyzer-meta classpath=<path>. "
                + buildHint;
    }
}
