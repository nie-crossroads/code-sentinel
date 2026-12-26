package io.github.niecrossroads.codesentinel.cli;

import io.github.niecrossroads.codesentinel.core.model.CodeEvidence;
import io.github.niecrossroads.codesentinel.core.model.FindingCandidate;
import io.github.niecrossroads.codesentinel.core.model.ReviewGroup;
import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot;
import io.github.niecrossroads.codesentinel.core.port.GroupReviewer;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;

import java.util.List;

/** 只在测试中组装，固定执行一次 readFile 和一次结构化答复。 */
record MockGroupReviewer(ChatModel model) implements GroupReviewer {
    record ReadFile(String path, ReviewSnapshot.Side side) {}
    record Answer(boolean finished, List<FindingCandidate> findings) {}

    @Override
    public List<FindingCandidate> review(ReviewGroup group, String snapshotId, ReviewSnapshot.Reader reader,
                                         List<CodeEvidence> evidence) {
        var request = new UserMessage("快照 " + snapshotId + "，审查目标 " + group.targets());
        var assistant = model.call(new Prompt(request)).getResult().getOutput();
        if (assistant.getToolCalls().size() != 1 || !"readFile".equals(assistant.getToolCalls().getFirst().name())) {
            throw new IllegalArgumentException("仅允许一次只读查询");
        }
        var tool = assistant.getToolCalls().getFirst();
        var input = new BeanOutputConverter<>(ReadFile.class).convert(tool.arguments());
        String source = reader.readFile(input.path(), input.side()).orElseThrow();
        var response = new ToolResponse(tool.id(), tool.name(), source);
        var result = ToolResponseMessage.builder().responses(List.of(response)).build();
        String json = model.call(new Prompt(request, assistant, result)).getResult().getOutput().getText();
        Answer answer = new BeanOutputConverter<>(Answer.class).convert(json);
        if (answer == null || !answer.finished() || answer.findings() == null) {
            throw new IllegalArgumentException("缺少结束标记或候选问题清单");
        }
        for (var candidate : answer.findings()) {
            if (!group.targets().contains(candidate.path()) || !candidate.path().equals(input.path())
                    || candidate.side() != input.side() || !source.contains(candidate.snippet())) {
                throw new IllegalArgumentException("候选问题与本次读取的目标或片段不符");
            }
        }
        return List.copyOf(answer.findings());
    }
}
