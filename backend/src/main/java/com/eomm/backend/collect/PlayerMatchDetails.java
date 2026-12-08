package com.eomm.backend.collect;

import com.eomm.backend.analyze.TeammateLuckEndpoint;
import com.eomm.backend.collect.RankedMatchEvidence.Lobby;
import com.eomm.backend.collect.RankedMatchEvidence.Participant;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/** Loads the roster and prior ranked records for one selected match. */
public final class PlayerMatchDetails {
    private static final int PRIOR_MATCHES = 10;
    private static final int PRIOR_WEIGHT = 10;
    private final CollectMatchesHandler source;

    public PlayerMatchDetails(CollectMatchesHandler source) {
        this.source = source;
    }

    public record Team(Double meanRank, int rankedPlayers, int rosterPlayers) {}
    public record Report(String matchId, Team allies, Team opponents, int playersWithHistory,
                         TeammateLuckEndpoint.LobbyResult teammateLuck) {}

    public Report inspect(String account, String matchId) {
        if (matchId == null || !matchId.matches("[1-9][0-9]{0,17}")) {
            throw new IllegalArgumentException("Choose a valid ranked match from the player’s history.");
        }
        JsonNode rows = ProviderJson.array(source.rankedMatch(matchId), "ranked lobby");
        JsonNode row = rows.path(0);
        if (!matchId.equals(row.path("match_id").asText()) || DeadlockCohortCollector.startedAt(row) <= 0
                || !"Normal".equals(row.path("game_mode").asText()) || !"Ranked".equals(row.path("match_mode").asText())) {
            throw new IllegalArgumentException("Ranked match details are unavailable for this match.");
        }
        Lobby lobby = Lobby.read(row, false);
        boolean onTeam0 = lobby.team0().stream().anyMatch(player -> player.account().equals(account));
        boolean onTeam1 = lobby.team1().stream().anyMatch(player -> player.account().equals(account));
        if (onTeam0 == onTeam1) {
            throw new IllegalArgumentException("This ranked match does not include the selected player.");
        }
        var allies = (onTeam0 ? lobby.team0() : lobby.team1()).stream()
                .filter(player -> !player.account().equals(account)).toList();
        var opponents = onTeam0 ? lobby.team1() : lobby.team0();
        if (!lobby.completeRoster()) {
            return new Report(matchId, ranks(allies), ranks(opponents), 0, null);
        }

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = Stream.concat(allies.stream(), opponents.stream())
                    .map(player -> CompletableFuture.supplyAsync(() -> prior(player.account(), lobby.start()), workers))
                    .toList();
            var records = requests.stream().map(CompletableFuture::join).toList();
            int withHistory = (int) records.stream().filter(record -> record.games() > 0).count();
            var input = new TeammateLuckEndpoint.Lobby(matchId, DeadlockCohortCollector.QUEUE,
                    RankedMatchEvidence.TEAM_SIZE, records.subList(0, allies.size()), records.subList(allies.size(), records.size()));
            var luck = new TeammateLuckEndpoint().analyze(new TeammateLuckEndpoint.Request(List.of(input), PRIOR_WEIGHT));
            return new Report(matchId, ranks(allies), ranks(opponents), withHistory, luck.lobbies().getFirst());
        }
    }

    private static Team ranks(List<Participant> roster) {
        var ranks = roster.stream().map(Participant::rank).filter(java.util.Objects::nonNull)
                .mapToInt(Integer::intValue).summaryStatistics();
        return new Team(ranks.getCount() == 0 ? null : ranks.getAverage(), (int) ranks.getCount(), roster.size());
    }

    private TeammateLuckEndpoint.PriorRecord prior(String playerId, long before) {
        try {
            var previous = new ArrayList<JsonNode>();
            for (JsonNode match : source.matchHistory(playerId)) {
                long start = match.path("start_time").asLong(-1);
                long duration = match.path("match_duration_s").asLong(-1);
                int result = match.path("player_match_outcome").asInt(-1);
                if (playerId.equals(match.path("account_id").asText()) && start > 0 && start < before
                        && duration > 0 && duration <= before - start
                        && match.path("game_mode").asInt(-1) == 1 && match.path("match_mode").asInt(-1) == 4
                        && (result == 1 || result == 2)) {
                    previous.add(match);
                }
            }
            previous.sort(Comparator.comparingLong((JsonNode match) -> match.path("start_time").asLong())
                    .thenComparingLong(match -> match.path("match_id").asLong()).reversed());
            var counted = new HashSet<Long>();
            int wins = 0;
            for (JsonNode match : previous) {
                long id = match.path("match_id").asLong(-1);
                if (id > 0 && counted.add(id) && match.path("player_match_outcome").asInt() == 1) {
                    wins++;
                }
                if (counted.size() == PRIOR_MATCHES) {
                    break;
                }
            }
            return new TeammateLuckEndpoint.PriorRecord(wins, counted.size());
        } catch (IllegalArgumentException | IllegalStateException exception) {
            return new TeammateLuckEndpoint.PriorRecord(0, 0);
        }
    }
}
