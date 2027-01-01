package com.stationly.backend.nationalrail.ldbws;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * TfL's own trains in National Rail's data: London Overground ({@code LO}), the
 * Elizabeth line ({@code XR}) and London Underground ({@code LT}, the Bakerloo
 * line to Harrow &amp; Wealdstone and the District line to Richmond and
 * Wimbledon, on Network Rail track).
 *
 * <p>National Rail boards show National Rail trains only (owner, 2027-01-01):
 * these trains have their own modes in Stationly, on TfL's own boards at TfL's
 * own station ids (910G…, 940G…), polled from TfL by this Syncer's TfL path,
 * which this class does not touch. {@link NationalRailBoardTransform} leaves
 * them out, buses replacing them too; {@code LdbwsRestSource} gives a full
 * board holding them the longer list (up to 40 trains, TfL's among them), and
 * fills a quiet one with its own trains only; {@code RailStops} spends no call
 * on their stops.
 *
 * <p>Lockstep with stationly-backend {@code src/services/nationalRail/tflRunTrains.ts}:
 * same codes. docs/national-rail/CONTRACT.md §4.
 */
public final class TflRunTrains {

    /** London Overground, the Elizabeth line, London Underground. */
    public static final Set<String> CODES = Set.of("LO", "XR", "LT");

    private TflRunTrains() {}

    /** Whether a National Rail operator code is one of TfL's own services. */
    public static boolean is(String operatorCode) {
        return operatorCode != null && CODES.contains(operatorCode.trim().toUpperCase(Locale.ROOT));
    }

    /** Whether {@code s} is run by TfL. */
    public static boolean is(LdbwsBoard.Service s) {
        return s != null && is(s.getOperatorCode());
    }

    /** Whether any train, bus or ferry on {@code board} is TfL's own. */
    public static boolean any(LdbwsBoard board) {
        return anyIn(board.getTrainServices()) || anyIn(board.getBusServices()) || anyIn(board.getFerryServices());
    }

    private static boolean anyIn(List<LdbwsBoard.Service> services) {
        if (services == null) return false;
        for (LdbwsBoard.Service s : services) if (is(s)) return true;
        return false;
    }

    /** {@code services} without TfL's own, in their order; null stays null. */
    public static List<LdbwsBoard.Service> without(List<LdbwsBoard.Service> services) {
        if (services == null) return null;
        List<LdbwsBoard.Service> out = new ArrayList<>(services.size());
        for (LdbwsBoard.Service s : services) if (!is(s)) out.add(s);
        return out;
    }
}
