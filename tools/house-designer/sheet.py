"""Contact sheet of several generated houses.

Runs HouseDump for each seed (needs the compiled classes in ./out), renders one view of each, and tiles them 4 across.
usage: sheet.py out.png SEED,SEED,... [VIEW=2] [SCALE=9]
"""
import sys, subprocess
sys.path.insert(0, '.')
from render import parse, render
from PIL import Image, ImageDraw

seeds = [int(s) for s in sys.argv[2].split(',')]
k = int(sys.argv[3]) if len(sys.argv) > 3 else 2
scale = int(sys.argv[4]) if len(sys.argv) > 4 else 9
imgs = []
for sd in seeds:
    subprocess.run(['java', '-cp', 'out', 'net.travelboy.minestructor.bot.HouseDump', str(sd), 'out/s%d.txt' % sd, '30'], capture_output=True)
    head, bl = parse('out/s%d.txt' % sd)
    render(bl, 'img/_t.png', k, scale)
    im = Image.open('img/_t.png').copy()
    d = ImageDraw.Draw(im)
    d.text((4, 4), str(sd), fill=(0, 0, 0))
    imgs.append(im)
    print(sd, head)
cols = 4
rows = (len(imgs) + cols - 1) // cols
cw = max(i.width for i in imgs)
ch = max(i.height for i in imgs)
big = Image.new('RGB', (cw * cols, ch * rows), (186, 214, 238))
for i, im in enumerate(imgs):
    big.paste(im, ((i % cols) * cw, (i // cols) * ch))
big.save(sys.argv[1])
