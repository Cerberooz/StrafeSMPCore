# Recipes implementation review

## Simplified 3×3 revision · 2026-10-10

The latest UI/performance review used `gpt-6-luna` with extra-high (`xhigh`) reasoning. It inspected the simplified menus and brewing lifecycle from source. It found no slot collisions in the 45-slot editor/detail/table or 27-slot confirmations, and no new ghost/sample return problem in those layout changes. This was not an in-game visual or client-packet test.

- Removed elite/6×6 types and table layouts. Old elite rows are skipped before item decoding so other recipes can load; the original database entries are kept.
- Consolidated matching, enablement and station options into Settings, leaving the editor's bottom row for Back, Discard, Save, Settings and Close. Text entry returns to Settings.
- Brewing has no timer or registered brewing listeners with zero enabled custom brewing recipes. Publication of the first recipe activates tracking; removal of the last stops it and clears injected timers.
- Addressed the review's two findings: moved the remaining native BrewEvent interceptor into the lazy listener, and spread initial chunk discovery over ticks. Seeding queues at most 32 chunks per tick with a 64-chunk prefetch buffer; tile-entity discovery handles four chunks and stand processing handles 64 stands per tick. A per-world `getLoadedChunks()` snapshot still allocates the API's array of loaded chunks.
- Added generation guards to the outer stand-processing loop so a reentrant brew/fuel callback that reloads recipes cannot continue with cleared queues or stale results. The follow-up review found no concrete regression in these corrections.
- Existing recipe storage, schema and allocation verifications passed. Runtime performance and item behavior still need an actual Paper staging server; no server profiler was run here.

The original review below describes the earlier implementation, including features removed by this revision.

The UI review used `gpt-6-luna` at high reasoning, as requested. A separate reviewer examined crafting correctness, duplicates, lifecycle and performance simultaneously. Both reviews examined source and local Paper API contracts; neither had a live Minecraft client/server session.

## Feedback addressed

| Finding | Resolution |
| --- | --- |
| Menu view changes inside inventory click handlers | Cancel immediately; capture primitive click state; run transitions next tick with permission and view identity guards |
| Hidden category cycling and inconsistent lookup command | Explicit paged categories; held-item and recipe-ID lookup; aligned command usage |
| Elite controls could obscure ingredients | Separate right-side control mappings; special detail opens a prefilled table |
| Unsupported settings displayed as meaningful | Hide nonapplicable controls and details; reject unsupported experience/level costs |
| Stale results after recipe deletion, edit or disable | Reject removed/disabled keys and changed output data; invalidate tracked crafting, smithing, anvil and grindstone previews |
| Shapeless backtracking could grow factorially | Bounded bipartite ingredient allocation with exhaustive oracle verification |
| Cooking ownership inferred from similar outputs | Validate the selected cooking recipe key |
| Custom crafting metadata and native aliases | Resolve actual ingredients and ID matching; manually simulate and commit crafting/smithing output |
| Manual crafting could expose output before checking space | Simulate consumption, container remainders, levels and output placement on clones before a single commit |
| Custom brewing bypassed cancellation hooks | Emit cancellable Brew/Fuel events and revalidate inputs after callbacks |
| Brewing callback could reload/close recipes reentrantly | Generation and closed guards prevent publishing stale results |
| Brewing timers could survive unload | Clear injected timers before removing tracked chunk jobs |
| Cauldron item denial or replaced hand could be ignored | Respect interaction denial and revalidate current held item |
| Failed DB initialization could bypass schema validation on retry | Close/null unsuccessful connections; reject repeated newer-schema loads |
| Every edit rebuilt all native recipes | Incremental registration with rollback |
| Large local loads could deserialize all items in one tick | Deserialize in bounded batches before publication; cap serialized recipe data |
| Overlapping special recipes silently chose one result | Table heading cycles the matching results; crafting revalidates the selected recipe |

## Verification performed

- `verifyRecipeStorage`: 17 real SQLite checks passed.
- `verifyRecipeSchema`: three unsupported-schema retries rejected, then repaired schema loaded successfully.
- `verifyRecipeAllocation`: 56,995 assertions passed, including exhaustive small graphs, stack capacities and 36-ingredient cases.
- Adversarial nine-slot shapeless mismatch: 1,000 checks completed in 2 ms in the final run.
- Production `shadowJar -PprivateConfig=true -x test`: succeeded.

No new free-output path was found in the final static review of simulated crafting/table consumption. This does not establish that every client packet sequence or interaction with other installed plugins is duplicate-free. The staging regression scenarios are documented in RECIPES.md.

## Scope limits

Native tagged cooking inputs still require exact metadata. CustomCrafting JSON import, external item-plugin adapters, additional condition types/random-result extensions and placed-block advanced/elite table items are not included. The implemented special tables use command/recipe-book access with ghost patterns and real player-inventory consumption.
