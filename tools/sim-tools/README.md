# Sim tools (22 Oct 2026)

How the planner was tuned on 22 Oct. Everything runs offline against the planner's own classes
(CleanupSolver, BuildSolver) compiled together with BuildSim.java (a copy is here; it reads extra env knobs).

- `housegen.py seed out` - a random house (footprint, storeys, log frame, plank walls on cobblestone, glass panes, a door
  gap, floors with a stair well and interior stairs, gable or flat roof with overhang and eave trim) in BuildSim's
  world format (.bin + .look + .items, as lit2sim.py writes).
- `lit2sim.py in.litematic out` - a litematic as a BuildSim world (litematic.py is the NBT reader it uses).
- `twin.py plan.bin.gz out` - a "digital twin": the real world from a game plan dump (logs/minestructor-plans), with all
  the blocks still to place coded from the house's litematic world (the offset to the house is in the script). BuildSim
  on these reproduced the game's roof-stage pace (~11-12/min sim vs ~10 game) and its small plans.
- `bench.py label ENV=VAL ...` - runs BuildSim (ONE=1) over a folder of worlds (HOUSES=rh or tw2), 2 at a time, and
  appends totals to bench.csv: blocks, built, sim minutes, dirt left, cleanup minutes (TCLEAN ticks per dirt block,
  80 = the game's ~4 s measured 22 Oct), total, rates.

BuildSim env knobs used: ROUNDS=1 (material rounds), TIDY=1, TCLEAN, PC/SC/BC/CB (pillar, staircase, bridge
cost, coverage bonus), SEC/SECY (section size), KEEPSTAIRS, RATIO, ACCESS (outside walkway ring experiment), NO265/
NO268, PUDEBUG, STAIRDEBUG, TIMES.

Results (22 Oct): knob space is a plateau (+-1.5% on 24 random houses, +-3% on the 12
twins); the gains came from counting the dirt's real cost (tidy + prices) - about half the dirt for the same speed.
