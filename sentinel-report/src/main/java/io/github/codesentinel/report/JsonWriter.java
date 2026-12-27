package io.github.codesentinel.report;

import tools.jackson.databind.json.JsonMapper;

public final class JsonWriter {
    static final JsonMapper MAPPER = new JsonMapper();

    public String render(ReportDocument report) {
        return MAPPER.writeValueAsString(report);
    }
}
