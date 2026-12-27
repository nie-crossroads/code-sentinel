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
        if (input.has("addedLines")) {
            if (prompt.getInstructions().getLast() instanceof ToolResponseMessage) {
                return reply(prompt, "resolveFinding", Map.of("assessment", "violated", "decision", "confirm", "reason", "指定输入下未见保护条件", "next", "finish"));
            }
            for (var line : input.get("addedLines").properties()) {
                String code = line.getValue().asString();
                if (code.contains("return " + DEFECT + ";") || code.contains("charge(account);")) {
                    var candidate = code.contains("charge(account);") ? repeatedCharge() : amount();
                    candidate.put("line", Integer.parseInt(line.getKey()));
                    if (input.has("methods") && content.contains("class Pair"))
                        candidate.put("symbol", "example.Pair.fee(double)");
                    return reply(prompt, "submitFinding", candidate);
                }
            }
            return reply(prompt, "finishReview", Map.of("reason", "未发现错误的进位操作"));
        }
        if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage message)) {
            return reply(prompt, "readDiff", Map.of("path", path));
        }
        var last = message.getResponses().getFirst();
        if (last.name().equals("readDiff")) {
            var data = JSON.readTree(last.responseData());
            if (data.toString().contains("charge(account);")) {
                var candidate = repeatedCharge();
                candidate.putAll(Map.of("snapshotId", snapshot, "path", path, "side", "new", "snippet", "charge(account);"));
                return reply(prompt, "submitFinding", candidate);
            }
            boolean defect = data.get("first12LinesPerSide").valueStream().anyMatch(row ->
                    row.get("side").asString().equals("new") && row.get("lines").valueStream()
                            .anyMatch(line -> line.asString().contains("return " + DEFECT + ";")));
            if (defect) {
                var candidate = amount();
                candidate.put("snapshotId", snapshot);
                candidate.put("path", path);
                candidate.put("side", "new");
                candidate.put("snippet", DEFECT);
                if (data.toString().contains("class Pair")) candidate.put("symbol", "example.Pair.fee(double)");
                return reply(prompt, "submitFinding", candidate);
            }
        } else if (last.name().equals("submitFinding")) {
            return reply(prompt, "resolveFinding", Map.of("assessment", "violated", "decision", "confirm", "reason", "在指定输入下，未发现提前返回或其他保护"));
        }
        return reply(prompt, "finishReview", Map.of("snapshotId", snapshot));
    }

    private static Map<String, Object> repeatedCharge() {
        return new LinkedHashMap<>(Map.of("rule", "CS-REPEAT", "title", "重复扣款", "severity", "high",
                "trigger", "同一账户重复执行", "impact", "余额减少两次", "advice", "增加条件检查", "verify", "重放同一请求"));
    }

    private static Map<String, Object> amount() {
        return new LinkedHashMap<>(Map.of("rule", "CS-JAVA-001", "severity", "medium", "title", "向上进位多收一分钱",
                "trigger", "十进制金额 0.1 以 double 传入", "impact", "向上舍入得到 0.11",
                "advice", "改用 BigDecimal.valueOf", "verify", "断言结果为 0.10"));
    }

    private static ChatResponse reply(Prompt prompt, String name, Map<String, ?> payload) {
        var call = new AssistantMessage.ToolCall("id" + prompt.getInstructions().size(), "function", name,
                JSON.writeValueAsString(payload));
        var assistant = AssistantMessage.builder().toolCalls(List.of(call)).build();
        return new ChatResponse(List.of(new Generation(assistant)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(10, 5)).build());
    }
}
