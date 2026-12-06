package com.eomm.backend.analyze;

import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Groups the next observed ranked outcome by the player's immediately preceding wins. */
public final class RankedWinStreakAnalysis {
    private static final String RANKED_QUEUE = "1:4";
    private static final int MIN_PRIOR_MATCHES = 2;
    private static final int THREE_OR_MORE_WINS = 3;

    public Report analyze(List<MatchHistory> histories) {
        var tallies = new Tally[]{new Tally(), new Tally(), new Tally(), new Tally()};
        int playersWithEligibleMatches = 0;
        for (MatchHistory history : histories) {
            if (history.player().game() != Game.DEADLOCK) {
                continue;
            }
            var matches = history.matches().stream()
                    .filter(match -> RANKED_QUEUE.equals(match.queueId()) && match.outcome() != Match.Outcome.OTHER)
                    .sorted(Comparator.comparingLong(Match::startedAtEpochSeconds).thenComparing(Match::id))
                    .toList();
            if (matches.size() <= MIN_PRIOR_MATCHES) {
                continue;
            }
            playersWithEligibleMatches++;
            var contributed = new boolean[tallies.length];
            int priorWins = 0;
            for (int index = 0; index < matches.size(); index++) {
                boolean won = matches.get(index).outcome() == Match.Outcome.WIN;
                if (index >= MIN_PRIOR_MATCHES) {
                    Tally tally = tallies[priorWins];
                    tally.observations++;
                    if (won) {
                        tally.wins++;
                    }
                    if (!contributed[priorWins]) {
                        tally.players++;
                        contributed[priorWins] = true;
                    }
                }
                priorWins = won ? Math.min(priorWins + 1, THREE_OR_MORE_WINS) : 0;
            }
        }

        var groups = new ArrayList<StreakLength>(tallies.length);
        for (int priorWins = 0; priorWins < tallies.length; priorWins++) {
            Tally tally = tallies[priorWins];
            Double winRate = tally.observations == 0 ? null : (double) tally.wins / tally.observations;
            groups.add(new StreakLength(priorWins, tally.observations, tally.wins, tally.players, winRate));
        }
        return new Report(playersWithEligibleMatches, List.copyOf(groups));
    }

    public record Report(int playersWithEligibleMatches, List<StreakLength> streakLengths) {}

    public record StreakLength(int priorWins, long observations, long wins, int players, Double winRate) {}

    private static final class Tally {
        private long observations;
        private long wins;
        private int players;
    }
}
