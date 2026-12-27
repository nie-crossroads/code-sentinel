package io.github.codesentinel.agent;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** 结构化判定优先。只识别明确的结论短句，不以正文提到“撤销”或“回滚”来改判。 */
final class ResolutionCheck {
    private static final Pattern SENTENCE = Pattern.compile("[。.!！?？;；\\r\\n]+");
    private static final String START = "(?:^|[,，:：])\\s*(?:最终|结论|故|因此|应当|应|需要|建议|决定|予以){0,3}";
    private static final Pattern WITHDRAW = Pattern.compile(START
            + "(?:撤销|撤回|不确认|withdraw|(?:原)?(?:问题|缺陷|候选|风险|结论)(?:不成立|不存在)|"
            + "(?:未发现|不存在|没有|无)(?:可靠|有效|实际|可确认的)?(?:缺陷|问题|风险)|(?:属于|是|判定为)?误报)"
            + "(?:(?:此|该|本|原)?(?:条)?(?:问题|缺陷|发现|候选|结论|报告))?\\s*$");
    private static final Pattern CONFIRM = Pattern.compile(START
            + "(?:确认|保留|confirm|(?:问题|缺陷|风险|候选)成立|(?:确认)?存在(?:实际|可复现的)?缺陷)"
            + "(?:(?:此|该|本|原)?(?:条)?(?:问题|缺陷|发现|候选|结论|报告))?\\s*$");

    private ResolutionCheck() {}

    static boolean consistent(boolean confirm, String assessment, String reason) {
        // 枚举在 ToolSpec 中校验。未证明、已受保护均不能作为已确认问题发布。
        if (confirm != assessment.equals("violated")) return false;
        var conflict = confirm ? WITHDRAW : CONFIRM;
        String normalized = Normalizer.normalize(reason, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for (String clause : SENTENCE.split(normalized)) {
            if (conflict.matcher(clause).find()) return false;
        }
        return true;
    }
}
