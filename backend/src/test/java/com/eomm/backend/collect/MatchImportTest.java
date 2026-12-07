package com.eomm.backend.collect;

import com.eomm.backend.analyze.LobbyDifficultyEndpoint;
import com.eomm.backend.analyze.LobbyPatternsEndpoint;
import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.eomm.backend.analyze.PatchComparisonEndpoint;
import com.eomm.backend.analyze.ReturnTimingEndpoint;
import com.eomm.backend.analyze.SessionMatchmakingEndpoint;
import com.eomm.backend.analyze.StreakBaselineEndpoint;
import com.eomm.backend.analyze.TeammateLuckEndpoint;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.model.RawMatchHistory;
import com.eomm.backend.normalize.NormalizeMatchesHandler;
import com.fasterxml.jackson.databind.json.JsonMapper;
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

import static org.junit.jupiter.api.Assertions.*;

class MatchImportTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final long WINDOW_START = 1_700_000_000L;
    private static final long WEEK = 604_800L;
    private static final PlayerReference DEADLOCK = new PlayerReference(Game.DEADLOCK, "42", null);
    private static final PlayerReference LEAGUE = new PlayerReference(Game.LEAGUE_OF_LEGENDS, "player-uuid", "NA1");
    private static final String RIOT_IDS = "/lol/match/v5/matches/by-puuid/player-uuid/ids";

    private final List<HttpRequest> requests = new CopyOnWriteArrayList<>();
    private final List<String> regions = new CopyOnWriteArrayList<>();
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

        RawMatchHistory raw = collector("test-riot-key").handleRequest(new CollectMatchesHandler.Request(DEADLOCK, 1), null);

        assertEquals(List.of(new HttpRequest("/v1/players/42/match-history", null, null, "test-deadlock-key")), requests);
        assertEquals(List.of(new Match("2", 200, "2:1", Outcome.LOSS)), normalize.handleRequest(raw, null).matches());
    }

    @Test
    void collectsRiotMatchDetailsAndNormalizesTheRequestedParticipant() {
        serve(RIOT_IDS, exchange -> reply(exchange, 200, "[\"NA1_2\",\"NA1_1\"]"));
        serve("/lol/match/v5/matches/NA1_2", exchange -> reply(exchange, 200, riot("NA1_2", 1_700_000_200_999L, false, true)));
        serve("/lol/match/v5/matches/NA1_1", exchange -> reply(exchange, 200, riot("NA1_1", 1_700_000_100_999L, true, false)));

        RawMatchHistory raw = collector("test-riot-key").handleRequest(new CollectMatchesHandler.Request(LEAGUE, 2), null);

        assertEquals(List.of("americas"), regions);
        assertEquals(List.of(
                new HttpRequest(RIOT_IDS, "start=0&count=2", "test-riot-key", null),
                new HttpRequest("/lol/match/v5/matches/NA1_2", null, "test-riot-key", null),
                new HttpRequest("/lol/match/v5/matches/NA1_1", null, "test-riot-key", null)), requests);
        assertEquals(List.of(
                new Match("NA1_1", 1_700_000_100L, "420", Outcome.WIN),
                new Match("NA1_2", 1_700_000_200L, "420", Outcome.OTHER)), normalize.handleRequest(raw, null).matches());
    }

    @Test
    void collectsSharedRankedRostersAndTimelinesForTheExistingAnalysisModels() {
        String idList = "[\"NA1_4\",\"NA1_3\",\"NA1_2\",\"NA1_1\"]";
        serve(RIOT_IDS, exchange -> reply(exchange, 200, idList));
        serve("/lol/match/v5/matches/by-puuid/z-uuid/ids", exchange -> reply(exchange, 200, idList));
        serveRanked("NA1_1", WINDOW_START + 100, false, false);
        serveRanked("NA1_2", WINDOW_START + 1_450, false, false);
        serveRanked("NA1_3", WINDOW_START + WEEK + 100, true, false);
        serveRanked("NA1_4", WINDOW_START + WEEK + 3_000, false, true);
        serve("/lol/match/v5/matches/NA1_1/timeline", exchange -> reply(exchange, 200, timeline("NA1_1")));
        serve("/lol/match/v5/matches/NA1_2/timeline", exchange -> reply(exchange, 404, "{}"));
        serve("/lol/match/v5/matches/NA1_3/timeline", exchange -> reply(exchange, 200, timeline("NA1_3")));

        var collector = new LeagueRankedCollector(collector("test-riot-key"));
        var result = collector.collect(new LeagueRankedCollector.Request("na1", 420, WINDOW_START,
                WINDOW_START + 2 * WEEK, List.of("z-uuid", "player-uuid"), 4, 3, WINDOW_START + WEEK, WEEK));

        assertEquals(List.of("americas"), regions);
        assertEquals(9, requests.size());
        assertTrue(requests.getFirst().query().contains("queue=420&startTime=" + WINDOW_START));
        assertTrue(requests.getFirst().query().endsWith("&start=0&count=5"));
        assertTrue(requests.stream().allMatch(request -> "test-riot-key".equals(request.riotToken())));
        var sample = result.sample();
        assertEquals(4, sample.matches().size());
        assertEquals(2, sample.availableTimelines());
        assertEquals(WINDOW_START + 1_300, sample.matches().getFirst().endedAtEpochSeconds());
        assertEquals("15.23", sample.matches().getFirst().patch());
        assertEquals("16.1", sample.matches().get(2).patch());
        assertEquals(Outcome.OTHER, sample.seeds().getFirst().history().matches().getLast().outcome());

        var inputs = result.analysisInputs();
        assertEquals(5, inputs.lobbyDifficulty().teamSize());
        assertEquals(0, new LobbyDifficultyEndpoint().analyze(inputs.lobbyDifficulty()).comparableStrata());
        var luck = new TeammateLuckEndpoint().analyze(inputs.teammateLuck());
        assertEquals(2, luck.queues().getFirst().comparableMatches());
        assertEquals(1, luck.cohortComparisons().getFirst().afterTwoLosses().comparableMatches());
        assertEquals(6, new StreakBaselineEndpoint().analyze(inputs.streakBaseline()).queues().getFirst().scoredMatches());
        assertEquals(1, new ReturnTimingEndpoint().analyze(inputs.returnTiming().getFirst().horizons().getFirst())
                .afterLoss().returnedMatches());
        var shape = new MatchShapeEndpoint().analyze(inputs.matchShape()).overall();
        assertEquals(1, shape.stomps().stompMatches());
        assertEquals(1, shape.comebacks().comebackMatches());
        assertEquals(0, shape.earlyExits().eligibleMatches());
        assertNotNull(new PatchComparisonEndpoint().analyze(inputs.patchComparison()).queues().getFirst().returnRate().change());
        var session = new SessionMatchmakingEndpoint().analyze(inputs.sessionMatchmaking()).queues().getFirst();
        assertEquals(0, session.firstAfterLongBreak().forecastObservations());
        var patterns = new LobbyPatternsEndpoint().analyze(inputs.lobbyPatterns()).overall();
        assertTrue(patterns.repeatOpponents().assignmentsWithRepeat() > 0);
        assertEquals(0, patterns.parties().knownPartyAssignments());
        assertTrue(JSON.valueToTree(result).path("analysisInputs").path("matchShape").path("matches").isArray());
        var dashboard = JSON.valueToTree(LeagueDashboardReport.from(result));
        assertEquals(1, dashboard.at("/sample/remakes").asInt());
        assertEquals(1, dashboard.at("/results/afterTwoLosses/wins").asInt());
        assertEquals(0, dashboard.at("/sample/rankedRosterObservations").asInt());
        assertFalse(dashboard.toString().contains("player-uuid"));
        assertFalse(dashboard.toString().contains("NA1_3"));
    }

    @Test
    void usesOnlyFreshOfficialSnapshotsOfTheSameQueueTakenBeforeTheMatch() {
        serve("/lol/league/v4/entries/by-puuid/player-uuid", exchange -> reply(exchange, 200, """
                [{"puuid":"player-uuid","queueType":"RANKED_SOLO_5x5","tier":"GOLD","rank":"I"},
                 {"puuid":"player-uuid","queueType":"RANKED_FLEX_SR","tier":"DIAMOND","rank":"II"}]
                """));
        var transport = collector("test-riot-key");
        var archive = new LeagueRankSnapshots();
        var clock = Clock.fixed(Instant.ofEpochSecond(WINDOW_START), ZoneOffset.UTC);
        archive.add(LeagueRankSnapshots.capture(new LeagueRankSnapshots.Request("NA1", 420, List.of("player-uuid")),
                transport, clock));
        assertEquals(List.of("na1"), regions);
        assertEquals("test-riot-key", requests.getFirst().riotToken());
        assertNull(archive.rankBefore("NA1", 420, "player-uuid", WINDOW_START));
        assertEquals(16, archive.rankBefore("NA1", 420, "player-uuid", WINDOW_START + 1));
        assertNull(archive.rankBefore("NA1", 440, "player-uuid", WINDOW_START + 1));
        assertNull(archive.rankBefore("EUW1", 420, "player-uuid", WINDOW_START + 1));
        assertNull(archive.rankBefore("NA1", 420, "player-uuid", WINDOW_START + 86_401));
        archive.add(new LeagueRankSnapshots.Batch("NA1", 420, List.of(
                new LeagueRankSnapshots.Observation("player-uuid", WINDOW_START + 500, null, null))));
        assertEquals(16, archive.rankBefore("NA1", 420, "player-uuid", WINDOW_START + 500));
        assertNull(archive.rankBefore("NA1", 420, "player-uuid", WINDOW_START + 501));
    }

    @Test
    void joinsRankSnapshotsIntoLeagueLobbyAndDashboardInputs() {
        serve(RIOT_IDS, exchange -> reply(exchange, 200, "[\"NA1_1\"]"));
        serveRanked("NA1_1", WINDOW_START + 100, true, false);
        var observations = java.util.stream.IntStream.rangeClosed(1, 10).mapToObj(participant ->
                new LeagueRankSnapshots.Observation(rankedAccount(participant), WINDOW_START,
                        participant <= 5 ? "GOLD" : "PLATINUM", "IV")).toList();
        var archive = new LeagueRankSnapshots();
        archive.add(new LeagueRankSnapshots.Batch("NA1", 420, observations));
        archive.add(new LeagueRankSnapshots.Batch("NA1", 420, List.of(
                new LeagueRankSnapshots.Observation("player-uuid", WINDOW_START + 100, "DIAMOND", "I"))));
        var result = new LeagueRankedCollector(collector("test-riot-key")).collect(new LeagueRankedCollector.Request(
                "NA1", 420, WINDOW_START - 200, WINDOW_START + 500, List.of("player-uuid"), 2, 0,
                WINDOW_START + 50, 200L), archive);

        var input = result.analysisInputs().lobbyDifficulty().players().getFirst().matches().getFirst();
        assertEquals(13, input.playerRank());
        assertEquals(List.of(13, 13, 13, 13), input.teammateRanks());
        assertEquals(List.of(17, 17, 17, 17, 17), input.opponentRanks());
        assertEquals(4.0, result.analysisInputs().patchComparison().matches().getFirst().lobbyRankSpread());
        assertEquals(1, LeagueDashboardReport.from(result).sample().rankedRosterObservations());
    }

    @Test
    void pilotUsesLeagueV4SeedsAndExportsTheMatchV5Aggregate() {
        serve("/lol/league/v4/entries/RANKED_SOLO_5x5/GOLD/II", exchange -> reply(exchange, 200, """
                [{"puuid":"player-uuid"},{"puuid":"player-uuid"},{"puuid":"inactive-uuid","inactive":true}]
                """));
        serve(RIOT_IDS, exchange -> reply(exchange, 200, "[\"NA1_1\"]"));
        serveRanked("NA1_1", WINDOW_START + 100, true, false);
        serve("/lol/match/v5/matches/NA1_1/timeline", exchange -> reply(exchange, 404, "{}"));
        var report = LeaguePilotCollector.collect(collector("test-riot-key"), "NA1", 420,
                Instant.ofEpochSecond(WINDOW_START + WEEK + 7_200));
        assertEquals(List.of("na1", "americas"), regions);
        assertEquals("page=1", requests.getFirst().query());
        assertEquals(4, requests.size());
        assertEquals(1, report.sample().distinctPlayers());
        assertEquals(1, report.sample().normalizedMatches());
        assertEquals(0, report.sample().rankedRosterObservations());
        assertFalse(JSON.valueToTree(report).toString().contains("player-uuid"));
    }

    @Test
    void marksCappedSeedCoverageAndKeepsBoundaryMatchesOutOfTheAnalysisInputs() {
        serve(RIOT_IDS, exchange -> reply(exchange, 200, "[\"NA1_3\",\"NA1_2\",\"NA1_1\"]"));
        serveRanked("NA1_2", WINDOW_START + 15_000, false, false);
        serveRanked("NA1_3", WINDOW_START + 20_000, true, false);
        var result = new LeagueRankedCollector(collector("test-riot-key")).collect(new LeagueRankedCollector.Request(
                "NA1", 420, WINDOW_START, WINDOW_START + 50_000, List.of("player-uuid"), 2, 0, null, null));

        var seed = result.sample().seeds().getFirst();
        assertTrue(seed.truncated());
        assertEquals(WINDOW_START + 15_001, seed.observedStartInclusive());
        assertEquals(2, seed.history().matches().size());
        assertEquals(List.of("NA1_3"), result.analysisInputs().streakBaseline().histories().getFirst().matches()
                .stream().map(Match::id).toList());
        assertEquals(seed.observedStartInclusive(), result.analysisInputs().returnTiming().getFirst().horizons()
                .getFirst().coverage().getFirst().startedAtEpochSeconds());
        assertNull(result.analysisInputs().patchComparison());
        assertEquals(3, requests.size());
    }

    @Test
    void stopsRiotCollectionAndHonorsRetryAfterForTheSameHandler() {
        serve(RIOT_IDS, exchange -> reply(exchange, 200, "[\"NA1_1\",\"NA1_2\"]"));
        serve("/lol/match/v5/matches/NA1_1", exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "30");
            reply(exchange, 429, "{}");
        });
        var collector = collector("test-riot-key");
        var request = new CollectMatchesHandler.Request(LEAGUE, 2);

        assertTrue(assertThrows(IllegalStateException.class, () -> collector.handleRequest(request, null))
                .getMessage().contains("HTTP 429"));
        assertTrue(assertThrows(IllegalStateException.class, () -> collector.handleRequest(request, null))
                .getMessage().contains("rate limit is active"));
        assertEquals(2, requests.size());
    }

    @Test
    void rejectsMissingRiotCredentialsAndMalformedCollectionInputsBeforeCallingProviders() {
        var collector = collector(null);
        var invalidPlayer = new PlayerReference(Game.DEADLOCK, "4294967296", null);

        assertThrows(IllegalStateException.class,
                () -> collector.handleRequest(new CollectMatchesHandler.Request(LEAGUE, 1), null));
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
        var wrongPlayer = new PlayerReference(Game.LEAGUE_OF_LEGENDS, "missing-player", "NA1");
        var mismatch = new RawMatchHistory(wrongPlayer, List.of(riot("NA1_1", 1_700_000_000_000L, true, false)));

        assertThrows(IllegalArgumentException.class, () -> normalize.handleRequest(conflict, null));
        assertThrows(IllegalArgumentException.class, () -> normalize.handleRequest(mismatch, null));
    }

    private CollectMatchesHandler collector(String riotKey) {
        return new CollectMatchesHandler(base, region -> {
            regions.add(region);
            return base;
        }, "test-deadlock-key", riotKey);
    }

    private void serve(String path, HttpHandler handler) {
        server.createContext(path, exchange -> {
            try (exchange) {
                requests.add(new HttpRequest(exchange.getRequestURI().getPath(), exchange.getRequestURI().getQuery(),
                        exchange.getRequestHeaders().getFirst("X-Riot-Token"), exchange.getRequestHeaders().getFirst("X-API-KEY")));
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

    private static String riot(String id, long timestamp, boolean win, boolean remake) {
        return """
                {"metadata":{"matchId":"%s"},"info":{"gameStartTimestamp":%d,"queueId":420,"participants":[
                  {"puuid":"another-player","win":false,"gameEndedInEarlySurrender":%b},
                  {"puuid":"player-uuid","win":%b,"gameEndedInEarlySurrender":false}
                ]}}
                """.formatted(id, timestamp, remake, win);
    }

    private void serveRanked(String id, long start, boolean team0Wins, boolean remake) {
        var match = JSON.createObjectNode();
        match.putObject("metadata").put("matchId", id);
        var info = match.putObject("info").put("queueId", 420).put("gameStartTimestamp", start * 1_000)
                .put("gameEndTimestamp", (start + 1_300) * 1_000).put("gameDuration", 1_190)
                .put("gameVersion", start < WINDOW_START + WEEK ? "15.23.12.34" : "16.1.12.34");
        var players = info.putArray("participants");
        for (int participant = 1; participant <= 10; participant++) {
            boolean team0 = participant <= 5;
            players.addObject().put("puuid", rankedAccount(participant)).put("teamId", team0 ? 100 : 200)
                    .put("participantId", participant).put("win", team0 == team0Wins)
                    .put("timePlayed", 1_200).put("gameEndedInEarlySurrender", remake);
        }
        serve("/lol/match/v5/matches/" + id, exchange -> reply(exchange, 200, match.toString()));
    }

    private static String timeline(String id) {
        var timeline = JSON.createObjectNode();
        timeline.putObject("metadata").put("matchId", id);
        var info = timeline.putObject("info");
        var players = info.putArray("participants");
        for (int participant = 1; participant <= 10; participant++) {
            players.addObject().put("participantId", participant).put("puuid", rankedAccount(participant));
        }
        var frames = info.putArray("frames");
        for (long time : List.of(600_300L, 900_700L)) {
            var frame = frames.addObject().put("timestamp", time).putObject("participantFrames");
            for (int participant = 1; participant <= 10; participant++) {
                frame.putObject(Integer.toString(participant)).put("totalGold", participant <= 5 ? 2_000 : 4_000);
            }
        }
        return timeline.toString();
    }

    private static String rankedAccount(int participant) {
        return switch (participant) {
            case 1 -> "player-uuid";
            case 6 -> "z-uuid";
            default -> "participant-" + participant;
        };
    }

    private record HttpRequest(String path, String query, String riotToken, String deadlockKey) {}
}
