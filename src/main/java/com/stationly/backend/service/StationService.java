package com.stationly.backend.service;

import ch.hsr.geohash.GeoHash;
import com.google.cloud.firestore.*;
import com.google.api.core.ApiFuture;
import com.stationly.backend.client.TflApiClient;
import com.stationly.backend.model.Station;
import com.stationly.backend.repository.DataRepository;
import com.stationly.backend.util.TimeUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
public class StationService {

    private final TflApiClient tflApiClient;
    private final DataRepository<Station, String> stationRepository;
    private final LocalDatabaseService localDatabaseService;
    private final Firestore firestore;

    @Autowired
    public StationService(TflApiClient tflApiClient,
                          DataRepository<Station, String> stationRepository,
                          LocalDatabaseService localDatabaseService,
                          @Autowired(required = false) Firestore firestore) {
        this.tflApiClient = tflApiClient;
        this.stationRepository = stationRepository;
        this.localDatabaseService = localDatabaseService;
        this.firestore = firestore;
    }

    private ListenerRegistration listenerRegistration;

    @PostConstruct
    public void init() {
        log.info("CACHE: 📡 Initializing Stations cache...");

        if (firestore != null) {
            // 1. Perform Delta Sync on boot
            try {
                String lastSync = localDatabaseService.getLastSyncTime("stations");
                log.info("CACHE: 🔄 Delta sync [stations]. Last sync: {}", lastSync != null ? lastSync : "Never");

                Query query = firestore.collection("stations");
                if (lastSync != null && !lastSync.isEmpty()) {
                    query = query.whereGreaterThan("lastUpdatedTime", TimeUtils.toEpochMs(lastSync));
                }

                ApiFuture<QuerySnapshot> future = query.get();
                QuerySnapshot snapshot = future.get();
                if (!snapshot.isEmpty()) {
                    log.info("CACHE: 📥 Found {} new/modified documents in [stations]. Applying deltas...", snapshot.size());
                    List<Station> toUpdate = new ArrayList<>();
                    long newestMs = TimeUtils.toEpochMs(lastSync);

                    for (QueryDocumentSnapshot doc : snapshot.getDocuments()) {
                        Station station = doc.toObject(Station.class);
                        if (station != null && station.getNaptanId() != null) {
                            toUpdate.add(station);
                            long ts = TimeUtils.toEpochMs(station.getLastUpdatedTime());
                            if (ts > newestMs) newestMs = ts;
                        }
                    }
                    localDatabaseService.saveAllStations(toUpdate);
                    if (newestMs > 0) {
                        localDatabaseService.updateLastSyncTime("stations", String.valueOf(newestMs));
                    }
                } else {
                    log.info("CACHE: 🏷️ Collection [stations] is already up to date.");
                }
            } catch (Exception e) {
                log.warn("CACHE: ⚠️ Firestore delta sync for stations failed: {}", e.getMessage());
            }

            // 2. Register Active Snapshot Listener
            try {
                String lastSync = localDatabaseService.getLastSyncTime("stations");
                final long initialMs = TimeUtils.toEpochMs(lastSync); // 0 if never synced
                log.info("CACHE: ⚡ Setting up real-time listener for stations > {}", initialMs);

                listenerRegistration = firestore.collection("stations")
                        .whereGreaterThan("lastUpdatedTime", initialMs)
                        .addSnapshotListener((snapshots, e) -> {
                            if (e != null) {
                                log.error("CACHE: ❌ Listen failed on stations", e);
                                return;
                            }
                            if (snapshots != null) {
                                long newestMs = initialMs;
                                boolean hasNewest = false;

                                for (DocumentChange dc : snapshots.getDocumentChanges()) {
                                    QueryDocumentSnapshot doc = dc.getDocument();
                                    String id = doc.getId();
                                    switch (dc.getType()) {
                                        case ADDED:
                                        case MODIFIED:
                                            Station station = doc.toObject(Station.class);
                                            if (station != null && station.getNaptanId() != null) {
                                                log.info("CACHE: ⚡ Reactively caching station: {}", id);
                                                localDatabaseService.upsertStation(station);
                                                long ts = TimeUtils.toEpochMs(station.getLastUpdatedTime());
                                                if (ts > newestMs) {
                                                    newestMs = ts;
                                                    hasNewest = true;
                                                }
                                            }
                                            break;
                                        case REMOVED:
                                            log.info("CACHE: ⚡ Reactively removing station: {}", id);
                                            localDatabaseService.deleteStation(id);
                                            break;
                                    }
                                }
                                if (hasNewest) {
                                    localDatabaseService.updateLastSyncTime("stations", String.valueOf(newestMs));
                                    log.info("CACHE: 📝 Updated [stations] lastSyncTime in SQLite metadata to {}", newestMs);
                                }
                            }
                        });
            } catch (Exception e) {
                log.error("CACHE: ❌ Failed to register real-time Firestore listener for stations", e);
            }
        } else {
            log.warn("CACHE: ⚠️ Firestore is null. Skipping Firestore sync and listener.");
        }
    }

