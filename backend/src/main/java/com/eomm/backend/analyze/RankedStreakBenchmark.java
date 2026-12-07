package com.eomm.backend.analyze;

import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;

/** Describes the next observed ranked result across the collected player histories. */
public final class RankedStreakBenchmark {
    private static final int BOOTSTRAP_DRAWS = 2_000;
    private static final int MIN_PLAYERS_PER_GROUP = 20;

    private final StreakOutcomeAnalyzer analyzer = new StreakOutcomeAnalyzer();

    public Report analyze(List<MatchHistory> histories) {
        return analyze(histories, "1:4");
    }

    public Report analyze(List<MatchHistory> histories, String queueId) {
        var eligible = new ArrayList<PlayerTally>();
        long streakMatches = 0;
        long streakWins = 0;
        long otherMatches = 0;
        long otherWins = 0;
        int streakPlayers = 0;
        int otherPlayers = 0;
        long[] lengthMatches = new long[4];
        long[] lengthWins = new long[4];
        for (MatchHistory history : histories) {
            for (var queue : analyzer.analyze(history.matches()).queues()) {
                if (!queueId.equals(queue.queueId())) {
                    continue;
                }
                var streak = queue.afterTwoLosses();
                var other = queue.otherHistories();
                if (streak.matches() + other.matches() == 0) {
                    continue;
                }
                tallyStreakLengths(history, queueId, lengthMatches, lengthWins);
                eligible.add(new PlayerTally(streak.matches(), streak.wins(), other.matches(), other.wins()));
                streakMatches += streak.matches();
                streakWins += streak.wins();
                otherMatches += other.matches();
                otherWins += other.wins();
                if (streak.matches() > 0) {
                    streakPlayers++;
                }
                if (other.matches() > 0) {
                    otherPlayers++;
                }
            }
        }
        Group afterTwoLosses = group(streakMatches, streakWins, streakPlayers);
        Group otherHistories = group(otherMatches, otherWins, otherPlayers);
        Double difference = streakMatches == 0 || otherMatches == 0
                ? null : afterTwoLosses.winRate() - otherHistories.winRate();
        Interval interval = Math.min(streakPlayers, otherPlayers) < MIN_PLAYERS_PER_GROUP
                ? null : resamplePlayers(eligible);
        var lengths = new ArrayList<StreakLength>();
        for (int length = 0; length < lengthMatches.length; length++) {
            long matches = lengthMatches[length];
            long wins = lengthWins[length];
            lengths.add(new StreakLength(length, matches, wins, matches == 0 ? null : (double) wins / matches));
        }
        return new Report(histories.size(), eligible.size(), afterTwoLosses, otherHistories, difference, interval, lengths);
    }

    private static void tallyStreakLengths(MatchHistory history, String queueId, long[] observations, long[] wins) {
        int losses = 0;
        int previous = 0;
        var matches = history.matches().stream()
                .filter(match -> queueId.equals(match.queueId()) && match.outcome() != Match.Outcome.OTHER)
                .sorted(Comparator.comparingLong(Match::startedAtEpochSeconds).thenComparing(Match::id)).toList();
        for (Match match : matches) {
            boolean won = match.outcome() == Match.Outcome.WIN;
            if (previous >= 2) {
                int group = Math.min(losses, 3);
                observations[group]++;
                if (won) {
                    wins[group]++;
                }
            }
            losses = won ? 0 : losses + 1;
            previous++;
        }
    }

    private static Interval resamplePlayers(List<PlayerTally> players) {
        var random = new SplittableRandom(42);
        double[] differences = new double[BOOTSTRAP_DRAWS];
        int valid = 0;
        for (int draw = 0; draw < BOOTSTRAP_DRAWS; draw++) {
            long streakMatches = 0;
            long streakWins = 0;
            long otherMatches = 0;
            long otherWins = 0;
            for (int index = 0; index < players.size(); index++) {
                PlayerTally player = players.get(random.nextInt(players.size()));
                streakMatches += player.streakMatches();
                streakWins += player.streakWins();
                otherMatches += player.otherMatches();
                otherWins += player.otherWins();
            }
            if (streakMatches > 0 && otherMatches > 0) {
                differences[valid++] = (double) streakWins / streakMatches - (double) otherWins / otherMatches;
            }
        }
        Arrays.sort(differences, 0, valid);
        return new Interval(0.95, differences[(int) (0.025 * (valid - 1))],
                differences[(int) (0.975 * (valid - 1))], valid);
    }

    private static Group group(long matches, long wins, int players) {
        return new Group(matches, wins, players, matches == 0 ? null : (double) wins / matches);
    }

    public record Group(long observations, long wins, int players, Double winRate) {}

    public record Interval(double level, double lower, double upper, int draws) {}

    public record StreakLength(int priorLosses, long observations, long wins, Double winRate) {}

    public record Report(int playersObserved, int playersWithEligibleMatches, Group afterTwoLosses,
                         Group otherHistories, Double winRateDifference, Interval playerResamplingInterval,
                         List<StreakLength> streakLengths) {}

    private record PlayerTally(int streakMatches, int streakWins, int otherMatches, int otherWins) {}
}
