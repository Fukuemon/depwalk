package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.augment.SynthesizedBytecodeMethodDeclaration;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ProjectBytecodeMemberIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.WorkspaceSourceDeclarationIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.IntSupplier;

/**
 * source で解決できなかった call site を、到達可能な scope 内 source 型の project bytecode 上の
 * 一意 member へ救済できるかを判定し、採用する member を返す。あわせて receiver の owner 型復元と、
 * 救済不能な site を external-target と分類できるかの根拠付き判定を担う。
 *
 * <p>判定はすべて classfile 上の根拠に基づき、根拠のない型推測は行わない。owner の型が scope の外かどうかの
 * 判定もここに置く。判定を試す順は {@link UnresolvedCallClassifier} が持つ。
 */
final class BytecodeRescue {

    /** SootUp の descriptor erasure で type variable が落ちる先 (JLS 4.6 の既定境界)。 */
    private static final String ERASED_TYPE_VARIABLE_BOUND = "java.lang.Object";

    private final SootUpTypeHierarchyIndex sootUpIndex;
    private final WorkspaceSourceDeclarationIndex declIndex;
    private final ProjectBytecodeMemberIndex bytecodeIndex;
    private final ReachableOwners reachableOwners;
    private final SourceMethodIndex sourceMethodIndex;
    private final GenericChainTypes genericChainTypes;

    /**
     * @param sootUpIndex full classpath 視点の型階層・宣言 member 索引 (external chain の前進検証に使う)
     * @param declIndex workspace の source 宣言から型の所有 context と source location を引く索引
     * @param bytecodeIndex 呼び出し元 context の classpath 視点で bytecode member
     *     (method / constructor / field 型 / generic 戻り型) を引く索引
     */
    BytecodeRescue(
            SootUpTypeHierarchyIndex sootUpIndex,
            WorkspaceSourceDeclarationIndex declIndex,
            ProjectBytecodeMemberIndex bytecodeIndex,
            ReachableOwners reachableOwners,
            SourceMethodIndex sourceMethodIndex) {
        this.sootUpIndex = sootUpIndex;
        this.declIndex = declIndex;
        this.bytecodeIndex = bytecodeIndex;
        this.reachableOwners = reachableOwners;
        this.sourceMethodIndex = sourceMethodIndex;
        this.genericChainTypes = new GenericChainTypes(bytecodeIndex, this::isRescuableMethodCandidate);
    }

    /**
     * 匿名クラス (enum の定数の本体を含む) の bytecode 候補が、source の宣言 1 つに決まるかを検査する。
     * 名前付きのクラスの候補はそのまま通す。
     */
    boolean isRescuableMethodCandidate(
            String ownerBinaryName, SootUpTypeHierarchyIndex.MethodCandidate candidate) {
        Optional<WorkspaceSourceDeclarationIndex.TypeLocation> owner = declIndex.find(ownerBinaryName);
        if (owner.isPresent() && owner.get().anonymous()) {
            return sourceMethodIndex.findAnonymousMember(candidate).isPresent();
        }
        return true;
    }

    private boolean isRescuableMethodCandidate(
            String ownerBinaryName,
            SootUpTypeHierarchyIndex.MethodCandidate candidate,
            int arity,
            boolean verifySupertypeOverloads) {
        if (!isRescuableMethodCandidate(ownerBinaryName, candidate)) {
            return false;
        }
        return !verifySupertypeOverloads
                || !sootUpIndex.hasRivalOverloadInHierarchy(ownerBinaryName, candidate, arity);
    }

    private Optional<SootUpTypeHierarchyIndex.MethodCandidate> uniqueRescuableMethod(
            String ownerBinaryName, String methodName, int arity, boolean verifySupertypeOverloads) {
        return bytecodeIndex.uniqueMethod(ownerBinaryName, methodName, arity)
                .filter(candidate -> isRescuableMethodCandidate(
                        ownerBinaryName, candidate, arity, verifySupertypeOverloads));
    }

    /** owner の型が workspace の source 宣言の索引に無ければ、scope の外にあるとみなす。 */
    boolean isOutsideScope(String ownerBinaryName) {
        return declIndex.find(ownerBinaryName).isEmpty();
    }