    @PreDestroy
    public void cleanup() {
        if (listenerRegistration != null) {
            log.info("CACHE: Unregistering Firestore stations listener...");
            listenerRegistration.remove();
        }
    }

    public void syncStationsByMode(String modeName) {
        syncStationsByMode(modeName, null);
    }

    /**
     * Sync stations for a specific mode (and optionally line) from TfL API
     * and update Firestore with any changes.
     */
    public void syncStationsByMode(String modeName, String lineId) {
        log.info("╔═══════════════════════════════════════════════════════════════════");
        log.info("║ 🚀 STATION SYNC STARTED | Mode: {} | Line: {}", modeName, lineId != null ? lineId : "ALL");
        log.info("╚═══════════════════════════════════════════════════════════════════");

        // 1. Fetch stations intelligently to avoid full DB scan
        log.info("📥 [{}] Step 1: Fetching existing stations from Firestore...", modeName);
        Map<String, Station> existingStations = getSavedStations(modeName, lineId);
        log.info("✅ [{}] Step 1: Loaded {} existing stations", modeName, existingStations.size());

        // 2. Fetch lines to process
        log.info("📋 [{}] Step 2: Fetching lines to process...", modeName);
        List<Map<String, Object>> lines = tflApiClient.getLinesByMode(modeName);
        if (lines == null || lines.isEmpty()) {
            log.warn("⚠️ [{}] No lines found for mode", modeName);
            return;
        }
        log.info("✅ [{}] Step 2: Found {} lines to process", modeName, lines.size());

        // 3. Process lines in parallel to build "Fresh" state in-memory
        log.info("🔄 [{}] Step 3: Processing lines in parallel...", modeName);
        Map<String, Station> freshStationsMap = new java.util.concurrent.ConcurrentHashMap<>();
        // Lines whose stop list AND both route sequences came back from TfL:
        // only these are trusted to say which stops a line no longer calls at.
        Set<String> cleanLines = java.util.concurrent.ConcurrentHashMap.newKeySet();
        // "naptanId|lineId" for every stop a clean line was seen at this run.
        Set<String> seenPairs = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(5);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();

        for (Map<String, Object> line : lines) {
            String currentLineId = (String) line.get("id");
            if (lineId != null && !lineId.equals(currentLineId))
                continue;

            futures.add(executor.submit(() -> {
                try {
                    if (processLineForBatch(currentLineId, modeName, freshStationsMap, existingStations, seenPairs)) {
                        cleanLines.add(currentLineId);
                    }
                } catch (Exception e) {
                    log.error("❌ [{}] Failed to process line {}: {}", modeName, currentLineId, e.getMessage());
                }
            }));
        }

        // Wait for all
        for (java.util.concurrent.Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                log.error("❌ [{}] Error waiting for future: {}", modeName, e.getMessage());
            }
        }
        executor.shutdown();
        log.info("✅ [{}] Step 3: Processed {} lines", modeName, lines.size());

