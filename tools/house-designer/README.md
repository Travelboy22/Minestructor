# House designer tools

Offline tools for `src/main/java/net/travelboy/minestructor/bot/MedievalHouse.java` (the medieval house designer behind the Random house button). `MedievalHouse` has no Minecraft classes on purpose, so it can be compiled and run alone and its houses judged from pictures. That's how it was developed: design, render, look, adjust, repeat.

## Files

- `HouseDump.java` - designs one house (`MedievalHouse.design(seed, candidates, null, null)`) and writes `x y z blockstate` lines with a `#` header (description, block count, anchor, milliseconds).
- `HouseStress.java` - designs N houses with a fake bumpy terrain; prints failures, block-count range and how often each feature appears. (Not to be confused with the planner tests' `Stress.java`.)
- `render.py` - isometric renderer (Pillow): two views side by side (from behind/east, and from the front/west), camera 22 degrees up, block colours approximating the textures, stairs/slabs/fences/panes/doors/trapdoors/carpets drawn as their real shapes. With a third argument it draws top-down floor slices instead (stairs show their facing as a line).
- `crop.py` - a close-up of part of a house.
- `sheet.py` - a contact sheet of many seeds, 4 across.
- `logo.py` - the CurseForge logo.

## Use (any JDK 21+, Python 3 with Pillow), from this folder

    mkdir -p work/src work/out work/img
    cp ../../src/main/java/net/travelboy/minestructor/bot/MedievalHouse.java *.java work/src/ && cp *.py work/
    cd work
    javac -d out src/*.java
    java -cp out net.travelboy.minestructor.bot.HouseStress 300            # sanity: 0 failures expected
    java -cp out net.travelboy.minestructor.bot.HouseDump 112 out/h.txt 48 # one house, best of 48 designs
    python3 render.py out/h.txt img/h.png                                  # look at it
    python3 render.py out/h.txt img/h_floors.png 1,2,3,5,6,7               # floor slices (pick y levels)
    python3 crop.py out/h.txt img/front.png 2 -6,20,-6,3 26                # front close-up
    python3 sheet.py img/sheet.png 11,12,13,14,15,16,17,18 2 9             # eight houses at once
    python3 logo.py out/h.txt 10 img/logo                                  # the logo (house 112, cut at y 10)

A seed gives the same house only while `MedievalHouse.java` is unchanged.

## What the renders taught

- Top-down 30-degree views make the roof swallow everything; a lower camera (22 degrees) is closer to what a player sees.
- First versions were too busy: posts every 3 blocks, mid rails, shutters and flower boxes on every window. Now posts every 4-5, mid rails on 30% of houses, shutters on ~60% of windows, boxes on ~40%.
- Dormers had to be drawn on their own (3-high front wall, window 2 high, 45-degree roof back into the main slope, cheek walls, the main roof opened behind) - folding them into the generic roof code made lumps.
- Walls and roofs are separate schemes (8 walls x 5 roofs) so houses don't all share the same brown roof; low-contrast pairings are avoided.
- The score favoured wings too much (almost every house had one); feature bonuses were reduced and "taste" randomness raised so simple houses still appear.