    /**
     * generic 前進導出による receiver の owner 型。erasure だけの
     * {@link #chainForwardOwner} で辿れない JDK stream / collection 連鎖と
     * lambda parameter を、宣言型・classfile Signature・JDK の宣言済み generic
     * 意味論の固定表で導出する。導出できなければ null。
     */
    String genericChainOwner(Expression scope, boolean[] sawStackOverflow) {
        GenericChainTypes.Model model = genericChainTypes.typeOf(scope, sawStackOverflow);
        if (model == null || ERASED_TYPE_VARIABLE_BOUND.equals(model.binaryName())) {
            // Object は「型変数 / raw / 欠落の erasure」の可能性があり owner の根拠に
            // ならない。owner にすると false exclusion を生むので、chain の前進検証と同じくここで打ち切る。
            return null;
        }
        return model.binaryName();
    }

    /**
     * 救済で採用した bytecode-only member。emit は呼び出し側 ({@code emitBytecodeOnlyCall}) が行う。
     *
     * @param owner symbol の source anchor にする所有型の所在
     */
    record Rescue(
            WorkspaceSourceDeclarationIndex.TypeLocation owner,
            String declaringType,
            String methodNameToken,
            List<String> parameterTypes,
            String symbolKind) {
    }

    /**
     * 合成 / 注入の bytecode-only member の owner の所在。owner の型が scope
     * (include/exclude 適用後の宣言索引) に無い場合は empty を返す。solver は
     * scope 外の source も parse するため、empty は不変条件違反ではなく
     * 「callee が scope 外」を意味する (呼び出し側が external 分類へ落とす)。
     */
    Optional<WorkspaceSourceDeclarationIndex.TypeLocation> reachableOwner(
            SootUpTypeHierarchyIndex.MethodCandidate candidate) {
        return reachableOwners.find(candidate.declaringType());
    }

    /**
     * 解決失敗した method call を、scope 内 source type の到達可能な project
     * bytecode の一意 member へ generator 非依存で救済する。
     *
     * @param verifySupertypeOverloads true のとき、owner の継承階層に同名・同引数数 (または可変長) の
     *     別型 overload があれば救済しない (StackOverflowError 隔離後の source 宣言呼び出しで
     *     継承メソッドとの取り違えを防ぐ)
     */
    Rescue methodRescue(MethodCallExpr mce, Node enclosingTypeNode, boolean verifySupertypeOverloads) {
        String ownerBinaryName = bytecodeRescueOwner(mce, enclosingTypeNode);
        return ownerBinaryName != null
                ? methodRescueWithOwner(mce, ownerBinaryName, verifySupertypeOverloads)
                : null;
    }

    /**
     * 確定済み owner を使う method call の bytecode 救済。receiver の静的型を owner とする
     * 通常経路 ({@link #methodRescue}) と、chain 前進解決で復元した owner を使う経路の共通実体。
     */
    Rescue methodRescueWithOwner(MethodCallExpr mce, String ownerBinaryName, boolean verifySupertypeOverloads) {
        WorkspaceSourceDeclarationIndex.TypeLocation owner = reachableOwners.find(ownerBinaryName).orElse(null);
        if (owner == null) {
            return null;
        }
        int arity = mce.getArguments().size();
        var candidate = uniqueRescuableMethod(ownerBinaryName, mce.getNameAsString(), arity, verifySupertypeOverloads)
                .orElse(null);
        if (candidate == null) {
            return null;
        }
        // 型名 scope の static call を instance member で救済しない (偽 edge 防止)。
        // forward 経路の owner は式評価由来で型名 scope になり得ないが、guard の非対称を残さない。
        if (!candidate.isStatic() && mce.getScope().isPresent() && isTypeNameScope(mce.getScope().get())) {
            return null;
        }
        return new Rescue(owner,
                candidate.declaringType(), candidate.methodName(), candidate.parameterTypes(), "method");
    }

