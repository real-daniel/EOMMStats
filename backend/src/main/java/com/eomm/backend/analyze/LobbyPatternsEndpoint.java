package com.eomm.backend.analyze;

import com.eomm.backend.model.Match.Outcome;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Describes recurring opponents and party composition in observed two-team assignments. */
public final class LobbyPatternsEndpoint {
    private static final int DEFAULT_LOOKBACK_MINUTES = 1_440;
    private static final int MAX_LOOKBACK_MINUTES = 10_080;
    private static final int MAX_ASSIGNMENTS = 25_000;
    private static final int MAX_TEAM_SIZE = 64;
    private static final int HOURS_PER_BAND = 6;
    private static final long SECONDS_PER_BAND = HOURS_PER_BAND * 3_600L;
    private static final long SECONDS_PER_DAY = 24 * 3_600L;

    public record Request(Integer lookbackMinutes, List<PlayerHistory> players) {}

    public record PlayerHistory(String playerId, List<Assignment> matches) {}

    /** Party sizes are trusted caller observations. A null means party membership is unknown. */
    public record Assignment(String matchId, String queueId, long startedAtEpochSeconds, Outcome outcome,
                             Integer expectedOpponentCount, List<String> opponentAccountIds,
                             Integer ownPartySize, Integer largestOpponentPartySize, Double lobbyRankSpread) {}

    public record RepeatSummary(int eligibleAssignments, int assignmentsWithRepeat, Double repeatRate,
                                int repeatedOpponentSlots, int comparedOpponentSlots,
                                int missingRosterAssignments, int noPriorRosterAssignments) {}

    public enum PartyComparison {
        FOCAL_SOLO_OPPONENTS_SOLO, FOCAL_SOLO_OPPONENT_PREMADE,
        FOCAL_PREMADE_OPPONENTS_SOLO, FOCAL_PREMADE_OPPONENT_PREMADE
    }

    public record PartyGroup(PartyComparison comparison, int assignments, int scoredAssignments, int wins,
                             Double winRate) {}

    public record PartySummary(int knownPartyAssignments, int missingPartyAssignments, List<PartyGroup> groups) {}

    public record RankSpreadSummary(int observedAssignments, Double meanRankSpread, int missingAssignments) {}

    public record Summary(int assignments, int distinctPlayers, RepeatSummary repeatOpponents, PartySummary parties,
                          RankSpreadSummary rankSpread) {}

    public record TimeBand(int fromHourUtc, int untilHourUtc, Summary summary) {}

    public record QueueResult(String queueId, Summary summary, List<TimeBand> utcTimeBands) {}

    public record Result(int lookbackMinutes, Summary overall, List<QueueResult> queues) {}

    public Result analyze(Request request) {
        if (request == null || request.players() == null || request.players().size() > MAX_ASSIGNMENTS) {
            throw new IllegalArgumentException("Provide player histories with at most " + MAX_ASSIGNMENTS + " players");
        }
        int lookback = request.lookbackMinutes() == null ? DEFAULT_LOOKBACK_MINUTES : request.lookbackMinutes();
        if (lookback < 1 || lookback > MAX_LOOKBACK_MINUTES) {
            throw new IllegalArgumentException("Lookback must be between one and " + MAX_LOOKBACK_MINUTES + " minutes");
        }
        var overall = new Tally();
        var queues = new TreeMap<String, QueueTally>();
        var seenPlayers = new HashSet<String>();
        int assignments = 0;
        for (PlayerHistory history : request.players()) {
            if (history == null || history.playerId() == null || history.playerId().isBlank()
                    || history.matches() == null) {
                throw new IllegalArgumentException("Each history needs a player ID and match list");
            }
            if (!seenPlayers.add(history.playerId())) {
                throw new IllegalArgumentException("Provide one history per player");
            }
            if (history.matches().size() > MAX_ASSIGNMENTS - assignments) {
                throw new IllegalArgumentException("Provide at most " + MAX_ASSIGNMENTS + " assignments");
            }
            assignments += history.matches().size();
            analyzePlayer(history, lookback * 60L, overall, queues);
        }
        List<QueueResult> queueResults = queues.entrySet().stream()
                .map(entry -> entry.getValue().summarize(entry.getKey()))
                .toList();
        return new Result(lookback, overall.summary(), queueResults);
    }

