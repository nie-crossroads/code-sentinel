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

class ExceptionTypesTest {
    private static final String ENTRY = """
            package dispatch;
            import org.springframework.transaction.annotation.Transactional;
            public class Export {
                private Gateway channel;
                @Transactional%s
                public void publish() throws java.io.IOException {
                    channel.send();
                }
            }
            """;
    private static final String CONTRACT = """
            package dispatch;
            public interface Gateway {
                // 中断时抛 IllegalStateException。不可复制的文字
                // 调用方不能重试。
                void send();
            }
            """;

    private List<CodeEvidence> types(String entry, String gateway, String... extra) {
        var files = new HashMap<String, String>();
        files.put("Export.java", entry);
        files.put("Gateway.java", gateway);
        for (int i = 0; i < extra.length; i++) files.put("Related" + i + ".java", extra[i]);
        var change = new Change(null, "Export.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) entry.lines().count())));
        var snapshot = new ReviewSnapshot("id", "base", "index", List.of(change), new Reader() {
            public Set<String> paths(Side side) { return side == Side.NEW ? files.keySet() : Set.of(); }
            public Optional<String> readFile(String path, Side side) { return Optional.ofNullable(files.get(path)); }
        });
        var result = new JavaCodeAnalyzer().analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(result.evidence().stream().noneMatch(e -> e.reason() == CodeEvidence.Reason.SYNTAX));
        return result.evidence().stream().filter(e -> e.kind() == CHECKED_TYPE || e.kind() == UNCHECKED_TYPE).toList();
    }

    @Test
    void verifiesOnlyTheTypeMentionedBeforeAnInterfaceMethod() {
        var evidence = types(ENTRY.formatted(""), CONTRACT);
        assertEquals(1, evidence.size());
        var type = evidence.getFirst();
        assertEquals(UNCHECKED_TYPE, type.kind());
        assertEquals("java.lang.IllegalStateException", type.symbol());
        assertEquals("dispatch.Export.publish()", type.caller());
        assertEquals("channel.send()", type.snippet());
        assertEquals("Export.java", type.path());
        assertEquals(7, type.startLine());
        assertEquals(CodeEvidence.Reason.NONE, type.reason());
        assertTrue(type.detail().contains("RuntimeException"));
        assertTrue(type.detail().contains("默认回滚"));
        assertTrue(type.detail().contains("未证实实际抛出"));
        assertFalse(type.detail().contains("不可复制"));
    }

    @Test
    void classifiesCheckedTypesAndHonoursAnExplicitExclusion() {
        String contract = CONTRACT.replace("中断时", "IOException 或中断时");
        var facts = types(ENTRY.formatted("(noRollbackFor=IllegalStateException.class)"), contract);
        assertEquals(List.of(CHECKED_TYPE, UNCHECKED_TYPE), facts.stream().map(CodeEvidence::kind).toList());
        assertEquals("java.io.IOException", facts.getFirst().symbol());
        assertTrue(facts.getFirst().detail().contains("不自动回滚"));
        assertTrue(facts.getLast().detail().contains("noRollbackFor 明确不回滚"));
    }

    @Test
    void resolvesActualThrowsAndDirectConstructionBeforeComments() {
        String gateway = """
                package dispatch;
                import java.io.IOException;
                public class Gateway {
                    /** IOException or IllegalArgumentException */
                    public void send() throws IOException {
                        throw new IllegalArgumentException();
                    }
                }
                """;
        var facts = types(ENTRY.formatted("(rollbackFor=java.io.IOException.class)"), gateway);
        assertEquals(List.of("java.lang.IllegalArgumentException", "java.io.IOException"),
                facts.stream().map(CodeEvidence::symbol).toList());
        assertTrue(facts.getFirst().detail().contains("throw new"));
        assertTrue(facts.getLast().detail().contains("throws"));
        assertTrue(facts.getLast().detail().contains("rollbackFor 明确回滚"));
    }

    @Test
    void stillReportsVerifiedInheritanceWhenRollbackIsUnknown() {
        var type = types(ENTRY.formatted("(rollbackFor=MissingPolicy.class)"), CONTRACT).getFirst();
        assertTrue(type.detail().contains("回滚规则不明确"));
        assertEquals(UNCHECKED_TYPE, type.kind());
    }

    @Test
    void followsCustomParentClassesForBothDirectAndDeclaredExceptions() {
        String gateway = """
                package dispatch;
                public class Gateway {
                    public void send() throws TransportFailure {
                        throw new AccessFailure();
                    }
                }
                class AccessFailure extends AccessFault {}
                class AccessFault extends RuntimeException {}
                class TransportFailure extends TransportFault {}
                class TransportFault extends java.io.IOException {}
                """;
        var defaults = types(ENTRY.formatted(""), gateway);
        assertEquals(List.of("dispatch.AccessFailure", "dispatch.TransportFailure"),
                defaults.stream().map(CodeEvidence::symbol).toList());
        assertEquals(List.of(UNCHECKED_TYPE, CHECKED_TYPE), defaults.stream().map(CodeEvidence::kind).toList());
        assertTrue(defaults.getFirst().detail().contains("默认回滚"));
        assertTrue(defaults.getLast().detail().contains("不自动回滚"));

        var overrides = types(ENTRY.formatted("(rollbackFor=TransportFault.class, noRollbackFor=AccessFault.class)"), gateway);
        assertTrue(overrides.getFirst().detail().contains("noRollbackFor 明确不回滚"));
        assertTrue(overrides.getLast().detail().contains("rollbackFor 明确回滚"));
    }

    @Test
    void doesNotMistakeACustomCheckedClassForAnUncheckedJdkNamesake() {
        String gateway = """
                package dispatch;
                class Gateway {
                    // IllegalStateException
                    void send() throws java.io.IOException {
                        throw new dispatch.IllegalStateException();
                    }
                }
                class IllegalStateException extends java.io.IOException {}
                """;
        var facts = types(ENTRY.formatted(""), gateway);
        assertTrue(facts.stream().anyMatch(e -> e.symbol().equals("dispatch.IllegalStateException")
                && e.kind() == CHECKED_TYPE), facts.toString());
        assertTrue(facts.stream().noneMatch(e -> e.kind() == UNCHECKED_TYPE));
    }

    @Test
    void rejectsMissingOrAmbiguousParentChains() {
        String gateway = "package dispatch; interface Gateway { void send() throws Fault; }";
        String fault = "package dispatch; class Fault extends Problem {}";
        String checked = "package dispatch; class Problem extends java.io.IOException {}";
        String runtime = "package dispatch; class Problem extends RuntimeException {}";
        String entry = ENTRY.formatted("");
        assertTrue(types(entry, gateway, fault).isEmpty());
        assertTrue(types(entry, gateway, fault, checked, runtime).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other.IllegalStateException", "IllegalStateExceptionWrapper",
            "NotIllegalStateException", "RandomException", "com.example.IOException"})
    void doesNotInferFromSuffixesOrNonJdkNames(String text) {
        assertTrue(types(ENTRY.formatted(""), CONTRACT.replace("IllegalStateException", text)).isEmpty());
    }

    @Test
    void skipsImportedNestedOrShadowingNamesAndConflictingSnapshotDefinitions() {
        String entry = ENTRY.formatted("");
        String custom = "package dispatch; class IllegalStateException extends Exception {}";
        assertTrue(types(entry, CONTRACT, custom).isEmpty());
        assertTrue(types(entry, CONTRACT, custom, custom).isEmpty());
        assertTrue(types(entry, CONTRACT, "package java.lang; class IllegalStateException {}").isEmpty());
        assertTrue(types(entry, CONTRACT.replace("public interface", "import rival.IllegalStateException; public interface")).isEmpty());
        assertTrue(types(entry, CONTRACT.replace("public interface", "import rival.*; public interface")).isEmpty());
        assertTrue(types(entry, CONTRACT.replace("Gateway {", "Gateway { class IllegalStateException {}")).isEmpty());
        assertTrue(types(entry, CONTRACT.replace("void send", "<IllegalStateException> void send")).isEmpty());
    }

    @Test
    void skipsDetachedCommentsAndStringsAndNeverCrossesMethodBoundaries() {
        String entry = ENTRY.formatted("");
        for (String prefix : List.of("// IOException\n\n", "void other(); // IllegalStateException\n",
                "// IllegalStateException\nvoid other();\n", "// " + "x".repeat(1024) + " IOException\n",
                "// IOException\n" + "// blank\n".repeat(8))) {
            String gateway = "package dispatch; interface Gateway {\n" + prefix + "void send();\n}";
            assertTrue(types(entry, gateway).isEmpty(), prefix);
        }
        String gateway = """
                package dispatch;
                class Gateway {
                    void send() {
                        String note = "IOException";
                        Runnable later = () -> { throw new IllegalStateException(); };
                        try { throw new IllegalArgumentException(); } catch (RuntimeException ignored) {}
                    }
                }
                """;
        assertTrue(types(entry, gateway).isEmpty());
    }

    @Test
    void limitsUniqueNamesAndIgnoresCaughtOrNonTransactionalInvocations() {
        var contract = CONTRACT.replace("IllegalStateException",
                "AssertionError IOException IllegalStateException EOFException ArithmeticException");
        var facts = types(ENTRY.formatted(""), contract);
        assertEquals(4, facts.size());
        assertEquals(UNCHECKED_TYPE, facts.getFirst().kind());
        assertTrue(facts.getFirst().detail().contains("Error 体系"));
        assertTrue(types(ENTRY.formatted("").replace("@Transactional", ""), CONTRACT).isEmpty());
        assertTrue(types(ENTRY.formatted("").replace("channel.send();",
                "try { channel.send(); } catch (IllegalStateException ignored) {}"), CONTRACT).isEmpty());
    }
}
