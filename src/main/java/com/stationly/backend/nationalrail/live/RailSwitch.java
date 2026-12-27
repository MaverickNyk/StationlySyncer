package com.stationly.backend.nationalrail.live;

import com.google.cloud.firestore.DocumentSnapshot;
import com.stationly.backend.sync.FirestoreDatabaseSyncer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * The backend's National Rail master switch, {@code nationalRail.enabled}
 * (backend {@code railSwitch.ts}, docs/national-rail/OPERATIONS.md), as the
 * Syncer sees it.
 *
 * <p>The backend's flags live in one Firestore document,
 * {@code app_config/feature_flags}: {@code values["nationalRail.enabled"].server}.
 * {@link FirestoreDatabaseSyncer} follows it (one listener, one read per
 * change), so turning National Rail off in the admin stops the Syncer asking
 * National Rail within one cycle, with no deploy. That is what saves the quota;
 * the backend also drops any rail board that still arrives.
 *
 * <p>Two layers, like the backend's live and environment values:
 * {@code nationalrail.live.enabled} (env {@code NATIONALRAIL_LIVE_ENABLED},
 * default false) is the pinned one: off, nothing the flag says turns it on.
 * On, the live flag can stop it. Only an explicit {@code false} does: a
 * document or value that is missing leaves it to the pinned layer, so a
 * Syncer never stops because Firestore was slow to answer.
 *
 * <p>And the backend's own answer. With no stored value the backend falls back
 * to its env pin ({@code FLAG_NATIONAL_RAIL_ENABLED}) and then to OFF, which
 * this document cannot show: the Syncer kept asking National Rail and pushing
 * boards that the backend dropped (code review, 2026-12-22). The backend says
 * whether it takes rail boards in its reply to every batch of boards
 * ({@code rail} in {@code /internal/station-updates}), and its "no" stops the
 * Syncer until it says "yes". A "no" does not wear off with time: while rail
 * is off the Syncer sends no rail batches, so when TfL sends none either (at
 * night, or with only rail stations subscribed) no reply came to renew it, and
 * an old "no" read as "yes" turned rail back on every few minutes all night
 * (Syncer code review, 2026-12-22). Instead, while the answer is "no" or not
 * yet heard, the Syncer asks: an empty batch, once a minute at most
 * ({@link #askWith}), whose reply carries the same {@code rail}.
 *
 * <p>Never heard means off, as the backend's own flags fail closed
 * ({@code featureFlagService.ts}). It once meant on: at startup the first
 * cycle called National Rail and pushed boards before the backend could say
 * no, and with no reply ever (live stream off, a wrong ingest secret, the
 * backend down) it kept doing so for good (PR #94 review, P1). So the
 * publisher asks as soon as it starts ({@link #askNow}), the first cycle
 * (20 s later) normally has the answer, and without a live stream to the
 * backend there is no National Rail polling at all.
 */
@Slf4j
@Component
public class RailSwitch {

    static final String DOC = "app_config/feature_flags";
    static final String FLAG = "nationalRail.enabled";

    /** How often the Syncer asks the backend itself while its answer is "no" or not heard yet. */
    static final long ASK_EVERY_MS = 60_000L;

    /** How soon to ask again when the backend could not be reached, while its answer is not heard yet. */
    static final long ASK_AGAIN_MS = 10_000L;

    private final FirestoreDatabaseSyncer docs;
    private volatile Boolean lastAllowed;
    private volatile Boolean backendTakes;
    private volatile long backendSaidMs;
    private volatile Runnable asker;
    private volatile long askedMs = Long.MIN_VALUE / 2;

    @Autowired
    public RailSwitch(@Autowired(required = false) FirestoreDatabaseSyncer docs) {
        this.docs = docs;
    }

    /** The backend's reply to a batch of boards: whether it takes National Rail boards now. */
    public void backendSaid(boolean takes, long nowMs) {
        backendTakes = takes;
        backendSaidMs = nowMs;
    }

    /**
     * How to ask the backend directly: {@code LiveStreamPublisher} posts an
     * empty batch, and its reply comes back through {@link #backendSaid}. Set
     * only while the publisher runs; never called on the caller's thread for
     * long (the post is fire-and-forget).
     */
    public void askWith(Runnable asker) { this.asker = asker; }

    /** Asks the backend at once, when the publisher starts, so the first cycle normally has its answer. */
    public void askNow() { askNow(System.currentTimeMillis()); }

    void askNow(long nowMs) {
        Runnable ask = asker;
        if (ask == null) return;
        askedMs = nowMs;
        try { ask.run(); } catch (RuntimeException e) { log.debug("🚆 [NR] Could not ask the backend: {}", e.getMessage()); }
    }

    /**
     * A batch of boards did not reach the backend. While its answer is not
     * heard yet, the next ask comes {@link #ASK_AGAIN_MS} from now instead of a
     * minute: at start the backend may not be listening yet, and rail waited
     * over a minute for its first board (PR #94 re-review).
     */
    public void askFailed(long nowMs) {
        if (backendTakes == null) askedMs = Math.min(askedMs, nowMs - ASK_EVERY_MS + ASK_AGAIN_MS);
    }

    /** False while the live flag is explicitly off for the server, or the backend recently said it takes no rail boards. */
    public boolean allowed() { return allowed(System.currentTimeMillis()); }

    boolean allowed(long nowMs) {
        DocumentSnapshot snap = docs == null ? null : docs.getDocument(DOC);
        boolean byFlag = allowedBy(snap == null ? null : snap.getData());
        Boolean takes = backendTakes;
        boolean byBackend = backendAllows(takes);
        Runnable ask = asker;
        if (ask != null && shouldAsk(takes, backendSaidMs, askedMs, nowMs)) {
            askedMs = nowMs;
            try { ask.run(); } catch (RuntimeException e) { log.debug("🚆 [NR] Could not ask the backend: {}", e.getMessage()); }
        }
        boolean allowed = byFlag && byBackend;
        Boolean before = lastAllowed;
        if (before == null || before != allowed) {
            lastAllowed = allowed;
            if (!allowed) log.info("🚆 [NR] Switched OFF by {}: no calls to National Rail until it is back on",
                    !byFlag ? FLAG + " in " + DOC
                            : takes == null ? "the backend (no answer yet)" : "the backend (it takes no rail boards)");
            else if (before != null) log.info("🚆 [NR] Switched back ON: boards resume this cycle");
        }
        return allowed;
    }

    /** The backend's last answer stands until it gives another; never heard is off. Package-private for the tests. */
    static boolean backendAllows(Boolean takes) {
        return Boolean.TRUE.equals(takes);
    }

    /**
     * Whether to ask the backend now: its answer is "no" or not heard, it is
     * over a minute old, and the last ask was over a minute ago. A "yes" needs
     * no asking: rail batches go out and their replies keep it current.
     * Package-private for the tests.
     */
    static boolean shouldAsk(Boolean takes, long saidMs, long askedMs, long nowMs) {
        if (Boolean.TRUE.equals(takes)) return false;
        return (takes == null || nowMs - saidMs >= ASK_EVERY_MS) && nowMs - askedMs >= ASK_EVERY_MS;
    }

    /** The rule, on the document's data. Package-private for the tests. */
    static boolean allowedBy(Map<String, Object> data) {
        return !Boolean.FALSE.equals(liveServerValue(data));
    }

    /** {@code values["nationalRail.enabled"].server}, or null when it is not a stored boolean. */
    static Boolean liveServerValue(Map<String, Object> data) {
        if (data == null) return null;
        if (!(data.get("values") instanceof Map<?, ?> values)) return null;
        if (!(values.get(FLAG) instanceof Map<?, ?> flag)) return null;
        return flag.get("server") instanceof Boolean on ? on : null;
    }
}
