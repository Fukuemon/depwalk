package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("CallSiteInventory の未解決呼び出し元の仮 ID 生成")
class CallSiteInventoryTest {

    @Test
    @DisplayName("同じ行に並ぶ複数の未解決 constructor overload と method overload には、開始列を含む別々の仮 ID が付く")
    void sameLineUnresolvedOverloadsProduceDistinctPlaceholders() {
        CompilationUnit cu = StaticJavaParser.parse("""
                package example;
                public class A {
                    A(Missing a) {} A(Missing a, int b) {}
                    void f(Missing a) {} void f(Missing a, int b) {}
                }
                """);
        ClassOrInterfaceDeclaration type = cu.getClassByName("A").orElseThrow();
        List<ConstructorDeclaration> ctors = type.getConstructors();
        List<MethodDeclaration> methods = type.getMethods();

        String ctor1 = CallSiteInventory.CallerIdentities.constructorCallerId(type, ctors.get(0), "example/A.java");
        String ctor2 = CallSiteInventory.CallerIdentities.constructorCallerId(type, ctors.get(1), "example/A.java");
        assertTrue(CallSiteInventory.CallerIdentities.isPlaceholder(ctor1), ctor1);
        assertTrue(CallSiteInventory.CallerIdentities.isPlaceholder(ctor2), ctor2);
        assertNotEquals(ctor1, ctor2);
        assertEquals(ctor1,
                CallSiteInventory.CallerIdentities.constructorCallerId(type, ctors.get(0), "example/A.java"));

        String method1 = CallSiteInventory.CallerIdentities.methodCallerId(type, methods.get(0), "example/A.java");
        String method2 = CallSiteInventory.CallerIdentities.methodCallerId(type, methods.get(1), "example/A.java");
        assertTrue(CallSiteInventory.CallerIdentities.isPlaceholder(method1), method1);
        assertTrue(CallSiteInventory.CallerIdentities.isPlaceholder(method2), method2);
        assertNotEquals(method1, method2);
    }
}
