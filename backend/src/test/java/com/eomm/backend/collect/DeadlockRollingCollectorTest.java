package com.eomm.backend.collect;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlockRollingCollectorTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Instant NOW = Instant.parse("2026-12-05T08:34:00Z");

    @Test
    void sharesHourlyBatchesAndKeepsStreaksAcrossTheirBoundaries() throws Exception {
        var calls = new AtomicInteger();
        var report = DeadlockRollingCollector.collect(NOW,
                new DeadlockRollingCollector.Patch("Minor update", "2026-12-05T04:25:00Z"), (start, end) -> {
                    calls.incrementAndGet();
                    var rows = JSON.createArrayNode();
                    switch (start.toString()) {
                        case "2026-12-05T04:00:00Z" -> {
                            addMatch(rows, 1, "2026-12-05 04:10:00", false);
                            addMatch(rows, 2, "2026-12-05 04:25:00", false);
                        }
                        case "2026-12-05T05:00:00Z" -> addMatch(rows, 3, "2026-12-05 05:26:00", false);
                        case "2026-12-05T06:00:00Z" -> addMatch(rows, 4, "2026-12-05 06:26:00", true);
                        default -> { }
                    }
                    return new DeadlockCohortCollector.Pages(rows, 1);
                });

        assertEquals(168, calls.get());
        var data = JSON.valueToTree(report);
        assertEquals(4, data.path("snapshots").size());
        var patch = data.path("snapshots").path("patch");
        assertEquals(3, patch.path("sample").path("normalizedMatches").asInt());
        assertEquals(6, patch.path("results").path("afterTwoLosses").path("wins").asInt());
        assertEquals("2026-12-05T04:25:00Z", patch.path("sample").path("startInclusive").asText());
        assertEquals("2026-12-05T07:00:00Z", patch.path("sample").path("endExclusive").asText());
    }

    @Test
    void keepsRollingWindowsAvailableWhileWaitingForPostPatchData() throws Exception {
        var report = DeadlockRollingCollector.collect(NOW,
                new DeadlockRollingCollector.Patch("New update", "2026-12-05T08:00:00Z"), (start, end) -> {
                    var rows = JSON.createArrayNode();
                    if (start.equals(Instant.parse("2026-12-05T06:00:00Z"))) {
                        addMatch(rows, 1, "2026-12-05 06:26:00", true);
                    }
                    return new DeadlockCohortCollector.Pages(rows, 0);
                });
        assertEquals("waiting", report.patchStatus());
        assertTrue(report.snapshots().containsKey("7d"));
        assertFalse(report.snapshots().containsKey("patch"));
    }

    @Test
    void selectsTheLatestPatchNoteAcrossFeeds() throws Exception {
        var feed = JSON.readTree("""
                [{"title":"Community tournament","source":"steam","pub_date":"2026-12-05T08:30:00Z"},
                 {"title":"December 4 change log","source":"forum","pub_date":"2026-12-04T23:59:00Z"},
                 {"title":"Minor Update","source":"steam","pub_date":"2026-12-05T08:20:00Z"}]
                """);
        assertEquals(new DeadlockRollingCollector.Patch("Minor Update", "2026-12-05T08:20:00Z"),
                DeadlockRollingCollector.latestPatch(feed, NOW));
    }

    private static void addMatch(ArrayNode rows, int id, String start, boolean firstTeamWins) {
        var players = rows.addObject().put("match_id", id).put("start_time", start)
                .put("game_mode", "Normal").put("match_mode", "Ranked").put("match_outcome", "TeamWin")
                .putArray("players");
        for (int account = 1; account <= 12; account++) {
            players.addObject().put("account_id", account)
                    .put("player_match_outcome", (account <= 6) == firstTeamWins ? "Win" : "Loss");
        }
    }
}
