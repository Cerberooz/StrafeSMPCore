# RTPQ

RTPQ is a particle-only 3D random-teleport queue, independent of command portals and the resource pack. Each zone is an exact collection of marked block spaces and can have any irregular shape, gaps or separate layers. Players queue automatically while standing on a placed solid marker, or while their feet are inside a virtual marked space in an enabled zone. Every batch chooses one destination area and finds distinct safe landing columns nearby for the players present when the cycle starts. Leaving the zone, teleporting away, disconnecting or dying removes a player. Players who enter during an active search wait for a later cycle. Active battle/identity/recovery locks, spectators and mounted players are excluded. Existing teleport cancellation protections still apply.

Each zone repeats continuously, even when empty. The default cycle is 60 seconds and the animation lasts three seconds. The countdown marks the next scheduled batch; safe-ground search, work queued behind another zone, and the animation can delay actual departure. Queue membership is ephemeral and countdowns restart on reload/server restart. Settings persist in `plugins/StrafeSMPCore/rtpq.yml`; `modules.rtpq.enabled` controls operation.

## Setup

Requires `strafesmpcore.rtpq.admin` (operator by default) or `strafesmpcore.admin`.

```text
/rtpq create lobby
/rtpq blocks lobby
/rtpq destination lobby add survival -5000 5000 -5000 5000
/rtpq interval lobby 60
/rtpq effect lobby SWIRL 3
/rtpq particle lobby CHERRY_LEAVES
```

`/rtpq blocks lobby` gives 64 solid lime concrete markers bound to that zone. Place them where players should stand to queue. Each successfully placed marker adds exactly that block's position; placing markers apart never fills the space between them. Players standing on top of a marker count as inside the queue, so irregular platforms and different heights work. The shared departure animation rises above solid markers; idle zones emit no passive particles. Old tagged structure-void/glass items are accepted and become solid lime concrete when newly placed. Previously placed structure voids and virtual spaces retain their saved behavior; place the new markers at those positions to make them solid.

Use **Markers: Shown/Hidden** in the zone GUI, or the commands below, to switch between solid setup markers and an invisible walk-through zone:

```text
/rtpq markers lobby hide
/rtpq markers lobby show
/rtpq markers lobby toggle
```

Hiding replaces only the placed marker blocks with air; their exact saved positions remain active queue spaces. Showing restores those owned markers into empty spaces. The per-zone `markers-visible` setting defaults to `true` for existing configs and persists across restarts. Visibility changes preserve the countdown, destinations and active batch. New markers placed while hidden also inherit that setting. Solid placement waits until players move clear of each cell, and unrelated blocks obstructing a marker are preserved. No passive particles are added. Changes are deduplicated and applied at most 128 cells per tick, without force-loading chunks; chunk loads apply the current saved state.

An RTPQ admin can break a marker to remove that one space. Other players cannot break them; explosions and pistons cannot move or destroy them. Cancelled placements or breaks do not edit the zone. All blocks in one zone must belong to the same world; different zones may occupy gaps in each other's enclosing bounds, but cannot share actual marked spaces. Each axis is limited to 128 blocks, with at most 32,768 explicitly marked cells per zone.

Commands can also mark or unmark virtual spaces without placing a physical block:

```text
/rtpq add lobby
/rtpq add lobby 10 65 20
/rtpq remove lobby
/rtpq remove lobby 10 65 20
/rtpq clear lobby confirm
```

Without coordinates, `add` uses the block space at your feet and `remove` also recognizes a solid marker you are standing on; explicit coordinates use your current world. `clear` removes only the zone shape and preserves destinations, intervals and particles. The GUI includes **Remove Block Here** and a confirmed **Clear Zone Shape** action. Physical markers are cleaned up at no more than 128 per tick after clear/remove/delete, without loading chunks. Solid marker ownership persists across restarts; cleanup resumes when an unloaded chunk loads. Ordinary concrete at virtual selections is never removed by this cleanup.

Existing corner-based zones still load compactly and retain their original coverage, settings and saved animation. Clear their shape, then place new markers to replace that coverage with an irregular selection. No config-folder reset is needed. Removing individual cells from an old selection also works and persists as exclusions; old physical corner glass becomes ordinary glass when the shape is cleared.

`/rtpq` opens the zone list; `/rtpq edit lobby` opens settings. The GUI configures zone blocks, enable state, interval, destination worlds, coordinate bounds, allowed/excluded regions, animation and animation duration. Name/number/list entries use an anvil input. All settings are also accessible through commands. `/strafe rtpq ...` offers the same actions.

## Destinations

```text
/rtpq destination lobby add world_two -10000 10000 -8000 8000
/rtpq destination lobby bounds survival -4000 4000 -3000 3000
/rtpq destination lobby regions survival warzone,event_area
/rtpq destination lobby exclude survival spawn,shops
/rtpq destination lobby regions survival none
/rtpq destination lobby remove world_two
/rtpq enabled lobby off
/rtpq reload
/rtpq delete lobby confirm
```

