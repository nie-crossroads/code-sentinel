package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.ReviewReport.FailOn;
import io.github.codesentinel.core.model.ReviewRequest.Format;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ReportOptionsTest {
    @Test
    void cliOverridesProjectPreferencesAndAutoOpenIsOffInCi() {
        String yaml = "report: {formats: [html, json], openBrowser: true}\npolicy: {failOn: high}";
        var local = ReportOptions.resolve(yaml, null, false, null, false);
        assertEquals(Set.of(Format.HTML, Format.JSON), local.formats());
        assertTrue(local.open());
        assertEquals(FailOn.HIGH, local.threshold());
        assertFalse(ReportOptions.resolve(yaml, null, false, null, true).open());
        assertEquals(new ReportOptions(Set.of(Format.JSON), false, FailOn.NONE),
                ReportOptions.resolve(yaml, "json", false, "none", false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"report: {formats: []}", "report: {formats: [pdf]}", "policy: {failOn: maybe}",
            "report: {formats: [json], openBrowser: true}", "policy: {failOn: low, failOn: none}",
            "report: {openBrowser: 1}", "report: {path: ../outside}", "report: []", "report: ["})
    void rejectsInvalidSettings(String yaml) {
        assertThrows(IllegalArgumentException.class, () -> ReportOptions.resolve(yaml, null, false, null, false));
    }
}
