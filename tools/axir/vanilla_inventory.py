"""Offline inventory icon bake using the client JAR's item definitions/models/UVs.
Pillow only. Special entity models are baked from their native cuboids and UVs.
This is a software asset baker, not the game's dynamic item rendering engine.
"""
import copy, functools, io, json, math, pathlib, sys, zipfile
from PIL import Image, ImageDraw, ImageChops

ROOT=pathlib.Path(__file__).resolve().parents[2]
OUT=ROOT/'src/main/resources/axir/icons'
SIZE=48

def rotate(p,axis,degrees):
    a=math.radians(degrees);c,s=math.cos(a),math.sin(a);x,y,z=p
    return (x,y*c-z*s,y*s+z*c) if axis=='x' else (x*c+z*s,y,-x*s+z*c) if axis=='y' else (x*c-y*s,x*s+y*c,z)

def tinted(image,rgb):return ImageChops.multiply(image,Image.new('RGBA',image.size,((rgb>>16)&255,(rgb>>8)&255,rgb&255,255)))

class Baker:
    def __init__(self,jar):self.jar=jar;self.names=set(jar.namelist());self.specials={}
    def read(self,path):return json.loads(self.jar.read(path))
    @functools.lru_cache(None)
    def model(self,key):
        ns,_,key=key.partition(':') if ':' in key else ('minecraft',':',key)
        path=f'assets/{ns}/models/{key}.json'
        if path not in self.names:return {}
        child=self.read(path);parent=child.get('parent','');data=copy.deepcopy(self.model(parent)) if parent and not parent.startswith('builtin/') else {}
        for k,v in child.items():
            if k in ('textures','display'):data.setdefault(k,{}).update(v)
            else:data[k]=v
        if parent=='builtin/generated':data['generated']=True
        return data
    @functools.lru_cache(None)
    def texture(self,key):
        if key in self.specials:return self.specials[key]
        ns,_,key=key.partition(':') if ':' in key else ('minecraft',':',key)
        path=f'assets/{ns}/textures/{key}.png'
        if path not in self.names:return None
        image=Image.open(io.BytesIO(self.jar.read(path))).convert('RGBA')
        if path+'.mcmeta' in self.names:
            anim=self.read(path+'.mcmeta').get('animation',{});w=anim.get('width',image.width);image=image.crop((0,0,w,anim.get('height',w)))
        return image
    def resolve(self,model,key):
        for _ in range(20):
            if not key.startswith('#'):return self.texture(key)
            key=model.get('textures',{}).get(key[1:],'')
            if not key:return None
        return None
    def node(self,node):
        kind=node.get('type','').split(':')[-1]
        if kind=='select':
            if node.get('property','').endswith('display_context'):
                for case in node.get('cases',[]):
                    when=case.get('when',[])
                    if when=='gui' or isinstance(when,list) and 'gui' in when:return self.node(case['model'])
            return self.node(node.get('fallback',node.get('cases',[{}])[0].get('model',{})))
        if kind=='condition':return self.node(node.get('on_false',{}))
        if kind=='range_dispatch':return self.node(node.get('entries',[{}])[0].get('model',node.get('fallback',{})))
        if kind=='composite':
            image=Image.new('RGBA',(SIZE,SIZE))
            for child in node.get('models',[]):
                part=self.node(child)
                if part is not None:image.alpha_composite(part.resize(image.size,Image.Resampling.NEAREST))
            return image
        if kind=='special':return self.special(node)
        if kind!='model':return None
        tints=[]
        for tint in node.get('tints',[]):
            t=tint.get('type','').split(':')[-1];color=tint.get('value',tint.get('default',0xffffff))
            if t in ('grass','foliage'):color=0x91bd59 if t=='grass' else 0x77ab2f
            if isinstance(color,list):color=sum(int(c*255)<<(16-8*i) for i,c in enumerate(color))
            tints.append(color&0xffffff)
        return self.render(self.model(node['model']),tints)
    def render(self,model,tints=()):
        if model.get('generated') or not model.get('elements') and 'layer0' in model.get('textures',{}):
            image=None
            for n in range(20):
                if f'layer{n}' not in model.get('textures',{}):break
                layer=self.resolve(model,f'#layer{n}')
                if layer is None:continue
                if n<len(tints):layer=tinted(layer,tints[n])
                if image is None:image=Image.new('RGBA',layer.size)
                image.alpha_composite(layer.resize(image.size,Image.Resampling.NEAREST))
            return image
        display=model.get('display',{}).get('gui',{});polygons=[]
        for element in model.get('elements',[]):
            x,y,z=element['from'];X,Y,Z=element['to']
            faces={'north':[(X,y,z),(x,y,z),(x,Y,z),(X,Y,z)],'south':[(x,y,Z),(X,y,Z),(X,Y,Z),(x,Y,Z)],'east':[(X,y,Z),(X,y,z),(X,Y,z),(X,Y,Z)],'west':[(x,y,z),(x,y,Z),(x,Y,Z),(x,Y,z)],'up':[(x,Y,z),(x,Y,Z),(X,Y,Z),(X,Y,z)],'down':[(x,y,Z),(x,y,z),(X,y,z),(X,y,Z)]}
            defaults={'down':[x,16-Z,X,16-z],'up':[x,z,X,Z],'north':[16-X,16-Y,16-x,16-y],'south':[x,16-Y,X,16-y],'west':[z,16-Y,Z,16-y],'east':[16-Z,16-Y,16-z,16-y]}
            for face,spec in element.get('faces',{}).items():
                texture=self.resolve(model,spec['texture'])
                if texture is None:continue
                uv=spec.get('uv',defaults[face]);u,v,U,V=[round(a*(texture.width if n%2==0 else texture.height)/16) for n,a in enumerate(uv)]
                crop=texture.crop((min(u,U),min(v,V),max(u,U),max(v,V)))
                if not crop.width or not crop.height:continue
                if u>U:crop=crop.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
                if v>V:crop=crop.transpose(Image.Transpose.FLIP_TOP_BOTTOM)
                if spec.get('rotation'):crop=crop.rotate(-spec['rotation'],expand=True)
                # These block-model vertices start at the bottom edge; V=0 is the top edge.
                if face in ('north','south','east','west'):crop=crop.transpose(Image.Transpose.FLIP_TOP_BOTTOM)
                tint=spec.get('tintindex',-1)
                if 0<=tint<len(tints):crop=tinted(crop,tints[tint])
                points=[]
                for p in faces[face]:
                    if 'rotation' in element:
                        r=element['rotation'];origin=r.get('origin',[8,8,8]);p=tuple(a-b for a,b in zip(p,origin));p=rotate(p,r['axis'],r['angle'])
                        if r.get('rescale'):p=tuple(a if axis==r['axis'] else a/math.cos(math.radians(r['angle'])) for axis,a in zip('xyz',p))
                        p=tuple(a+b for a,b in zip(p,origin))
                    p=tuple((a-8)*b for a,b in zip(p,display.get('scale',[1,1,1])))
                    for axis,angle in reversed(list(zip('xyz',display.get('rotation',[0,0,0])))):p=rotate(p,axis,angle)
                    points.append(tuple(a+b for a,b in zip(p,display.get('translation',[0,0,0]))))
                a,b,c=points[:3]
                if (b[0]-a[0])*(c[1]-b[1])-(b[1]-a[1])*(c[0]-b[0])<=0:continue
                shade=1 if model.get('gui_light')=='front' or element.get('shade') is False else {'up':1,'down':.5,'north':.8,'south':.8,'east':.6,'west':.6}[face]
                polygons.append((sum(p[2] for p in points),crop,[(SIZE/2+p[0]*SIZE/16,SIZE/2-p[1]*SIZE/16) for p in points],shade))
        if not polygons:return None
        image=Image.new('RGBA',(SIZE,SIZE));draw=ImageDraw.Draw(image)
        for _,texture,corners,shade in sorted(polygons,key=lambda p:p[0]):
            for y in range(texture.height):
                for x in range(texture.width):
                    color=texture.getpixel((x,y))
                    if not color[3]:continue
                    points=[]
                    for a,b in [(x/texture.width,y/texture.height),((x+1)/texture.width,y/texture.height),((x+1)/texture.width,(y+1)/texture.height),(x/texture.width,(y+1)/texture.height)]:points.append(tuple(corners[0][k]*(1-a)*(1-b)+corners[1][k]*a*(1-b)+corners[2][k]*a*b+corners[3][k]*(1-a)*b for k in (0,1)))
                    draw.polygon(points,fill=tuple(round(c*shade) for c in color[:3])+(color[3],))
        return image
    def special(self,node):
        spec=node['model'];kind=spec['type'].split(':')[-1];base=copy.deepcopy(self.model(node['base']))
        if kind=='shulker_box':
            texture=self.texture('entity/shulker/'+spec.get('texture','shulker').split(':')[-1])
            return self.shulker(texture,base) if texture is not None else None
        elif kind=='chest':
            texture=self.texture('entity/chest/'+spec.get('texture','normal').split(':')[-1]);parts=[([1,0,1],[15,10,15],0,19),([1,9,1],[15,14,15],0,0),([7,7,0],[9,11,1],0,0)]
        elif kind in ('head','player_head'):
            head=spec.get('kind','player');texture=self.texture('entity/'+{'player':'player/wide/steve','skeleton':'skeleton/skeleton','wither_skeleton':'skeleton/wither_skeleton','zombie':'zombie/zombie','creeper':'creeper/creeper'}.get(head,'player/wide/steve'));parts=[([4,4,4],[12,12,12],0,0)]
            # Skull entity models face -Z; the game's special item renderer turns them around.
            base.setdefault('display',{}).setdefault('gui',{}).setdefault('rotation',[0,0,0])[1]+=180
        elif kind=='shield':
            texture=self.texture('entity/shield_base_nopattern');parts=[([2,-3,6],[14,19,7],0,0),([6,5,7],[10,11,13],26,0)]
        else:return None
        if texture is None:return None
        key='__entity_'+kind;self.specials[key]=texture;self.texture.cache_clear();base['textures']={'entity':key};base['elements']=[]
        for lo,hi,u,v in parts:
            x,y,z=[b-a for a,b in zip(lo,hi)];w,h=texture.size
            uvs={'west':[u,v+z,u+z,v+z+y],'east':[u+z+x,v+z,u+z+x+z,v+z+y],'north':[u+z,v+z,u+z+x,v+z+y],'south':[u+z+x+z,v+z,u+z+x+z+x,v+z+y],'up':[u+z,v,u+z+x,v+z],'down':[u+z+x,v,u+z+x+x,v+z]}
            base['elements'].append({'from':lo,'to':hi,'faces':{face:{'texture':'#entity','uv':[a*16/w,b*16/h,c*16/w,d*16/h]} for face,(a,b,c,d) in uvs.items()}})
        return self.render(base)

    def shulker(self,texture,model):
        # Exact vertices/UVs extracted by ExtractShulker.java from the client model's
        # getShulkerBoxTexturedModelData (no living shulker head, lid opening = 0).
        parts=json.loads(pathlib.Path(__file__).with_name('shulker-1.21.11.json').read_text())
        display=model['display']['gui'];polygons=[]
        for part in parts:
            offset=part['offset']
            for quad in part['quads']:
                points=[]
                for x,y,z,u,v in quad:
                    # Native ShulkerBoxRenderer prepareModel: translate(.5,.5,.5),
                    # scale(1,-1,-1), translate(0,-1,0), then the part's pivot.
                    p=(8+x+offset[0],24-y-offset[1],8-z-offset[2])
                    p=tuple((a-8)*s for a,s in zip(p,display['scale']))
                    for axis,angle in reversed(list(zip('xyz',display['rotation']))):p=rotate(p,axis,angle)
                    points.append(p)
                a,b,c=points[:3]
                if (b[0]-a[0])*(c[1]-b[1])-(b[1]-a[1])*(c[0]-b[0])<=0:continue
                polygons.append((sum(p[2] for p in points),quad,[(SIZE/2+p[0]*SIZE/16,SIZE/2-p[1]*SIZE/16) for p in points]))
        image=Image.new('RGBA',(SIZE,SIZE));draw=ImageDraw.Draw(image)
        for _,quad,points in sorted(polygons,key=lambda p:p[0]):
            u0,v0=quad[0][3:];du,dv=quad[1][3]-u0,quad[1][4]-v0;eu,ev=quad[3][3]-u0,quad[3][4]-v0;det=du*ev-dv*eu
            xmin=round(min(q[3] for q in quad)*texture.width);xmax=round(max(q[3] for q in quad)*texture.width)
            ymin=round(min(q[4] for q in quad)*texture.height);ymax=round(max(q[4] for q in quad)*texture.height)
            for y in range(ymin,ymax):
                for x in range(xmin,xmax):
                    color=texture.getpixel((x,y))
                    if not color[3]:continue
                    corners=[]
                    for px,py in [(x,y),(x+1,y),(x+1,y+1),(x,y+1)]:
                        u,v=px/texture.width-u0,py/texture.height-v0;a=(u*ev-v*eu)/det;b=(du*v-dv*u)/det
                        corners.append(tuple(points[0][k]+a*(points[1][k]-points[0][k])+b*(points[3][k]-points[0][k]) for k in (0,1)))
                    draw.polygon(corners,fill=color)
        return image

