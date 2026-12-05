package com.eomm.backend.collect;

import com.eomm.backend.model.Match;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DeadlockCohortCollectorTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Instant START = Instant.parse("2026-01-01T12:00:00Z");
    private static final Instant END = START.plusSeconds(60);
    private static final DeadlockCohortCollector.Window WINDOW = new DeadlockCohortCollector.Window(START, END);

    @Test
    void deduplicatesMatchesAndRecordsExclusions() throws IOException {
        var rows = JSON.createArrayNode();
        var match = rows.addObject()
                .put("match_id", 100).put("start_time", "2026-01-01 12:00:00")
                .put("game_mode", "Normal").put("match_mode", "Ranked").put("match_outcome", "TeamWin");
        var players = match.putArray("players");
        for (int account = 1; account <= 12; account++) {
            players.addObject().put("account_id", account).put("player_match_outcome", account <= 6 ? "Win" : "Loss");
        }
        rows.add(match.deepCopy());
        rows.add(match.deepCopy().put("match_id", 101).put("not_scored", true));
        var incomplete = match.deepCopy().put("match_id", 102);
        incomplete.withArray("players").remove(0);
        rows.add(incomplete);

        var sample = DeadlockCohortCollector.normalizeRows(WINDOW, rows, END, 1);

        assertEquals(4, sample.manifest().returnedMatches());
        assertEquals(3, sample.manifest().uniqueMatches());
        assertEquals(1, sample.manifest().excludedUnscored());
        assertEquals(1, sample.manifest().excludedIncomplete());
        assertEquals(1, sample.manifest().normalizedMatches());
        assertEquals(12, sample.histories().size());
        assertEquals(new Match("100", START.getEpochSecond(), "1:4", Match.Outcome.WIN),
                sample.histories().getFirst().matches().getFirst());
    }

    @Test
    void splitsCappedPagesWithoutKeepingTheTruncatedResponse() throws Exception {
        var rows = JSON.createArrayNode();
        for (int i = 0; i < 500; i++) {
            rows.addObject();
        }
        var pages = DeadlockCohortCollector.collectPages(WINDOW, (start, end) -> end - start == 60
                ? rows : JSON.createArrayNode().add(start).add(end - 1));
        assertEquals(3, pages.requests());
        assertEquals(4, pages.rows().size());
        assertEquals(START.getEpochSecond() + 29, pages.rows().get(1).asLong());
        assertEquals(START.getEpochSecond() + 30, pages.rows().get(2).asLong());
        var oneSecond = new DeadlockCohortCollector.Window(START, START.plusSeconds(1));
        assertThrows(IOException.class, () -> DeadlockCohortCollector.collectPages(oneSecond, (start, end) -> rows));
    }
}
