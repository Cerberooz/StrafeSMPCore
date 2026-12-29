"""Asset checks against the actual client JAR, without launching Minecraft."""
import os, pathlib, unittest, zipfile, json
from PIL import Image
from vanilla_inventory import Baker, ROOT, OUT

GAME_DIR = pathlib.Path(os.getenv('APPDATA', pathlib.Path.home())) / '.minecraft'
CLIENT = pathlib.Path(os.getenv('MINECRAFT_CLIENT_JAR', GAME_DIR / 'versions/1.21.11/1.21.11.jar'))

@unittest.skipUnless(CLIENT.is_file(),'Minecraft client JAR not installed')
class VanillaAssets(unittest.TestCase):
    def setUp(self):
        self.jar=zipfile.ZipFile(CLIENT);self.addCleanup(self.jar.close);self.baker=Baker(self.jar)
    def test_flat_icon_is_original_texture_pixels(self):
        for key in ['diamond_sword','netherite_helmet','golden_apple','totem_of_undying','elytra']:
            expected=self.baker.texture('item/'+key);actual=Image.open(OUT/(key+'.png')).convert('RGBA')
            self.assertEqual(actual.size,expected.size,key);self.assertEqual(actual.tobytes(),expected.tobytes(),key)
    def test_texture_alias_and_generated_layers(self):
        expected=self.baker.texture('item/golden_apple');actual=self.baker.node(self.baker.read('assets/minecraft/items/enchanted_golden_apple.json')['model'])
        self.assertEqual(actual.tobytes(),expected.tobytes())
        potion=self.baker.node(self.baker.read('assets/minecraft/items/potion.json')['model']);self.assertTrue(potion.getbbox())
    def test_inherited_geometry_and_gui_transform(self):
        model=self.baker.model('minecraft:block/stone')
        self.assertEqual(model['display']['gui']['rotation'],[30,225,0]);self.assertEqual(len(model['elements']),1)
        self.assertEqual(model['elements'][0]['from'],[0,0,0]);self.assertEqual(model['elements'][0]['to'],[16,16,16])
        self.assertEqual(self.baker.resolve(model,model['elements'][0]['faces']['up']['texture']).tobytes(),self.baker.texture('block/stone').tobytes())
        self.assertGreater(len(self.baker.model('minecraft:block/oak_stairs')['elements']),1)
    def test_inventory_context_uses_flat_trident(self):
        image=self.baker.node(self.baker.read('assets/minecraft/items/trident.json')['model'])
        self.assertEqual(image.tobytes(),self.baker.texture('item/trident').tobytes())
    def test_gui_and_font_are_original_client_assets(self):
        for source,target in [('gui/container/inventory.png','inventory.png'),('gui/container/shulker_box.png','shulker_box.png'),('font/ascii.png','ascii.png')]:
            self.assertEqual((OUT.parent/'gui'/target).read_bytes(),self.jar.read('assets/minecraft/textures/'+source))
    def test_common_models_and_entity_icons_exist(self):
        for key in ['stone','grass_block','oak_stairs','chest','barrel','purple_shulker_box','player_head','shield','compass','clock']:
            image=Image.open(OUT/(key+'.png')).convert('RGBA');self.assertTrue(image.getbbox(),key);self.assertIn(image.size,[(16,16),(48,48)])
    def test_closed_shulker_uses_native_box_mesh_without_head(self):
        parts=json.loads(pathlib.Path(__file__).with_name('shulker-1.21.11.json').read_text())
        self.assertEqual({p['part'] for p in parts},{'base','lid'})
        self.assertEqual(sum(len(p['quads']) for p in parts),12)
        self.assertTrue(all(vertex[4]<=52/64 for p in parts for quad in p['quads'] for vertex in quad))
        for color in ['','white_','orange_','magenta_','light_blue_','yellow_','lime_','pink_','gray_','light_gray_','cyan_','purple_','blue_','brown_','green_','red_','black_']:
            image=Image.open(OUT/(color+'shulker_box.png')).convert('RGBA')
            self.assertEqual(image.size,(48,48))
            for y in range(image.height):
                occupied=[x for x in range(image.width) if image.getpixel((x,y))[3]]
                if occupied:self.assertTrue(all(image.getpixel((x,y))[3] for x in range(min(occupied),max(occupied)+1)),color+'closed box has a hole')

if __name__=='__main__':unittest.main(verbosity=2)
