package io.github.codesentinel.analysis.spring;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class TransactionEntryTest {
    private static final String EVENT = "org.springframework.transaction.event.";
    private static final String LISTENER = """
            package lab;
            import org.springframework.transaction.event.TransactionalEventListener;
            import org.springframework.transaction.event.TransactionPhase;
            public class Dispatch {
                @TransactionalEventListener%s
                public void send(String event) {
                    System.out.println(event);
                }
            }
            """;
    private static final String ENTRY = """
            package lab;
            import java.text.ParseException;
            import org.springframework.transaction.annotation.Transactional;
            import org.springframework.transaction.annotation.Propagation;
            public class Dispatch {
                @Transactional(%s)
                public void update(String text) throws ParseException {
                    %s
                }
            }
            """;
    private static final String MATCH = "rollbackFor = ParseException.class";
    private static final String THROW = "throw new ParseException(text, 1);";
    private static final String WRAP = """
            try {
                Integer.parseInt(text);
            } catch (NumberFormatException ex) {
                ParseException wrapped = new ParseException(text, 1);
                wrapped.initCause(ex);
                throw wrapped;
            }""";

    private List<CodeEvidence> facts(String code, int line, String... related) {
        var sources = new HashMap<String,String>();
        sources.put("Dispatch.java", code);
        for (int i = 0; i < related.length; i++) sources.put("Supporting" + i + ".java", related[i]);
        var change = new Change(null, "Dispatch.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, Math.max(1, line), line > 0 ? 1 : (int) code.lines().count())));
        var snapshot = new ReviewSnapshot("sample", "base", "head", List.of(change), new Reader() {
            public Set<String> paths(Side side) { return side == Side.NEW ? sources.keySet() : Set.of(); }
            public Optional<String> readFile(String path, Side side) { return Optional.ofNullable(sources.get(path)); }
        });
        var result = new JavaCodeAnalyzer().analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(result.evidence().stream().noneMatch(e -> e.reason() == CodeEvidence.Reason.SYNTAX));
        return result.evidence().stream().filter(e -> e.kind() == TX_AFTER_COMMIT || e.kind() == TX_BEFORE_COMMIT
                || e.kind() == TX_EXPLICIT_ROLLBACK).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "()", "(String.class)", "(phase = TransactionPhase.AFTER_COMMIT)",
            "(phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT, fallbackExecution = false)",
            "(condition = \"#event != null\")"})
    void afterCommitNeedsSuccessfulCommit(String config) {
        var result = facts(LISTENER.formatted(config), 0);
        assertEquals(1, result.size());
        var fact = result.getFirst();
        assertEquals(TX_AFTER_COMMIT, fact.kind());
        assertEquals(EVENT + "TransactionalEventListener", fact.symbol());
        assertEquals("lab.Dispatch.send(java.lang.String)", fact.caller());
        assertEquals(CodeEvidence.Resolution.RESOLVED, fact.resolution());
        assertEquals(5, fact.startLine());
        assertEquals("@TransactionalEventListener" + config, fact.snippet());
        assertTrue(fact.detail().contains("提交失败或回滚时不触发"));
    }

    @Test
    void beforeCommitCoversAChangedBodyAndDoesNotPromiseCommit() {
        var result = facts(LISTENER.formatted("(phase = TransactionPhase.BEFORE_COMMIT)"), 7);
        var fact = result.getFirst();
        assertEquals(TX_BEFORE_COMMIT, fact.kind());
        assertTrue(fact.changed());
        assertTrue(fact.detail().contains("提交前回调"));
        assertFalse(fact.detail().contains("AFTER_COMMIT"));
    }

    @Test
    void supportsQualifiedAnnotationsAndUnambiguousStaticImports() {
        String code = LISTENER.formatted("(phase = BEFORE_COMMIT)")
                .replace("import " + EVENT + "TransactionPhase;", "import static " + EVENT + "TransactionPhase.BEFORE_COMMIT;");
        assertEquals(TX_BEFORE_COMMIT, facts(code, 0).getFirst().kind());
        assertEquals(TX_BEFORE_COMMIT, facts(code.replace("TransactionPhase.BEFORE_COMMIT;", "TransactionPhase.*;"), 0)
                .getFirst().kind());
        assertTrue(facts(code.replace("public class Dispatch {", "public class Dispatch { int BEFORE_COMMIT;"), 0).isEmpty());
        assertTrue(facts(code.replace("import static " + EVENT, "import static other."), 0).isEmpty());
        String qualified = LISTENER.formatted("").replace("import " + EVENT + "TransactionalEventListener;", "")
                .replace("@TransactionalEventListener", "@" + EVENT + "TransactionalEventListener");
        assertEquals(TX_AFTER_COMMIT, facts(qualified, 0).getFirst().kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"phase = TransactionPhase.AFTER_COMPLETION", "phase = TransactionPhase.AFTER_ROLLBACK",
            "phase = other.TransactionPhase.BEFORE_COMMIT", "phase = AFTER_COMMIT", "fallbackExecution = true",
            "fallbackExecution = CONFIG", "phase = select()", "phase = UNKNOWN"})
    void unknownOrUnsupportedListenerDoesNotGiveProtection(String attribute) {
        assertTrue(facts(LISTENER.formatted("(" + attribute + ")"), 0).isEmpty());
    }

    @Test
    void ignoresShadowedTypesAndAsyncDispatch() {
        String code = LISTENER.formatted("(phase = TransactionPhase.AFTER_COMMIT)");
        assertTrue(facts(code.replace(EVENT, "other."), 0).isEmpty());
        assertTrue(facts(code.replace("@TransactionalEventListener", "@Async @TransactionalEventListener"), 0).isEmpty());
        assertTrue(facts(code + "@interface TransactionalEventListener {}", 0).isEmpty());
        assertTrue(facts(code + "enum TransactionPhase { AFTER_COMMIT }", 0).isEmpty());
        assertTrue(facts(code, 0, "package lab; @interface TransactionalEventListener {}").isEmpty());
        assertTrue(facts(code, 0, "package lab; enum TransactionPhase { AFTER_COMMIT }").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {MATCH, "rollbackFor = Exception.class",
            "rollbackFor = {java.io.IOException.class, ParseException.class}",
            "rollbackFor = ParseException.class, noRollbackFor = Exception.class"})
    void thrownWrapperWinsOverCause(String config) {
        var result = facts(ENTRY.formatted(config, WRAP), 0);
        assertEquals(1, result.size());
        var fact = result.getFirst();
        assertEquals(TX_EXPLICIT_ROLLBACK, fact.kind());
        assertEquals("java.text.ParseException", fact.symbol());
        assertEquals("lab.Dispatch.update(java.lang.String)", fact.caller());
        assertEquals("throw wrapped;", fact.snippet());
        assertTrue(fact.detail().contains("同一事务"));
        assertTrue(fact.detail().contains("独立提交"));
    }

    @Test
    void acceptsDirectCreationAndChangedRules() {
        assertEquals("java.text.ParseException", facts(ENTRY.formatted(MATCH, THROW), 0).getFirst().symbol());
        var rule = facts(ENTRY.formatted(MATCH, WRAP), 6).getFirst();
        assertTrue(rule.changed());
        assertEquals(6, rule.startLine());
        assertTrue(rule.snippet().contains("rollbackFor"));
        var inherited = ENTRY.formatted(MATCH, WRAP).replace("    @Transactional(" + MATCH + ")", "")
                .replace("public class Dispatch", "@Transactional(" + MATCH + ") public class Dispatch");
        assertEquals(TX_EXPLICIT_ROLLBACK, facts(inherited, 0).getFirst().kind());
        assertTrue(facts(inherited.replace("public void update", "@Transactional public void update"), 0).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "rollbackFor = NumberFormatException.class",
            "rollbackFor = Exception.class, noRollbackFor = ParseException.class",
            "rollbackFor = ParseException.class, noRollbackFor = ParseException.class",
            "rollbackFor = Exception.class, noRollbackForClassName = \"ParseException\"",
            "rollbackFor = Unknown.class", "rollbackFor = Exception.class, noRollbackForClassName = CONFIG",
            "rollbackFor = ParseException.class, propagation = Propagation.NOT_SUPPORTED",
            "rollbackFor = ParseException.class, propagation = Propagation.SUPPORTS",
            "rollbackFor = Exception.class, transactionManager = \"other\""})
    void noProtectionWhenExcludedOrUnknown(String config) {
        assertTrue(facts(ENTRY.formatted(config, WRAP), 0).isEmpty());
    }

    @Test
    void ignoresCaughtReassignedDeferredAndAmbiguousExceptions() {
        for (String code : List.of("return;", "try {" + THROW + "} catch (ParseException e) {}",
                "try {" + WRAP + "} catch (ParseException e) {}",
                WRAP + " finally {return;}", WRAP.replace("wrapped.initCause(ex);", "wrapped = convert(ex);"),
                WRAP.replace("new ParseException(text, 1)", "convert(ex)"),
                WRAP.replace("wrapped.initCause(ex);", "wrapped.initCause(wrapped = convert(ex));"),
                "java.util.concurrent.Callable<String> later = () -> {" + THROW + "};",
                "if (text == null) throw new IllegalStateException();" + THROW)) {
            assertTrue(facts(ENTRY.formatted(MATCH, code), 0).isEmpty(), code);
        }
        assertTrue(facts(ENTRY.formatted(MATCH, WRAP).replace("org.springframework.transaction.annotation.Transactional",
                "other.Transactional"), 0).isEmpty());
        assertTrue(facts(ENTRY.formatted(MATCH, WRAP), 0, "package lab; class ParseException extends Exception {}").isEmpty());
    }
}
