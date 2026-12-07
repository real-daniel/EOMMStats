package com.eomm.backend.collect;

import com.eomm.backend.analyze.MatchShapeEndpoint;
import com.eomm.backend.model.MatchHistory;

import java.util.List;

/** A bounded Match-V5 sample from explicit seeds in one platform and ranked queue. */
public record LeagueRankedSample(String platform, String queueId, long startInclusive, long endExclusive,
                                 List<SeedHistory> seeds, List<ObservedMatch> matches,
                                 int requestedTimelines, int availableTimelines) {
    public record SeedHistory(MatchHistory history, boolean truncated, Long observedStartInclusive) {}

    public record Participant(String puuid, int participantId) {}

    public record ObservedMatch(String id, long startedAtEpochSeconds, Long endedAtEpochSeconds, String patch,
                                List<Participant> team0, List<Participant> team1,
                                MatchShapeEndpoint.Game shape, boolean remake) {}
}
