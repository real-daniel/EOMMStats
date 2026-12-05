package com.eomm.backend.collect;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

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
import java.util.TreeMap;

/** Collects one explicit time window of provider-observed ranked Deadlock matches. */
public final class DeadlockCohortCollector {
    private static final String QUEUE = "1:4";
    private static final int LIMIT = 500;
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
        URI uri = URI.create(SOURCE
                + "?game_mode=normal&match_mode=ranked&include_player_info=true&order_by=match_id&order_direction=asc"
                + "&min_unix_timestamp=" + window.start().getEpochSecond()
                + "&max_unix_timestamp=" + window.end().minusSeconds(1).getEpochSecond() + "&limit=" + LIMIT);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(40)).GET().build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            String retryAfter = response.headers().firstValue("Retry-After").orElse("unspecified");
            throw new IOException("Deadlock API returned HTTP " + response.statusCode() + ". Retry-After: " + retryAfter);
        }
        byte[] raw = response.body();
        Sample sample = normalize(window, JSON.readTree(raw), Instant.now());

        Files.createDirectory(output);
        Files.write(output.resolve("raw.json"), raw);
        JSON.writeValue(output.resolve("histories.json").toFile(), sample.histories());
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve("manifest.json").toFile(), sample.manifest());
        System.out.printf("Collected %d unique matches and %d player histories. Wrote %s%n",
                sample.manifest().uniqueMatches(), sample.histories().size(), output);
    }

    static Sample normalize(Window window, JsonNode rows, Instant collectedAt) throws IOException {
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            throw new IOException("No usable match metadata returned for the requested window.");
        }
        if (rows.size() >= LIMIT) {
            throw new IOException("The provider reached the match cap. Use a smaller time window.");
        }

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
        var manifest = new Manifest(1, SOURCE, QUEUE, window.start().toString(), window.end().toString(),
                collectedAt.toString(), rows.size(), unique.size(), unscored, incomplete,
                unique.size() - unscored - incomplete, histories.size(),
                "Matches visible in Deadlock API metadata for the requested window. Provider coverage can have gaps.");
        return new Sample(manifest, histories);
    }

    record Window(Instant start, Instant end) {
        Window {
            if (start.getNano() != 0 || end.getNano() != 0 || !start.isBefore(end)
                    || Duration.between(start, end).compareTo(Duration.ofHours(1)) > 0 || end.isAfter(Instant.now())) {
                throw new IllegalArgumentException("Use a completed UTC window of at most one hour, at whole-second precision.");
            }
        }
    }

    record Manifest(int schemaVersion, String source, String queueId, String startInclusive, String endExclusive,
                    String collectedAt, int returnedMatches, int uniqueMatches, int excludedUnscored,
                    int excludedIncomplete, int normalizedMatches, int distinctPlayers, String coverage) {}

    record Sample(Manifest manifest, List<MatchHistory> histories) {}
}
