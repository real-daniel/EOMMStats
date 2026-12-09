package com.eomm.backend.provider;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HeroPurchaseArchiveTest {
    private static final Map<Long, DeadlockItemDetails.ShopItem> SHOP =
            Map.of(10L, new DeadlockItemDetails.ShopItem(10, "Example", null, "weapon", 4, 6400));

    @Test
    void collectsAllHeroesOnceAndCombinesOnlyTheRequestedRanksAndDates() {
        var opening = new HeroPurchaseArchive.Batch(SHOP);
        opening.accept(match(1, "31", "Team0"));
        opening.accept(match(2, "null", "Team1"));
        var later = new HeroPurchaseArchive.Batch(SHOP);
        later.accept(match(3, "36", "Team0"));
        later.accept(match(4, "41", "Team1"));

        var day = new HeroPurchaseArchive.Day(Map.of(0L, List.of(
                new HeroPurchaseArchive.Slice(0, 1800, opening.ranks(1)),
                new HeroPurchaseArchive.Slice(1800, 3600, later.ranks(1)))));
        var all = DeadlockStats.Filters.parse("24h", null, null, null);
        var acolyte = DeadlockStats.Filters.parse("patch", "3", "3", null);
        var upper = DeadlockStats.Filters.parse("24h", null, "3", null);

        assertEquals(2, opening.ranks(2).values().stream().mapToInt(p -> p.appearances()).sum());
        var combined = HeroPurchaseArchive.select(day, 0, 3600, acolyte, SHOP);
        assertTrue(combined.prepared());
        assertEquals(2, combined.matchesScanned());
        assertArrayEquals(new long[]{2, 2, 80, 6000, 2}, combined.firstTierFour().getFirst().totals());
        assertEquals(4, HeroPurchaseArchive.select(day, 0, 3600, all, SHOP).appearances());
        assertEquals(2, HeroPurchaseArchive.select(day, 0, 3600, upper, SHOP).appearances());
        assertEquals(1, HeroPurchaseArchive.select(day, 1800, 3600, acolyte, SHOP).appearances());
        assertNull(HeroPurchaseArchive.select(day, 1200, 3600, acolyte, SHOP));
        assertNull(HeroPurchaseArchive.select(day, 0, 7200, all, SHOP));
    }

    @Test
    void changingTheShopPriceInvalidatesPreparedInvestmentTotals() {
        var renamed = Map.of(10L, new DeadlockItemDetails.ShopItem(10, "New name", null, "weapon", 4, 6400));
        var repriced = Map.of(10L, new DeadlockItemDetails.ShopItem(10, "Example", null, "weapon", 4, 6000));
        assertEquals(HeroPurchaseArchive.shopKey(SHOP), HeroPurchaseArchive.shopKey(renamed));
        assertFalse(HeroPurchaseArchive.shopKey(SHOP).equals(HeroPurchaseArchive.shopKey(repriced)));
    }

    private static com.fasterxml.jackson.databind.JsonNode match(long id, String badge, String winner) {
        return ProviderJson.parse("""
                {"match_id":%d,"average_badge":%s,"winning_team":"%s","players":[
                  {"hero_id":1,"team":"Team0","items":[{"item_id":10,"game_time_s":40,"net_worth_at_buy":3000}]},
                  {"hero_id":2,"team":"Team1","items":[{"item_id":10,"game_time_s":50,"net_worth_at_buy":4000}]}
                ]}
                """.formatted(id, badge, winner));
    }
}
