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
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;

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

    private final SootUpTypeHierarchyIndex sootUpIndex;
    private final WorkspaceSourceDeclarationIndex declIndex;
    private final ProjectBytecodeMemberIndex bytecodeIndex;
    private final ReachableOwners reachableOwners;

    /**
     * @param sootUpIndex full classpath 視点の型階層・宣言 member 索引 (継承階層の overload の競合の確認に使う)
     * @param declIndex workspace の source 宣言から型の所有 context と source location を引く索引
     * @param bytecodeIndex 呼び出し元 context の classpath 視点で bytecode member
     *     (method / constructor / field 型) を引く索引
     */
    BytecodeRescue(
            SootUpTypeHierarchyIndex sootUpIndex,
            WorkspaceSourceDeclarationIndex declIndex,
            ProjectBytecodeMemberIndex bytecodeIndex,
            ReachableOwners reachableOwners) {
        this.sootUpIndex = sootUpIndex;
        this.declIndex = declIndex;
        this.bytecodeIndex = bytecodeIndex;
        this.reachableOwners = reachableOwners;
    }

    private Optional<SootUpTypeHierarchyIndex.MethodCandidate> uniqueRescuableMethod(
            String ownerBinaryName, String methodName, int arity, boolean verifySupertypeOverloads) {
        return bytecodeIndex.uniqueMethod(ownerBinaryName, methodName, arity)
                .filter(candidate -> !verifySupertypeOverloads
                        || !sootUpIndex.hasRivalOverloadInHierarchy(ownerBinaryName, candidate, arity));
    }

    /** owner の型が workspace の source 宣言の索引に無ければ、scope の外にあるとみなす。 */
    boolean isOutsideScope(String ownerBinaryName) {
        return declIndex.find(ownerBinaryName).isEmpty();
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
        // constraint: JavaParser は定数の本体の this を enum 自身の型にするため、救済すると
        // 定数の本体の method への呼び出しが、enum の同じ名前の method に向く。
        if (mce.getScope().map(BytecodeRescue::isThisOfEnumConstantBody).orElse(false)) {
            return null;
        }
        String ownerBinaryName = bytecodeRescueOwner(mce, enclosingTypeNode);
        if (ownerBinaryName == null) {
            return null;
        }
        WorkspaceSourceDeclarationIndex.TypeLocation owner = reachableOwners.find(ownerBinaryName).orElse(null);
        // constraint: 匿名クラス (enum の定数の本体を含む) の member は source に宣言があるので、
        // bytecode だけにある member としては出力しない。
        if (owner == null || owner.anonymous()) {
            return null;
        }
        int arity = mce.getArguments().size();
        var candidate = uniqueRescuableMethod(ownerBinaryName, mce.getNameAsString(), arity, verifySupertypeOverloads)
                .orElse(null);
        if (candidate == null) {
            return null;
        }
        // 型名 scope の static call を instance member で救済しない (偽 edge 防止)。
        if (!candidate.isStatic() && mce.getScope().isPresent() && isTypeNameScope(mce.getScope().get())) {
            return null;
        }
        return new Rescue(owner,
                candidate.declaringType(), candidate.methodName(), candidate.parameterTypes(), "method");
    }

    /** 式が、本体を持つ enum の定数の本体に直接ある修飾の無い {@code this} (括弧を含む) かを返す。 */
    private static boolean isThisOfEnumConstantBody(Expression expression) {
        return AttributionSites.isUnqualifiedThis(expression)
                && BinaryNames.enclosingClassOf(AttributionSites.unwrapParentheses(expression))
                        .filter(enclosing -> enclosing instanceof EnumConstantDeclaration constant
                                && BinaryNames.hasClassBody(constant))
                        .isPresent();
    }

    /**
     * 式が、enum の定数の本体の {@code this.field} (括弧を含む) で、その定数の本体と enum の両方が同じ名前の
     * field を持つかを返す。enum の側の field は、JavaParser がこの式の型を解けることで判定する。JavaParser はこの式を enum の同じ名前の field として解くため、真の式を
     * 受け手にする呼び出しは、救済も external の分類もできない。
     */
    static boolean isShadowedFieldOfEnumConstantBody(Expression expression) {
        if (!(AttributionSites.unwrapParentheses(expression) instanceof FieldAccessExpr fieldAccess)
                || !isThisOfEnumConstantBody(fieldAccess.getScope())) {
            return false;
        }
        // constraint: enum に同じ名前の field が無ければ JavaParser はこの式の型を解けず、
        // 定数の本体の .class の field の型で正しく救済できる。
        try {
            fieldAccess.calculateResolvedType();
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return false;
        }
        String fieldName = fieldAccess.getNameAsString();
        EnumConstantDeclaration constant = (EnumConstantDeclaration) BinaryNames
                .enclosingClassOf(fieldAccess)
                .orElseThrow();
        return constant.getClassBody().stream()
                .anyMatch(member -> member instanceof FieldDeclaration field
                        && field.getVariables().stream()
                                .anyMatch(variable -> fieldName.equals(variable.getNameAsString())));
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
        if (isThisOfEnumConstantBody(mre.getScope())) {
            return null;
        }
        String ownerBinaryName = methodReferenceOwner(mre);
        if (ownerBinaryName == null) {
            return null;
        }
        WorkspaceSourceDeclarationIndex.TypeLocation owner = reachableOwners.find(ownerBinaryName).orElse(null);
        if (owner == null || owner.anonymous()) {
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
        try {
            ResolvedType scopeType = mre.getScope().calculateResolvedType().erasure();
            if (!scopeType.isReferenceType()) {
                return null;
            }
            return BinaryNames.erasureOf(scopeType);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            return null;
        }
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

    /** 救済対象 method call の owner (receiver の static type、暗黙 this は囲み型)。 */
    String bytecodeRescueOwner(MethodCallExpr mce, Node enclosingTypeNode) {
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
