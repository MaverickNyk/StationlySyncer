package com.stationly.backend.nationalrail.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stationly.backend.nationalrail.ldbws.RailPredictionItem;
import com.stationly.backend.nationalrail.ldbws.RailStationPayload;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android receives a station's WHOLE payload in FCM data, which is capped at
 * 4 KB ({@code FcmService.publishAll} does no size check, so an oversized send
 * just fails). A rail departure is about 370 bytes (Phase 2 finding), so a full
 * board can pass the cap.
 *
 * <p>Trims a COPY, never the payload the live stream and backend cache get:
 * first the latest trains (the board is in scheduled order, so the next trains
 * stay), then the station messages down to one short one. The board on Android
 * is a few trains shorter; the app's own REST refresh fills it back in.
 */
public final class RailFcmTrim {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RailFcmTrim.class);

    /** Under 4096 with room for the {@code payload} key and FCM's own envelope. */
    public static final int MAX_BYTES = 3800;
    static final int MESSAGE_CHARS = 200;

    private RailFcmTrim() {}

    public static RailStationPayload trim(RailStationPayload full, ObjectMapper mapper) {
        return trim(full, mapper, MAX_BYTES);
    }

    static RailStationPayload trim(RailStationPayload full, ObjectMapper mapper, int maxBytes) {
        if (size(full, mapper) <= maxBytes) return full;
        // Stops go first: they are the train sheet's detail, and the app keeps
        // the ones it already has (and the live stream and REST carry them).
        // Without this a busy terminus loses trains to save stop lists. Not
        // those of a train they are all there is to place by ([placedByStopsAlone]).
        List<RailPredictionItem> preds = new ArrayList<>(preds(full).stream().map(RailFcmTrim::withoutStops).toList());
        List<RailStationPayload.Message> messages = full.getMessages() == null ? null : new ArrayList<>(full.getMessages());
        RailStationPayload out = copy(full, preds, messages);
        // Messages first, but only down to ONE short one: a disruption notice
        // matters more than the tenth train.
        // Not an empty list: get(0) would throw and the station would go unpublished (PR #94 review).
        if (messages != null && !messages.isEmpty() && size(out, mapper) > maxBytes) {
            RailStationPayload.Message first = messages.get(0);
            String text = first.getText();
            if (text.length() > MESSAGE_CHARS) text = text.substring(0, MESSAGE_CHARS - 1).trim() + "…";
            out = copy(full, preds, List.of(new RailStationPayload.Message(text)));
        }
        while (preds.size() > 1 && size(out, mapper) > maxBytes) {
            preds.remove(preds.size() - 1);
            out = copy(full, preds, out.getMessages());
            // No longer every train up to then.
            out.setCoversUntil(null);
        }
        // Still too big with one train left: that train's stops and a long
        // reason, then the message shortened further. Never the message
        // itself, and never a Eurostar's stops: an app reads "no messages" as
        // the notices cleared, and a Eurostar without stops as calling
        // everywhere (PR #94 re-review). FCM drops an oversized message without
        // a word (FcmService does no size check), so what is left is logged.
        if (size(out, mapper) > maxBytes && !preds.isEmpty()) {
            preds.set(0, lastResort(preds.get(0)));
            out = copy(full, preds, out.getMessages());
            out.setCoversUntil(null);
            if (size(out, mapper) > maxBytes && out.getMessages() != null && !out.getMessages().isEmpty()) {
                String text = out.getMessages().get(0).getText();
                if (text.length() > LAST_MESSAGE_CHARS) text = text.substring(0, LAST_MESSAGE_CHARS - 1).trim() + "…";
                out = copy(full, preds, List.of(new RailStationPayload.Message(text)));
                out.setCoversUntil(null);
            }
        }
        int bytes = size(out, mapper);
        if (bytes > maxBytes) log.warn("🚆 [NR] {}: push still {} bytes after trimming (limit {}); FCM may drop it", full.getId(), bytes, maxBytes);
        return out;
    }

    /** Reasons longer than this are cut in a last-resort trim. */
    static final int REASON_CHARS = 120;

    /** The one message, in a last-resort trim. */
    static final int LAST_MESSAGE_CHARS = 80;

    /** Of a train placed by its stops alone, the stops a last-resort trim keeps. */
    static final int LAST_STOPS = 12;

    /**
     * The train with no stops and a short reason: what a push can always carry.
     * A train placed by its stops alone keeps its first few: without them an
     * app shows it on every "calling at" board.
     */
    private static RailPredictionItem lastResort(RailPredictionItem p) {
        RailPredictionItem c = stripped(p);
        if (placedByStopsAlone(p) && p.getStops() != null) {
            c.setStops(new ArrayList<>(p.getStops().subList(0, Math.min(LAST_STOPS, p.getStops().size()))));
        }
        String reason = p.getReason();
        if (reason != null && reason.length() > REASON_CHARS) reason = reason.substring(0, REASON_CHARS - 1).trim() + "…";
        c.setReason(reason);
        return c;
    }

    /**
     * A train with no calling point and no end of ours, only stops by name: a
     * Eurostar, whose stops are all abroad. Without them the app has nothing to
     * tell it does not call at Brighton by, and shows it on every "calling at"
     * board at St Pancras (2026-12-18): it keeps the stops it had, but a train
     * it first hears of in a push had none. A few short lists, worth the bytes.
     * The backend's live stream keeps them for the same reason (railStream.ts).
     */
    static boolean placedByStopsAlone(RailPredictionItem p) {
        return (p.getCallsAt() == null || p.getCallsAt().isEmpty())
                && (p.getDestId() == null || p.getDestId().isEmpty())
                && (p.getDestinations() == null || p.getDestinations().isEmpty());
    }

    private static RailPredictionItem withoutStops(RailPredictionItem p) {
        if (p.getStops() == null || placedByStopsAlone(p)) return p;
        return stripped(p);
    }

    /** A copy of {@code p} without its stops. */
    private static RailPredictionItem stripped(RailPredictionItem p) {
        RailPredictionItem c = new RailPredictionItem();
        c.setDestId(p.getDestId()); c.setDisplayName(p.getDisplayName()); c.setPlatform(p.getPlatform());
        c.setEta(p.getEta()); c.setStd(p.getStd()); c.setStatus(p.getStatus()); c.setExpected(p.getExpected());
        c.setUncertain(p.getUncertain()); c.setReason(p.getReason()); c.setOperator(p.getOperator());
        c.setOperatorCode(p.getOperatorCode()); c.setCoaches(p.getCoaches()); c.setServiceType(p.getServiceType());
        c.setCallsAt(p.getCallsAt()); c.setDestinations(p.getDestinations()); c.setLineHint(p.getLineHint());
        c.setCircular(p.getCircular()); c.setServiceId(p.getServiceId());
        return c;
    }

    static int size(RailStationPayload p, ObjectMapper mapper) {
        try { return mapper.writeValueAsString(p).getBytes(StandardCharsets.UTF_8).length; }
        catch (Exception e) { return Integer.MAX_VALUE; }
    }

    private static List<RailPredictionItem> preds(RailStationPayload p) {
        RailStationPayload.Line line = p.getLines() == null ? null : p.getLines().values().stream().findFirst().orElse(null);
        RailStationPayload.Dir dir = line == null ? null : line.getDirs().values().stream().findFirst().orElse(null);
        return dir == null || dir.getPreds() == null ? List.of() : dir.getPreds();
    }

    private static RailStationPayload copy(RailStationPayload src, List<RailPredictionItem> preds, List<RailStationPayload.Message> messages) {
        RailStationPayload out = new RailStationPayload();
        out.setId(src.getId());
        out.setName(src.getName());
        out.setLut(src.getLut());
        out.setCoversUntil(src.getCoversUntil());
        Map<String, RailStationPayload.Line> lines = new LinkedHashMap<>();
        src.getLines().forEach((lineId, line) -> {
            Map<String, RailStationPayload.Dir> dirs = new LinkedHashMap<>();
            line.getDirs().forEach((dirId, d) -> dirs.put(dirId, new RailStationPayload.Dir(List.copyOf(preds))));
            lines.put(lineId, new RailStationPayload.Line(line.getId(), line.getName(), dirs));
        });
        out.setLines(lines);
        out.setMessages(messages == null || messages.isEmpty() ? null : List.copyOf(messages));
        // Says so, so the app never takes a cut-down copy for the whole board.
        // Its own guess (no train carries stops) fails at St Pancras, where a
        // Eurostar keeps its stops ([placedByStopsAlone]): every push there
        // replaced the board and a "calling at Brighton" board lost its later
        // trains (2026-12-19, Pixel Fold).
        out.setTrimmed(Boolean.TRUE);
        return out;
    }
}
