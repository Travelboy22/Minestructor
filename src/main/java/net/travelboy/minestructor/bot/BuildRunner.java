package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Builds the regular blocks to a plan worked out up front ({@link BuildSolver}), moving like the cleanup does:
 * stage 2 of "use the cleanup code to upgrade the builder".
 *
 * <h2>How</h2>
 * <ol>
 *   <li><b>Planning</b>: the build's box (and 8 blocks round it) is copied a slice per tick ({@link CleanupPlan.Capture},
 *       climbing dirt already standing coded as such), the blocks to place (the ones it carries the item for, where
 *       the world is empty) get their shape codes from Litematica's copy ({@link CleanupPlan#wantCode}), and the whole
 *       order is planned on a background thread (no stutter).</li>
 *   <li><b>Steps</b>, each through the parts that already work:
 *       <ul>
 *         <li>WALK and PILLAR: the shared {@link CarefulMover} (the planned way as waypoints, ladders and pillars by
 *             hand, crouched at the end);</li>
 *         <li>BUILD: {@link BlockPlacer} with that one block and the planned spot as a hint ({@link
 *             BlockPlacer#standHint}), so the exact click (stairs, slabs the right way round) is still its job;</li>
 *         <li>SUPPORT: a temporary dirt block, placed here like the cleanup places its dirt (smooth turn, one click);</li>
 *         <li>BREAK: riding its own pillar down, a block under its feet at a time (smooth turn, crouched).</li>
 *       </ul></li>
 *   <li><b>Planning again</b> from where the bot really is when a walk, pillar or block doesn't work out, and every 300
 *       steps. Three plans in a row that place nothing end it ({@link BuildController} goes on with Baritone then).</li>
 * </ol>
 * <h2>Sections</h2>
 * It's given one section at a time ({@link BuildController}: the lowest two unfinished layers of an 8x8 patch, like the
 * placer's sections), with the rest of the build's blocks still to place as "later" blocks (no pillar through them, no
 * temporary support where they'll hold a block, never the home spot), so a plan is small and quick (milliseconds) and
 * cheap to throw away when night falls, it has to eat or fight, or the player moves it. Its pillars still standing are
 * handed from plan to plan and section to section ({@link #ownPillars}), so it can start the next section where it
 * stands and still ride them down; it comes all the way down only after the last section it has materials for.
 * Blocks the plan leaves out, and anything it fails at, are left for the controller's usual ways (Baritone, the
 * placer's own planning), so it can only add to what got built.
 */
final class BuildRunner {
	private static final ExecutorService PLANNER = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Minestructor build planner");
		t.setDaemon(true);
		return t;
	});
	/** How far round the build's box the copy reaches (sideways, down, up), and the planning time limit. */
	private static final int SIDE = 8, DOWN = 4, UP = 3;
	private static final long MAX_MILLIS = 8_000;

	private record Step(int kind, BlockPos pos, BlockPos stand, int height, List<BlockPos> path) {
	}

	private record Plan(List<Step> steps, int left, String summary, boolean startedHome, List<BlockPos> leftOut, List<BlockPos> noSpot) {
	}

	private enum Move {
		WALK, TO_STAND, FOOT, TOWER
	}

	private static boolean active = false;
	private static @Nullable SchematicPlacement placement;
	private static final Map<BlockPos, MaterialReport.Pending> blocks = new HashMap<>();
	/** The build's other blocks still to place (later sections, no materials yet, specials). */
	private static final List<BlockPos> laterBlocks = new ArrayList<>();
	/** Come down to home ground at the end of this section (the last one it has materials for). */
	private static boolean comeHome = true;
	/** Its pillars still standing, oldest first: {base x, y, z, blocks}; kept from section to section. */
	private static final List<int[]> ownPillars = new ArrayList<>();
	private static final Set<BlockPos> failed = new HashSet<>();
	private static final Set<BlockPos> blockedStands = new HashSet<>();
	/**
	 * Spots a walk couldn't get to, and when (log watch, 09:48 and 09:54: two plans, two rounds apart, sent it the
	 * same 51-block way round the outside, up onto -49 -54 60, which it can't get onto in the game; each time "couldn't get
	 * there" three times, then "stuck", ~25 s and a climb out). Kept for 15 minutes across sections and rounds, and the
	 * planner's walks don't go through them (it used to only not stand on them).
	 */
	private static final Map<BlockPos, Long> walkFails = new HashMap<>();
	private static final long WALK_FAIL_MILLIS = 15 * 60_000L;
	private static CleanupPlan.@Nullable Capture capture;
	private static @Nullable CompletableFuture<Plan> future;
	private static @Nullable List<Step> steps;
	private static int stepIdx = 0, stepsSincePlan = 0, placed = 0, placedAtPlan = 0, plansWithoutProgress = 0, failsInRow = 0;
	private static String status = "";

	private static final CarefulMover mover = new CarefulMover("build");
	private static Move moving = Move.WALK;
	private static boolean placerRunning = false;
	private static int placerStartCount = 0;

	// A support block or a pillar block being broken by hand.
	private static final SmoothLook look = new SmoothLook();
	private static @Nullable BlockPos handTarget;
	private static @Nullable BlockHitResult handHit;
	private static boolean handPlacing = false, handBreaking = false, handAimed = false;
	/** Walking to the build before planning (from the storage chests), and how often this run. */
	private static boolean approaching = false;
	private static int approachTries = 0;
	private static int timer = 0, confirm = 0;
	/** Ticks spent on the current step and on the current planning, and whether the step is failing. */
	private static int stepTicks = 0, planTicks = 0;
	private static boolean stepFailing = false;
	/**
	 * A planned block placed directly: crouched on the planned spot, a smooth turn onto the best click from
	 * there, a check with the game's own placement code, one click, and the server's word. Phase 0 settle, 1 turn, 2 check.
	 */
	private static boolean fastPlacing = false;
	private static int fastPhase = 0;
	/** Went back down to the ground once for the current section (the next empty plan goes to the placer). */
	private static boolean wentDown = false;
	/** The planned standing cell of the fast block, and whether it has stepped to its centre already. */
	private static @Nullable BlockPos fastStand;
	private static boolean fastCentred = false;
	private static MaterialReport.@Nullable Pending fastBlock;
	private static @Nullable BlockHitResult fastHit;
	/** Blocks the direct way didn't work for this run (the placer's own ways for those). */
	private static final Set<BlockPos> fastFailed = new HashSet<>();
	/** (review finding): the step at {@link #stepIdx} has been started (so a replan right after advance logs nothing). */
	private static boolean stepStarted = false;

	private BuildRunner() {
	}

	static boolean active() {
		return active;
	}

	/** Blocks placed this run. */
	static int placedCount() {
		return placed;
	}

	static String activity() {
		if (placerRunning)
			return "Building to plan: " + BlockPlacer.activity();
		return status;
	}

	/**
	 * A block the plan can take: its spot is empty now (not a wrong block to break first) and it's a full block
	 * or a bottom slab in Litematica's copy of the schematic (shapes the planner models and can stand on).
	 */
	static boolean plannable(Level level, MaterialReport.Pending b) {
		if (!level.getBlockState(b.pos()).canBeReplaced())
			return false;
		WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
		if (sw == null)
			return false;
		byte code = CleanupPlan.wantCode(b.state(), sw, b.pos());
		// (log watch: every glass pane and fence went through the placer, 10-12 s each, mostly walking): fences,
		// panes, walls and bars too (the planner knows their shape: can't be stood on, can be placed against; their sides
		// join up by themselves). Simulated on the house as it stands: all 63 planned, about as quick as any other block.
		return code == CleanupSolver.SOLID || code == CleanupSolver.HALF || code == CleanupSolver.FENCE;
	}

	/**
	 * How a block has to be clicked to come out right, for the planner ({@link BuildSolver#look}): a stair's facing
	 * (the way the player looks) and half, a slab's half, a log's axis. 0 for anything else.
	 */
	static byte lookRule(BlockState s) {
		int v = 0;
		if (s.getBlock() instanceof net.minecraft.world.level.block.StairBlock) {
			v = switch (s.getValue(net.minecraft.world.level.block.StairBlock.FACING)) {
				case NORTH -> BuildSolver.NORTH;
				case EAST -> BuildSolver.EAST;
				case SOUTH -> BuildSolver.SOUTH;
				case WEST -> BuildSolver.WEST;
				default -> 0;
			};
			v |= s.getValue(net.minecraft.world.level.block.StairBlock.HALF) == net.minecraft.world.level.block.state.properties.Half.BOTTOM ? BuildSolver.LOOK_BOTTOM
					: BuildSolver.LOOK_TOP;
		} else if (s.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock) {
			// (user, 21:37: "it can place and right click trapdoors fine when they are facing one direction, but not
			// when they are facing another"; log: "no click from the planned spot ... 54 clicks can give it, 54 in reach ...
			// none in sight with the right look at -85 -60 22 (Spruce Trapdoor)"): a trapdoor had no rule here, so the planner
			// picked any spot next to it, and only from some of them can the click turn it the right way (clicked onto the
			// side of a block it faces away from that block; onto the top or bottom of one it faces back at the player).
			v = switch (s.getValue(net.minecraft.world.level.block.TrapDoorBlock.FACING)) {
				case NORTH -> BuildSolver.NORTH;
				case EAST -> BuildSolver.EAST;
				case SOUTH -> BuildSolver.SOUTH;
				case WEST -> BuildSolver.WEST;
				default -> 0;
			};
			v |= s.getValue(net.minecraft.world.level.block.TrapDoorBlock.HALF) == net.minecraft.world.level.block.state.properties.Half.BOTTOM ? BuildSolver.LOOK_BOTTOM
					: BuildSolver.LOOK_TOP;
			v |= BuildSolver.LOOK_TRAP;
		} else if (s.getBlock() instanceof net.minecraft.world.level.block.SlabBlock) {
			net.minecraft.world.level.block.state.properties.SlabType t = s.getValue(net.minecraft.world.level.block.SlabBlock.TYPE);
			v = t == net.minecraft.world.level.block.state.properties.SlabType.BOTTOM ? BuildSolver.LOOK_BOTTOM
					: t == net.minecraft.world.level.block.state.properties.SlabType.TOP ? BuildSolver.LOOK_TOP : 0;
		} else if (s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)) {
			v = switch (s.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)) {
				case X -> 32;
				case Y -> 64;
				case Z -> 96;
			};
		}
		return (byte) v;
	}

	/** A block that has to face a certain way (the click decides which). */
	private static boolean turned(BlockState s) {
		return s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE);
	}

	/** A new build round: the pillars it remembers are forgotten (they're climbing dirt for the cleanup now). */
	static void resetBuild() {
		ownPillars.clear();
		wentDown = false;
		Scaffold.protect("runner", List.of());
	}

	/** A new world: nothing it remembers applies there. */
	static void resetForWorld() {
		cancel();
		resetBuild();
	}

	/**
	 * The dirt the current plan stands on or places against (its supports and pillars, planned or built, and
	 * the pillars kept from earlier sections) is published to {@link Scaffold#protect}: Baritone never breaks it on a
	 * walk. Only while it runs (review finding: kept pillars protected between rounds could leave the bot on top
	 * of one with no way down, since Baritone drops at most 3 blocks).
	 */
	private static void protectPlan() {
		List<BlockPos> keep = new ArrayList<>();
		if (active)
			for (int[] pl : ownPillars)
				for (int k = 0; k < pl[3]; k++)
					keep.add(new BlockPos(pl[0], pl[1] + k, pl[2]));
		List<Step> st = steps;
		if (active && st != null)
			for (Step s : st) {
				if (s.kind() == BuildSolver.SUPPORT)
					keep.add(s.pos());
				else if (s.kind() == CleanupSolver.PILLAR)
					for (int k = 0; k < s.height(); k++)
						keep.add(s.stand().above(k));
			}
		Scaffold.protect("runner", keep);
	}

	/**
	 * Starts building {@code todo} (a section of the regular blocks of {@code p}) to a plan; {@code later} are the build's
	 * other blocks still to place; {@code last}: come down to home ground at the end.
	 */
	static void start(SchematicPlacement p, List<MaterialReport.Pending> todo, List<BlockPos> later, boolean last) {
		cancel();
		placement = p;
		blocks.clear();
		for (MaterialReport.Pending b : todo)
			blocks.put(b.pos(), b);
		laterBlocks.clear();
		laterBlocks.addAll(later);
		comeHome = last;
		dumpedThisSection = false;
		failed.clear();
		blockedStands.clear();
		long nowMs = System.currentTimeMillis(); // The recent walk failures still count
		walkFails.values().removeIf(t0 -> nowMs - t0 > WALK_FAIL_MILLIS);
		blockedStands.addAll(walkFails.keySet());
		fastFailed.clear();
		placed = 0;
		approachTries = 0;
		planTicks = 0; // (review finding): not the ticks of a run cancelled while planning
		stepTicks = 0;
		stepStarted = false;
		placedAtPlan = -1;
		plansWithoutProgress = 0;
		failsInRow = 0;
		steps = null;
		active = true;
		status = "Planning the build";
	}

	/** Stops at once (lets go of every key it holds). */
	static void cancel() {
		if (active)
			endStep(false); // Stopped part way
		mover.cancel();
		if (placerRunning)
			BlockPlacer.cancel();
		placerRunning = false;
		BlockPlacer.standHint(null);
		handPlacing = false;
		handBreaking = false;
		if (fastPlacing && fastPhase == 4)
			stopMoving(Minecraft.getInstance()); // Not left walking
		fastPlacing = false;
		extraPlacing = false;
		stripping = false;
		stripTarget = null;
		Unstick.cancel();
		if (approaching) {
			try {
				baritone.api.BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
			BaritoneProfile.carefulWalk(false);
		}
		approaching = false;
		capture = null;
		future = null;
		if (active)
			Minecraft.getInstance().options.keyShift.setDown(false);
		active = false;
		protectPlan(); // Not running: nothing protected
	}

	// ------------------------------------------------------------------ tick

	static void tick() {
		if (!active)
			return;
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null || mc.gameMode == null) {
			cancel();
			return;
		}
		if (approaching) {
			// On the way to the build (Baritone, no sprinting, breaking very costly); then plan.
			timer++;
			if (DoorAssist.busy())
				return;
			if (baritone.api.BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive() && timer < 1200)
				return;
			baritone.api.BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			BaritoneProfile.carefulWalk(false);
			approaching = false;
			return;
		}
		if (capture != null || future != null || steps == null)
			planTicks++;
		else
			stepTicks++;
		if (Unstick.busy()) {
			if (Unstick.tick(player))
				return;
			replan("got out of a spot it couldn't walk out of");
			return;
		}
		// A watchdog. No single step takes 90 s (a walk gives up after 30 s, a hand step after 3 s without getting
		// closer): something below is waiting for something that won't happen. Drop it and plan again from here.
		if (steps != null && stepTicks > 1800) {
			MinestructorMod.LOGGER.info("Minestructor build: step {} has taken {} s; dropping it and planning again", stepIdx + 1, stepTicks / 20);
			Journal.log("build", "watchdog: step {} took over 90 s (mover {}, door assist {}); planning again", stepIdx + 1, mover.busy(), DoorAssist.busy());
			mover.cancel();
			DoorAssist.reset();
			stepTicks = 0;
			replan("a step took over 90 s");
			return;
		}
		if (mover.busy()) {
			moverTick(mc, player, level);
			return;
		}
		if (placerRunning) {
			BlockPlacer.tick();
			if (BlockPlacer.isActive())
				return;
			placerRunning = false;
			BlockPlacer.standHint(null);
			placerDone(level);
			return;
		}
		if (fastPlacing) {
			fastTick(mc, player, level);
			return;
		}
		if (stripping) {
			stripTick(mc, player, level);
			return;
		}
		if (handPlacing) {
			placeTick(mc, player, level);
			return;
		}
		if (handBreaking) {
			breakTick(mc, player, level);
			return;
		}
		if (capture != null || future != null || steps == null) {
			planTick(player, level);
			return;
		}
		if (stepsSincePlan >= 300) {
			replan("drift");
			return;
		}
		List<Step> s = steps;
		if (stepIdx >= s.size()) {
			finish("plan done");
			return;
		}
		runStep(mc, player, level, s.get(stepIdx));
	}

	private static void finish(String why) {
		MinestructorMod.LOGGER.info("Minestructor build: {} ({} placed this run)", why, placed);
		cancel();
	}

	/**
	 * (log watch, 04:22-04:25: "no dirt for the support at 5 -40 18", "no dirt left to build a pillar with", then a
	 * walk to the next support's spot that hung 90 s until the watchdog, and the same plan again; 3 minutes, 0 placed, until
	 * a bed and the controller's "chest trip: low on climbing dirt"): the plan went on step by step with no dirt left, each
	 * support and pillar failing and the walks after them leading nowhere (they counted on that dirt). Out of dirt, the run
	 * ends: the controller's next decision fetches climbing dirt (fewer than 8 carried is a reason for a chest trip) and plans
	 * again.
	 */
	private static void outOfDirt() {
		Journal.log("build", "out of climbing dirt with {} placed this run: ending the run so it gets more", placed);
		finish("out of climbing dirt");
	}

	private static void advance() {
		endStep(!stepFailing);
		stepFailing = false;
		stepIdx++;
		stepsSincePlan++;
	}

	private static void replan(String why) {
		MinestructorMod.LOGGER.info("Minestructor build: planning again ({})", why);
		endStep(false); // The step it was on didn't finish
		planTicks = 0;
		mover.cancel();
		steps = null;
		capture = null;
		future = null;
	}

	// ------------------------------------------------------------------ planning

	private static void planTick(LocalPlayer player, Level level) {
		if (future != null) {
			if (!future.isDone())
				return;
			Plan p;
			try {
				p = future.get();
			} catch (Exception e) {
				MinestructorMod.LOGGER.error("Minestructor build: planning failed", e);
				finish("planning failed");
				return;
			}
			future = null;
			MinestructorMod.LOGGER.info("Minestructor build plan: {}", p.summary());
			StepLog.runner("PLAN", player.blockPosition(), planTicks, !p.steps().isEmpty(), p.steps().size(), p.summary());
			for (BlockPos lo : p.leftOut())
				BuildController.noteLeftOut(lo); // The placer's own ways get these after all
			for (BlockPos ns : p.noSpot())
				BuildController.noteNoSpot(ns); // Not in the sections for a while
			planTicks = 0;
			stepTicks = 0;
			stepStarted = false;
			boolean noBuild = true;
			for (Step st : p.steps())
				if (st.kind() == BuildSolver.BUILD) {
					noBuild = false;
					break;
				}
			if (!p.steps().isEmpty() && noBuild) {
				// (log watch, 06:25: "0 of 12 blocks planned (1 temporary supports, 151 pillar blocks, 766 walks)", 393
				// steps: pillar up, take it down, walk, the same again, for minutes, nothing placed): a plan that places nothing
				// still had the climbing and walking of the ways it tried. It's an empty plan.
				MinestructorMod.LOGGER.info("Minestructor build: the plan places nothing ({} steps of trying); treating it as empty", p.steps().size());
				p = new Plan(List.of(), p.left(), p.summary(), p.startedHome(), p.leftOut(), p.noSpot());
			}
			if (p.steps().isEmpty()) {
				// Nothing from up here (a beam or frame the placer climbed to, no way down it can see): back down to
				// the ground once and plan again from there; only then the placer.
				if (!p.startedHome() && !wentDown) {
					wentDown = true;
					Unstick.startDown(player);
					return;
				}
				finish("nothing it can plan");
				return;
			}
			wentDown = false;
			if (dirtItem(player) == null && !CreativeSupply.active()) {
				for (Step st : p.steps())
					if (st.kind() == BuildSolver.SUPPORT || st.kind() == CleanupSolver.PILLAR) {
						outOfDirt(); // A plan that needs dirt, and none carried
						return;
					}
			}
			if (placed == placedAtPlan && ++plansWithoutProgress >= 3) {
				finish("three plans in a row placed nothing");
				return;
			}
			if (placed > placedAtPlan)
				plansWithoutProgress = 0;
			placedAtPlan = placed;
			if (p.startedHome())
				ownPillars.clear(); // it starts on home ground: the old pillars are just climbing dirt now
			steps = p.steps();
			protectPlan();
			stepIdx = 0;
			stepsSincePlan = 0;
			failsInRow = 0;
			return;
		}
		SchematicPlacement pl = placement;
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		if (capture == null) {
			fi.dy.masa.litematica.selection.Box box = pl == null ? null : PlacementReader.enclosingBox(pl);
			if (box == null || box.getPos1() == null || box.getPos2() == null || schematic == null) {
				finish("no build box");
				return;
			}
			// Away from the build (at the storage chests), walk to the section first, then plan. It used to give up
			// ("the bot is outside the build area") and the placer's own ways took over (Baritone dug its way there).
			BlockPos feet = CleanupRunner.standCell(level, player);
			int bx0 = Math.min(box.getPos1().getX(), box.getPos2().getX()) - SIDE + 2, bx1 = Math.max(box.getPos1().getX(), box.getPos2().getX()) + SIDE - 2;
			int bz0 = Math.min(box.getPos1().getZ(), box.getPos2().getZ()) - SIDE + 2, bz1 = Math.max(box.getPos1().getZ(), box.getPos2().getZ()) + SIDE - 2;
			int by0 = Math.min(box.getPos1().getY(), box.getPos2().getY()) - DOWN + 1, by1 = Math.max(box.getPos1().getY(), box.getPos2().getY()) + UP;
			boolean inside = feet.getX() >= bx0 && feet.getX() <= bx1 && feet.getZ() >= bz0 && feet.getZ() <= bz1 && feet.getY() >= by0 && feet.getY() <= by1;
			if (!inside) {
				if (approachTries++ >= 2) {
					finish("couldn't get to the build");
					return;
				}
				BlockPos toward = blocks.isEmpty() ? box.getPos1() : blocks.keySet().iterator().next();
				status = "Walking to the build";
				approaching = true;
				timer = 0;
				BaritoneProfile.carefulWalk(true);
				baritone.api.BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new baritone.api.pathing.goals.GoalNear(toward, 4));
				return;
			}
			Set<BlockPos> dirt = new HashSet<>(Scaffold.leftovers());
			capture = CleanupPlan.Capture.area(box.getPos1(), box.getPos2(), SIDE, DOWN, UP, dirt);
			status = "Planning the build";
		}
		CleanupPlan.Capture c = capture;
		if (!c.step(level, 8000)) {
			status = "Planning the build (" + (int) (c.progress() * 100) + "%)";
			return;
		}
		capture = null;
		CleanupPlan.Snapshot snap = c.snap;
		if (schematic != null)
			markPockets(level, schematic, snap);
		BlockPos start = CleanupRunner.standCell(level, player);
		List<Integer> t = new ArrayList<>();
		List<Byte> codes = new ArrayList<>(), looks = new ArrayList<>();
		int nFailed = 0, nParked = 0, nFull = 0, nOutside = 0, nShape = 0;
		for (MaterialReport.Pending b : blocks.values()) {
			BlockPos p = b.pos();
			if (failed.contains(p)) {
				nFailed++;
				continue;
			}
			if (BlockPlacer.isGivenUp(p) || BlockPlacer.isParked(p)) {
				nParked++;
				continue;
			}
			if (!level.getBlockState(p).canBeReplaced()) {
				nFull++;
				continue;
			}
			int i = index(snap, p);
			if (i < 0) {
				nOutside++;
				continue;
			}
			byte code = schematic == null ? CleanupSolver.SOLID : CleanupPlan.wantCode(b.state(), schematic, p);
			if (code != CleanupSolver.SOLID && code != CleanupSolver.HALF && code != CleanupSolver.FENCE) {
				nShape++;
				continue; // only blocks the plan models (full blocks, bottom slabs, fences and panes)
			}
			t.add(i);
			codes.add(code);
			looks.add(lookRule(b.state()));
		}
		if (t.isEmpty()) {
			// Why (a whole section left out, round after round, with no reason in the log).
			finish("nothing left it can plan (of " + blocks.size() + ": " + nFailed + " failed earlier, " + nParked + " given up/parked, " + nFull
					+ " spot not empty, " + nOutside + " outside the copied area, " + nShape + " shapes it doesn't model)");
			return;
		}
		int startIdx = index(snap, start);
		if (startIdx < 0) {
			finish("the bot is outside the build area");
			return;
		}
		int[] targets = t.stream().mapToInt(Integer::intValue).toArray();
		byte[] cs = new byte[codes.size()], lk = new byte[codes.size()];
		for (int i = 0; i < cs.length; i++) {
			cs[i] = codes.get(i);
			lk[i] = looks.get(i);
		}
		List<Integer> bl = new ArrayList<>();
		for (BlockPos p : blockedStands) {
			int i = index(snap, p);
			if (i >= 0)
				bl.add(i);
		}
		int[] blocked = bl.stream().mapToInt(Integer::intValue).toArray();
		List<Integer> np = new ArrayList<>(); // Not through these either
		for (BlockPos p : walkFails.keySet()) {
			int i = index(snap, p);
			if (i >= 0)
				np.add(i);
		}
		int[] noPass = np.stream().mapToInt(Integer::intValue).toArray();
		List<Integer> lt = new ArrayList<>();
		for (BlockPos p : laterBlocks) {
			int i = index(snap, p);
			if (i >= 0 && level.getBlockState(p).canBeReplaced())
				lt.add(i);
		}
		int[] later = lt.stream().mapToInt(Integer::intValue).toArray();
		List<int[]> pillars = new ArrayList<>();
		for (int[] own : ownPillars) {
			int i = index(snap, new BlockPos(own[0], own[1], own[2]));
			if (i >= 0)
				pillars.add(new int[] { i, own[3] });
		}
		boolean home = comeHome;
		status = "Planning the build (working it out)";
		future = CompletableFuture.supplyAsync(() -> plan(snap, startIdx, targets, cs, lk, blocked, noPass, later, pillars, home), PLANNER);
	}

	/**
	 * The empty spots the finished build closes in (Pockets) are added to the snapshot's no-fill cells, so no
	 * support, step or pillar block of the plan goes there (dirt in one can't be reached once the blocks round it are in).
	 * Only spots inside the build's box are looked at (a few thousand, once per plan).
	 */
	private static void markPockets(Level level, fi.dy.masa.litematica.world.WorldSchematic sw, CleanupPlan.Snapshot snap) {
		SchematicPlacementRef ref = SchematicPlacementRef.of(BuildController.placement());
		if (ref == null)
			return;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		int n = 0;
		for (int y = ref.y0; y <= ref.y1; y++)
			for (int z = ref.z0; z <= ref.z1; z++)
				for (int x = ref.x0; x <= ref.x1; x++) {
					m.set(x, y, z);
					int i = index(snap, m);
					if (i < 0 || snap.cells[i] != CleanupSolver.AIR || snap.noFill.get(i) || !sw.getBlockState(m).isAir())
						continue;
					if (Pockets.isPocket(level, sw, m)) {
						snap.noFill.set(i);
						n++;
					}
				}
		pocketCount = n;
	}

	/** How many pocket spots the last plan kept dirt out of (for the log). */
	static int pocketCount = 0;

	/** The placement's whole box, as plain numbers. */
	private record SchematicPlacementRef(int x0, int y0, int z0, int x1, int y1, int z1) {
		static @Nullable SchematicPlacementRef of(fi.dy.masa.litematica.schematic.placement.@Nullable SchematicPlacement p) {
			fi.dy.masa.litematica.selection.Box b = p == null ? null : PlacementReader.enclosingBox(p);
			if (b == null || b.getPos1() == null || b.getPos2() == null)
				return null;
			BlockPos a = b.getPos1(), c = b.getPos2();
			return new SchematicPlacementRef(Math.min(a.getX(), c.getX()), Math.min(a.getY(), c.getY()), Math.min(a.getZ(), c.getZ()), Math.max(a.getX(), c.getX()),
					Math.max(a.getY(), c.getY()), Math.max(a.getZ(), c.getZ()));
		}
	}

	private static int index(CleanupPlan.Snapshot s, BlockPos p) {
		int x = p.getX() - s.x0, y = p.getY() - s.y0, z = p.getZ() - s.z0;
		if (x < 0 || y < 0 || z < 0 || x >= s.sx || y >= s.sy || z >= s.sz)
			return -1;
		return (y * s.sz + z) * s.sx + x;
	}

	/** Background thread: plans and turns the steps into world positions. */
	private static Plan plan(CleanupPlan.Snapshot snap, int start, int[] targets, byte[] codes, byte[] looks, int[] blocked, int[] noPass, int[] later, List<int[]> pillars, boolean home) {
		BuildSolver s = new BuildSolver(snap.sx, snap.sy, snap.sz, snap.cells, start, targets, codes, blocked, later);
		s.setNoPass(noPass);
		s.setStairs(snap.stairs); // Up the stairs without a jump
		s.setNoFill(snap.noFill);
		s.setLook(targets, looks);
		for (int[] pl : pillars)
			s.addOwnPillar(pl[0], pl[1]);
		s.adoptPillarUnderBot(); // Climbing dirt under its feet is its own pillar, whoever put it there
		int total = s.todoCount;
		CleanupSolver.Result r = s.solveBuild(MAX_MILLIS, home);
		List<Step> out = new ArrayList<>();
		int builds = 0, supports = 0;
		for (CleanupSolver.Step st : r.steps()) {
			List<BlockPos> path = new ArrayList<>();
			if (st.path() != null)
				for (int i : st.path())
					path.add(pos(snap, s, i));
			if (st.kind() == BuildSolver.BUILD)
				builds++;
			if (st.kind() == BuildSolver.SUPPORT)
				supports++;
			out.add(new Step(st.kind(), st.target() >= 0 ? pos(snap, s, st.target()) : pos(snap, s, st.stand()), pos(snap, s, st.stand()), st.height(), path));
		}
		out = mergeWalks(out);
		String summary = builds + " of " + total + " blocks planned (" + supports + " temporary supports, " + r.pillarBlocks() + " pillar blocks, " + r.walks() + " walks), "
				+ r.skipped().length + " left for later" + (r.skipped().length > 0 ? " " + s.reasons(r.skipped()) : "") + ", " + r.millis() + " ms" + (r.timedOut() ? " (timed out)" : "");
		lastPlanDumper = DEV_DUMPS ? extra -> dump(snap, start, targets, codes, looks, blocked, later, pillars, home, summary + " " + extra) : null;
		if (!DEV_DUMPS) {
			// Release build, no replay files
		} else if (r.skipped().length > 0 && !dumpedThisSection) {
			dumpedThisSection = true; // One per section, so the 40 a session last
			dump(snap, start, targets, codes, looks, blocked, later, pillars, home, summary);
		} else if (detourDumps < 8) {
			// (log watch, 05:20-05:21: walks of 82, 73 and 75 blocks, ~27 s each, to spots 1-6 blocks from where it stood,
			// a pillar broken just before; no replay saved since the plan left nothing out): a plan with a walk that long for so
			// short a distance is saved too, so it can be replayed and the planner's choice looked at.
			for (CleanupSolver.Step st : r.steps()) {
				int[] pth = st.path();
				if (st.kind() != CleanupSolver.WALK || pth == null || pth.length <= 30)
					continue;
				int a = pth[0], b = pth[pth.length - 1];
				int man = Math.abs(s.x(a) - s.x(b)) + Math.abs(s.y(a) - s.y(b)) + Math.abs(s.z(a) - s.z(b));
				if (pth.length > 6 * Math.max(1, man)) {
					detourDumps++;
					MinestructorMod.LOGGER.info("Minestructor build: a {}-block walk for {} blocks of distance in this plan; saving it for replay", pth.length, man);
					dump(snap, start, targets, codes, looks, blocked, later, pillars, home, summary + " [detour " + pth.length + " for " + man + "]");
					break;
				}
			}
		}
		List<BlockPos> leftOut = new ArrayList<>(), noSpot = new ArrayList<>();
		for (int k : r.skipped()) {
			if (!r.timedOut() || s.why.containsKey(k)) // review finding: out of time isn't "can't": only the ones with a reason
				leftOut.add(pos(snap, s, k));
			String w = s.why.get(k);
			if (w != null && w.startsWith("no spot to place it from"))
				noSpot.add(pos(snap, s, k));
		}
		return new Plan(out, r.skipped().length, summary, s.startedHome, leftOut, noSpot);
	}

	/**
	 * (step log from the game: 108 of 114 walks were one block long, about 15 ticks each, in runs of up to 11 in
	 * a row, against 20 ticks to place a block): walks one after another become one walk along the joined way, so the
	 * bot starts, steers and settles once instead of at every block (the mover still puts a waypoint at every change of
	 * height and every few spots). A dirt-bridge way still alternates "dirt down, step onto it" as before.
	 */
	private static List<Step> mergeWalks(List<Step> in) {
		List<Step> out = new ArrayList<>();
		for (Step st : in) {
			int last = out.size() - 1;
			if (st.kind() == CleanupSolver.WALK && last >= 0 && out.get(last).kind() == CleanupSolver.WALK) {
				Step prev = out.remove(last);
				List<BlockPos> path = new ArrayList<>(prev.path().isEmpty() ? List.of(prev.stand()) : prev.path());
				for (BlockPos p : st.path().isEmpty() ? List.of(st.stand()) : st.path())
					if (path.isEmpty() || !path.get(path.size() - 1).equals(p))
						path.add(p);
				out.add(new Step(CleanupSolver.WALK, st.pos(), st.stand(), 0, path));
			} else
				out.add(st);
		}
		return out;
	}

	/** Replay files written this session (at most {@link #MAX_DUMPS}). */
	private static final java.util.concurrent.atomic.AtomicInteger dumps = new java.util.concurrent.atomic.AtomicInteger();
	private static final int MAX_DUMPS = 40;
	/** This section already saved a replay. */
	private static volatile boolean dumpedThisSection = false;
	/** Saves the last plan for replay, with a note (set by each plan). */
	private static volatile java.util.function.@Nullable Consumer<String> lastPlanDumper;
	/** Plans saved for a "no click from the planned spot" this session. */
	private static int noClickDumps = 0;

	/**
	 * (user, 24 Oct 22:45: "lets do some final cleanup ... all the dev stuff is gone?"): the replay files of
	 * (plans written to logs/minestructor-plans and the world folder, for the offline test harness) are a
	 * development tool. Off in the release; set true to collect them again while working on the planner.
	 */
	static final boolean DEV_DUMPS = false;

	/** Plans saved for a long detour this session. */
	private static volatile int detourDumps = 0;

	/**
	 * A plan that left blocks out is written to {@code logs/minestructor-plans/} in the game folder,
	 * exactly as the planner saw it, so it can be replayed and fixed offline (the test harness in
	 * {@code docs/cleanup-solver-tests/} reads it). Format "MSB3" ("MSB2" had no rule byte): sx sy sz x0 y0 z0,
	 * start x y z, n targets (x y z code rule),
	 * the cells, then blocked spots (n, x y z), later blocks (n, x y z), own pillars (n, x y z height), come home (byte),
	 * and the summary (UTF). Gzipped. Never throws.
	 */
	private static void dump(CleanupPlan.Snapshot snap, int start, int[] targets, byte[] codes, byte[] looks, int[] blocked, int[] later, List<int[]> pillars, boolean home, String summary) {
		if (!DEV_DUMPS || dumps.incrementAndGet() > MAX_DUMPS)
			return;
		try {
			java.nio.file.Path dir = Minecraft.getInstance().gameDirectory.toPath().resolve("logs").resolve("minestructor-plans");
			java.nio.file.Files.createDirectories(dir);
			String name = "plan-" + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + dumps.get() + ".bin.gz";
			try (java.io.DataOutputStream o = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.util.zip.GZIPOutputStream(java.nio.file.Files.newOutputStream(dir.resolve(name)))))) {
				o.writeBytes("MSB3"); // MSB2 plus each target's click rule after its code
				for (int v : new int[] { snap.sx, snap.sy, snap.sz, snap.x0, snap.y0, snap.z0 })
					o.writeInt(v);
				writePos(o, snap, start);
				o.writeInt(targets.length);
				for (int k = 0; k < targets.length; k++) {
					writePos(o, snap, targets[k]);
					o.writeByte(codes[k]);
					o.writeByte(looks[k]);
				}
				o.write(snap.cells);
				o.writeInt(blocked.length);
				for (int b : blocked)
					writePos(o, snap, b);
				o.writeInt(later.length);
				for (int l : later)
					writePos(o, snap, l);
				o.writeInt(pillars.size());
				for (int[] pl : pillars) {
					writePos(o, snap, pl[0]);
					o.writeInt(pl[1]);
				}
				o.writeByte(home ? 1 : 0);
				o.writeUTF(summary.length() > 20000 ? summary.substring(0, 20000) : summary);
				// The bottom stairs after the summary ("STR1", count, then position + facing): older readers stop
				// at the summary and never see them.
				int ns = 0;
				for (byte b : snap.stairs)
					if (b != 0)
						ns++;
				o.writeInt(0x53545231);
				o.writeInt(ns);
				for (int i = 0; i < snap.stairs.length; i++)
					if (snap.stairs[i] != 0) {
						writePos(o, snap, i);
						o.writeByte(snap.stairs[i]);
					}
			}
			Journal.log("build", "plan left blocks out; saved for replay as logs/minestructor-plans/{}", name);
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Minestructor: couldn't save the plan for replay", e);
		}
	}

	private static void writePos(java.io.DataOutputStream o, CleanupPlan.Snapshot snap, int i) throws java.io.IOException {
		o.writeInt(snap.x0 + i % snap.sx);
		o.writeInt(snap.y0 + i / (snap.sx * snap.sz));
		o.writeInt(snap.z0 + (i / snap.sx) % snap.sz);
	}

	private static BlockPos pos(CleanupPlan.Snapshot snap, CleanupSolver s, int i) {
		return new BlockPos(snap.x0 + s.x(i), snap.y0 + s.y(i), snap.z0 + s.z(i));
	}

	// ------------------------------------------------------------------ steps

	private static void runStep(Minecraft mc, LocalPlayer player, Level level, Step s) {
		stepStarted = true;
		BlockPos here = CleanupRunner.standCell(level, player);
		int n = steps == null ? 0 : steps.size();
		switch (s.kind()) {
			case CleanupSolver.WALK -> {
				if (here.equals(s.stand())) {
					advance();
					return;
				}
				status = "Building to plan: walking (step " + (stepIdx + 1) + " of " + n + ")";
				moveTo(level, player, s.path().isEmpty() ? List.of(s.stand()) : s.path(), false, Move.WALK);
			}
			case CleanupSolver.PILLAR -> {
				BlockPos top = s.stand().above(s.height());
				if (here.equals(top)) {
					advance();
					return;
				}
				status = "Building to plan: a " + s.height() + "-block pillar to reach higher up (step " + (stepIdx + 1) + " of " + n + ")";
				boolean inColumn = here.getX() == s.stand().getX() && here.getZ() == s.stand().getZ() && here.getY() >= s.stand().getY() && here.getY() < top.getY();
				if (!inColumn) {
					moveTo(level, player, List.of(s.stand()), true, Move.FOOT);
					return;
				}
				// (user, 21:35: "it was trying to build up on a torch but it couldnt, it was just jumping in place"; log:
				// "the pillar didn't go up" after ~30 s): a torch, flower or sign in the column can be walked through but no dirt
				// goes into its cell, so the pillar can never rise there. The planner keeps out of such cells now; if one is
				// there anyway (put there since the world was copied), the spot is dropped at once and the plan made again.
				for (int k = 0; k < s.height(); k++) {
					BlockPos c = s.stand().above(k); // (its own cell too: the first dirt goes where its feet are)
					BlockState cs = level.getBlockState(c);
					if (!cs.isAir() && !cs.canBeReplaced() && cs.getCollisionShape(level, c).isEmpty()) {
						blockedStands.add(s.stand());
						replan(cs.getBlock().getName().getString() + " at " + BlockPlacer.fmt(c) + " stands where the pillar would go");
						return;
					}
				}
				moving = Move.TOWER;
				mover.tower(player, s.stand(), s.height());
			}
			case BuildSolver.BUILD -> {
				MaterialReport.Pending b = blocks.get(s.pos());
				BlockState now = level.getBlockState(s.pos());
				if (b == null || !now.canBeReplaced()) {
					advance(); // already there (or something else is: the controller's usual ways deal with it)
					return;
				}
				if (here.distManhattan(s.stand()) > 1) {
					moveTo(level, player, List.of(s.stand()), false, Move.TO_STAND);
					return;
				}
				status = "Building to plan: step " + (stepIdx + 1) + " of " + n;
				// A stripped log it has none of goes in as the plain log (and is stripped right after, stripTick).
				MaterialReport.Pending target = b;
				b = StripInPlace.substitute(player, b, PlacementReader.inventoryCounts(player));
				stripTarget = b != target ? target : null;
				// Straight from here first; the placer's own ways only if that doesn't work.
				if (here.equals(s.stand()) && !fastFailed.contains(s.pos()) && BlockPlacer.selectItem(player, b.item())) {
					fastBlock = b;
					fastPhase = 0;
					fastStand = s.stand();
					fastCentred = false;
					fastPlacing = true;
					timer = 0;
					confirm = 0;
					mc.options.keyShift.setDown(true);
					return;
				}
				BlockPlacer.standHint(s.stand());
				// (question: "shouldn't it place the dirt so it can get into a place where it can place the stairs
				// correctly? why is that an issue"): a block that has to face a certain way (stairs, slabs, logs, anything
				// turned) may need a different spot, a pillar to stand on, or a dirt block to get the right face against.
				// The placer knows how but was told "no dirt" here; plain blocks still go from the planner's spot.
				BlockPlacer.start(List.of(b), "block", true, turned(b.state()));
				placerStartCount = 0;
				placerRunning = true;
			}
			case BuildSolver.SUPPORT -> {
				if (!level.getBlockState(s.pos()).canBeReplaced()) {
					advance();
					return;
				}
				if (!here.equals(s.stand())) {
					moveTo(level, player, List.of(s.stand()), false, Move.TO_STAND);
					return;
				}
				status = "Building to plan: a temporary dirt support (step " + (stepIdx + 1) + " of " + n + ")";
				BlockHitResult hit = CleanupRunner.placeHitFor(level, player, s.pos());
				Item dirt = dirtItem(player);
				if (dirt == null && !CreativeSupply.active()) {
					outOfDirt();
					return;
				}
				if (hit == null || dirt == null || !BlockPlacer.selectItem(player, dirt)) {
					failStep(s.pos(), hit == null ? "can't reach a face for the support" : "no dirt for the support");
					return;
				}
				handTarget = s.pos();
				handHit = hit;
				look.aim(player, hit.getLocation());
				handPlacing = true;
				handAimed = false;
				timer = 0;
				confirm = 0;
			}
			case CleanupSolver.BREAK -> {
				if (!isDirt(level, s.pos())) {
					advance();
					return;
				}
				boolean under = s.pos().equals(here.below()); // Or its own dirt nearby, taken back down
				status = (under ? "Building to plan: coming down my pillar" : "Building to plan: taking my dirt back down") + " (step " + (stepIdx + 1) + " of " + n + ")";
				BlockHitResult hit = CleanupRunner.liveHit(level, player, s.pos());
				if (hit == null) {
					if (!under) {
						advance(); // Tidying up, not needed for the plan: the cleanup gets it later
						return;
					}
					failStep(s.pos(), "can't see the pillar block under me");
					return;
				}
				handTarget = s.pos();
				handHit = hit;
				look.aim(player, hit.getLocation());
				handBreaking = true;
				handAimed = false;
				timer = 0;
				confirm = 0;
			}
			default -> advance();
		}
	}

	private static @Nullable Item dirtItem(LocalPlayer player) {
		for (Item it : Scaffold.items())
			if (net.travelboy.minestructor.compat.Inv.has(player.getInventory(), st -> st.is(it)))
				return it;
		return null;
	}

	private static boolean isDirt(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return !s.isAir() && (Scaffold.isScaffoldItem(s.getBlock().asItem()) || s.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK));
	}

	/** A step that didn't work: that block is left for later, and it plans again after three in a row. */
	private static void failStep(BlockPos p, String why) {
		MinestructorMod.LOGGER.info("Minestructor build: {} at {}", why, BlockPlacer.fmt(p));
		failed.add(p);
		BuildController.noteLeftOut(p);
		stepFailing = true;
		advance();
		if (++failsInRow >= 3)
			replan("three steps in a row didn't work");
	}

	private static void placerDone(Level level) {
		Step s = steps != null && stepIdx < steps.size() ? steps.get(stepIdx) : null;
		if (s == null)
			return;
		if (!level.getBlockState(s.pos()).canBeReplaced() && BlockPlacer.placedCount() > 0) {
			if (startStrip(level, s.pos()))
				return;
			placed++;
			failsInRow = 0;
			advance();
			return;
		}
		failStep(s.pos(), "the block didn't go in");
	}

	// ------------------------------------------------------------------ Strip in place

	/** The stripped log the current BUILD step put a plain log down for (null: none). */
	private static MaterialReport.@Nullable Pending stripTarget;
	private static boolean stripping = false;
	private static int stripPhase = 0, stripTries = 0;
	private static @Nullable BlockHitResult stripHit;
	/** Where the click that put the plain log down hit (its ray runs through the log), or null. */
	private static net.minecraft.world.phys.@Nullable Vec3 stripVia;

	/** The plain log stands where {@link #stripTarget} belongs: start stripping it (true), else false. */
	private static boolean startStrip(Level level, BlockPos pos) {
		MaterialReport.Pending t = stripTarget;
		if (t == null || !t.pos().equals(pos) || !StripInPlace.needsStrip(level, pos, t.state(), t.item()))
			return false;
		stripping = true;
		MaterialReport.Pending fb = fastBlock;
		BlockHitResult fh = fastHit;
		stripVia = fb != null && fh != null && fb.pos().equals(pos) ? fh.getLocation() : null;
		stripPhase = 0;
		stripTries = 0;
		timer = 0;
		status = "Building to plan: stripping the log with the axe";
		return true;
	}

	/**
	 * A smooth turn onto a face of the log it can see, the axe, one right click (crouched: the log isn't a
	 * container, but nothing else under the click opens either), then a check that it's stripped. Three tries, then the
	 * plain log stays (the controller's wrong-block handling deals with it) and the step counts as not done.
	 */
	private static void stripTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		MaterialReport.Pending t = stripTarget;
		if (t == null || mc.gameMode == null) {
			stripping = false;
			return;
		}
		if (PlacementPlanner.plannedMatch(level.getBlockState(t.pos()), t.state())) {
			if (++confirm < 3)
				return; // the server keeps it
			stripping = false;
			stripTarget = null;
			placed++;
			StepLog.countPlaced();
			failsInRow = 0;
			advance();
			return;
		}
		confirm = 0;
		switch (stripPhase) {
			case 0 -> {
				BlockHitResult h = StripInPlace.hitOn(level, player, t.pos(), stripVia); // The placing ray first, then a grid
				if (h == null || !StripInPlace.needsStrip(level, t.pos(), t.state(), t.item())) {
					stripFailed(h == null ? "no face of the log in sight to strip it (eye at " + BlockPlacer.fmt(BlockPos.containing(player.getEyePosition())) + ")"
							: "it isn't the plain log any more");
					return;
				}
				stripHit = h;
				look.aim(player, h.getLocation());
				stripPhase = 1;
				timer = 0;
			}
			case 1 -> {
				if (!look.step(player) && timer < 40)
					return;
				look.hold(player);
				if (!MenuClicker.selectMatching(player, st -> st.is(net.minecraft.tags.ItemTags.AXES))) {
					stripFailed("no axe");
					return;
				}
				stripPhase = 2;
				timer = 0;
			}
			case 2 -> {
				look.hold(player);
				if (timer < 3)
					return; // the axe in hand and the look settled on the server
				BlockHitResult h = stripHit;
				if (h != null)
					mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, h);
				player.swing(InteractionHand.MAIN_HAND);
				stripPhase = 3;
				timer = 0;
			}
			default -> {
				look.hold(player);
				if (timer < 8)
					return;
				if (++stripTries < 3) {
					stripPhase = 0; // didn't take: look again, click again
					timer = 0;
					return;
				}
				stripFailed("the axe click didn't strip it");
			}
		}
	}

	private static void stripFailed(String why) {
		stripping = false;
		MaterialReport.Pending t = stripTarget;
		stripTarget = null;
		if (t != null) {
			MinestructorMod.LOGGER.info("Minestructor build: strip in place at {}: {}", BlockPlacer.fmt(t.pos()), why);
			failStep(t.pos(), "couldn't strip the log in place");
		}
	}

	/** The step at {@link #stepIdx} is over: one line in the step log with the ticks it took. */
	private static void endStep(boolean ok) {
		List<Step> st = steps;
		if (st == null || stepIdx >= st.size() || !stepStarted) {
			stepTicks = 0;
			return;
		}
		stepStarted = false;
		Step s = st.get(stepIdx);
		String kind = switch (s.kind()) {
			case CleanupSolver.WALK -> "WALK";
			case CleanupSolver.PILLAR -> "PILLAR";
			case BuildSolver.BUILD -> "BUILD";
			case BuildSolver.SUPPORT -> "SUPPORT";
			case CleanupSolver.BREAK -> "BREAK";
			default -> "STEP" + s.kind();
		};
		int size = s.kind() == CleanupSolver.WALK ? Math.max(1, s.path().size()) : s.kind() == CleanupSolver.PILLAR ? s.height() : 0;
		MaterialReport.Pending b = s.kind() == BuildSolver.BUILD ? blocks.get(s.pos()) : null;
		StepLog.runner(kind, s.pos(), stepTicks, ok, size, b != null ? MaterialReport.itemName(b.item()) : "");
		stepTicks = 0;
	}

	/** Its pillars may be gone (a mid-build cleanup took the climbing dirt down): none are kept. */
	static void forgetPillars() {
		ownPillars.clear();
	}

	/** The top block of one of its pillars came down: that pillar is a block shorter (gone at 0). */
	private static void pillarBlockGone(BlockPos p) {
		for (int i = ownPillars.size() - 1; i >= 0; i--) {
			int[] pl = ownPillars.get(i);
			if (pl[0] == p.getX() && pl[2] == p.getZ() && pl[1] + pl[3] - 1 == p.getY()) {
				if (--pl[3] <= 0)
					ownPillars.remove(i);
				protectPlan();
				return;
			}
		}
	}

	// ------------------------------------------------------------------ moving

	private static void moveTo(Level level, LocalPlayer player, List<BlockPos> path, boolean exact, Move why) {
		moving = why;
		mover.follow(level, player, path, exact);
	}

	private static void moverTick(Minecraft mc, LocalPlayer player, Level level) {
		CarefulMover.Result r = mover.tick(mc, player, level);
		if (r == CarefulMover.Result.RUNNING)
			return;
		if (r == CarefulMover.Result.ARRIVED) {
			Unstick.noteMoved();
			if (moving == Move.TOWER) {
				Step cur = steps != null && stepIdx < steps.size() ? steps.get(stepIdx) : null;
				if (cur != null && cur.kind() == CleanupSolver.PILLAR) {
					ownPillars.add(new int[] { cur.stand().getX(), cur.stand().getY(), cur.stand().getZ(), cur.height() });
					protectPlan();
				}
			}
			if (moving == Move.WALK || moving == Move.TOWER)
				advance();
			return;
		}
		if (r != CarefulMover.Result.FAILED)
			return;
		BlockPos at = mover.failedAt();
		if (at != null) {
			blockedStands.add(at);
			walkFails.put(at, System.currentTimeMillis());
		}
		Unstick.noteWalkFailed(CleanupRunner.standCell(level, player));
		if (Unstick.trapped()) {
			Unstick.start(player);
			return;
		}
		Step cur = steps != null && stepIdx < steps.size() ? steps.get(stepIdx) : null;
		if (cur != null && cur.kind() == CleanupSolver.PILLAR)
			blockedStands.add(cur.stand());
		replan(moving == Move.TOWER ? "the pillar didn't go up" : "couldn't get somewhere");
	}

	// ------------------------------------------------------------------ A planned block, directly

	/**
	 * (test feedback: "it should be doing it quickly, because all of the blocks are right there next to each other
	 * and it's a robot; it can turn its head a little faster, it can move in a precise manner"; log watch: every planned
	 * block went through the placer's whole round: planning where to stand again (copying the area round the bot), walking
	 * to the spot it was already on, settling, turning, holding 3 ticks, checking, and a cooldown before the next): the
	 * bot is on the planner's spot, so it crouches, works out the best click from where its eye really is
	 * ({@link PlacementPlanner#quickClick}: the same legit checks), turns smoothly onto it, asks the game's own placement
	 * code that the click gives exactly the wanted block with the look it has now, clicks once, and waits for the server
	 * to keep the block (a refused one is put back). Then straight on to the next step. Anything that doesn't work out
	 * (no click from here, the look wouldn't give it right, nothing went in) goes to the placer's own ways, as before.
	 */
	private static void fastTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		MaterialReport.Pending b = fastBlock;
		if (b == null || mc.gameMode == null) {
			fastPlacing = false;
			return;
		}
		mc.options.keyShift.setDown(true);
		switch (fastPhase) {
			case 0 -> {
				// Crouched (the eye the click is worked out from) and not sliding.
				if ((!player.isCrouching() || player.getDeltaMovement().horizontalDistanceSqr() > 1.0E-4) && timer < 12)
					return;
				if (!level.getBlockState(b.pos()).canBeReplaced()) {
					fastDone(level, b);
					return;
				}
				float[] lk = new float[2];
				PlacementPlanner.Click c = PlacementPlanner.quickClick(level, player, b.pos(), b.state(), b.item(), lk);
				if (c == null) {
					// (log watch, fresh world: standing logs "36 clicks can give it, 36 in reach ... none in sight",
					// the bot 0.2-0.3 off the middle of its spot): the planner works the click out from the middle of the
					// spot, and at grazing angles (down past a neighbour onto the face under a standing log) a few tenths
					// decide it. Before the placer takes it: a small crouched step to the middle, then once more.
					BlockPos st = fastStand;
					if (!fastCentred && st != null) {
						fastCentred = true;
						// The planner may have counted on standing up to 0.19 off the middle (a roof stair from under
						// or beside it): the point of the spot a click works from, the middle first.
						double[] to = standPointFor(level, player, st, b);
						if (Math.hypot(to[0] - player.getX(), to[1] - player.getZ()) > 0.06) {
							fastTo = to;
							fastPhase = 4;
							timer = 0;
							return;
						}
					}
					stopMoving(mc);
					fastFallback(b, "no click from the planned spot" + (fastCentred ? " (also from its middle)" : "") + ": " + PlacementPlanner.lastDiag); // why it failed, for the log
					return;
				}
				stopMoving(mc);
				fastHit = new BlockHitResult(c.hit(), c.face(), c.clickPos(), false);
				look.begin(player, lk[0], lk[1]);
				fastPhase = 1;
				timer = 0;
				confirm = 0;
			}
			case 1 -> {
				if (confirm == 0 && !look.step(player) && timer < 60)
					return;
				look.hold(player);
				if (++confirm < 3)
					return; // held 2 ticks: the server has the final look (a stair faces the way it says) before the click
				BlockHitResult hit = fastHit;
				if (hit == null || !BlockPlacer.selectItem(player, b.item())) {
					fastFallback(b, "lost the item");
					return;
				}
				// The game's own placement code, with the look it has right now: never a click it knows is wrong.
				if (!PlacementPlanner.wouldPlace(level, player, hit, b.pos(), b.state(), b.item())) {
					fastFallback(b, "the click wouldn't give it the right way round from here");
					return;
				}
				if (!ClickGuard.place(level, player, hit, b.pos(), b.item(), "build")) { // In the hand, and into its own spot
					fastFallback(b, "the click wouldn't put it in its spot");
					return;
				}
				net.minecraft.world.InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				if (r.consumesAction())
					player.swing(InteractionHand.MAIN_HAND);
				fastPhase = 2;
				timer = 0;
				confirm = 0;
			}
			case 4 -> {
				// A small crouched step to the middle of the planned spot (shift held: it can't step off an
				// edge), keys relative to the view so it never turns; then phase 0 tries the click once more.
				double[] to = fastTo; // The middle, or the point 0.19 off it the click works from
				double dx = to == null ? 0 : to[0] - player.getX(), dz = to == null ? 0 : to[1] - player.getZ();
				boolean still = player.getDeltaMovement().horizontalDistanceSqr() < 0.0004;
				if (Math.hypot(dx, dz) < 0.06 || timer > 30) {
					stopMoving(mc);
					if (still || timer > 36) {
						fastPhase = 0;
						timer = 0;
					}
					return;
				}
				double yaw = Math.toRadians(player.getYRot());
				double fwd = -dx * Math.sin(yaw) + dz * Math.cos(yaw);
				double left = dx * Math.cos(yaw) + dz * Math.sin(yaw);
				mc.options.keyUp.setDown(fwd > 0.03);
				mc.options.keyDown.setDown(fwd < -0.03);
				mc.options.keyLeft.setDown(left > 0.03);
				mc.options.keyRight.setDown(left < -0.03);
			}
			default -> {
				look.hold(player);
				BlockState now = level.getBlockState(b.pos());
				if (!now.canBeReplaced()) {
					if (++confirm < 3)
						return; // the server keeps it (a refused block is put back a moment later)
					fastDone(level, b);
					return;
				}
				confirm = 0;
				if (timer > 12)
					fastFallback(b, "the block didn't go in");
			}
		}
	}

	/** Where in its spot the crouched step goes (x, z). */
	private static double @Nullable [] fastTo;

	/**
	 * The point of the standing spot {@code st} (its middle, else up to {@link BuildSolver#STAND_OFF} off it, as
	 * the planner counted) from whose eye {@link PlacementPlanner#quickClickFrom} finds a click for {@code b}; the middle
	 * if none does (the short step first, then the placer).
	 */
	private static double[] standPointFor(Level level, LocalPlayer player, BlockPos st, MaterialReport.Pending b) {
		double cx = st.getX() + 0.5, cz = st.getZ() + 0.5, ey = player.getEyeY();
		float[] lk = new float[2];
		if (PlacementPlanner.quickClickFrom(level, player, b.pos(), b.state(), b.item(), new net.minecraft.world.phys.Vec3(cx, ey, cz), lk) != null)
			return new double[] { cx, cz };
		for (double[] o : BuildSolver.STAND_OFFS) {
			double x = cx + o[0], z = cz + o[1];
			if (PlacementPlanner.quickClickFrom(level, player, b.pos(), b.state(), b.item(), new net.minecraft.world.phys.Vec3(x, ey, z), lk) != null)
				return new double[] { x, z };
		}
		return new double[] { cx, cz };
	}

	/** Lets go of the movement keys (the centring step). */
	private static void stopMoving(Minecraft mc) {
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
	}

	/** Something is there now: the right block counts, a wrong one goes to the placer (it breaks and redoes it). */
	private static void fastDone(Level level, MaterialReport.Pending b) {
		fastPlacing = false;
		if (extraPlacing) { // A torch on the way, done (or not): on with the plan
			extraPlacing = false;
			if (PlacementPlanner.plannedMatch(level.getBlockState(b.pos()), b.state())) {
				extrasPlaced++;
				StepLog.countPlaced();
				if (startExtra(level))
					return;
			}
			advance();
			return;
		}
		if (startStrip(level, b.pos())) // The plain log is in: strip it now, then it counts
			return;
		if (PlacementPlanner.plannedMatch(level.getBlockState(b.pos()), b.state()) && ChestPairs.ok(level, b.pos(), level.getBlockState(b.pos()), b.state())) {
			placed++;
			StepLog.countPlaced(); // The heartbeat's count
			failsInRow = 0;
			if (startExtra(level))
				return; // A torch in reach from here first
			advance();
			return;
		}
		// Wrong (shouldn't happen: the game's own code was asked first): the placer takes it now, from the same spot; it
		// breaks the wrong block and places it again.
		fastFailed.add(b.pos());
		MinestructorMod.LOGGER.info("Minestructor build: {} came out as {}; the placer redoes it", BlockPlacer.fmt(b.pos()), level.getBlockState(b.pos()));
		List<Step> st = steps;
		if (st != null && stepIdx < st.size())
			BlockPlacer.standHint(st.get(stepIdx).stand());
		BlockPlacer.start(List.of(b), "block", true, turned(b.state()));
		placerStartCount = 0;
		placerRunning = true;
	}

	/** The direct way didn't work for this block: the placer's own ways from the same spot (as it used to). */
	private static void fastFallback(MaterialReport.Pending b, String why) {
		fastPlacing = false;
		if (extraPlacing) { // The torch didn't work from here: the placer gets it later, as before
			extraPlacing = false;
			advance();
			return;
		}
		fastFailed.add(b.pos());
		MinestructorMod.LOGGER.info("Minestructor build: {} at {} ({}); the placer takes it", why, BlockPlacer.fmt(b.pos()), MaterialReport.itemName(b.item()));
		// (log watch, 10:41-10:44: "no click from the planned spot: 54 clicks can give it, 54 in reach ..., none in sight
		// with the right look", 9 times on the roof; the planner believed it could): the plan is saved for replay with the
		// block, the step and where the eye really was, so the planner's sight can be compared with the game's.
		java.util.function.Consumer<String> d = lastPlanDumper;
		if (d != null && why.startsWith("no click") && noClickDumps < 6) {
			noClickDumps++;
			LocalPlayer me = Minecraft.getInstance().player;
			String extra = "[no click: " + BlockPlacer.fmt(b.pos()) + " at step " + (stepIdx + 1) + (me != null ? String.format(java.util.Locale.ROOT, ", eye %.2f %.2f %.2f", me.getX(), me.getEyeY(), me.getZ()) : "") + "]";
			PLANNER.execute(() -> d.accept(extra));
		}
		// runStep sees the block in fastFailed and starts the placer for it on the next tick.
	}

	// ------------------------------------------------------------------ by hand: a support block, a pillar block

	// ------------------------------------------------------------------ Torches on the way

	/**
	 * (step log, 09:43-13:20: 60 torches through the placer, 22% of its time, ~4 s each, mostly walking to them
	 * one by one): a torch of the build within reach of where it stands, that can stay there now (its wall or floor is in),
	 * goes in from here with the direct click (the same legit checks), right after a block of the plan. One go each; one
	 * that doesn't work stays for the placer.
	 */
	private static boolean extraPlacing = false;
	private static final Set<BlockPos> extraTried = new HashSet<>();
	private static int extrasPlaced = 0;

	private static boolean startExtra(Level level) {
		if (!BotConfig.torchesOnTheWay)
			return false;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null)
			return false;
		net.minecraft.world.phys.Vec3 eye = player.getEyePosition();
		for (MaterialReport.Pending a : BuildController.torchesToPlace()) {
			if (extraTried.contains(a.pos()) || a.pos().distToCenterSqr(eye) > 4.2 * 4.2)
				continue;
			if (!level.getBlockState(a.pos()).canBeReplaced() || !a.state().canSurvive(level, a.pos()))
				continue;
			extraTried.add(a.pos().immutable());
			if (!BlockPlacer.selectItem(player, a.item()))
				continue;
			fastBlock = a;
			fastPhase = 0;
			fastStand = CleanupRunner.standCell(level, player);
			fastCentred = true; // no centring step for an extra
			fastPlacing = true;
			extraPlacing = true;
			timer = 0;
			confirm = 0;
			mc.options.keyShift.setDown(true);
			status = "Building to plan: a torch on the way";
			return true;
		}
		return false;
	}

	/** What the last support click returned (for the log when it didn't go down). */
	private static String lastSupportResult = "";

	/** A temporary dirt support: smooth turn onto the face, one click (crouched), then a check that it's there. */
	private static void placeTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		BlockPos p = handTarget;
		if (p == null || handHit == null) {
			handPlacing = false;
			return;
		}
		if (!handAimed) {
			if (confirm == 0 && !look.step(player))
				return;
			look.hold(player);
			mc.options.keyShift.setDown(true);
			// (log watch: supports "didn't go down (click: Fail[] ... there: Air)", 2 of 11): the game refuses a block
			// where the player's own body is, and off the middle of its spot the bot's box reached into the support's
			// cell. A small crouched step back to the middle of its own spot first (at most 2 s).
			if (confirm == 0 && player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(p)) && timer < 40) {
				BlockPos own = player.blockPosition();
				double dx = own.getX() + 0.5 - player.getX(), dz = own.getZ() + 0.5 - player.getZ();
				double yaw = Math.toRadians(player.getYRot());
				double fwd = -dx * Math.sin(yaw) + dz * Math.cos(yaw), left = dx * Math.cos(yaw) + dz * Math.sin(yaw);
				mc.options.keyUp.setDown(fwd > 0.03);
				mc.options.keyDown.setDown(fwd < -0.03);
				mc.options.keyLeft.setDown(left > 0.03);
				mc.options.keyRight.setDown(left < -0.03);
				return;
			}
			stopMoving(mc);
			// (log watch: 5 of 11 temporary supports "didn't go down"): held 2 ticks first, like the fast placement
			//, so the server has the final look and the bot has stopped crouching down before the click.
			if (++confirm < 3)
				return;
			confirm = 0;
			handAimed = true;
			// Dirt in the hand (it clicked with whatever was there: a stair, a trapdoor, a lantern stayed behind
			// where dirt belonged and nothing took it down), and the dirt lands in the support's own spot.
			if (!ClickGuard.place(level, player, handHit, p, null, "build support")) {
				handPlacing = false;
				failStep(p, "the support click wouldn't put dirt in its spot");
				return;
			}
			net.minecraft.world.InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, handHit);
			lastSupportResult = r.toString();
			if (r.consumesAction())
				player.swing(InteractionHand.MAIN_HAND);
			timer = 0;
			return;
		}
		look.hold(player);
		if (timer < 6)
			return;
		handPlacing = false;
		if (!level.getBlockState(p).canBeReplaced()) {
			failsInRow = 0;
			advance();
		} else
			failStep(p, "the support didn't go down (click: " + lastSupportResult + ", clicked " + BlockPlacer.fmt(handHit.getBlockPos()) + " " + handHit.getDirection()
					+ ", holding " + player.getMainHandItem().getItem() + ", there: " + level.getBlockState(p).getBlock().getName().getString() + ")"); // why it failed, for the log
	}

	/** Its own pillar block under its feet: smooth turn, crouched, hold attack; counted once it stays gone 6 ticks. */
	private static void breakTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		BlockPos p = handTarget;
		if (p == null || handHit == null) {
			handBreaking = false;
			return;
		}
		if (!isDirt(level, p)) {
			if (++confirm < 6)
				return; // gone on screen: wait for the server to agree
			handBreaking = false;
			failsInRow = 0;
			pillarBlockGone(p);
			advance();
			return;
		}
		confirm = 0;
		if (timer > 100) {
			handBreaking = false;
			failStep(p, "the pillar block wouldn't break");
			return;
		}
		if (!handAimed) {
			if (!look.step(player))
				return;
			handAimed = true;
		}
		look.hold(player);
		mc.options.keyShift.setDown(true);
		mc.gameMode.continueDestroyBlock(p, handHit.getDirection());
		player.swing(InteractionHand.MAIN_HAND);
	}
}
