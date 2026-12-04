package com.eomm.backend.model;

import java.util.List;

public record RawMatchHistory(PlayerReference player, List<String> matchJson) {}
