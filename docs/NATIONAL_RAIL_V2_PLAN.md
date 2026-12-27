# National Rail: plan of record (v2)

| | |
|---|---|
| **Date** | 2026-12-11 |
| **Status** | Research and plan only. No v2 code written. Nothing in production. Staging still has the July test data (`modes/national-rail`, `lines/national-rail`, 9 station docs) |
| **Branches** | `dev_national_rail_integration` in `stationly-backend` and `StationlySyncer`, both rebased onto `main` on 2026-12-11. This file is identical in both repos |
| **Supersedes** | The delivery and selection parts of `stationly-backend/docs/NATIONAL_RAIL_HANDOVER.md` (2026-07-25) and `StationlySyncer/docs/NATIONAL_RAIL_DARWIN_HANDOVER.md` (2026-07-25). Their data research (station list, identifiers, Darwin file facts, measurements) still stands |
| **Wireframes** | Canvas: <https://claude.ai/artifact/MWn6tTdP42ge4yvzG9QB4w> (private to the owner). Source files: `docs/national-rail/wireframes/` in stationly-backend (removed from the Syncer 2026-12-26) |

Reviews the July work against the current app, backend and Syncer, and says what to
keep, what to drop and what is missing.

Short version: the July **station data is good and reusable**. The July **delivery
design is obsolete**, and July **never looked at the board, the widget, alerts or
line-level features**, which is where National Rail actually breaks the product.

## 0. How to pick this up

1. Read §9 (architecture) and §7 (flows) first, then §3 (what breaks), then §8 (overlap).
2. Settle the open decisions in §10.
3. Start at §6 step 1, on **staging only**. Before any seed, check `.env`
   `FIRESTORE_PROJECT_ID` (`mindthetimefcm` = staging, `stationly-prod` = prod).
4. The July data inputs: `stationly-backend/src/data/nationalRail/stations.json`
   (committed). The Darwin timetable files are NOT on disk any more; download them
   again from raildata.org.uk (Darwin Timetable Files, Data files tab) into
   `stationly-backend/data/darwin/` when the route/frequency job is built.
5. Local backups of the pre-rebase branches exist only on the owner's machine:
   `backup/dev_national_rail_integration-prerebase` in both repos.

---

## 1. What July got right (keep)

- `stations.json`: 2,645 stations, `9100`+TIPLOC ids, zero collisions, coords for all
  but 9 Elizabeth line stops. Hard to rebuild; the most valuable thing on the branch.
- The seeder's guards (collision abort, `lines` doc first, live `lastUpdatedTime` type).
- Rejecting operator-as-line and corridor-as-line. Both were measured and both fail.
- "Where are you going" (destination/calling point) over compass directions.
- Seeing that board rows need clock time + status (§9.7). Correct, but under-scoped.

## 2. What July got wrong or is now out of date

| July assumption | Reality in Dec 2026 |
|---|---|
| Syncer pushes NR boards over FCM | Live boards go Syncer → `/internal/station-updates` → `PredictionCache` + `StationStreamHub` (WebSocket). iOS has no FCM. The July Syncer module is wired to the wrong pipe |
| A separate NR subsystem (own SQLite, own scheduler, debouncer, change detector, refresh service) | The Syncer already has a per-station board fetcher with a budget cap and rotation (`ArrivalDeparturesFetchService`, used for Elizabeth/Overground) plus shared change detection. NR is one more planner in that pattern, not a parallel system |
| Destination step has no search | The board filter (passing through / ending at) now exists, with a route-graph picker and search |
| NR stations merge with TfL ones by name for free | Since 2026-08-12 grouping prefers `stationNaptan`, and `getHubId` returns the representative's naptan when the key is only a name. The representative is picked by distance, so a name-merged group returns DIFFERENT board ids depending on where the user stands (the exact bug fixed in August). **NR docs must carry `stationNaptan` = their own `9100…` id.** One more reason for the separate `railStations` collection (§9) |
| Exclude `toc=XR` (Elizabeth line) | Wrong for the user. "Calling at Reading" from Paddington must include Elizabeth line trains. Same for Overground at Clapham Junction. Include every operator and label it (§8) |
| Filter out rail replacement buses (`trainCat=BS`) | They are the service on engineering weekends. Show them, marked as buses |
| One line called `national-rail` is harmless | Every line-keyed feature degenerates (§3.4) |

