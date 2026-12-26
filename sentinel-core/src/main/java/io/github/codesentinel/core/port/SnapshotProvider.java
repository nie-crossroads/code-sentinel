package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.io.IOException;

@FunctionalInterface
public interface SnapshotProvider {
    ReviewSnapshot capture(ReviewRequest request) throws IOException;
}
