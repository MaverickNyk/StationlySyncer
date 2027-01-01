package com.stationly.backend.nationalrail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;
import com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform;
import com.stationly.backend.nationalrail.ldbws.RailPredictionItem;
import com.stationly.backend.nationalrail.ldbws.RailStationPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Java twin is held to the backend's golden files byte for byte
 * (after JSON parsing): stationly-backend src/tests/fixtures/nationalRail,
 * copied to src/test/resources/nationalrail. No Spring context.
 */
class NationalRailBoardTransformTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static InputStream res(String name) {
        InputStream in = NationalRailBoardTransformTest.class.getResourceAsStream("/nationalrail/" + name);
        assertNotNull(in, "missing fixture " + name);
        return in;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> crsIndex() throws Exception {
        return MAPPER.readValue(res("crs-index.json"), Map.class);
    }

    private static RailStationPayload run(String name) throws Exception {
        LdbwsBoard board = MAPPER.readValue(res(name + "-board.json"), LdbwsBoard.class);
        Map<String, String> idx = crsIndex();
        return NationalRailBoardTransform.transform(board, idx.get(board.getCrs()), idx::get);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wat", "pad"})
    void matchesTheGoldenPayloadTheTypeScriptTwinProduces(String name) throws Exception {
        JsonNode expected = MAPPER.readTree(res(name + ".expected.json"));
        JsonNode actual = MAPPER.valueToTree(run(name));
        assertEquals(expected, actual);
        // Key order too, so the two wire forms are byte-comparable.
        assertEquals(MAPPER.writeValueAsString(expected), MAPPER.writeValueAsString(actual));
    }

    /** One service for the TfL-train tests: {@code code}'s to Reading at {@code std}. */
    private static LdbwsBoard.Service svc(String id, String code, String std) {
        LdbwsBoard.Service s = new LdbwsBoard.Service();
        s.setServiceId(id); s.setStd(std); s.setEtd("On time"); s.setOperator(code); s.setOperatorCode(code);
        LdbwsBoard.Location to = new LdbwsBoard.Location();
        to.setLocationName("Reading"); to.setCrs("RDG");
        s.setDestination(List.of(to));
        return s;
    }

    @Test
    void leavesOffTflsOwnTrainsAndTheBusesReplacingThem() throws Exception {
        // Owner, 2027-01-01: National Rail boards show National Rail trains only.
        // The backend twin's test of the same name holds it to the same result.
        LdbwsBoard b = new LdbwsBoard();
        b.setGeneratedAt("2026-12-12T07:31:00+00:00");
        b.setLocationName("Ealing Broadway");
        b.setTrainServices(List.of(svc("GW1", "GW", "07:40"), svc("XR1", "XR", "07:41"), svc("LO1", "LO", "07:42"),
                svc("LT1", "LT", "07:43"), svc("lo2", "lo", "07:44")));
        b.setBusServices(List.of(svc("XRB", "XR", "07:45"), svc("GWB", "GW", "07:46")));
        Map<String, String> idx = crsIndex();
        RailStationPayload out = NationalRailBoardTransform.transform(b, "9100EALINGB", idx::get);
        List<RailPredictionItem> preds = out.getLines().get("national-rail").getDirs().get("all").getPreds();
        assertEquals(List.of("GW1", "GWB"), preds.stream().map(RailPredictionItem::getServiceId).toList(), "GWR's train and bus only, any case of code");
        assertTrue(preds.stream().allMatch(p -> p.getLineHint() == null), "no line hint is set any more");
        b.setTrainServices(List.of(svc("XR1", "XR", "07:41")));
        b.setBusServices(null);
        assertTrue(NationalRailBoardTransform.transform(b, "9100EALINGB", idx::get)
                .getLines().get("national-rail").getDirs().get("all").getPreds().isEmpty(), "TfL trains only: an empty board");
    }

    @Test
    void tflsOwnCodesAreTheOvergroundTheElizabethLineAndTheTube() {
        for (String c : List.of("LO", "XR", "LT", "lo", " xr ")) assertTrue(com.stationly.backend.nationalrail.ldbws.TflRunTrains.is(c), c);
        // Merseyrail and the Tyne and Wear Metro are not TfL's; nor Lumo, c2c, Heathrow Express.
        for (String c : new String[]{"ME", "TW", "LD", "CC", "HX", "GW", "", null, "LOX"}) {
            assertFalse(com.stationly.backend.nationalrail.ldbws.TflRunTrains.is(c), String.valueOf(c));
        }
        assertEquals(java.util.Set.of("LO", "XR", "LT"), com.stationly.backend.nationalrail.ldbws.TflRunTrains.CODES,
                "the backend's tflRunTrains.ts TFL_RUN_COMPANIES, in lockstep");
    }

    @Test
    void omitsEveryEmptyNrFieldSoTfLStyleConsumersSeeNoNulls() throws Exception {
        String json = MAPPER.writeValueAsString(run("wat"));
        assertFalse(json.contains("null"), json);
    }

    @Test
    void whollyCancelledKeepsItsStopsPartialCancellationDropsThem() throws Exception {
        List<RailPredictionItem> preds = run("wat").getLines().get("national-rail").getDirs().get("all").getPreds();
        RailPredictionItem cancelled = preds.stream().filter(p -> "SVC-WAT-3".equals(p.getServiceId())).findFirst().orElseThrow();
        assertEquals("CANCELLED", cancelled.getStatus());
        assertEquals(List.of("9100WOKING", "9100BSNGSTK"), cancelled.getCallsAt());
    }

    @Test
    void aTrainToABareCodeCallingNowherePublicIsDroppedABusStopInCapitalsReadsAsAName() throws Exception {
        String json = """
            {"generatedAt":"2026-12-22T13:00:00Z","crs":"EUS","locationName":"London Euston",
             "trainServices":[
               {"std":"13:25","etd":"On time","serviceID":"C","operatorCode":"WR","destination":[{"locationName":"WLSDUDR","crs":"???"}],
                "subsequentCallingPoints":[{"callingPoint":[{"locationName":"WLSDUDR","crs":"???","st":"13:40","et":"On time"}]}]},
               {"std":"13:26","etd":"On time","serviceID":"D","destination":[{"locationName":"GORGIEJ"}],
                "subsequentCallingPoints":[{"callingPoint":[{"locationName":"GORGIEJ","st":"13:50","et":"On time"}]}]},
               {"std":"13:30","etd":"On time","serviceID":"P","destination":[{"locationName":"GORGIEJ"}]},
               {"std":"13:35","etd":"On time","serviceID":"T","destination":[{"locationName":"Guildford","crs":"GLD"}],
                "subsequentCallingPoints":[{"callingPoint":[{"crs":"GLD","locationName":"Guildford","st":"14:10","et":"On time"}]}]}],
             "busServices":[
               {"std":"14:05","etd":"On time","serviceID":"B","destination":[{"locationName":"CORWEN"}],
                "subsequentCallingPoints":[{"callingPoint":[
                  {"crs":"BYC","locationName":"Betws-y-Coed","st":"14:30","et":"On time"},
                  {"locationName":"CORWEN","crs":"???","st":"15:00","et":"On time"}]}]}]}
            """;
        LdbwsBoard board = MAPPER.readValue(json, LdbwsBoard.class);
        Map<String, String> index = crsIndex();
        List<RailPredictionItem> preds = NationalRailBoardTransform.transform(board, "9100EUSTON", index::get)
                .getLines().get("national-rail").getDirs().get("all").getPreds();
        assertEquals(List.of("P", "T", "B"), preds.stream().map(RailPredictionItem::getServiceId).toList());
        assertEquals("Gorgiej", preds.get(0).getDisplayName());
        assertEquals("Guildford", preds.get(1).getDisplayName());
        assertEquals("Corwen", preds.get(2).getDisplayName());
        assertEquals(List.of("Betws-y-Coed", "Corwen"), preds.get(2).getStops().stream().map(RailPredictionItem.Stop::getName).toList());
        assertTrue(NationalRailBoardTransform.isBareCode("CORWEN", null));
        assertTrue(NationalRailBoardTransform.isBareCode("CORWEN", "???"));
        assertFalse(NationalRailBoardTransform.isBareCode("CORWEN", "CWN"));
        assertFalse(NationalRailBoardTransform.isBareCode("Corwen", null));
        assertFalse(NationalRailBoardTransform.isBareCode("Bristol Brabazon", null));
        assertEquals("ABC12", NationalRailBoardTransform.placeName("ABC12", null));
        assertEquals("Paris Nord", NationalRailBoardTransform.placeName("Paris Nord", null));
    }

    @Test
    void clockRolloverAndClockChangesMatchTheTypeScriptTwin() {
        Instant late = Instant.parse("2026-12-12T23:31:00Z");
        assertEquals("2026-12-13T00:10:00Z", NationalRailBoardTransform.iso(NationalRailBoardTransform.clockToEpoch("00:10", late)));
        assertEquals("2026-12-12T23:20:00Z", NationalRailBoardTransform.iso(NationalRailBoardTransform.clockToEpoch("23:20", late)));
        Instant early = Instant.parse("2026-12-13T00:05:00Z");
        assertEquals("2026-12-12T23:58:00Z", NationalRailBoardTransform.iso(NationalRailBoardTransform.clockToEpoch("23:58", early)));
        assertEquals("2026-07-01T07:15:00Z", NationalRailBoardTransform.iso(NationalRailBoardTransform.clockToEpoch("08:15", Instant.parse("2026-07-01T07:00:00Z"))));
        assertEquals("2026-03-29T01:30:00Z", NationalRailBoardTransform.iso(NationalRailBoardTransform.clockToEpoch("01:30", Instant.parse("2026-03-29T00:30:00Z"))));
        assertEquals("2026-10-25T00:30:00Z", NationalRailBoardTransform.iso(NationalRailBoardTransform.clockToEpoch("01:30", Instant.parse("2026-10-25T00:10:00Z"))));
        assertNull(NationalRailBoardTransform.clockToEpoch("25:00", late));
        assertNull(NationalRailBoardTransform.clockToEpoch("On time", late));
    }

    @Test
    void aPlatformStillToBeConfirmedIsNoPlatform() {
        for (String raw : new String[] {"TBC", "tbc", " TBA ", "Unknown", "-", "", null}) assertEquals("", NationalRailBoardTransform.platformOf(raw), raw);
        for (String real : new String[] {"1", "12D", "A", "0"}) assertEquals(real, NationalRailBoardTransform.platformOf(real));
    }

    @Test
    void stripsHtmlFromStationMessages() {
        assertEquals("A & B C", NationalRailBoardTransform.stripHtml("<p>A &amp; B</p><p>C</p>"));
        assertEquals("", NationalRailBoardTransform.stripHtml("<p> </p>"));
        // Escaped markup is markup once decoded: it goes too (security review, 2026-12-22).
        assertEquals("alert(1) Delays", NationalRailBoardTransform.stripHtml("&lt;script&gt;alert(1)&lt;/script&gt; Delays"));
        // An escaped entity is decoded once, never twice.
        assertEquals("Fish &lt;3 chips", NationalRailBoardTransform.stripHtml("Fish &amp;lt;3 chips"));
        assertEquals("Up to 15 min < usual", NationalRailBoardTransform.stripHtml("Up to 15 min &lt; usual"));
    }

    @Test
    void ignoresUnknownFieldsFromDarwin() throws Exception {
        LdbwsBoard b = MAPPER.readValue("{\"crs\":\"WAT\",\"generatedAt\":\"2026-12-12T08:00:00+00:00\",\"somethingNew\":1,"
                + "\"trainServices\":[{\"std\":\"08:10\",\"etd\":\"On time\",\"formation\":{\"coaches\":[]},"
                + "\"destination\":[{\"locationName\":\"Woking\",\"crs\":\"WOK\"}]}]}", LdbwsBoard.class);
        RailStationPayload p = NationalRailBoardTransform.transform(b, "9100WATRLMN", c -> "WOK".equals(c) ? "9100WOKING" : null);
        assertEquals("9100WOKING", p.getLines().get("national-rail").getDirs().get("all").getPreds().get(0).getDestId());
    }

    /** Notices about the trains first, the building's last (UX review, 2026-12-25). Lockstep with the backend. */
    @Test
    void noticesAboutTheTrainsComeFirstAndTheBuildingsLast() {
        String escalator = "The escalator from platform A to the mezzanine level is currently unavailable.";
        String noService = "There is no service across the National Rail network today, Friday 25 December.";
        String tickets = "Advance tickets for the New Year are on sale now.";
        String strike = "Strike action will affect services on Saturday.";
        assertEquals(List.of(noService, strike, tickets, escalator),
                NationalRailBoardTransform.rankNotices(List.of(escalator, noService, tickets, strike)));
        assertEquals(List.of(tickets, escalator), NationalRailBoardTransform.rankNotices(List.of(tickets, escalator)), "ties keep National Rail's order");
        assertEquals(List.of(), NationalRailBoardTransform.rankNotices(List.of()));
        // Opening on the building makes it a building notice, though a later sentence says "delays" (UX round 2).
        String lifts = "Lifts are out of order at this station. Customers needing step-free access may experience delays.";
        String heathrow = "Trains to Heathrow may be delayed. Check before you travel.";
        assertEquals(List.of(heathrow, tickets, lifts), NationalRailBoardTransform.rankNotices(List.of(lifts, tickets, heathrow)));
    }
}
