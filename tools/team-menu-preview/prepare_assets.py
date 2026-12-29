"""Rasterize vanilla item models/textures from the installed Minecraft client for menu previews."""
import base64
import io
import json
import math
import sys
import zipfile
from pathlib import Path
from PIL import Image, ImageEnhance
import numpy as np

client, target = map(Path, sys.argv[1:3])
archive = zipfile.ZipFile(client)


def resource(path):
    return json.loads(archive.read('assets/minecraft/' + path + '.json'))


def texture(path):
    image = Image.open(io.BytesIO(archive.read('assets/minecraft/textures/' + path.replace('minecraft:', '') + '.png'))).convert('RGBA')
    # Animated textures use their first frame in a still preview.
    return image.crop((0, 0, image.width, image.width)) if image.height > image.width else image


def model(path):
    data = resource('models/' + path.replace('minecraft:', ''))
    parent = data.get('parent', '')
    if parent and not parent.endswith(('generated', 'handheld', 'builtin/entity', 'builtin/generated')):
        try:
            inherited = model(parent)
            data = {**inherited, **data, 'textures': {**inherited.get('textures', {}), **data.get('textures', {})}, 'display': {**inherited.get('display', {}), **data.get('display', {})}}
        except KeyError:
            pass
    return data


def rotation(axis, angle):
    angle = math.radians(angle)
    c, s = math.cos(angle), math.sin(angle)
    if axis == 'x': return np.array([[1, 0, 0], [0, c, -s], [0, s, c]])
    if axis == 'y': return np.array([[c, 0, s], [0, 1, 0], [-s, 0, c]])
    return np.array([[c, -s, 0], [s, c, 0], [0, 0, 1]])


def mesh_image(elements, textures, yaw=225, pitch=30):
    faces = []
    transform = rotation('x', pitch) @ rotation('y', yaw)
    for element in elements:
        x, y, z = element['from']; X, Y, Z = element['to']
        quads = {
            'north': [(X,Y,z),(x,Y,z),(x,y,z),(X,y,z)],
            'south': [(x,Y,Z),(X,Y,Z),(X,y,Z),(x,y,Z)],
            'west': [(x,Y,z),(x,Y,Z),(x,y,Z),(x,y,z)],
            'east': [(X,Y,Z),(X,Y,z),(X,y,z),(X,y,Z)],
            'up': [(x,Y,z),(X,Y,z),(X,Y,Z),(x,Y,Z)],
            'down': [(x,y,Z),(X,y,Z),(X,y,z),(x,y,z)],
        }
        for direction, face in element.get('faces', {}).items():
            points = np.array(quads[direction], dtype=float)
            if 'rotation' in element:
                r = element['rotation']; origin = np.array(r['origin'])
                points = (points-origin) @ rotation(r['axis'],r['angle']).T + origin
            points = (points - 8) @ transform.T
            normal = np.cross(points[1]-points[0], points[2]-points[1])
            if normal[2] > 0: continue
            source = face['texture']
            while isinstance(source,str) and source.startswith('#'): source = textures[source[1:]]
            tex = source if isinstance(source, Image.Image) else texture(source)
            uv = face.get('uv', [0,0,16,16]); scale = tex.width / 16
            u0,v0,u1,v1=[round(v*scale) for v in uv]
            crop = tex.crop((min(u0,u1),min(v0,v1),max(u0,u1),max(v0,v1)))
            if u1<u0: crop=crop.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
            if v1<v0: crop=crop.transpose(Image.Transpose.FLIP_TOP_BOTTOM)
            if face.get('rotation'): crop = crop.rotate(-face['rotation'], expand=True)
            shade = {'up':1.0,'north':.82,'south':.82,'west':.65,'east':.65,'down':.5}[direction]
            alpha=crop.getchannel('A'); crop=ImageEnhance.Brightness(crop).enhance(shade); crop.putalpha(alpha)
            faces.append((points[:,2].mean(), points[:,:2] * [1,-1], crop))
    if not faces: raise ValueError('Empty model')
    all_points = np.concatenate([face[1] for face in faces]); low=all_points.min(axis=0); high=all_points.max(axis=0)
    factor=58/max(high-low); center=(high+low)/2
    output=Image.new('RGBA',(64,64))
    for _, points, crop in sorted(faces, reverse=True, key=lambda face:face[0]):
        points=(points-center)*factor+32
        # Inverse affine mapping from the model face to its native texture.
        destination=np.c_[points[:3],np.ones(3)]
        u=np.linalg.solve(destination,np.array([0,crop.width,crop.width]))
        v=np.linalg.solve(destination,np.array([0,0,crop.height]))
        image=crop.transform((64,64),Image.Transform.AFFINE,tuple(u)+tuple(v),Image.Resampling.NEAREST)
        mask=Image.new('L',(64,64)); from PIL import ImageDraw
        ImageDraw.Draw(mask).polygon([tuple(p) for p in points],fill=255)
        image.putalpha(Image.fromarray(np.minimum(np.array(image.getchannel('A')),np.array(mask))))
        output.alpha_composite(image)
    return output


