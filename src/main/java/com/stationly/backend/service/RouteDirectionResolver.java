package com.stationly.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.firestore.DocumentChange;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.ListenerRegistration;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves the direction a train DEPARTS in from a terminus.
 *
 * At a terminus the Arrivals feed carries no direction for turning-around
 * trains, but the line's route tells us: the departing direction is the ONE
 * direction whose destinations do not include that station (trains leave
 * towards the other end of the line). Mirrors stationly-backend's
 * resolveDepartingDirection rule so REST and FCM bucket relabelled terminus
 * predictions identically.
 *
 * Data source is the `routes/{lineId}` Firestore collection the backend
 * already maintains — NO TfL calls. Same tiering as the stations sync:
 * SQLite mirror is the cold-start source, RAM is the read path, and a
 * watermark-filtered realtime listener applies deltas (routes rarely change,
 * so steady-state Firestore reads are ~zero).
 */
@Service
@Slf4j
public class RouteDirectionResolver {

    private final Firestore firestore;
    private final LocalDatabaseService localDatabaseService;
    private final ObjectMapper objectMapper;

    public RouteDirectionResolver(
            @Autowired(required = false) Firestore firestore,
            LocalDatabaseService localDatabaseService,
            ObjectMapper objectMapper) {
        this.firestore = firestore;
        this.localDatabaseService = localDatabaseService;
        this.objectMapper = objectMapper;
    }

    /** lineId -> (terminus naptanId -> departing direction) */
    private final Map<String, Map<String, String>> departingDirs = new ConcurrentHashMap<>();

    /** lineId -> direction -> branches (ordered naptanIds), from routes/{lineId}.sequencesJson */
    private final Map<String, Map<String, List<List<String>>>> sequencesByLine = new ConcurrentHashMap<>();

    /**
     * Lines whose boards come from ElizabethOvergroundPredictionSource, the
     * only caller of [directionAhead]. Their sequences are fetched once on boot
     * if the SQLite mirror lacks them (7 document reads, first boot only).
     */
    static final List<String> BOARD_LINES = List.of(
            "elizabeth", "liberty", "lioness", "mildmay", "suffragette", "weaver", "windrush");

    private ListenerRegistration listenerRegistration;
    private ListenerRegistration signsRegistration;

    /**
     * line -> stop -> direction -> platform sign ("Westbound"), the backend's
     * EFFECTIVE signs (its seed + live survey), published as `effectiveJson` on
     * Firestore `app_config/direction_signs`. One read per change (about 4 a day).
     */
    private volatile Map<String, Map<String, Map<String, String>>> signs = Map.of();

    private static final Map<String, String> OPPOSITE_SIGN = Map.of(
            "Northbound", "Southbound", "Southbound", "Northbound",
            "Eastbound", "Westbound", "Westbound", "Eastbound");

    /**
     * The direction whose sign at [stopId] is [word], or null when none or both
     * are (a terminus, a one-platform stop). A direction with no sign of its own
     * takes the opposite of the other's.
     *
     * ⚠️ Mirrors DirectionSignService.directionForSign in the backend: step 4 of
     * inferring a direction TfL left off an arrival.
     */
    public String directionForSign(String lineId, String stopId, String word) {
        if (lineId == null || stopId == null || word == null) return null;
        Map<String, Map<String, String>> byStop = signs.get(lineId.toLowerCase());
        Map<String, String> entry = byStop == null ? null : byStop.get(stopId);
        if (entry == null) return null;
        String match = null;
        int n = 0;
        for (String dir : List.of("inbound", "outbound")) {
            String own = entry.get(dir);
            String other = entry.get("inbound".equals(dir) ? "outbound" : "inbound");
            String w = own != null ? own : (other != null ? OPPOSITE_SIGN.get(other) : null);
            if (word.equals(w)) { match = dir; n++; }
        }
        return n == 1 ? match : null;
    }

    /** Tests: load signs as if read from the backend's document. */
    void putSignsForTest(String effectiveJson) {
        applySigns(effectiveJson);
    }

