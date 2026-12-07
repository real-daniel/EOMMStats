package com.eomm.backend.analyze;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static com.eomm.backend.analyze.LobbyPatternsEndpoint.PartyComparison.FOCAL_SOLO_OPPONENT_PREMADE;
import static com.eomm.backend.analyze.LobbyPatternsEndpoint.PartyComparison.FOCAL_SOLO_OPPONENTS_SOLO;
import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LobbyPatternsEndpointTest {
    private final LobbyPatternsEndpoint endpoint = new LobbyPatternsEndpoint();

    @Test
    void countsOnlyPriorCompleteSameQueueRostersAcrossUtcBands() {
        var result = endpoint.analyze(new LobbyPatternsEndpoint.Request(60, List.of(
                history("p", ranked("late", 28_001, List.of("o1", "o2"), null),
                        ranked("repeat", 21_600, List.of("o1", "o3"), 8.0),
                        ranked("first", 18_000, List.of("o1", "o2"), 4.0),
                        new LobbyPatternsEndpoint.Assignment("other-queue", "normal", 22_000,
                                WIN, 2, List.of("o1", "o2"), null, null, null),
                        ranked("partial", 24_000, Arrays.asList("o1", null), null)),
                history("q", ranked("separate-player", 22_000, List.of("o1", "o2"), null)))));

        var ranked = result.queues().stream().filter(queue -> queue.queueId().equals("ranked")).findFirst().orElseThrow();
        assertEquals(2, ranked.summary().distinctPlayers());
        assertEquals(new LobbyPatternsEndpoint.RepeatSummary(1, 1, 1.0, 1, 2, 1, 3),
                ranked.summary().repeatOpponents());
        assertEquals(0, ranked.utcTimeBands().getFirst().summary().repeatOpponents().eligibleAssignments());
        assertEquals(6, ranked.utcTimeBands().get(1).fromHourUtc());
        assertEquals(1, ranked.utcTimeBands().get(1).summary().repeatOpponents().assignmentsWithRepeat());
        assertEquals(new LobbyPatternsEndpoint.RankSpreadSummary(2, 6.0, 3), ranked.summary().rankSpread());
        assertEquals(new LobbyPatternsEndpoint.RankSpreadSummary(1, 8.0, 3),
                ranked.utcTimeBands().get(1).summary().rankSpread());
    }

    @Test
    void partyComparisonsUseVerifiedSizesWithoutRequiringOpponentIdsOrCountingUnscoredGames() {
        var result = endpoint.analyze(new LobbyPatternsEndpoint.Request(null, List.of(history("p",
                new LobbyPatternsEndpoint.Assignment("a", "ranked", 40, WIN, 2, null, 1, 2, null),
                new LobbyPatternsEndpoint.Assignment("b", "ranked", 50, OTHER, 2, null, 1, 2, null),
                new LobbyPatternsEndpoint.Assignment("c", "ranked", 60, LOSS, 2, null, 1, 1, null),
                new LobbyPatternsEndpoint.Assignment("d", "ranked", 70, WIN, 2, List.of("o1", "o2"), null, null, null)))));

        assertEquals(1_440, result.lookbackMinutes());
        var summary = result.overall();
        assertNull(summary.repeatOpponents().repeatRate());
        assertEquals(3, summary.parties().knownPartyAssignments());
        assertEquals(1, summary.parties().missingPartyAssignments());
        assertEquals(List.of(
                new LobbyPatternsEndpoint.PartyGroup(FOCAL_SOLO_OPPONENTS_SOLO, 1, 1, 0, 0.0),
                new LobbyPatternsEndpoint.PartyGroup(FOCAL_SOLO_OPPONENT_PREMADE, 2, 1, 1, 1.0)),
                summary.parties().groups());
    }

    @Test
    void rejectsDuplicateMatchesAndInvalidEvidence() {
        var first = ranked("a", 40, List.of("o1", "o2"), null);
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new LobbyPatternsEndpoint.Request(60, List.of(history("p", first, first)))));
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new LobbyPatternsEndpoint.Request(60,
                        List.of(history("p", ranked("a", 40, List.of("p", "o2"), null))))));
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new LobbyPatternsEndpoint.Request(60,
                        List.of(history("p", ranked("a", 40, List.of("o1", "o2"), Double.POSITIVE_INFINITY))))));
    }

    private static LobbyPatternsEndpoint.PlayerHistory history(String player, LobbyPatternsEndpoint.Assignment... rows) {
        return new LobbyPatternsEndpoint.PlayerHistory(player, List.of(rows));
    }

    private static LobbyPatternsEndpoint.Assignment ranked(String match, long start, List<String> opponents, Double spread) {
        return new LobbyPatternsEndpoint.Assignment(match, "ranked", start, WIN, 2, opponents, null, null, spread);
    }
}
