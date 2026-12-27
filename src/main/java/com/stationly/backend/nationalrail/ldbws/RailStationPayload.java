package com.stationly.backend.nationalrail.ldbws;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * A National Rail station payload: the same envelope as TfL's
 * {@code StationPredictions} ({@code id, name, lut, lines}) plus station
 * {@code messages} and how far ahead it looked. Published through the same change detection, FCM and live
 * stream as TfL boards.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "name", "lut", "lines", "messages", "coversUntil", "trimmed"})
public class RailStationPayload {
    private String id;
    private String name;
    private String lut;
    private Map<String, Line> lines;
    private List<Message> messages;
    /**
     * Every train due before this is here; null when the list was cut short.
     * What lets the app say "No more trains tonight" and mean it.
     */
    private String coversUntil;
    /**
     * True on a copy cut down to fit FCM ({@code RailFcmTrim}): stops dropped,
     * maybe the later trains too. The app then refreshes the head of the board
     * it holds and keeps the rest, instead of taking this as the whole board.
     * Also true on a board that is only its first ten trains, its full list
     * failing ({@code LdbwsBoard.partial}): the backend joins it to the board it
     * holds. Absent on a whole board.
     */
    private Boolean trimmed;

    @Data
    @JsonPropertyOrder({"id", "name", "dirs"})
    public static class Line {
        private final String id;
        private final String name;
        private final Map<String, Dir> dirs;
    }

    @Data
    public static class Dir {
        private final List<RailPredictionItem> preds;
    }

    @Data
    public static class Message {
        private final String text;
    }
}
