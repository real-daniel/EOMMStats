package com.eomm.backend.provider;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/** Recent ranked analytics and display metadata from Deadlock API. */
public enum DeadlockStats {
    HEROES,
    ITEMS;

    public static final String UNAVAILABLE = "Deadlock stats are temporarily unavailable.";
    public static final String IMAGE_SOURCE = "https://assets-bucket.deadlock-api.com/assets-api-res/";
    private static final String API = "https://api.deadlock-api.com/";
    static final String HERO_ASSETS = "v1/assets/heroes";
    static final String ITEM_ASSETS = "v1/assets/items/by-type/upgrade";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, Integer> WINDOWS = Map.of("24h", 1, "7d", 7, "14d", 14, "30d", 30);
    private static final int RANKED_PLAYERS_PER_MATCH = 12;
    private static final LinkedHashMap<String, CachedData> CACHE = new LinkedHashMap<>(32, 0.75f, true);

    public record Filters(String window, Integer minRank, Integer maxRank, Integer hero) {
        public static Filters parse(String window, String minimum, String maximum, String hero) {
            String selected = window == null ? "7d" : window;
            if (!WINDOWS.containsKey(selected) && !"patch".equals(selected)) {
                throw new IllegalArgumentException("Choose 24h, 7d, 14d, 30d, or patch.");
            }
            Integer low = selection(minimum, 11, "Minimum rank");
            Integer high = selection(maximum, 11, "Maximum rank");
            if (low != null && high != null && low > high) {
                throw new IllegalArgumentException("Minimum rank must be at or below maximum rank.");
            }
            return new Filters(selected, low, high, selection(hero, 255, "Hero"));
        }

        private static Integer selection(String value, int max, String field) {
            if (value == null || value.isEmpty()) {
                return null;
            }
            if (!value.matches("[1-9][0-9]{0,2}") || Integer.parseInt(value) > max) {
                throw new IllegalArgumentException(field + " must be between 1 and " + max + ".");
            }
            return Integer.parseInt(value);
        }

        String query(Instant from, Instant through) {
            return "?game_mode=normal&match_mode=ranked&min_unix_timestamp=" + from.getEpochSecond()
                    + "&max_unix_timestamp=" + (through.getEpochSecond() - 1)
                    + (minRank == null ? "" : "&min_average_badge=" + (minRank * 10 + 1))
                    + (maxRank == null ? "" : "&max_average_badge=" + (maxRank * 10 + 6));
        }
    }

