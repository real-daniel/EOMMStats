package com.eomm.backend.provider;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlockItemDetailsTest {
    @Test
    void tracksFirstTierFourLaneWorthAtPurchaseAndInvestmentAfterReplacingComponents() {
        var sample = IntStream.rangeClosed(1, 6).mapToObj(id -> ProviderJson.parse("""
                {"match_id":%d,"winning_team":"%s","players":[{"hero_id":1,"team":"Team0","items":[
                  {"item_id":1,"game_time_s":10,"sold_time_s":20,"net_worth_at_buy":2900},
                  {"item_id":2,"game_time_s":20,"net_worth_at_buy":3000},
                  {"item_id":3,"game_time_s":30,"net_worth_at_buy":4900},
                  {"item_id":4,"game_time_s":42,"net_worth_at_buy":6100},
                  {"item_id":8,"game_time_s":52,"net_worth_at_buy":6600},
                  {"item_id":5,"game_time_s":100,"net_worth_at_buy":14000},
                  {"item_id":6,"game_time_s":120,"net_worth_at_buy":16000}
                ]}]}
                """.formatted(id, id < 5 ? "Team0" : "Team1"))).toList();
        var shop = Map.of(1L, item(1, "weapon", 1, 800), 2L, item(2, "weapon", 3, 3200),
                3L, item(3, "weapon", 2, 1600), 4L, item(4, "spirit", 3, 3200),
                5L, item(5, "vitality", 4, 6400), 6L, item(6, "spirit", 4, 6400),
                8L, item(8, "spirit", 2, 1600));
        var report = DeadlockItemDetails.summarize(sample, 1, shop);

        assertEquals(6, report.appearances());
        assertEquals(6, report.matchesScanned());
        assertNull(report.next());
        assertEquals(1, report.firstTierFour().size());
        assertEquals(5, report.firstTierFour().getFirst().id());
        assertArrayEquals(new long[]{6, 4, 600, 84000, 6}, report.firstTierFour().getFirst().totals());
        assertEquals(1, report.lanes().get(3000).size());
        assertEquals(1, report.lanes().get(3000).getFirst().id());
        assertTrue(report.lanes().get(6000).stream().noneMatch(row -> row.id() == 4));
        var weaponSpike = report.spikes().get("weapon").getFirst();
        assertEquals(4800, weaponSpike.investment());
        assertEquals(180, weaponSpike.totals()[2]);
        assertEquals(2, weaponSpike.ids().size());
        assertEquals(312, report.spikes().get("spirit").getFirst().totals()[2]);
        assertEquals(6400, report.spikes().get("vitality").getFirst().investment());
    }

    @Test
    void returnsCursorOnlyForFullPagesAndRejectsNonAdvancingMatchIds() {
        var matches = IntStream.rangeClosed(500, 1499)
                .mapToObj(id -> ProviderJson.parse("{\"match_id\":" + id + "}")).toList();
        var full = DeadlockItemDetails.summarize(matches, 1, Map.of());
        assertEquals(1000, full.matchesScanned());
        assertEquals(1499L, full.next());
        assertEquals(0, full.appearances());
        assertThrows(IllegalStateException.class, () ->
                DeadlockItemDetails.summarize(matches.reversed(), 1, Map.of()));
    }

    private static DeadlockItemDetails.ShopItem item(long id, String category, int tier, int cost) {
        return new DeadlockItemDetails.ShopItem(id, "Item " + id, null, category, tier, cost);
    }
}
