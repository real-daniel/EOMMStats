package com.eomm.backend.collect;

import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;

/** Runs a small official-API sample without a custom seed list. */
public final class LeaguePilotCollector {
    private LeaguePilotCollector() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: LeaguePilotCollector <platform> <420|440>");
        }
        var report = collect(new CollectMatchesHandler(), args[0], Integer.parseInt(args[1]), Instant.now());
        new JsonMapper().writeValue(System.out, report);
    }

    static LeagueDashboardReport collect(CollectMatchesHandler transport, String platform, int queueId, Instant now) {
        var ladder = ProviderJson.array(transport.riotLadderPage(transport.riotPlatform(platform), queueId),
                "Riot League-V4 ladder entries");
        var eligible = new ArrayList<String>();
        for (var entry : ladder) {
            String puuid = entry.path("puuid").asText();
            if (!entry.path("inactive").asBoolean() && puuid.matches("[A-Za-z0-9_-]{1,128}")) {
                eligible.add(puuid);
            }
        }
        var seeds = eligible.stream().distinct().sorted(RankedMatchEvidence.SAMPLE_ORDER).limit(5).toList();
        if (seeds.isEmpty()) {
            throw new IllegalStateException("The Riot ladder returned no active players with PUUIDs");
        }
        Instant end = now.minus(Duration.ofHours(2));
        var request = new LeagueRankedCollector.Request(platform, queueId,
                end.minus(Duration.ofDays(7)).getEpochSecond(), end.getEpochSecond(),
                seeds, 12, 8, null, null);
        var output = new LeagueRankedCollector(transport).collect(request);
        if (output.sample().matches().isEmpty()) {
            throw new IllegalStateException("No matches appeared for the selected ranked seeds and window");
        }
        return LeagueDashboardReport.from(output);
    }
}
