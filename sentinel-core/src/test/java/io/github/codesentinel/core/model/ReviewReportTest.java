package io.github.codesentinel.core.model;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static io.github.codesentinel.core.model.ReviewReport.Recommendation;
import static io.github.codesentinel.core.model.ReviewReport.Status;
import static org.junit.jupiter.api.Assertions.*;

class ReviewReportTest {
    private static final ReviewRequest REQUEST = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null,
            false, false, Set.of(ReviewRequest.Format.JSON), Set.of("java"),
            new ReviewRequest.Budget(1, Duration.ofSeconds(5)));
    private static final FileOutcome REVIEWED = new FileOutcome("A.java", FileOutcome.Status.REVIEWED, null, "a", null);
    private static final FileOutcome SKIPPED = new FileOutcome("B.java", FileOutcome.Status.SKIPPED, "生成物", null, null);
    private static final FileOutcome FAILED = new FileOutcome("C.java", FileOutcome.Status.FAILED, "超时", "c", null);

    private ReviewReport report(List<FileOutcome> files, Finding... findings) {
        return new ReviewReport("run", REQUEST, "snapshot", null, files, List.of(findings), null);
    }

    private Finding finding(String snapshot, String path, FindingCandidate.Severity severity) {
        var candidate = new FindingCandidate("CS-1", severity, "重复入账", path, ReviewSnapshot.Side.NEW,
                "credit();", "重复请求", "余额增加", "检查幂等键", "并发测试");
        var evidence = new CodeEvidence(snapshot, path, candidate.side(), candidate.snippet(),
                "credit", CodeEvidence.Resolution.RESOLVED);
        return new Finding(candidate, evidence, "fingerprint", null);
    }

    @Test
    void derivesCoverageAndKeepsResultsOnPartialFailure() {
        var high = finding("snapshot", "A.java", FindingCandidate.Severity.HIGH);
        var report = report(List.of(REVIEWED, SKIPPED, FAILED), high);
        assertEquals(new ReviewReport.Coverage(1, 1, 1), report.coverage());
        assertEquals(3, report.coverage().total());
        assertEquals(Status.PARTIAL, report.status());
        assertEquals(Recommendation.INCOMPLETE, report.recommendation());
        assertEquals(List.of(high), report.findings());
        assertNull(report.tokens());
        assertEquals(Status.FAILED, report(List.of(SKIPPED, FAILED)).status());
    }

    @Test
    void distinguishesEmptyFromUnknownCoverage() {
        var empty = report(List.of(SKIPPED));
        assertEquals(Status.EMPTY, empty.status());
        assertEquals(1, empty.coverage().skipped());
        assertEquals(Recommendation.NONE, report(List.of()).recommendation());
        var failure = new ReviewReport("run", REQUEST, null, "快照不可用", List.of(), List.of(), null);
        assertNull(failure.coverage());
        assertEquals(Status.FAILED, failure.status());
        assertEquals(Recommendation.INCOMPLETE, failure.recommendation());
    }

    @Test
    void riskThresholdNeverOverridesAnExecutionError() {
        var high = finding("snapshot", "A.java", FindingCandidate.Severity.HIGH);
        var medium = finding("snapshot", "A.java", FindingCandidate.Severity.MEDIUM);
        var low = finding("snapshot", "A.java", FindingCandidate.Severity.LOW);
        var complete = report(List.of(REVIEWED), high);
        assertEquals(0, complete.exitCode(ReviewReport.FailOn.NONE));
        assertEquals(1, complete.exitCode(ReviewReport.FailOn.HIGH));
        assertEquals(1, complete.exitCode(ReviewReport.FailOn.MEDIUM));
        assertEquals(2, report(List.of(REVIEWED, FAILED), high).exitCode(ReviewReport.FailOn.HIGH));
        assertEquals(0, report(List.of(REVIEWED), medium).exitCode(ReviewReport.FailOn.HIGH));
        assertEquals(1, report(List.of(REVIEWED), medium).exitCode(ReviewReport.FailOn.MEDIUM));
        assertEquals(0, report(List.of(REVIEWED), low).exitCode(ReviewReport.FailOn.MEDIUM));
        assertEquals(1, report(List.of(REVIEWED), low).exitCode(ReviewReport.FailOn.LOW));
        assertEquals(0, report(List.of(SKIPPED)).exitCode(ReviewReport.FailOn.LOW));
    }

    @Test
    void separatesCompletionFromRisk() {
        var high = finding("snapshot", "A.java", FindingCandidate.Severity.HIGH);
        var medium = finding("snapshot", "A.java", FindingCandidate.Severity.MEDIUM);
        var complete = report(List.of(REVIEWED, SKIPPED), high);
        assertEquals(Status.COMPLETE, complete.status());
        assertEquals(Recommendation.HOLD, complete.recommendation());
        assertEquals(Recommendation.REVIEW, report(List.of(REVIEWED), medium).recommendation());
        assertEquals(Recommendation.CLEAR, report(List.of(REVIEWED)).recommendation());
    }

    @Test
    void rejectsDuplicateOutcomesAndUnrelatedEvidence() {
        assertThrows(IllegalArgumentException.class, () -> report(List.of(REVIEWED, REVIEWED)));
        assertThrows(IllegalArgumentException.class, () -> report(List.of(REVIEWED),
                finding("other", "A.java", FindingCandidate.Severity.LOW)));
        assertThrows(IllegalArgumentException.class, () -> report(List.of(SKIPPED),
                finding("snapshot", "B.java", FindingCandidate.Severity.HIGH)));
        assertThrows(IllegalArgumentException.class, () -> new FileOutcome("A", FileOutcome.Status.FAILED, "", "a", null));
    }
}
