package com.eomm.backend.analyze;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnalysisApiHandlerTest {
    private static final JsonMapper JSON = new JsonMapper();
    private final AnalysisApiHandler handler = new AnalysisApiHandler();

    @Test
    void routesStreakOutcomesAndReturnsProxyResponse() throws IOException {
        JsonNode response = invoke("POST", "streak-outcomes", """
                {"player":{"game":"DEADLOCK","playerId":"42"},"matches":[
                  {"id":"1","startedAtEpochSeconds":1,"queueId":"ranked","outcome":"LOSS"},
                  {"id":"2","startedAtEpochSeconds":2,"queueId":"ranked","outcome":"LOSS"},
                  {"id":"3","startedAtEpochSeconds":3,"queueId":"ranked","outcome":"WIN"}
                ]}
                """, false);

        assertEquals(200, response.path("statusCode").intValue());
        assertEquals("application/json", response.path("headers").path("content-type").textValue());
        assertEquals(1.0, body(response).path("winRate").doubleValue());
    }

    @Test
    void routesBase64ReturnTimingAndPriorRosterRecords() throws IOException {
        String timing = """
                {"matches":[{"id":"1","startedAtEpochSeconds":10,"endedAtEpochSeconds":20,"outcome":"WIN"}],
                 "coverage":[{"startedAtEpochSeconds":0,"endedAtEpochSeconds":28820}]}
                """;
        String encoded = Base64.getEncoder().encodeToString(timing.getBytes(StandardCharsets.UTF_8));
        assertEquals(200, invoke("POST", "return-timing", encoded, true).path("statusCode").intValue());

        JsonNode luck = invoke("POST", "teammate-luck", """
                {"lobbies":[{"matchId":"1","queueId":"ranked","teamSize":2,"teammates":[{"wins":3,"games":4}],
                  "opponents":[{"wins":2,"games":4},{"wins":2,"games":4}]}]}
                """, false);
        assertEquals(200, luck.path("statusCode").intValue());
        assertEquals(0.25, body(luck).path("lobbies").get(0).path("winRateGap").doubleValue());
    }

    @Test
    void reportsRequestErrorsAsJson() throws IOException {
        assertEquals(404, invoke("POST", "unknown", "{}", false).path("statusCode").intValue());
        assertEquals(405, invoke("GET", "streak-outcomes", "{}", false).path("statusCode").intValue());
        assertEquals(400, invoke("POST", "streak-outcomes", "{}", false).path("statusCode").intValue());
        assertEquals(400, invoke("POST", "return-timing", "{", false).path("statusCode").intValue());
        assertEquals(400, invoke("POST", "teammate-luck", "%%%", true).path("statusCode").intValue());
    }

    @Test
    void requiresPreviewAuthenticationBeforeReadingBenchmark() throws IOException {
        byte[] event = JSON.writeValueAsBytes(Map.of(
                "version", "2.0", "rawPath", "/preview/benchmark.json",
                "requestContext", Map.of("http", Map.of("method", "GET"))));
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(event), output, null);
        JsonNode response = JSON.readTree(output.toByteArray());
        assertEquals(401, response.path("statusCode").intValue());
        assertEquals("Basic realm=\"EOMMStats preview\"", response.path("headers").path("www-authenticate").asText());
    }

    @Test
    void requiresPreviewAuthenticationBeforeStartingRefresh() throws IOException {
        byte[] event = JSON.writeValueAsBytes(Map.of(
                "version", "2.0", "rawPath", "/preview/sample-refresh", "body", "{}",
                "headers", Map.of("content-type", "application/json"),
                "requestContext", Map.of("http", Map.of("method", "POST"))));
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(event), output, null);
        assertEquals(401, JSON.readTree(output.toByteArray()).path("statusCode").intValue());
    }

    private JsonNode invoke(String method, String type, String body, boolean encoded) throws IOException {
        byte[] event = JSON.writeValueAsBytes(Map.of(
                "version", "2.0", "pathParameters", Map.of("type", type),
                "requestContext", Map.of("http", Map.of("method", method)),
                "body", body, "isBase64Encoded", encoded));
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(event), output, null);
        return JSON.readTree(output.toByteArray());
    }

    private static JsonNode body(JsonNode response) throws JsonProcessingException {
        return JSON.readTree(response.path("body").textValue());
    }
}
