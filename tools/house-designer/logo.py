"""Minestructor logo: a generated medieval house, half built, the rest as a blue schematic ghost; a grass island; a pixel
wordmark. usage: logo.py dump.txt cut_y out_prefix

The shipped logo was made with:
    java -cp out net.travelboy.minestructor.bot.HouseDump 112 out/L112.txt 48
    python3 logo.py out/L112.txt 10 img/logo      ->  img/logo_1024.png, logo_512.png, logo_400.png
(House 112 = "a two-storey dark oak and white plaster house" with dormers, a chimney and a stone ground floor.
Seeds only reproduce the same house while MedievalHouse.java is unchanged.)
"""
import sys, math, random
sys.path.insert(0, '.')
from render import parse, boxes_for, color
from PIL import Image, ImageDraw, ImageFilter

N = 1024
random.seed(7)
head, blocks = parse(sys.argv[1])
CUT = int(sys.argv[2])
OUT = sys.argv[3]

# keep the house: drop the path, the lantern post and anything far out
found = [(x, z) for x, y, z, i, p in blocks if y == 0 and ('stone' in i or 'cobble' in i or 'andesite' in i or 'planks' in i)]
fx0, fx1 = min(a for a, _ in found), max(a for a, _ in found)
fz0, fz1 = min(b for _, b in found), max(b for _, b in found)
keep = []
for x, y, z, i, p in blocks:
    if i in ('dirt_path', 'coarse_dirt', 'gravel'):
        continue
    if y <= 2 and (x < fx0 - 1 or x > fx1 + 1 or z < fz0 - 2 or z > fz1 + 1) and i != 'campfire' and 'stone' not in i and 'brick' not in i:
        continue
    if i == 'lantern' and p.get('hanging') == 'false':
        continue
    keep.append((x, y, z, i, p))
blocks = keep

# the grass island under it
gx0, gx1, gz0, gz1 = fx0 - 2, fx1 + 2, fz0 - 3, fz1 + 2
occupied = {(x, y, z) for x, y, z, _, _ in blocks}
for x in range(gx0, gx1 + 1):
    for z in range(gz0, gz1 + 1):
        # round the corners a little
        if (x in (gx0, gx1)) and (z in (gz0, gz1)):
            continue
        if (x, -1, z) not in occupied:
            blocks.append((x, -1, z, 'grass_block', {}))
        for y in (-2, -3):
            if (x, y, z) not in occupied and (x in (gx0, gx1) or z in (gz0, gz1) or x in (gx0 + 1, gx1 - 1) or z in (gz0 + 1, gz1 - 1)):
                blocks.append((x, y, z, 'dirt' if y == -2 else 'stone_layer', {}))
