package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.sun.source.tree.AnnotatedTypeTree;
import com.sun.source.tree.ArrayTypeTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.Trees;

import java.io.IOException;
import java.io.Writer;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticListener;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;

/**
 * ソースに現れない生成 member (Lombok などが生成する getter / constructor / builder 等) を
 * project 所有の {@code .class} から読み取り、メモリ上のソース文字列へ宣言スタブとして差し込む。
 *
 * <p>外部 jar の {@code .class} は読まず、呼び出し元が渡す {@code projectOutputs} だけを探索する。
 * また、元のソース文字列に対する各挿入区間 ({@link Insertion}) を保持し、スタブ挿入後の文字オフセットから
 * 元のソースの正確な行・列への復元と、解決先が注入スタブ宣言か実ソース宣言かの判定を保証する。
 */
final class GeneratedMemberStubber {

    private static final int ACC_PUBLIC = 0x0001;
    private static final int ACC_PRIVATE = 0x0002;
    private static final int ACC_PROTECTED = 0x0004;
    private static final int ACC_STATIC = 0x0008;

    /**
     * スタブ文字列 1 件の挿入区間。
     *
     * @param originalOffset 元ソース上の挿入位置 (0-based)
     * @param stubbedStart スタブ挿入後テキスト上の開始位置 (0-based、inclusive)
     * @param length 挿入した文字列の長さ
     */
    record Insertion(int originalOffset, int stubbedStart, int length) {
    }

    /**
     * javac の解決を信用できないメンバー宣言の記録。型構文を書けずスタブにできなかったメソッド、スタブを
     * 差し込まない型で javac に見えないメソッド、単純名が同じ別の型の overload などがスタブにならず、
     * {@code .class} にだけ残るメソッドを記録する。
     *
     * @param ownerBinaryName 宣言型の JVM binary name
     * @param memberName メソッド名 (constructor は {@code <init>})
     * @param arity ソース上の引数数 (可変長引数の場合は可変長パラメータを含む数)
     * @param varargs 可変長引数か
     */
    record UnresolvableMember(String ownerBinaryName, String memberName, int arity, boolean varargs) {

        boolean matchesCall(int argCount, boolean callIsVarargs) {
            return aritiesOverlap(arity, varargs, argCount, callIsVarargs);
        }
    }

    /**
     * 型構文を書けずスタブ追加を見送った生成フィールドの記録。
     *
     * @param ownerBinaryName 宣言型の JVM binary name
     * @param fieldName フィールド名
     */
    record UnresolvableField(String ownerBinaryName, String fieldName) {
    }

    /** {@code .class} に宣言されている有効メソッド 1 件の erasure 済み署名 ({@code analyze()} 後の厳密比較用)。 */
    record ClassMethodSignature(String name, List<String> erasedParamBinaryNames, boolean varargs) {
    }

    /**
     * メモリ上で生成 member を差し込んだソース表現。
     *
     * @param realPath 実ファイルの正規化済みパス
     * @param originalText 元のソース全文
     * @param stubbedText javac に渡すスタブ挿入後ソース全文
     * @param lineMap 元ソース基準の行・列変換表
     * @param insertions {@code stubbedStart} 昇順の挿入区間一覧
     * @param unresolvableMembers 型構文を書けずスタブ化を見送ったメンバー一覧
     * @param unresolvableFields 型構文を書けずスタブ化を見送ったフィールド一覧
     * @param topLevelTypeNames このファイルで宣言されたトップレベル型の完全修飾名一覧
     */
    record StubbedSource(
            Path realPath,
            String originalText,
            String stubbedText,
            SourceLineMap lineMap,
            List<Insertion> insertions,
            Set<UnresolvableMember> unresolvableMembers,
            Set<UnresolvableField> unresolvableFields,
            Set<String> topLevelTypeNames) {

        static StubbedSource unmodified(Path realPath, String originalText) {
            return new StubbedSource(
                    realPath,
                    originalText,
                    originalText,
                    SourceLineMap.of(originalText),
                    List.of(),
                    Set.of(),
                    Set.of(),
                    Set.of());
        }

        static StubbedSource unmodifiedWithMetadata(
                Path realPath,
                String originalText,
                Set<UnresolvableMember> unresolvableMembers,
                Set<UnresolvableField> unresolvableFields,
                Set<String> topLevelTypeNames) {
            return new StubbedSource(
                    realPath,
                    originalText,
                    originalText,
                    SourceLineMap.of(originalText),
                    List.of(),
                    Set.copyOf(unresolvableMembers),
                    Set.copyOf(unresolvableFields),
                    Set.copyOf(topLevelTypeNames));
        }

        /** {@code stubbedOffset} が注入スタブ区間内にあるかを返す。 */
        boolean isInsertedOffset(long stubbedOffset) {
            if (stubbedOffset < 0 || insertions.isEmpty()) {
                return false;
            }
            for (Insertion insertion : insertions) {
                if (stubbedOffset < insertion.stubbedStart()) {
                    return false;
                }
                if (stubbedOffset < insertion.stubbedStart() + insertion.length()) {
                    return true;
                }
            }
            return false;
        }

        /** スタブ挿入後の文字オフセットを、元ソース上の文字オフセットへ戻す。 */
        int toOriginalOffset(long stubbedOffset) {
            if (stubbedOffset <= 0) {
                return 0;
            }
            int shift = 0;
            for (Insertion insertion : insertions) {
                if (stubbedOffset < insertion.stubbedStart()) {
                    break;
                }
                if (stubbedOffset < insertion.stubbedStart() + insertion.length()) {
                    return insertion.originalOffset();
                }
                shift += insertion.length();
            }
            int original = (int) (stubbedOffset - shift);
            return Math.max(0, Math.min(original, originalText.length()));
        }

        /** スタブ挿入後の文字オフセットに対応する、元ソース上の 1 始まり行・列を返す。 */
        SourceLineMap.Position originalPosition(long stubbedOffset) {
            return lineMap.positionAt(toOriginalOffset(stubbedOffset));
        }

        /** javac に渡すメモリ上の {@link JavaFileObject} を作る (元の URI を維持する)。 */
        JavaFileObject toJavaFileObject() {
            return new InMemoryJavaFileObject(realPath.toUri(), stubbedText);
        }
    }

