package io.github.codesentinel.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiChatModelTest {
    @Test
    void bindsToolResultToProviderIdAndReadsUsage() {
        String response = """
                {"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
                  {"type":"function","id":"a","function":{"name":"readFile","arguments":"{}"}}
                ]}}],"usage":{"prompt_tokens":123,"completion_tokens":45,"total_tokens":168}}
                """;
        var parsed = OpenAiChatModel.parse(response.getBytes(StandardCharsets.UTF_8));
        assertEquals(168, parsed.getMetadata().getUsage().getTotalTokens());
        var tool = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("a", "readFile", "fixture"))).build();
        var prompt = new Prompt(new SystemMessage("安全边界"), new UserMessage("分析"),
                parsed.getResult().getOutput(), tool);
        var body = ToolSpec.JSON.readTree(OpenAiChatModel.payload(prompt, "test", false));
        assertEquals("system", body.at("/messages/0/role").asString());
        assertEquals("a", body.at("/messages/2/tool_calls/0/id").asString());
        assertEquals("a", body.at("/messages/3/tool_call_id").asString());
        assertEquals("fixture", body.at("/messages/3/content").asString());
        assertEquals(10, body.path("tools").size());
        assertFalse(body.has("thinking"));
        assertThrows(ModelFailure.class, () -> OpenAiChatModel.parse("{".getBytes(StandardCharsets.UTF_8)));
        assertTrue(OpenAiChatModel.parse(response.replace("tool_calls", "length")
                .getBytes(StandardCharsets.UTF_8)).getResults().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.invalid", "https://user@example.invalid",
            "https://example.invalid?query", "https://example.invalid#test"})
    void rejectsUnsafeConfigurationBeforeHttp(String base) {
        assertThrows(IllegalArgumentException.class, () ->
                new OpenAiChatModel(URI.create(base), "test", "fixture", Duration.ofSeconds(1)));
    }
}
