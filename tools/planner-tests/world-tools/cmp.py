import os, lite, world, collections, json
b, r = lite.load(os.environ['MS_SCHEM'])
O = tuple(int(v) for v in os.environ.get('MS_ORIGIN', '11,-61,-10').split(','))
missing = []; wrong = []; ok = 0
for (x,y,z), s in b:
    if s[0] == 'minecraft:air': continue
    wx, wy, wz = x+O[0], y+O[1], z+O[2]
    w = world.block(wx, wy, wz)
    if w[0] == s[0]: ok += 1
    elif w[0] in ('minecraft:air','minecraft:cave_air'): missing.append(((wx,wy,wz), s[0]))
    else: wrong.append(((wx,wy,wz), s[0], w[0]))
print('ok', ok, 'missing', len(missing), 'wrong', len(wrong))
c = collections.Counter(n for _, n in missing); print('missing by type', c.most_common(20))
c2 = collections.Counter((a,bb) for _, a, bb in wrong); print('wrong', c2.most_common(20))
for m in sorted(missing, key=lambda t:(t[0][1],t[0][0],t[0][2]))[:80]: print('  miss', m)
json.dump([m[0] for m in missing], open('missing.json','w'))
