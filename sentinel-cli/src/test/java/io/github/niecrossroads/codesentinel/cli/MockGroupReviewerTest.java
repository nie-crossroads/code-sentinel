package io.github.niecrossroads.codesentinel.cli;

import io.github.niecrossroads.codesentinel.core.model.FindingCandidate;
import io.github.niecrossroads.codesentinel.core.model.ReviewGroup;
import io.github.niecrossroads.codesentinel.core.model.ReviewRequest;
import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class MockGroupReviewerTest {
    private static final String PATH = "FeeCalculator.java";
    private static final String DEFECT = "return new BigDecimal(amount);";
    private static final String FIXED = "return BigDecimal.valueOf(amount);";
    private static final String ANSWER = """
            {"finished":true,"findings":[{
              "rule":"CS-JAVA-001","severity":"MEDIUM","title":"金额精度损失",
              "path":"FeeCalculator.java","side":"NEW","snippet":"new BigDecimal(amount)",
              "trigger":"输入为 double 类型的 0.1","impact":"向上舍入可能多收一分钱",
              "advice":"使用 BigDecimal.valueOf","verify":"检查 0.1 向上保留两位的结果"
            }]}
            """;
    private final List<String> trace = new ArrayList<>();

    private List<FindingCandidate> review(String source, String answer) {
        var group = new ReviewGroup("fee", Set.of(PATH), Set.of(), Set.of("java"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(5)));
        var snapshot = new ReviewSnapshot("fixture", "empty", "index",
                List.of(new ReviewSnapshot.Change(null, PATH)), (path, side) -> {
                    trace.add("readFile " + path + " " + side);
                    return Optional.of(source);
                });
        ChatModel model = (Prompt prompt) -> {
            AssistantMessage reply;
            if (prompt.getInstructions().getLast() instanceof ToolResponseMessage tool) {
                trace.add("answer");
                String text = tool.getResponses().getFirst().responseData();
                reply = new AssistantMessage(text.contains(DEFECT) ? answer : "{\"finished\":true,\"findings\":[]}");
            } else {
                trace.add("query");
                var call = new AssistantMessage.ToolCall("1", "function", "readFile",
                        "{\"path\":\"FeeCalculator.java\",\"side\":\"NEW\"}");
                reply = AssistantMessage.builder().toolCalls(List.of(call)).build();
            }
            return new ChatResponse(List.of(new Generation(reply)));
        };
        return new MockGroupReviewer(model).review(group, snapshot.id(), snapshot.readerFor(group), List.of());
    }

    @Test
    void readsFrozenSourceBeforeReporting() {
        var candidates = review(DEFECT, ANSWER);
        assertEquals(List.of("query", "readFile FeeCalculator.java NEW", "answer"), trace);
        assertEquals(1, candidates.size());
        assertEquals("CS-JAVA-001", candidates.getFirst().rule());
        assertEquals(FindingCandidate.Severity.MEDIUM, candidates.getFirst().severity());
        System.out.println("模拟调用 " + trace + "，候选问题 " + candidates.size());
    }

    @Test
    void returnsNoCandidateForCorrectedSource() {
        assertTrue(review(FIXED, ANSWER).isEmpty());
        assertEquals(List.of("query", "readFile FeeCalculator.java NEW", "answer"), trace);
        System.out.println("对照调用 " + trace + "，候选问题 0");
    }

    static Stream<String> invalidAnswers() {
        return Stream.of(ANSWER.replace("MEDIUM", "UNKNOWN"),
                ANSWER.replace("金额精度损失", ""),
                ANSWER.replace("\"rule\":\"CS-JAVA-001\",", ""),
                ANSWER.replace(PATH, "../FeeCalculator.java"),
                ANSWER.replace(PATH, "Other.java"),
                ANSWER.replace("new BigDecimal(amount)", "wrong snippet"),
                ANSWER.replace("true", "false"),
                "{\"finished\":true}", "{\"finished\":");
    }

    @ParameterizedTest
    @MethodSource("invalidAnswers")
    void rejectsMalformedOrUnsubstantiatedAnswer(String answer) {
        assertThrows(RuntimeException.class, () -> review(DEFECT, answer));
        assertEquals("answer", trace.getLast());
    }
}
