package io.github.codesentinel.core.model;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

public record ReviewRequest(Scope scope, String base, String head, boolean preview, boolean open,
                            Set<Format> formats, Set<String> rules, Budget budget) {
    public enum Scope { WORKSPACE, STAGED, BASE, COMMIT, FULL }
    public enum Format { CONSOLE, HTML, JSON, MARKDOWN }

    public record Budget(int concurrency, Duration timeoutPerGroup, int maxRounds, long maxTokens) {
        public Budget(int concurrency, Duration timeoutPerGroup) {
            this(concurrency, timeoutPerGroup, 16, 200_000);
        }

        public Budget {
            if (concurrency < 1 || concurrency > 32 || !timeoutPerGroup.isPositive()
                    || timeoutPerGroup.compareTo(Duration.ofHours(1)) > 0
                    || maxRounds < 1 || maxRounds > 64 || maxTokens < 1) {
                throw new IllegalArgumentException("并发数 1–32，每组超时 1–3600 秒，轮数 1–64，总 Token 必须为正数");
            }
        }
    }

    public ReviewRequest {
        Objects.requireNonNull(scope);
        Objects.requireNonNull(budget);
        formats = Set.copyOf(formats);
        rules = Set.copyOf(rules);
        if (scope == Scope.BASE) {
            Checks.text(base, "--base");
            Checks.text(head, "--head");
        } else if (scope == Scope.COMMIT) {
            Checks.text(head, "--commit");
            if (base != null) {
                throw new IllegalArgumentException("--commit 与 --base 互斥");
            }
        } else if (base != null || head != null) {
            throw new IllegalArgumentException("本地范围不能指定基准或目标提交");
        }
        if (formats.isEmpty()) {
            throw new IllegalArgumentException("--format 不能为空");
        }
        if (open && preview) {
            throw new IllegalArgumentException("--preview 不生成报告，不能同时使用 --open");
        }
        if (open && !formats.contains(Format.HTML)) {
            throw new IllegalArgumentException("--open 要求 --format 包含 html");
        }
    }
}
