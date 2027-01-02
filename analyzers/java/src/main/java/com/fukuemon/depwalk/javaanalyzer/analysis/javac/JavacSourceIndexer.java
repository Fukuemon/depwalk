package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.CallSiteId;
import com.fukuemon.depwalk.javaanalyzer.analysis.context.SourceSetAnalysisContext;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.DeclarationLocation;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.ResolvedCall;
import com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.SiteKey;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.MethodIds;
import com.fukuemon.depwalk.javaanalyzer.analysis.normalize.RelativePaths;

import com.sun.source.tree.ArrayAccessTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ConstantCaseLabelTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.YieldTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.Name;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.IntersectionType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticListener;
import javax.tools.FileObject;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;

import static com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.normalizeReal;
import static com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.pathsByReal;
import static com.fukuemon.depwalk.javaanalyzer.analysis.javac.JavacCallIndex.unavailable;

/** javac (Compiler Tree API) で context のソースを型付けし、{@link JavacCallIndex} を組み立てる。 */
final class JavacSourceIndexer {

    private static final String MODULE_DECLARATION_FILE = "module-info.java";
    private static final String MODULE_DECLARATION_NAME = "module-info";

    /**
     * 呼び出し先の選択に影響しない javac ERROR 診断コード。
     * checked 例外の未処理 ({@code @SneakyThrows} 等) のみを無条件除外する。
     */
    private static final String ERROR_CODE_UNREPORTED_EXCEPTION =
            "compiler.err.unreported.exception.need.to.catch.or.throw";

    /**
     * 抽象メソッド未実装の javac ERROR 診断コード。
     * クラス内の無関係な呼び出しは除外しつつ、該当クラス (および下位型) 上の未実装抽象メソッド名と同じ
     * 呼び出しだけを選択不可として記録する。
     */
    private static final String ERROR_CODE_DOES_NOT_OVERRIDE_ABSTRACT =
            "compiler.err.does.not.override.abstract";

    private JavacSourceIndexer() {
    }

    /**
     * {@code compiler} で context のソースを型付けし、呼び出しの索引を構築する。
     * 構築中の {@link IOException}、実行時例外、{@link StackOverflowError} は、利用不可の索引にして返す。
     */
    static JavacCallIndex index(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            List<Path> contextFiles,
            Map<Path, List<Path>> analysisPathsByReal,
            List<Path> dependencySourceRoots,
            List<Path> relocatedSourceRoots,
            List<Path> projectOutputs,
            JavaCompiler compiler,
            int major) {
        SourceReader sourceReader = new SourceReader();
        return indexReading(workspaceRoot, context, contextFiles, analysisPathsByReal, dependencySourceRoots,
                relocatedSourceRoots, projectOutputs, compiler, major, sourceReader)
                .withReplacedSources(sourceReader.replaced());
    }

