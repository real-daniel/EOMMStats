package com.eomm.backend.analyze;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StreakBaselineEndpointTest {
    private final StreakBaselineEndpoint endpoint = new StreakBaselineEndpoint();

    @Test
    void countsEachQualifyingRunOnceAndPreservesPlayerQueueTotals() {
        var first = history("a", match(6, "solo", LOSS), match(1, "solo", LOSS), match(4, "solo", OTHER),
                match(3, "solo", LOSS), match(5, "solo", LOSS), match(2, "solo", LOSS), match(7, "flex", WIN));
        var second = history("b", match(1, "solo", WIN), match(2, "solo", WIN), match(3, "solo", WIN));
        var report = endpoint.analyze(new StreakBaselineEndpoint.Request(List.of(first, second), 3, 100));
        var insufficient = report.queues().getFirst();
        var solo = report.queues().getLast();

        assertEquals("flex", insufficient.queueId());
        assertEquals(1, insufficient.excludedShortHistories());
        assertNull(insufficient.winRuns().expected());
        assertEquals(8, solo.scoredMatches());
        assertEquals(2, solo.eligiblePlayers());
        assertEquals(new StreakBaselineEndpoint.RunComparison(1, 1.0, 1, 1), solo.winRuns());
        assertEquals(new StreakBaselineEndpoint.RunComparison(1, 1.0, 1, 1), solo.lossRuns());
        assertEquals(new StreakBaselineEndpoint.RunComparison(0, 0.0, 0, 0), solo.alternatingRuns());
    }

    @Test
    void producesTheSameBaselineRegardlessOfInputOrder() {
        var first = history("a", match(4, "solo", LOSS), match(2, "solo", LOSS),
                match(1, "solo", WIN), match(3, "solo", WIN));
        var second = history("b", match(1, "solo", LOSS), match(2, "solo", LOSS),
                match(3, "solo", WIN), match(4, "solo", WIN));
        var request = new StreakBaselineEndpoint.Request(List.of(first, second), 3, 100);
        var report = endpoint.analyze(request);
        assertEquals(1, report.queues().getFirst().alternatingRuns().observed());
        assertEquals(report, endpoint.analyze(new StreakBaselineEndpoint.Request(List.of(second, first), 3, 100)));
    }

    @Test
    void rejectsDuplicatePlayersOrMatchesAndOutOfBoundsSimulations() {
        Match match = match(1, "solo", WIN);
        var player = history("a", match);
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new StreakBaselineEndpoint.Request(List.of(player, player), 3, 100)));
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new StreakBaselineEndpoint.Request(List.of(history("a", match, match)), 3, 100)));
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new StreakBaselineEndpoint.Request(List.of(player), 3, 1001)));
    }

    private static MatchHistory history(String playerId, Match... matches) {
        return new MatchHistory(new PlayerReference(Game.DEADLOCK, playerId, null), List.of(matches));
    }

    private static Match match(int id, String queue, Match.Outcome outcome) {
        return new Match(Integer.toString(id), id, queue, outcome);
    }
}
