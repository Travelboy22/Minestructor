"""Isometric renderer for MedievalHouse dumps (x y z state lines). usage: render.py dump.txt out.png [slices]

Camera elevation 22 degrees (ELEV), scale 18 for the 3D views, 14 for slices, extra colours
(mossy_stone_brick, cobblestone_stairs, oak_fence).

render.py dump.txt out.png          -> two 3D views side by side (from the back/east, and from the front/west)
render.py dump.txt out.png 1,2,5,6  -> top-down slices at those y levels (stairs show their facing as a line)
"""
import sys, math, re
from PIL import Image, ImageDraw

COL = {
    'cobblestone': (122, 122, 122), 'mossy_cobblestone': (100, 120, 90), 'stone': (128, 128, 128), 'andesite': (136, 136, 134),
    'stone_bricks': (120, 120, 120), 'cracked_stone_bricks': (112, 112, 112), 'mossy_stone_bricks': (104, 120, 96),
    'stone_brick': (118, 118, 118), 'mossy_stone_brick': (104, 120, 96), 'cobblestone_stairs': (122, 122, 122), 'oak_fence': (162, 130, 78),
    'diorite': (190, 190, 190), 'calcite': (222, 224, 220), 'white_terracotta': (210, 178, 161),
    'mud_bricks': (137, 104, 79), 'packed_mud': (142, 106, 79), 'stripped_birch_wood': (196, 176, 118), 'birch_planks': (192, 175, 121),
    'smooth_sandstone': (223, 214, 170), 'sandstone': (216, 203, 155), 'bricks': (150, 97, 83), 'brick': (150, 97, 83),
    'dark_oak_log': (60, 46, 26), 'spruce_log': (58, 37, 16), 'oak_log': (109, 85, 50), 'stripped_oak_log': (177, 144, 86),
    'stripped_spruce_log': (115, 89, 52), 'dark_oak': (66, 43, 20), 'spruce': (114, 84, 48), 'oak': (162, 130, 78),
    'dark_oak_planks': (66, 43, 20), 'spruce_planks': (114, 84, 48), 'oak_planks': (162, 130, 78),
    'deepslate_tile': (54, 54, 55), 'deepslate_tiles': (54, 54, 55), 'cobbled_deepslate': (77, 77, 80), 'mud_brick': (137, 104, 79),
    'glass_pane': (170, 210, 230), 'campfire': (230, 120, 30), 'lantern': (240, 200, 90), 'dirt_path': (148, 122, 65),
    'coarse_dirt': (119, 85, 59), 'gravel': (131, 127, 126), 'oak_leaves': (60, 120, 40), 'azalea_leaves': (90, 130, 45),
    'flowering_azalea_leaves': (150, 110, 160), 'bookshelf': (130, 90, 60), 'crafting_table': (150, 100, 60), 'furnace': (110, 110, 110),
    'smoker': (95, 85, 75), 'barrel': (140, 100, 60), 'chest': (160, 110, 40), 'wall_torch': (250, 220, 120), 'short_grass': (90, 150, 60),
}
FLOWER = (220, 60, 60)
ELEV = 22


def color(id_):
    if id_ in COL:
        return COL[id_]
    for suf in ('_stairs', '_slab', '_fence', '_trapdoor', '_door', '_pressure_plate', '_wall'):
        if id_.endswith(suf):
            base = id_[:-len(suf)]
            if base in COL:
                return COL[base]
    if id_.endswith('_bed') or id_.endswith('_carpet'):
        c = id_.rsplit('_', 1)[0]
        return {'red': (170, 40, 40), 'white': (230, 230, 230), 'brown': (110, 70, 40), 'blue': (50, 60, 160), 'green': (80, 110, 30), 'yellow': (230, 200, 50),
                'light_gray': (160, 160, 160), 'cyan': (30, 130, 140), 'orange': (230, 120, 30)}.get(c, (200, 0, 200))
    if id_.startswith('potted_') or id_ in ('poppy', 'dandelion', 'cornflower', 'azure_bluet', 'allium', 'oxeye_daisy', 'red_tulip', 'lily_of_the_valley', 'fern'):
        return FLOWER
    h = hash(id_)
    return (h & 255, (h >> 8) & 255, (h >> 16) & 255)


def parse(path):
    blocks = []
    head = ''
    for line in open(path):
        if line.startswith('#'):
            head = line.strip()
            continue
        x, y, z, st = line.split(' ', 3)
        st = st.strip()
        m = re.match(r'minecraft:([a-z_]+)(?:\[(.*)\])?', st)
        props = dict(kv.split('=') for kv in m.group(2).split(',')) if m.group(2) else {}
        blocks.append((int(x), int(y), int(z), m.group(1), props))
    return head, blocks