    private static JavacCallIndex indexReading(
            Path workspaceRoot,
            SourceSetAnalysisContext context,
            List<Path> contextFiles,
            Map<Path, List<Path>> analysisPathsByReal,
            List<Path> dependencySourceRoots,
            List<Path> relocatedSourceRoots,
            List<Path> projectOutputs,
            JavaCompiler compiler,
            int major,
            SourceReader sourceReader) {
        Path emptyProcessorPath = null;
        try {
            // -processorpath に空のディレクトリを渡し、対象の classpath から javac plugin がロードされるのを防ぐ。
            emptyProcessorPath = Files.createTempDirectory("depwalk-javac-processorpath-");
            List<String> parseOptions = buildParseOptions(major, context.previewEnabled(), emptyProcessorPath);
            List<String> analyzeOptions = buildAnalyzeOptions(
                    major, context.previewEnabled(), context, dependencySourceRoots, projectOutputs, emptyProcessorPath);

            GeneratedMemberStubber stubber = new GeneratedMemberStubber(
                    compiler, parseOptions, projectOutputs, sourceReader);
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath = new HashMap<>(
                    stubber.stubFiles(contextFiles));

            Set<SiteKey> indexedSites = new HashSet<>();
            Map<SiteKey, ResolvedCall> resolvedCalls = new LinkedHashMap<>();
            Set<SiteKey> unknownTargetSites = new HashSet<>();
            Predicate<String> dependencyJarClassFiles = dependencyJarClassFiles(context.classpath());
            Map<Path, List<ErrorSpan>> errorSpansByFile = new HashMap<>();
            Map<Path, List<Long>> unimplementedAbstractStartsByFile = new HashMap<>();
            DiagnosticListener<JavaFileObject> errorCollector = diagnostic -> {
                if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                    return;
                }
                String code = diagnostic.getCode();
                if (ERROR_CODE_UNREPORTED_EXCEPTION.equals(code)) {
                    return;
                }
                JavaFileObject src = diagnostic.getSource();
                if (src == null || !"file".equals(src.toUri().getScheme())) {
                    return;
                }
                long errStart = diagnostic.getStartPosition();
                if (errStart == Diagnostic.NOPOS) {
                    errStart = diagnostic.getPosition();
                }
                if (errStart == Diagnostic.NOPOS || errStart < 0) {
                    return;
                }
                Path file = normalizeReal(Path.of(src.toUri()));
                if (ERROR_CODE_DOES_NOT_OVERRIDE_ABSTRACT.equals(code)) {
                    unimplementedAbstractStartsByFile
                            .computeIfAbsent(file, ignored -> new ArrayList<>())
                            .add(errStart);
                    return;
                }
                long errEnd = diagnostic.getEndPosition();
                if (errEnd == Diagnostic.NOPOS || errEnd < errStart) {
                    errEnd = errStart;
                }
                errorSpansByFile.computeIfAbsent(file, ignored -> new ArrayList<>())
                        .add(new ErrorSpan(errStart, errEnd));
            };

            try (StandardJavaFileManager standardFm =
                    compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
                 StubbingFileManager fm = new StubbingFileManager(standardFm, stubber, stubbedByPath,
                         relocatedTypes(compiler, parseOptions, sourcePathEntries(context, dependencySourceRoots),
                                 relocatedSourceRoots, contextFiles, projectOutputs,
                                 dependencyJarClassFiles.or(entry -> inClasspathDirectory(context, entry)),
                                 sourceReader))) {
                List<JavaFileObject> compilationUnits = new ArrayList<>(contextFiles.size());
                for (Path file : contextFiles) {
                    Path real = normalizeReal(file);
                    // constraint: module-info.java を javac に渡すと named module になり、classpath の型を読めない。
                    if (file.endsWith(MODULE_DECLARATION_FILE) || real.endsWith(MODULE_DECLARATION_FILE)) {
                        continue;
                    }
                    GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(real);
                    compilationUnits.add(stubbed != null
                            ? stubbed.toJavaFileObject()
                            : fm.getJavaFileObjectForPath(real));
                }
                // constraint: javac はソースが 1 つも無いと例外を投げる。
                if (compilationUnits.isEmpty()) {
                    return new JavacCallIndex(true, null, Set.of(), Map.of(), Set.of());
                }

                // 診断リスナーで ERROR 位置だけ収集し、stderr に javac の自由文を出さない (stderr 固定行契約の維持)。
                JavacTask task = (JavacTask) compiler.getTask(
                        Writer.nullWriter(), fm, errorCollector, analyzeOptions, null, compilationUnits);
                List<CompilationUnitTree> units = new ArrayList<>();
                for (CompilationUnitTree cu : task.parse()) {
                    units.add(cu);
                }
                task.analyze();

                Trees trees = Trees.instance(task);
                SourcePositions positions = trees.getSourcePositions();
                Elements elements = task.getElements();
                Types types = task.getTypes();
                Path realWorkspaceRoot = normalizeReal(workspaceRoot);
                Map<Path, List<Path>> contextPathsByReal = pathsByReal(contextFiles);

                Map<String, List<GeneratedMemberStubber.UnresolvableMember>> unresolvableMembersByOwner =
                        new HashMap<>();
                Map<String, Set<String>> unresolvableFieldsByOwner = new HashMap<>();
                for (GeneratedMemberStubber.StubbedSource stubbedSource : stubbedByPath.values()) {
                    for (GeneratedMemberStubber.UnresolvableMember m : stubbedSource.unresolvableMembers()) {
                        unresolvableMembersByOwner
                                .computeIfAbsent(m.ownerBinaryName(), ignored -> new ArrayList<>())
                                .add(m);
                    }
                    for (GeneratedMemberStubber.UnresolvableField f : stubbedSource.unresolvableFields()) {
                        unresolvableFieldsByOwner
                                .computeIfAbsent(f.ownerBinaryName(), ignored -> new HashSet<>())
                                .add(f.fieldName());
                    }
                }
                // must-E: analyze() 後に全ソース型 (class/interface/enum/record/annotation) の非スタブ宣言と
                // projectOutputs の .class を erasure binary name で突き合わせ、スタブにできず javac に見えない宣言を記録する。
                Map<String, Map<String, GeneratedMemberStubber.ClassField>> classOnlyFieldsByOwner = new HashMap<>();
                recordPostAnalyzeStaleMembers(units, stubber, stubbedByPath, trees, positions, elements, types,
                        unresolvableMembersByOwner, classOnlyFieldsByOwner);
                // must-F: does.not.override.abstract が付いたクラスを特定し、未実装のまま残る全抽象メソッド名を記録する。
                recordUnimplementedAbstractMethods(
                        units, unimplementedAbstractStartsByFile, trees, positions, elements, unresolvableMembersByOwner);

                // 宣言の調査の結果は呼び出し元のファイルに依存しないので、全てのファイルで共有する。
                Map<ExecutableElement, CallSiteScanner.DeclarationInfo> declarationInfos = new HashMap<>();
                for (CompilationUnitTree cu : units) {
                    Path cuRealPath = normalizeReal(Path.of(cu.getSourceFile().toUri()));
                    GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(cuRealPath);
                    if (stubbed == null) {
                        continue;
                    }
                    List<ErrorSpan> sourceErrors = errorSpansByFile.getOrDefault(cuRealPath, List.of());
                    // 呼び出しの位置は解析対象の path で引くので、同じ実体を指す path の全てで登録する。
                    for (Path analyzed : contextPathsByReal.getOrDefault(cuRealPath, List.of(cuRealPath))) {
                        String relPath = RelativePaths.toRecordPath(realWorkspaceRoot.relativize(analyzed).toString());
                        new CallSiteScanner(
                                stubber,
                                cu,
                                relPath,
                                realWorkspaceRoot,
                                stubbed,
                                stubbedByPath,
                                sourceErrors,
                                unresolvableMembersByOwner,
                                unresolvableFieldsByOwner,
                                classOnlyFieldsByOwner,
                                trees,
                                positions,
                                elements,
                                types,
                                analysisPathsByReal,
                                indexedSites,
                                resolvedCalls,
                                unknownTargetSites,
                                dependencyJarClassFiles,
                                declarationInfos).scan(cu, null);
                    }
                }
            }
            return new JavacCallIndex(true, null, Set.copyOf(indexedSites), Map.copyOf(resolvedCalls),
                    Set.copyOf(unknownTargetSites));
        } catch (IOException | RuntimeException | StackOverflowError e) {
            // constraint: javac の中の StackOverflowError は IllegalStateException に包まれて届くが、
            // 索引の側の走査で起きたものは包まれずに届く。
            rethrowIfOutOfMemory(e);
            return unavailable("javac analysis failed (" + formatFailureClass(e) + ")");
        } finally {
            if (emptyProcessorPath != null) {
                try {
                    Files.deleteIfExists(emptyProcessorPath);
                } catch (IOException ignored) {
                    // 一時空ディレクトリの片付け失敗は解析結果へ影響させない。
                }
            }
        }
    }

    private static boolean inClasspathDirectory(SourceSetAnalysisContext context, String entry) {
        return context.classpath().stream().anyMatch(path -> Files.isDirectory(path) && Files.exists(path.resolve(entry)));
    }

    private static List<RelocatedTypes.RelocatedType> relocatedTypes(
            JavaCompiler compiler,
            List<String> parseOptions,
            Set<Path> sourcePathEntries,
            List<Path> relocatedSourceRoots,
            List<Path> contextFiles,
            List<Path> projectOutputs,
            Predicate<String> dependencyClassFiles,
            SourceReader sourceReader) {
        try {
            return RelocatedTypes.find(compiler, parseOptions, sourcePathEntries, relocatedSourceRoots,
                    contextFiles, projectOutputs, dependencyClassFiles, sourceReader);
        } catch (IOException | RuntimeException e) {
            // constraint: 型を調べる処理の失敗で、context の javac の索引を使えなくしない。
            rethrowIfOutOfMemory(e);
            return List.of();
        }
    }

    /**
     * {@code JavacTaskImpl.analyze()} は内部の {@link OutOfMemoryError} を {@link IllegalStateException} に
     * ラップして投げることがある。そのまま握りつぶすと Core の stderr による heap 不足案内が働かないため、
     * cause 連鎖に {@link OutOfMemoryError} が含まれる場合はラップを外して再送出する。
     */
    private static void rethrowIfOutOfMemory(Throwable t) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cur = t; cur != null && visited.add(cur); cur = cur.getCause()) {
            if (cur instanceof OutOfMemoryError oom) {
                throw oom;
            }
        }
    }

    private static String formatFailureClass(Throwable e) {
        Throwable cause = e.getCause();
        if (cause != null && cause != e) {
            return e.getClass().getSimpleName() + ": " + cause.getClass().getSimpleName();
        }
        return e.getClass().getSimpleName();
    }

    /** javac が報告した ERROR 診断 1 件の範囲 (スタブ挿入後ソース上の文字 offset)。 */
    private record ErrorSpan(long start, long end) {
    }

    private record ErasedMethodSig(String name, List<String> paramBinaryNames) {
    }

    private record SourceMethodArity(String name, int arity, boolean varargs) {
    }

    /**
     * {@code task.analyze()} 後に全ソース型 (class / interface / enum / record / annotation、
     * 依存 {@code -sourcepath} 経由の型も含む) の非スタブ宣言と {@code projectOutputs} の {@code .class} を
     * erasure 済み JVM binary name で比較し、ソースにもスタブにも無い {@code .class} 専用宣言のうち、ソースと
     * 競合するものを {@code unresolvableMembersByOwner} へ記録する。
     */
    private static void recordPostAnalyzeStaleMembers(
            List<CompilationUnitTree> units,
            GeneratedMemberStubber stubber,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Types types,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out,
            Map<String, Map<String, GeneratedMemberStubber.ClassField>> classOnlyFields) {
        Set<TypeElement> checkedTypes = new HashSet<>();
        for (CompilationUnitTree cu : units) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree ct, Void unused) {
                    if (!ct.getSimpleName().isEmpty()) {
                        Element el = trees.getElement(getCurrentPath());
                        if (el instanceof TypeElement te) {
                            checkTypeAgainstClassFile(te, getCurrentPath(), stubber, stubbedByPath, trees, positions,
                                    elements, types, checkedTypes, out, classOnlyFields);
                        }
                    }
                    return super.visitClass(ct, unused);
                }
            }.scan(cu, null);
        }
        // -sourcepath から遅延ロードされた依存ファイル上のトップレベル型と入れ子型も漏れなく検査する。
        // 反復中に elements.getTypeElement が新たな依存ファイルを遅延ロードして stubbedByPath を更新し得るため、
        // スナップショットから未処理要素を取り出す worklist で回す。
        Set<Path> processedStubPaths = new HashSet<>();
        while (true) {
            List<GeneratedMemberStubber.StubbedSource> pending = new ArrayList<>();
            for (Map.Entry<Path, GeneratedMemberStubber.StubbedSource> entry : stubbedByPath.entrySet()) {
                if (processedStubPaths.add(entry.getKey())) {
                    pending.add(entry.getValue());
                }
            }
            if (pending.isEmpty()) {
                break;
            }
            for (GeneratedMemberStubber.StubbedSource stubbed : pending) {
                for (String topLevelName : stubbed.topLevelTypeNames()) {
                    TypeElement te = elements.getTypeElement(topLevelName);
                    if (te != null) {
                        checkTypeAndNestedAgainstClassFile(
                                te, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes, out,
                                classOnlyFields);
                    }
                }
            }
        }
    }

    private static void checkTypeAndNestedAgainstClassFile(
            TypeElement te,
            GeneratedMemberStubber stubber,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Types types,
            Set<TypeElement> checkedTypes,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out,
            Map<String, Map<String, GeneratedMemberStubber.ClassField>> classOnlyFields) {
        checkTypeAgainstClassFile(te, null, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes,
                out, classOnlyFields);
        for (Element enclosed : te.getEnclosedElements()) {
            if (enclosed instanceof TypeElement nested) {
                checkTypeAndNestedAgainstClassFile(
                        nested, stubber, stubbedByPath, trees, positions, elements, types, checkedTypes, out,
                        classOnlyFields);
            }
        }
    }

    private static void checkTypeAgainstClassFile(
            TypeElement te,
            TreePath knownPath,
            GeneratedMemberStubber stubber,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Types types,
            Set<TypeElement> checkedTypes,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out,
            Map<String, Map<String, GeneratedMemberStubber.ClassField>> classOnlyFields) {
        if (!checkedTypes.add(te)) {
            return;
        }
        TreePath typePath = knownPath != null ? knownPath : trees.getPath(te);
        if (typePath != null && isInsertedDeclaration(typePath, stubbedByPath, positions)) {
            return;
        }
        ElementKind kind = te.getKind();
        boolean isInterface = kind == ElementKind.INTERFACE || kind == ElementKind.ANNOTATION_TYPE;
        boolean isEnum = kind == ElementKind.ENUM;
        boolean isRecord = kind == ElementKind.RECORD;
        Set<String> recordComponents = new HashSet<>();
        if (isRecord) {
            for (var comp : te.getRecordComponents()) {
                recordComponents.add(comp.getSimpleName().toString());
            }
        }
        String binaryName = elements.getBinaryName(te).toString();
        boolean stubbable = canInsertStubs(te);
        if (!stubbable && !isInterface) {
            Map<String, GeneratedMemberStubber.ClassField> generated =
                    new HashMap<>(stubber.readClassFields(binaryName));
            ElementFilter.fieldsIn(te.getEnclosedElements())
                    .forEach(field -> generated.remove(field.getSimpleName().toString()));
            if (!generated.isEmpty()) {
                classOnlyFields.put(binaryName, generated);
            }
        }
        if (!stubbable) {
            // ローカルの型の constructor は、下で読む .class のメンバーに含まれない。捕捉した値の引数で引数の数が
            // ずれるので constructor の数だけを比べ、生成されたものがあれば全ての引数の数を不採用にする。
            // javac がソースから作る constructor も、ソースの側に数える。
            List<ExecutableElement> sourceConstructors = ElementFilter.constructorsIn(te.getEnclosedElements());
            if (hasExplicitConstructor(sourceConstructors, elements)
                    && stubber.countClassConstructors(binaryName) > sourceConstructors.size()) {
                out.computeIfAbsent(binaryName, ignored -> new ArrayList<>())
                        .add(new GeneratedMemberStubber.UnresolvableMember(
                                binaryName, MethodIds.CONSTRUCTOR_TOKEN, 0, true));
            }
        }
        List<GeneratedMemberStubber.ClassMethodSignature> classMethods = stubber.readEligibleClassMethods(
                binaryName, isInterface, isEnum, isRecord, recordComponents, recordComponents.size());
        if (classMethods.isEmpty()) {
            return;
        }

        // メンバーごとに trees.getPath を呼ぶと、その都度ファイルの木を探すので、メンバー数の 2 乗の時間がかかる。
        Set<Element> insertedMembers = new HashSet<>();
        if (typePath != null && typePath.getLeaf() instanceof ClassTree classTree) {
            for (Tree member : classTree.getMembers()) {
                if (member instanceof MethodTree) {
                    TreePath memberPath = new TreePath(typePath, member);
                    if (isInsertedDeclaration(memberPath, stubbedByPath, positions)) {
                        insertedMembers.add(trees.getElement(memberPath));
                    }
                }
            }
        }

        Set<ErasedMethodSig> sourceSigs = new HashSet<>();
        List<SourceMethodArity> sourceArities = new ArrayList<>();
        for (Element enclosed : te.getEnclosedElements()) {
            if (!(enclosed instanceof ExecutableElement exec)) {
                continue;
            }
            if (exec.getKind() != ElementKind.METHOD && exec.getKind() != ElementKind.CONSTRUCTOR) {
                continue;
            }
            if (insertedMembers.contains(exec)) {
                continue;
            }
            String name = memberNameOf(exec);
            List<String> erasedParams = erasedParamsStatic(exec, elements, types);
            int arity = exec.getParameters().size();
            boolean varargs = exec.isVarArgs();
            sourceArities.add(new SourceMethodArity(name, arity, varargs));
            if (erasedParams == null) {
                // ソース側の引数型が未解決で完全名を確定できないときは安全側で不採用として記録する。
                out.computeIfAbsent(binaryName, ignored -> new ArrayList<>())
                        .add(new GeneratedMemberStubber.UnresolvableMember(binaryName, name, arity, varargs));
            } else {
                sourceSigs.add(new ErasedMethodSig(name, erasedParams));
            }
        }

        Set<ErasedMethodSig> stubbedSigs = new HashSet<>();
        for (Element inserted : insertedMembers) {
            if (!(inserted instanceof ExecutableElement exec)) {
                continue;
            }
            List<String> erasedParams = erasedParamsStatic(exec, elements, types);
            if (erasedParams != null) {
                stubbedSigs.add(new ErasedMethodSig(memberNameOf(exec), erasedParams));
            }
        }

        for (GeneratedMemberStubber.ClassMethodSignature cm : classMethods) {
            ErasedMethodSig classSig = new ErasedMethodSig(cm.name(), cm.erasedParamBinaryNames());
            if (sourceSigs.contains(classSig) || stubbedSigs.contains(classSig)) {
                continue;
            }
            int cmArity = cm.erasedParamBinaryNames().size();
            // スタブを差し込まない型のメソッドは、同じ名前がソースに無くても javac に見えない。
            boolean conflicts = !stubbable;
            for (SourceMethodArity src : sourceArities) {
                if (src.name().equals(cm.name())
                        && GeneratedMemberStubber.aritiesOverlap(src.arity(), src.varargs(), cmArity, cm.varargs())) {
                    conflicts = true;
                    break;
                }
            }
            if (conflicts) {
                out.computeIfAbsent(binaryName, ignored -> new ArrayList<>())
                        .add(new GeneratedMemberStubber.UnresolvableMember(
                                binaryName, cm.name(), cmArity, cm.varargs()));
            }
        }
    }

    private static String memberNameOf(ExecutableElement exec) {
        return exec.getKind() == ElementKind.CONSTRUCTOR
                ? MethodIds.CONSTRUCTOR_TOKEN
                : exec.getSimpleName().toString();
    }

    /** スタブを差し込むのは、ローカルクラスと匿名クラスの外にある class、enum、record だけである。 */
    private static boolean canInsertStubs(TypeElement type) {
        if (type.getKind().isInterface()) {
            return false;
        }
        for (Element el = type; el instanceof TypeElement te; el = te.getEnclosingElement()) {
            if (te.getNestingKind() == NestingKind.LOCAL || te.getNestingKind() == NestingKind.ANONYMOUS) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasExplicitConstructor(List<ExecutableElement> constructors, Elements elements) {
        return constructors.stream()
                .anyMatch(constructor -> elements.getOrigin(constructor) == Elements.Origin.EXPLICIT);
    }

    private static boolean isInsertedDeclaration(
            TreePath declPath,
            Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
            SourcePositions positions) {
        CompilationUnitTree declCu = declPath.getCompilationUnit();
        long start = positions.getStartPosition(declCu, declPath.getLeaf());
        if (start == Diagnostic.NOPOS || start < 0) {
            return false;
        }
        Path realPath = normalizeReal(Path.of(declCu.getSourceFile().toUri()));
        GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(realPath);
        return stubbed != null && stubbed.isInsertedOffset(start);
    }

    private static List<String> erasedParamsStatic(ExecutableElement exec, Elements elements, Types types) {
        List<String> result = new ArrayList<>(exec.getParameters().size());
        for (VariableElement param : exec.getParameters()) {
            TypeMirror paramType = param.asType();
            if (paramType == null || paramType.getKind() == TypeKind.ERROR) {
                return null;
            }
            String erased = formatErasedStatic(types.erasure(paramType), elements);
            if (erased == null) {
                return null;
            }
            result.add(erased);
        }
        return List.copyOf(result);
    }

    private static String formatErasedStatic(TypeMirror mirror, Elements elements) {
        if (mirror.getKind() == TypeKind.ERROR) {
            return null;
        }
        if (mirror instanceof ArrayType array) {
            String component = formatErasedStatic(array.getComponentType(), elements);
            return component == null ? null : component + "[]";
        }
        if (mirror instanceof DeclaredType declared && declared.asElement() instanceof TypeElement te) {
            return elements.getBinaryName(te).toString();
        }
        if (mirror.getKind().isPrimitive()) {
            return mirror.getKind().name().toLowerCase();
        }
        if (mirror.getKind() == TypeKind.VOID) {
            return "void";
        }
        return null;
    }

    /**
     * {@code compiler.err.does.not.override.abstract} が付いたクラスを特定し、そのクラス上で未実装のまま
     * 残っている全ての抽象メソッド名を {@code unresolvableMembersByOwner} へ登録する。
     * これによりクラス内の無関係な呼び出しは採用しつつ、未実装抽象メソッドと同名の呼び出し (継承先・
     * method reference を含む) だけを不採用にする。
     */
    private static void recordUnimplementedAbstractMethods(
            List<CompilationUnitTree> units,
            Map<Path, List<Long>> unimplementedAbstractStartsByFile,
            Trees trees,
            SourcePositions positions,
            Elements elements,
            Map<String, List<GeneratedMemberStubber.UnresolvableMember>> out) {
        if (unimplementedAbstractStartsByFile.isEmpty()) {
            return;
        }
        for (CompilationUnitTree cu : units) {
            Path cuRealPath = normalizeReal(Path.of(cu.getSourceFile().toUri()));
            List<Long> errStarts = unimplementedAbstractStartsByFile.get(cuRealPath);
            if (errStarts == null || errStarts.isEmpty()) {
                continue;
            }
            List<TypeElement> matchedClasses = new ArrayList<>();
            Map<Long, TypeElement> innermostByOffset = new HashMap<>();
            Map<Long, Long> innermostSpanByOffset = new HashMap<>();
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitClass(ClassTree ct, Void unused) {
                    long start = positions.getStartPosition(cu, ct);
                    long end = positions.getEndPosition(cu, ct);
                    if (start >= 0 && end > start) {
                        Element el = trees.getElement(getCurrentPath());
                        if (el instanceof TypeElement te) {
                            long span = end - start;
                            for (long errStart : errStarts) {
                                if (errStart >= start && errStart < end) {
                                    Long prevSpan = innermostSpanByOffset.get(errStart);
                                    if (prevSpan == null || span < prevSpan) {
                                        innermostSpanByOffset.put(errStart, span);
                                        innermostByOffset.put(errStart, te);
                                    }
                                }
                            }
                        }
                    }
                    return super.visitClass(ct, unused);
                }
            }.scan(cu, null);
            matchedClasses.addAll(new LinkedHashSet<>(innermostByOffset.values()));
            for (TypeElement te : matchedClasses) {
                String ownerBinary = elements.getBinaryName(te).toString();
                Set<String> unimplNames = new LinkedHashSet<>();
                for (Element member : elements.getAllMembers(te)) {
                    if (member instanceof ExecutableElement m
                            && m.getKind() == ElementKind.METHOD
                            && m.getModifiers().contains(Modifier.ABSTRACT)) {
                        unimplNames.add(m.getSimpleName().toString());
                    }
                }
                List<GeneratedMemberStubber.UnresolvableMember> bucket =
                        out.computeIfAbsent(ownerBinary, ignored -> new ArrayList<>());
                for (String methodName : unimplNames) {
                    // 引数数 0 の可変長扱いとして、任意の引数数の同名呼び出しにマッチさせる。
                    bucket.add(new GeneratedMemberStubber.UnresolvableMember(ownerBinary, methodName, 0, true));
                }
            }
        }
    }

    private static List<String> buildParseOptions(int major, boolean previewEnabled, Path emptyProcessorPath) {
        List<String> options = new ArrayList<>();
        options.add("-proc:none");
        options.add("-processorpath");
        options.add(emptyProcessorPath.toString());
        options.add("--release");
        options.add(String.valueOf(major));
        if (previewEnabled) {
            options.add("--enable-preview");
        }
        return options;
    }

    private static List<String> buildAnalyzeOptions(
            int major,
            boolean previewEnabled,
            SourceSetAnalysisContext context,
            List<Path> dependencySourceRoots,
            List<Path> projectOutputs,
            Path emptyProcessorPath) {
        List<String> options = new ArrayList<>();
        // 対象のコードを実行しない境界を守るため、annotation processor と plugin の探索を共に遮断する。
        options.add("-proc:none");
        options.add("-processorpath");
        options.add(emptyProcessorPath.toString());
        options.add("--release");
        options.add(String.valueOf(major));
        if (previewEnabled) {
            options.add("--enable-preview");
        }
        options.add("-Xlint:none");
        options.add("-nowarn");
        options.add("-Xmaxerrs");
        options.add("100000");
        options.add("--should-stop=ifError=FLOW");
        options.add("-implicit:none");
        options.add("-Xprefer:source");

        LinkedHashSet<Path> classpathEntries = new LinkedHashSet<>(projectOutputs);
        classpathEntries.addAll(context.classpath());
        if (!classpathEntries.isEmpty()) {
            options.add("-classpath");
            options.add(joinPaths(classpathEntries));
        }

        Set<Path> sourcePathEntries = sourcePathEntries(context, dependencySourceRoots);
        if (!sourcePathEntries.isEmpty()) {
            options.add("-sourcepath");
            options.add(joinPaths(sourcePathEntries));
        }
        return options;
    }

    private static Set<Path> sourcePathEntries(SourceSetAnalysisContext context, List<Path> dependencySourceRoots) {
        Set<Path> entries = new LinkedHashSet<>(context.sourceRoots());
        entries.addAll(dependencySourceRoots);
        return entries;
    }

    private static String joinPaths(Set<Path> paths) {
        StringBuilder sb = new StringBuilder();
        for (Path path : paths) {
            if (!sb.isEmpty()) {
                sb.append(File.pathSeparatorChar);
            }
            sb.append(path.toString());
        }
        return sb.toString();
    }

    /**
     * javac が読んだ実体の path を、解析対象として索引を引く path に直す。実体そのものが解析対象なら実体を返し、
     * symlink だけが解析対象なら最初の symlink を返す。どちらでもなければ実体を返す。
     */
    private static Path analysisPath(Path real, Map<Path, List<Path>> analysisPathsByReal) {
        List<Path> paths = analysisPathsByReal.get(real);
        return paths == null || paths.contains(real) ? real : paths.get(0);
    }


    /**
     * {@code -sourcepath} から参照される依存ソースファイルにも生成 member スタブを遅延適用し、
     * 同時に {@code stubbedByPath} へ登録して宣言位置とスタブ境界の判定に使えるようにする file manager。
     * {@link GeneratedMemberStubber.PluginBlockingFileManager} を継承し、対象の classpath から
     * javac plugin や annotation processor のクラスローダーを返さない。
     */
    private static final class StubbingFileManager extends GeneratedMemberStubber.PluginBlockingFileManager {

        private final GeneratedMemberStubber stubber;
        private final Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath;
        private final Map<URI, JavaFileObject> delegateByUri = new HashMap<>();
        /** スタブを差し込まず、読んだ文字列をそのまま javac に渡す依存のファイル。key は実体の path。 */
        private final Map<Path, String> unstubbed = new HashMap<>();
        private final List<RelocatedTypes.RelocatedType> relocatedTypes;

        StubbingFileManager(
                StandardJavaFileManager fileManager,
                GeneratedMemberStubber stubber,
                Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
                List<RelocatedTypes.RelocatedType> relocatedTypes) {
            super(fileManager);
            this.relocatedTypes = relocatedTypes;
            this.stubber = stubber;
            this.stubbedByPath = stubbedByPath;
        }

        JavaFileObject getJavaFileObjectForPath(Path realPath) {
            return fileManager.getJavaFileObjects(realPath).iterator().next();
        }

        @Override
        public Iterable<JavaFileObject> list(
                Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse)
                throws IOException {
            Iterable<JavaFileObject> listed = super.list(location, packageName, kinds, recurse);
            if (location != StandardLocation.SOURCE_PATH || !kinds.contains(JavaFileObject.Kind.SOURCE)) {
                return listed;
            }
            stubTogether(listed);
            List<JavaFileObject> wrapped = new ArrayList<>();
            for (JavaFileObject item : listed) {
                wrapped.add(item.getKind() == JavaFileObject.Kind.SOURCE ? wrapSource(item) : item);
            }
            for (RelocatedTypes.RelocatedType type : relocatedTypes) {
                if (type.packageName().equals(packageName)) {
                    JavaFileObject source = wrapSource(getJavaFileObjectForPath(type.file()));
                    wrapped.add(new RelocatedTypes.AliasFileObject(type, source));
                }
            }
            return wrapped;
        }

        @Override
        public JavaFileObject getJavaFileForInput(Location location, String className, JavaFileObject.Kind kind)
                throws IOException {
            // constraint: 依存の source root の module-info.java を javac が見つけると、解析対象のファイルも
            // その module に属する扱いになり、コンパイルエラーになる。
            if (location == StandardLocation.SOURCE_PATH && className.equals(MODULE_DECLARATION_NAME)) {
                return null;
            }
            JavaFileObject item = super.getJavaFileForInput(location, className, kind);
            if (item != null && location == StandardLocation.SOURCE_PATH && kind == JavaFileObject.Kind.SOURCE) {
                return wrapSource(item);
            }
            return item;
        }

        @Override
        public String inferBinaryName(Location location, JavaFileObject file) {
            if (file instanceof RelocatedTypes.AliasFileObject alias) {
                return alias.binaryName();
            }
            return super.inferBinaryName(location, unwrap(file));
        }

        @Override
        public boolean isSameFile(FileObject a, FileObject b) {
            return super.isSameFile(unwrapFileObject(a), unwrapFileObject(b));
        }

        /** 1 ファイルずつスタブ化すると javac のタスクをファイルの数だけ作るので、先にまとめて作る。 */
        private void stubTogether(Iterable<JavaFileObject> listed) {
            List<Path> pending = new ArrayList<>();
            for (JavaFileObject item : listed) {
                if (item.getKind() == JavaFileObject.Kind.SOURCE && "file".equals(item.toUri().getScheme())) {
                    // constraint: 置き換えて読んだファイルを workspace の中の path で示すため、実体の path に直さずに渡す。
                    Path listedPath = Path.of(item.toUri());
                    Path real = normalizeReal(listedPath);
                    if (!stubbedByPath.containsKey(real) && !unstubbed.containsKey(real)) {
                        pending.add(listedPath);
                    }
                }
            }
            try {
                stubbedByPath.putAll(stubber.stubDependencyFiles(pending, unstubbed));
            } catch (IOException | RuntimeException e) {
                // 読めないファイルが 1 つあるとまとめての処理が失敗するので、残りは wrapSource で 1 つずつ作る。
                rethrowIfOutOfMemory(e);
            }
        }

        private JavaFileObject wrapSource(JavaFileObject original) {
            URI uri = original.toUri();
            if (!"file".equals(uri.getScheme())) {
                return original;
            }
            Path real = normalizeReal(Path.of(uri));
            GeneratedMemberStubber.StubbedSource stubbed = stubbedByPath.get(real);
            if (stubbed == null && !unstubbed.containsKey(real)) {
                try {
                    stubbedByPath.putAll(stubber.stubDependencyFiles(List.of(Path.of(uri)), unstubbed));
                    stubbed = stubbedByPath.get(real);
                } catch (IOException | RuntimeException e) {
                    rethrowIfOutOfMemory(e);
                    return original;
                }
            }
            if (stubbed == null) {
                delegateByUri.putIfAbsent(real.toUri(), original);
                return new GeneratedMemberStubber.InMemoryJavaFileObject(real.toUri(), unstubbed.get(real));
            }
            delegateByUri.putIfAbsent(stubbed.realPath().toUri(), original);
            return stubbed.toJavaFileObject();
        }

        private JavaFileObject unwrap(JavaFileObject file) {
            if (file instanceof RelocatedTypes.AliasFileObject alias) {
                return getJavaFileObjectForPath(alias.file());
            }
            if (file instanceof GeneratedMemberStubber.InMemoryJavaFileObject) {
                JavaFileObject delegate = delegateByUri.get(file.toUri());
                if (delegate != null) {
                    return delegate;
                }
                if ("file".equals(file.toUri().getScheme())) {
                    return getJavaFileObjectForPath(Path.of(file.toUri()));
                }
            }
            return file;
        }

        private FileObject unwrapFileObject(FileObject file) {
            return file instanceof JavaFileObject jfo ? unwrap(jfo) : file;
        }
    }

    /** 依存の jar にある {@code .class} を、entry の名前で引く。最初の問い合わせで全ての jar を 1 回だけ読む。 */
    private static Predicate<String> dependencyJarClassFiles(List<Path> classpath) {
        return new Predicate<>() {
            private Set<String> entries;

            @Override
            public boolean test(String entry) {
                if (entries == null) {
                    entries = classEntriesOfJars(classpath);
                }
                return entries.contains(entry);
            }
        };
    }

    /** 読めない jar には {@code .class} が無いとみなす。 */
    private static Set<String> classEntriesOfJars(List<Path> classpath) {
        Set<String> entries = new HashSet<>();
        for (Path path : classpath) {
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try (JarFile jar = new JarFile(path.toFile())) {
                jar.stream()
                        .map(ZipEntry::getName)
                        .filter(name -> name.endsWith(".class"))
                        .forEach(entries::add);
            } catch (IOException e) {
                continue;
            }
        }
        return entries;
    }

    /** 1 つの {@link CompilationUnitTree} を走査して全 call site の位置と解決結果を収集する。 */
    private static final class CallSiteScanner extends TreePathScanner<Void, Void> {

        private final GeneratedMemberStubber stubber;
        private final CompilationUnitTree cu;
        private final String relPath;
        private final Path workspaceRoot;
        private final GeneratedMemberStubber.StubbedSource stubbed;
        private final Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath;
        private final Map<Path, List<Path>> analysisPathsByReal;
        private final List<ErrorSpan> sourceErrors;
        private final Map<String, List<GeneratedMemberStubber.UnresolvableMember>> unresolvableMembersByOwner;
        private final Map<String, Set<String>> unresolvableFieldsByOwner;
        private final Map<String, Map<String, GeneratedMemberStubber.ClassField>> classOnlyFieldsByOwner;
        private final Trees trees;
        private final SourcePositions positions;
        private final Elements elements;
        private final Types types;
        private final Set<SiteKey> indexedSites;
        private final Map<SiteKey, ResolvedCall> resolvedCalls;
        private final Set<SiteKey> unknownTargetSites;
        private final Predicate<String> dependencyJarClassFiles;
        private final Set<Element> hideableVariables = new HashSet<>();
        private final Map<TypeElement, Boolean> brokenHierarchyCache = new HashMap<>();
        private final Map<TypeElement, Boolean> lacksClassFileCache = new HashMap<>();
        private final Map<TypeElement, Boolean> missingSupertypeCache = new HashMap<>();
        private final Set<Element> untrustedVariables = new HashSet<>();
        private final Map<ExecutableElement, DeclarationInfo> declarationInfos;
        private final SourceOverloadAcceptance sourceOverloadAcceptance;
        private boolean inStatement;
        private boolean statementTainted;
        private final Map<SiteKey, ResolvedCall> statementCalls = new LinkedHashMap<>();
        private final List<Element> statementInferredVariables = new ArrayList<>();

        CallSiteScanner(
                GeneratedMemberStubber stubber,
                CompilationUnitTree cu,
                String relPath,
                Path workspaceRoot,
                GeneratedMemberStubber.StubbedSource stubbed,
                Map<Path, GeneratedMemberStubber.StubbedSource> stubbedByPath,
                List<ErrorSpan> sourceErrors,
                Map<String, List<GeneratedMemberStubber.UnresolvableMember>> unresolvableMembersByOwner,
                Map<String, Set<String>> unresolvableFieldsByOwner,
                Map<String, Map<String, GeneratedMemberStubber.ClassField>> classOnlyFieldsByOwner,
                Trees trees,
                SourcePositions positions,
                Elements elements,
                Types types,
                Map<Path, List<Path>> analysisPathsByReal,
                Set<SiteKey> indexedSites,
                Map<SiteKey, ResolvedCall> resolvedCalls,
                Set<SiteKey> unknownTargetSites,
                Predicate<String> dependencyJarClassFiles,
                Map<ExecutableElement, DeclarationInfo> declarationInfos) {
            this.declarationInfos = declarationInfos;
            this.unknownTargetSites = unknownTargetSites;
            this.dependencyJarClassFiles = dependencyJarClassFiles;
            this.stubber = stubber;
            this.analysisPathsByReal = analysisPathsByReal;
            this.cu = cu;
            this.relPath = relPath;
            this.workspaceRoot = workspaceRoot;
            this.stubbed = stubbed;
            this.stubbedByPath = stubbedByPath;
            this.sourceErrors = sourceErrors;
            this.unresolvableMembersByOwner = unresolvableMembersByOwner;
            this.unresolvableFieldsByOwner = unresolvableFieldsByOwner;
            this.classOnlyFieldsByOwner = classOnlyFieldsByOwner;
            this.trees = trees;
            this.positions = positions;
            this.elements = elements;
            this.types = types;
            this.indexedSites = indexedSites;
            this.resolvedCalls = resolvedCalls;
            this.sourceOverloadAcceptance = new SourceOverloadAcceptance(
                    trees,
                    elements,
                    types,
                    exec -> inspectDeclaration(exec).generatedStub(),
                    this::hasErrorOrBrokenHierarchy,
                    this::upperBoundTypes);
        }

        /**
         * 型の推論は 1 つの文の中で式から式へ伝わるので、欠落か ERROR がある文は、文の全体で javac の結果を使わない。
         * 文の単位は、メソッドと初期化子の block の直下の文と、型の直下の field と enum の定数である。
         */
        @Override
        public Void visitBlock(BlockTree tree, Void unused) {
            if (inStatement) {
                return super.visitBlock(tree, unused);
            }
            for (StatementTree statement : tree.getStatements()) {
                scanStatement(statement);
            }
            return null;
        }

        @Override
        public Void visitClass(ClassTree tree, Void unused) {
            if (inStatement) {
                return super.visitClass(tree, unused);
            }
            scan(tree.getModifiers(), unused);
            scan(tree.getTypeParameters(), unused);
            scan(tree.getExtendsClause(), unused);
            scan(tree.getImplementsClause(), unused);
            for (Tree member : tree.getMembers()) {
                if (member instanceof VariableTree) {
                    scanStatement(member);
                } else {
                    scan(member, unused);
                }
            }
            return null;
        }

        /** 文を 1 つ解析する。その文で型を推論した変数は後の文へ型を運ぶので、不採用の文では信用しない変数として記録する。 */
        private void scanStatement(Tree statement) {
            inStatement = true;
            long start = positions.getStartPosition(cu, statement);
            long end = positions.getEndPosition(cu, statement);
            statementTainted = start >= 0 && end > start && hasDiagnosticErrorInRange(start, end);
            inspectStatement(new TreePath(getCurrentPath(), statement));
            scan(statement, null);
            if (statementTainted) {
                untrustedVariables.addAll(statementInferredVariables);
            } else {
                resolvedCalls.putAll(statementCalls);
            }
            statementCalls.clear();
            statementInferredVariables.clear();
            inStatement = false;
        }

        /**
         * 文の中の全ての node を調べる。
         * node ごとの処理を走査の再帰に足すと長い連鎖で stack が足りなくなるので、再帰を使わずにたどる。
         */
        private void inspectStatement(TreePath statement) {
            Deque<TreePath> pending = new ArrayDeque<>();
            TreeScanner<Void, TreePath> pushChildren = new TreeScanner<>() {
                @Override
                public Void scan(Tree child, TreePath parent) {
                    if (child != null) {
                        pending.push(new TreePath(parent, child));
                    }
                    return null;
                }
            };
            pending.push(statement);
            while (!pending.isEmpty()) {
                TreePath path = pending.pop();
                inspect(path);
                path.getLeaf().accept(pushChildren, path);
            }
        }

        private void inspect(TreePath path) {
            Tree tree = path.getLeaf();
            if (tree instanceof VariableTree vt) {
                Element el = trees.getElement(path);
                if (el != null) {
                    if (isInferredVariableType(vt)) {
                        statementInferredVariables.add(el);
                    }
                    statementTainted = statementTainted || hasErrorOrBrokenHierarchy(el.asType());
                }
            } else if (tree instanceof ExpressionTree) {
                statementTainted = statementTainted || isUntrustedNode(path);
            }
        }

        /** 呼び出し 1 件の解決結果を受け取る。解決できなければ、文の全体を不採用にする。 */
        private void adopt(SiteKey key, ResolvedCall resolved) {
            if (resolved == null) {
                statementTainted = true;
            } else if (key != null) {
                (inStatement ? statementCalls : resolvedCalls).put(key, resolved);
            }
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
            TreePath path = getCurrentPath();
            super.visitMethodInvocation(tree, unused);

            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            if (isValidNonStubRange(start, end)) {
                boolean explicitCtor = isExplicitConstructorInvocation(tree);
                CallSiteId.CallKind kind = explicitCtor
                        ? CallSiteId.CallKind.EXPLICIT_CONSTRUCTOR_INVOCATION
                        : CallSiteId.CallKind.METHOD_CALL;
                long effectiveEnd = end;
                if (explicitCtor && path.getParentPath() != null
                        && path.getParentPath().getLeaf() instanceof ExpressionStatementTree stmt) {
                    // JavaParser の ExplicitConstructorInvocationStmt は末尾の ';' を範囲に含む。
                    long stmtEnd = positions.getEndPosition(cu, stmt);
                    if (stmtEnd > start) {
                        effectiveEnd = stmtEnd;
                    }
                }
                SiteKey key = siteKeyOf(start, effectiveEnd, kind);
                indexedSites.add(key);
                if (!explicitCtor && tree.getMethodSelect() instanceof MemberSelectTree select
                        && dependsOnHideableField(
                                new TreePath(new TreePath(path, select), select.getExpression()))) {
                    unknownTargetSites.add(key);
                }
                if (mayHaveGeneratedOverloadAbove(path)) {
                    unknownTargetSites.add(key);
                }

                ResolvedCall resolved = null;
                if (!statementTainted && trees.getElement(path) instanceof ExecutableElement exec
                        && isAdoptable(path, exec)) {
                    resolved = explicitCtor
                            ? buildConstructorCall(exec, tree.getArguments().size(), false)
                            : buildMethodCall(path, tree, exec);
                }
                adopt(key, resolved);
            }
            return null;
        }

        @Override
        public Void visitNewClass(NewClassTree tree, Void unused) {
            TreePath path = getCurrentPath();
            scan(tree.getEnclosingExpression(), unused);
            scan(tree.getTypeArguments(), unused);
            scan(tree.getIdentifier(), unused);
            scan(tree.getArguments(), unused);

            boolean enumConst = isEnumConstantInitializer(path, tree);
            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            if (isValidNonStubRange(start, end)) {
                SiteKey key = enumConst ? null : siteKeyOf(start, end, CallSiteId.CallKind.OBJECT_CREATION);
                if (key != null) {
                    indexedSites.add(key);
                    if (tree.getEnclosingExpression() != null
                            && dependsOnHideableField(new TreePath(path, tree.getEnclosingExpression()))) {
                        unknownTargetSites.add(key);
                    }
                }
                ResolvedCall resolved = null;
                if (!statementTainted) {
                    resolved = tree.getClassBody() != null
                            ? resolveAnonymousSuperConstructor(path, tree)
                            : resolveDirectConstructor(path, tree.getArguments().size());
                }
                adopt(key, resolved);
            }
            scan(tree.getClassBody(), unused);
            return null;
        }

        @Override
        public Void visitVariable(VariableTree tree, Void unused) {
            if (isInferredVariableType(tree) && tree.getInitializer() != null) {
                trackHideableVariable(getCurrentPath(), tree.getInitializer());
            }
            return super.visitVariable(tree, unused);
        }

        @Override
        public Void visitEnhancedForLoop(EnhancedForLoopTree tree, Void unused) {
            if (isInferredVariableType(tree.getVariable())) {
                trackHideableVariable(new TreePath(getCurrentPath(), tree.getVariable()), tree.getExpression());
            }
            return super.visitEnhancedForLoop(tree, unused);
        }

        /** 型を推論した変数は、隠され得る field で型が決まるなら、受け手にする呼び出しも対象にする。 */
        private void trackHideableVariable(TreePath variable, ExpressionTree source) {
            Element el = trees.getElement(variable);
            if (el != null && dependsOnHideableField(new TreePath(variable, source))) {
                hideableVariables.add(el);
            }
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
            TreePath path = getCurrentPath();
            super.visitMemberReference(tree, unused);

            long start = positions.getStartPosition(cu, tree);
            long end = positions.getEndPosition(cu, tree);
            if (isValidNonStubRange(start, end)) {
                SiteKey key = siteKeyOf(start, end, CallSiteId.CallKind.METHOD_REFERENCE);
                indexedSites.add(key);
                if (dependsOnHideableField(new TreePath(path, tree.getQualifierExpression()))
                        || mayHaveGeneratedOverloadAbove(path)) {
                    unknownTargetSites.add(key);
                }
                adopt(key, statementTainted ? null : resolveMemberReference(path, tree));
            }
            return null;
        }

        private ResolvedCall resolveMemberReference(TreePath path, MemberReferenceTree tree) {
            TypeMirror qualifierMirror = trees.getTypeMirror(new TreePath(path, tree.getQualifierExpression()));
            if (hasErrorOrBrokenHierarchy(qualifierMirror)) {
                return null;
            }
            boolean constructorReference = tree.getMode() == MemberReferenceTree.ReferenceMode.NEW;
            if (constructorReference && qualifierMirror != null && qualifierMirror.getKind() == TypeKind.ARRAY) {
                return ResolvedCall.forArrayConstructorReference();
            }
            if (!(trees.getElement(path) instanceof ExecutableElement exec) || !isAdoptable(path, exec)) {
                return null;
            }
            return constructorReference
                    ? buildConstructorCall(exec, exec.getParameters().size(), exec.isVarArgs())
                    : buildMethodReferenceCall(path, qualifierMirror, exec);
        }

        /** {@code var} 変数・拡張 for の {@code var}・型省略 lambda 引数など、ソース上で型が推論されているか。 */
        private boolean isInferredVariableType(VariableTree vt) {
            Tree typeTree = vt.getType();
            return typeTree == null || positions.getEndPosition(cu, typeTree) == Diagnostic.NOPOS;
        }

        private boolean hasDiagnosticErrorInRange(long start, long end) {
            if (sourceErrors.isEmpty()) {
                return false;
            }
            for (ErrorSpan span : sourceErrors) {
                if (span.start() == span.end()) {
                    if (span.start() >= start && span.start() < end) {
                        return true;
                    }
                } else if (span.start() < end && span.end() > start) {
                    return true;
                }
            }
            return false;
        }

        private boolean isValidNonStubRange(long start, long end) {
            return start >= 0 && end > start && !stubbed.isInsertedOffset(start);
        }

        private SiteKey siteKeyOf(long startOffset, long exclusiveEndOffset, CallSiteId.CallKind kind) {
            SourceLineMap.Position begin = stubbed.originalPosition(startOffset);
            SourceLineMap.Position end = stubbed.originalPosition(exclusiveEndOffset - 1);
            return new SiteKey(relPath, begin.line(), begin.column(), end.line(), end.column(), kind);
        }

        private boolean isEnumConstantInitializer(TreePath path, NewClassTree tree) {
            TreePath parentPath = path.getParentPath();
            if (parentPath == null || !(parentPath.getLeaf() instanceof VariableTree vt) || vt.getInitializer() != tree) {
                return false;
            }
            Element parentEl = trees.getElement(parentPath);
            return parentEl != null && parentEl.getKind() == ElementKind.ENUM_CONSTANT;
        }

        private static boolean isExplicitConstructorInvocation(MethodInvocationTree tree) {
            ExpressionTree select = tree.getMethodSelect();
            if (select instanceof IdentifierTree id) {
                return id.getName().contentEquals("this") || id.getName().contentEquals("super");
            }
            return select instanceof MemberSelectTree ms && ms.getIdentifier().contentEquals("super");
        }

        private ResolvedCall resolveDirectConstructor(TreePath path, int argCount) {
            Element el = trees.getElement(path);
            if (!(el instanceof ExecutableElement exec) || !isAdoptable(path, exec)) {
                return null;
            }
            return buildConstructorCall(exec, argCount, false);
        }

        /**
         * 匿名クラス ({@code new Super(args) { ... }} / {@code make().new Inner(args) { ... }}) の
         * constructor 呼び出しは、匿名クラス自身の合成 constructor ではなく親型の constructor へ解決する。
         * これにより外部型を継承する匿名クラス ({@code new HashMap<>() {}}) の constructor を
         * 現行規則どおり scope 外として除外できる。
         */
        private ResolvedCall resolveAnonymousSuperConstructor(TreePath path, NewClassTree tree) {
            TreePath idPath = new TreePath(path, tree.getIdentifier());
            TypeMirror superMirror = trees.getTypeMirror(idPath);
            if (!(superMirror instanceof DeclaredType dt) || hasErrorOrBrokenHierarchy(superMirror)
                    || !(dt.asElement() instanceof TypeElement superTe)) {
                return null;
            }
            if (superTe.getKind() == ElementKind.INTERFACE) {
                return new ResolvedCall(
                        true,
                        "java.lang.Object",
                        null,
                        MethodIds.CONSTRUCTOR_TOKEN,
                        List.of(),
                        false,
                        null,
                        null,
                        null,
                        null,
                        List.of(),
                        false,
                        false);
            }
            ClassTree body = tree.getClassBody();
            TreePath bodyPath = new TreePath(path, body);
            for (Tree member : body.getMembers()) {
                if (!(member instanceof MethodTree mt) || !mt.getName().contentEquals("<init>")) {
                    continue;
                }
                BlockTree ctorBody = mt.getBody();
                if (ctorBody == null) {
                    continue;
                }
                TreePath ctorPath = new TreePath(bodyPath, mt);
                TreePath blockPath = new TreePath(ctorPath, ctorBody);
                for (StatementTree stmt : ctorBody.getStatements()) {
                    if (stmt instanceof ExpressionStatementTree exprStmt
                            && exprStmt.getExpression() instanceof MethodInvocationTree superCall
                            && isExplicitConstructorInvocation(superCall)) {
                        TreePath stmtPath = new TreePath(blockPath, exprStmt);
                        TreePath superCallPath = new TreePath(stmtPath, superCall);
                        Element superEl = trees.getElement(superCallPath);
                        if (superEl instanceof ExecutableElement superExec && isAdoptable(path, superExec)) {
                            return buildConstructorCall(superExec, tree.getArguments().size(), false);
                        }
                    }
                }
            }
            return null;
        }

        private ResolvedCall buildConstructorCall(ExecutableElement exec, int argCount, boolean callIsVarargs) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            if (hasUnresolvableMemberInHierarchy(
                    declaringType, MethodIds.CONSTRUCTOR_TOKEN, argCount, callIsVarargs, false)) {
                return null;
            }
            // constructor を生成する annotation は、明示の constructor と併用できる。
            if (lacksClassFile(declaringType)
                    && hasExplicitConstructor(
                            ElementFilter.constructorsIn(declaringType.getEnclosedElements()), elements)) {
                return null;
            }
            List<String> params = erasedParams(exec);
            if (params == null) {
                return null;
            }
            DeclarationInfo declInfo = inspectDeclaration(exec);
            String declaringBinary = elements.getBinaryName(declaringType).toString();
            Path declaringSource = declInfo.generatedStub()
                    ? sourceFileOfOwner(declaringType)
                    : sourceFileOfType(declaringType);
            return new ResolvedCall(
                    true,
                    declaringBinary,
                    declaringSource,
                    MethodIds.CONSTRUCTOR_TOKEN,
                    params,
                    declInfo.generatedStub(),
                    declInfo.location(),
                    null,
                    null,
                    null,
                    List.of(),
                    false,
                    false);
        }

        private ResolvedCall buildMethodCall(TreePath callPath, MethodInvocationTree tree, ExecutableElement exec) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            String methodName = exec.getSimpleName().toString();
            int argCount = tree.getArguments().size();
            if (mayHaveGeneratedOverloadAbove(callPath)
                    || hasUnresolvableMemberInHierarchy(declaringType, methodName, argCount, false, true)) {
                return null;
            }
            boolean isStatic = exec.getModifiers().contains(Modifier.STATIC);
            ExpressionTree select = tree.getMethodSelect();
            String receiverBinary = null;
            Path receiverSource = null;
            List<String> receiverConstraints = List.of();

            if (select instanceof MemberSelectTree ms) {
                TreePath selectPath = new TreePath(callPath, ms);
                TreePath receiverPath = new TreePath(selectPath, ms.getExpression());
                TypeMirror receiverMirror = trees.getTypeMirror(receiverPath);
                if (hasErrorOrBrokenHierarchy(receiverMirror)) {
                    return null;
                }
                if (!isStatic && isTypeNameReceiver(receiverPath)) {
                    // 型名経由での非 static メソッド呼び出しはコンパイルエラーであり、偽 edge を出さない。
                    return null;
                }
                if (receiverMirror != null) {
                    if (hasUnresolvableMemberInMirror(receiverMirror, methodName, argCount, false)) {
                        return null;
                    }
                    ReceiverInfo receiver = extractReceiverInfo(receiverMirror);
                    if (receiver.hasBrokenHierarchy()
                            || isInheritedWithoutClassFile(upperBoundTypes(receiverMirror), declaringType)) {
                        return null;
                    }
                    receiver = attributeToEnumIfInheritedByConstantBody(receiver, receiverMirror, declaringType);
                    receiverBinary = receiver.binaryName();
                    receiverSource = receiver.sourceFile();
                    receiverConstraints = receiver.constraints();
                }
            } else {
                ImplicitReceiver implicit = walkEnclosingTo(callPath, declaringType, isStatic);
                if (implicit.brokenEnclosingHierarchy()) {
                    return null;
                }
                if (hasUnresolvableMemberInEnclosing(callPath, declaringType, methodName, argCount)) {
                    return null;
                }
                if (hasEnclosingWithoutClassFile(callPath, implicit)) {
                    return null;
                }
                if (isStatic && !implicit.foundEnclosing()
                        && isUntrustedThroughStaticImport(declaringType, methodName, argCount)) {
                    return null;
                }
                TypeElement enclosingReceiver = implicit.receiverType();
                if (enclosingReceiver != null) {
                    if (hasErrorInHierarchy(enclosingReceiver)
                            || isInheritedWithoutClassFile(List.of(enclosingReceiver), declaringType)) {
                        return null;
                    }
                    ReceiverInfo receiver = attributeToEnumIfInheritedByConstantBody(
                            receiverOf(enclosingReceiver), enclosingReceiver.asType(), declaringType);
                    receiverBinary = receiver.binaryName();
                    receiverSource = receiver.sourceFile();
                    receiverConstraints = receiver.constraints();
                }
            }

            List<String> params = erasedParams(exec);
            if (params == null) {
                return null;
            }
            DeclarationInfo declInfo = inspectDeclaration(exec);
            String declaringBinary = elements.getBinaryName(declaringType).toString();
            Path declaringSource = declInfo.generatedStub()
                    ? sourceFileOfOwner(declaringType)
                    : sourceFileOfType(declaringType);
            return new ResolvedCall(
                    false,
                    declaringBinary,
                    declaringSource,
                    methodName,
                    params,
                    declInfo.generatedStub(),
                    declInfo.location(),
                    dispatchOf(exec, declaringType),
                    receiverBinary,
                    receiverSource,
                    receiverConstraints,
                    isFunctionalInterfaceSam(exec, declaringType),
                    false);
        }

        private ResolvedCall buildMethodReferenceCall(
                TreePath path, TypeMirror qualifierMirror, ExecutableElement exec) {
            if (!(exec.getEnclosingElement() instanceof TypeElement declaringType)) {
                return null;
            }
            String methodName = exec.getSimpleName().toString();
            int paramCount = exec.getParameters().size();
            boolean isVarargs = exec.isVarArgs();
            if (mayHaveGeneratedOverloadAbove(path)
                    || hasUnresolvableMemberInHierarchy(declaringType, methodName, paramCount, isVarargs, true)) {
                return null;
            }
            List<String> params = erasedParams(exec);
            if (params == null) {
                return null;
            }
            String receiverBinary = null;
            Path receiverSource = null;
            List<String> receiverConstraints = List.of();
            if (qualifierMirror != null) {
                if (hasErrorOrBrokenHierarchy(qualifierMirror)
                        || hasUnresolvableMemberInMirror(qualifierMirror, methodName, paramCount, isVarargs)) {
                    return null;
                }
                ReceiverInfo receiver = extractReceiverInfo(qualifierMirror);
                if (receiver.hasBrokenHierarchy()
                        || isInheritedWithoutClassFile(upperBoundTypes(qualifierMirror), declaringType)) {
                    return null;
                }
                receiver = attributeToEnumIfInheritedByConstantBody(receiver, qualifierMirror, declaringType);
                receiverBinary = receiver.binaryName();
                receiverSource = receiver.sourceFile();
                receiverConstraints = receiver.constraints();
            }
            DeclarationInfo declInfo = inspectDeclaration(exec);
            String declaringBinary = elements.getBinaryName(declaringType).toString();
            Path declaringSource = declInfo.generatedStub()
                    ? sourceFileOfOwner(declaringType)
                    : sourceFileOfType(declaringType);
            return new ResolvedCall(
                    false,
                    declaringBinary,
                    declaringSource,
                    methodName,
                    params,
                    declInfo.generatedStub(),
                    declInfo.location(),
                    dispatchOf(exec, declaringType),
                    receiverBinary,
                    receiverSource,
                    receiverConstraints,
                    false,
                    false);
        }

        /**
         * 呼び出しか method reference が選んだメソッドより適した overload が、宣言元より上の型に生成され得るかを
         * 判定する。仮引数の無いメソッドは、上の型に同じ形が生成されても override するので疑わない。宣言元に
         * {@code .class} が無いときも疑わない。コンパイルしていないプロジェクトで、引数のある呼び出しが
         * すべて解決できなくなるためである。
         */
        private boolean mayHaveGeneratedOverloadAbove(TreePath site) {
            return trees.getElement(site) instanceof ExecutableElement method
                    && method.getKind() == ElementKind.METHOD
                    && !method.getParameters().isEmpty()
                    && method.getEnclosingElement() instanceof TypeElement declaringType
                    && hasRequiredClassFile(declaringType)
                    && !isStaticCallUnaffectedByInterfaces(site, method, declaringType)
                    && missingSupertypeCache.computeIfAbsent(declaringType, this::hasSupertypeWithoutAnyClassFile);
        }

        /**
         * 型名か {@code import static} で呼ぶ static メソッドで、上の interface に生成されるメンバーによって
         * 呼び出し先が変わらないかを判定する。interface の static メソッドは継承されないためである。書かれた型
         * とその superclass のどれかに {@code .class} が無いときは当てはまらない。そこに生成される static
         * メソッドが選ばれ得るためである。
         * {@code import static} は、囲むクラスのメンバーが同じ名前なら隠されるので、囲むクラスとその
         * supertype のどれかに {@code .class} が無いときも当てはまらない。
         */
        private boolean isStaticCallUnaffectedByInterfaces(
                TreePath site, ExecutableElement method, TypeElement declaringType) {
            if (!method.getModifiers().contains(Modifier.STATIC)) {
                return false;
            }
            List<TypeElement> written = writtenTypesOfStaticCall(site, method, declaringType);
            return !written.isEmpty()
                    && written.stream()
                            .noneMatch(type -> lacksAnyClassFile(type) || hasSuperclassWithoutAnyClassFile(type));
        }

        /**
         * 型名で呼ぶ形は書かれた型名の型を、{@code import static} は宣言元のメンバーを取り込める import の型を返す。
         * 名前を指定した import が当てはまるときはその型だけを、無いときは {@code *} の import の型を返す。
         * どちらでもない形は空にする。
         */
        private List<TypeElement> writtenTypesOfStaticCall(
                TreePath site, ExecutableElement method, TypeElement declaringType) {
            TreePath qualifier = null;
            if (site.getLeaf() instanceof MemberReferenceTree reference) {
                qualifier = new TreePath(site, reference.getQualifierExpression());
            } else if (site.getLeaf() instanceof MethodInvocationTree invocation) {
                if (invocation.getMethodSelect() instanceof MemberSelectTree select) {
                    qualifier = new TreePath(new TreePath(site, select), select.getExpression());
                } else if (!isMemberOfEnclosingType(site, declaringType) && !hasEnclosingWithoutAnyClassFile(site)) {
                    String name = method.getSimpleName().toString();
                    List<TypeElement> named = typesInheritingStatic(staticImportTypes(name), declaringType);
                    // 名前を指定した import は、* で取り込む同じ名前のメソッドを隠す。
                    return named.isEmpty() ? typesInheritingStatic(staticImportTypes("*"), declaringType) : named;
                }
            }
            return qualifier != null
                            && isTypeNameReceiver(qualifier)
                            && trees.getElement(qualifier) instanceof TypeElement type
                    ? List.of(type)
                    : List.of();
        }

        /** 宣言元と、宣言元の static メソッドを継承する型だけを残す。 */
        private List<TypeElement> typesInheritingStatic(List<TypeElement> candidates, TypeElement declaringType) {
            return candidates.stream()
                    .filter(type -> type.equals(declaringType)
                            || declaringType.getKind() != ElementKind.INTERFACE
                                    && types.isSubtype(
                                            types.erasure(type.asType()), types.erasure(declaringType.asType())))
                    .toList();
        }

        /** 囲んでいるクラスのどれかが、宣言元の static メソッドをメンバーに持つかを判定する。 */
        private boolean isMemberOfEnclosingType(TreePath usage, TypeElement declaringType) {
            for (TreePath p = usage.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree && trees.getElement(p) instanceof TypeElement te
                        && (te.equals(declaringType)
                                || declaringType.getKind() != ElementKind.INTERFACE
                                        && types.isSubtype(
                                                types.erasure(te.asType()),
                                                types.erasure(declaringType.asType())))) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasEnclosingWithoutAnyClassFile(TreePath usage) {
            for (TreePath p = usage.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree && trees.getElement(p) instanceof TypeElement te
                        && (lacksAnyClassFile(te) || hasSupertypeWithoutAnyClassFile(te))) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasSuperclassWithoutAnyClassFile(TypeElement start) {
            TypeMirror superclass = start.getSuperclass();
            while (superclass instanceof DeclaredType dt && dt.asElement() instanceof TypeElement type) {
                if (lacksAnyClassFile(type)) {
                    return true;
                }
                superclass = type.getSuperclass();
            }
            return false;
        }

        /** プロジェクトの出力にも依存の jar にも {@code .class} が無いかを判定する。 */
        private boolean lacksAnyClassFile(TypeElement type) {
            return lacksClassFile(type)
                    && !dependencyJarClassFiles.test(
                            elements.getBinaryName(type).toString().replace('.', '/') + ".class");
        }

        /**
         * {@code .class} が無いソースの型は、生成されるはずのメンバーが分からない。受け手の型と、その supertype の
         * うち宣言元の supertype でない型が当たると、選んだメンバーより適したものがあるかを判定できない。
         * 宣言元が {@code null} のときは、全ての supertype を調べる。
         */
        private boolean isInheritedWithoutClassFile(Collection<TypeElement> receivers, TypeElement declaringType) {
            Deque<TypeElement> pending = new ArrayDeque<>(receivers);
            Set<TypeElement> seen = new HashSet<>();
            while (!pending.isEmpty()) {
                TypeElement type = pending.pop();
                if (!seen.add(type)
                        || declaringType != null
                                && types.isSubtype(
                                        types.erasure(declaringType.asType()), types.erasure(type.asType()))) {
                    continue;
                }
                if (lacksClassFile(type)) {
                    return true;
                }
                for (TypeMirror supertype : types.directSupertypes(type.asType())) {
                    if (supertype instanceof DeclaredType dt && dt.asElement() instanceof TypeElement next) {
                        pending.push(next);
                    }
                }
            }
            return false;
        }

        /** 匿名クラスと enum の定数の本体には、member を生成する annotation を付けられないので除く。 */
        private boolean lacksClassFile(TypeElement type) {
            return lacksClassFileCache.computeIfAbsent(type, t -> t.getNestingKind() != NestingKind.ANONYMOUS
                    && sourceFileOfType(t) != null
                    && !stubber.hasProjectClassFile(elements.getBinaryName(t).toString().replace('.', '/')));
        }

        /**
         * 無修飾の名前は、名前が合うメンバーを持つ最も内側のクラスに解決する。選ばれたクラスより内側の
         * クラスに {@code .class} が無い型があると、生成されるメンバーがそれを隠すかを判定できない。
         */
        private boolean hasEnclosingWithoutClassFile(TreePath usage, ImplicitReceiver implicit) {
            for (TreePath p = usage.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree && trees.getElement(p) instanceof TypeElement te) {
                    if (implicit.foundEnclosing() && te.equals(implicit.receiverType())) {
                        return false;
                    }
                    if (isInheritedWithoutClassFile(List.of(te), null)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** 無修飾の static メソッドは、static import した型が持つ、javac には見えないメンバーにも隠され得る。 */
        private boolean isUntrustedThroughStaticImport(TypeElement declaringType, String methodName, int argCount) {
            return staticImportedTypes(methodName).stream().anyMatch(type ->
                    hasUnresolvableMemberInHierarchy(type, methodName, argCount, false, true)
                            || types.isSubtype(
                                            types.erasure(type.asType()), types.erasure(declaringType.asType()))
                                    && isInheritedWithoutClassFile(List.of(type), declaringType));
        }

        /** 名前を指定した static import と {@code *} の static import が指す型。 */
        private List<TypeElement> staticImportedTypes(String memberName) {
            List<TypeElement> result = new ArrayList<>(staticImportTypes(memberName));
            result.addAll(staticImportTypes("*"));
            return result;
        }

        /** 識別子が {@code identifier}（メンバー名か {@code *}）の static import が指す型。 */
        private List<TypeElement> staticImportTypes(String identifier) {
            List<TypeElement> result = new ArrayList<>();
            for (ImportTree imported : cu.getImports()) {
                if (imported.isStatic()
                        && imported.getQualifiedIdentifier() instanceof MemberSelectTree select
                        && select.getIdentifier().contentEquals(identifier)) {
                    TypeElement type = elements.getTypeElement(select.getExpression().toString());
                    if (type != null) {
                        result.add(type);
                    }
                }
            }
            return result;
        }

        /** 無修飾の field が、欠落した囲みクラス、書けない field、static import した型の書けない field に当たるかを判定する。 */
        private boolean isUntrustedUnqualifiedField(TreePath usage, TypeElement declaringType, String fieldName) {
            ImplicitReceiver implicit = walkToDeclaringClass(usage, declaringType);
            if (implicit.brokenEnclosingHierarchy()
                    || hasUnresolvableFieldInEnclosing(usage, declaringType, fieldName)) {
                return true;
            }
            if (isHideableByGeneratedField(usage, implicit, declaringType)) {
                return true;
            }
            if (implicit.foundEnclosing()) {
                return isInheritedWithoutClassFile(List.of(implicit.receiverType()), declaringType);
            }
            return staticImportedTypes(fieldName).stream().anyMatch(type ->
                    hasUnresolvableFieldInHierarchy(type, fieldName, new HashSet<>())
                            || types.isSubtype(
                                            types.erasure(type.asType()), types.erasure(declaringType.asType()))
                                    && isInheritedWithoutClassFile(List.of(type), declaringType));
        }

        /**
         * 外側のクラスの無修飾の field が、使用位置との間のクラスに生成される field に隠され得るかを判定する。
         * 外側のクラスか field を宣言した型に {@code .class} が無いときは疑わない。コンパイルしていない
         * プロジェクトで、内側のクラスから外側の field を使う呼び出しがすべて解決できなくなるためである。
         */
        private boolean isHideableByGeneratedField(
                TreePath usage, ImplicitReceiver implicit, TypeElement declaringType) {
            return implicit.foundEnclosing()
                    && hasRequiredClassFile(implicit.receiverType())
                    && hasRequiredClassFile(declaringType)
                    && hasEnclosingThatMayHideField(usage, implicit);
        }

        /**
         * 使用位置と {@code implicit} の間に、field を生成され得るクラスがあるかを判定する。囲んでいるクラスの
         * supertype は、依存の jar に {@code .class} があれば、生成されるメンバーは無いとみなす。
         */
        private boolean hasEnclosingThatMayHideField(TreePath usage, ImplicitReceiver implicit) {
            for (TreePath p = usage.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree && trees.getElement(p) instanceof TypeElement te) {
                    if (te.equals(implicit.receiverType())) {
                        return false;
                    }
                    if (lacksClassFile(te) || hasSupertypeWithoutAnyClassFile(te)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean hasSupertypeWithoutAnyClassFile(TypeElement start) {
            Deque<TypeElement> pending = new ArrayDeque<>(List.of(start));
            Set<TypeElement> seen = new HashSet<>();
            while (!pending.isEmpty()) {
                TypeElement type = pending.pop();
                if (!seen.add(type)) {
                    continue;
                }
                if (type != start && lacksAnyClassFile(type)) {
                    return true;
                }
                for (TypeMirror supertype : types.directSupertypes(type.asType())) {
                    if (supertype instanceof DeclaredType dt && dt.asElement() instanceof TypeElement next) {
                        pending.push(next);
                    }
                }
            }
            return false;
        }

        /** 匿名クラスは、囲んでいる名前のある型の {@code .class} で判定する。外部の型は常に満たす。 */
        private boolean hasRequiredClassFile(TypeElement type) {
            Element named = type;
            while (named instanceof TypeElement te && te.getNestingKind() == NestingKind.ANONYMOUS) {
                named = te.getEnclosingElement();
                while (named != null && !(named instanceof TypeElement)) {
                    named = named.getEnclosingElement();
                }
            }
            return !(named instanceof TypeElement te) || !lacksClassFile(te);
        }

        /**
         * 式の型が、生成される field に隠され得る field か、上の型に生成される overload があり得る呼び出しで
         * 決まるかを判定する。引数はたどらない。そのような式で型が決まった変数も当てはまる。
         * 長い連鎖で stack が足りなくなるので、再帰を使わずにたどる。
         */
        private boolean dependsOnHideableField(TreePath expression) {
            Deque<TreePath> pending = new ArrayDeque<>();
            pending.push(expression);
            while (!pending.isEmpty()) {
                TreePath path = pending.pop();
                Tree leaf = path.getLeaf();
                if (leaf instanceof IdentifierTree) {
                    if (isHideableFieldUse(path) || hideableVariables.contains(trees.getElement(path))) {
                        return true;
                    }
                } else if (leaf instanceof MemberSelectTree select) {
                    if (isHiddenByClassOnlyField(path)) {
                        return true;
                    }
                    pending.push(new TreePath(path, select.getExpression()));
                } else if (leaf instanceof ParenthesizedTree parenthesized) {
                    pending.push(new TreePath(path, parenthesized.getExpression()));
                } else if (leaf instanceof ArrayAccessTree access) {
                    pending.push(new TreePath(path, access.getExpression()));
                } else if (leaf instanceof MethodInvocationTree && mayHaveGeneratedOverloadAbove(path)) {
                    return true;
                } else if (leaf instanceof MethodInvocationTree invocation
                        && invocation.getMethodSelect() instanceof MemberSelectTree) {
                    pending.push(new TreePath(path, invocation.getMethodSelect()));
                } else if (leaf instanceof NewClassTree creation && creation.getEnclosingExpression() != null) {
                    pending.push(new TreePath(path, creation.getEnclosingExpression()));
                } else if (leaf instanceof ConditionalExpressionTree conditional) {
                    pending.push(new TreePath(path, conditional.getTrueExpression()));
                    pending.push(new TreePath(path, conditional.getFalseExpression()));
                } else if (leaf instanceof AssignmentTree assignment) {
                    pending.push(new TreePath(path, assignment.getVariable()));
                } else if (leaf instanceof SwitchExpressionTree switchExpression) {
                    for (CaseTree caseTree : switchExpression.getCases()) {
                        pushSwitchResults(new TreePath(path, caseTree), pending);
                    }
                }
            }
            return false;
        }

        /** switch 式の case が値にする式を積む。入れ子の switch 式、lambda、クラスの中の yield は含めない。 */
        private void pushSwitchResults(TreePath casePath, Deque<TreePath> pending) {
            CaseTree caseTree = (CaseTree) casePath.getLeaf();
            if (caseTree.getBody() instanceof ExpressionTree body) {
                pending.push(new TreePath(casePath, body));
                return;
            }
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitYield(YieldTree tree, Void unused) {
                    pending.push(new TreePath(getCurrentPath(), tree.getValue()));
                    return null;
                }

                @Override
                public Void visitSwitchExpression(SwitchExpressionTree tree, Void unused) {
                    return null;
                }

                @Override
                public Void visitLambdaExpression(LambdaExpressionTree tree, Void unused) {
                    return null;
                }

                @Override
                public Void visitClass(ClassTree tree, Void unused) {
                    return null;
                }
            }.scan(casePath, null);
        }

        private boolean isHideableFieldUse(TreePath identifier) {
            if (isHiddenByClassOnlyField(identifier)) {
                return true;
            }
            Element el = trees.getElement(identifier);
            Name name = ((IdentifierTree) identifier.getLeaf()).getName();
            return el != null
                    && (el.getKind() == ElementKind.FIELD || el.getKind() == ElementKind.ENUM_CONSTANT)
                    && !name.contentEquals("this")
                    && !name.contentEquals("super")
                    && el.getEnclosingElement() instanceof TypeElement declaringType
                    && isHideableByGeneratedField(
                            identifier, walkToDeclaringClass(identifier, declaringType), declaringType);
        }

        /**
         * field を使う式が、{@code .class} にだけある同じ名前の field に隠されるかを判定する。無修飾の名前は
         * 使用位置を囲むクラスから、修飾した名前は受け手の型から、javac が選んだ宣言元より下の型を調べる。
         * {@code import static} した field は対象にしない。
         */
        private boolean isHiddenByClassOnlyField(TreePath use) {
            if (classOnlyFieldsByOwner.isEmpty()) {
                return false;
            }
            Element el = trees.getElement(use);
            if (el == null
                    || el.getKind() != ElementKind.FIELD && el.getKind() != ElementKind.ENUM_CONSTANT
                    || !(el.getEnclosingElement() instanceof TypeElement declaringType)) {
                return false;
            }
            String name = el.getSimpleName().toString();
            String type = plainDescriptor(el.asType());
            if (use.getLeaf() instanceof MemberSelectTree select) {
                TypeMirror receiver = trees.getTypeMirror(new TreePath(use, select.getExpression()));
                return receiver != null && upperBoundTypes(receiver).stream()
                        .anyMatch(bound -> findClassOnlyField(bound, declaringType, name, type) == Lookup.HIDDEN);
            }
            if (!walkToDeclaringClass(use, declaringType).foundEnclosing()) {
                return false;
            }
            for (TreePath p = use.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree && trees.getElement(p) instanceof TypeElement te) {
                    Lookup found = findClassOnlyField(te, declaringType, name, type);
                    if (found != Lookup.NONE) {
                        return found == Lookup.HIDDEN;
                    }
                    if (types.isSubtype(types.erasure(te.asType()), types.erasure(declaringType.asType()))) {
                        return false;
                    }
                }
            }
            return false;
        }

        /** {@code .class} にだけある field を探した結果。{@code SAME_TYPE} は、同じ型の field が先に見つかる。 */
        private enum Lookup {
            HIDDEN, SAME_TYPE, NONE
        }

        /**
         * {@code start} から宣言元の手前までの型で、{@code .class} にだけある同じ名前の field を探す。javac と同じく、
         * 上の型の private の field に当たった道はそこで打ち切る。打ち切った後に別の道でも宣言元に着かず、
         * {@code start} が宣言元の下位型なら、宣言元の field は継承されないので隠される。
         */
        private Lookup findClassOnlyField(
                TypeElement start, TypeElement declaringType, String fieldName, String hiddenType) {
            Deque<TypeElement> pending = new ArrayDeque<>(List.of(start));
            Set<TypeElement> seen = new HashSet<>();
            Lookup result = Lookup.NONE;
            boolean cutByPrivate = false;
            boolean reachedDeclaring = false;
            while (!pending.isEmpty()) {
                TypeElement type = pending.pop();
                reachedDeclaring |= type.equals(declaringType);
                if (!seen.add(type)
                        || types.isSubtype(
                                types.erasure(declaringType.asType()), types.erasure(type.asType()))) {
                    continue;
                }
                GeneratedMemberStubber.ClassField field = classOnlyFieldsByOwner
                        .getOrDefault(elements.getBinaryName(type).toString(), Map.of())
                        .get(fieldName);
                if (field != null) {
                    if (field.isPrivate() && !type.equals(start)) {
                        cutByPrivate = true;
                    } else if (hiddenType == null || !hiddenType.equals(field.genericDescriptor())) {
                        return Lookup.HIDDEN;
                    } else {
                        result = Lookup.SAME_TYPE;
                    }
                    continue;
                }
                for (TypeMirror supertype : types.directSupertypes(type.asType())) {
                    if (supertype instanceof DeclaredType dt && dt.asElement() instanceof TypeElement next) {
                        pending.push(next);
                    }
                }
            }
            boolean inheritanceBlocked = result == Lookup.NONE
                    && cutByPrivate
                    && !reachedDeclaring
                    && types.isSubtype(types.erasure(start.asType()), types.erasure(declaringType.asType()));
            return inheritanceBlocked ? Lookup.HIDDEN : result;
        }

        /** 型引数も型変数も持たず raw でもない型の descriptor を返す。それ以外は {@code null}。 */
        private String plainDescriptor(TypeMirror type) {
            if (type.getKind().isPrimitive()) {
                return switch (type.getKind()) {
                    case BOOLEAN -> "Z";
                    case BYTE -> "B";
                    case CHAR -> "C";
                    case SHORT -> "S";
                    case INT -> "I";
                    case LONG -> "J";
                    case FLOAT -> "F";
                    default -> "D";
                };
            }
            if (type instanceof ArrayType array) {
                String component = plainDescriptor(array.getComponentType());
                return component == null ? null : "[" + component;
            }
            if (!(type instanceof DeclaredType declared) || !(declared.asElement() instanceof TypeElement element)) {
                return null;
            }
            for (Element e = element; e instanceof TypeElement te; e = te.getEnclosingElement()) {
                if (!te.getTypeParameters().isEmpty()) {
                    return null;
                }
                if (te.getModifiers().contains(Modifier.STATIC)) {
                    break;
                }
            }
            return "L" + elements.getBinaryName(element).toString().replace('.', '/') + ";";
        }

        /**
         * {@code Type.instanceMethod()} のような型名レシーバかを判定する。
         * {@code Type.this} と {@code Type.super} は式なので型名レシーバではない。
         */
        private boolean isTypeNameReceiver(TreePath receiverPath) {
            Tree leaf = receiverPath.getLeaf();
            if (leaf instanceof MemberSelectTree ms) {
                String name = ms.getIdentifier().toString();
                if ("this".equals(name) || "super".equals(name) || "class".equals(name)) {
                    return false;
                }
            }
            Element el = trees.getElement(receiverPath);
            return el instanceof TypeElement;
        }

        private record ImplicitReceiver(
                TypeElement receiverType, boolean foundEnclosing, boolean brokenEnclosingHierarchy) {
        }

        /**
         * 無修飾の名前参照 (メソッド呼び出し・field・入れ子の型) について、使用位置から宣言型
         * ({@code targetType}) までの全ての囲みクラス (該当する下位型が無ければ最外側まで全て) で
         * 継承階層の欠落を確認する共通走査。
         */
        private ImplicitReceiver walkEnclosingTo(
                TreePath usagePath, TypeElement targetType, boolean fallbackToTarget) {
            return walkEnclosingTo(usagePath, targetType, fallbackToTarget, false);
        }

        /**
         * {@code declaringType} が自分で宣言した field か入れ子の型を、使用位置から探す。
         * 宣言したクラス自身の継承元の欠落は調べない。自分の宣言は、欠けた継承元の同じ名前を隠すためである。
         * メソッドは欠けた継承元の overload を選び得るので、この走査を使わない。
         */
        private ImplicitReceiver walkToDeclaringClass(TreePath usagePath, TypeElement declaringType) {
            return walkEnclosingTo(usagePath, declaringType, true, true);
        }

        private ImplicitReceiver walkEnclosingTo(
                TreePath usagePath, TypeElement targetType, boolean fallbackToTarget, boolean declaredInTarget) {
            TypeMirror targetErased = types.erasure(targetType.asType());
            TypeElement firstEnclosing = null;
            for (TreePath p = usagePath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (declaredInTarget && te.equals(targetType)) {
                            return new ImplicitReceiver(te, true, false);
                        }
                        if (hasErrorInHierarchy(te)) {
                            return new ImplicitReceiver(null, false, true);
                        }
                        if (firstEnclosing == null) {
                            firstEnclosing = te;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), targetErased)) {
                            return new ImplicitReceiver(te, true, false);
                        }
                    }
                }
            }
            return new ImplicitReceiver(fallbackToTarget ? targetType : firstEnclosing, false, false);
        }

        private record ReceiverInfo(
                String binaryName,
                Path sourceFile,
                List<String> constraints,
                boolean hasBrokenHierarchy) {
        }

        private ReceiverInfo extractReceiverInfo(TypeMirror mirror) {
            List<String> constraints = upperBoundTypes(mirror).stream()
                    .map(type -> elements.getBinaryName(type).toString())
                    .toList();
            TypeMirror erased = types.erasure(mirror);
            if (erased instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                return new ReceiverInfo(elements.getBinaryName(te).toString(), sourceFileOfType(te),
                        constraints, hasErrorInHierarchy(te));
            }
            return new ReceiverInfo(null, null, constraints, false);
        }

        private ReceiverInfo receiverOf(TypeElement type) {
            String binaryName = elements.getBinaryName(type).toString();
            return new ReceiverInfo(binaryName, sourceFileOfType(type), List.of(binaryName), false);
        }

        /**
         * 受け手が enum の定数の本体で、呼び出す member の宣言が本体に無いときは、帰属型を決める受け手を
         * enum にする。実装の候補を絞る制約は、定数の本体のまま残す。それ以外は受け手をそのまま返す。
         */
        private ReceiverInfo attributeToEnumIfInheritedByConstantBody(
                ReceiverInfo receiver, TypeMirror mirror, TypeElement declaringType) {
            if (!(mirror instanceof DeclaredType declared
                    && declared.asElement() instanceof TypeElement body
                    && body.getNestingKind() == NestingKind.ANONYMOUS
                    && !body.equals(declaringType)
                    && body.getSuperclass() instanceof DeclaredType superType
                    && superType.asElement() instanceof TypeElement enumType
                    && enumType.getKind() == ElementKind.ENUM)) {
                return receiver;
            }
            return new ReceiverInfo(
                    elements.getBinaryName(enumType).toString(),
                    sourceFileOfType(enumType),
                    receiver.constraints(),
                    false);
        }

        /** 型変数と交差型は erasure が最初の上限だけを残すので、全ての上限をたどる。 */
        private Set<TypeElement> upperBoundTypes(TypeMirror mirror) {
            Set<TypeElement> out = new LinkedHashSet<>();
            collectUpperBoundTypes(mirror, out, new HashSet<>());
            return out;
        }

        private void collectUpperBoundTypes(TypeMirror mirror, Set<TypeElement> out, Set<TypeVariable> visiting) {
            if (mirror instanceof TypeVariable tv) {
                if (!visiting.add(tv)) {
                    return;
                }
                collectUpperBoundTypes(tv.getUpperBound(), out, visiting);
                visiting.remove(tv);
                return;
            }
            if (mirror instanceof IntersectionType intersection) {
                for (TypeMirror bound : intersection.getBounds()) {
                    collectUpperBoundTypes(bound, out, visiting);
                }
                return;
            }
            if (mirror instanceof WildcardType wildcard && wildcard.getExtendsBound() != null) {
                collectUpperBoundTypes(wildcard.getExtendsBound(), out, visiting);
                return;
            }
            TypeMirror erased = types.erasure(mirror);
            if (erased instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te) {
                out.add(te);
            }
        }

        private record DeclarationInfo(boolean generatedStub, DeclarationLocation location) {
        }

        /** 同じ宣言を呼び出しごとに調べるので、結果を残す。{@code trees.getPath} はファイルの木を探すので遅い。 */
        private DeclarationInfo inspectDeclaration(ExecutableElement exec) {
            return declarationInfos.computeIfAbsent(exec, this::readDeclaration);
        }

        private DeclarationInfo readDeclaration(ExecutableElement exec) {
            TreePath declPath = trees.getPath(exec);
            if (declPath == null) {
                return new DeclarationInfo(false, null);
            }
            CompilationUnitTree declCu = declPath.getCompilationUnit();
            Tree declLeaf = declPath.getLeaf();
            long declStart = positions.getStartPosition(declCu, declLeaf);
            if (declStart == Diagnostic.NOPOS || declStart < 0) {
                return new DeclarationInfo(false, null);
            }
            Path declRealPath = normalizeReal(Path.of(declCu.getSourceFile().toUri()));
            GeneratedMemberStubber.StubbedSource declStubbed = stubbedByPath.get(declRealPath);
            if (declStubbed == null) {
                return new DeclarationInfo(false, null);
            }
            if (declStubbed.isInsertedOffset(declStart)) {
                return new DeclarationInfo(true, null);
            }
            if (!(declLeaf instanceof MethodTree)) {
                return new DeclarationInfo(false, null);
            }
            Path declPathInScope = analysisPath(declRealPath, analysisPathsByReal);
            if (!declPathInScope.startsWith(workspaceRoot)) {
                return new DeclarationInfo(false, null);
            }
            SourceLineMap.Position pos = declStubbed.originalPosition(declStart);
            String declRel = RelativePaths.toRecordPath(workspaceRoot.relativize(declPathInScope).toString());
            return new DeclarationInfo(false, new DeclarationLocation(declRel, pos.line(), pos.column()));
        }

        /**
         * 型宣言が実ソース (注入スタブではない) にある場合、そのファイルの解析対象としての path を返す。
         * 生成されたネストクラス (Lombok の Builder 等) や外部 jar / JDK の型には {@code null} を返す。
         */
        private Path sourceFileOfType(TypeElement typeElement) {
            TreePath typePath = trees.getPath(typeElement);
            if (typePath == null) {
                return null;
            }
            CompilationUnitTree typeCu = typePath.getCompilationUnit();
            long typeStart = positions.getStartPosition(typeCu, typePath.getLeaf());
            Path typeRealPath = normalizeReal(Path.of(typeCu.getSourceFile().toUri()));
            GeneratedMemberStubber.StubbedSource typeStubbed = stubbedByPath.get(typeRealPath);
            if (typeStubbed != null && typeStart >= 0 && typeStubbed.isInsertedOffset(typeStart)) {
                return null;
            }
            return analysisPath(typeRealPath, analysisPathsByReal);
        }

        /** {@code owner} とそれを囲む型を内側からたどり、最初に実ソースにある型のファイルを返す。 */
        private Path sourceFileOfOwner(TypeElement owner) {
            for (Element element = owner; element instanceof TypeElement type; element = type.getEnclosingElement()) {
                Path file = sourceFileOfType(type);
                if (file != null) {
                    return file;
                }
            }
            return null;
        }

        /** javac が {@code call} の呼び出し先に選んだ {@code exec} を、解決の結果にしてよいかを返す。 */
        private boolean isAdoptable(TreePath call, ExecutableElement exec) {
            return isWellTyped(exec) && !sourceOverloadAcceptance.mayAccept(call, exec);
        }

        private boolean isWellTyped(ExecutableElement exec) {
            if (exec.asType() == null || hasErrorOrBrokenHierarchy(exec.asType())) {
                return false;
            }
            Element enclosing = exec.getEnclosingElement();
            if (!(enclosing instanceof TypeElement te)
                    || te.asType() == null
                    || hasErrorOrBrokenHierarchy(te.asType())) {
                return false;
            }
            // 推移的な継承先クラスが classpath から欠けている型や不完全スタブ型は採用しない。
            return !hasErrorInHierarchy(te);
        }

        /** 式の木の 1 つの node が、欠けた型、信用しない変数、書けない field に当たるかを判定する。 */
        private boolean isUntrustedNode(TreePath current) {
            Tree leaf = current.getLeaf();
            if (hasErrorOrBrokenHierarchy(trees.getTypeMirror(current))) {
                return true;
            }
            if (leaf instanceof IdentifierTree id) {
                String name = id.getName().toString();
                if ("this".equals(name) || "super".equals(name) || isDirectMethodInvocationSelect(current)) {
                    return false;
                }
                Element el = trees.getElement(current);
                if (el == null) {
                    return false;
                }
                if (untrustedVariables.contains(el)) {
                    return true;
                }
                ElementKind kind = el.getKind();
                if (kind == ElementKind.ENUM_CONSTANT && isCaseLabel(current)) {
                    // case ラベルの定数は switch の対象の型から決まり、同じ名前の field には隠されない。
                    return false;
                }
                if (kind == ElementKind.FIELD || kind == ElementKind.ENUM_CONSTANT) {
                    return isHiddenByClassOnlyField(current)
                            || el.getEnclosingElement() instanceof TypeElement declaringType
                                    && isUntrustedUnqualifiedField(current, declaringType, name);
                }
                if (el instanceof TypeElement targetType) {
                    ImplicitReceiver owner = targetType.getEnclosingElement() instanceof TypeElement ownerType
                            ? walkToDeclaringClass(current, ownerType)
                            : walkEnclosingTo(current, targetType, true);
                    return owner.brokenEnclosingHierarchy();
                }
                return false;
            }
            if (leaf instanceof MemberSelectTree ms) {
                Element el = trees.getElement(current);
                if (el != null && (el.getKind() == ElementKind.FIELD || el.getKind() == ElementKind.ENUM_CONSTANT)) {
                    TypeMirror recvMirror = trees.getTypeMirror(new TreePath(current, ms.getExpression()));
                    return hasUnresolvableFieldInMirror(recvMirror, ms.getIdentifier().toString())
                            || isHiddenByClassOnlyField(current)
                            || recvMirror != null
                                    && el.getEnclosingElement() instanceof TypeElement declaringType
                                    && isInheritedWithoutClassFile(upperBoundTypes(recvMirror), declaringType);
                }
            }
            return false;
        }

        private static boolean isCaseLabel(TreePath idPath) {
            TreePath parent = idPath.getParentPath();
            return parent != null && parent.getLeaf() instanceof ConstantCaseLabelTree;
        }

        private static boolean isDirectMethodInvocationSelect(TreePath idPath) {
            TreePath parent = idPath.getParentPath();
            return parent != null
                    && parent.getLeaf() instanceof MethodInvocationTree mit
                    && mit.getMethodSelect() == idPath.getLeaf();
        }

        private boolean hasUnresolvableMemberInMirror(
                TypeMirror mirror, String memberName, int argCount, boolean callIsVarargs) {
            if (unresolvableMembersByOwner.isEmpty() || mirror == null) {
                return false;
            }
            return upperBoundTypes(mirror).stream().anyMatch(
                    type -> hasUnresolvableMemberInHierarchy(type, memberName, argCount, callIsVarargs, true));
        }

        private boolean hasUnresolvableMemberInEnclosing(
                TreePath callPath, TypeElement declaringType, String memberName, int argCount) {
            if (unresolvableMembersByOwner.isEmpty()) {
                return false;
            }
            TypeMirror declaringErased = types.erasure(declaringType.asType());
            for (TreePath p = callPath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (hasUnresolvableMemberInHierarchy(te, memberName, argCount, false, true)) {
                            return true;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), declaringErased)) {
                            return false;
                        }
                    }
                }
            }
            return false;
        }

        private boolean hasUnresolvableMemberInHierarchy(
                TypeElement typeElement,
                String memberName,
                int argCount,
                boolean callIsVarargs,
                boolean includeSupertypes) {
            if (unresolvableMembersByOwner.isEmpty()) {
                return false;
            }
            return hasUnresolvableMemberInHierarchy(
                    typeElement, memberName, argCount, callIsVarargs, includeSupertypes, new HashSet<>());
        }

        private boolean hasUnresolvableMemberInHierarchy(
                TypeElement typeElement,
                String memberName,
                int argCount,
                boolean callIsVarargs,
                boolean includeSupertypes,
                Set<TypeElement> visiting) {
            if (!visiting.add(typeElement)) {
                return false;
            }
            String binaryName = elements.getBinaryName(typeElement).toString();
            List<GeneratedMemberStubber.UnresolvableMember> members = unresolvableMembersByOwner.get(binaryName);
            if (members != null) {
                for (GeneratedMemberStubber.UnresolvableMember m : members) {
                    if (m.memberName().equals(memberName) && m.matchesCall(argCount, callIsVarargs)) {
                        return true;
                    }
                }
            }
            if (!includeSupertypes) {
                return false;
            }
            TypeMirror superMirror = typeElement.getSuperclass();
            if (superMirror instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superTe
                    && hasUnresolvableMemberInHierarchy(
                            superTe, memberName, argCount, callIsVarargs, true, visiting)) {
                return true;
            }
            for (TypeMirror iface : typeElement.getInterfaces()) {
                if (iface instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ifaceTe
                        && hasUnresolvableMemberInHierarchy(
                                ifaceTe, memberName, argCount, callIsVarargs, true, visiting)) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasUnresolvableFieldInEnclosing(
                TreePath usagePath, TypeElement declaringType, String fieldName) {
            if (unresolvableFieldsByOwner.isEmpty()) {
                return false;
            }
            TypeMirror declaringErased = types.erasure(declaringType.asType());
            for (TreePath p = usagePath.getParentPath(); p != null; p = p.getParentPath()) {
                if (p.getLeaf() instanceof ClassTree) {
                    Element el = trees.getElement(p);
                    if (el instanceof TypeElement te) {
                        if (hasUnresolvableFieldInHierarchy(te, fieldName, new HashSet<>())) {
                            return true;
                        }
                        if (types.isSubtype(types.erasure(te.asType()), declaringErased)) {
                            return false;
                        }
                    }
                }
            }
            return hasUnresolvableFieldInHierarchy(declaringType, fieldName, new HashSet<>());
        }

        private boolean hasUnresolvableFieldInMirror(TypeMirror mirror, String fieldName) {
            if (unresolvableFieldsByOwner.isEmpty() || mirror == null) {
                return false;
            }
            return upperBoundTypes(mirror).stream()
                    .anyMatch(type -> hasUnresolvableFieldInHierarchy(type, fieldName, new HashSet<>()));
        }

        private boolean hasUnresolvableFieldInHierarchy(
                TypeElement typeElement, String fieldName, Set<TypeElement> visiting) {
            if (!visiting.add(typeElement)) {
                return false;
            }
            String binaryName = elements.getBinaryName(typeElement).toString();
            Set<String> fields = unresolvableFieldsByOwner.get(binaryName);
            if (fields != null && fields.contains(fieldName)) {
                return true;
            }
            TypeMirror superMirror = typeElement.getSuperclass();
            if (superMirror instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superTe
                    && hasUnresolvableFieldInHierarchy(superTe, fieldName, visiting)) {
                return true;
            }
            for (TypeMirror iface : typeElement.getInterfaces()) {
                if (iface instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ifaceTe
                        && hasUnresolvableFieldInHierarchy(ifaceTe, fieldName, visiting)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@code mirror} 自身または内部に含まれる型 (配列要素・型引数・ワイルドカード境界・型変数境界・
         * 交差型・囲み型・実行可能型の引数/戻り値) に {@link TypeKind#ERROR}、継承元欠落、
         * または不完全スタブ型が含まれるかを再帰的に調べる。
         */
        private boolean hasErrorOrBrokenHierarchy(TypeMirror mirror) {
            return mirror != null && hasErrorOrBrokenHierarchy(mirror, new HashSet<>(), new HashSet<>());
        }

        private boolean hasErrorOrBrokenHierarchy(
                TypeMirror mirror, Set<TypeMirror> visitingMirrors, Set<Element> visitingTypeVars) {
            if (mirror == null || !visitingMirrors.add(mirror)) {
                return false;
            }
            if (mirror.getKind() == TypeKind.ERROR) {
                return true;
            }
            if (mirror instanceof DeclaredType declared) {
                if (declared.asElement() instanceof TypeElement te && hasErrorInHierarchy(te)) {
                    return true;
                }
                TypeMirror enclosing = declared.getEnclosingType();
                if (enclosing != null && enclosing.getKind() != TypeKind.NONE
                        && hasErrorOrBrokenHierarchy(enclosing, visitingMirrors, visitingTypeVars)) {
                    return true;
                }
                for (TypeMirror arg : declared.getTypeArguments()) {
                    if (hasErrorOrBrokenHierarchy(arg, visitingMirrors, visitingTypeVars)) {
                        return true;
                    }
                }
                return false;
            }
            if (mirror instanceof ArrayType array) {
                return hasErrorOrBrokenHierarchy(array.getComponentType(), visitingMirrors, visitingTypeVars);
            }
            if (mirror instanceof WildcardType wildcard) {
                return hasErrorOrBrokenHierarchy(wildcard.getExtendsBound(), visitingMirrors, visitingTypeVars)
                        || hasErrorOrBrokenHierarchy(wildcard.getSuperBound(), visitingMirrors, visitingTypeVars);
            }
            if (mirror instanceof TypeVariable tv) {
                Element tvEl = tv.asElement();
                if (tvEl != null && !visitingTypeVars.add(tvEl)) {
                    return false;
                }
                try {
                    return hasErrorOrBrokenHierarchy(tv.getUpperBound(), visitingMirrors, visitingTypeVars)
                            || hasErrorOrBrokenHierarchy(tv.getLowerBound(), visitingMirrors, visitingTypeVars);
                } finally {
                    if (tvEl != null) {
                        visitingTypeVars.remove(tvEl);
                    }
                }
            }
            if (mirror instanceof IntersectionType intersection) {
                for (TypeMirror bound : intersection.getBounds()) {
                    if (hasErrorOrBrokenHierarchy(bound, visitingMirrors, visitingTypeVars)) {
                        return true;
                    }
                }
                return false;
            }
            if (mirror instanceof ExecutableType execType) {
                if (hasErrorOrBrokenHierarchy(execType.getReturnType(), visitingMirrors, visitingTypeVars)) {
                    return true;
                }
                for (TypeMirror param : execType.getParameterTypes()) {
                    if (hasErrorOrBrokenHierarchy(param, visitingMirrors, visitingTypeVars)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean hasErrorInHierarchy(TypeElement typeElement) {
            Boolean cached = brokenHierarchyCache.get(typeElement);
            if (cached != null) {
                return cached;
            }
            boolean broken = hasErrorInHierarchy(typeElement, new HashSet<>());
            brokenHierarchyCache.put(typeElement, broken);
            return broken;
        }

        private boolean hasErrorInHierarchy(TypeElement typeElement, Set<TypeElement> visiting) {
            if (!visiting.add(typeElement)) {
                return false;
            }
            TypeMirror superMirror = typeElement.getSuperclass();
            if (superMirror != null && superMirror.getKind() != TypeKind.NONE) {
                if (superMirror.getKind() == TypeKind.ERROR) {
                    return true;
                }
                if (superMirror instanceof DeclaredType dt && dt.asElement() instanceof TypeElement superTe
                        && hasErrorInHierarchy(superTe, visiting)) {
                    return true;
                }
            }
            for (TypeMirror iface : typeElement.getInterfaces()) {
                if (iface.getKind() == TypeKind.ERROR) {
                    return true;
                }
                if (iface instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ifaceTe
                        && hasErrorInHierarchy(ifaceTe, visiting)) {
                    return true;
                }
            }
            return false;
        }

        private List<String> erasedParams(ExecutableElement exec) {
            List<String> result = new ArrayList<>(exec.getParameters().size());
            for (VariableElement param : exec.getParameters()) {
                TypeMirror paramType = param.asType();
                if (paramType == null || paramType.getKind() == TypeKind.ERROR) {
                    return null;
                }
                String erased = formatErased(types.erasure(paramType));
                if (erased == null) {
                    return null;
                }
                result.add(erased);
            }
            return List.copyOf(result);
        }

        private String formatErased(TypeMirror mirror) {
            if (mirror.getKind() == TypeKind.ERROR) {
                return null;
            }
            if (mirror instanceof ArrayType array) {
                String component = formatErased(array.getComponentType());
                return component == null ? null : component + "[]";
            }
            if (mirror instanceof DeclaredType declared && declared.asElement() instanceof TypeElement te) {
                return elements.getBinaryName(te).toString();
            }
            if (mirror.getKind().isPrimitive()) {
                return mirror.getKind().name().toLowerCase();
            }
            if (mirror.getKind() == TypeKind.VOID) {
                return "void";
            }
            return null;
        }

        private static String dispatchOf(ExecutableElement exec, TypeElement declaringType) {
            if (exec.getModifiers().contains(Modifier.STATIC)) {
                return "static";
            }
            if (declaringType.getKind() == ElementKind.INTERFACE) {
                return "interface";
            }
            if (exec.getModifiers().contains(Modifier.ABSTRACT)) {
                return "abstract";
            }
            return "virtual";
        }

        /**
         * {@code CallableInvocationEdgeEmitter.isFunctionalInterfaceSam} と同じ規則で
         * 呼び出し先が functional interface の SAM かを判定する。
         */
        private boolean isFunctionalInterfaceSam(ExecutableElement exec, TypeElement declaringType) {
            if (declaringType.getKind() != ElementKind.INTERFACE
                    || !exec.getModifiers().contains(Modifier.ABSTRACT)
                    || redeclaresObjectMethod(exec)) {
                return false;
            }
            long abstractCount = declaringType.getEnclosedElements().stream()
                    .filter(ExecutableElement.class::isInstance)
                    .map(ExecutableElement.class::cast)
                    .filter(m -> m.getKind() == ElementKind.METHOD)
                    .filter(m -> m.getModifiers().contains(Modifier.ABSTRACT))
                    .filter(m -> !redeclaresObjectMethod(m))
                    .count();
            return abstractCount == 1;
        }

        private boolean redeclaresObjectMethod(ExecutableElement exec) {
            String name = exec.getSimpleName().toString();
            return switch (name) {
                case "hashCode", "toString" -> exec.getParameters().isEmpty();
                case "equals" -> {
                    if (exec.getParameters().size() != 1) {
                        yield false;
                    }
                    String paramType = formatErased(types.erasure(exec.getParameters().get(0).asType()));
                    yield "java.lang.Object".equals(paramType);
                }
                default -> false;
            };
        }
    }
}
