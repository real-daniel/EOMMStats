package com.eomm.backend.model;

public record Match(String id, long startedAtEpochSeconds, String queueId, Outcome outcome) {
    public enum Outcome {
        WIN,
        LOSS,
        OTHER
    }
}