# a path to the door
dx = min((x for x, y, z, i, p in blocks if i.endswith('_door')), default=(fx0 + fx1) // 2)
for z in range(gz0, fz0 - 1):
    for k, (x, y, zz, i, p) in enumerate(blocks):
        if x == dx and zz == z and y == -1 and i == 'grass_block':
            blocks[k] = (x, y, zz, 'dirt_path', {})

EXTRA = {'grass_block': (95, 159, 53), 'dirt': (134, 96, 67), 'stone_layer': (112, 112, 112)}


def col(i):
    return EXTRA.get(i) or color(i)


# projection (classic 30° view, looking from the north-west so the front shows)
ELEV = math.radians(30)
ca = math.cos(math.pi / 4)
rot = 2  # view from the front
rb = []
DIRS = ['north', 'east', 'south', 'west']
for x, y, z, i, p in blocks:
    for _ in range(rot):
        x, z = -z, x
    q = dict(p)
    if 'facing' in q and q['facing'] in DIRS:
        q['facing'] = DIRS[(DIRS.index(q['facing']) + rot) % 4]
    for d in DIRS:
        if d in p:
            q[DIRS[(DIRS.index(d) + rot) % 4]] = p[d]
    rb.append((x, y, z, i, q))


def proj(x, y, z, s):
    return ((x - z) * ca * s, ((x + z) * ca * math.sin(ELEV) - y * math.cos(ELEV)) * s)


# scale to fit the upper part of the square
xs, ys = [], []
for x, y, z, i, p in rb:
    for cx, cy, cz in ((x, y, z), (x + 1, y + 1, z + 1), (x, y + 1, z + 1), (x + 1, y, z), (x + 1, y + 1, z), (x, y + 1, z)):
        a, b = proj(cx, cy, cz, 1)
        xs.append(a)
        ys.append(b)
w0, h0 = max(xs) - min(xs), max(ys) - min(ys)
scale = min(N * 0.9 / w0, N * 0.70 / h0)
ox = (N - w0 * scale) / 2 - min(xs) * scale
oy = N * 0.06 - min(ys) * scale


def P(x, y, z):
    a, b = proj(x, y, z, scale)
    return (a + ox, b + oy)


# which blocks are still to build: above the cut, and a ragged edge at the cut
def ghost(x, y, z, i):
    if y > CUT:
        return True
    if y == CUT:
        return random.random() < 0.55
    return False


# only the outer shell of the ghost: blocks touching the outside air (flood fill from the box edge)
mnx, mxx = min(b[0] for b in rb) - 1, max(b[0] for b in rb) + 1
mny, mxy = min(b[1] for b in rb) - 1, max(b[1] for b in rb) + 1
mnz, mxz = min(b[2] for b in rb) - 1, max(b[2] for b in rb) + 1
solidset = {(x, y, z) for x, y, z, i, p in rb if not (i.endswith('_pane') or i.endswith('_fence') or i.endswith('_trapdoor') or i in ('lantern',))}
outside = set()
stack = [(mnx, mxy, mnz)]
while stack:
    c = stack.pop()
    if c in outside or c in solidset:
        continue
    x, y, z = c
    if not (mnx <= x <= mxx and mny <= y <= mxy and mnz <= z <= mxz):
        continue
    outside.add(c)
    stack.extend([(x + 1, y, z), (x - 1, y, z), (x, y + 1, z), (x, y - 1, z), (x, y, z + 1), (x, y, z - 1)])


def shell(x, y, z):
    return any(n in outside for n in ((x + 1, y, z), (x - 1, y, z), (x, y + 1, z), (x, y - 1, z), (x, y, z + 1), (x, y, z - 1)))


items = []
for x, y, z, i, p in rb:
    g = ghost(x, y, z, i)
    if g and not shell(x, y, z):
        continue
    for k, (x0, y0, z0, x1, y1, z1) in enumerate(boxes_for(i, p)):
        items.append(((x + z + (x0 + x1 + z0 + z1) / 4.0), y + y0, k, x + x0, y + y0, z + z0, x + x1, y + y1, z + z1, col(i), i, g))
items.sort(key=lambda t: (t[0], t[1], t[2]))

# background: a sky with a soft sun, inside a rounded square
bg = Image.new('RGB', (N, N))
top, bot = (98, 170, 232), (214, 236, 252)
for yy in range(N):
    t = yy / (N - 1)
    c = tuple(int(top[k] * (1 - t) + bot[k] * t) for k in range(3))
    ImageDraw.Draw(bg).line([(0, yy), (N, yy)], fill=c)
glow = Image.new('L', (N, N), 0)
ImageDraw.Draw(glow).ellipse([N * 0.55, N * 0.02, N * 1.05, N * 0.52], fill=150)
glow = glow.filter(ImageFilter.GaussianBlur(70))
bg = Image.composite(Image.new('RGB', (N, N), (255, 244, 205)), bg, glow)
# a few soft clouds
cl = Image.new('L', (N, N), 0)
cd = ImageDraw.Draw(cl)
for cx, cy, r in ((150, 170, 60), (220, 150, 75), (300, 175, 55), (760, 300, 50), (830, 285, 65), (890, 305, 45)):
    cd.ellipse([cx - r, cy - r * 0.6, cx + r, cy + r * 0.6], fill=170)
cl = cl.filter(ImageFilter.GaussianBlur(14))
bg = Image.composite(Image.new('RGB', (N, N), (255, 255, 255)), bg, cl)
img = bg.convert('RGBA')

solid = Image.new('RGBA', (N, N), (0, 0, 0, 0))
ghostL = Image.new('RGBA', (N, N), (0, 0, 0, 0))
ds, dg = ImageDraw.Draw(solid), ImageDraw.Draw(ghostL)
for _, _, _, x0, y0, z0, x1, y1, z1, c, i, g in items:
    topf = [P(x0, y1, z0), P(x1, y1, z0), P(x1, y1, z1), P(x0, y1, z1)]
    east = [P(x1, y0, z0), P(x1, y0, z1), P(x1, y1, z1), P(x1, y1, z0)]
    south = [P(x0, y0, z1), P(x1, y0, z1), P(x1, y1, z1), P(x0, y1, z1)]
    if g:
        dg.polygon(south, fill=(70, 150, 220, 255), outline=(200, 240, 255, 255))
        dg.polygon(east, fill=(90, 175, 240, 255), outline=(200, 240, 255, 255))
        dg.polygon(topf, fill=(140, 215, 255, 255), outline=(225, 248, 255, 255))
    else:
        line = tuple(max(0, int(v * 0.5)) for v in c) + (255,)
        if i == 'grass_block':
            ds.polygon(south, fill=(122, 86, 60, 255), outline=(70, 50, 35, 255))
            ds.polygon(east, fill=(140, 100, 70, 255), outline=(70, 50, 35, 255))
            # the green lip
            ds.polygon([P(x0, y1 - 0.2, z1), P(x1, y1 - 0.2, z1), P(x1, y1, z1), P(x0, y1, z1)], fill=(80, 140, 45, 255))
            ds.polygon([P(x1, y1 - 0.2, z0), P(x1, y1 - 0.2, z1), P(x1, y1, z1), P(x1, y1, z0)], fill=(90, 150, 50, 255))
            ds.polygon(topf, fill=c + (255,), outline=(70, 120, 40, 255))
            continue
        ds.polygon(south, fill=tuple(int(v * 0.66) for v in c) + (255,), outline=line)
        ds.polygon(east, fill=tuple(int(v * 0.83) for v in c) + (255,), outline=line)
        ds.polygon(topf, fill=c + (255,), outline=line)

# a soft shadow under the island
sh = Image.new('L', (N, N), 0)
ImageDraw.Draw(sh).ellipse([N * 0.14, N * 0.66, N * 0.86, N * 0.79], fill=90)
sh = sh.filter(ImageFilter.GaussianBlur(30))
img = Image.composite(Image.new('RGBA', (N, N), (40, 60, 90, 255)), img, sh)

img.alpha_composite(solid)
# the schematic ghost: see-through, with a faint glow
a = ghostL.split()[3].point(lambda v: int(v * 0.55))
ghostL.putalpha(a)
glowg = ghostL.filter(ImageFilter.GaussianBlur(6))
img.alpha_composite(glowg)
img.alpha_composite(ghostL)

# the wordmark: a blocky pixel font
FONT = {
    'M': ['10001', '11011', '10101', '10101', '10001', '10001', '10001'],
    'I': ['11111', '00100', '00100', '00100', '00100', '00100', '11111'],
    'N': ['10001', '11001', '10101', '10011', '10001', '10001', '10001'],
    'E': ['11111', '10000', '10000', '11110', '10000', '10000', '11111'],
    'S': ['01111', '10000', '10000', '01110', '00001', '00001', '11110'],
    'T': ['11111', '00100', '00100', '00100', '00100', '00100', '00100'],
    'R': ['11110', '10001', '10001', '11110', '10100', '10010', '10001'],
    'U': ['10001', '10001', '10001', '10001', '10001', '10001', '01110'],
    'C': ['01111', '10000', '10000', '10000', '10000', '10000', '01111'],
    'O': ['01110', '10001', '10001', '10001', '10001', '10001', '01110'],
}
word = 'MINESTRUCTOR'
cell = 12
tw = (len(word) * 6 - 1) * cell
tx, ty = (N - tw) // 2, int(N * 0.815)
td = ImageDraw.Draw(img)
# a dark band behind it
band = Image.new('RGBA', (N, N), (0, 0, 0, 0))
ImageDraw.Draw(band).rounded_rectangle([tx - 34, ty - 26, tx + tw + 34, ty + 7 * cell + 26], radius=26, fill=(28, 22, 18, 210))
img.alpha_composite(band)
for pass_ in ('shadow', 'face'):
    for li, ch in enumerate(word):
        for ry, row in enumerate(FONT[ch]):
            for rx, bit in enumerate(row):
                if bit != '1':
                    continue
                x0 = tx + (li * 6 + rx) * cell
                y0 = ty + ry * cell
                if pass_ == 'shadow':
                    td.rectangle([x0 + 4, y0 + 5, x0 + cell + 3, y0 + cell + 4], fill=(0, 0, 0, 255))
                else:
                    # gold block with a bevel, warmer toward the bottom
                    t = ry / 6
                    base = (int(255 - 25 * t), int(214 - 70 * t), int(92 - 50 * t))
                    td.rectangle([x0, y0, x0 + cell - 1, y0 + cell - 1], fill=base)
                    td.rectangle([x0, y0, x0 + cell - 1, y0 + 2], fill=tuple(min(255, v + 40) for v in base))
                    td.rectangle([x0, y0, x0 + 2, y0 + cell - 1], fill=tuple(min(255, v + 25) for v in base))
                    td.rectangle([x0, y0 + cell - 3, x0 + cell - 1, y0 + cell - 1], fill=tuple(int(v * 0.7) for v in base))

# round the corners of the square
mask = Image.new('L', (N, N), 0)
ImageDraw.Draw(mask).rounded_rectangle([0, 0, N - 1, N - 1], radius=110, fill=255)
final = Image.new('RGBA', (N, N), (0, 0, 0, 0))
final.paste(img, (0, 0), mask)
final.save(OUT + '_1024.png')
final.resize((512, 512), Image.LANCZOS).save(OUT + '_512.png')
final.resize((400, 400), Image.LANCZOS).save(OUT + '_400.png')
print('ok', head)
