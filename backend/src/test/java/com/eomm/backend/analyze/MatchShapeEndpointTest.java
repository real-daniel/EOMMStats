package com.eomm.backend.analyze;

import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static com.eomm.backend.analyze.MatchShapeEndpoint.Side.TEAM0;
import static com.eomm.backend.analyze.MatchShapeEndpoint.Side.TEAM1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MatchShapeEndpointTest {
    private static final MatchShapeEndpoint.Thresholds THRESHOLDS =
            new MatchShapeEndpoint.Thresholds(600, 900, 0.20, 600, 0.20, 300);
    private final MatchShapeEndpoint endpoint = new MatchShapeEndpoint();

    @Test
    void separatesTheEligibilityOfEachAnalysisAndTracksMissingTelemetry() {
        var result = analyze(
                game("stomp", "ranked", 1_500L, TEAM0, List.of(score(600, 60, 40), score(900, 70, 30)),
                        List.of(300L, 0L), List.of(301L, 0L)),
                game("comeback", "ranked", 1_500L, TEAM1, List.of(score(600, 75, 25), score(900, 55, 45)),
                        List.of(0L, 0L), List.of(0L, 0L)),
                game("short", "ranked", 500L, TEAM0, List.of(), List.of(0L, 0L), null),
                game("unknown-winner", "standard", null, null, List.of(score(600, 50, 50)),
                        List.of(0L, 0L), List.of(100L, 200L)),
                game("tied", "standard", 1_500L, TEAM1, List.of(score(600, 50, 50), score(900, 45, 55)),
                        Arrays.asList(null, 0L), List.of(0L, 0L)),
                game("missing-score", "standard", 1_500L, TEAM0, List.of(score(600, null, 40)),
                        List.of(200L, 0L), List.of(150L, 0L)));

        var summary = result.overall();
        assertEquals(6, summary.observedMatches());
        assertEquals(new MatchShapeEndpoint.Stomps(3, 1, 1.0 / 3, 1, 1, 1), summary.stomps());
        assertEquals(new MatchShapeEndpoint.Comebacks(2, 1, 0.5, 1, 1, 1, 1), summary.comebacks());
        assertEquals(new MatchShapeEndpoint.EarlyExits(4, 3, 0.75, 2, 2, 5, 2), summary.earlyExits());
        assertEquals("ranked", result.queues().getFirst().queueId());
        assertEquals(3, result.queues().getFirst().summary().observedMatches());
    }

    @Test
    void doesNotPromoteDurationOrZeroScoreToEvidenceOfAStomp() {
        var result = analyze(game("short", "ranked", 1_000L, TEAM1,
                List.of(score(600, 0, 0), score(900, 0, 0)), List.of(), List.of()));
        assertNull(result.overall().stomps().rate());
        assertEquals(1, result.overall().stomps().missingScoreMatches());
        assertNull(result.overall().comebacks().rate());
        assertNull(result.overall().earlyExits().rate());
    }

    @Test
    void rejectsImpossibleValuesAndSerializesThePublicContract() throws Exception {
        var mapper = new JsonMapper();
        var input = mapper.readValue("""
                {"thresholds":{"stompFromSeconds":600,"stompToSeconds":900,"stompLeadShare":0.20,
                     "comebackAtSeconds":600,"comebackLeadShare":0.15,"earlyExitCutoffSeconds":300},
                 "matches":[{"matchId":"a","queueId":"1:4","durationSeconds":1500,"winner":"TEAM0",
                     "checkpoints":[{"elapsedSeconds":600,"team0Score":70,"team1Score":30},
                                    {"elapsedSeconds":900,"team0Score":75,"team1Score":25}],
                     "expectedTeamSize":1,"team0AbandonSeconds":[0],"team1AbandonSeconds":[120]}]}
                """, MatchShapeEndpoint.Request.class);
        var output = mapper.valueToTree(endpoint.analyze(input));
        assertEquals(1, output.path("overall").path("stomps").path("stompMatches").asInt());

        assertThrows(IllegalArgumentException.class, () -> analyze(game("bad", "ranked", 800L, TEAM0,
                List.of(score(900, 70, 30)), null, null)));
        assertThrows(IllegalArgumentException.class, () -> analyze(game("bad", "ranked", 800L, TEAM0,
                List.of(), List.of(0L, 801L), List.of(0L, 0L))));
        assertThrows(IllegalArgumentException.class, () -> analyze(game("bad", "ranked", 1_800L, TEAM0,
                List.of(score(700, 70, 30), score(700, 70, 30)), null, null)));
    }

    private MatchShapeEndpoint.Result analyze(MatchShapeEndpoint.Game... matches) {
        return endpoint.analyze(new MatchShapeEndpoint.Request(THRESHOLDS, List.of(matches)));
    }

    private static MatchShapeEndpoint.Game game(String id, String queue, Long duration, MatchShapeEndpoint.Side winner,
                                                List<MatchShapeEndpoint.ScoreCheckpoint> checkpoints,
                                                List<Long> team0, List<Long> team1) {
        return new MatchShapeEndpoint.Game(id, queue, duration, winner, checkpoints, 2, team0, team1);
    }

    private static MatchShapeEndpoint.ScoreCheckpoint score(int elapsed, Integer team0, Integer team1) {
        return new MatchShapeEndpoint.ScoreCheckpoint(elapsed, team0 == null ? null : team0.longValue(),
                team1 == null ? null : team1.longValue());
    }
}
