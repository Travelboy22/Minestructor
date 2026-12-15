import os, world, json, sys
d=json.load(open(os.environ['MS_SCAFFOLD']))
T=set(tuple(map(int,s.split(','))) for s in d[os.environ.get('MS_KEY', 'Nice house mk1@11,-61,-10')])
x0,x1,z0,z1,y0,y1=map(int,sys.argv[1:7])
def ch(p):
    if p in T and world.block(*p)[0] in ('minecraft:dirt','minecraft:grass_block'): return '#'
    n,pr=world.block(*p); n=n[10:]; pr=dict(pr)
    if n in ('air','cave_air'): return '.'
    if 'torch' in n: return 't'
    if n.endswith('door'): return 'D'
    if n.endswith('trapdoor'): return 'T' if pr.get('open')!='true' else 'o'
    if n.endswith('fence'): return 'f'
    if n.endswith('slab'): return 's' if pr.get('type')=='bottom' else ('S' if pr.get('type')=='top' else 'B')
    if n.endswith('stairs'): return {'north':'^','south':'v','east':'>','west':'<'}[pr['facing']] if pr.get('half')=='bottom' else 'u'
    if n=='glass_pane': return 'g'
    if n=='ladder': return 'H'
    if n in ('dirt','grass_block'): return 'd'
    if n.endswith('log'): return 'L'
    if n.endswith('planks'): return 'P'
    return 'X'
for y in range(y1,y0-1,-1):
    print('y=%d   x %d..%d (rows z %d..%d)'%(y,x0,x1,z0,z1))
    for z in range(z0,z1+1):
        print('%4d '%z+''.join(ch((x,y,z)) for x in range(x0,x1+1)))