def box(start, end, skins):
    return {'from':start,'to':end,'faces':{direction:{'texture':tex,'uv':[0,0,16,16]} for direction,tex in skins.items()}}


def cube_skin(texture_image, offset, dimensions):
    u,v=offset; x,y,z=dimensions
    crops={'up':(u+z,v,u+z+x,v+z),'down':(u+z+x,v,u+z+2*x,v+z),
           'west':(u,v+z,u+z,v+z+y),'north':(u+z,v+z,u+z+x,v+z+y),
           'east':(u+z+x,v+z,u+2*z+x,v+z+y),'south':(u+2*z+x,v+z,u+2*z+2*x,v+z+y)}
    return {side:'#'+side for side in crops}, {side:texture_image.crop(uv).resize((16,16),Image.Resampling.NEAREST) for side,uv in crops.items()}


def native_entity(name):
    if name=='player_head':
        skin=texture('entity/player/wide/steve')
        faces={'north':skin.crop((8,8,16,16)),'east':skin.crop((0,8,8,16)), 'west':skin.crop((16,8,24,16)),'south':skin.crop((24,8,32,16)),'up':skin.crop((8,0,16,8))}
        return mesh_image([box([0,0,0],[16,16,16],{k:'#'+k for k in faces})],faces)
    if name=='ender_chest':
        skin=texture('entity/chest/ender'); elements=[]; textures={}
        for index,(start,end,offset,dimensions) in enumerate([([1,0,1],[15,10,15],(0,19),(14,10,14)),([1,10,1],[15,15,15],(0,0),(14,5,14)),([7,8,0],[9,12,1],(0,0),(2,4,1))]):
            faces, pieces=cube_skin(skin,offset,dimensions)
            textures.update({str(index)+key:value for key,value in pieces.items()})
            elements.append(box(start,end,{key:'#'+str(index)+key for key in faces}))
        return mesh_image(elements,textures)
    if name=='white_bed':
        skin=texture('entity/bed/white'); cloth=skin.crop((6,6,22,22)).resize((16,16),Image.Resampling.NEAREST)
        wood=texture('block/oak_planks'); legs=box([1,0,1],[3,5,3],{side:'#wood' for side in ['north','east','up','south','west']})
        elements=[box([0,4,0],[16,10,30],{side:'#cloth' if side=='up' else '#wood' for side in ['north','east','up','south','west']}),legs]
        for dx,dz in [(12,0),(0,26),(12,26)]:
            elements.append(box([1+dx,0,1+dz],[3+dx,5,3+dz],{side:'#wood' for side in ['north','east','up','south','west']}))
        return mesh_image(elements,{'cloth':cloth,'wood':wood},yaw=225,pitch=30)
    raise KeyError(name)


