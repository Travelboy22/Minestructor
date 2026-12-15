"""litematic -> BuildSim world (.bin + .look + .items).

Codes follow CleanupPlan.wantCode: fences/panes/walls/gates/bars -> FENCE, bottom slab -> HALF, other collision blocks ->
SOLID; doors, ladders, trapdoors and no-collision blocks (torches, carpets, flowers...) are left out (the game's planner
leaves them to the placer). grass_block/dirt of the schematic are the ground (already there, like the game's 4196).
Look rules as BuildRunner.lookRule: stairs facing (N1 E2 S3 W4) + half (BOTTOM 8 / TOP 16), slab half, axis x32 y64 z96.

usage: lit2sim.py in.litematic out_prefix [margin]
"""
import struct
import sys
from collections import Counter

sys.path.insert(0, __file__.rsplit('/', 1)[0])
import litematic

AIR, SOLID, DIRT, DOOR, FENCE, HALF = 0, 1, 2, 3, 4, 7
SKIP_WORDS = ('door', 'ladder', 'trapdoor', 'torch', 'carpet', 'button', 'pressure_plate', 'sign', 'banner', 'flower',
              'sapling', 'lantern', 'rail', 'redstone', 'lever', 'tripwire', 'vine', 'grass', 'fern', 'bed', 'water', 'lava',
              'snow', 'item_frame', 'painting', 'head', 'skull', 'candle', 'cobweb', 'chain', 'end_rod')
FENCE_WORDS = ('fence', 'wall', 'glass_pane', 'iron_bars', 'pane')
GROUND = ('minecraft:grass_block', 'minecraft:dirt', 'minecraft:coarse_dirt', 'minecraft:podzol')


def props(state):
    if '[' not in state:
        return state, {}
    name, rest = state.split('[', 1)
    return name, dict(kv.split('=') for kv in rest.rstrip(']').split(','))


def code_and_look(state):
    name, p = props(state)
    short = name.split(':')[1]
    if name in GROUND:
        return 'ground', 0
    if short.endswith('_wall') or any(w in short for w in FENCE_WORDS):
        if 'wall_torch' not in short and 'wall_sign' not in short and 'wall_banner' not in short and 'wall_head' not in short:
            return FENCE, 0
    if any(w in short for w in SKIP_WORDS) and short not in ('grass_block',):
        return None, 0
    look = 0
    code = SOLID
    if short.endswith('_stairs'):
        look = {'north': 1, 'east': 2, 'south': 3, 'west': 4}[p['facing']] | (8 if p['half'] == 'bottom' else 16)
    elif short.endswith('_slab'):
        t = p.get('type', 'bottom')
        look = 8 if t == 'bottom' else 16 if t == 'top' else 0
        code = HALF if t == 'bottom' else SOLID
    elif 'axis' in p:
        look = {'x': 32, 'y': 64, 'z': 96}[p['axis']]
    return code, look


def item_of(state):
    name = props(state)[0]
    return name


def convert(path, out, margin=10):
    regions = litematic.read(path)
    blocks = {}
    for r in regions:
        ox, oy, oz = r['pos']
        for (x, y, z), st in r['blocks'].items():
            blocks[(x + ox, y + oy, z + oz)] = st
    xs = [k[0] for k in blocks]
    ys = [k[1] for k in blocks]
    zs = [k[2] for k in blocks]
    mnx, mny, mnz = min(xs), min(ys), min(zs)
    ground_ys = Counter(k[1] for k, s in blocks.items() if s.split('[')[0] in GROUND)
    gy = ground_ys.most_common(1)[0][0] if ground_ys else mny - 1  # schematic y of the ground layer
    below = 3
    sx = max(xs) - mnx + 1 + 2 * margin
    sz = max(zs) - mnz + 1 + 2 * margin
    gyy = gy - mny + below  # grid y of the ground top layer
    sy = max(ys) - mny + 1 + below + 4
    g = bytearray(sx * sy * sz)

    def idx(x, y, z):
        return (y * sz + z) * sx + x

    for x in range(sx):
        for z in range(sz):
            for y in range(0, gyy + 1):
                g[idx(x, y, z)] = SOLID
    targets = []
    skipped = Counter()
    for (x, y, z), st in blocks.items():
        X, Y, Z = x - mnx + margin, y - mny + below, z - mnz + margin
        code, look = code_and_look(st)
        if code == 'ground':
            g[idx(X, Y, Z)] = SOLID
            continue
        if code is None:
            skipped[st.split('[')[0]] += 1
            continue
        if Y <= gyy:
            g[idx(X, Y, Z)] = AIR  # a build block in the ground layer: dug out first in the game; here just empty
        targets.append((X, Y, Z, code, look, item_of(st)))
    start = (0, gyy + 1, 0)
    with open(out + '.bin', 'wb') as f:
        f.write(b'MSL1')
        for v in (sx, sy, sz, 0, 0, 0) + start:
            f.write(struct.pack('>i', v))
        f.write(struct.pack('>i', len(targets)))
        for t in targets:
            f.write(struct.pack('>iiib', t[0], t[1], t[2], t[3]))
        f.write(bytes(g))
    with open(out + '.look', 'wb') as f:
        f.write(bytes(t[4] for t in targets))
    with open(out + '.items', 'w') as f:
        for t in targets:
            f.write(t[5] + '\n')
    print('%s: %d targets, grid %dx%dx%d, ground at grid y %d; skipped %d (%s)' % (out, len(targets), sx, sy, sz, gyy,
          sum(skipped.values()), ', '.join('%s %d' % (k.split(':')[1], v) for k, v in skipped.most_common(6))))


if __name__ == '__main__':
    convert(sys.argv[1], sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 10)
