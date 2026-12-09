package com.eomm.backend.provider;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        var window = new DeadlockStats.Window(Instant.EPOCH, Instant.EPOCH.plusSeconds(3600), null);
        var report = DeadlockItemDetails.summarize(sample, 1, "Hero", null, window, shop);

        assertEquals(6, report.appearances());
        assertEquals(6, report.matchesScanned());
        assertEquals(6, report.firstMatches());
        assertEquals(6, report.spikeMatches().get("vitality"));
        assertEquals(0, report.exactMatches().get("vitality"));
        assertEquals(1, report.firstTierFour().size());
        assertEquals(5, report.firstTierFour().getFirst().item().id());
        assertEquals(4, report.firstTierFour().getFirst().result().wins());
        assertEquals(1, report.lanes().get(3000).size());
        assertEquals(1, report.lanes().get(3000).getFirst().item().id());
        assertTrue(report.lanes().get(6000).stream().noneMatch(row -> row.item().id() == 4));
        var weaponSpike = report.spikes().get("weapon").getFirst();
        assertEquals(4800, weaponSpike.investment());
        assertEquals(30, weaponSpike.result().buyTime());
        assertEquals(2, weaponSpike.items().size());
        assertEquals(52, report.spikes().get("spirit").getFirst().result().buyTime());
        assertEquals(6400, report.spikes().get("vitality").getFirst().investment());
        assertTrue(report.exactSpikes().get("vitality").isEmpty());
        assertEquals(weaponSpike, report.exactSpikes().get("weapon").getFirst());
    }

    private static DeadlockItemDetails.ShopItem item(long id, String category, int tier, int cost) {
        return new DeadlockItemDetails.ShopItem(id, "Item " + id, null, category, tier, cost);
    }
}
