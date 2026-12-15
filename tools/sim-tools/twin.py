"""twin.py dump.bin.gz out_prefix : a BuildSim world from a game plan dump (the real world as the bot saw it) with every
block still to place (the section's and the later ones) coded from house1 (sim = game + (63, 64, -37))."""
import gzip, struct, sys
S='/tmp/claude-0/-home-claude/648bc90c-b519-5b67-a20a-6eae8571de9a/scratchpad'
d = gzip.open(sys.argv[1]).read(); p = 0
def ri():
    global p; v = struct.unpack('>i', d[p:p+4])[0]; p += 4; return v
def rb():
    global p; v = d[p]; p += 1; return v
mg = d[:4]; p = 4
sx, sy, sz, x0, y0, z0 = [ri() for _ in range(6)]
st = (ri(), ri(), ri())
nt = ri(); T = []
for i in range(nt):
    x, y, z = ri(), ri(), ri(); c = rb(); l = rb() if mg == b'MSB3' else 0; T.append((x, y, z))
cells = bytearray(d[p:p+sx*sy*sz]); p += sx*sy*sz
nb = ri(); p += 12*nb
nl = ri(); L = []
for i in range(nl):
    L.append((ri(), ri(), ri()))
# house1 targets by game position
b = open(S + '/world2/house1.bin', 'rb').read(); q = 4 + 36
n = struct.unpack('>i', b[q:q+4])[0]; q += 4
items = open(S + '/world2/house1.items').read().split('\n'); look = open(S + '/world2/house1.look', 'rb').read()
H = {}
for i in range(n):
    x, y, z, c = struct.unpack('>iiib', b[q:q+13]); q += 13
    H[(x - 63, y - 64, z + 37)] = (c, look[i], items[i])
targets = []; miss = 0
for (x, y, z) in T + L:
    h = H.get((x, y, z))
    if h is None:
        miss += 1; continue
    X, Y, Z = x - x0, y - y0, z - z0
    if not (0 <= X < sx and 0 <= Y < sy and 0 <= Z < sz):
        miss += 1; continue
    targets.append((X, Y, Z, h[0], h[1], h[2]))
out = sys.argv[2]
with open(out + '.bin', 'wb') as f:
    f.write(b'MSL1')
    for v in (sx, sy, sz, 0, 0, 0, st[0] - x0, st[1] - y0, st[2] - z0):
        f.write(struct.pack('>i', v))
    f.write(struct.pack('>i', len(targets)))
    for t in targets:
        f.write(struct.pack('>iiib', t[0], t[1], t[2], t[3]))
    f.write(bytes(cells))
open(out + '.look', 'wb').write(bytes(t[4] for t in targets))
open(out + '.items', 'w').write('\n'.join(t[5] for t in targets) + '\n')
dirt = sum(1 for c in cells if c == 2)
print(f'{out}: {len(targets)} targets ({miss} not in house1 or outside the box), dirt in world {dirt}, start {st}')
