package io.github.niecrossroads.codesentinel.core.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ReviewSnapshotTest {
    private final ReviewGroup group = new ReviewGroup("group", Set.of("A.java"), Set.of("Context.java"),
            Set.of("java"), new ReviewRequest.Budget(1, Duration.ofSeconds(5)));

    @Test
    void freezesChangeListAndForwardsSide() {
        var changes = new ArrayList<>(List.of(new ReviewSnapshot.Change("Old.java", "A.java")));
        var snapshot = new ReviewSnapshot("version", "base", "target", changes,
                (path, side) -> Optional.of(side + " " + path));
        changes.clear();
        assertEquals(1, snapshot.changes().size());
        var reader = snapshot.readerFor(group);
        assertEquals("NEW A.java", reader.readFile("A.java", ReviewSnapshot.Side.NEW).orElseThrow());
        assertEquals("OLD Old.java", reader.readFile("Old.java", ReviewSnapshot.Side.OLD).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> reader.readFile("Old.java", ReviewSnapshot.Side.NEW));
        assertEquals("OLD Context.java", reader.readFile("Context.java", ReviewSnapshot.Side.OLD).orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"../A.java", "/A.java", "dir/../A.java", "C:/A.java", "..\\A.java", "Other.java"})
    void rejectsInvalidOrUnassignedPathBeforeRead(String path) {
        var snapshot = new ReviewSnapshot("version", "base", "target", List.of(),
                (file, side) -> fail("不应读取 " + file));
        assertThrows(IllegalArgumentException.class, () -> snapshot.readerFor(group).readFile(path, ReviewSnapshot.Side.NEW));
    }

    @Test
    void refusesNonPositiveBudgets() {
        assertThrows(IllegalArgumentException.class, () -> new ReviewRequest.Budget(0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new ReviewRequest.Budget(1, Duration.ZERO));
    }
}
