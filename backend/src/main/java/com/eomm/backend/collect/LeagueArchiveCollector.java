package com.eomm.backend.collect;

import com.eomm.backend.collect.LeagueRankedSample.ObservedMatch;
import com.eomm.backend.analyze.PatchComparisonEndpoint;
import com.eomm.backend.model.Game;
import com.eomm.backend.model.Match;
import com.eomm.backend.model.MatchHistory;
import com.eomm.backend.model.PlayerReference;
import com.eomm.backend.provider.ProviderJson;
import com.fasterxml.jackson.databind.JsonNode;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Keeps a continuous archive around the latest completed hour using a fixed ranked panel. */
public final class LeagueArchiveCollector {
    static final String ROOT = "analyses/league/archive/";
    static final String STATE_KEY = ROOT + "state-v1.json.gz";
    public static final String LATEST = ROOT + "latest.json";
    private static final String PLATFORM = "NA1";
    private static final String QUEUE = "420";
    private static final long DAY = 86_400;
    private static final long WEEK = 7 * DAY;
    private static final int MAX_DOCUMENT = 12 * 1024 * 1024;
    private static final Comparator<ObservedMatch> BY_START = Comparator.comparingLong(ObservedMatch::startedAtEpochSeconds)
            .thenComparing(ObservedMatch::id);

    private final CollectMatchesHandler riot;
    private final ArchiveStorage storage;
    private final Pacer pacer = new Pacer();

