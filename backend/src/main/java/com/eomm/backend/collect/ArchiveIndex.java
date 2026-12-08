package com.eomm.backend.collect;

import com.eomm.backend.analyze.RankedSessionAnalysis;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/** Minute-level aggregates derived from match histories before date and patch filters are applied. */
public record ArchiveIndex(String game, String platform, String queueId, long availableFrom, long availableUntil,
                           String publishedAt, String currentPatch, List<Bucket> buckets) {
    public static final String DEADLOCK_KEY = "cohorts/deadlock/ranked/rolling/archive/index-v1.json.gz";
    private static final List<Integer> HORIZONS = List.of(30, 120, 480);
    private static final Comparator<Match> CHRONOLOGICAL = Comparator.comparingLong(Match::startedAtEpochSeconds)
            .thenComparing(Match::id);

    public static long windowStart(long end, long patchStart) {
        return Math.min(Instant.ofEpochSecond(end).minus(7, ChronoUnit.DAYS).getEpochSecond(), patchStart);
    }

    static Instant completedThrough(Instant now) {
        return now.minus(90, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.HOURS);
    }

    public record Bucket(long minute, String patch, long matches, long[] losses, long[] lossWins,
                         long[] wins, long[] winWins, long[] eligibleReturns, long[] returns,
                         long[] sessionMatches, long[] sessionWins) {}
    public record Rate(long eligible, long events, Double rate) {}
    public record Horizon(int minutes, Rate afterWin, Rate afterLoss) {}
    public record Result(String game, String platform, String queueId, long availableFrom, long availableUntil,
                         String publishedAt, String currentPatch, List<String> patches, long start, long end,
                         long matches, Rate afterTwoLosses, Rate otherHistories, List<Rate> byLossStreak,
                         List<Rate> byWinStreak, List<Horizon> returnTiming, List<Rate> sessionPositions) {}

    public Result query(Long requestedStart, Long requestedEnd, String patch) {
        long start = requestedStart == null ? availableFrom : requestedStart;
        long end = requestedEnd == null ? availableUntil : requestedEnd;
        if (start < availableFrom || end > availableUntil || start >= end) {
            throw new IllegalArgumentException("Choose a nonempty date range inside the archive.");
        }
        if (start % 60 != 0 || end % 60 != 0) {
            throw new IllegalArgumentException("Dates must use minute precision.");
        }
        var totals = new Tally(0, "");
        var patches = new TreeSet<String>();
        for (Bucket bucket : buckets) {
            if (!bucket.patch().isBlank()) {
                patches.add(bucket.patch());
            }
            if (bucket.minute() >= start && bucket.minute() < end && (patch == null || patch.equals(bucket.patch()))) {
                totals.add(bucket);
            }
        }
        if (patch != null && !patches.contains(patch)) {
            throw new IllegalArgumentException("That patch is outside the collected archive.");
        }
        var lossStreaks = new ArrayList<Rate>();
        var winStreaks = new ArrayList<Rate>();
        for (int group = 0; group < 4; group++) {
            lossStreaks.add(rate(totals.losses[group], totals.lossWins[group]));
            winStreaks.add(rate(totals.wins[group], totals.winWins[group]));
        }
        var sessionPositions = new ArrayList<Rate>();
        if (totals.hasSessionData) {
            for (int group = 0; group < totals.sessionMatches.length; group++) {
                sessionPositions.add(rate(totals.sessionMatches[group], totals.sessionWins[group]));
            }
        }
        var horizons = new ArrayList<Horizon>();
        for (int i = 0; i < HORIZONS.size(); i++) {
            horizons.add(new Horizon(HORIZONS.get(i),
                    rate(totals.eligibleReturns[2 * i], totals.returns[2 * i]),
                    rate(totals.eligibleReturns[2 * i + 1], totals.returns[2 * i + 1])));
        }
        return new Result(game, platform, queueId, availableFrom, availableUntil, publishedAt, currentPatch,
                List.copyOf(patches), start, end, totals.matches,
                rate(totals.losses[2] + totals.losses[3], totals.lossWins[2] + totals.lossWins[3]),
                rate(totals.losses[0] + totals.losses[1], totals.lossWins[0] + totals.lossWins[1]),
                List.copyOf(lossStreaks), List.copyOf(winStreaks), List.copyOf(horizons), List.copyOf(sessionPositions));
    }

    static ArchiveIndex build(String game, String platform, String queueId, long from, long until, Instant publishedAt,
                              String currentPatch, long observedFrom, List<MatchHistory> histories,
                              Function<Match, String> patchOf, ToLongFunction<Match> endOf) {
        long start = from - Math.floorMod(from, 60);
        long end = until - Math.floorMod(until, 60);
        var minutes = new HashMap<Minute, Tally>();
        var unique = new HashSet<String>();
        for (MatchHistory history : histories) {
            List<Match> ordered = history.matches().stream().sorted(CHRONOLOGICAL).toList();
            int scored = 0;
            int wins = 0;
            int losses = 0;
            int sessionPosition = 0;
            long previousScoredStart = observedFrom;
            boolean sessionObserved = false;
            for (int i = 0; i < ordered.size(); i++) {
                Match match = ordered.get(i);
                if (match.outcome() == Match.Outcome.OTHER) {
                    continue;
                }
                boolean won = match.outcome() == Match.Outcome.WIN;
                long matchStart = match.startedAtEpochSeconds();
                long gap = matchStart - previousScoredStart;
                if (sessionPosition == 0 || gap >= RankedSessionAnalysis.SESSION_GAP_SECONDS) {
                    sessionObserved = gap >= RankedSessionAnalysis.SESSION_GAP_SECONDS;
                    sessionPosition = 0;
                }
                sessionPosition = Math.min(sessionPosition + 1, RankedSessionAnalysis.LAST_POSITION_BUCKET);
                previousScoredStart = matchStart;
                if (inside(match, from, end)) {
                    Tally bucket = tally(minutes, match, patchOf);
                    if (unique.add(match.id())) {
                        bucket.matches++;
                    }
                    if (scored >= 2) {
                        bucket.losses[losses]++;
                        bucket.wins[wins]++;
                        if (won) {
                            bucket.lossWins[losses]++;
                            bucket.winWins[wins]++;
                        }
                    }
                    if (sessionObserved) {
                        bucket.sessionMatches[sessionPosition - 1]++;
                        if (won) {
                            bucket.sessionWins[sessionPosition - 1]++;
                        }
                    }
                    recordReturns(bucket, ordered, i, endOf.applyAsLong(match), end, won);
                }
                scored++;
                wins = won ? Math.min(3, wins + 1) : 0;
                losses = won ? 0 : Math.min(3, losses + 1);
            }
        }
        var buckets = minutes.values().stream().map(Tally::bucket)
                .sorted(Comparator.comparingLong(Bucket::minute).thenComparing(Bucket::patch)).toList();
        return new ArchiveIndex(game, platform, queueId, start, end, publishedAt.toString(), currentPatch, buckets);
    }

    private static boolean inside(Match match, long from, long end) {
        return match.startedAtEpochSeconds() >= from && match.startedAtEpochSeconds() < end;
    }

    private static void recordReturns(Tally bucket, List<Match> history, int index, long finished, long end, boolean won) {
        if (finished <= history.get(index).startedAtEpochSeconds()) {
            return;
        }
        long next = Long.MAX_VALUE;
        if (index + 1 < history.size()) {
            next = history.get(index + 1).startedAtEpochSeconds();
            if (next < finished) {
                return;
            }
        }
        for (int i = 0; i < HORIZONS.size(); i++) {
            long seconds = HORIZONS.get(i) * 60L;
            if (end - finished > seconds) {
                int group = 2 * i + (won ? 0 : 1);
                bucket.eligibleReturns[group]++;
                if (next - finished <= seconds) {
                    bucket.returns[group]++;
                }
            }
        }
    }

    private static Tally tally(Map<Minute, Tally> minutes, Match match, Function<Match, String> patchOf) {
        long minute = match.startedAtEpochSeconds() / 60 * 60;
        String patch = patchOf.apply(match);
        return minutes.computeIfAbsent(new Minute(minute, patch == null ? "" : patch), key -> new Tally(key.at(), key.patch()));
    }

    private static Rate rate(long eligible, long events) {
        return new Rate(eligible, events, eligible == 0 ? null : (double) events / eligible);
    }

    private record Minute(long at, String patch) {}

    private static final class Tally {
        private final long minute;
        private final String patch;
        private long matches;
        private final long[] losses = new long[4];
        private final long[] lossWins = new long[4];
        private final long[] wins = new long[4];
        private final long[] winWins = new long[4];
        private final long[] eligibleReturns = new long[6];
        private final long[] returns = new long[6];
        private final long[] sessionMatches = new long[RankedSessionAnalysis.LAST_POSITION_BUCKET];
        private final long[] sessionWins = new long[RankedSessionAnalysis.LAST_POSITION_BUCKET];
        private boolean hasSessionData;

        Tally(long minute, String patch) {
            this.minute = minute;
            this.patch = patch;
        }

        void add(Bucket other) {
            matches += other.matches();
            add(losses, other.losses());
            add(lossWins, other.lossWins());
            add(wins, other.wins());
            add(winWins, other.winWins());
            add(eligibleReturns, other.eligibleReturns());
            add(returns, other.returns());
            if (other.sessionMatches() != null && other.sessionWins() != null) {
                hasSessionData = true;
                add(sessionMatches, other.sessionMatches());
                add(sessionWins, other.sessionWins());
            }
        }

        private static void add(long[] target, long[] source) {
            for (int i = 0; i < target.length; i++) {
                target[i] += source[i];
            }
        }

        Bucket bucket() {
            return new Bucket(minute, patch, matches, losses, lossWins, wins, winWins, eligibleReturns, returns,
                    sessionMatches, sessionWins);
        }
    }
}
