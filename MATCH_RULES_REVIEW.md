> Update, 2026-10-24: Automatic PvPManager tagging was removed at the user's request. This report records the earlier reviewed version. The current version uses `battles.blacklist`, `command-whitelist` and `command-blacklist`, with whitelist and automatic match-command precedence. The tag review and test counts below do not describe the current revision. The current revision compiled successfully and the JAR was rebuilt; tests were not rerun for this command-rule update. See ARENAS.md for current behaviour.
# Match rules and arena maintenance review — 2026-10-24

## Requested behaviour

- No passive damage inside the final border. Outside-border damage and the minimum final radius remain.
- Living active Solo/Team contestants stay combat tagged through PvPManager, including exempt admins. Spectators, preparation and post-match loot are excluded from renewal.
- `battles.disabled-blocks: [ENDER_CHEST]` prevents placement and use, including vanilla ender chest inventory opens. Breaking is allowed. Outside-match gameplay and admin arena editing are unaffected.

## Findings resolved

- Removed inside-zone damage state/maps, its damage setting reader, and the event override that allowed mandatory damage inside the minimum border. Old damage-per-second config values have no effect. Known old default announcement text is upgraded in memory.
- PvPManager exempts admins with `pvpmanager.exempt.combattag`; the tag call temporarily overrides only that node and removes the attachment in finally. The failure path is verified too.
- Cleanup runs at finish, abort, release and shutdown independently of whether a safe return destination exists. Death/return paths clear tags as well. Quit LOWEST clears tags before PvPManager's normal logout punishment, preserving Strafe's disconnect grace. Successful reconnection resumes tags.
- Public tag calls can fire synchronous plugin events. Eligibility is checked again after a tag call, and match activation rechecks its state before announcing the start. Eliminated, disconnected, returning and detached players cannot be renewed.
- Reflection resolution supports inherited tag signatures, publishes manager/getter caches together, and separates tag failure from cleanup failure so a tag incompatibility cannot disable working untag logic.

## Independent review

Luna 6 extra high reviewed the changes and the existing arena UI, edit/recapture states, FAWE backend and inspection path. After fixes and a second review, no remaining actionable defect or stale-state issue was identified in these targeted paths. This is a code review result, not a guarantee that every plugin combination is bug-free.

| Area | Relative risk | Reason |
| --- | --- | --- |
| Disabled blocks | Low | Cached material set, bounded event checks, no extra timers or world scans. |
| Outside-only damage change | Low to medium | Removes state and damage paths, retains existing outside exposure logic. Other protection plugins still participate in damage events. |
| Combat tags | Medium | Depends on the installed PvPManager API and synchronous event/permission providers. No new per-player tasks or player-object caches. |
| Arena edit/recapture | Medium | Versioned templates and persistent editing prevent unsafe reuse, but FAWE I/O and restart recovery remain integration-sensitive. |

## Verification

Successful command:

```powershell
.\gradlew.bat verifyBattleFlows verifyArenaMaintenance verifyMatchLoot verifyTeamService shadowJar --console=plain
```

- Battle flows: 269 assertions, including final-border inside safety, outside damage after shrink completion, Solo/Team block restrictions, allowed breaking, empty-list reload, tag eligibility, finish/abort/release/shutdown cleanup, event reentrancy, inherited reflective tag API and permission removal on API failure.
- Arena maintenance: 38 checks covering capture validation, failure, original-template retention, restart during edit/capture and allocation exclusion.
- Match loot: 310 assertions in the final run.
- Team service: 7 scenarios.
- JAR build succeeded.

Bukkit/FAWE integration boundaries are mocked in these checks; the loot/arena tests exercise real journal/file operations. No live Paper + PvPManager + FAWE server run was available. An enabled compatible PvPManager is required for tags; a third-party veto of PlayerTagEvent can still prevent a tag. Custom plugin storage windows need a matching vanilla inventory type/block holder to be covered by disabled-block inventory checks. Arena edits should stay inside the chosen cell, with FAWE edits completed before recapture.

API reference reviewed: [PvPManager CombatPlayer](https://github.com/ChanceSD/PvPManager/blob/master/pvpmanager/src/main/java/me/chancesd/pvpmanager/player/CombatPlayer.java), [logout listener](https://github.com/ChanceSD/PvPManager/blob/master/pvpmanager/src/main/java/me/chancesd/pvpmanager/listener/PlayerListener.java).

## Deployment

Replace the JAR and fully restart. ConfigDefaults adds the missing disabled-blocks setting while preserving existing values/lists. Keep the current config folder, arena registry, world and templates. Legacy sudden-death.damage-per-second may remain in an existing config but is ignored. No API/web/database deployment is required.

