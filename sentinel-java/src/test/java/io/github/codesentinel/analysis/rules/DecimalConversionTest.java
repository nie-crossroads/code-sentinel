package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.ReviewEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.*;

import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class DecimalConversionTest {
    private static final String BAD_NUMBER = "99.999";
    private static final String PLAIN = "String text = raw.stripTrailingZeros().toPlainString();";

    @Test
    void exactPlainTextTracksScaleIncludingZerosAndNegativeScale() {
        var result = review(PLAIN, "去尾零不符合两位小数格式", "要求固定两位小数", Side.NEW, true);
        var finding = result.findings().getFirst();
        var impact = finding.candidate().impact();
        assertTrue(impact.contains("12.00 去尾零后标度为 0"));
        assertTrue(impact.contains("10.00 去尾零后标度为 -1"));
        assertTrue(impact.contains("1.20 去尾零后标度为 1"));
        assertTrue(impact.contains("0.00 去尾零后标度为 0"));
        assertFalse(finding.toString().contains(BAD_NUMBER));
    }

    @Test
    void plainExamplesRequireResolvedChainAndFixedTwoPlaceContract() {
        for (String line : List.of("String text = raw.toPlainString();", "String text = raw.stripTrailingZeros().toString();"))
            assertTrue(review(line, "尾零格式异常", "要求两位小数", Side.NEW, true).findings().getFirst()
                    .candidate().title().contains(BAD_NUMBER));
        assertTrue(review(PLAIN, "尾零格式异常", "输出固定三位小数", Side.NEW, true)
                .findings().getFirst().candidate().title().contains(BAD_NUMBER));
        assertTrue(review(PLAIN, "尾零格式异常", "输出 12 位小数", Side.NEW, true)
                .findings().getFirst().candidate().title().contains(BAD_NUMBER));
    }
    private static final String RIGHT = "out.write(raw.movePointRight(2));";
    private static final String NARROW = "long count = raw.movePointRight(2).intValue();";
    private static final String EXACT_LEFT = "long amount = raw.movePointLeft(2).longValueExact();";
    private static final String EXACT_RIGHT = "long amount = raw.movePointRight(2).longValueExact();";
    private static final String EVEN = "out.write(raw.setScale(2, java.math.RoundingMode.HALF_EVEN));";

    private ReviewReport review(String line, String title, String trigger, Side side, boolean confirm) {
        String target = """
                import java.math.BigDecimal;
                class Transfer {
                    void convert(Ledger ledger, Export out, int digits) {
                        BigDecimal raw = ledger.read();
                        %s
                    }
                }
                """.formatted(line);
        var files = Map.of("Transfer.java", target,
                "Ledger.java", "interface Ledger { java.math.BigDecimal read(); }",
                "Export.java", "interface Export { void write(java.math.BigDecimal amount); }");
        var edit = new Change("Transfer.java", "Transfer.java", Selection.INCLUDED, null, List.of(new Hunk(5, 1, 5, 1)));
        var snapshot = new ReviewSnapshot("fixed", "base", "index", List.of(edit), new Reader() {
            public Set<String> paths(Side s) { return files.keySet(); }
            public Optional<String> readFile(String path, Side s) { return Optional.ofNullable(files.get(path)); }
        });
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(10), 3, 100000));
        var report = new ReviewEngine(new JavaCodeAnalyzer(), session -> {
            if (title != null) {
                var candidate = new FindingCandidate("MONEY", FindingCandidate.Severity.HIGH, title + BAD_NUMBER,
                        "Transfer.java", side, line, trigger + BAD_NUMBER, "影响" + BAD_NUMBER,
                        "建议" + BAD_NUMBER, "验证" + BAD_NUMBER);
                session.submit(new Proposal("fixed", candidate, 5, null));
                session.resolve(confirm, "复核" + BAD_NUMBER);
            }
            session.finish();
        }).review(new ReviewPlan(request, snapshot)).report();
        assertEquals(ReviewReport.Status.COMPLETE, report.status(), report.files().toString());
        return report;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            EXACT_LEFT + "|元转分时移动方向错误|100.00 得到 1|应为 10000 分|抛出 ArithmeticException|movePointRight(2)",
            EXACT_RIGHT + "|分转元方向错误|100.00 得到 10000|100 分应为 1 元|JDK|movePointLeft(2)",
            RIGHT + "|分转元时放大金额|100 元|0.01 元|10000 倍|movePointLeft(2)",
            "BigDecimal fee = raw.movePointLeft(2);|元到分方向错误|0.01 分|100 分|0.0001 倍|movePointRight(2)",
            NARROW + "|元转分时用 intValue 截断|2147483648|-2147483648|低 32 位|longValueExact()",
            "long count = raw.intValue();|大额转换时溢出|2147483648|-2147483648|低 32 位|intValueExact()"
    })
    void replacesAllSixExplanatoryFieldsAfterConfirmation(String line, String title, String input,
                                                          String expected, String impact, String advice) {
        String trigger = line.contains("intValue") ? "结果超过 int 上限" : "源和目标的单位不同";
        var finding = review(line, title, trigger, Side.NEW, true).findings().getFirst();
        var c = finding.candidate();
        assertEquals(5, finding.line());
        assertEquals("Transfer.java", c.path());
        assertEquals(line, c.snippet());
        assertEquals(Set.of(Finding.Source.MODEL), finding.sources());
        assertEquals(FindingCandidate.Severity.HIGH, c.severity());
        assertEquals("MONEY", c.rule());
        assertFalse(finding.toString().contains(BAD_NUMBER), finding.toString());
        assertTrue(c.impact().contains(input), c.impact());
        assertTrue(c.impact().contains(expected), c.impact());
        assertTrue(c.impact().contains(impact), c.impact());
        assertTrue(c.advice().contains(advice), c.advice());
        assertTrue(finding.assumption().contains("JDK"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            EXACT_RIGHT + "|元转分方向错误|NEW",
            EXACT_LEFT + "|分转元方向错误|NEW",
            EXACT_LEFT + "|元转分后金额重复入账|NEW",
            "long amount = raw.movePointLeft(digits).longValueExact();|元转分方向错误|NEW",
            "long amount = raw.movePointLeft(2).longValue();|元转分方向错误|NEW",
            EVEN + "|HALF_EVEN 未保留足够的位数|NEW",
            EVEN + "|提前舍入使 HALF_UP 和 HALF_EVEN 都不准确|NEW",
            EVEN + "|价格来源为空|NEW",
            "out.write(raw.setScale(3, java.math.RoundingMode.HALF_EVEN));|误用 HALF_EVEN，应为 HALF_UP|NEW",
            "out.write(raw.setScale(2, java.math.RoundingMode.FLOOR));|误用 HALF_EVEN，应为 HALF_UP|NEW",
            "var mode = java.math.RoundingMode.HALF_EVEN; out.write(raw.setScale(2, mode));|误用 HALF_EVEN，应为 HALF_UP|NEW",
            RIGHT + "|分转元方向错误|OLD",
            RIGHT + "|元转分方向错误|NEW",
            RIGHT + "|分转元方向正确但有空指针|NEW",
            RIGHT + "|缺少货币种类校验|NEW",
            RIGHT + "|分转元后遗漏校验|NEW",
            "out.write(raw.movePointRight(digits));|分转元方向错误|NEW",
            "out.write(raw.movePointRight(3));|分转元方向错误|NEW",
            "out.write(raw.movePointRight(2).movePointLeft(2));|分转元方向错误|NEW",
            "var both = raw.movePointRight(2); " + RIGHT + "|分转元方向错误|NEW",
            "long count = raw.movePointRight(2).longValueExact();|intValue 溢出|NEW",
            "long count = raw.intValueExact();|intValue 溢出|NEW",
            "long count = raw.intValue();|intValue 截断小数部分|NEW",
            "long count = raw.intValue();|intValue 返回负数时应拒绝|NEW",
            "long count = new NumberLike().intValue();|intValue 溢出|NEW",
            "class Other { int intValue() {return 1;} } int count = new Other().intValue();|intValue 溢出|NEW"
    })
    void refusesToGuessWhenEvidenceIsMissingAmbiguousOrUnrelated(String line, String title, Side side) {
        var f = review(line, title, "条件", side, true).findings().getFirst();
        assertEquals(title + BAD_NUMBER, f.candidate().title());
        assertEquals("复核" + BAD_NUMBER, f.assumption());
    }

    @Test
    void noAutomaticFindingsOrReinstatementOfWithdrawnOnes() {
        assertTrue(review(RIGHT, null, "条件", Side.NEW, true).findings().isEmpty());
        assertTrue(review(NARROW, "intValue 溢出", "超出上限", Side.NEW, false).findings().isEmpty());
        assertTrue(review(EXACT_RIGHT, null, "条件", Side.NEW, true).findings().isEmpty());
        assertTrue(review(EVEN, "误用 HALF_EVEN，应为 HALF_UP", "条件", Side.NEW, false).findings().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(value = {"HALF_EVEN, HALF_UP", "HALF_UP, HALF_EVEN"})
    void midpointComparisonPreservesSignAndParity(String actual, String expected) {
        var finding = review(EVEN.replace("HALF_EVEN", actual), "舍入时误用 " + actual,
                "合同要求 " + expected, Side.NEW, true).findings().getFirst();
        var c = finding.candidate();
        assertFalse(finding.toString().contains(BAD_NUMBER));
        assertTrue(c.advice().contains("RoundingMode." + expected));
        assertTrue(c.impact().contains("输入 0.005，HALF_EVEN 得 0.00，HALF_UP 得 0.01"));
        assertTrue(c.impact().contains("输入 -0.005，HALF_EVEN 得 0.00，HALF_UP 得 -0.01"));
        assertTrue(c.impact().contains("输入 0.015，HALF_EVEN 得 0.02，HALF_UP 得 0.02"));
        assertTrue(c.impact().contains("输入 -0.015，HALF_EVEN 得 -0.02，HALF_UP 得 -0.02"));
    }

    @Test
    void exactLongConversionDistinguishesIncorrectWholeValueFromException() {
        var issue = review(EXACT_LEFT, "元转分方向错误", "触发", Side.NEW, true).findings().getFirst();
        assertTrue(issue.candidate().impact().contains("12.34 移位后为 0.1234，longValueExact() 抛出 ArithmeticException"));
        assertTrue(issue.candidate().impact().contains("12.34 元应为 1234 分"));
        assertFalse(issue.candidate().impact().contains("0.01 分"));
    }
}
