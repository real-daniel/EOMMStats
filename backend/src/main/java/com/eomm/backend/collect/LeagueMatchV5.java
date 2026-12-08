package com.eomm.backend.collect;

import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.eomm.backend.collect.LeagueRankedSample.ObservedMatch;
import com.eomm.backend.collect.LeagueRankedSample.Participant;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.provider.ProviderJson;
import com.eomm.backend.provider.RiotMatchFields;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

final class LeagueMatchV5 {
    static final int TEAM_SIZE = 5;
    static final MatchShapeEndpoint.Thresholds SHAPE_THRESHOLDS =
            new MatchShapeEndpoint.Thresholds(600, 900, 0.20, 600, 0.15, 300);

    private LeagueMatchV5() {}

    static ObservedMatch read(JsonNode row, String requiredQueue) {
        String id = ProviderJson.text(row.path("metadata").path("matchId"), "metadata.matchId");
        JsonNode info = row.path("info");
        boolean unscored = RiotMatchFields.unscored(info);
        if (unscored && info.path("gameStartTimestamp").asLong(0) == 0) {
            return null;
        }
        long millis = ProviderJson.nonnegative(info.path("gameStartTimestamp"), "info.gameStartTimestamp");
        String queue = Long.toString(ProviderJson.nonnegative(info.path("queueId"), "info.queueId"));
        if (millis < 1_000 || !requiredQueue.equals(queue)) {
            throw new IllegalArgumentException("Riot match has an invalid start or unexpected queue: " + id);
        }

        var team0 = new ArrayList<Participant>();
        var team1 = new ArrayList<Participant>();
        var accounts = new HashSet<String>();
        var participantIds = new HashSet<Integer>();
        boolean[] won = new boolean[2];
        boolean[] lost = new boolean[2];
        boolean completeOutcomes = true;
        long maxTimePlayed = 0;
        for (JsonNode player : ProviderJson.array(info.path("participants"), "info.participants")) {
            String account = ProviderJson.text(player.path("puuid"), "participant.puuid");
            int participantId = player.path("participantId").asInt(-1);
            int team = switch (player.path("teamId").asInt(-1)) {
                case 100 -> 0;
                case 200 -> 1;
                default -> -1;
            };
            if (team < 0 || participantId < 1 || !accounts.add(account) || !participantIds.add(participantId)) {
                throw new IllegalArgumentException("Riot match has invalid roster data: " + id);
            }
            (team == 0 ? team0 : team1).add(new Participant(account, participantId));
            JsonNode win = player.path("win");
            completeOutcomes &= win.isBoolean();
            won[team] |= win.isBoolean() && win.booleanValue();
            lost[team] |= win.isBoolean() && !win.booleanValue();
            maxTimePlayed = Math.max(maxTimePlayed, player.path("timePlayed").asLong(0));
        }
        var version = info.path("gameVersion").asText().split("\\.");
        String patch = version.length >= 2 && version[0].matches("[0-9]{1,3}") && version[1].matches("[0-9]{1,3}")
                ? version[0] + "." + version[1] : null;
        Long duration = durationSeconds(info, millis, patch, maxTimePlayed);
        Long end = duration == null || duration > Long.MAX_VALUE - millis / 1_000
                ? null : millis / 1_000 + duration;
        MatchShapeEndpoint.Side winner = null;
        if (!unscored && completeOutcomes && team0.size() == TEAM_SIZE && team1.size() == TEAM_SIZE) {
            if (won[0] && !lost[0] && lost[1] && !won[1]) {
                winner = MatchShapeEndpoint.Side.TEAM0;
            } else if (won[1] && !lost[1] && lost[0] && !won[0]) {
                winner = MatchShapeEndpoint.Side.TEAM1;
            }
        }
        var shape = new MatchShapeEndpoint.Game(id, queue, duration, winner, List.of(), TEAM_SIZE, null, null);
        return new ObservedMatch(id, millis / 1_000, end, patch, List.copyOf(team0), List.copyOf(team1), shape,
                RiotMatchFields.remake(info));
    }

