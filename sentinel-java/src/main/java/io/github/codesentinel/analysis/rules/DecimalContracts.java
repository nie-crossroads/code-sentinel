package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.port.CodeAnalyzer.Explanation;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import static io.github.codesentinel.core.model.CodeEvidence.Kind;
import static io.github.codesentinel.core.model.CodeEvidence.Reason;
import static java.math.RoundingMode.DOWN;
import static java.math.RoundingMode.FLOOR;

/** 只对 JDK 运算给出数值对照。是否要求封顶、求和、按符号调整或向下取整由审查者核对。 */
public final class DecimalContracts {
    private static final String DECIMAL = "java.math.BigDecimal.";
    private static final String BINARY = "(java.math.BigDecimal)";
    private static final String SCOPE = "本地 JDK 仅核对运算，示例不代表业务一定允许这些输入。";
    private static final Pattern MIN = Pattern.compile("(?<![a-z0-9_])min(?![a-z0-9_])");

    private DecimalContracts() {}

    public static void inspect(SourceUnit file, MethodDeclaration method, String caller, List<CodeEvidence> output) {
        if (caller == null || method.getBody().isEmpty()) return;
        var statements = method.getBody().get().getStatements();
        if (!(statements.getLast().orElse(null) instanceof ReturnStmt result)) return;
        var returned = result.getExpression().orElse(null);
        try {
            if (returned instanceof MethodCallExpr call) {
                switch (call.getNameAsString()) {
                    case "max" -> {
                        if (binary(call, "max")) emit(file, caller, call, Kind.DECIMAL_MAX, output);
                    }
                    case "add" -> {
                        if (binary(call, "add") && call.getArgument(0) instanceof MethodCallExpr absolute
                                && absolute.getScope().isPresent() && DecimalPaths.decimal(absolute.getScope().get())
                                && absolute.resolve().getQualifiedSignature().equals(DECIMAL + "abs()"))
                            emit(file, caller, call, Kind.ABS_ADD, output);
                    }
                    case "setScale" -> {
                        if (roundsDifference(call)) emit(file, caller, call, Kind.DIFFERENCE_DOWN, output);
                    }
                }
            } else if (returned instanceof NameExpr value && statements.size() >= 2
                    && statements.get(statements.size() - 2) instanceof ExpressionStmt statement
                    && statement.getExpression() instanceof MethodCallExpr add && binary(add, "add")
                    && add.getScope().get() instanceof NameExpr receiver && receiver.getName().equals(value.getName())
                    && (value.resolve().isVariable() || value.resolve().isParameter())
                    && add.getArgument(0).findFirst(AssignExpr.class).isEmpty()) {
                emit(file, caller, add, Kind.IGNORED_ADD, output);
            }
        } catch (RuntimeException | StackOverflowError unresolved) {
            // 无法确认操作数、枚举或重载，不以方法名代替解析结果。
        }
    }

    private static boolean binary(MethodCallExpr call, String operation) {
        return call.getNameAsString().equals(operation) && call.getArguments().size() == 1
                && call.getScope().isPresent() && DecimalPaths.decimal(call.getScope().get())
                && DecimalPaths.decimal(call.getArgument(0))
                && call.resolve().getQualifiedSignature().equals(DECIMAL + operation + BINARY);
    }

    private static boolean roundsDifference(MethodCallExpr call) {
        if (call.getArguments().size() != 2 || !(call.getArgument(0) instanceof IntegerLiteralExpr scale)
                || !scale.getValue().equals("2") || call.getScope().isEmpty()
                || !call.resolve().getQualifiedSignature().equals(DECIMAL + "setScale(int, java.math.RoundingMode)"))
            return false;
        var mode = switch (call.getArgument(1)) {
            case FieldAccessExpr access -> access.resolve();
            case NameExpr name -> name.resolve();
            default -> null;
        };
        if (mode == null || !mode.isEnumConstant() || !mode.getType().describe().equals("java.math.RoundingMode")
                || !mode.getName().equals(DOWN.name())) return false;
        var value = call.getScope().get();
        if (!DecimalPaths.decimal(value)) return false;
        if (value instanceof NameExpr n) value = DecimalPaths.initializer(n);
        return value instanceof MethodCallExpr difference && binary(difference, "subtract") && DecimalPaths.unique(difference);
    }

    private static void emit(SourceUnit file, String caller, MethodCallExpr call, Kind kind, List<CodeEvidence> output) {
        if (!DecimalPaths.unique(call)) return;
        var fact = file.evidence(call, kind, call.resolve().getQualifiedSignature(), caller, Reason.NONE,
                examples(kind) + SCOPE);
        if (fact.snippet().length() < 320) output.add(fact);
    }

