package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.CodeAnalyzer;
import io.github.codesentinel.core.port.GroupReviewer;
import io.github.codesentinel.core.review.ReviewEngine;
import io.github.codesentinel.report.ReportDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CheckpointStoreTest {
    @TempDir Path home;
    private final CodeAnalyzer analyzer = snapshot -> new CodeAnalysis(snapshot.id(), List.of(), List.of(), Map.of());
    private final Set<String> calls = new LinkedHashSet<>();

    private ReviewPlan plan(String id, long limit, String... paths) {
        var changes = Arrays.stream(paths).map(path -> new ReviewSnapshot.Change(null, path, ReviewSnapshot.Selection.INCLUDED,
                null, List.of(new ReviewSnapshot.Hunk(0, 0, 1, 1)))).toList();
        var snapshot = new ReviewSnapshot(id, "EMPTY_TREE", "WORKSPACE", changes, (p, side) -> Optional.of("act();"));
        return new ReviewPlan(new ReviewRequest(ReviewRequest.Scope.FULL, null, null, false, false,
                Set.of(ReviewRequest.Format.CONSOLE), Set.of("java"),
                new ReviewRequest.Budget(1, Duration.ofMinutes(1), 8, limit)), snapshot);
    }

    private CheckpointStore open(String identity, boolean resume) throws IOException {
        return new CheckpointStore(home, Files.createDirectories(home.resolve("project")), identity, resume);
    }

    private ReviewRun run(ReviewPlan plan, boolean resume, GroupReviewer reviewer) throws IOException {
        try (var store = open("same", resume)) {
            return new ReviewEngine(analyzer, reviewer).review(plan, store);
        }
    }

    @Test void resumeVerifiesFindingAndCarriesChargesWithoutRepeatingCompletedWork() throws Exception {
        var plan = plan("original", 100, "a/A.java", "b/B.java", "c/C.java");
        var interrupted = run(plan, false, session -> {
            session.beginRequest("review");
            if (session.group().targets().contains("a/A.java")) {
                session.endRequest(12, 0);
                var issue = new FindingCandidate("CHECK", FindingCandidate.Severity.MEDIUM, "标题", "a/A.java",
                        ReviewSnapshot.Side.NEW, "act();", "触发", "影响", "建议", "验证");
                session.submit(new Proposal("original", issue, 1, null));
                session.resolve(true, "已确认");
                session.finish();
            } else {
                session.endRequest(null, 50);
                session.stop("模拟断网");
            }
        });
        assertEquals(1, interrupted.report().coverage().reviewed());
        assertEquals(62, interrupted.usage().chargedTokens());
        assertThrows(IllegalArgumentException.class, () -> run(plan("changed", 100, "a/A.java"), true,
                session -> fail("快照变化不能复用")));
        assertThrows(IllegalArgumentException.class, () -> run(plan("original", 100, "b/B.java"), true,
                session -> fail("分组变化不能复用")));
        var limited = run(plan("original", 62, "a/A.java", "b/B.java", "c/C.java"), true, session -> fail());
        assertEquals(2, limited.usage().requests());
        assertEquals(2, limited.report().coverage().failed());
        var resumed = run(plan, true, session -> {
            calls.addAll(session.group().targets());
            session.beginRequest("verify");
            session.endRequest(7, 0);
            session.finish();
        });
        assertEquals(Set.of("b/B.java", "c/C.java"), calls);
        assertEquals(interrupted.report().findings(), resumed.report().findings());
        assertEquals(3, resumed.report().coverage().reviewed());
        assertEquals(1, resumed.usage().reusedGroups());
        assertEquals(2, resumed.usage().priorRequests());
        assertEquals(4, resumed.usage().requests());
        assertEquals(4, resumed.groups().stream().mapToInt(ReviewRun.GroupTrace::requests).sum());
        assertEquals(26, resumed.usage().knownTokens());
        assertEquals(76, resumed.usage().chargedTokens());
        assertEquals(14, resumed.usage().phases().get("verify").knownTokens());
        assertEquals(1, resumed.usage().unknownRequests());
        assertNull(resumed.report().tokens());
    }

    @Test void splitParentAndSuccessfulChildAreNotResubmitted() throws Exception {
        var plan = plan("original", 200, "A.java", "B.java");
        run(plan, false, session -> {
            session.beginRequest();
            session.endRequest(10, 0);
            if (session.group().targets().size() == 2) session.failInvalidOutput();
            else if (session.group().targets().contains("A.java")) session.finish();
            else session.stop("模拟断网");
        });
        var run = run(plan, true, session -> {
            calls.addAll(session.group().targets());
            session.beginRequest("retry");
            session.endRequest(5, 0);
            session.finish();
        });
        assertEquals(Set.of("B.java"), calls);
        assertEquals(2, run.report().coverage().reviewed());
        assertEquals(3, run.groups().size());
        assertEquals(35, run.report().tokens());
        assertEquals(1, run.usage().reusedGroups());
    }

    @Test void modelSettingsRulesAndXmlArePartOfIdentity() {
        var plan = plan("original", 1000, "A.java");
        var meta = new ReportDocument.Metadata("project", "main", "server", "model", "v17-full",
                "v15", "parser", false, Instant.EPOCH, 0);
        var key = CheckpointStore.identity(plan, meta, "https://example.invalid/a", "", false);
        assertNotEquals(key, CheckpointStore.identity(plan, meta, "https://example.invalid/b", "", false));
        assertNotEquals(key, CheckpointStore.identity(plan, meta, "https://example.invalid/a", "", true));
        assertNotEquals(key, CheckpointStore.identity(plan, meta, "https://example.invalid/a", "changed", false));
        assertEquals(key, CheckpointStore.identity(plan("original", 2000, "A.java"), meta, "https://example.invalid/a", "", false));
    }

    @Test void corruptedMissingMismatchedAndLockedStateFailClosed() throws Exception {
        var plan = plan("original", 200, "Test.java");
        try (var locked = open("identity", true)) {
            assertThrows(IllegalArgumentException.class, locked::restore);
            assertThrows(IOException.class, () -> open("identity", true));
        }
        run(plan, false, session -> session.finish());
        try (var wrong = open("different", true)) {
            assertThrows(IllegalArgumentException.class, wrong::restore);
        }
        try (var files = Files.list(home.resolve(".codesentinel/checkpoints"))) {
            var data = files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
            Files.writeString(data, "BROKEN_PRIVATE_CONTENT");
            try (var corrupt = open("same", true)) {
                var ex = assertThrows(IllegalArgumentException.class, corrupt::restore);
                assertFalse(ex.toString().contains("PRIVATE"));
                corrupt.clear();
                assertFalse(Files.exists(data));
            }
        }
    }
}
