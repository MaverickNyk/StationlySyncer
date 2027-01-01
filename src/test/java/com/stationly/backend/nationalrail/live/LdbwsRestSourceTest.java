package com.stationly.backend.nationalrail.live;

import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard.CallingPoint;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard.CallingPointList;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard.Service;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Which calls a station's board costs, and what the board has in the end. A stand-in for LDBWS; no network. */
class LdbwsRestSourceTest {

    private static final long MIN = 60_000L;

    /**
     * LDBWS as it behaves: ten trains with stops, or forty without, from the
     * moment asked about, two hours at most. Its clock is {@link #now}.
     */
    private static class FakeLdbws extends LdbwsRestSource {
        LocalTime now = LocalTime.of(12, 0);
        final List<Service> timetable = new ArrayList<>();
        final List<String> calls = new ArrayList<>();
        boolean detailsFail = false;
        boolean plainLimited = false;
        boolean plainDown = false;

        FakeLdbws() { super("https://example.test", "key", 10, 120, null); }

        void train(String id, LocalTime at, String... stops) {
            Service s = new Service();
            s.setServiceId(id); s.setStd(at.toString()); s.setEtd("On time");
            List<CallingPoint> points = new ArrayList<>();
            for (String crs : stops) {
                CallingPoint p = new CallingPoint();
                p.setCrs(crs); p.setLocationName(crs); p.setSt(at.plusMinutes(10).toString()); p.setEt("On time");
                points.add(p);
            }
            CallingPointList l = new CallingPointList(); l.setCallingPoint(points);
            s.setSubsequentCallingPoints(List.of(l));
            timetable.add(s);
        }

        @Override LdbwsBoard get(String crs, URI uri) throws RailFetchException {
            String url = uri.toString();
            boolean plain = url.contains("/GetDepartureBoard/");
            Matcher m = Pattern.compile("timeOffset=(\\d+)").matcher(url);
            int offset = m.find() ? Integer.parseInt(m.group(1)) : 0;
            calls.add(plain ? "plain" : "details+" + offset);
            if (detailsFail && offset > 0) throw new RailFetchException(RailFetchException.Kind.UNAVAILABLE, "down");
            if (plainLimited && plain) throw new RailFetchException(RailFetchException.Kind.RATE_LIMITED, "429");
            if (plainDown && plain) throw new RailFetchException(RailFetchException.Kind.BUSY, crs + ": spike arrest, asked twice");
            LdbwsBoard b = new LdbwsBoard();
            b.setGeneratedAt("2026-12-16T" + now + ":20.1234567+00:00");
            List<Service> out = new ArrayList<>();
            for (Service s : timetable) {
                int ahead = LocalTime.parse(s.getStd()).toSecondOfDay() / 60 - now.toSecondOfDay() / 60;
                // Asked for an offset, LDBWS starts a minute before that minute
                // (measured on seven busy boards, 2026-12-22).
                int from = offset > 0 ? offset - 1 : 0;
                if (ahead < from || ahead > offset + 120 || out.size() >= (plain ? 40 : 10)) continue;
                Service c = new Service();
                c.setServiceId(s.getServiceId()); c.setStd(s.getStd()); c.setEtd(s.getEtd()); c.setOperatorCode(s.getOperatorCode());
                if (!plain) c.setSubsequentCallingPoints(s.getSubsequentCallingPoints());
                out.add(c);
            }
            b.setTrainServices(out);
            return b;
        }

        LdbwsBoard at(int hour, int minute) throws RailFetchException {
            now = LocalTime.of(hour, minute);
            calls.clear();
            return fetch("WAT", now.toSecondOfDay() * 1000L);
        }
    }

    private static List<String> stops(Service s) {
        if (s.getSubsequentCallingPoints() == null) return List.of();
        return s.getSubsequentCallingPoints().stream().flatMap(l -> l.getCallingPoint().stream()).map(CallingPoint::getCrs).toList();
    }

    /** A train every two minutes from noon, every other one calling at Woking. */
    private static FakeLdbws busy() {
        FakeLdbws api = new FakeLdbws();
        for (int i = 0; i < 120; i++) {
            LocalTime at = LocalTime.of(12, 0).plusMinutes(2L * i);
            if (i % 2 == 0) api.train("t" + i, at, "CLJ", "WOK"); else api.train("t" + i, at, "CLJ", "RDG");
        }
        return api;
    }