    /**
     * scope が値でなく型名 (static call の receiver) かを判定する。型として
     * 解決できる scope のうち、値 (field / 変数) として解決できない単純名 /
     * qualified name だけを型名とみなす。型が取れない scope は bytecode-only
     * field 補完経路の instance receiver であり型名扱いしない。
     */
    static boolean isTypeNameScope(Expression scope) {
        try {
            scope.calculateResolvedType();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
        try {
            if (scope instanceof NameExpr nameExpr) {
                // NameExpr#resolve() は型名にも ResolvedTypeDeclaration を返すため、値宣言かどうかで判定する。
                return !(nameExpr.resolve() instanceof ResolvedValueDeclaration);
            }
            if (scope instanceof FieldAccessExpr fieldAccess) {
                fieldAccess.resolve();
                return false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return true;
        }
        return false;
    }

    /**
     * 解決失敗した method reference の bytecode-only member 救済。
     * 参照先型が scope 内で到達可能な場合に、JLS 15.13.1 に沿った候補選択
     * ({@link #selectMethodReferenceCandidate}) で救済する。
     *
     * @param samArity 参照先 functional interface の SAM 引数数。owner の到達可能性を
     *     確認できた場合のみ評価する
     */
    Rescue methodReferenceRescue(MethodReferenceExpr mre, IntSupplier samArity, boolean verifySupertypeOverloads) {
        String ownerBinaryName = methodReferenceOwner(mre);
        if (ownerBinaryName == null) {
            return null;
        }
        WorkspaceSourceDeclarationIndex.TypeLocation owner = reachableOwners.find(ownerBinaryName).orElse(null);
        if (owner == null) {
            return null;
        }
        boolean typeNameScope = mre.getScope() instanceof TypeExpr;
        var candidate = selectMethodReferenceCandidate(
                ownerBinaryName, mre.getIdentifier(), typeNameScope, samArity.getAsInt(), verifySupertypeOverloads);
        if (candidate == null) {
            return null;
        }
        return new Rescue(owner,
                candidate.declaringType(), candidate.methodName(), candidate.parameterTypes(), "method");
    }

    /**
     * method reference の候補選択。JLS 15.13.1 の 2 つの解釈だけを候補にする:
     * <ul>
     * <li>{@code Type::m} ({@code typeNameScope=true}): static なら arity=samArity、
     *     instance (unbound reference) なら arity=samArity-1 のみが有効。両方に
     *     候補があれば曖昧として不採用。</li>
     * <li>{@code expr::m} ({@code typeNameScope=false}、bound reference): instance
     *     の arity=samArity のみが有効 (static、または samArity-1 は無効)。</li>
     * </ul>
     * SAM arity を推論できない場合は救済しない。候補列挙は owner classfile の
     * 宣言 member に限られ継承 overload が見えず、宣言上の名前一意を参照先の
     * 一意の根拠にできないため、曖昧として diagnostic に残す。
     */
    private SootUpTypeHierarchyIndex.MethodCandidate selectMethodReferenceCandidate(
            String ownerBinaryName,
            String methodName,
            boolean typeNameScope,
            int samArity,
            boolean verifySupertypeOverloads) {
        if (samArity < 0) {
            return null;
        }
        if (typeNameScope) {
            var staticCandidate = uniqueMethodByArityAndStatic(
                    ownerBinaryName, methodName, samArity, true, verifySupertypeOverloads);
            var instanceCandidate = samArity >= 1
                    ? uniqueMethodByArityAndStatic(
                            ownerBinaryName, methodName, samArity - 1, false, verifySupertypeOverloads)
                    : null;
            if (staticCandidate != null && instanceCandidate != null) {
                return null;
            }
            return staticCandidate != null ? staticCandidate : instanceCandidate;
        }
        return uniqueMethodByArityAndStatic(ownerBinaryName, methodName, samArity, false, verifySupertypeOverloads);
    }

    /** 名前・arity・static 性が一致する owner classfile 上の一意 member。 */
    private SootUpTypeHierarchyIndex.MethodCandidate uniqueMethodByArityAndStatic(
            String ownerBinaryName,
            String methodName,
            int arity,
            boolean wantStatic,
            boolean verifySupertypeOverloads) {
        var matches = bytecodeIndex.declaredCallableMethods(ownerBinaryName).stream()
                .filter(method -> method.methodName().equals(methodName))
                .filter(method -> method.parameterTypes().size() == arity)
                .filter(method -> method.isStatic() == wantStatic)
                .toList();
        if (matches.size() != 1) {
            return null;
        }
        SootUpTypeHierarchyIndex.MethodCandidate candidate = matches.get(0);
        if (!isRescuableMethodCandidate(ownerBinaryName, candidate)) {
            return null;
        }
        if (verifySupertypeOverloads && sootUpIndex.hasRivalOverloadInHierarchy(ownerBinaryName, candidate, arity)) {
            return null;
        }
        return candidate;
    }

    /**
     * constructor reference (`Foo::new`) の候補選択が決まらない場合の
     * bytecode-only constructor 救済。SAM arity の一意 constructor
     * だけを採用する。
     */
    Rescue constructorReferenceRescue(
            ResolvedReferenceTypeDeclaration scopeDecl, IntSupplier samArity, boolean verifyVarargsOverloads) {
        return constructorRescueWithOwner(
                BinaryNames.forResolvedDeclaration(scopeDecl), samArity, verifyVarargsOverloads);
    }

    /**
     * 確定済み owner の一意 bytecode constructor による救済 (object creation / 明示 constructor
     * invocation / constructor reference の共通実体)。owner が到達可能な scope 内 source 型で、
     * 隠れた constructor 引数を持たない型であり、かつ {@code arity} の constructor が classfile 上で
     * 一意なときだけ採用する。
     *
     * <p>非 static 内部クラス・ローカルクラス・匿名クラス・enum は classfile の constructor に
     * enclosing instance・捕捉変数・enum の name / ordinal といった隠れた引数が入り、
     * ソースの呼び出し引数数と比較すると別の constructor に誤って一致するため、失敗の種類を問わず
     * 救済せず診断に残す。
     *
     * @param ownerBinaryName 救済先 owner。特定できていない場合は {@code null}
     * @param arity 引数個数。owner の到達可能性を確認できた場合のみ評価する。負値は「推論不能」を表し
     *     救済しない
     * @param verifyVarargsOverloads true のとき、owner に可変長引数の競合 constructor があれば救済しない
     */
    private Rescue constructorRescueWithOwner(
            String ownerBinaryName, IntSupplier arity, boolean verifyVarargsOverloads) {
        if (ownerBinaryName == null) {
            return null;
        }
        WorkspaceSourceDeclarationIndex.TypeLocation owner = reachableOwners.find(ownerBinaryName).orElse(null);
        if (owner == null || owner.mayHaveHiddenConstructorParameters()) {
            return null;
        }
        int argumentCount = arity.getAsInt();
        if (argumentCount < 0) {
            return null;
        }
        var candidate = bytecodeIndex.uniqueConstructor(ownerBinaryName, argumentCount).orElse(null);
        if (candidate == null) {
            return null;
        }
        if (verifyVarargsOverloads
                && sootUpIndex.hasRivalConstructorOverload(ownerBinaryName, candidate, argumentCount)) {
            return null;
        }
        return new Rescue(owner,
                candidate.declaringType(), MethodIds.CONSTRUCTOR_TOKEN, candidate.parameterTypes(), "constructor");
    }

    /** method reference の参照先 owner (scope 式の静的型 erasure)。 */
    String methodReferenceOwner(MethodReferenceExpr mre) {
        Expression scope = mre.getScope();
        Optional<EnumConstantDeclaration> constant = AttributionSites.enumConstantForUnqualifiedThis(scope);
        if (constant.isPresent()) {
            return BinaryNames.forTypeLikeNode(constant.get());
        }
        if (AttributionSites.isEnumConstantDeclaredThisField(scope)) {
            return enumConstantThisFieldType(scope);
        }
        try {
            ResolvedType scopeType = scope.calculateResolvedType().erasure();
            if (!scopeType.isReferenceType()) {
                return null;
            }
            return BinaryNames.erasureOf(scopeType);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return enumConstantThisFieldType(scope);
        }
    }

    /** enum の定数の本体の修飾の無い {@code this.field} に限り、定数の本体の bytecode field 型を返す。 */
    private String enumConstantThisFieldType(Expression scope) {
        if (AttributionSites.unwrapParentheses(scope) instanceof FieldAccessExpr fieldAccess) {
            Optional<EnumConstantDeclaration> fieldConstant =
                    AttributionSites.enumConstantForUnqualifiedThis(fieldAccess.getScope());
            if (fieldConstant.isPresent()) {
                return enclosingBytecodeFieldType(fieldAccess.getNameAsString(), fieldConstant.get());
            }
        }
        return null;
    }

    /**
     * 解決失敗した明示 constructor invocation の bytecode-only constructor 救済。
     * this(...) は囲み型、super(...) は extends 節を resolve した
     * 親型を owner とする。
     */
    Rescue explicitCtorRescue(
            ExplicitConstructorInvocationStmt ecis, Node enclosingTypeNode, boolean verifyVarargsOverloads) {
        return constructorRescueWithOwner(
                explicitCtorOwner(ecis, enclosingTypeNode),
                () -> ecis.getArguments().size(),
                verifyVarargsOverloads);
    }

    /** 明示 constructor invocation の解決先 owner 型 (this は囲み型、super は親型)。 */
    String explicitCtorOwner(ExplicitConstructorInvocationStmt ecis, Node enclosingTypeNode) {
        if (enclosingTypeNode == null) {
            return null;
        }
        if (ecis.isThis()) {
            try {
                return BinaryNames.forTypeLikeNode(enclosingTypeNode);
            } catch (RuntimeException | LinkageError | StackOverflowError e) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                return null;
            }
        }
        if (enclosingTypeNode instanceof ClassOrInterfaceDeclaration cid
                && !cid.getExtendedTypes().isEmpty()) {
            try {
                return BinaryNames.erasureOf(cid.getExtendedTypes().get(0).resolve());
            } catch (RuntimeException | LinkageError | StackOverflowError e) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                return null;
            }
        }
        return null;
    }

