# Queue and duel lifecycle review

Reviewed 11 October 2026 by the primary agent and an independent GPT-6-Luna agent using extra high reasoning. This covers ranked solo duels, ranked team battles, practice requests, roster selection, arena preparation/countdown, combat, spectating, loot, recovery and cleanup.

This is a source review with focused rating verification. The multiplayer scenarios below have **not** been executed on a live Paper server. An expected result is a checked code path, not an integration-test pass.

## Rules that prevent stale assignments

- Waiting in both a solo queue and a selected team queue is allowed. The first successful assignment owns the player; conflicting waiting entries are cancelled. Team matching runs first in the same sweep.
- Assigned fighters and reserved roster candidates cannot change membership. An involved team's disband/alliance changes are blocked. Unselected members can still play solo independently.
- Promotions remain allowed. Any current manager can reopen outstanding final roster selection with `/team battle`; the original selection deadline remains in effect.
- Delayed callbacks must still own the same request, player connection, roster/menu, match or recovery snapshot. An old match cannot clear a newer assignment or change its border, glow or combat tags.
- Return state is saved before arena entry. A cancelled return or failed recovery write retains a real recovery lock and retries; the arena cannot be reused while an online player still needs its recovery.
- Result submission begins before finished fighters are released. Repeat lookup, rating, local history/stat changes and the API outbox commit in one database transaction. A match UUID prevents duplicate local settlement; the API uses its own durable idempotency record.

## Scenario matrix

All rows are source-reviewed. Rows involving rating arithmetic also have automated checks described below.

