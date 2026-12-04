package com.stationly.backend.service;

import com.stationly.backend.client.TflApiClient;
import com.stationly.backend.client.TflRateLimiter;
import com.stationly.backend.model.Station;
import com.stationly.backend.repository.DataRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StationServiceTest {

    // Manual Stub because Mockito fails with Java 25/ByteBuddy
    static class StubTflApiClient extends TflApiClient {
        public StubTflApiClient() {
            super(WebClient.builder(), new TflRateLimiter());
        }

        @Override
        public List<Map<String, Object>> getLinesByMode(String mode) {
            Map<String, Object> line39 = new HashMap<>();
            line39.put("id", "39");
            line39.put("name", "39");
            return Collections.singletonList(line39);
        }

        @Override
        public List<Map<String, Object>> getStopPointsByLine(String lineId) {
            Map<String, Object> stop1 = new HashMap<>();
            stop1.put("naptanId", "490000184Z");
            stop1.put("commonName", "Putney Bridge Station");
            stop1.put("lat", 51.46792);
            stop1.put("lon", -0.20931);
            stop1.put("stopType", "NaptanPublicBusCoachTram");
            stop1.put("indicator", "Stop FC");
            stop1.put("stopLetter", "FC");
            return Collections.singletonList(stop1);
        }

        @Override
        public Map<String, Object> getRouteSequence(String lineId, String direction) {
            return null;
        }
    }

    private StubTflApiClient tflApiClient;

    @Mock
    private DataRepository<Station, String> stationRepository;

    @Mock
    private LocalDatabaseService localDatabaseService;

    private StationService stationService;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        tflApiClient = new StubTflApiClient();
        stationService = new StationService(tflApiClient, stationRepository, localDatabaseService, null);
    }

    @Test
    void testSyncStationsByMode_AggregatesAndSavesStations() {
        // Mock Existing Data in SQLite
        when(localDatabaseService.getStationsBySearchKey(anyString())).thenReturn(Collections.emptyList());
        when(localDatabaseService.getStationsExceptStopType(anyString())).thenReturn(Collections.emptyList());

        // Execute
        stationService.syncStationsByMode("bus");

        // Verify Save (Simulate waiting because of async execution in service)
        // Actually the service waits for futures, so it is synchronous for the caller.

        ArgumentCaptor<List<Station>> captor = ArgumentCaptor.forClass(List.class);
        verify(stationRepository, atLeastOnce()).saveAll(captor.capture());

        List<Station> savedStations = new ArrayList<>();
        for (List<Station> batch : captor.getAllValues()) {
            savedStations.addAll(batch);
        }

        assertEquals(1, savedStations.size());
        Station s = savedStations.get(0);
        assertEquals("490000184Z", s.getNaptanId());
        assertEquals("Putney Bridge Station", s.getCommonName());
        assertEquals("Stop FC", s.getIndicator());
        assertEquals("FC", s.getStopLetter());
        assertTrue(s.getModes().containsKey("bus"));
    }

    // ── Stops keep only what TfL still runs (docs/BUS_DIRECTIONS.md) ──

    private static Station busStop(String id, String... lineIds) {
        Map<String, Station.LineDetails> lines = new HashMap<>();
        for (String l : lineIds) {
            lines.put(l, Station.LineDetails.builder().id(l).name(l)
                    .directions(new ArrayList<>(List.of("inbound"))).build());
        }
        Map<String, Station.ModeGroup> modes = new HashMap<>();
        modes.put("bus", Station.ModeGroup.builder().modeName("bus").lines(lines).build());
        return Station.builder().naptanId(id).commonName(id).modes(modes)
                .searchKeys(new ArrayList<>(List.of("bus"))).build();
    }

    @Test
    void busStationStandsCountAsBusStops() {
        assertTrue(com.stationly.backend.util.TflUtils.isExpectedStopType("bus", "NaptanPublicBusCoachTram"));
        assertTrue(com.stationly.backend.util.TflUtils.isExpectedStopType("bus", "NaptanCoachBay"));
        assertFalse(com.stationly.backend.util.TflUtils.isExpectedStopType("tram", "NaptanCoachBay"));
        assertFalse(com.stationly.backend.util.TflUtils.isExpectedStopType("bus", "NaptanBusCoachStation"));
        assertTrue(com.stationly.backend.util.TflUtils.isExpectedStopType("tube", "NaptanMetroStation"));
    }

    @Test
    void pruneRemovesLinesThatNoLongerCallAndRoutesTflNoLongerRuns() {
        Map<String, Station> existing = new HashMap<>();
        existing.put("COUNTY_HALL", busStop("COUNTY_HALL", "68", "76"));   // 68 no longer calls
        existing.put("GONE_STOP", busStop("GONE_STOP", "n205"));          // stop dropped by TfL
        existing.put("OLD_ROUTE", busStop("OLD_ROUTE", "76", "x99"));     // x99 withdrawn
        Map<String, Station> fresh = new HashMap<>();
        Set<String> current = new HashSet<>(List.of("68", "76", "n205"));
        Set<String> clean = new HashSet<>(List.of("68", "76", "n205"));
        Set<String> seen = new HashSet<>(List.of("COUNTY_HALL|76", "OLD_ROUTE|76"));

        stationService.pruneGoneLines("bus", current, clean, seen, fresh, existing);

        assertEquals(Set.of("76"), fresh.get("COUNTY_HALL").getModes().get("bus").getLines().keySet());
        assertNull(fresh.get("GONE_STOP").getModes().get("bus"), "no bus lines left: the mode goes");
        assertFalse(fresh.get("GONE_STOP").getSearchKeys().contains("bus"), "and it leaves bus search");
        assertEquals(Set.of("76"), fresh.get("OLD_ROUTE").getModes().get("bus").getLines().keySet());
        // The saved copies are not touched: the diff compares against them.
        assertEquals(Set.of("68", "76"), existing.get("COUNTY_HALL").getModes().get("bus").getLines().keySet());
    }

    @Test
    void pruneLeavesLinesTflDidNotAnswerFor() {
        Map<String, Station> existing = new HashMap<>();
        existing.put("A", busStop("A", "1", "2", "3"));
        Map<String, Station> fresh = new HashMap<>();
        Set<String> current = new HashSet<>(List.of("1", "2", "3"));
        // 1 and 2 answered in full and were not seen at A; 3 failed.
        stationService.pruneGoneLines("bus", current, new HashSet<>(List.of("1", "2")), new HashSet<>(), fresh, existing);
        assertEquals(Set.of("3"), fresh.get("A").getModes().get("bus").getLines().keySet());
    }

    @Test
    void pruneDoesNothingOnATflBadDay() {
        Map<String, Station> existing = new HashMap<>();
        existing.put("A", busStop("A", "1", "2", "3"));
        Map<String, Station> fresh = new HashMap<>();
        // Only 1 of 3 lines answered in full: under half, so nothing is removed.
        stationService.pruneGoneLines("bus", new HashSet<>(List.of("1", "2", "3")),
                new HashSet<>(List.of("1")), new HashSet<>(), fresh, existing);
        assertTrue(fresh.isEmpty());
    }

    @Test
    void railAccessAreaBusStopsCountOnlyWhenOnTheRoute() {
        assertTrue(com.stationly.backend.util.TflUtils.isExpectedStopType("bus", "NaptanRailAccessArea", true));
        assertFalse(com.stationly.backend.util.TflUtils.isExpectedStopType("bus", "NaptanRailAccessArea", false));
        assertFalse(com.stationly.backend.util.TflUtils.isExpectedStopType("tube", "NaptanRailAccessArea", true));
    }

    @Test
    void tflCallsAreRetriedOnTooManyRequestsAndServerErrorsOnly() {
        stationService.tflRetryWaitsMs = new long[]{0, 0, 0};
        int[] calls = {0};
        String ok = stationService.withTflRetry(() -> {
            if (calls[0]++ < 2) throw org.springframework.web.reactive.function.client.WebClientResponseException.create(
                    429, "Too Many Requests", null, null, null);
            return "ok";
        });
        assertEquals("ok", ok);
        assertEquals(3, calls[0]);

        int[] notFound = {0};
        assertThrows(org.springframework.web.reactive.function.client.WebClientResponseException.class, () ->
                stationService.withTflRetry(() -> {
                    notFound[0]++;
                    throw org.springframework.web.reactive.function.client.WebClientResponseException.create(
                            404, "Not Found", null, null, null);
                }));
        assertEquals(1, notFound[0], "a 404 is an answer, not a reason to retry");

        int[] always = {0};
        assertThrows(org.springframework.web.reactive.function.client.WebClientResponseException.class, () ->
                stationService.withTflRetry(() -> {
                    always[0]++;
                    throw org.springframework.web.reactive.function.client.WebClientResponseException.create(
                            503, "Service Unavailable", null, null, null);
                }));
        assertEquals(4, always[0], "one call and three retries, then give up");
    }
}
