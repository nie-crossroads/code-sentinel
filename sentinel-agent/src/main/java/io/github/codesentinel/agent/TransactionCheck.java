package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.text.Normalizer;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;

/** 监听阶段和显式回滚规则属于方法级事实。冲突只要求重审，不能据此直接决定整个方法安全。 */
final class TransactionCheck {
    static final TransactionCheck NONE = new TransactionCheck(null, null, "");
    private final CodeEvidence.Kind phase;
    private final String exception;
    private final String proposal;

    private TransactionCheck(CodeEvidence.Kind phase, String exception, String proposal) {
        this.phase = phase;
        this.exception = exception;
        this.proposal = proposal;
    }

    static TransactionCheck bind(Finding finding, List<CodeEvidence> evidence) {
        var proof = finding.evidence();
        if (finding.line() == null || proof.side() != ReviewSnapshot.Side.NEW || !proof.changed()
                || proof.resolution() != CodeEvidence.Resolution.RESOLVED || proof.symbol() == null) return NONE;
        var phases = EnumSet.noneOf(CodeEvidence.Kind.class);
        var exceptions = new HashSet<String>();
        for (var e : evidence) {
            if (e.resolution() != CodeEvidence.Resolution.RESOLVED || e.side() != proof.side()
                    || !proof.snapshotId().equals(e.snapshotId()) || !proof.path().equals(e.path())
                    || !proof.symbol().equals(e.caller())) continue;
            switch (e.kind()) {
                case TX_AFTER_COMMIT, TX_BEFORE_COMMIT -> phases.add(e.kind());
                case TX_EXPLICIT_ROLLBACK -> exceptions.add(e.symbol());
                default -> { }
            }
        }
        var phase = phases.size() == 1 ? phases.iterator().next() : null;
        String exception = exceptions.size() == 1 ? exceptions.iterator().next() : null;
        if (phase == null && exception == null) return NONE;
        var c = finding.candidate();
        return new TransactionCheck(phase, exception, c.title() + "。" + c.trigger() + "。" + c.impact());
    }

    boolean active() { return this != NONE; }

    String feedback() {
        String fact = "";
        if (phase == TX_AFTER_COMMIT) fact = "TX_AFTER_COMMIT 仅在发布事务成功提交后触发。物理提交失败、延迟约束检查失败或回滚时不会触发该监听。";
        if (phase == TX_BEFORE_COMMIT) fact = "TX_BEFORE_COMMIT 发生在提交之前。检查后续提交失败时外部动作能否撤销。";
        if (exception != null) fact += "TX_EXPLICIT_ROLLBACK 表示显式 rollbackFor 已覆盖该逃逸类型，不要用默认规则否定它。"
                + "核对代理边界、同一事务写入及其他独立副作用。";
        return fact + "已有保护时选 protected 并 withdraw。若有不同的违约路径，说明其依据，不能保留与事实冲突的原候选。";
    }

    private static final Pattern OTHER_PATH = Pattern.compile(
            "(?i)REQUIRES_NEW|NOT_SUPPORTED|独立(?:事务|提交)|另一(?:个)?事务|其他事务|跨事务|自调用|绕过代理|未经过?代理|直接调用监听|手动调用");
    private static final Pattern TOO_EARLY = Pattern.compile(
            "(?:AFTER_COMMIT|监听器?|回调)[^。,;]{0,30}(?:提交(?:成功|完成)?(?:之?前|过程中)|延迟(?:外键|约束)(?:校验|检查)?之?前|尚未(?:物理)?提交)"
                    + "|(?:回滚|提交失败|约束失败)(?:后|时|的情况下)?(?:,|却|仍然?|依然|也|还|会|可能|已经?){1,5}"
                    + "(?:触发|调用|执行|发出|发送|通知|收到)"
                    + "|(?:物理提交|延迟约束)[^。,;]{0,15}尚未(?:完成|进行)"
                    + "|(?:AFTER_COMMIT|监听器?|回调)[^。,;]{0,12}后才(?:进行|完成)?(?:物理)?提交");
    private static final Pattern TOO_LATE = Pattern.compile(
            "(?:BEFORE_COMMIT|监听器?|回调)[^。;]{0,18}(?:仅在|只在|必须等)?提交(?:成功|完成)(?:之?后)?才(?:执行|触发|发送|调用)");
    private static final Pattern AFTER_SUCCESS = Pattern.compile(
            "(?:仅在|只在|必须等到)?(?:成功提交|提交成功)(?:之?后)?才?(?:会)?(?:执行|触发|发送|调用|回调)");
    private static final Pattern NO_ROLLBACK_EVENT = Pattern.compile(
            "(?:回滚|提交失败)(?:时|后|则|,|均|也){0,4}(?:不会|不|未)(?:再)?(?:执行|触发|发送|调用|回调)");
    private static final Pattern DENIES_RULE = Pattern.compile(
            "(?:未|没有|缺少|无)(?:声明|配置|设置|指定)?rollbackFor"
                    + "|(?<!默认)(?:不会|不|未|无法|不能)(?:触发|导致|进行)?回滚"
                    + "|rollbackFor(?:未|不|没有)(?:生效|覆盖|匹配|适用)");
    private static final Pattern RULE_RECOGNIZED = Pattern.compile(
            "rollbackFor(?:=|\\(|[^。;]{0,18}(?:覆盖|匹配|列出|指定|声明|包含|生效|适用|语义))|显式(?:回滚|覆盖|列出)");
    private static final String UNKNOWN = "(?:未知|不明|未展示|未说明|未提供|缺少|缺失|无法确认|不确定|未给出|是否|无法判断|未见)";
    private static final String CONTEXT = "(?:代理|同一事务|已提交|事务边界|逃逸|合同|契约|约定|业务|调用方|发布方|发布路径|实际写入|上下文|实现)";
    private static final Pattern UNKNOWN_BOUNDARY = Pattern.compile(
            UNKNOWN + "[^。;]{0,16}" + CONTEXT + "|" + CONTEXT + "[^。;]{0,16}" + UNKNOWN);
    private static final Pattern TYPE = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*");
    private static final Pattern CONVERSION = Pattern.compile(
            "^[,，]?(?:被)?(?:catch)?(?:捕获后)?(?:包装为|包装成|转成|转换成|转换为|转为|改抛)(?:受检异常)?$");

