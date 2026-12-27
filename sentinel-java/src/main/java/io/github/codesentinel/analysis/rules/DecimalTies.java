package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.port.CodeAnalyzer.Explanation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import static java.math.RoundingMode.HALF_EVEN;
import static java.math.RoundingMode.HALF_UP;

/** 只比较十进制数在两位小数中点的舍入，不能从单个运算推断上游是否会产生中点。 */
final class DecimalTies {
    private static final String MODE = "java.math.RoundingMode.";
    private static final Pattern OTHER_CAUSE = Pattern.compile("时机|过早|提前|重复|二次|标度|位数|顺序|先舍入|先取整");
    private DecimalTies() {}

    static void inspect(SourceUnit file, MethodCallExpr call, String caller, List<CodeEvidence> out) {
        if (call.getArguments().size() != 2 || !(call.getArgument(0) instanceof IntegerLiteralExpr scale)
                || !scale.getValue().equals("2")) return;
        String name;
        try {
            var constant = switch (call.getArgument(1)) {
                case FieldAccessExpr access -> access.resolve();
                case NameExpr field -> field.resolve();
                default -> null;
            };
            if (constant == null || !constant.isEnumConstant()
                    || !constant.getType().describe().equals("java.math.RoundingMode")) return;
            name = constant.getName();
        } catch (RuntimeException | StackOverflowError unresolved) {
            return;
        }
        if (!name.equals(HALF_EVEN.name()) && !name.equals(HALF_UP.name())) return;
        out.add(file.evidence(call, CodeEvidence.Kind.HALF_TIE, MODE + name, caller, CodeEvidence.Reason.NONE,
                "此处使用 " + name + "。先确认业务约定和半分是否可达。" + examples()));
    }

    private static String pair(String value) {
        BigDecimal amount = new BigDecimal(value);
        return "输入 " + value + "，HALF_EVEN 得 " + amount.setScale(2, HALF_EVEN).toPlainString()
                + "，HALF_UP 得 " + amount.setScale(2, HALF_UP).toPlainString();
    }

    private static String examples() {
        return "JDK 舍入对照。" + pair("0.005") + "。" + pair("-0.005") + "。"
                + pair("0.015") + "。" + pair("-0.015") + "。";
    }

    static Optional<Explanation> explanation(FindingCandidate candidate, CodeEvidence item) {
        String title = candidate.title().toUpperCase(Locale.ROOT);
        String advice = candidate.advice().toUpperCase(Locale.ROOT);
        String fields = (title + " " + candidate.trigger() + " " + candidate.impact() + " " + advice)
                .toUpperCase(Locale.ROOT);
        RoundingMode actual = item.symbol().equals(MODE + HALF_EVEN) ? HALF_EVEN : HALF_UP;
        RoundingMode expected = actual == HALF_EVEN ? HALF_UP : HALF_EVEN;
        if (OTHER_CAUSE.matcher(title).find()
                || !(candidate.snippet().contains("setScale") || candidate.snippet().contains(actual.name()))
                || !(title.contains(actual.name()) || title.contains("舍入") || title.contains("取整")
                || title.contains("进位") || title.contains("半分"))
                || !fields.contains(actual.name()) || !fields.contains(expected.name())
                || advice.contains(actual.name()) && !advice.contains(expected.name())) return Optional.empty();
        return Optional.of(new Explanation("保留两位小数时误用 " + actual + "，与约定的 " + expected + " 不符",
                "待舍入值恰在两个相邻分值的中点，且向零截到分后的末位为偶数",
                "HALF_EVEN 取偶数，HALF_UP 远离零。向零截到分后末位为奇数时，两者在中点结果相同。"
                        + examples(),
                "保留两位小数的舍入位置不变，将模式改为 RoundingMode." + expected,
                "按允许的符号和范围选择能产生半分的输入，分别验证偶数、奇数末位和非中点",
                "本地 JDK 只验算 setScale 的输入与结果，示例不表示上游一定能产生该金额。"));
    }
}