    /**
     * A train every twelve minutes from noon, every other one the Elizabeth
     * line: ten cover 108 minutes, so the board is not busy by the clock.
     * {@code tflFirst}: the Elizabeth line's at noon, so the eleventh (14:00) is
     * one of theirs; else GWR's.
     */
    private static FakeLdbws sharedWithTfl(boolean tflFirst, boolean anyTfl) {
        FakeLdbws api = new FakeLdbws();
        for (int i = 0; i <= 10; i++) {
            api.train("t" + i, LocalTime.of(12, 0).plusMinutes(12L * i), "EAL", "RDG");
            boolean tfl = anyTfl && (i % 2 == 0) == tflFirst;
            api.timetable.get(i).setOperatorCode(tfl ? "XR" : "GW");
        }
        return api;
    }

    @Test
    void aFullBoardSharedWithTflGetsTheLongerListAndItsOwnTrainsStops() throws Exception {
        // Owner, 2027-01-01: rail boards show National Rail trains only, so the
        // ten were as few as five. With the plain board (40 trains, TfL's among
        // them), two hours of them at a station like this.
        FakeLdbws api = sharedWithTfl(false, true);
        LdbwsBoard b = api.at(12, 0);
        assertEquals(List.of("details+0", "plain", "details+119"), api.calls, "GWR's 14:00 is looked up");
        assertEquals(11, b.getTrainServices().size(), "the fetched board still holds every train; the transform leaves TfL's out");
        Service last = b.getTrainServices().get(10);
        assertEquals("GW", last.getOperatorCode());
        assertFalse(stops(last).isEmpty(), "its stops came from the lookup");
        var preds = com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.transform(b, "9100EALINGB", crs -> "9100" + crs)
                .getLines().get("national-rail").getDirs().get("all").getPreds();
        assertEquals(6, preds.size(), "GWR's six in two hours, not its five in the first ten");
        assertTrue(preds.stream().allMatch(p -> "GW".equals(p.getOperatorCode())));
    }

    @Test
    void noStopsAreLookedUpForTflsOwnTrains() throws Exception {
        FakeLdbws api = sharedWithTfl(true, true);
        api.at(12, 0);
        assertEquals(List.of("details+0", "plain"), api.calls, "the 14:00 without stops is the Elizabeth line's: not asked about");
    }

    @Test
    void aBoardWithoutTflTrainsCostsWhatItDid() throws Exception {
        FakeLdbws api = sharedWithTfl(false, false);
        api.at(12, 0);
        assertEquals(List.of("details+0"), api.calls, "ten GWR trains over 108 minutes: one call, as before");
    }

    @Test
    void aQuietBoardSharedWithTflFillsUpWithItsOwnTrainsNotTfls() throws Exception {
        // Backend PR #219 review: six Elizabeth line trains and two GWR in the
        // two hours, fewer than ten, so the two hours after are asked for.
        // Counted with TfL's there was room for two, and the Elizabeth line's took it.
        FakeLdbws api = new FakeLdbws();
        String[][] trains = {
            {"x1", "19:40", "XR"}, {"x2", "19:41", "XR"}, {"x3", "19:42", "XR"}, {"x4", "19:43", "XR"},
            {"x5", "19:44", "XR"}, {"x6", "19:45", "XR"}, {"g1", "20:00", "GW"}, {"g2", "20:30", "GW"},
            {"x7", "21:35", "XR"}, {"x8", "21:40", "XR"}, {"g3", "21:45", "GW"}, {"g4", "21:55", "GW"}, {"g5", "22:05", "GW"},
        };
        for (String[] t : trains) {
            api.train(t[0], LocalTime.parse(t[1]), "RDG");
            api.timetable.get(api.timetable.size() - 1).setOperatorCode(t[2]);
        }
        LdbwsBoard b = api.at(19, 30);
        assertEquals(List.of("details+0", "details+119"), api.calls);
        var preds = com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.transform(b, "9100EALINGB", crs -> "9100" + crs)
                .getLines().get("national-rail").getDirs().get("all").getPreds();
        assertEquals(List.of("g1", "g2", "g3", "g4", "g5"), preds.stream().map(p -> p.getServiceId()).toList(), "GWR only, the later three too");
        assertNotNull(b.getCoversUntil(), "every later train fitted, so it is known how far the board is complete");
    }

