package io.github.codesentinel.core.model;

/** 行号仅供交叉检查，不能用于消除同一片段的歧义。 */
public record Proposal(String snapshotId, FindingCandidate candidate, Integer line, String symbol) {}