def main(client):
    manifest={};missing=[]
    with zipfile.ZipFile(client) as jar:
        baker=Baker(jar)
        for path in sorted(baker.names):
            if not path.startswith('assets/minecraft/items/') or not path.endswith('.json'):continue
            key=pathlib.Path(path).stem;image=baker.node(baker.read(path)['model'])
            if image is not None and image.getbbox():image.save(OUT/(key+'.png'));manifest[key]={'source':path,'size':list(image.size)}
            else:missing.append(key)
        for src,dst in [('gui/container/inventory.png','gui/inventory.png'),('gui/container/shulker_box.png','gui/shulker_box.png'),('font/ascii.png','gui/ascii.png')]:
            p=OUT.parent/dst;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(jar.read('assets/minecraft/textures/'+src))
        providers=baker.read('assets/minecraft/font/include/default.json')['providers'];chars=next(p['chars'] for p in providers if 'ascii' in p.get('file',''));(OUT.parent/'gui/font-chars.txt').write_text(''.join(chars),encoding='utf-8')
    report=ROOT/'artifacts/axir/icon-bake-report.json';report.parent.mkdir(parents=True,exist_ok=True);report.write_text(json.dumps({'icons':manifest,'unsupported_special_or_dynamic_items':missing},indent=2)+'\n')
    print(f'Vanilla inventory definitions baked: {len(manifest)}; unsupported special/dynamic: {len(missing)}')

if __name__=='__main__':main(sys.argv[1])
