package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.port.CodeAnalyzer.Explanation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 为形参直接参与的简单运算提供可重复的 JDK 对照，不解释或执行任意源码表达式。 */
public final class ArithmeticEvidence {
    private ArithmeticEvidence() {}

    private static MethodDeclaration singleReturn(Expression expression) {
        if (expression.getParentNode().orElse(null) instanceof ReturnStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block
                && block.getStatements().size() == 1
                && block.getParentNode().orElse(null) instanceof MethodDeclaration method) return method;
        return null;
    }

    private static boolean parameter(MethodDeclaration method, Expression operand, String type) {
        return operand instanceof NameExpr name && method.getParameters().stream().anyMatch(p ->
                !p.isVarArgs() && p.getNameAsString().equals(name.getNameAsString())
                        && (type == null || type.equals(p.getType().asString())));
    }

    // 只接收可安全表示的正十进制 int 字面量，排除进制前缀、计算表达式和符号常量。
    private static int divisor(Expression argument) {
        if (!(argument instanceof IntegerLiteralExpr literal)) return 0;
        String value = literal.getValue().replace("_", "");
        return value.matches("[1-9][0-9]{0,8}") ? Integer.parseInt(value) : 0;
    }

    public static void division(SourceUnit file, MethodCallExpr call, String caller, String symbol, List<CodeEvidence> out) {
        var method = singleReturn(call);
        if (caller == null || method == null || !parameter(method, call.getScope().orElse(null), null)
                || !(call.getArgument(0) instanceof MethodCallExpr valueOf)
                || !valueOf.getNameAsString().equals("valueOf") || valueOf.getArguments().size() != 1) return;
        int n = divisor(valueOf.getArgument(0));
        if (n <= 1) return;
        try {
            if (!"java.math.BigDecimal.valueOf(long)".equals(valueOf.resolve().getQualifiedSignature())) return;
        } catch (RuntimeException | StackOverflowError unresolved) {
            return;
        }
        var denominator = BigDecimal.valueOf(n);
        try {
            BigDecimal.ONE.divide(denominator);
        } catch (ArithmeticException repeating) {
            String rounded = BigDecimal.ONE.divide(denominator, 2, RoundingMode.HALF_UP).toPlainString();
            out.add(file.evidence(call, Kind.EXACT_DIVISION, symbol, caller, Reason.NONE,
                    "若业务允许被除数为 1，精确计算 1 ÷ " + n + " 抛出 ArithmeticException。"
                            + "若约定按 HALF_UP 保留两位，对照结果为 " + rounded));
        }
    }

    public static void product(SourceUnit file, BinaryExpr expr, String caller, List<CodeEvidence> out) {
        var method = singleReturn(expr);
        if (caller == null || method == null || !method.getType().asString().equals("long")) return;
        var left = expr.getLeft();
        var right = expr.getRight();
        if (parameter(method, left, "int") && parameter(method, right, "int")) {
            int factor = (int)Math.sqrt(Integer.MAX_VALUE) + 1;
            out.add(file.evidence(expr, Kind.INT_PRODUCT, caller, caller, Reason.NONE,
                    "若输入允许两个乘数均为 " + factor + "，int 乘法得到 " + factor * factor
                            + "，先提升到 long 则得到 " + (long)factor * factor));
            return;
        }
        if (!parameter(method, left, "long") || !(right instanceof EnclosedExpr group)
                || !(group.getInner() instanceof BinaryExpr ratio) || ratio.getOperator() != BinaryExpr.Operator.DIVIDE
                || !parameter(method, ratio.getLeft(), "int")) return;
        int n = divisor(ratio.getRight());
        if (n <= 1) return;
        long amount = n;
        int rate = 1;
        out.add(file.evidence(expr, Kind.INTEGER_RATIO, caller, caller, Reason.NONE,
                "若业务要求先按精确比例计算再取整，且允许乘数为 " + amount + "、比例分子为 " + rate
                        + "，先整除得到 " + amount * (rate / n) + "，先乘后除得到 " + amount * rate / n));
    }