DIRS = ['north', 'east', 'south', 'west']


def rot_dir(d, k):
    if d not in DIRS:
        return d
    return DIRS[(DIRS.index(d) + k) % 4]


def boxes_for(id_, p):
    """boxes in unit cell coords (x0,y0,z0,x1,y1,z1)"""
    f = p.get('facing', 'north')
    if id_.endswith('_stairs'):
        top = p.get('half') == 'top'
        base = (0, 0.5, 0, 1, 1, 1) if top else (0, 0, 0, 1, 0.5, 1)
        y0, y1 = (0, 0.5) if top else (0.5, 1)
        half = {'north': (0, y0, 0, 1, y1, 0.5), 'south': (0, y0, 0.5, 1, y1, 1), 'east': (0.5, y0, 0, 1, y1, 1), 'west': (0, y0, 0, 0.5, y1, 1)}[f]
        return [base, half] if not top else [half, base]
    if id_.endswith('_slab'):
        t = p.get('type', 'bottom')
        return [(0, 0, 0, 1, 0.5, 1)] if t == 'bottom' else [(0, 0.5, 0, 1, 1, 1)] if t == 'top' else [(0, 0, 0, 1, 1, 1)]
    if id_.endswith('_fence') or id_.endswith('_pane') or id_.endswith('_wall'):
        th = 0.06 if id_.endswith('_pane') else 0.125
        hgt = 1.0
        out = [(0.5 - th, 0, 0.5 - th, 0.5 + th, hgt, 0.5 + th)]
        for d, b in (('north', (0.5 - th, 0, 0, 0.5 + th, hgt * 0.9, 0.5)), ('south', (0.5 - th, 0, 0.5, 0.5 + th, hgt * 0.9, 1)),
                     ('east', (0.5, 0, 0.5 - th, 1, hgt * 0.9, 0.5 + th)), ('west', (0, 0, 0.5 - th, 0.5, hgt * 0.9, 0.5 + th))):
            if p.get(d) in ('true', 'low', 'tall'):
                out.append(b)
        return out
    if id_.endswith('_trapdoor'):
        if p.get('open') == 'true':
            return [{'north': (0, 0, 0.81, 1, 1, 1), 'south': (0, 0, 0, 1, 1, 0.19), 'east': (0, 0, 0, 0.19, 1, 1), 'west': (0.81, 0, 0, 1, 1, 1)}[f]]
        return [(0, 0, 0, 1, 0.19, 1)]
    if id_.endswith('_door'):
        return [{'north': (0, 0, 0.81, 1, 1, 1), 'south': (0, 0, 0, 1, 1, 0.19), 'east': (0, 0, 0, 0.19, 1, 1), 'west': (0.81, 0, 0, 1, 1, 1)}[f]]
    if id_.endswith('_carpet') or id_.endswith('_pressure_plate'):
        return [(0.06, 0, 0.06, 0.94, 0.07, 0.94)]
    if id_ == 'lantern':
        return [(0.3, 0.1, 0.3, 0.7, 0.6, 0.7)]
    if id_ == 'campfire':
        return [(0, 0, 0, 1, 0.44, 1)]
    if id_.endswith('_bed'):
        return [(0, 0, 0, 1, 0.56, 1)]
    if id_ == 'chest':
        return [(0.06, 0, 0.06, 0.94, 0.88, 0.94)]
    if id_.startswith('potted_') or id_ in ('poppy', 'dandelion', 'cornflower', 'azure_bluet', 'allium', 'oxeye_daisy', 'red_tulip', 'lily_of_the_valley', 'fern', 'short_grass'):
        return [(0.3, 0, 0.3, 0.7, 0.5, 0.7)]
    if id_ in ('wall_torch', 'torch'):
        return [(0.4, 0.2, 0.4, 0.6, 0.8, 0.6)]
    return [(0, 0, 0, 1, 1, 1)]


