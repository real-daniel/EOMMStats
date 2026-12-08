package com.eomm.backend.collect;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveIndexTest {
    private static final long START = 1_800_000_000L;
    private static final long DAY = 86_400;

    @Test
    void keepsTheEarlierOfSevenDaysAndTheCurrentPatch() {
        assertEquals(START - 7 * DAY, ArchiveIndex.windowStart(START, START - 3 * DAY));
        assertEquals(START - 12 * DAY, ArchiveIndex.windowStart(START, START - 12 * DAY));
    }

    @Test
    void filtersMeasuredMatchesWhileKeepingTheirNeighborsForStreaksAndReturns() throws Exception {
        var before = new Match("a", START - 3_600, "1:4", LOSS);
        var earlier = new Match("b", START - 1_800, "1:4", LOSS);
        var anchor = new Match("c", START, "1:4", WIN);
        var next = new Match("d", START + 1_200, "1:4", OTHER);
        var oldPatch = new Match("e", START, "1:4", LOSS);
        var history = new MatchHistory(new PlayerReference(Game.DEADLOCK, "sample-player", null),
                List.of(before, earlier, anchor, next));
        var other = new MatchHistory(new PlayerReference(Game.DEADLOCK, "other-player", null),
                List.of(anchor, oldPatch));
        var index = ArchiveIndex.build("DEADLOCK", null, "1:4", START - 60, START + DAY,
                Instant.ofEpochSecond(START + DAY), "new patch", START - DAY, List.of(history, other),
                match -> match.id().equals("e") ? "old patch" : "new patch", match -> match.startedAtEpochSeconds() + 600);
        var json = new JsonMapper();
        var stored = json.readValue(json.writeValueAsBytes(index), ArchiveIndex.class);
        var selected = stored.query(START, START + 60, "new patch");
        assertEquals(1, selected.matches());
        assertEquals(1, selected.afterTwoLosses().eligible());
        assertEquals(1, selected.afterTwoLosses().events());
        assertEquals(1, selected.returnTiming().getFirst().afterWin().events());
        assertEquals(1, selected.sessionPositions().get(2).events());
        assertEquals(1, selected.sessionPositions().getFirst().events());
        assertEquals(0, selected.otherHistories().eligible());
        assertEquals(2, selected.patches().size());
        assertEquals(2, stored.query(START, START + 60, null).matches());
        assertThrows(IllegalArgumentException.class, () -> stored.query(START + 1, START + 60, null));
        assertThrows(IllegalArgumentException.class, () -> stored.query(START - 120, START + 60, null));
        assertFalse(json.writeValueAsString(selected).contains("sample-player"));
    }

    @Test
    void countsSharedDeadlockMatchesOnceAndCensorsUnobservedFollowUp() {
        var first = new Match("1", START, "1:4", WIN);
        var last = new Match("2", START + 3_600, "1:4", WIN);
        var histories = List.of(
                new MatchHistory(new PlayerReference(Game.DEADLOCK, "10", null), List.of(first, last)),
                new MatchHistory(new PlayerReference(Game.DEADLOCK, "11", null), List.of(first, last)));
        var end = START + 4_800;
        var index = ArchiveIndex.build("DEADLOCK", null, "1:4", START, end, Instant.ofEpochSecond(end),
                "Update", START, histories, ignored -> "Update", match -> match.startedAtEpochSeconds() + 600);
        var report = index.query(null, null, null);
        assertEquals(2, report.matches());
        assertEquals(2, report.returnTiming().getFirst().afterWin().eligible());
        assertEquals(0, report.returnTiming().getFirst().afterWin().events());
        assertNull(report.returnTiming().get(1).afterWin().rate());
        assertTrue(report.sessionPositions().stream().allMatch(position -> position.eligible() == 0));
    }
}
