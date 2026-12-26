package io.github.niecrossroads.codesentinel.core.model;

import java.util.Objects;

import static io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot.Selection;

/** 预览和后续审查共用一份冻结结果。纳入数量不代表已审数量。 */
public record ReviewPlan(ReviewRequest request, ReviewSnapshot snapshot) {
    public ReviewPlan {
        Objects.requireNonNull(request);
        Objects.requireNonNull(snapshot);
    }

    public int count(Selection selection) {
        return (int) snapshot.changes().stream().filter(change -> change.selection() == selection).count();
    }

    public boolean empty() {
        return snapshot.changes().stream().allMatch(change -> change.selection() == Selection.SKIPPED);
    }

    public boolean failed() {
        return count(Selection.FAILED) > 0;
    }
}
