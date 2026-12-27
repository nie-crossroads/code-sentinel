package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class MonitorEvidenceTest {
    private static final String CODE = """
            import java.util.*;
            class Ledger {
                private final Object left = new Object();
                private final Object right = new Object();
                private final List<String> rows = new ArrayList<>();
                void credit() { this.edit(this.left, right); }
                void debit() { edit(right, left); }
                private void edit(Object a, Object b) {
                    synchronized(a) {
                        synchronized(b) { rows.add("row"); }
                    }
                }
                List<String> copy() {
                    synchronized(left) { return List.copyOf(this.rows); }
                }
            }
            """;

    private List<CodeEvidence> collect(String source) {
        var change = new Change(null, "Ledger.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) source.lines().count())));
        var snapshot = new ReviewSnapshot("id", "base", "index", List.of(change), (p, s) -> Optional.of(source));
        var result = new JavaCodeAnalyzer().analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        return result.evidence().stream().filter(e -> e.kind() == CodeEvidence.Kind.MONITOR_ACCESS).toList();
    }

    @Test
    void mapsEachCallInAcquisitionOrderAndIntersectsAtTheRead() {
        var paths = collect(CODE);
        assertEquals(3, paths.size(), paths.toString());
        assertEquals(List.of(6, 7, 14), paths.stream().map(CodeEvidence::startLine).toList());
        assertTrue(paths.get(0).detail().contains("[this.left, this.right]"));
        assertTrue(paths.get(1).detail().contains("[this.right, this.left]"));
        assertTrue(paths.get(2).detail().contains("读 this.rows"));
        for (var p : paths) {
            assertEquals("Ledger.rows", p.symbol());
            assertTrue(p.detail().contains("共同锁为 [this.left]"), p.detail());
            assertTrue(p.detail().contains("有反向获取"));
            assertTrue(CODE.contains(p.snippet()));
            assertEquals(CodeEvidence.Resolution.RESOLVED, p.resolution());
        }
    }

    @Test
    void sameOrderAndOnlyOneLockOnReaderStillExcludeWrites() {
        var paths = collect(CODE.replace("edit(right, left)", "edit(left, right)"));
        assertEquals(3, paths.size());
        assertTrue(paths.get(1).detail().contains("[this.left, this.right]"));
        assertTrue(paths.stream().noneMatch(p -> p.detail().contains("有反向获取")));
        assertTrue(paths.stream().allMatch(p -> p.detail().contains("共同锁为 [this.left]")));
    }

    @Test
    void unlockedReadPreventsACommonLockClaim() {
        var paths = collect(CODE.replace("synchronized(left)", ""));
        assertEquals(3, paths.size());
        assertTrue(paths.stream().allMatch(p -> p.detail().contains("未证实共同锁")));
    }

    @Test
    void reentrantMonitorDoesNotCreateAReverseOrder() {
        String source = CODE.replace("edit(right, left)", "edit(left, right)")
                .replace("rows.add(\"row\");", "synchronized(a) { rows.add(\"row\"); }");
        var paths = collect(source);
        assertEquals(3, paths.size());
        assertTrue(paths.getFirst().detail().contains("[this.left, this.right, this.left]"));
        assertTrue(paths.stream().noneMatch(p -> p.detail().contains("有反向获取")));
    }

    @Test
    void includesCallerMonitorAndIgnoresCallsToAnUnrelatedOverload() {
        String source = CODE.replace("this.edit(this.left, right);", "synchronized(this) { this.edit(this.left, right); }")
                .replace("void debit()", "private void edit(Object a) {} void other() { edit(right); } void debit()");
        var paths = collect(source);
        assertEquals(3, paths.size());
        assertTrue(paths.getFirst().detail().contains("[this, this.left, this.right]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "final Object left|Object left",
            "synchronized(a)|a = new Object(); synchronized(a)",
            "void debit()|void debit(Object left)",
            "edit(right, left)|edit(right, new Object())",
            "edit(right, left)|new Ledger().edit(right, left)",
            "edit(right, left)|Runnable job = () -> edit(right, left)",
            "void debit()|java.util.function.BiConsumer<Object,Object> callback() { return this::edit; } void debit()",
            "private void edit|void edit"
    })
    void neverUsesDynamicOrShadowedBindingsToClaimMutualExclusion(String edit) {
        int at = edit.indexOf('|');
        var paths = collect(CODE.replace(edit.substring(0, at), edit.substring(at + 1)));
        assertTrue(paths.stream().anyMatch(p -> p.resolution() == CodeEvidence.Resolution.UNKNOWN), paths.toString());
        assertTrue(paths.stream().noneMatch(p -> p.detail().contains("共同锁为")), paths.toString());
    }
}
