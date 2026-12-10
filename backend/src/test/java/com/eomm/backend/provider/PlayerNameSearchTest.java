package com.eomm.backend.provider;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PlayerNameSearchTest {
    @Test
    void separatesIdenticalDisplayNamesAndKeepsSafeProfileDetails() {
        var profiles = ProviderJson.array(ProviderJson.parse("""
                [{"account_id":1,"personaname":"Another player","matches_played_last_30d":200},
                 {"account_id":2,"personaname":"Example Name","matches_played_last_30d":3,
                  "avatarmedium":"https://untrusted.test/a.jpg"},
                 {"account_id":4294967290,"personaname":"EXAMPLE NAME","matches_played_last_30d":90,
                  "avatarmedium":"https://avatars.steamstatic.com/one_medium.jpg"},
                 {"account_id":2,"personaname":"Duplicate account"},
                 {"account_id":4294967296,"personaname":"Invalid ID"}]
                """), "profiles");

        var entries = PlayerNameSearch.candidates(profiles, "Example Name");
        assertEquals(List.of(4294967290L, 2L, 1L), entries.stream().map(PlayerNameSearch.Candidate::accountId).toList());
        assertEquals("https://avatars.steamstatic.com/one_medium.jpg", entries.getFirst().avatar());
        assertNull(entries.get(1).avatar());
        assertEquals(3, entries.get(1).recentMatches());
    }

    @Test
    void rejectsBlankOrControlCharactersBeforeCallingTheProvider() {
        assertThrows(IllegalArgumentException.class, () -> PlayerNameSearch.load("  "));
        assertThrows(IllegalArgumentException.class, () -> PlayerNameSearch.load("New\nName"));
    }
}
