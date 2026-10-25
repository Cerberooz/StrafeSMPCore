# Production readiness review — 11 October 2026

**Historical review:** the team-state/storage findings below were repaired in the follow-up [Team, battles and solo review](TEAM_BATTLES_SOLO_REVIEW.md) on 13 October 2026. Keep this document as the original reproduction record; use the follow-up for current fixes and limits.

## Assessment

**Release recommendation: fix the outstanding team-state and storage findings before deployment.** The build and regression programs pass, but the subsequent deeper review reproduced defects outside their original coverage. Passing checks do not establish a bug-free plugin or a maximum live server load.

This review covers the current StrafeSMPCore repository, including its existing uncommitted work. It combines the primary review, an independent GPT-6-Luna High production review, a separate GPT-6-Luna High message review, and the requested follow-up GPT-6-Luna Extra High review. The latest follow-up findings below remain outstanding. Earlier audit fixes are listed separately.

## Outstanding findings

### 1. Deleted teams can return in the name lookup during disband — P2

**Evidence:** [TeamService.disband](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L879), [setName](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L984).

An owner/admin can submit disband, then a property edit while the database work is pending. Property setters do not consistently reject `pendingDisbands` or a detached Team. Name updates do not check the UPDATE row count. A successful no-op UPDATE can therefore be followed by a callback that inserts the deleted Team into `byName`.

Reproduced with actual TeamService and controlled successful database futures: after disband followed by rename, `byId(id)` is absent while `find(newName)` returns the deleted Team. This is stale local state; it does not prove that the primary teams table was recreated. Related property commands can also return misleading success after deletion. A trailing profile publication is another risk when the remote API is enabled.

**Recommended fix:** serialize property edits and disband per team using a nonblocking pending-operation guard; reject detached teams; verify row existence/affected rows; recheck registration before publishing cache state. Release guards on every completion/error path.

### 2. Overlapping renames leave stale name aliases — P2

**Evidence:** [TeamService.setName](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L984).

Two rapid renames, Alpha → Bravo and Alpha → Charlie, both capture Alpha as the old name before either callback runs. The callbacks remove Alpha twice and add both new keys. Bravo continues resolving to the team now called Charlie. This can misroute name-based commands and prevent reuse of the stale name.

Reproduced with actual TeamService and controlled database futures.

**Recommended fix:** serialize name edits or use versioned completion, and remove the current index entry when publishing a rename. Include rename/rename and rename/disband regression tests. Existing stale aliases should be removed when rebuilding the index.

### 3. Corrupt database chest contents silently become an empty chest — P2

