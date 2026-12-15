"""Close-up render of part of a house dump.

usage: crop.py dump.txt out.png VIEW [x0,x1,z0,z1] [SCALE=26]
  VIEW: 0 = from the south-east (back and east side), 2 = from the north-west (front and west side)
"""
import sys
sys.path.insert(0, '.')
from render import parse, render

head, blocks = parse(sys.argv[1])
k = int(sys.argv[3])
if len(sys.argv) > 4:
    x0, x1, z0, z1 = map(int, sys.argv[4].split(','))
    blocks = [b for b in blocks if x0 <= b[0] <= x1 and z0 <= b[2] <= z1]
render(blocks, sys.argv[2], k, scale=int(sys.argv[5]) if len(sys.argv) > 5 else 26)
