package com.fukuemon.depwalk.javaanalyzer.analysis.context;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * context の compile classpath に無い project の source root と classes output。そこの型は呼び出し先にしない。
 *
 * @param hiddenRoots 依存をたどると届くが compile classpath に無い project の source root
 * @param visibleRoots context 自身と compile classpath の project の source root
 * @param hiddenOutputs {@code hiddenRoots} の project の classes output
 * @param visibleOutputs {@code visibleRoots} の project の classes output
 */
public record HiddenSources(
        List<Path> hiddenRoots, List<Path> visibleRoots, List<Path> hiddenOutputs, List<Path> visibleOutputs) {

    public static final HiddenSources NONE = new HiddenSources(List.of(), List.of(), List.of(), List.of());

    public HiddenSources {
        hiddenRoots = hiddenRoots.stream().map(HiddenSources::real).toList();
        visibleRoots = visibleRoots.stream().map(HiddenSources::real).toList();
    }

    /**
     * source の無い型 {@code binaryName} の {@code .class} が、見えない project の classes output だけにあるかを返す。
     */
    public boolean containsClass(String binaryName) {
        String file = binaryName.replace('.', '/') + ".class";
        return hiddenOutputs.stream().anyMatch(output -> Files.isRegularFile(output.resolve(file)))
                && visibleOutputs.stream().noneMatch(output -> Files.isRegularFile(output.resolve(file)));
    }

    public boolean isEmpty() {
        return hiddenRoots.isEmpty();
    }

    /**
     * {@code file} が見えない source root にあるかを返す。root が入れ子のときは深い側で決め、
     * 同じ directory を両方の project が指すときは見えるとする。
     */
    public boolean contains(Path file) {
        if (file == null || hiddenRoots.isEmpty()) {
            return false;
        }
        Path real = real(file);
        return deepest(hiddenRoots, real) > deepest(visibleRoots, real);
    }

    private static int deepest(List<Path> roots, Path file) {
        return roots.stream().filter(file::startsWith).mapToInt(Path::getNameCount).max().orElse(-1);
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }
}
