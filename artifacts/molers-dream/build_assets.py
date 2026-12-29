"""Reproducible 32px Minecraft atlas, cuboid model and illustrative geometry previews.

Uses Pillow and numpy. Run from any directory; does not modify Amethyst sources.
Preview lighting is illustrative, not a Minecraft screenshot.
"""
from pathlib import Path
import copy
import json
import math
import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[2]
OUT = Path(__file__).resolve().parent
PACK = ROOT / 'src/main/resources/custom-items/pack/assets/strafesmpcore'
REFERENCE = ROOT / 'assets/Amethyst-Tools-Weapons/Amethyst Tools & Weapons/ResourcePack/assets/minecraft/models/ogmydog/amethyst_pickaxe.json'
ref = json.loads(REFERENCE.read_text())
palette = ['#282624', '#454641', '#696B60', '#919181', '#382A21', '#60452F', '#87633F', '#49372B', '#78513A']
atlas = Image.new('RGBA', (32, 32), (0, 0, 0, 0))
def pixel(x, y, color): atlas.putpixel((x,y), tuple(bytes.fromhex(color[1:])) + (255,))
# Explicit low-resolution material swatches: wood grain, grip, iron and collar.
for y in range(24):
    for x in range(4):
        pixel(x,y, palette[4 if x==0 else 6 if x==3 and y%7 in (1,2,3) else 5])
for y in range(16):
    for x in range(4,8): pixel(x,y,palette[0 if y%4==0 else 7 if x<7 else 5])
for y in range(8):
    for x in range(8,24):
        pixel(x,y,palette[1 if y in (0,7) or x==8 else 2])
for x,y in [(10,1),(11,1),(17,1),(21,2),(22,2),(13,6),(19,6)]: pixel(x,y,palette[3])
for x,y in [(9,3),(10,3),(10,4),(16,5),(17,5),(21,4)]: pixel(x,y,palette[1])
for x,y in [(11,4),(18,5),(19,5)]: pixel(x,y,palette[8])
for y in range(8,12):
    for x in range(8,16): pixel(x,y,palette[0 if y==8 else 1 if y==11 else 2])
pixel(10,9,palette[3]); pixel(14,10,palette[0])
for y in range(8,16):
    for x in range(16,24): pixel(x,y,palette[1 if x==16 or y==15 else 2])
for x,y in [(20,8),(21,8),(22,9),(19,12),(23,13)]: pixel(x,y,palette[3])

# Reuse only the unornamented shaft and head silhouette, with independent UVs.
indices = [0,1,2,3,5,6,7,8,9,10,11,12,13]
elements = [copy.deepcopy(ref['elements'][i]) for i in indices]
elements.append({'from':[6.5,18,7], 'to':[9.5,20,10], 'faces':{}})
names = ['Leather grip','Upper timber shaft','Lower timber shaft','Iron butt cap',
         'Right iron shoulder','Right taper','Right worn edge','Right point',
         'Left iron shoulder','Left taper','Left worn edge','Left point','Iron head socket','Iron shaft collar']
for i,e in enumerate(elements):
    e['name']=names[i]
    dx,dy,dz=[b-a for a,b in zip(e['from'],e['to'])]
    tile = (4,0) if i==0 else (0,0) if i in (1,2) else (8,8) if i in (3,13) else (16,8) if i in (6,7,10,11) else (8,0)
    sizes={'north':(dx,dy),'south':(dx,dy),'east':(dz,dy),'west':(dz,dy),'up':(dx,dz),'down':(dx,dz)}
    e['faces']={face:{'uv':[tile[0]/2,tile[1]/2,(tile[0]+w)/2,(tile[1]+h)/2], 'texture':'#0'} for face,(w,h) in sizes.items()}
model={'credit':'Moler’s Dream: StrafeSMP; silhouette/display derived from bundled Blockbench Amethyst reference',
       'texture_size':[32,32], 'textures':{'0':'strafesmpcore:item/molers_dream','particle':'strafesmpcore:item/molers_dream'},
       'elements':elements,'display':copy.deepcopy(ref['display'])}
for folder in ('items','models/item','textures/item'): (PACK/folder).mkdir(parents=True,exist_ok=True)
(PACK/'items/molers_dream.json').write_text(json.dumps({'model':{'type':'minecraft:model','model':'strafesmpcore:item/molers_dream'}},indent=2)+'\n')
(PACK/'models/item/molers_dream.json').write_text(json.dumps(model,indent=2)+'\n')
atlas.save(PACK/'textures/item/molers_dream.png')
atlas.resize((512,512),Image.Resampling.NEAREST).save(OUT/'texture-nearest.png')

