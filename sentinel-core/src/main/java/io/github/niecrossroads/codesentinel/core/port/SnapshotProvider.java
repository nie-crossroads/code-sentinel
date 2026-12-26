package io.github.niecrossroads.codesentinel.core.port;

import io.github.niecrossroads.codesentinel.core.model.ReviewRequest;
import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot;

import java.io.IOException;

@FunctionalInterface
public interface SnapshotProvider {
    ReviewSnapshot capture(ReviewRequest request) throws IOException;
}
