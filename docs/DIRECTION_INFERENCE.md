# Direction inference and route-first bucketing (2026-12-04, branch dev_direction_labels)

Mirrors the backend. Full record: stationly-backend `docs/DIRECTION_NAMES.md`.

- **`TubeDlrBusTramMixPredictionSource.inferMissingDirections`**: a train TfL sends with no
  `direction` takes, in order:
  1. the direction of a train on the same platform;
  2. a train on a platform with the same compass word;
  3. the opposite of the direction of a train on the opposite word.

  It no longer defaults to outbound. Trains terminating here never teach a direction. A
  terminating train with nothing to go on takes `resolveDepartingDirection`.

  ⚠️ Lockstep with backend `directionInference`.
- **`RouteDirectionResolver.directionAhead`** gives the direction in which a destination lies
  ahead of this station on the route sequences. It is the picker's rule.
  `ElizabethOvergroundPredictionSource` uses it first, because TfL labels every train "outbound"
  at Ilford, Seven Kings, Romford, Stratford, Whitechapel and Surrey Quays.
  - Sequences come from Firestore `routes/{line}.sequencesJson` through the existing listener.
  - They are mirrored in the SQLite table `route_sequences`.
  - On first boot a one-time backfill reads the 7 Elizabeth line and Overground docs.

  ⚠️ Lockstep with backend `routeDirectionAhead`.
- Tests: `PredictionSourceParityTest`, 211 of 211 passing.

## Review fixes (2026-12-04)
- `inferMissingDirections(arrivals, bySign)` has step 4: the station's platform sign, from the backend's
  effective signs (`effectiveJson` on Firestore `app_config/direction_signs`, followed by
  `RouteDirectionResolver`; about 4 reads a day). Lockstep with backend `directionInference`.
- `ElizabethOvergroundPredictionSource.resolveRowDirections`: route first; TfL's live labels only after a
  check against the route-placed rows (agree / reversed = flipped / mixed = unused). Lockstep with backend
  `resolveRowDirections`.
- `RouteDirectionResolver.hereIds`: the station's whole Elizabeth/Overground group (same group key as the
  backend), so `910GWCHAPXR`-style sequence ids match.
- Null branches in route data are skipped; only a MISSING direction is ever filled.
- Tests: 214/214.