    /** 解決失敗した object creation の bytecode-only constructor 救済。 */
    Rescue constructorRescue(ObjectCreationExpr oce, boolean verifyVarargsOverloads) {
        String ownerBinaryName;
        try {
            ownerBinaryName = BinaryNames.erasureOf(oce.getType().resolve());
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return null;
        }
        return constructorRescueWithOwner(ownerBinaryName, () -> oce.getArguments().size(), verifyVarargsOverloads);
    }

    /**
     * chain の前進解決。receiver 式の静的型が取れない場合、
     * chain を再帰的に遡り、各 link を bytecode candidate の戻り値型
     * (classfile の descriptor / generic Signature 由来) で前進解決して現在の
     * call の owner 型を復元する。候補が一意でない・classfile に根拠が無い
     * link があれば null (推測しない)。
     */
    String chainForwardOwner(Expression expr, Node enclosingTypeNode, boolean[] sawStackOverflow) {
        return chainForwardOwner(expr, enclosingTypeNode, 0, sawStackOverflow);
    }

    private String chainForwardOwner(
            Expression expr, Node enclosingTypeNode, int depth, boolean[] sawStackOverflow) {
        if (expr == null || depth > 16) {
            return null;
        }
        String direct = tryTypeErasureOf(expr, sawStackOverflow);
        if (direct != null) {
            return direct;
        }
        if (expr instanceof EnclosedExpr enclosed) {
            return chainForwardOwner(enclosed.getInner(), enclosingTypeNode, depth + 1, sawStackOverflow);
        }
        if (expr instanceof NameExpr nameExpr) {
            // var の変数や、解決に失敗した chain を代入した変数は、変数の型を取れない。
            // 型を推測せず、initializer の式を classfile の根拠で前進解決する。
            try {
                if (!(nameExpr.resolve() instanceof ResolvedValueDeclaration value)) {
                    return null;
                }
                Node ast = value.toAst().orElse(null);
                if (ast instanceof VariableDeclarator declarator) {
                    Expression initializer = declarator.getInitializer().orElse(null);
                    if (initializer != null) {
                        return chainForwardOwner(initializer, enclosingTypeNode, depth + 1, sawStackOverflow);
                    }
                }
                return null;
            } catch (RuntimeException | LinkageError | StackOverflowError e) {
                ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                if (e instanceof StackOverflowError) {
                    sawStackOverflow[0] = true;
                }
                // `var` の型推論が壊れていると resolve() 自体が失敗するので、AST 上で
                // 見つかる local の宣言の initializer を確定 AST として前進解決する。
                // local に該当が無ければ囲み型の bytecode field 型で補完する
                // (bytecodeFieldReceiverType と同じ classfile 根拠)。
                Expression initializer =
                        LocalDeclarations.initializerOf(LocalDeclarations.visibleAt(nameExpr, nameExpr.getNameAsString()));
                if (initializer != null) {
                    return chainForwardOwner(initializer, enclosingTypeNode, depth + 1, sawStackOverflow);
                }
                if (LocalDeclarations.sameNameDeclaredInMember(nameExpr)) {
                    return null;
                }
                return enclosingBytecodeFieldType(nameExpr.getNameAsString(), enclosingTypeNode);
            }
        }
        if (expr instanceof FieldAccessExpr fieldAccess
                && AttributionSites.isUnqualifiedThis(fieldAccess.getScope())) {
            return enclosingBytecodeFieldType(fieldAccess.getNameAsString(), enclosingTypeNode);
        }
        if (!(expr instanceof MethodCallExpr link)) {
            return null;
        }
        Expression scope = link.getScope().orElse(null);
        String receiverOwner;
        if (scope == null) {
            // 継承した member は囲み型の declared methods に現れないため、暗黙の this で
            // 継承した member を呼ぶ link は前進できず null になる。
            receiverOwner = enclosingTypeNode != null ? tryBinaryNameOfEnclosing(enclosingTypeNode) : null;
        } else {
            receiverOwner = chainForwardOwner(scope, enclosingTypeNode, depth + 1, sawStackOverflow);
        }
        if (receiverOwner == null) {
            return null;
        }
        var candidate = uniqueRescuableMethod(
                        receiverOwner, link.getNameAsString(), link.getArguments().size(), sawStackOverflow[0])
                .orElse(null);
        if (candidate == null) {
            return null;
        }
        var generic = bytecodeIndex.genericReturnType(candidate).orElse(null);
        String returnType = generic != null && !generic.typeVariable() && generic.arrayDims() == 0
                ? generic.binaryName()
                : candidate.returnType();
        if (returnType == null || returnType.endsWith("[]") || isPrimitiveOrVoid(returnType)) {
            return null;
        }
        return returnType;
    }