    private LeagueArchiveCollector(CollectMatchesHandler riot, ArchiveStorage storage) {
        this.riot = riot;
        this.storage = storage;
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 1 || args[0].isBlank()) {
            throw new IllegalArgumentException("Usage: LeagueArchiveCollector <private bucket>");
        }
        try (var s3 = S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build()) {
            new LeagueArchiveCollector(new CollectMatchesHandler(), new ArchiveStorage(s3, args[0])).refresh(Instant.now());
        }
    }

    private void refresh(Instant now) throws IOException, InterruptedException {
        long recentEnd = ArchiveIndex.completedThrough(now).getEpochSecond();
        State state = storage.readIfAvailable(STATE_KEY, State.class, MAX_DOCUMENT);
        if (state == null) {
            state = new State(panel(), recentEnd - DAY, recentEnd - DAY, null, 0, Map.of());
        }
        var days = new TreeMap<LocalDate, Day>();
        for (var item : state.partitions().entrySet()) {
            days.put(LocalDate.parse(item.getKey()), storage.read(item.getValue(), Day.class, MAX_DOCUMENT));
        }
        var known = new HashSet<String>();
        days.values().forEach(day -> day.matches().forEach(match -> known.add(match.id())));
        var changed = new HashSet<LocalDate>();
        URI base = riot.riotRoute(PLATFORM);

        long end = Math.max(state.end(), Math.min(recentEnd, state.end() + DAY));
        if (end > state.end()) {
            addSlice(base, state.seeds(), Math.max(state.start(), state.end() - 2 * 3_600), end, days, changed, known);
        }
        Patch patch = patch(days, state);
        long oldest = oldest(end, patch);
        long start = state.start();
        if (state.end() > state.start() && start > oldest) {
            long earlier = Math.max(oldest, start - DAY);
            addSlice(base, state.seeds(), earlier, start, days, changed, known);
            start = earlier;
            patch = patch(days, state);
            oldest = oldest(end, patch);
        }
        // Dates straddling the oldest match are kept as a unit. The report uses the exact cutoff.
        days.headMap(date(oldest), false).clear();
        long coveredFrom = Math.max(start, oldest);
        var partitions = new TreeMap<String, String>();
        String revision = UUID.randomUUID().toString();
        for (var entry : days.entrySet()) {
            String day = entry.getKey().toString();
            String key = state.partitions().get(day);
            if (key == null || changed.contains(entry.getKey())) {
                key = ROOT + "days/" + day + "/" + revision + ".json.gz";
                storage.put(key, entry.getValue());
            }
            partitions.put(day, key);
        }
        var next = new State(state.seeds(), coveredFrom, end, patch == null ? null : patch.version(),
                patch == null ? 0 : patch.startedAt(), Map.copyOf(partitions));
        // Commit the archive only after all its referenced partitions have been written.
        storage.put(STATE_KEY, next);
        publish(now, recentEnd, next, days, patch);
    }

    private List<String> panel() throws InterruptedException {
        URI platform = riot.riotPlatform(PLATFORM);
        var players = new LinkedHashSet<String>();
        for (String tier : List.of("BRONZE", "SILVER", "GOLD", "PLATINUM", "EMERALD", "DIAMOND")) {
            pacer.beforeRequest();
            var entries = ProviderJson.array(riot.riotLadderPage(platform, 420, tier), "Riot ranked ladder");
            var eligible = new ArrayList<String>();
            for (JsonNode entry : entries) {
                String puuid = entry.path("puuid").asText();
                if (!entry.path("inactive").asBoolean() && puuid.matches("[A-Za-z0-9_-]{1,128}")) {
                    eligible.add(puuid);
                }
            }
            players.addAll(eligible.stream().distinct().sorted(RankedMatchEvidence.SAMPLE_ORDER).limit(4).toList());
        }
        if (players.isEmpty()) {
            throw new IllegalStateException("Riot did not return a ranked panel");
        }
        return List.copyOf(players);
    }

    private void addSlice(URI base, List<String> panel, long start, long end, Map<LocalDate, Day> days,
                          Set<LocalDate> changed, Set<String> known) throws InterruptedException {
        var ids = new LinkedHashSet<String>();
        for (String player : panel) {
            for (int offset = 0; ; offset += 100) {
                pacer.beforeRequest();
                String prefix = "by-puuid/" + player + "/ids?queue=420&startTime=" + start + "&endTime=" + end;
                var listing = ProviderJson.array(riot.riotGet(base, prefix + "&start=" + offset + "&count=100"),
                        "Riot match IDs");
                for (JsonNode row : listing) {
                    String id = CollectMatchesHandler.riotMatchId(row);
                    if (id.startsWith(PLATFORM + "_") && !known.contains(id)) {
                        ids.add(id);
                    }
                }
                if (listing.size() < 100) {
                    break;
                }
                if (offset >= 900) {
                    throw new IllegalStateException("Riot match listing did not finish for the interval");
                }
            }
        }

        var additions = new LinkedHashMap<String, ObservedMatch>();
        for (String id : ids) {
            pacer.beforeRequest();
            var match = LeagueMatchV5.read(riot.riotMatch(base, id), QUEUE);
            if (match != null && match.startedAtEpochSeconds() >= start && match.startedAtEpochSeconds() < end) {
                additions.put(id, match);
            }
        }
        var timelineIds = additions.values().stream().filter(match -> match.shape().winner() != null
                        && match.shape().durationSeconds() != null
                        && match.shape().durationSeconds() >= LeagueMatchV5.SHAPE_THRESHOLDS.comebackAtSeconds())
                .map(ObservedMatch::id).sorted(RankedMatchEvidence.SAMPLE_ORDER).limit(8).toList();
        for (String id : timelineIds) {
            pacer.beforeRequest();
            try {
                additions.put(id, LeagueMatchV5.withTimeline(additions.get(id), riot.riotGet(base, id + "/timeline")));
            } catch (CollectMatchesHandler.RiotHttpException exception) {
                if (exception.status != 404) {
                    throw exception;
                }
            }
        }
        for (ObservedMatch match : additions.values()) {
            LocalDate date = date(match.startedAtEpochSeconds());
            Day day = days.computeIfAbsent(date, unused -> new Day(new ArrayList<>(), new HashSet<>()));
            day.matches().add(match);
            if (timelineIds.contains(match.id())) {
                day.timelines().add(match.id());
            }
            known.add(match.id());
            changed.add(date);
        }
        System.out.println("Collected " + additions.size() + " unique NA ranked matches in a completed interval.");
    }

    static long oldest(long end, Patch patch) {
        if (patch == null || patch.startedAt() == 0) {
            return end - 30 * DAY;
        }
        if (patch.startedAt() >= end) {
            return end - WEEK - DAY;
        }
        return Math.min(ArchiveIndex.windowStart(end, patch.startedAt()) - DAY,
                patch.startedAt() - Math.min(WEEK, end - patch.startedAt()));
    }

    private static Patch patch(Map<LocalDate, Day> days, State state) {
        var firstByPatch = new HashMap<String, Long>();
        for (Day day : days.values()) {
            for (ObservedMatch match : day.matches()) {
                if (match.patch() != null) {
                    firstByPatch.merge(match.patch(), match.startedAtEpochSeconds(), Math::min);
                }
            }
        }
        String current = firstByPatch.keySet().stream().max(Comparator.comparingLong(LeagueArchiveCollector::versionOrder))
                .orElse(state.patch());
        if (current == null) {
            return null;
        }
        long first = firstByPatch.getOrDefault(current, Long.MAX_VALUE);
        if (current.equals(state.patch()) && state.patchStart() > 0) {
            first = Math.min(first, state.patchStart());
        } else if (firstByPatch.size() < 2) {
            first = 0; // Until a previous version is observed, this is only a lower bound on patch age.
        }
        return new Patch(current, first == Long.MAX_VALUE ? 0 : first);
    }

    private static long versionOrder(String version) {
        String[] parts = version.split("\\.");
        return 1_000L * Integer.parseInt(parts[0]) + Integer.parseInt(parts[1]);
    }

    private void publish(Instant now, long recentEnd, State state, Map<LocalDate, Day> days, Patch patch) throws IOException {
        List<ObservedMatch> matches = days.values().stream().flatMap(day -> day.matches().stream())
                .filter(match -> match.startedAtEpochSeconds() >= state.start() && match.startedAtEpochSeconds() < state.end())
                .sorted(BY_START).toList();
        if (matches.isEmpty()) {
            throw new IOException("No ranked League matches have been collected");
        }
        Set<String> requestedTimelines = new HashSet<>();
        days.values().forEach(day -> requestedTimelines.addAll(day.timelines()));
        var lookup = new HashMap<String, ObservedMatch>();
        matches.forEach(match -> lookup.put(match.id(), match));
        var complete = sample(state.seeds(), matches, requestedTimelines, state.start(), state.end());
        long patchStart = patch == null ? 0 : patch.startedAt();
        long visible = patchStart == 0 ? Math.min(state.start(), state.end() - WEEK)
                : ArchiveIndex.windowStart(state.end(), patchStart);
        long visibleStart = Math.max(state.start(), visible);
        var index = ArchiveIndex.build("LEAGUE_OF_LEGENDS", PLATFORM, QUEUE, visibleStart, state.end(), now,
                patch == null ? null : patch.version(), complete.seeds().stream().map(LeagueRankedSample.SeedHistory::history).toList(),
                matches.stream().map(match -> new Match(match.id(), match.startedAtEpochSeconds(), QUEUE, Match.Outcome.OTHER)).toList(),
                match -> lookup.get(match.id()).patch(),
                match -> lookup.get(match.id()).endedAtEpochSeconds() == null ? -1 : lookup.get(match.id()).endedAtEpochSeconds());
        storage.put(ArchiveIndex.LEAGUE_KEY, index);
        var ranges = new LinkedHashMap<String, Long>();
        ranges.put("12h", state.end() - 12 * 3_600);
        ranges.put("24h", state.end() - DAY);
        ranges.put("7d", state.end() - WEEK);
        if (patchStart > 0 && patchStart < state.end()) {
            ranges.put("patch", patchStart);
        }
        PatchComparisonEndpoint.Result patchComparison = null;
        long comparisonWindow = Math.min(WEEK, state.end() - patchStart);
        if (patchStart > 0 && comparisonWindow > 0 && state.start() <= patchStart - comparisonWindow) {
            var input = LeagueAnalysisInputs.from(complete, patchStart, comparisonWindow, new LeagueRankSnapshots());
            patchComparison = new PatchComparisonEndpoint().analyze(input.patchComparison());
        }
        var snapshots = new LinkedHashMap<String, LeagueDashboardReport>();
        for (var entry : ranges.entrySet()) {
            long from = Math.max(entry.getValue(), state.start());
            var subset = matches.stream().filter(match -> match.startedAtEpochSeconds() >= from
                    && (!"patch".equals(entry.getKey()) || patch.version().equals(match.patch()))).toList();
            var sample = sample(state.seeds(), subset, requestedTimelines, from, state.end());
            var report = LeagueDashboardReport.from(new LeagueRankedCollector.Output(sample,
                    LeagueAnalysisInputs.from(sample, null, null, new LeagueRankSnapshots())));
            snapshots.put(entry.getKey(), report.withPatchComparison(patchComparison));
        }
        storage.putReport(LATEST, new Report(now.toString(),
                state.start() > visible || state.end() < recentEnd || state.start() > oldest(state.end(), patch),
                patchStart > 0 ? new PatchLabel("Patch " + patch.version() + " first observed", Instant.ofEpochSecond(patchStart).toString()) : null,
                patchStart > 0 ? "available" : "waiting", snapshots));
    }

    private static LeagueRankedSample sample(List<String> seeds, List<ObservedMatch> matches, Set<String> timelines,
                                             long from, long end) {
        var byPlayer = new HashMap<String, List<Match>>();
        seeds.forEach(seed -> byPlayer.put(seed, new ArrayList<>()));
        for (ObservedMatch match : matches) {
            addSeedMatches(byPlayer, match, match.team0(), true);
            addSeedMatches(byPlayer, match, match.team1(), false);
        }
        var histories = seeds.stream().map(seed -> new LeagueRankedSample.SeedHistory(
                new MatchHistory(new PlayerReference(Game.LEAGUE_OF_LEGENDS, seed, PLATFORM), List.copyOf(byPlayer.get(seed))),
                false, from)).toList();
        return new LeagueRankedSample(PLATFORM, QUEUE, from, end, histories, matches,
                (int) matches.stream().filter(match -> timelines.contains(match.id())).count(),
                (int) matches.stream().filter(match -> !match.shape().checkpoints().isEmpty()).count());
    }

    private static void addSeedMatches(Map<String, List<Match>> byPlayer, ObservedMatch match,
                                       List<LeagueRankedSample.Participant> team, boolean team0) {
        for (var participant : team) {
            var history = byPlayer.get(participant.puuid());
            if (history != null) {
                history.add(new Match(match.id(), match.startedAtEpochSeconds(), QUEUE,
                        LeagueMatchV5.outcome(match, team0)));
            }
        }
    }

    private static LocalDate date(long epochSeconds) {
        return Instant.ofEpochSecond(epochSeconds).atOffset(ZoneOffset.UTC).toLocalDate();
    }

    record State(List<String> seeds, long start, long end, String patch, long patchStart, Map<String, String> partitions) {}
    record Day(List<ObservedMatch> matches, Set<String> timelines) {}
    record Patch(String version, long startedAt) {}
    record PatchLabel(String title, String publishedAt) {}
    record Report(String publishedAt, boolean buildingCoverage, PatchLabel patch, String patchStatus,
                  Map<String, LeagueDashboardReport> snapshots) {}

    /** Leaves room under Riot's published personal-key rate for manual lookups and retries. */
    private static final class Pacer {
        private long next;
        private boolean started;

        void beforeRequest() throws InterruptedException {
            long wait = next - System.nanoTime();
            if (started && wait > 0) {
                Thread.sleep(Duration.ofNanos(wait));
            }
            next = System.nanoTime() + 1_500_000_000L;
            started = true;
        }
    }
}
