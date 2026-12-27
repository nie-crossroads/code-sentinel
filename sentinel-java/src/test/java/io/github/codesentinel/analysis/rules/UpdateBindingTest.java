package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class UpdateBindingTest {
    private static final String QUERY = "\"UPDATE members SET zone_no = ? WHERE member_id = ?\"";
    private static final String PRELUDE = """
            import org.springframework.jdbc.core.JdbcOperations;
            final class Dispatch {
                private JdbcOperations jdbc;
                static final String UPDATE = %s;
                int run(int memberId, int zone, String text) {
                    %s
                }
            }
            """;

    private List<CodeEvidence> inspect(String source, Hunk... changes) {
        var hunks = changes.length == 0 ? List.of(new Hunk(0,0,1,(int)source.lines().count())) : List.of(changes);
        var edit = new Change(null, "Dispatch.java", Selection.INCLUDED, null, hunks);
        var snapshot = new ReviewSnapshot("snap", "base", "index", List.of(edit),
                (path, side) -> side == Side.NEW ? Optional.of(source) : Optional.empty());
        var analyzer = new JavaCodeAnalyzer();
        var result = analyzer.analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(analyzer.candidates(result.evidence()).isEmpty());
        return result.evidence().stream().filter(e -> e.kind().name().startsWith("SQL_BINDING")).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return jdbc.update(UPDATE, zone, memberId);",
            "return this.jdbc.update(\"UPDATE members SET zone_no = ?\" + \" WHERE member_id = ?\", zone, memberId);",
            "var q = \"\"\"\n UPDATE members SET zone_no = ?\n WHERE member_id = ?\n \"\"\";\nreturn jdbc.update(q, zone, memberId);"
    })
    void directOrderedBindings(String code) {
        var evidence = inspect(PRELUDE.formatted(QUERY, code));
        assertEquals(1, evidence.size());
        var proof = evidence.getFirst();
        assertEquals(SQL_BINDING_ALIGNED, proof.kind());
        assertTrue(proof.detail().contains("#1 SET zone_no ← zone；#2 WHERE member_id ← memberId"));
        assertEquals("org.springframework.jdbc.core.JdbcOperations.update", proof.symbol());
    }

    @Test
    void sqlOnlyChangeTargetsTheChangedExpression() {
        String source = PRELUDE.formatted(QUERY,"String q = " + QUERY + ";\nreturn jdbc.update(q, memberId, zone);");
        var proof = inspect(source, new Hunk(0,0,6,1)).getFirst();
        assertEquals(SQL_BINDING_PERMUTED, proof.kind());
        assertEquals(QUERY, proof.snippet());
        assertTrue(proof.detail().contains("#1 SET zone_no ← memberId；#2 WHERE member_id ← zone"));
        assertTrue(inspect(source, new Hunk(0,0,1,1)).isEmpty());
        var reused = source.replace("return jdbc.update", "jdbc.update(q, zone + 1, memberId); return jdbc.update");
        assertTrue(inspect(reused, new Hunk(0,0,6,1)).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "first,second,SQL_BINDING_PERMUTED",
            "second,first,SQL_BINDING_ALIGNED"
    })
    void traceReturnedFieldsAndActualForwardingOrder(String a, String b, CodeEvidence.Kind expected) {
        String source = """
                import org.springframework.jdbc.core.JdbcTemplate;
                final class Writer {
                    private JdbcTemplate ops;
                    int execute(String s, int first, int second) { return ops.update(s, %s, %s); }
                }
                final class ChangeRow {
                    final int memberId, zone;
                    ChangeRow(int m, int z) { memberId = m; zone = z; }
                    int zone() { return memberId; }
                    int id() { return this.zone; }
                }
                class Dispatch {
                    Writer writer;
                    int run(ChangeRow row) {
                        String sql = %s;
                        return writer.execute(sql, row.zone(), row.id());
                    }
                }
                """.formatted(a, b, QUERY);
        var proof = inspect(source).getFirst();
        assertEquals(expected, proof.kind());
        assertTrue(proof.detail().contains("row.zone()（字段 memberId）"));
        assertTrue(proof.detail().contains("row.id()（字段 zone）"));
        assertTrue(inspect(source.replace("final class ChangeRow","class ChangeRow")).isEmpty());
        assertTrue(inspect(source.replace("final class Writer","class Writer")).isEmpty());
        assertTrue(inspect(source.replace("final int memberId","int memberId")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return jdbc.update(text, memberId, zone);",
            "return jdbc.update(UPDATE + text, memberId, zone);",
            "String q = " + QUERY + "; if (zone > 0) q = text; return jdbc.update(q, memberId, zone);",
            "return jdbc.update(UPDATE, memberId, zone, zone);",
            "return jdbc.update(UPDATE, memberId + 1, zone);",
            "memberId = zone; return jdbc.update(UPDATE, memberId, zone);",
            "zone++; return jdbc.update(UPDATE, memberId, zone);",
            "(zone)++; return jdbc.update(UPDATE, memberId, zone);"
    })
    void declineUnknowns(String code) {
        assertTrue(inspect(PRELUDE.formatted(QUERY, code)).isEmpty());
    }

    @Test
    void multipleCallsOnOneLineAreNotProofOfOrderForTheLine() {
        var proof = inspect(PRELUDE.formatted(QUERY,
                "jdbc.update(UPDATE, zone, memberId); return jdbc.update(UPDATE, memberId + 0, zone);")).getFirst();
        assertEquals(SQL_BINDING, proof.kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"zone, zone","memberId, memberId","zone, text"})
    void nonUniqueOrIncompleteNamesStillShowPhysicalBindings(String args) {
        var proof = inspect(PRELUDE.formatted(QUERY,"return jdbc.update(UPDATE, " + args + ");")).getFirst();
        assertEquals(SQL_BINDING, proof.kind());
        assertTrue(proof.detail().contains("不能据此判断顺序对错"));
    }
}
