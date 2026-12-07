package com.eomm.backend.analyze;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Compares observed matchmaking quality during symmetric periods surrounding a patch. */
public final class PatchComparisonEndpoint {
    private static final int HOURS_PER_WEEK = 168;
    private static final int EPOCH_WEEKDAY_OFFSET = 72; // 1970-01-01 was Thursday (Monday = 0).
    private static final String METHOD = "Each metric compares symmetric patch windows within queue and UTC hour of "
            + "week, weighted by the smaller denominator in each shared stratum. Return counts use the same "
            + "follow-up definition and include only observations with sufficient coverage in their period. "
            + "Documented changes and other factors can coincide with a patch.";

    public record Request(long patchAtEpochSeconds, long windowSeconds, List<Observation> matches) {}

    /** Each optional metric is included when the caller provides sufficient evidence for that match. */
    public record Observation(String id, String queueId, long startedAtEpochSeconds, Double lobbyRankSpread,
                              Double favoriteWinProbability, Integer returnEligible, Integer returned) {}

    /** Denominators are matches for rank and probability, and eligible player observations for return rate. */
    public record Contrast(Double before, Double after, Double change, long beforeObservations, long afterObservations,
                           long beforeComparable, long afterComparable, long standardizationWeight,
                           int comparableStrata) {}

    public record QueueResult(String queueId, long beforeMatches, long afterMatches, long beforeReturnMatches,
                              long afterReturnMatches, Contrast lobbyRankSpread,
                              Contrast favoriteWinProbability, Contrast returnRate) {}

    public record Result(long beforeStartInclusive, long patchAtEpochSeconds, long afterEndExclusive,
                         long outsideWindow, List<QueueResult> queues, String methodology) {}

    public Result analyze(Request request) {
        if (request == null || request.matches() == null || request.windowSeconds() <= 0
                || request.patchAtEpochSeconds() < request.windowSeconds()
                || request.patchAtEpochSeconds() > Long.MAX_VALUE - request.windowSeconds()) {
            throw new IllegalArgumentException("A patch time, positive symmetric window and match list are required");
        }
        long patch = request.patchAtEpochSeconds();
        long start = patch - request.windowSeconds();
        long end = patch + request.windowSeconds();
        long outside = 0;
        var ids = new HashSet<String>();
        Map<String, Queue> queues = new TreeMap<>();
        for (Observation match : request.matches()) {
            validate(match);
            if (!ids.add(match.id())) {
                throw new IllegalArgumentException("Duplicate match ID");
            }
            long timestamp = match.startedAtEpochSeconds();
            if (timestamp < start || timestamp >= end) {
                outside++;
                continue;
            }
            int hour = (int) ((timestamp / 3600 + EPOCH_WEEKDAY_OFFSET) % HOURS_PER_WEEK);
            queues.computeIfAbsent(match.queueId(), unused -> new Queue()).add(hour, timestamp < patch, match);
        }
        var results = queues.entrySet().stream().map(entry -> entry.getValue().result(entry.getKey())).toList();
        return new Result(start, patch, end, outside, results, METHOD);
    }

    private static void validate(Observation match) {
        if (match == null || match.id() == null || match.id().isBlank() || match.queueId() == null
                || match.queueId().isBlank() || match.startedAtEpochSeconds() < 0) {
            throw new IllegalArgumentException("Each match needs an ID, queue ID and timestamp");
        }
        Double spread = match.lobbyRankSpread();
        if (spread != null && (!Double.isFinite(spread) || spread < 0)) {
            throw new IllegalArgumentException("Lobby rank spread must be finite and nonnegative");
        }
        Double probability = match.favoriteWinProbability();
        if (probability != null && (!Double.isFinite(probability) || probability < 0.5 || probability > 1)) {
            throw new IllegalArgumentException("Favorite win probability must be between 0.5 and 1");
        }
        Integer eligible = match.returnEligible();
        Integer returned = match.returned();
        if ((eligible != null || returned != null)
                && (eligible == null || returned == null || returned < 0 || eligible < returned)) {
            throw new IllegalArgumentException("Return counts must satisfy 0 <= returned <= eligible");
        }
    }

    private static final class Rate {
        private double mean;
        private long observations;

        private void add(double average, long count) {
            observations += count;
            mean += (average - mean) * ((double) count / observations);
        }
    }

    private static final class Period {
        private long matches;
        private long returnMatches;
        private final Rate spread = new Rate();
        private final Rate favorite = new Rate();
        private final Rate returns = new Rate();

        private void add(Observation match) {
            matches++;
            if (match.lobbyRankSpread() != null) {
                spread.add(match.lobbyRankSpread(), 1);
            }
            if (match.favoriteWinProbability() != null) {
                favorite.add(match.favoriteWinProbability(), 1);
            }
            if (match.returnEligible() != null && match.returnEligible() > 0) {
                returnMatches++;
                returns.add((double) match.returned() / match.returnEligible(), match.returnEligible());
            }
        }
    }

    private record Stratum(Period before, Period after) {}

    private static final class Queue {
        private final Map<Integer, Stratum> strata = new TreeMap<>();

        private void add(int hour, boolean before, Observation match) {
            var stratum = strata.computeIfAbsent(hour, unused -> new Stratum(new Period(), new Period()));
            (before ? stratum.before() : stratum.after()).add(match);
        }

        private QueueResult result(String queue) {
            long beforeMatches = 0;
            long afterMatches = 0;
            long beforeReturnMatches = 0;
            long afterReturnMatches = 0;
            var spread = new WeightedMetric();
            var favorite = new WeightedMetric();
            var returns = new WeightedMetric();
            for (Stratum stratum : strata.values()) {
                Period before = stratum.before();
                Period after = stratum.after();
                beforeMatches += before.matches;
                afterMatches += after.matches;
                beforeReturnMatches += before.returnMatches;
                afterReturnMatches += after.returnMatches;
                spread.add(before.spread, after.spread);
                favorite.add(before.favorite, after.favorite);
                returns.add(before.returns, after.returns);
            }
            return new QueueResult(queue, beforeMatches, afterMatches, beforeReturnMatches, afterReturnMatches,
                    spread.result(), favorite.result(), returns.result());
        }
    }

    private static final class WeightedMetric {
        private long beforeObservations;
        private long afterObservations;
        private long beforeComparable;
        private long afterComparable;
        private long weight;
        private int strata;
        private double beforeMean;
        private double afterMean;

        private void add(Rate before, Rate after) {
            beforeObservations += before.observations;
            afterObservations += after.observations;
            long overlap = Math.min(before.observations, after.observations);
            if (overlap == 0) {
                return;
            }
            beforeComparable += before.observations;
            afterComparable += after.observations;
            weight += overlap;
            strata++;
            double share = (double) overlap / weight;
            beforeMean += (before.mean - beforeMean) * share;
            afterMean += (after.mean - afterMean) * share;
        }

        private Contrast result() {
            return new Contrast(weight == 0 ? null : beforeMean,
                    weight == 0 ? null : afterMean,
                    weight == 0 ? null : afterMean - beforeMean,
                    beforeObservations, afterObservations, beforeComparable, afterComparable, weight, strata);
        }
    }
}
