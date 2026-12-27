# `nationalrail/`: National Rail in the Syncer

Whole picture across every repo: stationly-backend
`docs/national-rail/HANDOVER.md`. Plan of record: `docs/NATIONAL_RAIL_V2_PLAN.md`.

## What is here (2026-12-26)

| Folder | What | README |
|---|---|---|
| `live/` | Polls National Rail's live departures (LDBWS) for saved stations, each on its own schedule (every 2 min, backing off to 10, 30 with no trains), and publishes through the TfL pipeline (change detection, `FcmService`, `LiveStreamPublisher`). Running on staging. | `live/README.md` |
| `ldbws/` | The LDBWS board's shape and the transform into our board payload (twin of the backend's, both checked against the same golden files). | `ldbws/README.md` |

Off unless `nationalrail.live.enabled=true`, and stopped while the backend's
`nationalRail.enabled` flag is off (`live/RailSwitch`).

## Push Port: parked, code removed (2026-12-26)

**What it was.** In July 2026 this package also held a local Darwin mirror (36
files in `client/`, `config/`, `dto/`, `model/`, `policy/`, `repository/`,
`scheduler/`, `service/`, `util/`, about 2,370 lines, behind
`nationalrail.enabled`, never switched on). Design: load Darwin's daily
timetable into a SQLite mirror at 03:00, apply the Push Port's live changes
(Kafka, JSON, Darwin v17) to it all day, and compute every station's board
locally with a SQL query, so the cost would not grow with the number of
stations watched.

**Why it was removed** (owner, 2026-12-26: "delete it for now but document
it"). It was never finished and nothing ran it: its four National Rail
connections (timetable file, Push Port, reference data, LDBWS) were stubs, it
had a known bug (below), and it no longer matched the pipeline the live path
uses. Kept, it was code to read and maintain that could be mistaken for
something live. Also removed with it: its settings (`nationalrail.enabled`,
`nationalrail.sqlite.*`, `.timetable.*`, `.reference.*`, `.board.*`,
`.debounce.*`, `.heartbeat.*`, `darwin.*`), the `spring-kafka` dependency it
alone needed, and the unused `Station.crs` field it added. `pom.xml` and
`Station.java` are now as on `main`.

**Why polling was chosen first** (`docs/NATIONAL_RAIL_V2_PLAN.md` §4, owner
decision 2026-12-11). LDBWS gives the finished board the station screens show;
the Push Port gives raw train events, so we would build boards ourselves
(daily timetable, splits and joins, circular services, platform rules,
replacement buses, formations), weeks of work with the risk of a board that
disagrees with the station's. Polling was a small job and is enough at first.

**When to build it.** Sooner for busy stations than quiet ones. A quiet
station backs off to a check every 10 to 30 minutes and costs a few calls an
hour; a busy one changes at almost every 2-minute check and each check is 3 to
5 calls (the detailed list, the full list, up to three stop lookups), so 90 to
150 calls an hour. The Syncer's ceiling is 3,500 an hour (the licence allows
5,000 for everything: backend `docs/national-rail/OPERATIONS.md`, "Quota"), so
about 25 to 40 busy stations, or a few hundred mostly quiet ones, reach it
(PR #94 review). Build it when watched busy stations near 25, or sooner if
per-train alerts are wanted. It needs the owner's Push Port subscription on the Rail Data
Marketplace.

**Where to find it.** Commit `1b8b349` on this branch ("feat(national-rail):
Darwin mirror module"): `git show 1b8b349 --stat`, and its README with the full
design (`git show 1b8b349:src/main/java/com/stationly/backend/nationalrail/README.md`).
Research and measurements: `docs/NATIONAL_RAIL_DARWIN_HANDOVER.md` (kept).

**What is worth reusing, and what is not.**
- Worth a look: the SQLite mirror's tables and board query
  (`NationalRailScheduleRepositoryImpl`), the timetable loader's day rollover
  (`NationalRailTimetableServiceImpl`), the debounced per-station rebuild
  (`NationalRailRefreshDebouncer`), the TIPLOC to CRS mapping.
- Redo: delivery. It had its own push notifier; it must publish through the
  live path's `RailFanOut` (FCM, then the live stream) and the board payload of
  `ldbws/RailStationPayload`, so the apps cannot tell the two sources apart.
- **Known bug, fix if reused** (Syncer code review, 2026-12-22): the delta
  applier turned every call time into a timestamp on the service's start date,
  so on a service that started the day before, a call after midnight landed 24
  hours early and dropped off the board; the board query also asked only
  today's service date. Fix: the loader's day rollover in the delta paths, and
  query today and yesterday by effective time.
