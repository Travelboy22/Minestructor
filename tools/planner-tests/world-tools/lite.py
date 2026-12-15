import nbt, gzip
def load(path):
    r = nbt.root(gzip.decompress(open(path,'rb').read()))
    out = []
    for name, reg in r['Regions'].items():
        pos = reg['Position']; size = reg['Size']
        sx, sy, sz = size['x'], size['y'], size['z']
        px, py, pz = pos['x'], pos['y'], pos['z']
        # negative sizes: region extends the other way
        minx = px + (sx + 1 if sx < 0 else 0); miny = py + (sy + 1 if sy < 0 else 0); minz = pz + (sz + 1 if sz < 0 else 0)
        ax, ay, az = abs(sx), abs(sy), abs(sz)
        pal = [(p['Name'], tuple(sorted(p.get('Properties', {}).items()))) for p in reg['BlockStatePalette']]
        bits = max(2, (len(pal) - 1).bit_length())
        longs = [l & 0xFFFFFFFFFFFFFFFF for l in reg['BlockStates']]
        mask = (1 << bits) - 1
        vol = ax * ay * az
        for i in range(vol):
            start = i * bits; li = start >> 6; off = start & 63
            v = longs[li] >> off
            if off + bits > 64: v |= longs[li + 1] << (64 - off)
            v &= mask
            x = i % ax; z = (i // ax) % az; y = i // (ax * az)
            out.append(((minx + x, miny + y, minz + z), pal[v]))
        print('region', name, 'pos', (px,py,pz), 'size', (sx,sy,sz), 'min', (minx,miny,minz))
    return out, r