    @Test
    void aFullBoardSharedWithTflWhoseFullListFailsIsNotPublishedShort() throws Exception {
        // Backend PR #219 review: the shared board takes the busy board's path,
        // so a failing plain board is skipped, then published said to be short.
        FakeLdbws api = sharedWithTfl(false, true);
        api.plainDown = true;
        assertThrows(RailFetchException.class, () -> api.at(12, 0));
        assertEquals(List.of("details+0", "plain"), api.calls, "no stops asked for a board not published");
        assertThrows(RailFetchException.class, () -> api.at(12, 1));
        LdbwsBoard ten = api.at(12, 2);
        assertTrue(ten.isPartial(), "said to be short, so the trains held after these are kept");
        var out = com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.transform(ten, "9100EALINGB", c -> null);
        assertEquals(Boolean.TRUE, out.getTrimmed());
        assertEquals(5, out.getLines().get("national-rail").getDirs().get("all").getPreds().size(), "its own five of the ten");
    }

    @Test
    void aReplacementBusCountsTowardsAFullBoard() {
        // York, 2026-12-21: nine trains and a bus in 56 minutes. Counted by
        // trains alone it was neither quiet nor busy and stayed at ten rows.
        LdbwsBoard b = new LdbwsBoard();
        List<Service> trains = new java.util.ArrayList<>();
        for (int i = 0; i < 9; i++) {
            Service t = new Service();
            t.setServiceId("t" + i); t.setStd(LocalTime.of(21, 38).plusMinutes(7L * i).toString());
            trains.add(t);
        }
        Service bus = new Service();
        bus.setServiceId("bus"); bus.setStd("22:10");
        b.setTrainServices(trains);
        b.setBusServices(List.of(bus));
        assertTrue(LdbwsRestSource.isBusy(b, 10));
        b.setBusServices(null);
        assertFalse(LdbwsRestSource.isBusy(b, 10), "nine trains alone are not a full board");
    }

    @Test
    void busyIsMeasuredFromTheBoardNotALateFirstTrain() {
        String[] stds = {"21:38", "22:02", "22:05", "22:05", "22:11", "22:23", "22:31", "22:34", "22:39", "22:39"};
        List<Service> trains = new ArrayList<>();
        for (int i = 0; i < stds.length; i++) {
            Service t = new Service();
            t.setServiceId("t" + i); t.setStd(stds[i]);
            trains.add(t);
        }
        LdbwsBoard b = new LdbwsBoard();
        b.setTrainServices(trains);
        b.setGeneratedAt("2026-12-21T22:01:30+00:00");
        assertTrue(LdbwsRestSource.isBusy(b, 10), "ten trains in the next 38 minutes");
        b.setGeneratedAt("2026-12-21T21:30:00+00:00");
        assertFalse(LdbwsRestSource.isBusy(b, 10), "seen at 21:30 they reach 69 minutes ahead");
    }

    @Test
    void everyTrainOnABusyBoardHasItsStops() throws Exception {
        FakeLdbws api = busy();
        LdbwsBoard b = api.at(12, 0);
        assertEquals(40, b.getTrainServices().size());
        assertEquals(20, b.getTrainServices().stream().filter(s -> stops(s).contains("WOK")).count(), "every one, not only those in the next ten");
        assertEquals(List.of("details+0", "plain", "details+21", "details+41", "details+61"), api.calls);
        // Later trains carry the timetable only: an estimate from now would be stale when shown.
        CallingPoint early = b.getTrainServices().get(0).getSubsequentCallingPoints().get(0).getCallingPoint().get(0);
        CallingPoint late = b.getTrainServices().get(30).getSubsequentCallingPoints().get(0).getCallingPoint().get(0);
        assertEquals("On time", early.getEt());
        assertNull(late.getEt());
        assertEquals("13:10", late.getSt());
    }

