package com.eomm.backend.analyze;

import com.eomm.backend.model.Match.Outcome;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;

/** Compares lobby forecasts and outcomes after observed breaks and across a session. */
public final class SessionMatchmakingEndpoint {
    private static final int MAX_HISTORIES = 250;
    private static final int MAX_OBSERVATIONS = 10_000;
    private static final int LAST_POSITION_BUCKET = 4;
    private static final Comparator<Observation> ORDER = Comparator.comparingLong(Observation::startedAtEpochSeconds)
            .thenComparing(Observation::matchId);

    public record Request(List<PlayerHistory> histories, Long observationStartEpochSeconds, Integer longBreakHours,
                          Integer sessionGapMinutes) {}

    public record PlayerHistory(String playerId, List<Observation> matches) {}

    public record Observation(String matchId, long startedAtEpochSeconds, String queueId, Outcome outcome,
                              Double expectedWinProbability) {}

    public record Result(long observationStartEpochSeconds, int longBreakHours, int sessionGapMinutes,
                         List<QueueResult> queues, String methodology) {}

    public record QueueResult(String queueId, int players, int observedMatches, int leftCensoredBreakObservations,
                              int leftCensoredSessionObservations, Group firstAfterLongBreak, Group otherMatches,
                              List<Position> positions) {}

    /** Position 4 includes the fourth match and all later matches in the session. */
    public record Position(int position, Group group) {}

    public record Group(int observations, int scoredMatches, int wins, Double winRate, int forecastObservations,
                        Double averageExpectedWinProbability, int pairedObservations, Double pairedWinRateDifference) {}

    public Result analyze(Request request) {
        if (request == null || request.histories() == null || request.histories().isEmpty()
                || request.histories().size() > MAX_HISTORIES) {
            throw new IllegalArgumentException("Provide 1 to 250 player histories");
        }
        if (request.observationStartEpochSeconds() == null || request.observationStartEpochSeconds() < 0) {
            throw new IllegalArgumentException("Provide the start of the observation window as a Unix timestamp");
        }
        long start = request.observationStartEpochSeconds();
        int breakHours = request.longBreakHours() == null ? 24 : request.longBreakHours();
        int sessionMinutes = request.sessionGapMinutes() == null ? 90 : request.sessionGapMinutes();
        if (breakHours < 1 || breakHours > 168 || sessionMinutes < 15 || sessionMinutes > 480
                || breakHours * 60 < sessionMinutes) {
            throw new IllegalArgumentException("Choose a long break of 1 to 168 hours and a session gap of 15 to 480 minutes. The long break must be at least as long as the session gap.");
        }
        long breakSeconds = breakHours * 3600L;
        long sessionSeconds = sessionMinutes * 60L;
        var queues = new TreeMap<String, QueueTally>();
        var seenPlayers = new HashSet<String>();
        int remaining = MAX_OBSERVATIONS;
        for (PlayerHistory history : request.histories()) {
            if (history == null || history.playerId() == null || history.playerId().isBlank() || history.matches() == null) {
                throw new IllegalArgumentException("Each player history needs a player ID and match list");
            }
            if (!seenPlayers.add(history.playerId())) {
                throw new IllegalArgumentException("Provide only one history per player");
            }
            if (history.matches().size() > remaining) {
                throw new IllegalArgumentException("Provide no more than 10000 match records");
            }
            remaining -= history.matches().size();
            var byQueue = new TreeMap<String, List<Observation>>();
            var matchIds = new HashSet<String>();
            for (Observation match : history.matches()) {
                validateMatch(match, start);
                if (!matchIds.add(match.matchId())) {
                    throw new IllegalArgumentException("A player history contains a duplicate match ID");
                }
                byQueue.computeIfAbsent(match.queueId(), ignored -> new ArrayList<>()).add(match);
            }
            byQueue.forEach((queue, matches) -> {
                matches.sort(ORDER);
                queues.computeIfAbsent(queue, ignored -> new QueueTally()).add(matches, start, breakSeconds, sessionSeconds);
            });
        }
        return new Result(start, breakHours, sessionMinutes, queues.entrySet().stream()
                .map(entry -> entry.getValue().result(entry.getKey())).toList(),
                "Gaps use observed match starts within the same queue. Unscored matches can mark activity and advance "
                        + "session positions, but do not count as wins or losses. A first observed start is excluded from "
                        + "the break comparison unless the requested break fits since the observation boundary. An initial "
                        + "session is excluded from the position comparison if its start may precede the window. Forecasts "
                        + "are supplied by the caller and should use only pre-match information. The paired difference is "
                        + "observed win rate minus mean forecast among scored matches with a forecast. Feed gaps and "
                        + "unobserved activity can affect the comparisons.");
    }

