# Reusable arena cells

## Deployment

Install FastAsyncWorldEdit compatible with Paper/Leaf 1.21.11 (FAWE 2.14.3 or a compatible newer build), then deploy the updated StrafeSMPCore JAR. FAWE is an external plugin, not bundled inside Strafe. Do not install a separate WorldEdit alongside FAWE.

Use a dedicated loaded world named `teambattles`. Pregenerate the full border with Chunky before enabling allocation. With the default 1000-block diameter, center 0,0 and 80-block match border, the derived cell pitch is 128 blocks: 49 cells before rejection. Cell sizes are rounded to multiples of32 to preserve chunk alignment.

After replacing the arena world, restart the server. Startup detects its new UUID and starts a fresh scan if the old grid has no tainted cells or outstanding reservations/restorations. Old registries are kept in `arenas/archived-registries`; templates stay isolated under their original world UUID. Replacing a world with outstanding recovery fails closed and requires repair. Replacing terrain while retaining its world UUID cannot be detected by this check. Live world replacement during plugin operation is not supported.

Existing server config files are not overwritten by the JAR. Add this under the existing `battles` section:

```yaml
arena-cells:
  enabled: true
  world-border-size: 1000
  cell-size: 0
  max-water-percent: 40.0
  max-concurrent-resets: 2
  max-active-cells: 4
  max-active-chunks: 256
  work-interval-ticks: 5
  pause-mspt: 40.0
  resume-mspt: 35.0
  generate-missing-chunks: false
```

`cell-size: 0` derives the footprint from `starting-border-size` and `arena-edge-buffer`. The old `arena-bounds` and single-use history are no longer used for allocation. Do not replace the arena world's UUID/seed or delete its registry while it contains recovery data.

## Lifecycle and reset

Water near participant spawn zones is allowed. Participants must still spawn on solid, dry ground with clear, dry feet/head space; the bounded spawn search chooses a nearby safe location or cancels preparation if none exists. Waterlogged blocks cannot be used as spawn positions. Surface lava near participant spawn zones still rejects the cell. Ocean rejection and the configured whole-cell surface-water limit remain in effect. On restart, unused cells disabled only by the previous `Water/lava near participant spawn zones` rule are automatically rescanned, unless manually disabled.

The registry and immutable templates live in `plugins/StrafeSMPCore/arenas`. Keep this directory together with the arena world and `battle-recovery` in backups. The templates are the authoritative clean terrain: the source world must be clean before initial capture. Cells with missing pregenerated chunks or failed templates are unavailable until repaired and explicitly enabled again.

States: NEW → CAPTURING → READY → RESERVED → IN_USE → RESETTING → READY. Manually disabled cells remain excluded even after cleanup. Retired cells are excluded from future allocation.

Each template is split into full-height chunk schematics. Restoration includes air and block entity data; it does not invoke Minecraft terrain generation. FAWE work, schematic I/O and metadata writes run outside the server thread. Chunk loading uses the asynchronous API, while entity cleanup and Bukkit lifecycle work run on the server thread.

After the loot window, player and spectator recovery completes before releasing the cell. All non-player entities within its chunks are removed before and after restoration batches, including dropped items, projectiles, primed TNT and falling blocks. Idle/restoring cells reject ordinary terrain-changing events. Arena worlds are dedicated battle worlds; do not store persistent pets, vehicles or NPCs inside their cells.

READY is committed only after all chunk batches finish. RESERVED is durably written before the lease is delivered. Every server startup restores previously completed templates again, including cells previously marked READY: a Minecraft chunk save may not have reached disk before a crash. Interrupted initial template captures restart while quarantined; dirty missing templates fail closed and are never recaptured from modified terrain.

## Performance and demand

Normal reset concurrency is one. The default active-match budget is four cells /256 ticketed chunks; additional players remain queued. Raise these limits only after observing memory and MSPT. Match preloading holds the full cell footprint loaded, while inactive cells have no permanent tickets. Under queued demand and sustained healthy MSPT/TPS it can rise to the configured cap (hard capped at two). High MSPT or low TPS pauses further batches; the currently submitted FAWE chunk operation may still finish. This is not a guarantee of zero TPS impact.

Metadata is fsynced and atomically replaced, and its directory is fsynced on Linux. No main-thread terrain rollback runs during shutdown. Use full server restart rather than plugin hot-unload tools; an already-running FAWE operation cannot be forcibly interrupted safely.

Queues remain open when cells are unavailable. Existing queued solo players and team rosters receive the following warning once per shortage episode; queue item lore shows it too:

> Arenas are in high demand!
> Matchmaking might take a longer time

Normal disconnect/authentication/roster rules and configured queue timeouts still apply. Matches begin only when an arena is ready. Practice matches may wait in preparation for a cell.

## Administration and live resizing

### Edit terrain and recapture through the menu

1. Open `/strafe tiers arena list` and select an idle, fully prepared cell.
2. Click **Enter edit mode**, then **Confirm**. The cell stays out of matchmaking and automatic restoration, including after a restart.
3. Click **Visit arena** and edit the terrain. Admins can break/place blocks in edit mode. With FAWE, keep your selection inside that cell's footprint and wait for the edit operation to finish.
4. Everyone must leave the cell (for example, using `/spawn`). Reopen the arena menu and select the same cell.
5. Click **Recapture edited terrain**, then **Confirm**. Use **Refresh arena** to check progress. The cell becomes available after capture, validation and saving finish, unless it was manually disabled before editing.

