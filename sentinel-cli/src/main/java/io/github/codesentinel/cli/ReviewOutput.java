package io.github.codesentinel.cli;

import io.github.codesentinel.agent.SpringAiGroupReviewer;
import io.github.codesentinel.core.model.*;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

import static io.github.codesentinel.cli.PlanOutput.display;
import static io.github.codesentinel.cli.PlanOutput.lower;

/** P0.4 的进程输出。只投影本轮结果，不保存对话、工具原文或持久化报告。 */
record ReviewOutput(ReviewPlan plan, ReviewRun run, String provider, String model) {
    private Map<String, Long> risks() {
        var counts = new LinkedHashMap<String, Long>();
        for (var level : FindingCandidate.Severity.values()) {
            counts.put(lower(level), run.report().findings().stream().filter(f -> f.candidate().severity() == level).count());
        }
        return counts;
    }

    String console() {
        var report = run.report();
        var c = report.coverage();
        var text = new StringBuilder("码哨 CodeSentinel · ").append(lower(report.status())).append(" / ")
                .append(lower(report.recommendation())).append("\n范围  ").append(lower(report.request().scope()))
                .append("  快照 ").append(report.snapshotId()).append("\n已审 ").append(c.reviewed()).append("/")
                .append(c.total()).append("  跳过 ").append(c.skipped()).append("  失败 ").append(c.failed())
                .append("  风险 ").append(risks()).append("\n");
        for (var file : report.files()) {
            if (file.reason() != null || file.degradation() != null) {
                text.append(lower(file.status())).append("  ").append(display(file.path())).append("  ")
                        .append(display(Objects.toString(file.reason(), Objects.toString(file.degradation(), "")))).append('\n');
            }
        }
        for (var finding : report.findings()) {
            var f = finding.candidate();
            text.append(lower(f.severity())).append("  ").append(display(f.rule())).append("  ").append(display(f.path()))
                    .append(finding.line() == null ? "（文件级，片段不唯一）" : ":" + finding.line())
                    .append("  ").append(lower(f.side())).append("  ").append(display(f.title())).append('\n')
                    .append("  条件与影响  ").append(display(f.trigger())).append("  ").append(display(f.impact())).append('\n')
                    .append("  建议与验证  ").append(display(f.advice())).append("  ").append(display(f.verify())).append('\n');
            if (finding.assumption() != null) text.append("  复核  ").append(display(finding.assumption())).append('\n');
        }
        return text.append("模型请求 ").append(run.usage().requests()).append("  Token ")
                .append(Objects.toString(report.tokens(), "未知")).append('\n').toString();
    }

    String json() {
        var report = run.report();
        var c = report.coverage();
        var result = new LinkedHashMap<String, Object>();
        result.put("runId", report.runId());
        result.put("snapshotId", report.snapshotId());
        result.put("scope", lower(report.request().scope()));
        result.put("base", plan.snapshot().base());
        result.put("target", plan.snapshot().target());
        result.put("provider", provider);
        result.put("model", model);
        result.put("promptVersion", SpringAiGroupReviewer.PROMPT_VERSION);
        result.put("rulesVersion", "v1");
        result.put("parserVersion", "JavaParser 3.28.2");
        result.put("status", lower(report.status()));
        result.put("recommendation", lower(report.recommendation()));
        result.put("coverage", Map.of("total", c.total(), "reviewed", c.reviewed(), "skipped", c.skipped(), "failed", c.failed()));
        result.put("risks", risks());
        result.put("files", report.files().stream().map(f -> {
            var file = new LinkedHashMap<String, Object>();
            file.put("path", f.path());
            file.put("status", lower(f.status()));
            file.put("reason", f.reason());
            file.put("groupId", f.groupId());
            file.put("degradation", f.degradation());
            return file;
        }).toList());
        result.put("findings", report.findings().stream().map(ReviewOutput::finding).toList());
        result.put("groups", run.groups());
        result.put("tokens", report.tokens());
        result.put("usage", run.usage());
        return new JsonMapper().writeValueAsString(result) + "\n";
    }

    private static Map<String, Object> finding(Finding finding) {
        var item = new LinkedHashMap<String, Object>();
        var f = finding.candidate();
        item.put("rule", f.rule());
        item.put("severity", lower(f.severity()));
        item.put("title", f.title());
        item.put("path", f.path());
        item.put("line", finding.line());
        item.put("side", lower(f.side()));
        item.put("symbol", finding.evidence().symbol());
        item.put("location", finding.evidence().detail());
        item.put("snippet", f.snippet());
        item.put("fingerprint", finding.fingerprint());
        item.put("sources", finding.sources().stream().map(PlanOutput::lower).sorted().toList());
        item.put("trigger", f.trigger());
        item.put("impact", f.impact());
        item.put("advice", f.advice());
        item.put("verify", f.verify());
        item.put("assumption", finding.assumption());
        return item;
    }
}
