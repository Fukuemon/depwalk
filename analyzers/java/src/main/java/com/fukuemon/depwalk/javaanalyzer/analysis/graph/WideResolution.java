package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.ArrayList;
import com.fukuemon.depwalk.javaanalyzer.analysis.attribution.TypeSite;
import com.fukuemon.depwalk.javaanalyzer.analysis.augment.BytecodeMemberAstInjector;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.HiddenSources;

import com.github.javaparser.JavaParser;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * compile classpath の project に狭めた parser が解決できない呼び出しを、依存をたどった範囲の parser で
 * 解決し直す。見えない型の署名を持つ overload は、狭めた parser では解決できないことがあるため。
 * 受け手か引数に書いた名前が見えない project の型に結び付く呼び出しは解決し直さない。
 * 結果が見えない project の型を指すかは、呼び出し側が {@link #hides} で判定して捨てる。
 */
public final class WideResolution {

    /** 依存をたどった範囲の parser と、その AST へ bytecode の member を注入する injector。 */
    public record WideParser(JavaParser parser, BytecodeMemberAstInjector injector) {
    }

    /** 見えない project の無い context と、範囲を狭めない context 用。 */
    public static final WideResolution NONE = new WideResolution(null, HiddenSources.NONE, List.of(), null);

    private record NodeKey(Class<?> type, Range range) {
    }

    private final Path workspaceRoot;
    private final HiddenSources hidden;
    private final List<Path> ownRoots;
    private final Supplier<WideParser> factory;
    private WideParser wideParser;
    private String parsedPath;
    private Map<NodeKey, Node> nodes;

    public WideResolution(
            Path workspaceRoot, HiddenSources hidden, List<Path> ownRoots, Supplier<WideParser> factory) {
        this.workspaceRoot = workspaceRoot;
        this.hidden = hidden;
        this.ownRoots = ownRoots.stream().map(root -> root.toAbsolutePath().normalize()).toList();
        this.factory = factory;
    }

    /**
     * {@code node} と同じ位置の node を依存をたどった範囲の AST から引き、{@code attempt} を実行する。
     *
     * @return 解決し直せないか、{@code attempt} が {@code null} を返したとき {@code null}
     */
    <N extends Node, R> R retry(String path, N node, Function<N, R> attempt) {
        return inReachable(path, node, counterpart -> mistakes(node, counterpart) ? null : attempt.apply(counterpart));
    }

    /**
     * {@code node} と同じ位置の、依存をたどった範囲の AST の node を返す。見える範囲で親を辿れない型の親を
     * 調べる用途に使う。
     *
     * @return 見えない project が無いか、引けないとき {@code null}
     */
    public Node counterpartOf(String path, Node node) {
        return inReachable(path, node, counterpart -> counterpart);
    }

    /**
     * {@link #retry} と同じく node を引くが、見えない型を読むかは調べない。型を決めた後に、その型の親だけを
     * 依存をたどった範囲で調べる用途に使う。
     */
    @SuppressWarnings("unchecked")
    <N extends Node, R> R inReachable(String path, N node, Function<N, R> attempt) {
        if (hidden.isEmpty() || node.getRange().isEmpty()) {
            return null;
        }
        try {
            Node counterpart = nodesOf(path).get(new NodeKey(node.getClass(), node.getRange().get()));
            return counterpart == null ? null : attempt.apply((N) counterpart);
        } catch (RuntimeException | StackOverflowError e) {
            ResolutionFailures.rethrowUnlessIsolable(e);
            return null;
        }
    }

    /**
     * 依存をたどった範囲の {@code reachable} の親を辿り、順に返す。この context のソースで宣言した型の親のうち、
     * 見える範囲の {@code visible} で同じ単純名が別の型に結び付くものは、その先も含めて返さない。
     */
    public List<ResolvedReferenceType> ancestorsAgreeingWith(
            ResolvedReferenceTypeDeclaration visible, ResolvedReferenceTypeDeclaration reachable) {
        List<ResolvedReferenceType> result = new ArrayList<>();
        collectAncestors(visible, reachable, new HashSet<>(), result);
        return result;
    }

    /**
     * {@code visible} の型か、その親に、この context の外の project のソースで宣言した型があるかを返す。
     * 見えない project が無いときは {@code false}。
     */
    public boolean readsDependencySource(ResolvedReferenceTypeDeclaration visible) {
        return !hidden.isEmpty() && readsDependencySource(visible, new HashSet<>());
    }

    private boolean readsDependencySource(ResolvedReferenceTypeDeclaration declaration, Set<String> seen) {
        TypeSite site = AttributionSites.typeSiteOf(declaration);
        if (site != null && site.sourceFilePath() != null && !isOwn(site)) {
            return true;
        }
        return declaration.getAncestors(true).stream()
                .filter(parent -> seen.add(parent.getQualifiedName()))
                .anyMatch(parent -> parent.getTypeDeclaration()
                        .map(next -> readsDependencySource(next, seen))
                        .orElse(false));
    }

    /**
     * 型の親を返す。この context のソースで宣言した型の親は {@code visible} の結果を使い、そこに無い単純名の親と、
     * 依存の project の型の親は {@code reachable} から引く。
     */
    public List<ResolvedReferenceType> ancestorsReadingDependencies(
            ResolvedReferenceTypeDeclaration visible, ResolvedReferenceTypeDeclaration reachable) {
        List<ResolvedReferenceType> result = new ArrayList<>();
        collectReadingDependencies(visible, reachable, new HashSet<>(), result);
        return result;
    }

    private void collectReadingDependencies(
            ResolvedReferenceTypeDeclaration visible,
            ResolvedReferenceTypeDeclaration reachable,
            Set<String> seen,
            List<ResolvedReferenceType> result) {
        // constraint: 依存の project の型の親は、そのファイルの範囲で名前が決まる。見える範囲の parser は、
        // 見えない型の代わりに、同じ単純名の別の型に結び付けることがある。
        if (!isOwn(AttributionSites.typeSiteOf(visible))) {
            collectAncestors(null, reachable, seen, result);
            return;
        }
        List<ResolvedReferenceType> reachableParents = new ArrayList<>(reachable.getAncestors(true));
        Set<String> unmatched = new HashSet<>();
        for (ResolvedReferenceType parent : visible.getAncestors(true)) {
            ResolvedReferenceType same = reachableParents.stream()
                    .filter(candidate -> candidate.getQualifiedName().equals(parent.getQualifiedName()))
                    .findFirst()
                    .orElse(null);
            if (same == null) {
                unmatched.add(simpleNameOf(parent));
            } else {
                reachableParents.remove(same);
            }
            if (seen.add(parent.getQualifiedName())) {
                result.add(parent);
                parent.getTypeDeclaration().ifPresent(declaration -> collectReadingDependencies(
                        declaration,
                        same != null ? same.getTypeDeclaration().orElse(declaration) : declaration,
                        seen,
                        result));
            }
        }
        // constraint: 見える範囲で別の型に結び付いた単純名の親は、見えない同名の型なので足さない。
        for (ResolvedReferenceType parent : reachableParents) {
            if (!unmatched.contains(simpleNameOf(parent)) && seen.add(parent.getQualifiedName())) {
                result.add(parent);
                parent.getTypeDeclaration()
                        .ifPresent(declaration -> collectAncestors(null, declaration, seen, result));
            }
        }
    }

    private void collectAncestors(
            ResolvedReferenceTypeDeclaration visible,
            ResolvedReferenceTypeDeclaration reachable,
            Set<String> seen,
            List<ResolvedReferenceType> result) {
        List<ResolvedReferenceType> visibleParents = new ArrayList<>();
        // constraint: 依存の project の型の親は、そのファイルの範囲で名前が決まるので、見える範囲と比べない。
        if (visible != null && isOwn(AttributionSites.typeSiteOf(visible))) {
            visibleParents.addAll(visible.getAncestors(true));
        }
        for (ResolvedReferenceType parent : reachable.getAncestors(true)) {
            ResolvedReferenceType same = visibleParents.stream()
                    .filter(candidate -> candidate.getQualifiedName().equals(parent.getQualifiedName()))
                    .findFirst()
                    .orElse(null);
            // constraint: 依存をたどった範囲では、親の単純名が、見えない同名の型に結び付くことがある。
            if (same == null && visibleParents.stream()
                    .anyMatch(candidate -> simpleNameOf(candidate).equals(simpleNameOf(parent)))) {
                continue;
            }
            if (seen.add(parent.getQualifiedName())) {
                result.add(parent);
                parent.getTypeDeclaration().ifPresent(declaration -> collectAncestors(
                        same == null ? null : same.getTypeDeclaration().orElse(null), declaration, seen, result));
            }
        }
    }

    private static String simpleNameOf(ResolvedReferenceType type) {
        String name = type.getQualifiedName();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /** {@code site} の型が見えない project にあるかを返す。source の無い型は {@code owners} の宣言から引く。 */
    boolean hides(TypeSite site, ReachableOwners owners) {
        if (site == null || hidden.isEmpty()) {
            return false;
        }
        Path file = site.sourceFilePath() != null
                ? site.sourceFilePath()
                : owners.find(site.binaryName())
                        .map(location -> workspaceRoot.resolve(location.path()))
                        .orElse(null);
        return file != null ? hidden.contains(file) : hidden.containsClass(site.binaryName());
    }

    /**
     * {@code call} を依存をたどった範囲で解決した結果が、型の取り違えで別の宣言を選び得るかを返す。そうでない
     * 結果は、依存をたどった範囲の解決と同じなので使う。
     */
    boolean mistakes(String path, Node call) {
        return Boolean.TRUE.equals(inReachable(path, call, counterpart -> mistakes(call, counterpart)));
    }

    private boolean mistakes(Node visible, Node reachable) {
        if (visible instanceof MethodReferenceExpr reference && reachable instanceof MethodReferenceExpr other) {
            Optional<Boolean> mistaken = ScopeAgreement.referenceMistaken(reference, other);
            if (mistaken.isPresent()) {
                return mistaken.get();
            }
        }
        boolean receiver = ScopeAgreement.receiverMistyped(visible, reachable);
        // constraint: 引数の数に合う宣言が 1 つなら、引数の型を取り違えても別の宣言を選ばない。
        if (ScopeAgreement.hasSingleCandidate(reachable)) {
            return receiver && !ScopeAgreement.declaredInReceiver(visible, reachable);
        }
        return receiver
                || ScopeAgreement.argumentsChangeCandidates(visible, reachable)
                || readsHidden(reachable) && !ScopeAgreement.agreesForChoice(visible, reachable);
    }

    private boolean readsHidden(Node call) {
        return call.findAll(Node.class, part -> part != call).stream().anyMatch(this::bindsHidden);
    }

    private boolean bindsHidden(Node part) {
        try {
            if (part instanceof MethodCallExpr call) {
                ResolvedMethodDeclaration method = call.resolve();
                TypeSite owner = AttributionSites.typeSiteOf(method.declaringType());
                return isHidden(owner) || isOwn(owner) && mentionsHidden(method.getReturnType());
            }
            if (part instanceof MethodReferenceExpr reference) {
                return isHidden(AttributionSites.typeSiteOf(reference.resolve().declaringType()));
            }
            if (part instanceof NameExpr name) {
                return name.resolve() instanceof ResolvedValueDeclaration value && declaredHidden(value);
            }
            if (part instanceof FieldAccessExpr access) {
                return access.resolve() instanceof ResolvedValueDeclaration value && declaredHidden(value);
            }
            if (part instanceof ClassOrInterfaceType type) {
                return mentionsHidden(type.resolve());
            }
            if (part instanceof ObjectCreationExpr || part instanceof CastExpr) {
                return isHidden(AttributionSites.typeSiteOfExpression((Expression) part));
            }
        } catch (RuntimeException | StackOverflowError e) {
            ResolutionFailures.rethrowUnlessIsolable(e);
        }
        return false;
    }

    /** 変数か field の、見えない型の宣言か、この context のソースに書いた見えない型を読むかを返す。 */
    private boolean declaredHidden(ResolvedValueDeclaration value) {
        if (value.isField()) {
            if (!(value.asField().declaringType() instanceof ResolvedReferenceTypeDeclaration declaring)) {
                return false;
            }
            TypeSite owner = AttributionSites.typeSiteOf(declaring);
            return isHidden(owner) || isOwn(owner) && mentionsHidden(value.getType());
        }
        Node declaration = value.toAst().orElse(null);
        VariableDeclarator variable = declaration == null
                ? null
                : declaration.findFirst(VariableDeclarator.class,
                        candidate -> candidate.getNameAsString().equals(value.getName())).orElse(null);
        // constraint: var の型の推論は、署名にだけある型を型引数に持つので、書いた式を調べる。
        if (variable != null && variable.getType().isVarType()) {
            Expression source = variable.getInitializer().orElseGet(() -> variable
                    .findAncestor(ForEachStmt.class)
                    .map(ForEachStmt::getIterable)
                    .orElse(null));
            return source != null && (bindsHidden(source) || readsHidden(source));
        }
        if (declaration instanceof Parameter parameter && parameter.getType().isUnknownType()) {
            return false;
        }
        return mentionsHidden(value.getType());
    }

    private boolean mentionsHidden(ResolvedType type) {
        if (type.isArray()) {
            return mentionsHidden(type.asArrayType().getComponentType());
        }
        if (type.isWildcard()) {
            return type.asWildcard().isBounded() && mentionsHidden(type.asWildcard().getBoundedType());
        }
        if (!type.isReferenceType()) {
            return false;
        }
        ResolvedReferenceType reference = type.asReferenceType();
        return reference.getTypeDeclaration()
                        .map(declaration -> isHidden(AttributionSites.typeSiteOf(declaration)))
                        .orElse(false)
                || reference.typeParametersValues().stream().anyMatch(this::mentionsHidden);
    }

    private boolean isHidden(TypeSite site) {
        if (site == null) {
            return false;
        }
        return site.sourceFilePath() != null
                ? hidden.contains(site.sourceFilePath())
                : hidden.containsClass(site.binaryName());
    }

    private boolean isOwn(TypeSite site) {
        return site != null && site.sourceFilePath() != null
                && ownRoots.stream().anyMatch(site.sourceFilePath().toAbsolutePath().normalize()::startsWith);
    }

    private Map<NodeKey, Node> nodesOf(String path) {
        if (!path.equals(parsedPath)) {
            if (wideParser == null) {
                wideParser = factory.get();
            }
            CompilationUnit unit;
            try {
                unit = wideParser.parser().parse(workspaceRoot.resolve(path)).getResult().orElseThrow();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            wideParser.injector().inject(unit);
            Map<NodeKey, Node> byRange = new HashMap<>();
            unit.walk(node -> node.getRange()
                    .ifPresent(range -> byRange.putIfAbsent(new NodeKey(node.getClass(), range), node)));
            nodes = byRange;
            parsedPath = path;
        }
        return nodes;
    }
}
