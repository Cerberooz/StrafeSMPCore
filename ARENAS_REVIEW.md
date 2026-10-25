# Arena implementation review

Independent static review: GPT-6 Luna, high reasoning, requested by the user.

The review covered allocation, queue lifecycle, recovery ordering, FAWE work, entity cleanup, configuration resizing, and main-thread work. Feedback led to:

- Durable reservation before delivering a lease and durable READY after restoration.
- Restoring all completed original templates on server startup, including previously READY cells.
- Quarantined cells while resetting; protected player entry, admin inspection, fluids, pistons and entity changes.
- Bounded active cell/chunk budgets, chunk-sized work and performance hysteresis.
- Recovery completion before releasing occupied cells, safe late acquisition cancellation and bounded preload time.
- Checksummed original templates with explicit paste coordinates, disabled edit history and bounded cleanup.
- Non-finite configuration defaults and avoiding repeated world-border update packets.

The reviewer found no unresolved P1 issue in the supported full-server restart/crash/kill paths. This is a static assessment, not proof of runtime behavior. Plugin hot-unload/re-enable across classloaders is unsupported; use a full server restart.

`compileJava` and `shadowJar` succeeded. No tests or live Paper/Leaf gameplay, load, or crash checks were run. The inventory preview is illustrative.

## Shrinking border follow-up

GPT-6 Luna High reviewed the restored vanilla border, fixed-boundary movement/teleports/mounts, escalation resets, loot/recovery, and final sudden death. Its initial concern about virtual border timing was checked against exact Paper 1.21.11 source and withdrawn: [ServerPlayer](https://github.com/PaperMC/Paper/blob/ver/1.21.11/paper-server/patches/sources/net/minecraft/server/level/ServerPlayer.java.patch) ticks personal borders; [WorldBorder](https://github.com/PaperMC/Paper/blob/ver/1.21.11/paper-server/patches/sources/net/minecraft/world/level/border/WorldBorder.java.patch) prevents duplicate advancement within a server tick.

Feedback applied: use server ticks for cumulative damage, rollover-safe differences, retry suppressed damage pulses, and reset exposure only after accepted movement. The reviewer found no remaining concrete issue in the requested paths. This remains static validation; no live Leaf client movement, PvPManager interaction or combat checks were run.
