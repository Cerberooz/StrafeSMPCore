"""Bake static AXIR inventory icons. Runtime performs no model parsing.

python -m pip install pillow
python tools/axir/bake_icons.py /path/to/1.21.11.jar
Minecraft source artwork belongs to Mojang/Microsoft; custom tools use bundled pack assets.
"""
import io, json, math, pathlib, sys, zipfile
from PIL import Image, ImageDraw

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / 'src/main/resources/axir/icons'
PACK = ROOT / 'src/main/resources/custom-items/pack/assets/strafesmpcore'
AMETHYST = ROOT / 'assets/Amethyst-Tools-Weapons/Amethyst Tools & Weapons/ResourcePack/assets/minecraft'
OUT.mkdir(parents=True, exist_ok=True)

def polygon_texture(out, texture, corners, shade=1):
    draw = ImageDraw.Draw(out)
    for y in range(texture.height):
        for x in range(texture.width):
            color = texture.getpixel((x,y))
            if not color[3]: continue
            points=[]
            for a,b in [(x/texture.width,y/texture.height),((x+1)/texture.width,y/texture.height),((x+1)/texture.width,(y+1)/texture.height),(x/texture.width,(y+1)/texture.height)]:
                points.append(tuple(corners[0][k]*(1-a)*(1-b)+corners[1][k]*a*(1-b)+corners[2][k]*a*b+corners[3][k]*(1-a)*b for k in (0,1)))
            draw.polygon(points, fill=tuple(int(c*shade) for c in color[:3])+(color[3],))

def cube(top, side):
    image=Image.new('RGBA',(64,64))
    polygon_texture(image,top,[(32,3),(60,17),(32,31),(4,17)])
    polygon_texture(image,side,[(4,17),(32,31),(32,60),(4,46)],.8)
    polygon_texture(image,side,[(32,31),(60,17),(60,46),(32,60)],.65)
    return image

with zipfile.ZipFile(sys.argv[1]) as jar:
    names=set(jar.namelist())
    def texture(key):
        key=key.replace('minecraft:','');name='assets/minecraft/textures/'+key+'.png'
        if name not in names:return None
        image=Image.open(io.BytesIO(jar.read(name))).convert('RGBA')
        return image.crop((0,0,image.width,min(image.width,image.height)))
    def model(name,depth=0):
        if depth>12:return {}
        path='assets/minecraft/models/'+name.replace('minecraft:','')+'.json'
        if path not in names:return {}
        data=json.loads(jar.read(path));base=model(data.get('parent',''),depth+1) if data.get('parent') else {}
        base.update(data.get('textures',{}));return base
    for name in sorted(names):
        if name.startswith('assets/minecraft/textures/item/') and name.endswith('.png') and name.count('/')==4:
            (OUT/pathlib.Path(name).name).write_bytes(jar.read(name))
        if name.startswith('assets/minecraft/models/block/') and name.endswith('.json'):
            key=pathlib.Path(name).stem
            if (OUT/(key+'.png')).exists():continue
            textures=model('block/'+key)
            def resolve(k):
                value=textures.get(k)
                for _ in range(12):
                    if value is None:return None
                    if not value.startswith('#'):return texture(value)
                    value=textures.get(value[1:])
                return None
            top=resolve('top') or resolve('all');side=resolve('side') or resolve('all')
            if top is not None and side is not None:cube(top,side).save(OUT/(key+'.png'))
    for color in ['', 'white','orange','magenta','light_blue','yellow','lime','pink','gray','light_gray','cyan','purple','blue','brown','green','red','black']:
        suffix='_'+color if color else ''
        name='assets/minecraft/textures/entity/shulker/shulker'+suffix+'.png'
        if name not in names:continue
        image=Image.open(io.BytesIO(jar.read(name))).convert('RGBA')
        cube(image.crop((16,0,32,16)),image.crop((0,16,16,32))).save(OUT/((color+'_' if color else '')+'shulker_box.png'))
    (OUT.parent/'steve.png').write_bytes(jar.read('assets/minecraft/textures/entity/player/wide/steve.png'))