## 3. Where National Rail breaks the current product

### 3.1 The filter: VIA closure is wrong for rail

`BoardFilterResolver` compiles "passing through X" into a set of **termini**
(the downstream closure) plus `viaKeys`. That works on the Tube because anything
beyond X can only be reached through X and every train stops everywhere.

On National Rail neither holds. Fast and stopping trains share termini: a Woking
train from Waterloo may or may not call at Clapham Junction or Surbiton. A
terminus allow-list cannot answer "does THIS train call at X".

**Fix:** each NR departure carries its calling points (`callsAt: [crs…]`, from
LDBWS `subsequentCallingPoints`). The filter becomes "intersects". The good part
of the existing design survives: it is still computed once per frame at write
time into the `matchesFilter` boolean, so rendering cost is unchanged.

### 3.2 The board: built for countdowns

The pipeline (`buildGroups → BoardTicker.tick → rowsFrom`) assumes:

| Assumption | Why it fails on NR |
|---|---|
| Group by platform | Many stations announce platforms minutes before departure (Paddington 0% in the baseline). Unassigned sorts LAST, so a train in 5 min with no platform yet sits under a platform-1 train in 40 min, then jumps blocks when announced. NR boards must be one chronological list |
| Order by expected time, nulls last | Darwin sends `etd = "Delayed"` with no time. That row would drop to the bottom. NR convention is scheduled order |
| Shed a train 30 s after its eta | A delayed train is still at the platform after its expected time. LDBWS drops departed trains itself; trust the feed, not the clock |
| Monotonic bump | Not meaningful when rows are clock times |
| `eta` is the only time | Needs scheduled, expected/status, cancelled, cancel/delay reason, operator, coaches |

So NR rows need a different row model and a different tick: clock times, no
countdown below the board header except an optional "in 6 min" hint.
And `WidgetData.ticked(at:)` is a hand-mirrored Swift twin, so every one of these
changes is done twice.

### 3.3 The widget: stale status is worse than stale countdown

WidgetKit allows ~40-70 reloads a day and WidgetKit push is blocked on our target
(`ios-widgetkit-push-blocked`). A Tube widget that is 10 minutes old is still
roughly right because it counts down. A rail widget that says "07:42 On time"
when the train was cancelled 8 minutes ago is actively harmful.

Rules: never show "On time" from data older than N minutes (show the scheduled
time plus "as of 07:31"); show cancellations prominently; the timeline can still be
built from scheduled times so it never goes blank.

### 3.4 Line-level features with one line called `national-rail`

Line status pills (board, summary, dream), `LineStatusSheet`, line alerts
(`LineStatus_<mode>_<line>` topics), Explore, the TfL `FareSheet`, the web status
and strike pages, line colours. With one national line, a line alert would be one
topic for the whole country.

**Fix:** a mode capability, served by the backend, that says NR has no line status.
Replace it with **station messages** (LDBWS `nrccMessages`, the banners NR shows at
a station) and, later, per-train alerts. Gate the client UI on the capability.
Every one of those surfaces needs auditing; none can be left to fall through.

### 3.5 Old app versions

Additive fields are ignored by old builds, which would render an NR cancellation
as a countdown ("7 min"). Serve the NR mode tile only to builds that render rail
rows (client version on `/modes`).

### 3.6 London framing

The mode step is London-first (Tube, Bus, DLR…). For someone in Leeds the first
screen is irrelevant. Order the tiles by location at least; station-first search
across modes is the right end state but not v1.

## 4. Data source: poll first, firehose later