    private static void analyzePlayer(PlayerHistory history, long lookbackSeconds, Tally overall,
                                      Map<String, QueueTally> queues) {
        var seenMatches = new HashSet<String>();
        var observations = new ArrayList<PlayerObservation>();
        for (Assignment assignment : history.matches()) {
            if (assignment == null || assignment.matchId() == null || assignment.matchId().isBlank()
                    || assignment.queueId() == null || assignment.queueId().isBlank()
                    || assignment.startedAtEpochSeconds() < 0) {
                throw new IllegalArgumentException("Each assignment needs a match ID, queue ID and nonnegative timestamp");
            }
            if (!seenMatches.add(assignment.matchId())) {
                throw new IllegalArgumentException("A player history contains a duplicate match ID");
            }
            Double spread = assignment.lobbyRankSpread();
            if (spread != null && (!Double.isFinite(spread) || spread < 0)) {
                throw new IllegalArgumentException("Known rank spread must be finite and nonnegative");
            }
            observations.add(new PlayerObservation(assignment, completeRoster(assignment, history.playerId()),
                    partyComparison(assignment)));
        }
        observations.sort(Comparator.comparingLong(observation -> observation.assignment().startedAtEpochSeconds()));
        var historyByQueue = new HashMap<String, OpponentHistory>();
        for (PlayerObservation observation : observations) {
            var assignment = observation.assignment();
            var prior = historyByQueue.computeIfAbsent(assignment.queueId(), ignored -> new OpponentHistory());
            if (prior.lastStart == assignment.startedAtEpochSeconds()) {
                throw new IllegalArgumentException("A player's assignments in the same queue must have distinct start times");
            }
            var repeats = prior.observe(assignment.startedAtEpochSeconds(), observation.fullRoster(), lookbackSeconds);
            var queue = queues.computeIfAbsent(assignment.queueId(), ignored -> new QueueTally());
            overall.add(history.playerId(), repeats, observation.party(), assignment);
            queue.total.add(history.playerId(), repeats, observation.party(), assignment);
            int band = (int) ((assignment.startedAtEpochSeconds() % SECONDS_PER_DAY) / SECONDS_PER_BAND);
            queue.bands[band].add(history.playerId(), repeats, observation.party(), assignment);
        }
    }

    private static List<String> completeRoster(Assignment assignment, String focalPlayer) {
        Integer expected = assignment.expectedOpponentCount();
        if (expected != null && (expected < 1 || expected > MAX_TEAM_SIZE)) {
            throw new IllegalArgumentException("Expected opponent count must be between one and " + MAX_TEAM_SIZE);
        }
        List<String> opponents = assignment.opponentAccountIds();
        if (opponents == null) {
            return null;
        }
        if (opponents.size() > MAX_TEAM_SIZE || expected != null && opponents.size() > expected) {
            throw new IllegalArgumentException("Opponent roster is larger than the expected team size");
        }
        boolean complete = expected != null && opponents.size() == expected;
        var seen = new HashSet<String>();
        for (String opponent : opponents) {
            if (opponent == null) {
                complete = false;
            } else if (opponent.isBlank() || opponent.equals(focalPlayer) || !seen.add(opponent)) {
                throw new IllegalArgumentException("Known opponent IDs must be distinct and exclude the focal player");
            }
        }
        return complete ? opponents : null;
    }

    private static PartyComparison partyComparison(Assignment assignment) {
        Integer own = assignment.ownPartySize();
        Integer opponents = assignment.largestOpponentPartySize();
        Integer expected = assignment.expectedOpponentCount();
        if (own != null && (own < 1 || own > MAX_TEAM_SIZE)
                || opponents != null && (opponents < 1 || opponents > MAX_TEAM_SIZE
                || expected != null && opponents > expected)) {
            throw new IllegalArgumentException("Known party sizes must be positive and fit their roster");
        }
        if (own == null || opponents == null) {
            return null;
        }
        if (own == 1) {
            return opponents == 1 ? PartyComparison.FOCAL_SOLO_OPPONENTS_SOLO : PartyComparison.FOCAL_SOLO_OPPONENT_PREMADE;
        }
        return opponents == 1 ? PartyComparison.FOCAL_PREMADE_OPPONENTS_SOLO : PartyComparison.FOCAL_PREMADE_OPPONENT_PREMADE;
    }

    private static Double rate(int events, int eligible) {
        return eligible == 0 ? null : (double) events / eligible;
    }

