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

class ArithmeticEvidenceTest {
    private static final String DIVISION = "amount.divide(BigDecimal.valueOf(7))";

    private ReviewReport review(String expression, String title, Side side, boolean confirm) {
        String source = """
                import java.math.*;
                class Meter {
                    %s calculate(BigDecimal amount, int pieces, int price, long units) {
                        return %s;
                    }
                }
                """.formatted(expression.contains("divide") ? "BigDecimal" : "long", expression);
        var change = new Change("Meter.java", "Meter.java", Selection.INCLUDED, null, List.of(new Hunk(4, 1, 4, 1)));
        var snapshot = new ReviewSnapshot("fixed", "base", "index", List.of(change), (p, s) -> Optional.of(source));
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(10), 3, 100000));
        var report = new ReviewEngine(new JavaCodeAnalyzer(), session -> {
            if (title != null) {
                var candidate = new FindingCandidate("MATH", FindingCandidate.Severity.HIGH, title,
                        "Meter.java", side, "return " + expression + ";", "触发条件", "错误算例 9.00", "建议", "验证 9.00");
                session.submit(new Proposal("fixed", candidate, 4, null));
                session.resolve(confirm, "复核 9.00");
            }
            session.finish();
        }).review(new ReviewPlan(request, snapshot)).report();
        assertEquals(ReviewReport.Status.COMPLETE, report.status(), report.files().toString());
        return report;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            DIVISION + "|非终止小数|1 ÷ 7 抛出 ArithmeticException|0.14",
            "price * pieces|乘积溢出|-2147479015|2147488281",
            "units * (pieces / 10)|整数除法截断|先整除得到 0|先乘后除得到 1"
    })
    void replacesWrongNumbersOnlyAfterModelConfirmation(String expression, String title, String actual, String expected) {
        var finding = review(expression, title, Side.NEW, true).findings().getFirst();
        assertEquals(4, finding.line());
        assertEquals(Set.of(Finding.Source.MODEL), finding.sources());
        assertEquals(FindingCandidate.Severity.HIGH, finding.candidate().severity());
        assertEquals("MATH", finding.candidate().rule());
        assertTrue(finding.candidate().impact().contains(actual), finding.toString());
        assertTrue(finding.candidate().impact().contains(expected));
        assertTrue(finding.assumption().contains("输入范围"));
        assertFalse(finding.toString().contains("9.00"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            DIVISION + "|入参为 null 引发空指针|NEW",
            DIVISION + "|非终止小数|OLD",
            "amount.divide(BigDecimal.valueOf(8))|非终止小数|NEW",
            "amount.divide(BigDecimal.valueOf(7), 2, RoundingMode.HALF_UP)|非终止小数|NEW",
            "(long) price * pieces|乘积溢出|NEW",
            "units * pieces / 10|整数除法截断|NEW",
            "units * (pieces / price)|整数除法截断|NEW",
            "units * (pieces / 010)|整数除法截断|NEW"
    })
    void retainsOriginalTextWhenRootCauseOrProofIsDifferent(String expression, String title, Side side) {
        var finding = review(expression, title, side, true).findings().getFirst();
        assertEquals(title, finding.candidate().title());
        assertEquals("复核 9.00", finding.assumption());
    }

    @Test
    void noFindingWhenModelIsSilentOrWithdraws() {
        assertTrue(review(DIVISION, null, Side.NEW, false).findings().isEmpty());
        assertTrue(review(DIVISION, "非终止小数", Side.NEW, false).findings().isEmpty());
    }
}
