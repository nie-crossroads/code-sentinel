package io.github.niecrossroads.codesentinel.core.model;

import java.util.Objects;

public record CodeEvidence(String snapshotId, String path, ReviewSnapshot.Side side,
                           String snippet, String symbol, Resolution resolution) {
    public enum Resolution { RESOLVED, UNKNOWN }

    public CodeEvidence {
        Checks.text(snapshotId, "快照标识");
        Checks.path(path);
        Objects.requireNonNull(side);
        Checks.text(snippet, "原文片段");
        if (Objects.requireNonNull(resolution) == Resolution.RESOLVED) {
            Checks.text(symbol, "已解析符号");
        }
    }
}
