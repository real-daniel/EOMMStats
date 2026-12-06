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

class RankedWinStreakAnalysisTest {
    private final RankedWinStreakAnalysis analysis = new RankedWinStreakAnalysis();

    @Test
    void classifiesTheNextOutcomeUsingOnlyEarlierScoredRankedMatches() {
        MatchHistory history = history(Game.DEADLOCK, "1", List.of(
                ranked("07", 7, LOSS), ranked("04", 4, WIN), ranked("01", 1, LOSS),
                ranked("09", 9, LOSS), ranked("05", 5, WIN), ranked("02", 2, WIN),
                ranked("08", 8, LOSS), ranked("06", 6, WIN), ranked("03", 2, WIN),
                ranked("02b", 2, OTHER), new Match("02c", 2, "unranked", LOSS)));

        var report = analysis.analyze(List.of(history));

        assertEquals(1, report.playersWithEligibleMatches());
        assertEquals(List.of(
                new RankedWinStreakAnalysis.StreakLength(0, 2, 0, 1, 0.0),
                new RankedWinStreakAnalysis.StreakLength(1, 1, 1, 1, 1.0),
                new RankedWinStreakAnalysis.StreakLength(2, 1, 1, 1, 1.0),
                new RankedWinStreakAnalysis.StreakLength(3, 3, 2, 1, 2.0 / 3)), report.streakLengths());
    }

    @Test
    void reportsMissingRatesAndCountsOnlyPlayersWithEnoughRankedHistory() {
        var eligible = List.of(ranked("01", 1, LOSS), ranked("02", 2, LOSS), ranked("03", 3, WIN));
        var shortHistory = List.of(ranked("04", 1, LOSS), ranked("05", 2, WIN), ranked("06", 3, OTHER));

        var report = analysis.analyze(List.of(
                history(Game.DEADLOCK, "1", eligible), history(Game.DEADLOCK, "2", shortHistory),
                history(Game.LEAGUE_OF_LEGENDS, "3", eligible)));

        assertEquals(1, report.playersWithEligibleMatches());
        assertEquals(new RankedWinStreakAnalysis.StreakLength(0, 1, 1, 1, 1.0), report.streakLengths().getFirst());
        assertEquals(0, report.streakLengths().get(2).observations());
        assertNull(report.streakLengths().get(2).winRate());
    }

    private static MatchHistory history(Game game, String playerId, List<Match> matches) {
        return new MatchHistory(new PlayerReference(game, playerId, null), matches);
    }

    private static Match ranked(String id, long start, Match.Outcome outcome) {
        return new Match(id, start, "1:4", outcome);
    }
}
