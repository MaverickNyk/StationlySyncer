package com.stationly.backend.nationalrail.live;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * STAGING ONLY ({@code nationalrail.live.source=fixture}): replays the sample
 * boards in {@code nationalrail/fixtures/<crs>-board.json} (London Waterloo,
 * London Paddington) with every clock time moved forward by the whole minutes
 * between when they were made and now (back or forward). The pipeline from here on (transform, change
 * detection, FCM, live stream, backend cache, apps) is the real one, so it can
 * be tested end to end on a night with no trains. The boards are constructed,
 * not recorded (test resources README).
 *
 * <p>Any other CRS returns null: nothing is invented for it.
 */
@Slf4j
@Component
public class FixtureRailSource implements RailBoardSource {

    private static final Pattern CLOCK = Pattern.compile("^(\\d{1,2}):(\\d{2})$");
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final Clock clock;

    public FixtureRailSource() { this(Clock.systemUTC()); }

    FixtureRailSource(Clock clock) { this.clock = clock; }

    @Override public String name() { return "fixture"; }

    @Override public boolean ready() { return true; }

    @Override
    public LdbwsBoard fetch(String crs) throws RailFetchException {
        String path = "/nationalrail/fixtures/" + crs.toLowerCase() + "-board.json";
        try (InputStream in = getClass().getResourceAsStream(path)) {
            if (in == null) return null;
            LdbwsBoard board = mapper.readValue(in, LdbwsBoard.class);
            return shifted(board, clock.instant());
        } catch (Exception e) {
            throw new RailFetchException(RailFetchException.Kind.BAD_RESPONSE, crs + ": fixture unreadable");
        }
    }

    /** The board as if generated within the last minute: every HH:MM moved by the same whole minutes. */
    static LdbwsBoard shifted(LdbwsBoard board, Instant now) {
        Instant generated = OffsetDateTime.parse(board.getGeneratedAt()).toInstant();
        // Either way: a recording stamped later than now (wat-board.json is 23:31)
        // moves BACK. Floor, so the new generatedAt is never in the future.
        long minutes = Math.floorDiv(now.toEpochMilli() - generated.toEpochMilli(), 60_000L);
        board.setGeneratedAt(OffsetDateTime.ofInstant(generated.plusSeconds(minutes * 60), ZoneOffset.UTC).toString());
        for (List<LdbwsBoard.Service> list : List.of(nz(board.getTrainServices()), nz(board.getBusServices()), nz(board.getFerryServices()))) {
            for (LdbwsBoard.Service s : list) {
                shift(s::getStd, s::setStd, minutes);
                shift(s::getEtd, s::setEtd, minutes);
                if (s.getSubsequentCallingPoints() == null) continue;
                for (LdbwsBoard.CallingPointList cpl : s.getSubsequentCallingPoints()) {
                    if (cpl.getCallingPoint() == null) continue;
                    for (LdbwsBoard.CallingPoint cp : cpl.getCallingPoint()) {
                        shift(cp::getSt, cp::setSt, minutes);
                        shift(cp::getEt, cp::setEt, minutes);
                    }
                }
            }
        }
        return board;
    }

    private static <T> List<T> nz(List<T> l) { return l == null ? List.of() : l; }

    /** "HH:MM" moves; "On time", "Delayed", "Cancelled" and the "*" suffix stay as they are. */
    private static void shift(Supplier<String> get, Consumer<String> set, long minutes) {
        String v = get.get();
        if (v == null) return;
        String raw = v.trim();
        boolean star = raw.endsWith("*");
        String core = star ? raw.substring(0, raw.length() - 1).trim() : raw;
        Matcher m = CLOCK.matcher(core);
        if (!m.matches()) return;
        int total = (int) Math.floorMod(Integer.parseInt(m.group(1)) * 60L + Integer.parseInt(m.group(2)) + minutes, 1440L);
        set.accept(String.format("%02d:%02d", total / 60, total % 60) + (star ? "*" : ""));
    }
}