    @Test
    void atATrainAMinuteEachLookupStartsAtItsFirstTrain() throws Exception {
        // Clapham Junction's pace. From the board's minute, each lookup began a
        // minute early and left the last train of its ten waiting a cycle.
        FakeLdbws api = new FakeLdbws();
        for (int i = 0; i < 120; i++) api.train("t" + i, LocalTime.of(12, 0).plusMinutes(i), "CLJ", "WOK");
        LdbwsBoard b = api.at(12, 0);
        assertEquals(List.of("details+0", "plain", "details+11", "details+21", "details+31"), api.calls);
        assertEquals(40, b.getTrainServices().size());
        assertTrue(b.getTrainServices().stream().noneMatch(s -> stops(s).isEmpty()), "every one has its stops in the first cycle");
    }

    @Test
    void theStopLookupStartsAtTheTrainByLdbwsTime() {
        LdbwsBoard b = new LdbwsBoard();
        b.setGeneratedAt("2026-12-16T12:00:20.1234567+00:00");
        Service s = new Service();
        s.setStd("12:10");
        assertEquals(11, LdbwsRestSource.stopsOffset(s, b, 0));
        assertEquals(10, LdbwsRestSource.stopsOffset(s, b, 40_000), "forty seconds on, LDBWS is in the next minute");
        s.setStd("11:58");
        assertEquals(0, LdbwsRestSource.stopsOffset(s, b, 0), "gone: from now");
    }

    @Test
    void aBusyBoardWhoseFullListFailedIsNotPublishedShort() throws Exception {
        // St Pancras at the peak: its ten detailed trains are 18 minutes, and
        // published as the whole board every app lost its later trains for a
        // cycle (Syncer code review, 2026-12-25).
        FakeLdbws api = busy();
        api.plainDown = true;
        RailFetchException e = assertThrows(RailFetchException.class, () -> api.at(12, 0));
        assertEquals(RailFetchException.Kind.BUSY, e.kind(), "busy: first in line next cycle");
        assertEquals(List.of("details+0", "plain"), api.calls, "and no stops asked for a board not published");
        // Failing again a minute later: still skipped, a spike arrest is a moment
        // (two 30 s apart once published ten trains: PR #94 review).
        assertThrows(RailFetchException.class, () -> api.at(12, 1));
        // A third failure, two minutes into the run: its first ten after all, never a dark board.
        LdbwsBoard ten = api.at(12, 2);
        assertEquals(10, ten.getTrainServices().size());
        assertTrue(ten.isPartial(), "said to be short, so the trains held after these are kept (PR #94 re-review)");
        assertEquals(Boolean.TRUE, com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform
                .transform(ten, "9100WATRLMN", c -> null).getTrimmed(), "and its payload says trimmed");
        // The list back: the whole board again, and a later failure skips once more.
        api.plainDown = false;
        LdbwsBoard whole = api.at(12, 3);
        assertEquals(40, whole.getTrainServices().size());
        assertFalse(whole.isPartial());
        api.plainDown = true;
        assertThrows(RailFetchException.class, () -> api.at(12, 4));
    }

    @Test
    void aLaterTrainAlreadyOnTheBoardNeverTakesThePlaceOfTheOneAfterIt() throws Exception {
        // Nine trains in the two hours, the last at exactly two hours (14:00),
        // and one more at 14:15: the later board has both 14:00 and 14:15.
        FakeLdbws api = new FakeLdbws();
        for (int i = 0; i < 8; i++) api.train("q" + i, LocalTime.of(12, 10).plusMinutes(10L * i), "CLJ");
        api.train("s1", LocalTime.of(14, 0), "CLJ");
        api.train("s2", LocalTime.of(14, 15), "CLJ");
        LdbwsBoard b = api.at(12, 0);
        List<String> ids = b.getTrainServices().stream().map(Service::getServiceId).toList();
        assertEquals(10, ids.size(), "room for one more, and it is filled");
        assertTrue(ids.contains("s2"), "14:15, not 14:00 counted twice (PR #94 review)");
        assertEquals(1, ids.stream().filter("s1"::equals).count());
        assertNotNull(b.getCoversUntil(), "every train up to then: complete, not cleared");
    }

