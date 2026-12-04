package com.eomm.backend.analyze;

import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class StreakOutcomeAnalyzer {
    public record OutcomeSummary(int matches, int wins, Double winRate, List<String> matchIds) {}

    public record QueueResult(String queueId, OutcomeSummary afterTwoLosses, OutcomeSummary otherHistories) {}

    public record Report(int eligibleMatches, int wins, Double winRate, List<QueueResult> queues) {}

    public Report analyze(List<Match> matches) {
        if (matches == null) {
            throw new IllegalArgumentException("A match list is required");
        }
        var seenIds = new HashSet<String>();
        for (Match match : matches) {
            if (match == null || match.id() == null || match.id().isBlank()
                    || match.queueId() == null || match.queueId().isBlank() || match.outcome() == null
                    || match.startedAtEpochSeconds() < 0) {
                throw new IllegalArgumentException("Each match needs an ID, timestamp, queue and outcome");
            }
            if (!seenIds.add(match.id())) {
                throw new IllegalArgumentException("Match history contains a duplicate match ID");
            }
        }

        Map<String, QueueHistory> byQueue = new TreeMap<>();
        List<Match> ordered = matches.stream()
                .sorted(Comparator.comparingLong(Match::startedAtEpochSeconds).thenComparing(Match::id))
                .toList();
        for (Match match : ordered) {
            QueueHistory queue = byQueue.computeIfAbsent(match.queueId(), ignored -> new QueueHistory());
            if (match.outcome() == Outcome.OTHER) {
                continue;
            }

            if (queue.scoredMatches >= 2) {
                Tally cohort = queue.consecutiveLosses >= 2 ? queue.afterTwoLosses : queue.otherHistories;
                cohort.add(match);
            }
            // The current outcome can only affect eligibility for subsequent matches.
            queue.scoredMatches++;
            queue.consecutiveLosses = match.outcome() == Outcome.LOSS ? queue.consecutiveLosses + 1 : 0;
        }

        List<QueueResult> queues = new ArrayList<>();
        int totalMatches = 0;
        int totalWins = 0;
        for (var entry : byQueue.entrySet()) {
            QueueHistory queue = entry.getValue();
            OutcomeSummary afterTwoLosses = queue.afterTwoLosses.summary();
            queues.add(new QueueResult(entry.getKey(), afterTwoLosses, queue.otherHistories.summary()));
            totalMatches += afterTwoLosses.matches();
            totalWins += afterTwoLosses.wins();
        }
        return new Report(totalMatches, totalWins, winRate(totalMatches, totalWins), List.copyOf(queues));
    }

    private static Double winRate(int matches, int wins) {
        return matches == 0 ? null : (double) wins / matches;
    }

    private static final class QueueHistory {
        private final Tally afterTwoLosses = new Tally();
        private final Tally otherHistories = new Tally();
        private int scoredMatches;
        private int consecutiveLosses;
    }

    private static final class Tally {
        private final List<String> matchIds = new ArrayList<>();
        private int wins;

        private void add(Match match) {
            matchIds.add(match.id());
            if (match.outcome() == Outcome.WIN) {
                wins++;
            }
        }

        private OutcomeSummary summary() {
            return new OutcomeSummary(matchIds.size(), wins, winRate(matchIds.size(), wins), List.copyOf(matchIds));
        }
    }
}
