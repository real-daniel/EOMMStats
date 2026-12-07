package com.eomm.backend.provider;

import com.fasterxml.jackson.databind.JsonNode;

public final class RiotMatchFields {
    private RiotMatchFields() {}

    public static boolean unscored(JsonNode info) {
        return info.path("endOfGameResult").asText().startsWith("Abort") || remake(info);
    }

    public static boolean remake(JsonNode info) {
        for (JsonNode participant : info.path("participants")) {
            if (participant.path("gameEndedInEarlySurrender").isBoolean()
                    && participant.path("gameEndedInEarlySurrender").booleanValue()) {
                return true;
            }
        }
        return false;
    }
}