colors={'white':'F9FFFE','orange':'F9801D','magenta':'C74EBD','light_blue':'3AB3DA','yellow':'FED83D','lime':'80C71F','pink':'F38BAA','gray':'474F52','light_gray':'9D9D97','cyan':'169C9C','purple':'8932B8','blue':'3C44AA','brown':'835432','green':'5E7C16','red':'B02E26','black':'1D1D21'}


def banner(name, patterns=None):
    color=colors.get(name.removesuffix('_banner'),'F9FFFE')
    # Vanilla banner flag UV and pole texture; all pattern masks are the game's own assets.
    source=texture('entity/banner/base')
    flag=source.crop((1,1,21,41))
    tint=Image.new('RGBA',flag.size,'#'+color); tint.putalpha(flag.getchannel('A')); flag=tint
    for pattern in patterns or []:
        mask=texture('entity/banner/'+pattern['pattern']).crop((1,1,21,41)).getchannel('A')
        layer=Image.new('RGBA',flag.size,'#'+colors.get(pattern['color'].lower(),'1D1D21')); layer.putalpha(mask); flag.alpha_composite(layer)
    out=Image.new('RGBA',(40,64)); pole=source.crop((44,0,46,42)).resize((3,58),Image.Resampling.NEAREST)
    out.alpha_composite(pole,(19,3)); out.alpha_composite(flag.resize((29,51),Image.Resampling.NEAREST),(5,4))
    return out


def icon(name):
    if name.endswith('_banner'): return banner(name)
    entry=resource('items/'+name)['model']
    if entry['type']=='minecraft:special': return native_entity(name)
    if entry['type']!='minecraft:model':
        # Special GUI choices such as clocks use their first native animation frame.
        if name=='clock': return texture('item/clock_00')
        raise ValueError((name,entry['type']))
    definition=model(entry['model'])
    textures=definition.get('textures',{})
    if 'layer0' in textures: return texture(textures['layer0'])
    display=definition.get('display',{}).get('gui',{}).get('rotation',[30,225,0])
    return mesh_image(definition['elements'],textures,yaw=display[1],pitch=display[0])


pages=json.loads(Path('build/reports/team-menus.json').read_text(encoding='utf-8'))
needed={item['material'] for page in pages.values() for item in page['slots'].values()}
needed.update(['diamond_sword','iron_sword','book','barrier','arrow','lime_concrete','red_concrete','green_stained_glass_pane','paper','ender_chest','clock','gray_dye'])
needed.update(['purple_stained_glass_pane','light_blue_stained_glass_pane','lime_stained_glass_pane'])
needed.update(color+'_banner' for color in colors)
assets={}
for name in sorted(needed):
    image=icon(name); buffer=io.BytesIO(); image.save(buffer,format='PNG'); assets[name]='data:image/png;base64,'+base64.b64encode(buffer.getvalue()).decode()
for page in pages.values():
    for item in page['slots'].values():
        if item['patterns']:
            key=item['material']+'_'+item['patterns'][0]['pattern']
            image=banner(item['material'],item['patterns']); buffer=io.BytesIO(); image.save(buffer,format='PNG')
            assets[key]='data:image/png;base64,'+base64.b64encode(buffer.getvalue()).decode(); item['sprite']=key
            for color in colors:
                image=banner(item['material'],[{'pattern':item['patterns'][0]['pattern'],'color':color}]); buffer=io.BytesIO(); image.save(buffer,format='PNG')
                assets[key+'_'+color]='data:image/png;base64,'+base64.b64encode(buffer.getvalue()).decode()
target.mkdir(parents=True,exist_ok=True)
(target/'team-menu-assets.json').write_text(json.dumps(assets))
(target/'team-menu-pages.json').write_text(json.dumps(pages))
print('Prepared',len(assets),'vanilla sprites;',len(pages),'captured menu pages')
