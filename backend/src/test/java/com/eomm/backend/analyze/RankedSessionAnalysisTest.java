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

class RankedSessionAnalysisTest {
    private static final long WINDOW_START = 1_000;
    private static final long GAP = 5_400;
    private final RankedSessionAnalysis analysis = new RankedSessionAnalysis();

    @Test
    void excludesTheWholeLeftCensoredRunAndCountsTheNextRunAtTheGapBoundary() {
        var report = analysis.analyze(List.of(history(
                match("final", GAP * 2 + 200, "1:4", WIN),
                match("early", GAP - 1, "1:4", LOSS),
                match("still-early", GAP + 100, "1:4", LOSS),
                match("restart", GAP * 2 + 100, "1:4", LOSS)
        )), WINDOW_START);

        assertEquals(GAP, report.sessionGapSeconds());
        assertEquals(2, report.sessionsObserved());
        assertEquals(1, report.leftCensoredSessions());
        assertEquals(2, report.observations());
        assertEquals(new RankedSessionAnalysis.Position(1, 1, 0, 0.0), report.positions().getFirst());
        assertEquals(new RankedSessionAnalysis.Position(2, 1, 1, 1.0), report.positions().get(1));
        assertNull(report.positions().get(2).winRate());
    }

    @Test
    void countsTheFirstRunAtTheBoundaryAndGroupsFourthAndLaterScoredMatches() {
        var report = analysis.analyze(List.of(history(
                match("before-window", -1, "1:4", WIN),
                match("a", GAP, "1:4", WIN),
                match("ignored-unscored", GAP + 20, "1:4", OTHER),
                match("ignored-queue", GAP + 40, "4:1", WIN),
                match("b", GAP + 60, "1:4", LOSS),
                match("c", GAP + 120, "1:4", WIN),
                match("d", GAP + 180, "1:4", LOSS),
                match("e", GAP + 240, "1:4", WIN)
        )), WINDOW_START);

        assertEquals(1, report.sessionsObserved());
        assertEquals(0, report.leftCensoredSessions());
        assertEquals(5, report.observations());
        assertEquals(new RankedSessionAnalysis.Position(4, 2, 1, 0.5), report.positions().getLast());
        assertEquals(0.0, report.positions().get(1).winRate());
    }

    private static MatchHistory history(Match... matches) {
        return new MatchHistory(new PlayerReference(Game.DEADLOCK, "1", null), List.of(matches));
    }

    private static Match match(String id, long offset, String queueId, Match.Outcome outcome) {
        return new Match(id, WINDOW_START + offset, queueId, outcome);
    }
}
