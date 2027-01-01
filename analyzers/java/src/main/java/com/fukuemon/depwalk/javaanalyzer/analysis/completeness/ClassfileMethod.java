package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * classfile が宣言する 1 つの method と、その本体が行う static の呼び出し。
 *
 * @param name constructor は {@code <init>}
 * @param parameterTypes erasure 済み引数の binary name 列
 */
public record ClassfileMethod(
        String name, List<String> parameterTypes, boolean synthetic, List<StaticCall> staticCalls) {

    /** {@code invokestatic} の呼び出し先。 */
    public record StaticCall(String ownerBinaryName, String methodName) {
    }

    /** @return classfile が member として持つ class の binary name。名前順。classfile を読めないときは空 */
    static List<String> memberClasses(Path classFile) {
        TreeSet<String> names = new TreeSet<>();
        try {
            ClassReader reader = new ClassReader(Files.readAllBytes(classFile));
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visitInnerClass(String name, String outerName, String innerName, int access) {
                    if (reader.getClassName().equals(outerName)) {
                        names.add(name.replace('/', '.'));
                    }
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        return List.copyOf(names);
    }

    /** @return classfile を読めないときは empty */
    static Optional<List<ClassfileMethod>> read(Path classFile) {
        List<ClassfileMethod> methods = new ArrayList<>();
        try {
            new ClassReader(Files.readAllBytes(classFile)).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    List<String> parameters =
                            Arrays.stream(Type.getArgumentTypes(descriptor)).map(Type::getClassName).toList();
                    List<StaticCall> calls = new ArrayList<>();
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(
                                int opcode, String owner, String called, String type, boolean isInterface) {
                            if (opcode == Opcodes.INVOKESTATIC) {
                                calls.add(new StaticCall(owner.replace('/', '.'), called));
                            }
                        }

                        @Override
                        public void visitEnd() {
                            methods.add(new ClassfileMethod(name, parameters,
                                    (access & Opcodes.ACC_SYNTHETIC) != 0, List.copyOf(calls)));
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(methods));
    }
}
