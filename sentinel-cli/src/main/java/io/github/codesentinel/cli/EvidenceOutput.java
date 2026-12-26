package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.*;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.json.JsonFactory;

import java.io.StringWriter;
import java.util.*;

import static io.github.codesentinel.cli.PlanOutput.display;
import static io.github.codesentinel.cli.PlanOutput.lower;
import static io.github.codesentinel.core.model.ReviewSnapshot.Selection.*;

/** 仅显式选择 --evidence 时输出原文，既不调用模型，也不更新报告目录。 */
record EvidenceOutput(ReviewPlan plan, CodeAnalysis analysis, List<ReviewGroup> groups) {
    boolean failed() { return plan.failed() || !analysis.failures().isEmpty(); }

    private int failures() { return plan.count(FAILED) + analysis.failures().size(); }
    private int analyzed() { return plan.count(INCLUDED) - analysis.failures().size(); }

    private Map<String, String> excludedOrFailed() {
        var paths = new TreeMap<>(analysis.failures());
        for (var change : plan.snapshot().changes()) {
            if (change.selection() != INCLUDED) paths.put(change.path(), change.reason());
        }
        return paths;
    }

    String console() {
        var index = analysis.byGroup(plan.snapshot(), groups);
        var out = new StringBuilder("码哨 CodeSentinel · Java 静态证据（含原文，未调用模型）\n");
        out.append("快照  ").append(plan.snapshot().id()).append("  ").append(plan.snapshot().target()).append('\n')
                .append("分析 ").append(analyzed()).append("  跳过 ").append(plan.count(SKIPPED))
                .append("  失败 ").append(failures()).append('\n');
        excludedOrFailed().forEach((path, reason) -> out.append(display(path)).append("  ").append(reason).append('\n'));
        for (var group : groups) {
            out.append('\n').append(group.id()).append("  目标 ").append(display(new TreeSet<>(group.targets()).toString()))
                    .append("  上下文 ").append(display(new TreeSet<>(group.context()).toString())).append('\n');
            for (var e : index.get(group.id())) {
                out.append(e.changed() ? "* " : "  ").append(e.side()).append(' ').append(display(e.path()))
                        .append(':').append(e.startLine()).append('-').append(e.endLine()).append(' ').append(e.kind())
                        .append(' ').append(e.reason() == CodeEvidence.Reason.NONE ? "已解析" : "未知/" + e.reason())
                        .append(' ').append(display(Objects.toString(e.symbol(), ""))).append("  ")
                        .append(display(e.detail())).append('\n')
                        .append("    ").append(display(e.snippet().replaceAll("\\s+", " "))).append('\n');
            }
        }
        return out.toString();
    }

    String json() {
        var index = analysis.byGroup(plan.snapshot(), groups);
        var buffer = new StringWriter();
        try (var json = new JsonFactory().createGenerator(buffer)) {
            json.writeStartObject();
            json.writeStringProperty("snapshotId", plan.snapshot().id());
            json.writeStringProperty("scope", lower(plan.request().scope()));
            json.writeStringProperty("base", plan.snapshot().base());
            json.writeStringProperty("target", plan.snapshot().target());
            json.writeStringProperty("status", failed() ? "failed" : plan.empty() ? "empty" : "evidence");
            json.writeObjectPropertyStart("summary");
            json.writeNumberProperty("total", plan.snapshot().changes().size());
            json.writeNumberProperty("analyzed", analyzed());
            json.writeNumberProperty("skipped", plan.count(SKIPPED));
            json.writeNumberProperty("failed", failures());
            json.writeEndObject();
            json.writeArrayPropertyStart("files");
            for (var change : plan.snapshot().changes()) {
                json.writeStartObject();
                json.writeStringProperty("path", change.path());
                boolean failed = analysis.failures().containsKey(change.path()) || change.selection() == FAILED;
                json.writeStringProperty("status", failed ? "failed" : change.selection() == SKIPPED ? "skipped" : "analyzed");
                json.writeStringProperty("reason", analysis.failures().getOrDefault(change.path(), change.reason()));
                json.writeEndObject();
            }
            json.writeEndArray();
            json.writeArrayPropertyStart("groups");
            for (var group : groups) {
                json.writeStartObject();
                json.writeStringProperty("id", group.id());
                paths(json, "targets", group.targets());
                paths(json, "context", group.context());
                json.writeArrayPropertyStart("evidence");
                for (var item : index.get(group.id())) {
                    json.writeStartObject();
                    json.writeStringProperty("path", item.path());
                    json.writeStringProperty("side", lower(item.side()));
                    json.writeStringProperty("kind", lower(item.kind()));
                    json.writeNumberProperty("startLine", item.startLine());
                    json.writeNumberProperty("endLine", item.endLine());
                    json.writeBooleanProperty("changed", item.changed());
                    json.writeStringProperty("symbol", item.symbol());
                    json.writeStringProperty("caller", item.caller());
                    json.writeStringProperty("resolution", lower(item.resolution()));
                    json.writeStringProperty("reason", lower(item.reason()));
                    json.writeStringProperty("detail", item.detail());
                    json.writeStringProperty("snippet", item.snippet());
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

    private static void paths(JsonGenerator json, String key, Set<String> values) {
        json.writeArrayPropertyStart(key);
        for (String path : new TreeSet<>(values)) json.writeString(path);
        json.writeEndArray();
    }
}
