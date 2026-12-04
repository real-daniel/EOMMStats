package com.eomm.backend.model;

import java.util.List;

public record MatchHistory(PlayerReference player, List<Match> matches) {}
