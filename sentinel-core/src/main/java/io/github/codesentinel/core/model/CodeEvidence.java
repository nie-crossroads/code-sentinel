package io.github.codesentinel.core.model;

import java.util.Objects;

/** 行范围指向完整声明或表达式，片段是对应原文的有界前缀。symbol 为声明或调用目标的限定名。 */
public record CodeEvidence(String snapshotId, String path, ReviewSnapshot.Side side,
                           String snippet, String symbol, Resolution resolution, Kind kind,
                           int startLine, int endLine, boolean changed, String caller, Reason reason, String detail) {
    public enum Resolution { RESOLVED, UNKNOWN }
    public enum Kind { TYPE, METHOD, FIELD, CHANGE, ANNOTATION, CALL, IMPLEMENTATION, TRANSACTION,
        CHECKED_ROLLBACK, AMOUNT, ROUNDING, EXACT_DIVISION, INT_PRODUCT, INTEGER_RATIO,
        DECIMAL_SHIFT, INT_NARROWING, EXACT_SHIFT, HALF_TIE, PLAIN_SCALE, PLAIN_SUBTRACTION,
        TX_JOINS, TX_INDEPENDENT, TX_ROLLBACK, TX_EXCLUDED, MONITOR_ACCESS, TEST_ASSERTION, DATABASE,
        SQL_BINDING, SQL_BINDING_ALIGNED, SQL_BINDING_PERMUTED,
        CHECKED_TYPE, UNCHECKED_TYPE, EMPTY_MATCH, NONEMPTY_ASSERTION,
        PERMIT_EXCESS, PERMIT_SHORTFALL, PERMIT_BALANCED,
        DECIMAL_MAX, IGNORED_ADD, DIFFERENCE_DOWN, ABS_ADD,
        TX_AFTER_COMMIT, TX_BEFORE_COMMIT, TX_EXPLICIT_ROLLBACK,
        TRUNCATION, IGNORED_UPDATE, TX_EXTERNAL_EFFECT, MAPPER_SQL, ID_COLLISION, VALIDATION_GROUPS, COUNTER_SYNC, TEXT }
    public enum Reason { NONE, MISSING_DEPENDENCY, DYNAMIC, AMBIGUOUS, SYNTAX, LIMIT, UNRESOLVED }

    public CodeEvidence(String snapshotId, String path, ReviewSnapshot.Side side,
                        String snippet, String symbol, Resolution resolution) {
        this(snapshotId, path, side, snippet, symbol, resolution, Kind.TEXT, 1, 1, false, null,
                resolution == Resolution.RESOLVED ? Reason.NONE : Reason.UNRESOLVED, "");
    }

    public CodeEvidence {
        Checks.text(snapshotId, "快照标识");
        Checks.path(path);
        Objects.requireNonNull(side);
        Checks.text(snippet, "原文片段");
        Objects.requireNonNull(kind);
        Objects.requireNonNull(reason);
        Objects.requireNonNull(detail);
        if (startLine < 1 || endLine < startLine) throw new IllegalArgumentException("证据行范围无效");
        if (Objects.requireNonNull(resolution) == Resolution.RESOLVED) {
            Checks.text(symbol, "已解析符号");
            if (reason != Reason.NONE) throw new IllegalArgumentException("已解析符号不能标记为未知");
        } else if (reason == Reason.NONE) {
            throw new IllegalArgumentException("未知证据必须说明原因");
        }
    }
}
