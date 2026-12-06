package com.eomm.backend.collect;

import com.eomm.backend.analyze.RankedNextMatchAnalysis;
import com.eomm.backend.analyze.RankedSessionAnalysis;
import com.eomm.backend.analyze.RankedStreakBenchmark;
import com.eomm.backend.analyze.RankedWinStreakAnalysis;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Collects one explicit time window of provider-observed ranked Deadlock matches. */
public final class DeadlockCohortCollector {
    private static final String QUEUE = "1:4";
    private static final int LIMIT = 500;
    private static final long PAGE_SECONDS = 600;
    private static final int TEAM_SIZE = 6;
    private static final String SOURCE = "https://api.deadlock-api.com/v1/matches/metadata";
    private static final JsonMapper JSON = new JsonMapper();
    private static final DateTimeFormatter SOURCE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private DeadlockCohortCollector() {}

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: DeadlockCohortCollector <start UTC> <end UTC> <new output directory>");
        }
        var window = new Window(Instant.parse(args[0]), Instant.parse(args[1]));
        Path output = Path.of(args[2]);
        if (Files.exists(output)) {
            throw new IOException("Choose a new output directory: " + output);
        }
        Pages pages = collectPages(window, DeadlockCohortCollector::fetch);
        Sample sample = normalizeRows(window, pages.rows(), Instant.now(), pages.requests());
        var benchmark = new RankedStreakBenchmark().analyze(sample.histories());
        var analyses = Map.of(
                "winStreaks", new RankedWinStreakAnalysis().analyze(sample.histories()),
                "sessionPosition", new RankedSessionAnalysis().analyze(sample.histories(), window.start().getEpochSecond()),
                "nextRankedMatch", new RankedNextMatchAnalysis().analyze(sample.histories(), window.end().getEpochSecond()));

        Files.createDirectory(output);
        JSON.writeValue(output.resolve("raw.json").toFile(), pages.rows());
        JSON.writeValue(output.resolve("histories.json").toFile(), sample.histories());
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve("benchmark.json").toFile(),
                Map.of("sample", sample.manifest(), "results", benchmark, "analyses", analyses));
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve("manifest.json").toFile(), sample.manifest());
        System.out.printf("Collected %d unique matches and %d player histories. Wrote %s%n",
                sample.manifest().uniqueMatches(), sample.histories().size(), output);
    }

    private static JsonNode fetch(long start, long end) throws IOException, InterruptedException {
        URI uri = URI.create(SOURCE
                + "?game_mode=normal&match_mode=ranked&extra_player_columns=player_match_outcome"
                + "&order_by=match_id&order_direction=asc"
                + "&min_unix_timestamp=" + start + "&max_unix_timestamp=" + (end - 1) + "&limit=" + LIMIT);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(40)).GET().build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            String retryAfter = response.headers().firstValue("Retry-After").orElse("unspecified");
            throw new IOException("Deadlock API returned HTTP " + response.statusCode() + ". Retry-After: " + retryAfter);
        }
        return JSON.readTree(response.body());
    }

    static Pages collectPages(Window window, Fetcher fetcher) throws IOException, InterruptedException {
        var rows = JSON.createArrayNode();
        int requests = 0;
        long end = window.end().getEpochSecond();
        for (long from = window.start().getEpochSecond(); from < end; from += PAGE_SECONDS) {
            requests += appendPage(rows, from, Math.min(end, from + PAGE_SECONDS), fetcher);
        }
        return new Pages(rows, requests);
    }

    private static int appendPage(ArrayNode rows, long start, long end, Fetcher fetcher)
            throws IOException, InterruptedException {
        JsonNode page = fetcher.fetch(start, end);
        if (page == null || !page.isArray()) {
            throw new IOException("Deadlock API did not return a match list.");
        }
        if (page.size() < LIMIT) {
            rows.addAll((ArrayNode) page);
            return 1;
        }
        if (end - start <= 1) {
            throw new IOException("Deadlock API capped a one-second window. The sample cannot be collected completely.");
        }
        long middle = start + (end - start) / 2;
        return 1 + appendPage(rows, start, middle, fetcher) + appendPage(rows, middle, end, fetcher);
    }

    static Sample normalizeRows(Window window, JsonNode rows, Instant collectedAt, int requests) throws IOException {
        var unique = new TreeMap<Long, JsonNode>();
        for (JsonNode row : rows) {
            long id = row.path("match_id").asLong(-1);
            if (id <= 0) {
                throw new IOException("Match metadata is missing an ID.");
            }
            JsonNode existing = unique.putIfAbsent(id, row);
            if (existing != null && !existing.equals(row)) {
                throw new IOException("Conflicting metadata for match " + id);
            }
        }

        var playerMatches = new TreeMap<Long, List<Match>>();
        int unscored = 0;
        int incomplete = 0;
        for (var entry : unique.entrySet()) {
            long id = entry.getKey();
            JsonNode row = entry.getValue();
            long started = LocalDateTime.parse(row.path("start_time").asText(), SOURCE_TIME).toEpochSecond(ZoneOffset.UTC);
            if (!"Normal".equals(row.path("game_mode").asText()) || !"Ranked".equals(row.path("match_mode").asText())
                    || started < window.start().getEpochSecond() || started >= window.end().getEpochSecond()) {
                throw new IOException("Provider returned a match outside the requested cohort: " + id);
            }
            if (row.path("not_scored").asBoolean() || !"TeamWin".equals(row.path("match_outcome").asText())) {
                unscored++;
                continue;
            }
            var players = new TreeMap<Long, Match.Outcome>();
            int wins = 0;
            for (JsonNode player : row.path("players")) {
                long accountId = player.path("account_id").asLong(-1);
                Match.Outcome outcome = switch (player.path("player_match_outcome").asText()) {
                    case "Win" -> Match.Outcome.WIN;
                    case "Loss" -> Match.Outcome.LOSS;
                    default -> Match.Outcome.OTHER;
                };
                if (accountId >= 1 && accountId <= 0xffff_ffffL && outcome != Match.Outcome.OTHER) {
                    players.put(accountId, outcome);
                    if (outcome == Match.Outcome.WIN) {
                        wins++;
                    }
                }
            }
            if (row.path("players").size() != 2 * TEAM_SIZE || players.size() != 2 * TEAM_SIZE || wins != TEAM_SIZE) {
                incomplete++;
                continue;
            }
            players.forEach((accountId, outcome) -> playerMatches.computeIfAbsent(accountId, ignored -> new ArrayList<>())
                    .add(new Match(Long.toString(id), started, QUEUE, outcome)));
        }
        if (playerMatches.isEmpty()) {
            throw new IOException("No complete scored ranked matches were available.");
        }

        var histories = playerMatches.entrySet().stream().map(entry -> new MatchHistory(
                new PlayerReference(Game.DEADLOCK, entry.getKey().toString(), null),
                entry.getValue().stream().sorted(Comparator.comparingLong(Match::startedAtEpochSeconds)
                        .thenComparingLong(match -> Long.parseLong(match.id()))).toList())).toList();
        var manifest = new Manifest(2, SOURCE, QUEUE, window.start().toString(), window.end().toString(),
                collectedAt.toString(), requests, rows.size(), unique.size(), unscored, incomplete,
                unique.size() - unscored - incomplete, histories.size(),
                "Matches visible in Deadlock API metadata for the requested window. Provider coverage can have gaps.");
        return new Sample(manifest, histories);
    }

    record Window(Instant start, Instant end) {
        Window {
            if (start.getNano() != 0 || end.getNano() != 0 || !start.isBefore(end)
                    || Duration.between(start, end).compareTo(Duration.ofHours(4)) > 0 || end.isAfter(Instant.now())) {
                throw new IllegalArgumentException("Use a completed UTC window of at most four hours, at whole-second precision.");
            }
        }
    }

    record Manifest(int schemaVersion, String source, String queueId, String startInclusive, String endExclusive,
                    String collectedAt, int providerRequests, int returnedMatches, int uniqueMatches, int excludedUnscored,
                    int excludedIncomplete, int normalizedMatches, int distinctPlayers, String coverage) {}

    record Sample(Manifest manifest, List<MatchHistory> histories) {}

    record Pages(ArrayNode rows, int requests) {}

    @FunctionalInterface
    interface Fetcher {
        JsonNode fetch(long start, long end) throws IOException, InterruptedException;
    }
}
