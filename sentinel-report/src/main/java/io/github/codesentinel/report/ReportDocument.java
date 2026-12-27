package io.github.codesentinel.report;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.model.ReviewSnapshot.Change;
import io.github.codesentinel.core.model.ReviewSnapshot.Side;

import java.time.Instant;
import java.util.*;

/** v1 报告的唯一投影。只在此处从冻结快照摘取证据，输出器不持有读取器或客户端。 */
public record ReportDocument(
        String schemaVersion, String runId, String createdAt, boolean example, String project, String branch,
        String scope, String base, String target, String baseSha, String headSha, String snapshotId,
        String provider, String model, String promptVersion, String rulesVersion, String parserVersion,
        double durationSeconds, String status, String recommendation, String message, Policy policy,
        Coverage coverage, ReviewReport.Risks risks, Changes changes, Summary summary,
        List<File> files, List<Issue> findings, List<ReviewRun.GroupTrace> groups, Long tokens, ReviewRun.Usage usage) {
    public record Metadata(String project, String branch, String provider, String model, String promptVersion,
                           String rulesVersion, String parserVersion, boolean example, Instant createdAt, long millis) {}
    public record Policy(String failOn, boolean blocked) {}
    public record Coverage(int total, int reviewed, int skipped, int failed) {}
    public record Changes(long added, long removed) {}
    public record Summary(int total, int included, int skipped, int failed) {}
    public record File(String path, String oldPath, String newPath, String kind, String selection, String ruleSource,
                       String status, String reason, String groupId, String degradation) {}
    public record Issue(String rule, String category, String severity, String title, String path, String side,
                        Integer line, Integer endLine, String symbol, String location, String snippet,
                        List<List<?>> diff, String fingerprint, List<String> sources, String trigger, String impact,
                        String advice, String verify, String assumption, List<String> sample) {}

    public static ReportDocument from(ReviewRun run, ReviewSnapshot snapshot, Metadata info, ReviewReport.FailOn threshold) {
        var report = run.report();
        var counts = report.coverage();
        var coverage = counts == null ? null : new Coverage(counts.total(), counts.reviewed(), counts.skipped(), counts.failed());
        var changes = new HashMap<String, Change>();
        String base = null, target = null;
        long added = 0, removed = 0;
        int included = 0, failed = 0;
        if (snapshot != null) {
            if (!snapshot.id().equals(report.snapshotId()) || snapshot.changes().size() != report.files().size()) {
                throw new IllegalArgumentException("快照与报告不一致");
            }
            base = snapshot.base();
            target = snapshot.target();
            for (var change : snapshot.changes()) {
                changes.put(change.path(), change);
                if (change.selection() == ReviewSnapshot.Selection.INCLUDED) included++;
                if (change.selection() == ReviewSnapshot.Selection.FAILED) failed++;
                for (var hunk : change.hunks()) {
                    added += hunk.newCount();
                    removed += hunk.oldCount();
                }
            }
        } else if (counts != null) throw new IllegalArgumentException("缺少报告快照");
        var files = report.files().stream().map(file -> {
            Change change = changes.get(file.path());
            return new File(file.path(), change.oldPath(), change.newPath(), lower(change.kind()), lower(change.selection()),
                    file.status() == FileOutcome.Status.SKIPPED ? "builtin" : null, lower(file.status()),
                    file.reason(), file.groupId(), file.degradation());
        }).toList();
        var issues = report.findings().stream().map(finding -> {
            var f = finding.candidate();
            var proof = finding.evidence();
            boolean rounding = finding.sources().contains(Finding.Source.RULE) && f.rule().equals("CS-JAVA-001");
            var sample = rounding ? List.of("// 十进制输入 0.1，向上保留两位",
                    "BigDecimal.valueOf(0.1).setScale(2, RoundingMode.CEILING);") : List.<String>of();
            return new Issue(f.rule(), rounding ? "金额计算" : "Java / Spring", lower(f.severity()), f.title(), f.path(), lower(f.side()),
                    finding.line(), finding.line() == null ? null : proof.endLine(), proof.symbol(), proof.detail(),
                    f.snippet(), diff(finding, changes.get(f.path()), snapshot.reader()), finding.fingerprint(),
                    finding.sources().stream().map(ReportDocument::lower).sorted().toList(), f.trigger(), f.impact(),
                    f.advice(), f.verify(), finding.assumption(), sample);
        }).toList();
        String scope = lower(report.request().scope());
        String message = switch (report.status()) {
            case EMPTY -> scope.equals("full") ? "工作区没有可纳入全量审查的 Java 文件。"
                    : counts.total() != 0 ? "全部变更已被内置规则排除。"
                    : scope.equals("staged") ? "暂存区没有待审查的变更，可用 review --preview 查看工作区。" : "工作区没有待审查的变更。";
            case PARTIAL, FAILED -> Objects.requireNonNullElse(report.snapshotFailure(), "审查未完成，请检查失败原因和预算后重试。");
            case COMPLETE -> switch (report.recommendation()) {
                case HOLD -> "审查完成，建议暂缓提交。";
                case REVIEW -> "审查完成，建议复核。";
                default -> "审查完成，未发现问题。";
            };
        };
        return new ReportDocument("1.0", report.runId(), info.createdAt().toString(), info.example(), info.project(),
                info.branch(), scope, base, target, "EMPTY_TREE".equals(base) ? null : base, null, report.snapshotId(),
                info.provider(), info.model(), info.promptVersion(), info.rulesVersion(), info.parserVersion(),
                info.millis() / 1000.0, lower(report.status()), lower(report.recommendation()), message,
                new Policy(lower(threshold), report.exitCode(threshold) == 1), coverage, report.risks(),
                counts == null ? null : new Changes(added, removed),
                counts == null ? null : new Summary(counts.total(), included, counts.skipped(), failed),
                files, issues, run.groups(), report.tokens(), run.usage());
    }

    // 展示命中区间附近的变更行。歧义时只保留原片段，不泄露核验器的临时行号。
    private static List<List<?>> diff(Finding finding, Change file, ReviewSnapshot.Reader reader) {
        if (finding.line() == null) return List.of();
        var rows = new ArrayList<List<?>>();
        boolean onNew = finding.candidate().side() == Side.NEW;
        for (var h : file.hunks()) {
            int start = onNew ? h.newStart() : h.oldStart();
            int count = onNew ? h.newCount() : h.oldCount();
            if (count == 0 || start > finding.evidence().endLine() || start + count <= finding.line()) continue;
            append(rows, reader, file.oldPath(), Side.OLD, h.oldStart(), h.oldCount(), onNew ? null : finding.line());
            append(rows, reader, file.newPath(), Side.NEW, h.newStart(), h.newCount(), onNew ? finding.line() : null);
        }
        return List.copyOf(rows);
    }

    private static void append(List<List<?>> rows, ReviewSnapshot.Reader reader, String path, Side side,
                               int start, int count, Integer focus) {
        if (count == 0) return;
        int first = focus == null ? start : Math.max(start, focus - 3);
        var lines = reader.readFile(path, side).orElseThrow().lines().skip(first - 1)
                .limit(Math.min(focus == null ? 8 : 36, start + count - first)).iterator();
        while (lines.hasNext()) {
            rows.add(Arrays.asList(side == Side.OLD ? first : null, side == Side.NEW ? first : null, lines.next()));
            first++;
        }
    }

    static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