    /** 囲み型の bytecode field 型 (classfile 根拠の receiver 補完)。 */
    private String enclosingBytecodeFieldType(String fieldName, Node enclosingTypeNode) {
        if (enclosingTypeNode == null) {
            return null;
        }
        String ownerType = tryBinaryNameOfEnclosing(enclosingTypeNode);
        if (ownerType == null) {
            return null;
        }
        if (reachableOwners.find(ownerType).isEmpty()) {
            return null;
        }
        return bytecodeIndex.fieldType(ownerType, fieldName).orElse(null);
    }

    private static String tryBinaryNameOfEnclosing(Node enclosingTypeNode) {
        try {
            return BinaryNames.forTypeLikeNode(enclosingTypeNode);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return null;
        }
    }

    private static boolean isPrimitiveOrVoid(String binaryName) {
        return switch (binaryName) {
            case "void", "boolean", "byte", "short", "char", "int", "long", "float", "double" -> true;
            default -> false;
        };
    }

    /**
     * chain の起点を遡って external と判定する。receiver が method call chain の
     * とき、chain を遡って最初に静的型が取れる式を探し、その型が scope 外
     * (source 宣言索引に無い) なら、root から現在の call までの中間 link を
     * {@link #forwardVerifyExternalChain} で classfile 根拠 (project 限定でない
     * full classpath) により前進検証できた場合だけ true。scope 内型が現れた場合、
     * 起点の型も取れない場合、または中間 link を検証できない場合は false
     * (diagnostic に残す、保守側)。
     */
    boolean chainRootIsExternal(MethodCallExpr mce, Node enclosingTypeNode, boolean verifySupertypeOverloads) {
        return rootIsExternal(mce.getScope().orElse(null), enclosingTypeNode, verifySupertypeOverloads);
    }

