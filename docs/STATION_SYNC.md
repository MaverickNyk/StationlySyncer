# Station sync: keeping stops in step with TfL

Full story, with the staging numbers, is in the backend repo: `docs/BUS_DIRECTIONS.md`.

## What it does

- **When:** `StationSyncScheduler` runs `StationService.syncStationsByMode` for each mode in `tfl.transport.modes`, on `station.sync.cron`.
  - The default is weekly: `0 0 2 ? * MON`.
  - `STATION_SYNC_CRON` in `/etc/stationly/<env>.env` would override it. Leave it unset so the default applies everywhere.
  - Prod: `deploy-prod.yml` rewrites `prod.env` as a comment-only file on every deploy, and copies `application.properties` from the repo. So prod uses this default, with no server step.
  - Staging: its monthly override (`MON#1`) was removed on 2026-12-04. A backup is at `/etc/stationly/staging.env.bak-cron-20261204`.
- **For each line of the mode:**
  - Get the line's stops: `/Line/{id}/StopPoints`. Bus keeps:
    - `NaptanPublicBusCoachTram`;
    - `NaptanCoachBay` (bus-station stands);
    - `NaptanRailAccessArea`, but only when the route's stop order includes the stop. TfL types some real bus stops this way, such as Sunny Way and Aldgate Station.
  - Get both route sequences.
  - Set each stop's directions for the line.
- **Saving:** only stops that changed are written (`hasStationChanged`).

## Rules added on 2026-12-04

1. **A line that answered in full is rebuilt, not added to.**
   - "In full" means TfL returned the stop list and both sequences. A sequence that fails now comes back as `null` rather than an empty set.
   - For such a line, each stop's directions for it are cleared the first time the run reaches the stop, then set from TfL.
2. **`pruneGoneLines`** removes a line from a stop if either:
   - it answered in full and the stop wasn't on it, or
   - TfL no longer runs it.
3. **Safety rules:**
   - Lines TfL failed on are untouched.
   - If fewer than half the mode's lines answered in full, nothing is removed.
   - A stop left with no lines of the mode loses that mode, and with it its search keys. Its document stays, so saved boards keep working.
4. **`syncLine`** (a single line) still only adds.

## Why

The sync used to start from the saved stop and only ever add. Stops kept routes TfL had moved months before, and the app offered routes with nothing to board. Bus-station stands were dropped by the stop-type filter, so where a route leaves a bus station, only the stand where it finishes was known.

## TfL limits

- A full sync is a few thousand TfL calls. It shares TfL's per-key limit with the backend.
- On 2026-12-04, TfL refused 94 calls (429) during one staging run, and 93 routes went unrefreshed.
- `withTflRetry` now retries 429 and 5xx after 5s, 15s and 30s. Other errors (such as 404) are not retried.
- A route that still fails is left exactly as it was, and is never pruned.

