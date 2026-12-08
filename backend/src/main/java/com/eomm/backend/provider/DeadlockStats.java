package com.eomm.backend.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Recent ranked analytics and display metadata from Deadlock API. */
public enum DeadlockStats {
    HEROES("hero-stats", "heroes"),
    ITEMS("item-stats", "items/by-type/upgrade");

    public static final String UNAVAILABLE = "Deadlock stats are temporarily unavailable.";
    private static final String API = "https://api.deadlock-api.com/v1/";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final JsonMapper JSON = new JsonMapper();

    private final String analytics;
    private final String assets;
    private Instant cachedThrough;
    private String cachedBody;

    DeadlockStats(String analytics, String assets) {
        this.analytics = analytics;
        this.assets = assets;
    }

    public synchronized String load() throws IOException {
        Instant through = Instant.now().truncatedTo(ChronoUnit.HOURS);
        if (through.equals(cachedThrough)) {
            return cachedBody;
        }
        Instant from = through.minus(7, ChronoUnit.DAYS);
        String query = "?game_mode=normal&match_mode=ranked&min_unix_timestamp=" + from.getEpochSecond()
                + "&max_unix_timestamp=" + (through.getEpochSecond() - 1)
                + (this == ITEMS ? "&min_matches=20" : "");
        try {
            var stats = get("analytics/" + analytics + query);
            var catalog = new HashMap<Long, JsonNode>();
            for (JsonNode asset : get("assets/" + assets)) {
                catalog.put(count(asset, "id"), asset);
            }
            var rows = this == HEROES ? heroes(stats, catalog) : items(stats, catalog);
            cachedBody = JSON.writeValueAsString(Map.of("from", from.toString(), "through", through.toString(),
                    "rows", rows));
            cachedThrough = through;
            return cachedBody;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (IllegalArgumentException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    static List<Hero> heroes(ArrayNode stats, Map<Long, JsonNode> catalog) {
        long picks = 0;
        for (JsonNode row : stats) {
            picks += count(row, "matches");
        }
        var rows = new ArrayList<Hero>();
        for (JsonNode row : stats) {
            long id = count(row, "hero_id");
            long matches = count(row, "matches");
            long wins = count(row, "wins");
            long losses = count(row, "losses");
            if (matches == 0) {
                continue;
            }
            rows.add(new Hero(name(catalog.get(id), "Hero " + id), matches, ratio(wins, wins + losses),
                    ratio(matches, picks), ratio(count(row, "total_kills"), matches),
                    ratio(count(row, "total_deaths"), matches), ratio(count(row, "total_assists"), matches),
                    ratio(count(row, "total_player_damage"), matches), ratio(count(row, "total_net_worth"), matches)));
        }
        return rows;
    }

    static List<Item> items(ArrayNode stats, Map<Long, JsonNode> catalog) {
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
            rows.add(new Item(name(asset, "Item " + id), asset == null ? "" : asset.path("item_slot_type").asText(""),
                    asset != null && asset.path("cost").isIntegralNumber() ? asset.path("cost").longValue() : null,
                    matches, ratio(wins, wins + losses),
                    buyTime.isNumber() && buyTime.doubleValue() >= 0 ? buyTime.doubleValue() : null,
                    row.path("sold").isIntegralNumber() ? ratio(count(row, "sold"), matches) : null));
        }
        return rows;
    }

    private static ArrayNode get(String path) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofSeconds(5)).GET().build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Deadlock API returned HTTP " + response.statusCode());
        }
        return ProviderJson.array(ProviderJson.parse(response.body()), path);
    }

    private static long count(JsonNode row, String field) {
        return ProviderJson.nonnegative(row.path(field), field);
    }

    private static String name(JsonNode asset, String fallback) {
        return asset == null ? fallback : asset.path("name").asText(fallback);
    }

    private static Double ratio(long numerator, long denominator) {
        return denominator == 0 ? null : (double) numerator / denominator;
    }

    record Hero(String name, long matches, Double winRate, Double pickShare, Double kills, Double deaths,
                Double assists, Double damage, Double netWorth) {}

    record Item(String name, String category, Long cost, long matches, Double winRate, Double buyTime,
                Double sellRate) {}
}