    private record PlayerObservation(Assignment assignment, List<String> fullRoster, PartyComparison party) {}

    private enum RepeatEligibility { ELIGIBLE, MISSING_ROSTER, NO_PRIOR_ROSTER }

    private record RepeatObservation(RepeatEligibility eligibility, int repeats, int opponentSlots) {}

    private static final class OpponentHistory {
        private final Map<String, Long> lastSeen = new HashMap<>();
        private long lastStart = -1;
        private long lastCompleteStart = -1;

        private RepeatObservation observe(long start, List<String> opponents, long lookback) {
            lastStart = start;
            if (opponents == null) {
                return new RepeatObservation(RepeatEligibility.MISSING_ROSTER, 0, 0);
            }
            var earliest = start - lookback;
            var eligible = lastCompleteStart >= 0 && lastCompleteStart >= earliest;
            int count = 0;
            for (String opponent : opponents) {
                Long previous = lastSeen.put(opponent, start);
                if (previous != null && previous >= earliest) {
                    count++;
                }
            }
            lastCompleteStart = start;
            return new RepeatObservation(eligible ? RepeatEligibility.ELIGIBLE : RepeatEligibility.NO_PRIOR_ROSTER,
                    count, opponents.size());
        }
    }

    private static final class PartyTally {
        private int assignments;
        private int scored;
        private int wins;

        private void add(Outcome outcome) {
            assignments++;
            if (outcome == Outcome.WIN || outcome == Outcome.LOSS) {
                scored++;
                if (outcome == Outcome.WIN) {
                    wins++;
                }
            }
        }
    }

    private static final class Tally {
        private final Set<String> players = new HashSet<>();
        private final Map<PartyComparison, PartyTally> parties = new EnumMap<>(PartyComparison.class);
        private int assignments;
        private int repeatEligible;
        private int assignmentsWithRepeat;
        private int repeatSlots;
        private int comparedSlots;
        private int missingRoster;
        private int noPriorRoster;
        private int knownParty;
        private int knownRankSpread;
        private double meanRankSpread;

        private void add(String player, RepeatObservation observation, PartyComparison party, Assignment assignment) {
            assignments++;
            players.add(player);
            switch (observation.eligibility()) {
                case ELIGIBLE -> {
                    repeatEligible++;
                    repeatSlots += observation.repeats();
                    comparedSlots += observation.opponentSlots();
                    if (observation.repeats() > 0) {
                        assignmentsWithRepeat++;
                    }
                }
                case MISSING_ROSTER -> missingRoster++;
                case NO_PRIOR_ROSTER -> noPriorRoster++;
            }
            if (party != null) {
                knownParty++;
                parties.computeIfAbsent(party, ignored -> new PartyTally()).add(assignment.outcome());
            }
            if (assignment.lobbyRankSpread() != null) {
                knownRankSpread++;
                meanRankSpread += (assignment.lobbyRankSpread() - meanRankSpread) / knownRankSpread;
            }
        }

        private Summary summary() {
            var groups = parties.entrySet().stream()
                    .map(entry -> new PartyGroup(entry.getKey(), entry.getValue().assignments, entry.getValue().scored,
                            entry.getValue().wins, rate(entry.getValue().wins, entry.getValue().scored)))
                    .toList();
            return new Summary(assignments, players.size(),
                    new RepeatSummary(repeatEligible, assignmentsWithRepeat, rate(assignmentsWithRepeat, repeatEligible),
                            repeatSlots, comparedSlots, missingRoster, noPriorRoster),
                    new PartySummary(knownParty, assignments - knownParty, groups),
                    new RankSpreadSummary(knownRankSpread, knownRankSpread == 0 ? null : meanRankSpread,
                            assignments - knownRankSpread));
        }
    }

    private static final class QueueTally {
        private final Tally total = new Tally();
        private final Tally[] bands = {new Tally(), new Tally(), new Tally(), new Tally()};

        private QueueResult summarize(String queueId) {
            var byTime = new ArrayList<TimeBand>(bands.length);
            for (int index = 0; index < bands.length; index++) {
                byTime.add(new TimeBand(index * HOURS_PER_BAND, (index + 1) * HOURS_PER_BAND, bands[index].summary()));
            }
            return new QueueResult(queueId, total.summary(), List.copyOf(byTime));
        }
    }
}
