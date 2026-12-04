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
    private final PlayerLookupEndpoint playerLookup;

    public AnalysisApiHandler() {
        this(new PlayerLookupEndpoint());
    }

    AnalysisApiHandler(PlayerLookupEndpoint playerLookup) {
        this.playerLookup = playerLookup;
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
        } catch (PlayerLookupEndpoint.HistoryUnavailableException exception) {
            result = error(502, exception.getMessage());
        }
        JSON.writeValue(output, result);
    }

    private Response route(JsonNode event) throws IOException {
        if (event == null || !"2.0".equals(event.path("version").textValue())) {
            return error(400, "Expected an API Gateway HTTP API v2 event");
        }
        if (!"POST".equals(event.path("requestContext").path("http").path("method").textValue())) {
            return new Response(405, Map.of("content-type", "application/json", "cache-control", "no-store", "allow", "POST"),
                    JSON.writeValueAsString(Map.of("error", "Use POST for analysis requests")));
        }

        return switch (event.path("pathParameters").path("type").asText("")) {
            case "streak-outcomes" -> response(200, streakOutcomes.analyze(readBody(event, MatchHistory.class)));
            case "return-timing" -> response(200, returnTiming.analyze(readBody(event, ReturnTimingEndpoint.Request.class)));
            case "teammate-luck" -> response(200, teammateLuck.analyze(readBody(event, TeammateLuckEndpoint.Request.class)));
            case "player-lookup" -> response(200, playerLookup.lookup(readBody(event, PlayerLookupEndpoint.Request.class)));
            default -> error(404, "Unknown analysis type");
        };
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

    private record Response(int statusCode, Map<String, String> headers, String body) {}
}
