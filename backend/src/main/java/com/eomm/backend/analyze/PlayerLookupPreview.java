package com.eomm.backend.analyze;

import com.eomm.backend.collect.HeroPurchaseWorker;
import com.eomm.backend.provider.DeadlockItemDetails;
import com.eomm.backend.provider.DeadlockStats;
import com.eomm.backend.provider.HeroPurchaseArchive;
import com.eomm.backend.provider.PlayerNameSearch;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Serves the development lookup page with a shared preview login. */
final class PlayerLookupPreview {
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "index.html", "text/html; charset=utf-8",
            "stats.html", "text/html; charset=utf-8",
            "lookup.css", "text/css; charset=utf-8",
            "stats-ui.js", "text/javascript; charset=utf-8",
            "stats-page.js", "text/javascript; charset=utf-8",
            "lookup.js", "text/javascript; charset=utf-8");
    private static final String CSP =
            "default-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; img-src 'self' "
                    + DeadlockStats.IMAGE_SOURCE
                    + " https://cdn.akamai.steamstatic.com/apps/deadlock/images/react/cityneversleeps/fairfax_plaza_01.jpg"
                    + " https://avatars.steamstatic.com https://avatars.akamai.steamstatic.com https://avatars.cloudflare.steamstatic.com;"
                    + " font-src 'self' https://fonts.gstatic.com/s/comicneue/";

    private final byte[] authDigest;
    private final HeroPurchaseArchive.Reader purchases;

    PlayerLookupPreview(String authDigest) {
        this.authDigest = authDigest == null || authDigest.isBlank()
                ? null : HexFormat.of().parseHex(authDigest);
        var bucket = System.getenv("BENCHMARK_BUCKET");
        purchases = bucket == null || bucket.isBlank() ? null
                : HeroPurchaseWorker.withLiveFallback(HeroPurchaseWorker.archiveReader(PublishedBenchmark.s3(), bucket));
    }

    boolean authorizes(String authorization) {
        if (authDigest == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return false;
        }
        try {
            byte[] actual = MessageDigest.getInstance("SHA-256")
                    .digest(authorization.substring(6).getBytes(StandardCharsets.US_ASCII));
            return MessageDigest.isEqual(authDigest, actual);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    AnalysisApiHandler.Response serve(String path, JsonNode query) throws IOException {
        String filename = path.substring("/preview/".length());
        if ("benchmark.json".equals(filename)) {
            return PublishedBenchmark.load();
        }
        if ("rolling-benchmarks.json".equals(filename)) {
            return PublishedBenchmark.loadRolling();
        }
        if ("player-search.json".equals(filename)) {
            var headers = Map.of("content-type", "application/json; charset=utf-8", "cache-control", "no-store");
            try {
                return new AnalysisApiHandler.Response(200, headers, PlayerNameSearch.load(query.path("q").asText(null)));
            } catch (IOException exception) {
                return new AnalysisApiHandler.Response(502, headers, "{\"error\":\"" + PlayerNameSearch.UNAVAILABLE + "\"}");
            }
        }
        if ("hero-stats.json".equals(filename) || "item-stats.json".equals(filename)
                || "hero-catalog.json".equals(filename) || "stats-detail.json".equals(filename)
                || "hero-purchases.json".equals(filename) || "hero-scaling.json".equals(filename)) {
            var headers = Map.of("content-type", "application/json; charset=utf-8", "cache-control", "no-store");
            try {
                if ("hero-catalog.json".equals(filename)) {
                    return new AnalysisApiHandler.Response(200, headers, DeadlockStats.loadHeroCatalog());
                }
                var filters = DeadlockStats.Filters.parse(query.path("window").asText(null),
                        query.path("minRank").asText(null), query.path("maxRank").asText(null),
                        query.path("hero").asText(null));
                if ("hero-scaling.json".equals(filename)) {
                    return new AnalysisApiHandler.Response(200, headers, DeadlockStats.loadScaling(filters,
                            query.path("duration").asText(null), query.path("cutoff").asText(null)));
                }
                if ("stats-detail.json".equals(filename)) {
                    return new AnalysisApiHandler.Response(200, headers, DeadlockItemDetails.load(purchases, filters,
                            query.path("kind").asText(null), query.path("id").asText(null)));
                }
                if ("hero-purchases.json".equals(filename)) {
                    return new AnalysisApiHandler.Response(200, headers, DeadlockItemDetails.loadPurchases(purchases, filters,
                            query.path("id").asText(null), query.path("cutoff").asText(null),
                            query.path("day").asText(null), query.path("after").asText(null),
                            query.path("shopVersion").asText(null)));
                }
                DeadlockStats stats = "hero-stats.json".equals(filename) ? DeadlockStats.HEROES : DeadlockStats.ITEMS;
                return new AnalysisApiHandler.Response(200, headers, stats.load(filters));
            } catch (IOException exception) {
                return new AnalysisApiHandler.Response(502, headers,
                        "{\"error\":\"" + DeadlockStats.UNAVAILABLE + "\"}");
            }
        }
        String contentType = CONTENT_TYPES.get(filename);
        if (contentType != null) {
            try (var resource = PlayerLookupPreview.class.getResourceAsStream("/player-lookup/" + filename)) {
                if (resource != null) {
                    String cacheControl = filename.endsWith(".html") ? "no-store" : "private, max-age=300";
                    return new AnalysisApiHandler.Response(200, Map.of(
                            "content-type", contentType, "cache-control", cacheControl,
                            "content-security-policy", CSP, "x-content-type-options", "nosniff"),
                            new String(resource.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return new AnalysisApiHandler.Response(404,
                Map.of("content-type", "text/plain; charset=utf-8", "cache-control", "no-store"), "Page not found");
    }
}
