package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.model.Proposal;

import java.util.List;

@FunctionalInterface
public interface CodeAnalyzer {
    CodeAnalysis analyze(ReviewSnapshot snapshot);

    default List<Proposal> candidates(List<CodeEvidence> evidence) { return List.of(); }

    default List<CodeEvidence> analyze(ReviewSnapshot snapshot, ReviewSnapshot.Change change) {
        return analyze(snapshot).evidence().stream().filter(item -> item.path().equals(
                item.side() == ReviewSnapshot.Side.NEW ? change.newPath() : change.oldPath())).toList();
    }
}
