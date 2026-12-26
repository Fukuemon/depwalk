package com.fukuemon.depwalk.javaanalyzer.analysis.graph;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ProjectBytecodeMemberIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.WorkspaceSourceDeclarationIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.sootup.SootUpTypeHierarchyIndex;
import com.fukuemon.depwalk.javaanalyzer.analysis.spring.EntryPointIndex;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

@DisplayName("外側の失敗が StackOverflowError 以外でも途中 link の StackOverflowError で競合検査が動くこと")
class ChainStackOverflowRivalCheckTest {

    @Test
    @DisplayName("chainForwardOwner の途中 link で StackOverflowError が起きたとき、外側フラグが false でも競合検査が働き誤救済しない")
    void chainForwardEnablesRivalCheckWhenIntermediateLinkThrowsStackOverflow(
            @TempDir Path workspace, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                class Alpha { Outer next() { return new Outer(); } }
                class Beta { Outer next() { return new Outer(); } }
                class Base { Alpha make(int i) { return new Alpha(); } }
                public class Outer extends Base {
                    class Inner {}
                    Beta make(String s) { return new Beta(); }
                    void run() { make(1).next().new Inner() {}; }
                }
                """;
        Fixture fixture = buildFixture(workspace, classes, source);
        MethodCallExpr nextCall = findCall(fixture.cu(), "next");

        // 外側の失敗原因が StackOverflowError でない (verifySupertypeOverloads=false) 経路でも、
        // 途中の link make(1) が tryTypeErasureOf で StackOverflowError を起こせば競合検査が働く。
        UnresolvedCallClassifier.Classification classification =
                fixture.classifier().classifyMethodCall(nextCall, fixture.outerType(), false);

        assertInstanceOf(UnresolvedCallClassifier.Unresolved.class, classification);
    }

    @Test
    @DisplayName("GenericChainTypes の途中 link で StackOverflowError が起きたとき、外側フラグが false でも競合検査が働き誤救済しない")
    void genericChainEnablesRivalCheckWhenIntermediateLinkThrowsStackOverflow(
            @TempDir Path workspace, @TempDir Path classes) throws Exception {
        String source = """
                package example;
                import java.util.List;
                class Alpha { Outer next() { return null; } }
                class Beta { Outer next() { return null; } }
                class PBase { List<Alpha> pick(Object o) { return null; } }
                class P extends PBase { List<Beta> pick(String s) { return null; } }
                public class Outer {
                    class Inner {}
                    Outer make() { return this; }
                    void run(P o) { o.pick(make()).get(0).next().new Inner() {}; }
                }
                """;
        Fixture fixture = buildFixture(workspace, classes, source);
        MethodCallExpr nextCall = findCall(fixture.cu(), "next");

        UnresolvedCallClassifier.Classification classification =
                fixture.classifier().classifyMethodCall(nextCall, fixture.outerType(), false);

        assertInstanceOf(UnresolvedCallClassifier.Unresolved.class, classification);
    }

    private record Fixture(CompilationUnit cu, TypeDeclaration<?> outerType, UnresolvedCallClassifier classifier) {
    }

    private static Fixture buildFixture(Path workspace, Path classes, String source) throws Exception {
        Path root = workspace.toRealPath();
        Path file = root.resolve("example/Outer.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            fm.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classes.toFile()));
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(List.of(file));
            if (!Boolean.TRUE.equals(compiler.getTask(null, fm, null, List.of("--release", "25"), null, units).call())) {
                throw new IllegalStateException("failed to compile test fixture");
            }
        }

        CombinedTypeSolver solver = new CombinedTypeSolver(
                new ReflectionTypeSolver(false),
                new JavaParserTypeSolver(root));
        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25)
                .setSymbolResolver(new JavaSymbolSolver(solver));
        CompilationUnit cu = new JavaParser(config).parse(file).getResult().orElseThrow();

        WorkspaceSourceDeclarationIndex declIndex = new WorkspaceSourceDeclarationIndex(root);
        declIndex.accept(cu, "ctx");
        SootUpTypeHierarchyIndex sootUpIndex = SootUpTypeHierarchyIndex.fromClasspath(List.of(classes.toString()));
        ProjectBytecodeMemberIndex bytecodeIndex = new ProjectBytecodeMemberIndex(sootUpIndex, List.of(classes));
        ReachableOwners reachableOwners = new ReachableOwners(declIndex, Set.of("ctx"));
        SourceMethodIndex sourceMethodIndex = new SourceMethodIndex(root, new EntryPointIndex());
        sourceMethodIndex.accept(cu);
        BytecodeRescue rescue =
                new BytecodeRescue(sootUpIndex, declIndex, bytecodeIndex, reachableOwners, sourceMethodIndex);
        UnresolvedCallClassifier classifier = new UnresolvedCallClassifier(rescue);
        TypeDeclaration<?> outerType = cu.getClassByName("Outer").orElseThrow();
        return new Fixture(cu, outerType, classifier);
    }

    private static MethodCallExpr findCall(CompilationUnit cu, String name) {
        return cu.findAll(MethodCallExpr.class).stream()
                .filter(call -> name.equals(call.getNameAsString()))
                .findFirst()
                .orElseThrow();
    }
}
