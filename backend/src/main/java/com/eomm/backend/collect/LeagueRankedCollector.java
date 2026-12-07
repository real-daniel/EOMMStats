package com.eomm.backend.collect;

import com.eomm.backend.collect.LeagueRankedSample.ObservedMatch;
import com.eomm.backend.collect.LeagueRankedSample.SeedHistory;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Collects a bounded roster and timeline sample through Riot Match-V5. */
public final class LeagueRankedCollector {
    private static final int MAX_SEEDS = 20;
    private static final int MAX_MATCHES_PER_SEED = 99;
    private static final int MAX_TIMELINES = 50;
    private static final Comparator<ObservedMatch> MATCH_ORDER =
            Comparator.comparingLong(ObservedMatch::startedAtEpochSeconds).thenComparing(ObservedMatch::id);

    private final CollectMatchesHandler transport;

    public LeagueRankedCollector() {
        this(new CollectMatchesHandler());
    }

    LeagueRankedCollector(CollectMatchesHandler transport) {
        this.transport = transport;
    }

    public record Request(String platform, int queueId, long startInclusive, long endExclusive,
                          List<String> seedPuuids, int matchesPerSeed, int maxTimelines,
                          Long patchAtEpochSeconds, Long patchWindowSeconds) {}

    public record Output(LeagueRankedSample sample, LeagueAnalysisInputs analysisInputs) {}

    public static void main(String[] args) throws IOException {
        boolean dashboard = args.length >= 1 && "--dashboard".equals(args[0]);
        if (dashboard ? args.length < 2 || args.length > 3 : args.length != 1) {
            throw new IllegalArgumentException(
                    "Usage: LeagueRankedCollector <request.json> or --dashboard <request.json> [rank-archive]");
        }
        var json = new JsonMapper();
        var request = json.readValue(Path.of(args[dashboard ? 1 : 0]).toFile(), Request.class);
        var ranks = args.length == 3 ? LeagueRankSnapshots.read(Path.of(args[2])) : new LeagueRankSnapshots();
        var output = new LeagueRankedCollector().collect(request, ranks);
        json.writeValue(System.out, dashboard ? LeagueDashboardReport.from(output) : output);
    }

    public Output collect(Request request) {
        return collect(request, new LeagueRankSnapshots());
    }

    Output collect(Request request, LeagueRankSnapshots ranks) {
        validate(request);
        String platform = request.platform().strip().toUpperCase(Locale.ROOT);
        URI regionalBase = transport.riotRoute(platform);
        String queue = Integer.toString(request.queueId());
        var histories = new LinkedHashMap<String, SeedIds>();
        var matchIds = new LinkedHashSet<String>();
        for (String puuid : request.seedPuuids().stream().sorted().toList()) {
            var ids = seedIds(request, platform, regionalBase, puuid);
            histories.put(puuid, ids);
            matchIds.addAll(ids.ids());
        }

        Map<String, ObservedMatch> matches = new LinkedHashMap<>();
        for (String id : matchIds) {
            var match = LeagueMatchV5.read(transport.riotMatch(regionalBase, id), queue);
            if (match != null && match.startedAtEpochSeconds() >= request.startInclusive()
                    && match.startedAtEpochSeconds() < request.endExclusive()) {
                matches.put(id, match);
            }
        }
        var timelineMatches = matches.values().stream()
                .filter(match -> match.shape().winner() != null && match.shape().durationSeconds() != null
                        && match.shape().durationSeconds() >= LeagueMatchV5.SHAPE_THRESHOLDS.comebackAtSeconds())
                .sorted(Comparator.comparing(ObservedMatch::id, RankedMatchEvidence.SAMPLE_ORDER))
                .limit(request.maxTimelines()).toList();
        int availableTimelines = enrichTimelines(regionalBase, timelineMatches, matches);

        var seeds = histories.entrySet().stream()
                .map(entry -> seedHistory(platform, request, entry.getKey(), entry.getValue(), matches)).toList();
        var sample = new LeagueRankedSample(platform, queue, request.startInclusive(), request.endExclusive(), seeds,
                matches.values().stream().sorted(MATCH_ORDER).toList(), timelineMatches.size(), availableTimelines);
        return new Output(sample, LeagueAnalysisInputs.from(sample, request.patchAtEpochSeconds(),
                request.patchWindowSeconds(), ranks));
    }

