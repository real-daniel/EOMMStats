package com.eomm.backend.collect;

import com.eomm.backend.analyze.LobbyDifficultyEndpoint;
import com.eomm.backend.analyze.LobbyPatternsEndpoint;
import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.eomm.backend.analyze.PatchComparisonEndpoint;
import com.eomm.backend.analyze.ReturnTimingEndpoint;
import com.eomm.backend.analyze.SessionMatchmakingEndpoint;
import com.eomm.backend.analyze.StreakBaselineEndpoint;
import com.eomm.backend.analyze.TeammateLuckEndpoint;
import com.eomm.backend.collect.RankedMatchEvidence.Lobby;
import com.eomm.backend.collect.RankedMatchEvidence.Participant;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.model.MatchHistory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Adapts a bounded slice of the rolling collection to the same services used by the analysis API. */
final class RollingMatchmakingAnalyses {
    private static final String QUEUE = DeadlockCohortCollector.QUEUE;
    private static final int PRIOR_GAMES = 10;
    private static final int PATCH_FOLLOW_UP_SECONDS = 1800;
    private static final Comparator<Match> MATCH_ORDER = Comparator.comparingLong(Match::startedAtEpochSeconds)
            .thenComparing(Match::id);

    private final RankedMatchEvidence evidence;
    private final long patch;
    private final Map<String, List<Match>> priorMatches = new HashMap<>();
    private final Map<String, Double> team0Forecasts = new HashMap<>();
    private final PatchComparisonEndpoint.Result patchComparison;

    RollingMatchmakingAnalyses(RankedMatchEvidence evidence, long patch, long patchWindow,
                              List<String> patchIds, List<DeadlockRollingCollector.Hour> hours) {
        this.evidence = evidence;
        this.patch = patch;
        Set<String> rosterAccounts = new HashSet<>();
        for (Lobby lobby : evidence.lobbies()) {
            Stream.concat(lobby.team0().stream(), lobby.team1().stream())
                    .forEach(player -> rosterAccounts.add(player.account()));
        }
        for (var hour : hours) {
            for (MatchHistory history : hour.sample().histories()) {
                String account = history.player().playerId();
                if (rosterAccounts.contains(account)) {
                    priorMatches.computeIfAbsent(account, unused -> new ArrayList<>()).addAll(history.matches());
                }
            }
        }
        priorMatches.values().forEach(matches -> matches.sort(MATCH_ORDER));
        calibrateForecasts();
        patchComparison = patchWindow > 0 ? comparePatch(patchWindow, patchIds) : null;
    }

    static List<MatchHistory> panel(List<MatchHistory> histories) {
        var selected = new ArrayList<MatchHistory>();
        int matches = 0;
        for (MatchHistory history : histories.stream().filter(history -> history.matches().size() >= 3)
                .sorted(Comparator.comparing(history -> history.player().playerId(), RankedMatchEvidence.SAMPLE_ORDER))
                .limit(200).toList()) {
            if (matches + history.matches().size() <= 10_000) {
                selected.add(new MatchHistory(history.player(), history.matches().stream().sorted(MATCH_ORDER).toList()));
                matches += history.matches().size();
            }
        }
        return selected;
    }