| | LDBWS (Live Departure Board, Rail Data Marketplace) | Darwin Push Port (Kafka) + timetable mirror |
|---|---|---|
| Gives | Computed board: std/etd, platform, cancelled, reasons, operator, coaches, calling points, station messages, buses | Every change nationally, raw. We compute boards |
| Cost scales with | Watched stations × poll rate | Fixed, any number of stations |
| Build effort | Small: one planner in the existing Syncer pattern | Large: Kafka, daily 10 MB ingest, associations (splits/joins), circular services, formations. All four July clients are stubs |
| Per-train alerts | Only by polling | Natural |

**Recommendation:** LDBWS through the existing per-station planner, with the
existing budget cap and rotation. Stations with a live socket get the 30 s cycle,
others rotate slower. Measure. Build the Push Port mirror when watched stations ×
cadence nears the quota, or when per-train alerts are built, whichever first.

Quota is unconfirmed: third-party sources quote 5M requests per 4 weeks, others
"fair use". 100 stations at 30 s ≈ 8.6M per 4 weeks; at 60 s ≈ 4.3M. **Read the
RDM product terms before choosing a cadence.**

Attribution of National Rail as the data provider is a licence condition (NRE OGL
terms, brand guidelines). Add it to the board and web pages before launch.

## 4b. Getting fresh data to every device

### How it works today (TfL)

```
TfL ──Syncer (30 s, subscribed stations only, change-detected)──┐
                                                                ├─ FCM topic Station_<id>, full payload ── Android (app + widget)
                                                                └─ POST /internal/station-updates ── PredictionCache
                                                                      ├─ WebSocket StationStreamHub ── iOS app (foreground)
                                                                      ├─ REST /stations/predictions ── iOS widget (refresh-policy schedule), cold opens, Android fallback
                                                                      └─ /api/v1/web/* (Cloudflare cached) ── website
Station notices: same three paths (FCM station_status / WebSocket / REST /stations/status)
Line alerts: FCM topic LineStatus_<mode>_<line> (Android), APNs per device (iOS)
Boards across devices: users/{uid}.boards + stateRev, full board list, settings stay on the device
```

NR should ride exactly these pipes. Nothing new for the WebSocket, REST, cross-device
sync or station notices. Three things do NOT carry over cleanly:

1. **Android FCM payload size.** `FcmService.publishAll` puts the WHOLE station
   payload in FCM data with no size check. FCM data is capped at 4 KB. A TfL
   platform list fits; a busy NR board with calling points, operators and reasons
   (Clapham Junction, 30+ departures) will not, and the send fails. Options: send
   NR to Android as a trimmed payload (next N departures, calling points as short
   CRS lists) or as a "changed, fetch now" tickle followed by REST. Trimmed is
   simpler and keeps the widget working offline; tickle is smaller but costs a
   fetch per change. Decide by measuring real LDBWS payload sizes.
2. **iOS widget freshness.** Same refresh-policy schedule, plus the staleness rules
   in §3.3. NR is the one mode where the widget can build a useful timeline from
   scheduled times, so it should never go blank, but it must stop asserting
   "On time" once its data is old.
3. **Web pages and crawlers.** A departures page per station means Googlebot can
   hit 2,645 stations. Every web request must be served from `PredictionCache`
   with a minimum TTL (and the Cloudflare cache in front), so a station costs at
   most one LDBWS call per TTL however many visitors or bots. Never let a page
   view trigger an uncached Darwin call.

Station messages (`nrccMessages`) map onto the existing station notice system,
which already reaches all three platforms.

### Cross-device: the version trap

Gating the NR tile by app version does not protect cross-device sync. A user adds
an NR board on a new iPhone; their older Android build restores the same `boards`
list and gets a board it cannot render. Filtering boards out per client version on
the backend is worse: the old client's full-list write would then delete them.
So: (a) check what current builds do with a board of an unknown mode (must show an
"update to see this board" card and keep it, never drop or mis-render it), and
(b) ship NR support on iOS and Android in the same window. The filter itself is
safe: an unknown `FilterMode` already decodes as ALL (fail open by design).

