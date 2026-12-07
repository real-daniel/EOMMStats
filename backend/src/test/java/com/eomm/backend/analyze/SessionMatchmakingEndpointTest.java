package com.eomm.backend.analyze;

import com.eomm.backend.model.Match.Outcome;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SessionMatchmakingEndpointTest {
    private final SessionMatchmakingEndpoint endpoint = new SessionMatchmakingEndpoint();

    @Test
    void separatesObservedBreaksFromLeftCensoredObservationsAndTracksForecastCoverage() {
        var player = new SessionMatchmakingEndpoint.PlayerHistory("one", List.of(
                match("3", 90_000, "ranked", LOSS, 0.4), match("2", 3_501, "ranked", WIN, null),
                match("1", 3_500, "ranked", LOSS, 0.2), match("4", 90_100, "ranked", OTHER, 0.9),
                match("5", 90_200, "ranked", WIN, 0.7), match("6", 90_300, "ranked", WIN, null),
                match("7", 90_400, "ranked", LOSS, null)));
        var queue = endpoint.analyze(new SessionMatchmakingEndpoint.Request(List.of(player), 0L, null, null))
                .queues().getFirst();

        assertEquals(1, queue.leftCensoredBreakObservations());
        assertEquals(2, queue.leftCensoredSessionObservations());
        assertEquals(1, queue.firstAfterLongBreak().observations());
        assertEquals(0.4, queue.firstAfterLongBreak().averageExpectedWinProbability());
        assertEquals(-0.4, queue.firstAfterLongBreak().pairedWinRateDifference());
        assertEquals(5, queue.otherMatches().observations());
        assertEquals(4, queue.otherMatches().scoredMatches());
        assertEquals(2, queue.otherMatches().forecastObservations());
        assertEquals(0, queue.positions().get(1).group().scoredMatches());
        assertNull(queue.positions().get(1).group().winRate());
        assertEquals(2, queue.positions().getLast().group().observations());
    }

    @Test
    void treatsEachQueueSeparatelyAndCountsAnExactGapAsABreak() {
        var player = new SessionMatchmakingEndpoint.PlayerHistory("one", List.of(
                match("1", 3600, "ranked", WIN, null), match("2", 7000, "casual", WIN, null),
                match("3", 7200, "ranked", WIN, 0.5)));
        var queues = endpoint.analyze(new SessionMatchmakingEndpoint.Request(List.of(player), 0L, 1, 60)).queues();
        assertEquals(1, queues.getFirst().firstAfterLongBreak().observations());
        assertEquals(2, queues.getLast().firstAfterLongBreak().observations());
        assertEquals(2, queues.getLast().positions().getFirst().group().observations());
        assertEquals(0.5, queues.getLast().firstAfterLongBreak().pairedWinRateDifference());
    }

    @Test
    void rejectsMissingStartAndInvalidPreMatchForecasts() {
        var player = new SessionMatchmakingEndpoint.PlayerHistory("one", List.of(match("1", 1, "ranked", WIN, 1.5)));
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new SessionMatchmakingEndpoint.Request(List.of(player), null, null, null)));
        assertThrows(IllegalArgumentException.class,
                () -> endpoint.analyze(new SessionMatchmakingEndpoint.Request(List.of(player), 0L, null, null)));
    }

    private static SessionMatchmakingEndpoint.Observation match(String id, long seconds, String queue,
                                                                 Outcome outcome, Double forecast) {
        return new SessionMatchmakingEndpoint.Observation(id, seconds, queue, outcome, forecast);
    }
}
