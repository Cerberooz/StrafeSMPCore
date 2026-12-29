# Cave Dweller — Moler's Dream

Cave Dweller is a Netherite Pickaxe available in `/strafe items`. Its existing `molers_dream` item/model identifier, enchantments and durability are preserved. The configurable brown-gradient description is:

- Moler's Dream (Right-Click)
- Pulls the target into a mole fight
- Cooldown: {cooldown}s

## Activation and casting

Right-click an eligible enemy Survival player or mob within three blocks and line of sight. Teams, allies, protected targets, mounts, oversized/leashed mobs and players in another activity remain excluded. The caster must stay in Survival and remain within 50 blocks of the target in the same world. Cave Dweller is required only for the initial right-click; switching to another item or an empty slot after selection does not cancel preparation or teleportation. Initial line of sight is not required throughout preparation.

White particles surround the target while the arena builds. Darkness I and Slowness I are refreshed once per second, expire within three seconds without refresh, and are removed on successful entry, cancellation, disconnect or shutdown. Existing potion effects and external replacements are preserved. Caster feedback is green without a prefix; target feedback is red without a prefix.

Selection: “You feel yourself sinking into the depths of the mine...”

Cancellation: “You no longer feel the depth chasing you”

After both entities teleport successfully, the **Call** goat horn (`minecraft:item.goat_horn.sound.5`) plays once to each participant who is a player, at their arrival position. Players within a three-dimensional 32-block radius of the target's position immediately before teleport also hear it from that departure point. Overlapping recipients hear it only once. Failed or cancelled entry plays no horn. This replaces the previous stone-breaking success cue.

Teleport waits for both completed FAWE construction and the minimum five-second cast. Escape or failed entry consumes no cooldown. The player-wide cooldown is consumed after both entities enter; its deadline is journaled and survives restarts. PvPManager's supported scoped teleport exemption leaves existing combat tags unchanged.

Admins can run `/strafe items resetcooldown [player]` to clear Cave Dweller's player-wide cooldown and item overlay. Omitting the player targets yourself; console must specify an online player. Reset updates the journal asynchronously so the old cooldown cannot return on reconnect/restart. It does not cancel an active cast; a cast completed after the reset starts a new cooldown normally.

## Permanent chambers

A chamber is 38×33×38, near Y=0 in the same world, with a two-block obsidian shell, stone interior and two 3×3×3 air pockets separated by four stone blocks. Survival combat, mining, building, escape and normal drops continue. No winner, points, automatic return or match rules are added.

**Construction replaces existing terrain and containers permanently.** Water, lava, waterlogged blocks, unbreakable blocks other than bedrock, containers, mobs, players, drops and XP do not disqualify a location. Completed or partially cancelled chambers are never restored. No entity or loot cleanup runs afterward. Existing permanent chambers may be built over again.

Apart from bedrock clearance, the only spatial rejection is overlap with a physical WorldGuard region, independent of its flags, membership or operator bypass. An indexed full-volume intersection query checks cuboids and polygons; checking only corners would miss regions inside the volume. Up to nine nearby positions are tried. WorldGuard's global/template regions have no physical area. Its point flags (`pvp`, `mob-damage`, `damage-animals`) do not add a casting gate at the source or destination; physical region overlap of the arena is the WorldGuard placement rule. Player casts still require world PvP to be enabled and respect PvPManager target protection. Ordinary damage events remain subject to the server's normal combat protection. If WorldGuard is absent, there is no region-overlap restriction. An installed but unavailable WorldGuard integration fails closed rather than guessing that the area is unprotected.

Normal casting requirements, cooldowns, loading/build failures and the preparation deadline still apply. Chunk loading/generation is asynchronous. FAWE owns the asynchronous block writes; there are no block-by-block Bukkit terrain scans or validation passes. The entire shell starts at least 16 blocks above the world's minimum height. In the Nether it also ends below Y=112 to avoid the bedrock roof. Preferred Y values below this range are raised; values above the Nether safe range are clamped down. FAWE's destination mask never overwrites existing bedrock, including bedrock outside vanilla layers. An unexpected bedrock block inside an air pocket cancels entry rather than teleporting an entity into it. Worlds too short for the chamber and clearance cannot cast. Bedrock checks use FAWE on its worker, without a Bukkit terrain scan. Once entry or cancellation settles, chunk tickets, protection objects and construction indexes are released. One build is prepared at a time; finished rooms do not occupy live slots.

## Persistence and upgrades

Format 2 journal files contain entry anchors and cooldown metadata, without terrain snapshots. Interrupted/partial entry retains safe player return anchors; successfully entered players have no automatic return. Source coordinates are never announced.

On upgrade, legacy recovery records migrate to metadata-only records. Old terrain restoration is stopped, safe player reconnect anchors and cooldowns are retained, and old snapshots are deleted only after the new metadata is durable. Existing terrain remains as-is. Permanent terrain uses normal Minecraft chunk saves; there is no promise to reverse partial edits or rebuild chunks after a hard crash.

Install the new JAR and restart. Keep `mole-chambers/` with world backups for entry/cooldown recovery. No API, website or database migration is needed. Existing configuration values are preserved; the former `blocks-per-tick` setting is no longer used.

Settings under `items.molers_dream.mole` in `custom_items.yml`:

```yaml
cooldown-seconds: 300
center-y: 0
max-live-chambers: 4
work-budget-ms: 2.0
cast-seconds: 5
tether-range: 50.0
preparation-timeout-seconds: 120
```

## Assets and verification

The resource pack retains the independent 32×32 texture and 14-cuboid model with the Amethyst Pickaxe display transforms. Oraxen imports and the ordinary Netherite Pickaxe vanilla fallback are unchanged. Previews remain in `artifacts/molers-dream/`.

`gradlew.bat verifyMolerDream` explicitly verifies current permanent-room behavior, region rejection, permissive terrain/entity handling, cast timing, effects, cancellation/FAWE flush, partial entry, chunk release, cooldown restart, legacy migration, mob targets, geometry and assets. Bukkit/FAWE/protection boundaries are mocked; the journal uses real asynchronous file I/O. Normal `build` excludes the verification tasks.

The WorldGuard volume query follows its [spatial-query API](https://worldguard.enginehub.org/en/latest/developer/regions/spatial-queries/). Live acceptance should still exercise the installed FAWE/WorldGuard/PvPManager versions and a Minecraft client.
