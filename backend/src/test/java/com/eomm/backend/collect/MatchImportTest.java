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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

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
