package com.eomm.backend.analyze;

import com.eomm.backend.analyze.TeammateLuckEndpoint.Lobby;
import com.eomm.backend.analyze.TeammateLuckEndpoint.PriorRecord;
import com.eomm.backend.analyze.TeammateLuckEndpoint.Request;
import com.eomm.backend.analyze.TeammateLuckEndpoint.SkipReason;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TeammateLuckEndpointTest {
    private final TeammateLuckEndpoint endpoint = new TeammateLuckEndpoint();

    @Test
    void comparesUnweightedPlayerRatesAndAveragesComparableLobbiesWithinEachQueue() {
        var first = new Lobby("ranked-1", "ranked", 3, List.of(new PriorRecord(1, 1), new PriorRecord(0, 9)),
                List.of(new PriorRecord(0, 1), new PriorRecord(0, 2), new PriorRecord(0, 3)));
        var second = new Lobby("ranked-2", "ranked", 2, List.of(new PriorRecord(0, 2)),
                List.of(new PriorRecord(1, 2), new PriorRecord(1, 2)));
        var standard = new Lobby("standard-1", "standard", 2, List.of(new PriorRecord(1, 1)),
                List.of(new PriorRecord(1, 2), new PriorRecord(1, 2)));

        var report = endpoint.analyze(new Request(List.of(first, standard, second)));

        var result = report.lobbies().getFirst();
        assertEquals(0.5, result.teammateMeanWinRate());
        assertEquals(0.0, result.opponentMeanWinRate());
        assertEquals(0.5, result.winRateGap());
        assertNull(result.skipReason());
        assertEquals(List.of("ranked", "standard"), report.queues().stream().map(queue -> queue.queueId()).toList());
        var ranked = report.queues().getFirst();
        assertEquals(2, ranked.matches());
        assertEquals(2, ranked.comparableMatches());
        assertEquals(0, ranked.skippedMatches());
        assertEquals(0.0, ranked.meanWinRateGap());
        assertEquals(List.of("ranked-1", "ranked-2"), ranked.comparableMatchIds());
        assertEquals(0.5, report.queues().getLast().meanWinRateGap());
    }

    @Test
    void explainsSkippedLobbiesAndDoesNotImputeMissingData() {
        var known = new PriorRecord(1, 3);
        var missing = new Lobby("missing", "ranked", 2, null, List.of(known, known));
        var incomplete = new Lobby("incomplete", "ranked", 3, List.of(known), List.of(known, known));
        var unknown = new Lobby("unknown", "ranked", 2, List.of(new PriorRecord(0, 0)), List.of(known, known));

        var report = endpoint.analyze(new Request(List.of(missing, incomplete, unknown)));

        assertEquals(List.of(SkipReason.MISSING_ROSTER, SkipReason.INCOMPLETE_ROSTER, SkipReason.UNKNOWN_PRIOR_RECORD),
                report.lobbies().stream().map(lobby -> lobby.skipReason()).toList());
        for (var lobby : report.lobbies()) {
            assertNull(lobby.teammateMeanWinRate());
            assertNull(lobby.opponentMeanWinRate());
            assertNull(lobby.winRateGap());
        }
        var queue = report.queues().getFirst();
        assertEquals(3, queue.matches());
        assertEquals(0, queue.comparableMatches());
        assertEquals(3, queue.skippedMatches());
        assertEquals(List.of("missing", "incomplete", "unknown"), queue.skippedMatchIds());
        assertNull(queue.meanWinRateGap());
    }

    @Test
    void rejectsDuplicateLobbiesAndMalformedRecordsEvenInIncompleteRosters() {
        var lobby = new Lobby("one", "ranked", 2, List.of(), List.of());
        var invalidCount = new Lobby("bad-count", "ranked", 2, List.of(new PriorRecord(3, 2)), null);
        var negativeCount = new Lobby("negative-count", "ranked", 2, List.of(new PriorRecord(0, -1)), null);
        var nullEntry = new Lobby("bad-entry", "ranked", 2, Arrays.asList((PriorRecord) null), null);

        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(lobby, lobby))));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(invalidCount))));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(negativeCount))));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(nullEntry))));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(null)));
    }

    @Test
    void shrinksKnownRecordsAndKeepsUnknownEvidenceOutOfTheCohortComparison() {
        var even = new PriorRecord(1, 2);
        var afterLoss = new Lobby("after", "ranked", 2, List.of(new PriorRecord(1, 1)), List.of(even, even), true);
        var other = new Lobby("other", "ranked", 2, List.of(new PriorRecord(0, 1)), List.of(even, even), false);
        var missing = new Lobby("missing", "ranked", 2, List.of(new PriorRecord(0, 0)), List.of(even, even), true);
        var unknown = new Lobby("unlabelled", "ranked", 2, List.of(even), List.of(even, even));

        var result = endpoint.analyze(new Request(List.of(afterLoss, other, missing, unknown), 3));

        assertEquals(3, result.priorGames());
        assertEquals(0.625, result.lobbies().getFirst().teammateMeanWinRate());
        assertEquals(SkipReason.UNKNOWN_PRIOR_RECORD, result.lobbies().get(2).skipReason());
        var cohorts = result.cohortComparisons().getFirst();
        assertEquals(new TeammateLuckEndpoint.Cohort(2, 1, 1, 0.125), cohorts.afterTwoLosses());
        assertEquals(new TeammateLuckEndpoint.Cohort(1, 1, 0, -0.125), cohorts.otherHistories());
        assertEquals(new TeammateLuckEndpoint.Cohort(1, 1, 0, 0.0), cohorts.unknownHistory());
        assertEquals(0.25, cohorts.afterLossMinusOtherGap());
    }

    @Test
    void rejectsNegativePriorGames() {
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(), -1)));
    }
}
