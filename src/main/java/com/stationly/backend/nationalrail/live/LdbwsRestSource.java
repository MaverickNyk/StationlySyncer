package com.stationly.backend.nationalrail.live;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;
import com.stationly.backend.nationalrail.ldbws.TflRunTrains;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Rail Data Marketplace "Live Departure Board" REST:
 * {@code GET <url>/GetDepBoardWithDetails/<CRS>?numRows=&timeWindow=} with the
 * key in {@code x-apikey}. The URL is configurable because RDM shows the exact
 * one on the product's page (docs/national-rail/PROJECT_PLAN.md Phase 3).
 *
 * <p>numRows: at most 10 with details, the RDM product's ceiling and this
 * class's ({@code nationalrail.live.rows}, default 10); the old SOAP service's
 * "between 0 and 10 exclusive" does not apply to it. One retry, for a timeout,
 * a 5xx, or a 429 that names the gateway's spike arrest (after a moment); never
 * for any other 429. At most {@code nationalrail.live.calls-per-hour} calls in
 * any hour (see {@link #take}).
 */
@Slf4j
@Component
public class LdbwsRestSource implements RailBoardSource {

    private final String baseUrl;
    private final String apiKey;
    private final int rows;
    private final int timeWindow;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @org.springframework.beans.factory.annotation.Autowired
    public LdbwsRestSource(
            @Value("${nationalrail.live.ldbws-url:https://api1.raildata.org.uk/1010-live-departure-board-dep1_2/LDBWS/api/20220120}") String baseUrl,
            @Value("${nationalrail.live.api-key:}") String apiKey,
            @Value("${nationalrail.live.rows:10}") int rows,
            @Value("${nationalrail.live.time-window:120}") int timeWindow,
            @Value("${nationalrail.live.calls-per-hour:" + DEFAULT_CALLS_PER_HOUR + "}") int callsPerHour) {
        this(baseUrl, apiKey, rows, timeWindow, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build(), callsPerHour);
    }

    LdbwsRestSource(String baseUrl, String apiKey, int rows, int timeWindow, HttpClient http) {
        this(baseUrl, apiKey, rows, timeWindow, http, DEFAULT_CALLS_PER_HOUR);
    }

    /**
     * Calls this Syncer may make in any hour, its retries included: the
     * licence's "light automated use" is up to 5,000 an hour, and the
     * backend's own fetch, the website and the learning round share the key
     * (OPERATIONS.md, "Quota"). Past it, calls are refused here, as
     * RATE_LIMITED, so the poller's pause applies and nothing is sent (Syncer
     * code review, 2026-12-25: 40 watched stations could reach 8,400 an hour).
     * Zero or less: no ceiling.
     */
    static final int DEFAULT_CALLS_PER_HOUR = 3_500;

    LdbwsRestSource(String baseUrl, String apiKey, int rows, int timeWindow, HttpClient http, int callsPerHour) {
        this.callsPerHour = callsPerHour;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String key = apiKey == null ? "" : apiKey.trim();
        // A key a header cannot carry (a typographic quote or a zero-width space
        // pasted into the env file) makes the JDK throw with the whole value in
        // its message, which would reach the log every cycle (Syncer code
        // review, 2026-12-25). Such a key is no key: the source is not ready,
        // and the reason is said without the key.
        this.keyMalformed = !key.isEmpty() && !headerSafe(key);
        this.apiKey = keyMalformed ? "" : key;
        this.rows = Math.max(1, Math.min(10, rows));
        this.timeWindow = Math.max(10, Math.min(120, timeWindow));
        this.http = http;
    }

    @Override public String name() { return "ldbws"; }

    @Override public boolean ready() { return !apiKey.isEmpty(); }

    private final boolean keyMalformed;

    /** Whether the configured key was refused for characters a header cannot carry. */
    public boolean keyMalformed() { return keyMalformed; }

    /** Visible ASCII only: what an API key is, and all a header value may safely hold. */
    static boolean headerSafe(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7E) return false;
        }
        return true;
    }

    URI uri(String crs) { return uri(crs, 0); }

    /** The ten trains with their stops from {@code offsetMin} minutes ahead. */
    URI uri(String crs, int offsetMin) {
        return URI.create(baseUrl + "/GetDepBoardWithDetails/" + crs.toUpperCase(java.util.Locale.ROOT)
                + "?numRows=" + rows + (offsetMin > 0 ? "&timeOffset=" + offsetMin : "") + "&timeWindow=" + timeWindow);
    }

    /** Rows of the plain board (no stops) at a busy station. The API allows 150. */
    static final int MORE_ROWS = 40;

    /** A board whose detailed rows cover less than this is "busy" and gets the plain board too. */
    static final int BUSY_SPAN_MIN = 60;

    // Counted under this object's lock: the fetch threads and the cycle thread
    // all count, and a day's rollover must not lose another thread's call.
    private long calls;
    private long busyRetries;
    private java.time.LocalDate callsDay = java.time.LocalDate.now(java.time.ZoneOffset.UTC);

    private final int callsPerHour;
    /** Calls sent in each of the last 60 minutes, by minute of the epoch. */
    private final int[] minuteCalls = new int[60];
    private final long[] minuteOf = new long[60];

    private void roll() {
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        if (!today.equals(callsDay)) { callsDay = today; calls = 0; busyRetries = 0; }
    }

    /** LDBWS calls made today (UTC), for the cycle log: the only quota meter we have. */
    public synchronized long callsToday() {
        roll();
        return calls;
    }

    /**
     * Spike arrests asked again today (UTC), for the cycle log. A second try that
     * works logs nothing else, so this is the only sign the gateway was busy.
     */
    public synchronized long busyRetriesToday() {
        roll();
        return busyRetries;
    }

    /** Calls sent in the last hour, for the cycle log and the ceiling. */
    public synchronized int callsLastHour() { return callsLastHour(System.currentTimeMillis()); }

    private int callsLastHour(long nowMs) {
        long minute = nowMs / 60_000L;
        int sum = 0;
        for (int i = 0; i < 60; i++) if (minute - minuteOf[i] < 60) sum += minuteCalls[i];
        return sum;
    }

    /**
     * One call about to be sent: counted, or refused when the hour's ceiling
     * is reached. Package-private for the tests, which pass their own clock.
     */
    synchronized boolean take(long nowMs) {
        if (callsPerHour > 0 && callsLastHour(nowMs) >= callsPerHour) return false;
        long minute = nowMs / 60_000L;
        int i = (int) (minute % 60);
        if (minuteOf[i] != minute) { minuteOf[i] = minute; minuteCalls[i] = 0; }
        minuteCalls[i]++;
        roll();
        calls++;
        return true;
    }

    private synchronized void countRetry() {
        roll();
        busyRetries++;
    }

    URI plainUri(String crs) {
        return URI.create(baseUrl + "/GetDepartureBoard/" + crs.toUpperCase(java.util.Locale.ROOT)
                + "?numRows=" + MORE_ROWS + "&timeWindow=" + timeWindow);
    }

    /** The furthest ahead LDBWS will start a board: "between -120 and 120 exclusive". */
    static final int FURTHEST_MIN = 119;

    /** A quiet board's later trains are hours away: looked up this often, not every cycle. */
    static final long LATER_EVERY_MS = 5 * 60_000L;

    /** Enough for the rest of a full board; and the time after which the board goes out without them. */
    private static final int MOST_ASKS = 3;
    private static final long ASK_WITHIN_MS = 7_000L;

    private final RailStops stops = new RailStops();

    /** The trains after the two hours: fetched at {@code atMs}, last tried at {@code triedMs}; no board when never fetched. */
    private record Later(long atMs, long triedMs, LdbwsBoard board) {}
    private final java.util.Map<String, Later> later = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Each busy station's run of failed full lists: when it began and how many.
     * While it is short the board is skipped, because the board the apps hold
     * is better than its first ten trains: published as the whole board, the
     * ten replace it and every app loses its later trains. Only a run of
     * [FULL_LIST_FAILS] failures over [FULL_LIST_FAILING_MS] publishes the ten,
     * so a list that keeps failing (one station's odd answer, an outage of that
     * call alone) never leaves its board dark. Once it was any second failure
     * within five minutes: two spike arrests 30 s apart at a busy moment
     * published ten trains, and each failure restarted the five minutes, so it
     * could stay that way (PR #94 review). A success ends the run.
     */
    private record FullListRun(long sinceMs, int fails) {}
    private final java.util.Map<String, FullListRun> fullListFailing = new java.util.concurrent.ConcurrentHashMap<>();
    static final int FULL_LIST_FAILS = 3;
    static final long FULL_LIST_FAILING_MS = 2 * 60_000L;

    /**
     * The station's board. LDBWS answers with ten trains and their stops, or with
     * up to 150 without, and looks two hours ahead. So:
     *
     * <ul>
     * <li><b>Busy</b> (St Pancras: ten trains are 18 minutes, measured
     *   2026-12-15): the plain board too, merged, and every later train's stops
     *   from {@link RailStops}, which asks only about trains it has not seen.
     * <li><b>Quiet</b> (fewer than ten trains in two hours: a small station, or
     *   any station at 1 am): the two hours after that, until there are ten, and
     *   how far ahead that makes it complete. An empty board at night said
     *   nothing about the first train of the day, or whether one was coming.
     * <li><b>Shared with TfL</b> (ten, some of them TfL's own: Abbey Wood, Ealing
     *   Broadway): the plain board and the stops too, as busy. The board shows
     *   National Rail trains only ({@link TflRunTrains}), so its ten were as few
     *   as five. The plain board is {@link #MORE_ROWS} trains, TfL's among them:
     *   two hours at a station like Abbey Wood, less at a big one at the peak
     *   (Clapham Junction, Stratford), as for every busy board (backend PR #219
     *   review).
     * <li>A quiet board shared with TfL counts only its own trains when it fills
     *   up from the two hours after, and takes none of TfL's from them
     *   ({@link #withLater}).
     * </ul>
     *
     * Busy and quiet are judged on every train LDBWS sends, TfL's included: they
     * say how much of the two hours the answer covers, which decides whether
     * more has to be asked for. Only the transform leaves TfL's out.
     *
     * A station whose ten trains cover an hour costs one call. An extra call
     * failing leaves the board as it was.
     */
    @Override
    public LdbwsBoard fetch(String crs) throws RailFetchException {
        return fetch(crs, System.currentTimeMillis());
    }

    LdbwsBoard fetch(String crs, long nowMs) throws RailFetchException {
        long startedNs = System.nanoTime();
        LdbwsBoard board = get(crs, uri(crs));
        long answeredNs = System.nanoTime();
        if (RailStops.services(board).size() < rows) return withLater(crs, board, nowMs);
        if (!isBusy(board, rows) && !TflRunTrains.any(board)) return board;
        // Only the stops of a board that gets the plain board (busy, or full and
        // shared with TfL) are kept: only such a board is filled from them and
        // pruned (RailStops.fill). Kept for every board, they grew without end
        // (code review, 2026-12-22).
        stops.learn(crs, board, nowMs);
        try {
            merge(board, get(crs, plainUri(crs)));
            fullListFailing.remove(crs);
        } catch (RailFetchException e) {
            stopIfWholeCycle(e);
            // Not the ten detailed trains alone: published as the whole board
            // they cut every app's later trains for a cycle, and only the push
            // says it is short (Syncer code review, 2026-12-25). Not fetched this
            // cycle instead; the poller logs it, and a busy moment puts it first
            // next cycle. Failing again soon after, the ten it has.
            FullListRun run = fullListFailing.merge(crs, new FullListRun(nowMs, 1),
                    (was, one) -> new FullListRun(was.sinceMs(), was.fails() + 1));
            if (run.fails() < FULL_LIST_FAILS || nowMs - run.sinceMs() < FULL_LIST_FAILING_MS) {
                throw new RailFetchException(e.kind(), "its full list was not fetched: " + e.getMessage());
            }
            log.warn("🚆 [NR] {}: full list failing for {} min ({} tries), its first {} trains published",
                    crs, (nowMs - run.sinceMs()) / 60_000L, run.fails(), rows);
            // Said to be short, so the trains held after these are kept.
            board.setPartial(true);
            return board;
        }
        stops.fill(crs, board, nowMs);
        for (int i = 0; i < MOST_ASKS && (System.nanoTime() - startedNs) / 1_000_000L < ASK_WITHIN_MS; i++) {
            LdbwsBoard.Service next = stops.nextToAsk(crs, board, nowMs);
            if (next == null) break;
            try {
                stops.learn(crs, get(crs, uri(crs, stopsOffset(next, board, (System.nanoTime() - answeredNs) / 1_000_000L))), nowMs);
            } catch (RailFetchException e) {
                stopIfWholeCycle(e);
                break;
            }
            stops.asked(crs, next, nowMs);
            stops.fill(crs, board, nowMs);
        }
        return board;
    }

    /**
     * {@code board} with the trains after its two hours, until it has
     * {@link #rows}, and how far ahead it is then complete.
     */
    private LdbwsBoard withLater(String crs, LdbwsBoard board, long nowMs) throws RailFetchException {
        if (Boolean.FALSE.equals(board.getAreServicesAvailable())) return board;
        board.setCoversUntil(ahead(board, timeWindow));
        later.values().removeIf(l -> nowMs - Math.max(l.atMs(), l.triedMs()) > 6 * LATER_EVERY_MS);
        // Where the later board starts: right after this one ends. LDBWS starts a
        // board at most 119 minutes ahead; with a window under that, a fixed 119
        // left the minutes between unasked while coversUntil claimed them (PR #94 review).
        int laterFrom = Math.min(FURTHEST_MIN, timeWindow);
        Later held = later.get(crs);
        if (held == null || nowMs - held.triedMs() >= LATER_EVERY_MS) {
            try {
                held = new Later(nowMs, nowMs, get(crs, uri(crs, laterFrom)));
            } catch (RailFetchException e) {
                // Tried: the next try waits as long as after an answer, not one
                // cycle (code review, 2026-12-22). What was held is kept.
                held = held == null ? new Later(0, nowMs, null) : new Later(held.atMs(), nowMs, held.board());
                later.put(crs, held);
                stopIfWholeCycle(e);
            }
            later.put(crs, held);
        }
        // Never fetched, or only long ago: the trains after are not known.
        if (held.board() == null || nowMs - held.atMs() > 6 * LATER_EVERY_MS) return board;
        java.util.List<LdbwsBoard.Service> trains = after(held.board().getTrainServices(), board),
                buses = after(held.board().getBusServices(), board),
                ferries = after(held.board().getFerryServices(), board);
        // TfL's own trains are left off the board (TflRunTrains): they neither
        // take its room nor count in it. Counted, 6 Elizabeth line and 2 GWR
        // trains late in the evening left room for 2, and Elizabeth line trains
        // took it (backend PR #219 review). The backend's addLater, the same.
        int room = rows - own(board);
        // Cut short, here or by LDBWS: what follows the last train is not known.
        boolean all = trains.size() + buses.size() + ferries.size() <= room && RailStops.services(held.board()).size() < rows;
        board.setTrainServices(append(board.getTrainServices(), trains.stream().limit(Math.max(0, room)).toList()));
        room = rows - own(board);
        board.setBusServices(append(board.getBusServices(), buses.stream().limit(Math.max(0, room)).toList()));
        room = rows - own(board);
        board.setFerryServices(append(board.getFerryServices(), ferries.stream().limit(Math.max(0, room)).toList()));
        board.setCoversUntil(all ? ahead(held.board(), laterFrom + timeWindow) : null);
        return board;
    }

    /**
     * A failed extra call leaves the board as it was, unless it says the whole
     * cycle should stop (too many calls, or the key refused): that reaches the
     * poller, which waits, instead of being dropped here while every other
     * station keeps asking (code review, 2026-12-22).
     */
    private static void stopIfWholeCycle(RailFetchException e) throws RailFetchException {
        if (e.kind() == RailFetchException.Kind.RATE_LIMITED || e.kind() == RailFetchException.Kind.AUTH) throw e;
    }

    /**
     * Those of {@code held} due after the two hours {@code board} covers, and not
     * on it already. Inside them the board itself is the witness: a train it no
     * longer lists has been withdrawn.
     *
     * <p>Trains already on the board are left out here, before any are counted
     * or cut to the room left, as the backend's twin does ({@code addLater}):
     * left to the append, a train counted twice took the place of the one after
     * it and made the board look cut short (PR #94 review).
     */
    private java.util.List<LdbwsBoard.Service> after(java.util.List<LdbwsBoard.Service> held, LdbwsBoard board) {
        if (held == null) return java.util.List.of();
        java.util.Set<String> here = new java.util.HashSet<>();
        for (LdbwsBoard.Service s : RailStops.services(board)) if (s.getServiceId() != null) here.add(s.getServiceId());
        return held.stream()
                .filter(s -> s.getServiceId() == null || !here.contains(s.getServiceId()))
                .filter(s -> minutesAhead(s, board) >= timeWindow)
                .filter(s -> !TflRunTrains.is(s))
                .toList();
    }

    /** Trains, buses and ferries on {@code board} that it shows: not TfL's own ({@link TflRunTrains}). */
    private static int own(LdbwsBoard board) {
        return (int) RailStops.services(board).stream().filter(s -> !TflRunTrains.is(s)).count();
    }

    /** The minute {@code minutes} after {@code board} was made. */
    private static java.time.Instant ahead(LdbwsBoard board, int minutes) {
        java.time.Instant made = com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.boardTime(board);
        return made == null ? null : made.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusSeconds(minutes * 60L);
    }

    /**
     * Where to start a lookup for {@code s}'s stops, in minutes from now, so its
     * ten rows begin at the train's own minute.
     *
     * <p>LDBWS starts a board at offset N one minute before the minute N minutes
     * from its now, and late trains still due come in on top whatever the offset
     * (measured on seven busy boards, 2026-12-22). From the board's minute, each
     * lookup began a minute early and spent rows on trains already known; this
     * way fewer trains wait a cycle for their stops, at no extra calls.
     *
     * <p>Its now is the board's own time plus {@code sinceMs} since it came, with
     * ten seconds for the request to arrive: never our clock, and never later than
     * LDBWS's own. Later would start after the train, and {@link RailStops#asked}
     * would then never ask about it again. Backend twin: railBoardService.ts
     * {@code stopsOffset}.
     */
    static int stopsOffset(LdbwsBoard.Service s, LdbwsBoard board, long sinceMs) {
        java.time.Instant made = com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.boardTime(board);
        Long due = made == null ? null : com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.clockToEpoch(s.getStd(), made);
        if (made == null || due == null) return 0;
        // Real minutes, not the wall clock's: on the night the clocks change
        // they differ by an hour (Syncer code review, 2026-12-25), as the twin.
        long nowMin = Math.floorDiv(made.toEpochMilli() + Math.max(0, sinceMs) + 10_000L, 60_000L);
        long gap = Math.floorDiv(due, 60_000L) - nowMin;
        if (gap < 0) return 0;
        return (int) Math.min(FURTHEST_MIN, gap + 1);
    }

    /**
     * How many minutes after {@code board} was made a train is due; negative
     * when its time has passed. Real minutes, so a train after the clocks go
     * back is as far ahead as it is (backend twin: nationalRailTransform.ts
     * {@code minutesAhead}).
     */
    static int minutesAhead(LdbwsBoard.Service s, LdbwsBoard board) {
        java.time.Instant made = com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.boardTime(board);
        Long due = made == null ? null : com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.clockToEpoch(s.getStd(), made);
        if (made == null || due == null) return 0;
        return (int) Math.ceil((due - made.toEpochMilli()) / 60_000.0);
    }

    /** Full (as many rows as asked) and spanning under [BUSY_SPAN_MIN] minutes. Package-private for the tests. */
    static boolean isBusy(LdbwsBoard b, int rows) {
        // Full counts buses too, as the quiet test in fetch() does: York with
        // nine trains and a replacement bus was neither quiet nor busy and
        // stayed at ten rows, under an hour of trains (2026-12-21).
        if (RailStops.services(b).size() < rows) return false;
        java.util.List<LdbwsBoard.Service> t = b.getTrainServices();
        if (t == null || t.isEmpty()) return false;
        // How far ahead the last train is, from when the board was made. From
        // the first train instead, a late one still on the board (York's 21:38
        // at 22:01) made ten trains in 38 minutes look like more than an hour.
        if (com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.boardTime(b) != null
                && clockMin(t.get(t.size() - 1).getStd()) != null) {
            return minutesAhead(t.get(t.size() - 1), b) < BUSY_SPAN_MIN;
        }
        Integer first = clockMin(t.get(0).getStd()), last = clockMin(t.get(t.size() - 1).getStd());
        if (first == null || last == null) return false;
        return Math.floorMod(last - first, 1440) < BUSY_SPAN_MIN;
    }

    private static Integer clockMin(String hhmm) {
        if (hhmm == null || !hhmm.matches("\\d{1,2}:\\d{2}")) return null;
        String[] p = hhmm.split(":");
        return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
    }

    /** The detailed rows, then every plain row not already there (by service id): trains, buses and ferries alike. */
    static LdbwsBoard merge(LdbwsBoard detailed, LdbwsBoard plain) {
        detailed.setTrainServices(append(detailed.getTrainServices(), plain.getTrainServices()));
        detailed.setBusServices(append(detailed.getBusServices(), plain.getBusServices()));
        detailed.setFerryServices(append(detailed.getFerryServices(), plain.getFerryServices()));
        return detailed;
    }

    private static java.util.List<LdbwsBoard.Service> append(java.util.List<LdbwsBoard.Service> a, java.util.List<LdbwsBoard.Service> b) {
        java.util.List<LdbwsBoard.Service> out = new java.util.ArrayList<>(a == null ? java.util.List.of() : a);
        if (b == null) return out;
        java.util.Set<String> seen = new java.util.HashSet<>();
        out.forEach(s -> { if (s.getServiceId() != null) seen.add(s.getServiceId()); });
        for (LdbwsBoard.Service s : b) if (s.getServiceId() == null || seen.add(s.getServiceId())) out.add(s);
        return out;
    }

    /** One status and body from LDBWS. */
    record Answer(int status, String body) {}

    /**
     * The wait before asking again after a spike arrest: two seconds, and up to
     * one more. The refusals come at the top of an even minute (staging,
     * 2026-12-23), when other consumers' timers fire together; a retry inside
     * that moment would be refused too.
     */
    static final long BUSY_RETRY_MS = 2_000L;

    /** One call. Package-private for the tests, which answer it themselves. */
    LdbwsBoard get(String crs, URI uri) throws RailFetchException {
        if (!ready()) {
            throw new RailFetchException(RailFetchException.Kind.AUTH,
                    keyMalformed ? "the LDBWS key has characters a header cannot carry" : "no LDBWS key configured");
        }
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(6))
                    .header("x-apikey", apiKey)
                    .header("Accept", "application/json")
                    .GET().build();
        } catch (IllegalArgumentException e) {
            // Its message can carry the header value, the key: never passed on.
            throw new RailFetchException(RailFetchException.Kind.AUTH, crs + ": the request could not be built");
        }
        RailFetchException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                boolean busyRetry = last != null && last.kind() == RailFetchException.Kind.BUSY;
                if (busyRetry) {
                    pause(BUSY_RETRY_MS + java.util.concurrent.ThreadLocalRandom.current().nextLong(BUSY_RETRY_MS / 2 + 1));
                }
                // Every call sent counts, the second try too: the quota does.
                if (!take(System.currentTimeMillis())) {
                    throw new RailFetchException(RailFetchException.Kind.RATE_LIMITED,
                            crs + ": this hour's " + callsPerHour + " calls are spent (nationalrail.live.calls-per-hour)");
                }
                // Counted only once it is really sent: a retry cut off by the
                // cycle's deadline, or refused by the hourly ceiling, is not (PR #94 review).
                if (busyRetry) countRetry();
                Answer res = send(req);
                return parse(crs, res.status(), res.body());
            } catch (RailFetchException e) {
                if (e.kind() != RailFetchException.Kind.UNAVAILABLE && e.kind() != RailFetchException.Kind.BUSY) throw e;
                last = e;
            } catch (IOException e) {
                last = new RailFetchException(RailFetchException.Kind.UNAVAILABLE, crs + ": " + e.getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RailFetchException(RailFetchException.Kind.UNAVAILABLE, crs + ": interrupted");
            }
        }
        throw last;
    }

    /** The HTTP call itself. Package-private for the tests, which answer it themselves. */
    Answer send(HttpRequest req) throws IOException, InterruptedException {
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        return new Answer(res.statusCode(), res.body());
    }

    /** The wait before a second try. Package-private for the tests, which do not wait. */
    void pause(long ms) throws InterruptedException { Thread.sleep(ms); }

    /**
     * The gateway's reason for a refusal ({@code fault.detail.errorcode}, as
     * {@code policies.ratelimit.SpikeArrestViolation}), or "" when the body
     * does not say. Only letters, digits, dots and dashes, and short: it goes
     * into the log.
     */
    String faultCode(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            com.fasterxml.jackson.databind.JsonNode code = mapper.readTree(body).path("fault").path("detail").path("errorcode");
            String text = code.isTextual() ? code.asText() : "";
            text = text.replaceAll("[^A-Za-z0-9._-]", "");
            return text.length() > 80 ? text.substring(0, 80) : text;
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    /** Status → board or a typed failure. Package-private for the tests. */
    LdbwsBoard parse(String crs, int status, String body) throws RailFetchException {
        if (status == 401 || status == 403) throw new RailFetchException(RailFetchException.Kind.AUTH, crs + ": HTTP " + status);
        if (status == 429) {
            // The gateway's spike arrest refuses everyone at a busy moment; any
            // other 429 (a quota, or no reason given) still pauses the poller.
            String code = faultCode(body);
            if (code.contains("SpikeArrest")) throw new RailFetchException(RailFetchException.Kind.BUSY, crs + ": HTTP 429 " + code);
            throw new RailFetchException(RailFetchException.Kind.RATE_LIMITED, crs + ": HTTP 429" + (code.isEmpty() ? "" : " " + code));
        }
        if (status >= 500) throw new RailFetchException(RailFetchException.Kind.UNAVAILABLE, crs + ": HTTP " + status);
        if (status < 200 || status >= 300) throw new RailFetchException(RailFetchException.Kind.BAD_RESPONSE, crs + ": HTTP " + status);
        try {
            LdbwsBoard board = mapper.readValue(body, LdbwsBoard.class);
            // A time the transform cannot read places no train at all: an empty
            // board, published as "no trains" (backend code review, 2026-12-22).
            if (board == null || board.getGeneratedAt() == null
                    || com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform.boardTime(board) == null) {
                throw new RailFetchException(RailFetchException.Kind.BAD_RESPONSE, crs + ": no readable generatedAt");
            }
            return board;
        } catch (IOException e) {
            throw new RailFetchException(RailFetchException.Kind.BAD_RESPONSE, crs + ": unparseable body");
        }
    }
}
