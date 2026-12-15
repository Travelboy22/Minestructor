"""Random houses for BuildSim (.bin + .look + .items, the lit2sim.py format).

usage: housegen.py seed out_prefix

Each seed gives a different house: footprint, storeys, storey height, a log frame (corner posts, sometimes beams), plank
walls on a cobblestone foundation, glass-pane windows, a door gap, plank floors with a stair well and an interior
staircase (1 or 2 wide, straight, rising along x or z), and a roof: gable (stairs both sides, top-half stairs under the
eaves, overhang 0-1, a slab or full ridge, plank gable ends) or flat (slabs). Codes and look rules as lit2sim.py.
"""
import random
import struct
import sys

AIR, SOLID, DIRT, DOOR, FENCE, HALF = 0, 1, 2, 3, 4, 7
N, E, S, W = 1, 2, 3, 4
BOTTOM, TOP = 8, 16
AX, AY, AZ = 32, 64, 96


def gen(seed):
    rnd = random.Random(seed)
    w = rnd.randint(7, 17)        # x size
    d = rnd.randint(7, 13)        # z size
    floors = rnd.choice([1, 2, 2, 2, 3])
    h = rnd.choice([4, 4, 5])     # storey height (floor to floor)
    wood = rnd.choice(['oak', 'spruce', 'dark_oak', 'birch'])
    trim = rnd.choice(['oak', 'spruce', 'dark_oak'])
    blocks = {}                   # (x, y, z) -> (code, look, item)

    def put(x, y, z, code, look, item):
        blocks[(x, y, z)] = (code, look, 'minecraft:' + item)

    def rem(x, y, z):
        blocks.pop((x, y, z), None)

    # Foundation / ground floor (y 0).
    for x in range(w):
        for z in range(d):
            put(x, 0, z, SOLID, 0, 'cobblestone')
    top = floors * h               # y of the top of the walls (the roof starts above)
    frame_beams = rnd.random() < 0.6
    for f in range(floors):
        y0 = f * h
        for y in range(y0 + 1, y0 + h + 1):
            for x in range(w):
                for z in range(d):
                    edge = x in (0, w - 1) or z in (0, d - 1)
                    if not edge:
                        continue
                    corner = x in (0, w - 1) and z in (0, d - 1)
                    if corner:
                        put(x, y, z, SOLID, AY, trim + '_log')
                    elif y == y0 + h and frame_beams:
                        put(x, y, z, SOLID, AX if z in (0, d - 1) else AZ, trim + '_log')
                    else:
                        put(x, y, z, SOLID, 0, wood + '_planks' if y > 1 or f > 0 else 'cobblestone')
        # Upper floor (the floor of storey f+1), not over the stair well.
        if f < floors - 1:
            for x in range(1, w - 1):
                for z in range(1, d - 1):
                    put(x, y0 + h, z, SOLID, 0, wood + '_planks')
        # Windows: on each wall, a few panes at heights 2-3 of the storey.
        for side in range(4):
            length = w if side < 2 else d
            for k in range(rnd.randint(0, max(1, length // 4))):
                c = rnd.randint(2, length - 3)
                ww = rnd.choice([1, 1, 2])
                for dc in range(ww):
                    for dy in (2, 3) if h >= 5 or rnd.random() < 0.5 else (2,):
                        y = y0 + dy
                        cc = min(length - 2, c + dc)
                        if side == 0:
                            p = (cc, y, 0)
                        elif side == 1:
                            p = (cc, y, d - 1)
                        elif side == 2:
                            p = (0, y, cc)
                        else:
                            p = (w - 1, y, cc)
                        if p in blocks and blocks[p][2].endswith('planks'):
                            put(*p, FENCE, 0, 'glass_pane')
    # A door gap on the ground floor (doors are the placer's).
    dx = rnd.randint(2, w - 3)
    rem(dx, 1, 0)
    rem(dx, 2, 0)
    # Interior staircases between storeys: straight, 1-2 wide, along x or z, with the well cut out of the floor above.
    for f in range(floors - 1):
        y0 = f * h
        along_x = rnd.random() < 0.5 and w - 2 >= h + 2 or d - 2 < h + 2
        width = rnd.choice([1, 2])
        steps = h                          # from y0+1 up to y0+h (the step at y0+h is in the floor above)
        if along_x:
            if w - 2 < steps + 1:
                continue
            sx0 = rnd.randint(1, w - 2 - steps)
            sz0 = rnd.randint(1, max(1, d - 2 - width))
            for i in range(steps):
                for k in range(width):
                    x, y, z = sx0 + i, y0 + 1 + i, sz0 + k
                    put(x, y, z, SOLID, E | BOTTOM, trim + '_stairs')
                    for yy in range(y + 1, y + 4):  # headroom: cut the floor above
                        if yy == y0 + h:
                            rem(x, yy, z)
        else:
            if d - 2 < steps + 1:
                continue
            sz0 = rnd.randint(1, d - 2 - steps)
            sx0 = rnd.randint(1, max(1, w - 2 - width))
            for i in range(steps):
                for k in range(width):
                    x, y, z = sx0 + k, y0 + 1 + i, sz0 + i
                    put(x, y, z, SOLID, S | BOTTOM, trim + '_stairs')
                    for yy in range(y + 1, y + 4):
                        if yy == y0 + h:
                            rem(x, yy, z)
    # Roof.
    kind = rnd.choice(['gable', 'gable', 'gable', 'flat'])
    over = rnd.choice([0, 1, 1])
    if kind == 'flat':
        for x in range(-over, w + over):
            for z in range(-over, d + over):
                put(x, top + 1, z, HALF, BOTTOM, wood + '_slab')
    else:
        ridge_x = w >= d           # ridge runs along the longer side
        span = d if ridge_x else w  # the sides the stairs climb from
        length = w if ridge_x else d
        k = 0
        while True:
            lo, hi = -over + k, span - 1 + over - k
            y = top + 1 + k
            if lo > hi:
                break
            for a in range(-over, length + over):
                if lo == hi:
                    p = (a, y, lo) if ridge_x else (lo, y, a)
                    put(*p, HALF, BOTTOM, wood + '_slab')
                    continue
                # stairs: rising toward the ridge
                if ridge_x:
                    put(a, y, lo, SOLID, S | BOTTOM, wood + '_stairs')
                    put(a, y, hi, SOLID, N | BOTTOM, wood + '_stairs')
                else:
                    put(lo, y, a, SOLID, E | BOTTOM, wood + '_stairs')
                    put(hi, y, a, SOLID, W | BOTTOM, wood + '_stairs')
            # gable ends: planks inside the triangle under this roof row
            for c in range(lo + 1, hi):
                for a in (0, length - 1):
                    p = (a, y, c) if ridge_x else (c, y, a)
                    if p not in blocks:
                        put(*p, SOLID, 0, wood + '_planks')
            # top-half stairs under the overhanging first row (eave trim)
            if k == 0 and over > 0:
                for a in range(-over, length + over):
                    if ridge_x:
                        put(a, y - 1, lo, SOLID, N | TOP, wood + '_stairs')
                        put(a, y - 1, hi, SOLID, S | TOP, wood + '_stairs')
                    else:
                        put(lo, y - 1, a, SOLID, W | TOP, wood + '_stairs')
                        put(hi, y - 1, a, SOLID, E | TOP, wood + '_stairs')
            k += 1
    return blocks


def write(blocks, out, margin=8, below=3):
    xs = [k[0] for k in blocks]
    ys = [k[1] for k in blocks]
    zs = [k[2] for k in blocks]
    mnx, mny, mnz = min(xs), min(ys), min(zs)
    sx = max(xs) - mnx + 1 + 2 * margin
    sz = max(zs) - mnz + 1 + 2 * margin
    sy = max(ys) - mny + 1 + below + 5
    gyy = below - 1                # grid y of the ground top layer; the house's y 0 sits at grid y `below`
    g = bytearray(sx * sy * sz)

    def idx(x, y, z):
        return (y * sz + z) * sx + x

    for x in range(sx):
        for z in range(sz):
            for y in range(0, gyy + 1):
                g[idx(x, y, z)] = SOLID
    targets = []
    for (x, y, z), (code, look, item) in sorted(blocks.items(), key=lambda kv: (kv[0][1], kv[0][2], kv[0][0])):
        targets.append((x - mnx + margin, y - mny + below, z - mnz + margin, code, look, item))
    start = (1, gyy + 1, 1)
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
    return len(targets), (sx, sy, sz)


if __name__ == '__main__':
    seed = int(sys.argv[1])
    n, size = write(gen(seed), sys.argv[2])
    print('seed %d: %d blocks, grid %s' % (seed, n, size))
