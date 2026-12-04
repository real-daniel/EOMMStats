package com.eomm.backend.analyze;

import com.eomm.backend.collect.CollectMatchesHandler;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.normalize.NormalizeMatchesHandler;

import java.util.function.Function;
import java.util.regex.Pattern;

public final class PlayerLookupEndpoint {
    private static final int MATCH_LIMIT = 20;
    private static final long MAX_STEAM_ACCOUNT_ID = 0xffff_ffffL;
    private static final long PUBLIC_INDIVIDUAL_STEAM_ID_BASE = 0x0110_0001_0000_0000L;
    private static final Pattern STEAM_ID_3 = Pattern.compile("\\[U:1:([0-9]{1,10})]");

    private final Function<CollectMatchesHandler.Request, RawMatchHistory> collect;
    private final NormalizeMatchesHandler normalize = new NormalizeMatchesHandler();
    private final StreakOutcomesEndpoint streaks = new StreakOutcomesEndpoint();

    public PlayerLookupEndpoint() {
        CollectMatchesHandler collector = new CollectMatchesHandler();
        this.collect = request -> collector.handleRequest(request, null);
    }

    PlayerLookupEndpoint(Function<CollectMatchesHandler.Request, RawMatchHistory> collect) {
        this.collect = collect;
    }

    public record Request(String steamId) {}

    public record Result(MatchHistory history, AnalyzeMatchesHandler.Result streakOutcomes, int matchLimit) {}

    public Result lookup(Request request) {
        String accountId = accountId(request == null ? null : request.steamId());
        var player = new PlayerReference(Game.DEADLOCK, accountId, null);
        MatchHistory history;
        try {
            RawMatchHistory raw = collect.apply(new CollectMatchesHandler.Request(player, MATCH_LIMIT));
            history = normalize.handleRequest(raw, null);
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new HistoryUnavailableException(exception);
        }
        return new Result(history, streaks.analyze(history), MATCH_LIMIT);
    }

    private static String accountId(String input) {
        String id = input == null ? "" : input.strip();
        var steamId3 = STEAM_ID_3.matcher(id);
        if (steamId3.matches()) {
            id = steamId3.group(1);
        }
        long accountId = -1;
        if (id.matches("[0-9]{1,10}")) {
            accountId = Long.parseLong(id);
        } else if (id.matches("[0-9]{17}")) {
            accountId = Long.parseLong(id) - PUBLIC_INDIVIDUAL_STEAM_ID_BASE;
        }
        if (accountId < 1 || accountId > MAX_STEAM_ACCOUNT_ID) {
            throw new IllegalArgumentException("Enter a valid Steam account ID, SteamID64, or [U:1:…] ID.");
        }
        return Long.toString(accountId);
    }

    static final class HistoryUnavailableException extends RuntimeException {
        HistoryUnavailableException(RuntimeException cause) {
            super("Deadlock match history is unavailable. Try again in a moment.", cause);
        }
    }
}
