package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.HiddenSources;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * context ごとに javac (Compiler Tree API) で型付けし、呼び出し位置から呼び出し先を引く軽量な索引。
 *
 * <p>{@code -proc:none} で annotation processor を無効化して実行し、必要な呼び出し先の情報だけを
 * 軽量な値オブジェクトへ抽出した直後に {@code JavacTask}・{@code CompilationUnitTree}・
 * {@code StandardJavaFileManager} を破棄することでピークメモリを抑える。
 * javac が利用できない環境 (JRE・非対応 release・実行例外) では fatal にせず {@link #unavailable(String)}
 * を返し、呼び出し元が警告を出して既存の JavaParser と救済経路で継続できるようにする。
 */
public final class JavacCallIndex {

    // constraint: このクラスは com.sun.source の型を参照しない。参照すると、jdk.compiler の無い
    // 実行環境ではクラスの検証が NoClassDefFoundError になり、利用不可の索引も返せない。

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
     * @param declaringSourceFile 宣言型が実ソースファイルにある場合はその正規化済みパス。外部型は {@code null}。生成 member
     *     スタブへの解決では、member を所有する型を囲む型のうち、実ソースにある最も内側の型のファイル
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
                Map<Path, List<Path>> analysisPathsByReal,
                List<Path> dependencySourceRoots,
                List<Path> relocatedSourceRoots,
                List<Path> projectOutputs);
    }

    private final boolean available;
    private final String unavailableReason;
    private final Set<SiteKey> indexedSites;
    private final Map<SiteKey, ResolvedCall> resolvedCalls;
    private final Set<SiteKey> unknownTargetSites;
    private final Set<SiteKey> mismatchedSites = new LinkedHashSet<>();
    private Map<Path, Set<Path>> replacedSources = Map.of();
    private Set<SiteKey> reachableOnlySites = Set.of();

    JavacCallIndex(
            boolean available,
            String unavailableReason,
            Set<SiteKey> indexedSites,
            Map<SiteKey, ResolvedCall> resolvedCalls,
            Set<SiteKey> unknownTargetSites) {
        this.unknownTargetSites = unknownTargetSites;
        this.available = available;
        this.unavailableReason = unavailableReason;
        this.indexedSites = indexedSites;
        this.resolvedCalls = resolvedCalls;
    }

    /**
     * この索引を作るときに UTF-8 として読めず、不正なバイトを置き換えて読んだファイルを返す。
     * key は実体の path、値はそのファイルを読んだときの path。索引が利用不可でも、失敗までに読んだ分を持つ。
     */
    public Map<Path, Set<Path>> replacedSources() {
        return replacedSources;
    }

    JavacCallIndex withReplacedSources(Map<Path, Set<Path>> replaced) {
        this.replacedSources = replaced;
        return this;
    }

    /** javac が利用できない状態を表す索引を返す (フォールバック用)。 */
    public static JavacCallIndex unavailable(String reason) {
        return new JavacCallIndex(false, reason, Set.of(), Map.of(), Set.of());
    }

    /**
     * テスト用に指定した位置集合・解決マップを持つ利用可能な索引を組み立てる。
     * 位置不一致フォールバックの検証に使う。
     */
    public static JavacCallIndex forTesting(Set<SiteKey> indexedSites, Map<SiteKey, ResolvedCall> resolvedCalls) {
        return new JavacCallIndex(true, null, Set.copyOf(indexedSites), Map.copyOf(resolvedCalls), Set.of());
    }

    /** システムの {@link ToolProvider#getSystemJavaCompiler()} を使って context の呼び出し索引を構築する。 */
    public static JavacCallIndex buildDefault(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            List<Path> contextFiles,
            Map<Path, List<Path>> analysisPathsByReal,
            List<Path> dependencySourceRoots,
            List<Path> relocatedSourceRoots,
            List<Path> projectOutputs) {
        return buildWithCompiler(
                workspaceRoot, context, contextFiles, analysisPathsByReal, dependencySourceRoots, relocatedSourceRoots,
                projectOutputs, ToolProvider::getSystemJavaCompiler);
    }

    static JavacCallIndex buildWithCompiler(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            List<Path> contextFiles,
            Map<Path, List<Path>> analysisPathsByReal,
            List<Path> dependencySourceRoots,
            List<Path> relocatedSourceRoots,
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
            return new JavacCallIndex(true, null, Set.of(), Map.of(), Set.of());
        }

        return JavacSourceIndexer.index(
                workspaceRoot, context, contextFiles, analysisPathsByReal, dependencySourceRoots, relocatedSourceRoots,
                projectOutputs, compiler, major);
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

    /** 呼び出し先を解決した call site の総数 (テスト用)。 */
    int resolvedCallCount() {
        return resolvedCalls.size();
    }

    /** 索引化した call site の総数 (テスト用)。 */
    int indexedSiteCount() {
        return indexedSites.size();
    }

    /** 実体の path から、同じ実体を指す解析対象の path を {@code files} の順で引く対応を作る。 */
    public static Map<Path, List<Path>> pathsByReal(List<Path> files) {
        Map<Path, List<Path>> result = new HashMap<>();
        for (Path file : files) {
            result.computeIfAbsent(normalizeReal(file), ignored -> new ArrayList<>()).add(file);
        }
        return result;
    }

    static Path normalizeReal(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * compile classpath の project に狭めた {@code visible} の結果を優先し、そこで解決できない呼び出しは、
     * 依存をたどった範囲の {@code wide} の結果で埋める。{@code wide} の結果のうち、見えない project の型を
     * 指すものは捨てる。{@code wide} が利用不可のときは {@code wide} を返し、{@code visible} が利用不可の
     * ときは捨てた後の {@code wide} の結果だけを使う。
     */
    public static JavacCallIndex merged(JavacCallIndex visible, JavacCallIndex wide, HiddenSources hidden) {
        if (!wide.available) {
            return wide;
        }
        JavacCallIndex preferred = visible.available
                ? visible
                : new JavacCallIndex(true, null, Set.of(), Map.of(), Set.of());
        Map<SiteKey, ResolvedCall> calls = new LinkedHashMap<>(wide.resolvedCalls);
        calls.values().removeIf(call -> targetsHidden(call, hidden));
        Set<SiteKey> reachableOnly = new HashSet<>(calls.keySet());
        reachableOnly.removeAll(preferred.resolvedCalls.keySet());
        calls.putAll(preferred.resolvedCalls);
        Set<SiteKey> sites = new HashSet<>(wide.indexedSites);
        sites.addAll(preferred.indexedSites);
        Set<SiteKey> unknown = new HashSet<>(wide.unknownTargetSites);
        unknown.removeAll(preferred.resolvedCalls.keySet());
        unknown.addAll(preferred.unknownTargetSites);
        Map<Path, Set<Path>> replaced = new HashMap<>(wide.replacedSources);
        visible.replacedSources.forEach((real, observed) ->
                replaced.merge(real, observed, (a, b) -> {
                    Set<Path> union = new LinkedHashSet<>(a);
                    union.addAll(b);
                    return union;
                }));
        JavacCallIndex result = new JavacCallIndex(true, null, sites, calls, unknown).withReplacedSources(replaced);
        result.reachableOnlySites = reachableOnly;
        return result;
    }

    private static boolean targetsHidden(ResolvedCall call, HiddenSources hidden) {
        return targetsHidden(call.declaringTypeBinaryName(), call.declaringSourceFile(), hidden)
                || targetsHidden(call.receiverBinaryName(), call.receiverSourceFile(), hidden);
    }

    private static boolean targetsHidden(String binaryName, Path sourceFile, HiddenSources hidden) {
        return sourceFile != null
                ? hidden.contains(sourceFile)
                : binaryName != null && hidden.containsClass(binaryName);
    }

    /** 指定位置の解決結果が、依存をたどった範囲の索引だけから来たかを返す。 */
    public boolean isReachableOnly(SiteKey key) {
        return reachableOnlySites.contains(key);
    }

    /**
     * 呼び出し先が、解析からは分からない生成されるメンバーになり得る呼び出しかを返す。
     * この呼び出しは、ほかの解決の手段に渡すと誤った呼び出し先になり得る。
     */
    public boolean hasUnknownTarget(SiteKey key) {
        return unknownTargetSites.contains(key);
    }
}
