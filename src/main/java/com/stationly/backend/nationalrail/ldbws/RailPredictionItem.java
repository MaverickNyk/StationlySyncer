package com.stationly.backend.nationalrail.ldbws;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Data;

import java.util.List;

/**
 * One National Rail departure on the wire (CONTRACT.md §4). The first four
 * fields keep their TfL meaning so older code degrades; the rest are additive
 * and omitted when empty. Field-for-field the TypeScript {@code RailPredictionItem}.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"destId", "displayName", "platform", "eta", "std", "status", "expected", "uncertain", "reason",
        "operator", "operatorCode", "coaches", "serviceType", "callsAt", "stops", "destinations", "lineHint", "circular", "serviceId"})
public class RailPredictionItem {
    private String destId;
    private String displayName;
    private String platform;
    private String eta;
    private String std;
    private String status;
    private String expected;
    private Boolean uncertain;
    private String reason;
    private String operator;
    private String operatorCode;
    private Integer coaches;
    private String serviceType;
    private List<String> callsAt;
    /** Every later stop as Darwin gave it (see the TS twin's RailStop). FCM drops it first. */
    private List<Stop> stops;
    private List<Dest> destinations;
    /**
     * Not set since 2027-01-01: it marked an Elizabeth line or Overground
     * train, and those are no longer on rail boards (TflRunTrains). Kept
     * because apps in the stores read it, as absent.
     */
    private String lineHint;
    private Boolean circular;
    private String serviceId;

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonPropertyOrder({"name", "id", "st", "et", "at", "cancelled"})
    public static class Stop {
        private String name;
        /** Our station id for the stop, when we know the CRS (filter chips use it). */
        private String id;
        private String st;
        private String et;
        private String at;
        private Boolean cancelled;
    }

    @Data
    @JsonPropertyOrder({"id", "name"})
    public static class Dest {
        private final String id;
        private final String name;
    }
}
