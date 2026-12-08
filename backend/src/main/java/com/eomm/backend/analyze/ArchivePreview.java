package com.eomm.backend.analyze;

import com.eomm.backend.collect.ArchiveIndex;
import com.eomm.backend.collect.ArchiveStorage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** The protected preview serves only aggregates from completed archive partitions. */
final class ArchivePreview {
    private static final int MAX_INDEX_BYTES = 12 * 1024 * 1024;
    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, String> HEADERS = Map.of(
            "content-type", "application/json; charset=utf-8", "cache-control", "no-store",
            "x-content-type-options", "nosniff");

    private ArchivePreview() {}

    static AnalysisApiHandler.Response query(JsonNode query) throws IOException {
        String game = query.path("game").asText();
        boolean league = "league".equals(game);
        if (!league && !"deadlock".equals(game)) {
            return error(400, "Choose Deadlock or League of Legends.");
        }
        Long start;
        Long end;
        try {
            start = parseTime(query.path("from"));
            end = parseTime(query.path("to"));
        } catch (IllegalArgumentException exception) {
            return error(400, exception.getMessage());
        }
        String patch = query.path("patch").asText(null);
        if (patch != null && patch.length() > 200) {
            return error(400, "Patch label is too long.");
        }
        String bucket = System.getenv(league ? "LEAGUE_REPORT_BUCKET" : "BENCHMARK_BUCKET");
        if (bucket == null || bucket.isBlank()) {
            return error(404, "The rolling archive is not available yet.");
        }
        String key = league ? ArchiveIndex.LEAGUE_KEY : ArchiveIndex.DEADLOCK_KEY;
        try {
            var index = new ArchiveStorage(PublishedBenchmark.s3(), bucket).read(key, ArchiveIndex.class, MAX_INDEX_BYTES);
            return new AnalysisApiHandler.Response(200, HEADERS, JSON.writeValueAsString(index.query(start, end, patch)));
        } catch (IllegalArgumentException exception) {
            return error(400, exception.getMessage());
        } catch (S3Exception exception) {
            if (exception.statusCode() == 403 || exception.statusCode() == 404) {
                return error(404, "The rolling archive is not available yet.");
            }
            return error(503, "The rolling archive could not be read.");
        } catch (IOException | SdkException exception) {
            return error(503, "The rolling archive could not be read.");
        }
    }

    private static Long parseTime(JsonNode input) {
        if (input.isMissingNode() || input.isNull()) {
            return null;
        }
        try {
            Instant time = Instant.parse(input.asText());
            if (time.getNano() == 0 && time.getEpochSecond() % 60 == 0) {
                return time.getEpochSecond();
            }
        } catch (DateTimeParseException ignored) {
            // Return the same input error for malformed dates and unsupported precision.
        }
        throw new IllegalArgumentException("Dates must be UTC timestamps at minute precision.");
    }

    private static AnalysisApiHandler.Response error(int status, String message) throws IOException {
        return new AnalysisApiHandler.Response(status, HEADERS, JSON.writeValueAsString(Map.of("error", message)));
    }
}
