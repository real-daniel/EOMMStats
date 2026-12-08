package com.eomm.backend.collect;

import com.eomm.backend.analyze.LobbyDifficultyEndpoint;
import com.eomm.backend.analyze.LobbyPatternsEndpoint;
import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.eomm.backend.analyze.PatchComparisonEndpoint;
import com.eomm.backend.analyze.RankedStreakBenchmark;
import com.eomm.backend.analyze.SessionMatchmakingEndpoint;
import com.eomm.backend.analyze.StreakBaselineEndpoint;
import com.eomm.backend.model.MatchHistory;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Aggregate-only snapshot for the Analysis tab. */
record LeagueDashboardReport(String game, String publishedAt, Sample sample, RankedStreakBenchmark.Report results,
                             RollingMatchmakingAnalyses.Report matchmaking) {
    record Sample(String platform, String queueId, String startInclusive, String endExclusive, int normalizedMatches,
                  int distinctPlayers, long cappedHistories, long remakes, long rankedRosterObservations,
                  int usableTimelines) {}

    LeagueDashboardReport withPatchComparison(PatchComparisonEndpoint.Result patch) {
        var data = matchmaking;
        return new LeagueDashboardReport(game, publishedAt, sample, results,
                new RollingMatchmakingAnalyses.Report(data.coverage(), data.lobbyDifficulty(), data.teammateLuck(),
                        data.streakBaseline(), data.returnTiming(), data.matchShape(), patch, data.sessionMatchmaking(),
                        data.lobbyPatterns()));
    }

    static LeagueDashboardReport from(LeagueRankedCollector.Output output) {
        var source = output.sample();
        var inputs = output.analysisInputs();
        var histories = inputs.streakBaseline() == null ? List.<MatchHistory>of()
                : inputs.streakBaseline().histories();
        var lobbyPatterns = new LobbyPatternsEndpoint().analyze(inputs.lobbyPatterns());
        Set<String> completeRosters = source.matches().stream()
                .filter(match -> match.team0().size() == LeagueMatchV5.TEAM_SIZE && match.team1().size() == LeagueMatchV5.TEAM_SIZE)
                .map(LeagueRankedSample.ObservedMatch::id).collect(Collectors.toSet());
        int playerMatches = 0;
        int completeRosterObservations = 0;
        for (var history : histories) {
            playerMatches += history.matches().size();
            for (var match : history.matches()) {
                if (completeRosters.contains(match.id())) {
                    completeRosterObservations++;
                }
            }
        }
        int requestedTimelines = source.requestedTimelines();
        var coverage = new RollingMatchmakingAnalyses.Coverage(source.seeds().size(), playerMatches,
                completeRosterObservations, inputs.returnTiming().size(), requestedTimelines, 0);
        var returns = List.of(30, 120, 480).stream().map(minutes -> RollingMatchmakingAnalyses.aggregateReturns(minutes,
                inputs.returnTiming().stream().flatMap(history -> history.horizons().stream())
                        .filter(request -> request.followUpMinutes() == minutes).toList())).toList();
        var matchmaking = new RollingMatchmakingAnalyses.Report(coverage,
                new LobbyDifficultyEndpoint().analyze(inputs.lobbyDifficulty()),
                RollingMatchmakingAnalyses.teammateLuck(inputs.teammateLuck()),
                inputs.streakBaseline() == null ? null : new StreakBaselineEndpoint().analyze(inputs.streakBaseline()),
                returns, new MatchShapeEndpoint().analyze(inputs.matchShape()),
                inputs.patchComparison() == null ? null : new PatchComparisonEndpoint().analyze(inputs.patchComparison()),
                inputs.sessionMatchmaking() == null ? null : new SessionMatchmakingEndpoint().analyze(inputs.sessionMatchmaking()),
                lobbyPatterns);
        var sample = new Sample(source.platform(), source.queueId(), Instant.ofEpochSecond(source.startInclusive()).toString(),
                Instant.ofEpochSecond(source.endExclusive()).toString(), source.matches().size(), source.seeds().size(),
                source.seeds().stream().filter(LeagueRankedSample.SeedHistory::truncated).count(),
                source.matches().stream().filter(LeagueRankedSample.ObservedMatch::remake).count(),
                lobbyPatterns.overall().rankSpread().observedAssignments(), source.availableTimelines());
        return new LeagueDashboardReport("LEAGUE_OF_LEGENDS", Instant.now().toString(), sample,
                new RankedStreakBenchmark().analyze(histories, source.queueId()), matchmaking);
    }
}
