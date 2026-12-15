# test input: the click rules (BuildSolver.look) of a build file's targets, from its schematic.
# usage: mklook.py <build.bin> <schematic> <ox,oy,oz>   -> writes <build>.look (one byte per target)
import struct, lite, sys
from collections import Counter
f=open(sys.argv[1],'rb').read()
n=struct.unpack('>i',f[40:44])[0]
T=[struct.unpack('>3ib',f[44+i*13:57+i*13]) for i in range(n)]
blocks,_=lite.load(sys.argv[2]); ox,oy,oz=map(int,sys.argv[3].split(','))
B={p:(nm,dict(pr)) for p,(nm,pr) in blocks}
FAC={'north':1,'east':2,'south':3,'west':4}; AX={'x':32,'y':64,'z':96}
looks=bytearray(); cnt=Counter()
for t in T:
  nm,pr=B[(t[0]-ox,t[1]-oy,t[2]-oz)]
  v=0
  if nm.endswith('_stairs'): v=FAC[pr['facing']] | (8 if pr['half']=='bottom' else 16)
  elif nm.endswith('_slab'): v=8 if pr['type']=='bottom' else (16 if pr['type']=='top' else 0)
  elif 'axis' in pr and pr['axis'] in AX: v=AX[pr['axis']]
  looks.append(v); cnt[v and nm.split(':')[1]]+=1
open(sys.argv[1].replace('.bin','.look'),'wb').write(looks)
print(cnt.most_common(12))
