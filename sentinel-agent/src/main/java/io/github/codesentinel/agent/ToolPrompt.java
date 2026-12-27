package io.github.codesentinel.agent;

import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

/** 本轮可用的工具由本地状态决定，不能由模型或输入文件指定。 */
final class ToolPrompt extends Prompt {
    private final List<ToolSpec> tools;

    ToolPrompt(Prompt prompt, List<ToolSpec> tools) {
        super(prompt.getInstructions(), prompt.getOptions());
        this.tools = List.copyOf(tools);
    }

    List<ToolSpec> tools() { return tools; }
}
