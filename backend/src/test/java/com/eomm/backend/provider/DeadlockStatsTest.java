package com.eomm.backend.provider;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DeadlockStatsTest {
    @Test
    void heroPickShareUsesAllPicksAndWinRateUsesScoredPicks() {
        var stats = ProviderJson.array(ProviderJson.parse("""
                [
                  {"hero_id":1,"matches":20,"wins":9,"losses":6,"total_kills":140,"total_deaths":80,
                   "total_assists":200,"total_player_damage":520000,"total_net_worth":720000},
                  {"hero_id":2,"matches":30,"wins":10,"losses":20,"total_kills":150,"total_deaths":180,
                   "total_assists":240,"total_player_damage":650000,"total_net_worth":900000}
                ]
                """), "hero stats");
        var rows = DeadlockStats.heroes(stats, Map.of(1L, ProviderJson.parse("{\"name\":\"Infernus\"}")));
        assertEquals("Infernus", rows.getFirst().name());
        assertEquals(0.4, rows.getFirst().pickShare());
        assertEquals(0.6, rows.getFirst().winRate());
        assertEquals(7, rows.getFirst().kills());
        assertEquals("Hero 2", rows.getLast().name());
    }

    @Test
    void itemSellRateUsesBuyerMatchesAndMissingSaleCountsStayUnknown() {
        var stats = ProviderJson.array(ProviderJson.parse("""
                [
                  {"item_id":4294967295,"matches":100,"wins":60,"losses":20,"sold":10,"avg_buy_time_s":208.5},
                  {"item_id":2,"matches":100,"wins":40,"losses":60}
                ]
                """), "item stats");
        var asset = ProviderJson.parse("{\"name\":\"Example\",\"item_slot_type\":\"weapon\",\"cost\":800}");
        var rows = DeadlockStats.items(stats, Map.of(4294967295L, asset));
        assertEquals("Example", rows.getFirst().name());
        assertEquals("weapon", rows.getFirst().category());
        assertEquals(800L, rows.getFirst().cost());
        assertEquals(0.75, rows.getFirst().winRate());
        assertEquals(0.1, rows.getFirst().sellRate());
        assertEquals(208.5, rows.getFirst().buyTime());
        assertNull(rows.getLast().sellRate());
        assertNull(rows.getLast().buyTime());
    }
}
