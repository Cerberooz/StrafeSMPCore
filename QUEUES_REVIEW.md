# Waiting queue behaviour and review

For the broader current review of assignment, combat, spectators, results and recovery, see [BATTLE_LIFECYCLE_REVIEW.md](BATTLE_LIFECYCLE_REVIEW.md).

Reviewed 11 October 2026. Requested reviewers: two separate GPT-6-Luna agents, both using extra high reasoning. This is a code walkthrough and scenario review; it is not a live Minecraft integration test.

## Rules

- Players may wait in their selected team queue and solo queue simultaneously.
- The first successful assignment wins. Team matching runs before solo matching in the same once-per-second sweep, so the team wins a simultaneous eligible conflict.
- A winning solo assignment cancels team queues containing either fighter. A winning team assignment cancels the selected fighters' solo entries. Other players' solo entries remain.
- Queued membership edits are allowed. Kick/leave cancel only affected team queues after a successful database commit, preserving the departing player's solo entry and waiting time; a failed edit preserves existing waiting entries.
- Preparation, final roster selection, combat, spectating and recovery retain the relevant entry protections. Waiting queue cancellation does not settle a match or deduct points.

## Scenarios and expected results

| # | Scenario | Expected result |
|---|---|---|
| 1 | A queues solo, then the leader selects A for ranked team queue | Both entries remain while waiting. |
| 2 | A is selected in team queue, then queues solo | Both entries remain while waiting. |
| 3 | A finds a solo match first | A joins solo; any team queue containing A ends and its members receive cancellation messages. |
| 4 | A's team finds a match first | Selected fighters join team preparation; their solo entries are cancelled with messages. |
| 5 | Both matchmakers have an eligible match in the same sweep | Team matching runs first; no player is assigned twice. |
| 6 | Owner/B/C team queue while unselected E also queues solo | E's solo queue/match continues independently. |
| 7 | A's solo win cancels Owner/A/C's team queue; C also waits solo | C's solo queue survives. Cancelling the team wait does not cancel every member's solo wait. |
| 8 | Unequal team sizes require choosing a smaller final roster | Candidates are temporarily reserved from solo assignment during selection; only picked fighters lose their solo entries. Final bench entries continue. |
| 9 | A is already in solo preparation/combat/recovery when leader opens team roster | A is unavailable for team entry; other members remain selectable. |
| 10 | A starts solo after leader opens a team draft, before confirmation | Team confirmation rechecks availability and cannot assign A again. |
| 11 | Owner kicks A while A waits in both queues | Kick succeeds; selected team queue ends with cancellation messages, then kick notifications are sent. A's solo entry and waiting time stay intact. |
| 12 | Owner kicks unselected D while Owner/B/C team queue | Team wait remains. D's own solo wait, if any, also remains. |
| 13 | Kick database transaction fails | Kick fails; existing queues remain. Pending membership flags prevent matching during the transaction. |
| 14 | Kick targets an assigned match participant or reserved final-selection candidate | Membership edit is blocked until that player's assignment/protection ends. |
| 15 | A leaves while waiting | Any team queue containing A ends after the successful membership commit. A's solo entry and waiting time remain. |
| 16 | A creates a team, accepts an invitation or uses `/teama join` while waiting solo | Membership action succeeds; A's old waiting entry is cancelled after success. |
| 17 | Promote/demote a queued member, including the last online manager | Role update proceeds without clearing the queues. A manager is required only if a proposed match needs a final roster choice; that proposed assignment waits without consuming the queue. |
| 18 | A disconnects while waiting in both queues | Both affected entries are removed immediately; remaining team members receive cancellation notice. |
| 19 | Unselected D disconnects, even if D is the last online manager | Selected team queue remains. A manager is required only for a final roster choice. |
| 20 | A manually cancels solo while dual queued | Only solo entry ends; team wait remains. |
| 21 | Leader manually cancels team queue | Team entry ends; independent solo waits remain. |
| 22 | Queues are disabled during account checks or waiting | Waiting entries and ranked drafts are invalidated; late callbacks cannot recreate them. Existing matches continue. |
| 23 | Solo account eligibility fails or refresh throws | No queue entry; pending request token is cleared. |
| 24 | A cancels/disconnects/joins a team before a solo account callback returns | Request token is invalidated; callback cannot requeue A. Kick/leave instead preserve the pending solo request; it may enter the waiting queue during the update, with matching paused until commit. |
| 25 | Leader edits the draft or final selection during an account check | Captured selection is rejected if it differs from the current selection. |
| 26 | Leader cancels/replaces a draft while its confirmation is pending | Draft identity check rejects the old callback, including practice drafts. |
| 27 | Match preflight fails or no arena capacity is available | No assignment or point change. Ranked entries are not removed before successful team reservation/preflight. |
| 28 | Alliance changes while waiting | Waiting entries remain; updated same-team/alliance restrictions are checked before assignment. |
| 29 | Team disbands while queued | On success, team wait and former members' solo waits end; failed disband preserves waits. Assigned matches block disband. |
| 30 | A is authoritatively banned while a solo request is pending | Pending token is invalidated and competitive eligibility prevents entry. |
| 31 | An assigned match later fails arena preparation | Normal match cancellation/recovery runs. Conflicting queues already cancelled by that assignment are not automatically re-entered. |
| 32 | A's solo account check finishes during the team's final roster selection | The prior request becomes a waiting solo entry and stays paused. It is cancelled if A is selected and continues if A is benched. |

