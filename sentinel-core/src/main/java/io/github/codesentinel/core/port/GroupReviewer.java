package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.model.ReviewGroup;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.util.List;

@FunctionalInterface
public interface GroupReviewer {
    List<FindingCandidate> review(ReviewGroup group, String snapshotId, ReviewSnapshot.Reader reader,
                                  List<CodeEvidence> evidence);
}
