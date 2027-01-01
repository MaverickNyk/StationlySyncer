# `nationalrail/live/`: live National Rail boards (the part that runs)

The Syncer's live path for National Rail, built in December 2026 and running
on staging. It polls National Rail's live departures service for stations
people have saved and publishes changed boards exactly the way TfL boards go
out. Whole picture: stationly-backend `docs/national-rail/HANDOVER.md`.

## Principles

- **Same pipeline as TfL.** Same subscription list
  (`metadata/subscribed_stations`), same change detection, same FCM topic
  (`Station_<id>`), same live stream to the backend. Nothing rail-specific
  downstream, so the apps treat a rail board like any other.
- **Only what people watch.** Nobody watching a station means no calls.
- **The quota is the constraint.** National Rail allows light automated use up
  to 5,000 calls an hour; this path keeps under `nationalrail.live.calls-per-hour`
  (3,500) and the backend's own fetches and the website take some of the rest.
- **Never invent a board.** A failed fetch publishes nothing; the app keeps
  what it had and labels its age.
- **National Rail trains only** (owner, 2027-01-01). Overground, Elizabeth
  line and Tube trains in National Rail's feed are left off rail boards; they
  are on TfL's boards. Backend `docs/national-rail/CONTRACT.md` §4.1. A full
  board holding them gets the plain board too (`MORE_ROWS`, 40 rows, TfL's
  among them: two hours at Abbey Wood, less at a big station at the peak); a
  quiet one fills up from the two hours after with its own trains only
  (`withLater`; backend PR #219 review).

## Files

| File | What it does | Why / decisions |
|---|---|---|
| `NationalRailLivePoller.java` | Every `interval-ms` (30 s): picks stations, fetches up to `max-per-cycle` (20) boards, four at a time, transforms, change-detects, publishes; an unchanged board goes to phones again after `phone-heartbeat-ms` (15 min) | One cycle at a time (a slow cycle is skipped, not stacked). Off unless `nationalrail.live.enabled=true`, and paused while the master switch is off; when it comes back on every board goes out at once, because the backend dropped what it held. |
| `RailCheckSchedule.java` | When each station is next checked: every 2 min to start, x1.5 per unchanged check up to 10 min (30 with no trains on the board), back to 2 on any change | Owner, 2026-12-26: "trains are not like TfL". At a fixed 30 s, 23 watched stations used the whole licence. Failures retry after 2 min; boards cut or refused at the gateway stay due |
| `RailPollPlan.java` | Which stations this cycle, at most `max-per-cycle` | Late or refused boards go first, but take at most half the budget so a slow spell can't starve the rest; rotation, because a fixed order cut the same boards every cycle (code review 2026-12-22). |
| `RailBoardSource.java` | Interface: where a board comes from | So staging can replay fixtures with the real pipeline. |
| `LdbwsRestSource.java` | The real source: `GET …/GetDepBoardWithDetails/<CRS>` with `x-apikey` | At most 10 rows with details (the product's ceiling). One retry for a timeout, a 5xx, or a 429 naming the gateway's spike arrest (after 2 to 3 s; that refusal hits every consumer at once). Never retries other 429s. Hourly ceiling enforced in `take`. Busy stations need a second call for more trains. A full board holding TfL's own trains (`ldbws/TflRunTrains`) gets that second call too (2027-01-01): the transform leaves those rows out, so Abbey Wood's ten were five. Busy and quiet are judged on every row, TfL's included. |
| `FixtureRailSource.java` | Staging only: replays recorded Waterloo and Paddington boards, times shifted to now | End-to-end testing before the key existed; any other station returns nothing rather than invented data. |
| `RailStops.java` | Keeps each train's calling points as first seen | LDBWS gives stops for 10 trains a call; at Waterloo that's 10 minutes of the board, so "calling at Woking" missed trains (2026-12-17). Stops are timetable, so kept; live estimates never are. Never looks up a TfL train's stops (it is left off the board). |
| `RailFcmTrim.java` | Trims a copy for FCM's 4 KB cap | A rail train is about 370 bytes, so full boards can exceed it and `FcmService` does no size check. Drops the latest trains first, then station messages to one short one; the stream and backend get the full board. Trains placed only by their stops (Eurostar) keep them. |
| `RailFanOut.java`, `RailPublisher.java` | Sends to FCM, then the live stream | The same two consumers, same order, as TfL. A stream failure doesn't stop FCM. |
| `RailSwitch.java` | Follows the backend's `nationalRail.enabled` | One Firestore listener on `app_config/feature_flags`, so switching off in the admin stops calls within a cycle with no deploy; that's what saves the quota. Two layers: the env/property floor and the live value. A slow Firestore never stops the Syncer. And the backend's own answer, which fails closed: until the backend says it takes rail boards (asked at startup, then once a minute while the answer is no), nothing is fetched, so rail needs the live stream to the backend. A reply with `railPending: true` (a backend worker that has not read its flags since it started) keeps the last answer, and with none yet asks again in 10 seconds (PR #208 review). |
| `RailCrsIndex.java` | CRS to station id, bundled `resources/nationalrail/rail-crs-index.json` | Generated by the backend's `makeRailCrsIndex.ts` from the same source as the station seed; a backend test fails if this copy drifts. Rebuild it whenever the station list changes. |
| `RailFetchException.java` | Why a fetch failed and what to do | 401/403 stop the cycle (retrying can't help); a quota 429 pauses; others count as failures. |

## Settings (`application*.properties`)

`nationalrail.live.enabled`, `.source` (`ldbws` or `fixture`), `.api-key`,
`.ldbws-url`, `.interval-ms` (30000: how often the poller looks for stations
that are due, not how often each is checked), `.check-min-ms` (120000),
`.check-max-ms` (600000), `.check-quiet-max-ms` (1800000), `.check-growth`
(1.5), `.phone-heartbeat-ms` (900000), `.max-per-cycle` (20), `.calls-per-hour`
(3500). Code defaults only, not in the properties files: `.rows` (10, the
product's most with stops) and `.time-window` (120 minutes). Never print the key.

**What goes out (2026-12-26).** Every check goes to the backend's live stream
(internal; it keeps the backend's copy and open apps current). To phones (FCM)
only a board that changed, or an unchanged one 15 minutes after it last went.
The backend still fetches a board itself when someone asks and its copy is over
2.5 minutes old (owner: "fine to fetch eagerly when a user asks"). The apps
keep a rail status 25 minutes and colour a rail board's "ago" grey at 15, red
at 40 (`BoardPolicy.railFreshMs`, `railStaleMs`).

## Production

Off in production until two GitHub secrets exist in the Syncer repo's
`production` environment: `NATIONALRAIL_LIVE_ENABLED` (`true`) and
`NATIONALRAIL_LIVE_API_KEY` (a production key, separate from staging's: the
5,000-an-hour limit is per key). `deploy-prod.yml` passes them to its settings
merge, which writes `nationalrail.live.enabled` and `.api-key` into the server's
`~/config/application.properties`; absent, they are skipped and the defaults
(off) stay. Everything else uses the defaults, as on staging. Never edit the
server by hand: every deploy rewrites that file. With rail off the Syncer makes
no National Rail calls; the only production changes are the ingest pool's idle
limit and one listener on `app_config/feature_flags`. Order and the rest of the
rollout: backend `docs/national-rail/OPERATIONS.md`.

## Reading the log (`[NR]` lines)

One line a cycle, every 30 s, when a board was due:

```
🚆 [NR] Cycle #20 | 5 due of 5 | 5 checked | 0 to phones | 0 failed | source=ldbws | calls today=30 | last hour=30
```

| Part | Means |
|---|---|
| `5 due of 5` | Rail stations whose check had come, of the saved rail stations (TfL stations on the same list are not counted) |
| `checked` | Boards fetched and built this cycle; each went to the backend |
| `to phones` | Of those, sent by FCM: changed, or unchanged for 15 minutes |
| `failed` | Not fetched or not built; a failed board is tried again in 2 minutes |
| `calls today`, `last hour` | Calls to National Rail; the ceiling is `calls-per-hour` (3,500) |
| `spike arrests asked again today` | Only when non-zero: brief gateway refusals that were retried once |

No line at all: nothing was due (normal between checks), the backend's switch
is off, or the source has no key. Other `[NR]` lines: `Backing off for Ns more`
(a refusal or the hourly ceiling), `LDBWS refused the key` (at most every few
minutes, calls stop for 10), `not back within 45s: cut` (fetched first next
cycle), and at start-up `Live boards ON | ... checks every 120s, up to 600s`
or `Live boards OFF`.

## Tests

`src/test/java/com/stationly/backend/nationalrail/` (live and ldbws), run by
`mvn -q package`. Golden files in `src/test/resources/nationalrail/` are shared
with the backend.
