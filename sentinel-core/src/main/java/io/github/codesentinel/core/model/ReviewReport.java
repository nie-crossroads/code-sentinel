package io.github.codesentinel.core.model;

import java.util.HashMap;
import java.util.List;
import java.util.Objects;

/** 文件终态是覆盖数的唯一来源。快照建立失败时覆盖数未知，不能计作空变更。 */
public record ReviewReport(String runId, ReviewRequest request, String snapshotId, String snapshotFailure,
                           List<FileOutcome> files, List<Finding> findings, Long tokens) {
    public enum Status { COMPLETE, PARTIAL, FAILED, EMPTY }
    public enum Recommendation { HOLD, REVIEW, CLEAR, INCOMPLETE, NONE }
    public enum FailOn { NONE, HIGH, MEDIUM, LOW }

    public record Risks(int high, int medium, int low) {}

    public Risks risks() {
        int high = 0, medium = 0, low = 0;
        for (var finding : findings) {
            switch (finding.candidate().severity()) {
                case HIGH -> high++;
                case MEDIUM -> medium++;
                case LOW -> low++;
            }
        }
        return new Risks(high, medium, low);
    }

    /** 仅反映审查与策略。交付错误由入口统一优先返回 2。 */
    public int exitCode(FailOn threshold) {
        return switch (status()) {
            case PARTIAL, FAILED -> 2;
            case EMPTY -> 0;
            case COMPLETE -> switch (threshold) {
                case NONE -> 0;
                case HIGH -> risks().high() > 0 ? 1 : 0;
                case MEDIUM -> risks().high() + risks().medium() > 0 ? 1 : 0;
                case LOW -> findings.isEmpty() ? 0 : 1;
            };
        };
    }

    public record Coverage(int reviewed, int skipped, int failed) {
        public int total() {
            return reviewed + skipped + failed;
        }
    }

    public ReviewReport {
        Checks.text(runId, "运行标识");
        Objects.requireNonNull(request);
        files = List.copyOf(files);
        findings = List.copyOf(findings);
        if (tokens != null && tokens < 0) {
            throw new IllegalArgumentException("用量不能为负数");
        }
        if (snapshotFailure != null) {
            Checks.text(snapshotFailure, "快照失败原因");
            if (snapshotId != null || !files.isEmpty() || !findings.isEmpty()) {
                throw new IllegalArgumentException("快照建立失败，不能附带审查结果");
            }
        } else {
            Checks.text(snapshotId, "快照标识");
        }
        var paths = new HashMap<String, FileOutcome.Status>();
        for (FileOutcome file : files) {
            if (paths.put(file.path(), file.status()) != null) {
                throw new IllegalArgumentException("同一文件只能有一个终态");
            }
        }
        for (Finding finding : findings) {
            var status = paths.get(finding.evidence().path());
            if (!finding.evidence().snapshotId().equals(snapshotId) || status == null || status == FileOutcome.Status.SKIPPED) {
                throw new IllegalArgumentException("发现与报告快照或目标文件不一致");
            }
        }
    }

    public Coverage coverage() {
        if (snapshotFailure != null) return null;
        int reviewed = 0, skipped = 0, failed = 0;
        for (FileOutcome file : files) {
            switch (file.status()) {
                case REVIEWED -> reviewed++;
                case SKIPPED -> skipped++;
                case FAILED -> failed++;
            }
        }
        return new Coverage(reviewed, skipped, failed);
    }

    public Status status() {
        Coverage counts = coverage();
        if (counts == null) return Status.FAILED;
        if (counts.failed() > 0) return counts.reviewed() == 0 ? Status.FAILED : Status.PARTIAL;
        return counts.reviewed() == 0 ? Status.EMPTY : Status.COMPLETE;
    }

    public Recommendation recommendation() {
        return switch (status()) {
            case EMPTY -> Recommendation.NONE;
            case FAILED, PARTIAL -> Recommendation.INCOMPLETE;
            case COMPLETE -> {
                if (findings.isEmpty()) yield Recommendation.CLEAR;
                yield risks().high() > 0 ? Recommendation.HOLD : Recommendation.REVIEW;
            }
        };
    }
}
