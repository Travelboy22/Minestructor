#!/usr/bin/env python3
"""summarise logs/minestructor-steps.csv: time by step kind, per-unit costs for the simulator, placer phases.
usage: steps.py minestructor-steps.csv [since 'YYYY-MM-DD HH:MM:SS']"""
import csv, sys, collections, statistics as st
rows=[r for r in csv.DictReader(open(sys.argv[1], errors='replace'))]
if len(sys.argv)>2: rows=[r for r in rows if r['time']>=sys.argv[2]]
if not rows: print('no rows'); sys.exit()
print('from', rows[0]['time'], 'to', rows[-1]['time'], len(rows), 'rows')
by=collections.defaultdict(list)
for r in rows:
    if r['source']=='runner': by[r['kind']].append(r)
tot=sum(int(r['ticks']) for r in rows if r['source']=='runner')
print('\nplanner steps (ticks; seconds = ticks/20):')
for k,v in sorted(by.items(), key=lambda kv:-sum(int(r['ticks']) for r in kv[1])):
    t=[int(r['ticks']) for r in v]; ok=sum(r['ok']=='1' for r in v); sz=[int(r['size']) for r in v]
    line=f"  {k:8s} n {len(v):4d} ok {ok:4d}  total {sum(t)/20/60:6.1f} min  median {st.median(t):6.1f}  mean {st.mean(t):6.1f}"
    if k in ('WALK','PILLAR') and sum(sz)>0:
        okv=[(int(r['ticks']),int(r['size'])) for r in v if r['ok']=='1' and int(r['size'])>0]
        if len(okv)>3:
            # least squares ticks = a + b*size
            xs=[s for _,s in okv]; ys=[t for t,_ in okv]; mx=st.mean(xs); my=st.mean(ys)
            b=sum((x-mx)*(y-my) for x,y in zip(xs,ys))/max(1e-9,sum((x-mx)**2 for x in xs)); a=my-b*mx
            line+=f"  fit: {a:.1f} + {b:.1f}/block"
    print(line)
print(f"  all planner steps {tot/20/60:.1f} min")
pl=[r for r in rows if r['source']=='placer']
if pl:
    print('\nplacer blocks by label:')
    lab=collections.defaultdict(list)
    for r in pl: lab[r['kind']].append(r)
    for k,v in lab.items():
        t=[int(r['ticks']) for r in v]; ok=sum(r['ok']=='1' for r in v)
        ph=collections.Counter()
        for r in v:
            for part in r['detail'].split(' '):
                if ':' in part:
                    a,b=part.rsplit(':',1)
                    if b.isdigit(): ph[a]+=int(b)
        tp=sum(ph.values()) or 1
        print(f"  {k:28s} n {len(v):4d} ok {ok:4d} total {sum(t)/1200:6.1f} min median {st.median(t):6.1f} ticks | " + ' '.join(f"{a} {100*b/tp:.0f}%" for a,b in ph.most_common(6)))
    print('\nslowest placer blocks:')
    for r in sorted(pl, key=lambda r:-int(r['ticks']))[:8]:
        print('  ', r['time'][11:19], r['kind'], r['x'], r['y'], r['z'], r['ticks'], 'ok' if r['ok']=='1' else 'FAIL', r['detail'][:150])
