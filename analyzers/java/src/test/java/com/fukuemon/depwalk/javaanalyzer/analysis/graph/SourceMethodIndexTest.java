package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EntryPointIndex;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.resolution.SymbolResolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("匿名クラスの競合 overload 判定の例外処理")
class SourceMethodIndexTest {

    private static final SootUpTypeHierarchyIndex.MethodCandidate HELPER_CANDIDATE =
            new SootUpTypeHierarchyIndex.MethodCandidate("com.example.C$1", "helper", List.of());

    @Test
    @DisplayName("継承元の getTypeDeclaration が空のとき、accept は例外にせず競合ありとして救済しない")
    void emptyAncestorTypeDeclarationDisablesRescueWithoutThrowing(@TempDir Path workspace) {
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
            public Set<com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration> getDeclaredFields() {
                return Set.of();
            }

            @Override
            public Set<com.github.javaparser.resolution.MethodUsage> getDeclaredMethods() {
                return Set.of();
            }
        };
        ResolvedReferenceTypeDeclaration declaringType = declaringTypeWith(Set.of(), List.of(emptyAncestor));
        SourceMethodIndex index = new SourceMethodIndex(workspace, new EntryPointIndex());

        index.accept(unitWithStubResolver(workspace, methodDeclarationOf(declaringType)));

        assertTrue(index.find(HELPER_CANDIDATE).isPresent());
        assertTrue(index.findAnonymousMember(HELPER_CANDIDATE).isEmpty());
    }

    @Test
    @DisplayName("競合判定で depwalk 由来の RuntimeException が起きたとき、accept が握り潰さず伝播させる")
    void nonIsolableRuntimeExceptionPropagatesFromAccept(@TempDir Path workspace) {
        ResolvedReferenceTypeDeclaration declaringType = proxy(ResolvedReferenceTypeDeclaration.class, (method, args) ->
                switch (method.getName()) {
                    case "toAst" -> Optional.empty();
                    case "getPackageName" -> "com.example";
                    case "getClassName" -> "C$1";
                    case "getDeclaredMethods" -> throw new IllegalStateException("internal bug");
                    default -> defaultValue(method);
                });
        SourceMethodIndex index = new SourceMethodIndex(workspace, new EntryPointIndex());
        CompilationUnit unit = unitWithStubResolver(workspace, methodDeclarationOf(declaringType));

        assertThrows(IllegalStateException.class, () -> index.accept(unit));
    }

    @Test
    @DisplayName("競合判定で LinkageError が起きたとき、accept が握り潰さず伝播させる")
    void linkageErrorPropagatesFromAccept(@TempDir Path workspace) {
        ResolvedReferenceTypeDeclaration declaringType = proxy(ResolvedReferenceTypeDeclaration.class, (method, args) ->
                switch (method.getName()) {
                    case "toAst" -> Optional.empty();
                    case "getPackageName" -> "com.example";
                    case "getClassName" -> "C$1";
                    case "getDeclaredMethods" -> throw new NoClassDefFoundError("missing");
                    default -> defaultValue(method);
                });
        SourceMethodIndex index = new SourceMethodIndex(workspace, new EntryPointIndex());
        CompilationUnit unit = unitWithStubResolver(workspace, methodDeclarationOf(declaringType));

        assertThrows(NoClassDefFoundError.class, () -> index.accept(unit));
    }

    private static ResolvedReferenceTypeDeclaration declaringTypeWith(
            Set<ResolvedMethodDeclaration> declaredMethods, List<ResolvedReferenceType> ancestors) {
        return proxy(ResolvedReferenceTypeDeclaration.class, (method, args) ->
                switch (method.getName()) {
                    case "toAst" -> Optional.empty();
                    case "getPackageName" -> "com.example";
                    case "getClassName" -> "C$1";
                    case "getDeclaredMethods" -> declaredMethods;
                    case "getAllAncestors" -> ancestors;
                    default -> defaultValue(method);
                });
    }

    private static ResolvedMethodDeclaration methodDeclarationOf(ResolvedReferenceTypeDeclaration declaringType) {
        return proxy(ResolvedMethodDeclaration.class, (method, args) ->
                switch (method.getName()) {
                    case "toAst" -> Optional.empty();
                    case "declaringType" -> declaringType;
                    case "getName" -> "helper";
                    case "getNumberOfParams" -> 0;
                    case "isStatic" -> false;
                    case "hasVariadicParameter" -> false;
                    default -> defaultValue(method);
                });
    }

    private static CompilationUnit unitWithStubResolver(Path workspace, ResolvedMethodDeclaration resolved) {
        CompilationUnit cu = StaticJavaParser.parse(
                "package com.example; class C { Object o = new Object() { void helper() {} }; }");
        cu.setStorage(workspace.resolve("com/example/C.java"));
        SymbolResolver resolver = proxy(SymbolResolver.class, (method, args) -> {
            if ("resolveDeclaration".equals(method.getName())) {
                return resolved;
            }
            return defaultValue(method);
        });
        cu.setData(Node.SYMBOL_RESOLVER_KEY, resolver);
        return cu;
    }

    @FunctionalInterface
    private interface Handler {
        Object handle(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> handler.handle(method, args)));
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
