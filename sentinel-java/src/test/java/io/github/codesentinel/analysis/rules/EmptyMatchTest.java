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

class EmptyMatchTest {
    private static final String SOURCE = """
            import java.util.Set;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class ZoneQueryTest {
                @Test void checksZones() {
                    Set<String> zones = query();
                    %s
                }
                Set<String> query() { return Set.of("east"); }
            }
            """;
    private static final String MATCH = "assertTrue(zones.stream().allMatch(\"east\"::equals));";
    private static final String EXACT = "assertEquals(Set.of(\"east\"), zones);";

    private List<CodeEvidence> inspect(String java) {
        var edit = new Change(null, "ZoneQueryTest.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) java.lines().count())));
        var snapshot = new ReviewSnapshot("sample", "start", "end", List.of(edit),
                (path, side) -> side == Side.NEW ? Optional.of(java) : Optional.empty());
        var result = new JavaCodeAnalyzer().analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(new JavaCodeAnalyzer().candidates(result.evidence()).isEmpty());
        return result.evidence().stream()
                .filter(item -> item.kind() == EMPTY_MATCH || item.kind() == NONEMPTY_ASSERTION).toList();
    }

    @Test
    void directAllMatchRecordsOnlyVacuousTruthAtTheChangedCall() {
        var results = inspect(SOURCE.formatted(MATCH));
        assertEquals(1, results.size());
        var fact = results.getFirst();
        assertEquals(EMPTY_MATCH, fact.kind());
        assertEquals("ZoneQueryTest.checksZones()", fact.caller());
        assertEquals(7, fact.startLine());
        assertEquals(7, fact.endLine());
        assertEquals(MATCH.substring(0, MATCH.length() - 1), fact.snippet());
        assertEquals(CodeEvidence.Resolution.RESOLVED, fact.resolution());
        assertTrue(fact.symbol().startsWith("java.util.stream.Stream.allMatch("));
        assertTrue(fact.detail().contains("允许空结果"));
        assertTrue(fact.changed());
    }

    @Test
    void qualifiedJunitAndLambdaAreRecognized() {
        var input = SOURCE.formatted("Assertions.assertTrue(zones.stream().allMatch(z -> z.startsWith(\"e\")));")
                .replace("import static org.junit.jupiter.api.Assertions.*;", "import org.junit.jupiter.api.Assertions;");
        assertEquals(EMPTY_MATCH, inspect(input).getFirst().kind());
        assertEquals(EMPTY_MATCH, inspect(input.replace("Assertions.assertTrue",
                "org.junit.jupiter.api.Assertions.assertTrue")).getFirst().kind());
    }

    @Test
    void standaloneExactNonemptyExpectationExcludesEmpty() {
        var fact = inspect(SOURCE.formatted(EXACT)).getFirst();
        assertEquals(NONEMPTY_ASSERTION, fact.kind());
        assertEquals("org.junit.jupiter.api.Assertions.assertEquals", fact.symbol());
        assertEquals(7, fact.startLine());
        assertTrue(inspect(SOURCE.formatted("assertEquals(Set.of(), zones);")).isEmpty());
        assertTrue(inspect(SOURCE.formatted("String[] items={}; assertEquals(Set.of(items), zones);")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {EXACT, "assertFalse(zones.isEmpty());", "assertTrue(!zones.isEmpty());",
            "assertTrue(zones.size() > 0);", "assertTrue(zones.size() >= 1);", "assertEquals(1, zones.size());"})
    void guardWorksBeforeOrAfterTheMatch(String guard) {
        for (var statements : List.of(guard + "\n" + MATCH, MATCH + "\n" + guard)) {
            var fact = inspect(SOURCE.formatted(statements)).stream()
                    .filter(e -> e.snippet().contains("allMatch")).findFirst().orElseThrow();
            assertEquals(NONEMPTY_ASSERTION, fact.kind());
            assertTrue(fact.detail().contains("第 " + (statements.startsWith(MATCH) ? 8 : 7) + " 行"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Set<String> rest = query(); assertFalse(rest.isEmpty());",
            "assertTrue(zones.size() >= 0);", "assertEquals(0, zones.size());",
            "if (zones.size() > 1) assertFalse(zones.isEmpty());",
            "assertFalse(zones.isEmpty()); zones.clear();", "assertTrue(zones.isEmpty());"})
    void cannotTransferProtectionAcrossObjectsBranchesOrMutation(String before) {
        var fact = inspect(SOURCE.formatted(before + "\n" + MATCH)).stream()
                .filter(e -> e.snippet().contains("allMatch")).findFirst().orElseThrow();
        assertEquals(EMPTY_MATCH, fact.kind());
    }

    @Test
    void refusesAssignmentsOtherStreamsAndOtherTestMethods() {
        assertTrue(inspect(SOURCE.formatted(EXACT + "\nzones = query();\n" + MATCH)).isEmpty());
        assertTrue(inspect(SOURCE.formatted(MATCH).replace("@Test ", "")).isEmpty());
        assertTrue(inspect(SOURCE.formatted(MATCH.replace("stream()", "stream().filter(z -> false)"))).isEmpty());
        assertTrue(inspect(SOURCE.formatted(MATCH.replace("\"east\"::equals", "null"))).isEmpty());
        assertTrue(inspect(SOURCE.formatted(MATCH.replace("\"east\"::equals", "appendZone(zones)"))).isEmpty());
        assertTrue(inspect(SOURCE.formatted(MATCH.replace("\"east\"::equals", "load()::test"))).isEmpty());
        String fake = SOURCE.formatted(MATCH).replace("Set<String> zones = query();", "Rows zones = new Rows();")
                + "class Rows { Rows stream() {return this;} boolean allMatch(java.util.function.Predicate<String> p)"
                + " {return false;} }";
        assertTrue(inspect(fake).isEmpty());
    }

    @Test
    void rejectsLookalikeAssertions() {
        String input = SOURCE.formatted(MATCH);
        assertTrue(inspect(input.replace("org.junit.jupiter.api.Assertions", "other.Assertions")).isEmpty());
        assertTrue(inspect(input.replace("org.junit.jupiter.api.Test", "other.Test")).isEmpty());
        assertTrue(inspect(input.replace("class ZoneQueryTest {", "class ZoneQueryTest { void assertTrue(boolean v){}"))
                .isEmpty());
        assertTrue(inspect(input.replace("class ZoneQueryTest {", "class ZoneQueryTest extends Helper {")
                + "class Helper { void assertTrue(boolean value) {} }").isEmpty());
        assertTrue(inspect(input.replace("import java.util.Set;", "import java.util.Set; import static other.Check.*;"))
                .isEmpty());
    }
}
