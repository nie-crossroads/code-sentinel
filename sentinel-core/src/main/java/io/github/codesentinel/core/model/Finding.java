package io.github.codesentinel.core.model;

import java.util.Objects;
import java.util.Set;

/** 核验后才生成指纹和位置。无法唯一定位时 line 为 null。 */
public record Finding(FindingCandidate candidate, CodeEvidence evidence, String fingerprint, Integer line,
                      Set<Source> sources, String assumption) {
    public enum Source { RULE, MODEL }

    public Finding(FindingCandidate candidate, CodeEvidence evidence, String fingerprint, Integer line) {
        this(candidate, evidence, fingerprint, line, Set.of(Source.MODEL), null);
    }

    public Finding {
        sources = Set.copyOf(sources);
        if (sources.isEmpty()) throw new IllegalArgumentException("发现缺少来源");
        Objects.requireNonNull(candidate);
        Objects.requireNonNull(evidence);
        Checks.text(fingerprint, "问题指纹");
        if (!candidate.path().equals(evidence.path()) || candidate.side() != evidence.side()
                || !evidence.snippet().contains(candidate.snippet())) {
            throw new IllegalArgumentException("候选问题与原文证据不一致");
        }
        if (line != null && line < 1) {
            throw new IllegalArgumentException("行号从 1 开始");
        }
    }
}
