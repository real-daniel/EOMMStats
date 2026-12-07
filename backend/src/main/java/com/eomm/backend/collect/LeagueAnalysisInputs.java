package com.eomm.backend.collect;

import com.eomm.backend.analyze.LobbyDifficultyEndpoint;
import com.eomm.backend.analyze.LobbyPatternsEndpoint;
import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.eomm.backend.analyze.PatchComparisonEndpoint;
import com.eomm.backend.analyze.ReturnTimingEndpoint;
import com.eomm.backend.analyze.ReturnTimingEndpoint.CoverageWindow;
import com.eomm.backend.analyze.ReturnTimingEndpoint.TimedMatch;
import com.eomm.backend.analyze.SessionMatchmakingEndpoint;
import com.eomm.backend.analyze.StreakBaselineEndpoint;
import com.eomm.backend.analyze.TeammateLuckEndpoint;
import com.eomm.backend.collect.LeagueRankedSample.ObservedMatch;
import com.eomm.backend.collect.LeagueRankedSample.Participant;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.Match.Outcome;
import com.eomm.backend.model.MatchHistory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Same request contracts as the existing analysis endpoints, populated from Riot evidence. */
public record LeagueAnalysisInputs(LobbyDifficultyEndpoint.Request lobbyDifficulty, TeammateLuckEndpoint.Request teammateLuck,
                                   StreakBaselineEndpoint.Request streakBaseline, List<PlayerReturnTiming> returnTiming,
                                   MatchShapeEndpoint.Request matchShape, PatchComparisonEndpoint.Request patchComparison,
                                   SessionMatchmakingEndpoint.Request sessionMatchmaking,
                                   LobbyPatternsEndpoint.Request lobbyPatterns) {
    private static final int PRIOR_GAMES = 10;
    private static final int PATCH_FOLLOW_UP_MINUTES = 30;

    public record PlayerReturnTiming(String playerId, List<ReturnTimingEndpoint.Request> horizons) {}

    static LeagueAnalysisInputs from(LeagueRankedSample sample, Long patchAt, Long patchWindow,
                                     LeagueRankSnapshots rankSnapshots) {
        var matches = new HashMap<String, ObservedMatch>();
        var prior = new HashMap<String, List<PriorGame>>();
        var ranks = new HashMap<String, Ranks>();
        for (ObservedMatch match : sample.matches()) {
            matches.put(match.id(), match);
            ranks.put(match.id(), Ranks.atMatch(sample, match, rankSnapshots));
            indexPriorGames(prior, match, match.team0(), true);
            indexPriorGames(prior, match, match.team1(), false);
        }

        long sessionStart = sample.seeds().stream().map(LeagueRankedSample.SeedHistory::observedStartInclusive)
                .filter(Objects::nonNull).mapToLong(Long::longValue).max().orElse(sample.endExclusive());
        var difficulty = new ArrayList<LobbyDifficultyEndpoint.PlayerHistory>();
        var patterns = new ArrayList<LobbyPatternsEndpoint.PlayerHistory>();
        var sessions = new ArrayList<SessionMatchmakingEndpoint.PlayerHistory>();
        var histories = new ArrayList<MatchHistory>();
        var timings = new ArrayList<PlayerReturnTiming>();
        var luck = new LinkedHashMap<String, TeammateLuckEndpoint.Lobby>();
        var patchReturns = new HashMap<String, ReturnCounts>();
        for (var seed : sample.seeds()) {
            Long coveredFrom = seed.observedStartInclusive();
            if (coveredFrom == null || coveredFrom >= sample.endExclusive()) {
                continue;
            }
            String account = seed.history().player().playerId();
            List<Match> covered = seed.history().matches().stream()
                    .filter(match -> match.startedAtEpochSeconds() >= coveredFrom).toList();
            histories.add(new MatchHistory(seed.history().player(), covered));
            var playerDifficulty = new ArrayList<LobbyDifficultyEndpoint.Observation>();
            var playerPatterns = new ArrayList<LobbyPatternsEndpoint.Assignment>();
            var playerSessions = new ArrayList<SessionMatchmakingEndpoint.Observation>();
            var previousScored = new ArrayList<Match>();
            Set<Long> ambiguousStarts = covered.stream().collect(Collectors.groupingBy(Match::startedAtEpochSeconds,
                            Collectors.counting())).entrySet().stream()
                    .filter(entry -> entry.getValue() > 1).map(Map.Entry::getKey).collect(Collectors.toSet());

            for (Match match : covered) {
                ObservedMatch details = matches.get(match.id());
                Ranks lobbyRanks = ranks.get(match.id());
                boolean team0 = details.team0().stream().anyMatch(player -> player.puuid().equals(account));
                var allies = team0 ? details.team0() : details.team1();
                var enemies = team0 ? details.team1() : details.team0();
                playerDifficulty.add(new LobbyDifficultyEndpoint.Observation(match.id(), match.startedAtEpochSeconds(),
                        details.patch(), match.outcome(), lobbyRanks.byPlayer().get(account),
                        lobbyRanks.forPlayers(allies.stream().filter(player -> !player.puuid().equals(account)).toList()),
                        lobbyRanks.forPlayers(enemies)));
                if (!ambiguousStarts.contains(match.startedAtEpochSeconds())) {
                    playerPatterns.add(new LobbyPatternsEndpoint.Assignment(match.id(), match.queueId(),
                            match.startedAtEpochSeconds(), match.outcome(), LeagueMatchV5.TEAM_SIZE,
                            enemies.stream().map(Participant::puuid).toList(), null, null, lobbyRanks.spread()));
                }
                addTeammateLuck(account, match, allies, enemies, previousScored, matches, prior, luck);
                if (match.startedAtEpochSeconds() >= sessionStart) {
                    playerSessions.add(new SessionMatchmakingEndpoint.Observation(match.id(), match.startedAtEpochSeconds(),
                            match.queueId(), match.outcome(), null));
                }
                if (match.outcome() != Outcome.OTHER) {
                    previousScored.add(match);
                }
            }
            difficulty.add(new LobbyDifficultyEndpoint.PlayerHistory(account, playerDifficulty));
            patterns.add(new LobbyPatternsEndpoint.PlayerHistory(account, playerPatterns));
            sessions.add(new SessionMatchmakingEndpoint.PlayerHistory(account, playerSessions));

            List<TimedMatch> timed = timedMatches(covered, matches);
            if (!timed.isEmpty()) {
                var coverage = List.of(new CoverageWindow(coveredFrom, sample.endExclusive() - 1));
                timings.add(new PlayerReturnTiming(account, List.of(
                        new ReturnTimingEndpoint.Request(timed, coverage, 30),
                        new ReturnTimingEndpoint.Request(timed, coverage, 120),
                        new ReturnTimingEndpoint.Request(timed, coverage, 480))));
                if (patchAt != null) {
                    addPatchReturns(timed, Math.max(coveredFrom, patchAt - patchWindow), patchAt, patchReturns);
                    addPatchReturns(timed, Math.max(coveredFrom, patchAt), patchAt + patchWindow, patchReturns);
                }
            }
        }

        return new LeagueAnalysisInputs(
                new LobbyDifficultyEndpoint.Request(List.copyOf(difficulty), LeagueMatchV5.TEAM_SIZE),
                new TeammateLuckEndpoint.Request(List.copyOf(luck.values()), PRIOR_GAMES),
                histories.isEmpty() ? null : new StreakBaselineEndpoint.Request(List.copyOf(histories), 3, 300),
                List.copyOf(timings),
                new MatchShapeEndpoint.Request(LeagueMatchV5.SHAPE_THRESHOLDS,
                        sample.matches().stream().map(ObservedMatch::shape).toList()),
                patchAt == null ? null : patchRequest(sample, patchAt, patchWindow, patchReturns, ranks),
                sessions.isEmpty() ? null : new SessionMatchmakingEndpoint.Request(List.copyOf(sessions), sessionStart, 24, 90),
                new LobbyPatternsEndpoint.Request(1440, List.copyOf(patterns)));
    }

    private static void addTeammateLuck(String account, Match match, List<Participant> allies, List<Participant> enemies,
                                        List<Match> previous, Map<String, ObservedMatch> matches,
                                        Map<String, List<PriorGame>> prior, Map<String, TeammateLuckEndpoint.Lobby> luck) {
        boolean complete = allies.size() == LeagueMatchV5.TEAM_SIZE && enemies.size() == LeagueMatchV5.TEAM_SIZE;
        if (complete && match.outcome() != Outcome.OTHER) {
            Boolean afterTwoLosses = priorLosses(previous, matches, match.startedAtEpochSeconds());
            var existing = luck.get(match.id());
            if (existing == null || existing.afterTwoLosses() == null && afterTwoLosses != null) {
                List<Participant> teammates = allies.stream().filter(player -> !player.puuid().equals(account)).toList();
                luck.put(match.id(), new TeammateLuckEndpoint.Lobby(match.id(), match.queueId(), LeagueMatchV5.TEAM_SIZE,
                        priorRecords(teammates, prior, match.startedAtEpochSeconds()),
                        priorRecords(enemies, prior, match.startedAtEpochSeconds()), afterTwoLosses));
            }
        }
    }

    private static Boolean priorLosses(List<Match> previous, Map<String, ObservedMatch> matches, long targetStart) {
        if (previous.size() < 2) {
            return null;
        }
        boolean losses = true;
        for (Match match : previous.subList(previous.size() - 2, previous.size())) {
            Long end = matches.get(match.id()).endedAtEpochSeconds();
            if (end == null || end > targetStart) {
                return null;
            }
            losses &= match.outcome() == Outcome.LOSS;
        }
        return losses;
    }

    private static void indexPriorGames(Map<String, List<PriorGame>> byAccount, ObservedMatch match,
                                        List<Participant> team, boolean team0) {
        Outcome outcome = LeagueMatchV5.outcome(match, team0);
        if (match.endedAtEpochSeconds() == null || outcome == Outcome.OTHER) {
            return;
        }
        for (Participant player : team) {
            byAccount.computeIfAbsent(player.puuid(), unused -> new ArrayList<>())
                    .add(new PriorGame(match.endedAtEpochSeconds(), outcome == Outcome.WIN));
        }
    }

    private static List<TeammateLuckEndpoint.PriorRecord> priorRecords(List<Participant> team,
                                                                      Map<String, List<PriorGame>> prior, long before) {
        return team.stream().map(player -> {
            var games = prior.getOrDefault(player.puuid(), List.of());
            int count = 0;
            int wins = 0;
            for (int index = games.size() - 1; index >= 0 && count < PRIOR_GAMES; index--) {
                PriorGame game = games.get(index);
                if (game.endedAt() <= before) {
                    count++;
                    wins += game.won() ? 1 : 0;
                }
            }
            return new TeammateLuckEndpoint.PriorRecord(wins, count);
        }).toList();
    }

    private static List<TimedMatch> timedMatches(List<Match> history, Map<String, ObservedMatch> matches) {
        var timed = new ArrayList<TimedMatch>();
        long previousEnd = 0;
        for (Match match : history) {
            Long endedAt = matches.get(match.id()).endedAtEpochSeconds();
            if (endedAt == null || endedAt <= match.startedAtEpochSeconds() || previousEnd > match.startedAtEpochSeconds()) {
                return List.of();
            }
            timed.add(new TimedMatch(match.id(), match.startedAtEpochSeconds(), endedAt, match.outcome()));
            previousEnd = endedAt;
        }
        return List.copyOf(timed);
    }

    private static void addPatchReturns(List<TimedMatch> timed, long start, long end,
                                        Map<String, ReturnCounts> counts) {
        if (start >= end) {
            return;
        }
        var inPeriod = timed.stream().filter(match -> match.startedAtEpochSeconds() >= start
                && match.startedAtEpochSeconds() < end).toList();
        var result = new ReturnTimingEndpoint().analyze(new ReturnTimingEndpoint.Request(inPeriod,
                List.of(new CoverageWindow(start, end - 1)), PATCH_FOLLOW_UP_MINUTES));
        for (var outcome : List.of(result.afterWin(), result.afterLoss())) {
            outcome.returnedAnchorIds().forEach(id -> counts.computeIfAbsent(id, unused -> new ReturnCounts()).record(true));
            outcome.didNotReturnAnchorIds().forEach(id -> counts.computeIfAbsent(id, unused -> new ReturnCounts()).record(false));
        }
    }

    private static PatchComparisonEndpoint.Request patchRequest(LeagueRankedSample sample, long patch, long window,
                                                                 Map<String, ReturnCounts> counts,
                                                                 Map<String, Ranks> ranks) {
        var matches = sample.matches().stream().filter(match -> match.startedAtEpochSeconds() >= patch - window
                        && match.startedAtEpochSeconds() < patch + window)
                .map(match -> {
                    ReturnCounts returns = counts.get(match.id());
                    return new PatchComparisonEndpoint.Observation(match.id(), sample.queueId(), match.startedAtEpochSeconds(),
                            ranks.get(match.id()).spread(), null,
                            returns == null ? null : returns.eligible, returns == null ? null : returns.returned);
                }).toList();
        return new PatchComparisonEndpoint.Request(patch, window, matches);
    }

    private record PriorGame(long endedAt, boolean won) {}

    private record Ranks(Map<String, Integer> byPlayer, Double spread) {
        static Ranks atMatch(LeagueRankedSample sample, ObservedMatch match, LeagueRankSnapshots snapshots) {
            var ranks = new HashMap<String, Integer>();
            int queue = Integer.parseInt(sample.queueId());
            java.util.stream.Stream.concat(match.team0().stream(), match.team1().stream()).forEach(player -> {
                Integer rank = snapshots.rankBefore(sample.platform(), queue, player.puuid(), match.startedAtEpochSeconds());
                if (rank != null) {
                    ranks.put(player.puuid(), rank);
                }
            });
            Double spread = null;
            if (ranks.size() == 2 * LeagueMatchV5.TEAM_SIZE
                    && match.team0().size() == LeagueMatchV5.TEAM_SIZE && match.team1().size() == LeagueMatchV5.TEAM_SIZE) {
                var range = ranks.values().stream().mapToInt(Integer::intValue).summaryStatistics();
                spread = (double) (range.getMax() - range.getMin());
            }
            return new Ranks(ranks, spread);
        }

        List<Integer> forPlayers(List<Participant> players) {
            return players.stream().map(player -> byPlayer.get(player.puuid())).toList();
        }
    }

    private static final class ReturnCounts {
        int eligible;
        int returned;

        void record(boolean didReturn) {
            eligible++;
            returned += didReturn ? 1 : 0;
        }
    }
}
