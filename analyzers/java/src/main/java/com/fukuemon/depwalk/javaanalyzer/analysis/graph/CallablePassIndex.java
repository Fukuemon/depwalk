package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.BinaryNames;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * workspace method の parameter から、そこへ渡された callable への 1 hop の対応表。
 *
 * <p>callable invocation edge の生成に使う: lambda /
 * method reference を workspace method の引数に渡した場合、その method 内で該当 parameter を
 * invoke する箇所を callable 本体へ結び付ける。索引するのは直接の引数渡し 1 hop のみで、
 * field への格納と多段の流れは設計上対象外。解決失敗は黙って読み飛ばす (渡している call
 * site 自体の終端は通常の second pass 処理が分類する)。
 *
 * <p>複数の call site から渡された callable は同一の parameter キーへ集約される。これは
 * invocation 側で候補を全列挙する設計のためであり、call site ごとに分離しない。
 */
public final class CallablePassIndex {

    /**
     * invocation の結び付け先となる callable 本体。method (constructor) reference は
     * 参照先、lambda は字句的に囲む method (lambda body はその node に属する近似で、
     * 近似であることは edge の標識で観測できる)。
     */
    public record CallableTarget(String declaringType, String methodName, List<String> parameterTypes) {
    }

    private final Map<String, List<CallableTarget>> targetsByParameter = new LinkedHashMap<>();

