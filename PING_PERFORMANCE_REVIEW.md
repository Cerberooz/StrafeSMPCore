# Cell inspection and ping review

Reviewed 2026-10-09 by the primary agent, GPT-6 Luna High (arena management), and GPT-6.1 Sol High (whole plugin). This is a source review; no gameplay code or server configuration was changed and no live profile was available.

## What the evidence establishes

- Entering an idle cell from the admin menu and returning to spawn repeatedly increases the inspecting player's displayed ping. A provided image shows approximately 100 → 596 → 576 → 350 → 126 ms.
- The image reports young-generation GC pauses of 10 and 19 ms. These are GC durations, not proof that the entire corresponding ticks were short. The image does not establish a 500 ms main-thread stall.
- Another player's simultaneous spike has not been established. Their separate spikes cannot establish a shared network bottleneck.
- One cell is CAPTURING; other cells are NEW or READY. That matches the single-capture design.
- Paper anti-xray is enabled. Its effective per-world mode, height, block lists, permission bypass, view distance, and Leaf chunk/network settings have not been supplied.
- Server/proxy configuration, current jar contents, live CPU/storage/network metrics, and a Spark profile are not available in this checkout. Source risks are not confirmed causes of the deployed ping spike.

## Highest relevance to the reported trigger

### 1. Inspection triggers normal world chunk delivery; the center chunk is already preloaded

[BattleService.java](C:/Users/ongma/IdeaProjects/StrafeSMPCore/src/main/java/cerberooz/cerberooz/strafeSMPCore/battle/BattleService.java:1452) loads the cell's center chunk asynchronously, checks that it is loaded, holds a plugin ticket, reads the surface height, and calls the synchronous teleport helper at line 2790. It releases the ticket afterward.

The destination chunk is explicitly loaded and ticketed before this call. Therefore the use of synchronous teleport is not, by itself, evidence that an unloaded destination chunk blocks the main thread. The surrounding view-distance chunks are not explicitly preloaded by this inspection path. World entry can require loading/generating and sending those chunks, even if all template chunks were captured previously and subsequently unloaded.

Idle READY/DISABLED inspection does not create recovery snapshots, apply a personal border, change game mode, or activate match TAB. An ACTIVE-cell visit takes the spectator path and has additional costs. An external `/spawn` command is not implemented by this plugin; its handler and other plugins' world-change handlers are outside this source review.

Potential improvement: use an asynchronous inspection teleport with completion cleanup and duplicate-request protection. It makes the destination-load guarantee more robust, but will not remove the client chunk stream. Pre-generating the world plus a view-distance margin avoids generation during entry; it does not avoid loading, encoding, or sending terrain. A bounded preload/entry pipeline may smooth load at the cost of a short preparation delay and temporary chunk tickets.

### 2. Anti-xray increases outgoing chunk work and can increase network load

Paper obfuscates terrain sent to clients. Mode 2 randomizes fake blocks throughout chunk sections; mode 3 randomizes by layer and is documented to reduce joining network load by approximately a factor of two. Mode 1 is less computationally intensive on clients, with different protection coverage. Adding air to the hidden list can also cause client FPS issues.

This is consistent with travel-triggered chunk-packet pressure, but is not proof of the cause. Anti-xray permission bypass is crucial: with `use-permission: true`, operator status or `paper.antixray.bypass` normally bypasses anti-xray. The inspecting admin may therefore not receive obfuscated terrain at all. Check effective settings before attributing the spike to anti-xray or changing its mode.

Potential improvements: if mode 2 is confirmed to contribute, evaluate mode 3 with equivalent protection requirements; lower send/view distance or tune chunk-send rates based on actual profile and network capacity. Tradeoffs are shorter viewing range, slower terrain arrival, or different protection behavior. Do not change compression or WireGuard MTU blindly.