    /** 元のファイル URI を保ったままメモリ上のテキストを返す {@link JavaFileObject}。 */
    static final class InMemoryJavaFileObject extends SimpleJavaFileObject {

        private final String content;

        InMemoryJavaFileObject(URI uri, String content) {
            super(uri, Kind.SOURCE);
            this.content = content;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return content;
        }
    }

    /**
     * 対象の classpath にある javac plugin や annotation processor のロードを防ぐため、
     * processor path / classpath 用のクラスローダー要求に対象外 (platform) のローダーを返す file manager。
     */
    static class PluginBlockingFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {

        PluginBlockingFileManager(StandardJavaFileManager fileManager) {
            super(fileManager);
        }

        @Override
        public ClassLoader getClassLoader(Location location) {
            if (location == StandardLocation.ANNOTATION_PROCESSOR_PATH
                    || location == StandardLocation.ANNOTATION_PROCESSOR_MODULE_PATH
                    || location == StandardLocation.CLASS_PATH) {
                return ClassLoader.getPlatformClassLoader();
            }
            return super.getClassLoader(location);
        }
    }

    private record MethodKey(String name, List<String> simpleParamTypes) {
    }

    private record StubMethod(boolean constructor, int sourceArity, String declaration) {
    }

    /** 2 つのメソッド・コンストラクタ宣言が、同じ呼び出し引数数で競合しうるかを判定する。 */
    static boolean aritiesOverlap(int arity1, boolean varargs1, int arity2, boolean varargs2) {
        if (!varargs1 && !varargs2) {
            return arity1 == arity2;
        }
        if (varargs1 && varargs2) {
            return true;
        }
        if (varargs1) {
            return arity2 >= Math.max(0, arity1 - 1);
        }
        return arity1 >= Math.max(0, arity2 - 1);
    }

    private final JavaCompiler compiler;
    private final List<String> parseOptions;
    private final List<Path> projectOutputs;
    private final SourceReader sourceReader;

    GeneratedMemberStubber(
            JavaCompiler compiler, List<String> parseOptions, List<Path> projectOutputs, SourceReader sourceReader) {
        this.sourceReader = sourceReader;
        this.compiler = compiler;
        this.parseOptions = List.copyOf(parseOptions);
        this.projectOutputs = List.copyOf(projectOutputs);
    }

    /**
     * 指定した複数ソースファイルに生成 member の宣言スタブを差し込む。
     * {@code projectOutputs} が空のときは parse を行わず元テキストをそのまま返す。
     */
    Map<Path, StubbedSource> stubFiles(List<Path> files) throws IOException {
        return stubFiles(files, null);
    }

    /**
     * 依存のソースに {@link #stubFiles} と同じ処理をする。置き換えて読んで構文の誤りがあるファイルは、結果に含めず、
     * 置き換えた文字列を {@code unstubbed} に実体の path で入れる。
     */
    Map<Path, StubbedSource> stubDependencyFiles(List<Path> files, Map<Path, String> unstubbed) throws IOException {
        return stubFiles(files, unstubbed);
    }

