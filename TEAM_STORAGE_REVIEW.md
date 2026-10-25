# Team ender chest review

## Save notifications

Successful saves are silent, including when the last viewer closes the chest.
Failed saves still log an error and notify the last closing viewer if online.
Existing messages.yml files need no changes: the old echest-saved key is no longer used.

## Live sharing

- TeamService caches one 27-slot Bukkit Inventory per team. All viewers open that same inventory.
- Bukkit handles item visibility between viewers; sharing uses no polling, repeated database reads, or per-viewer inventory copies.
- SQL saves run on the database worker, outside the server thread. Inventory snapshots and item serialization run on the server thread.
- Closed inventories can be evicted after outstanding saves finish, so the live inventory cache does not grow with every team that ever opens a chest.

## Save scheduling

- Item events still request a snapshot on the next tick. There is no longer debounce period that increases the ordinary unsaved window.
- Ordinary clicks confined to the player's own inventory and NOTHING actions do not request a snapshot. Shift transfers, collection to cursor, top-inventory changes, and unknown actions still do. Drags touching the chest also request a snapshot.
- Unchanged snapshots skip cloning, serialization, and SQL. Closing an unchanged chest does not cause a database write.
- Each team has at most one normal database save outstanding and one replaceable latest snapshot in memory. More changes update that latest snapshot; they do not add more database jobs or serialize intermediate snapshots.
- After the outstanding write succeeds, another write starts only if the latest snapshot differs. Only committed snapshots update the team's persisted cache.
- A close requests the final snapshot. Cache eviction also captures live contents first, covering callbacks that run before a deferred item/close event. Deferred close tasks from an old inventory cannot overwrite a replacement inventory.
- Event save tasks capture the current cached inventory, so closing/reopening while a task is pending cannot cause new changes to be skipped.
- SQL uses a transaction with explicit rollback. A zero-row UPDATE checks for an existing storage row before inserting, so an unchanged MySQL update is safe to retry.

## Failures and shutdown

- Failed writes retain the latest snapshot and cached inventory. Automatic retry delays are 1, 2, 4, 8, 16, then 30 seconds, capped at 30 seconds. New item changes during backoff replace the pending snapshot without hammering the database.
- A failed commit is treated as ambiguous: the current latest snapshot is rewritten even if it equals an older successfully saved value.
- Last-viewer close failure still sends the existing error message. Successful saves remain silent, including successful retries.
- Disband removes retry state and closes viewers. Storage writes check that the team still exists and do not recreate deleted teams.
- Normal plugin shutdown captures all dirty chests, including changes whose scheduled event task has not run. It first writes forced local recovery files under `plugins/StrafeSMPCore/team-storage-recovery/`, then queues final database writes after any older writes.
- Shutdown waits up to 10 seconds for final writes without depending on server ticks. Successfully committed recovery files are removed. Failed or unfinished writes retain their files for replay before teams load on the next startup.
- Recovery validates saved item arrays, replays snapshots idempotently, and deletes files only after SQL succeeds. Invalid recovery files or recovery failures stop initialization instead of opening an empty or stale chest.
- Temporary files are forced to disk before rename; atomic rename is used where supported. Recovery files are shutdown checkpoints, not a journal of every runtime item move.

## Reviewed scenarios

| Scenario | Expected behavior from code review |
| --- | --- |
| Repeated ordinary clicks in own inventory | No chest save requested. |
| Shift transfer or double-click collection | Changed chest snapshot is captured next tick. |
| Multiple viewers change the chest in the same tick | One snapshot request for their shared inventory. |
| Slow database while players keep editing | One outstanding write; latest changes replace the pending snapshot. |
| Contents change and then return to the committed value | No write needed unless a different snapshot is outstanding or a prior write failed. |
| Database failure, then last viewer closes | Dirty chest stays cached and retries automatically. |
| Reopen during failure/backoff | Same live contents remain available; retries use the latest snapshot. |
| Older write completes after newer edits | Older committed cache is recorded, then latest snapshot is saved; live inventory is never overwritten. |
| Close/reopen before deferred event processing | Current inventory is captured; stale close tasks are ignored. |
| Shutdown before deferred event processing | Live cached contents are captured directly for final persistence. |
| Shutdown during a database outage | Recovery files retain prepared final snapshots for next startup. |
| Team deleted before a queued storage write | No team or chest row is recreated. |

## Remaining costs and limits

Inventory comparisons, cloning changed snapshots, and serialization for actual writes remain on the server thread because Bukkit inventory/item access must stay there. Live sharing needs no polling. All SQL still shares the database worker with other modules, so many teams or a slow database can cause delays; rejected saves now retain their data and retry.

This does not make chest transfers and player inventory persistence one atomic transaction. A process kill or power loss before a write commits can still lose uncommitted changes or cause inventory inconsistencies. Protecting every transfer across crashes would require a broader transaction design covering player inventories too.

## Review limits

This is a source review with a successful JAR build, not live server profiling or a multiplayer test. No measured TPS, latency, or throughput claims are made. No automated tests were added or run.
