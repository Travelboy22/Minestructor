# Minestructor

A client-only Forge mod for Minecraft 1.20.1 that turns your own character into a builder bot. Pick a Litematica schematic, press Start, and Minestructor takes over your player: it gathers the materials, crafts and smelts what it needs, places every block legitimately, cleans up its scaffolding, and keeps itself fed and safe while it works. It can also chop trees, mine, farm, look after your animals and fight off mobs on its own.

Everything is done the way a player would do it. Blocks are placed by looking at a visible face and clicking, within vanilla reach, from places a player could actually stand. Nothing is spawned in and nothing is teleported. The camera always turns smoothly and eased; nothing on screen flashes.

**Project mode is early access.** It is the most ambitious part of the mod and the least tested. Expect bugs, watch the first sessions, and have the materials a build needs in your chests before starting.

## Requirements

| Mod | Version | What it's for |
| --- | --- | --- |
| Minecraft | 1.20.1 | |
| Forge | 47.4.29 or newer (Java 17) | Mod loader |
| [Baritone API for Forge](https://github.com/cabaletta/baritone/releases/tag/v1.10.5) | 1.10.5 (`baritone-api-forge-1.10.5.jar`) | Pathfinding: how the bot walks, climbs and digs |
| [Forgematica](https://modrinth.com/mod/forgematica) | 0.1.13-mc1.20.1 | The Forge port of Litematica: schematics and placements |
| [MaFgLib](https://modrinth.com/mod/mafglib) | 0.1.14-mc1.20.1 | Library that Forgematica needs |

Use the API build of Baritone (the file with `api` in its name). Minestructor is client-only: servers don't need it. Using it on a multiplayer server may break that server's rules about automation, so check them first.

## Controls

All keys can be changed under Options > Controls, in the Minestructor category.

| Key | What it does |
| --- | --- |
| **B** | Open the Minestructor menu (also used to confirm corners when marking areas) |
| **N** | Stop whatever the bot is doing, right away |
| **K** | Release the mouse while the bot keeps working, so you can use other windows. Press K in game to take it back |
| **J** | Freecam: watch the bot from a camera that circles around it |

A sidebar on the left of the screen shows what the bot is doing and how far along it is.

---

## The menu

Press **B** to open the menu. It has four tabs: **Construction**, **Project**, **Survival** and **Options**.

### Construction: build a schematic

This tab builds a Litematica placement you have already loaded.

1. Load a schematic in Litematica and put the placement where you want it, as you normally would.
2. Open the menu and pick the placement from the list.
3. Choose **Mode**:
   - **Creative**: the bot builds from your creative inventory.
   - **Survival**: the bot uses what you carry plus your storage chests, and tells you when something is missing.
4. Optional: press **Select chests**, then punch the chests that hold your building materials. The bot fetches from them as it goes. **Use base** also lets it take from your survival base chests (see the Project tab).
5. Press **Start**. Press **Stop** or **N** to stop. Start again later to pick up where it left off.

**Materials** shows everything the build needs, what you have, and what is still missing.

Useful options on this tab:

- **Access stairs**: the bot builds one dirt staircase and walkways to reach high places, instead of putting dirt pillars everywhere.
- **Remove scaffolding**: takes all the temporary dirt down when the build is finished.
- **Stop if short**: after the first look at your materials, stops and lists what is missing if the build cannot be finished.
- **Camera**: see "Camera and comfort" below.

The bot checks its work as it goes. Wrong blocks, blocks placed facing the wrong way, and stray blocks inside the build are taken out and replaced.

#### Random house

The **Random house** button under the placement list designs a brand-new medieval house and places it right in front of you, with the door facing you. Each house is different. It might have timber framing and plaster or stone, steep roofs with dormers, cross-gabled wings and lean-tos, jettied upper floors, a stone chimney with a fire, shutters and window boxes, a door canopy with lanterns, a path and garden, and furnished rooms inside. A loading bar shows its progress while it compares dozens of designs and keeps the best one.

The house is saved to `schematics/minestructor/` and selected for building, so you can press Start straight away. You can also load the file again later from Litematica.

### Project: a whole build in survival, from scratch

Project mode plays survival by itself until a schematic is built. It gathers wood and stone, crafts tools and armor, smelts, farms, mines, lights the base, sleeps at night and defends itself. You only set it up once.

Set up your base first:

1. **Base area**: press **Set bounds of base**, walk to one corner and press **B**, then walk to the opposite corner and press **B**. **Edit…** lets you type exact coordinates. A green outline shows the area.
2. **Base chests**: **Select all chests in base** finds them for you, or **Set inventory of base** lets you punch the ones you want. **Base inventory** shows what is stored in them.
3. **Workstations**: **Find all** picks up the furnaces, crafting tables and similar blocks in the base, or **Select** lets you choose them yourself. Purple outlines show them.

Then open **Project mode…**, check the setup list, choose your settings, and press **Start**. **Resume** carries on with a saved project. Project mode never starts by itself, and **N** stops it at any time.

Project settings (under **More options…** and in the Options tab) include what it is allowed to do: mining, farming, hunting, expeditions to far-away biomes for things that do not grow near the base, sleeping or working at night, and building as it goes or all at the end.

### Survival: everyday tasks

Each button opens a small setup screen with a Start button. Finished goods go into your base chests when you have set some up.

- **Chop trees…**: cuts down whole trees of any kind, picks up the logs, saplings and apples, and replants. Works in a tree farm or out in a forest, until you stop it or a set amount is reached.
- **Mine…**: set where your mine starts and what to look for. The bot takes supplies from the base, digs down, strip-mines or tunnels, lights the way with torches, and brings everything home. It can do one trip or keep going.
- **Gather…**: collects sand, gravel, flint, clay, dirt, pumpkins, sugar cane and similar from the surface around you.
- **Farm…**: find or mark your farms, then harvest what is ripe and replant. It knows the different kinds of farm. It never breaks the bottom block of sugar cane, bamboo or cactus. It only takes melons and pumpkins, never their stems. It uses a sword on bamboo. It can farm once or every few minutes.
- **Husbandry…**: looks after the animals in your pens by your rules (see below).
- **Smelt…**: smelts ores, food, sand and more in your base furnaces, using items and fuel from the base chests.
- **Craft…**: crafts anything in your recipe book from what is in the base chests, including the steps in between (logs into planks into sticks).

**Running out of tools**: chopping and mining stop when the bot has no axe or pickaxe left. It walks back to the base, or stops where it is if you have no base. You can turn this off in the task's setup screen.

#### Husbandry

Hunting the animals in your pens would wipe them out, so husbandry follows rules you set for each kind of animal (cows, sheep, pigs, chickens, rabbits):

- **Keep at least**: never fewer adults than this; none of them are ever culled.
- **Up to**: breeds until there are this many.
- **Breed**: feeds pairs of adults their food, fetched from the base chests.
- **Cull extras**: culls adults above the "up to" number for meat. It never takes young, named or leashed animals, and always uses an axe or a bare hand, never a sword, so the sweep can't hit the others.
- **Extra**: milks cows, shears sheep, or picks up eggs.

**Find pens** detects fenced or walled areas with animals in them, or you can mark a pen yourself. The bot closes every gate it opens. It can also hunt wild animals outside your pens if you allow it, cook the meat, and repeat every few minutes.

#### Mobs

- **Fight for me**: kills the mobs that are coming at you right now, then stops once nothing has attacked for a few seconds. It does not go looking for more.
- **Hunt hostile mobs**: goes out and hunts zombies, skeletons, spiders, creepers, slimes and other hostile mobs within 32 blocks, picks up what they drop, and rests when hurt. It leaves endermen, piglins and other neutral mobs alone. Press N to stop.
- **Mobs: Fight or flee / Run away / Ignore**: what the bot does when mobs show up while it is busy with any other task.

**Stop task** stops the current survival task.

---

## Self-defence

Whatever the bot is doing, it watches for mobs that are coming for it.

- It fights with the best sword or axe it has. A shield it carries goes in the off hand, and it raises the shield in time to block incoming arrows and fireballs.
- Every hit is fully charged. When only one mob is close, it lands critical hits by jumping and striking on the way down. Against a group, it uses sword sweeps.
- It stays just outside a zombie's reach while staying inside its own, backs away from crowds so mobs come at it from one side, and goes for the mob that is hurting it most.
- It keeps its distance from creepers. If one starts to hiss, it blocks with a shield if it has one, and otherwise gets clear.
- It knows how to fight mounted mobs, such as zombies riding zombie horses, and mobs with spears.
- It decides whether to fight or run based on how strong the mobs are, its own gear and its health. When it is outnumbered or badly hurt, it runs toward the base, and as a last resort it digs a sealed shelter and waits until it is safe.

You can set how much it will take on, when to run, how far it watches, and whether it may dig shelters in the Options tab, under Mobs.

---

## Camera and comfort

- **Camera: Still**: your view stays calm while the bot works. The game still sees the bot looking at every block it places; only your screen does not turn.
- **Camera: Follow smoothly**: your view turns with the bot, gently eased. **Camera turning** sets how gentle.
- **Camera: Snap**: the view jumps straight to each target. This is the fastest, but it is abrupt.

Freecam (**J**) lets you watch the bot from outside. It can outline the player so you can see it through walls.

---

## Options

The Options tab has every setting in one place, grouped by topic:

- **Mobs**: fight or flee, how much to take on, when to run, emergency shelters, watch range.
- **Food**: when to eat.
- **Movement and camera**: camera style, sprinting, showing Baritone's planned path, inventory speed.
- **Construction**: placing speed, access stairs, scaffolding removal, what to do with blocks you cannot get in survival (substitute them or count them as needed), stop if short.
- **Survival**: wood as smelting fuel, where crafted items go, farming and mining repeats, torches in mines and in the base.
- **Project mode**: armor and shield, diamond tools, digging a first shelter, making a farm, mining, hunting, what to do at night, when to build, search range, expeditions, food to keep in stock, respawning after death.
- **Display**: outlines for the base and workstations, and the sidebar.

Every option has a tooltip explaining it.

---

## Tips

- Keep a few stacks of dirt or cobblestone in your inventory or chests. The bot uses them for scaffolding and takes them down afterwards.
- For survival builds, put your materials in chests the bot knows about (storage chests or base chests). It fetches only what it needs, as it needs it.
- **N** always stops everything immediately. You are always in control.
- If a build stops with blocks left, open **Materials** to see what it is waiting for.
- Settings and project progress are saved per world.

## Settings and data

There is no config file to edit by hand: every setting is in the menu's Options tab, with a tooltip each, and is saved per world and per server in `config/minestructor/worlds/<world>/settings.properties`. The same folder holds the base (bounds, chests and what they held, workstations, farms, pens, the mine), storage chests, the current project and the build history. Generated houses go to `schematics/minestructor/`.

The bot keeps its own activity log in `logs/minestructor.log` (capped at 5 MB) with a heartbeat line every minute during builds and projects. Attach it to bug reports.

## Testing status

Tested heavily: the build and scaffolding-cleanup planners (offline simulations and long in-game builds), legit placement, chest trips, the menus. Tested only briefly or not yet seen running in game: farm types other than wheat, the final version of the tree chopper, mounted mobs and spears, and building a generated medieval house in survival. Project mode as a whole is early access.

Checked in a dev client for this release (26.1.2, flat worlds): the mod loads with its dependencies; all four menu tabs, the Materials screen and the Chop trees setup open and work; Random house designs and places a house; a creative build of a generated house ran for 18 minutes (about 700 blocks, pillars and walking included) with no errors; N stops everything; freecam (J) works with the player outline; Chop trees took three trees, replanted and waited for regrowth; Fight for me equipped the shield, killed two husks at full health and ended by itself. Rechecked after moving to NeoForge 26.1.2.130 and MaFgLib 0.5.6: loading, every menu tab, switching between four worlds, resuming a half-finished creative build, Random house, Chop trees (with self-defence stepping in and handing back), Fight for me. In that retest Fight for me kept backing away for three minutes without finishing two husks: the nearly dead target stood behind the other husk, just out of reach. Fixed (the mob in the way is fought first); afterwards three husks went down in 7.5 seconds twice, a skeleton and husk together, and a creeper blast was blocked with the shield.

Then, on the final version (15 Dec 2026), with every problem found fixed and rechecked:
- every menu at the smallest window (427x240 GUI), after making the tall ones compress;
- a survival build from chests (47 blocks, scaffolding taken down), base and chest setup, smelting, crafting an iron pickaxe in 3 steps;
- a wheat farm (all 23 plots harvested and replanted, after a fix for plots hidden behind other crops);
- husbandry: breeding and shearing in a fenced pen, three runs in a row with every animal still inside and the gate shut (fixed: gates left open while it worked and picked up wool, working from inside the gateway, animals following the wheat, its own cow hit for standing in the way);
- mining in a normal world: a staircase from Y 101 to Y 32 with torches, strip mining, 9 ores, stopping when the last pickaxe broke (fixed: an entrance set on a tree, stairs giving up at a lake or a hillside, a step with no floor; mob hits no longer end a task under "Stop when hurt by other things");
- gathering 16 dirt; Hunt hostile mobs (6 kills, one line per hunt instead of two per mob).
Not checked: project mode, and scaffolding cleanup of a big build.

1.20.1 Forge port (20 Dec 2026), checked in a normal Forge 47.4.29 install on Java 17 (the release jar, not a dev client): loading with every mixin applied, the menus, Random house and a creative build, Fight for me, husbandry (breeding, shearing, the gate shut, every animal inside), crafting through the recipe book, freecam. The code is the 1.21.1 port rewritten for Java 17 and Forge's events.

1.21.1 port (20 Dec 2026), checked in a dev client on NeoForge 21.1.268: the menus (drawn through a small layer that maps Minecraft 26's screen calls onto 1.21.1's), Random house and a creative build, Fight for me, crafting through the recipe book, and husbandry rounds in a fenced pen (breeding, shearing, the gate shut, every animal still inside). The recipe code reads 1.21.1's full recipe list instead of 26.x's recipe-book displays.

## Known limitations

- 1.20.1 and 1.21.1: horizontal mouse inversion (a 26.x option) doesn't exist there, so freecam ignores it.
- 1.20.1: the dev client (`./gradlew runClient`) doesn't start because Baritone's mixin refmap uses production names; test with a normal Forge install instead.
- Project mode can't obtain Nether or End blocks, mob-only loot (string, gunpowder, slime balls), fish, or anything needing silk touch or shears. These are listed as "needs you".
- Locked recipes are crafted by hand in the grid, which servers with `doLimitedCrafting` refuse.
- Gathering and hunting only see loaded chunks within the search range of the base.
- The optional ore finder is x-ray-like and labelled as such.

## Building from source

```
./gradlew build
```

Needs JDK 17 (Gradle downloads one if none is installed). Built with ModDevGradle's legacy-Forge plugin; the jar in `build/libs/minestructor-<version>+1.20.1.jar` is reobfuscated for normal Forge installs. `./gradlew runClient` starts a dev client with Baritone, Forgematica and MaFgLib loaded. Forgematica and MaFgLib come from Modrinth's Maven; the Baritone API jar is in `libs/` (it is not on a Maven).

Code layout: `net.travelboy.minestructor.MinestructorMod` is the entry point; everything else is in `net.travelboy.minestructor.bot`, starting at `MinestructorClient` (key bindings, HUD and the per-tick loop). Every class starts with a comment on what it does, how and why; `docs/ARCHITECTURE.md` explains the whole design and how to port it. The offline planner tests are in `tools/planner-tests`. Six client mixins live in `net.travelboy.minestructor.mixin`.

## Branches

One branch per Minecraft version: `1.20.1` (Forge), `1.21.1`, `26.1.2` and `26.2` (NeoForge). There is no 26.3 build yet because Forgematica has no 26.3 version. There is no 26.3 build yet because Forgematica has no 26.3 version.

## Links

- CurseForge: https://www.curseforge.com/minecraft/mc-mods/minestructor
- Source: https://github.com/Travelboy22/Minestructor
- Issues: https://github.com/Travelboy22/Minestructor/issues

## License and credit

MIT, see `LICENSE`. Made by Travelboy22. Baritone, Forgematica and MaFgLib belong to their own authors and are not bundled.
