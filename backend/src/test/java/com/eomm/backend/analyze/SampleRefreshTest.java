package com.eomm.backend.analyze;

import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SampleRefreshTest {
    private static final Instant NOW = Instant.parse("2026-12-05T22:37:42Z");

    @Test
    void defaultsToThreeHoursEndingAtAnEarlierTenMinuteBoundary() {
        var window = new SampleRefresh.Settings(null, null).resolve(NOW);
        assertEquals(new SampleRefresh.Window("2026-12-05T18:00:00Z", "2026-12-05T21:00:00Z"), window);
    }

    @Test
    void preservesCustomEndAndDurationThroughTheStoredJob() throws Exception {
        var window = new SampleRefresh.Settings(4, "2026-12-05T21:17:00.000Z").resolve(NOW);
        assertEquals(new SampleRefresh.Window("2026-12-05T17:17:00Z", "2026-12-05T21:17:00Z"), window);
        var mapper = new JsonMapper();
        var job = SampleRefresh.job("test", "queued", NOW, window);
        assertEquals(job, mapper.readValue(mapper.writeValueAsBytes(job), SampleRefresh.Job.class));
        assertEquals(window, SampleRefresh.view(job, NOW).get("window"));
        assertNull(mapper.readValue("""
                {"id":"test","state":"succeeded","retryAfterEpochSeconds":0}
                """, SampleRefresh.Job.class).window());
    }

    @Test
    void rejectsInvalidDurationAndEndTime() {
        assertThrows(IllegalArgumentException.class, () -> new SampleRefresh.Settings(0, null).resolve(NOW));
        assertThrows(IllegalArgumentException.class, () -> new SampleRefresh.Settings(5, null).resolve(NOW));
        assertThrows(IllegalArgumentException.class, () -> new SampleRefresh.Settings(1, "2026-12-06T00:00:00Z").resolve(NOW));
        assertThrows(IllegalArgumentException.class, () -> new SampleRefresh.Settings(1, "tomorrow").resolve(NOW));
        assertThrows(IllegalArgumentException.class, () -> new SampleRefresh.Settings(1, "1970-01-01T00:45:00Z").resolve(NOW));
    }
}
