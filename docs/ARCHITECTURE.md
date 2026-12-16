# Minestructor: architecture, internals and porting guide

This document explains what every part of Minestructor does, how and why, so the mod can be updated to new
Minecraft / NeoForge / Baritone / Forgematica versions and extended with new systems. Every Java class also
has a detailed class comment (start with `MinestructorClient`). **Keep both up to date when changing code**
(see "Documentation conventions" at the end).

---

## 1. What Minestructor is

Minestructor is a **client-only** NeoForge mod that turns the local player into a
builder/survival bot by bridging three things:

| Piece | Role | Version built against |
|---|---|---|
| Minecraft / NeoForge | the game | MC 26.1.2, NeoForge 26.1.2.130, Java 25 |
| Baritone (cabaletta, API jar) | pathfinding, mining/clearing, its schematic builder | `baritone-api-neoforge-1.18.0.jar` |
| Forgematica (Litematica port) + MaFgLib | schematic placements, the "schematic world", material cache | `forgematica-0.5.1+mc26.1.2`, `mafglib-0.5.6+mc26.1.2` (needs FoxifiedClassTweaker 0.1.2) |

Main features:

* **Construction**: builds the selected Litematica placement in survival or creative. Fetches materials from
  storage chests, plans dirt access stairs, lets Baritone place regular blocks, places tricky blocks itself
  with exact orientation, rescues blocks about to be walled in, eats, defends itself, cleans up scaffolding.
* **Survival base**: a marked 3D base area with base chests (contents remembered), workstations, farms and a
  mine entrance, all stored per world and per dimension.
* **Survival jobs**: check chests, smelt (split across several free furnaces), craft (with sub-crafts, via
  the recipe book), farm (harvest/replant/repeat), mine (strip, tunnel, or Baritone ore finder).
* **Defence**: notices hostile mobs (including archers aiming from afar), fights, flees, or digs an
  emergency shelter, then hands control back.
* **Project mode**: give it a schematic placement and a base, and it plays survival by itself until the
  schematic is built: gathers wood/sand/etc., mines, farms, hunts, smelts, crafts (also locked recipes, by
  hand), makes tools and armour, keeps food, sleeps or stays safe at night, lights the base,
  defends itself, respawns and recovers its items, and builds the schematic in rounds (§8).

Standing design constraints (from the user, keep honouring them):

1. **Smooth, non-jittery camera and UI.** The user is sensitive to flashing/jittery motion (seizure risk).
   All turning goes through `SmoothLook` (or the eased `Guardian.trackLook`); Baritone's camera is either
   still or smoothed (`BaritoneProfile`); the HUD has no animation or flashing.
2. **Legit interaction.** Only click block faces that are visible and within vanilla reach, looking at the
   exact point being clicked; no placing through walls; no instant snaps.
3. **No anti-cheat evasion.** The mod does not try to disguise itself. The Baritone "ore finder" is x-ray-like
   and the UI says so.
4. **Never get in the player's way.** Wait while the player has a screen open (typing in chat, inventory);
   never touch chests/items not registered; restore the player's own Baritone settings afterwards.
5. **Everything per world/server.** No data carries over between saves or servers.

---

## 2. Build setup

* Plain NeoForge ModDevGradle project: mod id `minestructor`, Java package `net.travelboy.minestructor`. The entry
  point `MinestructorMod` is a client-dist `@Mod` whose constructor calls `MinestructorClient.init(modEventBus)`;
  everything else is in `net.travelboy.minestructor.bot`, plus six client mixins in `net.travelboy.minestructor.mixin`.
* Versions are in `gradle.properties` (Minecraft, NeoForge, Forgematica, MaFgLib, Foxified Class Tweaker). Forgematica,
  MaFgLib and Foxified Class Tweaker come from Modrinth's Maven; the Baritone API jar is in `libs/` because it is not
  on any Maven. All are `compileOnly` + `runtimeOnly`: the mod jar bundles none of them.
* Language file: `assets/minestructor/lang/en_us.json` (key mapping names). All other UI text is in the screens.
* Build: `./gradlew build` (JDK 25). Run: `./gradlew runClient`. Logs: `run/logs/latest.log`, the bot's journal
  `run/logs/minestructor.log`. Per-world data: `run/config/minestructor/worlds/`.
* Offline planner tests and the simulator tools are in `tools/planner-tests` and `tools/sim-tools` (plain Java and
  Python, not part of the jar); see their READMEs.

Harmless log lines you will see: Baritone "settings file not found, resetting" (first start), the
nether-pathfinder native-access warning, Litematica "Waking up threads", MaLiLib "Failed to load config file" on the
very first start.

---

## 3. Source map

Every class starts with a long comment (what, how, why, porting notes); this is the short version.

### Entry points and plumbing

