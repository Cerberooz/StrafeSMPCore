# Team, battles and solo review — 13 October 2026

## Assessment

The primary agent and an independent **GPT-6-Luna Extra High** subagent reviewed team state/commands/alliances, solo and team queue admission, practice requests, roster confirmation, preparation, combat, disconnects, draws, loot, recovery and shutdown. Confirmed findings below have been repaired and added to executable verification.

This is a release candidate with code-level verification, not a claim that the plugin is bug-free or that live server integrations have been proven. Production rollout still needs staging checks with the actual Leaf/Paper, FAWE, TAB, PvPManager, BlissUltimate and database/API configuration.

## Confirmed bugs and fixes

| Problem | Repair | Behavior/tradeoff |
|---|---|---|
| Overlapping team renames left stale command aliases | Serialize property mutations; replace current name-index entries only for a still-registered team | A second overlapping edit receives a short busy response |
| Property callbacks after disband could restore a deleted name lookup or report misleading success | Guard disband/property edits, lock/recheck the database team row, recheck cache registration | Pending mutations finish before disband can begin |
| Malformed chest data decoded to empty and could overwrite the original row | Strict decoding and per-chest quarantine; block opening and saving that chest | A corrupt chest needs its stored data repaired and reloaded; other teams stay usable |
| Name/prefix publication could use stale cached fields; leaderboard sync could race rename completion | Publish persisted row values and wait for pending profile mutations; propagate failed completions | Refresh waits asynchronously rather than publishing an obsolete snapshot |
| Team/alliance DB completions after disable could leave guards/futures pending or publish late state | Track/settle pending callbacks during shutdown and reject late cache writes | Shutdown failures settle explicitly; committed DB data is loaded on the next start |
| Deleting a nonexistent warp reported success | Check the deletion outcome and report missing warp | Honest failure response |
| Admin warp creation accepted spaces/invalid keys that member commands could not address | Validate `[a-z0-9_-]{1,32}` at the service boundary for player and admin callers | Invalid new warp names are rejected consistently |
| Storage failures in team create/rename could be presented as invalid names | Separate validation, busy and persistence failures in command feedback | Valid names are not blamed for DB outages |
| Solo/team history results could schedule after disable or address an old connection | Guard scheduling and callback execution; verify current player/menu identity | Late GUI results are discarded |
| A stalled loot journal write could reserve an arena indefinitely | Ten-second runtime write deadline; bounded failure cleanup under the selected loss/reset policy | Failed transfer can lose loot; it does not indefinitely lock the arena |
| Adding a chunk ticket from a stale async chunk result could synchronously reload it; ticket failure could strand a callback | Recheck loaded state before tickets/teleport work, handle ticket failure, and guard shutdown dispatch | A stale/unavailable destination fails through the agreed transfer policy |

The subagent's final alliance pass also checked canonical two-team DB locks, mutual cache indexing, current OWNER/MANAGER checks for ordinary requests, permission-gated admin overrides, and membership/disband guards. No additional confirmed race was found in that pass.

## Preserved gameplay rules

- Team PvP controls teammate damage; allies remain protected except while opposing sides in an accepted friendly team battle.
- Allied teams do not enter ranked/solo opponent matching.
- Disconnect grace remains the configured grace, default 60 seconds. Client logout cannot be prevented by a plugin.
- Loot settings are captured at assignment. `-1`/`0` skips the post-match phase; positive values retain it.
- Death-loot transfer excludes manual drops and picked-up-then-redropped loot. The team recipient uses captured role/roster order, including dead/offline participants, at their original saved location.
- Player recovery and loot failure do not announce destination coordinates. Loot logs contain IDs, counts and sanitized failure categories.
- Existing configurations, cell templates, recipes and recovery files are preserved.

## Verification

Run `./gradlew.bat build --offline --console=plain` from the repository. `check` includes:

- `verifyTeamService`: actual TeamService decisions and SQL-shaped work with controlled DB completions; rename/disband, quarantine, profile snapshot ordering, warp validation and shutdown cases.
- `verifyBattleFlows`: actual BattleService paths with mocked Bukkit/account/arena/recovery boundaries, including queue/roster admission, stale callbacks, disconnect/death/draw/forfeit, friendly fire, overtime, loot lifecycle and history shutdown.
- `verifyMatchLoot`: actual loot tracker/journal with mocked Paper item/chunk operations; cross-world decisions, mergers, partial pickup, replay, stale callbacks, loaded-state/ticket ownership, failure policy and per-tick ceiling.
- Existing rating, brewing, queue settings, recipe and media verification remains wired into the build.

Loot assertion totals vary with the number of batches needed under the 2 ms budget. These timings and mocked operations are not a Paper capacity measurement. Tests are not packaged in the plugin JAR.

## Remaining reliability and performance limits

- Matchmaking pair enumeration/sorting is still synchronous with bounded queues. Large admitted queues may be expensive when arena capacity is available; profile real workloads before raising caps.
- Bootstrap/config reload and bounded shutdown drains can perform synchronous work. Runtime SQL/API requests use asynchronous paths; the plugin should not be described as never blocking the server thread in every lifecycle phase.
- A completed match result has no separate durable replay journal before its DB transaction commits. DB failure is reported, but abrupt termination before commit can lose a result. The API outbox protects committed writes, not this pre-commit window.
- Loot recovery is for clean restarts; world saves and metadata are not a single atomic transaction. Abrupt crashes are not guaranteed loss-free.
- Missing/corrupt recovery records deliberately retain safety locks. Do not erase recovery/template directories to clear those locks.
- External combat-log punishment must be checked against the match disconnect grace on staging. The current PvPManager bridge clears tags for returns; it does not implement a permanent match combat tag or override every external punishment rule.

Before broad deployment, exercise actual solo/team/practice matches, disconnect/reconnect in preparation and combat, draw/forfeit, positive and immediate loot phases, cancelled return/item teleports, ordinary server restart during looting, and DB/API failure. Capture Spark during large queues and simultaneous loot delivery. Stop normally, replace the JAR, and restart; do not use plugin hot-reload tools.