| # | Scenario | Expected result |
|---|---|---|
| 1 | A waits solo and in a team roster | Both waits remain. |
| 2 | Solo finds a match first | Both fighters are assigned once; their conflicting selected team queues cancel with messages. |
| 3 | Team finds a match first | Selected fighters' solo waits cancel; unrelated solo waits remain. |
| 4 | Both matchmakers can select A in one sweep | Team assignment runs first; solo cannot assign A again. |
| 5 | Unselected teammate queues or plays solo | Allowed independently of the team's match. |
| 6 | Leader selects a player already assigned to solo | That player is unavailable; confirmation cannot double-assign them. |
| 7 | Player starts another match after a draft opens | Confirmation rechecks availability and rejects the stale selection. |
| 8 | Unequal team sizes need final selection | Candidates are reserved during selection; only final fighters lose their solo waits. |
| 9 | Pending solo admission completes during final selection | It waits; selected fighter loses it, benched candidate keeps it. |
| 10 | Kick/leave targets a selected waiting player | Successful edit cancels the affected team wait; solo wait and waiting time survive. |
| 11 | Kick/leave targets an unselected waiting teammate | Selected team wait remains; departing player's solo wait remains. |
| 12 | Membership database operation fails | Existing waits remain; temporary pending flags clear on completion. |
| 13 | Kick/leave targets an assigned fighter or reserved candidate | Rejected until their protection ends. |
| 14 | Player creates/joins a team while waiting solo | Successful membership change cancels their old wait. |
| 15 | Player creates/joins a team after solo assignment | Rejected; the match's team snapshot cannot change. |
| 16 | Team disbands while only waiting | Successful disband cancels its waits and related practice requests/drafts. |
| 17 | Team disbands after a team match is assigned | Rejected through preparation, combat, loot and recovery. |
| 18 | Team with an assigned solo fighter disbands | Rejected while that participant is protected. |
| 19 | Teams become allies while waiting | Matching pauses during the mutation and rechecks the committed alliance before assignment. |
| 20 | Teams become allies after a match is assigned | Rejected for an involved team; combat relationships stay stable. |
| 21 | Promotion/demotion while waiting | Allowed without clearing queues. |
| 22 | Current roster manager is demoted/disconnects/closes menu | If preparation remains assigned, a current manager can resume with `/team battle`; an assigned fighter disconnect instead follows row 43. Timeout still cancels if nobody confirms. |
| 23 | Demoted manager's pending confirmation returns | Current permission check rejects it. |
| 24 | Roster changes while account refresh is pending | Exact captured selection is compared again; stale confirmation cannot commit. |
| 25 | Draft closes/replaces while confirmation is pending | Request/menu identity rejects the old callback; abandoned draft is removed. |
| 26 | Player disconnects while waiting | Solo wait and affected selected team wait cancel immediately. |
| 27 | Unselected teammate disconnects | Selected team wait remains. An online manager is only needed for a final roster choice. |
| 28 | Manual solo/team cancellation | Only that chosen wait ends. |
| 29 | Queue maintenance begins during pending admission | Revision/token guards prevent late callbacks from recreating waits. Existing matches continue. |
| 30 | Account lookup throws, fails or never completes | Admission/preparation fails within the bounded check; pending checks clear. |
| 31 | Player disconnects and reconnects before account callback | Exact Player instance check rejects the old connection's callback. |
| 32 | Account unlink/ban occurs before assignment or combat | Eligibility is checked again; confirmed restrictions prevent entry or end the affected assignment. |
| 33 | Account API is unreachable during an existing match | No unconfirmed ban is invented; later polling retries. |
| 34 | Practice source/target disbands | Requests in both directions and drafts targeting the removed team are removed. |
| 35 | Practice source membership edit is pending, then fails | Roster-based expiry waits for commit, preserving the request on failure unless its own timer expires. |
| 36 | Practice acceptance races a pending membership/alliance/disband | Final start guard rejects it; request is consumed only after successful reservations. |
| 37 | Practice source roster disconnects/becomes unavailable | Request expires through the normal cancellation path. |
| 38 | Two managers accept the same request | Server-thread consumption and match reservations prevent a second assignment. |
| 39 | Arena capacity is exhausted before assignment | Waits remain until capacity/preflight permits assignment. |
| 40 | Arena acquisition or chunk preload stalls/fails | Preparation times out/aborts; late lease is cancelled/released and no second match starts. |
| 41 | Recovery snapshot cannot be saved before entry | Abort without moving players into an unrecoverable arena state. |
| 42 | Participant state/team changes before arena entry | Revalidate all fighters and team snapshots before applying entry mutations; abort on mismatch. |
| 43 | Disconnect during preparation/countdown | Cancel preparation; return entered players and release reservations after recovery. |
| 44 | Forced death during preparation/countdown | Abort immediately; combat cannot activate with that dead participant. |
| 45 | Countdown finishes with invalid mode/location/assignment | Combat activation rechecks all fighters and aborts. |
| 46 | Disconnect during active combat | Grace timer applies; reconnect inside grace resumes, expiry eliminates once. |
| 47 | Duplicate death/forfeit/victory callbacks | Eliminated/status/finished guards prevent a second finish or rating settlement. |
| 48 | Draw request expires or match ends | Draw state is invalidated; ballot-specific buttons cannot vote in a later request. Team eliminations preserve the original electorate; normal victory takes priority when a side is fully eliminated. |
| 49 | Spectator entry save fails/target ends before completion | No spectator entry; unused snapshot cleanup preserves recovery safety. |
| 50 | Spectator disconnects/leaves or privacy changes | Return/cleanup uses the specific session; late callbacks cannot clear a newer session. |
| 51 | Participant return teleport is cancelled or destination chunk fails | Retain recovery and retry; keep arena reserved while an online occupant needs return. |
| 52 | Disconnect while durable recovery completion is pending | Successful completion still detaches the old match even when quit removed the live attempt. |
| 53 | Quick reconnect starts another recovery attempt for the same snapshot | Snapshot/attempt identity and serial recovery writes prevent a newer assignment being erased. |
| 54 | Recovered loser starts solo while old teammates still fight | Old border/glow/combat-tag changes skip the player; old return callbacks cannot teleport the newer assignment. |
| 55 | Finished result has not committed yet | Same-player solo admission, team assignment and team-wide roster/alliance/disband changes wait for the relevant pending result. Individual membership edits may proceed after personal recovery; captured result IDs and ordered database tasks keep settlement independent of the later membership. |
| 56 | Same match UUID is submitted again | Existing recorded deltas are returned; history, stats and outbox are not awarded twice. |
| 57 | Practice match precedes ranked repeat matchup | Unranked history does not increase ranked repeat dampening, for either mode. |
| 58 | Result transaction fails | Roll back history/stats/outbox together; clear pending flags and log/report the match UUID. There is no automatic replay: the missing result needs manual recovery. |
| 59 | Stop/restart during a match | No new assignments; recover saved players on restart and reset dirty arena leases. Unfinished match is not awarded a fabricated result. |
| 60 | Database stays blocked through shutdown | A queued, uncommitted result can be lost: see the durability limit below. |

## Repairs made in this review

- Detached old match state when durable recovery completes after disconnect, using identity-safe removals.
- Guarded immediate/delayed border application, glow changes, border damage and combat-tag clearing against another match owning the player.
- Removed stale incoming/outgoing practice requests on disband and avoided expiring their source roster during a pending membership transaction.
- Consumed practice requests only once final match reservations succeed.
- Captured final roster selections before asynchronous checks, rechecked current manager/menu/connection identity, and made final selection resumable.
- Bounded account refresh and arena acquisition; handled synchronous chunk-load exceptions for preparation/recovery.
- Rechecked participant state before arena entry/combat and cancelled preparation on forced death.
- Rechecked a solo participant's exact team snapshot, including transition to no team.
- Combined repeat count, rating and result persistence in one immediate transaction, with pending team/solo result protections. Excluded unranked solo history from repeat dampening.

