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
    public static final String PROMPT_VERSION = "v15"; // 报告和评测记录使用的内容版本，独立于资源目录名。
    public static final String FULL_PROMPT_VERSION = "v18-full";
    private final ChatModel model;

    public SpringAiGroupReviewer(ChatModel model) { this.model = Objects.requireNonNull(model); }

    @Override
    public void review(ReviewSession session) throws Exception {
        if (session.fullScan()) {
            reviewFull(session);
            return;
        }
        var evidence = session.analysis().evidence().stream().filter(CodeEvidence::changed)
                .filter(e -> session.group().targets().contains(e.path()))
                .sorted(Comparator.comparingInt(SpringAiGroupReviewer::priority)).limit(32).toList();
        var loop = new Loop(session, model, evidence, null, 0, new ServiceRetry());
        var group = session.group();
        String system = template("review") + "\n" + template("verify") + "\n"
                + template(loop.addition.isPresent() ? "direct" : "tools");
        if (group.targets().size() > 1 || session.analysis().evidence().size() > 40) {
            system += "\n" + template("plan");
            session.trace("plan", "组内规划");
        }
        var input = new LinkedHashMap<String, Object>();
        input.put("snapshotId", session.snapshot().id());
        input.put("targets", new TreeSet<>(group.targets()));
        input.put("context", group.context().stream().sorted().limit(40).toList());
        input.put("rules", new TreeSet<>(group.rules()));
        loop.addition.ifPresent(file -> {
            input.put("addedLines", file.numberedLines());
            if (!file.related().isEmpty()) input.put("relatedSources", file.related());
            if (!loop.methods.isEmpty()) input.put("methods", loop.methods.stream()
                    .map(e -> Map.of("symbol", e.symbol(), "first", e.startLine(), "last", e.endLine())).toList());
        });
        input.put("changes", session.snapshot().changes().stream().map(c -> Map.of(
                "path", c.path(), "kind", c.kind(), "oldPath", Objects.toString(c.oldPath(), ""),
                "hunks", c.hunks().stream().limit(16).toList(), "totalHunks", c.hunks().size())).toList());
        // 完整原文已提供时省去重复的声明、变更片段和普通调用，保留领域线索。
        input.put("evidence", loop.addition.isEmpty() ? evidence : evidence.stream().filter(e -> switch (e.kind()) {
            case METHOD, FIELD, TYPE, ANNOTATION, CALL, CHANGE -> false;
            default -> true;
        }).toList());
        run(loop, system, JSON.writeValueAsString(input));
    }

    private void reviewFull(ReviewSession session) throws Exception {
        List<FullReviewPart> parts;
        try {
            parts = FullReviewPart.split(session);
        } catch (IllegalArgumentException invalid) {
            session.fail("全量目标行范围不完整或单行超过分片上限");
            return;
        }
        String system = template("full");
        var retry = new ServiceRetry();
        for (int i = 0; i < parts.size(); i++) {
            if (parts.size() - i > session.remainingRequests()) {
                session.fail("剩余轮数不足以覆盖全部源码分片");
                return;
            }
            var part = parts.get(i);
            var hints = part.hints(session);
            var loop = new Loop(session, model, hints, part, parts.size() - i - 1, retry);
            session.trace("preload", "全量分片 " + (i + 1) + "/" + parts.size() + "，目标 " + part.targets().size());
            run(loop, system, part.input(session, hints));
            if (!loop.completed) return;
        }
    }

    private static void run(Loop loop, String system, String input) throws Exception {
        var agent = ReactAgent.builder().name("sentinel").model(loop).systemPrompt(system)
                .tools(loop.specs.stream().map(loop::callback).toList())
                .parallelToolExecution(false).wrapSyncToolsAsAsync(false).enableLogging(false).build();
        agent.call(new UserMessage(input));
    }

    static int priority(CodeEvidence e) {
        return switch (e.kind()) {
            case COUNTER_SYNC -> -2;
            case MAPPER_SQL, ID_COLLISION, VALIDATION_GROUPS -> -1;
            case TX_JOINS, TX_INDEPENDENT, TX_ROLLBACK, TX_EXCLUDED, PLAIN_SUBTRACTION,
                    SQL_BINDING, SQL_BINDING_ALIGNED, SQL_BINDING_PERMUTED,
                    CHECKED_TYPE, UNCHECKED_TYPE, EMPTY_MATCH, NONEMPTY_ASSERTION,
                    PERMIT_EXCESS, PERMIT_SHORTFALL, PERMIT_BALANCED,
                    DECIMAL_MAX, IGNORED_ADD, DIFFERENCE_DOWN, ABS_ADD,
                    TX_AFTER_COMMIT, TX_BEFORE_COMMIT, TX_EXPLICIT_ROLLBACK,
                    TRUNCATION, IGNORED_UPDATE, TX_EXTERNAL_EFFECT -> 0;
            case CHECKED_ROLLBACK -> Objects.equals(e.symbol(), e.caller()) ? 1 : 0;
            case ROUNDING, EXACT_DIVISION, INT_PRODUCT, INTEGER_RATIO, DECIMAL_SHIFT, INT_NARROWING,
                    EXACT_SHIFT, HALF_TIE, PLAIN_SCALE, MONITOR_ACCESS, TEST_ASSERTION, TRANSACTION, DATABASE -> 1;
            default -> 2;
        };
    }

    private static String template(String name) throws IOException {
        try (var in = SpringAiGroupReviewer.class.getResourceAsStream("/prompts/pro/" + name + ".md")) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final class Loop implements ChatModel {
        private final ReviewSession session;
        private final ChatModel model;
        private final SnapshotTools tools;
        private final Optional<CompactAddition> addition;
        private final FullReviewPart part;
        private final int followingParts;
        private final List<ToolSpec> specs;
        private final List<CodeEvidence> methods;
        private final EnumSet<EmptyReviewCheck> checks;
        private int invalid;
        private String retryTool;
        private String correction;
        private final ServiceRetry serviceRetry;
        private final List<CodeEvidence> hints;
        private List<CandidateReview> pending = List.of();
        private boolean expanded;
        private boolean checkEmptyConclusion;
        private boolean rechecking;
        private boolean done;
        private boolean completed;

        Loop(ReviewSession session, ChatModel model, List<CodeEvidence> evidence, FullReviewPart part,
             int followingParts, ServiceRetry serviceRetry) {
            this.serviceRetry = serviceRetry;
            this.hints = evidence;
            this.session = session;
            this.model = model;
            this.part = part;
            this.followingParts = followingParts;
            this.tools = new SnapshotTools(session);
            addition = part == null ? CompactAddition.from(session) : Optional.empty();
            methods = addition.filter(CompactAddition::repeated).stream()
                    .flatMap(file -> session.analysis().evidence().stream().filter(e -> e.kind() == CodeEvidence.Kind.METHOD
                            && e.path().equals(file.path()) && e.side() == ReviewSnapshot.Side.NEW && e.symbol() != null))
                    .toList();
            specs = part != null ? ToolSpec.FULL : addition.map(file -> ToolSpec.direct(file, methods.stream().map(CodeEvidence::symbol).distinct().toList()))
                    .orElse(ToolSpec.ALL);
            checks = EmptyReviewCheck.forEvidence(evidence);
            if (part != null) {
                if (evidence.stream().anyMatch(EmptyReviewCheck::persistence)) checks.add(EmptyReviewCheck.PERSISTENCE);
                if (evidence.stream().anyMatch(e -> e.kind() == CodeEvidence.Kind.COUNTER_SYNC))
                    checks.add(EmptyReviewCheck.COUNTER);
                if (evidence.stream().anyMatch(e -> e.kind() == CodeEvidence.Kind.ID_COLLISION))
                    checks.add(EmptyReviewCheck.IDENTIFIER);
                if (evidence.stream().anyMatch(e -> e.kind() == CodeEvidence.Kind.MAPPER_SQL
                        && e.detail().contains("未见外层 WHERE"))) checks.add(EmptyReviewCheck.MAPPER);
            }
            checkEmptyConclusion = !checks.isEmpty();
        }

        ToolCallback callback(ToolSpec spec) {
            return new ToolCallback() {
                public ToolDefinition getToolDefinition() { return spec.definition(); }
                public String call(String input) { return invoke(activeSpec(spec), input); }
            };
        }

        private ToolSpec activeSpec(ToolSpec spec) {
            return pending.size() > 1 && spec.name().equals("resolveFinding") ? ToolSpec.BATCH_RESOLVE : spec;
        }

        private String invoke(ToolSpec spec, String input) {
            String name = spec.name();
            JsonNode args;
            try {
                args = spec.parse(input);
            } catch (RuntimeException malformed) {
                retryTool = name;
                return invalid(name, malformed instanceof ToolSpec.InvalidField field
                        ? field.getMessage() : "参数必须是单个完整的 JSON 对象");
            }
            retryTool = null;
            try {
                String result = switch (name) {
                    case "submitFinding" -> submit(args);
                    case "resolveFinding" -> resolve(args);
                    case "expandContext" -> {
                        expanded = true;
                        yield "恢复完整分片";
                    }
                    case "finishReview" -> {
                        if (part == null && addition.isEmpty() && !session.snapshot().id().equals(args.get("snapshotId").asString()))
                            throw new IllegalArgumentException();
                        // 首次空结论与静态线索不一致时，再核对一次。允许确认无风险，不强制提交。
                        if (recheckEmpty()) yield "复核空结论";
                        finish();
                        yield "结束";
                    }
                    default -> tools.query(name, args);
                };
                if (!name.equals("resolveFinding") && !name.equals("finishReview")) session.trace(name, "成功");
                return result;
            } catch (RuntimeException rejected) {
                if (name.equals("submitFinding") || name.equals("resolveFinding") || name.equals("finishReview")) {
                    retryTool = name;
                    if (part != null) return invalid(name, "核对本片 targets 的 file 编号和非空行号 line，不引用关联文件");
                    return invalid(name, addition.isPresent() ? "核对非空行号与方法范围，仅在同文消歧时填写完全对应的 symbol，否则省略"
                            : "核对快照、目标、变更侧与逐字引文，无法确定时省略 line 和 symbol");
                }
                session.trace(name, "拒绝：超出组权限、范围无效或证据不可用");
                return "请求被拒绝，路径或行范围无效、超出权限或证据不可用";
            }
        }

        private String submit(JsonNode args) {
            var rows = new ArrayList<JsonNode>();
            rows.add(args);
            if (args.has("additional")) args.get("additional").forEach(rows::add);
            var checked = new ArrayList<CandidateReview>();
            var seen = new HashSet<String>();
            var feedback = new ArrayList<String>();
            for (int index = 0; index < rows.size(); index++) {
                var row = rows.get(index);
                var proposal = proposal(row);
                var finding = session.validate(proposal);
                // 只有同一批、同一确定位置的相同指纹才跳过重复复核。模糊行不参与去重。
                if (finding.line() != null && !seen.add(finding.fingerprint())) continue;
                var review = CandidateReview.bind(proposal, finding, session.analysis().evidence());
                checked.add(review);
                if (rows.size() > 1) feedback.add("编号 " + checked.size() + "（提交序号 " + (index + 1) + "）"
                        + review.feedback(session.analysis().evidence()));
            }
            session.submit(checked.getFirst().proposal());
            pending = List.copyOf(checked);
            expanded = false;
            rechecking = false;
            if (!checks.contains(EmptyReviewCheck.PERMITS) && !checks.contains(EmptyReviewCheck.DECIMAL)
                    && !checks.contains(EmptyReviewCheck.PERSISTENCE) && !checks.contains(EmptyReviewCheck.IDENTIFIER)
                    && !checks.contains(EmptyReviewCheck.MAPPER) && !checks.contains(EmptyReviewCheck.COUNTER))
                checkEmptyConclusion = false;
            if (rows.size() == 1) return pending.getFirst().feedback(session.analysis().evidence());
            int duplicates = rows.size() - pending.size();
            session.trace("batch", "待复核 " + pending.size() + " 条，合并重复 " + duplicates + " 条");
            return "按去重后编号复核，共 " + pending.size() + " 条。\n" + String.join("\n", feedback);
        }

        private String resolve(JsonNode args) {
            var decisions = new ArrayList<JsonNode>();
            decisions.add(args);
            if (args.has("additional")) args.get("additional").forEach(decisions::add);
            for (int i = 0; i < pending.size(); i++) {
                if (decisions.size() != pending.size() || i > 0 && decisions.get(i).get("id").asInt() != i + 1) {
                    retryTool = "resolveFinding";
                    return invalid(retryTool, "各候选必须逐条复核。主项为编号 1，additional 从 id=2 连续列至 "
                            + pending.size() + "，不得遗漏、重复或乱序");
                }
                String conflict = pending.get(i).conflict(decisions.get(i));
                if (conflict != null) {
                    retryTool = "resolveFinding";
                    return invalid(retryTool, "编号 " + (i + 1) + " " + conflict);
                }
            }
            for (int i = 0; i < pending.size(); i++) {
                var decision = decisions.get(i);
                if (i > 0) session.submit(pending.get(i).proposal());
                boolean confirm = decision.get("decision").asString().equals("confirm");
                session.resolve(confirm, decision.get("reason").asString());
                if (confirm) checkEmptyConclusion = false;
                session.trace("resolveFinding", confirm ? "confirm" : "withdraw");
            }
            pending = List.of();
            if ("finish".equals(args.path("next").asString("")) && !recheckEmpty()) finish();
            if (rechecking) return "该候选已撤回。请继续核对" + checks.iterator().next().label + "。";
            return part == null ? "已复核" : "已复核。剩余独立问题合批提交，最多 4 条，不重复已判定的路径。";
        }

        private boolean recheckEmpty() {
            if (!checkEmptyConclusion || !session.canRecheck() || session.remainingRequests() - followingParts < 2)
                return false;
            checkEmptyConclusion = false;
            rechecking = true;
            session.trace("recheck", checks.iterator().next().label);
            return true;
        }

        private void finish() {
            if (followingParts == 0) session.finish();
            else session.trace("finishPart", "本片已完成");
            completed = true;
            done = true;
        }

        private Proposal proposal(JsonNode args) {
            String rule = args.get("rule").asString();
            Integer line = args.has("line") ? args.get("line").asInt() : null;
            String path, snippet;
            var side = ReviewSnapshot.Side.NEW;
            String snapshotId = session.snapshot().id();
            if (part != null) {
                var source = part.target(args.get("file").asInt(), line);
                path = source.path();
                snippet = CompactAddition.snippet(path, source.lines().get(line - source.first()), line, rule, session.analysis().evidence());
            } else if (addition.isPresent()) {
                path = addition.get().path();
                snippet = addition.get().snippet(line, rule, session.analysis().evidence());
            } else {
                path = args.get("path").asString();
                side = ReviewSnapshot.Side.valueOf(args.get("side").asString().toUpperCase(Locale.ROOT));
                snippet = args.get("snippet").asString();
                snapshotId = args.get("snapshotId").asString();
            }
            var candidate = new FindingCandidate(rule,
                    FindingCandidate.Severity.valueOf(args.get("severity").asString().toUpperCase(Locale.ROOT)),
                    args.get("title").asString(), path, side, snippet, args.get("trigger").asString(), args.get("impact").asString(),
                    args.get("advice").asString(), args.get("verify").asString());
            return new Proposal(snapshotId, candidate, line, args.path("symbol").asString(null));
        }

        private String invalid(String name, String diagnostic) {
            session.trace(name, "无效响应：" + diagnostic);
            correction = diagnostic + "。请按声明重新调用" + (retryTool == null ? "一个工具" : retryTool) + "。";
            if (++invalid >= 2) {
                session.failInvalidOutput();
                done = true;
            }
            return correction;
        }

        private ToolPrompt turn(Prompt prompt) {
            boolean pending = session.hasPending();
            int left = session.remainingRequests();
            boolean batch = this.pending.size() > 1;
            boolean compact = false;
            // 可选的复核、展开不能挤占后续分片至少一次通读的轮次。
            if (part != null && pending && !expanded && left - followingParts > 1 && retryTool == null
                    && prompt.getUserMessage().getText().length() > 2048) {
                String input = part.input(session, hints, this.pending);
                if (input.length() + 1024 < prompt.getUserMessage().getText().length()) {
                    var instructions = new ArrayList<>(prompt.getInstructions());
                    instructions.set(instructions.indexOf(prompt.getUserMessage()), new UserMessage(input));
                    prompt = new Prompt(instructions, prompt.getOptions());
                    session.trace("compact", "复核保留候选与直接关联方法");
                    compact = true;
                }
            }
            boolean canExpand = compact;
            var available = specs.stream().filter(spec -> switch (spec.name()) {
                case "submitFinding", "finishReview" -> !pending;
                case "resolveFinding" -> pending;
                case "expandContext" -> canExpand || pending && "expandContext".equals(retryTool);
                default -> true;
            }).filter(spec -> retryTool == null || spec.name().equals(retryTool))
                    .map(this::activeSpec).toList();
            String reminder = left <= 3 ? "\n含本轮仅剩 " + left + " 次调用。" : "";
            if (pending) {
                reminder += "\n候选仍待复核。复核工具名为 resolveFinding，填写 reason、assessment、decision。"
                        + "审完时在同一次调用中填 next=finish。不要再次提交或另调结束工具。";
                if (batch) reminder += "\n本批共 " + this.pending.size()
                        + " 条，复核编号 1 后，additional 按顺序填写编号 2 起每条的 id、reason、assessment、decision。";
                if (compact) reminder += "\n这是复核摘要。完整分片已在发现阶段提供，如需检查省略方法、调用链或反例，"
                        + "先调用 expandContext 恢复本片原文。不能根据省略部分缺失推断问题。";
            } else if (left <= 3 && retryTool == null) {
                reminder += "审完无待决候选时调用 finishReview。";
            }
            if (rechecking) {
                reminder += "\n请独立复核初步空结论。";
                for (var item : checks) reminder += item.prompt;
                reminder += "有合法违约路径才提交候选。已保护或证据不足时仍调用 finishReview。";
            }
            if (correction != null) reminder += "\n上轮无效。" + correction
                    + "本轮可选工具仅有 " + available.stream().map(ToolSpec::name).toList() + "。";
            correction = null;
            return new ToolPrompt(reminder.isEmpty() ? prompt
                    : prompt.augmentSystemMessage(prompt.getSystemMessage().getText() + reminder), available);
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            while (!done) {
                String phase = correction != null ? "retry" : session.hasPending() ? "verify" : rechecking ? "recheck" : "review";
                var turn = turn(prompt);
                ChatResponse response;
                try {
                    response = request(turn, phase);
                } catch (ModelFailure failure) {
                    if (failure.kind() == ModelFailure.Kind.MALFORMED) invalid("model", "响应格式异常");
                    else {
                        if (failure.kind() == ModelFailure.Kind.PERMANENT) session.stop(failure.getMessage());
                        done = true;
                    }
                    continue;
                }
                var message = response != null && response.getResults().size() == 1 ? response.getResult().getOutput() : null;
                if (message == null || message.getToolCalls().size() != 1) {
                    if (session.hasPending() && retryTool == null) retryTool = "resolveFinding";
                    invalid("model", "每轮仅允许一次完整工具调用，不能用自由文本结束");
                    continue;
                }
                var call = message.getToolCalls().getFirst();
                var spec = turn.tools().stream().filter(t -> t.name().equals(call.name())).findFirst();
                if (spec.isEmpty() || !"function".equals(call.type()) || call.id() == null || call.id().isBlank()) {
                    if (session.hasPending() && retryTool == null) retryTool = "resolveFinding";
                    // 仅以本地常量分类，不回显未知工具名、参数或供应商标识。
                    invalid("resolveFinding".equals(call.name()) ? "resolveFinding" : "unknownTool",
                            spec.isEmpty() ? "该阶段未开放此工具"
                            : !"function".equals(call.type()) ? "调用类型应为 function" : "调用标识为空");
                    continue;
                }
                if ("finishReview".equals(call.name()) || "expandContext".equals(call.name())) {
                    invoke(spec.get(), call.arguments());
                    continue;
                }
                return response;
            }
            // 明确结束或已失败，无需为了退出图再调用一次供应商。
            return new ChatResponse(List.of(new Generation(new AssistantMessage("结束"))));
        }

        private ChatResponse request(ToolPrompt turn, String phase) {
            while (true) {
                Integer tokens = null;
                ModelFailure error;
                int fallbackCharge = turn.getContents().length() + 4096;
                session.beginRequest(phase, fallbackCharge);
                try {
                    var response = model.call(turn);
                    if (response != null && response.getMetadata().getUsage() != null)
                        tokens = response.getMetadata().getUsage().getTotalTokens();
                    return response;
                } catch (ModelFailure failure) {
                    error = failure;
                } finally {
                    session.endRequest(tokens, fallbackCharge);
                }
                if (error.kind() != ModelFailure.Kind.TEMPORARY || !serviceRetry.await(session, error)) throw error;
                phase = "retry";
            }
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }
    }
}
