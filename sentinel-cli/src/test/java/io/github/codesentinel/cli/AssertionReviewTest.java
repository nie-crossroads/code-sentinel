package io.github.codesentinel.cli;

import io.github.codesentinel.agent.SpringAiGroupReviewer;
import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.ReviewEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.*;

import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class AssertionReviewTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String SOURCE = """
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class CreditTest {
                @Test void credits() {
                    // 固定初始额度为 2，结果要求成功且额度增加 5
                    var card = Cards.standard();
                    card.credit(5);
                    assertEquals("OK", card.status());
                    assertEquals(7, card.limit());
                }
            }
            """;
    private static final String CARD = """
            class Card {
                int amount = 2;
                int limit(){return amount;}
                String status(){return "OK";}
                void credit(int change){amount += change;}
            }
            """;
    private final List<Prompt> prompts = new ArrayList<>();

    private ReviewSnapshot snapshot(String source, String card) {
        var sources = Map.of("CreditTest.java", source, "Card.java", card,
                "Cards.java", "class Cards { static Card standard(){return new Card();} }",
                "Unrelated.java", "class Unrelated { String doNotSend; }",
                "secrets/Private.java", "class Private { String doNotSend; }");
        var change = new Change(null, "CreditTest.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int)source.lines().count())));
        return new ReviewSnapshot("frozen", "base", "index", List.of(change), new Reader() {
            public Optional<String> readFile(String path, Side side) {
                assertNotEquals("secrets/Private.java", path);
                return side == Side.NEW ? Optional.ofNullable(sources.get(path)) : Optional.empty();
            }
            public Set<String> paths(Side side) { return side == Side.NEW ? sources.keySet() : Set.of(); }
        });
    }

    private ChatResponse reply(String tool, Map<String, ?> args) {
        var call = new AssistantMessage.ToolCall("id" + prompts.size(), "function", tool, JSON.writeValueAsString(args));
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())));
    }

    private ReviewReport review(ReviewSnapshot snapshot, ChatModel model) {
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(20), 8, 30000));
        return new ReviewEngine(new JavaCodeAnalyzer(), new SpringAiGroupReviewer(prompt -> {
            prompts.add(prompt);
            return model.call(prompt);
        })).review(new ReviewPlan(request, snapshot)).report();
    }

    private Map<String, Object> proposal(String title) {
        return Map.of("line", 8, "rule", "TEST", "severity", "medium", "title", title,
                "trigger", "操作返回成功", "impact", "测试可能通过", "advice", "核对额度", "verify", "模拟回归");
    }

    @Test
    void revisitsInitialValueClaimWithOnlyRelatedContextAndNoExtraRequest() {
        var report = review(snapshot(SOURCE, CARD), p -> prompts.size() == 1
                ? reply("submitFinding", proposal("遗漏初始额度断言"))
                : reply("resolveFinding", Map.of("assessment","protected","decision","withdraw","reason","初值已固定，结果已验证","next","finish")));
        assertEquals(ReviewReport.Status.COMPLETE, report.status());
        assertTrue(report.findings().isEmpty());
        assertEquals(2, prompts.size());
        var input = JSON.readTree(prompts.getFirst().getUserMessage().getText());
        assertEquals(CARD, input.get("relatedSources").get("Card.java").asString());
        assertEquals(2, input.get("relatedSources").size());
        assertTrue(input.get("addedLines").get("9").asString().contains("card.limit()"));
        assertFalse(input.toString().contains("doNotSend"));
        assertEquals(2, input.get("evidence").valueStream().filter(e -> e.get("kind").asString().equals("TEST_ASSERTION")).count());
        var tool = (ToolResponseMessage)prompts.getLast().getInstructions().getLast();
        assertTrue(tool.getResponses().getFirst().responseData().contains("保持夹具和约定初值不变"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "assertEquals(2, card.limit());", "assertEquals(7, other.limit());"})
    void neverSilentlyDropsGenuineTestDefects(String actual) {
        var text = SOURCE.replace("assertEquals(7, card.limit());", actual);
        if (actual.contains("other.")) text = text.replace("var card =", "var other = Cards.standard(); var card =");
        var report = review(snapshot(text, CARD), p -> prompts.size() == 1
                ? reply("submitFinding", proposal("额度缺少有效验证"))
                : reply("resolveFinding", Map.of("assessment","violated","decision","confirm","reason","额度断言遗漏、对象或期望错误","next","finish")));
        assertEquals(ReviewReport.Status.COMPLETE, report.status());
        assertEquals(1, report.findings().size());
        assertEquals(8, report.findings().getFirst().line());
        assertEquals("CreditTest.java", report.findings().getFirst().candidate().path());
    }

    @ParameterizedTest
    @ValueSource(strings = {"short", "long"})
    void oversizedContextUsesNormalToolsWithoutPartialInlining(String size) {
        var report = review(snapshot(SOURCE, CARD + (size.equals("short") ? "\n".repeat(41) : "//" + "x".repeat(8200))),
                p -> reply("finishReview", Map.of("snapshotId","frozen")));
        assertEquals(ReviewReport.Status.COMPLETE, report.status());
        var input = JSON.readTree(prompts.getFirst().getUserMessage().getText());
        assertFalse(input.has("relatedSources"));
        assertFalse(input.has("addedLines"));
    }

    @Test
    void requiresMatchingSignatureForIdenticalStatementsInSeparateMethods() {
        String source = SOURCE.replace("class CreditTest {",
                "class CreditTest { void other(){ var card = Cards.standard();\n        card.credit(5);\n    }");
        var args = new HashMap<>(proposal("核对第二个调用"));
        args.put("line", 9);
        args.put("symbol", "CreditTest.other()");
        var rejected = review(snapshot(source, CARD), p -> reply("submitFinding", args));
        assertEquals(ReviewReport.Status.FAILED, rejected.status());
        assertTrue(rejected.findings().isEmpty());
        prompts.clear();
        args.put("symbol", "CreditTest.credits()");
        var report = review(snapshot(source, CARD), p -> prompts.size() == 1
                ? reply("submitFinding", args)
                : reply("resolveFinding", Map.of("assessment","violated","decision","confirm","reason","核对同一方法","next","finish")));
        assertEquals(ReviewReport.Status.COMPLETE, report.status());
        var methods = JSON.readTree(prompts.getFirst().getUserMessage().getText()).get("methods");
        assertEquals(2, methods.size());
        assertEquals(9, report.findings().getFirst().line());
    }

    @Test
    void contextPathCannotBeSubstitutedForTarget() {
        var args = new HashMap<>(proposal("篡改定位"));
        args.put("path", "Card.java");
        var report = review(snapshot(SOURCE, CARD), p -> reply("submitFinding", args));
        assertEquals(ReviewReport.Status.FAILED, report.status());
        assertTrue(report.findings().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other.Test", "other.Assertions", "local", "conditional"})
    void excludesLookalikesAndConditionalAssertions(String kind) {
        String code = switch (kind) {
            case "other.Test" -> SOURCE.replace("org.junit.jupiter.api.Test", kind);
            case "other.Assertions" -> SOURCE.replace("org.junit.jupiter.api.Assertions", kind);
            case "local" -> SOURCE.replace("class CreditTest {","class CreditTest { void assertEquals(Object a, Object b){}");
            default -> SOURCE.replace("    assertEquals(", "    if (card.limit() > 0) assertEquals(");
        };
        var items = new JavaCodeAnalyzer().analyze(snapshot(code, CARD)).evidence();
        assertTrue(items.stream().anyMatch(e -> e.kind() == CodeEvidence.Kind.METHOD));
        assertTrue(items.stream().noneMatch(e -> e.kind() == CodeEvidence.Kind.TEST_ASSERTION));
    }
}