    /**
     * 式の起点型を遡及し、根拠を伴って scope 外と判定できる場合だけ true。
     */
    private boolean rootIsExternal(
            Expression start, Node enclosingTypeNode, boolean verifySupertypeOverloads) {
        List<MethodCallExpr> links = new ArrayList<>();
        boolean[] sawStackOverflow = {verifySupertypeOverloads};
        Expression cursor = start;
        int guard = 0;
        while (cursor != null && guard++ < 64) {
            String erasure = tryTypeErasureOf(cursor, sawStackOverflow);
            if (erasure != null) {
                if (!isOutsideScope(erasure)) {
                    return false;
                }
                return forwardVerifyExternalChain(erasure, links, sawStackOverflow[0]);
            }
            if (cursor instanceof EnclosedExpr enclosed) {
                cursor = enclosed.getInner();
                continue;
            }
            if (cursor instanceof MethodCallExpr link) {
                Expression inner = link.getScope().orElse(null);
                if (inner == null) {
                    // 暗黙の this の起点は囲み型で scope の内にあるため、external の根拠にならない。
                    return false;
                }
                // root 側 (先頭) が先に来るよう、遡る順とは逆に挿入する。
                links.add(0, link);
                cursor = inner;
                continue;
            }
            if (cursor instanceof NameExpr nameExpr) {
                Expression initializer = declaredInitializerOf(nameExpr, sawStackOverflow);
                if (initializer != null) {
                    cursor = initializer;
                    continue;
                }
                if (LocalDeclarations.sameNameDeclaredInMember(nameExpr)) {
                    return false;
                }
                String fieldType = enclosingBytecodeFieldType(nameExpr.getNameAsString(), enclosingTypeNode);
                if (fieldType == null || !isOutsideScope(fieldType)) {
                    return false;
                }
                return forwardVerifyExternalChain(fieldType, links, sawStackOverflow[0]);
            }
            if (cursor instanceof FieldAccessExpr fieldAccess
                    && AttributionSites.isUnqualifiedThis(fieldAccess.getScope())) {
                String fieldType = enclosingBytecodeFieldType(fieldAccess.getNameAsString(), enclosingTypeNode);
                if (fieldType == null || !isOutsideScope(fieldType)) {
                    return false;
                }
                return forwardVerifyExternalChain(fieldType, links, sawStackOverflow[0]);
            }
            return false;
        }
        return false;
    }

