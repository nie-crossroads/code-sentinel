package io.github.codesentinel.analysis.spring;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class TransactionEffectsTest {
    private static final String SERVICE = """
            package billing;
            import org.springframework.transaction.annotation.*;
            import org.springframework.stereotype.Service;
            @Service
            public class Checkout {
                private final Journal journal;
                public Checkout(Journal journal) { this.journal = journal; }
                @Transactional%s
                public void complete(String order, int count) {
                    %s
                }
            }
            """;
    private static final String JOURNAL = """
            package billing;
            import org.springframework.transaction.annotation.Transactional;
            import org.springframework.transaction.annotation.Propagation;
            import org.springframework.stereotype.Component;
            @Component
            public class Journal {
                @Transactional(propagation = Propagation.REQUIRED)
                public void append(String id, long size) {}
                @Transactional(propagation = Propagation.REQUIRES_NEW)
                public void append(String id, int size) {}
                public void validate(int count) {
                    if (count < 0) throw new IllegalArgumentException("negative");
                }
            }
            """;
    private static final String VALIDATE = "journal.validate(count);";
    private static final String APPEND = "journal.append(order, count);";

    private List<CodeEvidence> effects(String entry, String dependency) {
        var files = Map.of("Checkout.java", entry, "Journal.java", dependency);
        var change = new Change(null, "Checkout.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) entry.lines().count())));
        var snapshot = new ReviewSnapshot("audit", "base", "index", List.of(change), new Reader() {
            public Set<String> paths(Side side) { return side == Side.NEW ? files.keySet() : Set.of(); }
            public Optional<String> readFile(String path, Side side) { return Optional.ofNullable(files.get(path)); }
        });
        var result = new JavaCodeAnalyzer().analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(result.evidence().stream().noneMatch(e -> e.reason() == CodeEvidence.Reason.SYNTAX));
        return result.evidence().stream().filter(e -> Set.of(TX_JOINS, TX_INDEPENDENT, TX_ROLLBACK, TX_EXCLUDED)
                .contains(e.kind())).toList();
    }

    @Test
    void bindsTheExactOverloadEvenWithOppositePropagationOnSibling() {
        var evidence = effects(SERVICE.formatted("", APPEND + "\n        this.journal.append(order, (long) count);"), JOURNAL);
        assertEquals(List.of(TX_INDEPENDENT, TX_JOINS), evidence.stream().map(CodeEvidence::kind).toList());
        assertEquals("billing.Journal.append(java.lang.String, int)", evidence.getFirst().symbol());
        assertEquals("billing.Journal.append(java.lang.String, long)", evidence.getLast().symbol());
        assertTrue(evidence.getFirst().detail().contains("REQUIRES_NEW"));
        assertTrue(evidence.getLast().detail().contains("REQUIRED"));
        assertEquals("this.journal.append(order, (long) count)", evidence.getLast().snippet());
        for (var item : evidence) {
            assertEquals(CodeEvidence.Resolution.RESOLVED, item.resolution());
            assertEquals("billing.Checkout.complete(java.lang.String, int)", item.caller());
            assertTrue(item.changed());
            assertTrue(item.detail().contains("同一事务管理器"));
        }
    }

    @Test
    void defaultRollbackCancelsPriorWritesInTheSameTransaction() {
        var results = effects(SERVICE.formatted("", "journal.append(order, (long) count);\n        " + VALIDATE), JOURNAL);
        assertEquals(List.of(TX_JOINS, TX_ROLLBACK), results.stream().map(CodeEvidence::kind).toList());
        var action = results.getLast();
        assertEquals("billing.Journal.validate(int)", action.symbol());
        assertEquals("journal.validate(count)", action.snippet());
        assertTrue(action.detail().contains("java.lang.IllegalArgumentException"));
        assertTrue(action.detail().contains("默认规则回滚"));
        assertTrue(action.detail().contains("写入会撤销"));
    }

    @Test
    void resolvesPlainSourceFilesAndClassDefaultsAcrossInjectedFields() {
        String service = SERVICE.replace("package billing;", "").formatted("",
                "journal.append(order, (long) count);\n        " + VALIDATE);
        String journal = JOURNAL.replace("package billing;", "");
        var actions = effects(service, journal);
        assertEquals(List.of(TX_JOINS, TX_ROLLBACK), actions.stream().map(CodeEvidence::kind).toList());
        assertEquals("Journal.append(java.lang.String, long)", actions.getFirst().symbol());
        assertEquals("Journal.validate(int)", actions.getLast().symbol());
        String typeRule = journal.replace("@Component", "@Component @Transactional")
                .replace("@Transactional(propagation = Propagation.REQUIRED)", "");
        assertEquals(List.of(TX_JOINS, TX_JOINS), effects(service, typeRule).stream().map(CodeEvidence::kind).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"noRollbackFor=IllegalArgumentException.class",
            "rollbackFor=Exception.class, noRollbackFor={IllegalArgumentException.class, IllegalStateException.class}",
            "noRollbackForClassName=\"java.lang.RuntimeException\""})
    void mostSpecificExclusionPermitsPartialCommit(String config) {
        var effect = effects(SERVICE.formatted("(" + config + ")", VALIDATE), JOURNAL).getFirst();
        assertEquals(TX_EXCLUDED, effect.kind());
        assertTrue(effect.detail().contains("noRollbackFor"));
        assertTrue(effect.detail().contains("可能提交"));
    }

    @Test
    void methodRulesOverrideTypeAndNearestRollbackWins() {
        String entry = SERVICE.formatted("(noRollbackFor=Exception.class, rollbackFor=IllegalArgumentException.class)",
                VALIDATE).replace("public class Checkout", "@Transactional(noRollbackFor=RuntimeException.class) public class Checkout");
        var action = effects(entry, JOURNAL).getFirst();
        assertEquals(TX_ROLLBACK, action.kind());
        assertTrue(action.detail().contains("rollbackFor"));
        assertEquals(TX_EXCLUDED, effects(entry.replace("    @Transactional(noRollbackFor=Exception.class, rollbackFor=IllegalArgumentException.class)",
                ""), JOURNAL).getFirst().kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"noRollbackFor=IllegalArgumentException.class, rollbackFor=IllegalArgumentException.class",
            "noRollbackFor=Unknown.class", "propagation=Propagation.NEVER", "propagation=Propagation.SUPPORTS",
            "propagation=Propagation.MANDATORY", "transactionManager=\"separate\"", "noRollbackForClassName=CONFIG"})
    void unresolvedOrUnsupportedEntryRulesDoNotInferRollback(String config) {
        assertTrue(effects(SERVICE.formatted("(" + config + ")", VALIDATE), JOURNAL).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"try { journal.validate(count); } catch (RuntimeException e) { }",
            "Runnable later = () -> journal.validate(count);", "journal.validate(unknown);",
            "new Journal().append(order, count);", "journal.append(order, (short) count);",
            "Journal journal = new Journal(); journal.append(order, count);",
            "journal.append(null, count);", "journal.append(order, missing());"})
    void ignoresCaughtDelayedUnresolvedOrNonFieldCalls(String call) {
        assertTrue(effects(SERVICE.formatted("", call), JOURNAL).isEmpty());
    }

    @Test
    void doesNotInferAThrowFromACatchOrFromDeclarationAlone() {
        String entry = SERVICE.formatted("", VALIDATE);
        for (var replacement : List.of("try { throw new IllegalStateException(); } catch (Exception ex) {}",
                "if (count == -1) throw new IllegalStateException(); throw new IllegalArgumentException();",
                "Runnable r = () -> { throw new RuntimeException(); };", "throw new Missing();", "")) {
            assertTrue(effects(entry, JOURNAL.replace("throw new IllegalArgumentException(\"negative\");",
                    "{ " + replacement + " }")).isEmpty());
        }
        assertTrue(effects(entry, JOURNAL.replace("public void validate(int count) {",
                "public void validate(int count) throws IllegalArgumentException {").replace(
                "if (count < 0) throw new IllegalArgumentException(\"negative\");", "")).isEmpty());
    }

    @Test
    void rejectsProxyBypassAndForeignAnnotations() {
        String entry = SERVICE.formatted("", APPEND);
        assertTrue(effects(entry.replace("public void complete", "public final void complete"), JOURNAL).isEmpty());
        assertTrue(effects(entry.replace("this.journal = journal", "this.journal = new Journal()"), JOURNAL).isEmpty());
        assertTrue(effects(entry.replace("@Service", "@Service @Async"), JOURNAL).isEmpty());
        assertTrue(effects(entry + "\n@interface Transactional {}\n", JOURNAL).isEmpty());
        assertTrue(effects(entry.replace("public class Checkout {",
                "public class Checkout { @interface Transactional {}"), JOURNAL).isEmpty());
        assertTrue(effects(entry, JOURNAL.replace("public class Journal", "public final class Journal")).isEmpty());
        assertTrue(effects(entry, JOURNAL.replace("org.springframework.transaction.annotation", "other")).isEmpty());
        assertTrue(effects(entry, JOURNAL.replace("Propagation.REQUIRES_NEW", "Propagation.NESTED")).isEmpty());
        assertTrue(effects(entry.replace(APPEND, "this.post();").replace("public Checkout",
                "@Transactional public void post() {} public Checkout"), JOURNAL).isEmpty());
    }
}
