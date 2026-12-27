package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class DecimalPathsTest {
    private List<CodeEvidence> inspect(String body) {
        String source = """
                import java.math.*;
                class Format {
                    Object bill(BigDecimal left, BigDecimal right, boolean flag) {
                        %s
                    }
                }
                """.formatted(body);
        var edit = new Change(null, "Format.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) source.lines().count())));
        var snap = new ReviewSnapshot("snap", "base", "index", List.of(edit), (p, s) -> Optional.of(source));
        var result = new JavaCodeAnalyzer().analyze(snap);
        assertTrue(result.failures().isEmpty());
        return result.evidence().stream().filter(e -> e.kind() == EXACT_SHIFT || e.kind() == PLAIN_SUBTRACTION).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return left.subtract(right).toPlainString();",
            "BigDecimal price = left.subtract(right);\nreturn price.toPlainString();",
            "final var value = left.subtract(right); return value.toPlainString();"
    })
    void exactSubtractionYieldsConditionalExamples(String body) {
        var result = inspect(body);
        assertEquals(1, result.size());
        var proof = result.getFirst();
        assertEquals(PLAIN_SUBTRACTION, proof.kind());
        assertEquals("java.math.BigDecimal.subtract(java.math.BigDecimal)", proof.symbol());
        assertTrue(proof.snippet().contains("toPlainString()"));
        assertTrue(proof.detail().contains("10.00 − 10.00 输出「0.00」"));
        assertTrue(proof.detail().contains("1.50 − 0.30 输出「1.20」"));
        assertTrue(proof.detail().contains("3 − 2 输出「1」"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return left.subtract(right, MathContext.DECIMAL32).toPlainString();",
            "return left.subtract(right).stripTrailingZeros().toPlainString();",
            "return left.subtract(null).toPlainString();",
            "return left.subtract(unknown()).toPlainString();",
            "var sum = left.subtract(right); if(flag) sum = right; return sum.toPlainString();",
            "var sum = left.subtract(right); sum = sum.stripTrailingZeros(); return sum.toPlainString();",
            "if(flag){var sum=left;} var sum=left.subtract(right); return sum.toPlainString();",
            "var a=left.subtract(right); return a.toPlainString() + left.toPlainString();",
            "return left.movePointRight(2).longValueExact() + right.movePointRight(2).longValueExact();",
            "return left.movePointRight(3).longValueExact();",
            "return left.movePointRight(2).longValue();"
    })
    void doesNotInferASafePath(String body) {
        assertTrue(inspect(body).isEmpty(), body);
    }

    @Test
    void exactShiftExplainsOnlyOneConversionAndKeepsTheRangeConditions() {
        var proof = inspect("return left.movePointRight(2).longValueExact();").getFirst();
        assertEquals(EXACT_SHIFT, proof.kind());
        assertEquals("java.math.BigDecimal.movePointRight(int)", proof.symbol());
        assertTrue(proof.detail().contains("12.34 元 × 100 = 1234 分"));
        assertTrue(proof.detail().contains("超出 long 范围"));
        assertTrue(proof.detail().contains("非零小数"));
        var reverse = inspect("return left.movePointLeft(2).longValueExact();").getFirst();
        assertTrue(reverse.detail().contains("ArithmeticException"));
        assertFalse(reverse.detail().contains("单次换算"));
    }
}
