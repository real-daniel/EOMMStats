package com.eomm.backend.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.eomm.backend.provider.DeadlockStats.*;

/** Builds item reports and reconstructs shop paths from a bounded sample of ranked matches. */
public final class DeadlockItemDetails {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int SAMPLE_SLICES = 4;
    private static final int MATCHES_PER_SLICE = 400;
    private static final int MIN_BUYS = 5;
    private static final int MIN_HERO_BUYS = 20;
    private static final int INVESTMENT_SPIKE = 4800;
    private static final int CORRUPTED_FLAG = 1 << 23;
    private static final List<Integer> LANE_LIMITS = List.of(3000, 4500, 6000, 8000);
    private static final List<String> CATEGORIES = List.of("weapon", "vitality", "spirit");
    private static final LinkedHashMap<SampleKey, CompletableFuture<HeroDetail>> BUILD_CACHE =
            new LinkedHashMap<>(16, 0.75f, true);

    private DeadlockItemDetails() {}

    public static String load(Filters filters, String kind, String identifier) throws IOException {
        if (!"hero".equals(kind) && !"item".equals(kind)) {
            throw new IllegalArgumentException("Choose hero or item details.");
        }
        long maximum = "hero".equals(kind) ? 255 : 0xffff_ffffL;
        if (identifier == null || !identifier.matches("[1-9][0-9]{0,9}") || Long.parseLong(identifier) > maximum) {
            throw new IllegalArgumentException("Choose a valid hero or item.");
        }
        long id = Long.parseLong(identifier);
        boolean history = "all".equals(filters.window());
        if (history && "item".equals(kind)) {
            throw new IllegalArgumentException("All history is available for hero stats.");
        }
        Instant now = Instant.now();
        Instant through = now.truncatedTo(ChronoUnit.HOURS);
        try {
            var heroCatalog = get(HERO_ASSETS, through);
            var itemCatalog = get(ITEM_ASSETS, through);
            var sampleFilters = history ? new Filters("7d", filters.minRank(), filters.maxRank(), null) : filters;
            var sample = window(sampleFilters, now, through);
            var heroes = catalog(heroCatalog.get());
            var items = catalog(itemCatalog.get());
            if ("hero".equals(kind)) {
                var hero = heroes.get(id);
                if (hero == null) {
                    throw new IllegalArgumentException("Hero details are unavailable.");
                }
                var builds = heroBuilds(sampleFilters, sample, id, hero, items);
                if (history) {
                    var fullWindow = window(filters, now, through);
                    var historicRows = get("v1/analytics/hero-stats" + filters.query(fullWindow.from(), through), through);
                    var overview = heroes(historicRows.get(), heroes).stream()
                            .filter(row -> row.id() == id).findFirst().orElse(null);
                    return JSON.writeValueAsString(new HeroHistory(fullWindow.from().toString(), through.toString(),
                            overview, builds.get()));
                }
                return JSON.writeValueAsString(builds.get());
            }
            var item = items.get(id);
            if (item == null) {
                throw new IllegalArgumentException("Item details are unavailable.");
            }
            return JSON.writeValueAsString(itemDetail(filters, sample, item, heroes, items));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (ExecutionException | DateTimeException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    private static synchronized CompletableFuture<HeroDetail> heroBuilds(
            Filters filters, Window window, long id, JsonNode hero, Map<Long, JsonNode> catalog) {
        var key = new SampleKey(window, filters.minRank(), filters.maxRank(), id);
        var cached = BUILD_CACHE.get(key);
        if (cached != null && !cached.isCompletedExceptionally()) {
            return cached;
        }
        var shop = new HashMap<Long, ShopItem>();
        catalog.values().forEach(item -> {
            var asset = shopItem(item);
            if (asset.cost() > 0 && CATEGORIES.contains(asset.category())) {
                shop.put(asset.id(), asset);
            }
        });
        var sample = new HeroSample(id, shop);
        var requests = new ArrayList<CompletableFuture<Void>>();
        long length = window.through().getEpochSecond() - window.from().getEpochSecond();
        for (int slice = 0; slice < SAMPLE_SLICES && length > 0; slice++) {
            Instant start = window.from().plusSeconds(length * slice / SAMPLE_SLICES);
            Instant end = window.from().plusSeconds(length * (slice + 1) / SAMPLE_SLICES);
            if (start.isBefore(end)) {
                requests.add(streamMatches("v1/matches/metadata" + filters.query(start, end)
                        + "&hero_ids=" + id + "&include_info=true&include_player_info=false&include_player_items=true"
                        + "&order_by=start_time&order_direction=desc&limit=" + MATCHES_PER_SLICE, sample::accept));
            }
        }
        var future = CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new))
                .orTimeout(11, TimeUnit.SECONDS)
                .thenApply(ignored -> sample.report(hero.path("name").asText(), heroIcon(hero), window));
        BUILD_CACHE.put(key, future);
        if (BUILD_CACHE.size() > 24) {
            BUILD_CACHE.pollFirstEntry();
        }
        return future;
    }

    static HeroDetail summarize(List<JsonNode> matches, long hero, String name, String icon,
                                Window window, Map<Long, ShopItem> shop) {
        var sample = new HeroSample(hero, shop);
        matches.forEach(sample::accept);
        return sample.report(name, icon, window);
    }

    private static final class HeroSample {
        private final long hero;
        private final Map<Long, ShopItem> shop;
        private final Map<ShopItem, Totals> first = new HashMap<>();
        private final Map<Integer, Map<ShopItem, Totals>> lanes = new LinkedHashMap<>();
        private final Map<String, Map<List<ShopItem>, Totals>> spikes = new LinkedHashMap<>();
        private final Set<Long> seen = new HashSet<>();
        private int appearances;

        HeroSample(long hero, Map<Long, ShopItem> shop) {
            this.hero = hero;
            this.shop = shop;
            LANE_LIMITS.forEach(limit -> lanes.put(limit, new HashMap<>()));
            CATEGORIES.forEach(category -> spikes.put(category, new HashMap<>()));
        }

        synchronized void accept(JsonNode match) {
            if (!seen.add(match.path("match_id").asLong())) {
                return;
            }
            String winner = match.path("winning_team").asText();
            if (!team(winner) || match.path("not_scored").asBoolean()) {
                return;
            }
            for (JsonNode player : match.path("players")) {
                String side = player.path("team").asText();
                if (player.path("hero_id").asLong() != hero || !team(side) || !player.path("items").isArray()) {
                    continue;
                }
                var buys = purchases(player.path("items"), shop);
                if (buys.isEmpty()) {
                    continue;
                }
                appearances++;
                boolean won = side.equals(winner);
                buys.stream().filter(buy -> !buy.corrupted() && buy.item().tier() == 4).findFirst()
                        .ifPresent(buy -> add(first, buy.item(), buy, won));
                lanes.forEach((limit, totals) -> {
                    var included = new HashSet<ShopItem>();
                    for (var buy : buys) {
                        if (!buy.corrupted() && buy.netWorth() != null && buy.netWorth() < limit
                                && included.add(buy.item())) {
                            add(totals, buy.item(), buy, won);
                        }
                    }
                });
                summarizeSpikes(buys, won, spikes);
            }
        }

        HeroDetail report(String name, String icon, Window window) {
            var laneRows = new LinkedHashMap<Integer, List<BuyRow>>();
            lanes.forEach((limit, items) -> laneRows.put(limit, topBuys(items)));
            var spikeRows = new LinkedHashMap<String, List<SpikeRow>>();
            var exactSpikes = new LinkedHashMap<String, List<SpikeRow>>();
            var spikeMatches = new LinkedHashMap<String, Integer>();
            var exactMatches = new LinkedHashMap<String, Integer>();
            spikes.forEach((category, items) -> {
                spikeRows.put(category, topSpikes(items, false));
                exactSpikes.put(category, topSpikes(items, true));
                spikeMatches.put(category, items.values().stream().mapToInt(totals -> totals.matches).sum());
                exactMatches.put(category, items.entrySet().stream()
                        .filter(entry -> investment(entry.getKey()) == INVESTMENT_SPIKE)
                        .mapToInt(entry -> entry.getValue().matches).sum());
            });
            int firstMatches = first.values().stream().mapToInt(totals -> totals.matches).sum();
            return new HeroDetail(name, icon, window.from().toString(), window.through().toString(), window.patch(),
                    appearances, seen.size(), SAMPLE_SLICES * MATCHES_PER_SLICE, MIN_BUYS, firstMatches,
                    topBuys(first), laneRows, spikeRows, exactSpikes, spikeMatches, exactMatches);
        }
    }

    private static List<Purchase> purchases(JsonNode items, Map<Long, ShopItem> shop) {
        var buys = new ArrayList<Purchase>();
        for (JsonNode row : items) {
            var item = shop.get(row.path("item_id").asLong());
            JsonNode time = row.path("game_time_s");
            if (item == null || !time.isIntegralNumber()) {
                continue;
            }
            int bought = Math.max(0, time.asInt());
            int sold = row.path("sold_time_s").asInt();
            if (sold > 0 && sold <= bought) {
                continue;
            }
            JsonNode worth = row.path("net_worth_at_buy");
            Integer netWorth = worth.isIntegralNumber() && worth.asInt() >= 0 ? worth.asInt() : null;
            boolean corrupted = (row.path("upgrade_info").asLong() & CORRUPTED_FLAG) != 0;
            buys.add(new Purchase(item, bought, sold, netWorth, corrupted));
        }
        buys.sort(Comparator.comparingInt(Purchase::bought));
        return buys;
    }

    private static void summarizeSpikes(List<Purchase> buys, boolean won, Map<String, Map<List<ShopItem>, Totals>> spikes) {
        var boughtAt = new TreeMap<Integer, List<Purchase>>();
        for (var buy : buys) {
            boughtAt.computeIfAbsent(buy.bought(), unused -> new ArrayList<>()).add(buy);
        }
        var held = new ArrayList<Purchase>();
        var reached = new HashSet<String>();
        // A component disappearing in the same second as an upgrade belongs to the old inventory.
        boughtAt.forEach((time, purchases) -> {
            held.removeIf(buy -> buy.sold() > 0 && buy.sold() <= time);
            held.addAll(purchases);
            for (var buy : purchases) {
                String category = buy.item().category();
                if (reached.contains(category) || buy.corrupted()) {
                    continue;
                }
                var inventory = held.stream().map(Purchase::item).filter(item -> category.equals(item.category()))
                        .sorted(Comparator.comparingLong(ShopItem::id)).toList();
                if (investment(inventory) >= INVESTMENT_SPIKE) {
                    reached.add(category);
                    add(spikes.get(category), inventory, buy, won);
                }
            }
        });
    }

    private static int investment(List<ShopItem> items) {
        return items.stream().mapToInt(ShopItem::cost).sum();
    }

    private static boolean team(String team) {
        return "Team0".equals(team) || "Team1".equals(team);
    }

    private static List<BuyRow> topBuys(Map<ShopItem, Totals> items) {
        return items.entrySet().stream()
                .filter(entry -> entry.getValue().matches >= MIN_BUYS)
                .sorted(byResult())
                .limit(8)
                .map(entry -> new BuyRow(entry.getKey(), entry.getValue().result()))
                .toList();
    }

    private static List<SpikeRow> topSpikes(Map<List<ShopItem>, Totals> combos, boolean exact) {
        return combos.entrySet().stream()
                .filter(entry -> entry.getValue().matches >= MIN_BUYS)
                .sorted(byResult())
                .map(entry -> new SpikeRow(entry.getKey(), investment(entry.getKey()),
                        entry.getValue().result()))
                .filter(row -> !exact || row.investment() == INVESTMENT_SPIKE)
                .limit(8)
                .toList();
    }

    private static <K> Comparator<Map.Entry<K, Totals>> byResult() {
        return Comparator.<Map.Entry<K, Totals>>comparingDouble(entry -> entry.getValue().score()).reversed()
                .thenComparing(Comparator.comparingInt((Map.Entry<K, Totals> entry) -> entry.getValue().matches).reversed())
                .thenComparing(entry -> entry.getKey().toString());
    }

    private static <K> void add(Map<K, Totals> totals, K key, Purchase buy, boolean won) {
        totals.computeIfAbsent(key, unused -> new Totals()).add(buy, won);
    }

    private static ItemDetail itemDetail(Filters filters, Window window, JsonNode item,
                                         Map<Long, JsonNode> heroes, Map<Long, JsonNode> items)
            throws InterruptedException, ExecutionException {
        var asset = shopItem(item);
        var hero = filters.hero() == null ? null : heroes.get(filters.hero().longValue());
        String heroName = hero == null ? null : hero.path("name").asText();
        if (!window.from().isBefore(window.through())) {
            return new ItemDetail(asset, heroName, null, List.of(), List.of());
        }
        String query = filters.query(window.from(), window.through());
        String inclusion = "&include_item_ids=" + asset.id();
        var totals = get(itemStatsPath(query, filters), window.through());
        var base = get("v1/analytics/hero-stats" + query, window.through());
        var buyers = get("v1/analytics/hero-stats" + query + inclusion, window.through());
        var netWorth = request("v1/analytics/item-stats" + query + inclusion + heroFilter(filters)
                + "&bucket=net_worth_by_5000&min_matches=" + MIN_HERO_BUYS);
        long appearances = appearances(base.get(), filters.hero());
        var overview = items(totals.get(), items, appearances).stream().filter(row -> row.id() == asset.id())
                .findFirst().orElse(null);
        var byHero = heroes(buyers.get(), heroes).stream().filter(row -> row.matches() >= MIN_HERO_BUYS)
                .sorted(Comparator.comparingLong(Hero::matches).reversed()).limit(12).toList();
        var bands = netWorth.get().valueStream().filter(row -> row.path("item_id").asLong() == asset.id())
                .sorted(Comparator.comparingInt(row -> row.path("bucket").asInt()))
                .map(row -> new NetWorthBand(row.path("bucket").asInt(), row.path("matches").asLong(),
                        row.path("wins").asLong(), row.path("losses").asLong(), row.path("avg_buy_time_s").asDouble()))
                .toList();
        return new ItemDetail(asset, heroName, overview, byHero, bands);
    }

    private static ShopItem shopItem(JsonNode asset) {
        return new ShopItem(asset.path("id").asLong(), asset.path("name").asText(), itemIcon(asset),
                asset.path("item_slot_type").asText(), asset.path("item_tier").asInt(), asset.path("cost").asInt());
    }

    private static final class Totals {
        private int matches;
        private int wins;
        private long time;
        private long netWorth;
        private int netWorthSamples;

        void add(Purchase buy, boolean won) {
            matches++;
            wins += won ? 1 : 0;
            time += buy.bought();
            if (buy.netWorth() != null) {
                netWorth += buy.netWorth();
                netWorthSamples++;
            }
        }

        Result result() {
            return new Result(matches, wins, (double) time / matches,
                    netWorthSamples == 0 ? null : (double) netWorth / netWorthSamples);
        }

        double score() {
            double rate = (double) wins / matches;
            double z = 1.96;
            double variance = (rate * (1 - rate) + z * z / (4 * matches)) / matches;
            return (rate + z * z / (2 * matches) - z * Math.sqrt(variance)) / (1 + z * z / matches);
        }
    }

    private record SampleKey(Window window, Integer minRank, Integer maxRank, long hero) {}
    private record Purchase(ShopItem item, int bought, int sold, Integer netWorth, boolean corrupted) {}
    record ShopItem(long id, String name, String icon, String category, int tier, int cost) {}
    record Result(int matches, int wins, double buyTime, Double netWorth) {}
    record BuyRow(ShopItem item, Result result) {}
    record SpikeRow(List<ShopItem> items, int investment, Result result) {}
    record HeroDetail(String name, String icon, String from, String through, String patch, int appearances,
                      int matchesScanned, int sampleLimit, int minimumMatches, int firstMatches,
                      List<BuyRow> firstTierFour,
                      Map<Integer, List<BuyRow>> lanes, Map<String, List<SpikeRow>> spikes,
                      Map<String, List<SpikeRow>> exactSpikes, Map<String, Integer> spikeMatches,
                      Map<String, Integer> exactMatches) {}
    record HeroHistory(String from, String through, Hero overview, HeroDetail purchases) {}
    record NetWorthBand(int from, long matches, long wins, long losses, double buyTime) {}
    record ItemDetail(ShopItem item, String selectedHero, Item overview, List<Hero> byHero, List<NetWorthBand> netWorth) {}
}
