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
        assertEquals(START - 19 * DAY, LeagueArchiveCollector.oldest(START,
                new LeagueArchiveCollector.Patch("16.20", START - 12 * DAY)));
        assertEquals(START - 30 * DAY, LeagueArchiveCollector.oldest(START,
                new LeagueArchiveCollector.Patch("16.20", 0)));
    }

    @Test
    void filtersMeasuredMatchesWhileKeepingTheirNeighborsForStreaksAndReturns() throws Exception {
        var before = new Match("a", START - 3_600, "420", LOSS);
        var earlier = new Match("b", START - 1_800, "420", LOSS);
        var anchor = new Match("c", START, "420", WIN);
        var next = new Match("d", START + 1_200, "420", OTHER);
        var oldPatch = new Match("e", START, "420", OTHER);
        var history = new MatchHistory(new PlayerReference(Game.LEAGUE_OF_LEGENDS, "sample-player", "NA1"),
                List.of(before, earlier, anchor, next));
        var index = ArchiveIndex.build("LEAGUE_OF_LEGENDS", "NA1", "420", START - 60, START + DAY,
                Instant.ofEpochSecond(START + DAY), "16.24", List.of(history), List.of(anchor, anchor, next, oldPatch),
                match -> match.id().equals("e") ? "16.23" : "16.24", match -> match.startedAtEpochSeconds() + 600);
        var json = new JsonMapper();
        var stored = json.readValue(json.writeValueAsBytes(index), ArchiveIndex.class);
        var selected = stored.query(START, START + 60, "16.24");
        assertEquals(1, selected.matches());
        assertEquals(1, selected.afterTwoLosses().eligible());
        assertEquals(1, selected.afterTwoLosses().events());
        assertEquals(1, selected.returnTiming().getFirst().afterWin().events());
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
                "Update", histories, List.of(), ignored -> "Update", match -> match.startedAtEpochSeconds() + 600);
        var report = index.query(null, null, null);
        assertEquals(2, report.matches());
        assertEquals(2, report.returnTiming().getFirst().afterWin().eligible());
        assertEquals(0, report.returnTiming().getFirst().afterWin().events());
        assertNull(report.returnTiming().get(1).afterWin().rate());
    }
}
