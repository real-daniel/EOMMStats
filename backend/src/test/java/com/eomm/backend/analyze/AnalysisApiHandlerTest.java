package com.eomm.backend.analyze;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void acceptsOptionalReturnHorizonAndTeammateCohorts() throws IOException {
        JsonNode shorter = invoke("POST", "return-timing", """
                {"matches":[{"id":"1","startedAtEpochSeconds":10,"endedAtEpochSeconds":20,"outcome":"WIN"}],
                 "coverage":[{"startedAtEpochSeconds":0,"endedAtEpochSeconds":1820}],"followUpMinutes":30}
                """, false);
        assertEquals(200, shorter.path("statusCode").intValue());
        assertEquals(1800, body(shorter).path("followUpSeconds").longValue());
        assertEquals(1, body(shorter).path("afterWin").path("eligibleMatches").intValue());

        JsonNode smoothed = invoke("POST", "teammate-luck", """
                {"priorGames":2,"lobbies":[{"matchId":"1","queueId":"1:4","teamSize":2,"afterTwoLosses":true,
                   "teammates":[{"wins":1,"games":1}],"opponents":[{"wins":1,"games":2},{"wins":1,"games":2}]}]}
                """, false);
        assertEquals(200, smoothed.path("statusCode").intValue());
        assertEquals(2.0 / 3, body(smoothed).path("lobbies").get(0).path("teammateMeanWinRate").doubleValue());
        assertEquals(1, body(smoothed).path("cohortComparisons").size());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("matchmakingRequests")
    void routesMatchmakingAnalysesThroughTheApi(String route, String fixture) throws IOException {
        JsonNode response = invoke("POST", route, fixture, false);
        assertEquals(200, response.path("statusCode").intValue(), response.path("body").asText());
        assertEquals("application/json", response.path("headers").path("content-type").asText());
        assertTrue(body(response).isObject());
        assertEquals(400, invoke("POST", route, "{}", false).path("statusCode").intValue());
    }

    private static Stream<Arguments> matchmakingRequests() {
        return Stream.of(
                Arguments.of("lobby-difficulty", """
                        {"players":[{"playerId":"42","matches":[
                          {"id":"1","startedAtEpochSeconds":3600,"patch":"p1","outcome":"WIN",
                           "playerRank":20,"teammateRanks":[20,20,20,20,20],"opponentRanks":[20,20,20,20,20,20]}]}]}
                        """),
                Arguments.of("streak-baseline", """
                        {"histories":[{"player":{"game":"DEADLOCK","playerId":"42"},
                          "matches":[{"id":"1","startedAtEpochSeconds":3600,"queueId":"1:4","outcome":"WIN"}]}]}
                        """),
                Arguments.of("match-shape", """
                        {"thresholds":{"stompFromSeconds":600,"stompToSeconds":900,"stompLeadShare":0.2,
                          "comebackAtSeconds":600,"comebackLeadShare":0.15,"earlyExitCutoffSeconds":300},
                         "matches":[{"matchId":"1","queueId":"1:4","durationSeconds":1500,"winner":"TEAM0",
                          "checkpoints":[{"elapsedSeconds":600,"team0Score":70,"team1Score":30},
                                         {"elapsedSeconds":900,"team0Score":75,"team1Score":25}],
                          "expectedTeamSize":1,"team0AbandonSeconds":[0],"team1AbandonSeconds":[120]}]}
                        """),
                Arguments.of("patch-comparison", """
                        {"patchAtEpochSeconds":1000000,"windowSeconds":604800,
                         "matches":[{"id":"1","queueId":"1:4","startedAtEpochSeconds":1000000,
                           "lobbyRankSpread":20,"favoriteWinProbability":0.55,"returnEligible":12,"returned":5}]}
                        """),
                Arguments.of("session-matchmaking", """
                        {"observationStartEpochSeconds":0,"histories":[{"playerId":"42",
                          "matches":[{"matchId":"1","startedAtEpochSeconds":90000,"queueId":"1:4","outcome":"WIN",
                                      "expectedWinProbability":0.55}]}]}
                        """),
                Arguments.of("lobby-patterns", """
                        {"players":[{"playerId":"42","matches":[{"matchId":"1","queueId":"1:4",
                          "startedAtEpochSeconds":3600,"outcome":"WIN","expectedOpponentCount":6,
                          "opponentAccountIds":["1","2","3","4","5","6"],"ownPartySize":1,
                          "largestOpponentPartySize":2}]}]}
                        """));
    }

    @Test
    void requiresPreviewAuthenticationBeforeReadingBenchmark() throws IOException {
        for (String path : new String[]{"/preview/benchmark.json", "/preview/archive-analysis.json"}) {
            byte[] event = JSON.writeValueAsBytes(Map.of(
                    "version", "2.0", "rawPath", path,
                    "requestContext", Map.of("http", Map.of("method", "GET"))));
            var output = new ByteArrayOutputStream();
            handler.handleRequest(new ByteArrayInputStream(event), output, null);
            JsonNode response = JSON.readTree(output.toByteArray());
            assertEquals(401, response.path("statusCode").intValue());
            assertEquals("Basic realm=\"EOMMStats preview\"", response.path("headers").path("www-authenticate").asText());
        }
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
