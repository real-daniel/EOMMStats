package com.eomm.backend.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

public final class ProviderJson {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private ProviderJson() {}

    public static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Missing provider JSON");
        }
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Invalid provider JSON");
        }
    }

    public static ArrayNode array(JsonNode node, String field) {
        if (node instanceof ArrayNode array) {
            return array;
        }
        throw new IllegalArgumentException("Expected array for " + field);
    }

    public static String text(JsonNode node, String field) {
        if (node.isTextual() && !node.textValue().isBlank()) {
            return node.textValue();
        }
        throw new IllegalArgumentException("Expected text for " + field);
    }

    public static long integer(JsonNode node, String field) {
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            return node.longValue();
        }
        throw new IllegalArgumentException("Expected integer for " + field);
    }

    public static long nonnegative(JsonNode node, String field) {
        long value = integer(node, field);
        if (value < 0) {
            throw new IllegalArgumentException("Expected nonnegative integer for " + field);
        }
        return value;
    }

    public static long deadlockAccountId(String playerId) {
        if (playerId == null || !playerId.matches("[0-9]{1,10}")) {
            throw new IllegalArgumentException("Deadlock playerId must be a numeric 32-bit Steam account ID");
        }
        long accountId = Long.parseLong(playerId);
        if (accountId > 0xffff_ffffL) {
            throw new IllegalArgumentException("Deadlock playerId exceeds the 32-bit Steam account ID range");
        }
        return accountId;
    }
}
