package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.text.Normalizer;
import java.util.List;
import java.util.regex.Pattern;

/** 确定性证据只能反驳同一处的具体断言，不能证明整个方法安全。冲突时保留候选交还复核。 */
enum CandidateCheck {
    NONE(""),
    CAP("max 始终取较大者。若合同是据实封顶，应取较小者。核对低于、等于和高于上限三种情况，区分保底与封顶。"),
    IGNORED_ADD("BigDecimal.add 不改变原值。忽略返回值时，加数为零可能数值相同，不能据此推断所有输入均有金额损失。核对零值和非零值。"),
    DIFFERENCE_DOWN("按代码中减数顺序推演负差额。DOWN 向零，FLOOR 向负无穷。对照是否必须向下取整及负差额是否可达，金额数值变大可能意味着少退。"),
    ABS_ADD("对负数取绝对值再相加，比直接加负数多出其绝对值的两倍。需核对是否允许负值以及符号合同。"),
    PERMIT_RISK("对照同一信号量在获取成功、失败或抛出中断异常时的许可增减。try 内 return 仍执行 finally。核实路径是否可达、是否另有交接约定。"),
    PERMIT_BALANCED("此处获取与释放数量已按进入 finally 的路径对齐，不能仅凭出现 release 认定失败时多释放。另查其他操作。"),
    JOINS("实调签名声明 REQUIRED。若共享事务，外层回滚同时撤销该写入。核实是否误读了另一重载的 REQUIRES_NEW。"),
    INDEPENDENT("实调签名声明 REQUIRES_NEW。核对代理和独立提交的先后顺序。"),
    ROLLBACK("该运行时异常按入口规则回滚。同一事务内先前的写入会被撤销，原状态保留。核对合同要求和是否有独立副作用。"),
    EXCLUDED("入口最具体的排除规则覆盖了该运行时异常。核对该异常是否逃逸、前序写入能否提交。"),
    EMPTY_MATCH("空流上 allMatch 返回 true。保持输入与合同不变，令结果为空，逐条检查同一结果上的其他断言。若合同允许为空，不报缺少非空约束。"),
    NONEMPTY("非空约束已经覆盖这个结果，不能只因缺少单独的非空断言报错。另查是否仍可遗漏某个必需元素。"),
    SQL_ALIGNED("按 JDBC 最终接收顺序，各个位置的列与值来源名称已经对应。对照 SQL_BINDING_ALIGNED 逐项列出实际绑定。若另有业务约定，说明具体差异。"),
    SQL_PERMUTED("按 JDBC 最终接收顺序，列与值来源名称交叉。对照 SQL_BINDING_PERMUTED 和合同，分别核对 WHERE 选行和 SET 写值。名称不能单独证明缺陷。"),
    RIGHT("JDK 右移两位等于乘 100，精确转 long 不再乘除。元转分方向正确。另核对两端单位、非整分、重复换算和溢出。"),
    LEFT("JDK 左移两位等于除以 100。核对单位，精确转 long 会拒绝非整数。"),
    PLAIN("直接减法保留两个标度中的较大者。二者均为 2 时，toPlainString 保留两位小数，包括 0.00。另查标度不固定的合法输入。");

    private final String fact;
    CandidateCheck(String fact) { this.fact = fact; }

    String feedback() {
        return "位置已核验。" + fact + " 若已保护，用 resolveFinding 选择 protected 和 withdraw。"
                + "若仍违约，说明能绕过此保护的合法条件。";
    }

    static CandidateCheck bind(Finding finding, List<CodeEvidence> evidence) {
        var proof = finding.evidence();
        if (finding.line() == null || proof.symbol() == null || proof.side() != ReviewSnapshot.Side.NEW) return NONE;
        CandidateCheck bound = NONE;
        for (var item : evidence) {
            if (!item.changed() || item.resolution() != CodeEvidence.Resolution.RESOLVED
                    || !item.snapshotId().equals(proof.snapshotId()) || !item.path().equals(proof.path())
                    || item.side() != proof.side() || !proof.symbol().equals(item.caller())
                    || item.startLine() != finding.line() || item.endLine() > proof.endLine()
                    || item.snippet().length() >= 320 || !finding.candidate().snippet().contains(item.snippet())) continue;
            var current = switch (item.kind()) {
                case DECIMAL_MAX -> CAP;
                case IGNORED_ADD -> IGNORED_ADD;
                case DIFFERENCE_DOWN -> DIFFERENCE_DOWN;
                case ABS_ADD -> ABS_ADD;
                case PERMIT_EXCESS, PERMIT_SHORTFALL -> PERMIT_RISK;
                case PERMIT_BALANCED -> PERMIT_BALANCED;
                case TX_JOINS -> JOINS;
                case TX_INDEPENDENT -> INDEPENDENT;
                case TX_ROLLBACK -> ROLLBACK;
                case TX_EXCLUDED -> EXCLUDED;
                case EMPTY_MATCH -> EMPTY_MATCH;
                case NONEMPTY_ASSERTION -> NONEMPTY;
                case SQL_BINDING_ALIGNED -> SQL_ALIGNED;
                case SQL_BINDING_PERMUTED -> SQL_PERMUTED;
                case PLAIN_SUBTRACTION -> PLAIN;
                case EXACT_SHIFT -> switch (item.symbol()) {
                    case "java.math.BigDecimal.movePointRight(int)" -> RIGHT;
                    case "java.math.BigDecimal.movePointLeft(int)" -> LEFT;
                    default -> NONE;
                };
                default -> NONE;
            };
            if (current == NONE) continue;
            if (bound != NONE) return NONE;
            bound = current;
        }
        return bound;
    }