## Verification

`gradlew.bat verifyMatchRating shadowJar -x test` succeeds. The focused verification exercises the production `MatchRating.calculate` implementation in **6,473 cases**: disabled rating, each winner side, zero/low/max balances, repeat dampening, symmetry, monotonic gains, minimum gain and loss bounds. This does not execute Bukkit event paths or simulate concurrent clients.

The independent reviewer re-read the result transaction/pending guards, disconnect/reconnect recovery repair, practice acceptance, roster reopening and this matrix. No remaining ghost assignment/recovery blocker was found in the reviewed paths; uncommitted result loss remains a separate actionable durability limit. The earlier waiting-queue review remains in [QUEUES_REVIEW.md](QUEUES_REVIEW.md); this document covers the broader lifecycle and current repairs.

## Remaining limits and live checks

- **Uncommitted result durability:** result submission is still an in-memory database task until its transaction commits. `Database.close` drains for five seconds, then cancels queued tasks. A blocked database, full work queue or forced process termination can lose an uncommitted result. The local/API match UUID prevents duplication of committed results; it does not recreate missing uncommitted results. A persistent match-result journal would be needed for that guarantee.
- **Recovery safety locks:** genuinely stalled disk writes, missing return worlds, cancelled teleports or damaged recovery records deliberately prevent new entry. They need the underlying failure resolved; clearing these flags blindly would risk losing return state. Damaged records fail closed and require repair.
- **Late result messages:** an old team match can still send its result to a recovered former fighter during another match. Its state-changing callbacks are guarded; the result notification describes the earlier match.
- **Other plugins/admin database edits:** command and callback guards cover this plugin's paths. Other plugins can cancel teleports/mode changes, remove worlds or mutate player state; direct database edits bypass command guards.
- **Live verification:** exercise disconnect/reconnect at snapshot completion, forced countdown death, concurrent queue assignment, roster demotion/reopening, cancelled return teleports, API/database/disk outages and restart with recovery records on a staging Paper server before claiming runtime coverage.
- Matchmaking still builds eligible pairs once per second; worst-case pair count grows quadratically with queue size. No load benchmark was run in this review.

No configuration regeneration or database schema change is required for these fixes.

## Follow-up: team draw voting

Implemented after the Luna review above, following the user's selected policy. This follow-up was inspected and built separately; no automated draw tests or live-server scenarios were run.

- Each original match fighter counts, including eliminated or disconnected players. Benched players and later team joiners do not count.
- Each side needs its own strict majority, `floor(original fighters / 2) + 1`. One team's extra votes cannot substitute for the other team's votes.
- Any original fighter may propose while combat is active, even after personal recovery. The proposer automatically votes yes; votes cannot be changed.
- Team death, forfeit, disconnect and grace-period expiry preserve the ballot and its electorate. Reconnecting original fighters receive their pending voting buttons again.
- Chat buttons carry the ballot UUID. Expired/old buttons cannot act on a new ballot. Plain `/match draw yes|no` is accepted only for one unambiguous eligible ballot; otherwise match-labelled buttons are shown.
- A current assigned active match is the default for a new `/match draw` request. With multiple former active team matches and no active assignment, clickable match choices select the proposal's target.
- A timeout or either side losing the possibility of a majority ends the ballot and continues combat. Finishing, aborting, releasing or shutting down the match clears the ballot. A final elimination is resolved before accepting a late draw vote.
- Solo draws still require the opposing fighter's acceptance. Existing timeout/cooldown settings remain in effect; new team messages are added to existing `messages.yml` automatically.

| Scenario | Expected result from follow-up source inspection |
|---|---|
| Five-player sides: Blue 3 yes, Red 2 yes | Continue waiting for Red; Blue's majority alone is insufficient. |
| Five-player sides: Blue 3 yes, Red 3 yes | Draw with no rating transfer. |
| Five-player sides: Blue 5 yes, Red 0 yes | No draw. |
| Four-player side splits 2 yes / 2 no | Reject; three yes votes were required. |
| A fighter dies after voting yes | Their vote remains; original denominator remains. |
| Eliminated fighter has returned or changed teams | Still eligible for the original match ballot, without restoring an old match assignment. |
| Fighter disconnects without voting | Still counts; their absence does not lower the threshold. |
| Fighter reconnects before timeout | Receives the pending ballot if they have not voted. |
| Recovered fighter is involved in another match | Specific chat button targets the intended ballot; ambiguous plain votes cannot choose silently. |
| Old button clicked after timeout/new request | Rejected by ballot UUID/expiry checks. |
| New team joiner or benched player attempts a vote | Rejected; they were not an original fighter. |
| Final death happens immediately before decisive draw vote | Combat victory resolves first; stale draw vote cannot replace it. |
