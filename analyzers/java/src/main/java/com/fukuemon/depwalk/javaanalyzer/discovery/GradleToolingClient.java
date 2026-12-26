package com.fukuemon.depwalk.javaanalyzer.discovery;

import com.fukuemon.depwalk.javaanalyzer.discovery.model.DepwalkGradleModel;
import org.gradle.tooling.GradleConnector;
import org.gradle.tooling.ProjectConnection;
import org.gradle.tooling.model.build.BuildEnvironment;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Tooling API 実装。Gradle operation の standard output / error と、
 * 配布物ダウンロード時に Tooling API が JVM の {@code System.out} / {@code System.err}
 * へ直接書く進捗を明示的な discard sink へ接続する。Gradle 由来の例外は
 * raw message / stack trace を持たない {@link ToolingRequestException} の固定 message へ sanitize する。
 */
public final class GradleToolingClient implements ToolingClient {

    private static final Object STDIO_LOCK = new Object();

    private final String forcedGradleVersion;
    private final File daemonJavaHome;
    private final File gradleUserHome;

    /**
     * 通常経路: wrapper があれば build distribution、なければ同梱 version。
     *
     * @param daemonJavaHome Gradle daemon に使う JVM の java home (明示 override)。
     *     null なら選択を Gradle に委ねる。request の
     *     {@code metadata.gradleJavaHome} に対応する
     */
    public GradleToolingClient(Path daemonJavaHome) {
        this(null, daemonJavaHome, null);
    }

    /**
     * cross-version matrix test 用に target Gradle version を強制する
     * (wrapper 判定を行わない)。production 経路では使用しない。
     *
     * @param forcedGradleVersion 強制する Gradle version。{@code null} なら通常経路
     */
    public GradleToolingClient(String forcedGradleVersion) {
        this(forcedGradleVersion, null, null);
    }

    /** matrix test が forced version と daemon java home を同時に使うための combined 形。 */
    GradleToolingClient(String forcedGradleVersion, Path daemonJavaHome) {
        this(forcedGradleVersion, daemonJavaHome, null);
    }

    /** テスト用に Gradle user home を分離して指定するための constructor。 */
    GradleToolingClient(String forcedGradleVersion, Path daemonJavaHome, Path gradleUserHome) {
        this.forcedGradleVersion = forcedGradleVersion;
        this.daemonJavaHome = daemonJavaHome != null ? daemonJavaHome.toFile() : null;
        this.gradleUserHome = gradleUserHome != null ? gradleUserHome.toFile() : null;
    }

    @Override
    public BuildEnvironmentInfo buildEnvironment(Path workspaceRoot) throws ToolingRequestException {
        try {
            BuildEnvironment environment = runWithSilencedStdio(() -> {
                try (ProjectConnection connection = connect(workspaceRoot)) {
                    var launcher = connection.model(BuildEnvironment.class)
                            .setStandardOutput(OutputStream.nullOutputStream())
                            .setStandardError(OutputStream.nullOutputStream());
                    if (daemonJavaHome != null) {
                        launcher.setJavaHome(daemonJavaHome);
                    }
                    return launcher.get();
                }
            });
            String gradleVersion = environment.getGradle().getGradleVersion();
            Optional<Integer> daemonJavaMajor =
                    javaMajorFromJavaHome(environment.getJava().getJavaHome());
            return new BuildEnvironmentInfo(gradleVersion, daemonJavaMajor);
        } catch (RuntimeException e) {
            throw new ToolingRequestException(
                    DiscoveryFailure.Phase.CONNECT,
                    "could not read the target build environment through the Tooling API");
        }
    }