    Report analyze(DeadlockRollingCollector.Range range, List<MatchHistory> panel, List<String> shapeIds) {
        long start = range.start().getEpochSecond();
        long end = range.end().getEpochSecond();
        var difficulty = new ArrayList<LobbyDifficultyEndpoint.PlayerHistory>();
        var patterns = new ArrayList<LobbyPatternsEndpoint.PlayerHistory>();
        var session = new ArrayList<SessionMatchmakingEndpoint.PlayerHistory>();
        // One focal observation per distinct lobby for teammate luck.
        var luck = new LinkedHashMap<String, TeammateLuckEndpoint.Lobby>();
        var timed = new ArrayList<List<ReturnTimingEndpoint.TimedMatch>>();
        int observations = 0;
        int rosterObservations = 0;
        for (MatchHistory history : panel) {
            String account = history.player().playerId();
            var playerDifficulty = new ArrayList<LobbyDifficultyEndpoint.Observation>();
            var playerPatterns = new ArrayList<LobbyPatternsEndpoint.Assignment>();
            var playerSessions = new ArrayList<SessionMatchmakingEndpoint.Observation>();
            var games = new ArrayList<ReturnTimingEndpoint.TimedMatch>();
            long lastEnd = 0;
            boolean completeTiming = true;
            int losses = 0;
            int prior = 0;
            for (Match match : history.matches()) {
                observations++;
                long began = match.startedAtEpochSeconds();
                long finished = evidence.end(match.id());
                if (finished <= began || lastEnd > began) {
                    completeTiming = false;
                } else {
                    games.add(new ReturnTimingEndpoint.TimedMatch(match.id(), began, finished, match.outcome()));
                    lastEnd = finished;
                }
                var roster = roster(evidence.lobby(match.id()), account);
                Integer rank = roster == null ? null : roster.player().rank();
                var allies = roster == null ? List.<Participant>of() : roster.teammates();
                var rivals = roster == null ? List.<Participant>of() : roster.opponents();
                if (roster != null) {
                    rosterObservations++;
                }
                playerDifficulty.add(new LobbyDifficultyEndpoint.Observation(match.id(), began,
                        began >= patch ? Long.toString(patch) : null, match.outcome(), rank, ranks(allies), ranks(rivals)));
                playerPatterns.add(new LobbyPatternsEndpoint.Assignment(match.id(), QUEUE, began, match.outcome(),
                        RankedMatchEvidence.TEAM_SIZE, rivals.stream().map(Participant::account).toList(),
                        null, null, roster == null ? null : roster.lobby().rankSpread()));
                playerSessions.add(new SessionMatchmakingEndpoint.Observation(match.id(), began, QUEUE, match.outcome(),
                        forecast(roster)));
                if (!luck.containsKey(match.id())) {
                    luck.put(match.id(), new TeammateLuckEndpoint.Lobby(match.id(), QUEUE, RankedMatchEvidence.TEAM_SIZE,
                            priorRecords(allies, began), priorRecords(rivals, began), prior < 2 ? null : losses >= 2));
                }
                losses = match.outcome() == Outcome.LOSS ? losses + 1 : 0;
                prior++;
            }
            difficulty.add(new LobbyDifficultyEndpoint.PlayerHistory(account, playerDifficulty));
            patterns.add(new LobbyPatternsEndpoint.PlayerHistory(account, playerPatterns));
            session.add(new SessionMatchmakingEndpoint.PlayerHistory(account, playerSessions));
            if (completeTiming) {
                timed.add(games);
            }
        }
        var shapes = shapeIds.stream().map(evidence::lobby).filter(java.util.Objects::nonNull).map(Lobby::shape).toList();
        return new Report(
                new Coverage(panel.size(), observations, rosterObservations, timed.size(), shapeIds.size(),
                        evidence.failedBatches()),
                new LobbyDifficultyEndpoint().analyze(new LobbyDifficultyEndpoint.Request(difficulty)),
                teammateLuck(new TeammateLuckEndpoint.Request(List.copyOf(luck.values()), PRIOR_GAMES)),
                panel.isEmpty() ? null : new StreakBaselineEndpoint().analyze(
                        new StreakBaselineEndpoint.Request(panel, 3, 300)),
                returnTiming(timed, start, end),
                new MatchShapeEndpoint().analyze(new MatchShapeEndpoint.Request(RankedMatchEvidence.SHAPE_THRESHOLDS, shapes)),
                patchComparison,
                session.isEmpty() ? null : new SessionMatchmakingEndpoint().analyze(
                        new SessionMatchmakingEndpoint.Request(session, start, 24, 90)),
                new LobbyPatternsEndpoint().analyze(new LobbyPatternsEndpoint.Request(1440, patterns)));
    }

    private static List<Integer> ranks(List<Participant> players) {
        return players.stream().map(Participant::rank).toList();
    }

