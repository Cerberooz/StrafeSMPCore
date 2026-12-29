# Match death loot

When a participant dies inside an active solo duel or team battle arena, the plugin puts the death event's drops into 27-slot barrels at the death location. It excludes individually retained items. Cancelled deaths, keep-inventory deaths and empty drops create no barrels.

Fighters can open marked loot barrels during combat even when `battles.disabled-blocks` includes `BARREL`. **Arena reset removes the barrels and any uncollected loot.** The plugin no longer teleports items to winners. It ignores the old `battles.teleport-match-loot` setting and `match-loot/` journal.

## Collection window

The bundled `config.yml` gives winners five minutes to collect loot.

```yaml
battles:
  loot-duration-seconds: 300
```

Each match captures the duration at assignment. Zero or a negative value skips the post-match window. Draws also skip it.

During this window, surviving winners can use `/team echest` for shared storage or `/match leave` to return early. During combat, `/match leave` opens the forfeit prompt. The disabled-block list lifts during looting, but command restrictions still apply.

## Overflow and failures

Overflow stacks vertically, up to 64 barrels. The plugin searches up to 64 blocks upward to avoid containers, block entities and unbreakable blocks. If the column cannot fit or the chunk is unloaded, items drop normally.

The plugin verifies each live barrel inventory before removing its items from the event. If a write fails, verified barrels remain and the remaining items drop normally. Checks after 1, 5 and 20 ticks log changed barrels or additional drops without recreating loot.

## Verification

Run `gradlew.bat verifyDeathBarrels verifyBattleFlows` for mocked tests covering overflow, retained items, placement failures, diagnostics and match timing.
