package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.CodeAnalyzer.Explanation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class DecimalContractsTest {
    private static final Set<CodeEvidence.Kind> KINDS = Set.of(DECIMAL_MAX, IGNORED_ADD, ABS_ADD, DIFFERENCE_DOWN);
    private static final String MAX = "return x.max(y);";
    private static final String ADD = "x.add(y); return x;";
    private static final String ABS = "return x.add(y.abs());";
    private static final String DOWN = "BigDecimal diff = x.subtract(y); return diff.setScale(2, RoundingMode.DOWN);";

    private List<CodeEvidence> inspect(String body) {
        String source = """
                import java.math.*;
                import static java.math.RoundingMode.DOWN;
                class Pricing {
                    BigDecimal calculate(BigDecimal x, BigDecimal y, RoundingMode mode) {
                        %s
                    }
                }
                """.formatted(body);
        var edit = new Change(null, "Pricing.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int)source.lines().count())));
        var snapshot = new ReviewSnapshot("fixed", "base", "index", List.of(edit),
                (path, side) -> side == Side.NEW ? Optional.of(source) : Optional.empty());
        var analyzer = new JavaCodeAnalyzer();
        var analysis = analyzer.analyze(snapshot);
        assertTrue(analysis.failures().isEmpty());
        assertTrue(analyzer.candidates(analysis.evidence()).isEmpty());
        return analysis.evidence().stream().filter(e -> KINDS.contains(e.kind())).toList();
    }

    private Finding finding(String body, String title, String advice) {
        return finding(body, title, advice, "错误算例");
    }

    private Finding finding(String body, String title, String advice, String trigger) {
        var candidate = new FindingCandidate("PRICE", FindingCandidate.Severity.MEDIUM,
                title + "错误算例", "Pricing.java", Side.NEW, body, trigger, "错误算例", advice + "错误算例", "错误算例");
        var proof = new CodeEvidence("fixed", "Pricing.java", Side.NEW, body,
                "Pricing.calculate(java.math.BigDecimal, java.math.BigDecimal, java.math.RoundingMode)",
                CodeEvidence.Resolution.RESOLVED, CHANGE, 5, 5, true, null, CodeEvidence.Reason.NONE, "变更行");
        return new Finding(candidate, proof, "key", 5);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            MAX + "|DECIMAL_MAX|封顶使用 max|改用 min|600.00 时 max 得 1000.00，min 得 600.00|1000.00 时 max 得 1000.00，min 得 1000.00|1200.00 时 max 得 1200.00，min 得 1000.00",
            ADD + "|IGNORED_ADD|BigDecimal.add 返回值被丢弃|保存结果|加 (0.00) 得 100.00，丢弃结果后仍为 100.00|加 (10.00) 得 110.00|零时数值不变",
            ABS + "|ABS_ADD|负调整被取绝对值|移除 abs|取绝对值后相加得 110.00，多计 20.00|加 (0.00) 得 100.00|加 (10.00) 得 110.00",
            DOWN + "|DIFFERENCE_DOWN|负差额舍入使用 DOWN|使用 FLOOR|24.999 − 25.000 = -0.001，DOWN 得 0.00，FLOOR 得 -0.01|少退 0.01|25.001 − 25.000 = 0.001，DOWN 得 0.00，FLOOR 得 0.00"
    })
    void strictlyRecomputesConfirmedOperation(String body, CodeEvidence.Kind kind, String title, String advice,
                                              String first, String second, String third) {
        var facts = inspect(body);
        assertEquals(1, facts.size(), body);
        var fact = facts.getFirst();
        assertEquals(kind, fact.kind());
        assertTrue(fact.changed());
        assertTrue(fact.symbol().startsWith("java.math.BigDecimal."));
        assertTrue(fact.detail().contains("JDK"));
        var corrected = ArithmeticEvidence.explanation(finding(body, title, advice), facts).orElseThrow();
        for (String expected : List.of(first, second, third))
            assertTrue(corrected.impact().contains(expected), corrected.impact());
        assertTrue(corrected.assumption().contains("JDK"));
        assertFalse(corrected.toString().contains("错误算例"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"return x.subtract(y).setScale(2, DOWN);",
            "var d = x.subtract(y);\nreturn d.setScale(2, java.math.RoundingMode.DOWN);"})
    void resolvedModeAndStableDifference(String code) {
        var evidence = inspect(code).getFirst();
        assertEquals(DIFFERENCE_DOWN, evidence.kind());
        assertTrue(evidence.detail().contains("-0.010，DOWN 得 -0.01，FLOOR 得 -0.01"));
        assertTrue(evidence.detail().contains("0.000，DOWN 得 0.00，FLOOR 得 0.00"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return x.min(y);", "return x.max(y).abs();", "return x.max(y.max(x));", "return x.max(unknown());",
            "x = x.add(y); return x;", "x.add(y); return y;", "x.add(y, MathContext.DECIMAL32); return x;",
            "x.add(y); x = y; return x;", "return x.add(y);", "return x.add(y.abs(MathContext.DECIMAL32));",
            "return x.setScale(2, DOWN);", "return x.subtract(y).setScale(2, RoundingMode.FLOOR);",
            "return x.subtract(y).setScale(2, mode);", "return x.subtract(y).setScale(3, DOWN);",
            "var d = x.subtract(y); d = y; return d.setScale(2, DOWN);",
            "return x.subtract(y, MathContext.DECIMAL32).setScale(2, DOWN);"
    })
    void rejectsUnknownOverloadsDifferentFlowsAndSafeAlternatives(String code) {
        assertTrue(inspect(code).isEmpty(), code);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            MAX + "|max 业务缺少空值校验|封顶用 min",
            MAX + "|选取最大值|应按最大金额计算",
            ADD + "|加法重复计入|取消 add",
            ABS + "|金额单位错误|转换单位",
            DOWN + "|负差额提前舍入 DOWN|改用 FLOOR",
            DOWN + "|负差额向零截断|应改 HALF_UP"
    })
    void cannotRewriteUnrelatedCauses(String body, String title, String advice) {
        assertEquals(Optional.<Explanation>empty(), ArithmeticEvidence.explanation(finding(body, title, advice), inspect(body)));
    }

    @Test
    void distinguishesNonNullOperandsFromANullFailure() {
        var facts = inspect(ADD);
        var title = "BigDecimal.add 返回值被丢弃";
        var valid = finding(ADD, title, "保存结果", "两项均为固定两位小数的非空值");
        var impact = ArithmeticEvidence.explanation(valid, facts).orElseThrow().impact();
        assertTrue(impact.contains("第二项为零时数值不变"));
        assertTrue(impact.contains("两项标度相同时标度不变"));
        assertTrue(impact.contains("只有第二项标度更大时结果标度才会增加"));
        assertFalse(impact.contains("标度仍可能不同"));
        for (var trigger : List.of("第一项为非空值，第二项为空值", "空指针", "入参为 null")) {
            assertTrue(ArithmeticEvidence.explanation(finding(ADD, title, "保存结果", trigger), facts).isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"37.00,0.00,37.00", "37.00,0,37.00", "37.0,0.00,37.00", "37.00,0.000,37.000"})
    void exactSumWithZeroRetainsTheLargerScale(String base, String zero, String expected) {
        var amount = new BigDecimal(base);
        var sum = amount.add(new BigDecimal(zero));
        assertEquals(new BigDecimal(expected), sum);
        assertEquals(0, amount.compareTo(sum));
        assertEquals(new BigDecimal(zero).scale() > amount.scale(), sum.scale() > amount.scale());
    }

    @Test
    void cannotBindAmbiguousExpressionsOrOtherSnapshots() {
        var fact = inspect(MAX).getFirst();
        var f = finding(MAX, "选 max 突破上限", "使用 min");
        assertTrue(ArithmeticEvidence.explanation(f, List.of(fact, fact)).isEmpty());
        var other = new CodeEvidence("other", fact.path(), fact.side(), fact.snippet(), fact.symbol(),
                fact.resolution(), fact.kind(), fact.startLine(), fact.endLine(), true, fact.caller(), fact.reason(), fact.detail());
        assertTrue(ArithmeticEvidence.explanation(f, List.of(other)).isEmpty());
        assertTrue(ArithmeticEvidence.explanation(finding("x", "封顶误用 max", "使用 min"), List.of(fact)).isEmpty());
    }
}
