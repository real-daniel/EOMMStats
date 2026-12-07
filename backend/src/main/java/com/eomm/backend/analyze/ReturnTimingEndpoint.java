package com.eomm.backend.analyze;

import com.eomm.backend.model.Match.Outcome;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

public final class ReturnTimingEndpoint {
    private static final int DEFAULT_FOLLOW_UP_MINUTES = 480;

    public record Request(List<TimedMatch> matches, List<CoverageWindow> coverage, Integer followUpMinutes) {
        public Request(List<TimedMatch> matches, List<CoverageWindow> coverage) {
            this(matches, coverage, null);
        }
    }

    public record TimedMatch(String id, long startedAtEpochSeconds, long endedAtEpochSeconds, Outcome outcome) {}

    public record CoverageWindow(long startedAtEpochSeconds, long endedAtEpochSeconds) {}

    public record OutcomeSummary(int eligibleMatches, int returnedMatches, Double returnRate,
                                 List<String> returnedAnchorIds, List<String> didNotReturnAnchorIds,
                                 int censoredMatches, List<String> censoredAnchorIds) {}

    public record Report(long followUpSeconds, OutcomeSummary afterWin, OutcomeSummary afterLoss) {}

    public Report analyze(Request request) {
        if (request == null || request.matches() == null || request.coverage() == null) {
            throw new IllegalArgumentException("Match and coverage lists are required");
        }
        int minutes = request.followUpMinutes() == null ? DEFAULT_FOLLOW_UP_MINUTES : request.followUpMinutes();
        if (minutes != 30 && minutes != 120 && minutes != 480) {
            throw new IllegalArgumentException("Choose a follow-up window of 30, 120 or 480 minutes");
        }
        long followUpSeconds = Duration.ofMinutes(minutes).toSeconds();

        List<TimedMatch> matches = chronologicalMatches(request.matches());
        List<CoverageWindow> windows = mergedCoverage(request.coverage());
        var wins = new Tally();
        var losses = new Tally();
        int windowIndex = 0;
        for (int index = 0; index < matches.size(); index++) {
            TimedMatch match = matches.get(index);
            if (match.outcome() == Outcome.OTHER) {
                continue;
            }

            Tally tally = match.outcome() == Outcome.WIN ? wins : losses;
            long endedAt = match.endedAtEpochSeconds();
            while (windowIndex < windows.size() && windows.get(windowIndex).endedAtEpochSeconds() < endedAt) {
                windowIndex++;
            }

            // Even a known return is censored when the full window cannot be evaluated uniformly.
            if (windowIndex == windows.size() || !coversFollowUp(windows.get(windowIndex), endedAt, followUpSeconds)) {
                tally.censored.add(match.id());
            } else if (index + 1 < matches.size()
                    && matches.get(index + 1).startedAtEpochSeconds() - endedAt <= followUpSeconds) {
                tally.returned.add(match.id());
            } else {
                tally.didNotReturn.add(match.id());
            }
        }
        return new Report(followUpSeconds, wins.summary(), losses.summary());
    }

    private static boolean coversFollowUp(CoverageWindow window, long endedAt, long followUpSeconds) {
        return window.startedAtEpochSeconds() <= endedAt
                && window.endedAtEpochSeconds() - endedAt >= followUpSeconds;
    }

    private static List<TimedMatch> chronologicalMatches(List<TimedMatch> matches) {
        var ids = new HashSet<String>();
        for (TimedMatch match : matches) {
            if (match == null || match.id() == null || match.id().isBlank() || match.outcome() == null
                    || match.startedAtEpochSeconds() < 0 || match.endedAtEpochSeconds() <= match.startedAtEpochSeconds()) {
                throw new IllegalArgumentException("Each match needs an ID, a valid time range and an outcome");
            }
            if (!ids.add(match.id())) {
                throw new IllegalArgumentException("Match history contains a duplicate match ID");
            }
        }
        List<TimedMatch> ordered = matches.stream().sorted(Comparator.comparingLong(TimedMatch::startedAtEpochSeconds)).toList();
        for (int index = 1; index < ordered.size(); index++) {
            if (ordered.get(index).startedAtEpochSeconds() < ordered.get(index - 1).endedAtEpochSeconds()) {
                throw new IllegalArgumentException("A player's matches cannot overlap");
            }
        }
        return ordered;
    }

    private static List<CoverageWindow> mergedCoverage(List<CoverageWindow> coverage) {
        for (CoverageWindow window : coverage) {
            if (window == null || window.startedAtEpochSeconds() < 0
                    || window.endedAtEpochSeconds() < window.startedAtEpochSeconds()) {
                throw new IllegalArgumentException("Each coverage window needs a valid time range");
            }
        }
        List<CoverageWindow> ordered = coverage.stream()
                .sorted(Comparator.comparingLong(CoverageWindow::startedAtEpochSeconds)).toList();
        var merged = new ArrayList<CoverageWindow>();
        for (CoverageWindow window : ordered) {
            if (!merged.isEmpty() && window.startedAtEpochSeconds() <= merged.getLast().endedAtEpochSeconds()) {
                CoverageWindow previous = merged.removeLast();
                merged.add(new CoverageWindow(previous.startedAtEpochSeconds(),
                        Math.max(previous.endedAtEpochSeconds(), window.endedAtEpochSeconds())));
            } else {
                merged.add(window);
            }
        }
        return merged;
    }

    private static final class Tally {
        private final List<String> returned = new ArrayList<>();
        private final List<String> didNotReturn = new ArrayList<>();
        private final List<String> censored = new ArrayList<>();

        private OutcomeSummary summary() {
            int eligible = returned.size() + didNotReturn.size();
            Double rate = eligible == 0 ? null : (double) returned.size() / eligible;
            return new OutcomeSummary(eligible, returned.size(), rate, List.copyOf(returned),
                    List.copyOf(didNotReturn), censored.size(), List.copyOf(censored));
        }
    }
}
