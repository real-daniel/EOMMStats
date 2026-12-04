package com.eomm.backend.analyze;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StreakOutcomesEndpointTest {
    private final StreakOutcomesEndpoint endpoint = new StreakOutcomesEndpoint();

    @Test
    void rejectsMissingHistoryOrIncompletePlayerReferences() {
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(null));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new MatchHistory(null, List.of())));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(
                new MatchHistory(new PlayerReference(null, "123", null), List.of())));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(
                new MatchHistory(new PlayerReference(Game.DEADLOCK, " ", null), List.of())));
    }

    @Test
    void acceptsPlatformlessHistoryAndPreservesTheEmptyResult() {
        var history = new MatchHistory(new PlayerReference(Game.DEADLOCK, "123", null), List.of());

        assertEquals(new AnalyzeMatchesHandler.Result(0, 0, null, List.of()), endpoint.analyze(history));
    }
}
