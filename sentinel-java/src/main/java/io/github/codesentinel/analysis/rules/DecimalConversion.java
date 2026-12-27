package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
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

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 仅对已解析的 JDK 调用做运算级对照。单位约定与边界是否可达由审查者另行确认。 */
public final class DecimalConversion {
    private static final String RIGHT = "java.math.BigDecimal.movePointRight(int)";
    private static final String LEFT = "java.math.BigDecimal.movePointLeft(int)";
    private static final String NARROW = "java.math.BigDecimal.intValue()";
    private static final String EXACT = "java.math.BigDecimal.longValueExact()";
    private static final Pattern TWO_PLACES = Pattern.compile("(?<![0-9十百])(?:两|二|2)\\s*位小数|小数(?:部分|点后)?(?:恰好|固定|保留)?(?:两|2)位");
    private static final Pattern INT = Pattern.compile("(?<![a-z])int(?:value|eger)?(?![a-z])|32\\s*位");
    private static final Pattern RANGE = Pattern.compile("溢出|越界|回绕|上限|下限|超出|超过|高位|变号|overflow");
    private static final Pattern OVERFLOW = Pattern.compile("溢出|回绕|高位|overflow");
    private static final Pattern SHIFT = Pattern.compile("方向|放大|缩小|[左右]移|倍|乘以|除以|movepoint|小数点|换算错误");
    private static final Pattern TO_YUAN = direction("分", "元");
    private static final Pattern TO_CENTS = direction("元", "分");

    private DecimalConversion() {}

    private static Pattern direction(String from, String to) {
        return Pattern.compile(from + "\\s*(?:转(?:换)?(?:为|成)?|换算(?:为|成)?|到|→|->)\\s*" + to);
    }

