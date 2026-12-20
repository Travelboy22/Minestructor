package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.Settings;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.FenceGateBlock;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Applies Minestructor's calm, server-friendly Baritone settings while the bot runs, and puts the
 * player's own Baritone settings back when it stops.
 *
 * <h2>How</h2>
 * Baritone settings are global mutable objects ({@code Settings.Setting#value}). {@link #set}
 * remembers each setting's original value the FIRST time it's changed (putIfAbsent), so applying
 * the profile several times during one build still restores the player's real values. Restoring
 * resets every remembered setting and clears the memory. Settings are never written to Baritone's
 * settings file, so a crash can't permanently change the player's Baritone config.
 *
 * <h2>Highlights</h2>
 * <ul>
 *   <li>{@code buildSkipBlocks}: special blocks (beds, doors, torches...) Baritone must leave for
 *       {@link BlockPlacer}. Built from the ORIGINAL list each time, so it never accumulates.</li>
 *   <li>{@code buildIgnoreProperties}: properties the world fixes up itself (stair shape, fence
 *       connections, power...). Without this Baritone sees a stair waiting for its neighbour as
 *       "wrong", breaks it and places it again forever.</li>
 *   <li>{@code acceptableThrowawayItems}: only dirt may be used to pillar/bridge (see {@link Scaffold}).</li>
 *   <li>Comfort: no random looking, free look, optional smooth look or completely still camera
 *       ({@link BotConfig#cameraStill}) for the seizure-safety requirement.</li>
 *   <li>Movement: no parkour, no diagonal descend, no water-bucket falls, max fall 3; sprint-swimming
 *       in water; paths keep away from hostile mobs ({@code avoidance}, radius 8).</li>
 *   <li>Pace: vanilla reach 4.5, place/break/inventory delays from {@link BotConfig}.</li>
 *   <li>Project mode only: {@code blocksToDisallowBreaking} gets every chest, barrel, crafting
 *       table, furnace, bed, torch and fence gate (the base's own things) plus doors, trapdoors, glass,
 *       panes, wool, carpets, banners, bookshelves and lanterns (a player's house).
 *       {@code blocksToAvoidBreaking} gets planks, wooden
 *       stairs/slabs/fences, bricks and stone bricks (house walls; expensive, not forbidden, because
 *       mineshafts and ruins have them too). Vines go in {@code blocksToAvoid}, so Baritone cuts through
 *       them instead of getting tangled climbing them.</li>
 * <li>Breaking and placing ({@code breakRule}): during the climbing-dirt cleanup Baritone may break
 *       nothing and place nothing, except while it builds a planned pillar; once only the special blocks of a
 *       build are left ("finishing touches") it may break nothing on its way to them, only the spot it's
 *       clearing for one.</li>
 * </ul>
 *
 * <h2>Porting notes</h2>
 * Setting names come from Baritone's {@code Settings} class (API 1.18.0). If a setting is renamed
 * or removed in a newer Baritone, this class fails to compile, which is the intended early
 * warning. {@code randomLooking113} only exists in some Baritone branches.
 */
public final class BaritoneProfile {
	/** Original value of every setting this profile changed (restored by {@link #restore()}). */
	private static final Map<Settings.Setting<?>, Object> originals = new LinkedHashMap<>();
	private static boolean applied = false;

	private BaritoneProfile() {
	}

	/** True while the profile is applied. */
	public static boolean isApplied() {
		return applied;
	}

	/**
	 * Applies the build profile.
	 *
	 * @param skipBlocks        block types Baritone should leave alone (special blocks Minestructor places itself)
	 * @param discouragePillars true once access stairs exist: placing blocks costs much more in
	 *                          Baritone's path costs (80 vs 20), so it walks the stairs instead of pillaring
	 */
	public static void apply(Set<Block> skipBlocks, boolean discouragePillars) {
		Settings s = BaritoneAPI.getSettings();

		// With planned access stairs, make Baritone strongly prefer walking over placing dirt to climb.
		set(s.blockPlacementPenalty, discouragePillars ? 80.0 : 20.0);

		// Baritone can't build beds/doors/tall plants; treat them as done and let us place them.
		List<Block> skip = new ArrayList<>(originals.containsKey(s.buildSkipBlocks) ? castList(originals.get(s.buildSkipBlocks)) : s.buildSkipBlocks.value);
		for (Block b : skipBlocks)
			if (!skip.contains(b))
				skip.add(b);
		// Non-survival blocks (option): skip barriers, bedrock...; build grass as dirt etc. (NonSurvival).
		if (NonSurvival.enabled()) {
			for (Block b : NonSurvival.skipBlocks())
				if (!skip.contains(b))
					skip.add(b);
			set(s.buildSubstitutes, NonSurvival.substitutes());
		}
		// Water, lava, the dragon egg and the items the player skipped on the Materials page.
		for (Block b : SkippedItems.skipBlocks(BuildController.placement()))
			if (!skip.contains(b))
				skip.add(b);
		// Grass that spread onto the build's dirt counts as dirt (always, option on or off).
		set(s.buildValidSubstitutes, NonSurvival.validSubstitutes(NonSurvival.enabled()));
		set(s.buildSkipBlocks, skip);
		// (test feedback: "it's jumping on a dirt, backing off, breaking it, replacing it, then doing it
		// again"): Baritone's builder pillars up on its scaffolding dirt to reach a block, then sees that dirt
		// standing where the schematic wants air, calls it wrong, steps off and breaks it, and needs it again to
		// reach the next block: round and round. Scaffolding in an air spot now counts as fine for the builder
		// ({@code buildIgnoreBlocks}: "air wanted, this block there = correct"); Minestructor's own scaffold
		// cleanup ({@link Scaffold}) takes the dirt it placed down when the build is finished. Blocks the
		// schematic does want are unaffected: dirt where stone belongs is still wrong and gets replaced.
		// (test log: "Couldn't clear the space for Oak Log at 32 -55 12 (Dirt is there)"): that rule also told
		// every clearArea "dirt where air is wanted is fine", so the placer's own clearing (and the site clearing's
		// dirt mounds) did nothing to dirt. It now applies only while a build round runs, and is lifted while
		// the placer deliberately clears (updateGuard, with allowBuildBreaks).
		ignoreBase = new ArrayList<>(originals.containsKey(s.buildIgnoreBlocks) ? castList(originals.get(s.buildIgnoreBlocks)) : s.buildIgnoreBlocks.value);

		// Properties the world sets by itself after placing (stair corners, fence connections, power...).
		// Without this Baritone sees e.g. a straight stair waiting for its neighbour as "wrong",
		// breaks it and places it again, forever.
		List<String> ignore = new ArrayList<>(List.of("shape", "north", "east", "south", "west", "up", "powered", "power", "occupied", "snowy", "distance",
				"persistent", "waterlogged"));
		set(s.buildIgnoreProperties, ignore);

		// Scaffolding: the only blocks Baritone may use to pillar up or bridge.
		List<Item> scaffold = Scaffold.items();
		if (!scaffold.isEmpty())
			set(s.acceptableThrowawayItems, scaffold);
		set(s.allowPlace, true);
		set(s.allowBreak, true);
		finishing = false; // A new round starts with normal breaking (finishingTouches turns it off again)
		projectDone = false;

		// Always mine with the best tool on the hotbar, and don't break tools that are almost worn out.
		set(s.autoTool, true);
		// (test feedback: "use tools until they break, it has a bunch of tools with like 5 hits
		// left"): no item saver. Tools are used up; the project makes a new one when one breaks.
		set(s.itemSaver, false);

		// Visual comfort: no random head wobble; no snapping camera unless the player chose "Snap".
		set(s.randomLooking, 0.0);
		set(s.randomLooking113, 0.0);
		set(s.freeLook, true);
		set(s.blockFreeLook, BotConfig.cameraStill);
		set(s.smoothLook, !BotConfig.cameraStill && !BotConfig.cameraSnap); // snap: Baritone turns instantly too
		set(s.smoothLookTicks, Math.max(1, Math.round(BotConfig.smoothLookTicks / SmoothLook.SPEEDUP))); // Baritone's own turns 35% quicker too
		set(s.remainWithExistingLookDirection, true);

		// Calm rendering.
		set(s.renderPath, BotConfig.showPath);
		set(s.renderPathAsLine, true);
		set(s.renderGoal, BotConfig.showPath);
		set(s.renderGoalAnimated, false);

		// Walking-style movement, nothing acrobatic.
		set(s.allowSprint, BotConfig.allowSprint);
		set(s.sprintAscends, BotConfig.allowSprint);
		// Swim properly (the sprint-swim, like holding Ctrl in water) instead of slowly wading: much
		// faster and it keeps the head up less often in the way. Always on, whatever the sprint option.
		set(s.sprintInWater, true);
		set(s.allowParkour, false);
		set(s.allowParkourPlace, false);
		set(s.allowDiagonalDescend, false);
		set(s.allowWaterBucketFall, false);
		set(s.maxFallHeightNoWater, 3);
		// Paths keep a distance from hostile mobs (Baritone's own mob avoidance), so walking to a job
		// doesn't lead straight through a crowd.
		set(s.avoidance, true);
		set(s.mobAvoidanceRadius, 8);
		set(s.mobAvoidanceCoefficient, 1.5);

		// Vanilla-paced interaction.
		set(s.blockReachDistance, 4.5f);
		set(s.rightClickSpeed, BotConfig.placeDelayTicks);
		set(s.blockBreakSpeed, BotConfig.breakDelayTicks);

		// Let Baritone pull blocks from the main inventory to the hotbar, gently.
		set(s.allowInventory, true);
		set(s.ticksBetweenInventoryMoves, BotConfig.inventoryMoveDelayTicks);
		set(s.inventoryMoveOnlyIfStationary, true);

		// Building.
		set(s.buildInLayers, BotConfig.buildInLayers);
		set(s.layerOrder, false); // bottom to top

		// Project mode: never break the base's own furniture, lights and gates, and make breaking a
		// player's house walls expensive so Baritone walks around them. Both
		// lists are built from the player's ORIGINAL lists each time, so they never accumulate.
		neverBase = new ArrayList<>(originals.containsKey(s.blocksToDisallowBreaking) ? castList(originals.get(s.blocksToDisallowBreaking)) : s.blocksToDisallowBreaking.value);
		if (ProjectController.isRunning()) {
			List<Block> never = new ArrayList<>(originals.containsKey(s.blocksToDisallowBreaking) ? castList(originals.get(s.blocksToDisallowBreaking))
					: s.blocksToDisallowBreaking.value);
			for (Block b : projectProtected())
				if (!never.contains(b))
					never.add(b);
			set(s.blocksToDisallowBreaking, never);
			neverBase = new ArrayList<>(never);
			List<Block> avoid = new ArrayList<>(originals.containsKey(s.blocksToAvoidBreaking) ? castList(originals.get(s.blocksToAvoidBreaking)) : s.blocksToAvoidBreaking.value);
			for (Block b : houseStructure())
				if (!avoid.contains(b))
					avoid.add(b);
			set(s.blocksToAvoidBreaking, avoid);
			// Vines: Baritone tries to climb or walk through hanging vines and gets tangled. As "blocks to
			// avoid" they're an obstacle it simply cuts through (or walks around) instead.
			List<Block> vines = new ArrayList<>(originals.containsKey(s.blocksToAvoid) ? castList(originals.get(s.blocksToAvoid)) : s.blocksToAvoid.value);
			for (Block b : List.of(Blocks.VINE, Blocks.CAVE_VINES, Blocks.CAVE_VINES_PLANT))
				if (!vines.contains(b))
					vines.add(b);
			set(s.blocksToAvoid, vines);
			set(s.allowVines, false);
		}

		// (test feedback: "it was placing logs, then breaking them to get to other blocks right away;
		// it could have just jumped around it"): while a build runs, breaking the kinds of blocks the
		// build is made of is made very expensive for every path (our own placer's walks too, not only
		// Baritone's builder), and breaking a block that's already right costs Baritone's builder more,
		// so it goes around or over instead. Plain terrain (dirt, stone, sand...) stays cheap to dig.
		// The build kinds are added in updateGuard (so a new material report or the placer's
		// deliberate clearing updates them at once), and they cost far more than before.
		if (BuildController.isActiveWork())
			set(s.breakCorrectBlockPenaltyMultiplier, 50.0);
		List<Block> base = new ArrayList<>(s.blocksToAvoidBreaking.value);
		base.removeAll(guardAdded);
		baseAvoid = base;
		baseMultiplier = originals.containsKey(s.avoidBreakingMultiplier) ? (Double) originals.get(s.avoidBreakingMultiplier) : s.avoidBreakingMultiplier.value;
		if (baseMultiplier >= 1.0)
			baseMultiplier = 0.1; // A value >= 1 left over from the old bug would ENCOURAGE breaking house blocks
		applied = true;
		updateGuard();
		breakRule(); // A profile applied again mid-cleanup keeps the cleanup's no-break/no-place rules
	}

	/**
	 * (test feedback: "it's building logs, then going up and mining straight through them, when all
	 * it had to do was walk one block in any direction and nerdpole past it"; breaking shouldn't be
	 * forbidden, just the very last resort). Two things were wrong with the earlier version:
	 * <ul>
	 *   <li>Too cheap: x40 on a log Baritone mines in ~12 ticks is ~480, while one pillar block costs ~80
	 *       ({@code blockPlacementPenalty} in project mode), so a few pillar blocks plus a step aside could
	 *       lose to tunnelling. Now x{@value #BUILD_BREAK_MULTIPLIER}: a build block costs as much as
	 *       ~30 pillar blocks or hundreds of steps, so any way around wins, but a sealed-in spot can still be
	 *       reached by breaking.</li>
	 *   <li>Often not active: the build kinds were only added when {@link #apply} ran with the material
	 *       report already read, which at a build's start it often wasn't. {@link #setBuildBlocks} now
	 *       updates the list at once.</li>
	 * </ul>
	 * While {@link BlockPlacer} deliberately clears a spot or takes out a blocker, the extra cost is
	 * lifted ({@link #allowBuildBreaks}).
	 * <p>
	 * (test feedback: "it's still going through logs and blocks it placed without a care in the
	 * world"): {@code avoidBreakingMultiplier} multiplies the MINING SPEED Baritone assumes for the avoided
	 * blocks (its ToolSet: speed x multiplier; Baritone's default is 0.1, i.e. 10x slower = avoided), not
	 * the cost. The earlier values of 40 and 200 therefore made the build's own blocks 40-200x FASTER to dig than
	 * anything else, so tunnelling through them was always the cheapest path. It is now 1/200: each build
	 * block costs 200x its normal mining time (a log ~2400 ticks, ~30 pillar blocks), so walking around or
	 * nerdpoling wins, and breaking stays possible as a very last resort.
	 */
	private static final double BUILD_BREAK_MULTIPLIER = 1.0 / 200.0;
	/** {@code blocksToAvoidBreaking} without the build kinds {@link #updateGuard} added. */
	private static List<Block> baseAvoid = List.of();
	/** {@code avoidBreakingMultiplier} to use when the guard is off (Baritone's default 0.1: avoided blocks mine 10x slower). */
	private static double baseMultiplier = 0.1;
	/** Blocks {@link #updateGuard} added to the avoid list (so they can be taken off again). */
	private static final java.util.Set<Block> guardAdded = new java.util.HashSet<>();
	/** True while the placer is deliberately breaking (CLEARING / REMOVE). */
	private static boolean buildBreaks = false;

	/** Lifts (true) or restores (false) the build-block guard; cheap when nothing changes. */
	static void allowBuildBreaks(boolean on) {
		if (buildBreaks == on)
			return;
		buildBreaks = on;
		updateGuard();
		breakRule();
	}

	/** True while the climbing dirt is being taken down (dirt must not count as "fine" then). */
	private static boolean scaffoldClear = false;

	/** Called by {@link Scaffold} when cleanup starts (true) and ends (false); cheap when nothing changes. */
	static void clearingScaffold(boolean on) {
		if (scaffoldClear == on)
			return;
		scaffoldClear = on;
		updateGuard();
		// During the cleanup, putting down new dirt costs a lot more, so Baritone walks there over the
		// house, stairs and existing dirt (the cleanup picks spots it can walk to) and only pillars as a last resort.
		try {
			Settings s = BaritoneAPI.getSettings();
			if (on) {
				pillarPenaltyBefore = s.blockPlacementPenalty.value;
				set(s.blockPlacementPenalty, 300.0);
			} else if (pillarPenaltyBefore != null) {
				set(s.blockPlacementPenalty, pillarPenaltyBefore);
				pillarPenaltyBefore = null;
			}
			// (test feedback: "it just broke two cobblestone; it should never break blocks during the final cleanup,
			// just the dirt"): Baritone may not break anything at all while the cleanup runs (breakRule). It only walks
			// (and builds the planned pillars); every block that comes down is broken by the cleanup itself, and only
			// ever climbing dirt (or grass that grew on it). The planner only plans walks that need no breaking.
			// Nor place anything, except while it builds a planned pillar (cleanupClimb): the plan knows
			// exactly which dirt goes where, so a walk must never put down dirt of its own.
			if (!on)
				climbing = false;
			breakRule();
		} catch (Throwable ignored) {
		}
	}

	/**
	 * (test feedback: "and holy shit it just broke a ton of blocks"): once every normal block of the build is
	 * in place and only the special blocks (torch, bed, door...) are left, Baritone may not break anything while it
	 * walks to them: the house is finished, and the climbing dirt around it is the cleanup's job. Before this, the
	 * round that put back a missing torch right after the cleanup let Baritone dig its way through dirt and
	 * anything else cheap on the way. Clearing the special block's own spot still works (the placer lifts the ban
	 * for that, see {@link #allowBuildBreaks}).
	 */
	static void finishingTouches(boolean on) {
		if (finishing == on)
			return;
		finishing = on;
		breakRule();
	}

	private static boolean finishing = false, climbing = false, projectDone = false, carefulWalk = false, onBuild = false, penWork = false;

	/**
	 * Husbandry is working in a pen (feeding, shearing, picking up drops, shutting gates): Baritone may neither place
	 * nor break anything, so it goes in and out through the gate like a player. It used to put a dirt block by the
	 * fence to hop over it, and the animals then jumped out over that block.
	 */
	static void penWork(boolean on) {
		if (penWork == on)
			return;
		penWork = on;
		breakRule();
	}

	/** A {@link CarefulMover} walk is going on: no sprinting. */
	static void carefulWalk(boolean on) {
		if (carefulWalk == on)
			return;
		carefulWalk = on;
		breakRule();
	}

	/**
	 * The bot is up on the build (above its lowest layer, inside its box): no sprinting for Baritone's builder
	 * either (sprint momentum on stairs and roofs slid it off: "it slid on the stairs and fell down a lot").
	 */
	static void onBuild(boolean on) {
		if (onBuild == on)
			return;
		onBuild = on;
		breakRule();
	}

	/**
	 * The project is finished and the bot walks to its shelter: no placing (and, with {@link #finishingTouches},
	 * no breaking). Off again with {@link #apply} or {@link #restore}.
	 */
	static void projectDone(boolean on) {
		if (projectDone == on)
			return;
		projectDone = on;
		breakRule();
	}

	/**
	 * Baritone may break: never during the cleanup; during finishing touches only while the placer clears a spot.
	 * Baritone may place: always, except during the cleanup, where only a planned pillar is built.
	 */
	private static void breakRule() {
		if (!applied)
			return;
		try {
			Settings s = BaritoneAPI.getSettings();
			set(s.allowBreak, !scaffoldClear && (!finishing || buildBreaks) && !penWork);
			// Nothing placed on the walk home once the project is done (that dirt was never tracked: pink blocks
			// left on the finished roof).
			set(s.allowPlace, (!scaffoldClear || climbing) && !projectDone && !penWork);
			// No sprinting during the cleanup: it walks on roofs and pillar tops, and sprint momentum slid it off.
			// And none on a careful walk (the builder's walks to its placing spots) or up on the build.
			set(s.allowSprint, !scaffoldClear && !carefulWalk && !onBuild && BotConfig.allowSprint);
			// (test feedback: "it's breaking cobblestone to walk down to break the dirt, even though it could easily
			// have broken the dirt in the first place; it should be dis-incentivised from breaking blocks"; then "it would
			// have to be a hell of a detour to justify breaking blocks"): Baritone's cost for breaking a block on the way, on
			// top of the time it takes, is 100 (its default 2 is less than one block of walking, so it dug rather than went
			// round): a block broken costs as much as about 22 blocks of walking, everywhere. Not higher: with a placing
			// cost of 300 its path search ran out of time even where a pillar was the only way.
			set(s.blockBreakAdditionalPenalty, 100.0);
			set(s.sprintAscends, !scaffoldClear && !carefulWalk && !onBuild && BotConfig.allowSprint);
		} catch (Throwable ignored) {
		}
	}

	/**
	 * While the cleanup deliberately builds a planned climbing pillar, placing costs the normal amount
	 * again. With the cleanup's 300 per block, a 6-block pillar was so expensive that Baritone's path search ran
	 * out of time and gave up (log: "couldn't walk to 11 -52 3" every 2 seconds for 6 minutes).
	 */
	static void cleanupClimb(boolean on) {
		if (!scaffoldClear)
			return;
		try {
			Settings s = BaritoneAPI.getSettings();
			set(s.blockPlacementPenalty, on ? (pillarPenaltyBefore != null ? pillarPenaltyBefore : 20.0) : 300.0);
			climbing = on;
			breakRule(); // Placing only while building a planned pillar
		} catch (Throwable ignored) {
		}
	}

	/** Baritone's placement penalty from before the cleanup raised it. */
	private static @org.jetbrains.annotations.Nullable Double pillarPenaltyBefore = null;

	/** Sets {@code blocksToAvoidBreaking} and its multiplier: the base list, plus the build kinds while a build runs. */
	private static void updateGuard() {
		if (!applied)
			return;
		Settings s = BaritoneAPI.getSettings();
		List<Block> avoid = new ArrayList<>(baseAvoid);
		guardAdded.clear();
		boolean on = BuildController.isActiveWork() && !buildBreaks && !buildBlocks.isEmpty();
		if (on)
			for (Block b : buildBlocks)
				if (!TERRAIN.contains(b) && !avoid.contains(b)) {
					avoid.add(b);
					guardAdded.add(b);
				}
		set(s.blocksToAvoidBreaking, avoid);
		set(s.avoidBreakingMultiplier, on ? BUILD_BREAK_MULTIPLIER : baseMultiplier);
		// Scaffold dirt in an air spot counts as fine only during a build round, not while clearing.
		List<Block> ignore = new ArrayList<>(ignoreBase);
		if (BuildController.isActiveWork() && !buildBreaks && !scaffoldClear) // Not during the cleanup either
			for (Item it : Scaffold.items())
				if (it instanceof net.minecraft.world.item.BlockItem bi && !ignore.contains(bi.getBlock()))
					ignore.add(bi.getBlock());
		set(s.buildIgnoreBlocks, ignore);
		// (test feedback: "it just broke logs to get to the dirt, it should literally never do that"): during the
		// dirt cleanup the build is finished, so breaking any of it is never right. Every kind of block the build is
		// made of (except natural ground and the scaffold dirt itself) goes on blocksToDisallowBreaking: a hard
		// ban, not just a high cost, so Baritone walks, climbs or gives up instead.
		List<Block> never = new ArrayList<>(neverBase);
		// (test feedback: "it went to the bed and broke a glass pane and a cobble wall to get there faster"): whenever
		// the project is doing anything other than building (sleeping, fetching, gathering, walking to the shelter), the
		// kinds of block the build is made of can't be broken either, so Baritone walks round, through the doors.
		boolean outsideBuild = !scaffoldClear && ProjectController.isRunning() && !ProjectController.building();
		if ((scaffoldClear || outsideBuild) && buildBlocks.isEmpty())
			buildBlocks.addAll(PlacementReader.lastTypes());
		if (outsideBuild) {
			// Only kinds that never grow or lie around naturally: logs, stone, soil, sand, ores and leaves stay breakable,
			// because gathering and mining need them; planks, stairs, slabs, walls, panes, glass, cobblestone... can't be.
			for (Block b : buildBlocks)
				if (!natural(b) && !never.contains(b))
					never.add(b);
		}
		if (scaffoldClear) {
			java.util.Set<Block> scaffoldBlocks = new java.util.HashSet<>();
			for (Item it : Scaffold.items())
				if (it instanceof net.minecraft.world.item.BlockItem bi)
					scaffoldBlocks.add(bi.getBlock());
			for (Block b : buildBlocks)
				if (!TERRAIN.contains(b) && !scaffoldBlocks.contains(b) && !never.contains(b))
					never.add(b);
			for (Block b : houseStructure())
				if (!never.contains(b) && !scaffoldBlocks.contains(b))
					never.add(b);
			for (Block b : BuiltInRegistries.BLOCK) // logs and wood always, whether or not this build uses them
				if ((b.defaultBlockState().is(BlockTags.LOGS) || b.defaultBlockState().is(BlockTags.WOODEN_DOORS) || b.defaultBlockState().is(BlockTags.WOODEN_TRAPDOORS))
						&& !never.contains(b))
					never.add(b);
		}
		set(s.blocksToDisallowBreaking, never);
	}

	/** A kind of block found in nature that the bot may need to gather or dig through (not stripped logs). */
	private static boolean natural(Block b) {
		var st = b.defaultBlockState();
		String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
		if (path.startsWith("stripped_"))
			return false;
		return st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES) || st.is(BlockTags.BASE_STONE_OVERWORLD) || st.is(BlockTags.BASE_STONE_NETHER) || st.is(BlockTags.DIRT)
				|| st.is(BlockTags.SAND) || path.endsWith("_ore") || b == Blocks.GRAVEL || b == Blocks.CLAY || b == Blocks.SNOW_BLOCK || b == Blocks.GRASS_BLOCK;
	}

	/** {@code blocksToDisallowBreaking} as set up for the job (without the cleanup's build ban). */
	private static List<Block> neverBase = new ArrayList<>();

	/** {@code buildIgnoreBlocks} without the scaffold blocks. */
	private static List<Block> ignoreBase = new ArrayList<>();

	/** Blocks the build is made of, from the latest material report. */
	private static final java.util.Set<Block> buildBlocks = new java.util.HashSet<>();
	/** Natural ground the bot must still dig through freely, even when the build uses it. */
	// Cobblestone and cobbled deepslate are no longer "terrain": they're never natural ground (only what
	// a player placed), so when the build uses them they're as protected as planks.
	// (test feedback: "it just broke stone to get into the house instead of walking around; it should always
	// prioritize walking around to breaking blocks"): stone, deepslate, sand, andesite, diorite, granite, tuff, clay and
	// netherrack are now protected too whenever the build uses them (a stone wall is a wall). Only loose soil stays
	// cheap: dirt and grass (the bot's own climbing dirt has to come down easily, and a bump in the ground is fine to
	// dig), gravel and snow.
	private static final java.util.Set<Block> TERRAIN = java.util.Set.of(Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.COARSE_DIRT, Blocks.GRAVEL, Blocks.SNOW_BLOCK);

	/** Records which blocks the current build is made of (called on every recount of the build). */
	static void setBuildBlocks(MaterialReport r) {
		buildBlocks.clear();
		for (Item i : r.needed().keySet())
			if (i instanceof net.minecraft.world.item.BlockItem bi)
				buildBlocks.add(bi.getBlock());
		buildBlocks.addAll(r.multiPartBlocks());
		buildBlocks.addAll(PlacementReader.lastTypes()); // already placed kinds too
		updateGuard(); // New kinds are guarded right away
	}

	/**
	 * Every chest, barrel, crafting table, furnace, bed, torch and fence gate type, plus what a
	 * player's house is made of that's never part of natural terrain: doors, trapdoors, glass and
	 * panes, wool, carpets, banners, bookshelves, lanterns (computed once).
	 */
	private static @Nullable List<Block> projectProtected;

	private static List<Block> projectProtected() {
		List<Block> l = projectProtected;
		if (l == null) {
			l = new ArrayList<>();
			for (Block b : BuiltInRegistries.BLOCK) {
				var st = b.defaultBlockState();
				if (b instanceof ChestBlock || b instanceof BarrelBlock || b instanceof CraftingTableBlock || b instanceof AbstractFurnaceBlock || b instanceof BedBlock
						|| b instanceof BaseTorchBlock || b instanceof FenceGateBlock || st.is(BlockTags.DOORS) || st.is(BlockTags.TRAPDOORS) || st.is(BlockTags.IMPERMEABLE)
						|| st.is(BlockTags.WOOL) || st.is(BlockTags.WOOL_CARPETS) || st.is(BlockTags.BANNERS) || b == Blocks.BOOKSHELF || b == Blocks.LANTERN
						|| b == Blocks.SOUL_LANTERN || BuiltInRegistries.BLOCK.getKey(b).getPath().endsWith("glass_pane"))
					l.add(b);
			}
			projectProtected = l;
		}
		return l;
	}

	/**
	 * House materials that also turn up in the world (planks and fences in mineshafts, bricks and stone
	 * bricks in ruins): breaking them is made expensive rather than forbidden, so Baritone walks around
	 * a player's walls instead of through them, but can still get out of a mineshaft (computed once).
	 */
	private static @Nullable List<Block> houseStructure;

	private static List<Block> houseStructure() {
		List<Block> l = houseStructure;
		if (l == null) {
			l = new ArrayList<>();
			for (Block b : BuiltInRegistries.BLOCK) {
				var st = b.defaultBlockState();
				if (st.is(BlockTags.PLANKS) || st.is(BlockTags.WOODEN_STAIRS) || st.is(BlockTags.WOODEN_SLABS) || st.is(BlockTags.WOODEN_FENCES) || st.is(BlockTags.STONE_BRICKS)
						|| b == Blocks.BRICKS)
					l.add(b);
			}
			houseStructure = l;
		}
		return l;
	}

	/** Puts every changed setting back to the player's value. Safe to call when nothing was applied. */
	public static void restore() {
		for (Map.Entry<Settings.Setting<?>, Object> e : originals.entrySet()) {
			restoreOne(e.getKey(), e.getValue());
		}
		originals.clear();
		applied = false;
		finishing = false;
		climbing = false;
		projectDone = false;
		carefulWalk = false;
		onBuild = false;
		penWork = false;
		guardAdded.clear();
		baseAvoid = List.of();
	}

	@SuppressWarnings("unchecked")
	private static List<Block> castList(@Nullable Object o) {
		return (List<Block>) o;
	}

	@SuppressWarnings("unchecked")
	private static <T> void restoreOne(Settings.Setting<T> setting, Object value) {
		setting.value = (T) value;
	}

	/** Changes a setting, remembering its original value the first time. */
	private static <T> void set(Settings.Setting<T> setting, T value) {
		originals.putIfAbsent(setting, setting.value);
		setting.value = value;
	}
}
