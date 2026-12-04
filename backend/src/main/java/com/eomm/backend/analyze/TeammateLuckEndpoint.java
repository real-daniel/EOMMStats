package com.eomm.backend.analyze;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Compares prior, same-queue win rates in retrospect for symmetric two-team matches. */
public final class TeammateLuckEndpoint {
    public record Request(List<Lobby> lobbies) {}

    /** Teammates exclude the focal player. Prior records exclude the target match. */
    public record Lobby(String matchId, String queueId, int teamSize,
                        List<PriorRecord> teammates, List<PriorRecord> opponents) {}

    public record PriorRecord(int wins, int games) {}

    public enum SkipReason { MISSING_ROSTER, INCOMPLETE_ROSTER, UNKNOWN_PRIOR_RECORD }

    public record LobbyResult(String matchId, String queueId, Double teammateMeanWinRate,
                              Double opponentMeanWinRate, Double winRateGap, SkipReason skipReason) {}

    public record QueueResult(String queueId, int matches, int comparableMatches, int skippedMatches,
                              Double meanWinRateGap, List<String> comparableMatchIds, List<String> skippedMatchIds) {}

    public record Report(List<QueueResult> queues, List<LobbyResult> lobbies) {}

    public Report analyze(Request request) {
        if (request == null || request.lobbies() == null) {
            throw new IllegalArgumentException("A lobby list is required");
        }

        var seenIds = new HashSet<String>();
        Map<String, QueueTally> byQueue = new TreeMap<>();
        List<LobbyResult> lobbies = new ArrayList<>();
        for (Lobby lobby : request.lobbies()) {
            if (lobby == null || lobby.matchId() == null || lobby.matchId().isBlank()
                    || lobby.queueId() == null || lobby.queueId().isBlank()) {
                throw new IllegalArgumentException("Each lobby needs a match ID and queue ID");
            }
            if (!seenIds.add(lobby.matchId())) {
                throw new IllegalArgumentException("Lobby list contains a duplicate match ID");
            }
            if (lobby.teamSize() < 2) {
                throw new IllegalArgumentException("Expected a team size of at least two");
            }
            LobbyResult result = compare(lobby);
            lobbies.add(result);
            byQueue.computeIfAbsent(lobby.queueId(), ignored -> new QueueTally()).add(result);
        }

        List<QueueResult> queues = byQueue.entrySet().stream()
                .map(entry -> entry.getValue().summarize(entry.getKey()))
                .toList();
        return new Report(queues, List.copyOf(lobbies));
    }

    private static LobbyResult compare(Lobby lobby) {
        List<PriorRecord> teammates = lobby.teammates();
        List<PriorRecord> opponents = lobby.opponents();
        Double teammateMean = meanWinRate(teammates);
        Double opponentMean = meanWinRate(opponents);

        if (teammates == null || teammates.isEmpty() || opponents == null || opponents.isEmpty()) {
            return skipped(lobby, SkipReason.MISSING_ROSTER);
        }
        if (teammates.size() != lobby.teamSize() - 1 || opponents.size() != lobby.teamSize()) {
            return skipped(lobby, SkipReason.INCOMPLETE_ROSTER);
        }
        if (teammateMean == null || opponentMean == null) {
            return skipped(lobby, SkipReason.UNKNOWN_PRIOR_RECORD);
        }
        return new LobbyResult(lobby.matchId(), lobby.queueId(), teammateMean, opponentMean,
                teammateMean - opponentMean, null);
    }

    private static Double meanWinRate(List<PriorRecord> side) {
        if (side == null || side.isEmpty()) {
            return null;
        }
        double sum = 0.0;
        boolean complete = true;
        for (PriorRecord record : side) {
            if (record == null || record.wins() < 0 || record.games() < 0 || record.wins() > record.games()) {
                throw new IllegalArgumentException("Each roster entry needs wins and games with 0 <= wins <= games");
            }
            if (record.games() == 0) {
                complete = false;
            } else {
                sum += (double) record.wins() / record.games();
            }
        }
        return complete ? sum / side.size() : null;
    }

    private static LobbyResult skipped(Lobby lobby, SkipReason reason) {
        return new LobbyResult(lobby.matchId(), lobby.queueId(), null, null, null, reason);
    }

    private static final class QueueTally {
        private final List<String> comparableIds = new ArrayList<>();
        private final List<String> skippedIds = new ArrayList<>();
        private double gapSum;

        private void add(LobbyResult result) {
            if (result.winRateGap() == null) {
                skippedIds.add(result.matchId());
            } else {
                comparableIds.add(result.matchId());
                gapSum += result.winRateGap();
            }
        }

        private QueueResult summarize(String queueId) {
            int comparable = comparableIds.size();
            int skipped = skippedIds.size();
            Double meanGap = comparable == 0 ? null : gapSum / comparable;
            return new QueueResult(queueId, comparable + skipped, comparable, skipped, meanGap,
                    List.copyOf(comparableIds), List.copyOf(skippedIds));
        }
    }
}
