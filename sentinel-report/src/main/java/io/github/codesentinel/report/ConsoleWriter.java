package io.github.codesentinel.report;

import java.util.Objects;

public final class ConsoleWriter {
    public static String display(String value) {
        return value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "�");
    }

    public String render(ReportDocument r) {
        var c = r.coverage();
        var text = new StringBuilder("码哨 CodeSentinel · ").append(r.status()).append(" / ")
                .append(r.recommendation()).append("  ").append(display(r.message())).append('\n')
                .append(display(r.project())).append("  ").append(display(r.branch())).append("  ")
                .append(r.scope()).append("  耗时 ").append(r.durationSeconds()).append(" 秒\n");
        if (c == null) return text.append("快照不可用，无法统计覆盖范围。\n").toString();
        text.append("基准 ").append(r.base()).append(" → ").append(r.target()).append("  快照 ").append(r.snapshotId())
                .append("\n已审 ").append(c.reviewed()).append("/").append(c.total())
                .append("  跳过 ").append(c.skipped()).append("  失败 ").append(c.failed())
                .append("  变更 +").append(r.changes().added()).append(" / -").append(r.changes().removed())
                .append("\n高风险 ").append(r.risks().high()).append("  中风险 ").append(r.risks().medium())
                .append("  低风险 ").append(r.risks().low()).append("  failOn=").append(r.policy().failOn())
                .append(r.policy().blocked() ? "（已阻断）" : "").append('\n');
        for (var file : r.files()) {
            if (file.reason() != null || file.degradation() != null) {
                text.append(file.status()).append("  ").append(display(file.path()))
                        .append(file.ruleSource() == null ? "  " : "  内置规则 · ")
                        .append(display(Objects.toString(file.reason(), Objects.toString(file.degradation(), "")))).append('\n');
            }
        }
        for (var f : r.findings()) {
            text.append(f.severity()).append("  ").append(display(f.rule())).append("  ").append(display(f.path()))
                    .append(f.line() == null ? "（文件级，片段不唯一）" : ":" + f.line())
                    .append("  ").append(f.side()).append("  ").append(display(f.title())).append('\n')
                    .append("  条件与影响  ").append(display(f.trigger())).append("  ").append(display(f.impact())).append('\n')
                    .append("  建议与验证  ").append(display(f.advice())).append("  ").append(display(f.verify())).append('\n');
            if (f.assumption() != null) text.append("  复核  ").append(display(f.assumption())).append('\n');
        }
        var u = r.usage();
        if (u.priorRequests() > 0 || u.reusedGroups() > 0) {
            text.append("续扫复用 ").append(u.reusedGroups()).append(" 组  历史请求 ").append(u.priorRequests())
                    .append("  本轮新增 ").append(u.requests() - u.priorRequests()).append('\n');
        }
        u.phases().forEach((phase, cost) -> text.append(phase).append("  ").append(cost.requests())
                .append(" 次  已知 Token ").append(cost.knownTokens()).append("  用量未知 ").append(cost.unknownRequests()).append('\n'));
        return text.append("模型请求 ").append(r.usage().requests()).append("  Token ")
                .append(Objects.toString(r.tokens(), "未知")).append("  运行 ").append(r.runId()).append('\n').toString();
    }
}
