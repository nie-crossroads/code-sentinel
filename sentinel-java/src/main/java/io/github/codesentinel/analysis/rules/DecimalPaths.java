package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;

import java.math.BigDecimal;
import java.util.List;

/** 运算符和数据来源仅来自 AST。输入单位、标度约束、金额上限不得从运算符反推。 */
final class DecimalPaths {
    private static final String DECIMAL = "java.math.BigDecimal";
    private static final String SUBTRACT = DECIMAL + ".subtract(java.math.BigDecimal)";

    private DecimalPaths() {}

    static boolean unique(MethodCallExpr call) {
        var range = call.getRange().orElseThrow();
        return call.findCompilationUnit().orElseThrow().findFirst(MethodCallExpr.class, other ->
                call != other && call.getNameAsString().equals(other.getNameAsString())
                        && other.getBegin().orElseThrow().line <= range.end.line
                        && other.getEnd().orElseThrow().line >= range.begin.line).isEmpty();
    }

    static boolean decimal(Expression expr) {
        return !(expr instanceof CastExpr) && DECIMAL.equals(expr.calculateResolvedType().describe());
    }

    static void subtraction(SourceUnit file, MethodCallExpr plain, String caller, List<CodeEvidence> out) {
        try {
            if (!plain.getArguments().isEmpty() || !unique(plain)) return;
            var source = plain.getScope().orElseThrow();
            if (!decimal(source)) return;
            if (source instanceof NameExpr name) source = initializer(name);
            if (!(source instanceof MethodCallExpr minus) || !minus.getNameAsString().equals("subtract")
                    || minus.getArguments().size() != 1 || !unique(minus)
                    || !decimal(minus.getScope().orElseThrow()) || !decimal(minus.getArgument(0))
                    || !SUBTRACT.equals(minus.resolve().getQualifiedSignature())) return;
            var proof = file.evidence(plain, CodeEvidence.Kind.PLAIN_SUBTRACTION, SUBTRACT, caller, CodeEvidence.Reason.NONE,
                    "第 " + minus.getBegin().orElseThrow().line + " 行精确 subtract 后直接 toPlainString()。"
                            + "差的标度为 max(两端标度)。若两端固定标度 2，差也为 2，零和整数仍保留两位小数。"
                            + example("10.00", "10.00") + example("1.50", "0.30")
                            + "标度不固定时须另查，不能假设补齐两位。" + example("3", "2"));
            if (proof.snippet().length() < 320) out.add(proof);
        } catch (RuntimeException | StackOverflowError unresolved) {
            // 参数、声明或重载无法确认时不提供这条对照。
        }
    }

    static Expression initializer(NameExpr name) {
        Node statement = name;
        while (!(statement instanceof Statement)) statement = statement.getParentNode().orElseThrow();
        if (!(statement instanceof ReturnStmt || statement instanceof ExpressionStmt)
                || !(statement.getParentNode().orElseThrow() instanceof BlockStmt block)
                || !(block.getParentNode().orElseThrow() instanceof MethodDeclaration method)
                || !name.resolve().isVariable()) return null;
        String key = name.getNameAsString();
        var definitions = method.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(key));
        if (definitions.size() != 1 || method.findFirst(Parameter.class, p -> p.getNameAsString().equals(key)).isPresent()
                || method.findFirst(AssignExpr.class, a -> a.getTarget().findFirst(NameExpr.class,
                        n -> n.getNameAsString().equals(key)).isPresent()).isPresent()) return null;
        var variable = definitions.getFirst();
        if (!(variable.getParentNode().orElseThrow() instanceof VariableDeclarationExpr decl)
                || decl.getVariables().size() != 1 || !(decl.getParentNode().orElseThrow() instanceof ExpressionStmt init)
                || init.getParentNode().orElseThrow() != block
                || !init.getEnd().orElseThrow().isBefore(statement.getBegin().orElseThrow())) return null;
        return variable.getInitializer().orElse(null);
    }

    private static String example(String left, String right) {
        var difference = new BigDecimal(left).subtract(new BigDecimal(right));
        return "JDK 对照，" + left + " − " + right + " 输出「" + difference.toPlainString() + "」。";
    }

    static String rightShift() {
        var yuan = new BigDecimal("12.34");
        long cents = yuan.movePointRight(2).longValueExact();
        return "movePointRight(2) 将数值乘以 100，longValueExact() 不再换算。若输入为元且输出为分，"
                + "这是元转分所需的单次换算。JDK 对照，" + yuan.toPlainString() + " 元 × 100 = " + cents
                + " 分，" + cents + " 分 ÷ 100 = " + BigDecimal.valueOf(cents, 2).toPlainString()
                + " 元。若换算后有非零小数或超出 long 范围则抛出 ArithmeticException，仍须核对单位、标度和范围。";
    }
}
