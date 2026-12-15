# Cleanup and build solver tests

Offline tests for `bot/CleanupSolver.java` (plain Java, no Minecraft needed). They run the solver on a grid
and **replay every step with an independent checker** (`SolverTest.verify`): the bot must be standing where a
break happens, the block must be dirt, in reach and in sight, walks must be walkable, pillar columns free, no
fall over 3 blocks, and at the end no dirt may be left (pillar blocks included) except what the solver
reported as left out.

## Run (any JDK 21+), from this folder

`stub/BotConfig.java` stands in for the one game setting the build planner reads (`TIDY=0` turns tidy dirt off).

    mkdir -p /tmp/cs/src/net/travelboy/minestructor/bot /tmp/cs/out
    cp ../../src/main/java/net/travelboy/minestructor/bot/CleanupSolver.java ../../src/main/java/net/travelboy/minestructor/bot/BuildSolver.java *.java stub/BotConfig.java /tmp/cs/src/net/travelboy/minestructor/bot/
    javac -d /tmp/cs/out /tmp/cs/src/net/travelboy/minestructor/bot/*.java
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.SolverTest          # named scenarios
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.Stress              # 60 random worlds
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.Stress 112          # one world, with the solver's debug output
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.Stress2 1000 1300   # 300 random worlds, random start spots
    gunzip -k real-house-446.bin.gz
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.Real real-house-446.bin            # the user's real house
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.Real real-house-446.bin debug x s  # + decisions, left-out blocks, steps
    java -cp /tmp/cs/out net.travelboy.minestructor.bot.Replan real-house-446.bin 1        # plan, do part, plan again (like the runner)

## Real worlds (`world-tools`, Python 3, no packages needed)

`real-house-446.bin` is the user's real house: copied out of the save, 446 climbing-dirt blocks up to
36 high around a tower. The same file format is what `CleanupRunner.dump` writes in game
(`cleanup-snapshot-0..2.bin` in the world's Minestructor folder, the last three plans): "MSC2" (or the older "MSCS"), size, origin,
the bot's spot, blocked spots, the bot's own pillars (MSC2 only), then one byte per block (CleanupSolver codes, 7 = half block).

To make one from a save yourself (copy the world's `region` folder, the world's `scaffold.json` from
`config/minestructor/worlds/...`, and the schematic):

    export MS_REGION=.../saves/<world>/dimensions/minecraft/overworld/region
    export MS_SCAFFOLD=.../config/minestructor/worlds/<world>/scaffold.json
    export MS_SCHEM=".../schematics/<file>.litematic" MS_ORIGIN=11,-61,-10      # for cmp.py only
    python3 mkgrid.py <x,y,z of the bot> out.bin ["<placement>@<x>,<y>,<z>"]    # the planner's grid
    python3 slice.py x0 x1 z0 z1 y0 y1                                          # text maps (# = climbing dirt)
    python3 cmp.py                                                              # world vs schematic: what's missing/wrong

`nbt.py` reads NBT and Anvil region files, `world.py` looks up blocks in the save, `lite.py` reads a litematic.

## Results

The real house is cleared completely (all 446 blocks, no pillar remnants) from every start tried: the ground, inside
the house, on a roof, and up where the bot once got stuck, in about 4 to 5 s. The replanning test clears it too. Every
named scenario is cleared (the closed room is reported), as are the boxed-in snapshot and the ladder room, and 60 of
60 and 300 of 300 random worlds. Reach and sight are checked from the crouched eye (1.27), as the bot breaks crouched.
The rules are in `CleanupSolver`'s class comment.

## Current state (checked 14 Dec 2026)

- **Cleanup solver: all pass.** `SolverTest` every scenario, `Stress` 60 of 60, `Stress2` 300 of 300, `Real` (the real
  house, all 446 blocks removed) and `Replan`.
- **Build planner: the replay checker is out of date.** `BuildTest` and `BuildSim` stop with faults such as "break
  (x,y,z) isn't under the feet at ...". The checker below was written before the planner learned to take temporary
  dirt down beside and below the bot (dirt steps down, tidy dirt), so it reports those moves as faults. The same
  faults come out of the original sources, so they are not a porting problem, and in-game builds run fine. Bringing
  the checker up to date with the planner's current moves is the next job for these tools; until then treat
  BuildTest and BuildSim results as informational. (`TIDY=0` makes fewer of them fail.)

## Build planner

`BuildTest` runs `BuildSolver` (the build planner, which extends `CleanupSolver`) on named scenarios and replays
every step independently: walks are real moves, every block goes onto an empty target spot from the spot the bot is
on, with something to place against, in reach and in sight (`canPlaceFrom`, crouched eye), pillars go up a free
column that crosses no target, riding down only breaks the bot's own dirt under its feet (drops of at most 3), and at
the end every target is built or reported as left for the placer.

    java -cp /tmp/cs/out net.travelboy.minestructor.bot.BuildTest                              # named scenarios
    gunzip -k nice-house-build.bin.gz
    java -Xss64m -cp /tmp/cs/out net.travelboy.minestructor.bot.BuildTest nice-house-build.bin  # the real house from scratch

`nice-house-build.bin` ("MSB1": size, origin, start, targets with codes, cells) is the user's world round the Nice
house with the house's blocks taken out and its regular blocks as targets (`world-tools/mkbuild.py`).

Results: hut, two storeys with no stairs, a 15-long wall, a 15x11 house with a stepped gable roof (110 temporary
supports), closed boxes (bot outside and inside), a slab floor: all built; three houses 843 of 845; a solid 3x3x15
tower 130 of 135; the real house 3913 of 3924 (~11 s). Every plan replays without a fault and ends with the bot able
to walk home.

### Sections and interruptions

`BuildSim` runs the build the way the game does: a section at a time (the lowest two unfinished layers of an 8x8 patch,
the current one first, else the nearest), the rest of the build as "later" blocks, the bot's pillars handed from plan
to plan, and with interruptions on, a third of the plans cut off at a random step (night, eating, a fight, the
player) and planned again from where the bot stopped. Every step is replayed and checked, and the bot must be able to
get home at every cut.

    java -Xss64m -cp /tmp/cs/out net.travelboy.minestructor.bot.BuildSim                        # named, with and without cut-offs
    java -Xss64m -cp /tmp/cs/out net.travelboy.minestructor.bot.BuildSim nice-house-build.bin   # the real house
    java -Xss64m -cp /tmp/cs/out net.travelboy.minestructor.bot.BuildSim random 0 300           # 300 random settlements

Results: every named scenario all built (the stepped roof 449 of 451 with cut-offs); the real house 3820 of 3924 in
sections, 3777 with 82 cut-offs; 300 random settlements with cut-offs: no faults, 251 built completely.

## Replaying a plan from the game

When the build planner leaves blocks out in the game, it saves exactly what it saw to
`logs/minestructor-plans/plan-*.bin.gz` in the game folder (format "MSB3", or the older "MSB2"; see `BuildRunner.dump`). Dumps are only written while `BuildRunner.DEV_DUMPS` is on.
`Replay.java` runs the planner on such a file the same way the game did and prints why each block was left out:

    java -cp out net.travelboy.minestructor.bot.Replay plan-20261021-003055-1.bin.gz [debug]

`debug` prints the planner's step-by-step trace. It also replays every planned step on its own copy of
the world with `BuildSim`'s checks (reach, sight, the click rules, pillars, falls) and says whether the bot can get
home at the end ("Checked: every step OK, can get home"). In "MSB3" plans each target also has
its click rule byte (`BuildSolver.look`: stair facing and half, slab half, log axis); both formats are read.

## Click rules and the clock

`world-tools/mklook.py build.bin schematic.litematic ox,oy,oz` writes `build.look` next to a build file: each target's
click rule from the schematic (stairs: facing + half, slabs: half, logs: axis). `BuildSim build.bin` uses it when it's
there (set `NOLOOK=1` to leave it out) and checks every placement against it. For the Nice house the origin is
`11,-61,-10`.

`BuildSim` keeps a clock: game ticks per step (`T_WALK`, `T_PILLAR`, `T_BUILD`... at the top of the file), with
`TIMES=1` it prints the time by kind, and every report line ends with the minutes and blocks a minute. The values
come from the game's step log (`logs/minestructor-steps.csv`, `StepLog`); `world-tools/steps.py` sums that file up by kind, fits ticks per block for walks and pillars, and shows where the placer's time goes
per block.
