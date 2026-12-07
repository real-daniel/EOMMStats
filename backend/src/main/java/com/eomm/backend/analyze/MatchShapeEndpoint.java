package com.eomm.backend.analyze;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Measures observed scoreboard patterns and recorded early abandons in two-team matches. */
public final class MatchShapeEndpoint {
    private static final int MAX_MATCHES = 10_000;
    private static final int MAX_CHECKPOINTS = 120;
    private static final int MAX_TEAM_SIZE = 64;

    public record Request(Thresholds thresholds, List<Game> matches) {}

    public record Thresholds(int stompFromSeconds, int stompToSeconds, double stompLeadShare,
                             int comebackAtSeconds, double comebackLeadShare, int earlyExitCutoffSeconds) {}

    public enum Side { TEAM0, TEAM1 }

    /** Null fields indicate unknown data. An abandon time of zero records a participant who did not abandon. */
    public record Game(String matchId, String queueId, Long durationSeconds, Side winner,
                       List<ScoreCheckpoint> checkpoints, Integer expectedTeamSize,
                       List<Long> team0AbandonSeconds, List<Long> team1AbandonSeconds) {}

    /** Both scores must use the same nonnegative cumulative measure throughout the request. */
    public record ScoreCheckpoint(int elapsedSeconds, Long team0Score, Long team1Score) {}

    public record Stomps(int eligibleMatches, int stompMatches, Double rate,
                         int missingWinnerMatches, int endedBeforeCheckpointMatches,
                         int missingScoreMatches) {}

    public record Comebacks(int eligibleMatches, int comebackMatches, Double rate, int noQualifyingLeadMatches,
                            int missingWinnerMatches, int endedBeforeCheckpointMatches, int missingScoreMatches) {}

    public record EarlyExits(int eligibleMatches, int matchesWithEarlyExit, Double rate, int team0EarlyExitMatches,
                             int team1EarlyExitMatches, int playersWithEarlyExit, int incompleteExitLogMatches) {}

    public record Summary(int observedMatches, Stomps stomps, Comebacks comebacks, EarlyExits earlyExits) {}

    public record QueueResult(String queueId, Summary summary) {}

    public record Result(Thresholds thresholds, Summary overall, List<QueueResult> queues) {}

    public Result analyze(Request request) {
        if (request == null || request.matches() == null || request.matches().size() > MAX_MATCHES) {
            throw new IllegalArgumentException("Provide a match list with at most " + MAX_MATCHES + " entries");
        }
        Thresholds thresholds = request.thresholds();
        validateThresholds(thresholds);

        var ids = new HashSet<String>();
        var overall = new Tally();
        var byQueue = new TreeMap<String, Tally>();
        for (Game game : request.matches()) {
            if (game == null || game.matchId() == null || game.matchId().isBlank()
                    || game.queueId() == null || game.queueId().isBlank()) {
                throw new IllegalArgumentException("Each match needs an ID and a queue ID");
            }
            if (!ids.add(game.matchId())) {
                throw new IllegalArgumentException("Match list contains a duplicate match ID");
            }
            Observation observation = observe(game, thresholds);
            overall.add(observation);
            byQueue.computeIfAbsent(game.queueId(), ignored -> new Tally()).add(observation);
        }
        var queues = byQueue.entrySet().stream()
                .map(entry -> new QueueResult(entry.getKey(), entry.getValue().summary()))
                .toList();
        return new Result(thresholds, overall.summary(), queues);
    }

    private static void validateThresholds(Thresholds thresholds) {
        if (thresholds == null || thresholds.stompFromSeconds() <= 0
                || thresholds.stompToSeconds() <= thresholds.stompFromSeconds() || thresholds.comebackAtSeconds() <= 0
                || thresholds.earlyExitCutoffSeconds() <= 0 || !validShare(thresholds.stompLeadShare())
                || !validShare(thresholds.comebackLeadShare())) {
            throw new IllegalArgumentException("Provide positive checkpoints, an increasing stomp interval, "
                    + "and lead shares above zero and at most one");
        }
    }

