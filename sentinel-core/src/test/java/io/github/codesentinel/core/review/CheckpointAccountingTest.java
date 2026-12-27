package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.GroupReviewer;
import io.github.codesentinel.core.port.ReviewCheckpoint;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CheckpointAccountingTest {
    private static final class Store implements ReviewCheckpoint {
        private State latest;
        private int failAt, writes;

        @Override public State restore() { return latest; }

        @Override public void save(State state) {
            if (++writes == failAt) throw new UncheckedIOException(new IOException("private"));
            latest = state;
        }
    }

    private ReviewRun run(Store store, int concurrency, long limit, GroupReviewer reviewer) {
        var changes = List.of("a/A.java", "b/B.java").stream().map(path -> new ReviewSnapshot.Change(
                null, path, ReviewSnapshot.Selection.INCLUDED, null, List.of(new ReviewSnapshot.Hunk(0, 0, 1, 1)))).toList();
        var snapshot = new ReviewSnapshot("snapshot", "empty", "workspace", changes, (p, s) -> Optional.of("run();"));
        var request = new ReviewRequest(ReviewRequest.Scope.FULL, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java"),
                new ReviewRequest.Budget(concurrency, Duration.ofSeconds(5), 8, limit));
        var engine = new ReviewEngine(s -> new CodeAnalysis(s.id(), List.of(), List.of(), Map.of()), reviewer);
        return engine.review(new ReviewPlan(request, snapshot), store);
    }

    @Test void firstGroupCrashPreservesPreviousResponseAndCurrentReservation() {
        var store = new Store();
        var crash = new AtomicReference<ReviewCheckpoint.State>();
        var result = run(store, 1, 50_000, session -> {
            session.beginRequest("review", 6000);
            session.endRequest(12, 6000);
            session.beginRequest("verify", 9000);
            crash.compareAndSet(null, store.latest);
            session.endRequest(8, 9000);
            session.finish();
        });
        assertEquals(40, result.usage().chargedTokens());
        assertTrue(crash.get().completed().isEmpty());
        store.latest = crash.get();
        var resumed = run(store, 1, 9012, s -> fail("已耗尽预算"));
        assertEquals(2, resumed.usage().priorRequests());
        assertEquals(12, resumed.usage().knownTokens());
        assertEquals(1, resumed.usage().unknownRequests());
        assertEquals(9012, resumed.usage().chargedTokens());
        assertEquals(2, resumed.report().coverage().failed());
        assertEquals("总 Token 预算耗尽", resumed.usage().stopReason());
    }

    @Test void failedPreflightDoesNotDispatchOrCharge() {
        var store = new Store();
        store.failAt = 1;
        var calls = new AtomicInteger();
        var result = run(store, 1, 50_000, session -> {
            session.beginRequest("review", 9000);
            calls.incrementAndGet();
        });
        assertEquals("断点写入失败", result.usage().stopReason());
        assertEquals(0, calls.get());
        assertEquals(0, result.usage().requests());
        assertEquals(0, result.usage().outstanding());
        assertEquals(0, result.usage().chargedTokens());
        assertEquals(2, result.report().coverage().failed());
    }

    @Test void writeFailureAfterResponsePreservesPartialReportAndLastValidStore() {
        var store = new Store();
        store.failAt = 2;
        var result = run(store, 1, 50_000, session -> {
            session.beginRequest("review", 9000);
            session.endRequest(18, 9000);
            session.finish();
        });
        assertEquals("断点写入失败", result.usage().stopReason());
        assertEquals(18L, result.report().tokens());
        assertEquals(1, result.report().coverage().reviewed());
        assertEquals(1, result.report().coverage().failed());
        assertEquals(2, store.writes);
        assertTrue(store.latest.completed().isEmpty());
        assertEquals(9000, store.latest.costs().values().iterator().next().get("review").chargedTokens());
    }

    @Test void lateResponseCannotChangeSealedAccountOrOutstandingReservation() {
        var store = new Store();
        var outstanding = new AtomicReference<ReviewSession>();
        var result = run(store, 1, 50_000, session -> {
            session.beginRequest("review", 13000);
            outstanding.set(session);
            // 返回未配平的请求，触发结束时仍有在途调用的保护。
        });
        outstanding.get().endRequest(7, 13000);
        assertNull(result.report().tokens());
        assertEquals(1, result.usage().outstanding());
        assertEquals(0, result.usage().unknownRequests());
        assertEquals(13000, result.usage().chargedTokens());
        assertEquals(result.usage().phases(), result.groups().getFirst().phases());
        var resumed = run(store, 1, 13000, s -> fail("未结清调用应按原估算占用预算"));
        assertEquals(1, resumed.usage().unknownRequests());
        assertEquals(0, resumed.usage().outstanding());
        assertEquals(13000, resumed.usage().chargedTokens());
        assertEquals(0, resumed.usage().knownTokens());
    }

    @Test void concurrentReservationsAreSettledExactlyOnce() {
        var store = new Store();
        var ready = new CountDownLatch(2);
        var result = run(store, 2, 50_000, session -> {
            session.beginRequest("review", 9000);
            ready.countDown();
            if (!ready.await(2, TimeUnit.SECONDS)) throw new IllegalStateException();
            session.endRequest(17, 9000);
            session.finish();
        });
        assertEquals(2, result.report().coverage().reviewed());
        var resumed = run(store, 2, 50_000, s -> fail("已完成组不可重发"));
        assertEquals(2, resumed.usage().reusedGroups());
        assertEquals(2, resumed.usage().requests());
        assertEquals(2, resumed.usage().peak());
        assertEquals(34, resumed.usage().chargedTokens());
        assertEquals(0, resumed.usage().unknownRequests());
    }
}
