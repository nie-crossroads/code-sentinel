package io.github.codesentinel.analysis;

import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind;
import static io.github.codesentinel.core.model.CodeEvidence.Resolution;
import static io.github.codesentinel.core.model.CodeEvidence.Reason;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class CheckedRollbackTest {
    private static final String SERVICE = """
            import java.io.*;
            import org.springframework.transaction.annotation.*;
            class Processor {
                private Journal journal;
                @Transactional%s
                public void confirm() throws %s {
                    journal.append();
                    journal.flush();
                }
            }
            """;
    private static final String JOURNAL = """
            import java.io.*;
            interface Journal {
                void append();
                void flush() throws FileNotFoundException;
            }
            """;
    private static final String FILE = "Processor.java";
    private final JavaCodeAnalyzer analyzer = new JavaCodeAnalyzer();

    private CodeAnalysis analyze(String service, String journal, Hunk... hunks) {
        var files = new HashMap<String, String>();
        files.put(FILE, service);
        if (journal != null) files.put("Journal.java", journal);
        var change = new Change(null, FILE, Selection.INCLUDED, null, hunks.length == 0
                ? List.of(new Hunk(0, 0, 1, (int) service.lines().count())) : List.of(hunks));
        var snapshot = new ReviewSnapshot("test", "base", "index", List.of(change), new Reader() {
            public Set<String> paths(Side side) { return side == Side.NEW ? files.keySet() : Set.of(); }
            public Optional<String> readFile(String path, Side side) {
                assertEquals(Side.NEW, side);
                return Optional.ofNullable(files.get(path));
            }
        });
        var result = analyzer.analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(analyzer.candidates(result.evidence()).isEmpty(), "条件性证据不能直接生成发现");
        return result;
    }

    private CodeEvidence at(CodeAnalysis result, int line) {
        return result.evidence().stream().filter(e -> e.path().equals(FILE) && e.startLine() == line
                && (e.kind() == Kind.CHECKED_ROLLBACK || e.kind() == Kind.TRANSACTION)).findFirst()
                .orElseThrow(() -> new AssertionError(result.evidence()));
    }

    @Test
    void preservesCheckedDeclarationWithoutDependencyOrDeploymentAssumptions() {
        var result = analyze(SERVICE.formatted("", "java.io.IOException"), null);
        var e = at(result, 5);
        assertEquals(Kind.CHECKED_ROLLBACK, e.kind());
        assertEquals("Processor.confirm()", e.symbol());
        assertEquals(e.symbol(), e.caller());
        assertEquals(Resolution.UNKNOWN, e.resolution());
        assertEquals(Reason.DYNAMIC, e.reason());
        assertTrue(e.detail().contains("受检异常 java.io.IOException"));
        assertTrue(e.detail().contains("Spring 默认规则不自动回滚"));
        assertTrue(e.detail().contains("先前写入可能提交"));
    }

    @Test
    void appliesNearestRuleToCheckedExceptionsFromAnotherSource() {
        String rule = "(rollbackFor = IOException.class, noRollbackFor = FileNotFoundException.class)";
        var result = analyze(SERVICE.formatted(rule, "IOException"), JOURNAL);
        assertEquals(Kind.TRANSACTION, at(result, 5).kind());
        var e = at(result, 8);
        assertEquals(Kind.CHECKED_ROLLBACK, e.kind());
        assertEquals("Journal.flush()", e.symbol());
        assertEquals("Processor.confirm()", e.caller());
        assertEquals("journal.flush()", e.snippet());
        assertTrue(e.detail().contains("受检异常 java.io.FileNotFoundException"));
        assertTrue(e.detail().contains("noRollbackFor 明确不回滚"));
        assertTrue(result.links().contains(new CodeAnalysis.Link(FILE, "Journal.java", CodeAnalysis.Relation.CALL)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"rollbackFor=IOException.class", "rollbackFor={Exception.class, Error.class}",
            "rollbackFor=Throwable.class", "rollbackForClassName=\"java.io.IOException\"",
            "noRollbackFor=Exception.class, rollbackFor=IOException.class"})
    void recognizesExplicitProtection(String rules) {
        var result = analyze(SERVICE.formatted("(" + rules + ")", "IOException"), JOURNAL);
        assertTrue(result.evidence().stream().noneMatch(e -> e.kind() == Kind.CHECKED_ROLLBACK));
        assertTrue(at(result, 8).detail().contains("rollbackFor 明确回滚"));
    }

    @Test
    void doesNotGuessRollbackWhenConfigurationConflictsOrCannotBeResolved() {
        String tie = "(rollbackFor = IOException.class, noRollbackFor = IOException.class)";
        var result = analyze(SERVICE.formatted(tie, "IOException"), JOURNAL);
        assertEquals(Kind.TRANSACTION, at(result, 8).kind());
        assertTrue(at(result, 8).detail().contains("不明确"));
        var unresolved = analyze(SERVICE.formatted("(rollbackFor = Unavailable.class)", "IOException"), JOURNAL);
        assertEquals(Kind.TRANSACTION, at(unresolved, 8).kind());
        assertEquals(Reason.MISSING_DEPENDENCY, at(unresolved, 8).reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"IllegalArgumentException", "java.lang.RuntimeException", "AssertionError", "UnknownType"})
    void ignoresUncheckedAndUnresolvedTypes(String type) {
        var result = analyze(SERVICE.formatted("", type), null);
        assertTrue(result.evidence().stream().noneMatch(e -> e.kind() == Kind.CHECKED_ROLLBACK));
    }

    @Test
    void ignoresCaughtAndWrappedCheckedCalls() {
        String method = SERVICE.formatted("", "IOException")
                .replace("journal.flush();", "try { journal.flush(); } catch(IOException e) { throw new IllegalStateException(e); }");
        var result = analyze(method, JOURNAL);
        assertTrue(result.evidence().stream().noneMatch(e -> e.kind() == Kind.CHECKED_ROLLBACK));
    }

    @Test
    void distinguishesAnExplicitNonSpringImportFromWildcardSpringImports() {
        String method = "import other.Transactional;\n" + SERVICE.formatted("", "IOException");
        assertTrue(analyze(method, JOURNAL).evidence().stream().noneMatch(e -> e.kind() == Kind.CHECKED_ROLLBACK));
    }

    @Test
    void classAnnotationIsLocationWhenOnlyTypeRuleChanges() {
        String method = SERVICE.formatted("", "IOException").replace("    @Transactional\n", "")
                .replace("class Processor", "@Transactional\nclass Processor");
        var result = analyze(method, JOURNAL, new Hunk(0, 0, 3, 1));
        var rule = at(result, 3);
        assertTrue(rule.changed());
        assertEquals(Kind.CHECKED_ROLLBACK, rule.kind());
        assertEquals("@Transactional", rule.snippet());
        assertEquals("Processor.confirm()", rule.caller());
    }

    @Test
    void declarationsWithoutExecutableEvidenceDoNotTriggerReview() {
        String method = SERVICE.formatted("", "IOException").replace("journal.append();", "").replace("journal.flush();", "");
        assertTrue(analyze(method, JOURNAL).evidence().stream().noneMatch(e -> e.kind() == Kind.CHECKED_ROLLBACK));
    }

    @ParameterizedTest
    @ValueSource(strings = {"propagation=Propagation.NEVER", "propagation=Propagation.NOT_SUPPORTED"})
    void excludesExplicitlyNonTransactionalPropagation(String setting) {
        var result = analyze(SERVICE.formatted("(" + setting + ")", "IOException"), JOURNAL);
        assertTrue(result.evidence().stream().noneMatch(e -> e.kind() == Kind.CHECKED_ROLLBACK));
    }

    @Test
    void methodAnnotationOverridesTypeRule() {
        String method = SERVICE.formatted("", "IOException").replace("class Processor",
                "@Transactional(rollbackFor=Exception.class) class Processor");
        assertEquals(Kind.CHECKED_ROLLBACK, at(analyze(method, JOURNAL), 5).kind());
        assertEquals(Kind.TRANSACTION, at(analyze(method.replace("@Transactional\n", "\n"), JOURNAL), 8).kind());
    }

    @Test
    void distinguishesUnchangedCallsFromEntryAndBodyChanges() {
        String source = SERVICE.formatted("", "IOException");
        var annotation = analyze(source, JOURNAL, new Hunk(0, 0, 5, 1));
        assertTrue(at(annotation, 5).changed());
        assertFalse(at(annotation, 8).changed());
        var body = analyze(source, JOURNAL, new Hunk(0, 0, 8, 1));
        assertTrue(at(body, 5).changed());
        assertTrue(at(body, 8).changed());
    }
}