Source: [Paper anti-xray documentation](https://docs.papermc.io/paper/anti-xray/), [Paper teleportation documentation](https://docs.papermc.io/paper/dev/entity-teleport/).

### 3. Arena preparation continues without queued demand

[ArenaCellService.java](C:/Users/ongma/IdeaProjects/StrafeSMPCore/src/main/java/cerberooz/cerberooz/strafeSMPCore/battle/ArenaCellService.java:302) starts the next NEW cell whenever no capture/job is active. This is not gated on `demand` or waiters. The bundled config enables missing-chunk generation, a 1000-block border, and a default derived pitch of 128 blocks: 49 candidate cells, 64 chunks per complete cell, up to 3,136 chunk captures before early biome/lava/water rejection.

Each capture requests a chunk asynchronously, creates a Bukkit snapshot on the main thread, then copies its full vertical range through FAWE. [FaweCellBackend.java](C:/Users/ongma/IdeaProjects/StrafeSMPCore/src/main/java/cerberooz/cerberooz/strafeSMPCore/battle/FaweCellBackend.java:25) serializes, hashes, and forces schematic and metadata files to disk on worker threads. Capture is paced one chunk per configured interval and normally has one job in flight. Async CPU, allocation, generation, and disk activity still share host resources with networking and gameplay.

Potential improvement: prepare a configurable small pool of READY cells, then expand according to queue/practice demand. Require pregeneration or make generation opt-in. Tradeoff: matches may wait while a depleted pool is replenished. A pool target must account for cells unavailable for inspection and for pending allocations without starving practice or ranked matches.

### 4. Every restart restores completed cells, including READY cells

[ArenaCellService.java](C:/Users/ongma/IdeaProjects/StrafeSMPCore/src/main/java/cerberooz/cerberooz/strafeSMPCore/battle/ArenaCellService.java:128) changes completed, non-disabled cells to RESETTING on startup. This is deliberate crash-recovery protection because READY metadata can be durable before Minecraft has flushed terrain changes to region files. Restarting does not mean the arena becomes idle immediately.

Potential improvement: stage restoration according to recovery and supply needs, or design a durable clean-shutdown protocol that is safe with world saves. Tradeoff: fewer immediately available arenas. Simply skipping READY restoration would weaken crash recovery and should not be done without a correctness design.

## Other confirmed costs in the plugin

These code patterns exist; their actual cost depends on population, entity density, recipes, items, commands, and profile data.

| Area | Evidence and trigger | Improvement and tradeoff |
| --- | --- | --- |
| Reset entity cleanup | `ArenaCellService.java:338` collects nearby entities over the whole cell before limiting removals to 128. The pre-restore chunk loop at line 405 limits removals; the post-restore chunk loop at line 417 removes all non-player entities without that cap. Dense chunks can spike even though FAWE itself runs on workers. | Budget enumeration/removal in chunk-sized passes and complete cleanup before READY. More reset passes and longer arena turnaround. |
| Custom brewing on chunk unload | `RecipeBrewing.java:43` scans all tracked stands and the round-robin queue for every unloaded chunk. World travel can unload many chunks. | Index stand keys by chunk and lazily discard obsolete queue entries. More bookkeeping; retain brewing cancellation and unload semantics. |
| Custom brewing discovery/tick | `RecipeBrewing.java:48` snapshots tile entities from up to four chunks per tick; line 50 processes up to 64 stands. Ingredient matching and job inputs clone item data; stand state updates repeat. Applies only when custom brewing exists. | Time-budget discovery and processing, cache immutable matching data, avoid redundant updates. Preserve brew durations based on elapsed ticks; may discover stands later. |
| Brewing interaction order | `RecipeBrewing.java:41` calls `getState(false)` before checking whether custom brewing is present. | Check enabled recipes and block material first. Small safe allocation reduction; not an explanation for large travel spikes alone. |
| Amethyst Elytra polling | `AmethystElytraController.java:94` copies inventories for every online player every five ticks and issues a 200-block nearby-player query for carriers/locked players. `CustomItemsModule.java:663` repeatedly resolves config/material and reads item metadata while identifying items. | Cache parsed item settings, read metadata once, stagger updates or track carriers with robust invalidation. Preserve detection latency and shared player lockout; does not justify disabling combat rules. |
| Team homes/warps | `TeamCommand.java:281,303` and `TeamAdminCommand.java:247` use plain teleports without this inspection path's explicit async chunk preload. | Async destination preparation/teleport with revalidation. Command completes later; still streams destination chunks. |
| Admin name lookup | `TeamAdminCommand.java:254,267` uses name-based `Bukkit.getOfflinePlayer`. An uncached name can require profile work. | Cache-only lookup or asynchronous profile resolution with main-thread application. Admin command may wait for lookup. Independent of idle-cell visits. |
| Matchmaking | Pair construction/sorting remains quadratic on the main thread for populated solo/team queues. Candidate eligibility is precomputed once per entry. | Bounded worker on immutable snapshots and main-thread revalidation, or reduce candidate enumeration while preserving fairness. Added latency/stale-result handling; unrelated to an idle inspection with empty queues. |
| Rank placeholders | Team ranking sort is cached per tick; solo visibility filtering can rebuild over all rated players when its cache expires/revision changes. Team roster placeholders sort rosters. | Longer-lived immutable cached rankings/rosters with reliable invalidation. Avoid ranking staleness beyond the accepted interval. |
| Team storage | Item cloning/serialization occurs on the main thread before DB submission (`TeamService.java:995,1447`). Rich nested item data can be expensive. | Bound/measure serialization and separate safely copied data from persistence work. Preserve item integrity. Independent of ordinary world travel. |
| Vote/Media rewards | Vote rewards are sequential per player but not globally capped across all players; command dispatch may coincide. Media already limits dispatch preparation globally. External command handlers run on the main thread. | Shared per-tick command budget or provider-specific async APIs. Rewards may arrive later; arbitrary Bukkit commands cannot safely be moved wholesale off-thread. |
| Match TAB | Initial application pushes 40 slots plus header/footer; removal clears/restores state. Only participant/spectator sessions use this override. | Measure before reducing refreshes; updates are already skipped for unchanged strings. Lower refresh rate makes displayed state less current. |
| Chat/particles | Clear-chat sends up to 200 messages per target on explicit use. Sword kill helix emits two particle calls per tick for 12 ticks per kill. | Aggregate/budget only if a profile links them to load. Neither automatically triggers on idle cell inspection. |

## Areas that do not provide a direct idle-inspection blocking path

- Account and points HTTP work uses worker submission, `sendAsync`, deadlines, and bounded outstanding requests. No blocking `.get()`/`.join()` tied to world changes was found.
- Database gameplay work is submitted to a bounded worker. Team and alliance blocking loads occur during startup, not every visit.
- FAWE template copy/restore and durable file forcing occur on arena workers/journal threads. Main-thread chunk callbacks, snapshots, and entity operations remain separate costs.
- Custom-item resource import/config migration and synchronous storage setup occur at startup/reload; there is no automatic resource-pack regeneration on idle cell world entry in this source.
- Inspection does not itself release a match lease or queue a cell reset on departure.

## Controlled verification

1. Use an idle READY cell and no active match. A second player stays still at spawn; record whether their spike is simultaneous, not just whether they sometimes spike independently.
2. Run `spark profiler start --thread * --timeout 120` and `spark tickmonitor --threshold-tick 100` on the backend. Reproduce two visits and returns while recording exact timestamps. A screenshot of ping/GC alone cannot identify the expensive stack.
3. During the same run, observe the proxy's CPU/network and TCP send queues. If the proxy/backend use WireGuard, run timestamped ping through the tunnel from the proxy to the backend's tunnel address. ICMP measures tunnel latency, not the Minecraft TCP send queue, so a stable result does not rule out queued chunk traffic.
4. Determine the effective anti-xray configuration, admin bypass, and world view/send distance. If obfuscation applies, repeat a controlled per-world A/B test after restart, changing only that world's anti-xray setting. Restore protection after comparison; use a maintenance/test environment where ore exposure is acceptable. Paper requires restart for anti-xray changes.
5. Compare the same READY-cell journey through a normal world teleport command versus the menu. If both reproduce the spike, the common chunk/world-entry path is more likely than menu logic. Menu inspection must remain excluded from live resetting/capturing cells.
6. If profiles point to plugin capture, compare with background preparation stopped in a test deployment that retains existing READY metadata and safely prevents new jobs. The current enabled flag is checked at startup; changing it and reloading does not pause an already-started arena timer. Disabling it and restarting also leaves the cell menu without its loaded registry, so that alone cannot reproduce the identical menu journey.

Collect chunk-load/generation, anti-xray, encoding/compression, network event-loop, FAWE, brewing, GC, and disk stacks alongside timestamps. Main-thread samples alone may miss networking/worker pressure. If Spark is installed on Velocity, its command prefix is `sparkv`; capture it simultaneously.

Sources: [Spark command guide](https://spark.lucko.me/docs/Command-Usage), [Paper profiling](https://docs.papermc.io/paper/profiling/), [Paper anti-xray](https://docs.papermc.io/paper/anti-xray/).

## Recommended order

## Follow-up: only the inspecting player's ping rises

The user subsequently confirmed that only their ping rises during arena entry. This strengthens the hypothesis of per-connection chunk delivery, compression/obfuscation, or client processing. Background capture, restoration, brewing, and elytra work remain potential contributors, but are weaker explanations for a consistently isolated teleport spike. A shared stall can still be missed by a stationary observer's infrequently refreshed ping display.

Re-reading the current inspection path confirms that it loads only the center chunk; it does not explicitly start a new capture or reset. READY-cell capture completion does not guarantee all surrounding view-distance chunks are generated or kept loaded. Brewing unload scans run on the shared server thread, and chunk-load discovery processes up to four chunks' tile entities per tick. Elytra queries run for carriers/locked players every five ticks and do not load chunks; unchanged item metadata is not resent.

An especially relevant first-party support response describes teleport/login ping spikes from chunk floods and anti-xray's reduced packet compressibility, recommending mode 3 or reduced chunk sending rates: [PaperMC support discussion](https://forums.papermc.io/threads/ping-spikes-after-teleportation-joining-the-server.1470/). This is supporting evidence for the mechanism, not confirmation of this deployment's cause. [Paper's anti-xray documentation](https://docs.papermc.io/paper/anti-xray/) documents mode 3's approximate twofold reduction in joining network load. [Paper global configuration](https://docs.papermc.io/paper/reference/global-configuration/) documents `chunk-loading-basic.player-max-chunk-send-rate` as a per-player chunks-per-second limit, not a bandwidth limit.

Prioritize controlled anti-xray applicability/mode and chunk-send/view-distance comparisons with the same cell, client, connection, and background workload. Record in-game latency, ICMP latency, client frame behavior, backend/proxy all-thread profiles, and preparation state together. No settings or gameplay code were changed in this follow-up.

First establish anti-xray applicability and collect the teleport profile with a stationary observer. Address whole-grid capture and chunk-unload brewing work as concrete efficiency improvements if implementation is requested. Async teleport is a robustness improvement, not a guaranteed fix for a destination whose center chunk is already loaded. Choose networking, view-distance, anti-xray, or chunk-generation changes from measured results rather than disabling unrelated modules.