    public static void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol,
                               List<CodeEvidence> out) {
        if (caller == null || call.getScope().isEmpty()) return;
        if (symbol.equals("java.math.BigDecimal.toPlainString()"))
            DecimalPaths.subtraction(file, call, caller, out);
        if (symbol.equals("java.math.BigDecimal.toPlainString()")
                && call.getScope().get() instanceof MethodCallExpr strip
                && strip.getNameAsString().equals("stripTrailingZeros")) {
            try {
                if (!strip.resolve().getQualifiedSignature().equals("java.math.BigDecimal.stripTrailingZeros()")) return;
            } catch (RuntimeException | StackOverflowError unresolved) {
                return;
            }
            out.add(file.evidence(call, Kind.PLAIN_SCALE, symbol, caller, Reason.NONE,
                    "去尾零会改变标度。先核对是否要求定长小数，再比较普通文本。" + plainExamples()));
            return;
        }
        if (symbol.equals("java.math.BigDecimal.setScale(int, java.math.RoundingMode)")) {
            DecimalTies.inspect(file, call, caller, out);
            return;
        }
        if (EXACT.equals(symbol)) {
            if (!(call.getScope().orElseThrow() instanceof MethodCallExpr shift)
                    || !call.getArguments().isEmpty() || !DecimalPaths.unique(call)) return;
            String direction;
            try {
                if (!DecimalPaths.decimal(shift.getScope().orElseThrow())) return;
                direction = shift.resolve().getQualifiedSignature();
            } catch (RuntimeException | StackOverflowError unresolved) {
                return;
            }
            if (!twoPlaces(shift, direction)) return;
            out.add(file.evidence(call, Kind.EXACT_SHIFT, direction, caller, Reason.NONE,
                    RIGHT.equals(direction) ? DecimalPaths.rightShift()
                            : "元转分应右移两位，分转元应左移两位。先按实际方向移动，后转 long。"
                            + exactExample(false) + "。核对两端单位和允许的范围。"));
            return;
        }
        if (NARROW.equals(symbol)) {
            out.add(file.evidence(call, Kind.INT_NARROWING, symbol, caller, Reason.NONE,
                    overflowExample() + "。先核对 intValue 前的数值范围，不要假设越界必定变负。"));
            return;
        }
        if (!twoPlaces(call, symbol)) return;
        // 只取直接传参、赋值或返回的结果。例如 movePointRight(2).intValue() 只检查后者。
        var parent = call.getParentNode().orElse(null);
        if (!(parent instanceof MethodCallExpr next && next.getScope().orElse(null) != call
                || parent instanceof VariableDeclarator || parent instanceof AssignExpr || parent instanceof ReturnStmt)) return;
        out.add(file.evidence(call, Kind.DECIMAL_SHIFT, symbol, caller, Reason.NONE,
                "以数值 1 作运算对照，左移两位为 " + BigDecimal.ONE.movePointLeft(2).toPlainString()
                        + "，右移两位为 " + BigDecimal.ONE.movePointRight(2).toPlainString()
                        + "。分转元应左移，元转分应右移。先核对两端单位。"));
    }

    private static boolean twoPlaces(MethodCallExpr call, String symbol) {
        return (RIGHT.equals(symbol) || LEFT.equals(symbol)) && call.getArguments().size() == 1
                && call.getArgument(0) instanceof IntegerLiteralExpr n && n.getValue().equals("2");
    }

    private static String exactExample(boolean right) {
        var whole = new BigDecimal("100.00");
        String first = "JDK 运算对照，输入 " + whole.toPlainString() + " 得到 "
                + (right ? whole.movePointRight(2) : whole.movePointLeft(2)).longValueExact();
        if (right) return first;
        var fractional = new BigDecimal("12.34");
        var moved = fractional.movePointLeft(2);
        String second = "。输入 " + fractional.toPlainString() + " 移位后为 " + moved.toPlainString();
        try {
            return first + second + "，longValueExact() 得到 " + moved.longValueExact();
        } catch (ArithmeticException fractionalValue) {
            return first + second + "，longValueExact() 抛出 ArithmeticException";
        }
    }

    private static String overflowExample() {
        var first = BigDecimal.valueOf((long) Integer.MAX_VALUE + 1);
        return "JDK 边界对照，进入 intValue() 前为 " + first.longValueExact()
                + " 时，实际得到 " + first.intValue() + "，再转 long 也不能恢复高位";
    }

    private static String plainExamples() {
        var examples = new StringBuilder("JDK 对照。");
        for (String s : List.of("12.00", "10.00", "1.20", "0.00")) {
            var stripped = new BigDecimal(s).stripTrailingZeros();
            examples.append(s).append(" 去尾零后标度为 ").append(stripped.scale())
                    .append("，toPlainString 输出「").append(stripped.toPlainString()).append("」。");
        }
        return examples.toString();
    }

    static Optional<Explanation> explanation(FindingCandidate candidate, CodeEvidence item) {
        String title = candidate.title().toLowerCase(Locale.ROOT);
        String summary = title + " " + candidate.trigger().toLowerCase(Locale.ROOT);
        if (item.kind() == Kind.PLAIN_SCALE) {
            if (!candidate.snippet().contains("stripTrailingZeros") || !candidate.snippet().contains("toPlainString")
                    || !TWO_PLACES.matcher(summary).find()
                    || !(title.contains("格式") || title.contains("小数") || title.contains("尾") || title.contains("标度"))
                    || title.contains("溢出") || title.contains("舍入")) return Optional.empty();
            return Optional.of(new Explanation("去尾零使金额文本不满足固定两位小数的要求",
                    "输出要求固定两位小数，金额为整数或第二位小数为零",
                    "数值未变，普通十进制文本的小数位数不足。" + plainExamples(),
                    "保留已有的两位标度。若需显式指定，用 setScale(2, RoundingMode.UNNECESSARY) 校验后再 toPlainString()",
                    "选择合同允许的整数、零和带尾零的金额，比较完整字符串及小数位数",
                    "本机 JDK 已核对标度与输出文本。示例只验证运算，需结合字段格式和实参约束。"));
        }
        if (item.kind() == Kind.INT_NARROWING) {
            if (!candidate.snippet().contains("intValue") || !INT.matcher(summary).find()
                    || !RANGE.matcher(summary).find() || !(OVERFLOW.matcher(title).find()
                    || INT.matcher(title).find() && (title.contains("截断") || title.contains("窄化")
                    || RANGE.matcher(title).find())))
                return Optional.empty();
            return Optional.of(new Explanation("BigDecimal 经 intValue() 窄化时可能溢出",
                    "进入 intValue() 的整数值超出 int 范围（" + Integer.MIN_VALUE + " 至 " + Integer.MAX_VALUE + "）",
                    overflowExample() + "。intValue() 仅保留低 32 位，不会饱和到上下限",
                    "保留必要的单位换算。需要 long 且数值为整数时用 longValueExact()，后续保持 long。"
                            + "仅允许 int 时用 intValueExact() 并显式处理越界",
                    "核对允许的最小值和最大值。分别比较换算后的精确整数、窄化值和下游实收值",
                    "本地 JDK 验证了运算边界，业务是否允许该范围需核对上游约束。"));
        }
        boolean right = RIGHT.equals(item.symbol());
        if (!candidate.snippet().contains(right ? "movePointRight" : "movePointLeft")
                || !SHIFT.matcher(title).find() || !(right ? TO_YUAN : TO_CENTS).matcher(title).find()
                || (right ? TO_CENTS : TO_YUAN).matcher(title).find()) return Optional.empty();
        if (item.kind() == Kind.EXACT_SHIFT) return Optional.of(exactExplanation(right));
        var leftValue = BigDecimal.ONE.movePointLeft(2);
        var rightValue = BigDecimal.ONE.movePointRight(2);
        var actual = right ? rightValue : leftValue;
        var expected = right ? leftValue : rightValue;
        String from = right ? "分" : "元";
        String to = right ? "元" : "分";
        return Optional.of(new Explanation(from + "转" + to + "的小数点移动方向相反",
                "输入以" + from + "计，输出以" + to + "计，转换非零金额时将输入数值" + (right ? "乘以" : "除以") + " 100",
                "JDK 运算对照，输入 1 " + from + "时得到 " + actual.toPlainString() + " " + to
                        + "，应为 " + expected.toPlainString() + " " + to
                        + "。结果为正确值的 " + actual.divide(expected).toPlainString() + " 倍",
                "按单位约定改用 " + (right ? "movePointLeft(2)" : "movePointRight(2)") + "，避免重复换算",
                "选取业务允许的非零金额，断言下游收到的数值等于输入" + (right ? "除以" : "乘以") + " 100，另核对标度要求",
                "本地 JDK 验证了换算比例。单位方向依据审查结论，示例不代表业务输入范围。"));
    }

    private static Explanation exactExplanation(boolean right) {
        var whole = new BigDecimal("100.00");
        var correct = (right ? whole.movePointLeft(2) : whole.movePointRight(2)).longValueExact();
        String example = exactExample(right) + (right ? "。按整分输入核对，100 分应为 " + correct + " 元" :
                "。按元转分核对，100.00 元应为 " + correct + " 分，12.34 元应为 "
                        + new BigDecimal("12.34").movePointRight(2).longValueExact() + " 分");
        return new Explanation((right ? "分转元" : "元转分") + "时移位方向错误，随后又精确转为 long",
                right ? "分值应除以 100，实际却乘以 100" : "元值应乘以 100，实际却除以 100。除后有非零小数时还会抛出异常",
                example,
                right ? "改用 movePointLeft(2)。保留非整元金额时下游须使用 BigDecimal，不能直接精确转 long" :
                        "改用 movePointRight(2)，确认结果为整数分且在 long 范围内后用 longValueExact()",
                "选择允许范围内的金额，分别验证整除和非整除路径，核对下游单位与异常行为",
                "本地 JDK 检查了移位及整数转换，算例仅示运算，需按业务合同确认单位和可达范围。");
    }
}
