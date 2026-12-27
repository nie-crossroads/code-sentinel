package io.github.codesentinel.agent;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.core.JacksonException;

import java.io.EOFException;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import javax.net.ssl.SSLException;

import static io.github.codesentinel.agent.ToolSpec.JSON;

/** 非流式 OpenAI Chat Completions 适配器。一次 call 只发送一次，不自动重定向或切换模型。 */
public final class OpenAiChatModel implements ChatModel {
    private static final int MAX_RESPONSE = 256 * 1024;
    private final HttpClient client;
    private final URI endpoint;
    private final String model;
    private final String key;
    private final Duration timeout;

    public OpenAiChatModel(URI base, String model, String key, Duration timeout) {
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null || key.isBlank()
                || !model.matches("[a-zA-Z0-9._:/-]{1,128}")) {
            throw new IllegalArgumentException("需要受信任的 HTTPS 基础地址、模型名和密钥");
        }
        this.endpoint = URI.create(base.toString().replaceAll("/+$", "") + "/chat/completions");
        this.model = model;
        this.key = key;
        this.timeout = timeout;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        var body = payload(prompt, model, endpoint.getHost().equalsIgnoreCase("api.deepseek.com"));
        if (body.length > 512 * 1024) throw new ModelFailure("组内上下文超过请求上限", false);
        var request = HttpRequest.newBuilder(endpoint).timeout(timeout).header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                int status = response.statusCode();
                if (status != 200) throw httpFailure(status, response.headers().firstValue("Retry-After").orElse(""));
                var bytes = stream.readNBytes(MAX_RESPONSE + 1);
                if (bytes.length > MAX_RESPONSE) throw new ModelFailure("模型响应过大", false);
                return parse(bytes);
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new ModelFailure("模型调用已取消", false);
        } catch (IOException network) {
            throw networkFailure(network);
        }
    }

    static ModelFailure networkFailure(IOException failure) {
        boolean temporary = false;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SSLException || t instanceof UnknownHostException || t instanceof ConnectException
                    || t instanceof NoRouteToHostException || t instanceof java.nio.channels.UnresolvedAddressException) {
                temporary = false;
                break;
            }
            if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException
                    || t instanceof EOFException || t instanceof SocketException) temporary = true;
        }
        return new ModelFailure(failure instanceof HttpTimeoutException ? "模型请求超时"
                : "模型连接失败，请检查 HTTPS 地址和网络", temporary);
    }

    static ModelFailure httpFailure(int status, String after) {
        boolean temporary = switch (status) {
            case 429, 500, 502, 503, 504 -> true;
            default -> false;
        };
        return new ModelFailure("模型服务 HTTP " + status,
                temporary ? ModelFailure.Kind.TEMPORARY : ModelFailure.Kind.PERMANENT, retryDelay(after));
    }

    private static long retryDelay(String value) {
        if (value.isBlank()) return 0;
        if (value.matches("[0-9]+")) {
            try { return Math.multiplyExact(Long.parseLong(value), 1000); }
            catch (ArithmeticException | NumberFormatException overflow) { return Long.MAX_VALUE; }
        }
        try {
            var until = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0, Duration.between(Instant.now(), until).toMillis());
        } catch (DateTimeParseException malformed) {
            return 0;
        }
    }

    static byte[] payload(Prompt prompt, String model, boolean deepSeek) {
        var messages = new ArrayList<Object>();
        for (var message : prompt.getInstructions()) {
            if (message instanceof ToolResponseMessage result) {
                for (var item : result.getResponses()) {
                    messages.add(Map.of("role", "tool", "tool_call_id", item.id(), "content", item.responseData()));
                }
            } else if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                var calls = assistant.getToolCalls().stream().map(c -> Map.of("id", c.id(), "type", "function",
                        "function", Map.of("name", c.name(), "arguments", c.arguments()))).toList();
                messages.add(Map.of("role", "assistant", "content", "", "tool_calls", calls));
            } else {
                messages.add(Map.of("role", message.getMessageType().getValue(), "content", message.getText()));
            }
        }
        var available = prompt instanceof ToolPrompt turn ? turn.tools() : ToolSpec.ALL;
        var tools = available.stream().map(ToolSpec::definition).map(d -> Map.of("type", "function",
                "function", Map.of("name", d.name(), "description", d.description(), "parameters", JSON.readTree(d.inputSchema())))).toList();
        var request = new LinkedHashMap<String, Object>();
        request.put("model", model);
        request.put("messages", messages);
        request.put("tools", tools);
        request.put("max_tokens", 2048);
        request.put("stream", false);
        if (deepSeek) {
            request.put("thinking", Map.of("type", "disabled"));
            // 待复核或纠错阶段只有一个合法工具时，同时约束服务端选择和本地白名单。
            request.put("tool_choice", available.size() == 1
                    ? Map.of("type", "function", "function", Map.of("name", available.getFirst().name()))
                    : "required");
        }
        return JSON.writeValueAsBytes(request);
    }

    static ChatResponse parse(byte[] bytes) {
        try {
            var root = JSON.readTree(bytes);
            var metadata = ChatResponseMetadata.builder();
            // 评测对账只需要供应商返回的模型名和缓存用量，不保留请求或响应正文。
            var name = root.path("model").asString("");
            if (name.matches("[a-zA-Z0-9._:/-]{1,128}")) metadata.model(name);
            var hit = root.at("/usage/prompt_cache_hit_tokens");
            if (hit.isInt() && hit.asInt() >= 0) metadata.keyValue("cacheHitTokens", hit.asInt());
            var usage = root.at("/usage/total_tokens");
            if (usage.isInt() && usage.asInt() > 0) {
                metadata.usage(new DefaultUsage(root.at("/usage/prompt_tokens").asInt(0),
                        root.at("/usage/completion_tokens").asInt(0), usage.asInt()));
            }
            var choices = root.path("choices");
            var calls = root.at("/choices/0/message/tool_calls");
            if (choices.size() != 1 || !"tool_calls".equals(root.at("/choices/0/finish_reason").asString(""))
                    || !calls.isArray() || calls.size() != 1 || !calls.at("/0/function/arguments").isString()) {
                return new ChatResponse(List.of(), metadata.build());
            }
            var call = new AssistantMessage.ToolCall(calls.at("/0/id").asString(""), calls.at("/0/type").asString(""),
                    calls.at("/0/function/name").asString(""), calls.at("/0/function/arguments").asString());
            var message = AssistantMessage.builder().toolCalls(List.of(call)).build();
            return new ChatResponse(List.of(new Generation(message)), metadata.build());
        } catch (JacksonException | IllegalArgumentException malformed) {
            throw new ModelFailure("模型响应格式无效", ModelFailure.Kind.MALFORMED, 0);
        }
    }
}
