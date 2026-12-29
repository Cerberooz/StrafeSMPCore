# Recipes module

Recipes use the `recipe-db` section in `plugins/StrafeSMPCore/database.yml`, independent of the main database and account/tiers API. SQLite at `recipes.db` remains the default; MySQL supports sharing a recipe catalogue between servers. All crafting uses the in-memory cache. This is an independent implementation inspired by CustomCrafting's workflow; it does not bundle CustomCrafting or WolfyUtils.

## Enable

Add this to an existing `config.yml`, then run `/strafe reload`:

```yaml
modules:
  recipes:
    enabled: true
```

Merge the `recipes` section into the existing `modules` section. New installations already receive this setting. Initial database loading is asynchronous; menus become available after the console reports that recipes loaded.

When `modules.recipes.enabled` is `false`, this plugin unregisters `/recipes`, including `/strafesmpcore:recipes`, so it is unavailable and absent from command suggestions. Setting it back to `true` and running `/strafe reload` or `/strafe recipes reload` registers it again. Another plugin's `/recipes` command, if present, is left alone.

## Commands

| Command | Purpose |
| --- | --- |
| `/recipes` | Open the player recipe book |
| `/strafe recipes create <id> <type>` | Create an unsaved editor draft |
| `/strafe recipes edit <id>` | Edit a saved recipe or resume a draft |
| `/strafe recipes list` | Browse recipes, including disabled admin previews |
| `/strafe recipes enable <id>` / `/strafe recipes disable <id>` | Persist recipe availability |
| `/strafe recipes delete <id>` | Open a deletion confirmation; console adds `confirm` |
| `/strafe recipes set <setting> <value>` | Update the current draft's settings |
| `/strafe recipes vanilla disable <minecraft:key>` | Persistently suppress a vanilla recipe |
| `/strafe recipes vanilla restore <minecraft:key>` | Restore that vanilla recipe |
| `/strafe recipes vanilla list` | List suppressed vanilla keys |
| `/strafe recipes import` | Validate and load the configured database into this server's memory cache |
| `/strafe recipes export` | Migrate local `recipes.db` into a new, empty configured database, then import it |
| `/strafe recipes reload` | Reload module enablement and import the configured database |

`/recipes` opens a read-only recipe browser for everyone, including admins. It never shows editor controls or opens an editor from a click. `/strafe recipes` is the only Strafe recipe management command. Console supports list, import, export, reload, enable/disable, confirmed deletion and vanilla settings; editors need a player.

## Shared recipe database

### Bundled starter recipes

Optionally place a complete, checkpointed SQLite database at `src/main/resources/recipes.db` before building the JAR. With SQLite storage, the plugin copies that resource to the configured `recipe-db.sqlite-file` only when the destination does not exist, then loads it normally. Copying runs on the recipe database worker before SQLite opens the file. Existing databases are never replaced, including during JAR upgrades or config regeneration. If the resource is absent, a new empty database is created as usual. MySQL does not automatically import the bundled file.

Stop the source server cleanly before copying its database into resources so all recipes are included in the main database file rather than a live `recipes.db-wal` sidecar. Do not bundle `-wal` or `-shm` files. New recipes added to the bundled starter database do not merge into existing server databases.

`recipe-db` defaults are added to existing `database.yml` files at startup. Connection settings require a server restart:

```yaml
recipe-db:
  type: mysql
  sqlite-file: recipes.db
  mysql:
    host: 127.0.0.1
    port: 3306
    database: strafe_recipes
    username: strafe_recipes
    password: "your-password"
    ssl-mode: auto
```

Create the MySQL database and grant the configured account access first. Remote connections use verified TLS by default; unencrypted connections are allowed only on loopback. All servers should run compatible Minecraft/plugin versions and have the same custom-item definitions and relevant world names.

For an initial migration, keep the existing `recipes.db`, configure the new destination and restart, then run `/strafe recipes export` on the server containing your recipes. Export copies all saved recipes and disabled vanilla keys transactionally, refuses an existing or previously used destination, and retains the local source. Do this before creating recipes in the new database. Run `/strafe recipes import` on other servers, or restart them. If export commits but publication fails, resolve the reported problem and run import; exporting again does not overwrite the destination.

Startup and import read one consistent database snapshot. Imports retain the previous runtime cache until validation and registration succeed; a failed import keeps the previous usable cache. Edits are blocked during transfer, and transfers are blocked while saves are pending. Item deserialization is spread across ticks. Saves, updates and deletions commit to the database before publishing the local cache. Shared revisions reject stale edits, including deletion/recreation of a recipe ID; reload/import and reopen an editor after a conflict. Disabled vanilla settings use the last committed write.

There is no background synchronization: another server's changes become visible only after import or restart. With MySQL, the cache is memory-only: an outage after loading leaves crafting available, while edits/imports fail; a cold start requires database access. `recipes.db` is a migration source in MySQL mode, not an automatically updated offline mirror. Back up MySQL separately. No proxy or API server deployment is required.

Settings are `title`, `category`, `permission`, `worlds`, `ticks`, `experience`, and `cost`. Worlds use comma-separated names. Use `-` to clear permission/world restrictions or reset the category. Settings affect a draft until **Save recipe** succeeds. Ingredient matching and enablement are changed from the editor's Settings menu.

Permissions: `strafesmpcore.recipes.use` defaults to everyone; `strafesmpcore.recipes.admin` defaults to operators. Existing `strafesmpcore.admin` also permits management.

## Recipe types

`shaped`, `shapeless`, `furnace`, `blast_furnace`, `smoker`, `campfire`, `stonecutter`, `smithing`, `anvil`, `grindstone`, `brewing`, `cauldron`, `advanced_shaped`, `advanced_shapeless`.

