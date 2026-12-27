package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;

import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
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

    /**
     * 呼び出し先の選択に影響しない javac ERROR 診断コード。
     * checked 例外の未処理 ({@code @SneakyThrows} 等) のみを無条件除外する。
     */
    private static final String ERROR_CODE_UNREPORTED_EXCEPTION =
            "compiler.err.unreported.exception.need.to.catch.or.throw";

    /**
     * 抽象メソッド未実装の javac ERROR 診断コード。
     * クラス内の無関係な呼び出しは除外しつつ、該当クラス (および下位型) 上の未実装抽象メソッド名と同じ
     * 呼び出しだけを選択不可として記録する。
     */
    private static final String ERROR_CODE_DOES_NOT_OVERRIDE_ABSTRACT =
            "compiler.err.does.not.override.abstract";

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
            Map<Path, List<Long>> unimplementedAbstractStartsByFile = new HashMap<>();
            DiagnosticListener<JavaFileObject> errorCollector = diagnostic -> {
                if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                    return;
                }
                String code = diagnostic.getCode();
                if (ERROR_CODE_UNREPORTED_EXCEPTION.equals(code)) {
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
                Path file = normalizeReal(Path.of(src.toUri()));
                if (ERROR_CODE_DOES_NOT_OVERRIDE_ABSTRACT.equals(code)) {
                    unimplementedAbstractStartsByFile
                            .computeIfAbsent(file, ignored -> new ArrayList<>())
                            .add(errStart);
                    return;
                }
                long errEnd = diagnostic.getEndPosition();
                if (errEnd == Diagnostic.NOPOS || errEnd < errStart) {
                    errEnd = errStart;
                }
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

                Map<String, List<GeneratedMemberStubber.UnresolvableMember>> unresolvableMembersByOwner =
                        new HashMap<>();
                Map<String, Set<String>> unresolvableFieldsByOwner = new HashMap<>();
                for (GeneratedMemberStubber.StubbedSource stubbedSource : stubbedByPath.values()) {
                    for (GeneratedMemberStubber.UnresolvableMember m : stubbedSource.unresolvableMembers()) {
                        unresolvableMembersByOwner
                                .computeIfAbsent(m.ownerBinaryName(), ignored -> new ArrayList<>())
                                .add(m);
                    }
                    for (GeneratedMemberStubber.UnresolvableField f : stubbedSource.unresolvableFields()) {
                        unresolvableFieldsByOwner
                                .computeIfAbsent(f.ownerBinaryName(), ignored -> new HashSet<>())
                                .add(f.fieldName());
                    }
                }
                // must-E: analyze() 後に全ソース型 (class/interface/enum/record/annotation) の非スタブ宣言と
                // projectOutputs の .class を erasure binary name で突き合わせ、競合する古い .class 宣言を記録する。
                recordPostAnalyzeStaleMembers(
                        units, stubber, stubbedByPath, trees, positions, elements, types, unresolvableMembersByOwner);
                // must-F: does.not.override.abstract が付いたクラスを特定し、未実装のまま残る全抽象メソッド名を記録する。
                recordUnimplementedAbstractMethods(
                        units, unimplementedAbstractStartsByFile, trees, positions, elements, unresolvableMembersByOwner);

                for (CompilationUnitTree cu : units) {
                    Path cuRealPath = normalizeReal(Path.of(cu.getSourceFile().toUri()));
                    GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(cuRealPath);
                    if (stubbed == null) {
                        continue;
                    }
                    List<ErrorSpan> sourceErrors = errorSpansByFile.getOrDefault(cuRealPath, List.of());
                    String relPath = RelativePaths.toRecordPath(realWorkspaceRoot.relativize(cuRealPath).toString());
                    new CallSiteScanner(
                            cu,
                            relPath,
                            realWorkspaceRoot,
                            stubbed,
                            stubbedByPath,
                            sourceErrors,
                            unresolvableMembersByOwner,
                            unresolvableFieldsByOwner,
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

    private record ErasedMethodSig(String name, List<String> paramBinaryNames) {
    }

    private record SourceMethodArity(String name, int arity, boolean varargs) {
    }

    /**
     * {@code task.analyze()} 後に全ソース型 (class / interface / enum / record / annotation、
     * 依存 {@code -sourcepath} 経由の型も含む) の非スタブ宣言と {@code projectOutputs} の {@code .class} を
     * erasure 済み JVM binary name で比較し、ソースと競合する {@code .class} 専用宣言を
     * {@code unresolvableMembersByOwner} へ記録する。
     */
    private static void recordPostAnalyzeStaleMembers(
            List<CompilationUnitTree> units,
            GeneratedMemberStubber stubber,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Types types,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out) {
        Set<TypeElement> checkedTypes = new HashSet<>();
        for (CompilationUnitTree cu : units) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree ct, Void unused) {
                    if (!ct.getSimpleName().isEmpty()) {
                        Element el = trees.getElement(getCurrentPath());
                        if (el instanceof TypeElement te) {
                            checkTypeAgainstClassFile(
                                    te, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes, out);
                        }
                    }
                    return super.visitClass(ct, unused);
                }
            }.scan(cu, null);
        }
        // -sourcepath から遅延ロードされた依存ファイル上のトップレベル型と入れ子型も漏れなく検査する。
        // 反復中に elements.getTypeElement が新たな依存ファイルを遅延ロードして stubbedByPath を更新し得るため、
        // スナップショットから未処理要素を取り出す worklist で回す。
        Set<Path> processedStubPaths = new HashSet<>();
        while (true) {
            List<GeneratedMemberStubber.StubbedSource> pending = new ArrayList<>();
            for (Map.Entry<Path, GeneratedMemberStubber.StubbedSource> entry : stubbedByPath.entrySet()) {
                if (processedStubPaths.add(entry.getKey())) {
                    pending.add(entry.getValue());
                }
            }
            if (pending.isEmpty()) {
                break;
            }
            for (GeneratedMemberStubber.StubbedSource stubbed : pending) {
                for (String topLevelName : stubbed.topLevelTypeNames()) {
                    TypeElement te = elements.getTypeElement(topLevelName);
                    if (te != null) {
                        checkTypeAndNestedAgainstClassFile(
                                te, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes, out);
                    }
                }
            }
        }
    }

    private static void checkTypeAndNestedAgainstClassFile(
            TypeElement te,
            GeneratedMemberStubber stubber,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Types types,
            Set<TypeElement> checkedTypes,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out) {
        checkTypeAgainstClassFile(te, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes, out);
        for (Element enclosed : te.getEnclosedElements()) {
            if (enclosed instanceof TypeElement nested) {
                checkTypeAndNestedAgainstClassFile(
                        nested, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes, out);
            }
        }
    }

    private static void checkTypeAgainstClassFile(
            TypeElement te,
            GeneratedMemberStubber stubber,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Types types,
            Set<TypeElement> checkedTypes,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out) {
        if (!checkedTypes.add(te)) {
            return;
        }
        if (isInsertedDeclaration(te, stubbedByPath, trees, positions)) {
            return;
        }
        ElementKind kind = te.getKind();
        boolean isInterface = kind == ElementKind.INTERFACE || kind == ElementKind.ANNOTATION_TYPE;
        boolean isEnum = kind == ElementKind.ENUM;
        boolean isRecord = kind == ElementKind.RECORD;
        Set<String> recordComponents = new HashSet<>();
        if (isRecord) {
            for (var comp : te.getRecordComponents()) {
                recordComponents.add(comp.getSimpleName().toString());
            }
        }
        String binaryName = elements.getBinaryName(te).toString();
        List<GeneratedMemberStubber.ClassMethodSignature> classMethods = stubber.readEligibleClassMethods(
                binaryName, isInterface, isEnum, isRecord, recordComponents, recordComponents.size());
        if (classMethods.isEmpty()) {
            return;
        }

        Set<ErasedMethodSig> sourceSigs = new HashSet<>();
        List<SourceMethodArity> sourceArities = new ArrayList<>();
        for (Element enclosed : te.getEnclosedElements()) {
            if (!(enclosed instanceof ExecutableElement exec)) {
                continue;
            }
            if (exec.getKind() != ElementKind.METHOD && exec.getKind() != ElementKind.CONSTRUCTOR) {
                continue;
            }
            if (isInsertedDeclaration(exec, stubbedByPath, trees, positions)) {
                continue;
            }
            String name = exec.getKind() == ElementKind.CONSTRUCTOR
                    ? MethodIds.CONSTRUCTOR_TOKEN
                    : exec.getSimpleName().toString();
            List<String> erasedParams = erasedParamsStatic(exec, elements, types);
            int arity = exec.getParameters().size();
            boolean varargs = exec.isVarArgs();
            sourceArities.add(new SourceMethodArity(name, arity, varargs));
            if (erasedParams == null) {
                // ソース側の引数型が未解決で完全名を確定できないときは安全側で不採用として記録する。
                out.computeIfAbsent(binaryName, ignored -> new ArrayList<>())
                        .add(new GeneratedMemberStubber.UnresolvableMember(binaryName, name, arity, varargs));
            } else {
                sourceSigs.add(new ErasedMethodSig(name, erasedParams));
            }
        }

        if (sourceArities.isEmpty()) {
            return;
        }
        for (GeneratedMemberStubber.ClassMethodSignature cm : classMethods) {
            if (sourceSigs.contains(new ErasedMethodSig(cm.name(), cm.erasedParamBinaryNames()))) {
                continue;
            }
            int cmArity = cm.erasedParamBinaryNames().size();
            boolean conflicts = false;
            for (SourceMethodArity src : sourceArities) {
                if (src.name().equals(cm.name())
                        && GeneratedMemberStubber.aritiesOverlap(src.arity(), src.varargs(), cmArity, cm.varargs())) {
                    conflicts = true;
                    break;
                }
            }
            if (conflicts) {
                out.computeIfAbsent(binaryName, ignored -> new ArrayList<>())
                        .add(new GeneratedMemberStubber.UnresolvableMember(
                                binaryName, cm.name(), cmArity, cm.varargs()));
            }
        }
    }

    private static boolean isInsertedDeclaration(
            Element el,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions) {
        TreePath declPath = trees.getPath(el);
        if (declPath == null) {
            return false;
        }
        CompilationUnitTree declCu = declPath.getCompilationUnit();
        long start = positions.getStartPosition(declCu, declPath.getLeaf());
        if (start == Diagnostic.NOPOS || start < 0) {
            return false;
        }
        Path realPath = normalizeReal(Path.of(declCu.getSourceFile().toUri()));
        GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(realPath);
        return stubbed != null && stubbed.isInsertedOffset(start);
    }

    private static List<String> erasedParamsStatic(ExecutableElement exec, Elements elements, Types types) {
        List<String> result = new ArrayList<>(exec.getParameters().size());
        for (VariableElement param : exec.getParameters()) {
            TypeMirror paramType = param.asType();
            if (paramType == null || paramType.getKind() == TypeKind.ERROR) {
                return null;
            }
            String erased = formatErasedStatic(types.erasure(paramType), elements);
            if (erased == null) {
                return null;
            }
            result.add(erased);
        }
        return List.copyOf(result);
    }

    private static String formatErasedStatic(TypeMirror mirror, Elements elements) {
        if (mirror.getKind() == TypeKind.ERROR) {
            return null;
        }
        if (mirror instanceof ArrayType array) {
            String component = formatErasedStatic(array.getComponentType(), elements);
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

    /**
     * {@code compiler.err.does.not.override.abstract} が付いたクラスを特定し、そのクラス上で未実装のまま
     * 残っている全ての抽象メソッド名を {@code unresolvableMembersByOwner} へ登録する。
     * これによりクラス内の無関係な呼び出しは採用しつつ、未実装抽象メソッドと同名の呼び出し (継承先・
     * method reference を含む) だけを不採用にする。
     */
    private static void recordUnimplementedAbstractMethods(
            List<CompilationUnitTree> units,
            Map<Path, List<Long>> unimplementedAbstractStartsByFile,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out) {
        if (unimplementedAbstractStartsByFile.isEmpty()) {
            return;
        }
        for (CompilationUnitTree cu : units) {
            Path cuRealPath = normalizeReal(Path.of(cu.getSourceFile().toUri()));
            List<Long> errStarts = unimplementedAbstractStartsByFile.get(cuRealPath);
            if (errStarts == null || errStarts.isEmpty()) {
                continue;
            }
            List<TypeElement> matchedClasses = new ArrayList<>();
            Map<Long, TypeElement> innermostByOffset = new HashMap<>();
            Map<Long, Long> innermostSpanByOffset = new HashMap<>();
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree ct, Void unused) {
                    long start = positions.getStartPosition(cu, ct);
                    long end = positions.getEndPosition(cu, ct);
                    if (start >= 0 && end > start) {
                        Element el = trees.getElement(getCurrentPath());
                        if (el instanceof TypeElement te) {
                            long span = end - start;
                            for (long errStart : errStarts) {
                                if (errStart >= start && errStart < end) {
                                    Long prevSpan = innermostSpanByOffset.get(errStart);
                                    if (prevSpan == null || span < prevSpan) {
                                        innermostSpanByOffset.put(errStart, span);
                                        innermostByOffset.put(errStart, te);
                                    }
                                }
                            }
                        }
                    }
                    return super.visitClass(ct, unused);
                }
            }.scan(cu, null);
            matchedClasses.addAll(new LinkedHashSet<>(innermostByOffset.values()));
            for (TypeElement te : matchedClasses) {
                String ownerBinary = elements.getBinaryName(te).toString();
                Set<String> unimplNames = new LinkedHashSet<>();
                for (Element member : elements.getAllMembers(te)) {
                    if (member instanceof ExecutableElement m
                            && m.getKind() == ElementKind.METHOD
                            && m.getModifiers().contains(Modifier.ABSTRACT)) {
                        unimplNames.add(m.getSimpleName().toString());
                    }
                }
                List<GeneratedMemberStubber.UnresolvableMember> bucket =
                        out.computeIfAbsent(ownerBinary, ignored -> new ArrayList<>());
                for (String methodName : unimplNames) {
                    // 引数数 0 の可変長扱いとして、任意の引数数の同名呼び出しにマッチさせる。
                    bucket.add(new GeneratedMemberStubber.UnresolvableMember(ownerBinary, methodName, 0, true));
                }
            }
        }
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
        private final Map<String, List<GeneratedMemberStubber.UnresolvableMember>> unresolvableMembersByOwner;
        private final Map<String, Set<String>> unresolvableFieldsByOwner;
        private final Trees trees;
        private final SourcePositions positions;
        private final Elements elements;
        private final Types types;
        private final Set<SiteKey> indexedSites;
        private final Map<SiteKey, ResolvedCall> resolvedCalls;
        private final Map<TypeElement, Boolean> brokenHierarchyCache = new HashMap<>();
        private final Set<Tree> evaluatedCalls = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Tree> rejectedCalls = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<MemberReferenceTree> forcedRejectedMemberRefs =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<Element> untrustedVariables = new HashSet<>();
        private final Map<Tree, Boolean> exprTrustCache = new IdentityHashMap<>();

        /** 引数の中から見つかった「外側の判定後に走査すべき推論対象」 (型省略 lambda 引数と method reference)。 */
        private record InferredArgTargets(
                List<Element> inferredLambdaParams, List<MemberReferenceTree> memberReferences) {
            boolean isEmpty() {
                return inferredLambdaParams.isEmpty() && memberReferences.isEmpty();
            }
        }

        private record DeferredArgument(ExpressionTree arg, InferredArgTargets targets) {
        }

        private record ExprTrustResult(boolean untrusted, boolean uncacheable) {
        }

        CallSiteScanner(
                CompilationUnitTree cu,
                String relPath,
                Path workspaceRoot,
                GeneratedMemberStubber.StubbedSource stubbed,
                Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
                List<ErrorSpan> sourceErrors,
                Map<String, List<GeneratedMemberStubber.UnresolvableMember>> unresolvableMembersByOwner,
                Map<String, Set<String>> unresolvableFieldsByOwner,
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
            this.unresolvableMembersByOwner = unresolvableMembersByOwner;
            this.unresolvableFieldsByOwner = unresolvableFieldsByOwner;
            this.trees = trees;
            this.positions = positions;
            this.elements = elements;
            this.types = types;
            this.indexedSites = indexedSites;
            this.resolvedCalls = resolvedCalls;
        }

        @Override
        public Void visitVariable(VariableTree tree, Void unused) {
            TreePath path = getCurrentPath();
            Void r = super.visitVariable(tree, unused);
            if (tree.getInitializer() != null && isInferredVariableType(tree)) {
                TreePath initPath = new TreePath(path, tree.getInitializer());
                if (isUntrustedExpression(initPath)) {
                    Element varEl = trees.getElement(path);
                    if (varEl != null) {
                        untrustedVariables.add(varEl);
                    }
                }
            }
            return r;
        }

        @Override
        public Void visitEnhancedForLoop(EnhancedForLoopTree tree, Void unused) {
            TreePath path = getCurrentPath();
            scan(tree.getExpression(), unused);
            if (isInferredVariableType(tree.getVariable())) {
                TreePath exprPath = new TreePath(path, tree.getExpression());
                if (isUntrustedExpression(exprPath)) {
                    Element varEl = trees.getElement(new TreePath(path, tree.getVariable()));
                    if (varEl != null) {
                        untrustedVariables.add(varEl);
                    }
                }
            }
            scan(tree.getVariable(), unused);
            scan(tree.getStatement(), unused);
            return null;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
            TreePath path = getCurrentPath();
            // レシーバと、型省略 lambda / method reference を含まない引数を先に走査する。
            scan(tree.getTypeArguments(), unused);
            scan(tree.getMethodSelect(), unused);
            List<DeferredArgument> deferredArgs = new ArrayList<>();
            for (ExpressionTree arg : tree.getArguments()) {
                InferredArgTargets targets = collectInferredArgTargets(new TreePath(path, arg));
                if (!targets.isEmpty()) {
                    deferredArgs.add(new DeferredArgument(arg, targets));
                } else {
                    scan(arg, unused);
                }
            }

            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            boolean accepted = false;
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
                        && !hasUntrustedArgument(path, tree.getArguments())) {
                    ResolvedCall resolved = explicitCtor
                            ? buildConstructorCall(exec, tree.getArguments().size(), false)
                            : buildMethodCall(path, tree, exec);
                    if (resolved != null) {
                        resolvedCalls.put(key, resolved);
                        accepted = true;
                    }
                }
                evaluatedCalls.add(tree);
                if (!accepted) {
                    rejectedCalls.add(tree);
                    rejectDeferredTargets(deferredArgs);
                }
            }

            for (DeferredArgument deferred : deferredArgs) {
                scan(deferred.arg(), unused);
            }
            return null;
        }

        @Override
        public Void visitNewClass(NewClassTree tree, Void unused) {
            TreePath path = getCurrentPath();
            scan(tree.getEnclosingExpression(), unused);
            scan(tree.getTypeArguments(), unused);
            scan(tree.getIdentifier(), unused);
            List<DeferredArgument> deferredArgs = new ArrayList<>();
            for (ExpressionTree arg : tree.getArguments()) {
                InferredArgTargets targets = collectInferredArgTargets(new TreePath(path, arg));
                if (!targets.isEmpty()) {
                    deferredArgs.add(new DeferredArgument(arg, targets));
                } else {
                    scan(arg, unused);
                }
            }

            boolean enumConst = isEnumConstantInitializer(path, tree);
            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            boolean accepted = false;
            if (isValidNonStubRange(start, end)) {
                SiteKey key = enumConst ? null : siteKeyOf(start, end, CallSiteId.CallKind.OBJECT_CREATION);
                if (key != null) {
                    indexedSites.add(key);
                }

                long checkEnd = end;
                if (tree.getClassBody() != null) {
                    // 匿名クラス本体の無関係なメソッド内エラーで親 constructor 呼び出しまで巻き込まない。
                    long bodyStart = positions.getStartPosition(cu, tree.getClassBody());
                    if (bodyStart > start) {
                        checkEnd = bodyStart;
                    }
                }
                boolean enclosingUntrusted = tree.getEnclosingExpression() != null
                        && isUntrustedExpression(new TreePath(path, tree.getEnclosingExpression()));
                boolean unqualifiedTypeUntrusted = !enumConst
                        && tree.getEnclosingExpression() == null
                        && tree.getIdentifier() != null
                        && isUntrustedExpression(new TreePath(path, tree.getIdentifier()));
                if (!enclosingUntrusted
                        && !unqualifiedTypeUntrusted
                        && !hasDiagnosticErrorInRange(start, checkEnd)
                        && !hasUntrustedArgument(path, tree.getArguments())) {
                    ResolvedCall resolved = tree.getClassBody() != null
                            ? resolveAnonymousSuperConstructor(path, tree)
                            : resolveDirectConstructor(path, tree.getArguments().size());
                    if (resolved != null) {
                        if (key != null) {
                            resolvedCalls.put(key, resolved);
                        }
                        accepted = true;
                    }
                }
                evaluatedCalls.add(tree);
                if (!accepted) {
                    rejectedCalls.add(tree);
                    rejectDeferredTargets(deferredArgs);
                }
            }

            for (DeferredArgument deferred : deferredArgs) {
                scan(deferred.arg(), unused);
            }
            scan(tree.getClassBody(), unused);
            return null;
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
            TreePath path = getCurrentPath();
            scan(tree.getQualifierExpression(), unused);
            scan(tree.getTypeArguments(), unused);

            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            boolean accepted = false;
            if (isValidNonStubRange(start, end)) {
                SiteKey key = siteKeyOf(start, end, CallSiteId.CallKind.METHOD_REFERENCE);
                indexedSites.add(key);

                TreePath qualifierPath = new TreePath(path, tree.getQualifierExpression());
                if (!forcedRejectedMemberRefs.contains(tree)
                        && !hasDiagnosticErrorInRange(start, end)
                        && !isUntrustedExpression(qualifierPath)) {
                    TypeMirror qualifierMirror = trees.getTypeMirror(qualifierPath);
                    if (tree.getMode() == MemberReferenceTree.ReferenceMode.NEW) {
                        if (qualifierMirror != null && qualifierMirror.getKind() == TypeKind.ARRAY) {
                            if (!hasErrorOrBrokenHierarchy(qualifierMirror)) {
                                resolvedCalls.put(key, ResolvedCall.forArrayConstructorReference());
                                accepted = true;
                            }
                        } else if (!hasErrorOrBrokenHierarchy(qualifierMirror)) {
                            Element el = trees.getElement(path);
                            if (el instanceof ExecutableElement exec && isWellTyped(exec)) {
                                ResolvedCall resolved = buildConstructorCall(
                                        exec, exec.getParameters().size(), exec.isVarArgs());
                                if (resolved != null) {
                                    resolvedCalls.put(key, resolved);
                                    accepted = true;
                                }
                            }
                        }
                    } else if (!hasErrorOrBrokenHierarchy(qualifierMirror)) {
                        Element el = trees.getElement(path);
                        if (el instanceof ExecutableElement exec && isWellTyped(exec)) {
                            ResolvedCall resolved = buildMethodReferenceCall(qualifierMirror, exec);
                            if (resolved != null) {
                                resolvedCalls.put(key, resolved);
                                accepted = true;
                            }
                        }
                    }
                }
                evaluatedCalls.add(tree);
                if (!accepted) {
                    rejectedCalls.add(tree);
                }
            }
            return null;
        }

        /** {@code var} 変数・拡張 for の {@code var}・型省略 lambda 引数など、ソース上で型が推論されているか。 */
        private boolean isInferredVariableType(VariableTree vt) {
            Tree typeTree = vt.getType();
            return typeTree == null || positions.getEndPosition(cu, typeTree) == Diagnostic.NOPOS;
        }

        /**
         * 引数の中のどこかに含まれる「型を省略した lambda 引数」と「method reference」を 1 つの共通走査で集める。
         * {@link ClassTree} の中には降りない。「走査を後に回すか」と「外側不採用時に信用しないと記録するか」で
         * 同じ結果を使う。
         */
        private InferredArgTargets collectInferredArgTargets(TreePath argPath) {
            List<Element> lambdaParams = new ArrayList<>();
            List<MemberReferenceTree> memberRefs = new ArrayList<>();
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree node, Void unused) {
                    return null;
                }

                @Override
                public Void visitLambdaExpression(LambdaExpressionTree node, Void unused) {
                    TreePath lambdaPath = getCurrentPath();
                    for (VariableTree param : node.getParameters()) {
                        if (isInferredVariableType(param)) {
                            Element paramEl = trees.getElement(new TreePath(lambdaPath, param));
                            if (paramEl != null) {
                                lambdaParams.add(paramEl);
                            }
                        }
                    }
                    return super.visitLambdaExpression(node, unused);
                }

                @Override
                public Void visitMemberReference(MemberReferenceTree node, Void unused) {
                    memberRefs.add(node);
                    return super.visitMemberReference(node, unused);
                }
            }.scan(argPath, null);
            return new InferredArgTargets(lambdaParams, memberRefs);
        }

        private void rejectDeferredTargets(List<DeferredArgument> deferredArgs) {
            for (DeferredArgument deferred : deferredArgs) {
                untrustedVariables.addAll(deferred.targets().inferredLambdaParams());
                forcedRejectedMemberRefs.addAll(deferred.targets().memberReferences());
            }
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

        private ResolvedCall resolveDirectConstructor(TreePath path, int argCount) {
            Element el = trees.getElement(path);
            if (!(el instanceof ExecutableElement exec) || !isWellTyped(exec)) {
                return null;
            }
            return buildConstructorCall(exec, argCount, false);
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
                            return buildConstructorCall(superExec, tree.getArguments().size(), false);
                        }
                    }
                }
            }
            return null;
        }

        private ResolvedCall buildConstructorCall(ExecutableElement exec, int argCount, boolean callIsVarargs) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            if (hasUnresolvableMemberInHierarchy(
                    declaringType, MethodIds.CONSTRUCTOR_TOKEN, argCount, callIsVarargs, false)) {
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
            String methodName = exec.getSimpleName().toString();
            int argCount = tree.getArguments().size();
            if (hasUnresolvableMemberInHierarchy(declaringType, methodName, argCount, false, true)) {
                return null;
            }
            boolean isStatic = exec.getModifiers().contains(Modifier.STATIC);
            ExpressionTree select = tree.getMethodSelect();
            String receiverBinary = null;
            Path receiverSource = null;
            List<String> receiverConstraints = List.of();

            if (select instanceof MemberSelectTree ms) {
                TreePath selectPath = new TreePath(callPath, ms);
                TreePath receiverPath = new TreePath(selectPath, ms.getExpression());
                if (isUntrustedExpression(receiverPath)) {
                    return null;
                }
                TypeMirror receiverMirror = trees.getTypeMirror(receiverPath);
                if (hasErrorOrBrokenHierarchy(receiverMirror)) {
                    return null;
                }
                if (!isStatic && isTypeNameReceiver(receiverPath)) {
                    // 型名経由での非 static メソッド呼び出しはコンパイルエラーであり、偽 edge を出さない。
                    return null;
                }
                if (receiverMirror != null) {
                    if (hasUnresolvableMemberInMirror(receiverMirror, methodName, argCount, false)) {
                        return null;
                    }
                    ReceiverInfo receiver = extractReceiverInfo(receiverMirror);
                    if (receiver.hasBrokenHierarchy()) {
                        return null;
                    }
                    receiverBinary = receiver.binaryName();
                    receiverSource = receiver.sourceFile();
                    receiverConstraints = receiver.constraints();
                }
            } else {
                ImplicitReceiver implicit = walkEnclosingTo(callPath, declaringType, isStatic);
                if (implicit.brokenEnclosingHierarchy()) {
                    return null;
                }
                if (hasUnresolvableMemberInEnclosing(callPath, declaringType, methodName, argCount)) {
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
                    methodName,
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
            String methodName = exec.getSimpleName().toString();
            int paramCount = exec.getParameters().size();
            boolean isVarargs = exec.isVarArgs();
            if (hasUnresolvableMemberInHierarchy(declaringType, methodName, paramCount, isVarargs, true)) {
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
                if (hasErrorOrBrokenHierarchy(qualifierMirror)
                        || hasUnresolvableMemberInMirror(qualifierMirror, methodName, paramCount, isVarargs)) {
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
                    methodName,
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
         * 無修飾の名前参照 (メソッド呼び出し・field・入れ子の型) について、使用位置から宣言型
         * ({@code targetType}) までの全ての囲みクラス (該当する下位型が無ければ最外側まで全て) で
         * 継承階層の欠落を確認する共通走査。
         */
        private ImplicitReceiver walkEnclosingTo(
                TreePath usagePath, TypeElement targetType, boolean fallbackToTarget) {
            TypeMirror targetErased = types.erasure(targetType.asType());
            TypeElement firstEnclosing = null;
            for (TreePath p = usagePath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (hasErrorInHierarchy(te)) {
                            return ImplicitReceiver.broken();
                        }
                        if (firstEnclosing == null) {
                            firstEnclosing = te;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), targetErased)) {
                            return ImplicitReceiver.of(te);
                        }
                    }
                }
            }
            return ImplicitReceiver.of(fallbackToTarget ? targetType : firstEnclosing);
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

        private boolean hasUntrustedArgument(TreePath callPath, List<? extends ExpressionTree> arguments) {
            for (ExpressionTree arg : arguments) {
                if (isUntrustedExpression(new TreePath(callPath, arg))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 式 (レシーバ・{@code outer.new Inner()} の外側式・method reference の修飾子・引数・
         * {@code var} 初期化子など) から決まった型が信用できないかを統一判定する。
         *
         * <p>変数を参照しない部分式の判定結果は {@code exprTrustCache} にメモ化し、長いメソッド連鎖で
         * 同じ部分式を繰り返し走査しないようにする。変数を参照する式は後から変数が不採用汚染され得るため
         * キャッシュに残さない。
         */
        private boolean isUntrustedExpression(TreePath rootPath) {
            ExprTrustResult result = new TreePathScanner<ExprTrustResult, Void>() {
                @Override
                public ExprTrustResult reduce(ExprTrustResult r1, ExprTrustResult r2) {
                    if (r1 == null) {
                        return r2;
                    }
                    if (r2 == null) {
                        return r1;
                    }
                    return new ExprTrustResult(
                            r1.untrusted() || r2.untrusted(),
                            r1.uncacheable() || r2.uncacheable());
                }

                @Override
                public ExprTrustResult scan(TreePath path, Void unused) {
                    if (path == null || path.getLeaf() == null || path.getLeaf() instanceof ClassTree) {
                        return new ExprTrustResult(false, false);
                    }
                    return evaluateSubtree(path, true);
                }

                @Override
                public ExprTrustResult scan(Tree tree, Void unused) {
                    if (tree == null || tree instanceof ClassTree) {
                        return new ExprTrustResult(false, false);
                    }
                    return evaluateSubtree(new TreePath(getCurrentPath(), tree), false);
                }

                private ExprTrustResult evaluateSubtree(TreePath current, boolean isRoot) {
                    Tree leaf = current.getLeaf();
                    Boolean cached = exprTrustCache.get(leaf);
                    if (cached != null) {
                        return new ExprTrustResult(cached, false);
                    }
                    ExprTrustResult self = evaluateSingleNode(current);
                    ExprTrustResult children = isRoot
                            ? super.scan(current, null)
                            : super.scan(leaf, null);
                    ExprTrustResult combined = reduce(self, children);
                    if (combined == null) {
                        combined = new ExprTrustResult(false, false);
                    }
                    // 変数を参照する式や未評価の呼び出しを含む部分木は、後から状態が変わり得るためキャッシュに残さない。
                    if (!combined.uncacheable()) {
                        exprTrustCache.put(leaf, combined.untrusted());
                    }
                    return combined;
                }
            }.scan(rootPath, null);
            return result != null && result.untrusted();
        }

        private ExprTrustResult evaluateSingleNode(TreePath current) {
            Tree leaf = current.getLeaf();
            boolean uncacheable = false;
            if (leaf instanceof ExpressionTree) {
                if (hasErrorOrBrokenHierarchy(trees.getTypeMirror(current))) {
                    return new ExprTrustResult(true, false);
                }
                // ファイルに ERROR 診断が無いときは positions.getStartPosition / getEndPosition を計算しない (imo-D)。
                if (!sourceErrors.isEmpty()) {
                    long start = positions.getStartPosition(cu, leaf);
                    long end = positions.getEndPosition(cu, leaf);
                    if (leaf instanceof NewClassTree nc && nc.getClassBody() != null) {
                        long bodyStart = positions.getStartPosition(cu, nc.getClassBody());
                        if (bodyStart > start) {
                            end = bodyStart;
                        }
                    }
                    if (start >= 0 && end > start && hasDiagnosticErrorInRange(start, end)) {
                        return new ExprTrustResult(true, false);
                    }
                }
            }
            if (leaf instanceof MethodInvocationTree || leaf instanceof NewClassTree || leaf instanceof MemberReferenceTree) {
                if (rejectedCalls.contains(leaf)) {
                    return new ExprTrustResult(true, false);
                }
                if (leaf instanceof MemberReferenceTree mre && forcedRejectedMemberRefs.contains(mre)) {
                    return new ExprTrustResult(true, false);
                }
                if (!evaluatedCalls.contains(leaf)) {
                    uncacheable = true;
                    if (isUnvisitedSubCallUntrusted(current)) {
                        return new ExprTrustResult(true, true);
                    }
                }
            }
            if (leaf instanceof IdentifierTree id) {
                String name = id.getName().toString();
                if (!"this".equals(name) && !"super".equals(name) && !isDirectMethodInvocationSelect(current)) {
                    Element el = trees.getElement(current);
                    if (el == null) {
                        uncacheable = true;
                    } else {
                        ElementKind kind = el.getKind();
                        if (kind == ElementKind.LOCAL_VARIABLE
                                || kind == ElementKind.PARAMETER
                                || kind == ElementKind.EXCEPTION_PARAMETER
                                || kind == ElementKind.RESOURCE_VARIABLE
                                || kind == ElementKind.BINDING_VARIABLE) {
                            uncacheable = true;
                        }
                        if (untrustedVariables.contains(el)) {
                            return new ExprTrustResult(true, true);
                        }
                        if (kind == ElementKind.FIELD || kind == ElementKind.ENUM_CONSTANT) {
                            if (el.getEnclosingElement() instanceof TypeElement declaringType) {
                                if (walkEnclosingTo(current, declaringType, true).brokenEnclosingHierarchy()) {
                                    return new ExprTrustResult(true, uncacheable);
                                }
                                if (hasUnresolvableFieldInEnclosing(current, declaringType, name)) {
                                    return new ExprTrustResult(true, uncacheable);
                                }
                            }
                        } else if (el instanceof TypeElement targetType) {
                            TypeElement ownerType = (targetType.getEnclosingElement() instanceof TypeElement te)
                                    ? te
                                    : targetType;
                            if (walkEnclosingTo(current, ownerType, true).brokenEnclosingHierarchy()) {
                                return new ExprTrustResult(true, uncacheable);
                            }
                        }
                    }
                }
            }
            if (leaf instanceof MemberSelectTree ms) {
                Element el = trees.getElement(current);
                if (el != null && (el.getKind() == ElementKind.FIELD || el.getKind() == ElementKind.ENUM_CONSTANT)) {
                    TypeMirror recvMirror = trees.getTypeMirror(new TreePath(current, ms.getExpression()));
                    if (hasUnresolvableFieldInMirror(recvMirror, ms.getIdentifier().toString())) {
                        return new ExprTrustResult(true, uncacheable);
                    }
                }
            }
            return new ExprTrustResult(false, uncacheable);
        }

        private static boolean isDirectMethodInvocationSelect(TreePath idPath) {
            TreePath parent = idPath.getParentPath();
            return parent != null
                    && parent.getLeaf() instanceof MethodInvocationTree mit
                    && mit.getMethodSelect() == idPath.getLeaf();
        }

        /**
         * まだ {@code visitMethodInvocation} 等で本評価されていない部分呼び出し (lambda 本体内の呼び出し等) が
         * 不採用条件 (型エラー・{@code UnresolvableMember}・無修飾呼び出しの囲み階層欠落) に当たるかを調べる。
         */
        private boolean isUnvisitedSubCallUntrusted(TreePath subCallPath) {
            Tree leaf = subCallPath.getLeaf();
            Element el = trees.getElement(subCallPath);
            if (leaf instanceof MethodInvocationTree mit) {
                if (!(el instanceof ExecutableElement exec) || !isWellTyped(exec)) {
                    return true;
                }
                if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                    return true;
                }
                boolean explicitCtor = isExplicitConstructorInvocation(mit);
                int argCount = mit.getArguments().size();
                if (explicitCtor) {
                    return hasUnresolvableMemberInHierarchy(
                            declaringType, MethodIds.CONSTRUCTOR_TOKEN, argCount, false, false);
                }
                String methodName = exec.getSimpleName().toString();
                if (hasUnresolvableMemberInHierarchy(declaringType, methodName, argCount, false, true)) {
                    return true;
                }
                if (mit.getMethodSelect() instanceof MemberSelectTree ms) {
                    TreePath recvPath = new TreePath(new TreePath(subCallPath, ms), ms.getExpression());
                    boolean isStatic = exec.getModifiers().contains(Modifier.STATIC);
                    if (!isStatic && isTypeNameReceiver(recvPath)) {
                        return true;
                    }
                    TypeMirror recvMirror = trees.getTypeMirror(recvPath);
                    return hasUnresolvableMemberInMirror(recvMirror, methodName, argCount, false);
                }
                boolean isStatic = exec.getModifiers().contains(Modifier.STATIC);
                if (walkEnclosingTo(subCallPath, declaringType, isStatic).brokenEnclosingHierarchy()) {
                    return true;
                }
                return hasUnresolvableMemberInEnclosing(subCallPath, declaringType, methodName, argCount);
            }
            if (leaf instanceof NewClassTree nc) {
                if (nc.getClassBody() != null) {
                    return resolveAnonymousSuperConstructor(subCallPath, nc) == null;
                }
                if (!(el instanceof ExecutableElement exec) || !isWellTyped(exec)) {
                    return true;
                }
                if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                    return true;
                }
                return hasUnresolvableMemberInHierarchy(
                        declaringType, MethodIds.CONSTRUCTOR_TOKEN, nc.getArguments().size(), false, false);
            }
            if (leaf instanceof MemberReferenceTree mre) {
                if (mre.getMode() == MemberReferenceTree.ReferenceMode.NEW) {
                    TypeMirror qual = trees.getTypeMirror(new TreePath(subCallPath, mre.getQualifierExpression()));
                    if (qual != null && qual.getKind() == TypeKind.ARRAY) {
                        return false;
                    }
                    if (!(el instanceof ExecutableElement exec) || !isWellTyped(exec)) {
                        return true;
                    }
                    if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                        return true;
                    }
                    return hasUnresolvableMemberInHierarchy(
                            declaringType,
                            MethodIds.CONSTRUCTOR_TOKEN,
                            exec.getParameters().size(),
                            exec.isVarArgs(),
                            false);
                }
                if (!(el instanceof ExecutableElement exec) || !isWellTyped(exec)) {
                    return true;
                }
                if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                    return true;
                }
                String methodName = exec.getSimpleName().toString();
                int paramCount = exec.getParameters().size();
                boolean varargs = exec.isVarArgs();
                if (hasUnresolvableMemberInHierarchy(declaringType, methodName, paramCount, varargs, true)) {
                    return true;
                }
                TypeMirror qual = trees.getTypeMirror(new TreePath(subCallPath, mre.getQualifierExpression()));
                return hasUnresolvableMemberInMirror(qual, methodName, paramCount, varargs);
            }
            return false;
        }

        private boolean hasUnresolvableMemberInMirror(
                TypeMirror mirror, String memberName, int argCount, boolean callIsVarargs) {
            if (unresolvableMembersByOwner.isEmpty() || mirror == null) {
                return false;
            }
            TypeMirror erased = types.erasure(mirror);
            if (erased instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                return hasUnresolvableMemberInHierarchy(te, memberName, argCount, callIsVarargs, true);
            }
            return false;
        }

        private boolean hasUnresolvableMemberInEnclosing(
                TreePath callPath, TypeElement declaringType, String memberName, int argCount) {
            if (unresolvableMembersByOwner.isEmpty()) {
                return false;
            }
            TypeMirror declaringErased = types.erasure(declaringType.asType());
            for (TreePath p = callPath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (hasUnresolvableMemberInHierarchy(te, memberName, argCount, false, true)) {
                            return true;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), declaringErased)) {
                            return false;
                        }
                    }
                }
            }
            return false;
        }

        private boolean hasUnresolvableMemberInHierarchy(
                TypeElement typeElement,
                String memberName,
                int argCount,
                boolean callIsVarargs,
                boolean includeSupertypes) {
            if (unresolvableMembersByOwner.isEmpty()) {
                return false;
            }
            return hasUnresolvableMemberInHierarchy(
                    typeElement, memberName, argCount, callIsVarargs, includeSupertypes, new HashSet<>());
        }

        private boolean hasUnresolvableMemberInHierarchy(
                TypeElement typeElement,
                String memberName,
                int argCount,
                boolean callIsVarargs,
                boolean includeSupertypes,
                Set<TypeElement> visiting) {
            if (!visiting.add(typeElement)) {
                return false;
            }
            String binaryName = elements.getBinaryName(typeElement).toString();
            List<GeneratedMemberStubber.UnresolvableMember> members = unresolvableMembersByOwner.get(binaryName);
            if (members != null) {
                for (GeneratedMemberStubber.UnresolvableMember m : members) {
                    if (m.memberName().equals(memberName) && m.matchesCall(argCount, callIsVarargs)) {
                        return true;
                    }
                }
            }
            if (!includeSupertypes) {
                return false;
            }
            TypeMirror superMirror = typeElement.getSuperclass();
            if (superMirror instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superTe
                    && hasUnresolvableMemberInHierarchy(
                            superTe, memberName, argCount, callIsVarargs, true, visiting)) {
                return true;
            }
            for (TypeMirror iface : typeElement.getInterfaces()) {
                if (iface instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ifaceTe
                        && hasUnresolvableMemberInHierarchy(
                                ifaceTe, memberName, argCount, callIsVarargs, true, visiting)) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasUnresolvableFieldInEnclosing(
                TreePath usagePath, TypeElement declaringType, String fieldName) {
            if (unresolvableFieldsByOwner.isEmpty()) {
                return false;
            }
            TypeMirror declaringErased = types.erasure(declaringType.asType());
            for (TreePath p = usagePath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (hasUnresolvableFieldInHierarchy(te, fieldName, new HashSet<>())) {
                            return true;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), declaringErased)) {
                            return false;
                        }
                    }
                }
            }
            return hasUnresolvableFieldInHierarchy(declaringType, fieldName, new HashSet<>());
        }

        private boolean hasUnresolvableFieldInMirror(TypeMirror mirror, String fieldName) {
            if (unresolvableFieldsByOwner.isEmpty() || mirror == null) {
                return false;
            }
            TypeMirror erased = types.erasure(mirror);
            if (erased instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                return hasUnresolvableFieldInHierarchy(te, fieldName, new HashSet<>());
            }
            return false;
        }

        private boolean hasUnresolvableFieldInHierarchy(
                TypeElement typeElement, String fieldName, Set<TypeElement> visiting) {
            if (!visiting.add(typeElement)) {
                return false;
            }
            String binaryName = elements.getBinaryName(typeElement).toString();
            Set<String> fields = unresolvableFieldsByOwner.get(binaryName);
            if (fields != null && fields.contains(fieldName)) {
                return true;
            }
            TypeMirror superMirror = typeElement.getSuperclass();
            if (superMirror instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superTe
                    && hasUnresolvableFieldInHierarchy(superTe, fieldName, visiting)) {
                return true;
            }
            for (TypeMirror iface : typeElement.getInterfaces()) {
                if (iface instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ifaceTe
                        && hasUnresolvableFieldInHierarchy(ifaceTe, fieldName, visiting)) {
                    return true;
                }
            }
            return false;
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
