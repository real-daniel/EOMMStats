package com.eomm.backend.provider;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.eomm.backend.provider.DeadlockItemDetails.*;
import static com.eomm.backend.provider.DeadlockStats.*;

/** Builds rank-specific purchase totals once for each ranked match and publishes them by hero and UTC day. */
public final class HeroPurchaseArchive {
    public static final String PREFIX = "cohorts/deadlock/ranked/rolling/hours/v1/purchases/";
    private static final long HOUR = 3600;
    private static final long DAY = 86400;
    private static final int REFRESH_HOURS = 3;

    private HeroPurchaseArchive() {}

    @FunctionalInterface
    public interface Reader {
        Day read(String key) throws IOException;

        default Progress progress(String key) throws IOException {
            return null;
        }
    }

    public interface Store extends Reader {
        void save(String key, Day day) throws IOException;
        @Override
        Progress progress(String key) throws IOException;
        void saveProgress(String key, Progress progress) throws IOException;
    }

    public record Day(Map<Long, List<Slice>> hours) {}
    public record Slice(long from, long through, Map<Integer, PurchasePage> ranks) {}
    public record Progress(long from, long through) {}

    static String shopKey(Map<Long, ShopItem> shop) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            new TreeMap<>(shop).values().forEach(item -> digest.update(
                    (item.id() + ":" + item.cost() + ":" + item.tier() + ":" + item.category() + "\n")
                            .getBytes(StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static String dayKey(String shop, long day, long hero) {
        return PREFIX + shop + "/" + day + "/" + hero + ".json.gz";
    }

    static String progressKey(String shop) {
        return PREFIX + shop + "/coverage.json.gz";
    }

    static PurchasePage select(Day day, long from, long through, Filters filters, Map<Long, ShopItem> shop) {
        var totals = new HeroSample(0, shop);
        long cursor = from;
        for (long hour = from / HOUR * HOUR; hour < through; hour += HOUR) {
            for (var slice : day.hours().getOrDefault(hour, List.of())) {
                if (slice.through() <= from) continue;
                if (cursor >= through) break;
                if (slice.from() != cursor || slice.through() > through) return null;
                slice.ranks().forEach((badge, page) -> {
                    if ((filters.minRank() == null || badge >= filters.minRank() * 10 + 1)
                            && (filters.maxRank() == null || (badge > 0 && badge <= filters.maxRank() * 10 + 6))) {
                        totals.merge(page);
                    }
                });
                cursor = slice.through();
            }
        }
        return cursor == through ? totals.report(null, true) : null;
    }

    public static void refresh(Store store, Instant now, int maxHours, Duration budget)
            throws IOException, InterruptedException, ExecutionException {
        var through = now.truncatedTo(ChronoUnit.HOURS);
        var deadline = Instant.now().plus(budget);
        var shop = loadShop(currentShopVersion(through), through);
        String shopId = shopKey(shop);
        var heroes = catalog(get(HERO_ASSETS, through).get()).keySet();
        var patches = get(DeadlockPatches.PATH, through).get();
        var boundaries = new TreeSet<Long>();
        patches.valueStream().filter(DeadlockPatches::isPatch)
                .map(patch -> Instant.parse(patch.path("pub_date").asText()).getEpochSecond())
                .forEach(boundaries::add);
        long end = through.getEpochSecond();
        long needed = Math.min(end - 30 * DAY, window(new Filters("patch", null, null, null), through)
                .from().getEpochSecond());
        long lower = needed / HOUR * HOUR;
        String stateKey = progressKey(shopId);
        var previous = store.progress(stateKey);
        long recent = end - REFRESH_HOURS * HOUR;
        var state = previous == null ? new Progress(recent, recent) : previous;

        // Fill new hours first and then replace the recent overlap to include late-arriving records.
        var hours = new ArrayList<Long>();
        for (long hour = Math.max(lower, state.through()); hour < end && hours.size() < maxHours; hour += HOUR) {
            hours.add(hour);
        }
        for (long hour = Math.max(recent, state.from()); hour < state.through() && hours.size() < maxHours; hour += HOUR) {
            hours.add(hour);
        }
        for (long hour = state.from() - HOUR; hour >= lower && hours.size() < maxHours; hour -= HOUR) {
            hours.add(hour);
        }

        for (long hour : hours) {
            if (!Instant.now().isBefore(deadline)) break;
            long day = hour / DAY * DAY;
            var cuts = new ArrayList<Long>();
            cuts.add(hour);
            cuts.addAll(boundaries.subSet(hour, false, hour + HOUR, false));
            cuts.add(hour + HOUR);
            var byHero = new HashMap<Long, List<Slice>>();
            for (int i = 1; i < cuts.size(); i++) {
                long start = cuts.get(i - 1);
                long stop = cuts.get(i);
                var batch = collect(start, stop, shop);
                var ids = new HashSet<>(heroes);
                ids.addAll(batch.samples.keySet());
                for (long hero : ids) {
                    byHero.computeIfAbsent(hero, ignored -> new ArrayList<>())
                            .add(new Slice(start, stop, batch.ranks(hero)));
                }
            }
            for (var entry : byHero.entrySet()) {
                String key = dayKey(shopId, day, entry.getKey());
                var old = store.read(key);
                var savedHours = old == null ? new HashMap<Long, List<Slice>>() : new HashMap<>(old.hours());
                savedHours.put(hour, entry.getValue());
                store.save(key, new Day(savedHours));
            }
            state = new Progress(Math.min(state.from(), hour), Math.max(state.through(), hour + HOUR));
            store.saveProgress(stateKey, state);
            System.out.printf("Published hero purchases for %s to %s%n",
                    Instant.ofEpochSecond(hour), Instant.ofEpochSecond(hour + HOUR));
        }
    }

    private static Batch collect(long from, long through, Map<Long, ShopItem> shop)
            throws ExecutionException, InterruptedException {
        var filters = new Filters("24h", null, null, null);
        var batch = new Batch(shop);
        int count;
        do {
            count = batch.count;
            streamMatches(matchPagePath(filters, from, through, 0, batch.lastMatch), batch::accept)
                    .orTimeout(20, TimeUnit.SECONDS).get();
        } while (batch.count - count == PAGE_SIZE);
        return batch;
    }

    static final class Batch {
        private final Map<Long, ShopItem> shop;
        private final Map<Long, Map<Integer, HeroSample>> samples = new HashMap<>();
        private long lastMatch;
        private int count;

        Batch(Map<Long, ShopItem> shop) {
            this.shop = shop;
        }

        void accept(JsonNode match) {
            long id = match.path("match_id").asLong();
            if (id <= lastMatch) throw new IllegalStateException("Match metadata did not advance in match ID order.");
            lastMatch = id;
            count++;
            String winner = match.path("winning_team").asText();
            boolean scored = team(winner) && !match.path("not_scored").asBoolean();
            int badge = match.path("average_badge").asInt();
            for (var player : match.path("players")) {
                long hero = player.path("hero_id").asLong();
                if (hero <= 0 || hero > 255) continue;
                var stats = samples.computeIfAbsent(hero, ignored -> new HashMap<>())
                        .computeIfAbsent(badge, ignored -> new HeroSample(hero, shop));
                stats.countMatch(id);
                if (scored) stats.acceptPlayer(player, winner);
            }
        }

        Map<Integer, PurchasePage> ranks(long hero) {
            var ranks = new HashMap<Integer, PurchasePage>();
            samples.getOrDefault(hero, Map.of()).forEach((badge, stats) -> ranks.put(badge, stats.report(null, false)));
            return ranks;
        }
    }
}
