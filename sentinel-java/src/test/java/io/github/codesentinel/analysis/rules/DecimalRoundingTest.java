package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class DecimalRoundingTest {
    @ParameterizedTest
    @CsvSource({"0.1,CEILING,0.11,0.10", "1.15,CEILING,1.15,1.15", "1.005,CEILING,1.01,1.01",
            "2.675,CEILING,2.68,2.68", "0.29,FLOOR,0.28,0.29", "-0.29,CEILING,-0.28,-0.29"})
    void computesActualDecimalResults(double input, RoundingMode mode, String direct, String decimal) {
        var example = DecimalRounding.compare(input, mode);
        assertEquals(direct, example.direct());
        assertEquals(decimal, example.decimal());
    }

    @Test
    void valueOfDoesNotRecoverLostPrecision() {
        var example = DecimalRounding.compare(0.1 * 3, RoundingMode.CEILING);
        assertEquals("0.30000000000000004", example.input());
        assertEquals("0.31", example.direct());
        assertEquals(example.direct(), example.decimal());
    }

    @ParameterizedTest
    @ValueSource(strings = {"new BigDecimal(1.15)", "new BigDecimal(x + 0.2)", "new BigDecimal(f)",
            "BigDecimal.valueOf(x * 3)", "BigDecimal.valueOf(f)"})
    void noInventedInputForConstantFloatOrExpression(String conversion) {
        String source = """
                import java.math.*;
                class Duty {
                    BigDecimal bill(double x, float f) {
                        return %s.setScale(2, RoundingMode.CEILING);
                    }
                }
                """.formatted(conversion);
        var change = new Change(null, "Duty.java", Selection.INCLUDED, null, List.of(new Hunk(0, 0, 1, 6)));
        var snapshot = new ReviewSnapshot("s", "base", "index", List.of(change), (p, side) -> Optional.of(source));
        var analyzer = new JavaCodeAnalyzer();
        var items = analyzer.analyze(snapshot).evidence();
        var amount = items.stream().filter(e -> e.kind() == CodeEvidence.Kind.AMOUNT).findFirst().orElseThrow();
        assertFalse(amount.detail().contains("示例输入"));
        assertTrue(analyzer.candidates(items).isEmpty());
    }
}