    /**
     * root 型 (scope 外と確定済み) から、root→現在の call の順に並んだ中間
     * {@code links} を full classpath (project 限定でない) の classfile 情報で
     * 前進検証する。各 link について owner 上の名前・arity が一意な宣言 method を
     * 求め、その戻り値型を次の owner とする。いずれかの link で候補が一意に
     * 求まらない、戻り値型が判明しない、または戻り値型が in-scope と判明した
     * 場合は前進を打ち切り false (診断維持) を返す。全 link を通過できた場合の
     * み true (root が external で、かつ中間区間もすべて external と確認できた)。
     */
    private boolean forwardVerifyExternalChain(
            String rootType, List<MethodCallExpr> links, boolean verifySupertypeOverloads) {
        String currentOwner = rootType;
        for (MethodCallExpr link : links) {
            int arity = link.getArguments().size();
            var candidate = uniqueDeclaredMethodOnClasspath(currentOwner, link.getNameAsString(), arity);
            if (candidate == null) {
                return false;
            }
            if (verifySupertypeOverloads
                    && sootUpIndex.hasRivalOverloadInHierarchy(currentOwner, candidate, arity)) {
                return false;
            }
            String returnType = candidate.returnType();
            if (returnType == null || isPrimitiveOrVoid(returnType) || returnType.endsWith("[]")) {
                return false;
            }
            // full classpath 経路 (uniqueDeclaredMethodOnClasspath)
            // には project 限定の bytecodeIndex.genericReturnType 相当の generic Signature
            // 読み取りが無く、境界なし type variable の戻り値は descriptor erasure で
            // Object になる。in-scope な実際の型引数を見失ったまま前進すると false
            // exclusion になるため、Object を「型変数の疑いあり、根拠不足」として
            // 前進を打ち切る (保守側)。
            if (ERASED_TYPE_VARIABLE_BOUND.equals(returnType)) {
                return false;
            }
            if (!isOutsideScope(returnType)) {
                return false;
            }
            currentOwner = returnType;
        }
        return true;
    }

    /**
     * owner の classfile 上で名前・arity が一意な宣言 method (project 限定でない
     * full classpath、{@code sootUpIndex} 直接参照。継承 member はここでは
     * 対象外 — 見つからなければ前進を打ち切る保守側)。
     */
    private SootUpTypeHierarchyIndex.MethodCandidate uniqueDeclaredMethodOnClasspath(
            String ownerBinaryName, String methodName, int arity) {
        var resolution = sootUpIndex.resolveDeclaredCallableMethods(ownerBinaryName, methodName);
        if (!resolution.isAvailable()) {
            return null;
        }
        var matches = resolution.candidates().stream()
                .filter(candidate -> candidate.parameterTypes().size() == arity)
                .toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    /** NameExpr の宣言 (resolve か、使う位置から見える local の宣言) の initializer。 */
    private static Expression declaredInitializerOf(NameExpr nameExpr, boolean[] sawStackOverflow) {
        try {
            if (!(nameExpr.resolve() instanceof ResolvedValueDeclaration value)) {
                return null;
            }
            Node ast = value.toAst().orElse(null);
            if (ast instanceof VariableDeclarator declarator) {
                return declarator.getInitializer().orElse(null);
            }
            return null;
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            if (e instanceof StackOverflowError) {
                sawStackOverflow[0] = true;
            }
            return LocalDeclarations.initializerOf(LocalDeclarations.visibleAt(nameExpr, nameExpr.getNameAsString()));
        }
    }

    /**
     * lambda parameter 起点の external 判定。
     * receiver が lambda parameter で、
     * lambda 自体が代入される変数の宣言型 (= functional interface 型そのもの)
     * が scope 外なら true。scope 内 functional interface / 判定不能は false。
     *
     * <p>lambda を直接 method の引数として渡す形で、受け手 method call の receiver 型を
     * 根拠にする方法は採らない。理由は、受け手 method の receiver 型
     * (例 {@code externalApi.each(...)} の {@code externalApi}) と、その
     * method の functional interface parameter が実際に instantiate される型
     * (lambda parameter の型) は独立した情報であり、前者を後者の根拠にできないため
     * (external な receiver を持つ method が in-scope 型を引数に取り得るので、
     * false exclusion の原因になる)。unqualified static import 経由で lambda を
     * 直接引数に渡す形も同じ理由で対象外とする。
     */
    boolean lambdaParamReceiverIsExternal(MethodCallExpr mce) {
        if (!(mce.getScope().orElse(null) instanceof NameExpr name)) {
            return false;
        }
        Node node = mce;
        while ((node = node.getParentNode().orElse(null)) != null) {
            if (!(node instanceof LambdaExpr lambda)) {
                continue;
            }
            boolean declaresReceiver = lambda.getParameters().stream()
                    .anyMatch(parameter -> parameter.getNameAsString().equals(name.getNameAsString()));
            if (!declaresReceiver) {
                continue; // 外側の lambda が宣言している可能性があるため遡上を続ける
            }
            Node parent = lambda.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator declarator) {
                try {
                    String owner = BinaryNames.erasureOf(declarator.getType().resolve());
                    return isOutsideScope(owner);
                } catch (RuntimeException | LinkageError | StackOverflowError e) {
                    ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
                    return false;
                }
            }
            return false;
        }
        return false;
    }

