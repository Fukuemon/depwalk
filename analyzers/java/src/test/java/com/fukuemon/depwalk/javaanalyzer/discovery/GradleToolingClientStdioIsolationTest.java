package com.fukuemon.depwalk.javaanalyzer.discovery;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("GradleToolingClient の配布物ダウンロード時の標準出力と標準エラーの隔離")
class GradleToolingClientStdioIsolationTest {

    @Test
    @DisplayName("配布物が Gradle user home に無い状態で接続するとき、ダウンロード進捗が System.out と System.err に出ず、呼び出し後に元へ戻る")
    void distributionDownloadDoesNotLeakToStandardStreams(@TempDir Path tempDir) throws Exception {
        byte[] dummyZip = createDummyZipBytes();
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/gradle-test-bin.zip", exchange -> {
            requestCount.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, dummyZip.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(dummyZip);
            }
        });
        server.start();

        Path workspace = Files.createDirectories(tempDir.resolve("workspace")).toRealPath();
        Path wrapperDir = Files.createDirectories(workspace.resolve("gradle/wrapper"));
        int port = server.getAddress().getPort();
        Files.writeString(wrapperDir.resolve("gradle-wrapper.properties"),
                "distributionBase=GRADLE_USER_HOME\n"
                        + "distributionPath=wrapper/dists\n"
                        + "distributionUrl=http\\://127.0.0.1\\:" + port + "/gradle-test-bin.zip\n"
                        + "zipStoreBase=GRADLE_USER_HOME\n"
                        + "zipStorePath=wrapper/dists\n");
        Path gradleUserHome = Files.createDirectories(tempDir.resolve("gradle-user-home")).toRealPath();

        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream testOut = new PrintStream(capturedOut, true, StandardCharsets.UTF_8);
        PrintStream testErr = new PrintStream(capturedErr, true, StandardCharsets.UTF_8);
        try {
            System.setOut(testOut);
            System.setErr(testErr);

            GradleToolingClient client = new GradleToolingClient(null, null, gradleUserHome);
            assertThrows(ToolingClient.ToolingRequestException.class,
                    () -> client.buildEnvironment(workspace));

            assertSame(testOut, System.out, "System.out must be restored after the Tooling API call");
            assertSame(testErr, System.err, "System.err must be restored after the Tooling API call");
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            server.stop(0);
        }

        assertTrue(requestCount.get() >= 1, "local distribution server must have been queried");
        assertEquals("", capturedOut.toString(StandardCharsets.UTF_8),
                "distribution download progress must not leak to System.out");
        assertEquals("", capturedErr.toString(StandardCharsets.UTF_8),
                "distribution install output must not leak to System.err");
    }

    @Test
    @DisplayName("runWithSilencedStdio が正常終了するとき、System.out と System.err への出力を捨てて呼び出し後に元へ戻す")
    void runWithSilencedStdioDiscardsOutputAndRestoresOnSuccess() {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream testOut = new PrintStream(capturedOut, true, StandardCharsets.UTF_8);
        PrintStream testErr = new PrintStream(capturedErr, true, StandardCharsets.UTF_8);
        try {
            System.setOut(testOut);
            System.setErr(testErr);

            String result = GradleToolingClient.runWithSilencedStdio(() -> {
                System.out.println("progress-stdout");
                System.err.println("progress-stderr");
                return "ok";
            });

            assertEquals("ok", result);
            assertSame(testOut, System.out);
            assertSame(testErr, System.err);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }

        assertEquals("", capturedOut.toString(StandardCharsets.UTF_8));
        assertEquals("", capturedErr.toString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("runWithSilencedStdio が例外で中断するときも、出力を捨てて System.out と System.err を元へ戻す")
    void runWithSilencedStdioRestoresOnException() {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream testOut = new PrintStream(capturedOut, true, StandardCharsets.UTF_8);
        PrintStream testErr = new PrintStream(capturedErr, true, StandardCharsets.UTF_8);
        try {
            System.setOut(testOut);
            System.setErr(testErr);

            assertThrows(IllegalStateException.class, () -> GradleToolingClient.runWithSilencedStdio(() -> {
                System.out.println("progress-before-throw");
                System.err.println("error-before-throw");
                throw new IllegalStateException("boom");
            }));

            assertSame(testOut, System.out);
            assertSame(testErr, System.err);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }

        assertEquals("", capturedOut.toString(StandardCharsets.UTF_8));
        assertEquals("", capturedErr.toString(StandardCharsets.UTF_8));
    }

    private static byte[] createDummyZipBytes() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("gradle-test/README.txt"));
            zip.write("dummy".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }
}
