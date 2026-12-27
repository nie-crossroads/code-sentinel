package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.GroupReviewer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;

import static io.github.codesentinel.core.model.ReviewReport.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewEngineTest {
    private final AtomicLong clock = new AtomicLong();
    private java.util.function.LongSupplier ticker = clock::get;
    private static final String SOURCE = "void first() {\n  pay();\n}\nvoid second() {\n  pay();\n}";
    private ReviewRequest.Budget budget = new ReviewRequest.Budget(1, Duration.ofSeconds(5));

    private ReviewRun run(int count, GroupReviewer reviewer) {
        var changes = IntStream.rangeClosed(1, count).mapToObj(i -> new Change(null, i + ".java",
                Selection.INCLUDED, null, List.of(new Hunk(0, 0, 1, 6)))).toList();
        var snapshot = new ReviewSnapshot("snap", "base", "index", changes, (p, s) -> Optional.of(SOURCE));
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java"), budget);
        var evidence = List.of(method("first", 1), method("second", 4));
        var engine = new ReviewEngine(s -> new CodeAnalysis(s.id(), evidence, List.of(), Map.of()), reviewer, ticker);
        var result = engine.review(new ReviewPlan(request, snapshot));
        assertEquals(count, result.report().coverage().total());
        assertEquals(count, result.report().files().stream().map(FileOutcome::path).distinct().count());
        return result;
    }

    private static CodeEvidence method(String name, int line) {
        return new CodeEvidence("snap", "1.java", Side.NEW, name, name, CodeEvidence.Resolution.RESOLVED,
                CodeEvidence.Kind.METHOD, line, line + 2, true, null, CodeEvidence.Reason.NONE, "");
    }

    private static Proposal proposal(String method, Integer line) {
        return new Proposal("snap", new FindingCandidate("CS-1", FindingCandidate.Severity.HIGH,
                "重复入账", "1.java", Side.NEW, "pay();", "重复请求", "余额增加", "检查幂等键", "并发测试"), line, method);
    }

    @Test
    void a05LineHintCannotResolveAmbiguity() {
        for (Integer hint : Arrays.asList(null, 2)) {
            var run = run(1, s -> {
                s.submit(proposal(null, hint));
                s.resolve(true, "核对幂等键");
                s.finish();
            });
            var finding = run.report().findings().getFirst();
            assertNull(finding.line());
            assertEquals(CodeEvidence.Reason.AMBIGUOUS, finding.evidence().reason());
            System.out.println("A05 line=" + finding.line() + " inline=0");
        }
    }

    @Test
    void a06CombinesSourcesByMethod() {
        var run = run(1, s -> {
            s.rule(proposal("first", 2));
            s.submit(proposal("first", null));
            s.resolve(true, "已检查");
            s.submit(proposal("second", null));
            s.resolve(true, "已检查");
            s.finish();
        });
        var findings = run.report().findings();
        assertEquals(List.of(2, 5), findings.stream().map(Finding::line).toList());
        assertEquals(Set.of(Finding.Source.RULE, Finding.Source.MODEL), findings.getFirst().sources());
        assertNotEquals(findings.getFirst().fingerprint(), findings.getLast().fingerprint());
        System.out.println("A06 sources=" + findings.getFirst().sources() + " findings=" + findings.size());
    }

    @Test
    void a07TimeoutKeepsResultsAndClosesEveryFile() {
        var partial = run(2, s -> {
            s.beginRequest();
            s.endRequest(10, 0);
            if (s.group().targets().contains("1.java")) {
                s.submit(proposal("first", null));
                s.resolve(true, "已核对");
            } else clock.addAndGet(Duration.ofSeconds(6).toNanos());
            s.finish();
        });
        assertEquals(new Coverage(1, 0, 1), partial.report().coverage());
        assertEquals(1, partial.report().findings().size());
        assertEquals(Status.PARTIAL, partial.report().status());
        assertEquals(Recommendation.INCOMPLETE, partial.report().recommendation());
        assertTrue(partial.report().files().getLast().reason().contains("超时"));
        var failed = run(2, s -> s.fail("无效输出"));
        assertEquals(new Coverage(0, 0, 2), failed.report().coverage());
        assertEquals(Status.FAILED, failed.report().status());
        assertEquals(Recommendation.INCOMPLETE, failed.report().recommendation());
        System.out.println("A07 " + partial.report().coverage() + " " + partial.groups() + " allFailed=" + failed.report().coverage());
    }

    @Test
    void m02FiveGroupsWithTwoSlots() {
        budget = new ReviewRequest.Budget(2, Duration.ofSeconds(5));
        var firstPair = new CountDownLatch(2);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var run = run(5, s -> {
            s.beginRequest();
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            firstPair.countDown();
            assertTrue(firstPair.await(2, TimeUnit.SECONDS));
            active.decrementAndGet();
            s.endRequest(20, 0);
            s.finish();
        });
        assertEquals(2, peak.get());
        assertEquals(5, run.report().coverage().reviewed());
        assertEquals(100L, run.report().tokens());
        System.out.println("M02 " + run.usage());
    }

    @Test
    void m02StopsNewRequestsAndAccountsForOutstandingUsage() {
        budget = new ReviewRequest.Budget(2, Duration.ofSeconds(5), 4, 10);
        var firstPair = new CountDownLatch(2);
        var exhausted = new CountDownLatch(1);
        var run = run(5, s -> {
            s.beginRequest();
            firstPair.countDown();
            assertTrue(firstPair.await(2, TimeUnit.SECONDS));
            if (s.group().targets().contains("1.java")) {
                s.endRequest(10, 0);
                exhausted.countDown();
                s.finish();
            } else {
                assertTrue(exhausted.await(2, TimeUnit.SECONDS));
                s.endRequest(7, 0);
                s.beginRequest();
            }
        });
        assertEquals(2, run.usage().requests());
        assertEquals(1, run.usage().inFlightAtStop());
        assertEquals(7, run.usage().lateTokens());
        assertEquals(17L, run.report().tokens());
        assertEquals(4, run.report().coverage().failed());
        assertEquals(3, run.groups().stream().filter(g -> g.requests() == 0).count());
        System.out.println("M02 " + run.usage() + " " + run.groups());
    }

    @Test
    void m02RoundsAndTimeoutPreventFurtherDispatch() {
        budget = new ReviewRequest.Budget(1, Duration.ofSeconds(5), 1, 50);
        for (boolean expire : List.of(true, false)) {
            var run = run(5, s -> {
                s.beginRequest();
                s.endRequest(null, 10);
                s.submit(proposal("first", null));
                s.resolve(true, "已确认");
                if (expire) clock.addAndGet(6_000_000_000L);
                s.beginRequest();
            });
            assertEquals(1, run.usage().requests());
            assertEquals(1, run.report().findings().size());
            assertNull(run.report().tokens());
            assertEquals(5, run.report().coverage().failed());
            assertTrue(run.usage().stopReason().contains(expire ? "超时" : "轮数"));
            System.out.println("M02 " + run.usage());
        }
    }

    @Test
    void m02TimeoutDoesNotWaitOnUnresponsiveProvider() {
        ticker = System::nanoTime;
        budget = new ReviewRequest.Budget(1, Duration.ofMillis(120));
        var release = new CountDownLatch(1);
        try {
            var run = assertTimeoutPreemptively(Duration.ofSeconds(3), () -> run(2, s -> {
                s.beginRequest();
                while (release.getCount() > 0) {
                    try { release.await(); } catch (InterruptedException ignored) {}
                }
                s.endRequest(7, 0);
                s.finish();
            }));
            assertEquals(1, run.usage().outstanding());
            assertNull(run.report().tokens());
            assertEquals(2, run.report().coverage().failed());
        } finally {
            release.countDown();
        }
    }

    @Test
    void m03RejectsUnchangedCodeEvenWhenItExists() {
        var change = new Change("1.java", "1.java", Selection.INCLUDED, null, List.of(new Hunk(1, 1, 1, 1)));
        var snapshot = new ReviewSnapshot("snap", "base", "index", List.of(change), (p, s) -> Optional.of(SOURCE));
        var verifier = new EvidenceVerifier(snapshot, List.of(method("first", 1)));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(proposal("first", 2), Finding.Source.MODEL));
    }
}
