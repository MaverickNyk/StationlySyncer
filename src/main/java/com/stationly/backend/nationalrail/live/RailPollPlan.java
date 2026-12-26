package com.stationly.backend.nationalrail.live;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which subscribed rail stations to fetch this cycle. Same idea as the TfL
 * departure-board budget: at most {@code budget} per cycle, rotating so every
 * station is reached in turn when there are more than that, and boards not
 * used last cycle go first. Not thread safe; one poller owns one plan.
 */
public final class RailPollPlan {

    private int cursor = 0;
    /** Asked for last cycle and not back in time, or stopped after a 429. */
    private final Set<String> late = new LinkedHashSet<>();

    /**
     * @return up to {@code budget} rail ids (those with a CRS) from
     *     {@code subscribed}: those {@link #late} first, then in turn. In a
     *     fixed order the same boards came last every cycle and were the ones
     *     cut every time (Syncer code review, 2026-12-22). Over the budget,
     *     late boards take at most half of it, so a slow spell cannot stop the
     *     rest being reached.
     */
    public List<String> next(Collection<String> subscribed, RailCrsIndex index, int budget) {
        List<String> rail = new ArrayList<>();
        for (String id : new TreeSet<>(subscribed)) {
            if (id != null && id.startsWith("9100") && index.crsFor(id) != null) rail.add(id);
        }
        List<String> first = new ArrayList<>();
        for (String id : late) if (rail.contains(id)) first.add(id);
        late.clear();
        if (rail.size() <= budget) {
            cursor = 0;
            List<String> out = new ArrayList<>(first);
            for (String id : rail) if (!first.contains(id)) out.add(id);
            return out;
        }
        if (first.size() > budget / 2) first = new ArrayList<>(first.subList(0, budget / 2));
        List<String> out = new ArrayList<>(first);
        int start = cursor % rail.size();
        int walked = 0;
        while (out.size() < budget && walked < rail.size()) {
            String id = rail.get((start + walked) % rail.size());
            walked++;
            if (!out.contains(id)) out.add(id);
        }
        cursor = (start + walked) % rail.size();
        return out;
    }

    /** Boards that were asked for and not used: they go first next cycle. */
    public void late(Collection<String> ids) {
        late.addAll(ids);
    }
}