## 5. What the July branches become

- Backend branch: keep `stations.json`, the icon, the display name and the mode
  seeder. Rewrite the station seeder to write `railStations` (§9) instead of
  TfL-shaped `stations` docs; drop the `toc=XR`/bus exclusions. Per-station route
  docs are not needed for filtering (calling points come with each departure).
  `frequentCallingPoints` and the reachable-stations list are derived from the
  timetable once a day. `deriveNationalRailCorridors.ts` stays as reference only.
- Syncer branch: keep `NationalRailTime`, `NationalRailBoardKeys` (the empty-board
  trap is real) and the TIPLOC/CRS mapping. Park the mirror, debouncer, heartbeat
  and FCM notifier until the Push Port phase. The live path publishes through the
  existing change detection, `FcmService` and `LiveStreamPublisher`.

## 6. Build order

1. **Backend data (staging).** `railStations` collection + replication target +
   SQLite table; rewrite the seeder; seed all 2,645; delete the July test docs from
   `stations` and `lines/national-rail`. Mode switch in the station/line
   controllers; NR provider for search, nearby and "calling at" options.
2. **Syncer.** NR planner on LDBWS (`GetDepBoardWithDetails`) for subscribed
   `9100…` stations, with a per-cycle budget and rotation like
   `ArrivalDeparturesFetchService` → transform → existing change detection →
   existing publish. Backend `DarwinPredictionSource` for cold opens. Station
   messages (`nrccMessages`) into the station notice system.
3. **Wire format.** Additive NR fields on `PredictionItem` (`std`, `etd`,
   `cancelled`, `reason`, `operator`, `coaches`, `callsAt`, `isBus`, `serviceId`).
   Android FCM: trimmed NR payload under 4 KB, or tickle + fetch (measure first).
4. **App** (core + composeApp + Swift widget twin): NR row model, chronological
   board, `CALLS_AT` filter, staleness rules, capability-gated line features,
   station message banner, unknown-mode board card for old builds, version-gated
   mode tile. iOS and Android together.
5. **Web.** Departures page per station served from `PredictionCache` with a
   minimum TTL behind Cloudflare; attribution.
6. **Later.** Track a train, per-train alerts, Delay Repay reminders,
   morning/evening flip, merged Tube + rail boards, Push Port mirror.

## 7. User flows

Wireframes: <https://claude.ai/artifact/MWn6tTdP42ge4yvzG9QB4w> (private canvas, 7 screens).

### 7.1 Adding a board (three steps, not four)

1. **Mode.** National Rail is a new tile. Tile order comes from the backend and
   uses location: near Woking it sits on top, in central London under the London
   modes.
2. **Station.** Nearby plus search by name or CRS code (`WAT`, `PAD`). At shared
   stations the result shows "Also here: Elizabeth line, Tube". A station where
   only TfL trains call offers a one-tap switch to that TfL board (§8).
3. **Where are you going?** Replaces Line + Direction, which mean nothing on rail.
   - *All departures*: the station board.
   - *Trains calling at*: search any station, or pick from the most frequent
     calling points (top ~8 by trains per hour). Multi-select allowed.
   - A live preview of the next three matching trains before saving.
   The Line and Direction steps still exist in the data (`national-rail` / `all`)
   and are skipped, so the saved board has the same shape as every other mode.

Saved board: `{id: 9100WATRLMN, selections: [{naptanId: 9100WATRLMN, mode:
national-rail, line: national-rail, direction: all, filter: {mode: CALLS_AT,
viaIds: [WOK], viaNames: [Woking]}}]}`. Cross-device sync, stateRev, the
subscription registry and the Syncer's station set need nothing new.

### 7.2 Reading the board

- One list in scheduled order: time, destination, platform, status. Never split
  into platform blocks.
- Status: `On time`, `Exp 07:58`, `Delayed` (no time, keeps its place),
  `Cancelled` (struck through, stays visible), replacement buses marked `BUS`.