    /** 式の静的型 erasure。reference type として解決できなければ null。 */
    private static String tryTypeErasureOf(Expression expression, boolean[] sawStackOverflow) {
        Optional<EnumConstantDeclaration> constant = AttributionSites.enumConstantForUnqualifiedThis(expression);
        if (constant.isPresent()) {
            return BinaryNames.forTypeLikeNode(constant.get());
        }
        if (AttributionSites.isEnumConstantDeclaredThisField(expression)) {
            return null;
        }
        try {
            ResolvedType type = expression.calculateResolvedType().erasure();
            if (!type.isReferenceType()) {
                return null;
            }
            return BinaryNames.erasureOf(type);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            if (e instanceof StackOverflowError) {
                sawStackOverflow[0] = true;
            }
            return null;
        }
    }

    /** 救済対象 method call の owner (receiver の static type、暗黙 this は囲み型)。 */
    String bytecodeRescueOwner(MethodCallExpr mce, Node enclosingTypeNode) {
        if (mce.getScope().isPresent()) {
            Expression scope = mce.getScope().get();
            Optional<EnumConstantDeclaration> constant = AttributionSites.enumConstantForUnqualifiedThis(scope);
            if (constant.isPresent()) {
                return BinaryNames.forTypeLikeNode(constant.get());
            }
            if (AttributionSites.isEnumConstantDeclaredThisField(scope)) {
                return bytecodeFieldReceiverType(mce, enclosingTypeNode);
            }
        }
        try {
            if (mce.getScope().isPresent()) {
                ResolvedType scopeType = mce.getScope().get().calculateResolvedType();
                if (!scopeType.isReferenceType()) {
                    return null;
                }
                return BinaryNames.erasureOf(scopeType);
            }
            return enclosingTypeNode != null ? BinaryNames.forTypeLikeNode(enclosingTypeNode) : null;
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            // receiver が source に無い bytecode-only field (Lombok logging field 等)
            // の場合、囲み型の bytecode field 型で receiver を補完する。
            return bytecodeFieldReceiverType(mce, enclosingTypeNode);
        }
    }

    /**
     * scope が単純名 / this.field で、囲み型の bytecode-only field なら field 型を返す。
     * 単純名は {@link LocalDeclarations#sameNameDeclaredInMember} が偽の場合だけ field とみなす。
     * この経路は救済 owner の復元に使われ、誤認は偽 edge に倒れうる。
     * this.field 形は shadowing され得ないため検査しない。
     */
    private String bytecodeFieldReceiverType(MethodCallExpr mce, Node enclosingTypeNode) {
        if (mce.getScope().isEmpty() || enclosingTypeNode == null) {
            return null;
        }
        String fieldName = null;
        Expression scope = AttributionSites.unwrapParentheses(mce.getScope().get());
        if (scope instanceof NameExpr nameExpr) {
            if (LocalDeclarations.sameNameDeclaredInMember(nameExpr)) {
                return null;
            }
            fieldName = nameExpr.getNameAsString();
        } else if (scope instanceof FieldAccessExpr fieldAccess
                && AttributionSites.isUnqualifiedThis(fieldAccess.getScope())) {
            fieldName = fieldAccess.getNameAsString();
        }
        if (fieldName == null) {
            return null;
        }
        try {
            String ownerType = BinaryNames.forTypeLikeNode(enclosingTypeNode);
            if (reachableOwners.find(ownerType).isEmpty()) {
                return null;
            }
            return bytecodeIndex.fieldType(ownerType, fieldName).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
