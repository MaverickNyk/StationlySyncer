package com.stationly.backend.nationalrail.live;

/** A board fetch that failed, with what the poller should do about it. */
public class RailFetchException extends Exception {

    public enum Kind {
        /** 401/403: the key is wrong or lacks the product. Stop the cycle; retrying cannot help. */
        AUTH,
        /** 429: over quota, or a refusal that does not say why. Back off before the next cycle. */
        RATE_LIMITED,
        /**
         * 429 "Spike arrest violation": the gateway's per-second limit, which RDM
         * support says refuses every consumer at once when the gateway is busy
         * (openraildata-talk, January 2026). Our own rate is far below it. Asked
         * again once after a moment (LdbwsRestSource.get); still refused, this
         * station is skipped and goes first next cycle, a busy board's second
         * call too (its first ten trains alone are not its board). The extra
         * calls for later trains' stops just stop. No pause: one busy moment
         * at the top of a minute paused every board for a minute at the morning
         * peak (staging, 2026-12-23: 13 times between 08:26 and 09:00).
         */
        BUSY,
        /** Timeout, I/O or 5xx: skip this station this cycle. */
        UNAVAILABLE,
        /** 2xx that did not parse, or a 4xx for this station. */
        BAD_RESPONSE,
    }

    private final Kind kind;

    public RailFetchException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() { return kind; }
}
