import os, world, json, struct, sys
d=json.load(open(os.environ['MS_SCAFFOLD']))
KEY=sys.argv[3] if len(sys.argv)>3 else 'Nice house mk1@11,-61,-10'
T=set(tuple(map(int,s.split(','))) for s in d[KEY])
T={p for p in T if world.block(*p)[0] in ('minecraft:dirt','minecraft:grass_block')}
start=tuple(map(int, sys.argv[1].split(','))); out=sys.argv[2]
AIRISH={'minecraft:air','minecraft:cave_air','minecraft:torch','minecraft:wall_torch','minecraft:short_grass','minecraft:tall_grass'}
def code(p):
    if p[1] < -64: return 1
    if p in T: return 2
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
pts=list(T)+[start]
x0=min(p[0] for p in pts)-20; x1=max(p[0] for p in pts)+20
z0=min(p[2] for p in pts)-20; z1=max(p[2] for p in pts)+20
y0=min(p[1] for p in pts)-6; y1=max(p[1] for p in pts)+8
sx,sy,sz=x1-x0+1,y1-y0+1,z1-z0+1
cells=bytearray(sx*sy*sz)
for y in range(sy):
  for z in range(sz):
    for x in range(sx):
      cells[(y*sz+z)*sx+x]=code((x0+x,y0+y,z0+z))
with open(out,'wb') as f:
    f.write(b'MSCS'); f.write(struct.pack('>9i',sx,sy,sz,x0,y0,z0,*start)); f.write(struct.pack('>i',0)); f.write(cells)
print('dirt',len(T),'size',sx,sy,sz)
