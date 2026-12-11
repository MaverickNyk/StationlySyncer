# National Rail wireframes (2026-12-11)

Source files of the design canvas at <https://claude.ai/artifact/MWn6tTdP42ge4yvzG9QB4w>
(private to the owner). Kept here so the designs survive without the canvas.

The `.dc.html` files are Design Component pages: they need the canvas runtime
(`support.js`) to render, so open the canvas link to view them. The markup is plain
HTML with inline styles, so the layout and every word can be read straight from the
source. `canvas.json` is the canvas layout (frame positions, titles, notes).

| File | Screen |
|---|---|
| `Main.dc.html` | 1. Pick a mode: National Rail tile, location-aware order |
| `Station.dc.html` | 2. Find a station: search by name or CRS, "Also here" chips, TfL-only redirect card |
| `Destination.dc.html` | 3. Where are you going: All departures or Calling at, frequent stops, live preview |
| `Board.dc.html` | 4. The board: chronological rows, status, cancelled, bus, station message, Elizabeth line badge |
| `TrainDetail.dc.html` | 5. Tap a train: calling points, expected times, reason, your stop, Track (phase 2) |
| `Widget.dc.html` | 6. Widgets: small, medium, stale and cancelled states |
| `Overlap.dc.html` | 7. Elizabeth line and Overground overlap rules |

Example times, platforms and reasons in the screens are illustrative, not real data.
The written spec for every screen is §7 and §8 of `../../NATIONAL_RAIL_V2_PLAN.md`.
