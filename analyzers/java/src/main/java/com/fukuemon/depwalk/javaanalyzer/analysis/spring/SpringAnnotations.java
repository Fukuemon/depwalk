package com.fukuemon.depwalk.javaanalyzer.analysis.spring;

import com.fukuemon.depwalk.javaanalyzer.analysis.completeness.ResolutionFailures;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Spring を classpath に追加せず、annotation の FQN と文字列属性だけを読む。 */
final class SpringAnnotations {

    static final String AUTOWIRED = "org.springframework.beans.factory.annotation.Autowired";
    static final String BEAN = "org.springframework.context.annotation.Bean";
    static final String CONFIGURATION = "org.springframework.context.annotation.Configuration";
    static final String MAPPER = "org.apache.ibatis.annotations.Mapper";
    static final String PRIMARY = "org.springframework.context.annotation.Primary";
    static final String PROFILE = "org.springframework.context.annotation.Profile";
    static final String QUALIFIER = "org.springframework.beans.factory.annotation.Qualifier";
    static final String SPRING_CONDITIONAL = "org.springframework.context.annotation.Conditional";

    static final Set<String> STEREOTYPES = Set.of(
            "org.springframework.stereotype.Component",
            "org.springframework.stereotype.Service",
            "org.springframework.stereotype.Repository",
            "org.springframework.stereotype.Controller",
            "org.springframework.web.bind.annotation.RestController",
            CONFIGURATION);

    /**
     * framework が直接起動しうる method に付く entry point アノテーションの FQN。
     * 標識の意味と合成アノテーションの検出は {@link EntryPointIndex} が持ち、FQN の一覧はこの集合だけに置く。
     */
    static final Set<String> ENTRY_POINT_ANNOTATIONS = Set.of(
            "org.springframework.scheduling.annotation.Scheduled",
            "javax.annotation.PostConstruct",
            "jakarta.annotation.PostConstruct",
            "javax.annotation.PreDestroy",
            "jakarta.annotation.PreDestroy",
            "org.springframework.context.event.EventListener",
            "org.springframework.transaction.event.TransactionalEventListener",
            "org.springframework.web.bind.annotation.RequestMapping",
            "org.springframework.web.bind.annotation.GetMapping",
            "org.springframework.web.bind.annotation.PostMapping",
            "org.springframework.web.bind.annotation.PutMapping",
            "org.springframework.web.bind.annotation.DeleteMapping",
            "org.springframework.web.bind.annotation.PatchMapping",
            "org.springframework.web.bind.annotation.ExceptionHandler",
            "org.springframework.web.bind.annotation.ModelAttribute");

    private SpringAnnotations() {
    }

    static boolean has(NodeWithAnnotations<?> node, String fqn) {
        return find(node, fqn) != null;
    }

    static AnnotationExpr find(NodeWithAnnotations<?> node, String fqn) {
        return node.getAnnotations().stream()
                .filter(annotation -> fqn.equals(fqn(annotation)))
                .findFirst()
                .orElse(null);
    }

    static AnnotationExpr findAny(NodeWithAnnotations<?> node, Set<String> fqns) {
        return node.getAnnotations().stream()
                .filter(annotation -> fqns.contains(fqn(annotation)))
                .findFirst()
                .orElse(null);
    }

    static String qualifier(NodeWithAnnotations<?> node) {
        AnnotationExpr qualifier = find(node, QUALIFIER);
        if (qualifier == null) {
            return null;
        }
        List<String> values = stringValues(qualifier, "value");
        return values.isEmpty() ? null : values.get(0);
    }

    static List<String> conditionTypes(NodeWithAnnotations<?> node) {
        Set<String> conditions = new LinkedHashSet<>();
        for (AnnotationExpr annotation : node.getAnnotations()) {
            String fqn = fqn(annotation);
            if (PROFILE.equals(fqn)
                    || SPRING_CONDITIONAL.equals(fqn)
                    || (fqn != null && fqn.startsWith("org.springframework.boot.autoconfigure.condition.Conditional"))) {
                conditions.add(fqn);
            }
        }
        return conditions.stream().sorted().toList();
    }

    static List<String> stringValues(AnnotationExpr annotation, String... attributeNames) {
        List<String> values = new ArrayList<>();
        for (Expression expression : attributeExpressions(annotation, attributeNames)) {
            addStrings(expression, values);
        }
        return values.stream().filter(value -> !value.isEmpty()).distinct().toList();
    }

