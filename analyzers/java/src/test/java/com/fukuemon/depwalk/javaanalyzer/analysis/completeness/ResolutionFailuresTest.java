package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("resolver 失敗の隔離判定 (ResolutionFailures)")
class ResolutionFailuresTest {

    @Test
    @DisplayName("JDK フレームを経由した JavaParser 内部の StackOverflowError のとき、隔離できる失敗として通過する")
    void javaParserStackOverflowThroughJdkFramesIsIsolated() {
        StackOverflowError error = new StackOverflowError();
        error.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("java.util.UUID", "randomUUID", "UUID.java", 151),
            new StackTraceElement("sun.security.provider.NativePRNG", "engineNextBytes", "NativePRNG.java", 530),
            new StackTraceElement(
                    "com.github.javaparser.symbolsolver.javaparsermodel.declarations.JavaParserAnonymousClassDeclaration",
                    "<init>",
                    "JavaParserAnonymousClassDeclaration.java",
                    58),
            new StackTraceElement(
                    "com.fukuemon.depwalk.javaanalyzer.analysis.graph.CallGraphBuilder",
                    "processObjectCreation",
                    "CallGraphBuilder.java",
                    446)
        });

        assertDoesNotThrow(() -> ResolutionFailures.rethrowUnlessIsolable((Throwable) error));
        assertDoesNotThrow(() -> ResolutionFailures.rethrowIfUnisolableStackOverflow(error));
    }

    @Test
    @DisplayName("depwalk 自身のフレームを起点とする StackOverflowError のとき、隔離せず再送出する")
    void depwalkStackOverflowIsRethrown() {
        StackOverflowError error = new StackOverflowError();
        error.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("java.util.HashMap", "get", "HashMap.java", 572),
            new StackTraceElement(
                    "com.fukuemon.depwalk.javaanalyzer.analysis.graph.GenericChainTypes",
                    "typeOf",
                    "GenericChainTypes.java",
                    106)
        });

        assertThrows(StackOverflowError.class, () -> ResolutionFailures.rethrowUnlessIsolable((Throwable) error));
        assertThrows(StackOverflowError.class, () -> ResolutionFailures.rethrowIfUnisolableStackOverflow(error));
    }

    @Test
    @DisplayName("スタックトレースが空の StackOverflowError のとき、隔離せず再送出する")
    void emptyStackTraceStackOverflowIsRethrown() {
        StackOverflowError error = new StackOverflowError();
        error.setStackTrace(new StackTraceElement[0]);

        assertThrows(StackOverflowError.class, () -> ResolutionFailures.rethrowUnlessIsolable((Throwable) error));
        assertThrows(StackOverflowError.class, () -> ResolutionFailures.rethrowIfUnisolableStackOverflow(error));
    }

    @Test
    @DisplayName("JDK のフレームだけの StackOverflowError のとき、隔離せず再送出する")
    void jdkOnlyStackTraceStackOverflowIsRethrown() {
        StackOverflowError error = new StackOverflowError();
        error.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("java.util.UUID", "randomUUID", "UUID.java", 151),
            new StackTraceElement("sun.security.provider.NativePRNG", "engineNextBytes", "NativePRNG.java", 530),
            new StackTraceElement("jdk.internal.misc.Unsafe", "allocateInstance", "Unsafe.java", 100)
        });

        assertThrows(StackOverflowError.class, () -> ResolutionFailures.rethrowUnlessIsolable((Throwable) error));
        assertThrows(StackOverflowError.class, () -> ResolutionFailures.rethrowIfUnisolableStackOverflow(error));
    }
}
