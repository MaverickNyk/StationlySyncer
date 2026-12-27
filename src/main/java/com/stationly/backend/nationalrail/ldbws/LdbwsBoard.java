package com.stationly.backend.nationalrail.ldbws;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;

/**
 * LDBWS {@code GetDepBoardWithDetails} response (Rail Data Marketplace REST JSON).
 * Only the fields the transform reads; everything else is ignored, so a new
 * field from Darwin never breaks parsing. Contract: stationly-backend
 * docs/national-rail/CONTRACT.md §4.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class LdbwsBoard {
    private String generatedAt;
    private String locationName;
    private String crs;
    private Boolean areServicesAvailable;
    private List<Message> nrccMessages;
    private List<Service> trainServices;
    private List<Service> busServices;
    private List<Service> ferryServices;

    /**
     * Not LDBWS's: every train due before this is on the board. Set by the
     * source that looked that far ({@code LdbwsRestSource}), null when the list
     * was cut short and what follows its last train is not known.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.Instant coversUntil;

    /**
     * Not LDBWS's: only the first ten trains, the full list failing for a while
     * ({@code LdbwsRestSource}). The payload then says {@code trimmed}, so the
     * backend and the apps keep the trains they hold after these, instead of
     * taking ten as the whole board (PR #94 re-review, P1).
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean partial;

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Message {
        @JsonProperty("Value")
        private String value;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Location {
        private String locationName;
        private String crs;
        private String via;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CallingPoint {
        private String locationName;
        private String crs;
        private String st;
        private String et;
        private String at;
        private Boolean isCancelled;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CallingPointList {
        private List<CallingPoint> callingPoint;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Service {
        private String std;
        private String etd;
        private String platform;
        private String operator;
        private String operatorCode;
        private Boolean isCircularRoute;
        private Boolean isCancelled;
        private String serviceType;
        private Integer length;
        private String cancelReason;
        private String delayReason;
        @JsonProperty("serviceID")
        private String serviceId;
        private List<Location> destination;
        private List<CallingPointList> subsequentCallingPoints;
    }
}
