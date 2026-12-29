# Claimables

Install the updated Core JAR with a full server restart. Existing configuration values are retained; the new defaults and voucher folders are generated automatically.

Required for each reward type:

- Cash notes: Vault and a registered economy such as EssentialsX.
- Kit vouchers: PlayerKits2 (tested with 1.23.2).
- Rank trials: LuckPerms (tested with 5.5.85).

Missing optional providers disable that reward type, without preventing other Core modules from loading.

Set `custom-model-data` beside `material` under `cashnote` in `claimables.yml`, or at the root of any `vouchers/kits/<id>.yml` and `vouchers/ranktrials/<id>.yml`. It defaults to `0` (no custom model); positive whole numbers up to `16777215` select numeric model data from your resource pack. Run `/strafe claimables reload` after editing. Material and model data changes apply to newly issued items; existing vouchers retain their appearance and redemption identity.

## Commands

Operators or `strafesmpcore.claimables.admin` can create claimables:

```text
/strafe cashnote <amount> [player] [count]
/strafe kitvoucher <id> [player] [count]
/strafe ranktrials <id> <duration> [player] [count]
/strafe claimables reload
```

Omitting the player gives the item to yourself. Console must specify an online player. Count defaults to one and supports 1–64; each voucher occupies its own slot. These are administrative issuance commands: cash notes do not withdraw money from the issuer.

`/strafe ranktrials enderchest 7d` creates a cyan `Enderchest Access 7d` voucher that temporarily grants `essentials.enderchest` directly through LuckPerms. It does not assign a group. Repeated trials add time to an existing temporary node. Permanent permission holders keep the voucher unused, with LuckPerms resolving effective wildcard/negation precedence and permanent inheritance checked separately.

Every trial supports `grant-type: rank` with `group: <group>`, or `grant-type: permission` with `permission: <permission>`. Missing `grant-type` keeps legacy rank behavior. An empty `permanent-rank-kit-voucher` keeps an already permanent holder's voucher unused; a configured kit fallback keeps its existing behavior. The old bundled Enderchest entry (`group: enderchest`, with no explicit grant type or permission) automatically migrates to `grant-type: permission` and `permission: essentials.enderchest`, preserving appearance and other settings. Explicit grant types and custom group selections are preserved.

```text
/strafe cashnote 1k Cerberooz
/strafe kitvoucher strafeplus Cerberooz
/strafe ranktrials strafeplus 7d Cerberooz
```

Amounts support cents and `k`, `m`, `b`. Durations support `w`, `d`, `h`, `m`, `s`, including combinations such as `7d12h`. Players redeem with right-click in either hand; `strafesmpcore.claimables.redeem` defaults to everyone. Redemption is unavailable during queues, matches, spectating, inventory recovery or account transfers.

## Configuration

All paths below are relative to `plugins/StrafeSMPCore/`:

- `config.yml`: `modules.claimables.enabled`.
- `claimables.yml`: economy selection, cash-note material/name/lore, maximum value and maximum trial duration.
- `vouchers/kits/<id>.yml`: PlayerKits2 kit name, configurable material, item name and lore.
- `vouchers/ranktrials/<id>.yml`: LuckPerms group, rank styling, material, item name/lore and permanent-rank fallback voucher ID.

The initial editable IDs are `strafeplus`, `strafe`, `supreme` and `stride`. The `strafeplus` voucher ID points to the `strafe+` PlayerKits2 kit and the `strafe+` LuckPerms group. Add more vouchers by adding YAML files. Disable individual definitions with `enabled: false`.

Kit vouchers grant directly through PlayerKits2, bypassing its normal purchase, cooldown, one-time and permission requirements. Configured inventory-clearing behaviour still applies. Preflight generates the real kit outputs and conservatively reserves empty slots for every split stack and deferred voucher. It checks the post-clear inventory rather than assuming clearing guarantees space. This can reject a kit that might fit by merging with partial stacks, but avoids PlayerKits2's drop-on-full behaviour and variable placeholder merges. Insufficient space leaves the voucher usable and shows `Please clear your inventory before claiming`.

Supported kit actions include messages, sounds, action bars, titles, fireworks, closing the inventory, and direct console `/strafe cashnote`, `/strafe kitvoucher`, `/strafe ranktrials` commands addressed to the claimant. Core prebuilds these nested rewards, includes their space in capacity checks, and captures their synchronous commands during delivery. The new items are inserted after the kit finishes, including actions marked `execute_before_items`; an inventory-clearing kit therefore cannot erase them. Each output gets a fresh signed serial.

