package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.ReviewGroup;
import io.github.codesentinel.core.model.ReviewPlan;
import io.github.codesentinel.core.model.ReviewSnapshot.Change;

import java.util.*;

import static io.github.codesentinel.core.model.ReviewSnapshot.Selection.INCLUDED;

/** 按强关系优先合并目标。拆分后的关联文件只授予上下文权限。 */
public final class GroupPlanner {
    private final int maxTargets;
    private final int maxCharacters;

    public GroupPlanner() { this(12, 64 * 1024); }

    public GroupPlanner(int maxTargets, int maxCharacters) {
        if (maxTargets < 1 || maxCharacters < 1) throw new IllegalArgumentException("分组上限必须为正数");
        this.maxTargets = maxTargets;
        this.maxCharacters = maxCharacters;
    }

    public List<ReviewGroup> plan(ReviewPlan plan, CodeAnalysis analysis) {
        if (!plan.snapshot().id().equals(analysis.snapshotId())) throw new IllegalArgumentException("快照不一致");
        var targets = new TreeSet<String>();
        var aliases = new HashMap<String, String>();
        for (Change change : plan.snapshot().changes()) {
            if (change.selection() != INCLUDED) continue;
            if (!targets.add(change.path())) throw new IllegalArgumentException("目标路径重复");
            if (change.oldPath() != null) aliases.put(change.oldPath(), change.path());
        }
        var sizes = new HashMap<String, Integer>();
        analysis.evidence().forEach(e -> sizes.merge(aliases.getOrDefault(e.path(), e.path()), e.snippet().length(), Integer::sum));
        var owner = new HashMap<String, Set<String>>();
        for (String target : targets) owner.put(target, new TreeSet<>(Set.of(target)));
        var neighbors = new HashMap<String, Set<String>>();
        var ordered = analysis.links().stream().sorted(Comparator.comparing(CodeAnalysis.Link::relation)
                .thenComparing(CodeAnalysis.Link::from).thenComparing(CodeAnalysis.Link::to)).toList();
        for (var edge : ordered) {
            String a = aliases.getOrDefault(edge.from(), edge.from());
            String b = aliases.getOrDefault(edge.to(), edge.to());
            if (a.equals(b)) continue;
            neighbors.computeIfAbsent(a, k -> new TreeSet<>()).add(b);
            neighbors.computeIfAbsent(b, k -> new TreeSet<>()).add(a);
            var left = owner.get(a);
            var right = owner.get(b);
            if (left == null || right == null || left == right || left.size() + right.size() > maxTargets) continue;
            if (weight(left, sizes) + weight(right, sizes) > maxCharacters) continue;
            left.addAll(right);
            right.forEach(path -> owner.put(path, left));
        }
        var groups = new ArrayList<ReviewGroup>();
        var seen = new HashSet<String>();
        for (String target : targets) {
            if (seen.contains(target)) continue;
            var members = owner.get(target);
            var context = new TreeSet<String>();
            for (String path : members) {
                if (!seen.add(path)) throw new IllegalStateException("目标重复分组");
                context.addAll(neighbors.getOrDefault(path, Set.of()));
            }
            context.removeAll(members);
            groups.add(new ReviewGroup("group-" + (groups.size() + 1), members, context,
                    plan.request().rules(), plan.request().budget()));
        }
        if (!seen.equals(targets)) throw new IllegalStateException("遗漏审查目标");
        return List.copyOf(groups);
    }

    private static long weight(Set<String> paths, Map<String, Integer> sizes) {
        return paths.stream().mapToLong(path -> sizes.getOrDefault(path, 0)).sum();
    }
}
