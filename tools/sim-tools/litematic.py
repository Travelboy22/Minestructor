"""Minimal litematic reader: gzipped NBT, regions with BlockStatePalette + packed BlockStates longs.

read(path) -> list of regions: dict(name, size=(sx,sy,sz) (abs), pos, blocks) where blocks maps (x,y,z) -> "id[props]"
for every non-air block, coordinates relative to the region's min corner.
"""
import gzip
import struct
import sys


def _nbt(buf, i, tag):
    if tag == 1:
        return struct.unpack_from('>b', buf, i)[0], i + 1
    if tag == 2:
        return struct.unpack_from('>h', buf, i)[0], i + 2
    if tag == 3:
        return struct.unpack_from('>i', buf, i)[0], i + 4
    if tag == 4:
        return struct.unpack_from('>q', buf, i)[0], i + 8
    if tag == 5:
        return struct.unpack_from('>f', buf, i)[0], i + 4
    if tag == 6:
        return struct.unpack_from('>d', buf, i)[0], i + 8
    if tag == 7:
        n = struct.unpack_from('>i', buf, i)[0]
        return buf[i + 4:i + 4 + n], i + 4 + n
    if tag == 8:
        n = struct.unpack_from('>H', buf, i)[0]
        return buf[i + 2:i + 2 + n].decode('utf-8', 'replace'), i + 2 + n
    if tag == 9:
        t = buf[i]
        n = struct.unpack_from('>i', buf, i + 1)[0]
        i += 5
        out = []
        for _ in range(n):
            v, i = _nbt(buf, i, t)
            out.append(v)
        return out, i
    if tag == 10:
        d = {}
        while True:
            t = buf[i]
            i += 1
            if t == 0:
                return d, i
            n = struct.unpack_from('>H', buf, i)[0]
            name = buf[i + 2:i + 2 + n].decode('utf-8', 'replace')
            i += 2 + n
            d[name], i = _nbt(buf, i, t)
    if tag == 11:
        n = struct.unpack_from('>i', buf, i)[0]
        return list(struct.unpack_from('>%di' % n, buf, i + 4)), i + 4 + 4 * n
    if tag == 12:
        n = struct.unpack_from('>i', buf, i)[0]
        return list(struct.unpack_from('>%dq' % n, buf, i + 4)), i + 4 + 8 * n
    raise ValueError('tag %d' % tag)


def load(path):
    buf = gzip.open(path, 'rb').read()
    assert buf[0] == 10
    n = struct.unpack_from('>H', buf, 1)[0]
    root, _ = _nbt(buf, 3 + n, 10)
    return root


def state_name(entry):
    name = entry['Name']
    props = entry.get('Properties')
    if props:
        name += '[' + ','.join('%s=%s' % (k, props[k]) for k in sorted(props)) + ']'
    return name


def read(path):
    root = load(path)
    out = []
    for rname, reg in root['Regions'].items():
        size = (reg['Size']['x'], reg['Size']['y'], reg['Size']['z'])
        pos = (reg['Position']['x'], reg['Position']['y'], reg['Position']['z'])
        sx, sy, sz = (abs(v) for v in size)
        palette = [state_name(e) for e in reg['BlockStatePalette']]
        longs = [v & 0xFFFFFFFFFFFFFFFF for v in reg['BlockStates']]
        bits = max(2, (len(palette) - 1).bit_length())
        mask = (1 << bits) - 1
        blocks = {}
        vol = sx * sy * sz
        for idx in range(vol):
            start = idx * bits
            li, off = start >> 6, start & 63
            v = longs[li] >> off
            if off + bits > 64:
                v |= longs[li + 1] << (64 - off)
            v &= mask
            st = palette[v]
            if st in ('minecraft:air', 'minecraft:cave_air', 'minecraft:void_air'):
                continue
            x = idx % sx
            z = (idx // sx) % sz
            y = idx // (sx * sz)
            blocks[(x, y, z)] = st
        # min corner of the region in schematic space (negative sizes extend backwards)
        mn = tuple(p + (s + 1 if s < 0 else 0) for p, s in zip(pos, size))
        out.append(dict(name=rname, size=(sx, sy, sz), pos=mn, blocks=blocks))
    return out


if __name__ == '__main__':
    from collections import Counter
    for r in read(sys.argv[1]):
        c = Counter(s.split('[')[0] for s in r['blocks'].values())
        print(r['name'], r['size'], len(r['blocks']), 'blocks')
        for k, v in c.most_common(25):
            print('  %5d %s' % (v, k))
