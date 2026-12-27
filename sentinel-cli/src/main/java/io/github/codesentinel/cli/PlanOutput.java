package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.ReviewPlan;
import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.core.model.ReviewSnapshot;
import tools.jackson.core.json.JsonFactory;

import java.io.StringWriter;
import java.util.Locale;

import static io.github.codesentinel.core.model.ReviewSnapshot.Selection.*;

/** 仅导出清单字段，不序列化读取器、原文或运行配置。 */
record PlanOutput(ReviewPlan plan, String configurationError) {
    PlanOutput(ReviewPlan plan) {
        this(plan, null);
    }

    private boolean staged() {
        return plan.request().scope() == ReviewRequest.Scope.STAGED;
    }

    private boolean estimate() {
        return plan.request().preview() && plan.request().scope() == ReviewRequest.Scope.FULL;
    }

    /** 只估算带行号的首遍目标文本。中文按每字符一个、ASCII 按每三个字符一个粗估。 */
    private long targetTokens() {
        long units = 0;
        for (var file : plan.snapshot().changes()) {
            if (file.selection() != INCLUDED) continue;
            var source = plan.snapshot().reader().readFile(file.path(), file.side()).orElseThrow();
            for (int i = 0; i < source.length(); i++) {
                char ch = source.charAt(i);
                units += ch < 128 ? 1 : 3;
            }
            units += 6L * file.hunks().stream().mapToInt(ReviewSnapshot.Hunk::newCount).sum();
        }
        return (units + 2) / 3;
    }

    private String status() {
        if (plan.failed()) return "failed";
        if (plan.empty()) return "empty";
        return plan.request().preview() ? "preview" : "failed";
    }

    String message() {
        if (configurationError != null) return configurationError;
        if (plan.failed()) return "有文件未能冻结或生成变更范围，请检查失败原因后重试。";
        if (plan.empty()) {
            if (plan.request().scope() == ReviewRequest.Scope.FULL) return "工作区没有可纳入全量审查的 Java 文件。";
            if (!plan.snapshot().changes().isEmpty()) return "全部变更已被内置规则排除。";
            return staged() ? "暂存区没有待审查的变更，可用 review --preview 查看工作区。"
                    : "工作区没有待审查的变更。";
        }
        return plan.request().preview() ? "仅预览范围，未调用模型或生成报告。"
                : "未执行模型审查。请通过 codesentinel.local.yml 或环境变量配置模型，"
                + "确认允许外发后指定 --allow-cloud。离线可用 --preview 或 --evidence。";
    }

    String console() {
        var snapshot = plan.snapshot();
        var text = new StringBuilder("码哨 CodeSentinel · 范围清单\n");
        boolean full = plan.request().scope() == ReviewRequest.Scope.FULL;
        String base = full ? "空树（全量审查）" : snapshot.base().equals("EMPTY_TREE") ? "空树（首次提交）" : "HEAD " + snapshot.base();
        text.append("范围  ").append(base).append(" → ").append(staged() ? "暂存区" : "工作区")
                .append("\n快照  ").append(snapshot.id()).append('\n')
                .append("候选 ").append(snapshot.changes().size()).append("  纳入 ").append(plan.count(INCLUDED))
                .append("  跳过 ").append(plan.count(SKIPPED)).append("  失败 ").append(plan.count(FAILED)).append('\n');
        if (estimate()) {
            text.append("首遍目标源码粗估 ").append(targetTokens()).append(" Token，整轮停调阈值 ")
                    .append(plan.request().budget().maxTokens()).append("。未计提示、关联证据、复核、输出与重试。\n");
        }
        for (var file : snapshot.changes()) {
            text.append(switch (file.selection()) {
                case INCLUDED -> "[纳入] ";
                case SKIPPED -> "[跳过] ";
                case FAILED -> "[失败] ";
            });
            text.append(switch (file.kind()) {
                case ADDED -> full ? "源码 " : "新增 ";
                case MODIFIED -> "修改 ";
                case DELETED -> "删除 ";
                case RENAMED -> "重命名 " + display(file.oldPath()) + " → ";
            }).append(display(file.path()));
            if (file.reason() != null) {
                text.append(file.selection() == SKIPPED ? "  内置规则 · " : "  ").append(file.reason());
            }
            for (var h : file.hunks()) {
                text.append("  -").append(h.oldStart()).append(',').append(h.oldCount())
                        .append(" +").append(h.newStart()).append(',').append(h.newCount());
            }
            text.append('\n');
        }
        if (plan.empty()) text.append("empty / none  ");
        if (plan.empty() || plan.request().preview() && !plan.failed()) text.append(message()).append('\n');
        return text.toString();
    }

    static String display(String path) {
        return path.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "�");
    }

    String json() {
        ReviewSnapshot snapshot = plan.snapshot();
        var buffer = new StringWriter();
        try (var json = new JsonFactory().createGenerator(buffer)) {
            json.writeStartObject();
            json.writeStringProperty("scope", lower(plan.request().scope()));
            json.writeStringProperty("base", snapshot.base());
            json.writeStringProperty("target", snapshot.target());
            json.writeStringProperty("snapshotId", snapshot.id());
            json.writeBooleanProperty("preview", plan.request().preview());
            if (estimate()) {
                json.writeNumberProperty("estimatedTargetTokens", targetTokens());
                json.writeNumberProperty("maxTokens", plan.request().budget().maxTokens());
            }
            json.writeStringProperty("status", status());
            if (plan.empty()) json.writeStringProperty("recommendation", "none");
            else if (plan.failed() || !plan.request().preview()) json.writeStringProperty("recommendation", "incomplete");
            json.writeStringProperty("message", message());
            if (!plan.request().preview()) {
                json.writeObjectPropertyStart("coverage");
                json.writeNumberProperty("total", snapshot.changes().size());
                json.writeNumberProperty("reviewed", 0);
                json.writeNumberProperty("skipped", plan.count(SKIPPED));
                json.writeNumberProperty("failed", plan.count(INCLUDED) + plan.count(FAILED));
                json.writeEndObject();
                json.writeArrayPropertyStart("findings");
                json.writeEndArray();
            }
            json.writeObjectPropertyStart("summary");
            json.writeNumberProperty("total", snapshot.changes().size());
            json.writeNumberProperty("included", plan.count(INCLUDED));
            json.writeNumberProperty("skipped", plan.count(SKIPPED));
            json.writeNumberProperty("failed", plan.count(FAILED));
            json.writeEndObject();
            json.writeArrayPropertyStart("files");
            for (var file : snapshot.changes()) {
                json.writeStartObject();
                json.writeStringProperty("path", file.path());
                json.writeStringProperty("oldPath", file.oldPath());
                json.writeStringProperty("newPath", file.newPath());
                json.writeStringProperty("kind", lower(file.kind()));
                json.writeStringProperty("side", lower(file.side()));
                json.writeStringProperty("selection", lower(file.selection()));
                json.writeStringProperty("reason", file.reason());
                if (file.selection() == SKIPPED) json.writeStringProperty("ruleSource", "builtin");
                json.writeArrayPropertyStart("hunks");
                for (var h : file.hunks()) {
                    json.writeStartObject();
                    json.writeNumberProperty("oldStart", h.oldStart());
                    json.writeNumberProperty("oldCount", h.oldCount());
                    json.writeNumberProperty("newStart", h.newStart());
                    json.writeNumberProperty("newCount", h.newCount());
                    json.writeEndObject();
                }
                json.writeEndArray();
                json.writeEndObject();
            }
            json.writeEndArray();
            json.writeEndObject();
        }
        return buffer + "\n";
    }

    static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