Other console/player command actions are rejected before the kit is granted because arbitrary commands cannot be checked for inventory effects. Unknown actions are also rejected. Keep those rewards outside voucher kits or use supported Claimables actions. Maximum kit definitions are 128 entries, 64 actions and 36 deferred claimable items. PlayerKits2's optional API must remain compatible; changed API shapes fail before delivery where possible.

Trial vouchers add to an existing global temporary membership rather than replacing its remaining time. Permanent applicable ownership, including inheritance through a permanently owned higher group, yields the configured **kit voucher** instead. The permanent rank is retained. Rank grants are global; contextual temporary memberships are separate LuckPerms nodes.

Materials accept Bukkit item material IDs. Defaults are paper for cash notes, red bundles for kit vouchers, and yellow, cyan, red and green dyes for Strafe+, Strafe, Supreme and Stride trials respectively. Names and lore support MiniMessage. Cash names support `{amount}` and `{amount-short}`; rank names support `{rank-name}` and `{duration}`; kit text supports `{kit}`.

## Redemption records and recovery

Reward values are carried in signed item data. The SQLite journal contains only serial, player UUID, state and timestamp; it does not store amounts or reward definitions. Copied vouchers share a serial and cannot redeem twice. Spent records are retained for that protection.

**Back up both `claimables-signing.key` and `claimables.db`, alongside the voucher definitions.** Losing the key invalidates existing items; losing or rolling back the journal can make old copied vouchers redeemable. Do not delete these files when regenerating configuration. Each server has its own key and journal; cross-server redemption is not supported by this local journal.

Journal I/O runs on one bounded background worker, with a 10-second response limit. Bukkit inventory, Vault and PlayerKits2 calls run on the server thread because their APIs require server-thread access. `claimables.yml` now configures admission and dispatch limits: 64 active claims, two dispatched work items per tick, a 2 ms soft tick budget, and 500 ms between attempts per player by default. The budget stops further work; it cannot interrupt an individual slow provider call. Rejected reservations retain their items and get retryable busy feedback instead of false staff-review errors. Ordinary item checks use Paper's direct read-only PDC view.

LuckPerms persistence uses its asynchronous API. After 15 seconds without a result, the inventory lock is released, but the serial stays blocked and the original future remains observed. A late success spends the receipt once; a late failure becomes a settled review. Active provider operations still count toward the admission limit. If the provider never responds, new claims may reach that bound; this is deliberate protection from unbounded in-flight work.

The journal reserves a voucher, then durably marks it `RUNNING` before calling an external provider. Known failures before delivery release it. `SPENT` prevents replay. A provider operation that has returned with an uncertain result becomes `REVIEW`, allowing a deliberate staff decision. A still-running timeout or interrupted operation becomes `UNKNOWN`, which cannot be reset for retry. No transaction spans SQLite, Vault, PlayerKits2, LuckPerms and Minecraft player saves, so uncertain claims still need an administrator to check the actual reward state.

Restart automatically fences interrupted `RESERVED`/`RUNNING` receipts as `UNKNOWN`. The first upgrade also fences old ambiguous `REVIEW` receipts, since the previous version did not distinguish timed-out provider operations. Configuration values are retained; no manual database changes are needed.

The console records the affected serial and player. Inspect and resolve it with:

```text
/strafe claimables status <serial>
/strafe claimables resolve <serial> spent
/strafe claimables resolve <serial> retry
```

While a provider is still running, both resolution actions are blocked and status reports that fact. Use `spent` if delivery happened. `retry` works only for a settled `REVIEW` after confirming no reward was delivered; check for partial kit delivery too. Completed spent and `UNKNOWN` claims cannot be reset for retry. For an unknown outcome after restart, reconcile the actual reward first; if a refund is required, mark the old serial spent and explicitly issue a fresh replacement. Staff resolution is logged.

Rank callbacks consume from the player's current connection, not a disconnected Player object. On join, a bounded asynchronous receipt lookup removes signed spent vouchers still present in inventory. Dropped or stored copied vouchers remain harmless: their spent serial expires them on use.

## Verification

```text
./gradlew verifyClaimables verifyBattleFlows
./gradlew build
```

Normal `build` packages without running the verification programs. The focused tests cover parsing, concurrent/restarted claims, staff resolution, kit slots, permissions and permanent inheritance. The optional `tools/claimables-probe` helper additionally exercises real Vault/EssentialsX, PlayerKits2 and LuckPerms on a disposable localhost Leaf server. Never install that probe on a public server: it clears the test player's inventory and stops the server after testing.
