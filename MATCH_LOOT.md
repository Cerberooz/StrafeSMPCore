# Match death loot

```yaml
battles:
  teleport-match-loot: true
  loot-duration-seconds: -1
```

`-1` or `0` starts player returns immediately when the result is decided. A positive duration keeps the existing loot phase; remaining eligible items transfer when that time expires. Existing configured durations are preserved. Settings are captured at match assignment.

Only uncollected player death drops created during active combat inside the arena transfer. Manually dropped items, mob/block drops and experience do not transfer. Picked-up loot stays in the collecting player's inventory. If subsequently dropped, it becomes an ordinary manual drop and stays behind. Draws and cancelled matches have no loot award.

Solo loot goes to the winner's original pre-match location, including its world. For teams, the recipient is the highest-role fighter in the winning roster: owner, manager, member. Equal roles use original roster order. This selection includes dead or disconnected fighters and uses roles/locations captured before entry. Early returns and `/match leave` do not change the target.

Death drops are kept from timed despawning until settlement; normal destruction by fire/lava remains effective. Same-match death drops can merge; merges with unrelated drops are rejected. The service moves existing entities, preserving the remaining quantity and item data, and gives successful deliveries a normal lifetime. There is no transfer notification or coordinate output.

## Performance and failures

- One shared queue processes at most 32 entities per tick, stopping after approximately 2 ms of processing. An individual Bukkit operation or external listener can exceed that budget.
- Destination/source chunks load asynchronously. Chunk tickets are shared by transfers and do not remove tickets owned by the arena system.
- Tracking is event-driven. There is no recurring scan of all world items or all arena chunks.
- Serialization and metadata writes run on a bounded worker. Runtime paths never wait for storage. Clean shutdown waits up to five seconds for pending writes, with a count-only warning if it cannot finish.
- Normal player recovery proceeds independently. The arena remains reserved until item attempts finish and online player recovery is complete.
- Missing worlds, failed chunk loads (10-second timeout), and rejected item teleports do not indefinitely reserve the cell: failed items are left for reset and can be lost, as configured by this implementation's agreed failure policy.
- Runtime journal writes also have a ten-second deadline. Startup metadata loading has a thirty-second deadline and fails closed. A stale chunk result is rejected before adding a ticket, avoiding an implicit synchronous reload.
- `match-loot/<match UUID>.json` stores pending transfer IDs and private destination metadata. It stores no duplicated loot stacks. It is operational recovery data; keep this directory alongside arena and battle recovery files.
- Clean restarts resume decided transfers before the corresponding arena can reset. Pending loot time is retained. Interrupted active matches without a decided winner are cleaned up without awarding loot.
- Abrupt crashes are not transactionally loss-free. World entity saves and the loot journal are separate; do not claim exactly-once crash recovery. Replay never recreates stacks from a journal.
- Invalid journal metadata blocks arena startup and logs a sanitized failure category rather than erasing potentially recoverable loot.

## Verification

`verifyBattleFlows` covers immediate/timed endings, configuration snapshots, role selection, retained return anchors and duplicate settlement. `verifyMatchLoot` covers tracking, merge boundaries, partial pickups, actual cross-world API decisions, real metadata persistence, clean restart replay, batching, load/teleport failures and stale callbacks.

These use mocked Paper entities/chunks. Before production rollout, exercise a solo and team win on the actual Paper/Leaf backend with BlissUltimate and other death/drop plugins present, including a normal restart during looting. Profile large simultaneous deliveries with Spark to measure external event-handler costs.

Deploy by stopping the server, replacing the plugin JAR, and starting again. Do not delete any configuration, arena templates, recipes or recovery directories.
