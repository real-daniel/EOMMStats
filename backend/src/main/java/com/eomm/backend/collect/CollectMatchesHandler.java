package com.eomm.backend.collect;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class CollectMatchesHandler implements RequestHandler<CollectMatchesHandler.Request, RawMatchHistory> {
    private static final int MAX_MATCHES = 20;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(REQUEST_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final URI deadlockBase;
    private final String deadlockApiKey;
    private final Clock clock;

    public CollectMatchesHandler() {
        this(URI.create("https://api.deadlock-api.com"), System.getenv("DEADLOCK_API_KEY"));
    }

    CollectMatchesHandler(URI deadlockBase, String deadlockApiKey) {
        this(deadlockBase, deadlockApiKey, Clock.systemUTC());
    }

    CollectMatchesHandler(URI deadlockBase, String deadlockApiKey, Clock clock) {
        this.deadlockBase = deadlockBase;
        this.deadlockApiKey = deadlockApiKey;
        this.clock = clock;
    }

    public record Request(PlayerReference player, int limit) {}
    public record Season(String name, long startEpochSeconds, long endEpochSeconds) {}
    public record SeasonHistory(Season season, RawMatchHistory history) {}

    @Override
    public RawMatchHistory handleRequest(Request request, Context context) {
        if (request == null || request.player() == null || request.player().game() == null) {
            throw new IllegalArgumentException("A player and game are required");
        }
        if (request.limit() < 1 || request.limit() > MAX_MATCHES) {
            throw new IllegalArgumentException("Match limit must be between 1 and " + MAX_MATCHES);
        }

        PlayerReference player = request.player();
        return new RawMatchHistory(player, collectDeadlock(player.playerId(), request.limit()));
    }


    public SeasonHistory collectSeason(PlayerReference player) {
        long now = clock.instant().getEpochSecond();
        JsonNode seasons = get(deadlockBase.resolve("/v1/assets/ranked-seasons"));
        Season season = activeSeason(seasons, now);
        var matches = new ArrayList<String>();
        for (JsonNode match : matchHistory(player.playerId())) {
            long start = ProviderJson.nonnegative(match.path("start_time"), "start_time");
            if (start >= season.startEpochSeconds() && start < season.endEpochSeconds() && start <= now) {
                matches.add(match.toString());
            }
        }
        return new SeasonHistory(season, new RawMatchHistory(player, List.copyOf(matches)));
    }

    private static Season activeSeason(JsonNode seasons, long now) {
        for (JsonNode season : ProviderJson.array(seasons, "Deadlock ranked seasons")) {
            if (!"normal".equals(season.path("ranked_type").asText())) {
                continue;
            }
            long first = Long.MAX_VALUE;
            long last = 0;
            boolean active = false;
            for (JsonNode interval : ProviderJson.array(season.path("intervals"), "Deadlock ranked season intervals")) {
                long start = ProviderJson.nonnegative(interval.path("start_timestamp"), "start_timestamp");
                long end = ProviderJson.nonnegative(interval.path("end_timestamp"), "end_timestamp");
                if (start >= end) {
                    throw new IllegalArgumentException("Deadlock returned an invalid ranked season interval");
                }
                first = Math.min(first, start);
                last = Math.max(last, end);
                active |= start <= now && now < end;
            }
            if (active) {
                return new Season(ProviderJson.text(season.path("name"), "ranked season name"), first, last);
            }
        }
        throw new IllegalStateException("Deadlock did not report an active ranked season");
    }

    JsonNode matchHistory(String playerId) {
        long accountId = ProviderJson.deadlockAccountId(playerId);
        URI uri = deadlockBase.resolve("/v1/players/" + accountId + "/match-history");
        return ProviderJson.array(get(uri), "Deadlock match history");
    }

    JsonNode rankedMatch(String matchId) {
        return get(deadlockBase.resolve("/v1/matches/metadata?match_mode=ranked&game_mode=normal&limit=1&match_ids="
                + matchId + "&extra_player_columns=player_rank_initial_display_rank"));
    }

    private List<String> collectDeadlock(String playerId, int limit) {
        List<JsonNode> matches = new ArrayList<>();
        matchHistory(playerId).forEach(matches::add);
        return matches.stream()
                .sorted(Comparator.comparingLong((JsonNode match) ->
                        ProviderJson.nonnegative(match.path("start_time"), "start_time")).reversed())
                .limit(limit)
                .map(JsonNode::toString)
                .toList();
    }

    private JsonNode get(URI uri) {
        var request = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).header("Accept", "application/json");
        if (deadlockApiKey != null && !deadlockApiKey.isBlank()) {
            request.header("X-API-KEY", deadlockApiKey);
        }
        HttpResponse<String> response;
        try {
            response = CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DEADLOCK request was interrupted");
        } catch (IOException exception) {
            throw new IllegalStateException("DEADLOCK request failed (" + exception.getClass().getSimpleName() + ")");
        }

        int status = response.statusCode();
        if (status == 200) {
            return ProviderJson.parse(response.body());
        }
        if (status == 429) {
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
        throw new IllegalStateException("DEADLOCK returned HTTP " + status);
    }
}
