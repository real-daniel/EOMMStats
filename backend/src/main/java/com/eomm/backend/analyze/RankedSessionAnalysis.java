package com.eomm.backend.analyze;

import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Describes win rates by position within runs of closely spaced, observed ranked starts. */
public final class RankedSessionAnalysis {
    private static final String RANKED_QUEUE_ID = "1:4";
    private static final long SESSION_GAP_SECONDS = Duration.ofMinutes(90).toSeconds();
    private static final int LAST_POSITION_BUCKET = 4;
    private static final Comparator<Match> MATCH_ORDER =
            Comparator.comparingLong(Match::startedAtEpochSeconds).thenComparing(Match::id);

    public Report analyze(List<MatchHistory> histories, long windowStartEpochSeconds) {
        if (windowStartEpochSeconds < 0) {
            throw new IllegalArgumentException("The cohort start must be a nonnegative Unix timestamp");
        }
        long[] counts = new long[LAST_POSITION_BUCKET];
        long[] wins = new long[LAST_POSITION_BUCKET];
        long sessionsObserved = 0;
        long leftCensoredSessions = 0;
        long observations = 0;

        for (MatchHistory history : histories) {
            var ranked = history.matches().stream()
                    .filter(match -> RANKED_QUEUE_ID.equals(match.queueId())
                            && match.outcome() != Match.Outcome.OTHER
                            && match.startedAtEpochSeconds() >= windowStartEpochSeconds)
                    .sorted(MATCH_ORDER)
                    .toList();
            long previousStart = windowStartEpochSeconds;
            boolean countSession = false;
            int position = 0;
            for (Match match : ranked) {
                long start = match.startedAtEpochSeconds();
                if (position == 0 || start - previousStart >= SESSION_GAP_SECONDS) {
                    // The first run may have started before observation began.
                    countSession = start - previousStart >= SESSION_GAP_SECONDS;
                    sessionsObserved++;
                    if (!countSession) {
                        leftCensoredSessions++;
                    }
                    position = 0;
                }
                position = Math.min(position + 1, LAST_POSITION_BUCKET);
                if (countSession) {
                    counts[position - 1]++;
                    observations++;
                    if (match.outcome() == Match.Outcome.WIN) {
                        wins[position - 1]++;
                    }
                }
                previousStart = start;
            }
        }

        var positions = new ArrayList<Position>(LAST_POSITION_BUCKET);
        for (int i = 0; i < LAST_POSITION_BUCKET; i++) {
            Double rate = counts[i] == 0 ? null : (double) wins[i] / counts[i];
            positions.add(new Position(i + 1, counts[i], wins[i], rate));
        }
        return new Report(SESSION_GAP_SECONDS, sessionsObserved, leftCensoredSessions,
                observations, List.copyOf(positions));
    }

    /** Position 4 contains every fourth or later match in an eligible session. */
    public record Position(int position, long observations, long wins, Double winRate) {}

    public record Report(long sessionGapSeconds, long sessionsObserved, long leftCensoredSessions,
                         long observations, List<Position> positions) {}
}