    @Test
    void minutesAreRealMinutesWhenTheClocksChange() {
        LdbwsBoard back = new LdbwsBoard();
        back.setGeneratedAt("2027-10-31T00:50:00+00:00"); // 01:50 BST, an hour before the clocks go back
        Service s = new Service();
        s.setStd("03:30"); // GMT by then: 160 real minutes on, 100 by the wall clock
        assertEquals(160, LdbwsRestSource.minutesAhead(s, back));
        assertEquals(119, LdbwsRestSource.stopsOffset(s, back, 0), "the furthest a lookup starts");
        s.setStd("02:20"); // 02:20 GMT: 90 real minutes on
        assertEquals(90, LdbwsRestSource.minutesAhead(s, back));
        assertEquals(91, LdbwsRestSource.stopsOffset(s, back, 0));
        LdbwsBoard forward = new LdbwsBoard();
        forward.setGeneratedAt("2027-03-28T00:50:00+00:00"); // 00:50 GMT, ten minutes before the clocks go forward
        s.setStd("02:30"); // BST by then: 40 real minutes on, 100 by the wall clock
        assertEquals(40, LdbwsRestSource.minutesAhead(s, forward));
        assertEquals(41, LdbwsRestSource.stopsOffset(s, forward, 0));
        // An ordinary day: as before.
        LdbwsBoard day = new LdbwsBoard();
        day.setGeneratedAt("2026-12-16T12:00:20.1234567+00:00");
        s.setStd("12:30");
        assertEquals(30, LdbwsRestSource.minutesAhead(s, day));
        s.setStd("11:59");
        assertEquals(-1, LdbwsRestSource.minutesAhead(s, day));
    }

    @Test
    void aBoardWithATimeNoOneCanReadIsABadAnswer() {
        LdbwsRestSource src = new FakeLdbws();
        RailFetchException e = assertThrows(RailFetchException.class,
                () -> src.parse("WAT", 200, "{\"generatedAt\":\"Tuesday\",\"trainServices\":[{\"std\":\"12:10\",\"serviceID\":\"A\"}]}"));
        assertEquals(RailFetchException.Kind.BAD_RESPONSE, e.kind());
    }

    @Test
    void aTrainIsAskedAboutOnce() throws Exception {
        FakeLdbws api = busy();
        api.at(12, 0);
        // Two minutes on one train has left and one has joined the end: not worth a call yet.
        LdbwsBoard b = api.at(12, 2);
        assertEquals(List.of("details+0", "plain"), api.calls);
        assertEquals(39, b.getTrainServices().stream().filter(s -> !stops(s).isEmpty()).count());
        // Five minutes after the last question, the stragglers get one.
        b = api.at(12, 6);
        assertEquals(List.of("details+0", "plain", "details+75"), api.calls);
        assertTrue(b.getTrainServices().stream().noneMatch(s -> stops(s).isEmpty()));
    }

    @Test
    void aTrainThatNeverSaysWhereItCallsIsNotAskedAboutForEver() throws Exception {
        FakeLdbws api = busy();
        for (int i = 25; i < 35; i++) api.timetable.get(i).setSubsequentCallingPoints(null);
        api.at(12, 0);
        api.at(12, 1);
        assertEquals(List.of("details+0", "plain"), api.calls);
    }

    @Test
    void theBoardStillGoesOutWhenTheExtraCallsFail() throws Exception {
        FakeLdbws api = busy();
        api.detailsFail = true;
        LdbwsBoard b = api.at(12, 0);
        assertEquals(40, b.getTrainServices().size());
        assertEquals(List.of("details+0", "plain", "details+21"), api.calls, "one failure, then stop");
        assertEquals(10, b.getTrainServices().stream().filter(s -> !stops(s).isEmpty()).count());
    }

    @Test
    void aQuietBoardLooksFurtherAheadAndOnlyNowAndThen() throws Exception {
        FakeLdbws api = new FakeLdbws();
        for (int i = 0; i < 8; i++) api.train("q" + i, LocalTime.of(12, 10).plusMinutes(30L * i), "HWY");
        LdbwsBoard b = api.at(12, 0);
        assertEquals(List.of("details+0", "details+119"), api.calls);
        assertEquals(List.of("12:10", "12:40", "13:10", "13:40", "14:10", "14:40", "15:10", "15:40"),
                b.getTrainServices().stream().map(Service::getStd).toList());
        b = api.at(12, 1);
        assertEquals(List.of("details+0"), api.calls, "they are hours away");
        assertEquals(8, b.getTrainServices().size());
    }