    private static boolean validShare(double share) {
        return share > 0 && share <= 1;
    }

    private static Observation observe(Game game, Thresholds thresholds) {
        if (game.durationSeconds() != null && game.durationSeconds() <= 0) {
            throw new IllegalArgumentException("Known match duration must be positive");
        }
        Map<Integer, Double> leads = leads(game);
        ScoreObservation stomp = stomp(game, thresholds, leads);
        ScoreObservation comeback = comeback(game, thresholds, leads);

        Integer teamSize = game.expectedTeamSize();
        if (teamSize != null && (teamSize < 1 || teamSize > MAX_TEAM_SIZE)) {
            throw new IllegalArgumentException("Expected team size must be between one and " + MAX_TEAM_SIZE);
        }
        Integer team0 = earlyExits(game.team0AbandonSeconds(), teamSize, game.durationSeconds(),
                thresholds.earlyExitCutoffSeconds());
        Integer team1 = earlyExits(game.team1AbandonSeconds(), teamSize, game.durationSeconds(),
                thresholds.earlyExitCutoffSeconds());
        return new Observation(stomp, comeback, team0, team1);
    }

    private static Map<Integer, Double> leads(Game game) {
        var leads = new HashMap<Integer, Double>();
        if (game.checkpoints() == null) {
            return leads;
        }
        if (game.checkpoints().size() > MAX_CHECKPOINTS) {
            throw new IllegalArgumentException("Each match may have at most " + MAX_CHECKPOINTS + " checkpoints");
        }
        var seen = new HashSet<Integer>();
        for (ScoreCheckpoint checkpoint : game.checkpoints()) {
            if (checkpoint == null || checkpoint.elapsedSeconds() <= 0
                    || game.durationSeconds() != null && checkpoint.elapsedSeconds() > game.durationSeconds()
                    || checkpoint.team0Score() != null && checkpoint.team0Score() < 0
                    || checkpoint.team1Score() != null && checkpoint.team1Score() < 0) {
                throw new IllegalArgumentException("Checkpoint times must fall within the match and scores must be nonnegative");
            }
            if (!seen.add(checkpoint.elapsedSeconds())) {
                throw new IllegalArgumentException("Match contains duplicate checkpoint times");
            }
            Long team0 = checkpoint.team0Score();
            Long team1 = checkpoint.team1Score();
            if (team0 != null && team1 != null && (team0 > 0 || team1 > 0)) {
                leads.put(checkpoint.elapsedSeconds(), (team0 - team1) / ((double) team0 + team1));
            }
        }
        return leads;
    }

    private static ScoreObservation stomp(Game game, Thresholds thresholds, Map<Integer, Double> leads) {
        if (game.winner() == null) {
            return ScoreObservation.MISSING_WINNER;
        }
        if (game.durationSeconds() != null && game.durationSeconds() < thresholds.stompToSeconds()) {
            return ScoreObservation.ENDED_BEFORE_CHECKPOINT;
        }
        Double first = leads.get(thresholds.stompFromSeconds());
        Double last = leads.get(thresholds.stompToSeconds());
        if (first == null || last == null) {
            return ScoreObservation.MISSING_SCORE;
        }
        boolean sustained = winnerLead(game.winner(), first) >= thresholds.stompLeadShare()
                && winnerLead(game.winner(), last) >= thresholds.stompLeadShare();
        return sustained ? ScoreObservation.OCCURRED : ScoreObservation.DID_NOT_OCCUR;
    }

    private static ScoreObservation comeback(Game game, Thresholds thresholds, Map<Integer, Double> leads) {
        if (game.winner() == null) {
            return ScoreObservation.MISSING_WINNER;
        }
        if (game.durationSeconds() != null && game.durationSeconds() < thresholds.comebackAtSeconds()) {
            return ScoreObservation.ENDED_BEFORE_CHECKPOINT;
        }
        Double lead = leads.get(thresholds.comebackAtSeconds());
        if (lead == null) {
            return ScoreObservation.MISSING_SCORE;
        }
        if (Math.abs(lead) < thresholds.comebackLeadShare()) {
            return ScoreObservation.NO_QUALIFYING_LEAD;
        }
        return winnerLead(game.winner(), lead) < 0 ? ScoreObservation.OCCURRED : ScoreObservation.DID_NOT_OCCUR;
    }

