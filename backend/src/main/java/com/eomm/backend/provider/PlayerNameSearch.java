package com.eomm.backend.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;

/** Searches Steam persona names indexed by Deadlock API, returning profile details needed to identify matches. */
public final class PlayerNameSearch {
    private static final String PATH = "v1/players/steam-search";
    private static final int LIMIT = 8;
    private static final JsonMapper JSON = new JsonMapper();
    public static final String UNAVAILABLE = "Display name search is temporarily unavailable.";
    private static final Set<String> AVATAR_HOSTS = Set.of(
            "avatars.steamstatic.com", "avatars.akamai.steamstatic.com", "avatars.cloudflare.steamstatic.com");

    private PlayerNameSearch() {}

    public static String load(String name) throws IOException {
        String query = name == null ? "" : name.strip();
        if (query.isEmpty() || query.length() > 256 || query.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Enter a Steam display name.");
        }
        String path = PATH + "?search_query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&limit=" + LIMIT + "&min_matches_played_last_30d=0&matches_played_weight=0";
        try {
            return JSON.writeValueAsString(candidates(DeadlockStats.request(path).get(), query));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(UNAVAILABLE, exception);
        } catch (ExecutionException exception) {
            throw new IOException(UNAVAILABLE, exception);
        }
    }

    static List<Candidate> candidates(ArrayNode profiles, String query) {
        var found = new LinkedHashMap<Long, Candidate>();
        for (JsonNode row : profiles) {
            var rawId = row.path("account_id");
            long id = rawId.asLong();
            String name = row.path("personaname").asText("").strip();
            if (!rawId.isIntegralNumber() || id < 1 || id > 0xffff_ffffL || name.isEmpty()) continue;
            found.putIfAbsent(id, new Candidate(id, name, avatar(row.path("avatarmedium").asText()),
                    Math.max(0, row.path("matches_played_last_30d").asLong())));
        }
        return found.values().stream()
                .sorted(Comparator.comparingInt((Candidate entry) -> query.equalsIgnoreCase(entry.displayName()) ? 0 : 1)
                        .thenComparingLong(entry -> query.equalsIgnoreCase(entry.displayName()) ? -entry.recentMatches() : 0))
                .limit(LIMIT).toList();
    }

    private static String avatar(String value) {
        try {
            URI url = URI.create(value);
            if ("https".equals(url.getScheme()) && url.getHost() != null && AVATAR_HOSTS.contains(url.getHost())
                    && url.getRawUserInfo() == null && url.getPort() == -1) {
                return value;
            }
        } catch (IllegalArgumentException ignored) {
            // Profile selection still works without an avatar.
        }
        return null;
    }

    record Candidate(long accountId, String displayName, String avatar, long recentMatches) {}
}