    private static Roster roster(Lobby lobby, String account) {
        if (lobby == null || !lobby.completeRoster()) {
            return null;
        }
        for (boolean team0 : List.of(true, false)) {
            var team = team0 ? lobby.team0() : lobby.team1();
            for (Participant player : team) {
                if (player.account().equals(account)) {
                    return new Roster(lobby, team0, player, team.stream().filter(p -> !p.equals(player)).toList(),
                            team0 ? lobby.team1() : lobby.team0());
                }
            }
        }
        return null;
    }

    private List<TeammateLuckEndpoint.PriorRecord> priorRecords(List<Participant> players, long before) {
        return players.stream().map(player -> {
            var matches = priorMatches.getOrDefault(player.account(), List.of());
            int games = 0;
            int wins = 0;
            for (int index = firstMatchAtOrAfter(matches, before) - 1; index >= 0 && games < PRIOR_GAMES; index--) {
                Match match = matches.get(index);
                long finished = evidence.end(match.id());
                if (finished > match.startedAtEpochSeconds() && finished <= before) {
                    games++;
                    wins += match.outcome() == Outcome.WIN ? 1 : 0;
                }
            }
            return new TeammateLuckEndpoint.PriorRecord(wins, games);
        }).toList();
    }

    static Luck teammateLuck(TeammateLuckEndpoint.Request input) {
        var report = new TeammateLuckEndpoint().analyze(input);
        var queue = report.queues().isEmpty() ? null : report.queues().getFirst();
        return new Luck(report.priorGames(), queue == null ? 0 : queue.matches(),
                queue == null ? 0 : queue.comparableMatches(), queue == null ? null : queue.meanWinRateGap(),
                report.cohortComparisons());
    }

    private static List<ReturnHorizon> returnTiming(List<List<ReturnTimingEndpoint.TimedMatch>> histories,
                                                    long start, long end) {
        var horizons = new ArrayList<ReturnHorizon>();
        var coverage = List.of(new ReturnTimingEndpoint.CoverageWindow(start, end));
        for (int minutes : List.of(30, 120, 480)) {
            horizons.add(aggregateReturns(minutes, histories.stream()
                    .map(matches -> new ReturnTimingEndpoint.Request(matches, coverage, minutes)).toList()));
        }
        return horizons;
    }

    static ReturnHorizon aggregateReturns(int minutes, List<ReturnTimingEndpoint.Request> requests) {
        var endpoint = new ReturnTimingEndpoint();
        int winEligible = 0, winReturned = 0, winCensored = 0;
        int lossEligible = 0, lossReturned = 0, lossCensored = 0;
        for (var request : requests) {
            var report = endpoint.analyze(request);
            winEligible += report.afterWin().eligibleMatches();
            winReturned += report.afterWin().returnedMatches();
            winCensored += report.afterWin().censoredMatches();
            lossEligible += report.afterLoss().eligibleMatches();
            lossReturned += report.afterLoss().returnedMatches();
            lossCensored += report.afterLoss().censoredMatches();
        }
        return new ReturnHorizon(minutes, new Returns(winEligible, winReturned, winCensored),
                new Returns(lossEligible, lossReturned, lossCensored));
    }

    private Double forecast(Roster roster) {
        if (roster == null) {
            return null;
        }
        Double team0 = team0Forecasts.get(roster.lobby().id());
        if (team0 == null || roster.team0()) {
            return team0;
        }
        return 1 - team0;
    }