        // 3b. Take away what TfL no longer runs (full mode sync only). Without
        // this a stop kept every route it ever had: County Hall still listed
        // the 68 months after it stopped calling, and the app offered a route
        // with no direction to pick.
        if (lineId == null) {
            Set<String> currentLines = new HashSet<>();
            for (Map<String, Object> l : lines) currentLines.add((String) l.get("id"));
            pruneGoneLines(modeName, currentLines, cleanLines, seenPairs, freshStationsMap, existingStations);
        }

        // 4. Diff and Identify Changed Stations
        log.info("🔍 [{}] Step 4: Validating changes against existing DB...", modeName);
        List<Station> changedStations = new ArrayList<>();
        int totalProcessed = freshStationsMap.size();

        for (Station fresh : freshStationsMap.values()) {
            Station existing = existingStations.get(fresh.getNaptanId());
            if (hasStationChanged(existing, fresh)) {
                changedStations.add(fresh);
            }
        }

        // 5. Save only changed stations
        if (!changedStations.isEmpty()) {
            log.info("💾 [{}] Step 5: Saving {} changed/new stations in batches...", modeName, changedStations.size());
            saveInBatches(changedStations, modeName);
        } else {
            log.info("🎉 [{}] Step 5: No changes detected. All stations up to date", modeName);
        }

