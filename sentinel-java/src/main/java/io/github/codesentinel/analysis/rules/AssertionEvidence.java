package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 保留 JUnit 测试中的直接观测点，不将断言数量解释为测试覆盖率。 */
public final class AssertionEvidence {
    private static final String ASSERTIONS = "org.junit.jupiter.api.Assertions";
    private static final Set<String> TESTS = Set.of("org.junit.jupiter.api.Test", "org.junit.jupiter.params.ParameterizedTest");

    private AssertionEvidence() {}

    public static void collect(SourceUnit file, MethodDeclaration method, String caller, List<CodeEvidence> out) {
        var tree = file.tree();
        if (caller == null || method.getBody().isEmpty() || method.getAnnotations().stream().noneMatch(a ->
                TESTS.stream().anyMatch(type -> imported(tree, a.getNameAsString(), type)))) return;
        for (var statement : method.getBody().get().getStatements()) {
            if (!(statement instanceof ExpressionStmt expr)
                    || !(expr.getExpression() instanceof MethodCallExpr assertion)
                    || !assertion.getNameAsString().equals("assertEquals") || assertion.getArguments().size() != 2
                    || !junit(tree, assertion)
                    || !(assertion.getArgument(1) instanceof MethodCallExpr read)
                    || !read.getArguments().isEmpty() || read.getScope().filter(s -> s.isNameExpr()).isEmpty()) continue;
            out.add(file.evidence(assertion, Kind.TEST_ASSERTION, null, caller, Reason.DYNAMIC,
                    "直接等值断言，第二个参数读取对象状态。按语句顺序核对同一对象的操作、初值来源和期望值。"
                    + "约定初值固定且终值已覆盖增量时，无须重复断言初值。不能据此推断其他结果也已验证。"));
        }
    }

    private static boolean junit(CompilationUnit tree, MethodCallExpr assertion) {
        if (assertion.getScope().isPresent()) {
            return imported(tree, assertion.getScope().get().toString(), ASSERTIONS);
        }
        if (tree.findFirst(MethodDeclaration.class, m -> m.getNameAsString().equals("assertEquals")).isPresent())
            return false;
        return tree.getImports().stream().anyMatch(i -> i.isStatic()
                && i.getNameAsString().equals(i.isAsterisk() ? ASSERTIONS : ASSERTIONS + ".assertEquals"));
    }

    private static boolean imported(CompilationUnit tree, String name, String type) {
        if (name.equals(type)) return true;
        int dot = type.lastIndexOf('.');
        if (!name.equals(type.substring(dot + 1))) return false;
        var direct = tree.getImports().stream().filter(i -> !i.isStatic() && !i.isAsterisk()
                && i.getName().getIdentifier().equals(name)).findFirst();
        return direct.map(i -> i.getNameAsString().equals(type)).orElseGet(() -> tree.getImports().stream()
                .anyMatch(i -> !i.isStatic() && i.isAsterisk() && i.getNameAsString().equals(type.substring(0, dot))));
    }
}
