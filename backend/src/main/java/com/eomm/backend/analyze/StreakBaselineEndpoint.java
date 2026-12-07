package com.eomm.backend.analyze;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeMap;

/** Compares runs to an outcome-order baseline conditional on each player's observed win total. */
public final class StreakBaselineEndpoint {
    private static final int MAX_HISTORIES = 250;
    private static final int MAX_MATCHES = 10_000;
    private static final long SEED = 20261206L;
    private static final Comparator<String> PLATFORM_ORDER = Comparator.nullsFirst(String::compareTo);
    private static final Comparator<PlayerReference> PLAYER_ORDER = Comparator.comparing(PlayerReference::game)
            .thenComparing(PlayerReference::platform, PLATFORM_ORDER).thenComparing(PlayerReference::playerId);
    private static final Comparator<QueueKey> QUEUE_ORDER = Comparator.comparing(QueueKey::game)
            .thenComparing(QueueKey::platform, PLATFORM_ORDER).thenComparing(QueueKey::queueId);
    private static final Comparator<Match> MATCH_ORDER = Comparator.comparingLong(Match::startedAtEpochSeconds)
            .thenComparing(Match::id);

    public record Request(List<MatchHistory> histories, Integer minimumRunLength, Integer simulations) {}

    public record Result(int minimumRunLength, int simulations, List<QueueComparison> queues, String methodology) {}

    public record QueueComparison(Game game, String platform, String queueId, int scoredMatches, int eligiblePlayers,
                                  int excludedShortHistories, RunComparison winRuns, RunComparison lossRuns,
                                  RunComparison alternatingRuns) {}

    public record RunComparison(int observed, Double expected, Integer nullLower95, Integer nullUpper95) {}

    public Result analyze(Request request) {
        if (request == null || request.histories() == null || request.histories().isEmpty()
                || request.histories().size() > MAX_HISTORIES) {
            throw new IllegalArgumentException("Provide 1 to 250 player match histories");
        }
        int threshold = request.minimumRunLength() == null ? 5 : request.minimumRunLength();
        int simulations = request.simulations() == null ? 500 : request.simulations();
        if (threshold < 2 || threshold > 20 || simulations < 100 || simulations > 1000) {
            throw new IllegalArgumentException("Choose a minimum run length of 2 to 20 and 100 to 1000 simulations");
        }

        var histories = validatedHistories(request.histories());
        var queues = new TreeMap<QueueKey, QueueTally>(QUEUE_ORDER);
        var random = new SplittableRandom(SEED);
        for (var entry : histories.entrySet()) {
            var player = entry.getKey();
            var outcomes = new TreeMap<String, List<Match.Outcome>>();
            for (Match match : entry.getValue()) {
                var scored = outcomes.computeIfAbsent(match.queueId(), ignored -> new ArrayList<>());
                if (match.outcome() != Match.Outcome.OTHER) {
                    scored.add(match.outcome());
                }
            }
            for (var queue : outcomes.entrySet()) {
                var key = new QueueKey(player.game(), player.platform(), queue.getKey());
                var tally = queues.computeIfAbsent(key, ignored -> new QueueTally(simulations));
                boolean[] sequence = new boolean[queue.getValue().size()];
                for (int index = 0; index < sequence.length; index++) {
                    sequence[index] = queue.getValue().get(index) == Match.Outcome.WIN;
                }
                tally.add(sequence, threshold, random);
            }
        }
        return new Result(threshold, simulations, queues.entrySet().stream()
                .map(entry -> entry.getValue().report(entry.getKey())).toList(),
                "Each qualifying maximal run counts once. Unscored games are skipped. The baseline shuffles each "
                        + "player's scored outcomes independently within a queue, preserving their observed wins and "
                        + "losses. The bounds describe the middle 95% of simulated counts under that baseline. The "
                        + "shuffles do not preserve shared match outcomes, time trends or gaps in the observed data, "
                        + "so they serve as a reference rather than a test of the matchmaking system.");
    }