        log.info("╔═══════════════════════════════════════════════════════════════════");
        log.info("║ ✅ [{}] SYNC COMPLETED | Processed: {} stations | Changed: {}",
                modeName, totalProcessed, changedStations.size());
        log.info("╚═══════════════════════════════════════════════════════════════════");
    }

    private void saveInBatches(List<Station> stations, String modeName) {
        List<Station> batch = new ArrayList<>();
        int total = stations.size();
        int savedCount = 0;
        for (Station s : stations) {
            batch.add(s);
            if (batch.size() == 100) { // Batch size 100
                stationRepository.saveAll(batch);
                savedCount += batch.size();
                log.info("💾 Saving batch of 100 stations (total: {}/{}) for mode: {}", savedCount, total, modeName);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            stationRepository.saveAll(batch);
            savedCount += batch.size();
            log.info("💾 Saving final batch of {} stations (total: {}/{}) for mode: {}", batch.size(), savedCount,
                    total,
                    modeName);
        }
    }

    private boolean hasStationChanged(Station existing, Station fresh) {
        if (existing == null)
            return true; // New station

        // Compare fields
        if (!Objects.equals(existing.getCommonName(), fresh.getCommonName()))
            return true;
        if (existing.getLat() != fresh.getLat())
            return true;
        if (existing.getLon() != fresh.getLon())
            return true;
        if (!Objects.equals(existing.getStopType(), fresh.getStopType()))
            return true;
        if (!Objects.equals(existing.getIndicator(), fresh.getIndicator()))
            return true;
        if (!Objects.equals(existing.getStopLetter(), fresh.getStopLetter()))
            return true;
        if (!Objects.equals(existing.getIcsCode(), fresh.getIcsCode()))
            return true;
        if (!Objects.equals(existing.getTowards(), fresh.getTowards()))
            return true;
        if (!Objects.equals(existing.getCompassPoint(), fresh.getCompassPoint()))
            return true;
        if (!Objects.equals(existing.getStationNaptan(), fresh.getStationNaptan()))
            return true;

        // Compare Modes/Lines - Deep compare needed?
        // Basic map size checking + logic is complex.
        // Since we rebuild the Station object based on fresh data (and merge prev
        // modes),
        // we can check if the serialized 'lines' or 'modes' differ.
        // Simplest: If logic constructed 'fresh' by merging existing modes + new mode
        // data,
        // then 'fresh' contains the targeted state.
        // For simplicity, lets rely on .equals of maps if Lombok @Data generates it
        // correctly (it does).
        return !Objects.equals(existing.getModes(), fresh.getModes()) ||
                !Objects.equals(existing.getSearchKeys(), fresh.getSearchKeys());
    }

    public void syncLine(String lineId, String modeName) {
        log.info("🔄 Starting sync for line: {}", lineId);
        Map<String, Station> stationsToSave = new HashMap<>(); // Fresh map for single line
        // We need existing stations to do a proper merge even for single line to avoid
        // overwriting other modes
        Map<String, Station> existingStations = getSavedStations(null, lineId);

        try {
            processLineForBatch(lineId, modeName, stationsToSave, existingStations, null);

            // Diff and Save (Simplified for single line - just save what we processed if
            // changed)
            List<Station> changedStations = new ArrayList<>();
            for (Station fresh : stationsToSave.values()) {
                Station existing = existingStations.get(fresh.getNaptanId());
                if (hasStationChanged(existing, fresh)) {
                    changedStations.add(fresh);
                }
            }

            if (!changedStations.isEmpty()) {
                stationRepository.saveAll(changedStations);
                log.info("✅ Sync completed for line: {}. Saved {} stations.", lineId, changedStations.size());
            } else {
                log.info("✅ Sync completed for line: {}. No changes detected.", lineId);
            }

        } catch (Exception e) {
            log.error("❌ Failed to sync line {}: {}", lineId, e.getMessage());
        }
    }

    /**
     * Merge one line's stops into [freshMap]. Returns true when TfL answered in
     * full (stop list and both sequences), and only then, with [seenPairs]
     * given, are this line's directions at each stop rebuilt from scratch
     * rather than added to: a stop that lost a direction loses it here.
     */
    private boolean processLineForBatch(String lineId, String modeName, Map<String, Station> freshMap,
            Map<String, Station> existingStations, Set<String> seenPairs) {
        // 1. Fetch Basic Station Info (StopPoints)
        List<Map<String, Object>> stopPoints = withTflRetry(() -> tflApiClient.getStopPointsByLine(lineId));
        if (stopPoints == null || stopPoints.isEmpty()) {
            return false;
        }

        // 2. Fetch Route Sequences (Inbound & Outbound). Null = TfL failed.
        Set<String> inboundIds = fetchNaptanIdsFromRouteSequence(lineId, "inbound");
        Set<String> outboundIds = fetchNaptanIdsFromRouteSequence(lineId, "outbound");
        boolean clean = inboundIds != null && outboundIds != null;
        if (inboundIds == null) inboundIds = Collections.emptySet();
        if (outboundIds == null) outboundIds = Collections.emptySet();

        // 3. Process each StopPoint & Aggregate
        Set<String> pairs = clean ? seenPairs : null;
        for (Map<String, Object> sp : stopPoints) {
            updateStationInBatch(sp, lineId, modeName, inboundIds, outboundIds, freshMap, existingStations, pairs);
        }
        return clean;
    }

    /** Waits before each retry of a TfL call that was rate limited or failed on TfL's side. */
    long[] tflRetryWaitsMs = {5_000, 15_000, 30_000};

    /**
     * Run a TfL call, retrying on 429 (too many requests) and 5xx. A sync is a
     * few thousand calls and shares TfL's per-key limit with the backend: on
     * staging, 94 calls in one run were refused, and every route they belonged
     * to was left unrefreshed. Other errors are not retried.
     */
    <T> T withTflRetry(java.util.function.Supplier<T> call) {
        for (int attempt = 0; ; attempt++) {
            try {
                return call.get();
            } catch (org.springframework.web.reactive.function.client.WebClientResponseException e) {
                boolean retryable = e.getStatusCode().value() == 429 || e.getStatusCode().is5xxServerError();
                if (!retryable || attempt >= tflRetryWaitsMs.length) throw e;
                log.warn("⏳ TfL {} on attempt {}; retrying in {}ms", e.getStatusCode().value(), attempt + 1, tflRetryWaitsMs[attempt]);
                try {
                    Thread.sleep(tflRetryWaitsMs[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private Set<String> fetchNaptanIdsFromRouteSequence(String lineId, String direction) {
        try {
            Map<String, Object> routeSeq = withTflRetry(() -> tflApiClient.getRouteSequence(lineId, direction));
            if (routeSeq == null)
                return null; // no answer: unknown, not "calls nowhere"

            List<Map<String, Object>> orderedRoutes = (List<Map<String, Object>>) routeSeq.get("orderedLineRoutes");
            if (orderedRoutes == null)
                return Collections.emptySet();

            Set<String> naptanIds = new HashSet<>();
            for (Map<String, Object> route : orderedRoutes) {
                List<String> ids = (List<String>) route.get("naptanIds");
                if (ids != null) {
                    naptanIds.addAll(ids);
                }
            }
            return naptanIds;
        } catch (Exception e) {
            log.warn("⚠️ Failed to fetch {} route sequence for line {}: {}", direction, lineId, e.getMessage());
            return null;
        }
    }

    private void updateStationInBatch(Map<String, Object> sp, String lineId, String modeName,
            Set<String> inboundIds, Set<String> outboundIds, Map<String, Station> freshMap,
            Map<String, Station> existingStations, Set<String> seenPairs) {

        String stopType = (String) sp.get("stopType");
        String naptanId = (String) sp.get("naptanId");

        boolean onRoute = inboundIds.contains(naptanId) || outboundIds.contains(naptanId);
        if (!com.stationly.backend.util.TflUtils.isExpectedStopType(modeName, stopType, onRoute)) {
            return;
        }

        // We use compute to atomically update the FRESH map.
        // We initialize fresh entry with existing state if available, OR new if not.
        // BUT careful: if other threads updating same station, we want to merge.
        // Since we are iterating lines in parallel, same station can be hit by multiple
        // lines.
        // compute is good for this.

        freshMap.compute(naptanId, (key, currentFresh) -> {
            if (currentFresh == null) {
                // If not in fresh map, try to clone from existing or create new
                Station existing = existingStations.get(key);
                if (existing != null) {
                    // Start with deep copy of existing to preserve other modes
                    // Deep copy by serialization or manual builder. Manual is cheaper here given
                    // structure.
                    currentFresh = deepCopyStation(existing);
                } else {
                    currentFresh = Station.builder()
                            .naptanId(naptanId)
                            .modes(new HashMap<>())
                            .searchKeys(new ArrayList<>())
                            .build();
                }
            }
            // Now merge current line info into currentFresh
            mergeLineInfoIntoStation(currentFresh, sp, lineId, modeName, inboundIds, outboundIds, seenPairs);
            return currentFresh;
        });
    }

    private Station deepCopyStation(Station s) {
        // Poor man's deep copy for known structure
        Station.StationBuilder b = Station.builder()
                .naptanId(s.getNaptanId())
                .commonName(s.getCommonName())
                .lat(s.getLat())
                .lon(s.getLon())
                .geoHash(s.getGeoHash())
                .stopType(s.getStopType())
                .indicator(s.getIndicator())
                .stopLetter(s.getStopLetter())
                .lastUpdatedTime(s.getLastUpdatedTime())
                .icsCode(s.getIcsCode())
                .towards(s.getTowards())
                .compassPoint(s.getCompassPoint())
                .stationNaptan(s.getStationNaptan());

        // Copy Modes deeply
        Map<String, Station.ModeGroup> newModes = new HashMap<>();
        if (s.getModes() != null) {
            for (Map.Entry<String, Station.ModeGroup> entry : s.getModes().entrySet()) {
                Station.ModeGroup oldMg = entry.getValue();
                // Copy lines
                Map<String, Station.LineDetails> newLines = new HashMap<>();
                if (oldMg.getLines() != null) {
                    for (Map.Entry<String, Station.LineDetails> lineEntry : oldMg.getLines().entrySet()) {
                        Station.LineDetails oldLd = lineEntry.getValue();
                        newLines.put(lineEntry.getKey(), Station.LineDetails.builder()
                                .id(oldLd.getId())
                                .name(oldLd.getName())
                                .directions(new ArrayList<>(oldLd.getDirections()))
                                .build());
                    }
                }
                newModes.put(entry.getKey(), Station.ModeGroup.builder()
                        .modeName(oldMg.getModeName())
                        .lines(newLines)
                        .build());
            }
        }
        b.modes(newModes);
        b.searchKeys(new ArrayList<>(s.getSearchKeys()));
        return b.build();
    }

    private void mergeLineInfoIntoStation(Station station, Map<String, Object> sp, String lineId, String modeName,
            Set<String> inboundIds, Set<String> outboundIds, Set<String> seenPairs) {
        // Update core fields (Always take latest from TfL)
        station.setCommonName((String) sp.get("commonName"));
        station.setLat((Double) sp.get("lat"));
        station.setLon((Double) sp.get("lon"));
        station.setStopType((String) sp.get("stopType"));
        station.setGeoHash(GeoHash.geoHashStringWithCharacterPrecision(station.getLat(), station.getLon(), 9));
        // Epoch millis (was LocalDateTime.now() ISO — the no-Z/nanosecond bug).
        station.setLastUpdatedTime(TimeUtils.nowMs());

        // Extract optional fields from TfL response
        station.setIndicator((String) sp.get("indicator"));
        station.setStopLetter((String) sp.get("stopLetter"));
        station.setIcsCode((String) sp.get("icsCode"));
        station.setTowards((String) sp.get("towards"));
        station.setCompassPoint((String) sp.get("compassPoint"));
        station.setStationNaptan((String) sp.get("stationNaptan"));

        // Update Mode Group
        Station.ModeGroup modeGroup = station.getModes().computeIfAbsent(modeName, k -> Station.ModeGroup.builder()
                .modeName(modeName)
                .lines(new HashMap<>())
                .build());

        // Line Details
        Station.LineDetails lineDetails = modeGroup.getLines().computeIfAbsent(lineId,
                k -> Station.LineDetails.builder()
                        .id(lineId)
                        .name(lineId)
                        .directions(new ArrayList<>())
                        .build());

        // Directions. On a clean line, the first time this run reaches the stop
        // the old directions go: TfL's answer replaces them, not adds to them.
        if (seenPairs != null && seenPairs.add(station.getNaptanId() + "|" + lineId)) {
            lineDetails.getDirections().clear();
        }
        if (inboundIds.contains(station.getNaptanId()) && !lineDetails.getDirections().contains("inbound"))
            lineDetails.getDirections().add("inbound");
        if (outboundIds.contains(station.getNaptanId()) && !lineDetails.getDirections().contains("outbound"))
            lineDetails.getDirections().add("outbound");

        generateSearchKeys(station);
    }

    /**
     * After a full mode sync: remove from each stop the lines of [modeName]
     * that no longer call there.
     *
     * A line is removed from a stop when
     *   - it is a clean line this run (TfL answered in full) and the stop was
     *     not on it, or
     *   - TfL no longer runs it at all (not in [currentLines]).
     * Lines TfL failed to answer for are left alone, and if fewer than half
     * the lines came back clean nothing is removed (a TfL bad day must not
     * empty the map). A stop left with no lines of the mode loses the mode;
     * the document stays, so saved boards keep working.
     *
     * Changed stops not already in [freshMap] are put there, so the normal
     * diff saves them.
     */
    void pruneGoneLines(String modeName, Set<String> currentLines, Set<String> cleanLines,
            Set<String> seenPairs, Map<String, Station> freshMap, Map<String, Station> existingStations) {
        if (currentLines.isEmpty() || cleanLines.size() * 2 < currentLines.size()) {
            log.warn("⚠️ [{}] Only {}/{} lines answered in full; not removing any lines from stops",
                    modeName, cleanLines.size(), currentLines.size());
            return;
        }
        Set<String> ids = new HashSet<>(existingStations.keySet());
        ids.addAll(freshMap.keySet());
        int removed = 0, stops = 0;
        for (String id : ids) {
            Station s = freshMap.get(id);
            boolean fromExisting = s == null;
            if (fromExisting) s = existingStations.get(id);
            if (s == null || s.getModes() == null) continue;
            Station.ModeGroup mg = s.getModes().get(modeName);
            if (mg == null || mg.getLines() == null) continue;
            List<String> gone = new ArrayList<>();
            for (String line : mg.getLines().keySet()) {
                boolean notRun = !currentLines.contains(line);
                boolean notHere = cleanLines.contains(line) && !seenPairs.contains(id + "|" + line);
                if (notRun || notHere) gone.add(line);
            }
            if (gone.isEmpty()) continue;
            if (fromExisting) {
                s = deepCopyStation(s);
                mg = s.getModes().get(modeName);
            }
            for (String line : gone) mg.getLines().remove(line);
            if (mg.getLines().isEmpty()) s.getModes().remove(modeName);
            generateSearchKeys(s);
            s.setLastUpdatedTime(TimeUtils.nowMs());
            freshMap.put(id, s);
            removed += gone.size();
            stops++;
        }
        log.info("🧹 [{}] Removed {} lines no longer calling, across {} stops", modeName, removed, stops);
    }

    private Map<String, Station> getSavedStations(String modeName, String lineId) {
        List<Station> stations;

        if (lineId != null) {
            // If we are syncing a specific line, just get stations for that line
            log.info("🔎 Fetching stations for lineId: {} from SQLite", lineId);
            stations = localDatabaseService.getStationsBySearchKey(lineId);
        } else if ("bus".equalsIgnoreCase(modeName) || "tram".equalsIgnoreCase(modeName)) {
            // For bus/tram, fetching ALL is too heavy (20k+). Fetch only for this mode.
            log.info("🔎 Fetching stations for mode: {} (Optimized fetch) from SQLite", modeName);
            stations = localDatabaseService.getStationsBySearchKey(modeName);
        } else {
            // For Tube/DLR/Rail, fetch EVERYTHING EXCEPT buses
            log.info("🔎 Fetching all stations EXCEPT buses (Safe fetch for {}) from SQLite", modeName);
            stations = localDatabaseService.getStationsExceptStopType("NaptanPublicBusCoachTram");
        }

        return stations.stream()
                .collect(Collectors.toMap(Station::getNaptanId, s -> s, (s1, s2) -> s1));
    }

    private void generateSearchKeys(Station station) {
        Set<String> keys = new HashSet<>();

        // Iterate over Modes
        for (Map.Entry<String, Station.ModeGroup> modeEntry : station.getModes().entrySet()) {
            String modeName = modeEntry.getKey();
            Station.ModeGroup modeGroup = modeEntry.getValue();

            keys.add(modeName); // mode

            // Iterate over Lines within Mode
            for (Map.Entry<String, Station.LineDetails> lineEntry : modeGroup.getLines().entrySet()) {
                String lineId = lineEntry.getKey();
                Station.LineDetails details = lineEntry.getValue();

                keys.add(lineId); // lineId
                keys.add(modeName + "_" + lineId); // mode_lineId

                for (String dir : details.getDirections()) {
                    keys.add(lineId + "_" + dir); // lineId_direction
                    keys.add(modeName + "_" + lineId + "_" + dir); // mode_lineId_direction
                }
            }
        }

        station.setSearchKeys(new ArrayList<>(keys));
    }
}
