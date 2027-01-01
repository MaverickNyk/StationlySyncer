package com.stationly.backend.nationalrail.live;

import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard.CallingPoint;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard.CallingPointList;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard.Service;
import com.stationly.backend.nationalrail.ldbws.TflRunTrains;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The stops of every train on a busy board, not only the next ten.
 *
 * <p>LDBWS gives stops for ten trains a call. At Waterloo that is ten minutes
 * of an hour's board, so "calling at Woking" showed the trains up to 12:53 and
 * then one at 13:20, as if none ran between (2026-12-17). A train's stops do not
 * change from one minute to the next, so each train's are kept as they are
 * first seen, and only trains nobody has asked about cost another call.
 *
 * <p>What is kept is the timetable: where it calls, when it is due there, and
 * whether a stop has been cut. Never a live estimate, which is only true while
 * it is fresh; a train gets those once it is among the next ten.
 *
 * <p>One station is only ever fetched by one thread at a time (the poller's
 * cycle); different stations run side by side.
 */
final class RailStops {

    /** This many trains with no stops are worth a call at once... */
    static final int WORTH_ASKING = 5;
    /** ...and fewer wait this long: they are the last on the board, an hour or so away. */
    static final long ASK_EVERY_MS = 5 * 60_000L;
    private static final long FORGET_STATION_MS = 30 * 60_000L;

    private static final class Station {
        /** Service id to its stops. An empty list: asked, and it has none. */
        final Map<String, List<CallingPointList>> stops = new HashMap<>();
        // Volatile: a station's own fetch writes them while another station's
        // learn() reads them to forget old stations (PR #94 review).
        volatile long askedMs = Long.MIN_VALUE / 2;
        volatile long usedMs;
    }

    private final Map<String, Station> stations = new ConcurrentHashMap<>();

    /** Keeps the stops of every train on {@code detailed}, a board that came with them. */
    void learn(String crs, LdbwsBoard detailed, long nowMs) {
        stations.values().removeIf(s -> nowMs - s.usedMs > FORGET_STATION_MS);
        Station station = station(crs, nowMs);
        for (Service s : services(detailed)) {
            if (s.getServiceId() == null) continue;
            // A later answer without a train's stops never wipes the ones known
            // (backend twin: fillStops). Unknown, it is marked asked, so it is
            // not asked about again (PR #94 review).
            if (hasStops(s)) station.stops.put(s.getServiceId(), timetabled(s.getSubsequentCallingPoints()));
            else station.stops.putIfAbsent(s.getServiceId(), List.of());
        }
    }

    /** Gives each train on {@code board} that came without stops the ones known for it, and forgets trains that have left it. */
    void fill(String crs, LdbwsBoard board, long nowMs) {
        Station station = station(crs, nowMs);
        Set<String> here = new HashSet<>();
        for (Service s : services(board)) {
            if (s.getServiceId() == null) continue;
            here.add(s.getServiceId());
            List<CallingPointList> known = station.stops.get(s.getServiceId());
            if (!hasStops(s) && known != null && !known.isEmpty()) s.setSubsequentCallingPoints(known);
        }
        station.stops.keySet().retainAll(here);
    }

    /**
     * The first train on {@code board} whose stops are worth asking for now, or
     * null. Asking counts once: a train that came back without stops is not
     * asked about again.
     */
    Service nextToAsk(String crs, LdbwsBoard board, long nowMs) {
        Station station = station(crs, nowMs);
        List<Service> unknown = services(board).stream()
                // TfL's own trains are left off the board (TflRunTrains): no call is spent on their stops.
                .filter(s -> s.getServiceId() != null && !hasStops(s) && !station.stops.containsKey(s.getServiceId())
                        && !TflRunTrains.is(s)).toList();
        if (unknown.isEmpty()) return null;
        if (unknown.size() < WORTH_ASKING && nowMs - station.askedMs < ASK_EVERY_MS) return null;
        station.askedMs = nowMs;
        return unknown.get(0);
    }

    /** {@code train} was asked about. Kept even if the answer left it out, or it would be asked about every cycle. */
    void asked(String crs, Service train, long nowMs) {
        station(crs, nowMs).stops.putIfAbsent(train.getServiceId(), List.of());
    }

    private Station station(String crs, long nowMs) {
        Station s = stations.computeIfAbsent(crs.toUpperCase(java.util.Locale.ROOT), k -> new Station());
        s.usedMs = nowMs;
        return s;
    }

    private static boolean hasStops(Service s) {
        return s.getSubsequentCallingPoints() != null && !s.getSubsequentCallingPoints().isEmpty();
    }

    /** Trains, buses and ferries, in the order the board gives them (the transform shows all three). */
    static List<Service> services(LdbwsBoard b) {
        List<Service> out = new ArrayList<>();
        if (b.getTrainServices() != null) out.addAll(b.getTrainServices());
        if (b.getBusServices() != null) out.addAll(b.getBusServices());
        if (b.getFerryServices() != null) out.addAll(b.getFerryServices());
        return out;
    }

    private static List<CallingPointList> timetabled(List<CallingPointList> lists) {
        if (lists == null) return List.of();
        List<CallingPointList> out = new ArrayList<>();
        for (CallingPointList list : lists) {
            if (list.getCallingPoint() == null) continue;
            List<CallingPoint> points = new ArrayList<>();
            for (CallingPoint p : list.getCallingPoint()) {
                CallingPoint c = new CallingPoint();
                c.setLocationName(p.getLocationName());
                c.setCrs(p.getCrs());
                c.setSt(p.getSt());
                if (Boolean.TRUE.equals(p.getIsCancelled()) || (p.getEt() != null && p.getEt().trim().equalsIgnoreCase("cancelled"))) c.setIsCancelled(true);
                points.add(c);
            }
            CallingPointList copy = new CallingPointList();
            copy.setCallingPoint(points);
            out.add(copy);
        }
        return out;
    }
}