    // 只纠正明确反向的断言。不把缺少单位、不同输入标度或外部资源等其他风险静默丢弃。
    private static final Pattern WRONG_MODE = Pattern.compile(
            "(?:该重载|实调|实际调用|该方法|传播(?:属性|行为)?|调用目标)[^。；;]{0,32}(?:为|是|=|声明|采用)(?:Propagation\\.)?REQUIRES_NEW");
    private static final Pattern LOST_STATE = Pattern.compile(
            "(?:回滚|撤销)[^。；;]{0,32}(?:原(?:始)?(?:位置|记录|状态|数据|绑定)(?:已|仍|会)?(?:丢失|消失|被删除|不存在)|(?:不在|未恢复到|无法保留)原(?:始)?(?:状态|位置))");
    private static final Pattern YUAN = Pattern.compile("(?:元转分|以元(?:为单位|计)|单位为元|人民币元|输入为元|返回元)");
    private static final Pattern CLAIMS_EMPTY_PASSES = Pattern.compile(
            "(?:返回空(?:集合|列表|集)|结果为空|空(?:集合|列表|集)作为结果)(?:时|也|仍|然|会|能|可|可以|都|照样|依然|将|,){0,6}"
                    + "(?:通过(?:所有|全部|现有)?断言|使(?:现有|所有|全部)断言通过)");
    private static final Pattern WRONG_EMPTY_MATCH = Pattern.compile(
            "(?i)(?:allMatch(?:\\(\\))?(?:对|在|作用于)?空(?:流|集合|列表)|空(?:流|集合|列表)(?:上|时|的|,)?allMatch(?:\\(\\))?)"
                    + "(?:时|上|会|恒|,|也){0,4}(?:返回|为|等于)(?:false|假)");
    private static final Pattern REVERSED_BINDING = Pattern.compile(
            "(?:占位符|实参|参数|绑定|传参|(?:占位符|实参|参数|绑定)[^。；;]{0,100}两者)(?:的|与列|与占位符|与实参|绑定|传入|位置|传递|实际|顺序|次序|被|发生|完全|正好|恰好){0,6}"
                    + "(?:颠倒|倒置|相反|反了|传反|绑反|错位|互换|调换|对调|顺序错误|顺序不符)");
    private static final Pattern CENT = Pattern.compile("(?:元转分|以分(?:表示|为单位|计)|单位为分|分值|转为分)");
    private static final Pattern WRONG_SHIFT = Pattern.compile("(?:元转分应(?:当|该)?(?:左移|除以100|用movePointLeft)|"
            + "(?:金额|分值|结果|数值|款项)(?:被|多|额外|错误地)?放大(?:了)?(?:100|一百)倍)");
    private static final Pattern BOTH_TWO = Pattern.compile("(?:均|都|两者|双方|两端)(?:是|为|有)?(?:固定)?(?:标度|scale|小数位数)?(?:为|=)?(?:2|两)(?:位|[，。,)])");
    private static final Pattern LOST_SCALE = Pattern.compile("toPlainString(?:\\(\\))?(?:会|直接)?(?:丢|去|忽略|不保留|输出[“\"「]?0[”\"」])");

    boolean contradicts(String reason) {
        String text = Normalizer.normalize(reason, Normalizer.Form.NFKC).replaceAll("\\s+", "");
        return switch (this) {
            case EMPTY_MATCH -> WRONG_EMPTY_MATCH.matcher(text).find() && !text.contains("并非") && !text.contains("不是");
            case NONEMPTY -> CLAIMS_EMPTY_PASSES.matcher(text).find()
                    && !text.contains("并非") && !text.contains("不是") && !text.contains("无法");
            case SQL_ALIGNED -> REVERSED_BINDING.matcher(text).find()
                    && !text.contains("并非") && !text.contains("没有") && !text.contains("不存在")
                    && !text.contains("不是") && !text.contains("排除")
                    && !text.contains("并未") && !text.contains("未发生")
                    && !text.contains("约定要求") && !text.contains("合同要求") && !text.contains("业务要求");
            case JOINS -> WRONG_MODE.matcher(text).find() && !text.contains("另一重载")
                    && !text.contains("应为REQUIRES_NEW") && !text.contains("改为REQUIRES_NEW");
            case ROLLBACK -> LOST_STATE.matcher(text).find()
                    && !text.contains("独立事务") && !text.contains("外部");
            case RIGHT -> YUAN.matcher(text).find() && CENT.matcher(text).find() && WRONG_SHIFT.matcher(text).find()
                    && !text.contains("再次") && !text.contains("重复") && !text.contains("二次");
            case PLAIN -> BOTH_TWO.matcher(text).find() && LOST_SCALE.matcher(text).find()
                    && !text.contains("并非") && !text.contains("不保证") && !text.contains("不一定");
            default -> false;
        };
    }
}
