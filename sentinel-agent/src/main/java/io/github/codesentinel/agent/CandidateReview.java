package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.Proposal;
import tools.jackson.databind.JsonNode;

import java.util.EnumSet;
import java.util.List;

/** 每条候选单独绑定反例。先核对整批判定，再逐条应用，防止协议纠错时提前发布部分结果。 */
record CandidateReview(Proposal proposal, CandidateCheck check, ExceptionCheck exceptions,
                       TransactionCheck transaction, boolean wrongCandidateType) {
    static CandidateReview bind(Proposal proposal, Finding finding, List<CodeEvidence> evidence) {
        var exceptions = ExceptionCheck.bind(finding, evidence);
        return new CandidateReview(proposal, CandidateCheck.bind(finding, evidence), exceptions,
                TransactionCheck.bind(finding, evidence), exceptions.contradicts(finding.candidate()));
    }

    String feedback(List<CodeEvidence> evidence) {
        if (exceptions.active() || transaction.active()) return check.feedback()
                + (transaction.active() ? transaction.feedback() : "")
                + (exceptions.active() ? exceptions.feedback() : "")
                + (wrongCandidateType ? "候选正文的异常分类存在冲突。撤回后可另行提交有依据的独立问题。" : "");
        if (check != CandidateCheck.NONE) return check.feedback();
        var kinds = EnumSet.noneOf(CodeEvidence.Kind.class);
        for (var item : evidence) {
            if (item.path().equals(proposal.candidate().path()) && item.side() == proposal.candidate().side())
                kinds.add(item.kind());
        }
        if (kinds.contains(CodeEvidence.Kind.MONITOR_ACCESS)) {
            return "位置已核验。对照 MONITOR_ACCESS，把每个访问点的全部外层与内层锁代入实际参数。"
                    + "同一对象上共有的外层锁也互斥，不能只比较最内层。分别验证访问竞争与锁顺序死锁，"
                    + "若已有共同锁足以排除所报竞争，选 protected 并 withdraw。";
        }
        if (kinds.contains(CodeEvidence.Kind.TRANSACTION)) {
            return "位置已核验。按实调签名逐字核对 TRANSACTION 对应声明，区分强制类型转换和同名重载。"
                    + "明确本次写入是否参与调用者事务、失败时实际抛出的异常与适用的回滚规则，再确认或撤回。";
        }
        if (kinds.contains(CodeEvidence.Kind.TEST_ASSERTION)) {
            return "位置已核验。核对同一测试与同一对象。保持夹具和约定初值不变，说明现有断言全通过时哪项约定仍能失效。"
                    + "若只要求再次断言固定初值，或假设夹具被改动，请撤销。初值可变时另核实增量约束。";
        }
        return "位置已核验。请查找反例后用 resolveFinding 复核。";
    }

    String conflict(JsonNode decision) {
        boolean confirm = decision.get("decision").asString().equals("confirm");
        String reason = decision.get("reason").asString();
        String assessment = decision.get("assessment").asString();
        if (!ResolutionCheck.consistent(confirm, assessment, reason))
            return "复核依据、判定与操作冲突。重新核实实调方法及保护，只有 violated 才能 confirm，"
                    + "protected 或 unproven 必须 withdraw。不要仅改写结论";
        if (transaction.contradicts(assessment, reason))
            return "复核与同一入口的事务事实冲突。" + transaction.feedback();
        if (exceptions.contradicts(reason) || confirm && wrongCandidateType)
            return "异常分类与同一入口的类型事实冲突。" + exceptions.feedback()
                    + "原候选若因分类错误而不成立，请撤回。";
        if ((confirm || check == CandidateCheck.EMPTY_MATCH) && check.contradicts(reason))
            return "复核依据与同一处已解析的事实冲突。" + check.feedback();
        return null;
    }
}