    private Map<Path, StubbedSource> stubFiles(List<Path> files, Map<Path, String> unstubbed) throws IOException {
        Map<Path, StubbedSource> result = new HashMap<>();
        if (files.isEmpty()) {
            return result;
        }
        if (projectOutputs.isEmpty()) {
            for (Path file : files) {
                Path real = normalizeReal(file);
                result.put(real, StubbedSource.unmodified(real, sourceReader.read(real, file)));
            }
            return result;
        }
        List<Path> realFiles = new ArrayList<>(files.size());
        Map<Path, String> originalTexts = new HashMap<>();
        for (Path file : files) {
            Path real = normalizeReal(file);
            if (!originalTexts.containsKey(real)) {
                realFiles.add(real);
                originalTexts.put(real, sourceReader.read(real, file));
            }
        }
        try (StandardJavaFileManager standardFm =
                        compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
             PluginBlockingFileManager fm = new PluginBlockingFileManager(standardFm)) {
            List<JavaFileObject> fileObjects = new ArrayList<>(realFiles.size());
            for (Path real : realFiles) {
                fileObjects.add(new InMemoryJavaFileObject(real.toUri(), originalTexts.get(real)));
            }
            Set<Path> erroneous = new HashSet<>();
            DiagnosticListener<JavaFileObject> errors = diagnostic -> {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getSource() != null) {
                    erroneous.add(normalizeReal(Path.of(diagnostic.getSource().toUri())));
                }
            };
            JavacTask parseTask = (JavacTask) compiler.getTask(
                    Writer.nullWriter(), fm, errors, parseOptions, null, fileObjects);
            SourcePositions positions = Trees.instance(parseTask).getSourcePositions();
            Iterable<? extends CompilationUnitTree> units = parseTask.parse();
            if (unstubbed != null) {
                // constraint: 置き換えで構文が壊れると、parser の回復で消えた宣言が .class にだけある宣言に見えて、
                // 呼び出しの線が消える。
                erroneous.stream()
                        .filter(sourceReader.replaced()::containsKey)
                        .forEach(real -> unstubbed.put(real, originalTexts.get(real)));
            }
            for (CompilationUnitTree cu : units) {
                Path real = normalizeReal(Path.of(cu.getSourceFile().toUri()));
                String originalText = originalTexts.get(real);
                if (originalText == null || (unstubbed != null && unstubbed.containsKey(real))) {
                    continue;
                }
                result.put(real, stubCompilationUnit(cu, real, originalText, positions));
            }
        }
        if (unstubbed != null) {
            realFiles.removeIf(unstubbed::containsKey);
        }
        for (Path real : realFiles) {
            result.putIfAbsent(real, StubbedSource.unmodified(real, originalTexts.get(real)));
        }
        return result;
    }

    private StubbedSource stubCompilationUnit(
            CompilationUnitTree cu, Path realPath, String originalText, SourcePositions positions) throws IOException {
        String pkgDot = cu.getPackageName() == null ? "" : cu.getPackageName().toString() + ".";
        String pkgPrefix = cu.getPackageName() == null
                ? ""
                : cu.getPackageName().toString().replace('.', '/') + "/";
        TreeMap<Integer, String> insertionsByOffset = new TreeMap<>();
        Set<UnresolvableMember> unresolvableMembers = new LinkedHashSet<>();
        Set<UnresolvableField> unresolvableFields = new LinkedHashSet<>();
        Set<String> topLevelTypeNames = new LinkedHashSet<>();
        for (Tree decl : cu.getTypeDecls()) {
            if (decl instanceof ClassTree classTree && !classTree.getSimpleName().isEmpty()) {
                topLevelTypeNames.add(pkgDot + classTree.getSimpleName());
                collectClassInsertions(
                        cu,
                        classTree,
                        pkgPrefix + classTree.getSimpleName(),
                        originalText,
                        positions,
                        insertionsByOffset,
                        unresolvableMembers,
                        unresolvableFields);
            }
        }
        if (insertionsByOffset.isEmpty()) {
            return (unresolvableMembers.isEmpty() && unresolvableFields.isEmpty() && topLevelTypeNames.isEmpty())
                    ? StubbedSource.unmodified(realPath, originalText)
                    : StubbedSource.unmodifiedWithMetadata(
                            realPath, originalText, unresolvableMembers, unresolvableFields, topLevelTypeNames);
        }
        return applyInsertions(
                realPath, originalText, insertionsByOffset, unresolvableMembers, unresolvableFields, topLevelTypeNames);
    }

    private void collectClassInsertions(
            CompilationUnitTree cu,
            ClassTree classTree,
            String internalName,
            String originalText,
            SourcePositions positions,
            TreeMap<Integer, String> insertionsByOffset,
            Set<UnresolvableMember> unresolvableMembers,
            Set<UnresolvableField> unresolvableFields) throws IOException {
        Set<String> declaredNested = new HashSet<>();
        for (Tree member : classTree.getMembers()) {
            if (member instanceof ClassTree nested && !nested.getSimpleName().isEmpty()) {
                String nestedName = nested.getSimpleName().toString();
                declaredNested.add(nestedName);
                collectClassInsertions(
                        cu,
                        nested,
                        internalName + "$" + nestedName,
                        originalText,
                        positions,
                        insertionsByOffset,
                        unresolvableMembers,
                        unresolvableFields);
            }
        }
        Tree.Kind kind = classTree.getKind();
        if (kind == Tree.Kind.INTERFACE || kind == Tree.Kind.ANNOTATION_TYPE) {
            return;
        }
        Path classFile = findProjectClassFile(internalName);
        if (classFile == null) {
            return;
        }
        long endPos = positions.getEndPosition(cu, classTree);
        if (endPos <= 0 || endPos > Integer.MAX_VALUE) {
            return;
        }
        Map<MethodKey, Integer> sourceMethodCounts = new HashMap<>();
        Set<String> sourceFields = new HashSet<>();
        Set<String> recordComponentNames = new HashSet<>();
        int recordComponentCount = 0;
        boolean hasExplicitConstructor = false;
        boolean isRecord = kind == Tree.Kind.RECORD;
        for (Tree member : classTree.getMembers()) {
            if (member instanceof MethodTree mt) {
                String name = mt.getName().toString();
                if ("<init>".equals(name)) {
                    hasExplicitConstructor = true;
                }
                List<? extends VariableTree> params = mt.getParameters();
                List<String> paramTypes = params.stream()
                        .map(param -> simpleTypeName(param.getType()))
                        .toList();
                sourceMethodCounts.merge(new MethodKey(name, paramTypes), 1, Integer::sum);
            } else if (member instanceof VariableTree vt) {
                String fieldName = vt.getName().toString();
                sourceFields.add(fieldName);
                if (isRecord && !vt.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.STATIC)) {
                    recordComponentNames.add(fieldName);
                    recordComponentCount++;
                }
            }
        }
        boolean isEnum = kind == Tree.Kind.ENUM;
        ClassModel classModel;
        try {
            classModel = ClassFile.of().parse(classFile);
        } catch (RuntimeException e) {
            return;
        }
        String body = generateMissingMembers(
                classModel,
                classTree.getSimpleName().toString(),
                sourceMethodCounts,
                sourceFields,
                declaredNested,
                hasExplicitConstructor,
                isEnum,
                isRecord,
                false,
                recordComponentNames,
                recordComponentCount,
                unresolvableMembers,
                unresolvableFields);
        if (!body.isEmpty()) {
            // enum は定数末尾のセミコロンを省けるため、閉じ括弧の直前に `;` を置いて安全に member 節を開く。
            insertionsByOffset.put((int) endPos - 1, (isEnum ? ";" : "") + body);
        }
    }

    private String generateMissingMembers(
            ClassModel cm,
            String simpleName,
            Map<MethodKey, Integer> sourceMethodCounts,
            Set<String> sourceFields,
            Set<String> declaredNested,
            boolean hasExplicitConstructor,
            boolean isEnum,
            boolean isRecord,
            boolean isInterface,
            Set<String> recordComponentNames,
            int recordComponentCount,
            Set<UnresolvableMember> unresolvableMembers,
            Set<UnresolvableField> unresolvableFields) throws IOException {
        StringBuilder sb = new StringBuilder();
        String selfInternal = cm.thisClass().asInternalName();
        String selfBinary = selfInternal.replace('/', '.');

        for (FieldModel field : cm.fields()) {
            if (field.flags().has(AccessFlag.SYNTHETIC) || (isEnum && field.flags().has(AccessFlag.ENUM))) {
                continue;
            }
            String fieldName = field.fieldName().stringValue();
            if (sourceFields.contains(fieldName) || isJvmInternalName(fieldName)) {
                continue;
            }
            Signature sig = field.findAttribute(Attributes.signature())
                    .map(attr -> attr.asTypeSignature())
                    .orElseGet(() -> Signature.of(field.fieldTypeSymbol()));
            String typeText = formatType(sig);
            if (typeText == null) {
                unresolvableFields.add(new UnresolvableField(selfBinary, fieldName));
                continue;
            }
            if (isInterface) {
                sb.append(' ').append(typeText).append(' ').append(fieldName)
                        .append('=').append(defaultValueLiteral(sig)).append(';');
            } else {
                // final を付けると初期化子なしフィールドで javac のエラーになるため、アクセス修飾子と static だけを出す。
                sb.append(' ').append(formatAccess(field.flags().flagsMask()))
                        .append(typeText).append(' ').append(fieldName).append(';');
            }
        }

        boolean isNonStaticInner = !isInterface && !isEnum && !isRecord && isNonStaticInnerClass(cm);
        // 事前パス: .class 側の MethodKey (名前 + 単純引数型名列) の件数を集計し、
        // ソースと同じ単純名の組が .class 側に多く存在するケース (例: ソース m(a.D)、.class m(a.D) + m(b.D)) を検出する。
        Map<MethodKey, Integer> classMethodCounts = new HashMap<>();
        Map<MethodKey, Boolean> classMethodHasVarargs = new HashMap<>();
        Set<String> countedDescriptors = new HashSet<>();
        for (MethodModel method : cm.methods()) {
            if (!isEligibleClassMethod(method, isInterface, isEnum, isRecord, isNonStaticInner, selfInternal,
                    recordComponentNames, recordComponentCount)) {
                continue;
            }
            String name = method.methodName().stringValue();
            String descriptorKey = name + method.methodTypeSymbol().descriptorString();
            if (!countedDescriptors.add(descriptorKey)) {
                continue;
            }
            boolean isCtor = "<init>".equals(name);
            int outerParams = isCtor && isNonStaticInner ? 1 : 0;
            MethodSignature methodSig = method.findAttribute(Attributes.signature())
                    .map(attr -> attr.asMethodSignature())
                    .orElseGet(() -> MethodSignature.of(method.methodTypeSymbol()));
            int skip = (outerParams == 1 && methodSig.arguments().size() == method.methodTypeSymbol().parameterCount())
                    ? 1
                    : 0;
            List<String> simpleParamNames = new ArrayList<>();
            for (int i = skip; i < methodSig.arguments().size(); i++) {
                simpleParamNames.add(simpleNameOfSignature(methodSig.arguments().get(i)));
            }
            MethodKey key = new MethodKey(name, simpleParamNames);
            classMethodCounts.merge(key, 1, Integer::sum);
            if (method.flags().has(AccessFlag.VARARGS)) {
                classMethodHasVarargs.put(key, Boolean.TRUE);
            }
        }
        Set<MethodKey> ambiguousSimpleNameKeys = new HashSet<>();
        for (Map.Entry<MethodKey, Integer> entry : classMethodCounts.entrySet()) {
            MethodKey key = entry.getKey();
            int sourceCount = sourceMethodCounts.getOrDefault(key, 0);
            if (sourceCount > 0 && entry.getValue() > sourceCount) {
                ambiguousSimpleNameKeys.add(key);
            }
        }

        Set<String> emittedMethodKeys = new HashSet<>();
        List<StubMethod> ctorStubs = new ArrayList<>();
        List<StubMethod> methodStubs = new ArrayList<>();
        boolean hasNonZeroGeneratedCtor = false;

        for (MethodModel method : cm.methods()) {
            if (!isEligibleClassMethod(method, isInterface, isEnum, isRecord, isNonStaticInner, selfInternal,
                    recordComponentNames, recordComponentCount)) {
                continue;
            }
            String name = method.methodName().stringValue();
            boolean isCtor = "<init>".equals(name);
            int outerParams = isCtor && isNonStaticInner ? 1 : 0;
            int sourceArity = method.methodTypeSymbol().parameterCount() - outerParams;
            boolean varargs = method.flags().has(AccessFlag.VARARGS);
            String descriptorKey = name + method.methodTypeSymbol().descriptorString();
            if (!emittedMethodKeys.add(descriptorKey)) {
                continue;
            }
            MethodSignature methodSig = method.findAttribute(Attributes.signature())
                    .map(attr -> attr.asMethodSignature())
                    .orElseGet(() -> MethodSignature.of(method.methodTypeSymbol()));
            int skip = (outerParams == 1 && methodSig.arguments().size() == method.methodTypeSymbol().parameterCount())
                    ? 1
                    : 0;
            List<String> simpleParamNames = new ArrayList<>();
            List<String> formattedParamTypes = new ArrayList<>();
            boolean valid = true;
            for (int i = skip; i < methodSig.arguments().size(); i++) {
                Signature argSig = methodSig.arguments().get(i);
                simpleParamNames.add(simpleNameOfSignature(argSig));
                String formatted = formatType(argSig);
                if (formatted == null) {
                    valid = false;
                } else {
                    formattedParamTypes.add(formatted);
                }
            }
            MethodKey key = new MethodKey(name, simpleParamNames);
            if (ambiguousSimpleNameKeys.contains(key)) {
                continue;
            }
            if (declaredInSource(sourceMethodCounts.keySet(), key, methodSig.arguments(), skip)) {
                continue;
            }
            if (!valid) {
                unresolvableMembers.add(new UnresolvableMember(selfBinary, name, sourceArity, varargs));
                continue;
            }
            String typeParams = formatTypeParams(methodSig.typeParameters());
            if (typeParams == null) {
                unresolvableMembers.add(new UnresolvableMember(selfBinary, name, sourceArity, varargs));
                continue;
            }
            String returnType = isCtor ? "" : formatType(methodSig.result());
            if (returnType == null) {
                unresolvableMembers.add(new UnresolvableMember(selfBinary, name, sourceArity, varargs));
                continue;
            }
            StringBuilder params = new StringBuilder();
            for (int i = 0; i < formattedParamTypes.size(); i++) {
                if (i > 0) {
                    params.append(',');
                }
                String paramType = formattedParamTypes.get(i);
                if (varargs && i == formattedParamTypes.size() - 1 && paramType.endsWith("[]")) {
                    paramType = paramType.substring(0, paramType.length() - 2) + "...";
                }
                params.append(paramType).append(" p").append(i);
            }
            StringBuilder decl = new StringBuilder();
            if (isCtor) {
                decl.append(' ').append(formatAccess(method.flags().flagsMask())).append(typeParams)
                        .append(simpleName).append('(').append(params).append("){}");
                if (sourceArity > 0) {
                    hasNonZeroGeneratedCtor = true;
                }
                ctorStubs.add(new StubMethod(true, sourceArity, decl.toString()));
            } else {
                boolean isAbstract = method.flags().has(AccessFlag.ABSTRACT);
                boolean isStatic = method.flags().has(AccessFlag.STATIC);
                if (isInterface) {
                    decl.append(' ');
                    if (isStatic) {
                        decl.append("static ");
                    } else if (!isAbstract) {
                        decl.append("default ");
                    }
                    decl.append(typeParams).append(returnType).append(' ').append(name)
                            .append('(').append(params).append(')')
                            .append(isAbstract ? ";" : "{throw null;}");
                } else {
                    decl.append(' ').append(formatAccess(method.flags().flagsMask()));
                    if (isAbstract) {
                        decl.append("abstract ");
                    }
                    decl.append(typeParams).append(returnType).append(' ').append(name)
                            .append('(').append(params).append(')')
                            .append(isAbstract ? ";" : "{throw null;}");
                }
                methodStubs.add(new StubMethod(false, sourceArity, decl.toString()));
            }
        }

        // ソースに明示 constructor が無く、引数ありの生成 constructor も追加しない場合は、
        // Java の暗黙デフォルト constructor と衝突させないため引数なし constructor を注入しない。
        // 逆に引数あり生成 constructor を追加する (@NoArgsConstructor + @AllArgsConstructor 等) ときは
        // 暗黙デフォルト constructor が消えるため、.class にある引数なし生成 constructor も併せて注入する。
        for (StubMethod ctor : ctorStubs) {
            if (ctor.sourceArity() == 0 && !hasExplicitConstructor && !hasNonZeroGeneratedCtor) {
                continue;
            }
            sb.append(ctor.declaration());
        }
        for (StubMethod method : methodStubs) {
            sb.append(method.declaration());
        }

        cm.findAttribute(Attributes.innerClasses()).ifPresent(innerAttr -> {
            for (InnerClassInfo ic : innerAttr.classes()) {
                if (ic.outerClass().isEmpty()
                        || !ic.outerClass().get().asInternalName().equals(selfInternal)
                        || ic.innerName().isEmpty()) {
                    continue;
                }
                String innerSimple = ic.innerName().get().stringValue();
                String innerInternal = ic.innerClass().asInternalName();
                if (declaredNested.contains(innerSimple) || containsAnonymousOrLocalSegment(innerInternal)) {
                    continue;
                }
                Path nestedClassFile = findProjectClassFile(innerInternal);
                if (nestedClassFile == null) {
                    continue;
                }
                String nestedDecl = formatGeneratedNestedType(
                        nestedClassFile,
                        innerSimple,
                        ic.flagsMask(),
                        unresolvableMembers,
                        unresolvableFields);
                if (nestedDecl != null) {
                    sb.append(nestedDecl);
                }
            }
        });
        return sb.toString();
    }

    private static boolean isEligibleClassMethod(
            MethodModel method,
            boolean isInterface,
            boolean isEnum,
            boolean isRecord,
            boolean isNonStaticInner,
            String selfInternal,
            Set<String> recordComponentNames,
            int recordComponentCount) {
        if (method.flags().has(AccessFlag.SYNTHETIC) || method.flags().has(AccessFlag.BRIDGE)) {
            return false;
        }
        String name = method.methodName().stringValue();
        if (isJvmInternalName(name)) {
            return false;
        }
        boolean isCtor = "<init>".equals(name);
        if (isInterface && isCtor) {
            return false;
        }
        int outerParams = isCtor && isNonStaticInner ? 1 : 0;
        int sourceArity = method.methodTypeSymbol().parameterCount() - outerParams;
        if (sourceArity < 0) {
            return false;
        }
        if (isEnum && (isCtor || "values".equals(name) || ("valueOf".equals(name) && sourceArity == 1))) {
            return false;
        }
        if (isRecord && isImplicitRecordMember(name, sourceArity, recordComponentNames, recordComponentCount)) {
            return false;
        }
        return !isCtor || !containsAnonymousOrLocalSegment(selfInternal);
    }

    /**
     * {@code classKey} と同じ宣言がソースにあるかを返す。名前に {@code $} を含む型は入れ子の型と区別できないので、
     * 引数型は {@code $} で区切った名前と区切らない名前の両方で比べる。
     */
    private static boolean declaredInSource(
            Set<MethodKey> sourceKeys, MethodKey classKey, List<Signature> arguments, int skip) {
        if (sourceKeys.contains(classKey)) {
            return true;
        }
        List<String> simpleNames = classKey.simpleParamTypes();
        return sourceKeys.stream()
                .filter(source -> source.name().equals(classKey.name())
                        && source.simpleParamTypes().size() == simpleNames.size())
                .anyMatch(source -> IntStream.range(0, simpleNames.size()).allMatch(i -> {
                    String name = source.simpleParamTypes().get(i);
                    return name.equals(simpleNames.get(i)) || name.equals(wholeNameOfSignature(arguments.get(i + skip)));
                }));
    }

    private static String wholeNameOfSignature(Signature signature) {
        return switch (signature) {
            case Signature.ArrayTypeSig array -> wholeNameOfSignature(array.componentSignature()) + "[]";
            case Signature.ClassTypeSig clazz -> clazz.className().substring(clazz.className().lastIndexOf("/") + 1);
            default -> simpleNameOfSignature(signature);
        };
    }

    /**
     * ソースに現れない生成入れ子型 (Lombok Builder や生成 enum / interface / subclass 等) の宣言スタブを組み立てる。
     * superclass / interfaces / record component 等の型構文を正確に書けない場合は {@code null} を返し、
     * 不完全なスタブをソースへ差し込まない (-Xprefer:source により参照側はエラー型となって不採用になる)。
     */
    private String formatGeneratedNestedType(
            Path nestedClassFile,
            String innerSimple,
            int innerFlagsMask,
            Set<UnresolvableMember> unresolvableMembers,
            Set<UnresolvableField> unresolvableFields) {
        ClassModel nestedModel;
        try {
            nestedModel = ClassFile.of().parse(nestedClassFile);
        } catch (RuntimeException | IOException e) {
            return null;
        }
        if (nestedModel.flags().has(AccessFlag.ANNOTATION)) {
            return null;
        }

        boolean nestedIsInterface = nestedModel.flags().has(AccessFlag.INTERFACE);
        boolean nestedIsEnum = nestedModel.flags().has(AccessFlag.ENUM);
        boolean nestedIsRecord = nestedModel.superclass()
                .map(sc -> "java/lang/Record".equals(sc.asInternalName()))
                .orElse(false);

        ClassSignature classSig = nestedModel.findAttribute(Attributes.signature())
                .map(attr -> attr.asClassSignature())
                .orElse(null);
        String nestedTypeParams = classSig != null ? formatTypeParams(classSig.typeParameters()) : "";
        if (nestedTypeParams == null) {
            return null;
        }

        String superClause = "";
        if (!nestedIsInterface && !nestedIsEnum && !nestedIsRecord) {
            String superType = formatSuperclass(nestedModel, classSig);
            if (superType == null) {
                return null;
            }
            if (!superType.isEmpty()) {
                superClause = " extends " + superType;
            }
        }

        List<String> ifaceTypes = formatSuperinterfaces(nestedModel, classSig);
        if (ifaceTypes == null) {
            return null;
        }
        String ifaceClause = "";
        if (!ifaceTypes.isEmpty()) {
            ifaceClause = (nestedIsInterface ? " extends " : " implements ") + String.join(",", ifaceTypes);
        }

        StringBuilder header = new StringBuilder(" public ");
        if ((innerFlagsMask & ACC_STATIC) != 0 || nestedIsInterface || nestedIsEnum || nestedIsRecord) {
            header.append("static ");
        }

        Set<String> nestedRecordComponentNames = new HashSet<>();
        int nestedRecordComponentCount = 0;
        String enumConstantsPrefix = "";
        if (nestedIsInterface) {
            header.append("interface ").append(innerSimple).append(nestedTypeParams).append(ifaceClause);
        } else if (nestedIsEnum) {
            header.append("enum ").append(innerSimple).append(ifaceClause);
            List<String> enumConsts = new ArrayList<>();
            for (FieldModel f : nestedModel.fields()) {
                if (f.flags().has(AccessFlag.ENUM) && !f.flags().has(AccessFlag.SYNTHETIC)) {
                    enumConsts.add(f.fieldName().stringValue());
                }
            }
            enumConstantsPrefix = String.join(",", enumConsts) + ";";
        } else if (nestedIsRecord) {
            var recordAttr = nestedModel.findAttribute(Attributes.record());
            if (recordAttr.isEmpty()) {
                return null;
            }
            List<String> components = new ArrayList<>();
            for (RecordComponentInfo comp : recordAttr.get().components()) {
                Signature compSig = comp.findAttribute(Attributes.signature())
                        .map(attr -> attr.asTypeSignature())
                        .orElseGet(() -> Signature.of(comp.descriptorSymbol()));
                String compType = formatType(compSig);
                if (compType == null) {
                    return null;
                }
                String compName = comp.name().stringValue();
                components.add(compType + " " + compName);
                nestedRecordComponentNames.add(compName);
                nestedRecordComponentCount++;
            }
            header.append("record ").append(innerSimple).append(nestedTypeParams)
                    .append('(').append(String.join(",", components)).append(')').append(ifaceClause);
        } else {
            if (nestedModel.flags().has(AccessFlag.ABSTRACT)) {
                header.append("abstract ");
            }
            header.append("class ").append(innerSimple).append(nestedTypeParams)
                    .append(superClause).append(ifaceClause);
        }

        String nestedBody;
        try {
            nestedBody = generateMissingMembers(
                    nestedModel,
                    innerSimple,
                    Map.of(),
                    Set.of(),
                    Set.of(),
                    false,
                    nestedIsEnum,
                    nestedIsRecord,
                    nestedIsInterface,
                    nestedRecordComponentNames,
                    nestedRecordComponentCount,
                    unresolvableMembers,
                    unresolvableFields);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return header.append('{').append(enumConstantsPrefix).append(nestedBody).append('}').toString();
    }

    /**
     * superclass 型文字列を返す。{@code java.lang.Object} の場合は空文字、書けない型の場合は {@code null}。
     */
    private static String formatSuperclass(ClassModel model, ClassSignature classSig) {
        if (classSig != null) {
            Signature.ClassTypeSig superSig = classSig.superclassSignature();
            if (superSig.outerType().isEmpty() && "java/lang/Object".equals(superSig.className())) {
                return "";
            }
            return formatType(superSig);
        }
        if (model.superclass().isEmpty()) {
            return "";
        }
        String superInternal = model.superclass().get().asInternalName();
        if ("java/lang/Object".equals(superInternal)) {
            return "";
        }
        return formatInternalTypeName(superInternal);
    }

    /**
     * superinterfaces 型文字列一覧を返す。いずれかが書けない型の場合は {@code null}。
     */
    private static List<String> formatSuperinterfaces(ClassModel model, ClassSignature classSig) {
        List<String> result = new ArrayList<>();
        if (classSig != null) {
            for (Signature.ClassTypeSig ifaceSig : classSig.superinterfaceSignatures()) {
                String formatted = formatType(ifaceSig);
                if (formatted == null) {
                    return null;
                }
                result.add(formatted);
            }
            return result;
        }
        for (ClassEntry iface : model.interfaces()) {
            String formatted = formatInternalTypeName(iface.asInternalName());
            if (formatted == null) {
                return null;
            }
            result.add(formatted);
        }
        return result;
    }

    private static String formatInternalTypeName(String internalName) {
        if (containsAnonymousOrLocalSegment(internalName)) {
            return null;
        }
        return toSourceName(internalName);
    }

    /**
     * binary name をソースの型名にする。名前が {@code $} で始まるか終わる型は、{@code $} を区切りとして置き換えると
     * 空の識別子ができ、スタブの構文が壊れるので、書けない型として {@code null} を返す。
     */
    private static String toSourceName(String binaryName) {
        String name = binaryName.replace('/', '.').replace('$', '.');
        return name.startsWith(".") || name.endsWith(".") || name.contains("..") ? null : name;
    }

    private static String defaultValueLiteral(Signature sig) {
        if (sig instanceof Signature.BaseTypeSig base) {
            return base.baseType() == 'Z' ? "false" : "0";
        }
        return "null";
    }

    /**
     * {@code projectOutputs} 上の {@code .class} を読み、ソースの宣言と erasure binary name で
     * 比較可能な有効メソッド一覧を返す (interface・annotation 型を含む全型が対象)。
     * {@code .class} が存在しないか読めない場合は空を返す。
     */
    List<ClassMethodSignature> readEligibleClassMethods(
            String binaryName,
            boolean isInterface,
            boolean isEnum,
            boolean isRecord,
            Set<String> recordComponentNames,
            int recordComponentCount) {
        String internalName = binaryName.replace('.', '/');
        Path classFile = findProjectClassFile(internalName);
        if (classFile == null) {
            return List.of();
        }
        ClassModel cm;
        try {
            cm = ClassFile.of().parse(classFile);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        boolean isNonStaticInner = !isInterface && !isEnum && !isRecord && isNonStaticInnerClass(cm);
        List<ClassMethodSignature> result = new ArrayList<>();
        Set<String> seenDescriptors = new HashSet<>();
        for (MethodModel method : cm.methods()) {
            if (!isEligibleClassMethod(method, isInterface, isEnum, isRecord, isNonStaticInner, internalName,
                    recordComponentNames, recordComponentCount)) {
                continue;
            }
            String name = method.methodName().stringValue();
            String descriptorKey = name + method.methodTypeSymbol().descriptorString();
            if (!seenDescriptors.add(descriptorKey)) {
                continue;
            }
            boolean isCtor = "<init>".equals(name);
            int outerParams = isCtor && isNonStaticInner ? 1 : 0;
            List<ClassDesc> paramDescs = method.methodTypeSymbol().parameterList();
            List<String> erased = new ArrayList<>(Math.max(0, paramDescs.size() - outerParams));
            for (int i = outerParams; i < paramDescs.size(); i++) {
                erased.add(classDescToBinaryName(paramDescs.get(i)));
            }
            result.add(new ClassMethodSignature(name, List.copyOf(erased), method.flags().has(AccessFlag.VARARGS)));
        }
        return result;
    }

    private static String classDescToBinaryName(ClassDesc desc) {
        if (desc.isPrimitive()) {
            return desc.displayName();
        }
        if (desc.isArray()) {
            return classDescToBinaryName(desc.componentType()) + "[]";
        }
        String descriptor = desc.descriptorString();
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        }
        return descriptor;
    }

    /** {@code .class} が宣言する constructor の数を返す。synthetic は数えず、{@code .class} が無いか読めない場合は 0。 */
    long countClassConstructors(String binaryName) {
        Path classFile = findProjectClassFile(binaryName.replace('.', '/'));
        if (classFile == null) {
            return 0;
        }
        try {
            return ClassFile.of().parse(classFile).methods().stream()
                    .filter(method -> "<init>".equals(method.methodName().stringValue())
                            && !method.flags().has(AccessFlag.SYNTHETIC))
                    .count();
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /** {@code genericDescriptor} が {@code null} なら、型が generic で descriptor からは型を言い切れない。 */
    record ClassField(String genericDescriptor, boolean isPrivate) {
    }

    /** {@code .class} が宣言する field を名前で引く。synthetic は含めず、{@code .class} が無いか読めない場合は空。 */
    Map<String, ClassField> readClassFields(String binaryName) {
        Path classFile = findProjectClassFile(binaryName.replace('.', '/'));
        if (classFile == null) {
            return Map.of();
        }
        try {
            Map<String, ClassField> fields = new HashMap<>();
            for (var field : ClassFile.of().parse(classFile).fields()) {
                if (!field.flags().has(AccessFlag.SYNTHETIC)) {
                    fields.put(field.fieldName().stringValue(), new ClassField(
                            field.findAttribute(Attributes.signature()).isPresent()
                                    ? null : field.fieldType().stringValue(),
                            field.flags().has(AccessFlag.PRIVATE)));
                }
            }
            return fields;
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    boolean hasProjectClassFile(String internalName) {
        return findProjectClassFile(internalName) != null;
    }

    private Path findProjectClassFile(String internalName) {
        String relative = internalName + ".class";
        for (Path outputDir : projectOutputs) {
            Path candidate = outputDir.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static StubbedSource applyInsertions(
            Path realPath,
            String originalText,
            TreeMap<Integer, String> insertionsByOffset,
            Set<UnresolvableMember> unresolvableMembers,
            Set<UnresolvableField> unresolvableFields,
            Set<String> topLevelTypeNames) {
        StringBuilder sb = new StringBuilder(originalText.length() + 256);
        List<Insertion> insertions = new ArrayList<>(insertionsByOffset.size());
        int lastOriginal = 0;
        int shift = 0;
        for (Map.Entry<Integer, String> entry : insertionsByOffset.entrySet()) {
            int origOffset = entry.getKey();
            String inserted = entry.getValue();
            sb.append(originalText, lastOriginal, origOffset);
            int stubbedStart = origOffset + shift;
            sb.append(inserted);
            insertions.add(new Insertion(origOffset, stubbedStart, inserted.length()));
            shift += inserted.length();
            lastOriginal = origOffset;
        }
        sb.append(originalText, lastOriginal, originalText.length());
        return new StubbedSource(
                realPath,
                originalText,
                sb.toString(),
                SourceLineMap.of(originalText),
                List.copyOf(insertions),
                Set.copyOf(unresolvableMembers),
                Set.copyOf(unresolvableFields),
                Set.copyOf(topLevelTypeNames));
    }

    private static boolean isImplicitRecordMember(
            String name, int arity, Set<String> componentNames, int componentCount) {
        if ("<init>".equals(name) && arity == componentCount) {
            return true;
        }
        if (arity == 0 && (componentNames.contains(name) || "hashCode".equals(name) || "toString".equals(name))) {
            return true;
        }
        return "equals".equals(name) && arity == 1;
    }

    private static boolean isNonStaticInnerClass(ClassModel cm) {
        String self = cm.thisClass().asInternalName();
        return cm.findAttribute(Attributes.innerClasses()).stream()
                .flatMap(attr -> attr.classes().stream())
                .anyMatch(ic -> ic.innerClass().asInternalName().equals(self)
                        && (ic.flagsMask() & ACC_STATIC) == 0);
    }

    private static String formatAccess(int flagsMask) {
        StringBuilder sb = new StringBuilder();
        if ((flagsMask & ACC_PUBLIC) != 0) {
            sb.append("public ");
        } else if ((flagsMask & ACC_PRIVATE) != 0) {
            sb.append("private ");
        } else if ((flagsMask & ACC_PROTECTED) != 0) {
            sb.append("protected ");
        }
        if ((flagsMask & ACC_STATIC) != 0) {
            sb.append("static ");
        }
        return sb.toString();
    }

    private static String formatTypeParams(List<Signature.TypeParam> typeParams) {
        if (typeParams.isEmpty()) {
            return "";
        }
        List<String> formatted = new ArrayList<>(typeParams.size());
        for (Signature.TypeParam tp : typeParams) {
            List<String> bounds = new ArrayList<>();
            if (tp.classBound().isPresent()) {
                String bound = formatType(tp.classBound().get());
                if (bound == null) {
                    return null;
                }
                bounds.add(bound);
            }
            for (Signature.RefTypeSig iface : tp.interfaceBounds()) {
                String bound = formatType(iface);
                if (bound == null) {
                    return null;
                }
                bounds.add(bound);
            }
            formatted.add(tp.identifier() + (bounds.isEmpty() ? "" : " extends " + String.join(" & ", bounds)));
        }
        return "<" + String.join(",", formatted) + "> ";
    }

    private static String formatType(Signature signature) {
        return switch (signature) {
            case Signature.BaseTypeSig base -> switch (base.baseType()) {
                case 'B' -> "byte";
                case 'C' -> "char";
                case 'D' -> "double";
                case 'F' -> "float";
                case 'I' -> "int";
                case 'J' -> "long";
                case 'S' -> "short";
                case 'Z' -> "boolean";
                default -> "void";
            };
            case Signature.ArrayTypeSig array -> {
                String component = formatType(array.componentSignature());
                yield component == null ? null : component + "[]";
            }
            case Signature.TypeVarSig typeVar -> typeVar.identifier();
            case Signature.ClassTypeSig clazz -> {
                if (containsAnonymousOrLocalSegment(clazz.className())) {
                    yield null;
                }
                String base;
                if (clazz.outerType().isPresent()) {
                    String outer = formatType(clazz.outerType().get());
                    if (outer == null) {
                        yield null;
                    }
                    String inner = toSourceName(clazz.className());
                    base = inner == null ? null : outer + "." + inner;
                } else {
                    base = toSourceName(clazz.className());
                }
                if (base == null) {
                    yield null;
                }
                if (clazz.typeArgs().isEmpty()) {
                    yield base;
                }
                List<String> args = new ArrayList<>(clazz.typeArgs().size());
                for (Signature.TypeArg arg : clazz.typeArgs()) {
                    String formattedArg = formatTypeArg(arg);
                    if (formattedArg == null) {
                        yield null;
                    }
                    args.add(formattedArg);
                }
                yield base + "<" + String.join(",", args) + ">";
            }
        };
    }

    private static String formatTypeArg(Signature.TypeArg arg) {
        return switch (arg) {
            case Signature.TypeArg.Unbounded _ -> "?";
            case Signature.TypeArg.Bounded bounded -> {
                String bound = formatType(bounded.boundType());
                if (bound == null) {
                    yield null;
                }
                yield switch (bounded.wildcardIndicator()) {
                    case NONE -> bound;
                    case EXTENDS -> "? extends " + bound;
                    case SUPER -> "? super " + bound;
                };
            }
        };
    }

    /** ソース AST の引数型から、TYPE_USE アノテーション・パッケージ修飾・型引数を除いた単純名 (配列・可変長は {@code []}) を求める。 */
    private static String simpleTypeName(Tree typeTree) {
        if (typeTree instanceof AnnotatedTypeTree annotated) {
            return simpleTypeName(annotated.getUnderlyingType());
        }
        if (typeTree instanceof ParameterizedTypeTree parameterized) {
            return simpleTypeName(parameterized.getType());
        }
        if (typeTree instanceof ArrayTypeTree array) {
            return simpleTypeName(array.getType()) + "[]";
        }
        if (typeTree instanceof PrimitiveTypeTree primitive) {
            return primitive.getPrimitiveTypeKind().name().toLowerCase();
        }
        if (typeTree instanceof IdentifierTree identifier) {
            return identifier.getName().toString();
        }
        if (typeTree instanceof MemberSelectTree select) {
            return select.getIdentifier().toString();
        }
        String text = typeTree.toString();
        int genericIdx = text.indexOf('<');
        if (genericIdx >= 0) {
            text = text.substring(0, genericIdx);
        }
        int dotIdx = text.lastIndexOf('.');
        return dotIdx >= 0 ? text.substring(dotIdx + 1) : text;
    }

    /** classfile の Signature から、{@link #simpleTypeName(Tree)} と比較可能な単純名を求める。 */
    private static String simpleNameOfSignature(Signature signature) {
        return switch (signature) {
            case Signature.BaseTypeSig base -> formatType(base);
            case Signature.ArrayTypeSig array -> simpleNameOfSignature(array.componentSignature()) + "[]";
            case Signature.TypeVarSig typeVar -> typeVar.identifier();
            case Signature.ClassTypeSig clazz -> {
                String raw = clazz.className();
                int slash = raw.lastIndexOf('/');
                int dollar = raw.lastIndexOf('$');
                int cut = Math.max(slash, dollar);
                yield cut >= 0 ? raw.substring(cut + 1) : raw;
            }
        };
    }

    /** 匿名クラス・ローカルクラス ({@code $1} や {@code $1Local}) を含む型名か。ソース構文に書けないため除外する。 */
    private static boolean containsAnonymousOrLocalSegment(String internalOrClassName) {
        for (int i = 0; i + 1 < internalOrClassName.length(); i++) {
            if (internalOrClassName.charAt(i) == '$' && Character.isDigit(internalOrClassName.charAt(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJvmInternalName(String name) {
        return name.startsWith("lambda$")
                || name.startsWith("access$")
                || name.equals("$values")
                || name.startsWith("$SwitchMap$")
                || name.startsWith("$SWITCH_TABLE$")
                || name.startsWith("$jacoco")
                || name.startsWith("$deserializeLambda$")
                || name.equals("<clinit>");
    }

    private static Path normalizeReal(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }
}
