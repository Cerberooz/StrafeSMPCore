# AXIR Discord Interface

Optional StrafeSMPCore module using the existing DiscordSRV bot and AxInventoryRestore player-inventory saves. No separate bot or API service is required. Ender Chests are never displayed, packed, or replaced.

## Enable

1. Install the updated Core JAR and restart. Keep AxInventoryRestore (3.15.1 baseline) and DiscordSRV 1.30.1 installed.
2. In `config.yml`, set `modules.axir-discord-interface.enabled: true`.
3. In the generated `axir-discord.yml`, set your Discord `guild-id` and `allowed-role-ids` and/or `allowed-user-ids`. Use quoted Discord IDs. A matching user **or** role grants access; an empty list combination denies everyone. Discord Administrator is not a bypass.
4. Run `/strafe reload` or restart. The bot needs the `applications.commands` OAuth scope and View Channel, Send Messages, Embed Links and Attach Files permissions in the desired channels. DiscordSRV must have its normal member access configured.
5. Use `/axir view <username>` or `/axir save <username>` in Discord. Save requires an online player. Names use AxIR's own resolver, matching its in-game `/axir view` selection even when historical names are duplicated. An explicit UUID selects that exact historical identity; inventories from different UUIDs are never combined.

The module registers through DiscordSRV's coordinated slash-command provider. It does not replace other plugins' command registrations. Its shaded JDA 4 version supports ordinary guild text channels; thread/forum browsers are explicitly rejected. No DM use. Browsers are public to people who can read the channel, but only allowlisted staff can operate controls. Choose staff channels when the inventory should be private.

## Browsing

Choose **All** or an actual AxIR category, then select a save or use Newer/Older. Each page contains at most 25 saves; categories and items paginate when needed. Death cause/killer is shown exactly when recorded by AxIR. Times are UTC. Saved coordinates are hidden.

The image shows armor, cached front-facing skin (Steve fallback), offhand, storage and hotbar. Select an item for its name, quantity, material, durability, enchantments and lore. **Open shulker** and **Back to parent** navigate nested contents. Exclude a whole slot or individual shulker contents. Excluding a parent discards descendant exclusions; its children cannot be individually included until the parent is included again. Switching saves clears selection, container navigation and exclusions. An included empty shulker is still a valid item.

`/axir save` verifies a new AxIR database row with a unique request marker before claiming success. It previews that exact stored record. AxIR can reject a save because the inventory is empty, its backup event was cancelled, the player has `axinventoryrestore.dontsave`, or its storage is unavailable. A preview/image error does not mean a confirmed save failed; select the save again to retry.

## Refunds

Both actions refund the entire saved inventory minus exclusions. Both require an actor-bound private confirmation with fresh authorization.

* **Refund shulkers:** loose items are packed into shulker boxes; saved shulker boxes retain their contents/metadata after exclusions. Current inventory is preserved. Armor/offhand are not used as delivery space. Full storage waits without dropping any overflow. A payload requiring over 36 boxes is rejected; exclude some boxes or use replacement.
* **Replace inventory:** replaces storage, hotbar, armor and offhand. Excluded slots become empty. This does not replace the Ender Chest, crafting grid, XP, location or health. All-excluded payloads are disabled.

Offline recipients remain queued until login. Combat (PvPManager when installed), matches, queues, spectators, transfers/recovery, mole activity, open inventories and a held cursor item pause delivery. Join/inventory-close wake relevant requests; fallback eligibility is every 30 seconds, with at most one global delivery attempt each 10 ticks. Busy states and inventory contents are checked again after the safety journal is written and authorization is refreshed. Third-party activity systems without a Core/PvPManager integration cannot be detected automatically.

Refunds are keyed by player UUID, not a later username lookup. Payloads are frozen in `plugins/StrafeSMPCore/axir/refunds.db`; AxIR deleting the original backup cannot alter a confirmed refund. Duplicate clicks on the same confirmation cannot create duplicate operations. An unresolved refund for the same player/backup blocks another. Intentional repeats are allowed only after explicit confirmation showing the previous completed request ID; history is rechecked transactionally.

Delivery updates are ordinary bot messages in the original channel, mentioning only the confirming staff member. Retries are separate from item delivery. Failed notices retry once per minute, up to 10 attempts, then remain dead-lettered in SQLite (`notices.sent=-1`); they cannot starve later notices. Check Refund history if notifications cannot be sent.

## Recovery and history

Refund history shows the latest 25 requests, their current state, retry/cancel controls, and a read-only **View safety copy** image captured before delivery. Pending refunds can be cancelled or retried. Applying refunds cannot be changed mid-commit.