**Discard edits** instead restores the previously saved template. Both save and discard require confirmation. Active, preparing or restoring cells cannot enter edit mode. If old and new grid generations overlap, resolve that overlap before editing.

Recapture writes a separate version under `arenas/templates/<world UUID>/<cell ID>/versions/<revision>/`; it retains previous templates. Only a fully verified version becomes active. Failed or interrupted recaptures leave the cell in edit mode for retry or discard, without restoring the old terrain over unfinished edits. Terrain persistence during a crash still depends on Minecraft's world saves. Retained versions consume disk space; keep them with the registry in backups.

No configuration change is required for these menu actions. After using versioned templates, keep a compatible plugin version: older builds that do not understand template revisions must not load this arena registry.

- `/strafe tiers arena list [page]`: opens the admin arena GUI in game; console retains a text list. The overview shows totals, availability, active and disabled counts, and restoration status. Colored cell cards open details with visit and enable/disable actions, wrapped failure reasons, arrow pagination, and manual refresh. Rendering does not load chunks or query the database.
- `/strafe tiers arena show <id>`: dimensions, state, biome, sampled water and visit. Ongoing combat uses the recovery-aware spectator path; resetting/preparing cells refuse visits.
- `/strafe tiers arena disable <id>`: persistent exclusion for future matches. An ongoing match may finish.
- `/strafe tiers arena enable <id>`: retry validation/reset for unavailable cells. A cell is never marked ready merely by this command.
- `/strafe reload`: apply border/cell configuration and reconcile the fixed grid.

Expansion adds cells without renumbering existing ones. Shrink retires outside cells; the physical world border remains large until affected matches and resets clear. Changing cell pitch retires the old grid; overlapping new cells wait for dirty old cells to be restored. Existing matches retain their leased playable dimensions.

## Preview and review

`design-review/arena-demand-preview.html` is an illustrative inventory preview, not an in-game screenshot. Compilation and a requested independent Lunar review are recorded separately; actual TPS, FAWE behavior, abrupt-kill recovery and item correctness require validation on the deployed Paper/Leaf server before competitive use.

## Combat border

The original playable arena footprint stays fixed for all participants, spectators and mounts; it never expands during shrinking. Minecraft's native personal world border contracts to the configured minimum size using a single timed changeSize call. The fixed boundary uses coordinate clamping for normal walking so players can slide along it without losing vertical movement or looking direction. Pearls can cross the combat damage zone but cannot escape the fixed footprint.

In solo duels and team matches, a floor border rises on the same timer from the arena world's minimum Y to three blocks below the lowest terrain in the starting footprint. Participants within four blocks get a title warning. Red particles mark the floor near each participant. On contact, the plugin looks for safe ground in the same column, then searches nearby, around the arena center, and around the starting spawn points for a dry landing clear of tree blocks. The floor stays in effect through sudden death and stops when combat ends.

Border damage uses OUTSIDE_BORDER after a full second outside, then repeats once per second and increases with uninterrupted exposure measured in server ticks. A hurt-immunity-suppressed pulse retries at the next sample instead of waiting another full interval. Accepted movement/teleport back inside clears exposure; cancelled teleports do not. The border stops at `battles.sudden-death.minimum-radius` (default8 blocks); participants inside that final zone take no passive damage. Legacy `sudden-death.damage-per-second` settings are ignored. Loot resets the personal border to its original size and stops border damage. Recovery restores the player's previous personal border.

## Match commands and disabled blocks

Strafe does not automatically tag match participants through PvPManager. The existing optional cleanup before returning players remains, so naturally acquired combat tags do not obstruct recovery teleports.

Command rules apply to Solo/Team participants inside their arena during preparation, combat and loot, including admins. Spectators and players outside their match are not restricted by these rules. `/match`, `/duels` and `/team battle` are always allowed when they resolve to Strafe's registered commands. Other team commands are subject to the configured rules.

```yaml
battles:
  blacklist: false
  command-whitelist: []
  command-blacklist: []
```

- `blacklist: false` (default): whitelist mode; only automatic match commands and whitelist matches are allowed. The blacklist is inactive in this mode.
- `blacklist: true`: blacklist mode; commands are allowed unless blacklisted. Whitelist entries and automatic match commands override blacklist matches.
- `bliss` matches `/bliss` and all its subcommands.
- `bliss ability` matches `/bliss ability` and further arguments, but not `/bliss skill` or `/bliss abilityfoo`.
- Matching ignores case and repeated whitespace, accepts an optional leading `/`, and recognizes aliases/namespaces resolving to the same registered command. An unrelated plugin's command sharing a short name is not automatically allowed.

For example, whitelist `bliss ability` and blacklist `bliss`: with blacklist mode enabled, the ability branch is allowed and the other Bliss subcommands are blocked. Replace the whitelist entry with `bliss` to allow every Bliss subcommand. `/strafe reload` refreshes these cached settings. This filter handles commands issued by players through Bukkit; proxy-owned commands or another plugin directly executing server commands require enforcement at their respective dispatch layer.

`battles.disabled-blocks` defaults to `[ENDER_CHEST]`. Participants cannot place listed blocks or right-click/use them during preparation, combat or the loot phase inside the arena. Inventory-open checks also prevent command-based access to vanilla ender chests and listed block inventories. Breaking remains allowed. Empty `[]` removes the restriction; `/strafe reload` refreshes the cached material set. Normal gameplay outside matches and arena admin editing are unaffected. Plugin-provided custom storage interfaces require their own integration if they do not expose a matching inventory type or block holder.

