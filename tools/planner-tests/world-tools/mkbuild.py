# test input: the world round a schematic with the schematic's blocks taken out, and its regular blocks as targets.
# usage: mkbuild.py <schematic> <ox,oy,oz> <start x,y,z> <out.bin>
import world, lite, struct, sys
schem=sys.argv[1]; ox,oy,oz=map(int,sys.argv[2].split(',')); start=tuple(map(int,sys.argv[3].split(','))); out=sys.argv[4]
blocks,_=lite.load(schem)
S={(x+ox,y+oy,z+oz):(n,dict(p)) for (x,y,z),(n,p) in blocks}
xs=[p[0] for p in S]; ys=[p[1] for p in S]; zs=[p[2] for p in S]
bx0,bx1,by0,by1,bz0,bz1=min(xs),max(xs),min(ys),max(ys),min(zs),max(zs)
AIRISH={'minecraft:air','minecraft:cave_air','minecraft:torch','minecraft:wall_torch','minecraft:short_grass','minecraft:tall_grass'}
SPECIAL=('_door','ladder','torch','_pane','_fence','_wall','fence_gate','_bed','carpet','flower_pot','lantern','button','lever','pressure_plate','sign','banner','trapdoor','iron_bars','chain','_head','candle','rail')
def worldcode(p):
    if p[1] < -64: return 1
    n,props=world.block(*p); pr=dict(props)
    if n in AIRISH: return 0
    if n=='minecraft:water': return 5
    if n=='minecraft:lava': return 6
    if n.endswith('_door') or n.endswith('fence_gate'): return 3
    if n.endswith('_trapdoor'): return 0 if pr.get('open')=='true' else 1
    if n.endswith('_fence') or n.endswith('_wall'): return 4
    if (n.endswith('_slab') and pr.get('type')=='bottom') or n.endswith('_bed'): return 7
    if n.endswith('_carpet'): return 0
    if n=='minecraft:ladder': return 8
    return 1
def wantcode(n,pr):
    if n in AIRISH or n=='minecraft:air': return 0
    if any(k in n for k in SPECIAL): return -1          # placed later by the placer (specials): empty while building
    if n in ('minecraft:water','minecraft:lava'): return -1
    if n.endswith('_slab') and pr.get('type')=='bottom': return 7
    return 1
NATURAL={'minecraft:grass_block','minecraft:dirt','minecraft:stone','minecraft:sand','minecraft:gravel'}
x0,x1=bx0-8,bx1+8; y0,y1=by0-4,by1+3; z0,z1=bz0-8,bz1+8
sx,sy,sz=x1-x0+1,y1-y0+1,z1-z0+1
cells=bytearray(sx*sy*sz); targets=[]
for y in range(sy):
  for z in range(sz):
    for x in range(sx):
      p=(x0+x,y0+y,z0+z)
      c=worldcode(p)
      if p in S:
        n,pr=S[p]
        w=wantcode(n,pr)
        if n in NATURAL and p[1]==by0 and world.block(*p)[0] in NATURAL:
          pass                                   # the ground the build stands on: already there
        else:
          c=0                                    # a fresh site: the build's blocks aren't there yet
          if w>0: targets.append((p,w))
      elif c in (1,2) and world.block(*p)[0] in ('minecraft:dirt','minecraft:grass_block') and by0<p[1] and bx0-6<=p[0]<=bx1+6 and bz0-6<=p[2]<=bz1+6 and p[1]<=by1:
        # climbing dirt left round the finished build: not there on a fresh site
        if world.block(p[0],p[1]-1,p[2])[0] not in ('minecraft:stone',): c=0
      cells[(y*sz+z)*sx+x]=c
with open(out,'wb') as f:
    f.write(b'MSB1'); f.write(struct.pack('>9i',sx,sy,sz,x0,y0,z0,*start)); f.write(struct.pack('>i',len(targets)))
    for (p,w) in targets: f.write(struct.pack('>3ib',p[0],p[1],p[2],w))
    f.write(cells)
from collections import Counter
print('size',sx,sy,sz,'targets',len(targets),Counter(w for _,w in targets))
