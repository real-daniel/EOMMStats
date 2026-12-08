package com.eomm.backend.analyze;

import com.eomm.backend.collect.CollectMatchesHandler;
import com.eomm.backend.collect.PlayerMatchDetails;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.normalize.NormalizeMatchesHandler;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class PlayerLookupEndpoint {
    private static final long MAX_STEAM_ACCOUNT_ID = 0xffff_ffffL;
    private static final long PUBLIC_INDIVIDUAL_STEAM_ID_BASE = 0x0110_0001_0000_0000L;
    private static final Pattern STEAM_ID_3 = Pattern.compile("\\[U:1:([0-9]{1,10})]");
    private static final Pattern PROFILE_URL = Pattern.compile(
            "(?i)(?:https?://)?steamcommunity\\.com/(id|profiles)/([a-z0-9_-]{1,64})/?(?:[?#].*)?");
    private static final Pattern CUSTOM_NAME = Pattern.compile("[a-zA-Z0-9_-]{1,64}");

    private final Function<PlayerReference, CollectMatchesHandler.SeasonHistory> collect;
    private final Function<String, String> resolveCustomName;
    private final BiFunction<String, String, PlayerMatchDetails.Report> matchDetails;
    private final NormalizeMatchesHandler normalize = new NormalizeMatchesHandler();
    private final StreakOutcomesEndpoint streaks = new StreakOutcomesEndpoint();

    public PlayerLookupEndpoint() {
        CollectMatchesHandler collector = new CollectMatchesHandler();
        this.collect = collector::collectSeason;
        this.resolveCustomName = SteamProfileResolver::resolve;
        this.matchDetails = new PlayerMatchDetails(collector)::inspect;
    }

    PlayerLookupEndpoint(Function<PlayerReference, CollectMatchesHandler.SeasonHistory> collect) {
        this(collect, SteamProfileResolver::resolve);
    }

    PlayerLookupEndpoint(Function<PlayerReference, CollectMatchesHandler.SeasonHistory> collect,
                         Function<String, String> resolveCustomName) {
        this.collect = collect;
        this.resolveCustomName = resolveCustomName;
        this.matchDetails = new PlayerMatchDetails(new CollectMatchesHandler())::inspect;
    }

    public record Request(String steamId, String matchId) {
        public Request(String steamId) {
            this(steamId, null);
        }
    }

    public PlayerMatchDetails.Report inspect(Request request) {
        String account = accountId(request.steamId());
        try {
            return matchDetails.apply(account, request.matchId());
        } catch (IllegalStateException exception) {
            throw new HistoryUnavailableException(exception);
        }
    }

    public record Result(MatchHistory history, AnalyzeMatchesHandler.Result streakOutcomes, CollectMatchesHandler.Season season,
                         Map<String, MatchDisplay> matchDisplay) {}

    public record MatchDisplay(Integer heroId, Integer badge) {}

    public Result lookup(Request request) {
        String accountId = accountId(request == null ? null : request.steamId());
        var player = new PlayerReference(Game.DEADLOCK, accountId, null);
        try {
            var result = collect.apply(player);
            MatchHistory history = normalize.handleRequest(result.history(), null);
            return new Result(history, streaks.analyze(history), result.season(), matchDisplay(result.history()));
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new HistoryUnavailableException(exception);
        }
    }

    private static Map<String, MatchDisplay> matchDisplay(RawMatchHistory history) {
        var display = new HashMap<String, MatchDisplay>();
        for (String raw : history.matchJson()) {
            JsonNode row = ProviderJson.parse(raw);
            Integer hero = displayValue(row.path("hero_id"), 255);
            Integer badge = displayValue(row.path("ranked_display_badge"), 116);
            if (hero != null || badge != null) {
                display.putIfAbsent(row.path("match_id").asText(), new MatchDisplay(hero, badge));
            }
        }
        return display;
    }

    private static Integer displayValue(JsonNode value, int maximum) {
        if (value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0 && value.intValue() <= maximum) {
            return value.intValue();
        }
        return null;
    }

    private String accountId(String input) {
        String id = input == null ? "" : input.strip();
        if (id.length() > 256) {
            throw invalidSteamId();
        }
        var profile = PROFILE_URL.matcher(id);
        if (profile.matches()) {
            String value = profile.group(2);
            if ("id".equalsIgnoreCase(profile.group(1))) {
                return numericAccountId(resolveCustomName.apply(value));
            }
            if (!value.matches("[0-9]{17}")) {
                throw invalidSteamId();
            }
            return numericAccountId(value);
        }
        if (CUSTOM_NAME.matcher(id).matches() && !id.matches("[0-9]+")) {
            return numericAccountId(resolveCustomName.apply(id));
        }
        return numericAccountId(id);
    }

    private static String numericAccountId(String id) {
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
            throw invalidSteamId();
        }
        return Long.toString(accountId);
    }

    private static IllegalArgumentException invalidSteamId() {
        return new IllegalArgumentException("Enter a Steam custom profile name, Steam profile URL, or valid numeric Steam ID.");
    }

    static final class HistoryUnavailableException extends RuntimeException {
        HistoryUnavailableException(RuntimeException cause) {
            super("Deadlock match history is unavailable. Try again in a moment.", cause);
        }
    }
}
