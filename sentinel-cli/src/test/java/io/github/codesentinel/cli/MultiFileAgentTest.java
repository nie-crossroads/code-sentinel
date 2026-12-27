package io.github.codesentinel.cli;

import io.github.codesentinel.agent.SpringAiGroupReviewer;
import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.ReviewEngine;
import io.github.codesentinel.report.ReportDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 用真实快照分析与工具回调重放空结论、错算和正常对照。这里不评估模型能力。 */
class MultiFileAgentTest {
    private static final JsonMapper JSON = new JsonMapper();
    private final List<Prompt> prompts = new ArrayList<>();

    // 仅在整组本地数据未安装时跳过，已安装的组若缺少指定样本仍应失败。
    private Path localSample(String group, String sample) throws Exception {
        String root = "/local-evaluation/" + group + "/";
        assumeTrue(getClass().getResource(root) != null, "未安装本地评测数据 " + group);
        return Path.of(Objects.requireNonNull(getClass().getResource(root + sample), root + sample).toURI());
    }

    private ReviewSnapshot snapshot(String fixture) throws Exception {
        var dir = localSample("fixtures", "mf-" + fixture);
        var sources = new TreeMap<String, String>();
        try (var files = Files.list(dir)) {
            for (var file : files.toList()) sources.put(file.getFileName().toString(), Files.readString(file));
        }
        var changes = sources.entrySet().stream().map(e -> new Change(null, e.getKey(), Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int)e.getValue().lines().count())))).toList();
        return new ReviewSnapshot("snap", "EMPTY_TREE", "index", changes, new Reader() {
            public Optional<String> readFile(String path, Side side) {
                return side == Side.NEW ? Optional.ofNullable(sources.get(path)) : Optional.empty();
            }
            public Set<String> paths(Side side) { return side == Side.NEW ? sources.keySet() : Set.of(); }
        });
    }

    private ReviewRun review(ReviewSnapshot snapshot, int rounds, int tokens, ChatModel model) {
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java", "springTransaction"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(30), rounds, tokens));
        return new ReviewEngine(new JavaCodeAnalyzer(), new SpringAiGroupReviewer(prompt -> {
            prompts.add(prompt);
            return model.call(prompt);
        })).review(new ReviewPlan(request, snapshot));
    }

    private ChatResponse reply(String tool, Map<String, ?> args) {
        var call = new AssistantMessage.ToolCall("t" + prompts.size(), "function", tool, JSON.writeValueAsString(args));
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())),
                ChatResponseMetadata.builder().usage(new DefaultUsage(80, 20)).build());
    }

    private String result(Prompt p) {
        return ((ToolResponseMessage)p.getInstructions().getLast()).getResponses().getFirst().responseData();
    }

    private ChatResponse empty() { return reply("finishReview", Map.of("snapshotId", "snap")); }

    private ReviewSnapshot single(String code) {
        var change = new Change(null,"Batch.java",Selection.INCLUDED,null,List.of(new Hunk(0,0,1,(int)code.lines().count())));
        return new ReviewSnapshot("snap","base","index",List.of(change),
                (path, side) -> side == Side.NEW ? Optional.of(code) : Optional.empty());
    }

    @ParameterizedTest
    @CsvSource({
            "a.movePointRight(2).longValueExact(),EXACT_SHIFT,元转分应左移而此处向右移,右移精确转换得到分",
            "a.subtract(b).toPlainString(),PLAIN_SUBTRACTION,两端均固定标度 2，toPlainString()丢标度,减法保留两位小数"
    })
    void localDecimalEvidenceChallengesFalseConfirmation(String expression, String kind, String bad, String corrected) {
        var source = """
                import java.math.BigDecimal;
                class Batch {
                    Object compute(BigDecimal a, BigDecimal b) {
                        return %s;
                    }
                }
                """.formatted(expression);
        var run = review(single(source), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("submitFinding", Map.of("line",4,"title","金额错误","trigger",bad,"impact",bad,
                    "rule","VALUE","severity","high","advice","复核单位","verify","核对实际结果"));
            case 2 -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated","reason",bad,"next","finish"));
            default -> reply("resolveFinding", Map.of("decision","withdraw","assessment","protected","reason",corrected,"next","finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE,run.report().status(), run.groups().toString());
        assertEquals(3,run.usage().requests());
        assertTrue(prompts.getFirst().getUserMessage().getText().contains(kind));
        assertTrue(prompts.getLast().getSystemMessage().getText().contains("事实冲突"));
        assertTrue(run.report().findings().isEmpty());
        assertFalse(run.groups().toString().contains(bad));
    }

    @ParameterizedTest
    @CsvSource({
            "a.movePointRight(2).longValueExact(),金额虽是元转分但超出 long 上限会抛异常",
            "a.movePointRight(2).longValueExact(),输入为分且目标单位为元应左移",
            "a.subtract(b).toPlainString(),两个输入标度均为 1，输出不符合两位小数要求"
    })
    void arithmeticProofDoesNotHideOtherRisks(String expression, String reason) {
        var snapshot = single("""
                import java.math.BigDecimal;
                class Batch {
                    Object compute(BigDecimal a, BigDecimal b) {
                        return %s;
                    }
                }
                """.formatted(expression));
        var run = review(snapshot, 2, 30000, p -> prompts.size() == 1
                ? reply("submitFinding", Map.of("line",4,"title","金额异常","trigger",reason,"impact",reason,
                        "rule","VALUE","severity","high","advice","核对单位","verify","用边界测试"))
                : reply("resolveFinding", Map.of("decision","confirm","assessment","violated","reason",reason,"next","finish")));
        assertEquals(ReviewReport.Status.COMPLETE,run.report().status(),run.groups().toString());
        assertEquals(1, run.report().findings().size());
    }

    @ParameterizedTest
    @CsvSource({
            "write((long) id),TX_JOINS,该重载声明 propagation = REQUIRES_NEW,加入外层事务",
            "validate(id),TX_ROLLBACK,回滚使原记录丢失,撤销同一事务的写入后恢复原状态"
    })
    void localTransactionProofKeepsDisputedCandidatePending(String call, String kind, String bad, String protection) {
        var snapshot = single("""
                import org.springframework.transaction.annotation.Transactional;
                import org.springframework.transaction.annotation.Propagation;
                class Sink {
                    @Transactional(propagation=Propagation.REQUIRES_NEW) public void write(int k) {}
                    @Transactional public void write(long k) {}
                    public void validate(int k) { if (k < 0) throw new IllegalArgumentException(); }
                }
                public class Batch {
                    private final Sink sink;
                    public Batch(Sink sink) { this.sink = sink; }
                    @Transactional public void run(int id) {
                        sink.%s;
                    }
                }
                """.formatted(call));
        var run = review(snapshot, 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("submitFinding", Map.of("line",12,"title","事务异常","trigger",bad,"impact",bad,
                    "rule","TX","severity","high","advice","校验输入","verify","检查原记录"));
            case 2 -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated","reason",bad,"next","finish"));
            default -> reply("resolveFinding", Map.of("decision","withdraw","assessment","protected","reason",protection,"next","finish"));
        });
        assertTrue(prompts.getFirst().getUserMessage().getText().contains(kind));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(),run.groups().toString());
        assertEquals(3,run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
        assertTrue(run.groups().getFirst().events().stream().anyMatch(e -> e.result().contains("事实冲突")));
    }

    @ParameterizedTest
    @CsvSource({"true,violated,confirm", "false,protected,withdraw"})
    void distinguishesInvertedLockOrderFromCommonReadProtection(boolean reverse, String assessment, String decision) {
        var text = """
                class Meter {
                    private final Object left = new Object();
                    private final Object right = new Object();
                    private int value;
                    void increase() { synchronized(left) { synchronized(right) { value++; } } }
                    void decrease() { synchronized(%s) { synchronized(%s) { value--; } } }
                    int current() { synchronized(left) { return value; } }
                }
                """.formatted(reverse ? "right" : "left", reverse ? "left" : "right");
        var change = new Change(null, "Meter.java", Selection.INCLUDED, null,
                List.of(new Hunk(0,0,1,(int) text.lines().count())));
        var snap = new ReviewSnapshot("snap","base","index",List.of(change),
                (path, side) -> side == Side.NEW ? Optional.of(text) : Optional.empty());
        var run = review(snap, 2, 30000, p -> prompts.size() == 1
                ? reply("submitFinding", Map.of("line", reverse ? 6 : 7, "rule", "LOCK", "severity", "high",
                        "title", reverse ? "锁顺序反转" : "读取未持内层锁", "trigger", "并行访问",
                        "impact", "执行异常", "advice", "核对访问顺序", "verify", "两线程并发"))
                : reply("resolveFinding", Map.of("decision", decision, "assessment", assessment, "next", "finish",
                        "reason", reverse ? "分别持有一把锁并互等" : "读写共用 left")));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        var input = prompts.getFirst().getUserMessage().getText();
        assertTrue(input.contains("MONITOR_ACCESS") && input.contains("this.left"));
        assertTrue(result(prompts.get(1)).contains("共同锁"));
        assertEquals(reverse ? 1 : 0, run.report().findings().size());
    }

    /** 用上一版已公开的失败样本走完整分析、受控工具、复核与报告流程。 */
    @ParameterizedTest
    @CsvSource({"tx3,13,扣分独立提交,protected", "tx3,13,扣分独立提交,violated",
            "money3,14,分转元时移动方向错误,violated", "money4,14,intValue 窄化发生溢出,violated"})
    void replaysPreviousFailures(String id, int line, String title, String assessment) throws Exception {
        var dir = localSample("datasets/holdout", id);
        var info = JSON.readTree(Files.readString(dir.resolve("case.json")));
        var path = info.get("path").asString();
        boolean safe = assessment.equals("protected");
        boolean transaction = id.equals("tx3");
        var code = Files.readString(dir.resolve("target.txt"))
                .replace("{{CHANGE}}", info.get(safe ? "safe" : "risk").asString());
        var sources = new TreeMap<String,String>();
        for (int i = 0; i < 2; i++) sources.put(info.at("/context/" + i).asString(),
                Files.readString(dir.resolve("context" + (i + 1) + ".txt")));
        var change = new Change(null, path, Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) code.lines().count())));
        var snapshot = new ReviewSnapshot("snap", "base", "index", List.of(change), new Reader() {
            public Optional<String> readFile(String p, Side side) {
                return Optional.ofNullable(side == Side.NEW && p.equals(path) ? code : sources.get(p));
            }
            public Set<String> paths(Side side) {
                var paths = new TreeSet<>(sources.keySet());
                if (side == Side.NEW) paths.add(path);
                return paths;
            }
        });
        String detail = transaction ? "满员时积分仍被扣除" : "错误数值 -294967296";
        var run = review(snapshot, 8, 30000, p -> {
            if (prompts.size() == 1)
                return reply("submitFinding", Map.of("line", line, "title", title, "severity", "high",
                        "rule", "CHECK", "trigger", detail, "impact", detail, "advice", detail, "verify", detail));
            if (safe && prompts.size() == 2)
                return reply("resolveFinding", Map.of("assessment", "violated", "decision", "confirm",
                        "reason", "实调两参重载参与同一事务。无可靠缺陷，撤销。", "next", "finish"));
            return reply("resolveFinding", Map.of("assessment", assessment, "decision", safe ? "withdraw" : "confirm",
                    "reason", safe ? "两参 REQUIRED 随外层回滚" : detail, "next", "finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(safe ? 3 : 2, run.usage().requests());
        assertEquals(2, JSON.readTree(prompts.getFirst().getUserMessage().getText()).get("relatedSources").size());
        var doc = ReportDocument.from(run, snapshot, new ReportDocument.Metadata("sample", "main", "offline",
                "mock", SpringAiGroupReviewer.PROMPT_VERSION, JavaCodeAnalyzer.RULES_VERSION,
                "JavaParser", true, Instant.EPOCH, 0), ReviewReport.FailOn.HIGH);
        assertEquals(!safe, doc.policy().blocked());
        assertEquals(safe ? 0 : 1, doc.findings().size());
        if (!transaction) {
            assertFalse(JSON.writeValueAsString(doc).contains("-294967296"));
            assertTrue(doc.findings().getFirst().impact().contains(id.equals("money3") ? "10000" : "-2147483648"));
        }
    }

    @ParameterizedTest
    @CsvSource({"sign,DeliveryService.java,18,LabelSigner.java,IOException",
            "export,ExportJob.java,19,Archive.java,FileNotFoundException",
            "meter,Tariff.java,12,Meter.java,read()",
            "rate,Allowance.java,8,RateBook.java,0.29"})
    void verifiesRelatedSourceAndKeepsOnlyTrustedRoundingExample(
            String fixture, String path, int line, String dependency, String marker) throws Exception {
        boolean tx = fixture.equals("sign") || fixture.equals("export");
        boolean meter = fixture.equals("meter");
        for (boolean risk : List.of(true, false)) {
            prompts.clear();
            var snapshot = snapshot(fixture + (risk ? "-risk" : "-safe"));
            String other = snapshot.changes().stream().map(Change::path)
                    .filter(name -> !name.equals(path) && !name.equals(dependency)).findFirst().orElseThrow();
            var files = List.of(path, dependency, other);
            var run = review(snapshot, 8, 30000, p -> {
                int turn = prompts.size();
                if (turn == 1) return reply("readDiff", Map.of("path", path));
                // readDiff 每侧只给前 12 行，事务入口在后面。按组权限显式读取完整上下文。
                if (turn <= 4) return reply("readFile", Map.of("path", files.get(turn - 2), "side", "new", "start", 1, "end", 40));
                // 模拟受检异常首次漏报，以及对照样本确实无问题。
                if (!risk || tx && turn == 5) return empty();
                if (turn == (tx ? 6 : 5)) {
                    String original = JSON.readTree(result(prompts.get(2))).get("lines").get(line - 1).asString().strip();
                    var args = new LinkedHashMap<String, Object>(Map.of("snapshotId", "snap", "line", line, "path", path,
                            "snippet", original, "side", "new", "severity", "high",
                            "rule", tx ? "TX-CHECKED" : meter ? "CS-JAVA-001" : "FLOOR"));
                    String claim = tx ? "先写入后传播受检异常，先前写入可能提交"
                            : meter ? "错误示例 1.15 得到 1.16" : "费率 0.29 经转换向下舍入得到 0.28";
                    for (String field : List.of("title","trigger","impact","advice","verify")) args.put(field, claim);
                    return reply("submitFinding", args);
                }
                return reply("resolveFinding", Map.of("assessment", "violated", "decision", "confirm", "next", "finish",
                        "reason", meter ? "错误示例 1.15 得到 1.16" : "未见其他保护"));
            });
            assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
            assertEquals(3, run.report().coverage().reviewed());
            assertEquals(1, run.groups().size());
            assertTrue(result(prompts.get(3)).contains(marker));
            assertTrue(result(prompts.get(4)).contains(other));
            assertEquals(tx && risk ? 7 : risk ? 6 : 5, run.usage().requests());
            assertEquals(risk ? 1 : 0, run.report().findings().size());
            if (!risk) continue;
            if (tx) {
                assertTrue(prompts.getFirst().getUserMessage().getText().contains("CHECKED_ROLLBACK"));
                assertTrue(prompts.get(5).getSystemMessage().getText().contains("复核初步空结论"));
            }
            var finding = run.report().findings().getFirst();
            assertEquals(path, finding.candidate().path());
            assertEquals(line, finding.line());
            assertEquals(FindingCandidate.Severity.HIGH, finding.candidate().severity());
            var doc = ReportDocument.from(run, snapshot, new ReportDocument.Metadata("sample", "main", "offline",
                    "mock", SpringAiGroupReviewer.PROMPT_VERSION, JavaCodeAnalyzer.RULES_VERSION,
                    "JavaParser", true, Instant.EPOCH, 0), ReviewReport.FailOn.NONE);
            if (meter) {
                assertEquals(Set.of(Finding.Source.MODEL, Finding.Source.RULE), finding.sources());
                assertFalse(JSON.writeValueAsString(run).contains("1.16"));
                assertFalse(JSON.writeValueAsString(doc).contains("1.16"));
                assertTrue(doc.findings().getFirst().impact().contains("0.11"));
                assertTrue(doc.findings().getFirst().verify().contains("0.10"));
            } else {
                assertEquals(Set.of(Finding.Source.MODEL), finding.sources());
                assertTrue(doc.findings().getFirst().sample().isEmpty());
            }
        }
    }

    private ReviewSnapshot streamCheck(String assertion) {
        return single("""
                import java.util.List;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                class Batch {
                    @Test void retainsShipped() {
                        // 这批订单必须留下 shipped，排除其余状态。
                        List<String> actual = filter(List.of("draft","shipped"));
                        %s
                    }
                    List<String> filter(List<String> states) {
                        return states.stream().filter("shipped"::equals).toList();
                    }
                }
                """.formatted(assertion));
    }

    private static final String ALL = "assertTrue(actual.stream().allMatch(\"shipped\"::equals));";

    private ChatResponse assertionFinding() {
        return reply("submitFinding", Map.of("line",8,"severity","medium","rule","TEST",
                "title","未验证必须保留的状态","trigger","筛选结果为空","impact","无结果也能通过",
                "advice","精确断言状态","verify","对照始终返回空列表的实现"));
    }

    @Test
    void recheckEmptyStreamWithoutForcingConfirmation() {
        var run = review(streamCheck(ALL), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("finishReview", Map.of("reason","当前实现符合要求"));
            case 2 -> assertionFinding();
            default -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated",
                    "reason","空列表上 allMatch 为 true，漏掉必需状态也能通过","next","finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(prompts.getFirst().getUserMessage().getText().contains("EMPTY_MATCH"));
        assertTrue(prompts.get(1).getSystemMessage().getText().contains("对 EMPTY_MATCH"));
        assertEquals(1, run.groups().getFirst().events().stream().filter(e -> e.tool().equals("recheck")).count());
        assertEquals(8, run.report().findings().getFirst().line());
    }

    @ParameterizedTest
    @CsvSource({"false,3,30000,2","false,2,30000,1","false,8,100,1","true,8,30000,1"})
    void allowEmptyConclusionWhenContractOrRemainingBudgetDoesNotJustifyFinding(
            boolean guarded, int rounds, int tokens, int expected) {
        var snapshot = streamCheck(guarded ? ALL + "\nassertFalse(actual.isEmpty());" : ALL);
        var run = review(snapshot, rounds, tokens, p -> reply("finishReview", Map.of("reason","未证明存在违约")));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(expected, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"true,返回空集合仍能通过全部断言", "false,空流上 allMatch 返回 false，已有保护"})
    void rejectsFalseStreamFactsOnConfirmationOrWithdrawal(boolean guarded, String reason) {
        var snapshot = streamCheck(guarded ? "assertEquals(List.of(\"shipped\"), actual);" : ALL);
        var run = review(snapshot, 3, 30000, p -> switch (prompts.size()) {
            case 1 -> assertionFinding();
            case 2 -> reply("resolveFinding", Map.of("decision",guarded ? "confirm" : "withdraw",
                    "assessment",guarded ? "violated" : "protected","reason",reason,"next","finish"));
            default -> reply("resolveFinding", Map.of("decision",guarded ? "withdraw" : "confirm",
                    "assessment",guarded ? "protected" : "violated","reason",guarded
                            ? "列表精确比较会拒绝空结果" : "空流上 allMatch 返回 true，必需元素遗漏未被发现","next","finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(3, run.usage().requests());
        assertTrue(prompts.getLast().getSystemMessage().getText().contains("事实冲突"));
        assertEquals(guarded, run.report().findings().isEmpty());
    }

    private ChatResponse issue(int line, String title, String detail, String advice) {
        return reply("submitFinding", Map.of("line",line,"title",title,"severity","high","rule","CHECK",
                "trigger",detail,"impact",detail,"advice",advice,"verify",detail));
    }

    private ChatResponse resolve(String assessment, String reason) {
        return reply("resolveFinding", Map.of("assessment",assessment,"reason",reason,
                "decision",assessment.equals("violated") ? "confirm" : "withdraw","next","finish"));
    }

    private ReviewSnapshot listener(String phase) {
        return single("""
                import org.springframework.transaction.event.TransactionalEventListener;
                import org.springframework.transaction.event.TransactionPhase;
                class Batch {
                    @TransactionalEventListener(phase = TransactionPhase.%s)
                    public void publish(Runnable callback) {
                        callback.run();
                    }
                }
                """.formatted(phase));
    }

    @ParameterizedTest
    @CsvSource({"4,true", "6,true", "4,false"})
    void checksPhaseAtCallbackAndAnnotationAndNeverPublishesConflict(int line, boolean corrects) {
        String wrong = "AFTER_COMMIT 在物理提交前触发，回滚时仍发出通知";
        var run = review(listener("AFTER_COMMIT"), 8, 30000, p -> switch (prompts.size()) {
            case 1 -> issue(line, wrong, "提交失败仍发送消息", "核对触发时机");
            case 2 -> resolve("violated", "外部动作无法撤销");
            default -> corrects ? resolve("protected", "成功提交后才触发，提交失败不会发送消息")
                    : resolve("violated", wrong);
        });
        assertTrue(prompts.getFirst().getUserMessage().getText().contains("TX_AFTER_COMMIT"));
        assertTrue(result(prompts.get(1)).contains("TX_AFTER_COMMIT"));
        assertTrue(prompts.getLast().getSystemMessage().getText().contains("事务事实冲突"));
        assertEquals(3, run.usage().requests());
        assertEquals(corrects, run.report().status() == ReviewReport.Status.COMPLETE, run.groups().toString());
        assertTrue(run.report().findings().isEmpty());
    }

    @Test
    void beforeCommitSideEffectCanStillBeConfirmed() {
        var run = review(listener("BEFORE_COMMIT"), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("finishReview", Map.of("reason","未见问题"));
            case 2 -> issue(6,"提交前调用外部接口","回滚后通知无法撤回","改为提交后处理");
            default -> resolve("violated","提交前发送通知，后续提交失败仍然会有外部副作用");
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(prompts.get(1).getSystemMessage().getText().contains("核对 TX_BEFORE_COMMIT"));
        assertEquals(6, run.report().findings().getFirst().line());
    }

    @ParameterizedTest
    @CsvSource({"unproven,rollbackFor 覆盖 IOException 但需核实规则语义",
            "violated,未声明 rollbackFor，IOException 不触发回滚"})
    void explicitRuleSurvivesCauseAndReviewMustRespectIt(String assessment, String bad) {
        var snapshot = single("""
                import java.io.IOException;
                import org.springframework.transaction.annotation.Transactional;
                class Batch {
                    @Transactional(rollbackFor = IOException.class)
                    public void read(Runnable task) throws IOException {
                        task.run();
                        try { Integer.parseInt("bad"); }
                        catch (NumberFormatException e) {
                            IOException wrapped = new IOException("格式异常");
                            wrapped.initCause(e);
                            throw wrapped;
                        }
                    }
                }
                """);
        var run = review(snapshot, 3, 30000, p -> switch (prompts.size()) {
            case 1 -> issue(6,"IOException 导致前序写入提交","捕获转换后异常逃逸","显式回滚");
            case 2 -> resolve(assessment, bad);
            default -> resolve("protected","IOException 已匹配显式回滚规则，同一事务内的写入撤销");
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(3, run.usage().requests());
        assertTrue(result(prompts.get(1)).contains("TX_EXPLICIT_ROLLBACK"));
        assertTrue(prompts.getLast().getSystemMessage().getText().contains("事务事实冲突"));
        assertTrue(run.report().findings().isEmpty());
    }

    private ReviewSnapshot calculation(String expression) {
        return single("""
                import java.math.BigDecimal;
                import java.math.RoundingMode;
                class Batch {
                    BigDecimal total(BigDecimal amount, BigDecimal adjustment) {
                        %s
                    }
                }
                """.formatted(expression));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "return amount.max(adjustment);|DECIMAL_MAX|金额封顶误用了 max|改用 min 取较小值|相等",
        "amount.add(adjustment); return amount;|IGNORED_ADD|忽略 BigDecimal.add 返回值|保存求和结果|零时数值不变",
        "return amount.subtract(adjustment).setScale(2, RoundingMode.DOWN);|DIFFERENCE_DOWN|负差额向零舍入|改用 FLOOR|少退",
        "return amount.add(adjustment.abs());|ABS_ADD|负调整取了绝对值|去掉 abs|两倍"})
    void recheckAndReplaceWrongDecimalExamplesAcrossPublicReport(
            String expression, String kind, String title, String advice, String marker) {
        var snapshot = calculation(expression);
        var run = review(snapshot, 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("finishReview", Map.of("reason","未发现问题"));
            case 2 -> issue(5,title,"错误算例 7654321",advice);
            default -> resolve("violated","错误算例 7654321");
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(prompts.getFirst().getUserMessage().getText().contains(kind));
        assertTrue(prompts.get(1).getSystemMessage().getText().contains("核实金额合同"));
        var doc = ReportDocument.from(run, snapshot, new ReportDocument.Metadata("sample", "main", "offline",
                "mock", SpringAiGroupReviewer.PROMPT_VERSION, JavaCodeAnalyzer.RULES_VERSION,
                "JavaParser", true, Instant.EPOCH, 0), ReviewReport.FailOn.HIGH);
        assertEquals(1, doc.findings().size());
        assertTrue(doc.policy().blocked());
        assertTrue(doc.findings().getFirst().impact().contains(marker));
        assertFalse(JSON.writeValueAsString(doc).contains("7654321"));
        assertEquals(5, run.report().findings().getFirst().line());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "return amount.max(adjustment);|8|30000|2",
        "return amount.max(adjustment);|2|30000|1",
        "return amount.max(adjustment);|8|100|1",
        "return amount.min(adjustment);|8|30000|1",
        "return amount.subtract(adjustment).setScale(2, RoundingMode.FLOOR);|8|30000|1",
        "amount = amount.add(adjustment); return amount;|8|30000|1"})
    void arithmeticDoesNotDetermineBusinessContract(String code, int rounds, int tokens, int calls) {
        var run = review(calculation(code), rounds, tokens,
                p -> reply("finishReview", Map.of("reason","合同未要求封顶或向下舍入")));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(calls, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
    }

    private ReviewSnapshot permits(boolean guarded) {
        return single("""
                import java.util.concurrent.Semaphore;
                class Batch {
                    private final Semaphore limit = new Semaphore(1);
                    boolean offer(Runnable task) {
                        boolean entered = limit.tryAcquire();
                        try {
                            if (!entered) return false;
                            task.run();
                            return true;
                        } finally {
                            %slimit.release();
                        }
                    }
                }
                """.formatted(guarded ? "if (entered) " : ""));
    }

    private ChatResponse permitFinding(boolean unrelated) {
        return reply("submitFinding", Map.of("line",unrelated ? 8 : 11,"severity","high","rule","RACE",
                "title", unrelated ? "参数可能为空" : "未获得许可仍释放",
                "trigger", unrelated ? "传入 null" : "一项工作还未完成，下一次尝试失败",
                "impact",unrelated ? "抛异常" : "第三个任务可以并发进入",
                "advice","核实保护条件","verify","同时提交三个任务"));
    }

    private ChatResponse confirmPermit() {
        return reply("resolveFinding", Map.of("decision","confirm","assessment","violated",
                "reason","未获得许可时 return 也执行 finally，释放后其他任务可并发进入","next","finish"));
    }

    @ParameterizedTest
    @CsvSource({"finish,4", "continue,5"})
    void withdrawalDoesNotHideFailedPermitPath(String next, int rounds) {
        var run = review(permits(false), rounds, 30000, p -> {
            int n = prompts.size();
            if (n == 1) return permitFinding(true);
            if (n == 2) return reply("resolveFinding", Map.of("decision","withdraw","assessment","unproven",
                    "reason","未说明空参数是否合法","next",next));
            if (n == rounds - 1) return permitFinding(false);
            if (n == rounds) return confirmPermit();
            return reply("finishReview", Map.of("reason","没有其他问题"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(prompts.getFirst().getUserMessage().getText().contains("PERMIT_EXCESS"));
        assertTrue(prompts.get(rounds - 2).getSystemMessage().getText().contains("核对 PERMIT_EXCESS"));
        assertTrue(result(prompts.getLast()).contains("许可增减"));
        assertEquals(rounds, run.usage().requests());
        assertEquals(1, run.report().findings().size());
        assertEquals(11, run.report().findings().getFirst().line());
        assertEquals(1, run.groups().getFirst().events().stream().filter(e -> e.tool().equals("recheck")).count());
    }

    @ParameterizedTest
    @CsvSource({"false,8,30000,2","false,2,30000,1","false,8,100,1","true,8,30000,1"})
    void permitEvidenceCannotForceReportOrExtendBudget(boolean guarded, int rounds, int tokens, int expected) {
        var run = review(permits(guarded), rounds, tokens, p -> reply("finishReview", Map.of("reason","未证实违约")));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(expected, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
        assertTrue(prompts.getFirst().getUserMessage().getText().contains(guarded ? "PERMIT_BALANCED" : "PERMIT_EXCESS"));
    }

    @ParameterizedTest
    @CsvSource({"true,8,2","false,3,2","false,8,4"})
    void withdrawalAndSecondWithdrawalRemainBounded(boolean guarded, int budget, int requests) {
        var run = review(permits(guarded), budget, 30000, p -> prompts.size() % 2 != 0 ? permitFinding(false)
                : reply("resolveFinding", Map.of("decision","withdraw","assessment","unproven",
                        "reason","未证明是否有外部许可交接","next","finish")));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(requests, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
        if (guarded) assertTrue(result(prompts.getLast()).contains("数量已按进入 finally 的路径对齐"));
    }

    @Test
    void invalidRecheckKeepsPermitReminderWithoutAnotherRecheck() {
        var run = review(permits(false), 4, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("finishReview", Map.of("reason","无问题"));
            case 2 -> reply("notAnAvailableTool", Map.of());
            case 3 -> permitFinding(false);
            default -> confirmPermit();
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(prompts.get(2).getSystemMessage().getText().contains("核对 PERMIT_EXCESS"));
        assertFalse(prompts.getLast().getSystemMessage().getText().contains("核对 PERMIT_EXCESS"));
        assertEquals(1, run.groups().getFirst().events().stream().filter(e -> e.tool().equals("recheck")).count());
        assertEquals(11, run.report().findings().getFirst().line());
    }

    @Test
    void confirmedPermitIsNotRechecked() {
        var run = review(permits(false), 8, 30000, p -> prompts.size() == 1 ? permitFinding(false) : confirmPermit());
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(2, run.usage().requests());
        assertEquals(1, run.report().findings().size());
    }

    private ReviewSnapshot dispatch() {
        return single("""
                import org.springframework.transaction.annotation.Transactional;
                interface Scheduler {
                    // 调度器暂停时抛 IllegalStateException。
                    void schedule(long id);
                }
                class Events {
                    @org.springframework.transaction.annotation.Transactional public void add(long id) {}
                }
                class Batch {
                    private Scheduler scheduler;
                    private Events events;
                    @Transactional
                    public void open(long id) {
                        events.add(id);
                        scheduler.schedule(id);
                    }
                }
                """);
    }

    @ParameterizedTest
    @CsvSource({"12,true","13,true","14,true","15,true","13,false"})
    void exceptionFactsAtTheCalledSignatureCanChallengeAnEntryFinding(int line, boolean correct) {
        String wrong = "调度时抛 IllegalStateException。该受检异常不触发默认回滚。";
        var run = review(dispatch(), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("submitFinding", Map.of("line",line,"title","失败时可能留下记录","trigger","调度失败",
                    "impact","事件记录残留","rule","TX","severity","medium","advice","核实规则","verify","模拟抛出异常"));
            case 2 -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated","reason",wrong,"next","finish"));
            default -> reply("resolveFinding", Map.of("decision",correct ? "withdraw" : "confirm",
                    "assessment",correct ? "protected" : "violated","reason",correct
                            ? "IllegalStateException 是运行时异常，同一事务的写入会回滚" : wrong,"next","finish"));
        });
        assertTrue(prompts.getFirst().getUserMessage().getText().contains("UNCHECKED_TYPE"));
        assertTrue(result(prompts.get(1)).contains("异常继承关系"));
        assertTrue(prompts.getLast().getSystemMessage().getText().contains("类型事实冲突"));
        assertEquals(3, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
        assertEquals(correct, run.report().status() == ReviewReport.Status.COMPLETE);
        assertFalse(run.groups().toString().contains(wrong));
    }

    @Test
    void changingOnlyTheReasonDoesNotPublishAnIncorrectTypeClaim() {
        var run = review(dispatch(), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("submitFinding", Map.of("line",13,"title","写入残留","trigger","调度失败",
                    "impact","IllegalStateException 是受检异常，记录无法回滚","rule","TX","severity","high",
                    "advice","核实规则","verify","模拟失败"));
            case 2 -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated",
                    "reason","调度失败会保留前序写入","next","finish"));
            default -> reply("resolveFinding", Map.of("decision","withdraw","assessment","protected",
                    "reason","默认规则回滚同一事务的写入","next","finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(3, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
    }

    private ReviewSnapshot sql(boolean crossed) {
        return single("""
                import org.springframework.jdbc.core.JdbcTemplate;
                final class Writer {
                    private JdbcTemplate db;
                    int apply(String sql, int a, int b) { return db.update(sql, b, a); }
                }
                class Batch {
                    private Writer writer;
                    int change(int zone, int memberId) {
                        String sql = "UPDATE members SET zone_no = ? WHERE member_id = ?";
                        return writer.apply(sql, %s);
                    }
                }
                """.formatted(crossed ? "zone, memberId" : "memberId, zone"));
    }

    private ChatResponse sqlFinding() {
        return reply("submitFinding", Map.of("line",10,"title","SQL 绑定顺序错误","trigger","两个编号不同",
                "impact","修改其他会员","rule","ORDER","severity","high","advice","调整传参","verify","核对更新行"));
    }

    @ParameterizedTest
    @CsvSource({
            "SQL 占位符与实际绑定，两者顺序反了,true",
            "SET 和 WHERE 的实参顺序颠倒,true",
            "绑定顺序并未颠倒，但缺少租户过滤条件,false",
            "业务要求将参数顺序互换以修正上游反向编码,false"
    })
    void challengeOnlyContradictorySqlClaims(String reason, boolean conflict) {
        var run = review(sql(false), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> sqlFinding();
            case 2 -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated","reason",reason,"next","finish"));
            default -> reply("resolveFinding", Map.of("decision","withdraw","assessment","protected",
                    "reason","转发交换了顺序，各位置已对齐","next","finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(result(prompts.get(1)).contains("SQL_BINDING_ALIGNED"));
        assertEquals(conflict ? 3 : 2, run.usage().requests());
        assertEquals(conflict, run.report().findings().isEmpty());
        if (conflict) {
            assertTrue(prompts.getLast().getSystemMessage().getText().contains("事实冲突"));
            assertFalse(run.groups().toString().contains(reason));
        }
    }

    @Test
    void recheckCrossedBindingsAfterEmptyThenConfirm() {
        var run = review(sql(true), 3, 30000, p -> switch (prompts.size()) {
            case 1 -> reply("finishReview", Map.of("reason","无问题"));
            case 2 -> sqlFinding();
            default -> reply("resolveFinding", Map.of("decision","confirm","assessment","violated",
                    "reason","传参颠倒，按区域号选会员，写入了会员编号","next","finish"));
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(prompts.get(1).getSystemMessage().getText().contains("逐项检查 SQL_BINDING_PERMUTED"));
        assertTrue(result(prompts.get(2)).contains("SQL_BINDING_PERMUTED"));
        assertEquals(10, run.report().findings().getFirst().line());
    }

    @ParameterizedTest
    @CsvSource({"true,8,2","true,2,1","false,8,1"})
    void sqlNamesAloneCannotCreateFindings(boolean crossed, int rounds, int expected) {
        var run = review(sql(crossed), rounds, 30000, p -> reply("finishReview", Map.of("reason","证据不足")));
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(expected, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
    }

    @Test
    void persistentSqlContradictionCannotCompleteOrPublish() {
        var run = review(sql(false), 8, 30000, p -> prompts.size() == 1 ? sqlFinding() :
                reply("resolveFinding", Map.of("decision","confirm","assessment","violated",
                        "reason","列与参数顺序颠倒","next","finish")));
        assertNotEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(3, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"8,30000,2", "2,30000,1", "8,100,1"})
    void emptyRecheckIsOptionalBoundedAndCannotInventFindings(int rounds, int tokens, int expected) throws Exception {
        var run = review(snapshot("sign-risk"), rounds, tokens, prompt -> empty());
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(expected, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
        assertEquals(expected - 1, run.groups().getFirst().events().stream()
                .filter(e -> e.tool().equals("recheck")).count());
    }
}
