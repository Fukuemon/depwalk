package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import com.fukuemon.depwalk.javaanalyzer.JavaErrorCode;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;
import com.fukuemon.depwalk.javaanalyzer.preflight.AnalyzerFatalException;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * include / exclude 後の全 source から作る軽量な型宣言索引。
 * binary name → (所有 context, workspace 相対 location) を保持し、AST は保持しない。
 * 正規化 method signature の索引は {@code SourceMethodIndex} (methodId =
 * 正規化 signature) が正本で、本 index は型の所有 context / 到達性の制約と
 * owner source location の構築を担う (両者で source 側の索引を構成する)。
 */
public final class WorkspaceSourceDeclarationIndex {

    /**
     * 1 つの scope 内 source type 宣言。
     *
     * @param contextId 所有解析 context
     * @param path workspace 相対 path
     * @param beginLine 宣言の開始行 (1-based)
     * @param anonymous 匿名クラス (enum の定数の本体を含む) かどうか
     * @param mayHaveHiddenConstructorParameters classfile 上の constructor がソースに書かれない
     *     隠れた引数 (enclosing instance・捕捉変数・enum の name / ordinal) を持ちうる型かどうか
     */
    public record TypeLocation(
            String contextId,
            String path,
            int beginLine,
            boolean anonymous,
            boolean mayHaveHiddenConstructorParameters) {
    }

    private final Path workspaceRoot;
    private final Map<String, TypeLocation> typesByBinaryName = new LinkedHashMap<>();

    /**
     * @param workspaceRoot 絶対・正規化済み workspace root
     */
    public WorkspaceSourceDeclarationIndex(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    /**
     * first pass で CU ごとに呼び、型宣言を索引へ登録する。
     *
     * <p>ContextScope の root 相対 path 検査は package 宣言と配置が一致しない
     * source や複数 top-level type を検出できないため、parse 後の実 binary name
     * で cross-context の重複を検証する。
     *
     * @param cu parse 済み compilation unit (storage path が無ければ何もしない)
     * @param contextId この CU を所有する解析 context の id
     * @throws AnalyzerFatalException 異なる context が同じ binary name を宣言する場合
     */
    public void accept(CompilationUnit cu, String contextId) throws AnalyzerFatalException {
        String path = cu.getStorage()
                .map(storage -> RelativePaths.toRecordPath(
                        workspaceRoot.relativize(storage.getPath().toAbsolutePath().normalize()).toString()))
                .orElse(null);
        if (path == null) {
            return;
        }
        for (Node type : cu.findAll(Node.class, BinaryNames::isTypeLike)) {
            String binaryName;
            try {
                binaryName = BinaryNames.forTypeLikeNode(type);
            } catch (RuntimeException e) {
                continue;
            }
            int line = type.getRange().map(r -> r.begin.line).orElse(1);
            TypeLocation existing =
                    typesByBinaryName.putIfAbsent(binaryName, new TypeLocation(
                            contextId,
                            path,
                            line,
                            !(type instanceof TypeDeclaration<?>),
                            mayHaveHiddenConstructorParameters(type)));
            if (existing != null && !existing.contextId().equals(contextId)) {
                throw new AnalyzerFatalException(
                        JavaErrorCode.JAVA_INVALID_SOURCE_ROOTS,
                        "analysis contexts " + existing.contextId() + " and " + contextId
                                + " declare the same source binary name: " + binaryName);
            }
        }
    }

    public Optional<TypeLocation> find(String binaryName) {
        return Optional.ofNullable(typesByBinaryName.get(binaryName));
    }

    /**
     * classfile の constructor がソースの呼び出し引数に現れない隠れた引数を持ちうる型かを返す。
     * 対象は非 static 内部クラス・ローカルクラス・匿名クラス (enum 定数本体を含む)・enum。
     * 最上位クラス・static 入れ子クラス・暗黙に static な interface / annotation メンバークラス・
     * record (最上位・入れ子・ローカル) は対象外。
     */
    private static boolean mayHaveHiddenConstructorParameters(Node type) {
        if (!(type instanceof TypeDeclaration<?>)) {
            return true;
        }
        if (type instanceof EnumDeclaration) {
            return true;
        }
        if (type instanceof ClassOrInterfaceDeclaration cid && !cid.isInterface()) {
            if (cid.isLocalClassDeclaration()) {
                return true;
            }
            if (cid.isTopLevelType() || cid.isStatic()) {
                return false;
            }
            Node parent = cid.getParentNode().orElse(null);
            if ((parent instanceof ClassOrInterfaceDeclaration parentCid && parentCid.isInterface())
                    || parent instanceof AnnotationDeclaration) {
                return false;
            }
            return true;
        }
        return false;
    }
}