    private void calibrateForecasts() {
        var observations = evidence.lobbies().stream()
                .filter(lobby -> lobby.hasRanks() && lobby.winner() != null && evidence.end(lobby.id()) > lobby.start())
                .sorted(Comparator.comparingLong(Lobby::start).thenComparing(Lobby::id)).toList();
        var completed = observations.stream()
                .sorted(Comparator.comparingLong(lobby -> evidence.end(lobby.id()))).toList();
        int[] games = new int[13];
        int[] favoriteWins = new int[games.length];
        int cursor = 0;
        for (Lobby target : observations) {
            while (cursor < completed.size() && evidence.end(completed.get(cursor).id()) <= target.start()) {
                Lobby prior = completed.get(cursor++);
                int gap = prior.team0RankGap();
                if (gap != 0) {
                    int bin = rankGapBin(gap);
                    games[bin]++;
                    if ((gap > 0) == (prior.winner() == MatchShapeEndpoint.Side.TEAM0)) {
                        favoriteWins[bin]++;
                    }
                }
            }
            int gap = target.team0RankGap();
            int bin = rankGapBin(gap);
            if (gap == 0) {
                team0Forecasts.put(target.id(), 0.5);
            } else if (games[bin] >= 30) {
                double favorite = (favoriteWins[bin] + 10.0) / (games[bin] + 20.0);
                team0Forecasts.put(target.id(), gap > 0 ? favorite : 1 - favorite);
            }
        }
    }

    private static int rankGapBin(int combinedGap) {
        return Math.min(12, (Math.abs(combinedGap) + RankedMatchEvidence.TEAM_SIZE - 1) / RankedMatchEvidence.TEAM_SIZE);
    }

    private PatchComparisonEndpoint.Result comparePatch(long window, List<String> ids) {
        var observations = new ArrayList<PatchComparisonEndpoint.Observation>();
        for (String id : ids) {
            Lobby lobby = evidence.lobby(id);
            if (lobby == null || lobby.start() <= 0) {
                continue;
            }
            Double prediction = team0Forecasts.get(id);
            Double favorite = prediction == null ? null : Math.max(prediction, 1 - prediction);
            long end = evidence.end(id);
            long periodEnd = lobby.start() < patch ? patch : patch + window;
            Integer eligible = null;
            Integer returned = null;
            if (lobby.completeRoster() && end > lobby.start() && end + PATCH_FOLLOW_UP_SECONDS < periodEnd) {
                var players = Stream.concat(lobby.team0().stream(), lobby.team1().stream()).toList();
                eligible = players.size();
                returned = 0;
                for (Participant player : players) {
                    var games = priorMatches.getOrDefault(player.account(), List.of());
                    int next = firstMatchAtOrAfter(games, end);
                    if (next < games.size() && games.get(next).startedAtEpochSeconds() <= end + PATCH_FOLLOW_UP_SECONDS) {
                        returned++;
                    }
                }
            }
            observations.add(new PatchComparisonEndpoint.Observation(id, QUEUE, lobby.start(), lobby.rankSpread(),
                    favorite, eligible, returned));
        }
        return new PatchComparisonEndpoint().analyze(new PatchComparisonEndpoint.Request(patch, window, observations));
    }

    private static int firstMatchAtOrAfter(List<Match> matches, long timestamp) {
        int left = 0;
        int right = matches.size();
        while (left < right) {
            int mid = (left + right) >>> 1;
            if (matches.get(mid).startedAtEpochSeconds() < timestamp) {
                left = mid + 1;
            } else {
                right = mid;
            }
        }
        return left;
    }

    private record Roster(Lobby lobby, boolean team0, Participant player, List<Participant> teammates,
                          List<Participant> opponents) {}

    record Coverage(int panelPlayers, int playerMatches, int completeRosterObservations, int timedPlayers,
                    int selectedTimelineMatches, int failedEnrichmentBatches) {}

    record Luck(int priorGames, int matches, int comparableMatches, Double meanWinRateGap,
                List<TeammateLuckEndpoint.CohortComparison> cohortComparisons) {}

    record Returns(int eligible, int returned, int censored) {}

    record ReturnHorizon(int minutes, Returns afterWin, Returns afterLoss) {}

    record Report(Coverage coverage, LobbyDifficultyEndpoint.Result lobbyDifficulty, Luck teammateLuck,
                  StreakBaselineEndpoint.Result streakBaseline, List<ReturnHorizon> returnTiming,
                  MatchShapeEndpoint.Result matchShape, PatchComparisonEndpoint.Result patchComparison,
                  SessionMatchmakingEndpoint.Result sessionMatchmaking, LobbyPatternsEndpoint.Result lobbyPatterns) {}
}
