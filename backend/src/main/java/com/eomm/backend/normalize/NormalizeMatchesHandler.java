package com.eomm.backend.normalize;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

public final class NormalizeMatchesHandler implements RequestHandler<RawMatchHistory, MatchHistory> {
    @Override
    public MatchHistory handleRequest(RawMatchHistory history, Context context) {
        if (history == null || history.player() == null || history.player().game() == null
                || history.player().playerId() == null || history.player().playerId().isBlank()
                || history.matchJson() == null) {
            throw new IllegalArgumentException("A player, game and raw match list are required");
        }

        String playerId = history.player().playerId();
        Map<String, Match> uniqueMatches = new HashMap<>();
        for (String raw : history.matchJson()) {
            JsonNode row = ProviderJson.parse(raw);
            Match match = normalizeDeadlock(row, playerId);
            Match previous = uniqueMatches.putIfAbsent(match.id(), match);
            if (previous != null && !previous.equals(match)) {
                throw new IllegalArgumentException("Conflicting records for match " + match.id());
            }
        }
        return new MatchHistory(history.player(), uniqueMatches.values().stream()
                .sorted(Comparator.comparingLong(Match::startedAtEpochSeconds).thenComparing(Match::id))
                .toList());
    }

    private static Match normalizeDeadlock(JsonNode row, String playerId) {
        if (ProviderJson.nonnegative(row.path("account_id"), "account_id") != ProviderJson.deadlockAccountId(playerId)) {
            throw new IllegalArgumentException("Deadlock match record belongs to a different player");
        }
        String id = Long.toString(ProviderJson.nonnegative(row.path("match_id"), "match_id"));
        long startedAt = ProviderJson.nonnegative(row.path("start_time"), "start_time");
        long gameMode = ProviderJson.integer(row.path("game_mode"), "game_mode");
        long matchMode = ProviderJson.integer(row.path("match_mode"), "match_mode");
        long playerOutcome = ProviderJson.integer(row.path("player_match_outcome"), "player_match_outcome");
        Outcome outcome = Outcome.OTHER;
        if (playerOutcome == 1) {
            outcome = Outcome.WIN;
        } else if (playerOutcome == 2) {
            outcome = Outcome.LOSS;
        }
        return new Match(id, startedAt, gameMode + ":" + matchMode, outcome);
    }
}
