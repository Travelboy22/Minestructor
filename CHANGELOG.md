# Minestructor 1.0.1 (Minecraft 26.2, NeoForge)

First build for Minecraft 26.2 (NeoForge 26.2.0.95 or newer, Baritone API 1.19.0, Forgematica 0.5.0+mc26.2, MaFgLib 0.5.6+mc26.2). Same features and fixes as 1.0.1 for 26.1.2.


Rebuilt from the ground up as a clean, standalone mod, then tested feature by feature in game. Everything the 1.0.0 file did is still here; this release is about it working properly. Needs NeoForge 26.2.0.95 or newer.

Fixes found in testing:

- Husbandry no longer lets animals out. A gate it opened is shut as soon as it is through it (while working, picking up wool and walking to the chests, not only at the end), it never works while standing in an open gateway, it puts the wheat away between feedings so the herd doesn't follow it out, it never hits its own penned animals for standing in the way, it never puts down a block by the fence to step over it (the animals followed over that block), and an animal standing right by the gate is now reached instead of given up on.
- Fight for me no longer backs away for minutes without finishing a mob: when the target is out of reach behind another mob, it fights the one in the way first.
- Farms: plots hidden behind neighbouring crops are retried from right next to them instead of being skipped.
- Mining: the stairs turn aside at water, lava or an open hillside and keep going down instead of giving up near the surface; a step with no floor is patched with a block; the entrance can't be set while standing on a tree.
- "Stop when hurt by other things" no longer stops a task because a mob hit you; mobs are left to the self-defence, as the option says.
- Hunt hostile mobs and Fight for me no longer post a chat line for every mob.
- Every menu fits a small window (down to a 427 by 240 GUI); the Mining screen's messages are no longer hidden behind a button; "Add farm" is now "Mark a farm"; old hints pointing to the Survival tab now point to the Project tab.
- Forgematica for 26.2 is still a beta: its warning about an outdated "logoFile" setting on the loading screen is harmless.

Project mode is still early access: have all the materials a build needs in your chests before you start.

# Minestructor 1.0.0 (Minecraft 26.1.2, NeoForge)

First release.

- Construction: builds the selected Litematica (Forgematica) placement in creative or survival with legit placements only (visible face, vanilla reach, a real click from a spot a player could stand on). Plans the whole build up front, fetches materials from registered chests, climbs on temporary dirt and takes all of it down afterwards. Checks the finished build block by block and redoes wrong or stray blocks.
- Random house: designs a new medieval house behind a loading bar and places it as a schematic in front of you.
- Project mode (early access, expect bugs): plays survival on its own until a schematic is built. Have the build's materials in your chests before starting for the best results.
- Survival tab: chop trees, mine, gather, farm (every farm type), husbandry with pens and per-animal rules, smelt, craft, Fight for me and Hunt hostile mobs.
- Self-defence at all times: shields, critical hits, sweeps, projectile blocking, creeper handling, fight or flee by strength.
- Smooth, eased camera; "Still" camera mode; freecam (J); free mouse (K); stop everything (N); menu (B).
- Requires Baritone API for NeoForge 1.18.0, Forgematica 0.5.1+mc26.1.2, MaFgLib 0.5.6+mc26.1.2 and Foxified Class Tweaker 0.1.2, on NeoForge 26.1.2.130 or newer. Client-only. Use MaFgLib 0.5.6: 0.5.7 crashes when a second world is opened.
