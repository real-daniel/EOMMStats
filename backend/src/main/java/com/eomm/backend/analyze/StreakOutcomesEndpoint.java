package com.eomm.backend.analyze;

import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;

public final class StreakOutcomesEndpoint {
    private final AnalyzeMatchesHandler handler = new AnalyzeMatchesHandler();

    public AnalyzeMatchesHandler.Result analyze(MatchHistory history) {
        if (history == null) {
            throw new IllegalArgumentException("Match history is required");
        }

        PlayerReference player = history.player();
        if (player == null || player.game() == null || player.playerId() == null || player.playerId().isBlank()) {
            throw new IllegalArgumentException("A player with a game and player ID is required");
        }

        return handler.handleRequest(history, null);
    }
}
