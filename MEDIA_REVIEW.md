# Media review and improvements

Requested reviewers: two GPT-6 Lunar subagents, both high reasoning, working in parallel. One reviewed GUI usability, the other reward/concurrency/Discord/performance safety. Reviewers were read-only; implementation changes were applied by the primary agent.

## Applied feedback

- Added final submission preview with Confirm/Edit/Cancel, preventing accidental immediate submission.
- Preserved original page when leaving review/withdrawal menus.
- Made reward descriptions conditional for pending/denied/withdrawn requests.
- Expanded prompt guidance and platform labels.
- Closed stale previews on cancellation, timeout and failed persistence; duplicate confirmation remains guarded.
- Fixed unrelated domains ending in `tiktok.com` being mistaken for TikTok.
- Kept the Discord bridge through reloads, preserving in-flight callback and deduplication state.
- Added global listing and partial Discord outbox indexes; query-plan regression checks confirm index use.
- Added persisted exponential Discord retry backoff and a global 20-operation in-flight limit to prevent failing old messages from monopolizing work.
- Added a single global reward-dispatch preparation and one-console-command-per-tick cap to pace login recovery and mass claims.
- Split reservation from dispatch intent: undispatched reservations resume after restart; uncertain dispatches are quarantined. Version-1 execution intents remain quarantined during migration.
- Released reservations when dispatch preparation fails and deferred in-flight preparation during orderly shutdown.
- Cached platform head profiles and kept asynchronous callbacks from closing/reopening an unrelated inventory.

## Core database integration

Media now follows core `database.yml` SQLite/MySQL settings, reuses the pool and bounded executor, imports legacy local submissions transactionally, and scopes reward recovery/Discord leases to backend ownership. Additional regression checks cover import idempotence, conflict rollback, retained source data and shared-node ownership. No live MySQL instance was used for testing.

## Evidence and limitations

`verifyMediaStorage` passed 53 checks. Production JAR rebuilt successfully. All storage/Discord requests remain asynchronous; Bukkit inventory and command APIs stay on the main thread.

This is not a live TPS benchmark. Arbitrary administrator-configured console commands may themselves be expensive, and commands must run on the Bukkit thread. No Minecraft client or configured DiscordSRV bot was available to exercise actual rendering/clicks/Discord interactions. External reward commands remain subject to manual reconciliation if the server stops after dispatch intent is persisted.