The journal and Minecraft playerdata are separate persistence systems. They cannot commit atomically. An interrupted apply, uncertain journal write, or missing persisted playerdata receipt is held as **REVIEW**, never automatically replayed. Inspect the player's current inventory and safety copy. Then either **Mark delivered**, or cancel the review only after confirming it was **not delivered** and create a new refund. Resolution does not add/remove items. No automatic rollback and no synchronous `Player.saveData()` is used. A repeat warning can be bypassed by an incorrect manual “not delivered” resolution; these controls intentionally trust allowlisted staff's inspection.

Reload/shutdown invalidate browsers/confirmations and stop new applications. Journal work drains on its worker; a new module instance waits asynchronously for the old journal owner before startup recovery. Never delete `axir/refunds.db` to fix a queued delivery. Back up it consistently using SQLite's backup tooling or while the server is stopped (include WAL if making a live filesystem copy).

Completed/cancelled snapshot BLOBs and safety images expire after `audit-retention-days` (default 90). Request metadata, repeat proof and receipt-audit markers remain. Pending/REVIEW snapshots never auto-expire. Archiving frees reusable SQLite pages; it does not immediately shrink the database file. A 64 MiB free-space guard prevents accepting/preparing new payloads on a nearly full disk. Monitor storage and export required safety evidence before expiry.

## Performance and compatibility

No JDBC waits, HTTP requests or image rendering run on the server thread. AxIR reads run on AxIR's serial queue, including its H2 shared-connection mode; the refund journal uses its own serial SQLite worker. Queries use parameters and save pages are bounded. The AxIR adapter checks major version, required methods and schema before becoming available. It is based on the 3.15.1 internal schema; compatible newer 3.x releases are capability-checked, **not universally guaranteed**. No AxIR schema migration is performed. Its own internal inventory decode performs a primary-key lookup without an exposed statement timeout; a 15-second future timeout bounds the UI response but cannot forcibly cancel that upstream JDBC call. Configure AxIR's connection/socket timeouts as appropriate.

Bukkit snapshot cloning, item metadata, serialization and the final inventory mutation run on main, as required for safe item access. Minecraft 1.21.11 43-slot inventory arrays are supported when the trailing BODY/SADDLE equipment slots are empty; those two slots are outside the refund scope. Nonempty unsupported extra equipment is rejected rather than silently discarded. Application preserves the server inventory array size and changes only the 41 managed slots. These are occasional staff operations, capped at 41 managed root slots, 2 MiB snapshots, 3 container levels and 2,048 nonempty item nodes. Large/custom NBT can still make serialization costly; these limits are not a guarantee of zero tick cost. Pending polls read metadata only, not every frozen payload. Default limits: 20 sessions, 10-minute session expiry, 128 pending refunds, 5/player, one image worker, queue 16, PNG cache 32 MiB, decoded icons at most 16 MiB (or half the configured PNG cache), skin cache 64 entries. Completed audit metadata grows with operation count; retained binary data is the main storage cost (up to approximately 6 MiB/request before SQLite/WAL overhead).

Runtime images use bundled static icons and Java2D, with no headless Minecraft process, external rendering service or per-request model parsing. Vanilla flat item icons use their actual inventory-model texture layers (including aliases and composited layers). Block icons are baked from inherited model elements, UVs and GUI transforms; common chest/shulker/skull special models use entity textures. Inventory/shulker backgrounds and the ASCII font come directly from the client JAR. The 528-pixel-wide GUI draws flat 16-pixel icons at exactly 3x and baked model icons at their native 48-pixel size, using nearest-neighbor sampling. Discord may still resize the displayed attachment. The software bake uses static lighting and default tint/frame state; it does not reproduce every special renderer or dynamic item component. Unsupported definitions are listed in artifacts/axir/icon-bake-report.json and retain an available material fallback. Custom pack changes do not automatically rebake icons. Put a pre-rendered PNG in `axir/icons/<custom_item_id>.png`, `<namespace_item_model>.png`, or `<material>.png` (lowercase). Overrides must be <=256×256 and under 256 KiB. Reload to clear caches. Unknown models use a labelled material fallback; glint and arbitrary resource-pack predicates are not simulated. `tools/axir/bake_icons.py` documents reproducible offline baking from a local Minecraft client JAR. Minecraft artwork belongs to Mojang/Microsoft.

## Verification

Run `./gradlew verifyAxir verifyBattleFlows` explicitly. Normal `build` remains packaging-only. AXIR verification covers real SQLite transactions/restart fencing, idempotency/repeat proof, queue limits, stale-state protection, notification retries, retention, permission configuration, nested exclusions, atomic overflow refusal, native JDA component limits, actual delivery coordination with mocked Bukkit boundaries, and real Java2D renders in `artifacts/axir/`.

Live Discord interaction delivery and your production AxIR storage still need a staging smoke test: save/view a player, inspect a shulker, exclude an inner item, refund online/offline, free full-inventory space, and revoke the confirming role before delivery. Neither a live Discord bot token nor a production AxIR database was used in local verification.
