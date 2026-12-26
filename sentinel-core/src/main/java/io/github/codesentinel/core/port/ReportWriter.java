package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.ReviewReport;

import java.io.IOException;

@FunctionalInterface
public interface ReportWriter {
    void write(ReviewReport report) throws IOException;
}
