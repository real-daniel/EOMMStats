package com.eomm.backend.provider;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.Instant;
import java.util.Locale;

public final class DeadlockPatches {
    public static final String PATH = "v2/patches";

    private DeadlockPatches() {}

    public static Patch latest(JsonNode feed, Instant now) throws IOException {
        Patch latest = null;
        for (JsonNode entry : feed) {
            if (!isPatch(entry)) {
                continue;
            }
            Instant published = Instant.parse(entry.path("pub_date").asText());
            if (!published.isAfter(now) && (latest == null || published.isAfter(latest.publishedAt()))) {
                latest = new Patch(entry.path("title").asText().strip(), published);
            }
        }
        if (latest == null) {
            throw new IOException("No update was available from the Deadlock patch feed");
        }
        return latest;
    }

    public static boolean isPatch(JsonNode entry) {
        String title = entry.path("title").asText().strip().toLowerCase(Locale.ROOT);
        return "forum".equals(entry.path("source").asText())
                || title.matches(".*\\b(update|patch|hotfix)\\b.*")
                || title.matches("^\\d{1,2}[-/]\\d{1,2}[-/]\\d{2,4}.*");
    }

    public record Patch(String title, Instant publishedAt) {}
}