    public String load(Filters filters) throws IOException {
        if (this == HEROES && filters.hero() != null) {
            throw new IllegalArgumentException("Hero selection is available for item stats.");
        }
        Instant through = Instant.now().truncatedTo(ChronoUnit.HOURS);
        try {
            var heroCatalog = get(HERO_ASSETS, through);
            var itemCatalog = this == ITEMS ? get(ITEM_ASSETS, through) : null;
            var window = window(filters, through);
            Instant from = window.from();
            String patchTitle = window.patch();
            if (!from.isBefore(through)) {
                var options = this == ITEMS ? heroOptions(catalog(heroCatalog.get()), true) : List.<HeroOption>of();
                return JSON.writeValueAsString(new Report(through.toString(), through.toString(), patchTitle,
                        0, options, List.of()));
            }
            String query = filters.query(from, through);
            var heroStats = get("v1/analytics/hero-stats" + query, through);
            var itemStats = this == ITEMS ? get(itemStatsPath(query, filters), through) : null;
            var heroRows = heroStats.get();
            long appearances = appearances(heroRows, filters.hero());
            var heroes = catalog(heroCatalog.get());
            var options = this == ITEMS ? heroOptions(heroes, true) : List.<HeroOption>of();
            var rows = this == HEROES ? heroes(heroRows, heroes)
                    : items(itemStats.get(), catalog(itemCatalog.get()), appearances);
            return JSON.writeValueAsString(new Report(from.toString(), through.toString(), patchTitle,
                    appearances, options, rows));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (ExecutionException | IllegalArgumentException | DateTimeException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    public static String loadScaling(Filters filters, String duration, String cutoff) throws IOException {
        int minutes = durationBand(duration);
        Instant hour = Instant.now().truncatedTo(ChronoUnit.HOURS);
        Instant through = scalingCutoff(cutoff, hour);
        try {
            var window = window(filters, through);
            List<ScalingHero> rows = List.of();
            if (window.from().isBefore(through)) {
                var assets = get(HERO_ASSETS, hour);
                var results = get("v1/analytics/hero-stats" + filters.query(window.from(), through)
                        + durationQuery(minutes), hour);
                rows = scalingRows(results.get(), catalog(assets.get()), filters.hero());
            }
            return JSON.writeValueAsString(new ScalingReport(window.from().toString(), through.toString(),
                    window.patch(), rows.stream().mapToLong(ScalingHero::matches).sum(), rows));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (ExecutionException | IllegalArgumentException | DateTimeException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    private static Instant scalingCutoff(String value, Instant hour) {
        if (value == null) return hour;
        if (value.matches("[1-9][0-9]{0,11}")) {
            long second = Long.parseLong(value);
            if (second % 3600 == 0 && second <= hour.getEpochSecond()
                    && second >= hour.minus(1, ChronoUnit.DAYS).getEpochSecond()) {
                return Instant.ofEpochSecond(second);
            }
        }
        throw new IllegalArgumentException("Open hero stats again to refresh the reporting window.");
    }

    static int durationBand(String value) {
        if (value != null && value.matches("0|[1-9][0-9]?")) {
            int minutes = Integer.parseInt(value);
            if (minutes <= 60 && minutes % 5 == 0) return minutes;
        }
        throw new IllegalArgumentException("Choose a five-minute match length band from 0 to 60+.");
    }

    static String durationQuery(int minutes) {
        int firstSecond = minutes * 60;
        return "&min_duration_s=" + firstSecond + (minutes == 60 ? "" : "&max_duration_s=" + (firstSecond + 299));
    }

    static List<ScalingHero> scalingRows(ArrayNode stats, Map<Long, JsonNode> catalog, Integer hero) {
        var rows = new ArrayList<ScalingHero>();
        for (var row : stats) {
            long id = count(row, "hero_id");
            if (hero != null && id != hero) continue;
            long wins = count(row, "wins");
            long losses = count(row, "losses");
            long matches = wins + losses;
            if (matches == 0) continue;
            var asset = catalog.get(id);
            rows.add(new ScalingHero(id, name(asset, "Hero " + id), heroIcon(asset), matches, wins, losses,
                    ratio(wins, matches)));
        }
        return rows;
    }

    public static String loadHeroCatalog() throws IOException {
        try {
            var assets = get(HERO_ASSETS, Instant.now().truncatedTo(ChronoUnit.HOURS)).get();
            return JSON.writeValueAsString(heroOptions(catalog(assets), false));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (ExecutionException | IllegalArgumentException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    static Window window(Filters filters, Instant through)
            throws IOException, InterruptedException, ExecutionException {
        if ("patch".equals(filters.window())) {
            var patch = DeadlockPatches.latest(get(DeadlockPatches.PATH, through).get(), through);
            return new Window(patch.publishedAt(), through, patch.title());
        }
        return new Window(through.minus(WINDOWS.get(filters.window()), ChronoUnit.DAYS), through, null);
    }

    static String itemStatsPath(String query, Filters filters) {
        return "v1/analytics/item-stats" + query + "&min_matches=20" + heroFilter(filters);
    }

    static String heroFilter(Filters filters) {
        return filters.hero() == null ? "" : "&hero_id=" + filters.hero();
    }

    static Map<Long, JsonNode> catalog(ArrayNode assets) {
        var catalog = new HashMap<Long, JsonNode>();
        for (JsonNode asset : assets) {
            catalog.put(count(asset, "id"), asset);
        }
        return catalog;
    }

    private static List<HeroOption> heroOptions(Map<Long, JsonNode> assets, boolean playableOnly) {
        return assets.entrySet().stream()
                .filter(entry -> !playableOnly || (entry.getValue().path("player_selectable").asBoolean()
                        && !entry.getValue().path("disabled").asBoolean()))
                .map(entry -> new HeroOption(entry.getKey(), name(entry.getValue(), "Hero " + entry.getKey()),
                        heroIcon(entry.getValue())))
                .sorted(Comparator.comparing(HeroOption::name))
                .toList();
    }

    static long appearances(ArrayNode stats, Integer hero) {
        long matches = 0;
        for (JsonNode row : stats) {
            if (hero == null || hero == count(row, "hero_id")) {
                matches += count(row, "matches");
            }
        }
        return matches;
    }

    static List<Hero> heroes(ArrayNode stats, Map<Long, JsonNode> catalog) {
        long picks = appearances(stats, null);
        var rows = new ArrayList<Hero>();
        for (JsonNode row : stats) {
            long id = count(row, "hero_id");
            long matches = count(row, "matches");
            long wins = count(row, "wins");
            long losses = count(row, "losses");
            if (matches == 0) {
                continue;
            }
            Double hit = average(row, "total_shots_hit", matches);
            Double missed = average(row, "total_shots_missed", matches);
            long eligiblePicks = row.path("bucket_matches_since_first_day").asLong(picks);
            long matchSlots = matches * RANKED_PLAYERS_PER_MATCH;
            var asset = catalog.get(id);
            rows.add(new Hero(id, name(asset, "Hero " + id), heroIcon(asset), matches, wins, losses, ratio(wins, wins + losses),
                    ratio(matches, picks), matchSlots <= eligiblePicks ? ratio(matchSlots, eligiblePicks) : null,
                    ratio(count(row, "total_kills"), matches),
                    ratio(count(row, "total_deaths"), matches), ratio(count(row, "total_assists"), matches),
                    ratio(count(row, "total_player_damage"), matches), ratio(count(row, "total_net_worth"), matches),
                    average(row, "total_player_damage_taken", matches), average(row, "total_boss_damage", matches),
                    average(row, "total_last_hits", matches), average(row, "total_denies", matches),
                    hit != null && missed != null && hit + missed > 0 ? hit / (hit + missed) : null));
        }
        return rows;
    }

    static List<Item> items(ArrayNode stats, Map<Long, JsonNode> catalog, long appearances) {
        var rows = new ArrayList<Item>();
        for (JsonNode row : stats) {
            long id = count(row, "item_id");
            long matches = count(row, "matches");
            long wins = count(row, "wins");
            long losses = count(row, "losses");
            if (matches == 0) {
                continue;
            }
            JsonNode asset = catalog.get(id);
            JsonNode buyTime = row.path("avg_buy_time_s");
            rows.add(new Item(id, name(asset, "Item " + id), itemIcon(asset),
                    asset == null ? "" : asset.path("item_slot_type").asText(""),
                    asset != null && asset.path("cost").isIntegralNumber() ? asset.path("cost").longValue() : null,
                    asset != null && asset.path("item_tier").isIntegralNumber() ? asset.path("item_tier").intValue() : null,
                    matches, ratio(wins, wins + losses), matches <= appearances ? ratio(matches, appearances) : null,
                    buyTime.isNumber() && buyTime.doubleValue() >= 0 ? buyTime.doubleValue() : null,
                    row.path("sold").isIntegralNumber() ? ratio(count(row, "sold"), matches) : null));
        }
        return rows;
    }

    static synchronized CompletableFuture<ArrayNode> get(String path, Instant hour) {
        CachedData cached = CACHE.get(path);
        if (cached != null && cached.hour().equals(hour) && !cached.body().isCompletedExceptionally()) {
            return cached.body();
        }
        var body = request(path);
        CACHE.put(path, new CachedData(hour, body));
        if (CACHE.size() > 128) {
            CACHE.pollFirstEntry();
        }
        return body;
    }

    static CompletableFuture<ArrayNode> request(String path) {
        var request = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofSeconds(5)).GET().build();
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString()).orTimeout(6, TimeUnit.SECONDS)
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        throw new CompletionException(new IOException("Deadlock API returned HTTP " + response.statusCode()));
                    }
                    return ProviderJson.array(ProviderJson.parse(response.body()), path);
                });
    }

    static CompletableFuture<Void> streamMatches(String path, Consumer<JsonNode> accept) {
        var request = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofSeconds(5))
                .header("Accept-Encoding", "gzip").GET().build();
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).thenAcceptAsync(response -> {
            try (var body = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException("Deadlock API returned HTTP " + response.statusCode());
                }
                boolean compressed = "gzip".equalsIgnoreCase(response.headers().firstValue("Content-Encoding").orElse(""));
                try (var decoded = compressed ? new GZIPInputStream(body) : body;
                     var parser = JSON.createParser(decoded)) {
                    if (parser.nextToken() != JsonToken.START_ARRAY) {
                        throw new IOException("Expected a match array from Deadlock API");
                    }
                    while (parser.nextToken() == JsonToken.START_OBJECT) {
                        accept.accept(JSON.readTree(parser));
                    }
                    if (parser.currentToken() != JsonToken.END_ARRAY) {
                        throw new IOException("Incomplete match array from Deadlock API");
                    }
                }
            } catch (IOException exception) {
                throw new CompletionException(exception);
            }
        });
    }

    private static long count(JsonNode row, String field) {
        return ProviderJson.nonnegative(row.path(field), field);
    }

    private static String name(JsonNode asset, String fallback) {
        return asset == null ? fallback : asset.path("name").asText(fallback);
    }

    static String heroIcon(JsonNode hero) {
        return image(hero == null ? null : hero.path("images"), "icon_image_small_webp", "icon_image_small");
    }

    static String itemIcon(JsonNode item) {
        return image(item, "shop_image_webp", "shop_image", "image_webp", "image");
    }

    private static String image(JsonNode asset, String... fields) {
        if (asset != null) {
            for (String field : fields) {
                String url = asset.path(field).asText("");
                if (url.startsWith(IMAGE_SOURCE)) {
                    return url;
                }
            }
        }
        return null;
    }

    private static Double average(JsonNode row, String field, long matches) {
        return row.path(field).isIntegralNumber() ? ratio(count(row, field), matches) : null;
    }

    private static Double ratio(long numerator, long denominator) {
        return denominator == 0 ? null : (double) numerator / denominator;
    }

    private record CachedData(Instant hour, CompletableFuture<ArrayNode> body) {}

    record Window(Instant from, Instant through, String patch) {}

    record Report(String from, String through, String patch, long appearances, List<HeroOption> heroes, List<?> rows) {}
    record ScalingReport(String from, String through, String patch, long appearances, List<ScalingHero> rows) {}
    record ScalingHero(long id, String name, String icon, long matches, long wins, long losses, Double winRate) {}

    record HeroOption(long id, String name, String icon) {}

    record Hero(long id, String name, String icon, long matches, long wins, long losses, Double winRate, Double pickShare,
                Double pickRate,
                Double kills, Double deaths, Double assists, Double damage, Double netWorth, Double damageTaken,
                Double bossDamage, Double lastHits, Double denies, Double accuracy) {}

    record Item(long id, String name, String icon, String category, Long cost, Integer tier, long matches, Double winRate,
                Double purchaseRate, Double buyTime, Double sellRate) {}
}
