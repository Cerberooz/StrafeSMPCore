# RegionPlus and WorldGuard

RegionPlus manages player building, map immunity, snapshots and terrain restoration. The Build toggle permits player block placement and breaking, including blocks placed by other players. Build on also permits clearing grass and other vegetation (flowers, bushes, ferns, mushrooms, saplings, crops, vines and aquatic plants), including original map plants while Map Immunity is on. Original terrain, grass blocks, tree logs/leaves, and map decorations such as rails, torches and cobwebs remain protected. With Build off, player placement and breaking are blocked, including plants. WorldGuard must also permit the action, and its bypass applies to player build checks. Accepted plant breaks use the same dirty-chunk tracking and automatic terrain restoration as other player edits.

Use the Build button in the region menu or `/strafe region <region> build on` and `/strafe region <region> build off`. Build defaults to on for fresh and existing regions. Placement tracking is stored in chunk persistent data and survives restarts. Capturing a new snapshot establishes a new map baseline.

The three additional WorldGuard flags work when explicitly set, including in regions where RegionPlus is disabled. They need neither a snapshot nor automatic restoration. Unset flags add no restrictions or decay. Registering new flags requires a full server restart after updating Core.

```text
/rg flag warzone tnt-block-break true
/rg flag warzone water-griefing true
/rg flag spawn water-griefing false
/rg flag warzone player-build-decay 300
/rg flag spawn player-build-decay false
```

- `tnt-block-break true` prevents TNT and TNT minecarts from destroying blocks. It does not cancel their entity damage. `false` adds no protection. Map immunity and native WorldGuard restrictions can still protect terrain.
- `water-griefing true` allows water flow and water destruction of fragile blocks, including the exception to RegionPlus map immunity. `false` blocks incoming water at the destination, including across region boundaries. Existing WorldGuard restrictions still apply; this flag never uncancels another protection.
- `player-build-decay <seconds>` expires newly placed player blocks after that duration. `false` or `0` disables decay. Accepted durations are 0–604800 seconds. This is separate from the 30-minute touched-chunk restoration schedule.

WorldGuard resolves priorities and inheritance. At equal priority, water denial, TNT protection and decay disabling take precedence; otherwise the shorter decay duration wins. Use the default `all` region group for environmental flags, which have no player actor.

Existing RegionPlus snapshots, map immunity, restoration rates and queues are retained. Its retired drop/water/decay settings are ignored. Configure the corresponding WorldGuard flags explicitly.

## Restore queue

Open a region with `/strafe region <region>` and click Restore Queue, or run `/strafe region <region> queue`. Requires `strafe.region.admin`. The paginated list updates every second with chunk coordinates, the block origin, the remaining eligibility timer, and the current loading, restoring, waiting, paused, or retry status.

Left-click a chunk to teleport to a safe surface position in that chunk. Right-click the same chunk twice to request an immediate snapshot reset, including player builds. Manual resets bypass the 30-minute timer and nearby-player waits, including players near a paired block. The worker starts the reset when available, subject to server-load, region-pause, container, and region-boundary checks. A request made while the worker is busy stays in the manual restore queue.

Automatic and manual resets verify block writes against the snapshot. Changed blocks owned by another active RegionPlus region keep the chunk queued and show the blocking region in its status. Successful full resets write their region, chunk, snapshot revision, checked positions, and number of changed blocks to the server log.

Automatic terrain repairs require an enabled region, a valid snapshot, and Auto Restore on. The first accepted player edit queues the chunk. If the chunk and its eight neighbors are empty of players, it becomes eligible immediately. With players nearby, it becomes eligible 30 minutes after that first edit. Further edits keep the original deadline. A player returning during an early repair pauses that repair until the area is empty again or the original deadline is reached. Untouched chunks stay out of this queue. Once eligible, older edits take priority, with a small priority boost for recently busy chunks. One worker processes snapshot and restoration work, using the selected restore rate's block and time budgets.

Automatic restores reset edited chunks to the saved snapshot, including removing tracked player-placed blocks. Manual resets do the same while bypassing the first-edit timer and nearby-player wait. The separate `player-build-decay` flag can still expire placements earlier or in areas without snapshots. Automatic repairs can run near players once 30 minutes have elapsed since the first edit. Nonempty containers and unsafe paired blocks postpone either kind of restoration and retry after five seconds. Repairs pause at 45 MSPT or below 18.5 TPS and resume after five healthy seconds at no more than 40 MSPT and at least 19.5 TPS. The countdown shows when work becomes eligible, so waiting conditions can delay completion.

## Queue recovery

The first-edit deadline and completed-reset state are also saved in chunk persistent data, independently of the asynchronous region settings file. On startup, region activation and chunk load, RegionPlus recovers missing queue entries from that journal. Existing builds from older versions are recovered from valid placement records belonging to the current snapshot; there is no need to place or break another block or take a new snapshot. Legacy records without an original first-edit time start their timer when recovered. Unloaded chunks are checked when they load naturally.

Recovery inspects placement metadata, not every block in the map, and never loads chunks or takes chunk tickets. It shares a fair limit of 32 work steps or 0.25 ms per tick, pauses under server load, and does not queue untouched chunks just because they have a snapshot. Obtaining a chunk's persistent-data key set is one Bukkit operation that can exceed the time slice. The menu shows **Checking saved edits** while an otherwise empty queue is being recovered. A completion marker prevents stale settings from bringing already restored chunks back into the queue; new player edits overwrite it with a fresh dirty record. Edits made during a running reset keep the chunk queued for another pass.

## Decay safety and performance

Deadlines are stored in chunk persistent data and survive ordinary world saves/restarts. Only loaded chunks with tracked placements are scheduled. Expired records are checked against the current material and effective WorldGuard flag. Breaking, replacing, restoration and water/explosion removal invalidate records. Piston movement carries records with the blocks. Doors and beds are removed together when their records match; nonempty containers and unsafe paired blocks retry later.

Decay runs near players, without drops. It uses an expiry queue and a bounded lazy index instead of scanning captured terrain. It loads no chunks, holds no chunk tickets, and processes at most 32 work steps or 0.25 ms per tick. Individual Bukkit operations and obtaining a chunk's persistent-data key set can exceed that time slice. Decay pauses at 45 MSPT or below 18.5 TPS and resumes after five healthy seconds at no more than 40 MSPT and at least 19.5 TPS.

Decay remains active when its WorldGuard flag is set even if the RegionPlus module or regional opt-in is off. Turning the flag off prevents new tracking and skips pending removals when checked. Re-enabling it does not retroactively register builds made while it was off. Native/plugin edits that do not fire gameplay events may bypass placement tracking.

Run `gradlew.bat verifyRegionPlus` for storage, restoration scheduling, real WorldGuard priority/inheritance and mocked-world decay checks. Live protection-plugin ordering and client/world effects still require a staging server check.

WorldGuard references: [custom flag registration](https://worldguard.enginehub.org/en/latest/developer/regions/custom-flags/), [flag calculation](https://worldguard.enginehub.org/en/latest/developer/regions/flag-calculation/).
