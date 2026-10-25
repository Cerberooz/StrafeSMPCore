# Voting streak recovery and reward operations

## Vote event journal

`modules.vote.journal` in `config.yml` bounds the local write-ahead journal. The defaults allow 100,000 pending votes, 16 MiB of pending records, a 32 MiB append log, a 64 MiB free-space reserve on the journal filesystem, and an 80% warning threshold. The append log is compacted after enough acknowledgments accumulate. Compaction briefly needs room for a second copy of the pending records. `max-file-bytes` must be at least `max-pending-bytes + 40` so the final accepted vote can always receive its 39-byte acknowledgment record. The journal executor also has a bounded 256-task queue.

At 80% capacity the plugin warns in the server log, throttled to once per minute. If a vote cannot be durably journaled because of a count, byte, file, executor, or filesystem limit, the streak tracker does not write that event to its database. VotingPlugin may already have granted its own vote reward; that does not mean StrafeSMPCore counted the vote. The plugin logs a severe recovery notice and notifies online `strafesmpcore.admin` players, throttled to once per minute.

The first admission failure writes a durable `GAP` state to `plugins/StrafeSMPCore/Vote/pending-events.queue.state`. While that state remains, already journaled votes continue to replay, but later votes are refused by the streak tracker even if space becomes available. This prevents a later streak from silently continuing across votes that were not saved. The fixed-size state file is created before admitting votes so the gap marker can be written without allocating a new file block under disk pressure. If the marker write itself fails, in-process admission still stays closed and a severe log entry is emitted.

### Reconciliation procedure

1. Preserve `pending-events.queue`, `pending-events.queue.state`, the primary database, and VotingPlugin's vote history. Do not truncate the queue or edit streak progress while the server is running.
2. Restore database availability or free disk space. Increase the journal limits in `config.yml` if needed, then restart; these settings are read at startup. Existing journal entries continue to replay while the durable `GAP` state is present.
3. Let the saved queue drain. Check the local database's `vote_streak_events` IDs against VotingPlugin's authoritative vote history, starting at the timestamp in the `GAP` state. Include every accepted vote missing from the local event ledger. Use the original vote UUID when available. If VotingPlugin did not supply one, derive the same fallback ID used by this plugin from the exact player UUID, service, and vote-time string: `UUID.nameUUIDFromBytes((playerUuid + ":" + service + ":" + voteTime).getBytes(UTF_8))`. The stored streak date is the server's `LocalDate.now(streakZone)` when the post-vote event was received; use that date and the timezone configuration that was active then.
4. With the server stopped and the queue drained, back up the queue again and append each missing event in chronological order using one line per event: `V<TAB><vote-uuid><TAB><player-uuid><TAB><yyyy-mm-dd>`. Restart the plugin. It will replay these rows through the normal UUID-idempotent transaction. Verify all imported IDs in `vote_streak_events` and verify the affected streak rows before proceeding.
5. Stop the server, preserve the completed queue and state file in the incident backup, then remove only `pending-events.queue.state`. The next startup recreates a clear state and accepts new streak events. If you intentionally choose to leave missing votes uncounted, record that decision and the VotingPlugin source data before clearing the state.

For malformed UTF-8, an oversized legacy journal, or malformed lines, the plugin preserves the original queue and disables compaction. Increase limits or repair from a backup only while the server is stopped. Malformed rows automatically latch `GAP`; valid rows in the same file are still replayed. Never remove a malformed line without first reconciling its vote UUID against VotingPlugin.

## Reward command quarantine

Vote stage claims and all their commands commit in one database transaction. Commands are delivered in claim order per player. A database failure before a command is dispatched leaves it pending for a later join or module reload. After a command is attempted, the outcome is considered uncertain unless dispatch returns success and its database acknowledgment commits. A false dispatch result or exception is quarantined immediately. A process crash or lost database acknowledgment leaves a running lease; after its two-minute lease expires, the next recovery check quarantines that command instead of retrying it. An acknowledgment database failure schedules that check after two minutes while the plugin remains enabled. The oldest quarantined command blocks only that player's later commands; other players continue.

An uncertain console command may already have changed money, items, or permissions. Review the command's effect in the target plugin before choosing a resolution. Claiming the reward already consumed the stage; resolving its delivery does not unclaim the stage.

There is no in-game retry command. Before manual resolution, stop every StrafeSMPCore server instance that shares the primary database and confirm its JVM has exited. This prevents an already leased Bukkit task from dispatching the command after the database row is changed; lease fencing only protects database acknowledgments. Then use a transaction in the primary SQLite or MySQL database. The schema is created automatically as `vote_streak_reward_resolutions`; each audit row records a unique resolution UUID, claim and command index, player UUID, decision, operator, reason, exact command text, and resolution time. Use a named operator identity and a reason that references the incident or review. The `operator` value is supplied by the database operator and is procedural attribution, not authenticated by the plugin; use individual database accounts or a controlled operator script if authenticated attribution is required.

First inspect the exact queue head and command:

```sql
SELECT claim_id, command_index, player_uuid, player_name, command_text, status, attempts, lease_until, lease_token, last_error
FROM vote_streak_rewards
WHERE player_uuid = '<player-uuid>'
ORDER BY claim_sequence, created_at, claim_id, command_index;
```

Choose one of these decisions only after reviewing the side effect:

- `acknowledge`: delete the quarantined queue row after confirming the command took effect or deciding to skip it. This unblocks the player's next command.
- `retry`: return the quarantined row to `pending`. The plugin will retry on that player's next join or after a module reload. This can duplicate a side effect if the original command partly or fully ran.

For MySQL, use `START TRANSACTION` and lock the target row with `SELECT ... FOR UPDATE`; for SQLite, use `BEGIN IMMEDIATE`. In the transaction, verify the row is still `quarantined`, insert the audit row with `INSERT ... SELECT` from the exact queue row, then either delete it (`acknowledge`) or set it to `pending`, clear `lease_until`/`lease_token`/`last_error` (`retry`). The resolution insert and queue mutation must be in the same transaction. Require exactly one inserted audit row and exactly one deleted/updated queue row; otherwise roll back. Example shape (replace every placeholder with reviewed values):

```sql
INSERT INTO vote_streak_reward_resolutions
  (resolution_id, claim_id, command_index, player_uuid, decision, operator, reason, command_text, resolved_at)
SELECT '<resolution-uuid>', claim_id, command_index, player_uuid, '<acknowledge-or-retry>',
       '<operator-name>', '<review-reason>', command_text, <utc-epoch-milliseconds>
FROM vote_streak_rewards
WHERE claim_id = '<claim-uuid>' AND command_index = <index> AND status = 'quarantined';
```

Then, for `acknowledge`:

```sql
DELETE FROM vote_streak_rewards
WHERE claim_id = '<claim-uuid>' AND command_index = <index> AND status = 'quarantined';
```

Or, for `retry`:

```sql
UPDATE vote_streak_rewards
SET status = 'pending', lease_until = 0, lease_token = NULL, last_error = NULL
WHERE claim_id = '<claim-uuid>' AND command_index = <index> AND status = 'quarantined';
```

Commit only if both statements affected exactly one row. Otherwise roll back. Retain the transaction output with the incident record. Do not change `claim_id`, `command_index`, `claim_sequence`, or `command_text`; they are the immutable identity and ordering of the reward command.
