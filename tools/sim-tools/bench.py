"""bench.py label [ENV=VAL ...] : runs BuildSim (ONE=1) over the random houses rh/h*.bin, 2 at a time, and appends a line
to bench.csv: label, env, houses, blocks, built, sim min, dirt left, cleanup min, total min, rate incl cleanup, failures."""
import os, re, subprocess, sys, concurrent.futures as cf, glob, time
S = os.path.dirname(os.path.abspath(__file__))
label = sys.argv[1]
env = dict(os.environ, ONE='1', NO248='1')
for kv in sys.argv[2:]:
    k, v = kv.split('=', 1)
    env[k] = v
houses = sorted(glob.glob(os.path.join(S, os.environ.get('HOUSES', 'rh') + '/h*.bin')), key=lambda p: int(re.findall(r'h(\d+)', p)[-1]))
cp = os.path.join(S, 'st6', env.get('CP', 'out10'))
pat = re.compile(r'blocks\s+(\d+) \| built\s+(\d+) left\s+(\d+) .*?\|\s+([\d.]+) min .*? dirt left\s+(\d+) \(\+\s*([\d.]+) min\) =\s+([\d.]+) min.*\| (OK|FAIL)')
def one(h):
    try:
        out = subprocess.run(['java', '-cp', cp, 'net.travelboy.minestructor.bot.BuildSim', h], env=env, capture_output=True, text=True, timeout=600).stdout
    except subprocess.TimeoutExpired:
        return h, None
    for l in out.split('\n'):
        m = pat.search(l)
        if m:
            return h, tuple(float(x) for x in m.groups()[:7]) + (m.group(8),)
    return h, None
t0 = time.time()
res = []
with cf.ThreadPoolExecutor(int(os.environ.get('PAR', '2'))) as ex:
    for h, r in ex.map(one, houses):
        res.append((h, r))
ok = [r for h, r in res if r]
fails = sum(1 for h, r in res if not r or r[7] != 'OK')
B = sum(r[0] for r in ok); built = sum(r[1] for r in ok); m = sum(r[3] for r in ok); dl = sum(r[4] for r in ok); cm = sum(r[5] for r in ok); tm = sum(r[6] for r in ok)
line = f"{label},{' '.join(sys.argv[2:])},{len(res)},{B:.0f},{built:.0f},{m:.1f},{dl:.0f},{cm:.1f},{tm:.1f},{B/tm if tm else 0:.2f},{B/m if m else 0:.2f},{fails},{time.time()-t0:.0f}s"
print(line)
with open(os.path.join(S, 'bench.csv'), 'a') as f:
    f.write(line + '\n')
if os.environ.get('PER'):
    for h, r in res:
        print(' ', os.path.basename(h), r)
