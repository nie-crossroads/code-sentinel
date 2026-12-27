package io.github.codesentinel.agent;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.GroupReviewer;
import io.github.codesentinel.core.review.ReviewSession;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static io.github.codesentinel.agent.ToolSpec.JSON;

/** 模型可以共享连接，Agent、对话、工具回调与重试状态严格按组创建。 */
public final class SpringAiGroupReviewer implements GroupReviewer {
    public static final String PROMPT_VERSION = "v1";
    private final ChatModel model;

    public SpringAiGroupReviewer(ChatModel model) { this.model = Objects.requireNonNull(model); }

    @Override
    public void review(ReviewSession session) throws Exception {
        var loop = new Loop(session, model);
        var group = session.group();
        String system = template("review") + "\n" + template("verify");
        if (group.targets().size() > 1 || session.analysis().evidence().size() > 40) {
            system += "\n" + template("plan");
            session.trace("plan", "组内规划");
        }
        var agent = ReactAgent.builder().name("sentinel").model(loop).systemPrompt(system)
                .tools(ToolSpec.ALL.stream().map(loop::callback).toList())
                .parallelToolExecution(false).wrapSyncToolsAsAsync(false).enableLogging(false).build();
        var input = new LinkedHashMap<String, Object>();
        input.put("snapshotId", session.snapshot().id());
        input.put("targets", new TreeSet<>(group.targets()));
        input.put("context", group.context().stream().sorted().limit(40).toList());
        input.put("rules", new TreeSet<>(group.rules()));
        input.put("changes", session.snapshot().changes().stream().map(c -> Map.of(
                "path", c.path(), "kind", c.kind(), "oldPath", Objects.toString(c.oldPath(), ""),
                "hunks", c.hunks().stream().limit(16).toList(), "totalHunks", c.hunks().size())).toList());
        input.put("evidence", session.analysis().evidence().stream().filter(CodeEvidence::changed)
                .filter(e -> session.group().targets().contains(e.path())).limit(32).toList());
        agent.call(new UserMessage(JSON.writeValueAsString(input)));
    }

    private static String template(String name) throws IOException {
        try (var in = SpringAiGroupReviewer.class.getResourceAsStream("/prompts/" + PROMPT_VERSION + "/" + name + ".md")) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final class Loop implements ChatModel {
        private final ReviewSession session;
        private final ChatModel model;
        private final SnapshotTools tools;
        private int invalid;
        private String retryTool;
        private boolean done;

        Loop(ReviewSession session, ChatModel model) {
            this.session = session;
            this.model = model;
            this.tools = new SnapshotTools(session);
        }

        ToolCallback callback(ToolSpec spec) {
            return new ToolCallback() {
                public ToolDefinition getToolDefinition() { return spec.definition(); }
                public String call(String input) { return invoke(spec, input); }
            };
        }

        private String invoke(ToolSpec spec, String input) {
            String name = spec.name();
            JsonNode args;
            try {
                args = spec.parse(input);
            } catch (RuntimeException malformed) {
                retryTool = name;
                invalid(name);
                return "参数格式无效，请按工具声明修正后重试同一工具。";
            }
            if (retryTool != null && !retryTool.equals(name)) {
                invalid(name);
                return "请先修正上一次无效调用。";
            }
            retryTool = null;
            try {
                String result = switch (name) {
                    case "submitFinding" -> {
                        session.submit(proposal(args));
                        yield "位置已核验。请查找反例后用 resolveFinding 复核。";
                    }
                    case "resolveFinding" -> {
                        session.resolve(args.get("decision").asString().equals("confirm"), args.get("reason").asString());
                        yield "已复核";
                    }
                    case "finishReview" -> {
                        if (!session.snapshot().id().equals(args.get("snapshotId").asString())) throw new IllegalArgumentException();
                        session.finish();
                        done = true;
                        yield "结束";
                    }
                    default -> tools.query(name, args);
                };
                session.trace(name, name.equals("resolveFinding") ? args.get("decision").asString() : "成功");
                return result;
            } catch (RuntimeException rejected) {
                if (name.equals("submitFinding") || name.equals("resolveFinding") || name.equals("finishReview")) {
                    retryTool = name;
                    invalid(name);
                    return "候选或状态无效，请核对必填字段、快照、目标、变更侧、原文与行号，重试同一工具。";
                }
                session.trace(name, "拒绝：超出组权限、范围无效或证据不可用");
                return "请求被拒绝，路径或行范围无效、超出权限或证据不可用";
            }
        }

        private static Proposal proposal(JsonNode args) {
            var candidate = new FindingCandidate(args.get("rule").asString(),
                    FindingCandidate.Severity.valueOf(args.get("severity").asString().toUpperCase(Locale.ROOT)),
                    args.get("title").asString(), args.get("path").asString(),
                    ReviewSnapshot.Side.valueOf(args.get("side").asString().toUpperCase(Locale.ROOT)),
                    args.get("snippet").asString(), args.get("trigger").asString(), args.get("impact").asString(),
                    args.get("advice").asString(), args.get("verify").asString());
            return new Proposal(args.get("snapshotId").asString(), candidate,
                    args.has("line") ? args.get("line").asInt() : null, args.path("symbol").asString(null));
        }

        private void invalid(String name) {
            session.trace(name, "无效响应");
            if (++invalid >= 2) {
                session.fail("模型输出无效，重试耗尽");
                done = true;
            }
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            while (!done) {
                ChatResponse response;
                Integer tokens = null;
                session.beginRequest();
                try {
                    response = model.call(prompt);
                    if (response != null && response.getMetadata().getUsage() != null) {
                        tokens = response.getMetadata().getUsage().getTotalTokens();
                    }
                } catch (ModelFailure failure) {
                    if (!failure.retryable()) {
                        session.stop(failure.getMessage());
                        done = true;
                    } else invalid("model");
                    continue;
                } finally {
                    session.endRequest(tokens, prompt.getContents().length() + 4096);
                }
                var message = response != null && response.getResults().size() == 1 ? response.getResult().getOutput() : null;
                if (message == null || message.getToolCalls().size() != 1) {
                    invalid("model");
                    prompt = prompt.augmentUserMessage(user -> new UserMessage(user.getText()
                            + "\n请仅调用一个声明的工具，不能用自由文本结束。"));
                    continue;
                }
                var call = message.getToolCalls().getFirst();
                var spec = ToolSpec.ALL.stream().filter(t -> t.name().equals(call.name())).findFirst();
                if (spec.isEmpty() || !"function".equals(call.type()) || call.id() == null || call.id().isBlank()) {
                    invalid("unknownTool");
                    continue;
                }
                if ("finishReview".equals(call.name())) {
                    invoke(spec.get(), call.arguments());
                    continue;
                }
                return response;
            }
            // 明确结束或已失败，无需为了退出图再调用一次供应商。
            return new ChatResponse(List.of(new Generation(new AssistantMessage("结束"))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }
    }
}
