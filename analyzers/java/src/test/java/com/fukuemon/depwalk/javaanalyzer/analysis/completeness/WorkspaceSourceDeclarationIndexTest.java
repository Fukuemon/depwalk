package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import com.fukuemon.depwalk.javaanalyzer.JavaErrorCode;
import com.fukuemon.depwalk.javaanalyzer.preflight.AnalyzerFatalException;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("workspace 全体の source 型宣言 index による重複宣言の検出")
class WorkspaceSourceDeclarationIndexTest {

    @TempDir
    Path workspace;

    @Test
    @DisplayName("配置 path が異なっても package 宣言から得た binary name が同じ 2 file が別 context にあるとき、致命的エラー (JAVA_INVALID_SOURCE_ROOTS) として拒否する")
    void rejectsCrossContextDuplicatesByParsedBinaryName() throws Exception {
        // 配置 (root 相対 path) は異なるが package 宣言が同じ 2 file。
        // ContextScope の path 近似では検出できず、実 binary name で検出する。
        CompilationUnit first = parse(write("module-a/src/main/java/com/example/Dup.java",
                "package com.example; public class Dup {}"));
        CompilationUnit second = parse(write("module-b/src/main/java/misplaced/Dup.java",
                "package com.example; public class Dup {}"));

        WorkspaceSourceDeclarationIndex index = new WorkspaceSourceDeclarationIndex(workspace);
        index.accept(first, "a|main");
        AnalyzerFatalException e = assertThrows(AnalyzerFatalException.class,
                () -> index.accept(second, "b|main"));
        assertEquals(JavaErrorCode.JAVA_INVALID_SOURCE_ROOTS, e.errorCode());
    }

    @Test
    @DisplayName("同じ context 内で同じ宣言を重ねて登録した場合でも、最初の登録が保持される")
    void keepsTheFirstDeclarationWithinTheSameContext() throws Exception {
        CompilationUnit first = parse(write("src/main/java/com/example/Same.java",
                "package com.example; public class Same {}"));

        WorkspaceSourceDeclarationIndex index = new WorkspaceSourceDeclarationIndex(workspace);
        index.accept(first, "a|main");
        index.accept(first, "a|main");
        assertTrue(index.find("com.example.Same").isPresent());
        assertEquals("a|main", index.find("com.example.Same").get().contextId());
    }

    @Test
    @DisplayName("classfile に隠れたコンストラクタ引数を持ちうる型（非 static 内部・ローカル・匿名・enum）と暗黙 static / 最上位型を区別する")
    void distinguishesTypesWithHiddenConstructorParameters() throws Exception {
        String source = """
                package com.example;
                interface Iface {
                    class IfaceMember {}
                    enum IfaceEnum { A; }
                }
                @interface Anno {
                    class AnnoMember {}
                }
                enum TopEnum {
                    C { void f() {} };
                    class EnumInner {}
                    static class EnumStatic {}
                }
                record TopRecord(String s) {
                    class RecordInner {}
                    static class RecordStatic {}
                }
                public class Outer {
                    class Inner {}
                    static class StaticNested {
                        class NonStaticInsideStatic {}
                    }
                    record NestedRecord(String s) {}
                    enum NestedEnum { A; }
                    void instanceMethod() {
                        class LocalInInstance {}
                        record LocalRecord(String s) {}
                        enum LocalEnum { A; }
                        Object anon = new Object() {};
                    }
                    static void staticMethod() {
                        class LocalInStatic {}
                    }
                }
                """;
        CompilationUnit cu = parse(write("src/main/java/com/example/Outer.java", source));
        WorkspaceSourceDeclarationIndex index = new WorkspaceSourceDeclarationIndex(workspace);
        index.accept(cu, "a|main");

        // 隠れた引数を持たない型（救済対象を維持）
        assertFalse(index.find("com.example.Outer").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.Outer$StaticNested").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.Iface$IfaceMember").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.Anno$AnnoMember").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.TopRecord").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.TopRecord$RecordStatic").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.TopEnum$EnumStatic").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.Outer$NestedRecord").orElseThrow().mayHaveHiddenConstructorParameters());
        assertFalse(index.find("com.example.Outer$1LocalRecord").orElseThrow().mayHaveHiddenConstructorParameters());

        // 隠れた引数を持ちうる型（コンストラクタ救済の対象外）
        assertTrue(index.find("com.example.Outer$Inner").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Outer$StaticNested$NonStaticInsideStatic")
                .orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.TopEnum$EnumInner").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.TopRecord$RecordInner").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Outer$1LocalInInstance").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Outer$1LocalInStatic").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Outer$1").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.TopEnum").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.TopEnum$1").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Iface$IfaceEnum").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Outer$NestedEnum").orElseThrow().mayHaveHiddenConstructorParameters());
        assertTrue(index.find("com.example.Outer$1LocalEnum").orElseThrow().mayHaveHiddenConstructorParameters());
    }

    private Path write(String relative, String source) throws Exception {
        Path file = workspace.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        return file;
    }

    private static CompilationUnit parse(Path file) throws Exception {
        return new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21))
                .parse(file).getResult().orElseThrow();
    }
}
