package com.eomm.backend.analyze;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.eomm.backend.model.MatchHistory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/** API Gateway HTTP API payload 2.0 adapter for POST /analyses/{type}. */
public final class AnalysisApiHandler implements RequestStreamHandler {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();
    private static final Map<String, String> JSON_HEADERS = Map.of(
            "content-type", "application/json", "cache-control", "no-store");

    private final StreakOutcomesEndpoint streakOutcomes = new StreakOutcomesEndpoint();
    private final ReturnTimingEndpoint returnTiming = new ReturnTimingEndpoint();
    private final TeammateLuckEndpoint teammateLuck = new TeammateLuckEndpoint();
    private final LobbyDifficultyEndpoint lobbyDifficulty = new LobbyDifficultyEndpoint();
    private final StreakBaselineEndpoint streakBaseline = new StreakBaselineEndpoint();
    private final MatchShapeEndpoint matchShape = new MatchShapeEndpoint();
    private final PatchComparisonEndpoint patchComparison = new PatchComparisonEndpoint();
    private final SessionMatchmakingEndpoint sessionMatchmaking = new SessionMatchmakingEndpoint();
    private final LobbyPatternsEndpoint lobbyPatterns = new LobbyPatternsEndpoint();
    private final PlayerLookupEndpoint playerLookup;
    private final PlayerLookupPreview preview;

    public AnalysisApiHandler() {
        this(new PlayerLookupEndpoint());
    }

    AnalysisApiHandler(PlayerLookupEndpoint playerLookup) {
        this(playerLookup, System.getenv("LOOKUP_PREVIEW_AUTH_SHA256"));
    }

    AnalysisApiHandler(PlayerLookupEndpoint playerLookup, String previewAuthDigest) {
        this.playerLookup = playerLookup;
        this.preview = new PlayerLookupPreview(previewAuthDigest);
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        Response result;
        try {
            result = route(JSON.readTree(input));
        } catch (JsonProcessingException exception) {
            result = error(400, "Invalid analysis request JSON");
        } catch (IllegalArgumentException exception) {
            result = error(400, exception.getMessage());
        } catch (PlayerLookupEndpoint.HistoryUnavailableException | SteamProfileResolver.UnavailableException exception) {
            result = error(502, exception.getMessage());
        }
        JSON.writeValue(output, result);
    }

    private Response route(JsonNode event) throws IOException {
        if (event == null || !"2.0".equals(event.path("version").textValue())) {
            return error(400, "Expected an API Gateway HTTP API v2 event");
        }
        String method = event.path("requestContext").path("http").path("method").asText("");
        String path = event.path("rawPath").asText("");
        if (path.startsWith("/preview/")) {
            String authorization = event.path("headers").path("authorization").asText("");
            if (!preview.authorizes(authorization)) {
                return new Response(401, Map.of("content-type", "text/plain; charset=utf-8",
                        "cache-control", "no-store", "www-authenticate", "Basic realm=\"EOMMStats preview\""),
                        "Preview sign-in required");
            }
            if ("POST".equals(method) && "/preview/player-lookup".equals(path)) {
                String contentType = event.path("headers").path("content-type").asText("");
                if (!"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim())) {
                    return error(415, "Send a JSON request body");
                }
                if (event.path("body").asText("").length() > 4096) {
                    return error(413, "Lookup request is too large");
                }
                return lookup(event);
            }
            if ("/preview/sample-refresh".equals(path)) {
                if ("GET".equals(method)) {
                    return SampleRefresh.request(null);
                }
                String contentType = event.path("headers").path("content-type").asText("");
                if ("POST".equals(method) && "application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim())) {
                    if (event.path("body").asText("").length() > 4096) {
                        return error(413, "Refresh request is too large");
                    }
                    SampleRefresh.Settings settings = readBody(event, SampleRefresh.Settings.class);
                    if (settings == null) {
                        return error(400, "Send a JSON object with the sample settings");
                    }
                    return SampleRefresh.request(settings);
                }
                return error(415, "Send a JSON request body");
            }
            if ("GET".equals(method) && "/preview/archive-analysis.json".equals(path)) {
                return ArchivePreview.query(event.path("queryStringParameters"));
            }
            return "GET".equals(method) ? preview.serve(path, event.path("queryStringParameters"))
                    : error(404, "Page not found");
        }
        if (!"POST".equals(method)) {
            return new Response(405, Map.of("content-type", "application/json", "cache-control", "no-store", "allow", "POST"),
                    JSON.writeValueAsString(Map.of("error", "Use POST for analysis requests")));
        }

        return switch (event.path("pathParameters").path("type").asText("")) {
            case "streak-outcomes" -> response(200, streakOutcomes.analyze(readBody(event, MatchHistory.class)));
            case "return-timing" -> response(200, returnTiming.analyze(readBody(event, ReturnTimingEndpoint.Request.class)));
            case "teammate-luck" -> response(200, teammateLuck.analyze(readBody(event, TeammateLuckEndpoint.Request.class)));
            case "lobby-difficulty" -> response(200, lobbyDifficulty.analyze(readBody(event, LobbyDifficultyEndpoint.Request.class)));
            case "streak-baseline" -> response(200, streakBaseline.analyze(readBody(event, StreakBaselineEndpoint.Request.class)));
            case "match-shape" -> response(200, matchShape.analyze(readBody(event, MatchShapeEndpoint.Request.class)));
            case "patch-comparison" -> response(200, patchComparison.analyze(readBody(event, PatchComparisonEndpoint.Request.class)));
            case "session-matchmaking" -> response(200, sessionMatchmaking.analyze(readBody(event, SessionMatchmakingEndpoint.Request.class)));
            case "lobby-patterns" -> response(200, lobbyPatterns.analyze(readBody(event, LobbyPatternsEndpoint.Request.class)));
            case "player-lookup" -> lookup(event);
            default -> error(404, "Unknown analysis type");
        };
    }

    private Response lookup(JsonNode event) throws IOException {
        var request = readBody(event, PlayerLookupEndpoint.Request.class);
        return response(200, request != null && request.matchId() != null
                ? playerLookup.inspect(request) : playerLookup.lookup(request));
    }

    private static <T> T readBody(JsonNode event, Class<T> type) throws IOException {
        String body = event.path("body").textValue();
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("A JSON request body is required");
        }
        byte[] bytes;
        if (event.path("isBase64Encoded").booleanValue()) {
            try {
                bytes = Base64.getDecoder().decode(body);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("Invalid base64 request body");
            }
        } else {
            bytes = body.getBytes(StandardCharsets.UTF_8);
        }
        return JSON.readValue(bytes, type);
    }

    private static Response error(int statusCode, String message) throws JsonProcessingException {
        return response(statusCode, Map.of("error", message));
    }

    private static Response response(int statusCode, Object body) throws JsonProcessingException {
        return new Response(statusCode, JSON_HEADERS, JSON.writeValueAsString(body));
    }

    record Response(int statusCode, Map<String, String> headers, String body) {}
}
