import nbt, math, os
R=os.environ.get('MS_REGION', 'run/saves/WORLD/dimensions/minecraft/overworld/region') + '/'
_cache = {}
def _chunk(cx, cz):
    k = (cx, cz)
    if k in _cache: return _cache[k]
    path = R + 'r.%d.%d.mca' % (cx >> 5, cz >> 5)
    secs = {}
    if os.path.exists(path):
        c = nbt.chunk(path, cx, cz)
        if c:
            for s in c['sections']:
                bs = s.get('block_states')
                if not bs: continue
                pal = [(p['Name'], tuple(sorted(p.get('Properties', {}).items()))) for p in bs['palette']]
                data = bs.get('data')
                secs[s['Y']] = (pal, data)
    _cache[k] = secs
    return secs
def block(x, y, z):
    secs = _chunk(x >> 4, z >> 4)
    s = secs.get(y >> 4)
    if s is None: return ('minecraft:air', ())
    pal, data = s
    if data is None or len(pal) == 1: return pal[0]
    bits = max(4, (len(pal) - 1).bit_length())
    per = 64 // bits
    i = ((y & 15) * 16 + (z & 15)) * 16 + (x & 15)
    l = data[i // per] & 0xFFFFFFFFFFFFFFFF
    v = (l >> ((i % per) * bits)) & ((1 << bits) - 1)
    return pal[v]
