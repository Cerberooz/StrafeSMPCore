# Item bans and exceptions

`/strafe banitems` edits bans. The banner switches to the whitelist editor.
The whitelist grants exceptions to bans; adding one item does not ban other items.

Adding a vanilla Elytra through the menu creates an `ELYTRA` material rule, even
when the item is worn, enchanted or anvil-renamed. Custom Elytras with persistent
plugin data, custom model data or a custom item model remain variant rules.
Other materials keep their existing plain-item versus exact-data behavior.

Existing saved variant bans keep their original scope. If a normal Elytra was
previously added as an exact-data rule, remove that entry and add the normal
Elytra again after updating, or add `ELYTRA` under `banned-materials` directly.

To allow Amethyst Elytra while banning ordinary elytras:

1. Whitelist an actual Amethyst Elytra in the editor.
2. Add `ELYTRA` to the existing `banned-materials` list in
   `plugins/StrafeSMPCore/banneditems.yml`. Keep the other entries and the generated
   `whitelisted-variants` data.
3. Reload rules with `/strafe banitems reload`.

Banned items are removed by enforcement, including from player inventories. A
material-wide elytra ban should only be enabled once its intended exception exists.

Amethyst Elytra whitelist entries match the same base material and the genuine
`strafesmpcore:custom_item_id=amethyst_elytra` marker. Durability, enchantments,
renaming, lockout tags and broken appearance do not invalidate this exception.
An ordinary elytra with a matching display name or model alone does not qualify.
Existing saved Amethyst exceptions automatically use this matching behavior after
installing the updated JAR; there is no data migration or need to recreate them.

Exact item bans still win over whitelist exceptions. Other variant rules continue
to match exact item data, ignoring stack size. A material whitelist does not
override a ban of the same material.

Manual rule changes need only `/strafe banitems reload`. The ID matching fix is a
code change, so installing it requires replacing the plugin JAR and restarting the
backend. The same build includes confirmed combat-body death recovery.