Each listed world has independent inclusive X/Z bounds and two region-ID lists. Empty allowed-regions means any terrain within those bounds, rather than requiring WorldGuard's `__global__` region. Any allowed region may match; any excluded region vetoes the landing. World border and both feet/head positions must also pass. Region sampling uses clipped region bounds and tests the exact region shape/height. Excluded region checks also apply to scattered landings. Missing worlds are skipped; missing named regions or unavailable WorldGuard make that destination unusable, so a typo never silently opens a forbidden area. Other valid destination worlds may still be chosen. WorldGuard is optional for targets without region constraints. There is no additional blanket rejection of every region or claim; configure exclusions for areas to avoid.

RTPQ finds solid ground with passable feet/head space, rejects water/lava, waterlogged blocks and common damage blocks, and avoids tree surfaces. Passable grass/plants are accepted. Normal/End worlds search down from the heightmap; Nether worlds search below the roof, so safe Nether caves are supported instead of roof landings. It does not invoke BetterRTP commands or require that plugin. Destination ground is rechecked before each teleport. No unsafe fallback is used: a failed group search leaves participants queued for the next scheduled cycle. `scatter-radius` defaults to eight blocks (configurable 2–32); landing columns must be distinct and within 12 vertical blocks of the central point. A region/patch too small for the group may fail, even when it can fit one player.

## Placeholders

```text
%strafesmpcore_rtpq_count_lobby%
%strafesmpcore_rtpq_countdown_lobby%
```

Replace `lobby` with the zone ID. Count is currently queued players; countdown is whole seconds until the next scheduled batch. `%strafesmpcore_rtpq_count%` and `%strafesmpcore_rtpq_countdown%` use the requesting player's current queue, or return zero outside a queue. All placeholder reads use published memory snapshots.

## Animations and performance

Shape and particle are independent. Shapes: `SWIRL`, `SPIRAL`, `HELIX`, `VORTEX`, `RINGS`, `STORM`. Every effect is one cohesive animation centered and scaled to the entire zone, with positions fitted to the marked shape. Particles above solid markers remain visible while sharing the same phase and geometry. Shape samples and the animation phase are shared; there is no separate animation per block or participant. Departure effects run after landing spots are found; arrivals get a short portal burst. No textures or display entities are required.

Every particle in the server's Bukkit `Particle` enum is available through tab completion and the paginated particle picker. For example:

```text
/rtpq effect lobby SWIRL 3
/rtpq particle lobby SOUL
# Soul Swirl; change just the shape or particle to mix and match:
/rtpq effect lobby SPIRAL 3
/rtpq particle lobby CHERRY_LEAVES
# Cherry Spiral
```

The zone menu separates **Animation Shape**, **Particle Type**, **Animation Duration** and **Particle Settings**. Particles requiring additional data use configurable defaults, so selecting dust, block/item fragments, vibrations, trails or spells supplies the correct data automatically. Compatible settings can be edited in the GUI or with:

```text
/rtpq particledata lobby color FFB7D5
/rtpq particledata lobby end-color 8DEFFF
/rtpq particledata lobby size 1.2
/rtpq particledata lobby block minecraft:cherry_leaves
/rtpq particledata lobby item PINK_PETALS
/rtpq particledata lobby power 1
/rtpq particledata lobby duration 20
/rtpq particledata lobby delay 0
```

Colors are six-digit RGB hex. Dust size is 0.01–4; power is 0–4. `duration` controls trail/vibration travel time in ticks (1–200), and `delay` controls shriek delay in ticks (0–200). These differ from the whole animation's duration in seconds. Only settings applicable to the chosen particle affect its appearance. Some Minecraft particles require an appropriate environment, such as water, to remain visible. Old combined names such as `CHERRY_SWIRL` and `SOUL_HELIX` remain accepted; saved legacy settings retain their shape and particle.

One shared task handles all zones. Entry detection scans online players twice per second using a chunk-indexed zone lookup and hash-set block membership; an immediate boundary check for already queued players removes leavers. Idle zones cause no destination searches. One group search runs at a time, with fair waiting between due zones, one column attempt per tick, at most one outstanding async chunk load, 48 center attempts, at most 64 held chunks and a bounded neighbor search. Chunk loads time out after 15 seconds, group work after 90 seconds. Tickets release on completion/cancellation/disable. Teleport starts are limited to two per tick and four in flight. Departure animation emits 32–96 points per step, at most ten steps per second at normal tick rate, independent of participant count. Geometry uses one shared phase with a bounded, cached sample for fitting points to the irregular shape, and broadcasts once per point; particle data is prepared once per departure. Configuration writes are coalesced on a dedicated worker and atomically replaced; GUI status refreshes once per second. Chunk generation itself still has a cost, so pregenerating destination terrain helps.

Run `gradlew.bat --offline verifyRtpq`. Verification covers irregular shapes and gaps, legacy compatibility, marker placement/breaking/cancellation, persistence, permissions, every particle data type, world/region lists, safe grouped landings, departure/removal behavior, continuous countdowns and GUI navigation using mocked Paper boundaries; validate actual terrain generation, protection plugins and particle appearance on a staging server.
