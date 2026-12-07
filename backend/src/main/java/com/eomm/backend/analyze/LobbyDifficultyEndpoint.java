package com.eomm.backend.analyze;

import com.eomm.backend.model.Match.Outcome;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

/** Compares observed pre-match roster ranks within the same player and rank, patch, and UTC hour. */
public final class LobbyDifficultyEndpoint {
    private static final int DEFAULT_TEAM_SIZE = 6;
    private static final String METHOD = "Streaks use the supplied scored history. "
            + "Compared groups share an exact focal display rank, patch, UTC hour of day and player. "
            + "Each stratum is weighted by the smaller group count. Display rank is a proxy for skill.";

    public record Request(List<PlayerHistory> players, Integer teamSize) {
        public Request(List<PlayerHistory> players) {
            this(players, null);
        }
    }

    public record PlayerHistory(String playerId, List<Observation> matches) {}

    /** Teammate ranks exclude the focal player. All ranks use the same positive numeric display-rank scale. */
    public record Observation(String id, long startedAtEpochSeconds, String patch, Outcome outcome,
                              Integer playerRank, List<Integer> teammateRanks, List<Integer> opponentRanks) {}

    public record GroupCounts(long eligible, long missingRankOrPatch, long withoutComparableStratum, long comparable) {}

    /** Difference is the after-loss mean minus the mean for other histories, in display-rank units. */
    public record Contrast(Double afterTwoLosses, Double otherHistories, Double difference) {}

    public record Result(int playersObserved, int comparablePlayers, long comparableStrata, long standardizationWeight,
                         GroupCounts afterTwoLosses, GroupCounts otherHistories, Contrast teammateMeanRank,
                         Contrast opponentMeanRank, Contrast lobbyRankSpread, String methodology) {}

    public Result analyze(Request request) {
        if (request == null || request.players() == null) {
            throw new IllegalArgumentException("Player histories are required");
        }
        int teamSize = request.teamSize() == null ? DEFAULT_TEAM_SIZE : request.teamSize();
        if (teamSize < 2 || teamSize > 64) {
            throw new IllegalArgumentException("Team size must be between 2 and 64");
        }
        var playerIds = new HashSet<String>();
        var totals = new Totals();
        for (PlayerHistory player : request.players()) {
            if (player == null || player.playerId() == null || player.playerId().isBlank() || player.matches() == null) {
                throw new IllegalArgumentException("Each player needs an ID and a match list");
            }
            if (!playerIds.add(player.playerId())) {
                throw new IllegalArgumentException("Duplicate player ID");
            }
            compare(player.matches(), totals, teamSize);
        }
        return totals.result(playerIds.size());
    }

    private static void compare(List<Observation> observations, Totals totals, int teamSize) {
        var matchIds = new HashSet<String>();
        for (Observation match : observations) {
            if (match == null || match.id() == null || match.id().isBlank()
                    || match.startedAtEpochSeconds() < 0 || match.outcome() == null) {
                throw new IllegalArgumentException("Each match needs an ID, timestamp and outcome");
            }
            if (!matchIds.add(match.id())) {
                throw new IllegalArgumentException("Duplicate match ID within a player history");
            }
        }
        var strata = new LinkedHashMap<Stratum, Groups>();
        int priorScored = 0;
        int priorLosses = 0;
        var ordered = observations.stream().sorted(Comparator.comparingLong(Observation::startedAtEpochSeconds)
                .thenComparing(Observation::id)).toList();
        for (Observation match : ordered) {
            if (match.outcome() == Outcome.OTHER) {
                continue;
            }
            if (priorScored >= 2) {
                boolean afterLosses = priorLosses >= 2;
                Counts counts = afterLosses ? totals.lossCounts : totals.otherCounts;
                counts.eligible++;
                Roster roster = roster(match, teamSize);
                if (roster == null) {
                    counts.missing++;
                } else {
                    int utcHour = (int) (match.startedAtEpochSeconds() / 3600 % 24);
                    var key = new Stratum(match.playerRank(), match.patch().strip(), utcHour);
                    var groups = strata.computeIfAbsent(key, unused -> new Groups(new Ranks(), new Ranks()));
                    (afterLosses ? groups.afterLoss : groups.other).add(roster);
                }
            }
            priorScored++;
            priorLosses = match.outcome() == Outcome.LOSS ? priorLosses + 1 : 0;
        }
        long previousStrata = totals.strata;
        strata.values().forEach(totals::includeOverlap);
        if (totals.strata > previousStrata) {
            totals.players++;
        }
    }

