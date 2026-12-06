package com.eomm.backend.analyze;

import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Coordinates one refresh at a time through a conditionally written S3 status object. */
final class SampleRefresh {
    static final String STATUS_KEY = PublishedBenchmark.PREFIX + "refresh.json";
    private static final Duration LEASE = Duration.ofMinutes(7);
    private static final Duration COOLDOWN = Duration.ofMinutes(10);
    private static final JsonMapper JSON = new JsonMapper();

    private SampleRefresh() {}

    static AnalysisApiHandler.Response request(boolean start) throws IOException {
        String function = System.getenv("SAMPLE_REFRESH_FUNCTION");
        String bucket = System.getenv("BENCHMARK_BUCKET");
        if (function == null || function.isBlank() || bucket == null || bucket.isBlank()) {
            return response(404, Map.of("state", "unavailable"));
        }
        try {
            Version current = read(bucket);
            Instant now = Instant.now();
            if (!start || current != null && current.job().retryAfter().isAfter(now)) {
                return response(200, view(current == null ? null : current.job(), now));
            }
            Job queued = job(UUID.randomUUID().toString(), "queued", now);
            String tag = write(bucket, queued, current == null ? null : current.etag());
            if (tag == null) {
                Version winner = read(bucket);
                return response(200, view(winner == null ? null : winner.job(), now));
            }
            try {
                WorkerClient.INSTANCE.invoke(request -> request.functionName(function).invocationType(InvocationType.EVENT)
                        .payload(SdkBytes.fromUtf8String("{\"id\":\"" + queued.id() + "\"}")));
            } catch (SdkException exception) {
                write(bucket, job(queued.id(), "failed", Instant.now()), tag);
                throw exception;
            }
            return response(202, view(queued, now));
        } catch (SdkException exception) {
            System.err.println("Refresh request failed: " + exception.getClass().getSimpleName());
            return response(503, Map.of("state", "unavailable"));
        }
    }

    static Version read(String bucket) throws IOException {
        try {
            var body = PublishedBenchmark.s3().getObjectAsBytes(request -> request.bucket(bucket).key(STATUS_KEY));
            return new Version(JSON.readValue(body.asByteArray(), Job.class), body.response().eTag());
        } catch (S3Exception exception) {
            // With GetObject alone S3 may report a missing key as 403. Conditional creation still prevents overwrites.
            if (exception.statusCode() == 404 || exception.statusCode() == 403) {
                return null;
            }
            throw exception;
        }
    }

    static String write(String bucket, Job job, String etag) throws IOException {
        try {
            return PublishedBenchmark.s3().putObject(request -> {
                request.bucket(bucket).key(STATUS_KEY).contentType("application/json");
                if (etag == null) {
                    request.ifNoneMatch("*");
                } else {
                    request.ifMatch(etag);
                }
            }, RequestBody.fromBytes(JSON.writeValueAsBytes(job))).eTag();
        } catch (S3Exception exception) {
            if (exception.statusCode() == 409 || exception.statusCode() == 412) {
                return null;
            }
            throw exception;
        }
    }

    static Job job(String id, String state, Instant now) {
        return new Job(id, state, now.plus(active(state) ? LEASE : COOLDOWN).getEpochSecond());
    }

    static Map<String, Object> view(Job job, Instant now) {
        if (job == null) {
            return Map.of("state", "idle", "retryInSeconds", 0);
        }
        long retry = Math.max(0, job.retryAfterEpochSeconds() - now.getEpochSecond());
        String state = retry == 0 && active(job.state()) ? "failed" : job.state();
        return Map.of("state", state, "retryInSeconds", retry, "id", job.id());
    }

    private static boolean active(String state) {
        return "queued".equals(state) || "running".equals(state);
    }

    private static AnalysisApiHandler.Response response(int status, Map<String, ?> body) throws IOException {
        return new AnalysisApiHandler.Response(status, Map.of("content-type", "application/json", "cache-control", "no-store"),
                JSON.writeValueAsString(body));
    }

    record Version(Job job, String etag) {}

    record Job(String id, String state, long retryAfterEpochSeconds) {
        Instant retryAfter() {
            return Instant.ofEpochSecond(retryAfterEpochSeconds);
        }
    }

    private static final class WorkerClient {
        private static final LambdaClient INSTANCE = LambdaClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(2)))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(5))).build();
    }
}
