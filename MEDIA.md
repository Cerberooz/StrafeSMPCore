# Media module

`/media` opens a paginated chest menu. Media players see their own requests; admins see all requests and can switch to their own view using the Book button or `/media mine`.

Permissions:
- `strafesmpcore.user.media`: submit content, withdraw pending requests, claim own rewards (default false).
- `strafesmpcore.media.admin`: review every request, reload settings, resolve uncertain reward delivery (default op).
- `strafesmpcore.admin` and operators also have admin access.

## Setup

1. Install the new backend JAR and restart. Files are created under `plugins/StrafeSMPCore/media/`.
2. Set `enabled` and the pending-request cap in `media/config.yml`.
3. Configure rewards under each platform in `media/rewards.yml`. `rewards` contains the human-readable descriptions; `commands` contains console commands. Only `%player%` is replaced, using the online claimant's current Minecraft name. Do not include a leading slash. Video defaults grant 15,000 coins, one skeleton spawner and one epic key; TikTok/YTShorts defaults grant 10,000 coins, one zombie spawner and one rare key. Existing configuration values are preserved on update, so copy the new reward sections into existing server files and run `/media reload`.
4. Grant `strafesmpcore.user.media` to your content creators. For example: `/lp group media permission set strafesmpcore.user.media true`.
5. Optional: install DiscordSRV, set `submission-send-channel` to a text-channel ID, and add quoted Discord IDs to `submission-decision-roles` or `submission-decision-members`. The bot needs View Channel, Send Messages, Embed Links, and Read Message History. Empty reviewer lists authorize nobody, including Discord administrators.
6. `/media reload` reloads both files. `/strafe reload` also reloads Media.

Example rewards:
```yaml
platforms:
  youtube:
    name: YouTube
    hosts: [youtube.com, www.youtube.com, m.youtube.com, youtu.be]
    head-texture: c767ed79ede7b581de4c6c731f5b8598924cf456e5a4040e27fdf25ac602531d
    rewards:
      - '5,000 coins'
      - '3 diamonds'
    commands:
      - 'eco give %player% 5000'
      - 'minecraft:give %player% diamond 3'
```

YouTube and TikTok have platform heads by default. `head-texture` accepts a Mojang texture hash; an empty texture uses a generic player head. Add more platforms with a lowercase configuration key, display name, exact `hosts`, texture, and rewards. Requests store their platform key so removing a platform does not delete earlier requests.

## Submission and review

- Bottom middle green concrete starts a private chat wizard: title, HTTPS link, then platform only if the exact hostname does not identify it. A final menu previews the title, link, platform and rewards, with Confirm, Edit and Cancel. No request is stored before confirmation. Type `cancel` or `/media cancel`; the wizard expires after five minutes and on logout. Cancel, expiry and storage errors close the preview safely.
- Titles are plain text, limited to 100 characters. Links are limited to 512 characters. The plugin never visits submitted URLs or follows redirects. A matching platform hostname identifies the platform, **not ownership or eligibility**; reviewers must verify those themselves.
- Players right-click a pending request to open green Confirm/red Cancel withdrawal controls.
- Admins left-click a request to receive a clickable link. Right-click a pending request opens green Approve/red Deny/Back. Review and withdrawal return to the original page. Pending/denied/withdrawn rows label rewards as conditional; approved rows show the claim instruction.
- The same pending-status check protects Discord Approve/Reject buttons. The first decision wins; approved, denied, or withdrawn requests cannot be decided again.
- Rejecting in-game prompts the reviewer privately in chat for a reason (1–500 characters, one line). Type `cancel` or `/media cancel` to abort. The prompt expires after five minutes or logout; no decision is saved until a valid reason is entered.
- On Discord, click Reject, then **reply to the original submission review message** with the reason (1–500 characters, one line), or `cancel`. The prompt expires after five minutes. DiscordSRV's bundled JDA version does not support modal forms. DiscordSRV must receive message content (enable the Message Content intent for its bot where required). Reasons are visible to reviewers in the channel and to the submitter, so do not include private staff notes.
- Rejection reasons are stored with the decision, shown in `/media` item lore and the Discord review embed, and included in the online owner's notification. Existing rejected requests retain an empty reason. Storage adds the reason column automatically on startup; install the updated backend JAR and restart.
- Canonical YouTube watch/shorts/live/embed URLs and standard TikTok video URLs are deduplicated globally. Shortened TikTok links and other URLs are deduplicated by their normalized URL only; moderators must identify alternate links to the same content. Withdrawn/denied links remain recorded and cannot be resubmitted unchanged.
- Rewards and descriptions are frozen **at submission**, so the reviewer sees exactly what approval will grant. Reloads affect new submissions.
- Approved requests become clickable in the owner's menu. Completed requests show `CLAIMED`; incomplete deliveries show `CLAIMING`; uncertain deliveries show `REVIEW`.
- Discord embeds use the server timezone, update after decisions and claims, and retry failed sends/edits with persistent exponential backoff (15 seconds to 5 minutes), indexed outbox reads, and at most 20 in-flight operations. Reload retains the bridge and its in-flight state. A Discord send followed by a shutdown/crash before its message ID is saved can leave a duplicate embed; duplicate messages cannot award rewards twice.