    private static double winnerLead(Side winner, double team0Lead) {
        return winner == Side.TEAM0 ? team0Lead : -team0Lead;
    }

    private static Integer earlyExits(List<Long> times, Integer teamSize, Long duration, int cutoff) {
        if (times == null) {
            return null;
        }
        if (times.size() > MAX_TEAM_SIZE || teamSize != null && times.size() > teamSize) {
            throw new IllegalArgumentException("Exit roster is larger than the expected team size");
        }
        boolean complete = teamSize != null && times.size() == teamSize;
        int exits = 0;
        for (Long elapsed : times) {
            if (elapsed == null) {
                complete = false;
            } else if (elapsed < 0 || duration != null && elapsed > duration) {
                throw new IllegalArgumentException("Abandon times must fall within the match");
            } else if (elapsed > 0 && elapsed <= cutoff) {
                exits++;
            }
        }
        return complete ? exits : null;
    }

    private enum ScoreObservation {
        OCCURRED, DID_NOT_OCCUR, NO_QUALIFYING_LEAD, MISSING_WINNER, ENDED_BEFORE_CHECKPOINT, MISSING_SCORE
    }

    private record Observation(ScoreObservation stomp, ScoreObservation comeback, Integer team0, Integer team1) {}

    private static final class ScoreTally {
        private int events;
        private int eligible;
        private int noQualifyingLead;
        private int missingWinner;
        private int endedBeforeCheckpoint;
        private int missingScore;

        private void add(ScoreObservation observation) {
            switch (observation) {
                case OCCURRED -> {
                    events++;
                    eligible++;
                }
                case DID_NOT_OCCUR -> eligible++;
                case NO_QUALIFYING_LEAD -> noQualifyingLead++;
                case MISSING_WINNER -> missingWinner++;
                case ENDED_BEFORE_CHECKPOINT -> endedBeforeCheckpoint++;
                case MISSING_SCORE -> missingScore++;
            }
        }
    }

    private static final class Tally {
        private final ScoreTally stomps = new ScoreTally();
        private final ScoreTally comebacks = new ScoreTally();
        private int matches;
        private int exitEligible;
        private int earlyExitMatches;
        private int team0EarlyExitMatches;
        private int team1EarlyExitMatches;
        private int playersWithEarlyExit;

        private void add(Observation observation) {
            matches++;
            stomps.add(observation.stomp());
            comebacks.add(observation.comeback());
            if (observation.team0() != null && observation.team1() != null) {
                exitEligible++;
                int total = observation.team0() + observation.team1();
                playersWithEarlyExit += total;
                if (total > 0) {
                    earlyExitMatches++;
                }
                if (observation.team0() > 0) {
                    team0EarlyExitMatches++;
                }
                if (observation.team1() > 0) {
                    team1EarlyExitMatches++;
                }
            }
        }

        private Summary summary() {
            return new Summary(matches,
                    new Stomps(stomps.eligible, stomps.events, rate(stomps.events, stomps.eligible),
                            stomps.missingWinner, stomps.endedBeforeCheckpoint, stomps.missingScore),
                    new Comebacks(comebacks.eligible, comebacks.events, rate(comebacks.events, comebacks.eligible),
                            comebacks.noQualifyingLead, comebacks.missingWinner,
                            comebacks.endedBeforeCheckpoint, comebacks.missingScore),
                    new EarlyExits(exitEligible, earlyExitMatches, rate(earlyExitMatches, exitEligible),
                            team0EarlyExitMatches, team1EarlyExitMatches, playersWithEarlyExit, matches - exitEligible));
        }

        private static Double rate(int events, int eligible) {
            return eligible == 0 ? null : (double) events / eligible;
        }
    }
}