    private void applySigns(String json) {
        if (json == null || json.isBlank()) return;
        try {
            Map<String, Map<String, Map<String, String>>> parsed = objectMapper.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Map<String, Map<String, String>>>>() {});
            if (parsed != null) signs = parsed;
        } catch (Exception e) {
            log.warn("🧭 [SIGNS] Bad effectiveJson: {}", e.getMessage());
        }
    }

    // ---- "this station" on a route sequence --------------------------------

    private static final long GROUPS_TTL_MS = 60 * 60 * 1000L;
    private volatile Map<String, Set<String>> idsByGroup = Map.of();
    private volatile Map<String, String> groupByStop = Map.of();
    private volatile long groupsLoadedAt = 0L;

    /**
     * The ids that mean "this station" on a route sequence: the id itself plus
     * every Elizabeth line / Overground stop in its station group. Board ids are
     * not always the ids TfL's sequences use (Whitechapel's Elizabeth line stop
     * is 910GWCHAPXR).
     *
     * ⚠️ Mirrors stationHereIds + DataCacheService.stationsInGroup/getGroupKey in
     * the backend (group key: stationNaptan, else icsCode, else name, else id).
     */
    public Set<String> hereIds(String stationId) {
        Set<String> ids = new java.util.HashSet<>();
        if (stationId == null) return ids;
        ids.add(stationId);
        loadGroupsIfStale();
        Set<String> byHub = idsByGroup.get(stationId);
        if (byHub != null) { ids.addAll(byHub); return ids; }
        String key = groupByStop.get(stationId);
        if (key != null) ids.addAll(idsByGroup.getOrDefault(key, Set.of()));
        return ids;
    }

    private void loadGroupsIfStale() {
        long now = System.currentTimeMillis();
        if (localDatabaseService == null || now - groupsLoadedAt < GROUPS_TTL_MS) return;
        groupsLoadedAt = now;
        Map<String, Set<String>> byGroup = new java.util.HashMap<>();
        Map<String, String> byStop = new java.util.HashMap<>();
        for (String mode : List.of("elizabeth-line", "overground")) {
            for (com.stationly.backend.model.Station st : localDatabaseService.getStationsByMode(mode)) {
                if (st == null || st.getNaptanId() == null) continue;
                String key = groupKey(st);
                byGroup.computeIfAbsent(key, k -> new java.util.HashSet<>()).add(st.getNaptanId());
                byStop.put(st.getNaptanId(), key);
            }
        }
        idsByGroup = byGroup;
        groupByStop = byStop;
    }

    static String groupKey(com.stationly.backend.model.Station s) {
        if (s.getStationNaptan() != null && !s.getStationNaptan().isEmpty()) return s.getStationNaptan();
        if (s.getIcsCode() != null && !s.getIcsCode().isEmpty()) return s.getIcsCode();
        if (s.getCommonName() != null && !s.getCommonName().trim().isEmpty()) return s.getCommonName().trim();
        return s.getNaptanId();
    }

    /**
     * The direction in which [destinationNaptanId] lies AHEAD of [stationIds]
     * on the line's route sequences, or null when it is ahead both ways (a
     * loop), on neither, or the sequences are not cached.
     *
     * This is the backend direction picker's own rule (per-branch runs from the
     * station), so a train bucketed by it is on the board for the option whose
     * destinations it goes to. TfL's live direction labels do NOT always agree:
     * on 2026-12-04 they called every Elizabeth line train "outbound" at Ilford,
     * Seven Kings, Romford and Stratford, and every Windrush train at
     * Whitechapel and Surrey Quays, so Paddington and Shenfield trains shared
     * one board.
     *
     * ⚠️ Mirrors routeDirectionAhead in the backend's predictionUtils.ts.
     */
    public String directionAhead(String lineId, java.util.Collection<String> stationIds, String destinationNaptanId) {
        if (lineId == null || destinationNaptanId == null || "unknown".equals(destinationNaptanId)) return null;
        Map<String, List<List<String>>> seqs = sequencesByLine.get(lineId.toLowerCase());
        if (seqs == null) return null;
        Set<String> hits = new java.util.HashSet<>();
        seqs.forEach((direction, branches) -> {
            if (branches == null) return;
            for (List<String> branch : branches) {
                if (branch == null) continue;
                int at = -1;
                for (int i = 0; i < branch.size(); i++) if (stationIds.contains(branch.get(i))) { at = i; break; }
                if (at >= 0 && branch.subList(at + 1, branch.size()).contains(destinationNaptanId)) hits.add(direction.toLowerCase());
            }
        });
        return hits.size() == 1 ? hits.iterator().next() : null;
    }

    /** Tests: load sequences as if read from the routes document. */
    void putSequencesForTest(String lineId, String sequencesJson) {
        applySequences(lineId, sequencesJson, false);
    }

    private void applySequences(String lineId, String sequencesJson, boolean persist) {
        if (sequencesJson == null || sequencesJson.isBlank()) return;
        try {
            Map<String, List<List<String>>> seqs = objectMapper.readValue(sequencesJson,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, List<List<String>>>>() {});
            if (seqs == null || seqs.isEmpty()) return;
            sequencesByLine.put(lineId.toLowerCase(), seqs);
            if (persist) localDatabaseService.upsertRouteSequences(lineId, sequencesJson);
        } catch (Exception e) {
            log.warn("🧭 [ROUTE] Bad sequences for {}: {}", lineId, e.getMessage());
        }
    }

    /**
     * @return the single departing direction for this station on this line,
     *         or null when unknown (mid-line stations, loops, no route data) —
     *         callers must fall back.
     */
    public String resolveDepartingDirection(String naptanId, String lineId) {
        if (naptanId == null || lineId == null) return null;
        Map<String, String> byTerminus = departingDirs.get(lineId.toLowerCase());
        return byTerminus != null ? byTerminus.get(naptanId) : null;
    }

    @PostConstruct
    public void init() {
        // 1. Cold start from the durable SQLite mirror — zero remote reads.
        Map<String, String> saved = localDatabaseService.getAllRouteDirections();
        saved.forEach((lineId, directionsJson) -> {
            try {
                List<Map<String, Object>> directions = objectMapper.readValue(
                        directionsJson,
                        objectMapper.getTypeFactory().constructCollectionType(List.class, Map.class));
                applyDirections(lineId, directions);
            } catch (Exception e) {
                log.warn("🧭 [ROUTE] Skipping bad cached route for {}: {}", lineId, e.getMessage());
            }
        });
        log.info("🧭 [ROUTE] Loaded departing-direction maps for {} lines from SQLite.", departingDirs.size());
        localDatabaseService.getAllRouteSequences().forEach((lineId, json) -> applySequences(lineId, json, false));
        log.info("🧭 [ROUTE] Loaded route sequences for {} lines from SQLite.", sequencesByLine.size());

        // 2. Watermark-filtered realtime listener — only route docs written
        //    after our newest mirrored copy are ever fetched from Firestore.
        if (firestore == null) {
            log.warn("🧭 [ROUTE] Firestore not configured — resolver serves SQLite data only.");
            return;
        }
        // One-time backfill: the watermark below skips route docs mirrored
        // before sequences were kept, so read the few board lines that lack
        // them directly. Zero reads once they are in SQLite.
        for (String lineId : BOARD_LINES) {
            if (sequencesByLine.containsKey(lineId)) continue;
            try {
                var doc = firestore.collection("routes").document(lineId).get().get();
                applySequences(lineId, doc.getString("sequencesJson"), true);
            } catch (Exception ex) {
                log.warn("🧭 [ROUTE] Could not backfill sequences for {}: {}", lineId, ex.getMessage());
            }
        }
        log.info("🧭 [ROUTE] Route sequences cached for {} lines.", sequencesByLine.size());
        signsRegistration = firestore.collection("app_config").document("direction_signs")
                .addSnapshotListener((snap, e) -> {
                    if (e != null) { log.error("🧭 [SIGNS] Listener error: {}", e.getMessage()); return; }
                    if (snap != null && snap.exists()) applySigns(snap.getString("effectiveJson"));
                    log.info("🧭 [SIGNS] Platform signs for {} lines.", signs.size());
                });
        long watermark = localDatabaseService.getRouteDirectionsWatermark();
        listenerRegistration = firestore.collection("routes")
                .whereGreaterThan("lastUpdatedTime", watermark)
                .addSnapshotListener((snapshots, e) -> {
                    if (e != null) {
                        log.error("🧭 [ROUTE] Listener error: {}", e.getMessage());
                        return;
                    }
                    if (snapshots == null) return;
                    // Collect the whole snapshot's rows and mirror them in ONE
                    // batch transaction — the cold-boot catch-up delivers every
                    // route doc in a single snapshot, and per-doc connections
                    // would hold the listener thread through hundreds of
                    // connect/write/close cycles.
                    List<Object[]> rows = new java.util.ArrayList<>();
                    for (DocumentChange dc : snapshots.getDocumentChanges()) {
                        QueryDocumentSnapshot doc = dc.getDocument();
                        String lineId = doc.getId();
                        if (dc.getType() == DocumentChange.Type.REMOVED) {
                            departingDirs.remove(lineId.toLowerCase());
                            continue;
                        }
                        Object dirsObj = doc.get("directions");
                        if (!(dirsObj instanceof List)) continue;
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> directions = (List<Map<String, Object>>) dirsObj;
                        applyDirections(lineId, directions);
                        applySequences(lineId, doc.getString("sequencesJson"), true);
                        Long lut = doc.getLong("lastUpdatedTime");
                        try {
                            rows.add(new Object[]{
                                    lineId,
                                    objectMapper.writeValueAsString(directions),
                                    lut != null ? lut : System.currentTimeMillis()});
                        } catch (Exception ser) {
                            log.warn("🧭 [ROUTE] Failed to serialize route {} for SQLite: {}", lineId, ser.getMessage());
                        }
                    }
                    localDatabaseService.upsertAllRouteDirections(rows);
                    log.info("🧭 [ROUTE] Applied {} route deltas. {} lines cached.",
                            snapshots.getDocumentChanges().size(), departingDirs.size());
                });
    }

    /**
     * Build terminus -> departing direction for one line. A station qualifies
     * when exactly ONE direction's destination list excludes it; both-exclude
     * (mid-line) and both-include (loops) stay unresolved.
     */
    private void applyDirections(String lineId, List<Map<String, Object>> directions) {
        Map<String, Set<String>> destsByDir = new ConcurrentHashMap<>();
        for (Map<String, Object> d : directions) {
            Object dirName = d.get("direction");
            Object dests = d.get("destinations");
            if (dirName == null || !(dests instanceof List)) continue;
            Set<String> ids = ConcurrentHashMap.newKeySet();
            for (Object destObj : (List<?>) dests) {
                if (destObj instanceof Map) {
                    Object id = ((Map<?, ?>) destObj).get("id");
                    if (id != null) ids.add(id.toString());
                }
            }
            destsByDir.put(dirName.toString().toLowerCase(), ids);
        }
        if (destsByDir.isEmpty()) return;

        Map<String, String> byTerminus = new ConcurrentHashMap<>();
        Set<String> allTermini = ConcurrentHashMap.newKeySet();
        destsByDir.values().forEach(allTermini::addAll);
        for (String terminus : allTermini) {
            List<String> away = destsByDir.entrySet().stream()
                    .filter(en -> !en.getValue().contains(terminus))
                    .map(Map.Entry::getKey)
                    .toList();
            if (away.size() == 1) byTerminus.put(terminus, away.get(0));
        }
        departingDirs.put(lineId.toLowerCase(), byTerminus);
    }

    @PreDestroy
    public void cleanup() {
        if (listenerRegistration != null) listenerRegistration.remove();
        if (signsRegistration != null) signsRegistration.remove();
    }
}
