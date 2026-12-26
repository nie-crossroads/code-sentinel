package io.github.niecrossroads.codesentinel.core.port;

import io.github.niecrossroads.codesentinel.core.model.CodeEvidence;
import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot;

import java.util.List;

@FunctionalInterface
public interface CodeAnalyzer {
    List<CodeEvidence> analyze(ReviewSnapshot snapshot, ReviewSnapshot.Change change);
}