    private static Roster roster(Observation match, int teamSize) {
        if (match.patch() == null || match.patch().isBlank() || match.playerRank() == null || match.playerRank() <= 0
                || !complete(match.teammateRanks(), teamSize - 1) || !complete(match.opponentRanks(), teamSize)) {
            return null;
        }
        var teammates = match.teammateRanks().stream().mapToInt(Integer::intValue).summaryStatistics();
        var opponents = match.opponentRanks().stream().mapToInt(Integer::intValue).summaryStatistics();
        int lowest = Math.min(match.playerRank(), Math.min(teammates.getMin(), opponents.getMin()));
        int highest = Math.max(match.playerRank(), Math.max(teammates.getMax(), opponents.getMax()));
        return new Roster(teammates.getAverage(), opponents.getAverage(), highest - lowest);
    }

    private static boolean complete(List<Integer> ranks, int size) {
        return ranks != null && ranks.size() == size && ranks.stream().allMatch(rank -> rank != null && rank > 0);
    }

    private record Stratum(int focalRank, String patch, int utcHour) {}
    private record Roster(double teammates, double opponents, int spread) {}
    private record Groups(Ranks afterLoss, Ranks other) {}

    private static final class Ranks {
        private long matches;
        private double teammates;
        private double opponents;
        private double spread;

        private void add(Roster roster) {
            matches++;
            teammates += roster.teammates();
            opponents += roster.opponents();
            spread += roster.spread();
        }
    }

    private static final class Counts {
        private long eligible;
        private long missing;
        private long comparable;

        private GroupCounts result() {
            return new GroupCounts(eligible, missing, eligible - missing - comparable, comparable);
        }
    }

    private static final class WeightedContrast {
        private double afterLoss;
        private double other;

        private void include(double lossSum, long lossCount, double otherSum, long otherCount, long weight) {
            afterLoss += lossSum / lossCount * weight;
            other += otherSum / otherCount * weight;
        }

        private Contrast result(long weight) {
            if (weight == 0) {
                return new Contrast(null, null, null);
            }
            return new Contrast(afterLoss / weight, other / weight, (afterLoss - other) / weight);
        }
    }

    private static final class Totals {
        private int players;
        private long strata;
        private long weight;
        private final Counts lossCounts = new Counts();
        private final Counts otherCounts = new Counts();
        private final WeightedContrast teammates = new WeightedContrast();
        private final WeightedContrast opponents = new WeightedContrast();
        private final WeightedContrast spread = new WeightedContrast();

        private void includeOverlap(Groups groups) {
            Ranks loss = groups.afterLoss();
            Ranks other = groups.other();
            long overlap = Math.min(loss.matches, other.matches);
            if (overlap == 0) {
                return;
            }
            strata++;
            weight += overlap;
            lossCounts.comparable += loss.matches;
            otherCounts.comparable += other.matches;
            teammates.include(loss.teammates, loss.matches, other.teammates, other.matches, overlap);
            opponents.include(loss.opponents, loss.matches, other.opponents, other.matches, overlap);
            spread.include(loss.spread, loss.matches, other.spread, other.matches, overlap);
        }

        private Result result(int observed) {
            return new Result(observed, players, strata, weight, lossCounts.result(), otherCounts.result(),
                    teammates.result(weight), opponents.result(weight), spread.result(weight), METHOD);
        }
    }
}
