package com.eomm.backend.collect;

import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;

/** Observes Riot's current queue rank and stores it for use by future match analyses. */
public final class LeagueRankSnapshots {
    private static final JsonMapper JSON = new JsonMapper();
    private static final long MAX_AGE_SECONDS = Duration.ofDays(1).toSeconds();
    private static final List<String> TIERS = List.of("IRON", "BRONZE", "SILVER", "GOLD", "PLATINUM",
            "EMERALD", "DIAMOND", "MASTER", "GRANDMASTER", "CHALLENGER");
    private static final List<String> DIVISIONS = List.of("IV", "III", "II", "I");

    private final Map<PlayerQueue, NavigableMap<Long, Observation>> byPlayer = new HashMap<>();

    public record Request(String platform, int queueId, List<String> puuids) {}
    public record Observation(String puuid, long observedAt, String tier, String division) {}
    public record Batch(String platform, int queueId, List<Observation> observations) {}

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: LeagueRankSnapshots <request.json> <archive-directory>");
        }
        var request = JSON.readValue(Path.of(args[0]).toFile(), Request.class);
        var batch = capture(request, new CollectMatchesHandler(), Clock.systemUTC());
        Path archive = Files.createDirectories(Path.of(args[1]));
        Path pending = Files.createTempFile(archive, "capture-", ".tmp");
        Path target = archive.resolve("ranks-" + UUID.randomUUID() + ".json");
        try {
            JSON.writeValue(pending.toFile(), batch);
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
        System.out.println("Saved " + batch.observations().size() + " rank observations to " + target);
    }

    static Batch capture(Request request, CollectMatchesHandler transport, Clock clock) {
        if (request == null || request.puuids() == null || request.puuids().isEmpty() || request.puuids().size() > 50) {
            throw new IllegalArgumentException("Provide 1 to 50 unique Riot PUUIDs");
        }
        String queue = queueType(request.queueId());
        request.puuids().forEach(CollectMatchesHandler::requireRiotPuuid);
        if (new LinkedHashSet<>(request.puuids()).size() != request.puuids().size()) {
            throw new IllegalArgumentException("Duplicate Riot PUUID in rank request");
        }
        var base = transport.riotPlatform(request.platform());
        var observations = new ArrayList<Observation>();
        for (String puuid : request.puuids()) {
            var ranks = ProviderJson.array(transport.riotRankEntries(base, puuid), "Riot League-V4 entries");
            JsonNode rank = null;
            for (JsonNode entry : ranks) {
                if (queue.equals(entry.path("queueType").asText())) {
                    if (rank != null || !puuid.equals(entry.path("puuid").asText())) {
                        throw new IllegalArgumentException("Unexpected Riot rank entry for the requested player and queue");
                    }
                    rank = entry;
                }
            }
            long observedAt = clock.instant().getEpochSecond();
            if (rank == null) {
                observations.add(new Observation(puuid, observedAt, null, null));
            } else {
                observations.add(new Observation(puuid, observedAt, ProviderJson.text(rank.path("tier"), "tier"),
                        ProviderJson.text(rank.path("rank"), "division")));
            }
        }
        return new Batch(request.platform().strip().toUpperCase(Locale.ROOT), request.queueId(), List.copyOf(observations));
    }

    static LeagueRankSnapshots read(Path directory) throws IOException {
        var archive = new LeagueRankSnapshots();
        try (var paths = Files.list(directory)) {
            for (Path path : paths.filter(path -> path.getFileName().toString().matches("ranks-[A-Za-z0-9-]+\\.json"))
                    .sorted().toList()) {
                archive.add(JSON.readValue(path.toFile(), Batch.class));
            }
        }
        return archive;
    }

    void add(Batch batch) {
        queueType(batch.queueId());
        for (Observation observation : batch.observations()) {
            CollectMatchesHandler.requireRiotPuuid(observation.puuid());
            if (observation.observedAt() <= 0) {
                throw new IllegalArgumentException("Rank observation timestamp must be positive");
            }
            var key = new PlayerQueue(batch.platform(), batch.queueId(), observation.puuid());
            var observations = byPlayer.computeIfAbsent(key, unused -> new TreeMap<>());
            Observation existing = observations.putIfAbsent(observation.observedAt(), observation);
            if (existing != null && !existing.equals(observation)) {
                throw new IllegalArgumentException("Conflicting rank observations for the same player and second");
            }
        }
    }

    Integer rankBefore(String platform, int queueId, String puuid, long start) {
        var history = byPlayer.get(new PlayerQueue(platform, queueId, puuid));
        if (history == null) {
            return null;
        }
        var entry = history.lowerEntry(start);
        if (entry == null || start - entry.getKey() > MAX_AGE_SECONDS || entry.getValue().tier() == null
                || entry.getValue().division() == null) {
            return null;
        }
        int tier = TIERS.indexOf(entry.getValue().tier());
        int division = DIVISIONS.indexOf(entry.getValue().division());
        if (tier < 0 || division < 0) {
            return null;
        }
        // Diamond I, Master, Grandmaster and Challenger are four sequential rank steps.
        return tier < 7 ? tier * 4 + division + 1 : 28 + tier - 6;
    }

    private static String queueType(int queue) {
        return switch (queue) {
            case 420 -> "RANKED_SOLO_5x5";
            case 440 -> "RANKED_FLEX_SR";
            default -> throw new IllegalArgumentException("League ranked queue must be 420 or 440");
        };
    }

    private record PlayerQueue(String platform, int queueId, String puuid) {}
}
