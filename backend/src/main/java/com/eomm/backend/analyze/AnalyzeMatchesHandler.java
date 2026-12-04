package com.eomm.backend.analyze;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.eomm.backend.model.MatchHistory;

import java.util.List;

public final class AnalyzeMatchesHandler implements RequestHandler<MatchHistory, AnalyzeMatchesHandler.Result> {
    private final StreakOutcomeAnalyzer analyzer = new StreakOutcomeAnalyzer();

    public record Result(int eligibleMatches, int wins, Double winRate,
                         List<StreakOutcomeAnalyzer.QueueResult> queues) {}

    @Override
    public Result handleRequest(MatchHistory history, Context context) {
        if (history == null) {
            throw new IllegalArgumentException("Match history is required");
        }
        var result = analyzer.analyze(history.matches());
        return new Result(result.eligibleMatches(), result.wins(), result.winRate(), result.queues());
    }
}
