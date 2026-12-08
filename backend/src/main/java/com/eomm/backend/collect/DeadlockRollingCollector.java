package com.eomm.backend.collect;

import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Collects one shared set of chronological ranked hours and publishes all rolling benchmarks together. */
public final class DeadlockRollingCollector {
    static final String ROOT = "cohorts/deadlock/ranked/rolling/";
    static final String SNAPSHOT = ROOT + "snapshots/latest.json";
    private static final String PATCH_FEED = "https://api.deadlock-api.com/v2/patches";
    private static final long HOUR = 3600;
    private static final JsonMapper JSON = new JsonMapper();

    private DeadlockRollingCollector() {}

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 1 || args[0].isBlank()) {
            throw new IllegalArgumentException("Usage: DeadlockRollingCollector <private bucket>");
        }
        try (var s3 = S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build()) {
            var storage = new S3Storage(s3, args[0]);
            Instant now = Instant.now();
            JsonNode feed = fetchPatchFeed();
            var report = collect(now, latestPatch(feed, now), storage, DeadlockCohortCollector::fetchDetails,
                    feed, index -> new ArchiveStorage(s3, args[0]).put(ArchiveIndex.DEADLOCK_KEY, index));
            storage.publish(report);
            System.out.println("Published ranked presets: " + report.snapshots().keySet());
        }
    }

    static Report collect(Instant now, Patch patch, HourSource source) throws IOException, InterruptedException {
        return collect(now, patch, source, null);
    }

    static Report collect(Instant now, Patch patch, HourSource source, RankedMatchEvidence.Source details)
            throws IOException, InterruptedException {
        return collect(now, patch, source, details, null, null);
    }

    private static Report collect(Instant now, Patch patch, HourSource source, RankedMatchEvidence.Source details,
                                  JsonNode patchFeed, ArchivePublisher publisher) throws IOException, InterruptedException {
        Instant end = ArchiveIndex.completedThrough(now);
        var ranges = new LinkedHashMap<String, Range>();
        ranges.put("12h", new Range(end.minus(12, ChronoUnit.HOURS), end));
        ranges.put("24h", new Range(end.minus(24, ChronoUnit.HOURS), end));
        ranges.put("7d", new Range(end.minus(7, ChronoUnit.DAYS), end));
        String patchStatus = "available";
        Instant patchAt = Instant.parse(patch.publishedAt());
        if (!patchAt.isBefore(end)) {
            patchStatus = "waiting";
        } else if (patchAt.isBefore(end.minus(30, ChronoUnit.DAYS))) {
            patchStatus = "outside-supported-window";
        } else {
            ranges.put("patch", new Range(patchAt, end));
        }

        Instant earliest = ranges.values().stream().map(Range::start)
                .min(Comparator.naturalOrder()).orElseThrow().truncatedTo(ChronoUnit.HOURS);
        long patchWindow = ranges.containsKey("patch") ? Math.min(7 * 24 * HOUR, Duration.between(patchAt, end).toSeconds()) : 0;
        var evidence = new RankedMatchEvidence();
        if (details != null && patchWindow > 0) {
            Instant before = patchAt.minusSeconds(patchWindow).truncatedTo(ChronoUnit.HOURS);
            if (before.isBefore(earliest)) {
                earliest = before;
            }
        }
        if (publisher != null) {
            Instant context = ranges.values().stream().map(Range::start)
                    .min(Comparator.naturalOrder()).orElseThrow().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
            if (context.isBefore(earliest)) {
                earliest = context;
            }
        }
        var hours = new ArrayList<Hour>();
        for (Instant from = earliest; from.isBefore(end); from = from.plusSeconds(HOUR)) {
            Instant until = from.plusSeconds(HOUR);
            var hour = source.hour(from, until);
            if (details != null) {
                evidence.index(hour.rows());
            }
            var window = new DeadlockCohortCollector.Window(from, until);
            var sample = DeadlockCohortCollector.normalizeRows(window, hour.rows(), now, hour.requests(), true);
            // The patch can begin partway through a cached hour.
            var patchRange = ranges.get("patch");
            DeadlockCohortCollector.Sample partial = null;
            if (patchRange != null && from.isBefore(patchRange.start()) && until.isAfter(patchRange.start())) {
                var rows = JSON.createArrayNode();
                for (JsonNode row : hour.rows()) {
                    if (DeadlockCohortCollector.startedAt(row) >= patchAt.getEpochSecond()) {
                        rows.add(row);
                    }
                }
                partial = DeadlockCohortCollector.normalizeRows(
                        new DeadlockCohortCollector.Window(patchAt, until), rows, now, hour.requests(), true);
            }
            hours.add(new Hour(from, until, sample, partial));
            if (hours.size() % 12 == 0) {
                System.out.printf("Prepared %d of %d ranked hours%n", hours.size(), Duration.between(earliest, end).toHours());
            }
        }

        var snapshots = new LinkedHashMap<String, Map<String, Object>>();
        var matchShapeSamples = new LinkedHashMap<String, List<String>>();
        var panels = new LinkedHashMap<String, List<MatchHistory>>();
        var metadataIds = new LinkedHashSet<String>();
        var timelineIds = new LinkedHashSet<String>();
        var patchIds = details == null ? List.<String>of() : evidence.patchSample(patchAt.getEpochSecond(), patchWindow);
        metadataIds.addAll(patchIds);
        for (var entry : ranges.entrySet()) {
            var sample = merge(entry.getValue(), hours, now);
            if (sample.manifest().normalizedMatches() > 0) {
                snapshots.put(entry.getKey(), new LinkedHashMap<>(DeadlockCohortCollector.benchmark(sample)));
                if (details != null) {
                    var panel = RollingMatchmakingAnalyses.panel(sample.histories());
                    panels.put(entry.getKey(), panel);
                    for (var history : panel) {
                        history.matches().forEach(match -> metadataIds.add(match.id()));
                    }
                    var shape = evidence.shapeSample(entry.getValue());
                    matchShapeSamples.put(entry.getKey(), shape);
                    timelineIds.addAll(shape);
                }
            }
        }
        if (!snapshots.containsKey("7d")) {
            throw new IOException("No scored ranked matches were returned for the weekly window");
        }
        if (details != null) {
            metadataIds.removeAll(timelineIds);
            evidence.enrich(details, metadataIds, timelineIds);
            var analyses = new RollingMatchmakingAnalyses(evidence, patchAt.getEpochSecond(), patchWindow, patchIds, hours);
            for (var entry : ranges.entrySet()) {
                String key = entry.getKey();
                if (panels.containsKey(key)) {
                    snapshots.get(key).put("matchmaking",
                            analyses.analyze(entry.getValue(), panels.get(key), matchShapeSamples.get(key)));
                }
            }
        }
        if (publisher != null) {
            var history = merge(new Range(earliest, end), hours, now);
            var patches = new TreeMap<Long, String>();
            for (JsonNode entry : patchFeed) {
                if (isPatch(entry)) {
                    Instant published = Instant.parse(entry.path("pub_date").asText());
                    if (published.isBefore(end)) {
                        patches.put(published.getEpochSecond(), label(entry));
                    }
                }
            }
            long start = ranges.values().stream().map(Range::start).min(Comparator.naturalOrder())
                    .orElseThrow().getEpochSecond();
            var current = patches.lastEntry();
            publisher.publish(ArchiveIndex.build("DEADLOCK", null, DeadlockCohortCollector.QUEUE, start,
                    end.getEpochSecond(), now, current == null ? null : current.getValue(), earliest.getEpochSecond(),
                    history.histories(), match -> {
                        var at = patches.floorEntry(match.startedAtEpochSeconds());
                        return at == null ? null : at.getValue();
                    }, match -> evidence.end(match.id())));
        }
        return new Report(now.toString(), patch, patchStatus, snapshots);
    }

    static DeadlockCohortCollector.Sample merge(Range range, List<Hour> hours, Instant now) throws IOException {
        var byPlayer = new HashMap<PlayerReference, List<Match>>();
        var matchStarts = new HashMap<String, Long>();
        int requests = 0;
        int returned = 0;
        int unique = 0;
        int unscored = 0;
        int incomplete = 0;
        for (Hour hour : hours) {
            if (!hour.end().isAfter(range.start()) || !hour.start().isBefore(range.end())) {
                continue;
            }
            var sample = hour.start().isBefore(range.start()) ? hour.partial() : hour.sample();
            if (sample == null) {
                throw new IOException("Missing partial hour at the start of a ranked range");
            }
            var counts = sample.manifest();
            requests += counts.providerRequests();
            returned += counts.returnedMatches();
            unique += counts.uniqueMatches();
            unscored += counts.excludedUnscored();
            incomplete += counts.excludedIncomplete();
            for (MatchHistory history : sample.histories()) {
                for (Match match : history.matches()) {
                    Long previous = matchStarts.putIfAbsent(match.id(), match.startedAtEpochSeconds());
                    if (previous != null && previous != match.startedAtEpochSeconds()) {
                        throw new IOException("Provider returned conflicting start times for match " + match.id());
                    }
                }
                byPlayer.computeIfAbsent(history.player(), ignored -> new ArrayList<>()).addAll(history.matches());
            }
        }
        var histories = byPlayer.entrySet().stream().sorted(Map.Entry.comparingByKey(
                        Comparator.comparing(PlayerReference::playerId)))
                .map(entry -> new MatchHistory(entry.getKey(), entry.getValue())).toList();
        var manifest = new DeadlockCohortCollector.Manifest(2, DeadlockCohortCollector.SOURCE,
                DeadlockCohortCollector.QUEUE, range.start().toString(), range.end().toString(), now.toString(),
                requests, returned, unique, unscored, incomplete, matchStarts.size(), histories.size(),
                "Hourly slices of provider-observed ranked matches. Provider coverage can have gaps.");
        return new DeadlockCohortCollector.Sample(manifest, histories);
    }

    private static JsonNode fetchPatchFeed() throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(PATCH_FEED)).timeout(Duration.ofSeconds(20)).GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IOException("Deadlock patch feed returned HTTP " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    static Patch latestPatch(JsonNode feed, Instant now) throws IOException {
        Patch latest = null;
        for (JsonNode entry : feed) {
            String title = entry.path("title").asText().strip();
            if (!isPatch(entry)) {
                continue;
            }
            Instant published = Instant.parse(entry.path("pub_date").asText());
            if (!published.isAfter(now) && (latest == null || published.isAfter(Instant.parse(latest.publishedAt())))) {
                latest = new Patch(title, published.toString());
            }
        }
        if (latest == null) {
            throw new IOException("No update was available from the Deadlock patch feed");
        }
        return latest;
    }

    private static boolean isPatch(JsonNode entry) {
        String title = entry.path("title").asText().strip().toLowerCase(Locale.ROOT);
        return "forum".equals(entry.path("source").asText())
                || title.matches(".*\\b(update|patch|hotfix)\\b.*")
                || title.matches("^\\d{1,2}[-/]\\d{1,2}[-/]\\d{2,4}.*");
    }

    private static String label(JsonNode entry) {
        return entry.path("title").asText().strip() + " (" + Instant.parse(entry.path("pub_date").asText())
                .atOffset(java.time.ZoneOffset.UTC).toLocalDate() + ")";
    }

    private static DeadlockCohortCollector.Pages fetchHour(Instant from, Instant until)
            throws IOException, InterruptedException {
        for (int attempts = 0; ; attempts++) {
            try {
                return DeadlockCohortCollector.collectHour(from.getEpochSecond(), until.getEpochSecond());
            } catch (DeadlockCohortCollector.ProviderException exception) {
                if ((exception.status != 429 && exception.status != 503) || attempts >= 3) {
                    throw exception;
                }
                long delay = retrySeconds(exception.retryAfter, Instant.now());
                if (delay > 300) {
                    throw exception; // The next hourly run can resume from the saved slices.
                }
                Thread.sleep(Duration.ofSeconds(Math.max(delay, 2L << attempts)));
            }
        }
    }

    private static long retrySeconds(String value, Instant now) {
        if (value.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            return Duration.between(now, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
                    .toSeconds() + 1;
        }
    }

    private record S3Storage(S3Client client, String bucket) implements HourSource {
        @Override
        public DeadlockCohortCollector.Pages hour(Instant from, Instant until) throws IOException, InterruptedException {
            String key = ROOT + "hours/v1/" + from.getEpochSecond() + ".json.gz";
            try (var body = client.getObject(request -> request.bucket(bucket).key(key));
                 var compressed = new GZIPInputStream(body)) {
                JsonNode cached = JSON.readTree(compressed);
                if (!(cached.path("rows") instanceof ArrayNode rows)) {
                    throw new IOException("Invalid cached ranked hour: " + from);
                }
                return new DeadlockCohortCollector.Pages(rows, 0);
            } catch (S3Exception exception) {
                if (exception.statusCode() != 404 && exception.statusCode() != 403) {
                    throw exception;
                }
            }
            var page = fetchHour(from, until);
            DeadlockCohortCollector.normalizeRows(new DeadlockCohortCollector.Window(from, until),
                    page.rows(), Instant.now(), page.requests(), true);
            var bytes = new ByteArrayOutputStream();
            try (var compressed = new GZIPOutputStream(bytes)) {
                JSON.writeValue(compressed, Map.of("rows", page.rows()));
            }
            try {
                client.putObject(request -> request.bucket(bucket).key(key).contentType("application/json")
                        .contentEncoding("gzip").ifNoneMatch("*"), RequestBody.fromBytes(bytes.toByteArray()));
            } catch (S3Exception exception) {
                if (exception.statusCode() != 412) {
                    throw exception;
                }
            }
            return page;
        }

        void publish(Report report) throws IOException {
            client.putObject(request -> request.bucket(bucket).key(SNAPSHOT).contentType("application/json"),
                    RequestBody.fromBytes(JSON.writeValueAsBytes(report)));
        }
    }

    @FunctionalInterface
    interface HourSource {
        DeadlockCohortCollector.Pages hour(Instant from, Instant until) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    private interface ArchivePublisher {
        void publish(ArchiveIndex index) throws IOException;
    }

    record Range(Instant start, Instant end) {}
    record Hour(Instant start, Instant end, DeadlockCohortCollector.Sample sample, DeadlockCohortCollector.Sample partial) {}
    record Patch(String title, String publishedAt) {}
    record Report(String publishedAt, Patch patch, String patchStatus, Map<String, Map<String, Object>> snapshots) {}
}
