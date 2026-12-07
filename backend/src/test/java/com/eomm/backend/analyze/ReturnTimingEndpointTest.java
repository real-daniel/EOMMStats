package com.eomm.backend.analyze;

import com.eomm.backend.analyze.ReturnTimingEndpoint.CoverageWindow;
import com.eomm.backend.analyze.ReturnTimingEndpoint.OutcomeSummary;
import com.eomm.backend.analyze.ReturnTimingEndpoint.Request;
import com.eomm.backend.analyze.ReturnTimingEndpoint.TimedMatch;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.eomm.backend.model.Match.Outcome.LOSS;
import static com.eomm.backend.model.Match.Outcome.OTHER;
import static com.eomm.backend.model.Match.Outcome.WIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReturnTimingEndpointTest {
    private static final long EIGHT_HOURS = 28_800;
    private final ReturnTimingEndpoint endpoint = new ReturnTimingEndpoint();

    @Test
    void sortsMatchesAndCountsARemakeStartingExactlyAtTheDeadlineAsAReturn() {
        var win = new TimedMatch("win", 0, 100, WIN);
        var remake = new TimedMatch("remake", 100 + EIGHT_HOURS, 110 + EIGHT_HOURS, OTHER);
        var loss = new TimedMatch("loss", 120 + EIGHT_HOURS, 130 + EIGHT_HOURS, LOSS);

        var report = endpoint.analyze(new Request(List.of(loss, win, remake), List.of(
                new CoverageWindow(0, loss.endedAtEpochSeconds() + EIGHT_HOURS))));

        assertEquals(EIGHT_HOURS, report.followUpSeconds());
        assertEquals(new OutcomeSummary(1, 1, 1.0, List.of("win"), List.of(), 0, List.of()), report.afterWin());
        assertEquals(new OutcomeSummary(1, 0, 0.0, List.of(), List.of("loss"), 0, List.of()), report.afterLoss());
    }

    @Test
    void mergesTouchingAndOverlappingWindowsButKeepsRealCoverageGaps() {
        var first = new TimedMatch("first", 0, 100, WIN);
        var second = new TimedMatch("second", 500, 510, LOSS);
        var third = new TimedMatch("third", 600, 610, OTHER);
        var report = endpoint.analyze(new Request(List.of(first, second, third), List.of(
                new CoverageWindow(100 + EIGHT_HOURS + 1, 510 + EIGHT_HOURS),
                new CoverageWindow(400, 100 + EIGHT_HOURS),
                new CoverageWindow(0, 400),
                new CoverageWindow(50, 250))));

        assertEquals(1, report.afterWin().returnedMatches());
        assertEquals(new OutcomeSummary(0, 0, null, List.of(), List.of(), 1, List.of("second")), report.afterLoss());
    }

    @Test
    void excludesMatchesOutsideCoverageAndDistinguishesLateReturns() {
        var outside = new TimedMatch("outside", 0, 100, WIN);
        var loss = new TimedMatch("loss", 200, 300, LOSS);
        var late = new TimedMatch("late", 301 + EIGHT_HOURS, 400 + EIGHT_HOURS, OTHER);
        var report = endpoint.analyze(new Request(List.of(outside, loss, late), List.of(
                new CoverageWindow(200, late.endedAtEpochSeconds()))));

        assertEquals(List.of("outside"), report.afterWin().censoredAnchorIds());
        assertNull(report.afterWin().returnRate());
        assertEquals(List.of("loss"), report.afterLoss().didNotReturnAnchorIds());
    }

    @Test
    void usesTheSelectedHorizonForBothDeadlineAndCoverage() {
        var win = new TimedMatch("win", 0, 100, WIN);
        var next = new TimedMatch("next", 1900, 1950, LOSS);
        var matches = List.of(win, next);
        var coverage = List.of(new CoverageWindow(0, 1900));
        var shortReport = endpoint.analyze(new Request(matches, coverage, 30));
        assertEquals(1800, shortReport.followUpSeconds());
        assertEquals(List.of("win"), shortReport.afterWin().returnedAnchorIds());
        assertEquals(List.of("next"), shortReport.afterLoss().censoredAnchorIds());

        var longerReport = endpoint.analyze(new Request(matches, coverage, 120));
        assertEquals(7200, longerReport.followUpSeconds());
        assertEquals(List.of("win"), longerReport.afterWin().censoredAnchorIds());
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(matches, coverage, 60)));
    }

    @Test
    void rejectsDuplicateIdsOverlappingMatchesAndInvalidCoverage() {
        var match = new TimedMatch("first", 10, 20, WIN);
        var duplicate = new TimedMatch("first", 30, 40, LOSS);
        var overlaps = new TimedMatch("overlaps", 19, 25, OTHER);

        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(match, duplicate), List.of())));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(match, overlaps), List.of())));
        assertThrows(IllegalArgumentException.class, () -> endpoint.analyze(new Request(List.of(match), List.of(new CoverageWindow(40, 30)))));
    }
}