**Evidence:** [load](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L150), [decodeItems](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L1711), [storage save path](src/main/java/cerberooz/cerberooz/strafeSMPCore/command/TeamCommand.java#L479).

`decodeItems` catches every decoding/deserialization exception and returns an empty 27-slot array. Loading a malformed database row therefore publishes an empty chest without identifying the corruption. Opening and closing that chest can save the empty snapshot over the original row.

The decoder behavior was reproduced with invalid encoded input. The later overwrite follows the normal storage save path; a live chest overwrite was not performed. This requires corrupt/incompatible serialized data, rather than an ordinary valid save. The recovery-file loader already rejects malformed data, so the two load paths behave inconsistently.

**Recommended fix:** reject or quarantine malformed chest data, log the team ID, preserve the original bytes, and prevent normal empty-state saves until recovery is resolved. Validate decoded array type/size as well.

### 4. Concurrent name/prefix edits can publish stale remote profiles — P2

**Evidence:** [setPrefix](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L959), [setName](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L984).

Each setter captures the other property from the cached Team before queued database work completes. A name edit and prefix edit submitted together can produce a later outbox profile containing an old name or prefix, even though the local row eventually contains both new values. The remote profile may remain stale until a later profile synchronization.

Confirmed by tracing captured values and profile enqueue order; no live API mutation was performed.

**Recommended fix:** serialize property mutations and create the profile snapshot from the updated database row in the same transaction. Keep local row and outbox changes atomic.

### 5. Some existing message upgrades never run — P3

**Evidence:** [Messages constructor/reload](src/main/java/cerberooz/cerberooz/strafeSMPCore/message/Messages.java#L95), [unused migration](src/main/java/cerberooz/cerberooz/strafeSMPCore/message/Messages.java#L112).

`migrateDefaultStyles(File)` has no call sites. It contains previous-default text migrations that are not all present in `applyDefaults`. For example, an existing `team.invalid-name` message can continue saying spaces are allowed although TeamFormatting rejects spaces. Fresh configurations have the corrected text.

**Recommended fix:** move the needed exact-old-default migrations into the active migration path, preserving customized strings. Avoid simply enabling a large old file-rewrite routine without reviewing all of its replacements.

### 6. Some command responses report the wrong outcome — P3

- [deleteWarp](src/main/java/cerberooz/cerberooz/strafeSMPCore/team/TeamService.java#L1078) ignores the DELETE count. Deleting a nonexistent warp reports success through the player/admin command. Return a missing-warp result instead.
- [TeamCommand.create](src/main/java/cerberooz/cerberooz/strafeSMPCore/command/TeamCommand.java#L96) and [name](src/main/java/cerberooz/cerberooz/strafeSMPCore/command/TeamCommand.java#L250) map unrecognized failures, including database failures, to invalid-name instructions. Distinguish validation failures from persistence failures so a valid name is not blamed for a storage outage.

## Cleanup and clutter

These are maintenance issues, not demonstrated tick spikes:

- Unused `AccountBridge.sendOnMain` helper.
- Uncalled `mergeMissingDefaults` helpers in VoteModule and CustomItemsModule (only self-recursive references).
- Duplicate ConcurrentHashMap import in RankedSkinProvider.
- Unused `memberCount` locals in TeamService name/prefix setters.
- The inactive Messages migration and its supporting constants need consolidation with active migrations.

Do not remove compatibility configuration entries merely because the current delivery path no longer uses them. Customized message values and legacy recipe data need deliberate migration.

## Fixes completed in the earlier audit pass

| Finding | Change | Behavior/tradeoff |
|---|---|---|
| A recovered solo fighter could enter team preparation before their prior solo result committed | Team assignment checks pending solo results before consuming queue entries/reserving players | That fighter waits for the prior result |
| Battle GUI actions ran inside inventory click handling | Cancel clicks immediately; defer actions to next tick and recheck menu, player connection and state | One tick of UI action latency |
| Unbounded pair planning and wasted planning without arenas | Admission caps; skip pair construction when no arena slot is available | Defaults: 300 solo players / 150 waiting teams; configurable hard maximum 300 each; full admitted-pair planning still runs on main |
| Brewing chunk unload scanned all tracked stands/queues | Chunk index and ordered keyed work sets; clean only the unloading chunk | Additional indexes must stay consistent; 14 regression checks cover them |
| Queue enable/disable saved config synchronously | Bounded dedicated writer; publish queue state after successful save | Toggle completes asynchronously; failures preserve prior queue state |
| Async queue save could race configuration upgrade/reload | Reject reload while the setting save is pending, at command and reload entry points | Short busy response; no blocking wait |
| Queue entry announcements repeated globally for every entrant | Separate solo/team broadcast cooldown, default 60 seconds | Fewer recruitment announcements |
| Repeated result/rating/loss/loot messages | Keep immediate outcomes and detailed result card; remove duplicated default lines and standalone rating notices | Same result information in fewer messages |
| A late result could show obsolete winner leave instructions | Personal instructions require current match association and LOOT state | Late result card remains available |
| Duplicate custom-item/vote claim notices and misleading admin home-delete error | Contextual single notices and correct failure response | Customized message copy retained through exact-default migration |

The independent High reviewers rechecked the relevant fixes. The Extra High reviewer found the additional outstanding issues above.

## Verification evidence

`./gradlew.bat build --offline --console=plain` succeeded. Ordinary `build` now runs the main-method verification programs through `check`:

| Program | Result |
|---|---|
| BattleFlowVerification | 129 assertions passed |
| QueueSettingsVerification | 10 real filesystem assertions passed |
| BrewingTrackingVerification | 14 checks passed |
| MatchRatingVerification | 6,473 cases passed |
| RecipeAllocationVerification | 56,995 checks passed |
| RecipeStoreVerification | 17 checks passed |
| RecipeSchemaVerification | Three rejected retries and successful repair |
| MediaStoreVerification | 53 checks passed |

Battle coverage includes admission/cancellation, solo and team waits together, membership changes, stale account callbacks, bans, disconnect/reconnect, roster selection and bench handling, allied restrictions, friendly practice requests, failed preflight/arena acquisition, queue disable/save failures, inventory clicks/drags, draw voting, death, forfeit and disconnect-grace expiry. Real BattleService transitions run against mocked Bukkit, account, recovery, arena and database boundaries. Several combat scenarios explicitly establish ACTIVE state; they do not simulate a complete client/server match.

Additional diagnostic reproduction:

```powershell
.\gradlew.bat runTeamReviewProbe --init-script artifacts/review/2026-10-11/probe.gradle --no-configuration-cache --offline --console=plain
```

This runs [TeamMutationReviewProbe](artifacts/review/2026-10-11/TeamMutationReviewProbe.java). Its three CONFIRMED outputs demonstrate the outstanding rename alias, post-disband name-index and malformed chest decoder defects. Its successful exit means the defects reproduced; it is deliberately separate from the healthy-behavior regression checks.

The optional 300-entry scale probe was run with mocked services. It confirms capped queue retention and the no-arena path but does not establish a Paper tick budget. Mockito overhead, JVM warmup, competing verification tasks and absent world/client work make those timings unsuitable as production capacity estimates.

## Remaining operational risks and integration limits

- Matchmaking still enumerates/sorts pairs on the main thread when arenas are available. Caps prevent unlimited growth; they do not guarantee that a large sweep meets the server's tick budget. Profile real queue loads before raising limits.
- Bootstrap database connection/loading, configuration reload and some shutdown drains perform synchronous work. The plugin cannot honestly be described as never blocking the server thread. Avoid configuration reload during active load until that lifecycle is redesigned/profiled.
- Completed match results have no durable local journal before their database transaction commits. A failed write or abrupt shutdown can lose a result; logging a match ID is not durable replay. The committed API outbox is a separate durability layer and does not cover the pre-commit gap.
- Dedicated asynchronous writers may not finish if the JVM is terminated immediately. A completed queue-toggle success means its file write completed; an in-flight toggle has no such assurance.
- Broken Elytra state is retained while the feature is disabled. Vanilla broken-item durability can still make that item unusable. Treat the desired disable/reset semantics as a product decision; do not describe it as a newly proven listener bug.
- No live Paper/Leaf server with real clients, FAWE resets, TAB/PvPManager, proxy, DiscordSRV, VotingPlugin, Oraxen or production MySQL/API traffic was exercised here. Those integrations need staging tests, including plugin reload/disable, disconnect during every preparation phase, storage failure/restart and queue/chunk load profiling.

## Review coverage

Source walkthroughs covered bootstrap/configuration, teams/alliances/storage, duels/team battles, arenas/FAWE/recovery, tab integration, account bridge/cache/API, points/outbox, recipes/brewing, banned items, custom items/Elytra/death effects, chat/death messages, voting, media/Discord, placeholders and command/message handling. Depth varied by component; executable coverage is limited to the programs and diagnostic scenarios listed above. External web/API repositories and deployed server state are outside this repository review.

Suggested repair order: malformed storage protection; serialized team mutations/disband and name indexes; current-row profile publication; response/migration fixes; dead-code cleanup. Add regression tests for each outstanding scenario before declaring a release candidate.
