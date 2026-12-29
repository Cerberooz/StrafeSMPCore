# Moler's Dream assets

The production files are under `src/main/resources/custom-items/pack/assets/strafesmpcore/`:

- `items/molers_dream.json`: modern item-model definition.
- `models/item/molers_dream.json`: 14 textured cuboids with the bundled Amethyst Pickaxe display transforms.
- `textures/item/molers_dream.png`: 32 × 32, 8-bit RGBA, nine opaque colors plus transparent unused atlas space.

`build_assets.py` reproducibly authors the palette atlas, model, definition and previews. It requires Python, Pillow and NumPy; the contact-sheet labels use Windows Consolas. Run from any working directory. The original Amethyst assets are read only and remain unchanged.

Art brief: worn mineshaft pickaxe, old iron head, dark timber shaft, leather grip, small iron collar, sparse rust and worn edges. Crisp individual pixels; no glow, crystals, soft gradients, antialiasing or photographic detail. The plain shaft/head silhouette derives from the bundled reference; the decorative crystal crown and hanging ornament are omitted. The texture and UV mapping are authored independently.

Method: deterministic code-native pixel atlas coupled directly to cuboid UVs, using the imagegen skill's deterministic/native-output exception. No image-generation prompt or external image API was used.

Previews:

- `texture-nearest.png`: nearest-neighbor enlargement of the actual atlas.
- `inventory-geometry.png`: transparent rendering of the actual model with its GUI display transform.
- `held-geometry.png`: transparent rendering of the actual model using its first-person transform plus an illustrative hand/view basis.
- `preview.png`: labeled contact sheet.

These are illustrative geometry renders, not Minecraft screenshots. Lighting, projection, rasterization and player hand pose are approximations. Verify final appearance in game with the resource pack, including left hand and item frames. The production model retains all seven reference display entries unchanged.
