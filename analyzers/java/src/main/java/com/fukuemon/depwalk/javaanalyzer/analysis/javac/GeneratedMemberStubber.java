package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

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
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.reflect.AccessFlag;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;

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
     * メモリ上で生成 member を差し込んだソース表現。
     *
     * @param realPath 実ファイルの正規化済みパス
     * @param originalText 元のソース全文
     * @param stubbedText javac に渡すスタブ挿入後ソース全文
     * @param lineMap 元ソース基準の行・列変換表
     * @param insertions {@code stubbedStart} 昇順の挿入区間一覧
     */
    record StubbedSource(
            Path realPath,
            String originalText,
            String stubbedText,
            SourceLineMap lineMap,
            List<Insertion> insertions) {

        static StubbedSource unmodified(Path realPath, String originalText) {
            return new StubbedSource(realPath, originalText, originalText, SourceLineMap.of(originalText), List.of());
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

    private record MethodKey(String name, List<String> simpleParamTypes) {
    }

    private final JavaCompiler compiler;
    private final List<String> parseOptions;
    private final List<Path> projectOutputs;

    GeneratedMemberStubber(JavaCompiler compiler, List<String> parseOptions, List<Path> projectOutputs) {
        this.compiler = compiler;
        this.parseOptions = List.copyOf(parseOptions);
        this.projectOutputs = List.copyOf(projectOutputs);
    }

    /**
     * 指定した複数ソースファイルに生成 member の宣言スタブを差し込む。
     * {@code projectOutputs} が空のときは parse を行わず元テキストをそのまま返す。
     */
    Map<Path, StubbedSource> stubFiles(List<Path> files) throws IOException {
        Map<Path, StubbedSource> result = new HashMap<>();
        if (files.isEmpty()) {
            return result;
        }
        if (projectOutputs.isEmpty()) {
            for (Path file : files) {
                Path real = normalizeReal(file);
                result.put(real, StubbedSource.unmodified(real, Files.readString(real, StandardCharsets.UTF_8)));
            }
            return result;
        }
        List<Path> realFiles = new ArrayList<>(files.size());
        Map<Path, String> originalTexts = new HashMap<>();
        for (Path file : files) {
            Path real = normalizeReal(file);
            if (!originalTexts.containsKey(real)) {
                realFiles.add(real);
                originalTexts.put(real, Files.readString(real, StandardCharsets.UTF_8));
            }
        }
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            List<JavaFileObject> fileObjects = new ArrayList<>(realFiles.size());
            for (Path real : realFiles) {
                fileObjects.add(new InMemoryJavaFileObject(real.toUri(), originalTexts.get(real)));
            }
            JavacTask parseTask = (JavacTask) compiler.getTask(
                    Writer.nullWriter(), fm, diagnostic -> { }, parseOptions, null, fileObjects);
            SourcePositions positions = Trees.instance(parseTask).getSourcePositions();
            for (CompilationUnitTree cu : parseTask.parse()) {
                Path real = normalizeReal(Path.of(cu.getSourceFile().toUri()));
                String originalText = originalTexts.get(real);
                if (originalText == null) {
                    continue;
                }
                result.put(real, stubCompilationUnit(cu, real, originalText, positions));
            }
        }
        for (Path real : realFiles) {
            result.putIfAbsent(real, StubbedSource.unmodified(real, originalTexts.get(real)));
        }
        return result;
    }

    /** 単一ソースファイル (sourcepath から遅延要求された依存ファイルなど) をスタブ化する。 */
    StubbedSource stubSingleFile(Path file) throws IOException {
        Path real = normalizeReal(file);
        Map<Path, StubbedSource> stubbed = stubFiles(List.of(real));
        return stubbed.getOrDefault(real,
                StubbedSource.unmodified(real, Files.readString(real, StandardCharsets.UTF_8)));
    }

    private StubbedSource stubCompilationUnit(
            CompilationUnitTree cu, Path realPath, String originalText, SourcePositions positions) throws IOException {
        String pkgPrefix = cu.getPackageName() == null
                ? ""
                : cu.getPackageName().toString().replace('.', '/') + "/";
        TreeMap<Integer, String> insertionsByOffset = new TreeMap<>();
        for (Tree decl : cu.getTypeDecls()) {
            if (decl instanceof ClassTree classTree && !classTree.getSimpleName().isEmpty()) {
                collectClassInsertions(
                        cu, classTree, pkgPrefix + classTree.getSimpleName(), positions, insertionsByOffset);
            }
        }
        if (insertionsByOffset.isEmpty()) {
            return StubbedSource.unmodified(realPath, originalText);
        }
        return applyInsertions(realPath, originalText, insertionsByOffset);
    }

    private void collectClassInsertions(
            CompilationUnitTree cu,
            ClassTree classTree,
            String internalName,
            SourcePositions positions,
            TreeMap<Integer, String> insertionsByOffset) throws IOException {
        Set<String> declaredNested = new HashSet<>();
        for (Tree member : classTree.getMembers()) {
            if (member instanceof ClassTree nested && !nested.getSimpleName().isEmpty()) {
                String nestedName = nested.getSimpleName().toString();
                declaredNested.add(nestedName);
                collectClassInsertions(cu, nested, internalName + "$" + nestedName, positions, insertionsByOffset);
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
        Set<MethodKey> sourceMethods = new HashSet<>();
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
                List<String> paramTypes = mt.getParameters().stream()
                        .map(param -> simpleTypeName(param.getType()))
                        .toList();
                sourceMethods.add(new MethodKey(name, paramTypes));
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
                sourceMethods,
                sourceFields,
                declaredNested,
                hasExplicitConstructor,
                isEnum,
                isRecord,
                recordComponentNames,
                recordComponentCount);
        if (!body.isEmpty()) {
            // enum は定数末尾のセミコロンを省けるため、閉じ括弧の直前に `;` を置いて安全に member 節を開く。
            insertionsByOffset.put((int) endPos - 1, (isEnum ? ";" : "") + body);
        }
    }

    private String generateMissingMembers(
            ClassModel cm,
            String simpleName,
            Set<MethodKey> sourceMethods,
            Set<String> sourceFields,
            Set<String> declaredNested,
            boolean hasExplicitConstructor,
            boolean isEnum,
            boolean isRecord,
            Set<String> recordComponentNames,
            int recordComponentCount) throws IOException {
        StringBuilder sb = new StringBuilder();
        String selfInternal = cm.thisClass().asInternalName();

        for (FieldModel field : cm.fields()) {
            if (field.flags().has(AccessFlag.SYNTHETIC)) {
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
                continue;
            }
            // final を付けると初期化子なしフィールドで javac のエラーになるため、アクセス修飾子と static だけを出す。
            sb.append(' ').append(formatAccess(field.flags().flagsMask()))
                    .append(typeText).append(' ').append(fieldName).append(';');
        }

        boolean isNonStaticInner = isNonStaticInnerClass(cm);
        Set<String> emittedMethodKeys = new HashSet<>();
        for (MethodModel method : cm.methods()) {
            if (method.flags().has(AccessFlag.SYNTHETIC) || method.flags().has(AccessFlag.BRIDGE)) {
                continue;
            }
            String name = method.methodName().stringValue();
            if (isJvmInternalName(name)) {
                continue;
            }
            boolean isCtor = "<init>".equals(name);
            int outerParams = isCtor && isNonStaticInner ? 1 : 0;
            int sourceArity = method.methodTypeSymbol().parameterCount() - outerParams;
            if (sourceArity < 0) {
                continue;
            }
            if (isEnum && (isCtor || "values".equals(name) || ("valueOf".equals(name) && sourceArity == 1))) {
                continue;
            }
            if (isRecord && isImplicitRecordMember(name, sourceArity, recordComponentNames, recordComponentCount)) {
                continue;
            }
            if (isCtor && ((!hasExplicitConstructor && sourceArity == 0) || containsAnonymousOrLocalSegment(selfInternal))) {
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
                String formatted = formatType(argSig);
                if (formatted == null) {
                    valid = false;
                    break;
                }
                formattedParamTypes.add(formatted);
                simpleParamNames.add(simpleNameOfSignature(argSig));
            }
            if (!valid) {
                continue;
            }
            MethodKey key = new MethodKey(name, simpleParamNames);
            if (sourceMethods.contains(key)) {
                continue;
            }
            String descriptorKey = name + method.methodTypeSymbol().descriptorString();
            if (!emittedMethodKeys.add(descriptorKey)) {
                continue;
            }
            String typeParams = formatTypeParams(methodSig.typeParameters());
            if (typeParams == null) {
                continue;
            }
            String returnType = isCtor ? "" : formatType(methodSig.result());
            if (returnType == null) {
                continue;
            }
            StringBuilder params = new StringBuilder();
            boolean varargs = method.flags().has(AccessFlag.VARARGS);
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
            sb.append(' ').append(formatAccess(method.flags().flagsMask())).append(typeParams);
            if (isCtor) {
                sb.append(simpleName).append('(').append(params).append("){}");
            } else {
                sb.append(returnType).append(' ').append(name).append('(').append(params).append("){throw null;}");
            }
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
                try {
                    ClassModel nestedModel = ClassFile.of().parse(nestedClassFile);
                    String nestedTypeParams = nestedModel.findAttribute(Attributes.signature())
                            .map(attr -> formatTypeParams(attr.asClassSignature().typeParameters()))
                            .orElse("");
                    if (nestedTypeParams == null) {
                        continue;
                    }
                    String nestedBody = generateMissingMembers(
                            nestedModel, innerSimple, Set.of(), Set.of(), Set.of(), false, false, false, Set.of(), 0);
                    sb.append(" public ");
                    if ((ic.flagsMask() & ACC_STATIC) != 0) {
                        sb.append("static ");
                    }
                    sb.append("class ").append(innerSimple).append(nestedTypeParams)
                            .append('{').append(nestedBody).append('}');
                } catch (IOException | RuntimeException ignored) {
                    // 壊れたネストクラスファイルはスタブ化を見送り、元ソースの解析を継続する。
                }
            }
        });
        return sb.toString();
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
            Path realPath, String originalText, TreeMap<Integer, String> insertionsByOffset) {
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
                List.copyOf(insertions));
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
                    base = outer + "." + clazz.className().replace('$', '.');
                } else {
                    base = clazz.className().replace('/', '.').replace('$', '.');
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

    /** ソース AST の引数型から、パッケージ修飾と型引数を除いた単純名 (配列・可変長は {@code []}) を求める。 */
    private static String simpleTypeName(Tree typeTree) {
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
