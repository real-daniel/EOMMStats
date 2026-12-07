package com.eomm.backend.analyze;

import com.eomm.backend.model.Match.Outcome;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LobbyDifficultyEndpointTest {
    private final LobbyDifficultyEndpoint endpoint = new LobbyDifficultyEndpoint();

    @Test
    void comparesRankAssignmentsWithinPlayerRankPatchAndUtcHour() {
        var result = endpoint.analyze(request(
                match("baseline", 86405, "a", LOSS, 50, 47, 52),
                match("early-win", 3, "a", OTHER, 50, 99, 99),
                match("target", 4, "a", WIN, 50, 39, 59),
                match("prior-loss", 2, "a", LOSS, 50, 50, 50),
                match("initial-loss", 1, "a", LOSS, 50, 50, 50),
                match("new-patch", 86406, "b", LOSS, 50, 60, 60),
                match("missing-rank", 86407, "a", WIN, 0, 60, 60),
                match("another-hour", 90000, "a", LOSS, 50, 60, 60),
                match("different-rank", 90001, "a", LOSS, 49, 60, 60)));

        assertEquals(new LobbyDifficultyEndpoint.Contrast(39.0, 47.0, -8.0), result.teammateMeanRank());
        assertEquals(new LobbyDifficultyEndpoint.Contrast(59.0, 52.0, 7.0), result.opponentMeanRank());
        assertEquals(new LobbyDifficultyEndpoint.Contrast(20.0, 5.0, 15.0), result.lobbyRankSpread());
        assertEquals(new LobbyDifficultyEndpoint.GroupCounts(2, 1, 0, 1), result.afterTwoLosses());
        assertEquals(new LobbyDifficultyEndpoint.GroupCounts(4, 0, 3, 1), result.otherHistories());
        assertEquals(1, result.comparablePlayers());
        assertEquals(1, result.comparableStrata());
    }

    @Test
    void doesNotCompareAcrossDifferentPlayersOrReturnZeroForUnavailableContrast() {
        var losses = new LobbyDifficultyEndpoint.PlayerHistory("a", List.of(
                match("a", 1, "a", LOSS, 50, 50, 50), match("b", 2, "a", LOSS, 50, 50, 50),
                match("c", 3, "a", WIN, 50, 30, 80)));
        var others = new LobbyDifficultyEndpoint.PlayerHistory("b", List.of(
                match("a", 1, "a", WIN, 50, 50, 50), match("b", 2, "a", WIN, 50, 50, 50),
                match("c", 3, "a", LOSS, 50, 80, 30)));

        var result = endpoint.analyze(new LobbyDifficultyEndpoint.Request(List.of(losses, others)));

        assertEquals(0, result.comparablePlayers());
        assertEquals(1, result.afterTwoLosses().withoutComparableStratum());
        assertEquals(1, result.otherHistories().withoutComparableStratum());
        assertNull(result.opponentMeanRank().difference());
    }

    @Test
    void rejectsDuplicateGamesForTheSamePlayer() {
        var game = match("a", 1, "a", WIN, 50, 50, 50);
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(request(game, game)));
    }

    private static LobbyDifficultyEndpoint.Request request(LobbyDifficultyEndpoint.Observation... games) {
        return new LobbyDifficultyEndpoint.Request(List.of(new LobbyDifficultyEndpoint.PlayerHistory("one", List.of(games))));
    }

    private static LobbyDifficultyEndpoint.Observation match(String id, long start, String patch, Outcome outcome,
                                                              int rank, int teammate, int opponent) {
        return new LobbyDifficultyEndpoint.Observation(id, start, patch, outcome, rank,
                Collections.nCopies(5, teammate), Collections.nCopies(6, opponent));
    }
}