def render(blocks, out, k, scale=18):
    # rotate view by k quarter turns: (x, z) -> rotated so we look from a different corner
    rb = []
    for x, y, z, id_, p in blocks:
        for _ in range(k):
            x, z = -z, x
        q = dict(p)
        for key in ('facing',):
            if key in q:
                q[key] = rot_dir(q[key], k)
        conn = {d: p.get(d) for d in DIRS if d in p}
        for d, v in conn.items():
            q[rot_dir(d, k)] = v
        rb.append((x, y, z, id_, q))
    elev = math.radians(ELEV)
    ca = math.cos(math.pi / 4)

    def proj(x, y, z):
        return ((x - z) * ca * scale, ((x + z) * ca * math.sin(elev) - y * math.cos(elev)) * scale)
    pts = [proj(x, y, z) for x, y, z, _, _ in rb] + [proj(x + 1, y + 1, z + 1) for x, y, z, _, _ in rb] + [proj(x, y + 1, z + 1) for x, y, z, _, _ in rb] + [proj(x + 1, y, z) for x, y, z, _, _ in rb]
    minx = min(p[0] for p in pts) - 10
    miny = min(p[1] for p in pts) - 10
    W = int(max(p[0] for p in pts) - minx + 20)
    H = int(max(p[1] for p in pts) - miny + 20)
    img = Image.new('RGB', (W, H), (186, 214, 238))
    dr = ImageDraw.Draw(img)
    items = []
    for x, y, z, id_, p in rb:
        bx = boxes_for(id_, p)
        for i, (x0, y0, z0, x1, y1, z1) in enumerate(bx):
            items.append(((x + z + (x0 + x1 + z0 + z1) / 4.0), y + y0, i, x + x0, y + y0, z + z0, x + x1, y + y1, z + z1, color(id_), id_))
    items.sort(key=lambda t: (t[0], t[1], t[2]))
    for _, _, _, x0, y0, z0, x1, y1, z1, c, id_ in items:
        def P(a, b, cc):
            px, py = proj(a, b, cc)
            return (px - minx, py - miny)
        top = [P(x0, y1, z0), P(x1, y1, z0), P(x1, y1, z1), P(x0, y1, z1)]
        east = [P(x1, y0, z0), P(x1, y0, z1), P(x1, y1, z1), P(x1, y1, z0)]
        south = [P(x0, y0, z1), P(x1, y0, z1), P(x1, y1, z1), P(x0, y1, z1)]
        line = tuple(max(0, int(v * 0.55)) for v in c)
        dr.polygon(south, fill=tuple(int(v * 0.68) for v in c), outline=line)
        dr.polygon(east, fill=tuple(int(v * 0.84) for v in c), outline=line)
        dr.polygon(top, fill=c, outline=line)
    img.save(out)


def slices(blocks, out, levels, scale=14):
    xs = [b[0] for b in blocks]
    zs = [b[2] for b in blocks]
    mnx, mxx, mnz, mxz = min(xs), max(xs), min(zs), max(zs)
    W = (mxx - mnx + 1) * scale
    H = (mxz - mnz + 1) * scale
    img = Image.new('RGB', ((W + 10) * len(levels), H + 10), (255, 255, 255))
    dr = ImageDraw.Draw(img)
    by = {}
    for x, y, z, id_, p in blocks:
        by[(x, y, z)] = (id_, p)
    for i, lv in enumerate(levels):
        ox = i * (W + 10)
        for x in range(mnx, mxx + 1):
            for z in range(mnz, mxz + 1):
                b = by.get((x, lv, z))
                if not b:
                    b2 = by.get((x, lv - 1, z))
                    c = tuple(int(v * 0.5 + 127) for v in color(b2[0])) if b2 else (255, 255, 255)
                else:
                    c = color(b[0])
                px, pz = ox + (x - mnx) * scale, (z - mnz) * scale
                dr.rectangle([px, pz, px + scale - 1, pz + scale - 1], fill=c)
                if b and b[0].endswith('_stairs'):
                    f = b[1].get('facing')
                    cx, cz = px + scale / 2, pz + scale / 2
                    dx, dz = {'north': (0, -1), 'south': (0, 1), 'east': (1, 0), 'west': (-1, 0)}[f]
                    dr.line([cx, cz, cx + dx * scale / 2.2, cz + dz * scale / 2.2], fill=(0, 0, 0))
    img.save(out)


if __name__ == '__main__':
    head, blocks = parse(sys.argv[1])
    print(head)
    out = sys.argv[2]
    if len(sys.argv) > 3:
        slices(blocks, out, [int(v) for v in sys.argv[3].split(',')])
    else:
        imgs = []
        for k in (0, 2):
            render(blocks, out + '.tmp%d.png' % k, k)
            imgs.append(Image.open(out + '.tmp%d.png' % k))
        W = sum(i.width for i in imgs)
        H = max(i.height for i in imgs)
        big = Image.new('RGB', (W, H), (186, 214, 238))
        x = 0
        for i in imgs:
            big.paste(i, (x, 0))
            x += i.width
        big.save(out)
