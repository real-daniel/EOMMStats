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

class StreakOutcomeAnalyzerTest {
    @Test
    void handlerComparesHistoriesWithinEachQueueAndTracksContributingMatches() {
        var player = new PlayerReference(Game.DEADLOCK, "42", null);
        var history = new MatchHistory(player, List.of(
                new Match("a6", 9, "1:4", WIN),
                new Match("a1", 1, "1:4", LOSS),
                new Match("b1", 2, "4:1", WIN),
                new Match("a2", 3, "1:4", LOSS),
                new Match("b2", 4, "4:1", LOSS),
                new Match("unscored", 5, "1:4", OTHER),
                new Match("a3", 6, "1:4", LOSS),
                new Match("b3", 7, "4:1", WIN),
                new Match("a4", 8, "1:4", WIN),
                new Match("a5", 8, "1:4", WIN)));

        var result = new AnalyzeMatchesHandler().handleRequest(history, null);

        assertEquals(2, result.eligibleMatches());
        assertEquals(1, result.wins());
        assertEquals(0.5, result.winRate());
        assertEquals(List.of(
                new StreakOutcomeAnalyzer.QueueResult("1:4",
                        new StreakOutcomeAnalyzer.OutcomeSummary(2, 1, 0.5, List.of("a3", "a4")),
                        new StreakOutcomeAnalyzer.OutcomeSummary(2, 2, 1.0, List.of("a5", "a6"))),
                new StreakOutcomeAnalyzer.QueueResult("4:1",
                        new StreakOutcomeAnalyzer.OutcomeSummary(0, 0, null, List.of()),
                        new StreakOutcomeAnalyzer.OutcomeSummary(1, 1, 1.0, List.of("b3")))), result.queues());
    }

    @Test
    void distinguishesNoEligibleMatchesFromEligibleMatchesWithZeroWins() {
        var analyzer = new StreakOutcomeAnalyzer();
        var first = new Match("1", 1, "ranked", LOSS);
        var second = new Match("2", 2, "ranked", LOSS);

        assertNull(analyzer.analyze(List.of()).winRate());
        assertNull(analyzer.analyze(List.of(first, second)).winRate());

        var result = analyzer.analyze(List.of(first, second, new Match("3", 3, "ranked", LOSS)));

        assertEquals(1, result.eligibleMatches());
        assertEquals(0, result.wins());
        assertEquals(0.0, result.winRate());
        assertNull(result.queues().getFirst().otherHistories().winRate());
    }

    @Test
    void rejectsDuplicateMatchIdsThatWouldDistortTheStreak() {
        var match = new Match("1", 1, "ranked", LOSS);

        assertThrows(IllegalArgumentException.class, () -> new StreakOutcomeAnalyzer().analyze(List.of(match, match)));
    }
}