## Code evidence

The relevant implementation is in `BattleService.java`: `queueSolo`, `tickSoloQueue`, `tickQueue`, `startSoloMatch`, `startMatch`, `activateRoster`, `canStartTeamMatch`, `cancelWaitingQueues`, `canChangeMembership`, `onTeamMemberLeft`, `onQuit`, and the roster/account completion guards.

`TeamService.onMainCompletion` completes create/join/kick/leave/disband futures on the server thread after cache updates and pending-flag cleanup. Command completion hooks then cancel the affected entries on that same thread. This avoids a scheduler gap between membership becoming available and its cancellation hook.

## Review repairs

- Cleared pending solo request tokens on failed eligibility checks, preventing misleading cancellation notices.
- Invalidated late queue callbacks on cancellation, team joins/creation/disband, disconnect, maintenance and authoritative bans. Kick/leave preserve pending solo requests.
- Preserved waiting queues during alliance changes; eligibility is re-evaluated before matching.
- Made membership cache updates and command cancellation hooks run in the same server-thread completion.
- Rechecked draft identity, captured roster selection and availability after asynchronous work.
- Kept ranked entries until team match preflight and both reservations succeed.
- Removed the last-online-manager requirement from waiting queues; a manager is needed only before assigning an unequal-size match requiring roster selection.
- Preserved an in-flight solo request completing during team roster selection so a subsequently benched candidate keeps that wait.

## Build and limits

`gradlew.bat shadowJar -x test` succeeds. No tests were added or run, and no live Minecraft server session was exercised.

The existing matchmakers build and sort eligible player/team pairs on the server thread once per second. Their worst-case work and temporary storage grow quadratically with queue size; large-scale performance has not been measured in this change.

## Independent reviewer conclusions

Reviewer 1 (`luna6_queue_scenarios`, GPT-6-Luna, extra high) developed the scenario matrix and inspected the implementation. Its actionable observations about failed account-request cleanup, alliance over-cancellation, missing maintenance feedback and losing the last online manager were addressed. The existing quadratic matching cost is documented above.

Reviewer 2 (`luna6_queue_verification`, GPT-6-Luna, extra high) independently walked the matrix against the source. It found the pending-account-request/final-bench timing issue. After the repair, it re-read the relevant current paths and confirmed both the bench-request and last-online-manager fixes, reporting no remaining actionable correctness issue in that focused verification.

The reviewers confirmed two intentional scope boundaries: queue maintenance leaves practice requests available, and a failure after successful match assignment does not automatically restore cancelled waiting queues. These are recorded in the expected results above. The review establishes source-level coverage of the scenarios, not proof of live server behaviour.

Follow-up requested after those reviews: kick/leave now preserve solo entries, waiting time and pending solo admission. The scenario table above reflects this updated policy; the two prior agent reviews assessed the earlier cancellation policy. The follow-up was inspected and built without running live tests.
