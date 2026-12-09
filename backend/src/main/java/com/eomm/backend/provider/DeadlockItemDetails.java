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
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.eomm.backend.provider.DeadlockStats.*;

/** Builds item reports and aggregates ranked shop paths one page at a time. */
public final class DeadlockItemDetails {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String CLIENT_VERSIONS = "v1/assets/client-versions";
    static final int PAGE_SIZE = 1000;
    private static final int MIN_BUYS = 5;
    private static final int MIN_HERO_BUYS = 20;
    private static final int INVESTMENT_SPIKE = 4800;
    private static final int CORRUPTED_FLAG = 1 << 23;
    private static final List<Integer> LANE_LIMITS = List.of(3000, 4500, 6000, 8000);
    private static final List<String> CATEGORIES = List.of("weapon", "vitality", "spirit");
    private static final LinkedHashMap<PageKey, CompletableFuture<PurchasePage>> PAGE_CACHE =
            new LinkedHashMap<>(16, 0.75f, true);

    private DeadlockItemDetails() {}

    public static String load(HeroPurchaseArchive.Reader archive, Filters filters, String kind, String identifier)
            throws IOException {
        if (!"hero".equals(kind) && !"item".equals(kind)) {
            throw new IllegalArgumentException("Choose hero or item details.");
        }
        long maximum = "hero".equals(kind) ? 255 : 0xffff_ffffL;
        if (identifier == null || !identifier.matches("[1-9][0-9]{0,9}") || Long.parseLong(identifier) > maximum) {
            throw new IllegalArgumentException("Choose a valid hero or item.");
        }
        long id = Long.parseLong(identifier);
        Instant through = Instant.now().truncatedTo(ChronoUnit.HOURS);
        try {
            var heroCatalog = get(HERO_ASSETS, through);
            long shopVersion = "hero".equals(kind) ? currentShopVersion(through) : 0;
            var itemCatalog = get(shopVersion == 0 ? ITEM_ASSETS : versionedShop(shopVersion), through);
            var sample = window(filters, through);
            var heroes = catalog(heroCatalog.get());
            var items = catalog(itemCatalog.get());
            if ("hero".equals(kind)) {
                var hero = heroes.get(id);
                if (hero == null) {
                    throw new IllegalArgumentException("Hero details are unavailable.");
                }
                var shop = shop(items);
                if (archive != null) {
                    var coverage = archive.progress(HeroPurchaseArchive.progressKey(HeroPurchaseArchive.shopKey(shop)));
                    if (coverage != null && coverage.through() >= through.minus(3, ChronoUnit.HOURS).getEpochSecond()
                            && coverage.through() <= through.getEpochSecond()) {
                        var saved = window(filters, Instant.ofEpochSecond(coverage.through()));
                        if (coverage.from() <= saved.from().getEpochSecond()
                                && java.util.Objects.equals(saved.patch(), sample.patch())) {
                            sample = saved;
                        }
                    }
                }
                return JSON.writeValueAsString(new HeroDetail(hero.path("name").asText(), heroIcon(hero),
                        sample.from().toString(), sample.through().toString(), sample.patch(), MIN_BUYS,
                        LANE_LIMITS, shopVersion, shop));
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

    public static String loadPurchases(HeroPurchaseArchive.Reader archive, Filters filters, String hero, String cutoffValue,
                                       String dayValue, String cursorValue, String versionValue) throws IOException {
        int id = (int) positiveInteger(hero, 255, "hero");
        long cutoff = positiveInteger(cutoffValue, Long.MAX_VALUE / 2, "report time");
        long day = positiveInteger(dayValue, Long.MAX_VALUE / 2, "match date");
        long version = positiveInteger(versionValue, 0xffff_ffffL, "shop version");
        long after = cursorValue == null ? 0 : positiveInteger(cursorValue, Long.MAX_VALUE / 2, "match cursor");
        var now = Instant.now();
        var hour = now.truncatedTo(ChronoUnit.HOURS);
        if (cutoff % 3600 != 0 || cutoff > hour.getEpochSecond()
                || cutoff < hour.minus(1, ChronoUnit.DAYS).getEpochSecond() || day % 86400 != 0) {
            throw new IllegalArgumentException("Open hero stats again to refresh the reporting window.");
        }
        var through = Instant.ofEpochSecond(cutoff);
        try {
            // Use the same patch selected by the report, even if a later patch appears mid-scan.
            var report = window(filters, through);
            long start = Math.max(day, report.from().getEpochSecond());
            long end = Math.min(day + 86400, cutoff);
            if (start >= end) {
                throw new IllegalArgumentException("Choose a day in the reporting window.");
            }
            if (after == 0 && archive != null) {
                var shop = loadShop(version, hour);
                var saved = archive.read(HeroPurchaseArchive.dayKey(HeroPurchaseArchive.shopKey(shop), day, id));
                if (saved != null) {
                    var combined = HeroPurchaseArchive.select(saved, start, end, filters, shop);
                    if (combined != null) {
                        return JSON.writeValueAsString(combined);
                    }
                }
            }
            var key = new PageKey(start, end, filters.minRank(), filters.maxRank(), id, after, version);
            return JSON.writeValueAsString(purchasePage(filters, key, hour).get());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (ExecutionException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    private static long positiveInteger(String value, long maximum, String field) {
        if (value == null || !value.matches("[1-9][0-9]{0,17}") || Long.parseLong(value) > maximum) {
            throw new IllegalArgumentException("Choose a valid " + field + ".");
        }
        return Long.parseLong(value);
    }

    private static Map<Long, ShopItem> shop(Map<Long, JsonNode> items) {
        var shop = new HashMap<Long, ShopItem>();
        items.values().forEach(item -> {
            var asset = shopItem(item);
            if (asset.cost() > 0 && CATEGORIES.contains(asset.category())) {
                shop.put(asset.id(), asset);
            }
        });
        return shop;
    }

    static long currentShopVersion(Instant hour) throws IOException, ExecutionException, InterruptedException {
        var versions = get(CLIENT_VERSIONS, hour).get();
        long latest = versions.path(versions.size() - 1).asLong();
        if (latest <= 0) throw new IOException(UNAVAILABLE);
        return latest;
    }

    static Map<Long, ShopItem> loadShop(long version, Instant hour) throws InterruptedException, ExecutionException {
        return shop(catalog(get(versionedShop(version), hour).get()));
    }

    private static String versionedShop(long version) {
        return ITEM_ASSETS + "?client_version=" + version;
    }

    private static synchronized CompletableFuture<PurchasePage> purchasePage(Filters filters, PageKey key, Instant hour) {
        var cached = PAGE_CACHE.get(key);
        if (cached != null && !cached.isCompletedExceptionally()) {
            return cached;
        }
        var page = get(versionedShop(key.shopVersion()), hour).thenCompose(items -> {
            var totals = new HeroSample(key.hero(), shop(catalog(items)));
            String path = matchPagePath(filters, key.start(), key.end(), key.hero(), key.after());
            return streamMatches(path, totals::accept).orTimeout(11, TimeUnit.SECONDS)
                    .thenApply(ignored -> totals.page(key.after()));
        });
        PAGE_CACHE.put(key, page);
        if (PAGE_CACHE.size() > 96) {
            PAGE_CACHE.pollFirstEntry();
        }
        return page;
    }

    static String matchPagePath(Filters filters, long start, long end, long hero, long after) {
        return "v1/matches/metadata" + filters.query(Instant.ofEpochSecond(start), Instant.ofEpochSecond(end))
                + (hero == 0 ? "" : "&hero_ids=" + hero)
                + "&include_info=true&include_player_info=false&include_player_items=true"
                + "&order_by=match_id&order_direction=asc&limit=" + PAGE_SIZE
                + (after == 0 ? "" : "&min_match_id=" + (after + 1));
    }

    static PurchasePage summarize(List<JsonNode> matches, long hero, Map<Long, ShopItem> shop) {
        var totals = new HeroSample(hero, shop);
        matches.forEach(totals::accept);
        return totals.page(0);
    }

    static final class HeroSample {
        private final long hero;
        private final Map<Long, ShopItem> shop;
        private final Map<ShopItem, Totals> first = new HashMap<>();
        private final Map<Integer, Map<ShopItem, Totals>> lanes = new LinkedHashMap<>();
        private final Map<String, Map<List<ShopItem>, Totals>> spikes = new LinkedHashMap<>();
        private long lastMatch;
        private int matchesScanned;
        private int appearances;

        HeroSample(long hero, Map<Long, ShopItem> shop) {
            this.hero = hero;
            this.shop = shop;
            LANE_LIMITS.forEach(limit -> lanes.put(limit, new HashMap<>()));
            CATEGORIES.forEach(category -> spikes.put(category, new HashMap<>()));
        }

        void accept(JsonNode match) {
            long id = match.path("match_id").asLong();
            if (id <= lastMatch) {
                throw new IllegalStateException("Match metadata did not advance in match ID order.");
            }
            lastMatch = id;
            matchesScanned++;
            String winner = match.path("winning_team").asText();
            if (team(winner) && !match.path("not_scored").asBoolean()) {
                for (JsonNode player : match.path("players")) {
                    if (player.path("hero_id").asLong() == hero) {
                        acceptPlayer(player, winner);
                    }
                }
            }
        }

        void acceptPlayer(JsonNode player, String winner) {
            String side = player.path("team").asText();
            if (!team(side) || !player.path("items").isArray()) return;
            var buys = purchases(player.path("items"), shop);
            if (buys.isEmpty()) return;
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

        void countMatch(long id) {
            if (lastMatch != id) {
                lastMatch = id;
                matchesScanned++;
            }
        }

        void merge(PurchasePage page) {
            matchesScanned += page.matchesScanned();
            appearances += page.appearances();
            mergeBuyTotals(first, page.firstTierFour());
            page.lanes().forEach((cutoff, rows) -> mergeBuyTotals(lanes.get(cutoff), rows));
            page.spikes().forEach((category, rows) -> rows.forEach(row -> {
                var items = row.ids().stream().map(shop::get).toList();
                spikes.get(category).computeIfAbsent(items, ignored -> new Totals()).merge(row.totals());
            }));
        }

        private void mergeBuyTotals(Map<ShopItem, Totals> target, List<BuyTotal> rows) {
            rows.forEach(row -> target.computeIfAbsent(shop.get(row.id()), ignored -> new Totals()).merge(row.totals()));
        }

        PurchasePage page(long after) {
            if (matchesScanned > 0 && lastMatch <= after) {
                throw new IllegalStateException("Match metadata cursor did not advance.");
            }
            return report(matchesScanned == PAGE_SIZE ? lastMatch : null, false);
        }

        PurchasePage report(Long next, boolean prepared) {
            var laneRows = new LinkedHashMap<Integer, List<BuyTotal>>();
            lanes.forEach((limit, items) -> laneRows.put(limit, buyTotals(items)));
            var spikeRows = new LinkedHashMap<String, List<SpikeTotal>>();
            spikes.forEach((category, items) -> spikeRows.put(category, items.entrySet().stream()
                    .map(entry -> new SpikeTotal(entry.getKey().stream().map(ShopItem::id).toList(),
                            investment(entry.getKey()), entry.getValue().values()))
                    .toList()));
            return new PurchasePage(matchesScanned, appearances, next, buyTotals(first), laneRows, spikeRows, prepared);
        }

        private List<BuyTotal> buyTotals(Map<ShopItem, Totals> items) {
            return items.entrySet().stream().map(entry -> new BuyTotal(entry.getKey().id(), entry.getValue().values()))
                    .toList();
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

    static boolean team(String team) {
        return "Team0".equals(team) || "Team1".equals(team);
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

        void merge(long[] values) {
            matches += values[0];
            wins += values[1];
            time += values[2];
            netWorth += values[3];
            netWorthSamples += values[4];
        }

        long[] values() {
            return new long[]{matches, wins, time, netWorth, netWorthSamples};
        }
    }

    private record PageKey(long start, long end, Integer minRank, Integer maxRank, long hero, long after, long shopVersion) {}
    private record Purchase(ShopItem item, int bought, int sold, Integer netWorth, boolean corrupted) {}
    record ShopItem(long id, String name, String icon, String category, int tier, int cost) {}
    record BuyTotal(long id, long[] totals) {}
    record SpikeTotal(List<Long> ids, int investment, long[] totals) {}
    record HeroDetail(String name, String icon, String from, String through, String patch, int minimumMatches,
                      List<Integer> laneLimits, long shopVersion, Map<Long, ShopItem> shop) {}
    record PurchasePage(int matchesScanned, int appearances, Long next, List<BuyTotal> firstTierFour,
                        Map<Integer, List<BuyTotal>> lanes, Map<String, List<SpikeTotal>> spikes, boolean prepared) {}
    record NetWorthBand(int from, long matches, long wins, long losses, double buyTime) {}
    record ItemDetail(ShopItem item, String selectedHero, Item overview, List<Hero> byHero, List<NetWorthBand> netWorth) {}
}