    private static TreeMap<PlayerReference, List<Match>> validatedHistories(List<MatchHistory> histories) {
        var ordered = new TreeMap<PlayerReference, List<Match>>(PLAYER_ORDER);
        int remaining = MAX_MATCHES;
        for (MatchHistory history : histories) {
            if (history == null || history.player() == null || history.player().game() == null
                    || history.player().playerId() == null || history.player().playerId().isBlank()
                    || history.matches() == null) {
                throw new IllegalArgumentException("Each history needs a game, player ID and match list");
            }
            if (history.matches().size() > remaining) {
                throw new IllegalArgumentException("Provide no more than 10000 match records");
            }
            remaining -= history.matches().size();
            var ids = new HashSet<String>();
            for (Match match : history.matches()) {
                if (match == null || match.id() == null || match.id().isBlank() || match.startedAtEpochSeconds() < 0
                        || match.queueId() == null || match.queueId().isBlank() || match.outcome() == null) {
                    throw new IllegalArgumentException("Each match needs an ID, timestamp, queue and outcome");
                }
                if (!ids.add(match.id())) {
                    throw new IllegalArgumentException("A player history contains a duplicate match ID");
                }
            }
            if (ordered.putIfAbsent(history.player(), history.matches().stream().sorted(MATCH_ORDER).toList()) != null) {
                throw new IllegalArgumentException("Provide a single history for each player, game and platform");
            }
        }
        return ordered;
    }

    private static void shuffle(boolean[] sequence, SplittableRandom random) {
        for (int index = sequence.length - 1; index > 0; index--) {
            int other = random.nextInt(index + 1);
            boolean value = sequence[index];
            sequence[index] = sequence[other];
            sequence[other] = value;
        }
    }

    private static Runs runs(boolean[] sequence, int threshold) {
        int wins = 0;
        int losses = 0;
        int alternating = 0;
        int sameLength = 1;
        int alternatingLength = 1;
        for (int index = 1; index < sequence.length; index++) {
            if (sequence[index] == sequence[index - 1]) {
                sameLength++;
                alternatingLength = 1;
            } else {
                sameLength = 1;
                alternatingLength++;
            }
            if (sameLength == threshold) {
                if (sequence[index]) {
                    wins++;
                } else {
                    losses++;
                }
            }
            if (alternatingLength == threshold) {
                alternating++;
            }
        }
        return new Runs(wins, losses, alternating);
    }

    private record QueueKey(Game game, String platform, String queueId) {}

    private record Runs(int wins, int losses, int alternating) {}

    private static final class QueueTally {
        private final int simulations;
        private int[] winSamples;
        private int[] lossSamples;
        private int[] alternatingSamples;
        private int scoredMatches;
        private int eligiblePlayers;
        private int excludedShortHistories;
        private int winRuns;
        private int lossRuns;
        private int alternatingRuns;

        private QueueTally(int simulations) {
            this.simulations = simulations;
        }

        private void add(boolean[] sequence, int threshold, SplittableRandom random) {
            scoredMatches += sequence.length;
            if (sequence.length < threshold) {
                excludedShortHistories++;
                return;
            }
            if (eligiblePlayers == 0) {
                winSamples = new int[simulations];
                lossSamples = new int[simulations];
                alternatingSamples = new int[simulations];
            }
            eligiblePlayers++;
            Runs observed = runs(sequence, threshold);
            winRuns += observed.wins();
            lossRuns += observed.losses();
            alternatingRuns += observed.alternating();
            for (int simulation = 0; simulation < winSamples.length; simulation++) {
                shuffle(sequence, random);
                Runs simulated = runs(sequence, threshold);
                winSamples[simulation] += simulated.wins();
                lossSamples[simulation] += simulated.losses();
                alternatingSamples[simulation] += simulated.alternating();
            }
        }

        private QueueComparison report(QueueKey queue) {
            return new QueueComparison(queue.game(), queue.platform(), queue.queueId(), scoredMatches,
                    eligiblePlayers, excludedShortHistories, compare(winRuns, winSamples), compare(lossRuns, lossSamples),
                    compare(alternatingRuns, alternatingSamples));
        }

        private RunComparison compare(int observed, int[] samples) {
            if (eligiblePlayers == 0) {
                return new RunComparison(observed, null, null, null);
            }
            double mean = (double) Arrays.stream(samples).sum() / samples.length;
            Arrays.sort(samples);
            return new RunComparison(observed, mean, samples[(int) Math.ceil(0.025 * samples.length) - 1],
                    samples[(int) Math.ceil(0.975 * samples.length) - 1]);
        }
    }
}
