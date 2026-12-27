package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.util.EnumSet;
import java.util.List;

/** 将本轮提供的静态证据映射到一次可选的空结论复核，不增加会话预算。 */
enum EmptyReviewCheck {
    COUNTER("状态变更与计数同步",
            "对照 COUNTER_SYNC 里的两个入口，核实单独修改状态是否改变展示条件但未同步计数。"
                    + "检查调用方补偿、外层事务与已有保护，不能只凭方法名判定。"),
    IDENTIFIER("同秒 ID 唯一性",
            "按 ID_COLLISION 的实际时间精度核实同一秒重复生成的可达性、有限随机范围、冲突后的重试和唯一约束。"
                    + "核对碰撞后是否会丢失操作，随机本身不能证明违约。"),
    MAPPER("读取路径与实际写入",
            "用 MAPPER_SQL 的实际写入列、过滤条件核对读取入口是否触发全量更新，以及审核操作是否已同步状态。"
                    + "动态或缺失 SQL 不作确定性推断。"),
    PERSISTENCE("持久化与外部副作用",
            "按本片线索核对合法地址被截断后是否还会实际使用，更新命中零行是否错误地返回成功，"
                    + "或事务回滚时旧文件是否已经被删除。注意展示摘要、幂等操作、提交后清理与补偿。"),
    PERMITS("信号量获取与释放条件",
            "核对 PERMIT_EXCESS 或 PERMIT_SHORTFALL。使用合法非空输入，设已有任务仍在执行，"
                    + "分别核算另一次获取成功、失败或中断时 finally 的许可增减。核实是否突破容量或遗失许可，不重提已撤回的无关候选。"),
    DECIMAL("金额运算与业务边界",
            "按当前证据核实金额合同。DECIMAL_MAX 区分封顶和保底，IGNORED_ADD 区分零与非零，ABS_ADD 核对负值是否允许，"
                    + "DIFFERENCE_DOWN 用合法的负差额检查向零和向下舍入。核对真实操作数顺序和业务可达性。"),
    BEFORE_COMMIT("提交前监听与回滚",
            "核对 TX_BEFORE_COMMIT 的不可撤销操作和提交失败路径，不假定所有监听器都要求提交成功。"),
    EMPTY_STREAM("空集合与断言覆盖",
            "对 EMPTY_MATCH 保持夹具不变，只让被测方法返回空集合。allMatch 仍为 true。核对是否违反必需元素约定且仍通过全部断言。"),
    BINDING("SQL 位置绑定与实参来源",
            "逐项检查 SQL_BINDING_PERMUTED。将互不相等的合法值代入实际绑定，核对更新了哪行、写入哪个值以及业务要求。"),
    SHIFT("精确转换与金额单位",
            "沿 EXACT_SHIFT 分别核实来源和接收端单位。检查小数点方向、精确转 long 时的非整值异常和整值下的到账金额。"),
    CHECKED("受检异常与事务写入顺序",
            "沿 CHECKED_ROLLBACK 查验先写入后抛受检异常的路径及最终回滚规则。");

    final String label;
    final String prompt;

    EmptyReviewCheck(String label, String prompt) {
        this.label = label;
        this.prompt = prompt;
    }

    static EnumSet<EmptyReviewCheck> forEvidence(List<CodeEvidence> evidence) {
        var checks = EnumSet.noneOf(EmptyReviewCheck.class);
        for (var e : evidence) {
            if (!e.changed() || e.side() != ReviewSnapshot.Side.NEW) continue;
            if (e.kind() == CodeEvidence.Kind.CHECKED_ROLLBACK) checks.add(CHECKED);
            if (e.resolution() != CodeEvidence.Resolution.RESOLVED) continue;
            switch (e.kind()) {
                case PERMIT_EXCESS, PERMIT_SHORTFALL -> checks.add(PERMITS);
                case DECIMAL_MAX, IGNORED_ADD, DIFFERENCE_DOWN, ABS_ADD -> checks.add(DECIMAL);
                case TX_BEFORE_COMMIT -> checks.add(BEFORE_COMMIT);
                case EMPTY_MATCH -> checks.add(EMPTY_STREAM);
                case SQL_BINDING_PERMUTED -> checks.add(BINDING);
                case EXACT_SHIFT -> checks.add(SHIFT);
                default -> { }
            }
        }
        return checks;
    }

    static boolean persistence(CodeEvidence e) {
        return e.changed() && e.side() == ReviewSnapshot.Side.NEW && switch (e.kind()) {
            case TRUNCATION, IGNORED_UPDATE, TX_EXTERNAL_EFFECT -> true;
            default -> false;
        };
    }
}