# Offline rasterization of the existing cuboid tool models, matching their GUI transform.
def rotate(v, axis, degrees):
    angle=math.radians(degrees);c,s=math.cos(angle),math.sin(angle);x,y,z=v
    return (x,y*c-z*s,y*s+z*c) if axis=='x' else (x*c+z*s,y,-x*s+z*c) if axis=='y' else (x*c-y*s,x*s+y*c,z)
def tool(path,name):
    data=json.loads(path.read_text());textures={}
    for key,value in data['textures'].items():
        if value.startswith('#'):continue
        asset=(AMETHYST/'textures'/value.replace('minecraft:','')).with_suffix('.png') if 'ogmydog/' in value else (PACK/'textures'/value.replace('strafesmpcore:','')).with_suffix('.png')
        if asset.exists():textures[key]=Image.open(asset).convert('RGBA')
    display=data['display']['gui'];polygons=[]
    for element in data['elements']:
        x,y,z=element['from'];X,Y,Z=element['to']
        faces={'north':[(X,y,z),(x,y,z),(x,Y,z),(X,Y,z)],'south':[(x,y,Z),(X,y,Z),(X,Y,Z),(x,Y,Z)],'east':[(X,y,Z),(X,y,z),(X,Y,z),(X,Y,Z)],'west':[(x,y,z),(x,y,Z),(x,Y,Z),(x,Y,z)],'up':[(x,Y,z),(x,Y,Z),(X,Y,Z),(X,Y,z)],'down':[(x,y,Z),(X,y,Z),(X,y,z),(x,y,z)]}
        for face,corners in faces.items():
            spec=element['faces'].get(face)
            if not spec or spec['texture'].lstrip('#') not in textures:continue
            tex=textures[spec['texture'].lstrip('#')];coords=[]
            for point in corners:
                if 'rotation' in element:
                    r=element['rotation'];origin=r['origin'];point=tuple(a-b for a,b in zip(point,origin));point=rotate(point,r['axis'],r['angle']);point=tuple(a+b for a,b in zip(point,origin))
                point=tuple((a-8)*b for a,b in zip(point,display.get('scale',[1,1,1])))
                for axis,angle in reversed(list(zip('xyz',display.get('rotation',[0,0,0])))):point=rotate(point,axis,angle)
                point=tuple(a+b for a,b in zip(point,display.get('translation',[0,0,0])));coords.append(point)
            a,b,c=coords[:3];normal=(b[0]-a[0])*(c[1]-b[1])-(b[1]-a[1])*(c[0]-b[0])
            if normal>=0:continue
            uv=[round(v*tex.width/16) for v in spec.get('uv',[0,0,16,16])];crop=tex.crop((min(uv[0],uv[2]),min(uv[1],uv[3]),max(uv[0],uv[2]),max(uv[1],uv[3])))
            if uv[0]>uv[2]:crop=crop.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
            if uv[1]>uv[3]:crop=crop.transpose(Image.Transpose.FLIP_TOP_BOTTOM)
            if spec.get('rotation'):crop=crop.rotate(-spec['rotation'],expand=True)
            if crop.width==0 or crop.height==0:continue
            points=[(48+p[0]*96/25,48-p[1]*96/25) for p in coords]
            polygons.append((sum(p[2] for p in coords),crop,points,{'up':1,'north':.82,'east':.74}.get(face,.85)))
    image=Image.new('RGBA',(96,96))
    for _,crop,points,shade in sorted(polygons,key=lambda p:p[0]):polygon_texture(image,crop,points,shade)
    image.resize((64,64),Image.Resampling.NEAREST).save(OUT/(name+'.png'))
for name in ['amethyst_pickaxe','amethyst_sword','amethyst_hoe']:
    tool(AMETHYST/'models/ogmydog'/(name+'.json'),name)
tool(PACK/'models/item/molers_dream.json','molers_dream')
# Override material approximations with the actual inventory model/texture definitions.
from vanilla_inventory import main as bake_vanilla_inventory
bake_vanilla_inventory(sys.argv[1])
print('Baked',len(list(OUT.glob('*.png'))),'static icons.')
