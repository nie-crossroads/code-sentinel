package io.github.codesentinel.cli;

import io.github.codesentinel.agent.SpringAiGroupReviewer;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 仅随 test-classes 编译。使用制品中的 CLI、快照、分析器、Agent 和核验流程。 */
public final class FixtureReview {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String DEFECT = "new BigDecimal(amount).setScale(2, RoundingMode.CEILING)";

    public static void main(String[] args) {
        var cli = CodeSentinel.commandLine();
        cli.setOut(new PrintWriter(System.out, true, StandardCharsets.UTF_8));
        cli.setErr(new PrintWriter(System.err, true, StandardCharsets.UTF_8));
        ReviewCommand review = cli.getSubcommands().get("review").getCommand();
        review.reviewer = new SpringAiGroupReviewer(FixtureReview::respond);
        System.exit(cli.execute(args));
    }

    private static ChatResponse respond(Prompt prompt) {
        var input = JSON.readTree(prompt.getUserMessage().getText());
        String path = input.at("/targets/0").asString();
        String snapshot = input.get("snapshotId").asString();
        String content = prompt.getInstructions().stream().map(m -> m instanceof ToolResponseMessage tool
                ? tool.getResponses().toString() : m.getText()).toList().toString();
        if (content.contains("MOCK_EXCLUDED")
                || Boolean.getBoolean("fixture.staged") && (content.contains("WORKTREE_")
                || content.contains("OnlyInWorkspace.java"))) {
            throw new IllegalStateException("模型输入包含未授权数据");
        }
        if (path.endsWith("Timeout.java")) {
            try { Thread.sleep(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage message)) {
            return reply(prompt, "readDiff", Map.of("path", path));
        }
        var last = message.getResponses().getFirst();
        if (last.name().equals("readDiff")) {
            var data = JSON.readTree(last.responseData());
            if (data.toString().contains("charge(account);")) {
                return reply(prompt, "submitFinding", Map.ofEntries(Map.entry("snapshotId", snapshot),
                        Map.entry("path", path), Map.entry("side", "new"), Map.entry("rule", "CS-REPEAT"),
                        Map.entry("snippet", "charge(account);"), Map.entry("title", "重复扣款"),
                        Map.entry("severity", "high"), Map.entry("trigger", "同一账户重复执行"),
                        Map.entry("impact", "余额减少两次"), Map.entry("advice", "增加条件检查"),
                        Map.entry("verify", "重放同一请求")));
            }
            boolean defect = data.get("first12LinesPerSide").valueStream().anyMatch(row ->
                    row.get("side").asString().equals("new") && row.get("lines").valueStream()
                            .anyMatch(line -> line.asString().contains("return " + DEFECT + ";")));
            if (defect) {
                var candidate = new LinkedHashMap<String, Object>();
                candidate.put("snapshotId", snapshot);
                candidate.put("path", path);
                candidate.put("rule", "CS-JAVA-001");
                candidate.put("severity", "medium");
                candidate.put("side", "new");
                candidate.put("title", "向上进位多收一分钱");
                candidate.put("snippet", DEFECT);
                if (data.toString().contains("class Pair")) candidate.put("symbol", "example.Pair.fee(double)");
                candidate.put("trigger", "十进制金额 0.1 以 double 传入");
                candidate.put("impact", "向上舍入得到 0.11");
                candidate.put("advice", "改用 BigDecimal.valueOf");
                candidate.put("verify", "断言结果为 0.10");
                return reply(prompt, "submitFinding", candidate);
            }
        } else if (last.name().equals("submitFinding")) {
            return reply(prompt, "resolveFinding", Map.of("decision", "confirm", "reason", "在指定输入下，未发现提前返回或其他保护"));
        }
        return reply(prompt, "finishReview", Map.of("snapshotId", snapshot));
    }

    private static ChatResponse reply(Prompt prompt, String name, Map<String, ?> payload) {
        var call = new AssistantMessage.ToolCall("id" + prompt.getInstructions().size(), "function", name,
                JSON.writeValueAsString(payload));
        var assistant = AssistantMessage.builder().toolCalls(List.of(call)).build();
        return new ChatResponse(List.of(new Generation(assistant)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(10, 5)).build());
    }
}