    /**
     * first pass: lambda / method reference 引数を、静的に解決した渡し先宣言で索引する。
     * 所有 context を問わず索引し、edge 出力側で callee を到達可能な workspace method へ
     * 制限する。宣言 parameter 数を超える可変長引数位置は索引されるが参照されない
     * (invocation 側は宣言 parameter の index しか引かない) ため、可変長へ渡した callable は
     * 設計上未追跡のまま。
     */
    public void accept(CompilationUnit unit, WideResolution wide, String path) {
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            String targetId = null;
            for (int i = 0; i < call.getArguments().size(); i++) {
                Expression argument = call.getArgument(i);
                if (!(argument instanceof LambdaExpr) && !(argument instanceof MethodReferenceExpr)) {
                    continue;
                }
                try {
                    if (targetId == null) {
                        targetId = calleeIdOf(wide, path, call);
                    }
                    CallableTarget callable = argument instanceof MethodReferenceExpr reference
                            ? referenceTargetOf(wide, path, reference)
                            : orReachable(wide, path, argument, CallablePassIndex::targetOf);
                    if (callable != null) {
                        targetsByParameter
                                .computeIfAbsent(parameterKey(targetId, i), key -> new ArrayList<>())
                                .add(callable);
                    }
                } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
                    ResolutionFailures.rethrowIfUnisolableStackOverflow(ignored);
                    // 渡している call site 自体は必要なら通常経路が診断する。
                }
            }
        }
    }

    /** 見える範囲で解決できない method 参照の先は、本体の走査と同じ判定で依存をたどった範囲に求める。 */
    private static CallableTarget referenceTargetOf(WideResolution wide, String path, MethodReferenceExpr reference) {
        try {
            return targetOf(reference);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            CallableTarget reachable = wide.retry(path, reference, same -> {
                if (!(same.resolve() instanceof ResolvedMethodDeclaration method)) {
                    return targetOf(same);
                }
                return targetOf(ScopeAgreement.visibleOverride(reference, method).orElse(method));
            });
            if (reachable == null) {
                throw e;
            }
            return reachable;
        }
    }

    /** 見える範囲で解決できない呼び出し先は、本体の走査と同じく、依存をたどった範囲で解決し直す。 */
    private static String calleeIdOf(WideResolution wide, String path, MethodCallExpr call) {
        try {
            return methodIdOf(call.resolve());
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            String reachable = wide.retry(path, call, same -> methodIdOf(same.resolve()));
            if (reachable == null) {
                throw e;
            }
            return reachable;
        }
    }

    /**
     * {@code attempt} を {@code node} で実行し、解決に失敗したら依存をたどった範囲の同じ式で実行する。
     * そこでも失敗したら、見える範囲の例外を投げる。
     */
    private static <N extends Node, R> R orReachable(
            WideResolution wide, String path, N node, Function<N, R> attempt) {
        try {
            return attempt.apply(node);
        } catch (RuntimeException | LinkageError | StackOverflowError e) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(e);
            R reachable = wide.inReachable(path, node, attempt);
            if (reachable == null) {
                throw e;
            }
            return reachable;
        }
    }

    /** 指定 method の指定 parameter へ渡された callable。無ければ空。 */
    public List<CallableTarget> callablesFor(String methodId, int parameterIndex) {
        return targetsByParameter.getOrDefault(parameterKey(methodId, parameterIndex), List.of());
    }

    public boolean isEmpty() {
        return targetsByParameter.isEmpty();
    }

    private static String parameterKey(String methodId, int parameterIndex) {
        return methodId + "@" + parameterIndex;
    }

    /**
     * lambda / method reference 式が表す callable 本体。未対応の形なら null。
     * 解決失敗は例外のまま呼び出し側へ伝播する。
     */
    static CallableTarget targetOf(Expression callableExpression) {
        if (callableExpression instanceof MethodReferenceExpr reference) {
            return referenceTarget(reference);
        }
        if (callableExpression instanceof LambdaExpr) {
            return enclosingCallableOf(callableExpression);
        }
        return null;
    }

    private static String methodIdOf(ResolvedMethodDeclaration resolved) {
        String declaringType = BinaryNames.declaringTypeOf(resolved);
        List<String> parameterTypes = new ArrayList<>();
        for (int i = 0; i < resolved.getNumberOfParams(); i++) {
            parameterTypes.add(BinaryNames.erasureOf(resolved.getParam(i).getType()));
        }
        return MethodIds.methodId(MethodIds.signature(declaringType, resolved.getName(), parameterTypes));
    }

    private static CallableTarget referenceTarget(MethodReferenceExpr reference) {
        Object resolved = reference.resolve();
        if (resolved instanceof ResolvedMethodDeclaration method) {
            return targetOf(method);
        }
        if (resolved instanceof ResolvedConstructorDeclaration constructor) {
            List<String> parameterTypes = new ArrayList<>();
            for (int i = 0; i < constructor.getNumberOfParams(); i++) {
                parameterTypes.add(BinaryNames.erasureOf(constructor.getParam(i).getType()));
            }
            return new CallableTarget(
                    BinaryNames.forResolvedDeclaration(constructor.declaringType()),
                    MethodIds.CONSTRUCTOR_TOKEN,
                    List.copyOf(parameterTypes));
        }
        return null;
    }

    private static CallableTarget targetOf(ResolvedMethodDeclaration method) {
        List<String> parameterTypes = new ArrayList<>();
        for (int i = 0; i < method.getNumberOfParams(); i++) {
            parameterTypes.add(BinaryNames.erasureOf(method.getParam(i).getType()));
        }
        return new CallableTarget(
                BinaryNames.declaringTypeOf(method), method.getName(), List.copyOf(parameterTypes));
    }

    /** lambda 式を字句的に囲む method または constructor。 */
    private static CallableTarget enclosingCallableOf(Node node) {
        MethodDeclaration method = node.findAncestor(MethodDeclaration.class).orElse(null);
        if (method != null) {
            ResolvedMethodDeclaration resolved = method.resolve();
            List<String> parameterTypes = new ArrayList<>();
            for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                parameterTypes.add(BinaryNames.erasureOf(resolved.getParam(i).getType()));
            }
            return new CallableTarget(
                    BinaryNames.declaringTypeOf(resolved), resolved.getName(),
                    List.copyOf(parameterTypes));
        }
        ConstructorDeclaration constructor = node.findAncestor(ConstructorDeclaration.class).orElse(null);
        if (constructor != null) {
            ResolvedConstructorDeclaration resolved = constructor.resolve();
            List<String> parameterTypes = new ArrayList<>();
            for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                parameterTypes.add(BinaryNames.erasureOf(resolved.getParam(i).getType()));
            }
            return new CallableTarget(
                    BinaryNames.forResolvedDeclaration(resolved.declaringType()),
                    MethodIds.CONSTRUCTOR_TOKEN,
                    List.copyOf(parameterTypes));
        }
        // initializer 内の lambda は対象外 (その呼び出しは別経路で畳み込まれる)。
        return null;
    }
}
