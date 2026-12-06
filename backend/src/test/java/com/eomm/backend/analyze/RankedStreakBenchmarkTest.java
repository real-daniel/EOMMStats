package com.eomm.backend.analyze;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class RankedStreakBenchmarkTest {
    @Test
    void aggregatesPlayerMatchObservationsUsingExistingStreakDefinition() {
        var histories = IntStream.rangeClosed(1, 20).mapToObj(RankedStreakBenchmarkTest::history).toList();
        var report = new RankedStreakBenchmark().analyze(histories);
        assertEquals(20, report.playersWithEligibleMatches());
        assertEquals(new RankedStreakBenchmark.Group(20, 20, 20, 1.0), report.afterTwoLosses());
        assertEquals(new RankedStreakBenchmark.Group(20, 0, 20, 0.0), report.otherHistories());
        assertEquals(1.0, report.winRateDifference());
        assertEquals(new RankedStreakBenchmark.StreakLength(0, 20, 0, 0.0), report.streakLengths().getFirst());
        assertEquals(new RankedStreakBenchmark.StreakLength(2, 20, 20, 1.0), report.streakLengths().get(2));
        assertNotNull(report.playerResamplingInterval());
        assertEquals(1.0, report.playerResamplingInterval().lower());
        assertEquals(1.0, report.playerResamplingInterval().upper());
    }

    @Test
    void withholdsTheIntervalWhenTooFewPlayersContribute() {
        var report = new RankedStreakBenchmark().analyze(List.of(history(1)));
        assertEquals(1.0, report.winRateDifference());
        assertNull(report.playerResamplingInterval());
    }

    private static MatchHistory history(int player) {
        return new MatchHistory(new PlayerReference(Game.DEADLOCK, Integer.toString(player), null), List.of(
                new Match("1", 1, "1:4", LOSS), new Match("2", 2, "1:4", LOSS),
                new Match("3", 3, "1:4", WIN), new Match("4", 4, "1:4", LOSS)));
    }
}
