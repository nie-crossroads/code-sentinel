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

class SemaphoreEvidenceTest {
    private static final String UNIT = """
            import java.util.concurrent.Semaphore;
            import java.util.concurrent.TimeUnit;
            class Worker {
                private final Semaphore gate = new Semaphore(3, true);
                boolean run() throws InterruptedException {
                    %s
                }
            }
            """;
    private static final String BODY = """
            boolean ok = this.gate.tryAcquire();
            try {
                if (!ok) return false;
                return true;
            } finally {
                gate.release();
            }""";

    private List<CodeEvidence> inspect(String java, int line) {
        var edit = new Change(null, "Worker.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, line, 1)));
        var snapshot = new ReviewSnapshot("fixture", "base", "index", List.of(edit),
                (path, side) -> side == Side.NEW ? Optional.of(java) : Optional.empty());
        var analyzer = new JavaCodeAnalyzer();
        var result = analyzer.analyze(snapshot);
        assertTrue(result.failures().isEmpty());
        assertTrue(analyzer.candidates(result.evidence()).isEmpty());
        return result.evidence().stream().filter(e -> e.kind().name().startsWith("PERMIT_")).toList();
    }

    private CodeEvidence fact(String body) {
        var facts = inspect(UNIT.formatted(body), 6);
        assertEquals(1, facts.size(), body);
        return facts.getFirst();
    }

    @Test
    void failedAttemptReturnsThroughFinally() {
        var evidence = inspect(UNIT.formatted(BODY), 11).getFirst();
        assertEquals(PERMIT_EXCESS, evidence.kind());
        assertEquals("Worker.gate", evidence.symbol());
        assertEquals("Worker.run()", evidence.caller());
        assertEquals("gate.release()", evidence.snippet());
        assertTrue(evidence.changed());
        assertTrue(evidence.detail().contains("返回 false 未取得许可，仍执行 finally 并释放 1"));
        assertEquals(6, fact(BODY).startLine());
        assertTrue(fact(BODY).changed());
        assertFalse(inspect(UNIT.formatted(BODY), 9).getFirst().changed());
        for (int line : List.of(7, 8)) {
            var moved = inspect(UNIT.formatted(BODY), line).getFirst();
            assertEquals(line, moved.startLine());
            assertTrue(moved.changed());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"if (ok) gate.release();", "if (ok == true) { gate.release(); }",
            "if (ok != false) this.gate.release();"})
    void sameFlagProtectsFailure(String cleanup) {
        assertEquals(PERMIT_BALANCED, fact(BODY.replace("gate.release();", cleanup)).kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (!gate.tryAcquire()) return false; try {return true;} finally {gate.release();}",
            "boolean ok = gate.tryAcquire(); if (!ok) {return false;} try {return true;} finally {gate.release();}",
            "gate.acquire(); try {return true;} finally {gate.release();}",
            "gate.acquire(2); try {return true;} finally {gate.release(2);}",
            "try {gate.acquireUninterruptibly(); return true;} finally {gate.release();}",
            "boolean ok = false; try {gate.acquire(); ok = true; return true;} finally {if (ok) gate.release();}",
            "boolean ok = false; try {ok = gate.tryAcquire(1, TimeUnit.SECONDS); return ok;} finally {if (ok) gate.release();}"})
    void honorsEarlyExitAndSuccessfulAcquisition(String code) {
        assertEquals(PERMIT_BALANCED, fact(code).kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "try {if (!gate.tryAcquire()) return false; return true;} finally {gate.release();}",
            "try {boolean ok = gate.tryAcquire(); return ok;} finally {gate.release();}",
            "boolean ok = false; try {ok = gate.tryAcquire(); return ok;} finally {gate.release();}",
            "boolean ok = gate.tryAcquire(); try {return ok;} finally {if (!ok) gate.release();}",
            "try {gate.acquire(); return true;} finally {gate.release();}",
            "gate.acquire(); try {return true;} finally {gate.release(2);}",
            "boolean ok = gate.tryAcquire(1, TimeUnit.SECONDS); try {return ok;} finally {gate.release();}"})
    void detectsExtraPermits(String code) {
        assertEquals(PERMIT_EXCESS, fact(code).kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "gate.tryAcquire(); try {return true;} finally {gate.release();}",
            "try {gate.tryAcquire(); return true;} finally {gate.release();}",
            "boolean awake = false; try {gate.acquire(); awake = true; return awake;} finally {gate.release();}",
            "try {gate.acquire(); return true;} catch (InterruptedException e) {Thread.currentThread().interrupt(); return false;} finally {gate.release();}"})
    void ignoredResultAndInterruptedPathsCanOverRelease(String code) {
        assertEquals(PERMIT_EXCESS, fact(code).kind());
    }

    @Test
    void complexRecoveryIsNotTreatedAsAPlainFailure() {
        assertTrue(inspect(UNIT.formatted("try {gate.acquire(); return true;} catch (InterruptedException e) "
                + "{recover(); return false;} finally {gate.release();}"), 6).isEmpty());
    }

    @Test
    void interruptionOnlyReachesCleanupWhenAcquireIsInside() {
        var inside = fact("try {gate.acquire(2); return true;} finally {gate.release(2);}");
        assertTrue(inside.detail().contains("InterruptedException"));
        assertFalse(inside.detail().contains("返回 false"));
        assertFalse(fact("gate.acquire(); try {return true;} finally {gate.release();}").detail().contains("InterruptedException"));
    }

    @Test
    void comparesPermitCountsAlsoForTimedTry() {
        var evidence = fact("boolean ok = gate.tryAcquire(2, 1, TimeUnit.SECONDS); try {return ok;} finally {if (ok) gate.release();}");
        assertEquals(PERMIT_SHORTFALL, evidence.kind());
        assertTrue(evidence.detail().contains("成功时获取 2，finally 释放 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Semaphore gate = new Semaphore(1);", "private Semaphore gate = new Semaphore(1);",
            "final Semaphore gate = new Semaphore(1) {};", "final Semaphore gate = init();",
            "final Semaphore gate = null;", "final Other gate = new Other();"})
    void skipsUnstableOrUnresolvedFields(String field) {
        assertTrue(inspect(UNIT.formatted(BODY).replace("private final Semaphore gate = new Semaphore(3, true);", field), 6).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ok = !ok; return true;", "gate.release(); return true;", "gate.drainPermits(); return true;",
            "Semaphore second = gate; return true;", "gate.acquire(); return true;"})
    void skipsMutationsAndMultipleOperations(String extra) {
        assertTrue(inspect(UNIT.formatted(BODY.replace("return true;", extra)), 6).isEmpty());
    }

    @Test
    void ignoresDifferentFieldsShadowingAndUnknownGuards() {
        var test = UNIT.formatted(BODY);
        assertTrue(inspect(test.replace("boolean run()", "final Semaphore b = new Semaphore(1); boolean run()")
                .replace("gate.release()", "b.release()"), 6).isEmpty());
        assertTrue(inspect(test.replace("run()", "run(Semaphore gate)"), 6).isEmpty());
        assertTrue(inspect(test.replace("gate.release()", "if (ok || flag()) gate.release()"), 6).isEmpty());
        assertTrue(inspect(test.replace("gate.release()", "if (another) gate.release()"), 6).isEmpty());
        assertTrue(inspect(test.replace("gate.release()", "gate.release(0)"), 6).isEmpty());
        assertTrue(inspect(test.replace("gate.release()", "gate.release(count)"), 6).isEmpty());
    }
}
