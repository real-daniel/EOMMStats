package com.eomm.backend.analyze;

import com.eomm.backend.collect.CollectMatchesHandler.Season;
import com.eomm.backend.collect.CollectMatchesHandler.SeasonHistory;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerLookupEndpointTest {
    private static final JsonMapper JSON = new JsonMapper();

    @ParameterizedTest
    @ValueSource(strings = {"42", " 00042 ", "76561197960265770", "[U:1:42]",
            "https://steamcommunity.com/profiles/76561197960265770/?l=english"})
    void resolvesSteamIdsAndRunsExistingAnalysis(String steamId) {
        var endpoint = new PlayerLookupEndpoint(request -> {
            assertEquals("42", request.playerId());
            return seasonHistory(request, List.of(row(3, 1), row(2, 2), row(1, 2)));
        });

        var result = endpoint.lookup(new PlayerLookupEndpoint.Request(steamId));

        assertEquals(3, result.history().matches().size());
        assertEquals(1.0, result.streakOutcomes().winRate());
        assertEquals(List.of("3"), result.streakOutcomes().queues().getFirst().afterTwoLosses().matchIds());
    }

    @Test
    void returnsEmptyHistoryAndAnUndefinedWinRateWhenNoDataIsAvailable() {
        var endpoint = new PlayerLookupEndpoint(request -> seasonHistory(request, List.of()));

        var result = endpoint.lookup(new PlayerLookupEndpoint.Request("42"));

        assertTrue(result.history().matches().isEmpty());
        assertNull(result.streakOutcomes().winRate());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "4294967296", "[g:1:42]", "76561197960265728",
            "https://steamcommunity.com.evil.example/id/example", "https://steamcommunity.com/id/../example"})
    void rejectsUnsupportedIdsBeforeContactingTheProvider(String steamId) {
        var endpoint = new PlayerLookupEndpoint(
                request -> { throw new AssertionError("Unexpected provider request"); },
                name -> { throw new AssertionError("Unexpected Steam request"); });
        assertThrows(IllegalArgumentException.class, () -> endpoint.lookup(new PlayerLookupEndpoint.Request(steamId)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Sample-Player_1", "https://steamcommunity.com/id/Sample-Player_1/",
            "steamcommunity.com/id/Sample-Player_1?l=english"})
    void resolvesCustomNamesAndUrls(String input) {
        var endpoint = new PlayerLookupEndpoint(request -> seasonHistory(request, List.of()), name -> {
            assertEquals("Sample-Player_1", name);
            return "76561197960265770";
        });

        var result = endpoint.lookup(new PlayerLookupEndpoint.Request(input));

        assertEquals("42", result.history().player().playerId());
    }

    @Test
    void readsTheProfileIdAndDistinguishesMissingProfilesFromUnavailableSteam() {
        assertEquals("76561197960265770", SteamProfileResolver.readProfile(
                "<profile><steamID64>76561197960265770</steamID64></profile>"));
        assertThrows(IllegalArgumentException.class, () -> SteamProfileResolver.readProfile(
                "<response><error><![CDATA[The specified profile could not be found.]]></error></response>"));
        assertThrows(SteamProfileResolver.UnavailableException.class, () -> SteamProfileResolver.readProfile(
                "<profile><summary><![CDATA[<steamID64>76561197960265770</steamID64>]]></summary></profile>"));
    }

    @Test
    void servesLookupThroughTheExistingApiRoute() throws IOException {
        String withDisplay = ((ObjectNode) JSON.readTree(row(1, 1))).put("hero_id", 1).put("ranked_display_badge", 83).toString();
        String invalidDisplay = ((ObjectNode) JSON.readTree(row(2, 2))).put("hero_id", 256).put("ranked_display_badge", -1).toString();
        var handler = new AnalysisApiHandler(new PlayerLookupEndpoint(request ->
                seasonHistory(request, List.of(withDisplay, invalidDisplay))));

        JsonNode response = invoke(handler, "42");

        assertEquals(200, response.path("statusCode").intValue());
        JsonNode body = JSON.readTree(response.path("body").asText());
        assertEquals("1", body.path("history").path("matches").get(0).path("id").asText());
        assertEquals(1, body.path("matchDisplay").path("1").path("heroId").asInt());
        assertEquals(83, body.path("matchDisplay").path("1").path("badge").asInt());
        assertTrue(body.path("matchDisplay").path("2").isMissingNode());
    }

    @Test
    void separatesInvalidInputFromProviderErrorsWithoutExposingProviderDetails() throws IOException {
        var handler = new AnalysisApiHandler(new PlayerLookupEndpoint(request ->
                { throw new IllegalStateException("Sensitive upstream detail"); }));

        assertEquals(400, invoke(handler, "invalid!").path("statusCode").intValue());
        JsonNode response = invoke(handler, "42");

        assertEquals(502, response.path("statusCode").intValue());
        assertEquals("Deadlock match history is unavailable. Try again in a moment.",
                JSON.readTree(response.path("body").asText()).path("error").asText());
    }

    private static SeasonHistory seasonHistory(PlayerReference player, List<String> matches) {
        return new SeasonHistory(new Season("Test season", 1, 70_000), new RawMatchHistory(player, matches));
    }

    private static String row(int id, int outcome) {
        return """
                {"account_id":42,"match_id":%d,"start_time":%d,"game_mode":1,"match_mode":4,"player_match_outcome":%d}
                """.formatted(id, id * 100, outcome);
    }

    private static JsonNode invoke(AnalysisApiHandler handler, String id) throws IOException {
        byte[] event = JSON.writeValueAsBytes(Map.of(
                "version", "2.0", "pathParameters", Map.of("type", "player-lookup"),
                "requestContext", Map.of("http", Map.of("method", "POST")),
                "body", JSON.writeValueAsString(Map.of("steamId", id))));
        var output = new ByteArrayOutputStream();
        handler.handleRequest(new ByteArrayInputStream(event), output, null);
        return JSON.readTree(output.toByteArray());
    }
}
