package io.github.codesentinel.core.model;

import io.github.codesentinel.core.port.SymbolIndex;

import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.TreeSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side;

public record CodeAnalysis(String snapshotId, List<CodeEvidence> evidence, List<Link> links,
                           Map<String, String> failures) implements SymbolIndex {
    public enum Relation { IMPLEMENTATION, TEST, CALL }
    public record Link(String from, String to, Relation relation) {}

    public CodeAnalysis {
        Checks.text(snapshotId, "快照标识");
        evidence = List.copyOf(evidence);
        links = List.copyOf(links);
        failures = Map.copyOf(failures);
        if (evidence.stream().anyMatch(item -> !snapshotId.equals(item.snapshotId()))) {
            throw new IllegalArgumentException("证据与快照版本不一致");
        }
    }

    /** 将冻结证据按组分发，只有本组目标和显式关联的上下文可以进入本组。 */
    public Map<String, List<CodeEvidence>> byGroup(ReviewSnapshot snapshot, List<ReviewGroup> groups) {
        if (!snapshotId.equals(snapshot.id())) throw new IllegalArgumentException("快照不一致");
        var aliases = new HashMap<String, String>();
        for (var change : snapshot.changes()) {
            if (change.oldPath() != null) aliases.put(change.oldPath(), change.path());
        }
        var indexed = new HashMap<String, List<CodeEvidence>>();
        for (var item : evidence) {
            String path = aliases.getOrDefault(item.path(), item.path());
            indexed.computeIfAbsent(path, k -> new ArrayList<>()).add(item);
        }
        var grouped = new HashMap<String, List<CodeEvidence>>();
        for (var group : groups) {
            var items = new ArrayList<CodeEvidence>();
            for (var target : new TreeSet<>(group.targets())) items.addAll(indexed.getOrDefault(target, List.of()));
            for (var context : new TreeSet<>(group.context())) items.addAll(indexed.getOrDefault(context, List.of()));
            grouped.put(group.id(), List.copyOf(items));
        }
        return Map.copyOf(grouped);
    }

    private List<CodeEvidence> matches(String symbol, Side side, Set<Kind> kinds) {
        Checks.text(symbol, "符号");
        return evidence.stream().filter(e -> e.side() == side && e.resolution() == Resolution.RESOLVED
                && kinds.contains(e.kind()) && symbol.equals(e.symbol())).toList();
    }

    @Override
    public Optional<CodeEvidence> findDefinition(String symbol, Side side) {
        var found = matches(symbol, side, Set.of(Kind.TYPE, Kind.METHOD, Kind.FIELD));
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    @Override
    public List<CodeEvidence> findReferences(String symbol, Side side) {
        return matches(symbol, side, Set.of(Kind.CALL));
    }

    @Override
    public List<CodeEvidence> findImplementations(String symbol, Side side) {
        return matches(symbol, side, Set.of(Kind.IMPLEMENTATION));
    }
}