    @Override
    public DepwalkGradleModel model(Path workspaceRoot, Path initScript) throws ToolingRequestException {
        try {
            return runWithSilencedStdio(() -> {
                try (ProjectConnection connection = connect(workspaceRoot)) {
                    var launcher = connection.model(DepwalkGradleModel.class)
                            .withArguments("--init-script", initScript.toString())
                            .setStandardOutput(OutputStream.nullOutputStream())
                            .setStandardError(OutputStream.nullOutputStream());
                    if (daemonJavaHome != null) {
                        launcher.setJavaHome(daemonJavaHome);
                    }
                    return launcher.get();
                }
            });
        } catch (RuntimeException e) {
            throw new ToolingRequestException(
                    DiscoveryFailure.Phase.MODEL_REQUEST,
                    "the target build could not provide the depwalk build model");
        }
    }

    /**
     * Gradle Tooling API の配布物取得 ({@code org.gradle.wrapper.Logger} と
     * {@code org.gradle.wrapper.Install}) が {@code System.out} / {@code System.err}
     * へ直接書く進捗と警告を捨てる。{@code setStandardOutput} / {@code setStandardError}
     * は build 出力だけを対象にし配布物取得ログを止められないため、呼び出しの間だけ差し替える。
     */
    static <T> T runWithSilencedStdio(Supplier<T> action) {
        synchronized (STDIO_LOCK) {
            PrintStream originalOut = System.out;
            PrintStream originalErr = System.err;
            PrintStream nullStream = new PrintStream(
                    OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8);
            try {
                System.setOut(nullStream);
                System.setErr(nullStream);
                return action.get();
            } finally {
                System.setOut(originalOut);
                System.setErr(originalErr);
            }
        }
    }

    private ProjectConnection connect(Path workspaceRoot) {
        GradleConnector connector = GradleConnector.newConnector()
                .forProjectDirectory(workspaceRoot.toFile());
        if (gradleUserHome != null) {
            connector.useGradleUserHomeDir(gradleUserHome);
        }
        if (forcedGradleVersion != null) {
            connector.useGradleVersion(forcedGradleVersion);
        } else if (hasWrapper(workspaceRoot)) {
            connector.useBuildDistribution();
        } else {
            connector.useGradleVersion(GradleVersionSupport.BUNDLED_GRADLE_VERSION);
        }
        return connector.connect();
    }

    private static boolean hasWrapper(Path workspaceRoot) {
        return Files.isRegularFile(
                workspaceRoot.resolve("gradle").resolve("wrapper").resolve("gradle-wrapper.properties"));
    }

    /**
     * daemon JVM の Java major を java home の {@code release} file から判定
     * する。JVM を起動せず、判定不能なら empty を返す。
     */
    static Optional<Integer> javaMajorFromJavaHome(File javaHome) {
        if (javaHome == null) {
            return Optional.empty();
        }
        Path home = javaHome.toPath();
        Path release = home.resolve("release");
        try {
            for (String line : Files.readAllLines(release)) {
                if (!line.startsWith("JAVA_VERSION=")) {
                    continue;
                }
                String value = line.substring("JAVA_VERSION=".length()).replace("\"", "").trim();
                return parseJavaMajor(value);
            }
        } catch (IOException e) {
            // release file を持たない古い JDK 8 配布へ fallthrough。
        }
        // release file 不在でも JVM は起動しない (判定不能→fatal の契約は維持)。
        // pre-9 の layout 標識 `lib/rt.jar` を持つ java home だけを 8 とみなす
        // (8 未満の JVM は target Gradle の daemon 要件側で拒否される)。
        if (Files.isRegularFile(home.resolve("lib").resolve("rt.jar"))
                && Files.isRegularFile(home.resolve("bin").resolve("java"))) {
            return Optional.of(8);
        }
        return Optional.empty();
    }

    static Optional<Integer> parseJavaMajor(String javaVersion) {
        if (javaVersion == null || javaVersion.isEmpty()) {
            return Optional.empty();
        }
        String[] parts = javaVersion.split("\\.");
        try {
            int first = Integer.parseInt(parts[0].replaceAll("[^0-9].*$", ""));
            if (first == 1 && parts.length > 1) {
                return Optional.of(Integer.parseInt(parts[1]));
            }
            return Optional.of(first);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
