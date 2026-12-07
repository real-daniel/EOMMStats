package com.eomm.backend.collect;

import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Keeps the hourly cache format intact and enriches only the matches used by the dashboard. */
final class RankedMatchEvidence {
    static final int TEAM_SIZE = 6;
    static final MatchShapeEndpoint.Thresholds SHAPE_THRESHOLDS =
            new MatchShapeEndpoint.Thresholds(540, 900, 0.20, 540, 0.15, 300);
    static final Comparator<String> SAMPLE_ORDER = Comparator.<String>comparingLong(RankedMatchEvidence::sampleKey)
            .thenComparing(Comparator.naturalOrder());
    private final Map<String, Timing> timings = new HashMap<>();
    private final Map<String, Lobby> lobbies = new HashMap<>();
    private int failedBatches;

    @FunctionalInterface
    interface Source {
        JsonNode fetch(List<String> ids, boolean timeline) throws IOException, InterruptedException;
    }

    void index(JsonNode rows) {
        for (JsonNode row : rows) {
            long start = DeadlockCohortCollector.startedAt(row);
            int duration = row.path("duration_s").asInt(-1);
            String id = row.path("match_id").asText();
            if (start > 0 && numericId(id)) {
                timings.putIfAbsent(id, new Timing(start, duration));
            }
        }
    }

    List<String> shapeSample(DeadlockRollingCollector.Range range) {
        return timings.entrySet().stream()
                .filter(entry -> entry.getValue().start() >= range.start().getEpochSecond()
                        && entry.getValue().start() < range.end().getEpochSecond())
                .map(Map.Entry::getKey).sorted(SAMPLE_ORDER).limit(144).toList();
    }

    List<String> patchSample(long patch, long window) {
        var byHour = new TreeMap<Long, List<String>>();
        for (var entry : timings.entrySet()) {
            long start = entry.getValue().start();
            if (start >= patch - window && start < patch + window) {
                // Split a partial patch hour so earlier matches cannot crowd out post-patch matches.
                long hourAndPeriod = start / 3600 * 2 + (start < patch ? 0 : 1);
                byHour.computeIfAbsent(hourAndPeriod, unused -> new ArrayList<>()).add(entry.getKey());
            }
        }
        return byHour.values().stream().flatMap(ids -> ids.stream().sorted(SAMPLE_ORDER).limit(8)).toList();
    }

    void enrich(Source source, Collection<String> metadata, Collection<String> timelines) throws InterruptedException {
        load(source, timelines, 48, true);
        load(source, metadata, 200, false);
    }

    private void load(Source source, Collection<String> requested, int batchSize, boolean timeline)
            throws InterruptedException {
        var ids = requested.stream().filter(RankedMatchEvidence::numericId).sorted().toList();
        for (int offset = 0; offset < ids.size(); offset += batchSize) {
            var batch = ids.subList(offset, Math.min(ids.size(), offset + batchSize));
            try {
                JsonNode rows = source.fetch(batch, timeline);
                if (rows == null || !rows.isArray()) {
                    throw new IOException("Expected Deadlock match metadata array");
                }
                for (JsonNode row : rows) {
                    String id = row.path("match_id").asText();
                    if (batch.contains(id)) {
                        lobbies.put(id, Lobby.read(row, timeline));
                    }
                }
            } catch (IOException exception) {
                failedBatches++;
                System.err.println("Ranked enrichment batch unavailable: " + exception.getMessage());
                if (exception instanceof DeadlockCohortCollector.ProviderException provider && provider.status == 429) {
                    break;
                }
            }
        }
    }

    long end(String matchId) {
        Timing timing = timings.get(matchId);
        return timing == null || timing.duration() <= 0 ? -1 : timing.start() + timing.duration();
    }

    Lobby lobby(String matchId) {
        return lobbies.get(matchId);
    }

    Collection<Lobby> lobbies() {
        return lobbies.values();
    }

    int failedBatches() {
        return failedBatches;
    }

