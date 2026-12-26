package io.github.niecrossroads.codesentinel.core.port;

import io.github.niecrossroads.codesentinel.core.model.ReviewReport;

import java.io.IOException;

@FunctionalInterface
public interface ReportWriter {
    void write(ReviewReport report) throws IOException;
}