    /** 只补正模型确实报告的同一运算。同一行的空指针等其他根因保留原文。 */
    public static Optional<Explanation> explanation(Finding finding, List<CodeEvidence> evidence) {
        var c = finding.candidate();
        var proof = finding.evidence();
        if (finding.line() == null || proof.symbol() == null || c.side() != ReviewSnapshot.Side.NEW) return Optional.empty();
        var matches = evidence.stream().filter(e -> switch (e.kind()) {
            case EXACT_DIVISION, INT_PRODUCT, INTEGER_RATIO, INT_NARROWING, DECIMAL_SHIFT, EXACT_SHIFT,
                    HALF_TIE, PLAIN_SCALE, DECIMAL_MAX, IGNORED_ADD, DIFFERENCE_DOWN, ABS_ADD -> true;
            default -> false;
        }).filter(e -> e.changed() && e.resolution() == Resolution.RESOLVED
                && e.snapshotId().equals(proof.snapshotId()) && e.path().equals(c.path()) && e.side() == c.side()
                && proof.symbol().equals(e.caller()) && e.startLine() == finding.line() && e.snippet().length() < 320
                && (e.snippet().contains(c.snippet()) || c.snippet().contains(e.snippet()))).limit(2).toList();
        if (matches.size() != 1) return Optional.empty();
        var item = matches.getFirst();
        // “入参为非空值”是加法的前提，不能据此将丢弃返回值的候选当作空值问题。
        String trigger = item.kind() == Kind.IGNORED_ADD ? c.trigger().replace("非空值", "非空") : c.trigger();
        String summary = (c.title() + " " + trigger).toLowerCase(Locale.ROOT);
        if (mentions(summary, "null", "空指针", "空值", "除零", "除数为零")) return Optional.empty();
        String assumption = "算例由本地 JDK 验算，需核实业务输入范围和精度约定。";
        return switch (item.kind()) {
            case DECIMAL_MAX, IGNORED_ADD, DIFFERENCE_DOWN, ABS_ADD ->
                    proof.changed() && proof.resolution() == Resolution.RESOLVED
                            && item.endLine() <= proof.endLine() && c.snippet().contains(item.snippet())
                            ? DecimalContracts.explanation(c, item) : Optional.empty();
            case DECIMAL_SHIFT, EXACT_SHIFT, INT_NARROWING, PLAIN_SCALE -> DecimalConversion.explanation(c, item);
            case HALF_TIE -> DecimalTies.explanation(c, item);
            case EXACT_DIVISION -> mentions(summary, "arithmeticexception", "除不尽", "无限", "非终止", "非精确", "non-terminating")
                    ? Optional.of(new Explanation("精确除法在商无法有限表示时抛出异常",
                    "入参除以给定除数后，商为无限循环小数", item.detail(),
                    "按业务约定显式指定标度与舍入模式，需保持精确值时先校验商能否有限表示",
                    "分别验证非终止商和可精确表示的商。对比结果数值及标度", assumption))
                    : Optional.empty();
            case INT_PRODUCT -> mentions(summary, "溢出", "overflow", "回绕")
                    ? Optional.of(new Explanation("两个 int 相乘溢出后才转为 long",
                    "乘积超出 int 可表示范围，返回类型不会提前提升操作数", item.detail(),
                    "在乘法前将一个操作数提升为 long", "用允许的边界输入与 long 乘积逐项比较", assumption))
                    : Optional.empty();
            case INTEGER_RATIO -> mentions(summary, "整除", "整数除法", "截断", "integer division")
                    ? Optional.of(new Explanation("比例先做整数除法丢失小数部分",
                    "比例分子为正且小于除数，整除后为零，乘积在最终取整前已丢失精度", item.detail(),
                    "确认中间乘积不会溢出后先乘后除，或用 BigDecimal 按约定舍入",
                    "分别核对不足一个单位、可整除及端点输入，比较最终金额", assumption))
                    : Optional.empty();
            default -> Optional.empty();
        };
    }

    private static boolean mentions(String text, String... words) {
        return Arrays.stream(words).anyMatch(text::contains);
    }
}