    private static Long durationSeconds(JsonNode info, long startMillis, String patch, long maxTimePlayed) {
        if (maxTimePlayed > 0) {
            return maxTimePlayed;
        }
        long duration = info.path("gameDuration").asLong(0);
        if (patch != null && duration > 0) {
            var version = patch.split("\\.");
            int major = Integer.parseInt(version[0]);
            int minor = Integer.parseInt(version[1]);
            long seconds = major < 11 || major == 11 && minor < 20 ? duration / 1_000 : duration;
            if (seconds > 0) {
                return seconds;
            }
        }
        long endMillis = info.path("gameEndTimestamp").asLong(0);
        if (endMillis <= startMillis || endMillis - startMillis < 1_000) {
            return null;
        }
        return (endMillis - startMillis) / 1_000;
    }

    static Outcome outcome(ObservedMatch match, boolean team0) {
        var winner = match.shape().winner();
        if (winner == null) {
            return Outcome.OTHER;
        }
        return (winner == MatchShapeEndpoint.Side.TEAM0) == team0 ? Outcome.WIN : Outcome.LOSS;
    }

    static ObservedMatch withTimeline(ObservedMatch match, JsonNode timeline) {
        if (!match.id().equals(timeline.path("metadata").path("matchId").textValue())) {
            throw new IllegalArgumentException("Riot timeline did not match the requested match ID");
        }
        JsonNode info = timeline.path("info");
        if (!matchesRoster(match, info.path("participants"))) {
            return match;
        }
        var checkpoints = new ArrayList<MatchShapeEndpoint.ScoreCheckpoint>();
        for (int seconds : List.of(SHAPE_THRESHOLDS.stompFromSeconds(), SHAPE_THRESHOLDS.stompToSeconds())) {
            JsonNode closest = closestFrame(info.path("frames"), seconds * 1_000L);
            if (closest == null || match.shape().durationSeconds() == null || match.shape().durationSeconds() < seconds) {
                continue;
            }
            Long gold0 = totalGold(match.team0(), closest.path("participantFrames"));
            Long gold1 = totalGold(match.team1(), closest.path("participantFrames"));
            if (gold0 != null && gold1 != null) {
                checkpoints.add(new MatchShapeEndpoint.ScoreCheckpoint(seconds, gold0, gold1));
            }
        }
        var shape = new MatchShapeEndpoint.Game(match.id(), match.shape().queueId(), match.shape().durationSeconds(),
                match.shape().winner(), List.copyOf(checkpoints), TEAM_SIZE, null, null);
        return new ObservedMatch(match.id(), match.startedAtEpochSeconds(), match.endedAtEpochSeconds(),
                match.patch(), match.team0(), match.team1(), shape, match.remake());
    }

    private static boolean matchesRoster(ObservedMatch match, JsonNode timelinePlayers) {
        if (match.team0().size() != TEAM_SIZE || match.team1().size() != TEAM_SIZE || !timelinePlayers.isArray()
                || timelinePlayers.size() != 2 * TEAM_SIZE) {
            return false;
        }
        Map<Integer, String> mapping = new HashMap<>();
        for (JsonNode player : timelinePlayers) {
            mapping.put(player.path("participantId").asInt(-1), player.path("puuid").asText());
        }
        return java.util.stream.Stream.concat(match.team0().stream(), match.team1().stream())
                .allMatch(player -> player.puuid().equals(mapping.get(player.participantId())));
    }

    private static JsonNode closestFrame(JsonNode frames, long target) {
        long bestDistance = 10_001;
        JsonNode closest = null;
        for (JsonNode frame : frames) {
            long timestamp = frame.path("timestamp").asLong(-1);
            if (timestamp >= 0) {
                long distance = Math.abs(timestamp - target);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    closest = frame;
                }
            }
        }
        return closest;
    }

    private static Long totalGold(List<Participant> team, JsonNode frames) {
        long sum = 0;
        for (Participant player : team) {
            JsonNode gold = frames.path(Integer.toString(player.participantId())).path("totalGold");
            if (!gold.isIntegralNumber() || !gold.canConvertToInt() || gold.intValue() < 0) {
                return null;
            }
            sum += gold.intValue();
        }
        return sum;
    }
}
