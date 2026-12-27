package com.stationly.backend.nationalrail.live;

import com.stationly.backend.nationalrail.ldbws.LdbwsBoard;

/** Where a station's live departure board comes from: LDBWS, or recorded fixtures on staging. */
public interface RailBoardSource {

    /** Short name for logs and config ({@code nationalrail.live.source}). */
    String name();

    /** Whether it can be called at all (an LDBWS source with no key cannot). */
    boolean ready();

    /** The board for one CRS. Null when the source has nothing for it. */
    LdbwsBoard fetch(String crs) throws RailFetchException;
}