- Second line per row where useful: operator, fast/stopping, coaches.
  Elizabeth line and Overground trains get their line colour badge.
- Station message banner from `nrccMessages` (the station notice system).
- Header shows "as of 07:31". Past 5 minutes old, statuses fall back to the
  scheduled time only; the board never says "On time" from old data.
- Line status pill, line alerts, TfL fares and Explore line sections are hidden
  for this mode by a served capability.

### 7.3 Tapping a train

Bottom sheet: operator, coaches, expected time, platform (or "Not yet"), delay or
cancel reason, every calling point with scheduled and expected time, the user's
own stop highlighted, arrival time there. "Track this train" is phase 2.

### 7.4 Widgets

- Small: the next matching train, big. Medium: the next four.
- Built from scheduled times so the timeline never goes blank; live status
  expires (§3.3) and is replaced by "timetable" plus "tap to refresh".
- Cancelled next train turns the small widget red and names the next option.
- iOS: refresh schedule + REST. Android: station push, trimmed under 4 KB.

### 7.5 Later (phase 2+)

Track a train (platform, delay, cancel alerts over APNs/FCM), Delay Repay
reminder, morning/evening board flip, merged Tube + rail commute board,
per-station web departures page.

## 8. Overlap with Elizabeth line and Overground

Elizabeth line (`toc XR`) and Overground (`toc LO`) trains are in both TfL's data
and Darwin. Counted from the local station cache (May 2026, so check against
staging): **152** National Rail stations have a TfL `910G` twin, **111** with
Overground, **38** with Elizabeth line, **3** with both (Liverpool Street,
Stratford, Romford).

Rule: **a board answers one question, and its source follows the question.**

| Station type | What happens |
|---|---|
| National Rail only (~2,490) | Only the NR board exists |
| Shared (152) | Both boards can be added. The NR board shows **every** train, Elizabeth line and Overground included, labelled with line colour. TfL boards are unchanged. Search shows "Also here" |
| Only TfL trains call (Bond Street, Canary Wharf, Brondesbury…) | NR search finds the station but offers a switch to the TfL board instead of creating an NR board |

Details:

- **One source per board.** An NR board is Darwin for every train, so times agree
  inside the board. A TfL board stays TfL.
- **Separate ids, never merged:** `9100PADTON` (NR), `910GPADTON` (Elizabeth),
  `940GZZLUPAC` (Tube). NR docs carry `stationNaptan` = their own id so name
  grouping can never fold them into a TfL hub.
- **"Only TfL trains call" is computed daily** from the Darwin timetable: a
  station where every public passenger call is `XR` or `LO`. Stored as a flag on
  the NR station doc (`tflOnly: "elizabeth-line" | "overground"`), read by
  search to show the switch card. Not hand-maintained.
- **Known cost:** a user with both boards sees the same Elizabeth line train twice,
  possibly a minute apart. Accepted for v1.

Options weighed:

| Option | Verdict |
|---|---|
| A. Keep XR/LO off NR boards (July) | Rejected: hides trains that get people where they are going |
| B. One merged "Trains" board at shared stations | Best end state, needs station grouping reworked. Later |
| C. Both boards, NR shows everything, TfL-only stations redirect | **Chosen for v1** |

## 9. Architecture: a separate provider behind shared contracts

Decided 2026-12-11. Neither surgical injection into the TfL station model (July's
approach) nor a fully separate pipeline.

**Why not injection.** To fit the `stations` collection July had to fake the TfL
schema: a made-up `national-rail` line, compass directions, a copied `searchKeys`
cross-product, and three traps to dodge (the empty-lines fallback in
`getLinesByMode`, `getCompassDirection`, name grouping in `getGroupKey`). Every TfL
function would collect `if (mode === 'national-rail')` branches, and TfL is what live
users depend on.

**Why not a separate stack.** The home screen is one list of boards. A Woking board
and a Jubilee board need one board list, one sync, one stream socket, one widget
pipeline and one ticker. A separate stack rebuilds all of it and merges it back in
the app, with two deployables for one developer to run.

