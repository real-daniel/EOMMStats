package com.eomm.backend.analyze;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Compares prior, same-queue win rates in retrospect for symmetric two-team matches. */
public final class TeammateLuckEndpoint {
    public record Request(List<Lobby> lobbies, Integer priorGames) {
        public Request(List<Lobby> lobbies) {
            this(lobbies, null);
        }
    }

    /** Teammates exclude the focal player. Prior records exclude the target match. */
    public record Lobby(String matchId, String queueId, int teamSize,
                        List<PriorRecord> teammates, List<PriorRecord> opponents, Boolean afterTwoLosses) {
        public Lobby(String matchId, String queueId, int teamSize,
                     List<PriorRecord> teammates, List<PriorRecord> opponents) {
            this(matchId, queueId, teamSize, teammates, opponents, null);
        }
    }

    public record PriorRecord(int wins, int games) {}

    public enum SkipReason { MISSING_ROSTER, INCOMPLETE_ROSTER, UNKNOWN_PRIOR_RECORD }

    public record LobbyResult(String matchId, String queueId, Double teammateMeanWinRate,
                              Double opponentMeanWinRate, Double winRateGap, SkipReason skipReason) {}

    public record QueueResult(String queueId, int matches, int comparableMatches, int skippedMatches,
                              Double meanWinRateGap, List<String> comparableMatchIds, List<String> skippedMatchIds) {}

    public record Cohort(int matches, int comparableMatches, int skippedMatches, Double meanWinRateGap) {}

    public record CohortComparison(String queueId, Cohort afterTwoLosses, Cohort otherHistories,
                                   Cohort unknownHistory, Double afterLossMinusOtherGap) {}

    public record Report(List<QueueResult> queues, List<LobbyResult> lobbies, int priorGames,
                         List<CohortComparison> cohortComparisons) {
        public Report(List<QueueResult> queues, List<LobbyResult> lobbies) {
            this(queues, lobbies, 0, List.of());
        }
    }

    public Report analyze(Request request) {
        if (request == null || request.lobbies() == null) {
            throw new IllegalArgumentException("A lobby list is required");
        }
        int priorGames = request.priorGames() == null ? 0 : request.priorGames();
        if (priorGames < 0) {
            throw new IllegalArgumentException("Prior games must be nonnegative");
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
            LobbyResult result = compare(lobby, priorGames);
            lobbies.add(result);
            byQueue.computeIfAbsent(lobby.queueId(), ignored -> new QueueTally()).add(result, lobby.afterTwoLosses());
        }

        List<QueueResult> queues = byQueue.entrySet().stream()
                .map(entry -> entry.getValue().summarize(entry.getKey()))
                .toList();
        List<CohortComparison> cohorts = byQueue.entrySet().stream()
                .filter(entry -> entry.getValue().hasLabels())
                .map(entry -> entry.getValue().compareCohorts(entry.getKey()))
                .toList();
        return new Report(queues, List.copyOf(lobbies), priorGames, cohorts);
    }

    private static LobbyResult compare(Lobby lobby, int priorGames) {
        List<PriorRecord> teammates = lobby.teammates();
        List<PriorRecord> opponents = lobby.opponents();
        Double teammateMean = meanWinRate(teammates, priorGames);
        Double opponentMean = meanWinRate(opponents, priorGames);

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

    private static Double meanWinRate(List<PriorRecord> side, int priorGames) {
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
                sum += (record.wins() + 0.5 * priorGames) / ((long) record.games() + priorGames);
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
        private final CohortTally afterLosses = new CohortTally();
        private final CohortTally other = new CohortTally();
        private final CohortTally unknown = new CohortTally();
        private double gapSum;

        private void add(LobbyResult result, Boolean afterTwoLosses) {
            if (result.winRateGap() == null) {
                skippedIds.add(result.matchId());
            } else {
                comparableIds.add(result.matchId());
                gapSum += result.winRateGap();
            }
            CohortTally cohort = afterTwoLosses == null ? unknown : afterTwoLosses ? afterLosses : other;
            cohort.add(result.winRateGap());
        }

        private QueueResult summarize(String queueId) {
            int comparable = comparableIds.size();
            int skipped = skippedIds.size();
            Double meanGap = comparable == 0 ? null : gapSum / comparable;
            return new QueueResult(queueId, comparable + skipped, comparable, skipped, meanGap,
                    List.copyOf(comparableIds), List.copyOf(skippedIds));
        }

        private boolean hasLabels() {
            return afterLosses.matches > 0 || other.matches > 0;
        }

        private CohortComparison compareCohorts(String queueId) {
            var loss = afterLosses.result();
            var baseline = other.result();
            Double gap = loss.meanWinRateGap() == null || baseline.meanWinRateGap() == null
                    ? null : loss.meanWinRateGap() - baseline.meanWinRateGap();
            return new CohortComparison(queueId, loss, baseline, unknown.result(), gap);
        }
    }

    private static final class CohortTally {
        private int matches;
        private int comparable;
        private double sum;

        private void add(Double gap) {
            matches++;
            if (gap != null) {
                comparable++;
                sum += gap;
            }
        }

        private Cohort result() {
            return new Cohort(matches, comparable, matches - comparable, comparable == 0 ? null : sum / comparable);
        }
    }
}
