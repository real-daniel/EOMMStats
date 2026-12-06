package com.eomm.backend.analyze;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RankedNextMatchAnalysisTest {
    private final RankedNextMatchAnalysis analyzer = new RankedNextMatchAnalysis();

    @Test
    void groupsScoredAnchorsByOutcomeAndOnlyCountsLaterRankedStarts() throws Exception {
        var report = analyzer.analyze(List.of(
                history("1", ranked("3", 8_000, LOSS), ranked("2", 3_700, LOSS),
                        ranked("1", 100, WIN), new Match("4", 3_710, "1:1", WIN)),
                history("2", ranked("5", 120, LOSS), ranked("6", 1_000, OTHER))), 12_000);

        assertEquals(3_600L, report.followUpSeconds());
        assertEquals(new RankedNextMatchAnalysis.OutcomeSummary(1, 1, 0, 1.0), report.afterWin());
        assertEquals(new RankedNextMatchAnalysis.OutcomeSummary(3, 1, 0, 1.0 / 3), report.afterLoss());
        var json = new JsonMapper().valueToTree(report);
        assertEquals(3, json.path("afterLoss").path("eligible").asLong());
        assertEquals(1, json.path("afterWin").path("returned").asLong());
    }

    @Test
    void censorsIncompleteFollowUpEvenWhenTheNextStartWasObserved() {
        var report = analyzer.analyze(List.of(history("1",
                ranked("1", 400, WIN), ranked("2", 1_000, LOSS), ranked("3", 4_000, WIN))), 4_000);

        assertEquals(new RankedNextMatchAnalysis.OutcomeSummary(0, 0, 1, null), report.afterWin());
        assertEquals(new RankedNextMatchAnalysis.OutcomeSummary(0, 0, 1, null), report.afterLoss());
    }

    @Test
    void startsAtTheSameTimeDoNotCountAsRequeues() {
        var report = analyzer.analyze(List.of(
                history("1", ranked("1", 100, WIN), ranked("2", 100, WIN)),
                history("2", ranked("3", 400, WIN), ranked("4", 400, WIN), ranked("5", 1_500, OTHER))), 5_000);

        assertEquals(new RankedNextMatchAnalysis.OutcomeSummary(4, 2, 0, 0.5), report.afterWin());
        assertNull(report.afterLoss().returnRate());
    }

    private static MatchHistory history(String player, Match... matches) {
        return new MatchHistory(new PlayerReference(Game.DEADLOCK, player, null), List.of(matches));
    }

    private static Match ranked(String id, long start, Match.Outcome outcome) {
        return new Match(id, start, "1:4", outcome);
    }
}
