package com.fukuemon.depwalk.javaanalyzer.analysis.context;

import com.fukuemon.depwalk.javaanalyzer.JavaErrorCode;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;
import com.fukuemon.depwalk.javaanalyzer.analysis.scope.ScopeFiles;
import com.fukuemon.depwalk.javaanalyzer.preflight.AnalyzerFatalException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 全 context の source root から include / exclude 適用後の Java file 集合を
 * 構築する。glob と SourceLocation の基準は workspaceRoot のままとし、
 * file は正規化済み絶対 path で 1 回だけ解析されるよう重複排除する。
 */
public final class ContextScope {

    private static final String MODULE_DECLARATION_FILE = "module-info.java";
    private static final String PACKAGE_DECLARATION_FILE = "package-info.java";

    private ContextScope() {
    }

    /**
     * 解析対象 file とその所有 context の対応。
     *
     * @param filesByContext context id → 昇順 file 一覧
     * @param allFiles workspace 相対 path 昇順の全 file
     * @param membership 帰属判定用の絶対・正規化済み path 集合
     */
    public record Scope(
            Map<String, List<Path>> filesByContext,
            List<Path> allFiles,
            Set<Path> membership) {
        /**
         * 全 component を反復順を保ったまま防御的コピーする。membership は
         * {@code AttributionResolver} が保持し続けるため、生成後の変更が解析結果へ
         * 波及しないようここで確定させる。
         */
        public Scope {
            Map<String, List<Path>> copiedFiles = new LinkedHashMap<>();
            filesByContext.forEach((contextId, files) -> copiedFiles.put(contextId, List.copyOf(files)));
            filesByContext = Collections.unmodifiableMap(copiedFiles);
            allFiles = List.copyOf(allFiles);
            membership = Collections.unmodifiableSet(new LinkedHashSet<>(membership));
        }
    }

    /**
     * 各 context の root から file を列挙し、workspace 相対 path で
     * include / exclude を適用する。
     *
     * @param workspaceRoot 絶対・正規化済み workspace root
     * @param contexts 解析 context
     * @param include workspace 相対 include glob (任意)
     * @param exclude workspace 相対 exclude glob (任意)
     * @return 所有 context 別と全体の file 集合
     * @throws AnalyzerFatalException 異なる context が同じ source binary name を
     *     宣言する場合 (record 出力前 fatal)
     */
    public static Scope enumerate(
            Path workspaceRoot,
            List<SourceSetAnalysisContext> contexts,
            List<String> include,
            List<String> exclude) throws AnalyzerFatalException {
        List<PathMatcher> includeMatchers = toMatchers(include);
        List<PathMatcher> excludeMatchers = toMatchers(exclude);

        Map<String, List<Path>> filesByContext = new LinkedHashMap<>();
        Map<String, String> binaryNameOwners = new LinkedHashMap<>();
        Set<Path> membership = new LinkedHashSet<>();
        List<Path> allFiles = new ArrayList<>();

        for (SourceSetAnalysisContext context : contexts) {
            List<Path> files = new ArrayList<>();
            for (Path root : context.sourceRoots()) {
                for (Path file : listJavaFiles(root)) {
                    Path absolute = file.toAbsolutePath().normalize();
                    Path relative = ScopeFiles.toMatchablePath(workspaceRoot.relativize(absolute).toString());
                    boolean included = includeMatchers.isEmpty()
                            || includeMatchers.stream().anyMatch(m -> m.matches(relative));
                    boolean excluded = excludeMatchers.stream().anyMatch(m -> m.matches(relative));
                    if (!included || excluded) {
                        continue;
                    }
                    // root 相対 path が source binary name の近似。異なる context の
                    // 同一 binary name は methodId で区別できないため fatal にする。
                    String binaryName = RelativePaths.toRecordPath(root.relativize(absolute).toString());
                    // constraint: module-info.java と package-info.java の path は型の名前を表さず、複数の context に置けるので
                    // ここでは除く。package-info.java に書いた型の重複は、parse の後の型の名前の確認で fatal になる。
                    String owner = absolute.endsWith(MODULE_DECLARATION_FILE)
                                    || absolute.endsWith(PACKAGE_DECLARATION_FILE)
                            ? null
                            : binaryNameOwners.putIfAbsent(binaryName, context.id());
                    if (owner != null && !owner.equals(context.id())) {
                        throw new AnalyzerFatalException(
                                JavaErrorCode.JAVA_INVALID_SOURCE_ROOTS,
                                "analysis contexts " + owner + " and " + context.id()
                                        + " declare the same source binary name: " + binaryName);
                    }
                    if (membership.add(absolute)) {
                        files.add(absolute);
                        allFiles.add(absolute);
                    }
                }
            }
            files.sort((a, b) -> a.toString().compareTo(b.toString()));
            filesByContext.put(context.id(), files);
        }
        allFiles.sort((a, b) -> workspaceRelative(workspaceRoot, a).compareTo(workspaceRelative(workspaceRoot, b)));
        return new Scope(filesByContext, allFiles, membership);
    }

    /**
     * workspace 相対の record path 表現を返す。
     *
     * @param workspaceRoot 絶対・正規化済み workspace root
     * @param file workspaceRoot 配下の file
     * @return {@code /} 区切りの workspace 相対 path
     */
    public static String workspaceRelative(Path workspaceRoot, Path file) {
        return RelativePaths.toRecordPath(workspaceRoot.relativize(file).toString());
    }

    private static List<Path> listJavaFiles(Path root) {
        // directory symlink は再帰追跡しない (walk の既定挙動)。
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * include / exclude glob を {@link PathMatcher} 一覧へ変換する。
     *
     * @param globs workspace 相対 glob。null または空なら空一覧を返す
     * @return glob と同順の matcher 一覧
     */
    public static List<PathMatcher> toMatchers(List<String> globs) {
        if (globs == null || globs.isEmpty()) {
            return List.of();
        }
        List<PathMatcher> matchers = new ArrayList<>();
        for (String glob : globs) {
            matchers.add(FileSystems.getDefault().getPathMatcher("glob:" + glob));
        }
        return matchers;
    }
}