    private SeedIds seedIds(Request request, String platform, URI base, String puuid) {
        String path = "by-puuid/" + puuid + "/ids?queue=" + request.queueId() + "&startTime=" + request.startInclusive()
                + "&endTime=" + request.endExclusive() + "&start=0&count=" + (request.matchesPerSeed() + 1);
        var rows = ProviderJson.array(transport.riotGet(base, path), "Riot match IDs");
        var ids = new LinkedHashSet<String>();
        for (int index = 0; index < Math.min(rows.size(), request.matchesPerSeed()); index++) {
            String id = CollectMatchesHandler.riotMatchId(rows.get(index));
            if (id.startsWith(platform + "_")) {
                ids.add(id);
            }
        }
        return new SeedIds(List.copyOf(ids), rows.size() > request.matchesPerSeed());
    }

    private int enrichTimelines(URI base, List<ObservedMatch> requested, Map<String, ObservedMatch> matches) {
        int available = 0;
        for (ObservedMatch match : requested) {
            try {
                var enriched = LeagueMatchV5.withTimeline(match, transport.riotGet(base, match.id() + "/timeline"));
                matches.put(match.id(), enriched);
                if (!enriched.shape().checkpoints().isEmpty()) {
                    available++;
                }
            } catch (CollectMatchesHandler.RiotHttpException exception) {
                if (exception.status != 404) {
                    throw exception;
                }
            }
        }
        return available;
    }

    private static SeedHistory seedHistory(String platform, Request request, String puuid, SeedIds ids,
                                           Map<String, ObservedMatch> matches) {
        var history = new ArrayList<Match>();
        for (String id : ids.ids()) {
            var match = matches.get(id);
            if (match == null) {
                continue;
            }
            boolean team0 = contains(match.team0(), puuid);
            if (!team0 && !contains(match.team1(), puuid)) {
                throw new IllegalArgumentException("Riot match does not include its seed player: " + id);
            }
            history.add(new Match(id, match.startedAtEpochSeconds(), match.shape().queueId(),
                    LeagueMatchV5.outcome(match, team0)));
        }
        history.sort(Comparator.comparingLong(Match::startedAtEpochSeconds).thenComparing(Match::id));
        Long coveredFrom = request.startInclusive();
        if (ids.truncated()) {
            // Omit the oldest retrieved second too, since multiple IDs can share that boundary.
            coveredFrom = history.isEmpty() ? null : history.getFirst().startedAtEpochSeconds() + 1;
        }
        return new SeedHistory(new MatchHistory(new PlayerReference(Game.LEAGUE_OF_LEGENDS, puuid, platform),
                List.copyOf(history)), ids.truncated(), coveredFrom);
    }

    private static boolean contains(List<LeagueRankedSample.Participant> team, String puuid) {
        return team.stream().anyMatch(player -> player.puuid().equals(puuid));
    }

    private static void validate(Request request) {
        if (request == null || request.platform() == null || request.startInclusive() <= 0
                || request.endExclusive() <= request.startInclusive()
                || request.endExclusive() > Instant.now().getEpochSecond()) {
            throw new IllegalArgumentException("A platform and a completed UTC time window are required");
        }
        if (request.queueId() != 420 && request.queueId() != 440) {
            throw new IllegalArgumentException("League ranked queue must be 420 (Solo/Duo) or 440 (Flex)");
        }
        if (request.matchesPerSeed() < 1 || request.matchesPerSeed() > MAX_MATCHES_PER_SEED
                || request.maxTimelines() < 0 || request.maxTimelines() > MAX_TIMELINES) {
            throw new IllegalArgumentException("Use 1 to 99 matches per seed and 0 to 50 timelines");
        }
        var seeds = request.seedPuuids();
        if (seeds == null || seeds.isEmpty() || seeds.size() > MAX_SEEDS) {
            throw new IllegalArgumentException("Provide 1 to 20 distinct Riot PUUIDs");
        }
        seeds.forEach(CollectMatchesHandler::requireRiotPuuid);
        if (new LinkedHashSet<>(seeds).size() != seeds.size()) {
            throw new IllegalArgumentException("Duplicate Riot PUUID in the seed list");
        }
        Long patch = request.patchAtEpochSeconds();
        Long window = request.patchWindowSeconds();
        if (patch != null || window != null) {
            if (patch == null || window == null || patch <= request.startInclusive() || patch >= request.endExclusive()
                    || window <= 0 || window > Math.min(patch - request.startInclusive(), request.endExclusive() - patch)) {
                throw new IllegalArgumentException("Provide a patch timestamp with equal windows inside the collection bounds");
            }
        }
    }

    private record SeedIds(List<String> ids, boolean truncated) {}
}
