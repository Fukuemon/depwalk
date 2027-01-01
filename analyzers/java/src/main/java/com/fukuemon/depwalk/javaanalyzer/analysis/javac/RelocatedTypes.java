package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;

import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;

import static com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.normalizeReal;

/**
 * {@code -sourcepath} の上で、型の名前から決まる path に無いトップレベル型を扱う。
 * javac は package の型をファイルの名前で登録するので、こうした型は、そのファイルを読むまで package に無いものになり、
 * 同じ単純名の {@code import *} や {@code java.lang} の型が選ばれる。
 */
final class RelocatedTypes {

    private RelocatedTypes() {
    }

    /** 型の名前から決まる path に無いトップレベル型と、それを宣言するファイル。 */
    record RelocatedType(Path file, String packageName, String simpleName) {
    }

    /**
     * 型の名前を持つ別名で、{@link RelocatedType} のファイルを javac に見せる file object。
     * 内容と URI は元のファイルと同じ。
     */
    static final class AliasFileObject extends SimpleJavaFileObject {

        private final RelocatedType type;
        private final JavaFileObject source;

        AliasFileObject(RelocatedType type, JavaFileObject source) {
            super(source.toUri(), Kind.SOURCE);
            this.type = type;
            this.source = source;
        }

        Path file() {
            return type.file();
        }

        String binaryName() {
            return type.packageName().isEmpty() ? type.simpleName() : type.packageName() + "." + type.simpleName();
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) throws IOException {
            return source.getCharContent(ignoreEncodingErrors);
        }

        @Override
        public boolean isNameCompatible(String simpleName, Kind kind) {
            return kind == Kind.SOURCE && type.simpleName().equals(simpleName);
        }

        @Override
        public long getLastModified() {
            return source.getLastModified();
        }
    }

    /**
     * {@code scanRoots} のファイルから、javac に別名で見せる型を返す。次の型は、javac が今のまま見つけるので含めない。
     * <ul>
     * <li>コンパイルの対象のファイルの型</li>
     * <li>型の名前から決まる path のファイルが、どれかの source root にある型</li>
     * <li>{@code .class} が {@code projectOutputs} か依存の classpath にある型</li>
     * </ul>
     * 読めないファイルは飛ばす。
     */
    static List<RelocatedType> find(
            JavaCompiler compiler,
            List<String> parseOptions,
            Set<Path> sourceRoots,
            List<Path> scanRoots,
            List<Path> contextFiles,
            List<Path> projectOutputs,
            Predicate<String> dependencyClassFiles,
            SourceReader sourceReader) throws IOException {
        Set<Path> compiled = contextFiles.stream().map(JavacCallIndex::normalizeReal).collect(Collectors.toSet());
        List<JavaFileObject> fileObjects = new ArrayList<>();
        for (Path root : scanRoots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path file : walk.filter(p -> p.toString().endsWith(".java") && Files.isRegularFile(p))
                        .sorted().toList()) {
                    Path real = normalizeReal(file);
                    if (compiled.contains(real) || file.endsWith("module-info.java")) {
                        continue;
                    }
                    try {
                        String text = sourceReader.read(real, file);
                        fileObjects.add(new GeneratedMemberStubber.InMemoryJavaFileObject(real.toUri(), text));
                    } catch (IOException e) {
                        // constraint: 依存の読めないファイル 1 つで、context の javac の索引を使えなくしない。
                    }
                }
            }
        }
        List<RelocatedType> found = new ArrayList<>();
        if (fileObjects.isEmpty()) {
            return found;
        }
        Set<String> names = new HashSet<>();
        try (StandardJavaFileManager standardFm =
                        compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
             GeneratedMemberStubber.PluginBlockingFileManager fm =
                     new GeneratedMemberStubber.PluginBlockingFileManager(standardFm)) {
            JavacTask task = (JavacTask) compiler.getTask(
                    Writer.nullWriter(), fm, diagnostic -> { }, parseOptions, null, fileObjects);
            for (CompilationUnitTree cu : task.parse()) {
                String packageName = cu.getPackageName() == null ? "" : cu.getPackageName().toString();
                for (Tree declaration : cu.getTypeDecls()) {
                    if (!(declaration instanceof ClassTree type) || type.getSimpleName().isEmpty()) {
                        continue;
                    }
                    String simpleName = type.getSimpleName().toString();
                    String path = packageName.isEmpty() ? simpleName : packageName.replace('.', '/') + "/" + simpleName;
                    URI uri = cu.getSourceFile().toUri();
                    boolean visible = sourceRoots.stream().anyMatch(r -> Files.isRegularFile(r.resolve(path + ".java")))
                            || projectOutputs.stream().anyMatch(o -> Files.exists(o.resolve(path + ".class")))
                            || dependencyClassFiles.test(path + ".class");
                    if (!visible && names.add(path)) {
                        found.add(new RelocatedType(Path.of(uri), packageName, simpleName));
                    }
                }
            }
        }
        return found;
    }
}
