package com.stationly.backend.nationalrail.live;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When each watched rail station is next checked (owner, 2026-12-26: "start
 * with every 2 minutes and keep increasing; trains are not like TfL").
 *
 * <p>A station starts at {@code minMs}. Each check that finds its board
 * unchanged multiplies the wait by {@code growth}, up to {@code maxMs}, or
 * {@code quietMaxMs} while the board has no trains at all (overnight, a
 * Sunday-only halt). Any change puts it back to {@code minMs}. A busy board
 * changes at most checks, so it stays near {@code minMs}; a quiet one backs off.
 *
 * <p>National Rail allows 5,000 calls an hour for everything we do, and each
 * station costs one or two calls a check: at a fixed 30 s, 23 watched stations
 * used it all (backend docs/national-rail/OPERATIONS.md, "Quota").
 *
 * <p>A station never seen, or seen again after the master switch, is due at
 * once. A fetch that failed is tried again after {@code minMs} with its wait
 * kept; a board cut or refused at the gateway stays due, so it goes first next
 * cycle ({@link RailPollPlan#late}). Thread safe; one poller owns one schedule.
 */
public final class RailCheckSchedule {

    final long minMs;
    final long maxMs;
    final long quietMaxMs;
    final double growth;

    /** Per station: when it is next due and the wait that got it there. */
    private final Map<String, long[]> state = new ConcurrentHashMap<>();

    public RailCheckSchedule(long minMs, long maxMs, long quietMaxMs, double growth) {
        this.minMs = Math.max(0, minMs);
        this.maxMs = Math.max(this.minMs, maxMs);
        this.quietMaxMs = Math.max(this.maxMs, quietMaxMs);
        this.growth = growth < 1 ? 1 : growth;
    }

    /** Every station every cycle: the tests that are about something else. */
    static RailCheckSchedule everyCycle() { return new RailCheckSchedule(0, 0, 0, 1); }

    public boolean due(String id, long nowMs) {
        long[] s = state.get(id);
        return s == null || nowMs >= s[0];
    }

    /** A board was fetched and built: back to the minimum if it changed, else wait longer. */
    public void checked(String id, long nowMs, boolean changed, boolean noTrains) {
        long[] s = state.get(id);
        long wait;
        if (s == null || changed) {
            wait = minMs;
        } else {
            long cap = noTrains ? quietMaxMs : maxMs;
            wait = Math.min(cap, Math.max(minMs, (long) Math.ceil(s[1] * growth)));
        }
        state.put(id, new long[]{nowMs + wait, wait});
    }

    /** A fetch that failed outright: again after the minimum, its wait kept for when it works. */
    public void failed(String id, long nowMs) {
        long[] s = state.get(id);
        state.put(id, new long[]{nowMs + minMs, s == null ? minMs : s[1]});
    }

    /** The current wait for a station, or the minimum if it has none yet. For logs and tests. */
    public long waitOf(String id) {
        long[] s = state.get(id);
        return s == null ? minMs : s[1];
    }

    /** Forget stations nobody watches any more. */
    public void retain(Collection<String> ids) {
        state.keySet().retainAll(ids);
    }

    /** Everything due at once (the master switch came back on). */
    public void clear() {
        state.clear();
    }
}
