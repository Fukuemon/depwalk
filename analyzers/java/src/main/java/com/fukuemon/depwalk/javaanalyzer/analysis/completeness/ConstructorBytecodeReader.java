package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * project classes output の class file から、constructor が同じクラスの別の constructor へ移るか
 * ({@code this(...)}) を読み取る。
 */
final class ConstructorBytecodeReader {

    private static final String CONSTRUCTOR = "<init>";

    private final List<Path> classesOutputDirs;
    private final Map<String, Map<List<String>, Boolean>> cache = new HashMap<>();

    ConstructorBytecodeReader(List<Path> classesOutputDirs) {
        this.classesOutputDirs = List.copyOf(classesOutputDirs);
    }

    /**
     * constructor がインスタンスの初期化子を実行するかを返す。javac は {@code this(...)} で始まらない
     * constructor にだけ初期化子を入れる。class file か constructor を読めないときは false。
     *
     * @param parameterTypes erasure 済みの引数の型。内部クラスの constructor は、外側のインスタンスの引数を
     *     含まない形も受け付ける
     */
    boolean runsInstanceInitializers(String ownerBinaryName, List<String> parameterTypes) {
        Map<List<String>, Boolean> constructors = cache.computeIfAbsent(ownerBinaryName, this::read);
        Boolean result = constructors.get(parameterTypes);
        int nested = ownerBinaryName.lastIndexOf('$');
        if (result == null && nested >= 0) {
            List<String> withOuterInstance = new ArrayList<>();
            withOuterInstance.add(ownerBinaryName.substring(0, nested));
            withOuterInstance.addAll(parameterTypes);
            result = constructors.get(withOuterInstance);
        }
        return Boolean.TRUE.equals(result);
    }

    private Map<List<String>, Boolean> read(String ownerBinaryName) {
        String internalName = ownerBinaryName.replace('.', '/');
        Path classFile = classesOutputDirs.stream()
                .map(dir -> dir.resolve(internalName + ".class"))
                .filter(Files::isRegularFile)
                .findFirst()
                .orElse(null);
        if (classFile == null) {
            return Map.of();
        }
        Map<List<String>, Boolean> constructors = new HashMap<>();
        try (InputStream in = Files.newInputStream(classFile)) {
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    if (!CONSTRUCTOR.equals(name)) {
                        return null;
                    }
                    List<String> parameterTypes = new ArrayList<>();
                    for (Type argument : Type.getArgumentTypes(descriptor)) {
                        parameterTypes.add(argument.getClassName());
                    }
                    return new InvocationVisitor(internalName,
                            delegates -> constructors.put(parameterTypes, !delegates));
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
        return constructors;
    }

    /**
     * constructor の本体から、受け手を初期化する {@code <init>} の呼び出しを 1 つ見つける。
     * {@code new T(...)} の {@code <init>} は直前の {@code NEW} と対になるので、対の無いものがそれに当たる。
     */
    private static final class InvocationVisitor extends MethodVisitor {

        private final String ownerInternalName;
        private final Consumer<Boolean> delegates;
        private int pendingNews;
        private boolean found;

        InvocationVisitor(String ownerInternalName, Consumer<Boolean> delegates) {
            super(Opcodes.ASM9);
            this.ownerInternalName = ownerInternalName;
            this.delegates = delegates;
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            if (opcode == Opcodes.NEW) {
                pendingNews++;
            }
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if (found || opcode != Opcodes.INVOKESPECIAL || !CONSTRUCTOR.equals(name)) {
                return;
            }
            if (pendingNews > 0) {
                pendingNews--;
                return;
            }
            found = true;
            delegates.accept(owner.equals(ownerInternalName));
        }
    }
}