| File | Lines | What it does |
|---|---:|---|
| `MinestructorMod.java` | 30 | The mod entry point (client dist only): calls MinestructorClient.init. |
| `bot/package-info.java` | 17 | Package-level notes for the bot package (jspecify null-marked). |
| `bot/MinestructorClient.java` | 186 | Client-side entry point: registers key mappings, HUD layers and event listeners, and runs every subsystem once per client tick in a fixed order. |
| `bot/WorldStore.java` | 211 | Which world the player is in, and where that world's Minestructor data lives. |
| `bot/BotConfig.java` | 622 | All Minestructor settings, kept separately for every world and server in config/minestructor/worlds//settings.properties (see WorldStore). Lifecycle Game start: #load() sets the defaults (no world yet). |
| `bot/UserActivity.java` | 44 | Whether the real player is using a screen right now (typing in chat, in a menu, in their inventory). Why it exists The bot opens chests, furnaces and crafting tables by right-clicking them. |
| `bot/MouseFree.java` | 120 | "Free mouse" mode: gives the player their mouse back while the bot keeps working, so they can use other programs (key K, rebindable in Controls). |
| `bot/SmoothLook.java` | 198 | Turns the player's camera gently and precisely: speeds up gradually, slows down as it gets close, and finishes exactly on target (no stopping short). |
| `bot/MenuClicker.java` | 343 | Clicks in an open container window at a steady, human pace, from a queue. Also holds the inventory helpers the survival jobs share. Why a queue Sending many container clicks in one tick looks robotic, can desync the client's view of the window, and on some servers trips rate limits. |
| `bot/BlockVisit.java` | 209 | Walks to a block (chest, furnace, crafting table...), turns smoothly to a visible part of it, right-clicks it like a player and waits for its window to open. |
| `bot/BaritoneProfile.java` | 590 | Applies Minestructor's calm, server-friendly Baritone settings while the bot runs, and puts the player's own Baritone settings back when it stops. How Baritone settings are global mutable objects (Settings.Setting#value). |
| `bot/LitematicaGuard.java` | 67 | Makes sure Litematica (and MaLiLib) actually set themselves up at game start. What Once, on the first client tick (the title screen), checks MaLiLib's config manager for the "litematica" and "malilib" config handlers. |
| `bot/LogQuiet.java` | 58 | Turns off one noisy debug logger that isn't ours. What Once, on the first client tick, sets the Fabric-API networking loggers (ClientPlayNetworkAddon for and its three siblings) to INFO, so their per-packet DEBUG lines stop. Warnings and errors from them still show. |
| `bot/LoopWatch.java` | 83 | Notices the bot walking round in a small circle without getting anywhere. What #feed is called every tick with a progress number (blocks placed, say). |
| `bot/Journal.java` | 128 | The bot's own log: what it decided, why, and how each thing ended (). Why Feature request: "it should really have a robust logging system so you can know what went wrong and where". An overnight run stopped building at 2:49 am and stood idle until 7. |
| `bot/StepLog.java` | 148 | How long every building step takes, for tuning and for the simulator's clock (). Why Test feedback: "keep working and making that simulator good so you can figure out how to make this a really efficient and fast builder, cause 2 blocks a minute is awful". |
| `bot/Hotbar.java` | 101 | Which hotbar slot an item from the main inventory goes into: no fixed slots for tools, food or blocks, just a rotation, so the hotbar holds whatever was used most recently. What #bring moves an inventory slot onto the hotbar and returns the hotbar index. |
| `bot/ToolManager.java` | 208 | Makes sure the right tool is on the hotbar before anything gets broken: a shovel for dirt, a pickaxe for stone, a diamond (or better) pickaxe for obsidian, and so on. |
| `bot/MovementSafety.java` | 78 | Two small movement safeguards while the bot works. Auto-jump off Vanilla's "Auto-Jump" option makes the client jump by itself whenever the player walks into a step. |
| `bot/Unstick.java` | 130 | Getting out of a spot it can't walk out of (). |
| `bot/EscapeCheck.java` | 111 | "After placing this block from there, can I still get out without breaking part of the build?" What #escapes flood-fills the space the player's body (2 blocks tall) can move through, starting at the planned standing block, with the block about to be placed counted as solid. |

### Construction: reading the schematic and deciding

| File | Lines | What it does |
|---|---:|---|
| `bot/BuildController.java` | 2854 | The construction brain: runs a whole schematic build from start to finish. Responsibilities Analyses the chosen Litematica placement (PlacementReader#analyze) into a MaterialReport, and re-analyses it after every step and periodically while Baritone builds (#recount()). |
| `bot/PlacementReader.java` | 462 | Reads schematic placements from Forgematica (the NeoForge port of Litematica) and compares them to the real world, producing a MaterialReport. |
| `bot/MaterialReport.java` | 109 | Immutable snapshot of how far a placement is from finished and what materials are still needed, produced by PlacementReader#analyze. Two-part blocks (beds, doors, tall plants) are counted once, by their primary part. |
| `bot/BuildAudit.java` | 121 | A strict check of the whole build against the schematic, block for block and property for property. Why User, 21:55-21:56: "it has several wrongly placed blocks, a stair, another stair, and a trapdoor... even if they were placed wrongly, shouldn't they have gotten removed? |
| `bot/Pockets.java` | 47 | Spots the finished build closes in, where temporary dirt must never go. Why User, 22:03: "and dirt behind the chests. why is it leaving dirt in places it can't reach later". |
| `bot/NonSurvival.java` | 193 | Blocks a survival player can't get (or only with great trouble), and what a build does about them when the "Non-survival blocks" option (BotConfig#substituteImpossible) is on. |
| `bot/MultiBlocks.java` | 78 | Helpers for blocks made of two parts that are placed with a single item: beds (foot + head), doors and tall plants (lower + upper half). Baritone's builder can't place these correctly (it treats each half as its own block), so the schematic analysis routes them to BlockPlacer and Baritone is told to ignore them. |
| `bot/SkippedItems.java` | 148 | Blocks a build leaves out: the ones nobody builds with, and the items the player skipped on the Materials page. What Never built (#neverBuilt): water, lava (any level) and the dragon egg. Always left out, whatever the options (user, 21:15: "for blocks like the dragon egg, the builder doesnt build those. |
| `bot/BuildHistory.java` | 227 | What happened on each build, for the drop-down under a placement in the Construction tab (). Why Feature request: "when it finishes a build, can it have an expandable drop down to see what it did, like how long the build took and such". |
| `bot/CreativeSupply.java` | 125 | Creative mode: takes whatever the build needs straight from the creative inventory, exactly like picking it from the creative menu. How Uses the vanilla creative-slot packet (MultiPlayerGameMode#handleCreativeModeItemAdd), which the server only accepts from players in creative mode. |
| `bot/ConstructionStorage.java` | 98 | The chests a construction build may take from: the build's own storage chests (StorageChests), plus the survival base chests (BaseData) when "Use base chests" (BotConfig#constructionUsesBase) is on, and always during project mode (whose build rounds fetch everything the project stored in the base chests). |

### Construction: planning and placing blocks

| File | Lines | What it does |
|---|---:|---|
| `bot/BuildSolver.java` | 1733 | Plans a whole build (the regular blocks) up front: which block next, where to stand for it, the climbing pillars it needs, and how it gets back down. |
| `bot/BuildRunner.java` | 1601 | Builds the regular blocks to a plan worked out up front (BuildSolver), moving like the cleanup does:, stage 2 of "use the cleanup code to upgrade the builder". |
| `bot/BlockPlacer.java` | 2392 | Minestructor's own legit block placer: walks to a good spot, turns smoothly onto a visible block face, right-clicks with the right item selected, and checks the result. |
| `bot/PlacementPlanner.java` | 1217 | Works out how to place a block in an exact orientation: which neighbouring face to click, where on that face, which way to look, and where to stand. |
| `bot/PlacementSim.java` | 180 | Predicts exactly what a block item would place for a given click, by asking the item itself (the same code the game runs when you right-click). |
| `bot/ClickGuard.java` | 113 | The last check before any right-click that puts a block down, and before any right-click meant to open or shut a door, gate or trapdoor. Why User, 21:55-22:03: "it has several wrongly placed blocks, a stair, another stair, and a trapdoor... shouldn't they have gotten removed? |
| `bot/TrapDetector.java` | 128 | Spots blocks that are about to become impossible to place: the finished build leaves them no open side, and the sides that are still open now are about to be filled in. Those blocks have to be placed now, before they get walled in. |
| `bot/AccessPlanner.java` | 262 | Plans dirt access stairs instead of pillaring everywhere. |

### Scaffolding and cleanup

| File | Lines | What it does |
|---|---:|---|
| `bot/Scaffold.java` | 787 | Temporary dirt scaffolding: which blocks may be used to climb, where they were placed during a build, and removing them again afterwards. Policy Scaffolding is always dirt (cheap, quick to break with a shovel, never confused with the player's building blocks). |
| `bot/CleanupSolver.java` | 1648 | The cleanup planner's core: plans the removal of every climbing-dirt block on a grid copy of the world, with a simulated bot, without touching the game (plain Java, no Minecraft classes, so it can run on a background thread and be tested on its own). |
| `bot/CleanupPlan.java` | 392 | The whole climbing-dirt cleanup, planned in advance: every block in order, where the bot stands for each, how it gets there, and every climbing pillar it has to put up on the way (whose blocks then become part of the plan and come down too). |
| `bot/CleanupRunner.java` | 832 | Carries out the climbing-dirt cleanup planned by CleanupPlan, step by step, and plans again whenever the real world doesn't go along. Phases Planning: the area is copied a slice per tick (CleanupPlan.Capture), then the whole cleanup is planned on a background thread (no stutter). |

### Movement and doors

| File | Lines | What it does |
|---|---:|---|
| `bot/CarefulMover.java` | 698 | The careful way to get somewhere, shared by the cleanup (CleanupRunner) and the build's own placing (BlockPlacer):, stage 1 of "use the cleanup code to upgrade the builder" (feature request: "the movement was great, the shift to stop falling was great, it just seemed more intelligent"). |
| `bot/DoorAssist.java` | 265 | Gets the bot through doors, fence gates and trapdoors on every walk it makes, whatever job it's doing. |
| `bot/DoorCloser.java` | 262 | Closes the doors behind the bot while it takes the climbing dirt down. What During the scaffold cleanup Baritone may open any door, fence gate or trapdoor it needs to get through. |
| `bot/Doors.java` | 133 | Doors, fence gates and trapdoors: which ones a player can open by hand, whether one is only "wrong" because it's open or closed, and which closed one stands in the bot's way. What #toggleable: wooden and copper doors and trapdoors, and every fence gate (not iron doors or iron trapdoors, which need redstone). |
| `bot/Freecam.java` | 419 | Freecam: watch the bot from a camera you fly around with WASD (key J, rebindable in Controls), while the player itself carries on exactly as before. What changes, and what doesn't Only what is drawn. |

### Storage, chests and the base

| File | Lines | What it does |
|---|---:|---|
| `bot/StorageChests.java` | 321 | The chests (and barrels) the player marked as construction storage, and what was inside each the last time the bot looked. Persistence Kept per world/server in config/minestructor/worlds//storage-chests.json. |
| `bot/BaseData.java` | 1240 | Everything the bot knows about the player's survival base, persisted per world and dimension. Contents Bounds: a 3D box from two corners the player stood in (see BaseMarker). It spans from the floor under the lower corner (#minY() = lower y - 1) to head height above the higher one (#maxY() = higher y + 2). |
| `bot/BaseLayout.java` | 678 | Spatial rules for project mode: which places belong to the player (never dug, never built on by gathering), and where new things (chests, crafting table, furnace) may be put in the base. |
| `bot/BaseMarker.java` | 210 | Marking areas by walking their corners, and drawing the saved survival areas in the world. Marking #start(Target) enters marking mode for the base ("Set bounds of base") or a farm ("Mark a farm"). |
| `bot/ChestSelector.java` | 265 | Punch-to-select mode for chests, barrels and workstations, plus the in-world outlines of every registered container. Targets Target#CONSTRUCTION: construction storage chests (StorageChests), orange. Target#BASE: survival base chests (BaseData), blue, only inside the base. |
| `bot/ChestPairs.java` | 129 | Chests (single and double) and hoppers, placed the right way round (). Why User, 21:19: "it broke blocks that it needed to have there in order to place hoppers against them"; 21:26: "make a robust chest, and hopper, in the right direction placing system". |
| `bot/ContainerWatcher.java` | 139 | Keeps the bot's memory of chests and furnaces up to date whenever a known one is opened, by the bot or by the player. How A container window doesn't say which block it belongs to, so this class links them: #onRightClickBlock (NeoForge client event) notes the position of a right-clicked chest/barrel/workstation. |
| `bot/Stations.java` | 155 | Workstation types and helpers: which block is which, how fast each furnace type cooks, and what each can smelt. |
| `bot/RestockTrip.java` | 604 | A trip to the chests to fetch items (or just to look inside them). Modes Shopping (#start(Source, Map, int)): a shopping list of items plus an optional number of "any safe food" items. Chests known to hold something on the list are visited first (nearest first), then chests never looked in. |
| `bot/DepositTrip.java` | 257 | Puts items away in the base chests. Used by survival jobs to store harvests, ore, smelted and crafted items. |
| `bot/DropCollector.java` | 103 | Walks over nearby dropped items to pick them up, after breaking blocks or killing an animal. Breaking a block a few blocks away leaves its drop out of pickup range (about 1 block around the player), so gathering jobs call this afterwards. |

### Survival tasks

| File | Lines | What it does |
|---|---:|---|
| `bot/SurvivalController.java` | 514 | Runs the Survival-tab tasks: checking base chests, smelting, crafting, farming, mining, and () chopping trees, gathering surface blocks and hunting for food (OutdoorJob). |
| `bot/OutdoorJob.java` | 735 | The Survival tab's open-ended outdoor work: chopping trees (a tree farm or a forest), gathering a surface block (sand, gravel, clay...) and hunting animals for food, for as long as the player wants. |
| `bot/GatherJob.java` | 896 | Collects a raw material from the surface: chops trees, digs sand / gravel / clay / dirt, picks flowers, pumpkins and so on (project mode). How SCAN: looks for target blocks in loaded chunks around the base (radius BotConfig#projRadius), a few chunks per tick so the game never stutters, spiralling outward. |
| `bot/Trees.java` | 348 | Every kind of tree, worked out from the game's own registry, and what "the whole tree" means for each. Why User, 22:49, after (whole acacias): "and what about jungle trees and large oak trees and every other tree, gotta make this a modular system that works with everything". |
| `bot/ChopHelper.java` | 417 | When Baritone can't get at a log of the tree it's chopping, walk to where the log can be seen, and break only the leaves that are really in the way. |
| `bot/ToolNeeds.java` | 64 | Which kind of tool a Survival task wears out, and whether one is still left (BotConfig#stopNoTools). Axes for trees, pumpkins and melons; shovels for sand, gravel, clay and dirt; pickaxes for stone and ores; nothing for what a hand breaks just as fast (sugar cane, flowers). |
| `bot/SmeltJob.java` | 937 | Auto-smelting with a chosen number of furnaces, picked close together and only ones that aren't already in use. The work is split evenly across them. |
| `bot/CraftPlanner.java` | 410 | Works out how to craft something from what's in the inventory and the base chests, including the in-between crafts (logs -> planks -> sticks -> torches). |
| `bot/CraftJob.java` | 413 | Auto-crafting: plans the crafts (with in-between steps), takes the ingredients from the base chests, crafts at a registered crafting table (or in the inventory's 2x2 grid when every step fits), then puts the gains back in the base chests (keeping the result if asked). |
| `bot/ManualCraftJob.java` | 409 | Crafts a recipe by placing the ingredients in the grid by hand, for recipes that aren't in the player's recipe book yet (project mode). Why CraftJob uses recipe-book placement, which the server refuses for locked recipes. |
| `bot/Crops.java` | 201 | Farming knowledge: what counts as a farm block, what's ripe, how each crop is harvested, and which seed replants it. Ripeness uses block-state ages (CropBlock#isMaxAge, NetherWart AGE 3, sweet berry AGE >= 2). |
| `bot/FarmJob.java` | 653 | Farming: harvests what's ripe in the chosen farms, picks up the drops, replants every empty plot with the same crop that grew there before (never mixing), puts the harvest in the base chests, and (if asked) waits and does it all again. |
| `bot/FarmSetupJob.java` | 570 | Makes a crop farm in the base (project mode), so food comes from farming rather than hunting. Why Hunting is slow, depends on animals being around, and runs out (it always leaves two of a kind). |
| `bot/Ores.java` | 86 | The resources the miner can go after: display name, the item that drops (used as the icon and for counting what was mined), the best Y level to dig at, and the blocks they come from (stone and deepslate variants). Best heights follow the 1.18+ ore distribution (e.g. |
| `bot/MineJob.java` | 1224 | Mining trips from a fixed mine entrance, in one of three styles chosen by the player. Trip stages (Stage) PREP: one RestockTrip (BASE) for the best pickaxe in the base chests (if none is carried), up to 32 torches, up to 32 throwaway blocks and up to 16 food. |
| `bot/MineMap.java` | 526 | The bot's memory of its mine: the layout it dug and what it saw down there. What Stairs: every step of the staircase down (in order). Tunnels: every finished stretch of corridor or branch (from, to; 2 high). Torches: where it put torches. Hazards: lava or water it ran into; tunnels near them aren't dug again. |
| `bot/FoodManager.java` | 213 | Keeps the player fed during long jobs: when hunger gets low, picks the best safe food in the inventory and eats it the normal way (holding the use key), until nearly full. |
| `bot/HuntJob.java` | 439 | Hunts animals for food, leather, wool and feathers (project mode). |
| `bot/HusbandryJob.java` | 647 | Looking after the player's animals in their pens, by rules the player sets, instead of hunting them out. |
| `bot/PenFinder.java` | 137 | Finds the player's animal pens by themselves: farm animals standing in a space they can't walk out of, closed in by fences, walls and gates. |
| `bot/StripJob.java` | 673 | Makes stripped logs (and stripped wood) the survival way: put the log down, use an axe on it, break it again. Why Feature request: "teach it to make stripped logs". A schematic with stripped logs used to end in "I still need stripped oak logs": they can't be crafted, smelted or found, only made in the world with an axe. |
| `bot/StripInPlace.java` | 217 | Stripped logs (and stripped wood) built as plain ones and stripped where they stand (). |

### Self-defence

| File | Lines | What it does |
|---|---:|---|
| `bot/Guardian.java` | 1815 | Keeps the player alive while the bot works: notices hostile mobs, then fights, flees, or digs an emergency shelter, and hands control back when it's safe. Priority #tick() runs FIRST every client tick (before the build, survival and project controllers). |
| `bot/MobHuntJob.java` | 348 | The Survival tab's two mob buttons (user, 24 Oct 20:54: "a button under survival called like, fight for me and it kills the mobs that are currently around attacking the player, it doesn't have to seek them out, just what's right there, then another thing that says hunt hostile mobs, and then that's when it hun |

### Project mode

| File | Lines | What it does |
|---|---:|---|
| `bot/ProjectController.java` | 3716 | Survival project mode: given a schematic, a base, chests and workstations, the bot plays survival on its own until the schematic is built. The loop Every time nothing is running, #decide() looks at the world fresh and starts exactly ONE task. |
| `bot/ProjectPlanner.java` | 570 | Turns "I need these items" into an ordered list of concrete actions: gather/mine/farm/hunt raw materials, smelt, craft. This is the reasoning core of project mode. |
| `bot/RecipeBank.java` | 584 | Everything the bot knows about how items are made, for PLANNING (project mode). Why a separate recipe store Since 1.21.2 the client only receives the recipes the player has unlocked (the recipe book). |
| `bot/ItemSources.java` | 239 | Where raw materials come from in the world, and which tool tier each needs. Used by ProjectPlanner to turn "I need N of X" into a gathering action when X can't be (or shouldn't be) crafted or smelted. |
| `bot/PlaceJob.java` | 272 | Puts a new chest, crafting table, furnace or bed in the base and registers it (project mode). How Finds a free spot. |
| `bot/LightJob.java` | 275 | Lights up the base with torches so no hostile mob can spawn inside it (project mode). The spawning rule it targets Since 1.18, overworld monsters only spawn where the BLOCK light is 0, on a block that allows spawning (BlockState#isValidSpawn, e.g. not glass, slabs or leaves) with two free blocks above. |
| `bot/SleepJob.java` | 235 | Sleeps through the night in a bed in the base (project mode). How Walks next to the nearest registered bed (a Stations.Type#BED workstation), turns smoothly onto a visible part of it and right-clicks. |
| `bot/Bedtime.java` | 101 | When the bot can sleep, and when it has to leave for bed to be there right then. What In vanilla a bed works from day time 12542 to 23459 (the evening dusk to just before sunrise), or any time during a thunderstorm. |
| `bot/BurrowJob.java` | 793 | Digs the starter shelter of project mode: a little underground room under the base, reached by a dirt staircase and closed with a door, like a player's first-night hole in the ground. Why Before the base is lit, standing in it at night just means waiting for the mobs. |
| `bot/RecoverJob.java` | 141 | After a death, walks back to where the player died and picks up the dropped items (project mode). Dropped items last 5 minutes, so this runs right after respawning. It's skipped when the death spot is in another dimension, more than 300 blocks away, in the void, or in lava (nothing would be left). |
| `bot/FinishJob.java` | 338 | Turns dirt into the paths and farmland a schematic wants: right-click with a shovel (path) or a hoe (farmland), like a player. |
| `bot/SiteClearJob.java` | 555 | Clears natural trees off the build site before (and between) build rounds. |
| `bot/ExpeditionJob.java` | 1537 | An expedition: travels far from the base to find something that doesn't exist nearby, gathers it, and comes back safely (project mode). |
| `bot/Atlas.java` | 258 | The bot's map memory for expeditions (ExpeditionJob): where it found things far from the base, and where it dug in for the night. |

### House designer

| File | Lines | What it does |
|---|---:|---|
| `bot/MedievalHouse.java` | 1893 | The medieval house designer behind Random house: plain Java (no Minecraft classes), designs 48 complete houses on a background thread (massing, timber framing, roofs, dormers, chimney, interior), scores them and keeps the best. |
| `bot/HouseGenerator.java` | 196 | Puts a generated house in the world as a Litematica schematic and placement. The house itself comes from MedievalHouse (, the medieval generator; it replaced the simulator's simple boxes of), designed on a background thread behind HouseGenScreen's loading bar. |
| `bot/HouseGenScreen.java` | 145 | The loading bar behind the Construction tab's "Random house" button (user: "feel free to give it more time, like a loading bar in game when the player clicks random house"). |

### Screens and HUD

| File | Lines | What it does |
|---|---:|---|
| `bot/BuilderMenuScreen.java` | 1077 | The Minestructor menu (opened with B), in four tabs (Construction, Project, Survival, Options). |
| `bot/ProjectScreen.java` | 320 | The Project screen: set up, start, watch and steer survival project mode (ProjectController). Opened from the survival tab of BuilderMenuScreen. |
| `bot/BaseBoundsScreen.java` | 166 | Edit the base area's two corners by typing their X, Y and Z (opened from the survival tab's "Edit…" button), for fine adjustments after marking them by walking. How Six number fields, pre-filled with the corners as marked (BaseData#corner1() / BaseData#corner2(): the positions the player stood at, i.e. |
| `bot/BaseInventoryScreen.java` | 184 | Everything stored in the base chests, as last seen by the bot (or by the player opening them), scrollable, most plentiful first, with stack counts. Data comes from BaseData#totals(); nothing is fetched from the world, so it works from anywhere. |
| `bot/MaterialsScreen.java` | 362 | Full material list for the chosen placement, scrollable: what's still needed, how much is in the inventory, how much the bot has seen in the usable chests (ConstructionStorage), how much more can be crafted from what's there ("Craft", through any number of steps: logs -> planks -> stairs), and what's still short after  |
| `bot/CraftScreen.java` | 330 | Pick something to craft: search every crafting recipe of the game (unlocked or not, see CraftPlanner), see which ones the inventory plus base chests can cover (sub-crafts like planks and sticks included), choose an amount (in whole crafts), and start a CraftJob. |
| `bot/SmeltScreen.java` | 536 | Pick what to smelt and how much of each: every smeltable item in the inventory and the base chests (smeltability from Stations#smeltable, outputs from unlocked furnace recipes in the recipe book where known), with per-row tick box, amount controls (− / + / typed number / Max; Shift = 8, Ctrl = 64, mouse wheel over the  |
| `bot/FarmScreen.java` | 285 | The farm list: find farms automatically (BaseData#detectFarms()) or mark one by walking its corners (BaseMarker FARM mode), see what grows in each (from remembered plots), include/leave out farms for this session (click a row), remove one (×), choose the repeat interval, and start a FarmJob. |
| `bot/MineScreen.java` | 285 | Mining setup: where the mine starts and which way it digs (set from the player's position and facing), what to go after (ore "chips", drawn by hand and hit-tested in #mouseClicked), the mining style (strip / tunnel / ore finder, with an x-ray warning for the finder), height (auto or fixed), branch length, trip length,  |
| `bot/OutdoorScreen.java` | 365 | The setup screen for one of the Survival tab's outdoor tasks (OutdoorJob): chopping trees, gathering a surface block, or hunting for food. |
| `bot/HusbandryScreen.java` | 243 | The husbandry setup (replaces the Survival tab's "Hunt"): the pens (find, mark, forget), the rules for each kind of animal as a table of click-to-cycle buttons (keep at least, up to, breed, cull extras, and the kind's extra: milk, shear, eggs), the global switches (wild animals, cooking, how often), and Start. |
| `bot/Sidebar.java` | 309 | The progress sidebar drawn at the top-left of the screen while the bot works (a NeoForge GUI layer registered in MinestructorClient). |
| `bot/ScrollArea.java` | 158 | A simple vertical scrolling list area with a scrollbar: mouse wheel, dragging the thumb, and clicking the track all work. The owning screen draws the rows itself (using #rowY, clipping with #enableClip/#disableClip) and forwards mouse events; this class only handles the scroll maths and draws the frame and scrollbar. |

### Mixins (net/travelboy/minestructor/mixin, listed in minestructor.mixins.json)

| File | Lines | What it does |
|---|---:|---|
| `mixin/BaritoneFeetMixin.java` | 54 | Teaches Baritone where the player's feet are when standing on the low step of a stair. What Adds a playerFeet() to Baritone's player context (obfuscated class baritone.gf in baritone-api-neoforge 1.18.0, the only class implementing IPlayerContext), overriding the interface's default. |
| `mixin/CameraFreecamMixin.java` | 53 | Freecam's camera placement (, see Freecam). |
| `mixin/GlowFreecamMixin.java` | 32 | Freecam's player outline (, see Freecam#outlines). What Minecraft#shouldEntityAppearGlowing decides which entities get the glowing outline (the one the Glowing effect and spectators' outline key use, drawn through walls). While freecam is on with "Freecam outline" enabled, it answers yes for the local player. |
| `mixin/KeyFreecamMixin.java` | 36 | Freecam's keys (, see Freecam). What KeyMapping.set(key, pressed) is how a physical key press reaches the game's key bindings. |
| `mixin/MouseFreecamMixin.java` | 41 | Freecam's mouse (, see Freecam). What At the start of MouseHandler#turnPlayer, while freecam is on: hands this frame's mouse movement to Freecam#mouse and skips the rest, so the mouse turns the camera and never the player's head (which the bot is using to aim). |
| `mixin/ScaffoldBreakCostMixin.java` | 52 | Makes Baritone treat the bot's own climbing dirt as cheap to break, so its paths prefer taking scaffolding down over breaking the player's blocks (). |

---

## 4. Runtime architecture

### 4.1 The tick loop (`MinestructorClient.onClientTick`, `ClientTickEvent.Post`)

```
WorldStore.tick()                 // world changed? reset everything first
[keys, only when no screen open]  // B: menu / mark corner / end selection; N: stop everything
Guardian.tick()                   // threats first, so jobs freeze in the same tick
BuildController.tick()            // construction (mutually exclusive with survival)
SurvivalController.tick()         // survival jobs
ProjectController.tick()          // project mode (after the build: sees a build round's new state)
ContainerWatcher.tick()           // remember opened chest/furnace contents
ChestSelector.tick()              // container outlines (gizmos)
BaseMarker.tick()                 // marking box, base/farm/mine outlines (gizmos)
```
Each line after the keys runs inside `safely(name, tick)`: an exception in one subsystem is logged (at most
every 10 s) and never stops the others.

### 4.2 Controllers and mutual exclusion

`BuildController`, `SurvivalController` and `ProjectController` never run their own work together; each start
method refuses while another runs. All are static singletons; their workers (`RestockTrip`, `BlockPlacer`,
jobs) are mostly static singletons too, which is safe because only one controller drives them at a time.
Project mode drives the survival jobs directly (SurvivalController stays idle) and runs its builds through
`BuildController` as **project rounds** (`startForProject` / `stopQuietly`; see §8.4).

### 4.3 The job pattern

Every job/trip/worker is a small state machine with this interface:

* `start(...)` (static) or a constructor → sets up state; may finish immediately with a message.
* `tick()` → advance one tick; called every tick by the owner while active.
* `isActive()` / `isDone()`, `cancel()`, `activity()` (sidebar text), `finalMessage()`, `problems()`
  (human-readable issues, printed by the controller, max 6).

Composition is by nesting: e.g. `MineJob` runs a `RestockTrip` (PREP), a `CraftJob` (CRAFT),
`BlockPlacer` (torches), Baritone processes, and a `DepositTrip`.

### 4.4 Interruptions: the Guardian epoch

When `Guardian` engages it calls `suspendForThreat()` on both controllers (they stop workers, close windows,
cancel Baritone, stop eating). When safe, `Guardian.release()` increments `Guardian.epoch()` and calls
`resumeAfterThreat()`. Each job/visit stores the epoch it last saw (`epochSeen`); a different value means
"I was interrupted and may be somewhere else", so it redoes its current step (re-walk to the chest, re-queue
the tunnel segment, put the farm task back...). **Any new job must implement this check.** Project mode reuses
it for eating breaks: it freezes an outdoor task, eats, then calls `Guardian.interruptJobs()` (epoch + 1).

### 4.5 Waiting for the player

To use the mouse elsewhere while the bot works, press **K** (`MouseFree`): no screen is opened, so
nothing waits; opening chat instead makes every container step wait.

Right before right-clicking a container, jobs check `UserActivity.screenOpen()` and wait (showing
"Waiting for you to finish typing / close the menu") so the player's chat message or open inventory is never
lost. The bot's own menus (`BuilderMenuScreen` etc.) are not pause screens; the bot keeps working.

### 4.6 Baritone usage

| Use | API |
|---|---|
| Walk next to a block / onto a block / near / to XZ | `getCustomGoalProcess().setGoalAndPath(new GoalGetToBlock / GoalBlock / GoalNear / GoalXZ(...))` |
| Flee | `GoalRunAway(24, positions...)` |
| Break a box of blocks (clear space, dig tunnels, mine visible ore, remove scaffolding) | `getBuilderProcess().clearArea(min, max)`, `isActive()` |
| Build the schematic | `getBuilderProcess().buildOpenLitematic(index)`, `pause()`, `isPaused()`, `getMinLayer()` |
| Ore finder | `getMineProcess().mine(0, Block...)`, `cancel()`, `isActive()` |
| Stop everything | `getPathingBehavior().cancelEverything()` |
| Settings | `BaritoneAPI.getSettings().<setting>.value` (see `BaritoneProfile`) |

Every Baritone wait has a timeout (typically 400 to 6000 ticks) and a "did we actually get there" check.

---

## 5. Data and persistence

All per-world data lives in `config/minestructor/worlds/<safe-name>-<fnv1a32hash>/` (see `WorldStore`).

| File | Owner | Content | Keyed by |
|---|---|---|---|
| `settings.properties` | `BotConfig` | every option (Java properties, sets comma-separated) | world |
| `base.json` | `BaseData` | bounds, base chests, contents (+seen time), stations, farms, plots, mine, project shelter (box, door, room, direction) | world → dimension |
| `storage-chests.json` | `StorageChests` | construction chests + contents | world → dimension |
| `project.json` | `ProjectController` | project placement (name + origin), state, start time | world |

Rules: stores call `sync()` at the top of every public method (re-read on world change, re-unpack on
dimension change); every change is written immediately; parsing is defensive (bad sections skipped with a log
warning, unknown item ids dropped). Positions are stored as `[x,y,z]` arrays or `"x,y,z"` keys; items by
registry id. Base bounds store the two marked corners (feet positions); the box is derived:
`minY = lowerY - 1` (floor), `maxY = higherY + 2` (head height).

Memory-only state: which furnaces were last seen in use, session amounts in screens, Guardian state, project
attempt holds, the recipe bank cache, gathering/lighting blacklists.

---

## 6. Construction pipeline in detail

1. **Analysis** (`PlacementReader.analyze`): walk every enabled sub-region box; for each non-air schematic
   block compare to the world. Categories: placed, wrong (must be broken), regular pending (Baritone),
   special pending (two-part blocks and blocks whose item decides the state: torches, signs, banners, heads),
   unloaded. Item per state from Litematica's `MaterialCache`.
2. **Decision** (`BuildController.decideNext`), in order: complete → only given-up blocks left → material
   preflight (stop early if inventory + all chests can't finish, if `stopIfShort`) → no-progress guard (4
   rounds) → restock trip (missing items + food top-up) → access stairs (once) → regular blocks (Baritone;
   our placer for the lowest layer if Baritone is stuck) → special blocks → unloaded chunks.
3. **Baritone building** with `BaritoneProfile` (skip special blocks, ignore self-correcting properties,
   dirt-only scaffolding, calm movement). Every `progressRecountTicks` the report is refreshed and
   `TrapDetector.overdue` hands about-to-be-walled-in blocks to `BlockPlacer`.
4. **BlockPlacer** (see its class comment): skip if done, clear space, avoid sealing gaps, plan with
   `PlacementPlanner`, walk, turn smoothly (and wait to stop sliding, max 40 ticks), click exactly at the
   crosshair if it's on the planned face, verify, toggle doors, give up after two wrong results (never loops).
5. **Placement legitimacy** (`PlacementPlanner`): a click is accepted only if looking straight at the hit
   point from the stand position produces the wanted state (simulated with the item's real placement code)
   AND a ray from the eye hits exactly that block face; within reach 4.3.
6. **Safety**: hunger (eat / food trip / pause when starving), damage from non-mobs pauses (option), mobs →
   Guardian.
7. **Finish**: optional scaffold cleanup (only positions the bot itself placed dirt at), then DONE.

---

## 7. Survival systems in detail

* **Chests & memory**: base chests are registered by scan (`addAllChestsInBounds`) or punching
  (`ChestSelector`). Contents are remembered whenever a chest is opened by anyone (`ContainerWatcher`) and on
  every bot visit. Jobs plan from remembered totals (`BaseData.totals()`), then re-plan from the real
  inventory after fetching.
* **Smelting** (`SmeltJob`): pick n free furnaces closest together (`pickCluster`), split evenly (≤ 1 stack
  each), blast furnaces/smokers choose first, fuel best-first (wood only if allowed), skip/reassign busy
  furnaces, wait out cook time (200 ticks furnace, 100 blast/smoker), collect, deposit, repeat.
  In project mode a wait over 15 s is spent elsewhere: the job is *parked* (`canPark` / `park`), keeps its
  plan, catches its clock up from the world's game time, and `readyToCollect` brings the bot back.
* **Crafting** (`CraftPlanner` + `CraftJob`): the bot knows every recipe from the start. The recipe book
  gives the unlocked ones (with ids); `RecipeBank` adds all the others by reading the game's own data packs
  (vanilla + installed mods) from the jars on a background thread, since the server only tells the client
  about unlocked recipes (1.21.2+). DFS with backtracking and surplus tracking, strict then lenient (for the
  "missing" report). Unlocked recipes are crafted with recipe-book clicks (`handlePlaceRecipe`) batched up to
  the smallest ingredient stack; locked ones by placing the items in the grid by hand
  (`ManualCraftJob.fillGrid`, ≤ 16 sets per round); then one shift-click on the result. The Craft screen
  first computes what's reachable at all (`reachableFrom`) so 1000+ recipes don't stall it.
* **Farming** (`Crops` + `FarmJob`): farms are boxes; plots map soil → seed so replanting never mixes crops;
  harvest only ripe crops; melons/pumpkins only next to an attached stem; column plants cut at the 2nd block;
  replant on the spot; till trampled dirt with a hoe; keep enough seed for every plot when depositing.
* **Mining** (`Ores` + `MineJob`): supplies trip, craft pickaxe/torches if needed, staircase down, strip
  (corridor + branch pairs every 3 blocks) or tunnel, mining only ores that are exposed AND visible, fluid
  hazard checks, torches where block light < 8, progress saved after each segment, return on full inventory /
  no pickaxe / no food / time up. Finder mode = Baritone's mine process (x-ray-like, warned in the UI).
* **Food** (`FoodManager`): safe foods only, best fit for the hunger gap, eaten by holding use (32 ticks).
* **Defence** (`Guardian`): see its class comment for thresholds. Only direct threats count: enemies
  (neutral only when angry) within 3 blocks, or in sight, coming for us (aggressive/drawing and facing the
  player: dot > 0.85; creepers swelling) and able to reach us; archers up to 24 blocks. Water mobs in the
  water are ignored while the bot is dry. Never fights while swimming; swims up when under half air. Running
  from a crowd marks a 24-block danger zone that the jobs avoid for 5 minutes (`Guardian.inDangerZone`).
  Baritone paths keep 8 blocks from hostile mobs (`avoidance`) and swim with sprint (`sprintInWater`).

---

## 8. Project mode in detail

Project mode (`ProjectController`, opened from the survival tab: "Project mode…" → `ProjectScreen`) works
toward one schematic placement on its own. It needs a placement and the base area; everything else (a base
chest, crafting table, furnace, bed, mine entrance) it makes or picks itself. It never starts by itself; N
stops it; Pause/Resume keep the project (also across rejoining, via `project.json`).

### 8.1 The decision loop
Whenever no task runs, `decide()` looks at the world afresh and starts exactly one task:

1. **Survive**: wear better armour / take the shield (max 3 tries per item); deposit when ≤ 5 slots are
   free (place another chest when all base chests are full); fetch food from the base chests when fewer
   than 4 are carried; rest in the base and eat when health ≤ 4 hearts.
2. **Night** (`projNight`): sleep in a base bed (`SleepJob`; fails → safe-only for the rest of the night);
   otherwise go into the shelter (`BurrowJob`, dug immediately if there is none yet) and shut the door. At
   night only safe work is done: mining (from the shelter), crafting/smelting only at stations inside the
   shelter, deposits only into a shelter chest; no surface gathering, hunting, farming, lighting or
   building. Re-decided every 20 s.
3. Go back to furnaces left cooking once they're
   done (`resumeSmelt`; at night only if they're in the shelter). Then clear the build site of trees (`SiteClearJob`, daytime, held 10 min when nothing was reachable).
4. **Analyse** the schematic (`PlacementReader`, cached 20 s). Complete → finished.
5. **Plan everything together** (`ProjectPlanner`), most important first: base chest, crafting table,
   a wooden pickaxe, then a whole stone set (pickaxe, sword, axe, shovel, hoe; no other wooden tools),
   iron once iron is around, diamond per `projDiamond`, torches early (charcoal from logs), a hoe and seeds for a farm (`projFarm`, when the base has none), iron
   armour + shield (`projArmor`), a bed, torches (if the base is dark), then the
   schematic's needs.
6. **Shelter** (`projBurrow`): dug as soon as there's a crafting table and a pickaxe (a door is demanded
   right after the table); a missing door is put in later. New chests/tables/furnaces go into its room first.
   **Use the stock first**: place essentials that exist as items, a furnace once anything needs smelting,
   make the farm (`FarmSetupJob`) as soon as there's a hoe and 4+ seeds (potatoes/carrots if there are 4+),
   plus a bucket when the base has no water (the farmland must be wet, so it pours one source block),
   cook raw food, bake bread. When food is low (under a third of `projFoodStock`, or hungry with nothing
   to eat) farm or hunt now, before anything else.
7. **The first READY action of the plan**: craft (recipe book via `CraftJob`, else by hand via
   `ManualCraftJob`), smelt (every ready smelt at once), mine (every ready mining need in one `MineJob` trip,
   extra stone targets via `MineJob.setExtraTargets`), gather (`GatherJob`), farm (`FarmJob`), hunt (`HuntJob`).
8. Food from the world when low (harvest the farm; hunting only in emergencies or with farming off); light
   the base (`LightJob`).
9. **Build** when worthwhile (`shouldBuild`: nothing left to gather, or with "as it goes" ≥ 128 blocks /
   30 % placeable and grown by 64 since the last round); pause with a list when only things the bot can't
   get are left; walk to far schematic parts so their chunks load; otherwise wait 30 s.

After every task the whole plan is made again, so nothing stale is acted on.

**Background smelting.** When a SMELT task's furnaces are loaded and need more than 15 s, `parkSmelt`
leaves them cooking and ends the task without judging it. The bot then carries on with the plan:
chopping, mining stone, crafting and so on. While parked:
* The planner and the food check count what the furnaces will give (`withPending` /
  `SmeltJob.pendingOutputs`), so nothing is mined or smelted twice. Crafting still uses the real stock.
* No second smelt starts.
* The sidebar shows "(furnaces done in …)".

A WAIT ends early when the furnaces are done. The next decision collects (`resumeSmelt`, judged with the
original goal and key) and the job continues with its next round. Pausing or dying keeps the parked
smelt; stopping the project drops it (the items stay in the furnaces).

### 8.2 Planning (`ProjectPlanner`, `RecipeBank`, `ItemSources`)
* Virtual stock = inventory + remembered base chests + worn gear. Each need takes from stock first; then the
  options in order: craft from stock → smelt from stock → raw source → smelt from obtainable → other crafts.
  Strict attempts (all-or-nothing, with snapshot/restore) first; if none works, the first option is used
  leniently and unobtainable leaves become `Missing` ("needs you").
* "Coal or charcoal" (torches): with logs in stock, charcoal smelted from them is preferred over a coal
  mining trip.
* Raw sources needing a better pickaxe plan that pickaxe first, which yields the natural progression from an
  empty inventory (wood → wooden pickaxe → cobblestone → stone pickaxe → iron...).
* "Any planks/logs" ingredients gather "any wood" instead of one tree type. Fuel: 1 coal per 8 items; the
  shortfall is planned as logs and the smelt job may burn wood.
* Limits: depth 9, and a budget of 40,000 resolver steps so planning never freezes the game.
* Recipes: since 1.21.2 the client only knows unlocked recipes; `RecipeBank` adds the singleplayer server's
  full list, every recipe file in the game's data packs (vanilla + mods, read from the jars once per
  connection on a background thread, so this works on servers too), and a built-in vanilla table as a
  fallback for the first seconds.

### 8.3 Never looping, never stuck
* Every task's gain is measured (stock of what it produces before/after). Fruitless twice → the action is
  held 5 minutes; four times → 30 minutes. Held actions are left out of planning (the planner picks another
  way or reports the item). "Try again" on the Project screen clears all holds.
* Non-producing tasks have their own guards: a deposit that frees no slot, a gate that stays open, a spot
  where placing failed, travelling that loads nothing, equipping that doesn't take , all held the same way.
* Deaths: respawn (`LocalPlayer.respawn()`), recover items (`RecoverJob`: skipped if another dimension,
  > 300 blocks, void or lava); 3 deaths in 20 minutes pause. Auto-respawn can be turned off (`projRespawn`).
* Hunger mid-task: outdoor tasks (`EAT_DURING`) are frozen for an eating break, then re-plan via the epoch.
* Build rounds that place nothing 3 times in a row pause the project ("something is in the way").
* `decide()` runs inside a guard: an exception is logged and the controller waits 10 s.

### 8.4 Build rounds
`BuildController.startForProject()` runs the normal construction machinery with overrides (`projectRound`):
survival forced (the creative setting is untouched), base chests used as storage
(`ConstructionStorage.usesBase()`), no "stop if short" preflight, no stop on damage, no menu hints in chat.
When a round pauses itself (out of materials, stuck, starving) the project calls `stopQuietly()` and plans
again. The menu's Start refuses during a project; its Pause/Stop act on the project.

### 8.5 Respecting the player's world
* `BaseLayout.isProtected`: gathering never touches the base box, the schematic box (+2), farms, or anything
  within 3 blocks of a registered chest/workstation. Logs only from natural trees (non-persistent leaves at
  the top, standing on dirt). Only surface blocks visible from the air (client heightmap band + exposed), no
  x-ray; only loaded chunks within `projRadius`.
* Hunting: adults of the wanted type only, never named/leashed/in the base or a farm, always leaving two
  of a kind within 32 blocks.
* Baritone during project mode may not break chests, barrels, tables, furnaces, beds, torches or fence gates
  (`blocksToDisallowBreaking`) and avoids breaking a player's house materials (`blocksToAvoidBreaking`).
* Torches never go in the schematic box or on farms.
* New chests/tables/furnaces/beds go on free floor ≥ 2 blocks from the base edge, outside the schematic and
  farms, never next to another chest (no accidental double chests).

### 8.6 Options (`BotConfig.proj*`, Options tab "Project mode" + quick options on the Project screen)
`projLight`, `projLightLevel` (1 no spawns / 8 bright), `projArmor`,
`projDiamond` (needed / always / never), `projBurrow`, `projFarm`, `projHunt`, `projNight` (sleep / work / base), `projBuild` (as it
goes / at the end), `projRadius` (32 to 256), `projFoodStock` (4 to 128), `projRespawn`.

---

## 9. External API surface (porting checklist)

When updating, these are the names most likely to break. Search for them first.

### 9.1 Minecraft / NeoForge (26.1 names, with older equivalents)

| 26.1 name (used) | Older name / note | Used in |
|---|---|---|
| `GuiGraphicsExtractor` (`text`, `fill`, `fakeItem`, `enableScissor`) | `GuiGraphics` (`drawString`, `renderFakeItem`) | all screens, Sidebar |
| `Screen#extractRenderState`, `extractBackground`, `extractTransparentBackground` | `render`, `renderBackground` | all screens |
| `MouseButtonEvent` (`x()`, `y()`, `button()`, `hasShiftDown()`) | `mouseClicked(double,double,int)` | screens |
| `Identifier` | `ResourceLocation` | MinestructorClient, BaseData |
| `level.dimension().identifier()` | `.location()` | WorldStore |
| `ContainerInput` (PICKUP, QUICK_MOVE, SWAP) | `ClickType` | MenuClicker, ToolManager, ... |
| `MultiPlayerGameMode#handleContainerInput` | `handleInventoryMouseClick` | MenuClicker, ... |
| `handlePlaceRecipe(id, RecipeDisplayId, bool)` | (1.21.2+) | CraftJob |
| `useItemOn`, `useItem`, `continueDestroyBlock`, `attack`, `releaseUsingItem`, `handleCreativeModeItemAdd` | stable | many |
| `KeyMapping.Category` + `registerCategory` | string categories | MinestructorClient |
| `RegisterGuiLayersEvent#registerAboveAll` | (NeoForge) | MinestructorClient |
| `net.minecraft.gizmos.Gizmos.cuboid` / `GizmoStyle.stroke` | none; older versions need a render event + line renderer | ChestSelector, BaseMarker |
| `player.sendOverlayMessage` | `displayClientMessage(msg, true)` | ChestSelector, BaseMarker |
| `Inventory#setSelectedSlot`, `getSelectedSlot`, `getSuitableHotbarSlot`, `INVENTORY_SIZE` | `selected` field | many |
| Recipe book: `getRecipeBook().getCollections()`, `RecipeDisplayEntry`, `ShapedCraftingRecipeDisplay`, `ShapelessCraftingRecipeDisplay`, `FurnaceRecipeDisplay`, `SlotDisplayContext.fromLevel` | 1.21.2+ | CraftPlanner, SmeltScreen |
| `level.recipeAccess().propertySet(RecipePropertySet.FURNACE_INPUT...)`, `level.fuelValues()` | 1.21.2+ | Stations, SmeltJob |
| `BlockItem#getPlacementState(BlockPlaceContext)` (reflection) | name could change | PlacementSim |
| `DataComponents.FOOD`, `FoodProperties#nutrition/saturation` | 1.20.5+ | FoodManager |
| `Mob#isAggressive`, `getViewVector`, `EnderMan#isCreepy`, `Creeper#getSwellDir/getSwelling` | stable-ish | Guardian |
| `PlayerInteractEvent.RightClickBlock`, `InputEvent.InteractionKeyMappingTriggered`, `ClientTickEvent.Post` | NeoForge | listeners |
| `DataComponents.EQUIPPABLE` → `Equippable#slot()` (armour slot), equip by `gameMode.useItem` | 1.21.2+ (was `ArmorItem#getEquipmentSlot`) | ProjectController |
| `ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND` (shield to off hand) | stable | ProjectController |
| `LocalPlayer#respawn()`, `DeathScreen` | stable | ProjectController |
| `ServerboundPlayerCommandPacket.Action.STOP_SLEEPING`, `Player#isSleeping` | stable | SleepJob |
| `Level#isDarkOutside()` | 1.21.5+ (was `isNight` / `!isDay`) | ProjectController, SleepJob |
| `BlockState#isValidSpawn(level, pos, EntityType)`, `level.getBrightness(LightLayer.BLOCK, pos)` | stable; spawn rule "block light 0" since 1.18 | LightJob |
| `level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)`, `getChunkSource().hasChunk(cx, cz)` | stable | GatherJob |
| `LeavesBlock.PERSISTENT` (natural vs placed leaves) | stable | GatherJob |
| `IntegratedServer#getRecipeManager().getRecipes()` → `RecipeHolder#value().display()` | 1.21.2+ display API | RecipeBank |
| `ServerPacksSource.createVanillaTrustedRepository()`, `MultiPackResourceManager`, `FileToIdConverter.registry(Registries.RECIPE)` (`recipe/`, was `recipes/` before 1.21), `Recipe.CODEC` + `RegistryAccess#createSerializationContext` | NeoForge adds mod packs to the repository | RecipeBank |
| `ItemStack.isSameItemSameComponents`, `Level#getMinY` | 1.20.5+ / 1.21.2+ | ManualCraftJob, RecoverJob, ProjectController |
| `BaseTorchBlock`, `AbstractFurnaceBlock`, `CraftingTableBlock`, `BarrelBlock`, `BedBlock`, `FenceGateBlock` (protection list) | stable | BaritoneProfile |

### 9.2 Baritone API (1.18.0)
`BaritoneAPI.getProvider().getPrimaryBaritone()`, `getPathingBehavior().cancelEverything()`,
`getCustomGoalProcess().setGoalAndPath/isActive`, `getBuilderProcess().clearArea/buildOpenLitematic/isActive/
isPaused/pause/getMinLayer`, `getMineProcess().mine(int, Block...)/cancel/isActive`, goals `GoalBlock`,
`GoalGetToBlock`, `GoalNear`, `GoalXZ`, `GoalRunAway`, and these settings (all in `BaritoneProfile` +
`Guardian`): blockPlacementPenalty, buildSkipBlocks, buildIgnoreProperties, acceptableThrowawayItems,
allowPlace, allowBreak, autoTool, itemSaver, itemSaverThreshold, randomLooking, randomLooking113, freeLook,
blockFreeLook, smoothLook, smoothLookTicks, remainWithExistingLookDirection, renderPath, renderPathAsLine,
renderGoal, renderGoalAnimated, allowSprint, sprintAscends, sprintInWater, allowParkour, allowParkourPlace,
allowDiagonalDescend, allowWaterBucketFall, maxFallHeightNoWater, blockReachDistance, rightClickSpeed,
blockBreakSpeed, allowInventory, ticksBetweenInventoryMoves, inventoryMoveOnlyIfStationary, buildInLayers,
layerOrder, blocksToDisallowBreaking, blocksToAvoidBreaking (project mode). A removed/renamed setting = compile
error in `BaritoneProfile` (intended early warning). 

### 9.3 Forgematica / Litematica
`DataManager.getSchematicPlacementManager()` (`getSelectedSchematicPlacement`, `getAllSchematicsPlacements`,
`setSelectedSchematicPlacement`), `SchematicPlacement` (`getName`, `getOrigin`, `isEnabled`,
`getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED)`, `getEclosingBox` [sic]),
`selection.Box` (`getPos1/getPos2`), `MaterialCache.getInstance().getRequiredBuildItemForState`,
`SchematicWorldHandler.getSchematicWorld()` → `WorldSchematic#getBlockState`.

---

## 10. Porting guide

**New Minecraft/NeoForge version**
1. Make a sibling folder `minestructor/<version>` (its own branch named after the version), copy this project and
   update `gradle.properties`: Minecraft, NeoForge, and the Forgematica / MaFgLib / Foxified Class Tweaker versions
   for that Minecraft version; put the matching Baritone API jar (`baritone-api-neoforge-<v>.jar` from Baritone's
   GitHub releases) in `libs/` and set `baritone_jar`.
2. Build; fix compile errors using section 9 as the map. Typical areas: GUI rendering API, container click enum,
   recipe display classes, gizmos, key mapping registration, inventory selection accessors.
3. Check runtime-only assumptions: `PlacementSim` reflection (a warning in the log means it fell back to
   copied rules), `ServerData#ip`, `Gizmos` throwing outside collection (caught), and the property list in
   `PlacementPlanner.isSelfCorrecting` / `BaritoneProfile` `buildIgnoreProperties` (new self-updating
   blockstate properties need adding to both).
4. Run the offline planner tests (`tools/planner-tests`).
5. Smoke test in a world: open the menu (layout), mark a base, scan chests/stations, run each survival job,
   start a small build in survival and creative, and provoke a zombie and a skeleton.

**New Baritone**: watch `BaritoneProfile` settings, process method names, and goal constructors.
**New Forgematica**: watch the placement/manager/material-cache calls in `PlacementReader`, `BuildController`,
`AccessPlanner`, `TrapDetector`, `PlacementPlanner`, `BlockPlacer`, `Scaffold`.

## 11. Extending

* **New setting**: field in `BotConfig` (+ default, clamped load, save) → row in
  `BuilderMenuScreen.options()` → read it where needed. Decide whether `resetOptions` keeps it.
* **New survival job**: follow §4.3; handle the Guardian epoch (§4.4), wait for `UserActivity` before
  opening containers, eat at safe moments, deposit only `gainedSince` an inventory snapshot, keep timeouts on
  every wait; add a `SurvivalController` state + start method + tick case + cancel calls (in `end` and the
  left-world branch) + `activity` case; add a screen/button.
* **New per-world data**: add to `BaseData` (or a new store following its `sync`/`save` pattern) and reset
  any static caches in `WorldStore.onWorldChanged`.
* **New workstation type**: `Stations.Type` + `typeOf`. **New ore**: `Ores` entry. **New crop**: `Crops.seedOf`
  / `taskAt` / `isFarmCell`.
* **New outline**: draw from a tick method (gizmo collection) inside a try/catch for `IllegalStateException`.
* **Project mode, new need** (e.g. "keep a stack of ladders"): add a demand in `ProjectController.decide()`
  at the right priority (`addDemand`), plus a step that uses it once it's in stock.
* **Project mode, new raw source**: add it to `ItemSources.sourceOf` (kind, blocks/animals, pickaxe tier).
  Only list blocks that drop themselves without silk touch/shears.
* **Project mode, new recipe for multiplayer**: add a `fallback(...)` line in `RecipeBank.addFallbacks`.
* **Project mode, new task/job**: follow §4.3 + §4.4; add a `Task` value, its tick case and `activity` case,
  cancel it in `stopTask`, start it with `beginTask(task, goal, attemptKey, itemsItProduces)` so it's judged
  and held when fruitless, and add it to `EAT_DURING` if it's a long outdoor task that doesn't eat by itself.

---

## 12. Known limitations

* **Release note (if this is ever published):** say plainly that project mode is very buggy and early
  access, and that players should have all the materials the build needs before starting it.
* Locked recipes are crafted by hand in the grid, which servers with the `doLimitedCrafting` game rule
  refuse; a server that changed a vanilla recipe with its own data pack can differ from what the bot read
  (the unlocked recipe-book version is always preferred).
* `RestockTrip` takes whole stacks (can over-fetch slightly); chest capacity estimates assume 27/54 slots.
* `SmeltJob` waits on its own clock, which pauses during fights (waits longer, never shorter). Parked, it
  follows game time; a furnace whose chunk unloaded while the bot was far away is found still burning
  and visited again later (up to 4 extra visits per round).
* A parked smelt is collected when the current task ends, so a long mining trip can leave finished items
  waiting in the furnace for a few minutes.
* Farm/stations scans refuse bases over 4,000,000 blocks; very large farm boxes (> 200,000) are skipped.
* Crafting in the 2x2 grid with a full inventory can leave items in the grid until the inventory is opened.
* The ore finder is x-ray-like (Baritone knows hidden blocks); only use where allowed.
* Project mode:
  * Can't get nether/end blocks, mob-only loot (string, gunpowder, slime...), fish, or anything needing silk
    touch/shears; those are listed as "needs you" (put them in a base chest and resume).
  * It knows every recipe from the start (read from the game's data packs); locked ones are crafted by
    hand, which servers with the `doLimitedCrafting` game rule refuse.
  * Beds made are white (or the colour of the wool there's most of); armour is iron (diamond armour only if the player supplies it).
  * Gathering and hunting only see loaded chunks within `projRadius` of the base.
  * Built and smoke-tested at start-up; long autonomous runs in varied worlds still need real-world testing,
    so watch the first sessions and use "Try again"/N freely.

---

---

## 13. Documentation conventions

* Every class starts with a Javadoc: what it does, **how** (algorithm/state machine), **why** (the problem
  or constraint behind it), and **porting notes** for version-sensitive APIs.
* Every method and non-obvious field has a short Javadoc; tricky lines get `//` comments explaining why.
* When behaviour changes, update the class comment, this document (section 3 table, sections 6 to 8 details,
  section 9 API table, section 12 limitations), the README, and any tooltips in the screens that describe it.
* Record user-facing changes in `CHANGELOG.md`.
