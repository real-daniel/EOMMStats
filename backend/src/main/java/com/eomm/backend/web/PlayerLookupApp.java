package com.eomm.backend.web;

import com.eomm.backend.analyze.AnalysisApiHandler;
import com.eomm.backend.collect.HeroPurchaseWorker;
import com.eomm.backend.provider.DeadlockItemDetails;
import com.eomm.backend.provider.DeadlockStats;
import com.eomm.backend.provider.HeroPurchaseArchive;
import com.eomm.backend.provider.PlayerNameSearch;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;

/** Loopback-only preview of the player lookup screen and its normal HTTP API handler. */
public final class PlayerLookupApp {
    private static final String LOOKUP_PATH = "/analyses/player-lookup";
    private static final int MAX_REQUEST_BYTES = 4096;
    private static final JsonMapper JSON = new JsonMapper();
    private final AnalysisApiHandler api = new AnalysisApiHandler();
    private final Path benchmarkFile;
    private final HeroPurchaseArchive.Reader purchases;

    private PlayerLookupApp(Path benchmarkFile) {
        this.benchmarkFile = benchmarkFile;
        var archive = System.getenv("HERO_PURCHASE_ARCHIVE_DIR");
        purchases = archive == null || archive.isBlank() ? null
                : HeroPurchaseWorker.withLiveFallback(HeroPurchaseWorker.directoryReader(Path.of(archive)));
    }

    public static void main(String[] args) throws IOException {
        int port = args.length == 0 ? 8080 : Integer.parseInt(args[0]);
        var app = new PlayerLookupApp(args.length < 2 || "-".equals(args[1]) ? null : Path.of(args[1]));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", app::handle);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
        System.out.printf("Player lookup running at http://127.0.0.1:%d/%n", server.getAddress().getPort());
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (LOOKUP_PATH.equals(path) || "/player-lookup".equals(path)) {
                lookup(exchange);
                return;
            }
            switch (path) {
                case "/", "/index.html" -> serve(exchange, "index.html", "text/html; charset=utf-8");
                case "/stats.html" -> serve(exchange, "stats.html", "text/html; charset=utf-8");
                case "/lookup.css" -> serve(exchange, "lookup.css", "text/css; charset=utf-8");
                case "/lookup.js" -> serve(exchange, "lookup.js", "text/javascript; charset=utf-8");
                case "/stats-ui.js", "/stats-page.js" -> serve(exchange, path.substring(1), "text/javascript; charset=utf-8");
                case "/benchmark.json", "/rolling-benchmarks.json" -> serveBenchmark(exchange, benchmarkFile);
                case "/player-search.json" -> servePlayerSearch(exchange);
                case "/hero-stats.json", "/item-stats.json", "/hero-catalog.json", "/stats-detail.json", "/hero-purchases.json",
                     "/hero-scaling.json" ->
                        serveStats(exchange, path);
                default -> error(exchange, 404, "Page not found");
            }
        }
    }

    private static void servePlayerSearch(HttpExchange exchange) throws IOException {
        if (!methodAllowed(exchange, "GET")) return;
        try {
            var query = statsQuery(exchange.getRequestURI().getRawQuery());
            var body = PlayerNameSearch.load(query.get("q"));
            send(exchange, 200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException exception) {
            error(exchange, 400, exception.getMessage());
        } catch (IOException exception) {
            error(exchange, 502, PlayerNameSearch.UNAVAILABLE);
        }
    }

    private void serveStats(HttpExchange exchange, String path) throws IOException {
        if (!methodAllowed(exchange, "GET")) {
            return;
        }
        String body;
        try {
            if ("/hero-catalog.json".equals(path)) {
                body = DeadlockStats.loadHeroCatalog();
            } else {
                var query = statsQuery(exchange.getRequestURI().getRawQuery());
                var filters = DeadlockStats.Filters.parse(query.get("window"), query.get("minRank"),
                        query.get("maxRank"), query.get("hero"));
                if ("/stats-detail.json".equals(path)) {
                    body = DeadlockItemDetails.load(purchases, filters, query.get("kind"), query.get("id"));
                } else if ("/hero-scaling.json".equals(path)) {
                    body = DeadlockStats.loadScaling(filters, query.get("duration"), query.get("cutoff"));
                } else if ("/hero-purchases.json".equals(path)) {
                    body = DeadlockItemDetails.loadPurchases(purchases, filters, query.get("id"), query.get("cutoff"),
                            query.get("day"), query.get("after"), query.get("shopVersion"));
                } else {
                    var stats = "/hero-stats.json".equals(path) ? DeadlockStats.HEROES : DeadlockStats.ITEMS;
                    body = stats.load(filters);
                }
            }
        } catch (IllegalArgumentException exception) {
            error(exchange, 400, exception.getMessage());
            return;
        } catch (IOException exception) {
            error(exchange, 502, DeadlockStats.UNAVAILABLE);
            return;
        }
        send(exchange, 200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> statsQuery(String raw) {
        var query = new HashMap<String, String>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length == 2) {
                    query.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
                }
            }
        }
        return query;
    }

    private void serveBenchmark(HttpExchange exchange, Path file) throws IOException {
        if (!methodAllowed(exchange, "GET")) {
            return;
        }
        if (file == null || !Files.isRegularFile(file)) {
            error(exchange, 404, "Ranked benchmark is not available");
            return;
        }
        send(exchange, 200, "application/json; charset=utf-8", Files.readAllBytes(file));
    }

    private void lookup(HttpExchange exchange) throws IOException {
        if (!methodAllowed(exchange, "POST")) {
            return;
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !"application/json".equals(contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT))) {
            error(exchange, 415, "Send a JSON request body");
            return;
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            error(exchange, 413, "Lookup request is too large");
            return;
        }
        byte[] event = JSON.writeValueAsBytes(Map.of(
                "version", "2.0", "pathParameters", Map.of("type", "player-lookup"),
                "requestContext", Map.of("http", Map.of("method", "POST")),
                "body", new String(body, StandardCharsets.UTF_8)));
        var output = new ByteArrayOutputStream();
        api.handleRequest(new ByteArrayInputStream(event), output, null);
        JsonNode response = JSON.readTree(output.toByteArray());
        send(exchange, response.path("statusCode").intValue(), "application/json; charset=utf-8",
                response.path("body").asText().getBytes(StandardCharsets.UTF_8));
    }

    private static void serve(HttpExchange exchange, String file, String type) throws IOException {
        if (!methodAllowed(exchange, "GET")) {
            return;
        }
        try (var resource = PlayerLookupApp.class.getResourceAsStream("/player-lookup/" + file)) {
            if (resource == null) {
                error(exchange, 404, "Resource not found");
                return;
            }
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'; img-src 'self' "
                            + DeadlockStats.IMAGE_SOURCE
                            + " https://cdn.akamai.steamstatic.com/apps/deadlock/images/react/cityneversleeps/fairfax_plaza_01.jpg;"
                            + " font-src 'self' https://fonts.gstatic.com/s/comicneue/");
            send(exchange, 200, type, resource.readAllBytes());
        }
    }

    private static boolean methodAllowed(HttpExchange exchange, String allowed) throws IOException {
        if (allowed.equals(exchange.getRequestMethod())) {
            return true;
        }
        exchange.getResponseHeaders().set("Allow", allowed);
        error(exchange, 405, "Use " + allowed + " for this route");
        return false;
    }

    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", JSON.writeValueAsBytes(Map.of("error", message)));
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
