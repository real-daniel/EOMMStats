package com.eomm.backend.analyze;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PatchComparisonEndpointTest {
    private static final long WEEK = 7 * 24 * 3600;
    private static final long PATCH_TIME = 100 * WEEK;
    private final PatchComparisonEndpoint endpoint = new PatchComparisonEndpoint();

    @Test
    void comparesSameUtcHourOfWeekAndReportsMetricSpecificSupport() {
        var result = endpoint.analyze(new PatchComparisonEndpoint.Request(PATCH_TIME, WEEK, List.of(
                match("before-a", -WEEK, 10.0, 0.7, 10, 4),
                match("before-b", -WEEK + 1, 20.0, null, null, null),
                match("unmatched-before", -WEEK + 3600, 100.0, 0.9, null, null),
                match("after-a", 0, 25.0, 0.75, 20, 10),
                match("one-past", WEEK, 15.0, null, null, null))));

        assertEquals(1, result.outsideWindow());
        var queue = result.queues().getFirst();
        assertEquals(3, queue.beforeMatches());
        assertEquals(1, queue.afterMatches());
        assertEquals(new PatchComparisonEndpoint.Contrast(15.0, 25.0, 10.0, 3, 1, 2, 1, 1, 1),
                queue.lobbyRankSpread());
        assertEquals(1, queue.beforeReturnMatches());
        assertEquals(1, queue.afterReturnMatches());
        assertEquals(10, queue.returnRate().standardizationWeight());
        assertEquals(0.1, queue.returnRate().change(), 0.0001);
        assertEquals(2, queue.favoriteWinProbability().beforeObservations());
        assertEquals(1, queue.favoriteWinProbability().beforeComparable());
    }

    @Test
    void reportsShortWindowCountsWithoutInventingAMatchedContrast() {
        var queue = endpoint.analyze(new PatchComparisonEndpoint.Request(PATCH_TIME, 3600, List.of(
                match("before", -1, 8.0, 0.55, 4, 2),
                match("after", 0, 3.0, 0.5, 0, 0)))).queues().getFirst();

        assertEquals(1, queue.beforeMatches());
        assertEquals(1, queue.afterMatches());
        assertEquals(0, queue.lobbyRankSpread().comparableStrata());
        assertNull(queue.lobbyRankSpread().change());
        assertEquals(0, queue.returnRate().afterObservations());
    }

    @Test
    void rejectsMalformedOrDuplicateObservations() {
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new PatchComparisonEndpoint.Request(
                PATCH_TIME, WEEK, List.of(match("invalid", 1, null, 0.49, 5, 6)))));
        var shared = match("same", 0, null, null, null, null);
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new PatchComparisonEndpoint.Request(
                PATCH_TIME, WEEK, List.of(shared, shared))));
    }

    private static PatchComparisonEndpoint.Observation match(String id, long offset, Double spread, Double probability,
                                                            Integer eligible, Integer returned) {
        return new PatchComparisonEndpoint.Observation(id, "1:4", PATCH_TIME + offset, spread, probability, eligible, returned);
    }
}
