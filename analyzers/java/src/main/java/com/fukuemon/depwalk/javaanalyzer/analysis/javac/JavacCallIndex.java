package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;

import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.IntersectionType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticListener;
import javax.tools.FileObject;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * context ごとに javac (Compiler Tree API) で型付けし、呼び出し位置から呼び出し先を引く軽量な索引。
 *
 * <p>{@code -proc:none} で annotation processor を無効化して実行し、必要な呼び出し先の情報だけを
 * 軽量な値オブジェクトへ抽出した直後に {@link JavacTask}・{@link CompilationUnitTree}・
 * {@link StandardJavaFileManager} を破棄することでピークメモリを抑える。
 * javac が利用できない環境 (JRE・非対応 release・実行例外) では fatal にせず {@link #unavailable(String)}
 * を返し、呼び出し元が警告を出して既存の JavaParser と救済経路で継続できるようにする。
 */
public final class JavacCallIndex {

    /**
     * JavaParser の {@link CallSiteId} と同じ規則で正規化した呼び出し位置キー。
     *
     * @param path workspace 相対 path ({@code /} 区切り)
     * @param beginLine 開始行 (1-based)
     * @param beginColumn 開始列 (1-based、タブ 1 文字)
     * @param endLine 終了行 (1-based)
     * @param endColumn 終了列 (1-based、inclusive)
     * @param callKind AST call kind
     */
    public record SiteKey(
            String path,
            int beginLine,
            int beginColumn,
            int endLine,
            int endColumn,
            CallSiteId.CallKind callKind) {
    }

    /**
     * ソース内宣言の開始位置 (元ソース基準の 1 始まり行・列)。
     * {@code SourceMethodIndex} と宣言位置で結び付けるために使う。
     */
    public record DeclarationLocation(String path, int beginLine, int beginColumn) {
    }

    /**
     * javac が解決した 1 件の呼び出し先。{@code javax.lang.model} / {@code com.sun.source} の型は
     * 一切保持しない。
     *
     * @param constructor constructor 呼び出しか ({@code <init>})
     * @param declaringTypeBinaryName 宣言型の JVM binary name
     * @param declaringSourceFile 宣言型が実ソースファイルにある場合はその正規化済みパス。外部型や注入スタブ型は {@code null}
     * @param methodName メソッド名 (constructor は {@code <init>})
     * @param erasedParameterTypes erasure 済み引数の binary name 列
     * @param generatedStub {@link GeneratedMemberStubber} が注入した生成 member スタブへの解決か
     * @param declarationLocation 実ソースに宣言がある場合の開始位置 (暗黙 constructor 等は {@code null})
     * @param dispatch method の dispatch 種別 ({@code static} / {@code interface} / {@code abstract} / {@code virtual}、constructor は {@code null})
     * @param receiverBinaryName receiver 式の erasure 済み型の binary name (取得できなければ {@code null})
     * @param receiverSourceFile receiver 型が実ソースファイルにある場合はその正規化済みパス
     * @param receiverTypeConstraints receiver 式が満たす上限境界型一覧 (dispatch 候補の絞り込み用)
     * @param functionalInterfaceSam 呼び出し先が functional interface の SAM か
     * @param arrayConstructorReference {@code String[]::new} のような配列コンストラクタ参照か
     */
    public record ResolvedCall(
            boolean constructor,
            String declaringTypeBinaryName,
            Path declaringSourceFile,
            String methodName,
            List<String> erasedParameterTypes,
            boolean generatedStub,
            DeclarationLocation declarationLocation,
            String dispatch,
            String receiverBinaryName,
            Path receiverSourceFile,
            List<String> receiverTypeConstraints,
            boolean functionalInterfaceSam,
            boolean arrayConstructorReference) {

        static ResolvedCall forArrayConstructorReference() {
            return new ResolvedCall(
                    true,
                    "java.lang.Object",
                    null,
                    MethodIds.CONSTRUCTOR_TOKEN,
                    List.of(),
                    false,
                    null,
                    null,
                    null,
                    null,
                    List.of(),
                    false,
                    true);
        }
    }

    /**
     * context 単位の {@link JavacCallIndex} 構築口。テストで javac 利用不可や位置不一致の
     * 挙動を差し替えるために外部 API を露出させずに抽象化する。
     */
    @FunctionalInterface
    public interface Builder {
        JavacCallIndex build(
                Path workspaceRoot,
                SourceSetAnalysisContext context,
                List<Path> contextFiles,
                List<Path> dependencySourceRoots,
                List<Path> projectOutputs);
    }

    private final boolean available;
    private final String unavailableReason;
    private final Set<SiteKey> indexedSites;
    private final Map<SiteKey, ResolvedCall> resolvedCalls;
    private final Set<SiteKey> mismatchedSites = new LinkedHashSet<>();

    private JavacCallIndex(
            boolean available,
            String unavailableReason,
            Set<SiteKey> indexedSites,
            Map<SiteKey, ResolvedCall> resolvedCalls) {
        this.available = available;
        this.unavailableReason = unavailableReason;
        this.indexedSites = indexedSites;
        this.resolvedCalls = resolvedCalls;
    }

    /** javac が利用できない状態を表す索引を返す (フォールバック用)。 */
    public static JavacCallIndex unavailable(String reason) {
        return new JavacCallIndex(false, reason, Set.of(), Map.of());
    }

    /**
     * テスト用に指定した位置集合・解決マップを持つ利用可能な索引を組み立てる。
     * 位置不一致フォールバックの検証に使う。
     */
    public static JavacCallIndex forTesting(Set<SiteKey> indexedSites, Map<SiteKey, ResolvedCall> resolvedCalls) {
        return new JavacCallIndex(true, null, Set.copyOf(indexedSites), Map.copyOf(resolvedCalls));
    }

    /** システムの {@link ToolProvider#getSystemJavaCompiler()} を使って context の呼び出し索引を構築する。 */
    public static JavacCallIndex buildDefault(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            List<Path> contextFiles,
            List<Path> dependencySourceRoots,
            List<Path> projectOutputs) {
        return buildWithCompiler(
                workspaceRoot, context, contextFiles, dependencySourceRoots, projectOutputs,
                ToolProvider::getSystemJavaCompiler);
    }

    static JavacCallIndex buildWithCompiler(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            List<Path> contextFiles,
            List<Path> dependencySourceRoots,
            List<Path> projectOutputs,
            Supplier<JavaCompiler> compilerSupplier) {
        int major;
        try {
            major = Integer.parseInt(context.sourceLanguageLevel());
        } catch (RuntimeException e) {
            return unavailable("unsupported source language level for javac: " + context.sourceLanguageLevel());
        }
        int runtimeMajor = Runtime.version().feature();
        if (major < 8 || major > runtimeMajor) {
            return unavailable("javac --release " + major + " is not supported on JDK " + runtimeMajor);
        }
        if (context.previewEnabled() && major != runtimeMajor) {
            return unavailable("javac --enable-preview requires matching JDK release "
                    + runtimeMajor + " (requested " + major + ")");
        }

        JavaCompiler compiler;
        try {
            compiler = compilerSupplier.get();
        } catch (RuntimeException e) {
            return unavailable("failed to acquire system Java compiler (" + e.getClass().getSimpleName() + ")");
        }
        if (compiler == null) {
            return unavailable("system Java compiler (jdk.compiler) is not available in this runtime");
        }
        if (contextFiles.isEmpty()) {
            return new JavacCallIndex(true, null, Set.of(), Map.of());
        }

        Path emptyProcessorPath = null;
        try {
            // -processorpath に空のディレクトリを渡し、対象の classpath から javac plugin がロードされるのを防ぐ。
            emptyProcessorPath = Files.createTempDirectory("depwalk-javac-processorpath-");
            List<String> parseOptions = buildParseOptions(major, context.previewEnabled(), emptyProcessorPath);
            List<String> analyzeOptions = buildAnalyzeOptions(
                    major, context.previewEnabled(), context, dependencySourceRoots, projectOutputs, emptyProcessorPath);

            GeneratedMemberStubber stubber = new GeneratedMemberStubber(compiler, parseOptions, projectOutputs);
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath = new HashMap<>(
                    stubber.stubFiles(contextFiles));

            Set<SiteKey> indexedSites = new HashSet<>();
            Map<SiteKey, ResolvedCall> resolvedCalls = new LinkedHashMap<>();
            Map<Path, List<ErrorSpan>> errorSpansByFile = new HashMap<>();
            DiagnosticListener<JavaFileObject> errorCollector = diagnostic -> {
                if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                    return;
                }
                JavaFileObject src = diagnostic.getSource();
                if (src == null || !"file".equals(src.toUri().getScheme())) {
                    return;
                }
                long errStart = diagnostic.getStartPosition();
                if (errStart == Diagnostic.NOPOS) {
                    errStart = diagnostic.getPosition();
                }
                if (errStart == Diagnostic.NOPOS || errStart < 0) {
                    return;
                }
                long errEnd = diagnostic.getEndPosition();
                if (errEnd == Diagnostic.NOPOS || errEnd < errStart) {
                    errEnd = errStart;
                }
                Path file = normalizeReal(Path.of(src.toUri()));
                errorSpansByFile.computeIfAbsent(file, ignored -> new ArrayList<>())
                        .add(new ErrorSpan(errStart, errEnd));
            };

            try (StandardJavaFileManager standardFm =
                    compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
                 StubbingFileManager fm = new StubbingFileManager(standardFm, stubber, stubbedByPath)) {
                List<JavaFileObject> compilationUnits = new ArrayList<>(contextFiles.size());
                for (Path file : contextFiles) {
                    Path real = normalizeReal(file);
                    GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(real);
                    compilationUnits.add(stubbed != null
                            ? stubbed.toJavaFileObject()
                            : fm.getJavaFileObjectForPath(real));
                }

                // 診断リスナーで ERROR 位置だけ収集し、stderr に javac の自由文を出さない (stderr 固定行契約の維持)。
                JavacTask task = (JavacTask) compiler.getTask(
                        Writer.nullWriter(), fm, errorCollector, analyzeOptions, null, compilationUnits);
                List<CompilationUnitTree> units = new ArrayList<>();
                for (CompilationUnitTree cu : task.parse()) {
                    units.add(cu);
                }
                task.analyze();

                Trees trees = Trees.instance(task);
                SourcePositions positions = trees.getSourcePositions();
                Elements elements = task.getElements();
                Types types = task.getTypes();
                Path realWorkspaceRoot = normalizeReal(workspaceRoot);

                Set<String> incompleteStubTypes = new HashSet<>();
                for (GeneratedMemberStubber.StubbedSource stubbedSource : stubbedByPath.values()) {
                    incompleteStubTypes.addAll(stubbedSource.incompleteStubTypes());
                }

                for (CompilationUnitTree cu : units) {
                    Path cuRealPath = normalizeReal(Path.of(cu.getSourceFile().toUri()));
                    GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(cuRealPath);
                    if (stubbed == null) {
                        continue;
                    }
                    List<ErrorSpan> sourceErrors = filterNonStubErrors(
                            errorSpansByFile.getOrDefault(cuRealPath, List.of()), stubbed);
                    String relPath = RelativePaths.toRecordPath(realWorkspaceRoot.relativize(cuRealPath).toString());
                    new CallSiteScanner(
                            cu,
                            relPath,
                            realWorkspaceRoot,
                            stubbed,
                            stubbedByPath,
                            sourceErrors,
                            incompleteStubTypes,
                            trees,
                            positions,
                            elements,
                            types,
                            indexedSites,
                            resolvedCalls).scan(cu, null);
                }
            }
            return new JavacCallIndex(true, null, Set.copyOf(indexedSites), Map.copyOf(resolvedCalls));
        } catch (IOException | RuntimeException e) {
            rethrowIfOutOfMemory(e);
            return unavailable("javac analysis failed (" + formatFailureClass(e) + ")");
        } finally {
            if (emptyProcessorPath != null) {
                try {
                    Files.deleteIfExists(emptyProcessorPath);
                } catch (IOException ignored) {
                    // 一時空ディレクトリの片付け失敗は解析結果へ影響させない。
                }
            }
        }
    }

    /** javac 索引が正常に構築できたか。 */
    public boolean isAvailable() {
        return available;
    }

    /** {@link #isAvailable()} が偽のときの理由。利用可能なら {@code null}。 */
    public String unavailableReason() {
        return unavailableReason;
    }

    /**
     * JavaParser が走査した call site を観測し、javac 索引に同じ位置・種別が存在しなければ
     * 位置不一致として記録する。同一 lexical 位置の重複呼び出し (初期化子の複数 constructor 展開等) は
     * 1 件として数える。javac が利用不可のときは記録しない。
     */
    public void observeSite(SiteKey key) {
        if (available && !indexedSites.contains(key)) {
            mismatchedSites.add(key);
        }
    }

    /** 指定位置の javac 解決結果を返す。利用不可・位置不一致・javac 側未解決の場合は空。 */
    public Optional<ResolvedCall> find(SiteKey key) {
        if (!available) {
            return Optional.empty();
        }
        return Optional.ofNullable(resolvedCalls.get(key));
    }

    /** 観測した位置不一致 call site の件数 (重複除去後)。 */
    public long mismatchCount() {
        return mismatchedSites.size();
    }

    /** 観測した位置不一致 call site の集合 (テスト・診断用)。 */
    public Set<SiteKey> mismatchedSites() {
        return Collections.unmodifiableSet(mismatchedSites);
    }

    /** 索引化した call site の総数 (テスト用)。 */
    int indexedSiteCount() {
        return indexedSites.size();
    }

    /**
     * {@code JavacTaskImpl.analyze()} は内部の {@link OutOfMemoryError} を {@link IllegalStateException} に
     * ラップして投げることがある。そのまま握りつぶすと Core の stderr による heap 不足案内が働かないため、
     * cause 連鎖に {@link OutOfMemoryError} が含まれる場合はラップを外して再送出する。
     */
    private static void rethrowIfOutOfMemory(Throwable t) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cur = t; cur != null && visited.add(cur); cur = cur.getCause()) {
            if (cur instanceof OutOfMemoryError oom) {
                throw oom;
            }
        }
    }

    private static String formatFailureClass(Throwable e) {
        Throwable cause = e.getCause();
        if (cause != null && cause != e) {
            return e.getClass().getSimpleName() + ": " + cause.getClass().getSimpleName();
        }
        return e.getClass().getSimpleName();
    }

    /** javac が報告した ERROR 診断 1 件の範囲 (スタブ挿入後ソース上の文字 offset)。 */
    private record ErrorSpan(long start, long end) {
    }

    /** スタブ挿入区間内に閉じた ERROR を除き、元ソース上の ERROR 範囲だけを返す。 */
    private static List<ErrorSpan> filterNonStubErrors(
            List<ErrorSpan> rawErrors, GeneratedMemberStubber.StubbedSource stubbed) {
        if (rawErrors.isEmpty()) {
            return List.of();
        }
        List<ErrorSpan> filtered = new ArrayList<>(rawErrors.size());
        for (ErrorSpan span : rawErrors) {
            boolean startInStub = stubbed.isInsertedOffset(span.start());
            boolean endInStub = span.end() <= span.start()
                    ? startInStub
                    : stubbed.isInsertedOffset(span.end() - 1);
            if (startInStub && endInStub) {
                continue;
            }
            filtered.add(span);
        }
        return List.copyOf(filtered);
    }

    private static List<String> buildParseOptions(int major, boolean previewEnabled, Path emptyProcessorPath) {
        List<String> options = new ArrayList<>();
        options.add("-proc:none");
        options.add("-processorpath");
        options.add(emptyProcessorPath.toString());
        options.add("--release");
        options.add(String.valueOf(major));
        if (previewEnabled) {
            options.add("--enable-preview");
        }
        return options;
    }

    private static List<String> buildAnalyzeOptions(
            int major,
            boolean previewEnabled,
            SourceSetAnalysisContext context,
            List<Path> dependencySourceRoots,
            List<Path> projectOutputs,
            Path emptyProcessorPath) {
        List<String> options = new ArrayList<>();
        // 対象のコードを実行しない境界を守るため、annotation processor と plugin の探索を共に遮断する。
        options.add("-proc:none");
        options.add("-processorpath");
        options.add(emptyProcessorPath.toString());
        options.add("--release");
        options.add(String.valueOf(major));
        if (previewEnabled) {
            options.add("--enable-preview");
        }
        options.add("-Xlint:none");
        options.add("-nowarn");
        options.add("-Xmaxerrs");
        options.add("100000");
        options.add("--should-stop=ifError=FLOW");
        options.add("-implicit:none");
        options.add("-Xprefer:source");

        LinkedHashSet<Path> classpathEntries = new LinkedHashSet<>(projectOutputs);
        classpathEntries.addAll(context.classpath());
        if (!classpathEntries.isEmpty()) {
            options.add("-classpath");
            options.add(joinPaths(classpathEntries));
        }

        LinkedHashSet<Path> sourcePathEntries = new LinkedHashSet<>(context.sourceRoots());
        sourcePathEntries.addAll(dependencySourceRoots);
        if (!sourcePathEntries.isEmpty()) {
            options.add("-sourcepath");
            options.add(joinPaths(sourcePathEntries));
        }
        return options;
    }

    private static String joinPaths(Set<Path> paths) {
        StringBuilder sb = new StringBuilder();
        for (Path path : paths) {
            if (!sb.isEmpty()) {
                sb.append(File.pathSeparatorChar);
            }
            sb.append(path.toString());
        }
        return sb.toString();
    }

    private static Path normalizeReal(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * {@code -sourcepath} から参照される依存ソースファイルにも生成 member スタブを遅延適用し、
     * 同時に {@code stubbedByPath} へ登録して宣言位置とスタブ境界の判定に使えるようにする file manager。
     * {@link GeneratedMemberStubber.PluginBlockingFileManager} を継承し、対象の classpath から
     * javac plugin や annotation processor のクラスローダーを返さない。
     */
    private static final class StubbingFileManager extends GeneratedMemberStubber.PluginBlockingFileManager {

        private final GeneratedMemberStubber stubber;
        private final Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath;
        private final Map<URI, JavaFileObject> delegateByUri = new HashMap<>();

        StubbingFileManager(
                StandardJavaFileManager fileManager,
                GeneratedMemberStubber stubber,
                Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath) {
            super(fileManager);
            this.stubber = stubber;
            this.stubbedByPath = stubbedByPath;
        }

        JavaFileObject getJavaFileObjectForPath(Path realPath) {
            return fileManager.getJavaFileObjects(realPath).iterator().next();
        }

        @Override
        public Iterable<JavaFileObject> list(
                Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse)
                throws IOException {
            Iterable<JavaFileObject> listed = super.list(location, packageName, kinds, recurse);
            if (location != StandardLocation.SOURCE_PATH || !kinds.contains(JavaFileObject.Kind.SOURCE)) {
                return listed;
            }
            List<JavaFileObject> wrapped = new ArrayList<>();
            for (JavaFileObject item : listed) {
                wrapped.add(item.getKind() == JavaFileObject.Kind.SOURCE ? wrapSource(item) : item);
            }
            return wrapped;
        }

        @Override
        public JavaFileObject getJavaFileForInput(Location location, String className, JavaFileObject.Kind kind)
                throws IOException {
            JavaFileObject item = super.getJavaFileForInput(location, className, kind);
            if (item != null && location == StandardLocation.SOURCE_PATH && kind == JavaFileObject.Kind.SOURCE) {
                return wrapSource(item);
            }
            return item;
        }

        @Override
        public String inferBinaryName(Location location, JavaFileObject file) {
            return super.inferBinaryName(location, unwrap(file));
        }

        @Override
        public boolean isSameFile(FileObject a, FileObject b) {
            return super.isSameFile(unwrapFileObject(a), unwrapFileObject(b));
        }

        private JavaFileObject wrapSource(JavaFileObject original) {
            URI uri = original.toUri();
            if (!"file".equals(uri.getScheme())) {
                return original;
            }
            Path real = normalizeReal(Path.of(uri));
            GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(real);
            if (stubbed == null) {
                try {
                    stubbed = stubber.stubSingleFile(real);
                    stubbedByPath.put(real, stubbed);
                } catch (IOException | RuntimeException e) {
                    rethrowIfOutOfMemory(e);
                    return original;
                }
            }
            delegateByUri.putIfAbsent(stubbed.realPath().toUri(), original);
            return stubbed.toJavaFileObject();
        }

        private JavaFileObject unwrap(JavaFileObject file) {
            if (file instanceof GeneratedMemberStubber.InMemoryJavaFileObject) {
                JavaFileObject delegate = delegateByUri.get(file.toUri());
                if (delegate != null) {
                    return delegate;
                }
                if ("file".equals(file.toUri().getScheme())) {
                    return getJavaFileObjectForPath(Path.of(file.toUri()));
                }
            }
            return file;
        }

        private FileObject unwrapFileObject(FileObject file) {
            return file instanceof JavaFileObject jfo ? unwrap(jfo) : file;
        }
    }

    /** 1 つの {@link CompilationUnitTree} を走査して全 call site の位置と解決結果を収集する。 */
    private static final class CallSiteScanner extends TreePathScanner<Void, Void> {

        private final CompilationUnitTree cu;
        private final String relPath;
        private final Path workspaceRoot;
        private final GeneratedMemberStubber.StubbedSource stubbed;
        private final Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath;
        private final List<ErrorSpan> sourceErrors;
        private final Set<String> incompleteStubTypes;
        private final Trees trees;
        private final SourcePositions positions;
        private final Elements elements;
        private final Types types;
        private final Set<SiteKey> indexedSites;
        private final Map<SiteKey, ResolvedCall> resolvedCalls;
        private final Map<TypeElement, Boolean> brokenHierarchyCache = new HashMap<>();

        CallSiteScanner(
                CompilationUnitTree cu,
                String relPath,
                Path workspaceRoot,
                GeneratedMemberStubber.StubbedSource stubbed,
                Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
                List<ErrorSpan> sourceErrors,
                Set<String> incompleteStubTypes,
                Trees trees,
                SourcePositions positions,
                Elements elements,
                Types types,
                Set<SiteKey> indexedSites,
                Map<SiteKey, ResolvedCall> resolvedCalls) {
            this.cu = cu;
            this.relPath = relPath;
            this.workspaceRoot = workspaceRoot;
            this.stubbed = stubbed;
            this.stubbedByPath = stubbedByPath;
            this.sourceErrors = sourceErrors;
            this.incompleteStubTypes = incompleteStubTypes;
            this.trees = trees;
            this.positions = positions;
            this.elements = elements;
            this.types = types;
            this.indexedSites = indexedSites;
            this.resolvedCalls = resolvedCalls;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
            TreePath path = getCurrentPath();
            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            if (isValidNonStubRange(start, end)) {
                boolean explicitCtor = isExplicitConstructorInvocation(tree);
                CallSiteId.CallKind kind = explicitCtor
                        ? CallSiteId.CallKind.EXPLICIT_CONSTRUCTOR_INVOCATION
                        : CallSiteId.CallKind.METHOD_CALL;
                long effectiveEnd = end;
                if (explicitCtor && path.getParentPath() != null
                        && path.getParentPath().getLeaf() instanceof ExpressionStatementTree stmt) {
                    // JavaParser の ExplicitConstructorInvocationStmt は末尾の ';' を範囲に含む。
                    long stmtEnd = positions.getEndPosition(cu, stmt);
                    if (stmtEnd > start) {
                        effectiveEnd = stmtEnd;
                    }
                }
                SiteKey key = siteKeyOf(start, effectiveEnd, kind);
                indexedSites.add(key);

                Element el = trees.getElement(path);
                if (el instanceof ExecutableElement exec
                        && !hasDiagnosticErrorInRange(start, effectiveEnd)
                        && isWellTyped(exec)
                        && !hasErrorArgument(path, tree.getArguments())) {
                    if (explicitCtor) {
                        ResolvedCall resolved = buildConstructorCall(exec);
                        if (resolved != null) {
                            resolvedCalls.put(key, resolved);
                        }
                    } else {
                        ResolvedCall resolved = buildMethodCall(path, tree, exec);
                        if (resolved != null) {
                            resolvedCalls.put(key, resolved);
                        }
                    }
                }
            }
            return super.visitMethodInvocation(tree, unused);
        }

        @Override
        public Void visitNewClass(NewClassTree tree, Void unused) {
            TreePath path = getCurrentPath();
            if (!isEnumConstantInitializer(path, tree)) {
                long start = positions.getStartPosition(cu, tree);
                long end = positions.getEndPosition(cu, tree);
                if (isValidNonStubRange(start, end)) {
                    SiteKey key = siteKeyOf(start, end, CallSiteId.CallKind.OBJECT_CREATION);
                    indexedSites.add(key);

                    long checkEnd = end;
                    if (tree.getClassBody() != null) {
                        // 匿名クラス本体の無関係なメソッド内エラーで親 constructor 呼び出しまで巻き込まない。
                        long bodyStart = positions.getStartPosition(cu, tree.getClassBody());
                        if (bodyStart > start) {
                            checkEnd = bodyStart;
                        }
                    }
                    if (!hasDiagnosticErrorInRange(start, checkEnd)
                            && !hasErrorArgument(path, tree.getArguments())) {
                        ResolvedCall resolved = tree.getClassBody() != null
                                ? resolveAnonymousSuperConstructor(path, tree)
                                : resolveDirectConstructor(path);
                        if (resolved != null) {
                            resolvedCalls.put(key, resolved);
                        }
                    }
                }
            }
            return super.visitNewClass(tree, unused);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
            TreePath path = getCurrentPath();
            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            if (isValidNonStubRange(start, end)) {
                SiteKey key = siteKeyOf(start, end, CallSiteId.CallKind.METHOD_REFERENCE);
                indexedSites.add(key);

                if (!hasDiagnosticErrorInRange(start, end)) {
                    TreePath qualifierPath = new TreePath(path, tree.getQualifierExpression());
                    TypeMirror qualifierMirror = trees.getTypeMirror(qualifierPath);
                    if (tree.getMode() == MemberReferenceTree.ReferenceMode.NEW) {
                        if (qualifierMirror != null && qualifierMirror.getKind() == TypeKind.ARRAY) {
                            if (!hasErrorOrBrokenHierarchy(qualifierMirror)) {
                                resolvedCalls.put(key, ResolvedCall.forArrayConstructorReference());
                            }
                        } else if (!hasErrorOrBrokenHierarchy(qualifierMirror)) {
                            Element el = trees.getElement(path);
                            if (el instanceof ExecutableElement exec && isWellTyped(exec)) {
                                ResolvedCall resolved = buildConstructorCall(exec);
                                if (resolved != null) {
                                    resolvedCalls.put(key, resolved);
                                }
                            }
                        }
                    } else if (!hasErrorOrBrokenHierarchy(qualifierMirror)) {
                        Element el = trees.getElement(path);
                        if (el instanceof ExecutableElement exec && isWellTyped(exec)) {
                            ResolvedCall resolved = buildMethodReferenceCall(qualifierMirror, exec);
                            if (resolved != null) {
                                resolvedCalls.put(key, resolved);
                            }
                        }
                    }
                }
            }
            return super.visitMemberReference(tree, unused);
        }

        private boolean hasDiagnosticErrorInRange(long start, long end) {
            if (sourceErrors.isEmpty()) {
                return false;
            }
            for (ErrorSpan span : sourceErrors) {
                if (span.start() == span.end()) {
                    if (span.start() >= start && span.start() < end) {
                        return true;
                    }
                } else if (span.start() < end && span.end() > start) {
                    return true;
                }
            }
            return false;
        }

        private boolean isValidNonStubRange(long start, long end) {
            return start >= 0 && end > start && !stubbed.isInsertedOffset(start);
        }

        private SiteKey siteKeyOf(long startOffset, long exclusiveEndOffset, CallSiteId.CallKind kind) {
            SourceLineMap.Position begin = stubbed.originalPosition(startOffset);
            SourceLineMap.Position end = stubbed.originalPosition(exclusiveEndOffset - 1);
            return new SiteKey(relPath, begin.line(), begin.column(), end.line(), end.column(), kind);
        }

        private boolean isEnumConstantInitializer(TreePath path, NewClassTree tree) {
            TreePath parentPath = path.getParentPath();
            if (parentPath == null || !(parentPath.getLeaf() instanceof VariableTree vt) || vt.getInitializer() != tree) {
                return false;
            }
            Element parentEl = trees.getElement(parentPath);
            return parentEl != null && parentEl.getKind() == ElementKind.ENUM_CONSTANT;
        }

        private static boolean isExplicitConstructorInvocation(MethodInvocationTree tree) {
            ExpressionTree select = tree.getMethodSelect();
            if (select instanceof IdentifierTree id) {
                return id.getName().contentEquals("this") || id.getName().contentEquals("super");
            }
            return select instanceof MemberSelectTree ms && ms.getIdentifier().contentEquals("super");
        }

        private ResolvedCall resolveDirectConstructor(TreePath path) {
            Element el = trees.getElement(path);
            if (!(el instanceof ExecutableElement exec) || !isWellTyped(exec)) {
                return null;
            }
            return buildConstructorCall(exec);
        }

        /**
         * 匿名クラス ({@code new Super(args) { ... }} / {@code make().new Inner(args) { ... }}) の
         * constructor 呼び出しは、匿名クラス自身の合成 constructor ではなく親型の constructor へ解決する。
         * これにより外部型を継承する匿名クラス ({@code new HashMap<>() {}}) の constructor を
         * 現行規則どおり scope 外として除外できる。
         */
        private ResolvedCall resolveAnonymousSuperConstructor(TreePath path, NewClassTree tree) {
            TreePath idPath = new TreePath(path, tree.getIdentifier());
            TypeMirror superMirror = trees.getTypeMirror(idPath);
            if (!(superMirror instanceof DeclaredType dt) || hasErrorOrBrokenHierarchy(superMirror)
                    || !(dt.asElement() instanceof TypeElement superTe)) {
                return null;
            }
            if (superTe.getKind() == ElementKind.INTERFACE) {
                return new ResolvedCall(
                        true,
                        "java.lang.Object",
                        null,
                        MethodIds.CONSTRUCTOR_TOKEN,
                        List.of(),
                        false,
                        null,
                        null,
                        null,
                        null,
                        List.of(),
                        false,
                        false);
            }
            ClassTree body = tree.getClassBody();
            TreePath bodyPath = new TreePath(path, body);
            for (Tree member : body.getMembers()) {
                if (!(member instanceof MethodTree mt) || !mt.getName().contentEquals("<init>")) {
                    continue;
                }
                BlockTree ctorBody = mt.getBody();
                if (ctorBody == null) {
                    continue;
                }
                TreePath ctorPath = new TreePath(bodyPath, mt);
                TreePath blockPath = new TreePath(ctorPath, ctorBody);
                for (StatementTree stmt : ctorBody.getStatements()) {
                    if (stmt instanceof ExpressionStatementTree exprStmt
                            && exprStmt.getExpression() instanceof MethodInvocationTree superCall
                            && isExplicitConstructorInvocation(superCall)) {
                        TreePath stmtPath = new TreePath(blockPath, exprStmt);
                        TreePath superCallPath = new TreePath(stmtPath, superCall);
                        Element superEl = trees.getElement(superCallPath);
                        if (superEl instanceof ExecutableElement superExec && isWellTyped(superExec)) {
                            return buildConstructorCall(superExec);
                        }
                    }
                }
            }
            return null;
        }

        private ResolvedCall buildConstructorCall(ExecutableElement exec) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            List<String> params = erasedParams(exec);
            if (params == null) {
                return null;
            }
            DeclarationInfo declInfo = inspectDeclaration(exec);
            String declaringBinary = elements.getBinaryName(declaringType).toString();
            Path declaringSource = declInfo.generatedStub() ? null : sourceFileOfType(declaringType);
            return new ResolvedCall(
                    true,
                    declaringBinary,
                    declaringSource,
                    MethodIds.CONSTRUCTOR_TOKEN,
                    params,
                    declInfo.generatedStub(),
                    declInfo.location(),
                    null,
                    null,
                    null,
                    List.of(),
                    false,
                    false);
        }

        private ResolvedCall buildMethodCall(TreePath callPath, MethodInvocationTree tree, ExecutableElement exec) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            boolean isStatic = exec.getModifiers().contains(Modifier.STATIC);
            ExpressionTree select = tree.getMethodSelect();
            String receiverBinary = null;
            Path receiverSource = null;
            List<String> receiverConstraints = List.of();

            if (select instanceof MemberSelectTree ms) {
                TreePath receiverPath = new TreePath(callPath, ms.getExpression());
                TypeMirror receiverMirror = trees.getTypeMirror(receiverPath);
                if (hasErrorOrBrokenHierarchy(receiverMirror)) {
                    return null;
                }
                if (!isStatic && isTypeNameReceiver(receiverPath)) {
                    // 型名経由での非 static メソッド呼び出しはコンパイルエラーであり、偽 edge を出さない。
                    return null;
                }
                if (receiverMirror != null) {
                    ReceiverInfo receiver = extractReceiverInfo(receiverMirror);
                    if (receiver.hasBrokenHierarchy()) {
                        return null;
                    }
                    receiverBinary = receiver.binaryName();
                    receiverSource = receiver.sourceFile();
                    receiverConstraints = receiver.constraints();
                }
            } else {
                ImplicitReceiver implicit = resolveImplicitReceiver(callPath, declaringType, isStatic);
                if (implicit.brokenEnclosingHierarchy()) {
                    return null;
                }
                TypeElement enclosingReceiver = implicit.receiverType();
                if (enclosingReceiver != null) {
                    if (hasErrorInHierarchy(enclosingReceiver)) {
                        return null;
                    }
                    receiverBinary = elements.getBinaryName(enclosingReceiver).toString();
                    receiverSource = sourceFileOfType(enclosingReceiver);
                    receiverConstraints = List.of(receiverBinary);
                }
            }

            List<String> params = erasedParams(exec);
            if (params == null) {
                return null;
            }
            DeclarationInfo declInfo = inspectDeclaration(exec);
            String declaringBinary = elements.getBinaryName(declaringType).toString();
            Path declaringSource = declInfo.generatedStub() ? null : sourceFileOfType(declaringType);
            return new ResolvedCall(
                    false,
                    declaringBinary,
                    declaringSource,
                    exec.getSimpleName().toString(),
                    params,
                    declInfo.generatedStub(),
                    declInfo.location(),
                    dispatchOf(exec, declaringType),
                    receiverBinary,
                    receiverSource,
                    receiverConstraints,
                    isFunctionalInterfaceSam(exec, declaringType),
                    false);
        }

        private ResolvedCall buildMethodReferenceCall(TypeMirror qualifierMirror, ExecutableElement exec) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            List<String> params = erasedParams(exec);
            if (params == null) {
                return null;
            }
            String receiverBinary = null;
            Path receiverSource = null;
            List<String> receiverConstraints = List.of();
            if (qualifierMirror != null) {
                if (hasErrorOrBrokenHierarchy(qualifierMirror)) {
                    return null;
                }
                ReceiverInfo receiver = extractReceiverInfo(qualifierMirror);
                if (receiver.hasBrokenHierarchy()) {
                    return null;
                }
                receiverBinary = receiver.binaryName();
                receiverSource = receiver.sourceFile();
                receiverConstraints = receiver.constraints();
            }
            DeclarationInfo declInfo = inspectDeclaration(exec);
            String declaringBinary = elements.getBinaryName(declaringType).toString();
            Path declaringSource = declInfo.generatedStub() ? null : sourceFileOfType(declaringType);
            return new ResolvedCall(
                    false,
                    declaringBinary,
                    declaringSource,
                    exec.getSimpleName().toString(),
                    params,
                    declInfo.generatedStub(),
                    declInfo.location(),
                    dispatchOf(exec, declaringType),
                    receiverBinary,
                    receiverSource,
                    receiverConstraints,
                    false,
                    false);
        }

        /**
         * {@code Type.instanceMethod()} のような型名レシーバかを判定する。
         * {@code Type.this} と {@code Type.super} は式なので型名レシーバではない。
         */
        private boolean isTypeNameReceiver(TreePath receiverPath) {
            Tree leaf = receiverPath.getLeaf();
            if (leaf instanceof MemberSelectTree ms) {
                String name = ms.getIdentifier().toString();
                if ("this".equals(name) || "super".equals(name) || "class".equals(name)) {
                    return false;
                }
            }
            Element el = trees.getElement(receiverPath);
            return el instanceof TypeElement;
        }

        private record ImplicitReceiver(TypeElement receiverType, boolean brokenEnclosingHierarchy) {
            static ImplicitReceiver broken() {
                return new ImplicitReceiver(null, true);
            }

            static ImplicitReceiver of(TypeElement receiverType) {
                return new ImplicitReceiver(receiverType, false);
            }
        }

        /**
         * 無修飾呼び出しの暗黙レシーバ型を囲みクラスの階層から選ぶ。
         * 呼び出し位置から選んだ型までの全ての囲みクラス (static import の場合は最外側まで全て) に
         * ついて継承階層の欠落を確認し、欠落があれば誤った外側メソッド解決を防ぐため不採用とする。
         * static メソッドでどの囲みクラスも宣言型を継承していない場合は static import 由来として
         * 宣言型自身を返す (外部 static import を囲みクラスへ誤って引き上げないため)。
         */
        private ImplicitReceiver resolveImplicitReceiver(
                TreePath callPath, TypeElement declaringType, boolean isStatic) {
            TypeMirror declaringErased = types.erasure(declaringType.asType());
            TypeElement firstEnclosing = null;
            for (TreePath p = callPath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (hasErrorInHierarchy(te)) {
                            return ImplicitReceiver.broken();
                        }
                        if (firstEnclosing == null) {
                            firstEnclosing = te;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), declaringErased)) {
                            return ImplicitReceiver.of(te);
                        }
                    }
                }
            }
            return ImplicitReceiver.of(isStatic ? declaringType : firstEnclosing);
        }

        private record ReceiverInfo(
                String binaryName, Path sourceFile, List<String> constraints, boolean hasBrokenHierarchy) {
        }

        private ReceiverInfo extractReceiverInfo(TypeMirror mirror) {
            LinkedHashSet<String> constraints = new LinkedHashSet<>();
            collectReceiverConstraints(mirror, constraints, new HashSet<>());
            TypeMirror erased = types.erasure(mirror);
            String binaryName = null;
            Path sourceFile = null;
            boolean broken = false;
            if (erased instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                binaryName = elements.getBinaryName(te).toString();
                sourceFile = sourceFileOfType(te);
                broken = hasErrorInHierarchy(te);
            }
            return new ReceiverInfo(binaryName, sourceFile, List.copyOf(constraints), broken);
        }

        private void collectReceiverConstraints(TypeMirror mirror, Set<String> out, Set<TypeVariable> visiting) {
            if (mirror instanceof TypeVariable tv) {
                if (!visiting.add(tv)) {
                    return;
                }
                collectReceiverConstraints(tv.getUpperBound(), out, visiting);
                visiting.remove(tv);
                return;
            }
            if (mirror instanceof IntersectionType intersection) {
                for (TypeMirror bound : intersection.getBounds()) {
                    collectReceiverConstraints(bound, out, visiting);
                }
                return;
            }
            if (mirror instanceof WildcardType wildcard && wildcard.getExtendsBound() != null) {
                collectReceiverConstraints(wildcard.getExtendsBound(), out, visiting);
                return;
            }
            TypeMirror erased = types.erasure(mirror);
            if (erased instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                out.add(elements.getBinaryName(te).toString());
            }
        }

        private record DeclarationInfo(boolean generatedStub, DeclarationLocation location) {
        }

        private DeclarationInfo inspectDeclaration(ExecutableElement exec) {
            TreePath declPath = trees.getPath(exec);
            if (declPath == null) {
                return new DeclarationInfo(false, null);
            }
            CompilationUnitTree declCu = declPath.getCompilationUnit();
            Tree declLeaf = declPath.getLeaf();
            long declStart = positions.getStartPosition(declCu, declLeaf);
            if (declStart == Diagnostic.NOPOS || declStart < 0) {
                return new DeclarationInfo(false, null);
            }
            Path declRealPath = normalizeReal(Path.of(declCu.getSourceFile().toUri()));
            GeneratedMemberStubber.StubbedSource declStubbed = stubbedByPath.get(declRealPath);
            if (declStubbed == null) {
                return new DeclarationInfo(false, null);
            }
            if (declStubbed.isInsertedOffset(declStart)) {
                return new DeclarationInfo(true, null);
            }
            if (!(declLeaf instanceof MethodTree)) {
                return new DeclarationInfo(false, null);
            }
            if (!declRealPath.startsWith(workspaceRoot)) {
                return new DeclarationInfo(false, null);
            }
            SourceLineMap.Position pos = declStubbed.originalPosition(declStart);
            String declRel = RelativePaths.toRecordPath(workspaceRoot.relativize(declRealPath).toString());
            return new DeclarationInfo(false, new DeclarationLocation(declRel, pos.line(), pos.column()));
        }

        /**
         * 型宣言が実ソース (注入スタブではない) にある場合、そのファイルの正規化済みパスを返す。
         * 生成されたネストクラス (Lombok の Builder 等) や外部 jar / JDK の型には {@code null} を返す。
         */
        private Path sourceFileOfType(TypeElement typeElement) {
            TreePath typePath = trees.getPath(typeElement);
            if (typePath == null) {
                return null;
            }
            CompilationUnitTree typeCu = typePath.getCompilationUnit();
            long typeStart = positions.getStartPosition(typeCu, typePath.getLeaf());
            Path typeRealPath = normalizeReal(Path.of(typeCu.getSourceFile().toUri()));
            GeneratedMemberStubber.StubbedSource typeStubbed = stubbedByPath.get(typeRealPath);
            if (typeStubbed != null && typeStart >= 0 && typeStubbed.isInsertedOffset(typeStart)) {
                return null;
            }
            return typeRealPath;
        }

        private boolean isWellTyped(ExecutableElement exec) {
            if (exec.asType() == null || hasErrorOrBrokenHierarchy(exec.asType())) {
                return false;
            }
            Element enclosing = exec.getEnclosingElement();
            if (!(enclosing instanceof TypeElement te)
                    || te.asType() == null
                    || hasErrorOrBrokenHierarchy(te.asType())) {
                return false;
            }
            // 推移的な継承先クラスが classpath から欠けている型や不完全スタブ型は採用しない。
            return !hasErrorInHierarchy(te);
        }

        private boolean hasErrorArgument(TreePath callPath, List<? extends ExpressionTree> arguments) {
            for (ExpressionTree arg : arguments) {
                TreePath argPath = new TreePath(callPath, arg);
                if (hasErrorOrBrokenHierarchy(trees.getTypeMirror(argPath))) {
                    return true;
                }
                if (containsErrorSubexpression(argPath)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 引数式 (lambda 本体や method reference の qualifier 等を含む) の内部に、
         * エラー型・継承元欠落型・不完全スタブ型を持つ部分式があるかを調べる。
         *
         * <p>javac はエラー型から連鎖する 2 つ目以降の診断を省くことがあり、lambda 式自体の型は
         * 推測した関数型インタフェースになるため、部分式の型を直接確認する必要がある。
         * 匿名クラスの本体 ({@link ClassTree}) は外側呼び出しの overload 選択に影響しないため降りない。
         */
        private boolean containsErrorSubexpression(TreePath rootPath) {
            Boolean found = new TreePathScanner<Boolean, Void>() {
                @Override
                public Boolean reduce(Boolean r1, Boolean r2) {
                    return Boolean.TRUE.equals(r1) || Boolean.TRUE.equals(r2);
                }

                @Override
                public Boolean scan(Tree tree, Void unused) {
                    if (tree == null || tree instanceof ClassTree) {
                        return Boolean.FALSE;
                    }
                    TreePath current = new TreePath(getCurrentPath(), tree);
                    if (tree instanceof ExpressionTree) {
                        TypeMirror tm = trees.getTypeMirror(current);
                        if (hasErrorOrBrokenHierarchy(tm)) {
                            return Boolean.TRUE;
                        }
                    }
                    return super.scan(tree, unused);
                }
            }.scan(rootPath, null);
            return Boolean.TRUE.equals(found);
        }

        /**
         * {@code mirror} 自身または内部に含まれる型 (配列要素・型引数・ワイルドカード境界・型変数境界・
         * 交差型・囲み型・実行可能型の引数/戻り値) に {@link TypeKind#ERROR}、継承元欠落、
         * または不完全スタブ型が含まれるかを再帰的に調べる。
         */
        private boolean hasErrorOrBrokenHierarchy(TypeMirror mirror) {
            return mirror != null && hasErrorOrBrokenHierarchy(mirror, new HashSet<>(), new HashSet<>());
        }

        private boolean hasErrorOrBrokenHierarchy(
                TypeMirror mirror, Set<TypeMirror> visitingMirrors, Set<Element> visitingTypeVars) {
            if (mirror == null || !visitingMirrors.add(mirror)) {
                return false;
            }
            if (mirror.getKind() == TypeKind.ERROR) {
                return true;
            }
            if (mirror instanceof DeclaredType declared) {
                if (declared.asElement() instanceof TypeElement te && hasErrorInHierarchy(te)) {
                    return true;
                }
                TypeMirror enclosing = declared.getEnclosingType();
                if (enclosing != null && enclosing.getKind() != TypeKind.NONE
                        && hasErrorOrBrokenHierarchy(enclosing, visitingMirrors, visitingTypeVars)) {
                    return true;
                }
                for (TypeMirror arg : declared.getTypeArguments()) {
                    if (hasErrorOrBrokenHierarchy(arg, visitingMirrors, visitingTypeVars)) {
                        return true;
                    }
                }
                return false;
            }
            if (mirror instanceof ArrayType array) {
                return hasErrorOrBrokenHierarchy(array.getComponentType(), visitingMirrors, visitingTypeVars);
            }
            if (mirror instanceof WildcardType wildcard) {
                return hasErrorOrBrokenHierarchy(wildcard.getExtendsBound(), visitingMirrors, visitingTypeVars)
                        || hasErrorOrBrokenHierarchy(wildcard.getSuperBound(), visitingMirrors, visitingTypeVars);
            }
            if (mirror instanceof TypeVariable tv) {
                Element tvEl = tv.asElement();
                if (tvEl != null && !visitingTypeVars.add(tvEl)) {
                    return false;
                }
                try {
                    return hasErrorOrBrokenHierarchy(tv.getUpperBound(), visitingMirrors, visitingTypeVars)
                            || hasErrorOrBrokenHierarchy(tv.getLowerBound(), visitingMirrors, visitingTypeVars);
                } finally {
                    if (tvEl != null) {
                        visitingTypeVars.remove(tvEl);
                    }
                }
            }
            if (mirror instanceof IntersectionType intersection) {
                for (TypeMirror bound : intersection.getBounds()) {
                    if (hasErrorOrBrokenHierarchy(bound, visitingMirrors, visitingTypeVars)) {
                        return true;
                    }
                }
                return false;
            }
            if (mirror instanceof ExecutableType execType) {
                if (hasErrorOrBrokenHierarchy(execType.getReturnType(), visitingMirrors, visitingTypeVars)) {
                    return true;
                }
                for (TypeMirror param : execType.getParameterTypes()) {
                    if (hasErrorOrBrokenHierarchy(param, visitingMirrors, visitingTypeVars)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean hasErrorInHierarchy(TypeElement typeElement) {
            Boolean cached = brokenHierarchyCache.get(typeElement);
            if (cached != null) {
                return cached;
            }
            boolean broken = hasErrorInHierarchy(typeElement, new HashSet<>());
            brokenHierarchyCache.put(typeElement, broken);
            return broken;
        }

        private boolean hasErrorInHierarchy(TypeElement typeElement, Set<TypeElement> visiting) {
            if (!visiting.add(typeElement)) {
                return false;
            }
            if (!incompleteStubTypes.isEmpty()) {
                String binaryName = elements.getBinaryName(typeElement).toString();
                if (incompleteStubTypes.contains(binaryName)) {
                    return true;
                }
            }
            TypeMirror superMirror = typeElement.getSuperclass();
            if (superMirror != null && superMirror.getKind() != TypeKind.NONE) {
                if (superMirror.getKind() == TypeKind.ERROR) {
                    return true;
                }
                if (superMirror instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superTe
                        && hasErrorInHierarchy(superTe, visiting)) {
                    return true;
                }
            }
            for (TypeMirror iface : typeElement.getInterfaces()) {
                if (iface.getKind() == TypeKind.ERROR) {
                    return true;
                }
                if (iface instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ifaceTe
                        && hasErrorInHierarchy(ifaceTe, visiting)) {
                    return true;
                }
            }
            return false;
        }

        private List<String> erasedParams(ExecutableElement exec) {
            List<String> result = new ArrayList<>(exec.getParameters().size());
            for (VariableElement param : exec.getParameters()) {
                TypeMirror paramType = param.asType();
                if (paramType == null || paramType.getKind() == TypeKind.ERROR) {
                    return null;
                }
                String erased = formatErased(types.erasure(paramType));
                if (erased == null) {
                    return null;
                }
                result.add(erased);
            }
            return List.copyOf(result);
        }

        private String formatErased(TypeMirror mirror) {
            if (mirror.getKind() == TypeKind.ERROR) {
                return null;
            }
            if (mirror instanceof ArrayType array) {
                String component = formatErased(array.getComponentType());
                return component == null ? null : component + "[]";
            }
            if (mirror instanceof DeclaredType declared && declared.asElement() instanceof TypeElement te) {
                return elements.getBinaryName(te).toString();
            }
            if (mirror.getKind().isPrimitive()) {
                return mirror.getKind().name().toLowerCase();
            }
            if (mirror.getKind() == TypeKind.VOID) {
                return "void";
            }
            return null;
        }

        private static String dispatchOf(ExecutableElement exec, TypeElement declaringType) {
            if (exec.getModifiers().contains(Modifier.STATIC)) {
                return "static";
            }
            if (declaringType.getKind() == ElementKind.INTERFACE) {
                return "interface";
            }
            if (exec.getModifiers().contains(Modifier.ABSTRACT)) {
                return "abstract";
            }
            return "virtual";
        }

        /**
         * {@code CallableInvocationEdgeEmitter.isFunctionalInterfaceSam} と同じ規則で
         * 呼び出し先が functional interface の SAM かを判定する。
         */
        private boolean isFunctionalInterfaceSam(ExecutableElement exec, TypeElement declaringType) {
            if (declaringType.getKind() != ElementKind.INTERFACE
                    || !exec.getModifiers().contains(Modifier.ABSTRACT)
                    || redeclaresObjectMethod(exec)) {
                return false;
            }
            long abstractCount = declaringType.getEnclosedElements().stream()
                    .filter(ExecutableElement.class::isInstance)
                    .map(ExecutableElement.class::cast)
                    .filter(m -> m.getKind() == ElementKind.METHOD)
                    .filter(m -> m.getModifiers().contains(Modifier.ABSTRACT))
                    .filter(m -> !redeclaresObjectMethod(m))
                    .count();
            return abstractCount == 1;
        }

        private boolean redeclaresObjectMethod(ExecutableElement exec) {
            String name = exec.getSimpleName().toString();
            return switch (name) {
                case "hashCode", "toString" -> exec.getParameters().isEmpty();
                case "equals" -> {
                    if (exec.getParameters().size() != 1) {
                        yield false;
                    }
                    String paramType = formatErased(types.erasure(exec.getParameters().get(0).asType()));
                    yield "java.lang.Object".equals(paramType);
                }
                default -> false;
            };
        }
    }
}