    private static String examples(Kind kind) {
        var text = new StringBuilder("JDK 运算对照。");
        switch (kind) {
            case DECIMAL_MAX -> {
                var cap = new BigDecimal("1000.00");
                text.append("若上限为 ").append(cap).append("，");
                for (String v : List.of("600.00", "1000.00", "1200.00")) {
                    var value = new BigDecimal(v);
                    text.append("原值 ").append(v).append(" 时 max 得 ").append(value.max(cap))
                            .append("，min 得 ").append(value.min(cap)).append("。");
                }
            }
            case IGNORED_ADD, ABS_ADD -> {
                var base = new BigDecimal("100.00");
                var terms = kind == Kind.IGNORED_ADD ? List.of("0.00", "10.00") : List.of("-10.00", "0.00", "10.00");
                for (String v : terms) {
                    var value = new BigDecimal(v);
                    var signed = base.add(value);
                    text.append(base).append(" 加 (").append(value).append(") 得 ").append(signed);
                    if (kind == Kind.IGNORED_ADD) {
                        text.append("，丢弃结果后仍为 ").append(base);
                    } else {
                        var actual = base.add(value.abs());
                        text.append("，取绝对值后相加得 ").append(actual).append("，多计 ").append(actual.subtract(signed));
                    }
                    text.append("。");
                }
            }
            case DIFFERENCE_DOWN -> {
                var initial = new BigDecimal("25.000");
                for (String v : List.of("24.990", "24.999", "25.000", "25.001")) {
                    var delta = new BigDecimal(v).subtract(initial);
                    text.append(v).append(" − ").append(initial).append(" = ").append(delta)
                            .append("，DOWN 得 ").append(delta.setScale(2, DOWN))
                            .append("，FLOOR 得 ").append(delta.setScale(2, FLOOR)).append("。");
                }
            }
            default -> throw new IllegalArgumentException("缺少运算对照");
        }
        return text.toString();
    }

    static Optional<Explanation> explanation(FindingCandidate candidate, CodeEvidence item) {
        String title = candidate.title().toLowerCase(Locale.ROOT);
        String detail = title + " " + (candidate.trigger() + " " + candidate.impact() + " " + candidate.advice())
                .toLowerCase(Locale.ROOT);
        if (mentions(title, "时机", "顺序", "提前", "重复", "并发", "标度", "位数", "溢出", "校验", "转换", "币种"))
            return Optional.empty();
        return switch (item.kind()) {
            case DECIMAL_MAX -> mentions(title, "max", "较大", "大者", "封顶", "上限", "超额", "超出额度")
                    && mentions(detail, "上限", "封顶", "限额", "额度", "超额", "cap")
                    && (MIN.matcher(detail).find() || mentions(detail, "较小", "小者", "取小", "最小值"))
                    ? Optional.of(new Explanation("金额封顶误取了较大值",
                    "要求按实支付且不超过上限，原金额与上限不同",
                    "低于上限时 max 把金额抬至上限，高于上限时 max 返回超限的原金额。只有两者数值相等时结果相同。"
                            + examples(item.kind()),
                    "用 BigDecimal.min 取原金额和上限中的较小值，另按约定处理输出标度",
                    "在允许范围内分别选择低于、等于和高于上限的金额，核对实际支付值", SCOPE)) : Optional.empty();
            case IGNORED_ADD -> mentions(title, "丢弃", "忽略", "未赋", "未回写", "未保存", "未接收",
                    "未使用", "未计", "未累加", "遗漏", "漏计", "漏记", "漏加", "漏掉", "漏算", "少算", "少计", "未包含")
                    && mentions(detail, "add", "加法", "相加", "累加", "求和")
                    ? Optional.of(new Explanation("丢弃 BigDecimal.add 返回值导致合计缺少一项",
                    "要求返回两项之和，第二项的数值非零",
                    "add 不修改原值。第二项为正时少计，若允许负数则负项会导致多计。第二项为零时数值不变。"
                            + "相加结果取两项标度的较大者。两项标度相同时标度不变，只有第二项标度更大时结果标度才会增加。"
                            + examples(item.kind()),
                    "直接返回 add 的结果，或将结果赋回合计变量后再返回",
                    "选择允许的非零项测试合计，再按合同核对零值边界和标度", SCOPE)) : Optional.empty();
            case ABS_ADD -> mentions(title, "abs", "绝对值", "负", "扣款", "减项", "符号")
                    && mentions(detail, "abs", "绝对值") && mentions(detail, "负", "扣款", "减项", "下调", "负值")
                    ? Optional.of(new Explanation("加法前取绝对值将负调整变为增加额",
                    "约定按符号相加，调整值为负数",
                    "负调整被反向累加，多计其绝对值的两倍。零与正调整的数值不受影响。" + examples(item.kind()),
                    "直接加上有符号的调整值，移除这一步 abs()",
                    "在合同允许的范围内分别核对负、零和正调整后的金额", SCOPE)) : Optional.empty();
            case DIFFERENCE_DOWN -> mentions(title, "down", "舍入", "取整", "负差", "向零", "截断", "退费")
                    && mentions(detail, "down", "向零", "朝零") && mentions(detail, "floor", "负无穷", "不大于")
                    ? Optional.of(new Explanation("负差额向零截断，高于约定的向下取整结果",
                    "差额为负且有不足 0.01 的非零尾数，约定取不大于差额的最大两位小数值",
                    "DOWN 向零截断，比 FLOOR 的合同结果高 0.01。若负数表示退费，则少退 0.01。"
                            + "已精确到两位小数的负数、零和正数不会出现此差异。" + examples(item.kind()),
                    "对原始差额使用 setScale(2, RoundingMode.FLOOR)",
                    "核对负差额的精确和非精确边界，另在允许范围内核对零与正差额", SCOPE)) : Optional.empty();
            default -> Optional.empty();
        };
    }

    private static boolean mentions(String text, String... fragments) {
        for (String fragment : fragments) if (text.contains(fragment)) return true;
        return false;
    }
}
