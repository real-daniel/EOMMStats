package com.eomm.backend.collect;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

public final class CollectMatchesHandler implements RequestHandler<CollectMatchesHandler.Request, RawMatchHistory> {
    static final String RIOT_MATCHES = "/lol/match/v5/matches/";
    private static final int MAX_MATCHES = 20;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(REQUEST_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final URI deadlockBase;
    private final Function<String, URI> riotBase;
    private final String deadlockApiKey;
    private final String riotApiKey;
    private final Map<String, Instant> riotRetryAfter = new ConcurrentHashMap<>();

    public CollectMatchesHandler() {
        this(URI.create("https://api.deadlock-api.com"),
                region -> URI.create("https://" + region + ".api.riotgames.com"),
                System.getenv("DEADLOCK_API_KEY"), System.getenv("RIOT_API_KEY"));
    }

    CollectMatchesHandler(URI deadlockBase, Function<String, URI> riotBase,
                          String deadlockApiKey, String riotApiKey) {
        this.deadlockBase = deadlockBase;
        this.riotBase = riotBase;
        this.deadlockApiKey = deadlockApiKey;
        this.riotApiKey = riotApiKey;
    }

    public record Request(PlayerReference player, int limit) {}

    @Override
    public RawMatchHistory handleRequest(Request request, Context context) {
        if (request == null || request.player() == null || request.player().game() == null) {
            throw new IllegalArgumentException("A player and game are required");
        }
        if (request.limit() < 1 || request.limit() > MAX_MATCHES) {
            throw new IllegalArgumentException("Match limit must be between 1 and " + MAX_MATCHES);
        }

        PlayerReference player = request.player();
        List<String> matches = switch (player.game()) {
            case DEADLOCK -> collectDeadlock(player.playerId(), request.limit());
            case LEAGUE_OF_LEGENDS -> collectRiot(player, request.limit());
        };
        return new RawMatchHistory(player, matches);
    }

    private List<String> collectDeadlock(String playerId, int limit) {
        long accountId = ProviderJson.deadlockAccountId(playerId);
        URI uri = deadlockBase.resolve("/v1/players/" + accountId + "/match-history");
        JsonNode history = get(uri, Game.DEADLOCK, "X-API-KEY", deadlockApiKey);
        List<JsonNode> matches = new ArrayList<>();
        ProviderJson.array(history, "Deadlock match history").forEach(matches::add);
        return matches.stream()
                .sorted(Comparator.comparingLong((JsonNode match) ->
                        ProviderJson.nonnegative(match.path("start_time"), "start_time")).reversed())
                .limit(limit)
                .map(JsonNode::toString)
                .toList();
    }

    private List<String> collectRiot(PlayerReference player, int limit) {
        requireRiotPuuid(player.playerId());
        URI base = riotRoute(player.platform());
        JsonNode ids = riotGet(base, "by-puuid/" + player.playerId() + "/ids?start=0&count=" + limit);
        var uniqueIds = new LinkedHashSet<String>();
        for (JsonNode entry : ProviderJson.array(ids, "Riot match IDs")) {
            uniqueIds.add(riotMatchId(entry));
            if (uniqueIds.size() == limit) {
                break;
            }
        }

        List<String> matches = new ArrayList<>(uniqueIds.size());
        for (String id : uniqueIds) {
            matches.add(riotMatch(base, id).toString());
        }
        return List.copyOf(matches);
    }

    URI riotRoute(String platform) {
        String region = riotRegion(platform);
        requireRiotKey();
        return riotBase.apply(region);
    }

    private void requireRiotKey() {
        if (riotApiKey == null || riotApiKey.isBlank()) {
            throw new IllegalStateException("RIOT_API_KEY is required for League of Legends collection");
        }
    }

    JsonNode riotMatch(URI base, String id) {
        JsonNode match = riotGet(base, id);
        if (!id.equals(match.path("metadata").path("matchId").textValue())) {
            throw new IllegalArgumentException("Riot match details did not match the requested match ID");
        }
        return match;
    }

    JsonNode riotGet(URI base, String path) {
        return get(base.resolve(RIOT_MATCHES + path), Game.LEAGUE_OF_LEGENDS, "X-Riot-Token", riotApiKey);
    }

    URI riotPlatform(String platform) {
        riotRegion(platform);
        requireRiotKey();
        return riotBase.apply(platform.strip().toLowerCase(Locale.ROOT));
    }

    JsonNode riotRankEntries(URI platform, String puuid) {
        return get(platform.resolve("/lol/league/v4/entries/by-puuid/" + puuid),
                Game.LEAGUE_OF_LEGENDS, "X-Riot-Token", riotApiKey);
    }

    JsonNode riotLadderPage(URI platform, int queueId) {
        return riotLadderPage(platform, queueId, "GOLD");
    }

    JsonNode riotLadderPage(URI platform, int queueId, String tier) {
        String path = "/lol/league/v4/entries/" + LeagueRankSnapshots.queueType(queueId) + "/" + tier + "/II?page=1";
        return get(platform.resolve(path), Game.LEAGUE_OF_LEGENDS, "X-Riot-Token", riotApiKey);
    }

    static void requireRiotPuuid(String playerId) {
        if (playerId == null || !playerId.matches("[a-zA-Z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("League of Legends playerId must be a Riot PUUID");
        }
    }

    static String riotMatchId(JsonNode entry) {
        String id = ProviderJson.text(entry, "Riot match ID");
        if (!id.matches("[A-Z0-9]+_[0-9]+")) {
            throw new IllegalArgumentException("Invalid Riot match ID returned by Match-V5");
        }
        return id;
    }

    private static String riotRegion(String platform) {
        if (platform == null) {
            throw new IllegalArgumentException("A League of Legends platform such as NA1 is required");
        }
        return switch (platform.strip().toUpperCase(Locale.ROOT)) {
            case "NA1", "BR1", "LA1", "LA2" -> "americas";
            case "EUN1", "EUW1", "TR1", "RU", "ME1" -> "europe";
            case "KR", "JP1" -> "asia";
            case "OC1", "PH2", "SG2", "TH2", "TW2", "VN2" -> "sea";
            default -> throw new IllegalArgumentException("Unsupported League of Legends platform");
        };
    }

    private JsonNode get(URI uri, Game game, String tokenHeader, String apiKey) {
        if (game == Game.LEAGUE_OF_LEGENDS) {
            Instant nextAllowed = riotRetryAfter.get(uri.getHost());
            if (nextAllowed != null && Instant.now().isBefore(nextAllowed)) {
                throw new IllegalStateException("Riot rate limit is active until " + nextAllowed);
            }
        }

        var request = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).header("Accept", "application/json");
        if (apiKey != null && !apiKey.isBlank()) {
            request.header(tokenHeader, apiKey);
        }
        HttpResponse<String> response;
        try {
            response = CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(game + " request was interrupted");
        } catch (IOException exception) {
            throw new IllegalStateException(game + " request failed (" + exception.getClass().getSimpleName() + ")");
        }

        int status = response.statusCode();
        if (status == 200) {
            return ProviderJson.parse(response.body());
        }
        if (status == 429 && game == Game.DEADLOCK) {
            // Deadlock API may return a valid cached history in a rate-limited response.
            try {
                JsonNode fallback = ProviderJson.parse(response.body());
                if (fallback.isArray()) {
                    return fallback;
                }
            } catch (IllegalArgumentException ignored) {
                // A rate-limit error can also arrive without a usable fallback.
            }
        }
        if (status == 429 && game == Game.LEAGUE_OF_LEGENDS) {
            long seconds = response.headers().firstValue("Retry-After")
                    .filter(value -> value.matches("[0-9]{1,9}"))
                    .map(Long::parseLong).orElse(1L);
            Instant nextAllowed = Instant.now().plusSeconds(Math.max(1, seconds));
            riotRetryAfter.merge(uri.getHost(), nextAllowed, (first, second) ->
                    first.isAfter(second) ? first : second);
            throw new IllegalStateException("Riot returned HTTP 429. Retry after " + nextAllowed);
        }
        if (game == Game.LEAGUE_OF_LEGENDS) {
            throw new RiotHttpException(status);
        }
        throw new IllegalStateException(game + " returned HTTP " + status);
    }

    static final class RiotHttpException extends IllegalStateException {
        final int status;

        RiotHttpException(int status) {
            super(Game.LEAGUE_OF_LEGENDS + " returned HTTP " + status);
            this.status = status;
        }
    }
}
