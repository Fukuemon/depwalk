package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("匿名クラスの競合 overload 判定の例外処理")
class SourceMethodIndexTest {

    @Test
    @DisplayName("継承元の getTypeDeclaration が空のとき、例外にせず競合ありとして救済しない")
    void emptyAncestorTypeDeclarationDisablesRescueWithoutThrowing() throws Exception {
        Node parent = anonymousMethodParent();
        ResolvedReferenceTypeDeclaration dummyDecl = proxy(ResolvedReferenceTypeDeclaration.class, (method, args) ->
                "getTypeParameters".equals(method.getName()) ? List.of() : defaultValue(method));
        ResolvedReferenceType emptyAncestor = new ResolvedReferenceType(dummyDecl) {
            {
                this.typeDeclaration = null;
            }
            @Override
            public List<ResolvedReferenceType> getAllAncestors() {
                return List.of();
            }

            @Override
            public List<ResolvedReferenceType> getDirectAncestors() {
                return List.of();
            }

            @Override
            protected ResolvedReferenceType create(
                    ResolvedReferenceTypeDeclaration typeDeclaration,
                    List<com.github.javaparser.resolution.types.ResolvedType> typeParametersCorrected) {
                return this;
            }

            @Override
            protected ResolvedReferenceType create(ResolvedReferenceTypeDeclaration typeDeclaration) {
                return this;
            }

            @Override
            public ResolvedReferenceType deriveTypeParameters(
                    com.github.javaparser.resolution.types.parametrization.ResolvedTypeParametersMap typeParametersMap) {
                return this;
            }

            @Override
            public boolean isAssignableBy(com.github.javaparser.resolution.types.ResolvedType other) {
                return false;
            }

            @Override
            public ResolvedReferenceType toRawType() {
                return this;
            }

            @Override
            public com.github.javaparser.resolution.types.ResolvedType transformTypeParameters(
                    com.github.javaparser.resolution.types.ResolvedTypeTransformer transformer) {
                return this;
            }

            @Override
            public List<ResolvedReferenceType> getAllAncestors(
                    java.util.function.Function<ResolvedReferenceTypeDeclaration, List<ResolvedReferenceType>> traverser) {
                return List.of();
            }

            @Override
            public java.util.Set<com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration> getDeclaredFields() {
                return java.util.Set.of();
            }

            @Override
            public java.util.Set<com.github.javaparser.resolution.MethodUsage> getDeclaredMethods() {
                return java.util.Set.of();
            }
        };
        ResolvedReferenceTypeDeclaration declaringType = proxy(ResolvedReferenceTypeDeclaration.class, (method, args) ->
                switch (method.getName()) {
                    case "getDeclaredMethods" -> java.util.Set.of();
                    case "getAllAncestors" -> List.of(emptyAncestor);
                    default -> defaultValue(method);
                });
        ResolvedMethodDeclaration resolved = proxy(ResolvedMethodDeclaration.class, (method, args) ->
                switch (method.getName()) {
                    case "declaringType" -> declaringType;
                    case "getName" -> "helper";
                    default -> defaultValue(method);
                });

        assertTrue(invokeHasRivalOverload(parent, resolved, List.of()));
    }

    @Test
    @DisplayName("競合判定で depwalk 由来の RuntimeException が起きたとき、競合として握り潰さず伝播させる")
    void nonIsolableRuntimeExceptionPropagatesFromHasRivalOverload() throws Exception {
        Node parent = anonymousMethodParent();
        ResolvedReferenceTypeDeclaration declaringType = proxy(ResolvedReferenceTypeDeclaration.class, (method, args) -> {
            if ("getDeclaredMethods".equals(method.getName())) {
                throw new IllegalStateException("internal bug");
            }
            return defaultValue(method);
        });
        ResolvedMethodDeclaration resolved = proxy(ResolvedMethodDeclaration.class, (method, args) ->
                "declaringType".equals(method.getName()) ? declaringType : defaultValue(method));

        assertThrows(IllegalStateException.class, () -> invokeHasRivalOverload(parent, resolved, List.of()));
    }

    @Test
    @DisplayName("競合判定で LinkageError が起きたとき、競合として握り潰さず伝播させる")
    void linkageErrorPropagatesFromHasRivalOverload() throws Exception {
        Node parent = anonymousMethodParent();
        ResolvedReferenceTypeDeclaration declaringType = proxy(ResolvedReferenceTypeDeclaration.class, (method, args) -> {
            if ("getDeclaredMethods".equals(method.getName())) {
                throw new NoClassDefFoundError("missing");
            }
            return defaultValue(method);
        });
        ResolvedMethodDeclaration resolved = proxy(ResolvedMethodDeclaration.class, (method, args) ->
                "declaringType".equals(method.getName()) ? declaringType : defaultValue(method));

        assertThrows(NoClassDefFoundError.class, () -> invokeHasRivalOverload(parent, resolved, List.of()));
    }

    private static Node anonymousMethodParent() {
        CompilationUnit cu = StaticJavaParser.parse("class C { Object o = new Object() { void helper() {} }; }");
        // 兄弟の resolve() を呼ばずに宣言型・継承元の判定だけを検証するため、method を持たない親を使う。
        MethodDeclaration method = cu.findFirst(MethodDeclaration.class).orElseThrow();
        Node parent = method.getParentNode().orElseThrow();
        method.remove();
        return parent;
    }

    private static boolean invokeHasRivalOverload(
            Node parent, ResolvedMethodDeclaration resolved, List<String> paramTypes) throws Exception {
        Method target = SourceMethodIndex.class.getDeclaredMethod(
                "hasRivalOverload", Node.class, ResolvedMethodDeclaration.class, List.class);
        target.setAccessible(true);
        try {
            return (boolean) target.invoke(null, parent, resolved, paramTypes);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    @FunctionalInterface
    private interface Handler {
        Object handle(Method method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> handler.handle(method, args));
    }

    private static Object defaultValue(Method method) {
        if (method.getReturnType() == boolean.class) {
            return false;
        }
        if (method.getReturnType() == int.class) {
            return 0;
        }
        return null;
    }
}
