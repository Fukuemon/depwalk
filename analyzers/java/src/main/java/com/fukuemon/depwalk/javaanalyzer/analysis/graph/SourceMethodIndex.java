package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.InjectedDeclarations;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EntryPointIndex;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSymbol;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;
import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 解析対象ソースに宣言されたメソッドを、安定した method ID で検索するための索引。
 *
 * <p>呼び出し先候補が宣言ファイルより先に処理されても定義位置を付与できるよう、グラフ生成前の
 * 走査で {@link MethodSymbol} を収集する。メモリ使用量を抑えるため、保持するのは protocol 出力に
 * 必要なシンボル情報だけであり、{@link CompilationUnit} やその他の AST node は保持しない。
 *
 * <p>{@link EntryPointIndex} を保持しており、合成アノテーションの対応表が完成する全 unit の
 * {@link #accept} 完了後でないと entry point 標識を正しく引けない (順序依存)。
 */
public final class SourceMethodIndex {

    private final Path workspaceRoot;
    private final EntryPointIndex entryPointIndex;
    private final Map<String, MethodSymbol> symbolsByMethodId = new LinkedHashMap<>();
    private final Map<JavacCallIndex.DeclarationLocation, MethodSymbol> symbolsByLocation = new LinkedHashMap<>();
    private final Map<String, List<String>> annotationFqnsByMethodId = new LinkedHashMap<>();
    private final Map<String, String> anonymousMemberDispatches = new LinkedHashMap<>();

    /**
     * @param workspaceRoot source location を相対化する基準。絶対・正規化済みであること
     *     (未正規化だと relativize が失敗する)
     * @param entryPointIndex entry point 標識の解決に使う。{@link #find} 経由の candidate
     *     再対応付けでも宣言 walk と同じ metadata を返し、GraphAccumulator の first-wins
     *     重複排除で標識が走査順に依存して落ちないようにする
     */
    public SourceMethodIndex(Path workspaceRoot, EntryPointIndex entryPointIndex) {
        this.workspaceRoot = workspaceRoot;
        this.entryPointIndex = entryPointIndex;
    }

    /**
     * compilation unit 内で型解決できたメソッド宣言を索引へ追加する。
     *
     * <p>個別メソッドの型解決に失敗した場合は登録を見送り、通常のグラフ生成処理に診断を委ねる。
     * 同じ method ID が複数回現れた場合は、最初に登録したシンボルを保持する。
     *
     * @param unit 索引化する compilation unit。呼び出し後に参照は保持しない
     */
    public void accept(CompilationUnit unit) {
        String recordPath = unit.getStorage()
                .map(storage -> RelativePaths.toRecordPath(
                        workspaceRoot.relativize(storage.getPath().toAbsolutePath().normalize()).toString()))
                .orElse(null);

        for (MethodDeclaration method : unit.findAll(MethodDeclaration.class)) {
            if (InjectedDeclarations.isInjected(method)) {
                continue;
            }
            ResolvedMethodDeclaration resolved;
            List<String> parameterTypes;
            String methodId;
            try {
                resolved = method.resolve();
                String declaringType = BinaryNames.declaringTypeOf(resolved);
                parameterTypes = new ArrayList<>();
                for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                    parameterTypes.add(BinaryNames.erasureOf(resolved.getParam(i).getType()));
                }
                String signature = MethodIds.signature(declaringType, resolved.getName(), parameterTypes);
                methodId = MethodIds.methodId(signature);
                String qualifiedName = declaringType.replace('$', '.') + "." + resolved.getName();
                Position begin = method.getBegin().orElse(null);
                SourceLocation sourceLocation = begin != null && recordPath != null
                        ? SourceLocation.of(recordPath, begin.line)
                        : null;
                MethodSymbol symbol = MethodSymbol.of(
                        methodId,
                        "java",
                        "method",
                        qualifiedName,
                        signature,
                        sourceLocation,
                        null);
                symbolsByMethodId.putIfAbsent(methodId, symbol);
                if (begin != null && recordPath != null) {
                    symbolsByLocation.putIfAbsent(
                            new JavacCallIndex.DeclarationLocation(recordPath, begin.line, begin.column), symbol);
                }
                // アノテーション FQN はこの時点で解決する (この pass の後 AST は破棄される) が、
                // entry point への対応付けは find() まで遅延する。合成アノテーションの宣言が
                // 未 accept の file にありうるため。
                List<String> annotationFqns = entryPointIndex.annotationFqnsOf(method);
                if (!annotationFqns.isEmpty()) {
                    annotationFqnsByMethodId.putIfAbsent(methodId, annotationFqns);
                }
            } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(ignored);
                // 解決できない宣言は、CallGraphBuilder が second pass で unresolved declaration として診断する。
                continue;
            }
            Node parent = method.getParentNode().orElse(null);
            if (isAnonymousClassBodyParent(parent) && !hasRivalOverload(parent, resolved, parameterTypes)) {
                anonymousMemberDispatches.putIfAbsent(methodId, resolved.isStatic() ? "static" : "virtual");
            }
        }

        for (ConstructorDeclaration ctor : unit.findAll(ConstructorDeclaration.class)) {
            if (InjectedDeclarations.isInjected(ctor)) {
                continue;
            }
            try {
                ResolvedConstructorDeclaration resolved = ctor.resolve();
                Node enclosingType = BinaryNames.enclosingClassOf(ctor).orElse(null);
                String declaringType = enclosingType != null
                        ? BinaryNames.forTypeLikeNode(enclosingType)
                        : BinaryNames.forResolvedDeclaration(resolved.declaringType());
                List<String> parameterTypes = new ArrayList<>();
                for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                    parameterTypes.add(BinaryNames.erasureOf(resolved.getParam(i).getType()));
                }
                registerConstructorSymbol(ctor, declaringType, parameterTypes, recordPath);
            } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(ignored);
            }
        }

        for (CompactConstructorDeclaration ccd : unit.findAll(CompactConstructorDeclaration.class)) {
            try {
                Node enclosingType = BinaryNames.enclosingClassOf(ccd).orElse(null);
                if (!(enclosingType instanceof RecordDeclaration rd)) {
                    continue;
                }
                String declaringType = BinaryNames.forTypeLikeNode(rd);
                List<String> parameterTypes = new ArrayList<>();
                for (Parameter component : rd.getParameters()) {
                    parameterTypes.add(BinaryNames.erasureOf(component.resolve().getType()));
                }
                registerConstructorSymbol(ccd, declaringType, parameterTypes, recordPath);
            } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(ignored);
            }
        }
    }

    private void registerConstructorSymbol(
            Node declarationNode, String declaringType, List<String> parameterTypes, String recordPath) {
        String signature = MethodIds.signature(declaringType, MethodIds.CONSTRUCTOR_TOKEN, parameterTypes);
        String methodId = MethodIds.methodId(signature);
        String qualifiedName = declaringType.replace('$', '.') + "." + MethodIds.CONSTRUCTOR_TOKEN;
        Position begin = declarationNode.getBegin().orElse(null);
        SourceLocation sourceLocation = begin != null && recordPath != null
                ? SourceLocation.of(recordPath, begin.line)
                : null;
        MethodSymbol symbol = MethodSymbol.of(
                methodId, "java", "constructor", qualifiedName, signature, sourceLocation, null);
        symbolsByMethodId.putIfAbsent(methodId, symbol);
        if (begin != null && recordPath != null) {
            symbolsByLocation.putIfAbsent(
                    new JavacCallIndex.DeclarationLocation(recordPath, begin.line, begin.column), symbol);
        }
    }

    /**
     * 匿名クラス (enum の定数の本体を含む) が宣言する method のうち、名前と引数の数だけで選んだ救済先を
     * 結び付けてよいもの。
     *
     * @param symbol source の宣言の symbol
     * @param dispatch 呼び出しの edge に付ける dispatch 種別
     */
    record AnonymousMember(MethodSymbol symbol, String dispatch) {
    }

    /**
     * bytecode の候補と型、名前、引数型が一致する匿名クラスの source の宣言を返す。
     * 継承した method を含めて、同じ名前で引数型の違う overload が呼び出しの候補になりうる宣言は、
     * 呼び出し先が 1 つに決まらないので空を返す。
     */
    Optional<AnonymousMember> findAnonymousMember(SootUpTypeHierarchyIndex.MethodCandidate candidate) {
        String dispatch = anonymousMemberDispatches.get(MethodIds.methodId(MethodIds.signature(
                candidate.declaringType(), candidate.methodName(), candidate.parameterTypes())));
        return dispatch == null
                ? Optional.empty()
                : find(candidate).map(symbol -> new AnonymousMember(symbol, dispatch));
    }

    private static boolean isAnonymousClassBodyParent(Node parent) {
        return parent instanceof ObjectCreationExpr || parent instanceof EnumConstantDeclaration;
    }

    private static boolean hasRivalOverload(
            Node parent, ResolvedMethodDeclaration resolved, List<String> parameterTypes) {
        try {
            // constraint: 定数の本体の method の declaringType は enum なので、本体の兄弟の宣言は AST から辿る。
            List<ResolvedMethodDeclaration> candidates = new ArrayList<>();
            for (Node child : parent.getChildNodes()) {
                if (child instanceof MethodDeclaration sibling) {
                    candidates.add(sibling.resolve());
                }
            }
            candidates.addAll(resolved.declaringType().getDeclaredMethods());
            for (var ancestor : resolved.declaringType().getAllAncestors()) {
                Optional<ResolvedReferenceTypeDeclaration> ancestorDecl = ancestor.getTypeDeclaration();
                if (ancestorDecl.isEmpty()) {
                    return true;
                }
                candidates.addAll(ancestorDecl.get().getDeclaredMethods());
            }
            return candidates.stream().anyMatch(other ->
                    other.getName().equals(resolved.getName())
                            && (other.getNumberOfParams() == parameterTypes.size() || other.hasVariadicParameter())
                            && !AttributionSites.paramBinaryNames(other).equals(parameterTypes));
        } catch (RuntimeException | StackOverflowError e) {
            ResolutionFailures.rethrowUnlessIsolable(e);
            return true;
        }
    }

    /**
     * bytecode から得たメソッド候補に対応するソースシンボルを返す。
     * scope 外または型解決に失敗して未索引の場合は空。
     */
    public Optional<MethodSymbol> find(SootUpTypeHierarchyIndex.MethodCandidate candidate) {
        return findBySignature(candidate.declaringType(), candidate.methodName(), candidate.parameterTypes());
    }

    /**
     * 宣言位置 (workspace 相対パス、開始行、開始列) に対応するソースシンボルを返す。
     * javac 索引から実ソースの宣言へ結び付けるときに使い、{@code BinaryNames} 規則の methodId を保つ。
     */
    public Optional<MethodSymbol> findByLocation(JavacCallIndex.DeclarationLocation location) {
        if (location == null) {
            return Optional.empty();
        }
        return withEntryPoints(symbolsByLocation.get(location));
    }

    /** 宣言型・メソッド名 (constructor は {@code <init>})・erasure 引数型列に対応するソースシンボルを返す。 */
    public Optional<MethodSymbol> findBySignature(
            String declaringType, String methodName, List<String> parameterTypes) {
        String signature = MethodIds.signature(declaringType, methodName, parameterTypes);
        return withEntryPoints(symbolsByMethodId.get(MethodIds.methodId(signature)));
    }

    private Optional<MethodSymbol> withEntryPoints(MethodSymbol symbol) {
        if (symbol == null) {
            return Optional.empty();
        }
        List<String> entryPoints = entryPointsFor(symbol.methodId());
        if (!entryPoints.isEmpty()) {
            return Optional.of(MethodSymbol.of(
                    symbol.methodId(),
                    symbol.language(),
                    symbol.symbolKind(),
                    symbol.qualifiedName(),
                    symbol.signature(),
                    symbol.sourceLocation(),
                    Map.of("entryPoint", entryPoints)));
        }
        return Optional.of(symbol);
    }

    /**
     * methodId に対応する entry point 標識 (辞書順 FQN)。標識なしは空リスト。
     *
     * <p>標識の解決を AST 可用性に依存させないための methodId 引きの正本 lookup。
     * 宣言 walk / call site 由来 / candidate 再対応付けのどの経路から同一 methodId の
     * symbol が生成されても、同じ標識が付く (first-wins 重複排除で標識が落ちない)。
     */
    public List<String> entryPointsFor(String methodId) {
        List<String> annotationFqns = annotationFqnsByMethodId.get(methodId);
        if (annotationFqns == null) {
            return List.of();
        }
        return entryPointIndex.entryPointsOfAnnotationFqns(annotationFqns);
    }
}