**The split:**

| Layer | Shared or separate | Notes |
|---|---|---|
| Station data | **Separate**: Firestore collection `railStations` | Only what rail needs: `id` (`9100`+TIPLOC), `stationNaptan` (= id), `crs`, `tiploc`, `name`, `shortName`, `lat`, `lon`, `geoHash`, `operators[]`, `tflOnly` (`elizabeth-line` / `overground` / absent), `frequentCallingPoints[]` (top ~8 CRS by trains per hour), `lastUpdatedTime` (number). No lines, directions or searchKeys |
| Replication | **Shared machinery** | One more entry in `DataCacheService.replicationTargets()` plus a SQLite table. Reuse the machinery, not the schema |
| Search, nearby, selection steps | **Separate NR provider**, dispatched by mode in the controllers | TfL controller code stays untouched. NR serves "calling at" options from `frequentCallingPoints` plus a search over reachable stations |
| Live source | **Separate**: `DarwinPredictionSource` (backend), NR planner (Syncer) | `PredictionSourceFactory` already has the slot |
| Change detection, `PredictionCache`, WebSocket hub, FCM, station notices | **Shared, unchanged** | Mode-agnostic. Payload gains additive fields |
| Boards, user sync, subscription registry (`effectiveStationIds`) | **Shared, unchanged** | An NR board is a normal board; `9100…` ids cannot collide. The Syncer's NR planner picks `9100…` ids out of the subscribed set |
| App board pipeline and row | **Rail variant** inside the shared board | Different row and order (§3.2), same card, sync and widget plumbing |

TfL becomes "provider 1" without being refactored: a mode switch in front of the
existing code. NR is provider 2. Buses outside London (BODS), Metrolink and other
trams would be providers 3+ on the same seam.

**Process.** The NR module lives inside the Syncer with its own thread pool and its
own kill switch (`nationalrail.enabled`, already on the branch). The Syncer to
backend boundary is already a network call (`/internal/station-updates`), so when
the Push Port firehose arrives the module can be lifted into its own process with no
downstream change. Do not start with a third service.

**Consequence for the July backend scripts.** `seedNationalRailStations.ts` writes
TfL-shaped docs into `stations`; it must be rewritten to write `railStations` in the
shape above. `seedNationalRailMode.ts` (the mode tile) stays. The 9 July test docs in
staging `stations` and `lines/national-rail` must be deleted when the new collection
lands, or they will show up in TfL search.

## 10. Open decisions (owner)

1. LDBWS polling first, Push Port mirror later (recommended), or mirror from day one?
2. Ship on iOS and Android in the same window? The cross-device trap (§4b) argues yes.
3. Web departures page per station: v1 or later?
4. Confirm the RDM Live Departure Board quota and licence/attribution terms before
   choosing a poll cadence.

## 11. Sources

- July research: `stationly-backend/docs/NATIONAL_RAIL_HANDOVER.md`,
  `StationlySyncer/docs/NATIONAL_RAIL_DARWIN_HANDOVER.md`,
  `StationlySyncer/src/main/java/com/stationly/backend/nationalrail/README.md`.
- App design docs this plan was checked against (StationlyUI): `docs/MULTI_LINE_BOARDS.md`,
  `docs/BOARD_TIMING_CONSISTENCY.md`, `docs/IOS_WIDGET_REFRESH.md`, `docs/LINE_ALERTS.md`,
  `docs/SELECTION_SCREEN.md`; backend `docs/STATION_STATUS.md`, `docs/LIVE_STREAM_HANDOVER.md`.
- RDM Live Departure Board endpoint and quota reports (third party, unconfirmed):
  <https://departures-board.github.io/Departures-Board-API-Keys-Guide.pdf>,
  <https://github.com/adamf83/my-rail-commute>.
- Darwin licence and attribution: <https://wiki.openraildata.com/index.php/AtocIndustryData>.

*Plan of record, 2026-12-11.*