## Persistence and reward recovery

Submissions, decisions, reviewer IDs, Discord message IDs, frozen rewards, and delivery progress use the **core database** selected in `database.yml`:

- `storage.type: sqlite`: stored in the core `storage.sqlite-file` (default `data.db`).
- `storage.type: mysql`: uses the existing `storage.mysql` host, port, database, username, password, TLS settings and Hikari connection pool. No separate Media database credentials. MySQL tables use InnoDB and utf8mb4.

Tables: `media_submissions`, `media_schema`, `media_imports`. Tables and indexes are created/upgraded asynchronously when Media starts; the configured MySQL user needs CREATE/ALTER/INDEX and normal SELECT/INSERT/UPDATE permissions for the core database. The MySQL indexed Discord queue uses a stored generated column ([MySQL documentation](https://dev.mysql.com/doc/refman/8.0/en/create-table-generated-columns.html)).

On upgrade, an existing `media/media.db` is imported once into the selected core database in one transaction. Existing IDs, reviewer decisions, Discord references, reward commands, and delivery progress are retained. Uncertain old deliveries stay in REVIEW. Conflicts cause the import to roll back and Media to remain unavailable; resolve conflicts after backing up both databases. The source file is retained as a backup and is no longer the live store. A `media.db.imported` receipt prevents this stale backup from being reimported into a different empty database; retain the receipt. Do not run the older Media build against it after upgrading.

`media/node-id.txt` identifies the backend for imports and recovery. Keep it across restarts. Every backend must have its own file; do not copy it or the old `media.db` into a second backend. Shared MySQL exposes the same submissions across backends. Reward reservations and Discord requests have atomic ownership; starting another backend does not reset an active claim. Incomplete claims reserved by an offline backend recover when that backend restarts. Discord leases expire after five minutes to allow another backend to retry abandoned delivery. A shutdown/crash after Discord accepts a message but before its ID is persisted can still leave a duplicate embed; claim decisions remain protected.

Back up the core database and `media/node-id.txt`; retain the old Media file until the upgrade is confirmed. Changing the core storage backend later does not automatically move other core data or already-migrated Media rows; perform the same database migration/backup used for the core plugin.

All SQL uses the core bounded database executor and connection pool, with a separate 256-request Media admission limit. GUI changes and console command dispatch run on the Bukkit thread. Discord uses asynchronous JDA REST callbacks. No database/Discord future is waited on from the Bukkit thread.

Each reward command is first reserved; unexecuted reservations can resume after restart. A separate durable execution intent is written immediately before dispatch. A single global preparation and at most one console command per tick prevent queued claims from becoming a reward-command burst. Concurrent clicks cannot execute the same step. Successfully saved steps are never replayed automatically. A server crash during a command or a command failure is quarantined for staff review, because an external plugin may have applied part or all of the reward already. Exactly-once delivery across arbitrary third-party commands and crashes cannot be guaranteed.

After checking your economy/item plugin's logs, use one of:
- `/media resolve <submission-uuid> delivered`: acknowledge that the uncertain command already took effect; the next claim continues with the next command.
- `/media resolve <submission-uuid> retry`: explicitly allow that command to run again. Only do this after verifying that it did not take effect.

Resolution actions are logged with the administrator name. Remaining safe steps resume when the owner logs in or clicks the request again. After a failed database acknowledgement, staff may need to restore storage/restart before resolving the quarantined step.

## Build status

Two GPT-6 Lunar reviewers (high reasoning) reviewed usability and safety/performance, and their actionable findings were addressed. `./gradlew.bat verifyMediaStorage` passed 53 standalone checks for duplicate claims, ownership, decisions, failures, restart recovery, URL canonicalization, Discord retry state and indexed query plans. Compiled against Paper 1.21.11 and DiscordSRV 1.30.1. SQLite persistence/import and shared-node ownership are covered by the checks; a live MySQL deployment has not been exercised in this workspace. Live Minecraft GUI and Discord interaction testing requires a running backend and configured DiscordSRV bot; these have not been exercised in this workspace.

Default platform head assets: [YouTube](https://minecraft-heads.com/custom-heads/head/81362-youtube), [TikTok](https://minecraft-heads.com/custom-heads/head/81360-tiktok).
