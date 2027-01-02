package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.JavaDiagnosticCode;
import com.fukuemon.depwalk.javaanalyzer.analysis.attribution.AttributionResolver;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.AnalysisGapLedger;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteInventory;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.InjectedDeclarations;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteOutcomeLedger;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ProjectBytecodeMemberIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.WorkspaceSourceDeclarationIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.attribution.AttributionResult;
import com.fukuemon.depwalk.javaanalyzer.analysis.attribution.TypeSite;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EventListenerIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.SpringDiIndex;
import com.fukuemon.depwalk.javaanalyzer.protocol.MethodSymbol;
import com.fukuemon.depwalk.javaanalyzer.protocol.SourceLocation;

import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * AST を 1 ファイルずつ走査し、declared method / constructor / static initializer の
 * {@code methodSymbol} と、呼び出し式ごとの帰属型決定 + {@code callEdge} を {@link GraphAccumulator}
 * へ積み上げる。呼び出し先の型解決に AST ノードの identity が必要な場面
 * ({@link BinaryNames#forTypeLikeNode(Node)}) は、ファイルの visit 順序に依存しない純粋な構造計算で
 * 実装しているため、ファイル単位で 1 パス (declare + call-edge を同時に処理) で完結できる。
 *
 * <p>本クラスが持つのは、AST の走査、呼び出しの種類ごとの振り分け、method call と object creation と
 * 明示の constructor invocation の解決、call site の終端の ledger への記録である。call site 1 件に
 * つき必ず 1 つの終端 (emitted / excluded / diagnostic) を記録し、完全性 gate から漏らさない。
 *
 * <p>次の処理は持たず、それぞれの class に任せる。
 * <ul>
 *   <li>symbol の生成: {@link MethodSymbolFactory}
 *   <li>解決の失敗の分類: {@link UnresolvedCallClassifier} と {@link BytecodeRescue}
 *   <li>method reference と constructor reference の解決: {@link MethodReferenceResolver}
 *   <li>dispatch の候補の edge: {@link DispatchCandidateEdgeEmitter}
 *   <li>callable の実体への edge: {@link CallableInvocationEdgeEmitter}
 *   <li>Spring イベントの listener への edge: {@link EventEdgeEmitter}
 *   <li>診断の出力: {@link UnresolvedDiagnostics}
 * </ul>
 */
public final class CallGraphBuilder {

    private final Path workspaceRoot;
    private final SourceLocations sourceLocations;
    private final AttributionResolver attributionResolver;
    private final GraphAccumulator accumulator;
    private final ReachableOwners reachableOwners;
    private final MethodSymbolFactory methodSymbols;
    private final BytecodeRescue bytecodeRescue;
    private final UnresolvedCallClassifier unresolvedCallClassifier;
    private final EventEdgeEmitter eventEdges;
    private final DispatchCandidateEdgeEmitter dispatchCandidates;
    private final CallableInvocationEdgeEmitter callableInvocations;
    private final MethodReferenceResolver methodReferences;
    private final UnresolvedDiagnostics diagnostics;
    private final CallSiteOutcomeLedger ledger;
    private final AnalysisGapLedger gapLedger;
    private final SourceMethodIndex sourceMethodIndex;
    private final JavacCallIndex javacCallIndex;
    private final BuilderDefaults builderDefaults;
    private final WideResolution wide;
    /** 現在処理中 CU の workspace 相対 path ({@link #process} が設定する)。 */
    private String currentPath;
    /**
     * 抜けの diagnostic を出した宣言。同じ宣言は field 初期化子ごとに解決し直すため、
     * 件数が重ならないように覚える。AST を保持しないよう、file ごとに空にする。
     */
    private final Set<Node> reportedDeclarations = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * @param workspaceRoot source location を相対化する workspace root (絶対・正規化済み)
     * @param ledger call site ごとの終端 (emitted / excluded / diagnostic) を記録する完全性 gate 用 ledger。
     *     どの経路でも call site 1 件につき必ず 1 つの終端を commit する
     * @param gapLedger resolve できない宣言を、call site に属さない欠けとして記録する完全性 gate 用 ledger
     * @param declIndex workspace の source 宣言から型の所有 context と source location を引く索引。
     *     bytecode 救済の対象を workspace source を持つ型に限定する判定に使う
     * @param bytecodeIndex 呼び出し元 context の classpath 視点で bytecode member
     *     (method / constructor / field 型) を引く索引。source だけでは解決できない
     *     候補の救済に使う
     * @param reachableContextIds 自 context と Gradle project 依存で推移的に到達可能な context id の集合。
     *     救済候補の所有 context がこの集合に含まれない場合は救済を行わない
     * @param wide compile classpath の project に狭めた parser が解決できない呼び出しの解決し直し
     */
    public CallGraphBuilder(
            Path workspaceRoot,
            AttributionResolver attributionResolver,
            GraphAccumulator accumulator,
            SootUpTypeHierarchyIndex sootUpIndex,
            SourceMethodIndex sourceMethodIndex,
            SpringDiIndex.Result springResult,
            CallSiteOutcomeLedger ledger,
            AnalysisGapLedger gapLedger,
            WorkspaceSourceDeclarationIndex declIndex,
            ProjectBytecodeMemberIndex bytecodeIndex,
            Set<String> reachableContextIds,
            EventListenerIndex eventListenerIndex,
            CallablePassIndex callablePassIndex,
            JavacCallIndex javacCallIndex,
            WideResolution wide) {
        this.wide = wide;
        this.workspaceRoot = workspaceRoot;
        this.sourceLocations = new SourceLocations(workspaceRoot);
        this.attributionResolver = attributionResolver;
        this.accumulator = accumulator;
        this.reachableOwners = new ReachableOwners(declIndex, reachableContextIds);
        this.methodSymbols =
                new MethodSymbolFactory(accumulator, sourceLocations, sourceMethodIndex, reachableOwners);
        this.bytecodeRescue =
                new BytecodeRescue(sootUpIndex, declIndex, bytecodeIndex, reachableOwners);
        this.ledger = ledger;
        this.gapLedger = gapLedger;
        this.sourceMethodIndex = sourceMethodIndex;
        this.javacCallIndex = javacCallIndex;
        this.builderDefaults = new BuilderDefaults(bytecodeIndex);
        this.unresolvedCallClassifier = new UnresolvedCallClassifier(bytecodeRescue);
        this.diagnostics = new UnresolvedDiagnostics(accumulator, sourceLocations);
        this.eventEdges = new EventEdgeEmitter(
                accumulator,
                methodSymbols,
                sourceLocations,
                eventListenerIndex,
                reachableOwners,
                diagnostics,
                wide,
                () -> currentPath,
                this::edgeCallers);
        this.dispatchCandidates = new DispatchCandidateEdgeEmitter(
                accumulator,
                sootUpIndex,
                new SpringInjectionMatcher(springResult),
                methodSymbols,
                diagnostics,
                this::edgeCallers);
        this.callableInvocations = new CallableInvocationEdgeEmitter(
                accumulator,
                methodSymbols,
                sourceLocations,
                callablePassIndex,
                reachableOwners,
                diagnostics,
                this::edgeCallers);
        this.methodReferences = new MethodReferenceResolver(
                attributionResolver,
                methodSymbols,
                bytecodeRescue,
                unresolvedCallClassifier,
                diagnostics,
                dispatchCandidates,
                wide,
                reachableOwners,
                () -> currentPath,
                new Recorder());
    }

    /**
     * 1つの compilation unit を走査し、発見した node、edge、diagnostic を accumulator へ追加する。
     *
     * @param cu 解析対象の compilation unit。呼び出し後に参照は保持しない
     */
    public void process(CompilationUnit cu) {
        currentPath = cu.getStorage()
                .map(storage -> sourceLocations.recordPathOf(storage.getPath().toAbsolutePath().normalize()))
                .orElseThrow(() -> new IllegalStateException("compilation unit without storage path"));
        walk(cu, new WalkContext(null, List.of(), false));
        reportedDeclarations.clear();
        builderDefaults.forgetTypes();
    }

    // 呼び出しの種類ごとに処理を分けた class が、walk の文脈をそのまま受け取るため package-private にする。
    record WalkContext(Node enclosingTypeNode, List<String> callerMethodIds, boolean viaLambda) {
        WalkContext withCaller(List<String> callerIds) {
            return new WalkContext(enclosingTypeNode, callerIds, viaLambda);
        }

        WalkContext withEnclosingType(Node typeNode) {
            return new WalkContext(typeNode, List.of(), viaLambda);
        }

        WalkContext withViaLambda() {
            return new WalkContext(enclosingTypeNode, callerMethodIds, true);
        }
    }

    private void walk(Node node, WalkContext ctx) {
        if (node instanceof TypeDeclaration<?> td) {
            recurseChildren(node, ctx.withEnclosingType(td));
            return;
        }
        if (node instanceof MethodDeclaration md) {
            if (InjectedDeclarations.isInjected(md)) {
                // 注入宣言を source 宣言として emit すると、生成 member が source 由来の
                // methodSymbol (位置付き) を偽装する。caller として扱わず、呼び出し側から
                // emitBytecodeOnlyMember が出す bytecode-only member の出力の契約だけに載せる。
                return;
            }
            walkCallableDeclaration(
                    node,
                    ctx,
                    () -> methodSymbols.buildMethodSymbol(
                            AttributionResult.scopeInternal(BinaryNames.forTypeLikeNode(ctx.enclosingTypeNode())),
                            md.resolve()),
                    md.getNameAsString(),
                    "failed to resolve method declaration: " + md.getNameAsString(),
                    () -> CallSiteInventory.CallerIdentities.methodCallerId(ctx.enclosingTypeNode(), md, currentPath));
            return;
        }
        if (node instanceof ConstructorDeclaration cd) {
            if (InjectedDeclarations.isInjected(cd)) {
                // 注入 constructor は解決専用の標識 (method 側の walk skip と同じ理由)。
                return;
            }
            walkCallableDeclaration(
                    node,
                    ctx,
                    () -> methodSymbols.buildConstructorSymbol(
                            AttributionResult.scopeInternal(BinaryNames.forTypeLikeNode(ctx.enclosingTypeNode())),
                            cd.resolve()),
                    cd.getNameAsString(),
                    "failed to resolve constructor declaration: " + cd.getNameAsString(),
                    () -> CallSiteInventory.CallerIdentities.constructorCallerId(
                            ctx.enclosingTypeNode(), cd, currentPath));
            return;
        }
        if (node instanceof CompactConstructorDeclaration ccd) {
            // record の compact constructor (`record User(String name) { User { validate(); } }`)。
            // canonical constructor 扱いとし、signature は record component の erasure 型列にする。
            // JavaParser の CompactConstructorDeclaration#resolve() は未実装
            // (UnsupportedOperationException) なため、record の component 列から自前で計算する。
            walkCallableDeclaration(
                    node,
                    ctx,
                    () -> methodSymbols.buildCompactConstructorSymbol(ctx.enclosingTypeNode(), ccd),
                    ccd.getNameAsString(),
                    "failed to resolve compact constructor declaration: " + ccd.getNameAsString(),
                    () -> CallSiteInventory.CallerIdentities.compactConstructorCallerId(
                            ctx.enclosingTypeNode(), ccd, currentPath));
            return;
        }
        if (node instanceof InitializerDeclaration id) {
            walkInitializingMember(node, ctx, id.isStatic());
            return;
        }
        if (node instanceof FieldDeclaration fd) {
            walkInitializingMember(node, ctx, fd.isStatic());
            return;
        }
        if (node instanceof LambdaExpr) {
            recurseChildren(node, ctx.withViaLambda());
            return;
        }
        if (node instanceof MethodCallExpr mce) {
            processMethodCall(mce, ctx);
            recurseChildren(node, ctx);
            return;
        }
        if (node instanceof MethodReferenceExpr mre) {
            methodReferences.process(mre, ctx);
            recurseChildren(node, ctx);
            return;
        }
        if (node instanceof ObjectCreationExpr oce) {
            processObjectCreation(oce, ctx);
            for (Node argument : oce.getArguments()) {
                walk(argument, ctx);
            }
            oce.getScope().ifPresent(scope -> walk(scope, ctx));
            if (oce.getAnonymousClassBody().isPresent()) {
                WalkContext bodyCtx = ctx.withEnclosingType(oce);
                for (BodyDeclaration<?> member : oce.getAnonymousClassBody().get()) {
                    walk(member, bodyCtx);
                }
            }
            return;
        }
        if (node instanceof EnumConstantDeclaration constant && BinaryNames.hasClassBody(constant)) {
            // constraint: 定数の引数は enum の側、本体は定数の匿名クラスの側で走査する。
            constant.getAnnotations().forEach(annotation -> walk(annotation, ctx));
            constant.getArguments().forEach(argument -> walk(argument, ctx));
            WalkContext bodyCtx = ctx.withEnclosingType(constant);
            constant.getClassBody().forEach(member -> walk(member, bodyCtx));
            return;
        }
        if (node instanceof ExplicitConstructorInvocationStmt ecis) {
            processExplicitConstructorInvocation(ecis, ctx);
            for (Node argument : ecis.getArguments()) {
                walk(argument, ctx);
            }
            // qualified super (`expr.super(...)`) の outer 式内の call も辿る
            // (inventory の走査と対)。
            ecis.getExpression().ifPresent(expression -> walk(expression, ctx));
            return;
        }
        recurseChildren(node, ctx);
    }

    /**
     * 宣言 (method / constructor / compact constructor) を 1 件処理する。{@code symbolFactory} が
     * symbol を作れたら node として積み、その methodId を caller に子を辿る。例外で失敗した場合は
     * {@code failureMessage} の診断を出して宣言の欠けを ledger へ記録し、{@code fallbackCallerId}
     * (失敗時のみ評価する。宣言を解決できない site も完全性 gate から漏らさないための識別子) を
     * caller に子を辿る。
     */
    private void walkCallableDeclaration(
            Node node,
            WalkContext ctx,
            Supplier<MethodSymbol> symbolFactory,
            String declarationName,
            String failureMessage,
            Supplier<String> fallbackCallerId) {
        MethodSymbol symbol;
        try {
            symbol = symbolFactory.get();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            reportUnresolvedDeclaration(node, declarationName, failureMessage, e);
            recurseChildren(node, ctx.withCaller(List.of(fallbackCallerId.get())));
            return;
        }
        accumulator.addNode(symbol);
        recurseChildren(node, ctx.withCaller(List.of(symbol.methodId())));
    }

    /** 宣言の resolve の失敗を、warning の診断と、完全性 gate の対象になる ledger の欠けの両方に記録する。 */
    private void reportUnresolvedDeclaration(Node declNode, String declarationName, String message, Throwable failure) {
        if (reportedDeclarations.add(declNode)) {
            diagnostics.reportUnresolvedDeclaration(declNode, message);
        }
        gapLedger.recordUnresolvedDeclaration(
                JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(), currentPath, declNode, declarationName, failure);
    }

    /**
     * initializer block / field 初期化子を走査する。呼び出しを含まない member は caller を変えずに
     * 素通しし、含む場合だけ static は {@code <clinit>}、instance は囲み型の全 constructor を
     * caller として子を辿る。
     */
    private void walkInitializingMember(Node node, WalkContext ctx, boolean isStatic) {
        if (!containsAnyCall(node)) {
            recurseChildren(node, ctx);
            return;
        }
        if (isStatic) {
            String clinitId = methodSymbols.ensureStaticInitializerNode(ctx.enclosingTypeNode());
            recurseChildren(node, ctx.withCaller(List.of(clinitId)));
        } else {
            walkInstanceInitializingMember(node, ctx);
        }
    }

    private void walkInstanceInitializingMember(Node node, WalkContext ctx) {
        List<String> callers = constructorCallerIdsFor(ctx.enclosingTypeNode());
        WalkContext initializerContext = ctx.withCaller(callers);
        if (sourceConstructorsOf(ctx.enclosingTypeNode()).isEmpty()) {
            if (builderDefaults.runsInDefaultConstructor(ctx.enclosingTypeNode())) {
                accumulator.addSplitInitializer(callers.getFirst());
                collectInitializerCalls(node, callers, initializerContext);
            } else {
                walkInitializer(node, callers, initializerContext);
            }
            return;
        }
        List<String> resolvedCallers = callers.stream()
                .filter(caller -> !CallSiteInventory.CallerIdentities.isPlaceholder(caller))
                .toList();
        if (resolvedCallers.isEmpty()) {
            recurseChildren(node, initializerContext);
            return;
        }
        collectInitializerCalls(node, resolvedCallers, initializerContext);
    }

    private void collectInitializerCalls(Node node, List<String> callers, WalkContext ctx) {
        GraphAccumulator.InitializerCalls previous = accumulator.beginInitializerCalls(callers);
        try {
            walkInitializer(node, callers, ctx);
        } finally {
            accumulator.endInitializerCalls(previous);
        }
    }

    /** {@code @Builder.Default} の field は、初期化子を実行する constructor だけから線が出るように走査する。 */
    private void walkInitializer(Node node, List<String> callers, WalkContext ctx) {
        Node type = ctx.enclosingTypeNode();
        if (!(node instanceof FieldDeclaration declaration) || declaration.getVariables().stream()
                .allMatch(variable -> builderDefaults.defaultName(type, declaration, variable).isEmpty())) {
            recurseChildren(node, ctx);
            return;
        }
        addBuildMethods(BinaryNames.forTypeLikeNode(type));
        addGeneratedDefaultConstructor(type, callers);
        for (VariableDeclarator variable : declaration.getVariables()) {
            Optional<String> name = builderDefaults.defaultName(type, declaration, variable);
            if (name.isEmpty()) {
                walk(variable, ctx);
                continue;
            }
            GraphAccumulator.DefaultInitializer previous = accumulator.beginDefaultInitializer(
                    BinaryNames.forTypeLikeNode(type), name.get(), callers,
                    builderDefaults.runnerConstructorIds(type, name.get()));
            try {
                walk(variable, ctx);
            } finally {
                accumulator.endDefaultInitializer(previous);
            }
        }
    }

    /** {@code @Builder.Default} の初期化子を実行する builder の method を、呼び出しの有無によらず登録する。 */
    private void addBuildMethods(String ownerBinaryName) {
        WorkspaceSourceDeclarationIndex.TypeLocation owner = reachableOwners.find(ownerBinaryName).orElse(null);
        if (owner == null) {
            return;
        }
        for (BuilderDefaults.BuildMethod build : builderDefaults.buildMethodsOf(ownerBinaryName)) {
            accumulator.addRunnerMethod(buildMethodSymbol(owner, build), ownerBinaryName, build.fields());
        }
    }

    /**
     * classfile が無く、ソースの constructor と並んで生成される {@code <init>()} がある class では、その
     * constructor からも {@code @Builder.Default} の初期化子の線を出すように登録する。
     */
    private void addGeneratedDefaultConstructor(Node type, List<String> callers) {
        List<String> names = builderDefaults.generatedConstructorDefaults(type);
        if (names.isEmpty()) {
            return;
        }
        MethodSymbol constructor = methodSymbols.buildDefaultConstructorSymbol(type);
        if (!callers.contains(constructor.methodId())) {
            accumulator.addRunnerMethod(constructor, BinaryNames.forTypeLikeNode(type), names);
        }
    }

    private MethodSymbol buildMethodSymbol(
            WorkspaceSourceDeclarationIndex.TypeLocation owner, BuilderDefaults.BuildMethod build) {
        return bytecodeOnlySymbol(new BytecodeRescue.Rescue(
                owner, build.builderBinaryName(), build.name(), build.parameterTypes(), "method"));
    }

    private void recurseChildren(Node node, WalkContext ctx) {
        for (Node child : node.getChildNodes()) {
            walk(child, ctx);
        }
    }

    /** subtree に呼び出し式が 1 つでもあるか (最初の 1 件で打ち切る)。 */
    private boolean containsAnyCall(Node node) {
        return node.findFirst(MethodCallExpr.class).isPresent()
                || node.findFirst(ObjectCreationExpr.class).isPresent()
                || node.findFirst(ExplicitConstructorInvocationStmt.class).isPresent()
                || node.findFirst(MethodReferenceExpr.class).isPresent();
    }

    private void processMethodCall(MethodCallExpr mce, WalkContext ctx) {
        observeJavacSite(mce, CallSiteId.CallKind.METHOD_CALL);
        // event edge はこの call site の通常の終端への追加分: publishEvent 呼び出し自体は
        // 通常 external target として excluded 終端し、listener への edge は outcome
        // ledger の外で emit される。
        eventEdges.emit(mce, ctx);
        if (tryEmitFromJavac(mce, CallSiteId.CallKind.METHOD_CALL, ctx)) {
            return;
        }
        PreparedMethodCall prepared;
        try {
            prepared = prepareMethodCall(mce, ctx);
        } catch (RuntimeException | StackOverflowError e) {
            // resolve やシンボル構築に失敗した call は callable invocation 追跡の対象外
            // (CallableInvocationEdgeEmitter は解決済み宣言を前提とする)。
            ResolutionFailures.rethrowUnlessIsolable(e);
            prepared = wide.retry(currentPath, mce, node -> visibleOnly(prepareMethodCall(node, ctx), ctx));
            if (prepared == null) {
                recordResolutionFailure(
                        mce, CallSiteId.CallKind.METHOD_CALL, ctx,
                        unresolvedCallClassifier.classifyMethodCall(
                                mce, ctx.enclosingTypeNode(), e instanceof StackOverflowError),
                        new PendingDiagnostic(
                                "unresolved-method-call", mce.getNameAsString(),
                                () -> diagnostics.metadataOf(
                                        UnresolvedDiagnostics.PHASE_BYTECODE_RESCUE, e, mce.getScope().orElse(null),
                                        "implicit-this")));
                return;
            }
        }
        ResolvedMethodDeclaration resolved = prepared.resolved();
        SootUpTypeHierarchyIndex.MethodCandidate bytecodeOnly = prepared.bytecodeOnly();
        TypeSite receiverSite = prepared.receiverSite();
        AttributionResult attribution = prepared.attribution();
        MethodSymbol calleeSymbol = prepared.calleeSymbol();
        String dispatch = prepared.dispatch();
        callableInvocations.emit(prepared.node(), ctx, resolved);

        if (bytecodeOnly != null) {
            // 型名 scope の static call を instance の合成 / 注入 member で解決しない
            // (usage 経路は staticOnly を持たず、JavaParser は AST member の static 性を
            // 型名 scope で検査しないため、emit 前にここで検査する)。
            if (!bytecodeOnly.isStatic() && mce.getScope().isPresent()
                    && BytecodeRescue.isTypeNameScope(mce.getScope().get())) {
                reportAndCommitUnresolved(mce, CallSiteId.CallKind.METHOD_CALL, ctx,
                        "unresolved-method-call", mce.getNameAsString(),
                        diagnostics.metadataOf(
                                UnresolvedDiagnostics.PHASE_SYNTHESIS_STATIC_GUARD, null, mce.getScope().get(), null));
                return;
            }
            emitBytecodeOnlyMember(
                    mce, CallSiteId.CallKind.METHOD_CALL, ctx,
                    bytecodeOnly, bytecodeOnly.methodName(), "method");
            return;
        }
        if (attribution.isOmitted()) {
            commitExcluded(mce, CallSiteId.CallKind.METHOD_CALL, ctx, attribution);
            return;
        }

        SourceLocation callSite = emitResolvedEdge(
                mce, CallSiteId.CallKind.METHOD_CALL, ctx, calleeSymbol,
                CallEdgeMetadata.forCall(dispatch, ctx.viaLambda()));
        dispatchCandidates.emit(
                resolved,
                dispatch,
                receiverSite,
                prepared.node(),
                ctx,
                callSite,
                calleeSymbol.methodId());
    }

    private record PreparedMethodCall(
            MethodCallExpr node,
            ResolvedMethodDeclaration resolved,
            SootUpTypeHierarchyIndex.MethodCandidate bytecodeOnly,
            TypeSite receiverSite,
            AttributionResult attribution,
            MethodSymbol calleeSymbol,
            String dispatch) {
    }

    private PreparedMethodCall prepareMethodCall(MethodCallExpr mce, WalkContext ctx) {
        ResolvedMethodDeclaration resolved = mce.resolve();
        SootUpTypeHierarchyIndex.MethodCandidate bytecodeOnly = BytecodeOnlyDeclarations.methodCandidate(resolved);
        TypeSite receiverSite = null;
        AttributionResult attribution = null;
        MethodSymbol calleeSymbol = null;
        String dispatch = null;
        if (bytecodeOnly == null) {
            TypeSite declaringSite = AttributionSites.typeSiteOf(resolved.declaringType());
            receiverSite = AttributionSites.receiverSiteOf(mce, ctx.enclosingTypeNode(), resolved, declaringSite);
            attribution = attributionResolver.resolveMethod(declaringSite, receiverSite);
            if (!attribution.isOmitted()) {
                calleeSymbol = methodSymbols.buildMethodSymbol(attribution, resolved);
                dispatch = AttributionSites.dispatchOf(resolved);
            }
        }
        return new PreparedMethodCall(mce, resolved, bytecodeOnly, receiverSite, attribution, calleeSymbol, dispatch);
    }

    /** 解決し直した結果が見えない project の型を指すときは {@code null} にして捨てる。 */
    private PreparedMethodCall visibleOnly(PreparedMethodCall prepared, WalkContext ctx) {
        TypeSite declaringSite = AttributionSites.typeSiteOf(prepared.resolved().declaringType());
        return wide.hides(declaringSite, reachableOwners) ? null : prepared;
    }

    private record PreparedConstructorCall(
            AttributionResult attribution,
            SootUpTypeHierarchyIndex.MethodCandidate injectedCtor,
            MethodSymbol calleeSymbol) {
    }

    private void processObjectCreation(ObjectCreationExpr oce, WalkContext ctx) {
        observeJavacSite(oce, CallSiteId.CallKind.OBJECT_CREATION);
        if (oce.getAnonymousClassBody().isPresent()) {
            addAnonymousInitializerRun(oce, ctx);
        }
        boolean javaParserFirst = isAnonymousObjectSubclass(oce);
        if (!javaParserFirst && tryEmitFromJavac(oce, CallSiteId.CallKind.OBJECT_CREATION, ctx)) {
            return;
        }
        PreparedConstructorCall prepared;
        try {
            prepared = prepareConstructorCall(oce.resolve());
        } catch (RuntimeException | StackOverflowError e) {
            ResolutionFailures.rethrowUnlessIsolable(e);
            if (javaParserFirst && tryEmitFromJavac(oce, CallSiteId.CallKind.OBJECT_CREATION, ctx)) {
                return;
            }
            prepared = wide.retry(currentPath, oce, node -> visibleConstructorCall(node.resolve()));
            if (prepared == null) {
                recordResolutionFailure(
                        oce, CallSiteId.CallKind.OBJECT_CREATION, ctx,
                        unresolvedCallClassifier.classifyObjectCreation(oce, e instanceof StackOverflowError),
                        new PendingDiagnostic(
                                "unresolved-constructor-call", oce.getTypeAsString(),
                                () -> diagnostics.metadataOf(
                                        UnresolvedDiagnostics.PHASE_BYTECODE_RESCUE, e, oce.getScope().orElse(null),
                                        "none")));
                return;
            }
        }
        emitConstructorCall(prepared, oce, ctx, CallSiteId.CallKind.OBJECT_CREATION);
    }

    /**
     * 匿名クラスの生成は、呼び出し先が親の constructor でも匿名クラスの初期化子を実行する。
     * 呼び出し先の解決より前に登録し、解決できない呼び出しと scope の外の親でも線を足せるようにする。
     */
    private void addAnonymousInitializerRun(ObjectCreationExpr oce, WalkContext ctx) {
        String initializerId = CallSiteInventory.CallerIdentities.defaultConstructorId(oce);
        SourceLocation callSite = sourceLocations.sourceLocationOf(oce);
        Map<String, Object> metadata = CallEdgeMetadata.forCall(null, ctx.viaLambda());
        // constraint: 線を足さないときに <clinit> の node が残らないように、node は線と一緒に登録する。
        MethodSymbol staticInitializer = ctx.callerMethodIds().isEmpty() && ctx.enclosingTypeNode() != null
                ? methodSymbols.buildStaticInitializerSymbol(ctx.enclosingTypeNode())
                : null;
        for (String callerId : ledgerCallers(oce, ctx)) {
            if (!CallSiteInventory.CallerIdentities.isPlaceholder(callerId)) {
                accumulator.addInitializerRun(
                        CallSiteInventory.of(oce, currentPath, CallSiteId.CallKind.OBJECT_CREATION, callerId),
                        new GraphAccumulator.Initializer(initializerId, currentPath),
                        callSite, metadata, staticInitializer);
            }
        }
    }

    /**
     * interface を実装する匿名クラスの生成 ({@code new Object() {}} を含む) かを返す。javac はこの生成を
     * {@code Object} の constructor に解決して線を除外するので、匿名クラスの constructor への線を出す
     * JavaParser の解決を先に使う。
     */
    private boolean isAnonymousObjectSubclass(ObjectCreationExpr oce) {
        if (oce.getAnonymousClassBody().isEmpty()) {
            return false;
        }
        JavacCallIndex.SiteKey key = siteKeyOf(oce, CallSiteId.CallKind.OBJECT_CREATION);
        return key != null && javacCallIndex.find(key)
                .map(call -> "java.lang.Object".equals(call.declaringTypeBinaryName()))
                .orElse(false);
    }

    private void processExplicitConstructorInvocation(ExplicitConstructorInvocationStmt ecis, WalkContext ctx) {
        observeJavacSite(ecis, CallSiteId.CallKind.EXPLICIT_CONSTRUCTOR_INVOCATION);
        if (tryEmitFromJavac(ecis, CallSiteId.CallKind.EXPLICIT_CONSTRUCTOR_INVOCATION, ctx)) {
            return;
        }
        PreparedConstructorCall prepared;
        try {
            prepared = prepareConstructorCall(ecis.resolve());
        } catch (RuntimeException | StackOverflowError e) {
            ResolutionFailures.rethrowUnlessIsolable(e);
            prepared = wide.retry(currentPath, ecis, node -> visibleConstructorCall(node.resolve()));
            if (prepared == null) {
                recordResolutionFailure(
                        ecis, CallSiteId.CallKind.EXPLICIT_CONSTRUCTOR_INVOCATION, ctx,
                        unresolvedCallClassifier.classifyExplicitConstructorInvocation(
                                ecis, ctx.enclosingTypeNode(), e instanceof StackOverflowError),
                        new PendingDiagnostic(
                                "unresolved-constructor-call", ecis.isThis() ? "this" : "super",
                                () -> diagnostics.metadataOf(
                                        UnresolvedDiagnostics.PHASE_BYTECODE_RESCUE, e, null,
                                        ecis.isThis() ? "this" : "super")));
                return;
            }
        }
        emitConstructorCall(prepared, ecis, ctx, CallSiteId.CallKind.EXPLICIT_CONSTRUCTOR_INVOCATION);
    }

    /** 解決し直した constructor の型が見えない project にあるときは {@code null} にして捨てる。 */
    private PreparedConstructorCall visibleConstructorCall(ResolvedConstructorDeclaration resolved) {
        return wide.hides(AttributionSites.typeSiteOf(resolved.declaringType()), reachableOwners)
                ? null
                : prepareConstructorCall(resolved);
    }

    private PreparedConstructorCall prepareConstructorCall(ResolvedConstructorDeclaration resolved) {
        // 注入 constructor でも attribution (scope 除外の理由分類) は通常経路と同じに
        // 保ち、除外理由が注入の有無で変わらないようにする。
        TypeSite declaringSite = AttributionSites.typeSiteOf(resolved.declaringType());
        AttributionResult attribution = attributionResolver.resolveConstructor(declaringSite);
        if (attribution.isOmitted()) {
            return new PreparedConstructorCall(attribution, null, null);
        }
        SootUpTypeHierarchyIndex.MethodCandidate injectedCtor = BytecodeOnlyDeclarations.constructorCandidate(resolved);
        if (injectedCtor != null) {
            return new PreparedConstructorCall(attribution, injectedCtor, null);
        }
        MethodSymbol calleeSymbol = methodSymbols.buildConstructorSymbol(attribution, resolved);
        return new PreparedConstructorCall(attribution, null, calleeSymbol);
    }

    private void emitConstructorCall(
            PreparedConstructorCall prepared, Node callNode, WalkContext ctx, CallSiteId.CallKind kind) {
        if (prepared.attribution().isOmitted()) {
            commitExcluded(callNode, kind, ctx, prepared.attribution());
            return;
        }
        if (prepared.injectedCtor() != null) {
            emitBytecodeOnlyMember(
                    callNode, kind, ctx, prepared.injectedCtor(), MethodIds.CONSTRUCTOR_TOKEN, "constructor");
            return;
        }
        emitResolvedEdge(callNode, kind, ctx, prepared.calleeSymbol(), CallEdgeMetadata.forCall(null, ctx.viaLambda()));
    }

    /** ledger 用の実効 caller (caller 不在の site は <clinit> / placeholder へ帰着)。 */
    private List<String> ledgerCallers(Node callNode, WalkContext ctx) {
        return CallSiteInventory.CallerIdentities.effectiveCallers(
                ctx.callerMethodIds(), ctx.enclosingTypeNode(), callNode, currentPath);
    }

    /** edge 出力に使える caller (placeholder を除外し、caller 不在時は <clinit> node を保証する)。 */
    private List<String> edgeCallers(Node callNode, WalkContext ctx) {
        List<String> callers = ledgerCallers(callNode, ctx);
        // enum constant 引数など member 外の call は <clinit> caller で edge 化する
        // (caller ごとに変わらない条件なのでループ外で判定する)。
        boolean needsStaticInitializer = ctx.callerMethodIds().isEmpty() && ctx.enclosingTypeNode() != null;
        List<String> result = new ArrayList<>();
        for (String caller : callers) {
            if (CallSiteInventory.CallerIdentities.isPlaceholder(caller)) {
                continue;
            }
            if (needsStaticInitializer) {
                methodSymbols.ensureStaticInitializerNode(ctx.enclosingTypeNode());
            }
            result.add(caller);
        }
        return result;
    }

    private void commitEmitted(Node callNode, CallSiteId.CallKind kind, WalkContext ctx) {
        List<String> callers = ledgerCallers(callNode, ctx);
        if (callers.stream().anyMatch(CallSiteInventory.CallerIdentities::isPlaceholder)) {
            diagnostics.reportUnresolvedCaller(callNode);
        }
        for (String caller : callers) {
            if (CallSiteInventory.CallerIdentities.isPlaceholder(caller)) {
                // caller 宣言が resolve できない site は edge を出力できないため、
                // emitted でなく primary diagnostic として完全性 gate に残す。
                // 診断 metadata は「call 解決の失敗段階」を表すため、
                // caller 宣言側の失敗であるこの経路には意図的に付けない
                // (details の 4 項目は解決失敗系 reason にのみ載る)。
                ledger.commitDiagnostic(
                        CallSiteInventory.of(callNode, currentPath, kind, caller),
                        JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(),
                        "unresolved-caller",
                        null,
                        null);
                continue;
            }
            ledger.commitEmitted(CallSiteInventory.of(callNode, currentPath, kind, caller));
        }
    }

    private void commitExcluded(Node callNode, CallSiteId.CallKind kind, WalkContext ctx, AttributionResult attribution) {
        String reason = attribution.outcome() == AttributionResult.Outcome.OMIT_EXCLUDED
                ? CallSiteOutcomeLedger.REASON_LIFT_EXCLUDED_PACKAGE
                : CallSiteOutcomeLedger.REASON_EXTERNAL_TARGET;
        for (String caller : ledgerCallers(callNode, ctx)) {
            ledger.commitExcluded(CallSiteInventory.of(callNode, currentPath, kind, caller), reason);
        }
    }

    /** attribution を経ない external-target の明示除外 commit (field 補完経路)。 */
    private void commitExcludedExternal(Node callNode, CallSiteId.CallKind kind, WalkContext ctx) {
        for (String caller : ledgerCallers(callNode, ctx)) {
            ledger.commitExcluded(
                    CallSiteInventory.of(callNode, currentPath, kind, caller),
                    CallSiteOutcomeLedger.REASON_EXTERNAL_TARGET);
        }
    }

    /**
     * 解決できた callee を node として積み、caller ごとの edge を足して emitted を記録する。
     *
     * @return edge に付けた call site の位置。dispatch の候補の edge にも同じ位置を使う
     */
    private SourceLocation emitResolvedEdge(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx, MethodSymbol calleeSymbol,
            Map<String, Object> edgeMetadata) {
        accumulator.addNode(calleeSymbol);
        SourceLocation callSite = sourceLocations.sourceLocationOf(callNode);
        for (String callerId : edgeCallers(callNode, ctx)) {
            accumulator.addEdge(callerId, calleeSymbol.methodId(), callSite, edgeMetadata);
            addInitializerRun(CallSiteInventory.of(callNode, currentPath, kind, callerId),
                    calleeSymbol.methodId(), callSite, edgeMetadata);
        }
        commitEmitted(callNode, kind, ctx);
        return callSite;
    }

    /** 解決できなかった call site を、streaming する diagnostic と ledger の終端の両方に記録する。 */
    private void reportAndCommitUnresolved(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx, String reason, String target,
            Map<String, Object> diagnosticMetadata) {
        diagnostics.reportUnresolved(callNode, ctx.callerMethodIds(), diagnosticMetadata);
        commitDiagnostic(callNode, kind, ctx, reason, target, diagnosticMetadata);
    }

    /**
     * resolve できなかった call site を、分類の結果に応じて救済した member の edge、external の除外、
     * diagnostic のどれかで記録する。
     */
    private void recordResolutionFailure(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx,
            UnresolvedCallClassifier.Classification classification, PendingDiagnostic pending) {
        switch (classification) {
            case UnresolvedCallClassifier.Rescued rescued ->
                    emitRescuedCall(callNode, kind, ctx, rescued.rescue());
            case UnresolvedCallClassifier.External _ -> commitExcludedExternal(callNode, kind, ctx);
            case UnresolvedCallClassifier.Unresolved _ -> reportAndCommitUnresolved(
                    callNode, kind, ctx, pending.reason(), pending.target(), pending.metadata().get());
        }
    }

    private void commitDiagnostic(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx, String reason, String target,
            Map<String, Object> diagnosticMetadata) {
        for (String caller : ledgerCallers(callNode, ctx)) {
            ledger.commitDiagnostic(
                    CallSiteInventory.of(callNode, currentPath, kind, caller),
                    JavaDiagnosticCode.JAVA_UNRESOLVED_SYMBOL.code(),
                    reason,
                    target,
                    null,
                    diagnosticMetadata);
        }
    }

    /** {@link MethodReferenceResolver} に、この builder の ledger への記録を使わせる。 */
    private final class Recorder implements MethodReferenceResolver.CallSiteRecorder {

        @Override
        public SourceLocation emitResolvedEdge(
                Node callNode, CallSiteId.CallKind kind, WalkContext ctx, MethodSymbol calleeSymbol,
                Map<String, Object> edgeMetadata) {
            return CallGraphBuilder.this.emitResolvedEdge(callNode, kind, ctx, calleeSymbol, edgeMetadata);
        }

        @Override
        public void commitExcluded(
                Node callNode, CallSiteId.CallKind kind, WalkContext ctx, AttributionResult attribution) {
            CallGraphBuilder.this.commitExcluded(callNode, kind, ctx, attribution);
        }

        @Override
        public void recordResolutionFailure(
                Node callNode, CallSiteId.CallKind kind, WalkContext ctx,
                UnresolvedCallClassifier.Classification classification, PendingDiagnostic pending) {
            CallGraphBuilder.this.recordResolutionFailure(callNode, kind, ctx, classification, pending);
        }

        @Override
        public void reportAndCommitUnresolved(
                Node callNode, CallSiteId.CallKind kind, WalkContext ctx, String reason, String target,
                Map<String, Object> diagnosticMetadata) {
            CallGraphBuilder.this.reportAndCommitUnresolved(callNode, kind, ctx, reason, target, diagnosticMetadata);
        }

        @Override
        public void emitBytecodeOnlyMember(
                Node callNode, CallSiteId.CallKind kind, WalkContext ctx,
                SootUpTypeHierarchyIndex.MethodCandidate candidate, String nameToken, String symbolKind) {
            CallGraphBuilder.this.emitBytecodeOnlyMember(callNode, kind, ctx, candidate, nameToken, symbolKind);
        }

        @Override
        public void emitRescuedCall(
                Node callNode, CallSiteId.CallKind kind, WalkContext ctx, BytecodeRescue.Rescue rescue) {
            CallGraphBuilder.this.emitRescuedCall(callNode, kind, ctx, rescue);
        }

        @Override
        public void observeJavacSite(Node callNode, CallSiteId.CallKind kind) {
            CallGraphBuilder.this.observeJavacSite(callNode, kind);
        }

        @Override
        public boolean tryEmitFromJavac(Node callNode, CallSiteId.CallKind kind, WalkContext ctx) {
            return CallGraphBuilder.this.tryEmitFromJavac(callNode, kind, ctx);
        }
    }

    private JavacCallIndex.SiteKey siteKeyOf(Node callNode, CallSiteId.CallKind kind) {
        Range range = callNode.getRange().orElse(null);
        if (range == null) {
            return null;
        }
        return new JavacCallIndex.SiteKey(
                currentPath,
                range.begin.line,
                range.begin.column,
                range.end.line,
                range.end.column,
                kind);
    }

    private void observeJavacSite(Node callNode, CallSiteId.CallKind kind) {
        if (!javacCallIndex.isAvailable()) {
            return;
        }
        JavacCallIndex.SiteKey key = siteKeyOf(callNode, kind);
        if (key != null) {
            javacCallIndex.observeSite(key);
        }
    }

    /**
     * call site を javac 索引の解決結果で出力する。JavaParser の解決と救済より先に呼び、{@code false} の
     * ときだけ JavaParser の解決へ進む。ここで出た例外は捕まえず、解析の失敗にする。
     * 生成 member スタブは {@code project-bytecode} 契約で出力し、実ソース宣言は宣言位置経由で
     * {@link SourceMethodIndex} へ結び付けて {@link BinaryNames} 規則の methodId を維持する。
     */
    private boolean tryEmitFromJavac(Node callNode, CallSiteId.CallKind kind, WalkContext ctx) {
        if (!javacCallIndex.isAvailable()) {
            return false;
        }
        JavacCallIndex.SiteKey key = siteKeyOf(callNode, kind);
        if (key == null) {
            return false;
        }
        if (javacCallIndex.hasUnknownTarget(key)) {
            reportUnknownTarget(callNode, kind, ctx);
            return true;
        }
        JavacCallIndex.ResolvedCall resolved = javacCallIndex.find(key).orElse(null);
        // constraint: 依存をたどった範囲の javac は、見えない型を読んで overload を選ぶことがある。
        if (resolved == null || javacCallIndex.isReachableOnly(key) && wide.mistakes(currentPath, callNode)) {
            return false;
        }
        // constraint: 依存をたどった範囲の javac は、見える型だけが override する Object の method を Object で返す。
        if (javacCallIndex.isReachableOnly(key) && callNode instanceof MethodReferenceExpr reference
                && "java.lang.Object".equals(resolved.declaringTypeBinaryName())
                && ScopeAgreement.soleOverride(reference).isPresent()) {
            return false;
        }
        if (resolved.arrayConstructorReference()) {
            commitExcludedExternal(callNode, kind, ctx);
            return true;
        }
        if (!resolved.constructor()) {
            recordBuildCall(callNode, kind, ctx, resolved);
        }
        if (resolved.generatedStub()) {
            String nameToken = resolved.constructor() ? MethodIds.CONSTRUCTOR_TOKEN : resolved.methodName();
            String symbolKind = resolved.constructor() ? "constructor" : "method";
            SootUpTypeHierarchyIndex.MethodCandidate candidate = new SootUpTypeHierarchyIndex.MethodCandidate(
                    resolved.declaringTypeBinaryName(),
                    nameToken,
                    resolved.erasedParameterTypes(),
                    null,
                    "static".equals(resolved.dispatch()));
            emitBytecodeOnlyMember(callNode, kind, ctx, candidate, nameToken, symbolKind);
            return true;
        }

        // 宣言位置で SourceMethodIndex にヒットすれば BinaryNames 規則の宣言型名を優先する。
        MethodSymbol locatedSource = sourceMethodIndex.findByLocation(resolved.declarationLocation()).orElse(null);
        String declaringBinaryName = locatedSource != null
                ? declaringBinaryNameOf(locatedSource)
                : resolved.declaringTypeBinaryName();
        TypeSite declaringSite = javacTypeSite(declaringBinaryName, resolved.declaringSourceFile());

        if (resolved.constructor()) {
            AttributionResult attribution = attributionResolver.resolveConstructor(declaringSite);
            if (attribution.isOmitted()) {
                commitExcluded(callNode, kind, ctx, attribution);
                return true;
            }
            MethodSymbol calleeSymbol = locatedSource != null
                    ? locatedSource
                    : methodSymbols.buildJavacConstructorSymbol(attribution, resolved);
            Map<String, Object> edgeMetadata = kind == CallSiteId.CallKind.METHOD_REFERENCE
                    ? CallEdgeMetadata.forMethodReference(null, ctx.viaLambda())
                    : CallEdgeMetadata.forCall(null, ctx.viaLambda());
            emitResolvedEdge(callNode, kind, ctx, calleeSymbol, edgeMetadata);
            return true;
        }

        if (callNode instanceof MethodCallExpr mce) {
            callableInvocations.emitForJavac(mce, ctx, resolved.functionalInterfaceSam());
        }
        TypeSite receiverSite = resolved.receiverBinaryName() != null
                ? javacTypeSite(resolved.receiverBinaryName(), resolved.receiverSourceFile())
                : null;
        AttributionResult attribution = attributionResolver.resolveMethod(declaringSite, receiverSite);
        if (attribution.isOmitted()) {
            commitExcluded(callNode, kind, ctx, attribution);
            return true;
        }
        MethodSymbol calleeSymbol = attribution.outcome() == AttributionResult.Outcome.SCOPE_INTERNAL && locatedSource != null
                ? locatedSource
                : methodSymbols.buildJavacMethodSymbol(attribution, resolved);
        Map<String, Object> edgeMetadata = kind == CallSiteId.CallKind.METHOD_REFERENCE
                ? CallEdgeMetadata.forMethodReference(resolved.dispatch(), ctx.viaLambda())
                : CallEdgeMetadata.forCall(resolved.dispatch(), ctx.viaLambda());
        SourceLocation callSite = emitResolvedEdge(callNode, kind, ctx, calleeSymbol, edgeMetadata);
        dispatchCandidates.emit(
                declaringBinaryName,
                resolved.methodName(),
                resolved.erasedParameterTypes(),
                resolved.dispatch(),
                receiverSite,
                resolved.receiverTypeConstraints(),
                callNode,
                ctx,
                callSite,
                calleeSymbol.methodId());
        return true;
    }

    /**
     * {@code @Builder.Default} の初期化子を実行する builder の method の呼び出しを、線を足す候補に控える。
     * 台帳の区分は変えない。
     */
    private void recordBuildCall(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx, JavacCallIndex.ResolvedCall resolved) {
        String builder = resolved.declaringTypeBinaryName();
        BuilderDefaults.BuildMethod build = builderDefaults
                .buildMethod(builder, resolved.methodName(), resolved.erasedParameterTypes())
                .orElse(null);
        if (build == null) {
            return;
        }
        WorkspaceSourceDeclarationIndex.TypeLocation owner =
                reachableOwners.find(build.ownerBinaryName()).orElse(null);
        if (owner == null) {
            return;
        }
        MethodSymbol callee = buildMethodSymbol(owner, build);
        // constraint: builder をソースに書いた形は、生成 member の経路が呼び出し元からの線を出す。
        boolean addsCallerEdge = reachableOwners.find(builder).isEmpty();
        SourceLocation callSite = sourceLocations.sourceLocationOf(callNode);
        Map<String, Object> metadata = bytecodeOnlyEdgeMetadata(kind, ctx);
        MethodSymbol staticInitializer = ctx.callerMethodIds().isEmpty() && ctx.enclosingTypeNode() != null
                ? methodSymbols.buildStaticInitializerSymbol(ctx.enclosingTypeNode())
                : null;
        for (String callerId : ledgerCallers(callNode, ctx)) {
            if (!CallSiteInventory.CallerIdentities.isPlaceholder(callerId)) {
                accumulator.addBuildCall(
                        CallSiteInventory.of(callNode, currentPath, kind, callerId), callSite, metadata,
                        staticInitializer, callee, build.ownerBinaryName(), build.fields(), addsCallerEdge);
            }
        }
    }

    /** JavaParser の解決と救済に渡すと誤った呼び出し先になり得る呼び出しを、診断に残す。 */
    private void reportUnknownTarget(Node callNode, CallSiteId.CallKind kind, WalkContext ctx) {
        String reason;
        String target;
        Expression scope;
        if (callNode instanceof MethodReferenceExpr reference) {
            reason = "unresolved-method-reference";
            target = reference.getIdentifier();
            scope = reference.getScope();
        } else if (callNode instanceof ObjectCreationExpr creation) {
            reason = "unresolved-constructor-call";
            target = creation.getTypeAsString();
            scope = creation.getScope().orElse(null);
        } else {
            MethodCallExpr call = (MethodCallExpr) callNode;
            reason = "unresolved-method-call";
            target = call.getNameAsString();
            scope = call.getScope().orElse(null);
        }
        reportAndCommitUnresolved(callNode, kind, ctx, reason, target, diagnostics.metadataOf(
                UnresolvedDiagnostics.PHASE_GENERATED_MEMBER_GUARD, null, scope, "implicit-this"));
    }

    private TypeSite javacTypeSite(String binaryName, Path sourceFile) {
        if (sourceFile != null) {
            return new TypeSite(binaryName, sourceFile);
        }
        Path resolvedFromIndex = reachableOwners.find(binaryName)
                .map(loc -> workspaceRoot.resolve(loc.path()).normalize())
                .orElse(null);
        return new TypeSite(binaryName, resolvedFromIndex);
    }

    private static String declaringBinaryNameOf(MethodSymbol symbol) {
        String signature = symbol.signature();
        int hash = signature.indexOf('#');
        return hash > 0 ? signature.substring(0, hash) : signature;
    }

    /**
     * solver が合成した、または AST へ注入した bytecode-only member に解決した call site を、
     * 救済した member と同じ出力契約 (sourceLocation を省き、owner の位置を metadata に置き、
     * edge に calleeOrigin を付ける) で emit する。owner が scope の外なら external として除外する。
     *
     * @param nameToken method は candidate の method 名、constructor は
     *     {@link MethodIds#CONSTRUCTOR_TOKEN}
     * @param symbolKind {@code "method"} または {@code "constructor"}
     */
    private void emitBytecodeOnlyMember(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx,
            SootUpTypeHierarchyIndex.MethodCandidate candidate, String nameToken, String symbolKind) {
        BytecodeRescue.Rescue rescue = bytecodeOnlyRescue(candidate, nameToken, symbolKind);
        if (rescue == null) {
            // solver からは見えても宣言索引に載らない owner は、include と exclude で外した file の型であり、
            // 解析の失敗ではないので fatal にしない。
            commitExcludedExternal(callNode, kind, ctx);
            return;
        }
        emitBytecodeOnlyCall(callNode, kind, ctx, rescue);
    }

    /**
     * 合成 / 注入の bytecode-only member を、救済した member と同じ形の {@link BytecodeRescue.Rescue} にする。
     * owner が scope 外 (include/exclude で除外された file の型など、solver からは
     * 見えるが宣言索引に載らない型) の場合は null を返す。
     */
    private BytecodeRescue.Rescue bytecodeOnlyRescue(
            SootUpTypeHierarchyIndex.MethodCandidate candidate, String nameToken, String symbolKind) {
        WorkspaceSourceDeclarationIndex.TypeLocation owner =
                bytecodeRescue.reachableOwner(candidate).orElse(null);
        if (owner == null) {
            return null;
        }
        return new BytecodeRescue.Rescue(
                owner,
                candidate.declaringType(),
                nameToken,
                candidate.parameterTypes(),
                symbolKind);
    }

    /**
     * 救済で採用した member を出力し、emitted を記録する。ソースに宣言があれば、宣言の node と通常の
     * edge にし、実装の候補の edge も足す。無ければ bytecode だけにある member の形にする。
     */
    private void emitRescuedCall(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx, BytecodeRescue.Rescue rescue) {
        SourceMethodIndex.DeclaredMember declared = sourceMethodIndex
                .findDeclaredMember(rescue.declaringType(), rescue.methodNameToken(), rescue.parameterTypes())
                .orElse(null);
        if (declared == null) {
            emitBytecodeOnlyCall(callNode, kind, ctx, rescue);
            return;
        }
        Map<String, Object> metadata = kind == CallSiteId.CallKind.METHOD_REFERENCE
                ? CallEdgeMetadata.forMethodReference(declared.dispatch(), ctx.viaLambda())
                : CallEdgeMetadata.forCall(declared.dispatch(), ctx.viaLambda());
        SourceLocation callSite = emitResolvedEdge(callNode, kind, ctx, declared.symbol(), metadata);
        if (declared.dispatch() == null) {
            return;
        }
        dispatchCandidates.emit(
                rescue.declaringType(),
                rescue.methodNameToken(),
                rescue.parameterTypes(),
                declared.dispatch(),
                // 救済は owner の classfile が宣言する member だけを採るので、receiver の型は宣言型と同じになる。
                null,
                List.of(),
                callNode,
                ctx,
                callSite,
                declared.symbol().methodId());
    }

    /** bytecode だけにある member を node と edge として出力し、emitted を記録する。 */
    private void emitBytecodeOnlyCall(
            Node callNode, CallSiteId.CallKind kind, WalkContext ctx, BytecodeRescue.Rescue rescue) {
        MethodSymbol symbol = bytecodeOnlySymbol(rescue);
        String methodId = symbol.methodId();
        accumulator.addNode(symbol);

        Map<String, Object> metadata = bytecodeOnlyEdgeMetadata(kind, ctx);
        SourceLocation callSite = sourceLocations.sourceLocationOf(callNode);
        if (MethodIds.CONSTRUCTOR_TOKEN.equals(rescue.methodNameToken())) {
            accumulator.addClassOnlyConstructor(methodId);
        }
        for (String callerId : edgeCallers(callNode, ctx)) {
            accumulator.addEdge(callerId, methodId, callSite, metadata);
            addInitializerRun(CallSiteInventory.of(callNode, currentPath, kind, callerId),
                    methodId, callSite, metadata);
        }
        commitEmitted(callNode, kind, ctx);
    }

    private MethodSymbol bytecodeOnlySymbol(BytecodeRescue.Rescue rescue) {
        String signature = MethodIds.signature(
                rescue.declaringType(), rescue.methodNameToken(), rescue.parameterTypes());
        String methodId = MethodIds.methodId(signature);
        WorkspaceSourceDeclarationIndex.TypeLocation owner = rescue.owner();
        if (owner.path() == null) {
            throw new IllegalStateException(
                    "adopted a bytecode-only member without a constructible owner location: " + methodId);
        }
        String qualifiedName = rescue.declaringType().replace('$', '.') + "." + rescue.methodNameToken();
        Map<String, Object> symbolMetadata = new LinkedHashMap<>();
        symbolMetadata.put("declarationOrigin", "project-bytecode");
        symbolMetadata.put("sourceAnchor", "owner-type");
        Map<String, Object> ownerLocation = new LinkedHashMap<>();
        ownerLocation.put("path", owner.path());
        ownerLocation.put("startLine", owner.beginLine());
        symbolMetadata.put("ownerSourceLocation", ownerLocation);
        // 定義位置を偽装しない: sourceLocation は省略し、owner 位置は metadata へ分離する。
        return MethodSymbol.of(
                methodId, "java", rescue.symbolKind(), qualifiedName, signature, null, symbolMetadata);
    }

    private static Map<String, Object> bytecodeOnlyEdgeMetadata(CallSiteId.CallKind kind, WalkContext ctx) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("calleeOrigin", "project-bytecode-member");
        if (ctx.viaLambda()) {
            metadata.put("viaLambda", true);
        }
        if (kind == CallSiteId.CallKind.METHOD_REFERENCE) {
            metadata.put("viaMethodReference", true);
        }
        return metadata;
    }

    /**
     * {@code calleeId} が引数のある constructor のとき、同じクラスの初期化子を置いた {@code <init>()} も
     * 実行される呼び出しとして登録する。{@code <init>()} が初期化子を置いた node かどうかは、
     * 呼び出し先のクラスの走査が後になることがあるので、線を足すときに確認する。
     * {@code calleeId} が {@code <init>()} のときは、この式の線が出ていることを登録する。
     */
    private void addInitializerRun(
            CallSiteId site, String calleeId, SourceLocation callSite, Map<String, Object> calleeMetadata) {
        int parameters = calleeId.indexOf("#" + MethodIds.CONSTRUCTOR_TOKEN + "(");
        if (parameters < 0) {
            return;
        }
        String initializerId = calleeId.substring(0, parameters) + "#" + MethodIds.CONSTRUCTOR_TOKEN + "()";
        if (initializerId.equals(calleeId)) {
            accumulator.addInitializerEdge(site, calleeId);
            return;
        }
        Map<String, Object> metadata = null;
        if (calleeMetadata != null) {
            metadata = new LinkedHashMap<>(calleeMetadata);
            // constraint: 足す線の呼び出し先はソースに由来するので、呼び出し先の由来は写さない。
            metadata.remove("calleeOrigin");
            metadata = metadata.isEmpty() ? null : metadata;
        }
        accumulator.addInitializerRun(
                site, new GraphAccumulator.Initializer(initializerId, null), callSite, metadata, null);
    }

    private static List<ConstructorDeclaration> sourceConstructorsOf(Node enclosingType) {
        List<ConstructorDeclaration> constructors = new ArrayList<>();
        for (Node member : BinaryNames.membersOf(enclosingType)) {
            // 注入 constructor は caller 帰属に数えない (source 宣言の帰属集合を
            // 注入で変えない。inventory は注入前 AST を数えるため対称になる)。
            if (member instanceof ConstructorDeclaration cd
                    && !InjectedDeclarations.isInjected(cd)) {
                constructors.add(cd);
            }
        }
        return constructors;
    }

    private List<String> constructorCallerIdsFor(Node enclosingType) {
        List<ConstructorDeclaration> constructors = sourceConstructorsOf(enclosingType);
        if (constructors.isEmpty()) {
            String initializerId = methodSymbols.ensureDefaultConstructorNode(enclosingType);
            accumulator.addInitializer(new GraphAccumulator.Initializer(
                    initializerId, enclosingType instanceof TypeDeclaration<?> ? null : currentPath));
            return List.of(initializerId);
        }
        List<String> ids = new ArrayList<>();
        String declaringBinaryName = BinaryNames.forTypeLikeNode(enclosingType);
        for (ConstructorDeclaration cd : constructors) {
            try {
                List<String> paramTypes = AttributionSites.paramBinaryNames(cd.resolve());
                String signature = MethodIds.signature(declaringBinaryName, MethodIds.CONSTRUCTOR_TOKEN, paramTypes);
                ids.add(MethodIds.methodId(signature));
            } catch (RuntimeException | LinkageError | StackOverflowError e) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                reportUnresolvedDeclaration(
                        cd, cd.getNameAsString(), "failed to resolve constructor declaration: " + cd.getNameAsString(), e);
                ids.add(CallSiteInventory.CallerIdentities.constructorCallerId(enclosingType, cd, currentPath));
            }
        }
        return ids;
    }

}
