package com.stationly.backend.util;

import java.util.Map;
import java.util.List;
import java.util.Arrays;

public class TflUtils {

    // Mapping of transport mode to its corresponding stopType for station filtering
    public static final Map<String, String> MODE_STOPTYPE_MAP = Map.of(
            "bus", "NaptanPublicBusCoachTram",
            "tube", "NaptanMetroStation",
            "underground", "NaptanMetroStation",
            "overground", "NaptanRailStation",
            "elizabeth-line", "NaptanRailStation",
            "dlr", "NaptanMetroStation",
            "national-rail", "NaptanRailStation",
            "tram", "NaptanPublicBusCoachTram",
            "river-bus", "NaptanFerryPort",
            "cable-car", "NaptanCableCarStation");

    public static final List<String> GOOD_SERVICE_MESSAGES = Arrays.asList(
            "Please mind the gap between the train and the platform. Mind the gap.",
            "Please stand behind the yellow line and stay back from the platform edge.",
            "See it, say it, sorted. Text the British Transport Police on 61016.",
            "Please hold the handrail on the escalators and always stand on the right.",
            "Please move down inside the carriages and use all available space.",
            "Please offer your seat to those who may need it more than you. Thank you.",
            "Please keep all personal belongings with you at all times. Thank you.",
            "Check before you travel. Plan your journey at tfl.gov.uk or on the TfL Go app.",
            "Please have your tickets or contactless cards ready before the barriers.",
            "Follow the signs for a way out and keep to the left when on the stairs.",
            "For a more comfortable journey, please carry a bottle of water with you.",
            "Please keep the doorways clear to allow other customers to board the train.");

    /**
     * Whether a TfL stop of [stopType] belongs to [mode]. Bus also takes
     * NaptanCoachBay: the stands inside bus stations (Cromwell Road Bus
     * Station's Stop A7, where the 111 leaves for Heathrow). Leaving them out
     * meant the stop a route LEAVES from was missing and only the stand where
     * it finishes was known, so the route showed no direction to board.
     */
    public static boolean isExpectedStopType(String mode, String stopType) {
        return isExpectedStopType(mode, stopType, false);
    }

    /**
     * As above, knowing whether the stop is on the route's stop order. Bus
     * then also takes NaptanRailAccessArea: TfL types some real bus stops so
     * (Sunny Way, Metcalf Road, Aldgate Station; 75 on 2026-12-04, buses due
     * at 58 of them). Only when the route's stop order includes the stop, so
     * a real rail access area listed on a bus route is never taken.
     */
    public static boolean isExpectedStopType(String mode, String stopType, boolean onBusRouteOrder) {
        if (mode == null || stopType == null) return false;
        String m = mode.toLowerCase();
        if ("bus".equals(m) && "NaptanCoachBay".equals(stopType)) return true;
        if ("bus".equals(m) && onBusRouteOrder && "NaptanRailAccessArea".equals(stopType)) return true;
        return stopType.equals(MODE_STOPTYPE_MAP.get(m));
    }

    public static String getExpectedStopType(String mode) {
        return MODE_STOPTYPE_MAP.get(mode.toLowerCase());
    }
}
