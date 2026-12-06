package com.eomm.backend.analyze;

import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.model.MatchHistory;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;

/** Compares the next observed ranked match start after scored wins and losses. */
public final class RankedNextMatchAnalysis {
    private static final String RANKED_QUEUE = "1:4";
    private static final long FOLLOW_UP_SECONDS = Duration.ofHours(1).toSeconds();
    private static final String COVERAGE_NOTE =
            "This compares observed ranked match starts, so the hour includes time spent in the first match. "
                    + "Missing provider records or matches excluded from the sample can hide later starts.";

    public Report analyze(List<MatchHistory> histories, long windowEndExclusiveEpochSeconds) {
        if (windowEndExclusiveEpochSeconds <= 0) {
            throw new IllegalArgumentException("The ranked sample needs a positive exclusive end timestamp");
        }
        var wins = new Tally();
        var losses = new Tally();
        for (MatchHistory history : histories) {
            List<Match> matches = history.matches().stream()
                    .filter(match -> RANKED_QUEUE.equals(match.queueId())
                            && match.startedAtEpochSeconds() < windowEndExclusiveEpochSeconds)
                    .sorted(Comparator.comparingLong(Match::startedAtEpochSeconds))
                    .toList();
            long previousStart = windowEndExclusiveEpochSeconds;
            long nextLaterStart = windowEndExclusiveEpochSeconds;
            for (int index = matches.size() - 1; index >= 0; index--) {
                Match match = matches.get(index);
                long start = match.startedAtEpochSeconds();
                if (start < 0 || match.outcome() == null) {
                    throw new IllegalArgumentException("Ranked matches need a valid start time and outcome");
                }
                if (start != previousStart) {
                    nextLaterStart = previousStart;
                    previousStart = start;
                }
                if (match.outcome() == Outcome.OTHER) {
                    continue;
                }
                Tally group = match.outcome() == Outcome.WIN ? wins : losses;
                // A start at the follow-up deadline counts, so the exclusive sample end must be later.
                if (windowEndExclusiveEpochSeconds - start <= FOLLOW_UP_SECONDS) {
                    group.censored++;
                } else {
                    group.eligible++;
                    if (nextLaterStart - start <= FOLLOW_UP_SECONDS) {
                        group.returned++;
                    }
                }
            }
        }
        return new Report(FOLLOW_UP_SECONDS, wins.summary(), losses.summary(), COVERAGE_NOTE);
    }

    public record Report(long followUpSeconds, OutcomeSummary afterWin, OutcomeSummary afterLoss,
                         String coverageNote) {}

    public record OutcomeSummary(long eligible, long returned, long censored, Double returnRate) {}

    private static final class Tally {
        private long eligible;
        private long returned;
        private long censored;

        private OutcomeSummary summary() {
            return new OutcomeSummary(eligible, returned, censored, eligible == 0 ? null : (double) returned / eligible);
        }
    }
}