    boolean contradicts(String assessment, String reason) {
        if (!active()) return false;
        boolean confirm = "violated".equals(assessment);
        String text = compact(reason);
        String claim = compact(proposal);
        if (OTHER_PATH.matcher(text).find() || OTHER_PATH.matcher(claim).find()) return false;
        boolean insufficient = "unproven".equals(assessment);
        if (insufficient && UNKNOWN_BOUNDARY.matcher(text).find()) return false;
        // 保护性撤回允许直接纠正原候选。确认时正文也会公开，只修正 reason 仍不足以发布。
        if (phase == TX_AFTER_COMMIT && confirm && (early(claim) || early(text))) return true;
        if (phase == TX_AFTER_COMMIT && insufficient && early(claim)
                && AFTER_SUCCESS.matcher(text).find() && NO_ROLLBACK_EVENT.matcher(text).find()) return true;
        if (phase == TX_BEFORE_COMMIT && "protected".equals(assessment) && TOO_LATE.matcher(text).find()) return true;
        if (exception == null || "protected".equals(assessment)) return false;
        var proposed = exceptionIn(proposal);
        var reviewed = exceptionIn(reason);
        if (proposed == Reference.OTHER || reviewed == Reference.OTHER) return false;
        if (proposed != Reference.TARGET && reviewed != Reference.TARGET) return false;
        if (confirm) return DENIES_RULE.matcher(text).find()
                || proposed == Reference.TARGET && DENIES_RULE.matcher(claim).find();
        return insufficient && reviewed == Reference.TARGET && RULE_RECOGNIZED.matcher(text).find();
    }

    private static boolean early(String text) {
        return TOO_EARLY.matcher(text).find() && !text.contains("并非") && !text.contains("不是")
                && !text.contains("不会在") && !text.contains("不能在");
    }

    private enum Reference { NONE, TARGET, OTHER }

    private Reference exceptionIn(String text) {
        String simple = exception.substring(exception.lastIndexOf('.') + 1);
        // 默认规则的常见并列表述不是另一条异常路径。若混杂其他具体类型，不跨类型推断。
        String types = text.replace("RuntimeException/Error", "");
        var matcher = TYPE.matcher(types);
        var result = Reference.NONE;
        int otherEnd = -1;
        while (matcher.find()) {
            var type = matcher.group().replaceFirst("\\.class$", "");
            if (exception.equals(type) || simple.equals(type)) {
                // 明确从另一类型转换为当前类型的 cause 与逃逸异常属于同一路径。
                if (otherEnd >= 0 && (matcher.start() - otherEnd > 40
                        || !CONVERSION.matcher(compact(types.substring(otherEnd, matcher.start()))).matches()))
                    return Reference.OTHER;
                otherEnd = -1;
                result = Reference.TARGET;
            } else if (type.endsWith("Exception") || type.endsWith("Error")) {
                if (otherEnd >= 0) return Reference.OTHER;
                otherEnd = matcher.end();
            }
        }
        return otherEnd >= 0 ? Reference.OTHER : result;
    }

    private static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\s`*]+", "");
    }
}