    private static void validateMatch(Observation match, long start) {
        if (match == null || match.matchId() == null || match.matchId().isBlank() || match.outcome() == null
                || match.queueId() == null || match.queueId().isBlank() || match.startedAtEpochSeconds() < start) {
            throw new IllegalArgumentException("Each match needs an ID, queue, outcome and timestamp within the observation window");
        }
        Double forecast = match.expectedWinProbability();
        if (forecast != null && (!Double.isFinite(forecast) || forecast < 0 || forecast > 1)) {
            throw new IllegalArgumentException("Expected win probabilities must be between zero and one");
        }
    }

    private static final class QueueTally {
        private final Tally firstAfterLongBreak = new Tally();
        private final Tally otherMatches = new Tally();
        private final Tally[] positions = {new Tally(), new Tally(), new Tally(), new Tally()};
        private int players;
        private int observedMatches;
        private int leftCensoredBreakObservations;
        private int leftCensoredSessionObservations;

        private void add(List<Observation> matches, long start, long breakSeconds, long sessionSeconds) {
            players++;
            observedMatches += matches.size();
            long previous = start;
            boolean knownSessionStart = false;
            int position = 0;
            for (int index = 0; index < matches.size(); index++) {
                Observation match = matches.get(index);
                long gap = match.startedAtEpochSeconds() - previous;
                if (gap >= breakSeconds) {
                    firstAfterLongBreak.add(match);
                } else if (index == 0) {
                    leftCensoredBreakObservations++;
                } else {
                    otherMatches.add(match);
                }
                if (gap >= sessionSeconds) {
                    knownSessionStart = true;
                    position = 0;
                }
                position = Math.min(LAST_POSITION_BUCKET, position + 1);
                if (knownSessionStart) {
                    positions[position - 1].add(match);
                } else {
                    leftCensoredSessionObservations++;
                }
                previous = match.startedAtEpochSeconds();
            }
        }

        private QueueResult result(String queue) {
            var buckets = new ArrayList<Position>(LAST_POSITION_BUCKET);
            for (int index = 0; index < positions.length; index++) {
                buckets.add(new Position(index + 1, positions[index].group()));
            }
            return new QueueResult(queue, players, observedMatches, leftCensoredBreakObservations,
                    leftCensoredSessionObservations, firstAfterLongBreak.group(), otherMatches.group(), List.copyOf(buckets));
        }
    }

    private static final class Tally {
        private int observations;
        private int scored;
        private int wins;
        private int forecasts;
        private double forecastSum;
        private int paired;
        private double residualSum;

        private void add(Observation match) {
            observations++;
            boolean won = match.outcome() == Outcome.WIN;
            boolean scoredMatch = match.outcome() != Outcome.OTHER;
            if (scoredMatch) {
                scored++;
                if (won) {
                    wins++;
                }
            }
            Double forecast = match.expectedWinProbability();
            if (forecast != null) {
                forecasts++;
                forecastSum += forecast;
                if (scoredMatch) {
                    paired++;
                    residualSum += (won ? 1.0 : 0.0) - forecast;
                }
            }
        }

        private Group group() {
            return new Group(observations, scored, wins, average(wins, scored), forecasts,
                    average(forecastSum, forecasts), paired, average(residualSum, paired));
        }

        private static Double average(double total, int count) {
            return count == 0 ? null : total / count;
        }
    }
}
