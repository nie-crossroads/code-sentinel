package io.github.niecrossroads.codesentinel.core.model;

import java.util.Objects;
import java.util.Set;

public record ReviewGroup(String id, Set<String> targets, Set<String> context,
                          Set<String> rules, ReviewRequest.Budget budget) {
    public ReviewGroup {
        Checks.text(id, "审查组标识");
        targets = Set.copyOf(targets);
        context = Set.copyOf(context);
        rules = Set.copyOf(rules);
        Objects.requireNonNull(budget);
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("审查组缺少目标文件");
        }
        targets.forEach(Checks::path);
        context.forEach(Checks::path);
    }
}
