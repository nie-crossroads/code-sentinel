package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.model.Proposal;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 仅用 JDK 的十进制运算验证示例，不加载或执行被审代码。 */
public final class DecimalRounding {
    private DecimalRounding() {}

    record Comparison(String input, String direct, String decimal) {}

    static Comparison compare(double value, RoundingMode mode) {
        var decimal = BigDecimal.valueOf(value);
        return new Comparison(decimal.toPlainString(), new BigDecimal(value).setScale(2, mode).toPlainString(),
                decimal.setScale(2, mode).toPlainString());
    }

    static final Comparison CEILING = compare(0.1d, RoundingMode.CEILING);

    public static Proposal proposal(CodeEvidence e) {
        var c = CEILING;
        return new Proposal(e.snapshotId(), new FindingCandidate("CS-JAVA-001",
                FindingCandidate.Severity.MEDIUM, "浮点构造后向上舍入可能多收一分钱",
                e.path(), e.side(), e.snippet(),
                "若按十进制金额计费且 double 入参为 " + c.input(),
                "直接构造后向上保留两位得到 " + c.direct() + "，按十进制输入应为 " + c.decimal(),
                "优先从原始十进制文本构造金额。若入参直接表示该金额，可用 BigDecimal.valueOf，仍需排查上游浮点运算误差",
                "以 " + c.input() + " 为输入，对比构造器与 valueOf，断言修正后为 " + c.decimal()),
                e.startLine(), e.caller());
    }
}
