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

    public CollectMatchesHandler() {
        this(URI.create("https://api.deadlock-api.com"), System.getenv("DEADLOCK_API_KEY"));
    }

    CollectMatchesHandler(URI deadlockBase, String deadlockApiKey) {
        this.deadlockBase = deadlockBase;
        this.deadlockApiKey = deadlockApiKey;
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
        return new RawMatchHistory(player, collectDeadlock(player.playerId(), request.limit()));
    }


    private List<String> collectDeadlock(String playerId, int limit) {
        long accountId = ProviderJson.deadlockAccountId(playerId);
        URI uri = deadlockBase.resolve("/v1/players/" + accountId + "/match-history");
        JsonNode history = get(uri);
        List<JsonNode> matches = new ArrayList<>();
        ProviderJson.array(history, "Deadlock match history").forEach(matches::add);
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
