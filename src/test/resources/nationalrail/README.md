# National Rail fixtures

LDBWS `GetDepBoardWithDetails` responses (Rail Data Marketplace REST, JSON).

**CONSTRUCTED, not recorded** (2026-12-12): built from the published schema
(lite.realtime.nationalrail.co.uk/openldbws, schema 2021-11-01), before the
LDBWS key existed. The live path has run on real boards on staging since
2026-12-16; recording one here is still worth doing. The same two boards are in `src/main/resources/nationalrail/fixtures/` for
`live/FixtureRailSource` (staging only), and the backend's parity test checks
this folder byte for byte against its own. Field names follow the RDM REST JSON form
(`trainServices`, `subsequentCallingPoints[].callingPoint[]`,
`nrccMessages[].Value`). When a key exists, record a real board next to these
(`recorded-<crs>-<date>.json`) and check the parser against it; keep these for
the edge cases a recording may not contain.

| File | Edge cases it carries |
|---|---|
| `wat-board.json` | on time, `HH:MM`, `Delayed`, `Cancelled` + reason, `No report`, uncertain `*`, no platform, replacement bus, train that splits (two calling-point lists), circular route, `???` CRS, past-midnight time |
| `pad-board.json` | Elizabeth line (`XR`) and GWR mixed: the `XR` train is left off the expected board (National Rail trains only, 2027-01-01, CONTRACT.md §4.1); platforms not available, station messages with HTML |
