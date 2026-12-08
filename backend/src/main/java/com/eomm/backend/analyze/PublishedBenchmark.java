package com.eomm.backend.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;

/** Reads the latest published game snapshots from private S3. */
final class PublishedBenchmark {
    static final String PREFIX = "cohorts/deadlock/ranked/";
    static final String KEY = PREFIX + "latest/benchmark.json";
    private static final int MAX_BYTES = 65_536;
    private static final int MAX_ROLLING_BYTES = 262_144;
    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, String> HEADERS = Map.of(
            "content-type", "application/json; charset=utf-8", "cache-control", "no-store",
            "x-content-type-options", "nosniff");

    private PublishedBenchmark() {}

    static AnalysisApiHandler.Response load() {
        return load(System.getenv("BENCHMARK_BUCKET"), KEY, MAX_BYTES, PublishedBenchmark::hasResults);
    }

    static AnalysisApiHandler.Response loadRolling() {
        return load(System.getenv("BENCHMARK_BUCKET"), PREFIX + "rolling/snapshots/latest.json",
                MAX_ROLLING_BYTES, data -> data.path("snapshots").isObject());
    }

    static AnalysisApiHandler.Response loadLeague() {
        String bucket = System.getenv("LEAGUE_REPORT_BUCKET");
        var archive = load(bucket, com.eomm.backend.collect.LeagueArchiveCollector.LATEST, MAX_ROLLING_BYTES,
                data -> data.path("snapshots").isObject());
        if (archive.statusCode() == 200) {
            return archive;
        }
        return load(bucket, "analyses/league/latest.json", MAX_ROLLING_BYTES,
                data -> hasResults(data) && "LEAGUE_OF_LEGENDS".equals(data.path("game").asText())
                        && data.path("matchmaking").isObject());
    }

    private static boolean hasResults(JsonNode data) {
        return data.path("sample").isObject() && data.path("results").isObject();
    }

    private static AnalysisApiHandler.Response load(String bucket, String key, int maxBytes,
                                                    Predicate<JsonNode> valid) {
        if (bucket == null || bucket.isBlank()) {
            return status(404, "{\"error\":\"Ranked benchmark is not published\"}");
        }
        try (var stream = s3().getObject(request -> request.bucket(bucket).key(key))) {
            byte[] object = stream.readNBytes(maxBytes + 1);
            if (object.length > maxBytes) {
                throw new IOException("Benchmark exceeds its size limit");
            }
            var data = JSON.readTree(object);
            if (data == null || !valid.test(data)) {
                throw new IOException("Invalid benchmark document");
            }
            return status(200, new String(object, StandardCharsets.UTF_8));
        } catch (NoSuchKeyException exception) {
            return status(404, "{\"error\":\"Ranked benchmark is not published\"}");
        } catch (IOException | SdkException exception) {
            System.err.println("Benchmark read failed: " + exception.getClass().getSimpleName());
            return status(503, "{\"error\":\"Ranked benchmark is temporarily unavailable\"}");
        }
    }

    static S3Client s3() {
        return Client.INSTANCE;
    }

    private static AnalysisApiHandler.Response status(int code, String body) {
        return new AnalysisApiHandler.Response(code, HEADERS, body);
    }

    private static final class Client {
        private static final S3Client INSTANCE = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(3)))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(5)))
                .build();
    }
}
