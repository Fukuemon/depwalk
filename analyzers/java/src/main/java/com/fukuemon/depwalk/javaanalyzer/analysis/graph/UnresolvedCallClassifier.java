package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;

import java.util.function.IntSupplier;

/**
 * solver が resolve できなかった call site を、bytecode の member へ救済できるか、scope の外の
 * callee と根拠を持って言えるか、どちらでもないかに分類する。
 *
 * <p>救済できるか、scope の外かの判定はすべて {@link BytecodeRescue} が持つ。このクラスは判定を持たず、
 * 呼び出しの種類ごとに判定を試す順だけを持つ。先に試した判定が結果を決めるので、順を入れ替えると edge と
 * diagnostic の分類が変わる。
 */
final class UnresolvedCallClassifier {

    /** 分類の結果。 */
    sealed interface Classification permits Rescued, External, Unresolved {
    }

    /** bytecode 上の一意な member へ救済できた。 */
    record Rescued(BytecodeRescue.Rescue rescue) implements Classification {
    }

    /** callee が scope の外にあると classfile の根拠で言える。 */
    record External() implements Classification {
    }

    /** 救済も external の分類もできず、diagnostic に残す。 */
    record Unresolved() implements Classification {
    }

    private static final Classification EXTERNAL = new External();
    private static final Classification UNRESOLVED = new Unresolved();

    private final BytecodeRescue bytecodeRescue;

    UnresolvedCallClassifier(BytecodeRescue bytecodeRescue) {
        this.bytecodeRescue = bytecodeRescue;
    }

    Classification classifyMethodCall(MethodCallExpr mce, Node enclosingTypeNode, boolean verifySupertypeOverloads) {
        if (mce.getScope().map(BytecodeRescue::isShadowedFieldOfEnumConstantBody).orElse(false)) {
            return UNRESOLVED;
        }
        BytecodeRescue.Rescue rescue =
                bytecodeRescue.methodRescue(mce, enclosingTypeNode, verifySupertypeOverloads);
        if (rescue != null) {
            return new Rescued(rescue);
        }
        // receiver の型を、bytecode の field の型で補っても特定でき、その型が scope の中の source に
        // 無ければ、callee は scope の外にある。例: Lombok の @Slf4j が足す log field の Logger#info。
        String receiverOwner = bytecodeRescue.bytecodeRescueOwner(mce, enclosingTypeNode);
        if (receiverOwner != null && bytecodeRescue.isOutsideScope(receiverOwner)) {
            return EXTERNAL;
        }
        return UNRESOLVED;
    }

    Classification classifyObjectCreation(ObjectCreationExpr oce, boolean verifyVarargsOverloads) {
        BytecodeRescue.Rescue rescue = bytecodeRescue.constructorRescue(oce, verifyVarargsOverloads);
        return rescue != null ? new Rescued(rescue) : UNRESOLVED;
    }

    /** {@code super(...)} は親の型、{@code this(...)} は囲みの型の constructor を探す。 */
    Classification classifyExplicitConstructorInvocation(
            ExplicitConstructorInvocationStmt ecis, Node enclosingTypeNode, boolean verifyVarargsOverloads) {
        BytecodeRescue.Rescue rescue =
                bytecodeRescue.explicitCtorRescue(ecis, enclosingTypeNode, verifyVarargsOverloads);
        if (rescue != null) {
            return new Rescued(rescue);
        }
        String ctorOwner = bytecodeRescue.explicitCtorOwner(ecis, enclosingTypeNode);
        if (ctorOwner != null && bytecodeRescue.isOutsideScope(ctorOwner)) {
            return EXTERNAL;
        }
        return UNRESOLVED;
    }

    /**
     * @param samArity 参照先の functional interface の SAM の引数の数。救済の候補を選ぶときだけ評価する
     */
    Classification classifyMethodReference(
            MethodReferenceExpr mre, IntSupplier samArity, boolean verifySupertypeOverloads) {
        if (BytecodeRescue.isShadowedFieldOfEnumConstantBody(mre.getScope())) {
            return UNRESOLVED;
        }
        BytecodeRescue.Rescue rescue = bytecodeRescue.methodReferenceRescue(mre, samArity, verifySupertypeOverloads);
        if (rescue != null) {
            return new Rescued(rescue);
        }
        String referenceOwner = bytecodeRescue.methodReferenceOwner(mre);
        if (referenceOwner != null && bytecodeRescue.isOutsideScope(referenceOwner)) {
            return EXTERNAL;
        }
        return UNRESOLVED;
    }
}
