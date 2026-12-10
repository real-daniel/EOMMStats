package com.eomm.backend.provider;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DeadlockStatsTest {
    @Test
    void durationBandsDoNotOverlapAndTheFinalBandIsOpenEnded() {
        assertEquals("&min_duration_s=0&max_duration_s=299", DeadlockStats.durationQuery(DeadlockStats.durationBand("0")));
        assertEquals("&min_duration_s=300&max_duration_s=599", DeadlockStats.durationQuery(DeadlockStats.durationBand("5")));
        assertEquals("&min_duration_s=3300&max_duration_s=3599", DeadlockStats.durationQuery(DeadlockStats.durationBand("55")));
        assertEquals("&min_duration_s=3600", DeadlockStats.durationQuery(DeadlockStats.durationBand("60")));
        assertThrows(IllegalArgumentException.class, () -> DeadlockStats.durationBand("61"));
        assertThrows(IllegalArgumentException.class, () -> DeadlockStats.durationBand("1&min_average_badge=11"));
    }

    @Test
    void scalingUsesScoredAppearancesAndCanSelectOneHero() {
        var stats = ProviderJson.array(ProviderJson.parse("""
                [{"hero_id":1,"matches":20,"wins":9,"losses":6},
                 {"hero_id":2,"matches":10,"wins":0,"losses":0},
                 {"hero_id":3,"matches":8,"wins":2,"losses":6}]
                """), "hero stats");
        var rows = DeadlockStats.scalingRows(stats, Map.of(), null);
        assertEquals(2, rows.size());
        assertEquals(15, rows.getFirst().matches());
        assertEquals(0.6, rows.getFirst().winRate());
        assertEquals(0.25, DeadlockStats.scalingRows(stats, Map.of(), 3).getFirst().winRate());
        assertEquals(0, DeadlockStats.scalingRows(stats, Map.of(), 2).size());
    }

    @Test
    void heroPickRateUsesEligibleRankedMatchesAndWinRateUsesScoredPicks() {
        var stats = ProviderJson.array(ProviderJson.parse("""
                [
                  {"hero_id":1,"matches":20,"wins":9,"losses":6,"total_kills":140,"total_deaths":80,
                   "total_assists":200,"total_player_damage":520000,"total_net_worth":720000,
                   "total_shots_hit":300,"total_shots_missed":100,"total_last_hits":3000,
                   "bucket_matches_since_first_day":480},
                  {"hero_id":2,"matches":30,"wins":10,"losses":20,"total_kills":150,"total_deaths":180,
                   "total_assists":240,"total_player_damage":650000,"total_net_worth":900000,
                   "bucket_matches_since_first_day":600}
                ]
                """), "hero stats");
        String portrait = DeadlockStats.IMAGE_SOURCE + "images/heroes/inferno_sm.webp";
        var asset = ProviderJson.parse("""
                {"name":"Infernus","images":{"icon_image_small_webp":"%s"}}
                """.formatted(portrait));
        var rows = DeadlockStats.heroes(stats, Map.of(1L, asset));
        assertEquals("Infernus", rows.getFirst().name());
        assertEquals(portrait, rows.getFirst().icon());
        assertEquals(0.4, rows.getFirst().pickShare());
        assertEquals(0.5, rows.getFirst().pickRate());
        assertEquals(0.6, rows.getLast().pickRate());
        assertEquals(0.6, rows.getFirst().winRate());
        assertEquals(7, rows.getFirst().kills());
        assertEquals(0.75, rows.getFirst().accuracy());
        assertEquals(150, rows.getFirst().lastHits());
        assertNull(rows.getLast().accuracy());
        assertEquals(20, DeadlockStats.appearances(stats, 1));
        assertEquals("Hero 2", rows.getLast().name());
        assertNull(rows.getLast().icon());
    }

    @Test
    void itemSellRateUsesBuyerMatchesAndMissingSaleCountsStayUnknown() {
        var stats = ProviderJson.array(ProviderJson.parse("""
                [
                  {"item_id":4294967295,"matches":100,"wins":60,"losses":20,"sold":10,"avg_buy_time_s":208.5},
                  {"item_id":2,"matches":100,"wins":40,"losses":60}
                ]
                """), "item stats");
        String icon = DeadlockStats.IMAGE_SOURCE + "images/items/weapon/example.webp";
        var asset = ProviderJson.parse("""
                {"name":"Example","item_slot_type":"weapon","cost":800,"item_tier":1,
                 "shop_image_webp":"https://example.test/asset.webp","shop_image":"%s"}
                """.formatted(icon));
        var rows = DeadlockStats.items(stats, Map.of(4294967295L, asset), 250);
        assertEquals("Example", rows.getFirst().name());
        assertEquals(icon, rows.getFirst().icon());
        assertEquals("weapon", rows.getFirst().category());
        assertEquals(800L, rows.getFirst().cost());
        assertEquals(1, rows.getFirst().tier());
        assertEquals(0.4, rows.getFirst().purchaseRate());
        assertEquals(0.75, rows.getFirst().winRate());
        assertEquals(0.1, rows.getFirst().sellRate());
        assertEquals(208.5, rows.getFirst().buyTime());
        assertNull(rows.getLast().sellRate());
        assertNull(rows.getLast().buyTime());
    }

    @Test
    void rankFiltersIncludeAllSubranksAndUseExclusiveTimeEnd() {
        var filters = DeadlockStats.Filters.parse("24h", "8", "11", "1");
        assertEquals("?game_mode=normal&match_mode=ranked&min_unix_timestamp=0&max_unix_timestamp=3599"
                        + "&min_average_badge=81&max_average_badge=116",
                filters.query(Instant.EPOCH, Instant.ofEpochSecond(3600)));
        assertEquals("7d", DeadlockStats.Filters.parse(null, null, null, null).window());
        assertThrows(IllegalArgumentException.class, () -> DeadlockStats.Filters.parse("30d", "11", "8", null));
        assertThrows(IllegalArgumentException.class, () -> DeadlockStats.Filters.parse("forever", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> DeadlockStats.Filters.parse("7d", null, null, "1&x=1"));
    }
}
