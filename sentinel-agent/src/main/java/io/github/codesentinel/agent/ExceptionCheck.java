package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;

/** 只核对明确点名的异常分类。事务入口、写入和后续失败可能分布在同一方法的不同行。 */
final class ExceptionCheck {
    private enum Category { CHECKED, UNCHECKED, AMBIGUOUS }

    static final ExceptionCheck NONE = new ExceptionCheck(Map.of());
    private final Map<String, Category> types;

    private ExceptionCheck(Map<String, Category> types) {
        this.types = types;
    }

    static ExceptionCheck bind(Finding finding, List<CodeEvidence> evidence) {
        var anchor = finding.evidence();
        if (finding.line() == null || anchor.side() != ReviewSnapshot.Side.NEW || !anchor.changed()
                || anchor.resolution() != CodeEvidence.Resolution.RESOLVED || anchor.symbol() == null) return NONE;
        var names = new HashMap<String, Category>();
        var qualified = new HashMap<String, String>();
        for (var item : evidence) {
            if (item.kind() != CHECKED_TYPE && item.kind() != UNCHECKED_TYPE) continue;
            if (item.resolution() != CodeEvidence.Resolution.RESOLVED || item.side() != anchor.side()
                    || !anchor.snapshotId().equals(item.snapshotId()) || !anchor.path().equals(item.path())
                    || !anchor.symbol().equals(item.caller())) continue;
            var type = item.symbol();
            var category = item.kind() == CHECKED_TYPE ? Category.CHECKED : Category.UNCHECKED;
            names.merge(type, category, (a, b) -> a == b ? a : Category.AMBIGUOUS);
            String simple = type.substring(type.lastIndexOf('.') + 1);
            String other = qualified.putIfAbsent(simple, type);
            if (other != null && !other.equals(type)) names.put(simple, Category.AMBIGUOUS);
            else names.putIfAbsent(simple, category);
            if (names.get(type) == Category.AMBIGUOUS) names.put(simple, Category.AMBIGUOUS);
        }
        return names.isEmpty() ? NONE : new ExceptionCheck(Map.copyOf(names));
    }

    boolean active() { return !types.isEmpty(); }

    String feedback() {
        return "按同一入口内的异常继承关系复核。UNCHECKED_TYPE 属于非受检异常，CHECKED_TYPE 是受检类型。"
                + "另查实际抛出、捕获转换、回滚规则和是否已经独立提交。不能用注释证明真实抛出。";
    }

    private static final Pattern NAME = Pattern.compile("[a-zA-Z_$][\\w$]*(?:\\.[a-zA-Z_$][\\w$]*)*");
    private static final String LINK = "(?:[，,。:：;；.](?:该|此|这个|该异常|此异常|它|其))?"
            + "(?:是|为|属于|作为|系|属于一种|是一种|是一个|继承自|属于Java的)?";
    private static final Pattern CALLS_CHECKED = Pattern.compile("^" + LINK
            + "(?:受检(?:查)?异常|检查型异常|checkedexception)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CALLS_UNCHECKED = Pattern.compile("^" + LINK
            + "(?:非受检异常|未受检异常|运行时异常|非检查型异常|(?:java\\.lang\\.)?RuntimeException|uncheckedexception)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NEGATED = Pattern.compile("(?:并非|不是|不属于|并不是|不是说|不能说|误将|若将|假设)$");

    boolean contradicts(FindingCandidate candidate) {
        return active() && (contradicts(candidate.title()) || contradicts(candidate.trigger()) || contradicts(candidate.impact()));
    }

    boolean contradicts(String reason) {
        if (!active()) return false;
        String text = Normalizer.normalize(reason, Normalizer.Form.NFKC);
        var names = NAME.matcher(text);
        while (names.find()) {
            var category = types.get(names.group());
            if (category == null || category == Category.AMBIGUOUS) continue;
            String before = compact(text, Math.max(0, names.start() - 20), names.start());
            if (NEGATED.matcher(before).find()) continue;
            String after = compact(text, names.end(), Math.min(text.length(), names.end() + 64));
            if (category == Category.UNCHECKED && CALLS_CHECKED.matcher(after).find()
                    || category == Category.CHECKED && CALLS_UNCHECKED.matcher(after).find()) return true;
        }
        return false;
    }

    private static String compact(String text, int start, int end) {
        return text.substring(start, end).replaceAll("[\\s`*]+", "");
    }
}
