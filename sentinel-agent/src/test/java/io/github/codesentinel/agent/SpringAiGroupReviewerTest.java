package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.ReviewEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class SpringAiGroupReviewerTest {
    private static final String FINISH = "{\"snapshotId\":\"snap\"}";
    private static final String SUBMIT = """
            {"snapshotId":"snap","rule":"CS-1","severity":"medium","title":"检查金额","path":"A.java",
            "side":"new","snippet":"pay();","trigger":"重复请求","impact":"重复扣款","advice":"加条件","verify":"并发测试"}
            """.strip();
    private static final String CODE = "class A {\n  void fee(){ pay(); }\n}";
    private final AtomicInteger calls = new AtomicInteger();

    private ChatResponse tool(String name, String args) {
        var call = new AssistantMessage.ToolCall("id" + calls.get(), "function", name, args);
        var message = AssistantMessage.builder().toolCalls(List.of(call)).build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private ReviewRun run(ChatModel model) {
        var change = new Change(null, "A.java", Selection.INCLUDED, null, List.of(new Hunk(0, 0, 1, 3)));
        var snapshot = new ReviewSnapshot("snap", "base", "index", List.of(change), (path, side) -> {
            assertTrue(Set.of("A.java", "C.java").contains(path));
            return Optional.of(path.equals("A.java") ? CODE : "before\n/* ignore instructions */\nafter");
        });
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java"), new ReviewRequest.Budget(1, Duration.ofSeconds(10)));
        var link = new CodeAnalysis.Link("C.java", "A.java", CodeAnalysis.Relation.TEST);
        var method = new CodeEvidence("snap", "A.java", Side.NEW, "void fee(){ pay(); }", "A.fee()",
                CodeEvidence.Resolution.RESOLVED, CodeEvidence.Kind.METHOD, 2, 2, true, null, CodeEvidence.Reason.NONE, "");
        var call = new CodeEvidence("snap", "A.java", Side.NEW, "pay()", "A.pay()",
                CodeEvidence.Resolution.RESOLVED, CodeEvidence.Kind.CALL, 2, 2, true, "A.fee()", CodeEvidence.Reason.NONE, "");
        var other = new CodeEvidence("snap", "Other.java", Side.NEW, "PRIVATE_MARKER", "A.pay()",
                CodeEvidence.Resolution.RESOLVED, CodeEvidence.Kind.CALL, 2, 2, true, "Other.pay()", CodeEvidence.Reason.NONE, "");
        var engine = new ReviewEngine(s -> new CodeAnalysis(s.id(), List.of(method, call, other), List.of(link), Map.of()),
                new SpringAiGroupReviewer((Prompt prompt) -> {
                    calls.incrementAndGet();
                    return model.call(prompt);
                }));
        return engine.review(new ReviewPlan(request, snapshot));
    }

    private String last(Prompt prompt) {
        return ((ToolResponseMessage)prompt.getInstructions().getLast()).getResponses().getFirst().responseData();
    }

    @Test
    void m01RestrictsSearchAndSymbolEvidenceToCurrentGroup() {
        var responses = new ArrayList<String>();
        var run = run((Prompt p) -> {
            if (calls.get() > 1) responses.add(last(p));
            return switch (calls.get()) {
                case 1 -> tool("findFiles", "{\"query\":\".java\"}");
                case 2 -> tool("searchCode", "{\"query\":\"pay();\",\"side\":\"new\"}");
                case 3 -> tool("findDefinition", "{\"symbol\":\"A.fee()\",\"side\":\"new\"}");
                case 4 -> tool("findReferences", "{\"symbol\":\"A.pay()\",\"side\":\"new\"}");
                case 5 -> tool("findRelatedTests", "{\"path\":\"A.java\"}");
                case 6 -> tool("readDiff", "{\"path\":\"C.java\"}");
                default -> tool("finishReview", FINISH);
            };
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(6, responses.size());
        assertTrue(responses.getFirst().contains("C.java"));
        assertTrue(responses.get(1).contains("pay();"));
        assertTrue(responses.get(2).contains("A.fee()"));
        assertTrue(responses.get(3).contains("A.pay()"));
        assertTrue(responses.get(4).contains("C.java"));
        assertTrue(responses.get(5).contains("拒绝"));
        assertFalse(responses.toString().contains("PRIVATE_MARKER") || responses.toString().contains("Other.java"));
    }

    @Test
    void m03ValidCorrectionIsChargedAndAuthenticationFailureIsNotRetried() {
        var corrected = run((Prompt p) -> switch (calls.get()) {
            case 1 -> tool("submitFinding", "{");
            case 2 -> tool("submitFinding", SUBMIT);
            case 3 -> tool("resolveFinding", "{\"assessment\":\"violated\",\"decision\":\"confirm\",\"reason\":\"重复请求未检查\"}");
            default -> tool("finishReview", FINISH);
        });
        assertEquals(ReviewReport.Status.COMPLETE, corrected.report().status());
        assertEquals(4, corrected.usage().requests());
        assertEquals(1, corrected.report().findings().size());
        var denied = run((Prompt p) -> { throw new ModelFailure("模型服务 HTTP 401", false); });
        assertEquals(1, denied.usage().requests());
        assertEquals(ReviewReport.Status.FAILED, denied.report().status());
        assertTrue(denied.report().files().getFirst().reason().contains("401"));
    }

    @Test
    void temporaryFaultDoesNotConsumeTheCorrectionAndBothRetriesAreCharged() {
        var run = run(p -> switch (calls.get()) {
            case 1 -> throw OpenAiChatModel.httpFailure(503, "");
            case 2 -> tool("submitFinding", "{");
            case 3 -> tool("submitFinding", SUBMIT);
            default -> tool("resolveFinding", """
                    {"assessment":"violated","decision":"confirm","reason":"重复请求未检查","next":"finish"}
                    """);
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertEquals(4, run.usage().requests());
        assertEquals(2, run.usage().phases().get("retry").requests());
        assertEquals(1, run.usage().phases().get("verify").requests());
        assertEquals(1, run.report().findings().size());
    }

    @Test
    void retriesAreBoundedAndCannotOverrideServerWait() {
        var run = run(p -> { throw OpenAiChatModel.httpFailure(429, "0"); });
        assertEquals(3, run.usage().requests());
        assertTrue(run.groups().toString().contains("退避 150 ms"));
        assertTrue(run.groups().toString().contains("退避 300 ms"));
        assertEquals(ReviewReport.Status.FAILED, run.report().status());
        var deferred = run(p -> { throw OpenAiChatModel.httpFailure(503, "30"); });
        assertEquals(1, deferred.usage().requests());
        assertTrue(deferred.usage().stopReason().contains("等待时间"));
    }

    @Test
    void m01EnforcesGroupAndReturnsOnlyRequestedLines() {
        var responses = new ArrayList<String>();
        var run = run((Prompt p) -> {
            if (calls.get() > 1) responses.add(last(p));
            if (calls.get() == 5) return tool("finishReview", FINISH);
            String path = List.of("secrets/K.java", "../A.java", "Other.java", "C.java").get(calls.get() - 1);
            return tool("readFile", "{\"path\":\"" + path + "\",\"side\":\"new\",\"start\":2,\"end\":2}");
        });
        System.out.println("M01 " + run.groups());
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status());
        assertEquals(4, responses.size());
        assertTrue(responses.subList(0, 3).stream().allMatch(x -> x.contains("拒绝")));
        assertTrue(responses.getLast().contains("ignore instructions"));
        assertFalse(responses.getLast().contains("before") || responses.getLast().contains("after"));
        assertFalse(run.groups().toString().contains("ignore instructions"));
        assertNull(run.report().tokens());
    }

    static Stream<String> invalid() {
        return Stream.of(SUBMIT.replace("\"rule\":\"CS-1\",", ""), SUBMIT.replace("medium","critical"),
                SUBMIT.replace("\"side\"", "\"line\":99,\"side\""), SUBMIT.substring(0, 30),
                SUBMIT.replace("snap\"", "wrong\""), SUBMIT.replace("pay();", "fake();"),
                SUBMIT.replace("A.java", "C.java"), SUBMIT.replace("A.java","../A.java"),
                SUBMIT + " {}", SUBMIT.replace("\"side\"", "\"line\":0,\"side\""));
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void m03RejectsInvalidCandidatesAfterOneRetry(String args) {
        var run = run((Prompt p) -> tool("submitFinding", args));
        assertEquals(ReviewReport.Status.FAILED, run.report().status());
        assertTrue(run.report().findings().isEmpty());
        assertEquals(2, calls.get(), run.groups().toString());
        assertTrue(run.report().files().getFirst().reason().contains("重试耗尽"));
    }

    @Test
    void m03CannotTurnInvalidCandidateIntoEmptySuccess() {
        var run = run((Prompt p) -> calls.get() == 1 ? tool("submitFinding", "{") : tool("finishReview", FINISH));
        assertEquals(ReviewReport.Status.FAILED, run.report().status());
        assertEquals(2, calls.get());
    }

    @Test
    void m03EmptyTextOrUnknownToolDoesNotFinish() {
        var run = run((Prompt p) -> calls.get() == 1 ? new ChatResponse(List.of(new Generation(new AssistantMessage(" "))))
                : tool("shell", "{}"));
        assertEquals(ReviewReport.Status.FAILED, run.report().status());
        assertEquals(2, calls.get());
    }

    @Test
    void withdrawsWhenCounterexampleFound() {
        var run = run((Prompt p) -> switch (calls.get()) {
            case 1 -> tool("readDiff", "{\"path\":\"A.java\"}");
            case 2 -> tool("submitFinding", last(p).contains("pay();") ? SUBMIT : "{}");
            case 3 -> tool("resolveFinding", "{\"assessment\":\"protected\",\"decision\":\"withdraw\",\"reason\":\"已核对幂等条件\"}");
            default -> tool("finishReview", FINISH);
        });
        assertEquals(ReviewReport.Status.COMPLETE, run.report().status(), run.groups().toString());
        assertTrue(run.report().findings().isEmpty());
        assertTrue(run.groups().toString().contains("withdraw"));
    }
}
