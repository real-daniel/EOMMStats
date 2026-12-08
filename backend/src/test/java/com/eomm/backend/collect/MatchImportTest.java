package com.eomm.backend.collect;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.normalize.NormalizeMatchesHandler;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class MatchImportTest {
    private static final PlayerReference DEADLOCK = new PlayerReference(Game.DEADLOCK, "42", null);

    private final List<HttpRequest> requests = new CopyOnWriteArrayList<>();
    private final NormalizeMatchesHandler normalize = new NormalizeMatchesHandler();
    private HttpServer server;
    private URI base;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void collectsNewestDeadlockRecordsFromDocumentedRateLimitFallback() {
        String older = deadlock(1, 100, 1);
        String newer = deadlock(2, 200, 2);
        serve("/v1/players/42/match-history", exchange -> reply(exchange, 429, "[" + older + "," + newer + "]"));

        RawMatchHistory raw = collector().handleRequest(new CollectMatchesHandler.Request(DEADLOCK, 1), null);

        assertEquals(List.of(new HttpRequest("/v1/players/42/match-history", null, "test-deadlock-key")), requests);
        assertEquals(List.of(new Match("2", 200, "2:1", Outcome.LOSS)), normalize.handleRequest(raw, null).matches());
    }

    @Test
    void returnsEveryObservedMatchInTheActiveSeasonAcrossItsIntervals() {
        serve("/v1/assets/ranked-seasons", exchange -> reply(exchange, 200, """
                [
                  {"name":"Old","ranked_type":"normal","intervals":[{"start_timestamp":1,"end_timestamp":100}]},
                  {"name":"Current","ranked_type":"normal","intervals":[
                    {"start_timestamp":100,"end_timestamp":200},{"start_timestamp":200,"end_timestamp":400}]},
                  {"name":"Future","ranked_type":"normal","intervals":[{"start_timestamp":400,"end_timestamp":500}]}
                ]
                """));
        String rows = IntStream.range(0, 52).mapToObj(index -> deadlock(index + 1, index * 5L + 95, 1))
                .collect(Collectors.joining(",", "[", "]"));
        serve("/v1/players/42/match-history", exchange -> reply(exchange, 200, rows));
        var collector = new CollectMatchesHandler(base, null, Clock.fixed(Instant.ofEpochSecond(300), ZoneOffset.UTC));

        var result = collector.collectSeason(DEADLOCK);
        var history = normalize.handleRequest(result.history(), null);
        assertEquals(new CollectMatchesHandler.Season("Current", 100, 400), result.season());
        assertEquals(41, history.matches().size());
        assertEquals(100L, history.matches().getFirst().startedAtEpochSeconds());
        assertEquals(300L, history.matches().getLast().startedAtEpochSeconds());
        assertEquals(2, requests.size());
    }

    @Test
    void inspectsOnlyTheSelectedRankedLobbyUsingPreviouslyCompletedGames() {
        String players = IntStream.rangeClosed(42, 53).mapToObj(account -> """
                {"account_id":%d,"team":"%s","player_rank_initial_display_rank":51}
                """.formatted(account, account < 48 ? "Team0" : "Team1"))
                .collect(Collectors.joining(",", "[", "]"));
        serve("/v1/matches/metadata", exchange -> reply(exchange, 200, """
                [{"match_id":99,"start_time":"2026-12-01 00:00:00","duration_s":1000,
                  "game_mode":"Normal","match_mode":"Ranked","winning_team":"Team0","players":%s}]
                """.formatted(players)));
        long start = Instant.parse("2026-12-01T00:00:00Z").getEpochSecond();
        serve("/v1/players/", exchange -> {
            int account = Integer.parseInt(exchange.getRequestURI().getPath().split("/")[3]);
            reply(exchange, 200, """
                    [
                      {"account_id":%d,"match_id":10,"start_time":%d,"match_duration_s":100,
                       "game_mode":1,"match_mode":4,"player_match_outcome":%d},
                      {"account_id":%d,"match_id":11,"start_time":%d,"match_duration_s":100,
                       "game_mode":1,"match_mode":4,"player_match_outcome":2}
                    ]
                    """.formatted(account, start - 200, account < 48 ? 1 : 2, account, start - 50));
        });
        var details = new PlayerMatchDetails(collector());
        var report = details.inspect("42", "99");
        assertEquals(5, report.allies().rankedPlayers());
        assertEquals(6, report.opponents().rankedPlayers());
        assertEquals(11, report.playersWithHistory());
        assertEquals(1.0 / 11, report.teammateLuck().winRateGap(), 0.000001);
        assertEquals(12, requests.size());
        assertThrows(IllegalArgumentException.class, () -> details.inspect("1", "99"));
        assertEquals(13, requests.size());
    }

    @Test
    void rejectsMalformedCollectionInputsBeforeCallingProvider() {
        var collector = collector();
        var invalidPlayer = new PlayerReference(Game.DEADLOCK, "4294967296", null);

        assertThrows(IllegalArgumentException.class,
                () -> collector.handleRequest(new CollectMatchesHandler.Request(invalidPlayer, 1), null));
        assertThrows(IllegalArgumentException.class,
                () -> collector.handleRequest(new CollectMatchesHandler.Request(DEADLOCK, 0), null));
        assertTrue(requests.isEmpty());
    }

    @Test
    void deduplicatesIdenticalMatchesAndKeepsUnscoredDeadlockOutcomesSeparate() {
        String later = deadlock(7, 250, 3);
        var raw = new RawMatchHistory(DEADLOCK, List.of(later, deadlock(3, 220, 1), later));

        assertEquals(List.of(
                new Match("3", 220, "2:1", Outcome.WIN),
                new Match("7", 250, "2:1", Outcome.OTHER)), normalize.handleRequest(raw, null).matches());
    }

    @Test
    void rejectsConflictingDuplicatesAndRecordsForAnotherPlayer() {
        var conflict = new RawMatchHistory(DEADLOCK, List.of(deadlock(1, 100, 1), deadlock(1, 100, 2)));
        var wrongPlayer = new PlayerReference(Game.DEADLOCK, "43", null);
        var mismatch = new RawMatchHistory(wrongPlayer, List.of(deadlock(1, 100, 1)));

        assertThrows(IllegalArgumentException.class, () -> normalize.handleRequest(conflict, null));
        assertThrows(IllegalArgumentException.class, () -> normalize.handleRequest(mismatch, null));
    }

    private CollectMatchesHandler collector() {
        return new CollectMatchesHandler(base, "test-deadlock-key");
    }

    private void serve(String path, HttpHandler handler) {
        server.createContext(path, exchange -> {
            try (exchange) {
                requests.add(new HttpRequest(exchange.getRequestURI().getPath(), exchange.getRequestURI().getQuery(),
                        exchange.getRequestHeaders().getFirst("X-API-KEY")));
                handler.handle(exchange);
            }
        });
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String deadlock(long id, long timestamp, int outcome) {
        return """
                {"account_id":42,"match_id":%d,"start_time":%d,"game_mode":2,"match_mode":1,"player_match_outcome":%d}
                """.formatted(id, timestamp, outcome);
    }

    private record HttpRequest(String path, String query, String deadlockKey) {}
}
