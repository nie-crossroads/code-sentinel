package io.github.niecrossroads.codesentinel.git;

import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot.Hunk;
import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot.Selection;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiffParserTest {
    private static Map<String, FrozenFile> files(String text) {
        return Map.of("Example.java", FrozenFile.decode(text.getBytes(StandardCharsets.UTF_8)).withMode("100644"));
    }

    @Test
    void separatedInsertReplaceAndDeleteKeepBothOffsets() {
        var changes = DiffParser.compare(files("1\n2\n3\n4\n5\n6\n"), files("0\n1\n2\nx\n4\n5\n"), false);
        assertEquals(List.of(new Hunk(0, 0, 1, 1), new Hunk(3, 1, 4, 1), new Hunk(6, 1, 6, 0)),
                changes.getFirst().hunks());
    }

    @Test
    void ignoresWorkspaceCrLfButPreservesMissingFinalNewline() {
        assertTrue(DiffParser.compare(files("1\n2\n"), files("1\r\n2\r\n"), true).isEmpty());
        var changes = DiffParser.compare(files("1\n2\n"), files("1\r\n2"), true);
        assertEquals(List.of(new Hunk(2, 1, 2, 1)), changes.getFirst().hunks());
    }

    @Test
    void failsClosedWhenLineLimitIsExceeded() {
        var changes = DiffParser.compare(files("1\n"), files("x\n".repeat(20_000)), true);
        assertEquals(Selection.FAILED, changes.getFirst().selection());
        assertTrue(changes.getFirst().hunks().isEmpty());
    }
}
