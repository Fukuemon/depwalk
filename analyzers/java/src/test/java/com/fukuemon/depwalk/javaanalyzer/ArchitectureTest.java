package com.fukuemon.depwalk.javaanalyzer;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * SootUp、Gradle Tooling API、JavaParser と SymbolSolver が、それぞれ使ってよい package の外から使われていないことを検査する。
 *
 * <p>隔離は 3 段階で、適用レベルはライブラリごとに異なる。SootUp は adapter package へ完全封じ込め、
 * Gradle Tooling API は discovery へ完全隔離、JavaParser / SymbolSolver は解析エンジンの中核として
 * {@code analysis} 配下では自由に使ってよく、禁止するのは {@code analysis} の外への漏れのみ。
 *
 * <p>ArchUnit の JUnit5 TestEngine ではなく core API を Jupiter の {@code @Test} から呼ぶ。
 * この project は JUnit Platform 6 系を使うため、engine のバージョン整合を持ち込まない。
 */
@DisplayName("外部ライブラリの隔離境界の機械検査")
class ArchitectureTest {

    private static final String ROOT_PACKAGE = "com.fukuemon.depwalk.javaanalyzer";

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT_PACKAGE);

    @Test
    @DisplayName("analysis/sootup package の外のクラスは、SootUp のクラスに依存しないままになる")
    void sootUpIsConfinedToTheSootUpAdapterPackage() {
        ArchRule rule = noClasses()
                .that().resideOutsideOfPackage("..javaanalyzer.analysis.sootup..")
                .should().dependOnClassesThat().resideInAPackage("sootup..")
                .because("SootUp は analysis/sootup の facade に封じ込め、自前型で公開する");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    @DisplayName("discovery package の外のクラスは、org.gradle 配下のクラスに依存しないままになる")
    void gradleApiIsConfinedToDiscovery() {
        // gradle-tooling-api の jar は org.gradle.tooling 以外に org.gradle.api / util /
        // internal も同梱するため、tooling 配下だけでなく org.gradle 全体を禁止する。
        ArchRule rule = noClasses()
                .that().resideOutsideOfPackage("..javaanalyzer.discovery..")
                .should().dependOnClassesThat().resideInAPackage("org.gradle..")
                .because("Gradle Tooling API による project 構造取得は discovery に隔離する");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    @DisplayName("analysis package の外のクラスは、JavaParser / SymbolSolver のクラスに依存しないままになる")
    void javaParserDoesNotLeakOutsideAnalysis() {
        ArchRule rule = noClasses()
                .that().resideOutsideOfPackage("..javaanalyzer.analysis..")
                .should().dependOnClassesThat().resideInAPackage("com.github.javaparser..")
                .because("JavaParser / SymbolSolver は analysis 配下の解析エンジン内部に留め、"
                        + "io / protocol / preflight / discovery / Main へ漏らさない");

        rule.check(PRODUCTION_CLASSES);
    }

    @Test
    @DisplayName("analysis/javac package の外のクラスは、javac Compiler Tree API と javax.tools / javax.lang.model に依存しないままになる")
    void javacApiIsConfinedToJavacPackage() {
        ArchRule rule = noClasses()
                .that().resideOutsideOfPackage("..javaanalyzer.analysis.javac..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.sun.source..",
                        "javax.tools..",
                        "javax.lang.model..")
                .because("javac (Compiler Tree API) の利用は analysis/javac に閉じ込め、自前型で公開する");

        rule.check(PRODUCTION_CLASSES);
    }
}