Crafting is limited to 3×3. The former 6×6/elite types are removed from creation, menus and runtime. Existing elite rows are skipped with a console warning during loading; their stored data is preserved and does not prevent other recipes from loading.

Shaped recipes support translation and horizontal mirroring. Ordinary recipes also work in a player's 2×2 crafting grid when the pattern fits. Each occupied ingredient slot consumes one item. Repeated slots express repeated quantities. Results preserve the copied item's metadata and stack quantity. Ordinary shift crafting simulates up to 64 crafts, then commits consumption and output together.

Matching modes are material, exact item data, and Strafe custom item ID. ID matching supports changed damage/enchantments/name on crafting, smithing, stonecutting and manual workstations. Tagged furnace/blast-furnace/smoker/campfire ingredients still require exact metadata through Minecraft's native recipe selector; this is stated in the editor and recipe details.

Smithing inputs are template/base/addition; anvil and grindstone inputs are first/second; brewing inputs are bottle/reagent. Brewing uses blaze powder, one reagent and one fuel charge per completed batch; up to three bottles can be processed. Cooking ticks determine the custom brewing duration; mixed recipes in one stand use the longest duration. Cauldron recipes consume one water level and one held item from a water cauldron.

Automated cooking/brewing cannot have player permission restrictions because those workstations have no reliable authenticated crafting player. World restrictions still apply. Permission-gated ordinary recipes cannot run through automated crafters.

## Editor and special tables

The management editor uses the inventory like a crafting board: drag or click items from your inventory into ingredient/output slots and move them between recipe slots. Existing recipe items are protected previews; left-click one with an empty cursor to pick it up, then click or drag it to a destination, right-click to clear it, or click with a real item to replace it. If you close while holding a preview, it returns to its source slot. Items you place are returned to your inventory when you close the editor (overflow is dropped at your location). The recipe keeps item data as a configuration snapshot. Title, category, permission and world restrictions are edited from the GUI; text values are entered in chat. New recipes can be created from the GUI by choosing a type and entering an ID. Closing retains a draft until logout; discard requires confirmation. Saves use revisions to reject concurrent or stale edits.

The editor has five rows. Glass separates controls from the open ingredient and result fields, with Ingredients → Result in the center. Back, Discard, Save, Settings and Close are on the bottom row. Matching, enabled state and applicable station options live in Settings; entering a setting in chat returns there. Confirmation dialogs use three rows with explicit Delete/Discard and Keep buttons. The type picker and recipe detail/table views use the same five-row frame.

The `/recipes` book is a plain six-row inventory: recipes fill the first five rows, up to 45 per page. The bottom row contains only Previous page at the far left, a Barrier to close in the center, and Next page at the far right. Both arrows remain visible; clicking past the first or last page does nothing. There are no glass borders, header items, subcommands or editing controls, including for admins. The `/strafe recipes` management browser keeps its framed 28-recipe pages, shift-click editing and Create/Resume, Categories and Advanced crafting buttons. Advanced recipe details open the 3×3 table with its pattern already filled. Table patterns are also copies: clicking **Craft** validates and consumes real items from the player's storage inventory. Closing requires no item-return operation. Container remainders and output capacity are checked before consumption. If several recipes match, click the table heading to select a different result. The table crafts once per click, including shift-click.

## Storage and runtime limits

- SQLite/MySQL operations use a dedicated single worker with a bounded 256-operation queue, independent of the main plugin database worker. Network/database waits run on that worker. MySQL has connection/socket timeouts.
- Crafting checks use memory snapshots; they never wait for disk or API requests. Native recipe types use Bukkit's recipe registry; custom crafting resolution runs on crafting inventory events and filters candidates by ingredient material.
- Up to 1,000 recipes, 256 KiB serialized data per recipe and 32 MiB total, at most nine ingredient slots per recipe.
- Item deserialization is spread over ticks before the complete recipe set is published.
- Changes publish only after persistence succeeds. Changed native recipes are replaced individually.
- With no enabled custom brewing recipes, the brewing timer and brewing event listeners are absent: no brewing-stand discovery or inventory checks run. Adding/enabling the first brewing recipe starts them; deleting/disabling the last stops them and clears active custom timers.
- When custom brewing recipes exist, at most 64 tracked stands are rechecked and four chunks' tile entities are examined per tick. Initial discovery takes one world's loaded-chunk snapshot at a time and queues at most 32 chunks per tick with a small prefetch buffer. Busy servers with many loaded brewing stands and overlapping recipes can add tick work and completion latency; ordinary crafting recipes do not run a per-tick scan.
- Stop the server before copying `recipes.db` for a backup. SQLite WAL side files belong to the live database; copying just the database while running is not a consistent backup.

## Verification

```powershell
.\gradlew.bat verifyRecipeStorage verifyRecipeSchema verifyRecipeAllocation -x test
.\gradlew.bat shadowJar -PprivateConfig=true -x test
```

These verify real SQLite persistence/revisions/retry behavior and ingredient allocation against an exhaustive small-graph oracle, plus large capacity cases. They do not emulate Minecraft's container packet handling.

Before production, exercise the built JAR on a staging server with the installed inventory/protection plugins: normal and shift crafting, full inventories, stacked container remainders, hotbar swaps, creative clone/double-click/drop attempts, delete/disable/edit while a result is prepared, brewing hopper changes/chunk unload/restart, and cauldron interaction cancellation. UI review was based on source slot layouts, not a live Minecraft client.

This module does not import CustomCrafting's JSON files or reproduce its third-party item adapters, biome/weather/scoreboard/advancement conditions, random-result extensions, or placed-block special table items. The advanced 3×3 table is accessed through an advanced recipe's detail view or the management browser.
