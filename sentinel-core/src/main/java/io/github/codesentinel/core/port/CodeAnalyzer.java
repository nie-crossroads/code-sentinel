package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.model.Proposal;

import java.util.List;
import java.util.Optional;

@FunctionalInterface
public interface CodeAnalyzer {
    CodeAnalysis analyze(ReviewSnapshot snapshot);

    default List<Proposal> candidates(List<CodeEvidence> evidence) { return List.of(); }

    /** 本地验证仅可补正已确认问题的说明，不改变位置、来源、数量或风险等级。 */
    record Explanation(String title, String trigger, String impact, String advice, String verify, String assumption) {}

    default Optional<Explanation> explanation(Finding finding, List<CodeEvidence> evidence) {
        return Optional.empty();
    }

    default List<CodeEvidence> analyze(ReviewSnapshot snapshot, ReviewSnapshot.Change change) {
        return analyze(snapshot).evidence().stream().filter(item -> item.path().equals(
                item.side() == ReviewSnapshot.Side.NEW ? change.newPath() : change.oldPath())).toList();
    }
}