def rot(axis,angle):
    c,s=math.cos(math.radians(angle)),math.sin(math.radians(angle))
    return np.array([[1,0,0],[0,c,-s],[0,s,c]]) if axis=='x' else np.array([[c,0,s],[0,1,0],[-s,0,c]]) if axis=='y' else np.array([[c,-s,0],[s,c,0],[0,0,1]])

def render(display, size=128):
    d=model['display'][display]
    angles=d.get('rotation',[0,0,0])
    camera=rot('x',angles[0])@rot('y',angles[1])@rot('z',angles[2])
    if display.startswith('firstperson'):
        # Illustrative hand/view basis; Minecraft adds its own player hand pose.
        camera=rot('z',-25)@rot('y',-65)@camera
    scale=np.diag(d.get('scale',[1,1,1]))
    shift=np.array(d.get('translation',[0,0,0]))
    polys=[]
    for e in elements:
        x,y,z=e['from']; X,Y,Z=e['to']
        faces={'north':[(X,y,z),(x,y,z),(x,Y,z),(X,Y,z)],
               'south':[(x,y,Z),(X,y,Z),(X,Y,Z),(x,Y,Z)],
               'east':[(X,y,Z),(X,y,z),(X,Y,z),(X,Y,Z)],
               'west':[(x,y,z),(x,y,Z),(x,Y,Z),(x,Y,z)],
               'up':[(x,Y,z),(x,Y,Z),(X,Y,Z),(X,Y,z)],
               'down':[(x,y,Z),(x,y,z),(X,y,z),(X,y,Z)]}
        for face,verts in faces.items():
            v=np.array(verts,dtype=float)
            r=e.get('rotation')
            if r:
                origin=np.array(r['origin']); v=(v-origin)@rot(r['axis'],r['angle']).T+origin
            v=((v-8)@scale.T)@camera.T+shift
            normal=np.cross(v[1]-v[0],v[2]-v[0])
            # Face polygons are wound inward; negative Z normals face camera.
            if normal[2]>=0: continue
            u0,v0,u1,v1=[int(round(t*2)) for t in e['faces'][face]['uv']]
            w,h=u1-u0,v1-v0
            light={'north':.82,'south':.9,'east':.74,'west':.84,'up':1.,'down':.65}[face]
            for j in range(h):
                for i in range(w):
                    color=atlas.getpixel((u0+i,v0+j))
                    points=[]
                    for a,b in [(i/w,j/h),((i+1)/w,j/h),((i+1)/w,(j+1)/h),(i/w,(j+1)/h)]:
                        points.append(v[0]*(1-a)*(1-b)+v[1]*a*(1-b)+v[2]*a*b+v[3]*(1-a)*b)
                    polys.append((sum(p[2] for p in points)/4,points,tuple(int(c*light) for c in color[:3])+(255,)))
    img=Image.new('RGBA',(size,size),(0,0,0,0)); draw=ImageDraw.Draw(img)
    # Fixed framing: world-space display transform, no individual autoscaling.
    for depth,pts,color in sorted(polys,key=lambda p:p[0]):
        draw.polygon([(size/2+p[0]*size/25,size/2-p[1]*size/25) for p in pts],fill=color)
    return img

gui=render('gui',96)
held=render('firstperson_righthand',128)
gui.resize((576,576),Image.Resampling.NEAREST).save(OUT/'inventory-geometry.png')
held.resize((512,512),Image.Resampling.NEAREST).save(OUT/'held-geometry.png')
sheet=Image.new('RGB',(1152,680),'#181B1F'); draw=ImageDraw.Draw(sheet)
draw.text((24,20),"MOLER'S DREAM  /  32 x 32 texture, 14 cuboids",fill='#E3D8C7',font=ImageFont.truetype('C:/Windows/Fonts/consola.ttf',24))
sheet.paste(gui.resize((576,576),Image.Resampling.NEAREST),(0,65),gui.resize((576,576),Image.Resampling.NEAREST))
sheet.paste(held.resize((512,512),Image.Resampling.NEAREST),(608,95),held.resize((512,512),Image.Resampling.NEAREST))
font=ImageFont.truetype('C:/Windows/Fonts/consola.ttf',18)
draw.text((24,630),'GUI transform',fill='#B9AD99',font=font)
draw.text((610,630),'Held view (illustrative hand pose)',fill='#B9AD99',font=font)
draw.text((24,655),'Illustrative geometry renders; not in-game screenshots.',fill='#8F969E',font=font)
sheet.save(OUT/'preview.png')
assert len(elements)==14 and atlas.size==(32,32)
assert all(all(0<=n<=16 for n in f['uv']) for e in elements for f in e['faces'].values())
print('Created 32x32 atlas, 14-cuboid model, item definition and geometry previews.')