    @Test
    void anEmptyBoardAtNightShowsTheFirstTrainsOfTheDay() throws Exception {
        FakeLdbws api = new FakeLdbws();
        for (int i = 0; i < 20; i++) api.train("m" + i, LocalTime.of(5, 0).plusMinutes(5L * i), "CLJ");
        LdbwsBoard b = api.at(2, 10);
        assertEquals("05:00", b.getTrainServices().get(0).getStd());
        assertEquals(10, b.getTrainServices().size(), "a board's worth, not all twenty");
    }

    private static String covers(LdbwsBoard b) {
        return b.getCoversUntil() == null ? null : b.getCoversUntil().toString();
    }

    @Test
    void itSaysHowFarAheadItIsCompleteAndOnlyWhenItIs() throws Exception {
        FakeLdbws api = new FakeLdbws();
        api.train("a", LocalTime.of(14, 30), "HWY");
        assertEquals("2026-12-16T15:59:00Z", covers(api.at(12, 0)), "four hours");
        assertEquals("2026-12-16T15:59:00Z", covers(api.at(12, 3)), "as far as it looked then, not now");
        api.detailsFail = true;
        assertEquals("2026-12-16T15:59:00Z", covers(api.at(12, 10)), "what it last saw still stands");
        assertEquals("2026-12-16T14:50:00Z", covers(api.at(12, 50)), "long after, only the two hours it can see");
        assertNull(covers(busy().at(12, 0)), "a busy board is cut at forty trains");
        FakeLdbws ten = new FakeLdbws();
        for (int i = 0; i < 20; i++) ten.train("m" + i, LocalTime.of(5, 0).plusMinutes(5L * i), "CLJ");
        assertNull(covers(ten.at(2, 10)), "cut short at ten");
    }

    @Test
    void tooManyCallsOnAnExtraCallReachesThePollerInsteadOfBeingDropped() {
        FakeLdbws api = busy();
        api.plainLimited = true;
        RailFetchException e = assertThrows(RailFetchException.class, () -> api.at(12, 0));
        assertEquals(RailFetchException.Kind.RATE_LIMITED, e.kind());
    }

    @Test
    void aLookAheadThatFailedWaitsAsLongAsOneThatWorked() throws Exception {
        FakeLdbws api = new FakeLdbws();
        api.train("a", LocalTime.of(14, 30), "HWY");
        api.detailsFail = true;
        api.at(12, 0);
        assertEquals(List.of("details+0", "details+" + LdbwsRestSource.FURTHEST_MIN), api.calls);
        api.at(12, 1);
        assertEquals(List.of("details+0"), api.calls, "tried a minute ago: not again yet");
        api.at(12, 6);
        assertEquals(List.of("details+0", "details+" + LdbwsRestSource.FURTHEST_MIN), api.calls, "five minutes on: tried again");
    }

    @Test
    void aTrainWithdrawnFromTheNextTwoHoursIsNotBroughtBack() throws Exception {
        FakeLdbws api = new FakeLdbws();
        api.train("a", LocalTime.of(12, 10), "HWY");
        api.train("b", LocalTime.of(14, 2), "HWY");
        assertEquals(2, api.at(12, 0).getTrainServices().size());
        api.timetable.remove(1);
        assertEquals(List.of("a"), api.at(12, 3).getTrainServices().stream().map(Service::getServiceId).toList());
    }

    @Test
    void theMinutesToATrainKnowAboutMidnight() {
        LdbwsBoard b = new LdbwsBoard();
        b.setGeneratedAt("2026-12-16T23:50:00.0000000+00:00");
        Service s = new Service();
        s.setStd("00:20");
        assertEquals(30, LdbwsRestSource.minutesAhead(s, b));
        s.setStd("23:40");
        assertEquals(-10, LdbwsRestSource.minutesAhead(s, b), "late, still here");
        b.setGeneratedAt("2026-07-16T11:00:00.0000000+00:00");
        s.setStd("12:30");
        assertEquals(30, LdbwsRestSource.minutesAhead(s, b), "British Summer Time");
    }
}
