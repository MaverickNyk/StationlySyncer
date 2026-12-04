package com.stationly.backend.service.predictionsources;

import com.stationly.backend.model.ArrivalPrediction;
import com.stationly.backend.model.DirectionPredictions;
import com.stationly.backend.model.LineData;
import com.stationly.backend.model.PredictionItem;
import com.stationly.backend.service.DataTransformationService;
import com.stationly.backend.service.RouteDirectionResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The pre-factory transform logic for TfL's Countdown arrivals feed —
 * tube/dlr/bus/tram, and the universal fallback for any line the departure
 * board cannot serve. Extracted VERBATIM from
 * DataTransformationService.transformToStationGroups (zero-regression
 * contract: behavior here must not drift from what shipped before the
 * factory existed).
 */
@Component
@RequiredArgsConstructor
public class TubeDlrBusTramMixPredictionSource implements PredictionSource {

    private final RouteDirectionResolver routeDirectionResolver;

    static final String CHECK_FRONT_OF_TRAIN = "Check Front of Train";

    @Override
    public String name() {
        return "tube-dlr-bus-tram-mix";
    }

    @Override
    public boolean supports(StationPredictionContext ctx) {
        return true; // universal fallback — the factory consults it last
    }

    @Override
    public Map<String, LineData> buildLines(StationPredictionContext ctx) {
        String stationId = ctx.getStationId();
        List<ArrivalPrediction> stationArrivals = ctx.getArrivals();
        DataTransformationService helpers = ctx.getHelpers();
        Map<String, LineData> lines = new HashMap<>();

        // Terminus rule (mirrors tfl.gov.uk and stationly-backend): a train
        // whose destination is this very station is arriving to turn
        // around. It IS a future departure, but its outbound destination is
        // unknown until TfL assigns the return working at the platform — so
        // relabel it "Check Front of Train" (never drop; keyed on the
        // naptanId, not the name) and re-bucket it into the line's single
        // departing direction, since the raw entry carries none.
        stationArrivals.forEach(a -> {
            if (a.getDestinationNaptanId() != null && a.getDestinationNaptanId().equals(stationId)) {
                a.setTowards(CHECK_FRONT_OF_TRAIN);
                a.setDestinationName(null);
                // "unknown" (not null) so FCM payloads carry the same destId
                // the backend REST path emits for unknown destinations.
                a.setDestinationNaptanId("unknown");
                // Direction: decided after grouping by line, from its platform
                // (inferMissingDirections), else the line's departing direction.
            }
        });

        // Group arrivals by LineId
        Map<String, List<ArrivalPrediction>> byLine = stationArrivals.stream()
                .filter(a -> a.getLineId() != null)
                .collect(Collectors.groupingBy(ArrivalPrediction::getLineId));

        byLine.forEach((lineId, lineArrivals) -> {
            inferMissingDirections(lineArrivals, w -> routeDirectionResolver.directionForSign(lineId, stationId, w));
            // Terminating here and the platform settled nothing (a true
            // terminus: no through trains): the line's single departing direction.
            for (ArrivalPrediction a : lineArrivals) {
                if ("unknown".equals(a.getDestinationNaptanId()) && !hasDirection(a.getDirection())) {
                    a.setDirection(routeDirectionResolver.resolveDepartingDirection(stationId, lineId));
                }
            }
            LineData lineData = lines.computeIfAbsent(lineId, k -> LineData.builder()
                    .lineId(lineId)
                    .lineName(lineArrivals.get(0).getLineName())
                    .directions(new HashMap<>())
                    .build());

            Map<String, List<ArrivalPrediction>> byDirection = lineArrivals.stream()
                    .collect(Collectors.groupingBy(a -> {
                        String dir = a.getDirection();
                        if (dir == null || dir.trim().isEmpty()) {
                            String plat = a.getPlatformName() != null ? a.getPlatformName().toLowerCase() : "";
                            return plat.contains("inbound") ? "inbound" : "outbound";
                        }
                        return dir.toLowerCase();
                    }));

            byDirection.forEach((direction, directionArrivals) -> {
                List<PredictionItem> items = directionArrivals.stream()
                        .filter(a -> !helpers.isFarFutureUnassigned(a))
                        .filter(a -> !helpers.isLongDeparted(a))
                        .map(helpers::toPredictionItem)
                        .sorted(Comparator.comparing(PredictionItem::getExpectedArrival,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                        .limit(10) // Higher initial limit, pruning will handle safety
                        .collect(Collectors.toList());

                if (!items.isEmpty()) {
                    DirectionPredictions directionPredictions = DirectionPredictions.builder()
                            .predictions(items)
                            .build();
                    lineData.getDirections().put(direction, directionPredictions);
                }
            });
        });

        return lines;
    }

    private static final java.util.regex.Pattern COMPASS =
            java.util.regex.Pattern.compile("\\b(north|south|east|west)bound\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** The compass word in a TfL platform name ("Westbound - Platform 1"), lower-case, or null. */
    static String compassWord(String platformName) {
        if (platformName == null) return null;
        java.util.regex.Matcher m = COMPASS.matcher(platformName);
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    private static String oppositeWord(String w) {
        switch (w) {
            case "north": return "south";
            case "south": return "north";
            case "east": return "west";
            default: return "east";
        }
    }

    /**
     * Give a direction to arrivals TfL sent WITHOUT one, from the other trains
     * on the same line at this station. On the tube these are the "Check Front
     * of Train" workings (about 1 in 10 Hammersmith & City, District and
     * Metropolitan arrivals at the evening peak); the old default bucket,
     * "outbound", put a westbound train on the eastbound board.
     *
     * In order (each map conflict-dropped: a key seen with both directions
     * teaches nothing):
     *   1. another train on the same platform;
     *   2. another train on a platform with the same compass word;
     *   3. the opposite of the direction trains on the opposite word go;
     *   4. the station's known platform signs (RouteDirectionResolver.directionForSign,
     *      the backend's effective signs read from Firestore).
     * Arrivals none of these settles keep the old default when grouped.
     *
     * Trains ending their run here (destination "unknown" after the relabel
     * above) are settled the same way: at a reversing point (Earl's Court,
     * Rayners Lane, Woodford, Baker Street) their platform says which way they
     * would leave. They never teach: TfL gives them the direction they ARRIVED
     * in. At a true terminus there are no through trains: step 4 or, failing
     * that, the caller's line departing direction decides.
     *
     * ⚠️ Mirrors `directionInference` in the backend's
     * TubeDlrBusTramMixPredictionSource.ts, all four steps. Change both together.
     */
    public static void inferMissingDirections(List<ArrivalPrediction> lineArrivals) {
        inferMissingDirections(lineArrivals, null);
    }

    /** As above, with step 4: [bySign] maps a platform's compass word to the direction signed so here. */
    public static void inferMissingDirections(List<ArrivalPrediction> lineArrivals,
                                              java.util.function.Function<String, String> bySign) {
        Map<String, String> byPlatform = new HashMap<>();
        Map<String, String> byWord = new HashMap<>();
        for (ArrivalPrediction a : lineArrivals) {
            String dir = normDirection(a.getDirection());
            if (dir == null) continue;
            // A train ending its run here carries the direction it ARRIVED in,
            // not the one its platform departs in: only through trains teach.
            if ("unknown".equals(a.getDestinationNaptanId())) continue;
            String plat = a.getPlatformName() == null ? "" : a.getPlatformName().trim();
            if (!plat.isEmpty() && !plat.toLowerCase().contains("unknown")) conflictDropped(byPlatform, plat, dir);
            String w = compassWord(plat);
            if (w != null) conflictDropped(byWord, w, dir);
        }
        for (ArrivalPrediction a : lineArrivals) {
            // Only fill a MISSING direction, as the backend does (`!arrival.direction`).
            if (hasDirection(a.getDirection())) continue;
            String plat = a.getPlatformName() == null ? "" : a.getPlatformName().trim();
            String dir = (!plat.isEmpty() && !plat.toLowerCase().contains("unknown")) ? byPlatform.get(plat) : null;
            String w = compassWord(plat);
            if ((dir == null || dir.isEmpty()) && w != null) dir = byWord.get(w);
            if ((dir == null || dir.isEmpty()) && w != null) {
                String opposite = byWord.get(oppositeWord(w));
                if (opposite != null && !opposite.isEmpty()) dir = "inbound".equals(opposite) ? "outbound" : "inbound";
            }
            if ((dir == null || dir.isEmpty()) && w != null && bySign != null) {
                // compassWord is "west"; signs are "Westbound".
                dir = bySign.apply(Character.toUpperCase(w.charAt(0)) + w.substring(1) + "bound");
            }
            if (dir != null && !dir.isEmpty()) a.setDirection(dir);
        }
    }

    private static boolean hasDirection(String d) {
        return d != null && !d.trim().isEmpty();
    }

    private static String normDirection(String d) {
        if (d == null) return null;
        String t = d.trim().toLowerCase();
        return ("inbound".equals(t) || "outbound".equals(t)) ? t : null;
    }

    private static void conflictDropped(Map<String, String> m, String key, String dir) {
        String seen = m.get(key);
        m.put(key, seen == null || seen.equals(dir) ? dir : "");
    }
}