    private static boolean numericId(String id) {
        return !id.isEmpty() && id.length() <= 18 && id.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static long sampleKey(String id) {
        // A stable integer mix avoids selecting adjacent matches or consecutively assigned accounts.
        long value = numericId(id) ? Long.parseLong(id) : id.hashCode();
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    static Integer displayRank(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            return null;
        }
        int rank = value.intValue();
        int step = rank % 10;
        return rank >= 11 && rank <= 116 && step >= 1 && step <= 6 ? (rank / 10 - 1) * 6 + step : null;
    }

    private static MatchShapeEndpoint.Side side(JsonNode value) {
        return switch (value.asText()) {
            case "Team0", "0" -> MatchShapeEndpoint.Side.TEAM0;
            case "Team1", "1" -> MatchShapeEndpoint.Side.TEAM1;
            default -> null;
        };
    }

    private record Timing(long start, int duration) {}

    record Participant(String account, Integer rank, Long abandonAt) {}

    record Lobby(String id, long start, Long duration, MatchShapeEndpoint.Side winner,
                 List<Participant> team0, List<Participant> team1, List<MatchShapeEndpoint.ScoreCheckpoint> checkpoints) {
        static Lobby read(JsonNode row, boolean timeline) {
            var teams = new java.util.EnumMap<MatchShapeEndpoint.Side, List<Participant>>(MatchShapeEndpoint.Side.class);
            var stats = new java.util.EnumMap<MatchShapeEndpoint.Side, List<JsonNode>>(MatchShapeEndpoint.Side.class);
            long duration = row.path("duration_s").asLong(-1);
            for (JsonNode player : row.path("players")) {
                var team = side(player.path("team"));
                String account = player.path("account_id").asText();
                if (team == null || !numericId(account) || account.equals("0")) {
                    continue;
                }
                JsonNode abandon = player.path("abandon_match_time_s");
                long elapsed = abandon.asLong(-1);
                teams.computeIfAbsent(team, unused -> new ArrayList<>()).add(new Participant(account,
                        displayRank(player.path("player_rank_initial_display_rank")),
                        elapsed >= 0 && (duration < 0 || elapsed <= duration) ? elapsed : null));
                if (timeline) {
                    stats.computeIfAbsent(team, unused -> new ArrayList<>()).add(player);
                }
            }
            var team0 = List.copyOf(teams.getOrDefault(MatchShapeEndpoint.Side.TEAM0, List.of()));
            var team1 = List.copyOf(teams.getOrDefault(MatchShapeEndpoint.Side.TEAM1, List.of()));
            var checkpoints = new ArrayList<MatchShapeEndpoint.ScoreCheckpoint>();
            if (completeRoster(team0, team1) && timeline) {
                for (int time : List.of(SHAPE_THRESHOLDS.stompFromSeconds(), SHAPE_THRESHOLDS.stompToSeconds())) {
                    Long score0 = netWorth(stats.get(MatchShapeEndpoint.Side.TEAM0), time);
                    Long score1 = netWorth(stats.get(MatchShapeEndpoint.Side.TEAM1), time);
                    if (score0 != null && score1 != null) {
                        checkpoints.add(new MatchShapeEndpoint.ScoreCheckpoint(time, score0, score1));
                    }
                }
            }
            return new Lobby(row.path("match_id").asText(), DeadlockCohortCollector.startedAt(row),
                    duration > 0 ? duration : null, side(row.path("winning_team")), team0, team1, List.copyOf(checkpoints));
        }

        boolean completeRoster() {
            return completeRoster(team0, team1);
        }

        private static boolean completeRoster(List<Participant> team0, List<Participant> team1) {
            if (team0.size() != TEAM_SIZE || team1.size() != TEAM_SIZE) {
                return false;
            }
            var accounts = new java.util.HashSet<String>();
            team0.forEach(player -> accounts.add(player.account()));
            team1.forEach(player -> accounts.add(player.account()));
            return accounts.size() == 2 * TEAM_SIZE;
        }

        boolean hasRanks() {
            return completeRoster() && team0.stream().allMatch(p -> p.rank() != null)
                    && team1.stream().allMatch(p -> p.rank() != null);
        }

        Double rankSpread() {
            if (!hasRanks()) {
                return null;
            }
            var ranks = java.util.stream.Stream.concat(team0.stream(), team1.stream())
                    .mapToInt(Participant::rank).summaryStatistics();
            return (double) (ranks.getMax() - ranks.getMin());
        }

        int team0RankGap() {
            return team0.stream().mapToInt(Participant::rank).sum() - team1.stream().mapToInt(Participant::rank).sum();
        }

        MatchShapeEndpoint.Game shape() {
            return new MatchShapeEndpoint.Game(id, DeadlockCohortCollector.QUEUE, duration, winner,
                    checkpoints, TEAM_SIZE, completeRoster() ? abandonTimes(team0) : null,
                    completeRoster() ? abandonTimes(team1) : null);
        }

        private static List<Long> abandonTimes(List<Participant> team) {
            return team.stream().map(Participant::abandonAt).toList();
        }

        private static Long netWorth(List<JsonNode> players, int checkpoint) {
            long total = 0;
            for (JsonNode player : players) {
                JsonNode times = player.path("stats_time_stamp_s");
                JsonNode values = player.path("stats_net_worth");
                int index = 0;
                while (index < times.size() && times.get(index).asInt(-1) != checkpoint) {
                    index++;
                }
                JsonNode score = values.path(index);
                if (index == times.size() || !score.isIntegralNumber() || score.asLong() < 0) {
                    return null;
                }
                total += score.asLong();
            }
            return total;
        }
    }
}
