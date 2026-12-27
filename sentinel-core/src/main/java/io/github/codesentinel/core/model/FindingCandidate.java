package io.github.codesentinel.core.model;

import java.util.Objects;

/** 仅通过结构校验的线索，不携带可直接发布的行号。 */
public record FindingCandidate(String rule, Severity severity, String title, String path,
                               ReviewSnapshot.Side side, String snippet, String trigger,
                               String impact, String advice, String verify) {
    public enum Severity { HIGH, MEDIUM, LOW }

    public FindingCandidate withSeverity(Severity level) {
        return level == severity ? this : new FindingCandidate(rule, level, title, path, side, snippet,
                trigger, impact, advice, verify);
    }

    public FindingCandidate {
        Checks.text(rule, "规则编号");
        Objects.requireNonNull(severity, "风险等级");
        Checks.text(title, "标题");
        Checks.path(path);
        Objects.requireNonNull(side, "变更侧");
        Checks.text(snippet, "原文片段");
        snippet = snippet.replace("\r\n", "\n").replace('\r', '\n').stripTrailing();
        Checks.text(trigger, "触发条件");
        Checks.text(impact, "影响");
        Checks.text(advice, "建议");
        Checks.text(verify, "验证步骤");
    }
}
