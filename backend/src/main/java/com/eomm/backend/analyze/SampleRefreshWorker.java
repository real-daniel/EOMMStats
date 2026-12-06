package com.eomm.backend.analyze;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.eomm.backend.collect.DeadlockCohortCollector;
import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.sync.RequestBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** Collects and archives a ranked sample before atomically replacing the displayed aggregate. */
public final class SampleRefreshWorker implements RequestStreamHandler {
    private static final JsonMapper JSON = new JsonMapper();
    private static final List<String> FILES = List.of("raw.json", "histories.json", "benchmark.json", "manifest.json");

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        String id = JSON.readTree(input).path("id").asText();
        String bucket = System.getenv("BENCHMARK_BUCKET");
        var version = SampleRefresh.read(bucket);
        Instant now = Instant.now();
        if (version == null || !id.equals(version.job().id()) || !"queued".equals(version.job().state())
                || !version.job().retryAfter().isAfter(now)) {
            return;
        }
        String lease = SampleRefresh.write(bucket, SampleRefresh.job(id, "running", now), version.etag());
        if (lease == null) {
            return;
        }
        String state = "failed";
        Path temp = null;
        try {
            temp = Files.createTempDirectory("ranked-refresh-");
            Path sample = temp.resolve("sample");
            long recent = now.minusSeconds(90 * 60).getEpochSecond();
            Instant end = Instant.ofEpochSecond(recent - recent % 600);
            Instant start = end.minusSeconds(3 * 60 * 60);
            DeadlockCohortCollector.main(new String[]{start.toString(), end.toString(), sample.toString()});
            var benchmark = JSON.readTree(sample.resolve("benchmark.json").toFile());
            if (benchmark.path("results").path("playerResamplingInterval").isNull()) {
                throw new IOException("Too few players returned for a fresh benchmark");
            }
            String prefix = PublishedBenchmark.PREFIX + "refreshes/" + id + "/";
            for (String filename : FILES) {
                upload(bucket, prefix + filename, sample.resolve(filename), true);
            }
            upload(bucket, PublishedBenchmark.KEY, sample.resolve("benchmark.json"), false);
            state = "succeeded";
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            context.getLogger().log("Ranked sample refresh was interrupted");
        } catch (IOException | RuntimeException exception) {
            context.getLogger().log("Ranked sample refresh failed: " + exception.getClass().getSimpleName()
                    + " " + exception.getMessage());
        } finally {
            try {
                SampleRefresh.write(bucket, SampleRefresh.job(id, state, Instant.now()), lease);
            } finally {
                if (temp != null) {
                    Path sample = temp.resolve("sample");
                    for (String filename : FILES) {
                        Files.deleteIfExists(sample.resolve(filename));
                    }
                    Files.deleteIfExists(sample);
                    Files.deleteIfExists(temp);
                }
            }
        }
    }

    private static void upload(String bucket, String key, Path file, boolean unique) {
        PublishedBenchmark.s3().putObject(request -> {
            request.bucket(bucket).key(key).contentType("application/json");
            if (unique) {
                request.ifNoneMatch("*");
            }
        }, RequestBody.fromFile(file));
    }
}