    /**
     * 指定属性が明示されていて、かつ空文字列であると証明できない値を持つかを返す。
     *
     * <p>定数参照 ({@code Conditions.ACTIVE}) や連結 ({@code PREFIX + "x"}) は、
     * この解析器が値を読まないため {@link #stringValues} では空に見える。空と扱うと
     * 「属性なし」と区別が付かず、実行時条件を無条件と誤って断定する。値を確定できない
     * 式は「値あり」に倒し、空文字列リテラルが明示された場合だけ値なしとする
     * (Spring の既定値と同じ意味になるため)。
     */
    static boolean hasNonEmptyAttribute(AnnotationExpr annotation, String... attributeNames) {
        for (Expression expression : attributeExpressions(annotation, attributeNames)) {
            if (!isProvablyEmpty(expression)) {
                return true;
            }
        }
        return false;
    }

    private static List<Expression> attributeExpressions(AnnotationExpr annotation, String... attributeNames) {
        List<Expression> expressions = new ArrayList<>();
        if (annotation.isSingleMemberAnnotationExpr()) {
            for (String attributeName : attributeNames) {
                if ("value".equals(attributeName)) {
                    expressions.add(annotation.asSingleMemberAnnotationExpr().getMemberValue());
                    break;
                }
            }
        } else if (annotation.isNormalAnnotationExpr()) {
            for (String attributeName : attributeNames) {
                annotation.asNormalAnnotationExpr().getPairs().stream()
                        .filter(pair -> attributeName.equals(pair.getNameAsString()))
                        .map(pair -> pair.getValue())
                        .forEach(expressions::add);
            }
        }
        return expressions;
    }

    private static boolean isProvablyEmpty(Expression expression) {
        if (expression instanceof StringLiteralExpr stringLiteral) {
            return stringLiteral.asString().isEmpty();
        }
        if (expression instanceof ArrayInitializerExpr array) {
            return array.getValues().stream().allMatch(SpringAnnotations::isProvablyEmpty);
        }
        return false;
    }

    static String fqn(AnnotationExpr annotation) {
        try {
            return annotation.resolve().getQualifiedName();
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            ResolutionFailures.rethrowIfUnisolableStackOverflow(ignored);
            String writtenName = annotation.getNameAsString();
            if (writtenName.contains(".")) {
                return writtenName;
            }
            return annotation.findCompilationUnit()
                    .flatMap(cu -> importedFqn(cu.getImports(), writtenName))
                    .orElse(null);
        }
    }

    /**
     * 型解決できないannotation名を、明示importまたは対応対象packageのwildcard importから復元する。
     * wildcard importは任意のpackage名を推測せず、この解析器が意味を理解するSpring・MyBatis
     * annotationだけを候補にする。候補なしまたは複数候補が残る場合は、誤認を避けて空を返す。
     */
    private static Optional<String> importedFqn(
            List<ImportDeclaration> imports,
            String simpleName) {
        Set<String> candidates = new LinkedHashSet<>();
        for (ImportDeclaration importDeclaration : imports) {
            if (importDeclaration.isStatic()) {
                continue;
            }
            if (importDeclaration.isAsterisk()) {
                String candidate = importDeclaration.getNameAsString() + "." + simpleName;
                if (isSupportedAnnotation(candidate)) {
                    candidates.add(candidate);
                }
            } else if (importDeclaration.getName().getIdentifier().equals(simpleName)) {
                candidates.add(importDeclaration.getNameAsString());
            }
        }
        return candidates.size() == 1
                ? Optional.of(candidates.iterator().next())
                : Optional.empty();
    }

    private static boolean isSupportedAnnotation(String fqn) {
        return AUTOWIRED.equals(fqn)
                || BEAN.equals(fqn)
                || CONFIGURATION.equals(fqn)
                || MAPPER.equals(fqn)
                || PRIMARY.equals(fqn)
                || PROFILE.equals(fqn)
                || QUALIFIER.equals(fqn)
                || SPRING_CONDITIONAL.equals(fqn)
                || STEREOTYPES.contains(fqn)
                || ENTRY_POINT_ANNOTATIONS.contains(fqn)
                || fqn.startsWith("org.springframework.boot.autoconfigure.condition.Conditional");
    }

    private static void addStrings(Expression expression, List<String> values) {
        if (expression instanceof StringLiteralExpr stringLiteral) {
            values.add(stringLiteral.asString());
            return;
        }
        if (expression instanceof ArrayInitializerExpr array) {
            for (Expression value : array.getValues()) {
                addStrings(value, values);
            }
        }
    }
}
