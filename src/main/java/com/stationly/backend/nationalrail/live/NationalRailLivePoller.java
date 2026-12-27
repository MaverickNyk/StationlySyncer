package com.stationly.backend.nationalrail.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;
import com.stationly.backend.nationalrail.ldbws.NationalRailBoardTransform;
import com.stationly.backend.nationalrail.ldbws.RailStationPayload;
import com.stationly.backend.service.LocalDatabaseService;
import com.stationly.backend.service.TflPollingService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * National Rail live boards (backend docs/national-rail/PROJECT_PLAN.md Phase 3).
 *
 * <p>Every cycle: the subscribed {@code 9100…} stations (the same
 * {@code metadata/subscribed_stations} set TfL polling uses; nobody watching
 * means no calls), at most {@code max-per-cycle} of them, rotating → one board
 * each from the configured {@link RailBoardSource} → the shared transform →
 * change detection → FCM (trimmed under 4 KB for Android) and the live stream
 * (full payload, which also fills the backend's PredictionCache).
 *
 * <p>Off unless {@code nationalrail.live.enabled=true}, and stopped while the
 * backend's master switch {@code nationalRail.enabled} is off ({@link RailSwitch}).
 * Separate from the July Push Port module, which stays behind
 * {@code nationalrail.enabled}.
 */
@Slf4j
@Component
public class NationalRailLivePoller {

    /**
     * An unchanged board goes to phones (FCM) again once this long has passed
     * since it last did, so a closed app's board and widgets learn it is still
     * current. Rarely, by the owner's wish (2026-12-26: "it's fine to send it
     * after a few iterations"): a changed board goes at once, and every check
     * still goes to the backend's live stream. Was 90 s for every board.
     */
    static final long PHONE_HEARTBEAT_MS = 15 * 60_000L;
    private static final long AUTH_LOG_EVERY_MS = 10 * 60_000L;
    /** A refused key waits this long before it is tried again: a fix needs a person, not a retry. */
    static final long AUTH_PAUSE_MS = 10 * 60_000L;
    /**
     * How long a cycle waits for its boards, from when they are asked for. Above
     * the source's own worst case for one busy board (the detailed and full
     * lists, each up to two 6-second attempts with a 2 to 3 s wait between, then
     * stop lookups only while under 7 s from the start: about 30 s), so a slow
     * answer is used, not thrown away. The cycle as a whole is the pool's
     * waves: [POOL_THREADS] boards at a time, at most `max-per-cycle` (20) of
     * them, so five waves of about 5 s each on a healthy day; boards
     * still out at the end are cut, their fetches stopped, and fetched next
     * cycle. Each board once had 15 s of its own, less than the source may
     * take, and a fetch that ran over kept a pool thread and kept calling
     * (Syncer code review, 2026-12-22).
     */
    static final long CYCLE_WAIT_MS = 45_000L;

    private final boolean enabled;
    private final int budget;
    private final long backoffMs;
    private final RailCrsIndex index;
    private final RailBoardSource source;
    private final Supplier<Set<String>> subscribed;
    private final RailPublisher publisher;
    private final ObjectMapper mapper;
    private final java.util.function.BooleanSupplier switchedOn;
    private boolean pausedBySwitch = false;
    private final RailCheckSchedule schedule;
    private final long phoneHeartbeatMs;

    private final RailPollPlan plan = new RailPollPlan();
    private final Map<String, String> fingerprints = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSentAt = new ConcurrentHashMap<>();
    /**
     * Boards fetched side by side. Kept small: the gateway's spike arrest counts
     * bursts across all its consumers. With `max-per-cycle` at 20, a cycle is
     * five waves; it was 40, ten waves of a busy station's up to five calls,
     * which could pass [CYCLE_WAIT_MS] on a healthy day and cut the last wave
     * (PR #94 review). Boards cut go first next cycle.
     */
    static final int POOL_THREADS = 4;
    private final ExecutorService pool = Executors.newFixedThreadPool(POOL_THREADS, r -> {
        Thread t = new Thread(r, "nr-live");
        t.setDaemon(true);
        return t;
    });
    /**
     * Where a cycle runs. Spring's scheduler has ONE thread, shared with TfL's
     * arrival and status polls, and a cycle waits on up to [budget] boards:
     * run there, it held TfL's boards back (code review, 2026-12-22).
     */
    private final ExecutorService cycleThread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "nr-live-cycle");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.atomic.AtomicBoolean cycling = new java.util.concurrent.atomic.AtomicBoolean(false);
    private long cycle = 0;
    private long pausedUntilMs = 0;
    private String pausedFor = "";
    private long lastAuthLogMs = 0;
    private long cycleWaitMs = CYCLE_WAIT_MS;

    /** A shorter cycle wait, for the tests. */
    void waitAtMost(long ms) { this.cycleWaitMs = Math.max(0, ms); }

    @org.springframework.beans.factory.annotation.Autowired
    public NationalRailLivePoller(
            @Value("${nationalrail.live.enabled:false}") boolean enabled,
            @Value("${nationalrail.live.source:ldbws}") String sourceName,
            @Value("${nationalrail.live.max-per-cycle:20}") int budget,
            @Value("${nationalrail.live.backoff-ms:60000}") long backoffMs,
            @Value("${nationalrail.live.check-min-ms:120000}") long checkMinMs,
            @Value("${nationalrail.live.check-max-ms:600000}") long checkMaxMs,
            @Value("${nationalrail.live.check-quiet-max-ms:1800000}") long checkQuietMaxMs,
            @Value("${nationalrail.live.check-growth:1.5}") double checkGrowth,
            @Value("${nationalrail.live.phone-heartbeat-ms:900000}") long phoneHeartbeatMs,
            RailCrsIndex index,
            LdbwsRestSource ldbws,
            FixtureRailSource fixture,
            TflPollingService tflPollingService,
            LocalDatabaseService localDatabaseService,
            RailFanOut publisher,
            ObjectMapper mapper,
            RailSwitch railSwitch) {
        this(enabled, pick(sourceName, ldbws, fixture), budget, backoffMs, index,
                () -> {
                    // The same set TfL polling uses; null under strategy "all", where
                    // the durable copy stands in (rail is never polled "all").
                    Set<String> live = tflPollingService.getActiveSubscribedStations();
                    return live != null ? live : localDatabaseService.getSubscribedStationIds();
                },
                publisher, mapper, railSwitch::allowed,
                new RailCheckSchedule(checkMinMs, checkMaxMs, checkQuietMaxMs, checkGrowth), phoneHeartbeatMs);
    }

    private static RailBoardSource pick(String name, RailBoardSource ldbws, RailBoardSource fixture) {
        return "fixture".equalsIgnoreCase(name == null ? "" : name.trim()) ? fixture : ldbws;
    }

    /** Any source: the tests' stubs. Never switched off; every station every cycle. */
    NationalRailLivePoller(boolean enabled, RailBoardSource source, int budget, long backoffMs, RailCrsIndex index,
                           Supplier<Set<String>> subscribed, RailPublisher publisher, ObjectMapper mapper) {
        this(enabled, source, budget, backoffMs, index, subscribed, publisher, mapper, () -> true);
    }

    /** Any source and switch: the tests' stubs. Every station every cycle. */
    NationalRailLivePoller(boolean enabled, RailBoardSource source, int budget, long backoffMs, RailCrsIndex index,
                           Supplier<Set<String>> subscribed, RailPublisher publisher, ObjectMapper mapper,
                           java.util.function.BooleanSupplier switchedOn) {
        this(enabled, source, budget, backoffMs, index, subscribed, publisher, mapper, switchedOn,
                RailCheckSchedule.everyCycle(), PHONE_HEARTBEAT_MS);
    }

    /** Everything given: the bean, and the tests of the schedule. */
    NationalRailLivePoller(boolean enabled, RailBoardSource source, int budget, long backoffMs, RailCrsIndex index,
                           Supplier<Set<String>> subscribed, RailPublisher publisher, ObjectMapper mapper,
                           java.util.function.BooleanSupplier switchedOn, RailCheckSchedule schedule,
                           long phoneHeartbeatMs) {
        this.schedule = schedule;
        this.phoneHeartbeatMs = Math.max(0, phoneHeartbeatMs);
        this.switchedOn = switchedOn;
        this.enabled = enabled;
        this.source = source;
        this.budget = Math.max(1, budget);
        this.backoffMs = Math.max(0, backoffMs);
        this.index = index;
        this.subscribed = subscribed;
        this.publisher = publisher;
        this.mapper = mapper;
        if (enabled) {
            log.info("🚆 [NR] Live boards ON | source={} | budget={}/cycle | checks every {}s, up to {}s ({}s with no trains), x{} | phones resent after {}s | {} stations indexed",
                    source.name(), this.budget, schedule.minMs / 1000, schedule.maxMs / 1000, schedule.quietMaxMs / 1000,
                    schedule.growth, this.phoneHeartbeatMs / 1000, index.size());
            if (!source.ready()) {
                String why = source instanceof LdbwsRestSource l && l.keyMalformed()
                        ? "its key has characters a header cannot carry; check nationalrail.live.api-key"
                        : "no LDBWS key?";
                log.warn("🚆 [NR] Source {} is not ready ({}): no rail boards will be fetched", source.name(), why);
            }
        } else {
            log.info("🚆 [NR] Live boards OFF (nationalrail.live.enabled=false)");
        }
    }

    @PreDestroy
    void shutdown() {
        cycleThread.shutdownNow();
        pool.shutdownNow();
    }

    @Scheduled(fixedDelayString = "${nationalrail.live.interval-ms:30000}",
            initialDelayString = "${nationalrail.live.initial-delay-ms:20000}")
    public void poll() {
        if (!enabled) return;
        // Handed over and back at once (cycleThread). One cycle at a time: a
        // tick that finds the last one still running is skipped.
        if (!cycling.compareAndSet(false, true)) return;
        try {
            cycleThread.execute(() -> {
                try {
                    runCycle(subscribed.get(), System.currentTimeMillis());
                } catch (Exception e) {
                    log.error("🚆 [NR] Cycle failed: {}", e.getMessage());
                } finally {
                    cycling.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            cycling.set(false);
        }
    }

    /** One cycle. Returns how many boards went to phones (FCM). Package-private for the tests. */
    int runCycle(Set<String> subscribed, long nowMs) {
        // The master switch (RailSwitch): off, not one call. Back on, every
        // board goes out at once, not at the next heartbeat: the backend
        // dropped what it had and the apps show rail as paused until then.
        if (!switchedOn.getAsBoolean()) { pausedBySwitch = true; return 0; }
        if (pausedBySwitch) {
            pausedBySwitch = false;
            fingerprints.clear();
            lastSentAt.clear();
            schedule.clear();
        }
        cycle++;
        if (nowMs < pausedUntilMs) {
            log.info("🚆 [NR] Backing off for {}s more ({})", (pausedUntilMs - nowMs) / 1000, pausedFor);
            return 0;
        }
        if (!source.ready()) return 0;
        Set<String> watched = subscribed == null ? Set.of() : subscribed;
        schedule.retain(watched);
        fingerprints.keySet().retainAll(watched);
        lastSentAt.keySet().retainAll(watched);
        // Only stations whose next check has come (RailCheckSchedule).
        List<String> dueNow = new ArrayList<>();
        for (String id : watched) if (id != null && schedule.due(id, nowMs)) dueNow.add(id);
        List<String> ids = plan.next(dueNow, index, budget);
        if (ids.isEmpty()) return 0;
        // The subscribed list is TfL's too: the log counts rail stations only.
        int railWatched = 0;
        for (String id : watched) if (id != null && id.startsWith("9100") && index.crsFor(id) != null) railWatched++;

        long startNs = System.nanoTime();
        Map<String, Future<LdbwsBoard>> pending = new LinkedHashMap<>();
        for (String id : ids) {
            String crs = index.crsFor(id);
            pending.put(id, pool.submit(() -> source.fetch(crs)));
        }

        long deadlineNs = System.nanoTime() + cycleWaitMs * 1_000_000L;

        Map<String, Object> fcm = new HashMap<>();
        Map<String, Object> stream = new HashMap<>();
        int failed = 0;
        int cut = 0;
        int checked = 0;
        List<String> late = new ArrayList<>();
        List<String> authFailures = new ArrayList<>();
        for (Map.Entry<String, Future<LdbwsBoard>> e : pending.entrySet()) {
            String id = e.getKey();
            LdbwsBoard board;
            try {
                // One deadline for the cycle: a board already back is taken
                // even after it (a zero wait on a finished fetch returns it).
                board = e.getValue().get(Math.max(0L, deadlineNs - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException ex) {
                // Stop it: a fetch left running holds a pool thread and keeps
                // calling National Rail for a board nobody will use.
                e.getValue().cancel(true);
                failed++;
                cut++;
                late.add(id);
                continue;
            } catch (java.util.concurrent.CancellationException ex) {
                // Stopped after a 429 (below): never asked for, so first in line next time.
                failed++;
                late.add(id);
                continue;
            } catch (java.util.concurrent.ExecutionException ex) {
                failed++;
                if (ex.getCause() instanceof RailFetchException rf) {
                    // The pause runs from when the refusal was seen, not from the
                    // start of a cycle that may have waited 45 s for its boards
                    // (Syncer code review, 2026-12-22).
                    long seenAt = nowMs + (System.nanoTime() - startNs) / 1_000_000L;
                    if (rf.kind() == RailFetchException.Kind.RATE_LIMITED) {
                        // Every call still queued would be refused too, and each
                        // counts against the quota: stop them. Boards already back
                        // are still used.
                        pending.values().forEach(f -> { if (!f.isDone()) f.cancel(true); });
                        pause(seenAt + backoffMs, "rate limited");
                        // First in line after the pause, like the boards stopped with it (PR #94 review).
                        late.add(id);
                    }
                    if (rf.kind() == RailFetchException.Kind.AUTH) {
                        // The key itself was refused: every other call this
                        // cycle would be too, and the next cycle's, so stop here
                        // and wait (RailFetchException.Kind.AUTH).
                        authFailures.add(id);
                        pending.values().forEach(f -> f.cancel(true));
                        pause(seenAt + AUTH_PAUSE_MS, "key refused");
                        break;
                    }
                    if (rf.kind() == RailFetchException.Kind.BUSY) {
                        // The gateway's busy moment, asked twice: first in line
                        // next cycle, and no pause for the other boards.
                        late.add(id);
                        log.warn("🚆 [NR] {} not fetched: {} (asked twice; first next cycle)", id, rf.getMessage());
                        continue;
                    }
                    log.warn("🚆 [NR] {} not fetched: {}", id, rf.getMessage());
                    if (rf.kind() != RailFetchException.Kind.RATE_LIMITED) schedule.failed(id, nowMs);
                } else {
                    // The class only: a cause's message can carry a header value.
                    Throwable cause = ex.getCause();
                    log.warn("🚆 [NR] {} not fetched: {}", id, cause == null ? "unknown" : cause.getClass().getSimpleName());
                    schedule.failed(id, nowMs);
                }
                continue;
            } catch (Exception ex) {
                failed++;
                log.warn("🚆 [NR] {} not fetched: {}", id, ex.getClass().getSimpleName());
                schedule.failed(id, nowMs);
                continue;
            }
            if (board == null) { schedule.failed(id, nowMs); continue; }
            // One board that cannot be built is skipped, not the cycle: thrown
            // here it left every board already fetched unpublished until the
            // heartbeat (Syncer code review, 2026-12-25).
            RailStationPayload payload;
            RailStationPayload trimmed;
            try {
                payload = NationalRailBoardTransform.transform(board, id, index::idFor);
                trimmed = RailFcmTrim.trim(payload, mapper);
            } catch (RuntimeException ex) {
                failed++;
                log.warn("🚆 [NR] {} not published: {}", id, ex.getClass().getSimpleName());
                schedule.failed(id, nowMs);
                continue;
            }
            boolean changed = changed(id, payload);
            schedule.checked(id, nowMs, changed, noTrains(payload));
            checked++;
            String topic = "Station_" + id;
            // Every check to the backend (internal, and it keeps open apps'
            // "ago" honest); to phones only a change, or now and then.
            stream.put(topic, payload);
            Long sent = lastSentAt.get(id);
            if (changed || sent == null || nowMs - sent >= phoneHeartbeatMs) {
                fcm.put(topic, trimmed);
                lastSentAt.put(id, nowMs);
            }
        }
        plan.late(late);
        if (cut > 0) {
            log.warn("🚆 [NR] {} board(s) not back within {}s: cut, fetched next cycle", cut, cycleWaitMs / 1000);
        }
        if (!authFailures.isEmpty() && nowMs - lastAuthLogMs > AUTH_LOG_EVERY_MS) {
            lastAuthLogMs = nowMs;
            log.error("🚆 [NR] LDBWS refused the key (401/403). No calls for {} minutes. Check nationalrail.live.api-key and the RDM subscription.", AUTH_PAUSE_MS / 60_000L);
        }

        if (!fcm.isEmpty() || !stream.isEmpty()) publisher.publish(fcm, stream);
        long busyRetries = source instanceof LdbwsRestSource l ? l.busyRetriesToday() : 0;
        log.info("🚆 [NR] Cycle #{} | {} due of {} | {} checked | {} to phones | {} failed | source={} | calls today={} | last hour={}{}",
                cycle, ids.size(), railWatched, checked, fcm.size(), failed, source.name(),
                source instanceof LdbwsRestSource l ? l.callsToday() : 0,
                source instanceof LdbwsRestSource l ? l.callsLastHour() : 0,
                busyRetries > 0 ? " | spike arrests asked again today=" + busyRetries : "");
        return fcm.size();
    }

    /** No calls until {@code untilMs}; the longer of two pauses wins. */
    private void pause(long untilMs, String why) {
        if (untilMs > pausedUntilMs) {
            pausedUntilMs = untilMs;
            pausedFor = why;
        }
    }

    /** Change detection on everything that does not move by itself each cycle ({@code lut}, how far ahead it looked). */
    private boolean changed(String id, RailStationPayload payload) {
        String lut = payload.getLut(), covers = payload.getCoversUntil();
        String print;
        try {
            payload.setLut(null);
            payload.setCoversUntil(null);
            print = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            print = String.valueOf(System.nanoTime());
        } finally {
            payload.setLut(lut);
            payload.setCoversUntil(covers);
        }
        boolean changed = !print.equals(fingerprints.get(id));
        if (changed) fingerprints.put(id, print);
        return changed;
    }

    /** No trains on any of the board's lists: it may wait longest (RailCheckSchedule.quietMaxMs). */
    static boolean noTrains(RailStationPayload payload) {
        if (payload.getLines() == null) return true;
        for (RailStationPayload.Line line : payload.getLines().values()) {
            if (line == null || line.getDirs() == null) continue;
            for (RailStationPayload.Dir dir : line.getDirs().values()) {
                if (dir != null && dir.getPreds() != null && !dir.getPreds().isEmpty()) return false;
            }
        }
        return true;
    }

    /** The current wait for a station, for the tests. */
    long waitOf(String id) { return schedule.waitOf(id); }
}
