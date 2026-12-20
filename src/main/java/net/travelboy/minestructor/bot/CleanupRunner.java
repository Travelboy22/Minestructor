package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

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
 * Carries out the climbing-dirt cleanup planned by {@link CleanupPlan}, step by step, and plans again
 * whenever the real world doesn't go along.
 *
 * <h2>Phases</h2>
 * <ol>
 *   <li><b>Planning</b>: the area is copied a slice per tick ({@link CleanupPlan.Capture}), then the whole
 *       cleanup is planned on a background thread (no stutter). The plan's summary and first steps are
 *       logged ("Minestructor cleanup plan: ...").</li>
 *   <li><b>Steps</b>:
 *       <ul>
 *         <li>BREAK: if the bot isn't standing where the plan says, it walks there first; then, if the
 *             block is in sight from where it really stands, it breaks it itself (smooth turn, hold attack,
 *             max 5 s; the right tool comes up by itself). A block already gone is skipped.</li>
 * <li>WALK: along the planned way (max 30 s per waypoint), through the shared {@link CarefulMover}:
 * Baritone between waypoints, every move on or off a ladder by hand, crouched at the end.</li>
 *         <li>PILLAR: Baritone first walks onto the exact foot of the pillar (no placing allowed on the way,
 *), then the bot builds the pillar itself like a player (looks straight down, holds
 *             jump, puts dirt under its feet each jump). The plan already has those blocks' removal in it: it
 *             rides every pillar back down, breaking it under its feet.</li>
 *       </ul>
 *       Doors, gates and trapdoors in the way of a walk, open or closed, are dealt with by {@link DoorAssist}
 * (for every walk of every job); between steps, doors it opened are closed behind it
 *       ({@link DoorCloser}).</li>
 *   <li><b>Planning again</b>, from where the bot really is: when a walk or a pillar doesn't get there,
 *       when a block doesn't break, when dirt turns up that the plan doesn't know about, and every 80
 *       steps to correct small drift. A block that failed twice is left out of later plans.</li>
 *   <li><b>End</b>: no dirt left (or only blocks it couldn't plan a way to, which are listed in chat; dirt
 * sealed in under the build with no open side is mentioned separately), doors closed behind it
 *       (walking back if needed). Six plans in a row that removed nothing also end it, with the list, so it
 *       can never loop.</li>
 * </ol>
 *
 * <h2>Why</h2>
 * (see {@link CleanupPlan}). Replaces the decide-one-block-at-a-time cleanup of fixes 124-137
 * (whose pieces live on here: hand-breaking, door handling, failure counting, the build ban during the
 * cleanup in {@link BaritoneProfile}).
 */
final class CleanupRunner {
	private static final ExecutorService PLANNER = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Minestructor cleanup planner");
		t.setDaemon(true);
		return t;
	});

	private static boolean active = false;
	private static int removed = 0;
	private static final Map<BlockPos, Integer> failures = new HashMap<>();
	/** Spots Baritone couldn't get to; later plans don't send it there again. */
	private static final Set<BlockPos> blockedStands = new HashSet<>();
	/**
	 * The bot's own pillars still standing, oldest first: {base x, y, z, blocks}. Kept across plans (a pillar
	 * goes on when its PILLAR step arrives, comes down a block each time its top block is broken), so every new plan
	 * knows which dirt is the bot's way back down.
	 */
	private static final List<int[]> ownPillars = new ArrayList<>();
	/** The last plan found the bot somewhere it can't get down from without breaking the build. */
	private static boolean stranded = false, endedStranded = false;
	private static @Nullable BlockPos strandedAt;
	private static int planCount = 0;

	/** The last cleanup ended with the bot boxed in up on the build (the project pauses, it doesn't finish). */
	static boolean endedStranded() {
		return endedStranded;
	}

	static @Nullable BlockPos strandedAt() {
		return strandedAt;
	}

	// Planning.
	private static CleanupPlan.@Nullable Capture capture;
	private static @Nullable CompletableFuture<CleanupPlan.Result> future;
	private static @Nullable List<CleanupPlan.Step> plan;
	private static Set<BlockPos> planSkipped = new HashSet<>();
	private static int stepIdx = 0, stepsSincePlan = 0, plansWithoutProgress = 0, removedAtPlan = 0;
	private static String status = "";

	// Hand-breaking.
	private static boolean handBreaking = false, handAimed = false;
	/** Ticks the broken block has stayed gone (counted at 6); a final scan for stray dirt was done. */
	private static int breakConfirm = 0;
	private static boolean finalScanDone = false;
	private static @Nullable BlockPos breakTarget;
	private static @Nullable BlockHitResult breakHit;
	private static final SmoothLook look = new SmoothLook();

	/**
	 * Every walk, ladder move and pillar goes through the shared {@link CarefulMover} (waypoints along the
	 * planned way, ladders and pillars by hand, crouching to settle), the same one the build's placer uses now.
	 */
	private static final CarefulMover mover = new CarefulMover("cleanup");

	/** What the mover is doing for the current step. */
	private enum Move {
		STEP_WALK, TO_STAND, PILLAR_FOOT, TOWER
	}

	private static Move moving = Move.STEP_WALK;
	// Putting down a block (building a way down when boxed in).
	private static boolean placing = false;
	private static @Nullable BlockPos placeTarget;
	private static @Nullable BlockHitResult placeHit;
	private static int timer = 0;
	private static @Nullable BlockPos walkGoal; // diagnostics only

	private static int checkTicks = 0;

	private CleanupRunner() {
	}

	static boolean active() {
		return active;
	}

	static int removed() {
		return removed;
	}

	/** One line for the sidebar. */
	static String activity() {
		if (DoorCloser.busy())
			return "Closing a door behind me";
		return status;
	}

	/** Starts the cleanup (the caller already checked there is climbing dirt). */
	static void start() {
		removed = 0;
		finalScanDone = false;
		failures.clear();
		blockedStands.clear();
		ownPillars.clear();
		stranded = false;
		endedStranded = false;
		strandedAt = null;
		planCount = 0;
		resetSub();
		plan = null;
		capture = null;
		future = null;
		plansWithoutProgress = 0;
		removedAtPlan = -1; // the first plan isn't "a plan that removed nothing"
		DoorCloser.reset();
		active = true;
		status = "Planning the cleanup";
		BaritoneProfile.clearingScaffold(true);
	}

	/** Stops at once (tracked dirt is kept, so it can start again). */
	static void cancel() {
		if (active)
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		DoorCloser.cancel();
		resetSub();
		plan = null;
		capture = null;
		future = null;
		active = false;
		BaritoneProfile.cleanupClimb(false);
		BaritoneProfile.clearingScaffold(false);
	}

	private static void resetSub() {
		Minecraft.getInstance().options.keyShift.setDown(false);
		handBreaking = false;
		breakConfirm = 0;
		placing = false;
		mover.cancel();
		walkGoal = null;
		breakTarget = null;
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
		DoorCloser.observe(player, level);
		diagnose(mc, player);
		if (handBreaking) {
			handBreakTick(mc, player, level);
			return;
		}
		if (placing) {
			placeTick(mc, player, level);
			return;
		}
		if (mover.busy()) {
			moverTick(mc, player, level);
			return;
		}
		if (capture != null || future != null || plan == null) {
			planTick(player, level);
			return;
		}
		if (DoorCloser.tick(player, level, false))
			return;
		// Dirt the plan doesn't know about (Baritone put some down on the way): plan again.
		if (++checkTicks >= 20) {
			checkTicks = 0;
			// Every 250 steps (was 80) to correct drift; dirt the plan doesn't know about still re-plans at once.
			if (unknownDirt() || stepsSincePlan >= 250) {
				replan("new dirt or drift");
				return;
			}
		}
		if (stepIdx >= plan.size()) {
			List<BlockPos> left = remaining();
			if (left.isEmpty()) {
				// A last scan for untracked dirt (a fresh plan scans first) before it may say it's done.
				if (!finalScanDone) {
					finalScanDone = true;
					replan("final check for climbing dirt");
					return;
				}
				if (DoorCloser.tick(player, level, true))
					return;
				finish(level);
				return;
			}
			replan("plan done but " + left.size() + " left");
			return;
		}
		runStep(mc, player, level, plan.get(stepIdx));
	}

	/** Starts the step at {@code stepIdx}. */
	private static void runStep(Minecraft mc, LocalPlayer player, Level level, CleanupPlan.Step s) {
		BlockPos here = standCell(level, player);
		int n = plan == null ? 0 : plan.size();
		switch (s.kind()) {
			case BREAK -> {
				if (!isDirt(level, s.pos())) {
					advance();
					return;
				}
				status = what() + ": step " + (stepIdx + 1) + " of " + n + " (" + remaining().size() + " left)";
				BlockHitResult hit = liveHit(level, player, s.pos());
				if (hit == null && !here.equals(s.stand())) {
					moveTo(level, player, List.of(s.stand()), false, Move.TO_STAND); // get onto the exact spot first (ladders by hand)
					return;
				}
				if (hit == null) {
					blockedStands.add(here); // Next plan, another spot for it (not the same one again)
					fail(s.pos(), "can't see it from " + BlockPlacer.fmt(here));
					return;
				}
				baritone().getPathingBehavior().cancelEverything();
				breakTarget = s.pos();
				breakHit = hit;
				look.aim(player, hit.getLocation());
				handBreaking = true;
				handAimed = false;
				timer = 0;
			}
			case WALK -> {
				if (here.equals(s.stand())) {
					advance();
					return;
				}
				status = what() + ": walking to the next spot (step " + (stepIdx + 1) + " of " + n + ")";
				// Along the planned way, a waypoint at every change of height (and every 5 spots), so Baritone
				// can't take a way of its own: it once dropped off a roof edge the plan never went near and was boxed in.
				// Along the planned way, waypoints at every change of height and every 5 spots, ladders by hand
				// (CarefulMover).
				moveTo(level, player, s.path(), false, Move.STEP_WALK);
			}
			case PLACE -> {
				if (!level.getBlockState(s.pos()).canBeReplaced()) {
					advance();
					return;
				}
				if (!here.equals(s.stand())) {
					moveTo(level, player, List.of(s.stand()), true, Move.TO_STAND);
					return;
				}
				status = "Building my way down: placing dirt at " + BlockPlacer.fmt(s.pos()) + " (step " + (stepIdx + 1) + " of " + n + ")";
				BlockHitResult hit = placeHitFor(level, player, s.pos());
				if (hit == null) {
					fail(s.pos(), "can't reach a face to place against from " + BlockPlacer.fmt(here));
					return;
				}
				net.minecraft.world.item.Item dirtItem = null;
				for (net.minecraft.world.item.Item it : Scaffold.items())
					if (net.travelboy.minestructor.compat.Inv.has(player.getInventory(), st -> st.is(it))) {
						dirtItem = it;
						break;
					}
				if (dirtItem == null || !BlockPlacer.selectItem(player, dirtItem)) {
					fail(s.pos(), "no dirt left to build down with");
					return;
				}
				baritone().getPathingBehavior().cancelEverything();
				placeTarget = s.pos();
				placeHit = hit;
				look.aim(player, hit.getLocation());
				placing = true;
				handAimed = false;
				timer = 0;
			}
			case PILLAR -> {
				BlockPos top = s.endStand();
				if (here.equals(top)) {
					advance();
					return;
				}
				status = what() + ": building a " + s.height() + "-block pillar to reach the next ones (step " + (stepIdx + 1) + " of " + n + ")";
				// First onto the exact foot of the pillar, on foot (Baritone may not place anything on the way),
				// then up. Sent straight to the top from wherever it was, Baritone sometimes found its own way up (other
				// columns, the house) and ended somewhere the plan didn't expect (log: "couldn't get to 34 -52 6 (at 31
				// -51 6)", over and over).
				boolean inColumn = here.getX() == s.stand().getX() && here.getZ() == s.stand().getZ() && here.getY() >= s.stand().getY() && here.getY() < top.getY();
				if (!inColumn) {
					moveTo(level, player, List.of(s.stand()), true, Move.PILLAR_FOOT);
					return;
				}
				// The climb itself is done here, not by Baritone: sent to a spot 16-18 blocks straight up, Baritone
				// gave up again and again (log: "couldn't get to 24 -37 -6 (at 24 -54 -6)", plan after plan).
				baritone().getPathingBehavior().cancelEverything();
				moving = Move.TOWER;
				walkGoal = s.stand();
				mover.tower(player, s.stand(), s.height());
			}
		}
	}

	private static void advance() {
		stepIdx++;
		stepsSincePlan++;
	}

	/** A block didn't work out: count it, skip it, and plan again from here. */
	private static void fail(BlockPos p, String why) {
		failures.merge(p, 1, Integer::sum);
		MinestructorMod.LOGGER.info("Minestructor cleanup: {} didn't work ({}); planning again", BlockPlacer.fmt(p), why);
		replan("a block didn't work");
	}

	// ------------------------------------------------------------------ planning

	private static void replan(String why) {
		MinestructorMod.LOGGER.info("Minestructor cleanup: planning again ({})", why);
		plan = null;
		capture = null;
		future = null;
	}

	private static void planTick(LocalPlayer player, Level level) {
		if (future != null) {
			if (!future.isDone())
				return;
			CleanupPlan.Result r;
			try {
				r = future.get();
			} catch (Exception e) {
				MinestructorMod.LOGGER.error("Minestructor cleanup: planning failed", e);
				future = null;
				finish(level);
				return;
			}
			future = null;
			plan = r.steps();
			if (!plan.isEmpty())
				finalScanDone = false; // More work: scan again at its end
			planSkipped = r.skipped();
			stranded = r.stranded();
			stepIdx = 0;
			stepsSincePlan = 0;
			MinestructorMod.LOGGER.info("Minestructor cleanup plan: {}", r.summary());
			for (int i = 0; i < Math.min(25, plan.size()); i++)
				MinestructorMod.LOGGER.info("Minestructor cleanup plan:   {}. {}", i + 1, plan.get(i));
			if (plan.isEmpty()) {
				finish(level);
				return;
			}
			// Six (was three): a failed walk now blocks that spot for the next plans, so a couple of plans in a
			// row can go to Baritone not making it somewhere before the work goes on.
			if (removed == removedAtPlan && ++plansWithoutProgress >= 6) {
				finish(level); // six plans in a row and nothing came down: stop rather than loop
				return;
			}
			if (removed > removedAtPlan)
				plansWithoutProgress = 0;
			removedAtPlan = removed;
			return;
		}
		if (capture == null) {
			// (test feedback: "it should scan when it does the cleanup calculation"): every plan starts with a
			// fresh look for climbing dirt nobody tracked (dirt or grass where the build wants nothing, not joined to the
			// ground), once the build's chunks and the schematic are loaded. So the last plan, the one that finds nothing
			// left, has checked the real world just before the cleanup ends.
			fi.dy.masa.litematica.schematic.placement.SchematicPlacement pl = BuildController.placement();
			if (pl != null) {
				if (!Scaffold.areaReady(pl)) {
					status = "Planning the cleanup (waiting for the build area to load)";
					return;
				}
				int found = Scaffold.adoptStrays(pl);
				if (found > 0)
					MinestructorMod.LOGGER.info("Minestructor cleanup: {} more climbing dirt blocks found before planning", found);
			}
			List<BlockPos> left = remaining();
			if (left.isEmpty()) {
				plan = List.of();
				stepIdx = 0;
				return;
			}
			capture = new CleanupPlan.Capture(new HashSet<>(left), standCell(level, player));
			status = "Planning the cleanup";
		}
		if (!capture.step(level, 6000)) {
			status = "Planning the cleanup (" + (int) (capture.progress() * 100) + "%)";
			return;
		}
		CleanupPlan.Capture c = capture;
		capture = null;
		BlockPos start = standCell(level, player);
		status = "Planning the cleanup (working it out)";
		Set<BlockPos> blocked = new HashSet<>(blockedStands);
		List<int[]> pillars = new ArrayList<>();
		for (int[] pl : ownPillars)
			pillars.add(pl.clone());
		// Every plan's input is kept (the last three), not only plans that left blocks out, so any plan that
		// went wrong in the game can be replayed outside it.
		java.nio.file.Path dumpFile = WorldStore.file("cleanup-snapshot-" + (planCount++ % 3) + ".bin");
		future = CompletableFuture.supplyAsync(() -> {
			if (dumpFile != null && BuildRunner.DEV_DUMPS) // A development tool, off in the release
				dump(dumpFile, c.snap, start, blocked, pillars); // The exact world the planner saw, to test it outside the game
			return CleanupPlan.plan(c.snap, start, blocked, pillars);
		}, PLANNER);
	}

	/**
	 * Writes the planner's input (the copied area, the bot's spot, the blocked spots) to a file in the world's
	 * Minestructor folder when a plan leaves blocks out, so the plan can be re-run and studied outside the game
	 * with {@link CleanupSolver}'s tests. Format: "MSC2", sx, sy, sz, x0, y0, z0, start x/y/z, blocked count and
	 * x/y/z each, own pillar count and x/y/z/blocks each, then the cells (one byte each, CleanupSolver codes).
	 */
	private static void dump(java.nio.file.Path file, CleanupPlan.Snapshot snap, BlockPos start, Set<BlockPos> blocked, List<int[]> pillars) {
		try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(file)))) {
			out.writeBytes("MSC2");
			out.writeInt(snap.sx);
			out.writeInt(snap.sy);
			out.writeInt(snap.sz);
			out.writeInt(snap.x0);
			out.writeInt(snap.y0);
			out.writeInt(snap.z0);
			out.writeInt(start.getX());
			out.writeInt(start.getY());
			out.writeInt(start.getZ());
			out.writeInt(blocked.size());
			for (BlockPos b : blocked) {
				out.writeInt(b.getX());
				out.writeInt(b.getY());
				out.writeInt(b.getZ());
			}
			out.writeInt(pillars.size());
			for (int[] pl : pillars)
				for (int v : pl)
					out.writeInt(v);
			out.write(snap.cells);
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Minestructor cleanup: couldn't write {}", file, e);
		}
	}

	private static int diagTicks = 0;
	private static @Nullable Vec3 diagAt;
	private static int diagRemoved = -1;

	/**
	 * (test feedback: "I opened the chat in freecam and it stopped doing anything"): when a screen is open and the
	 * cleanup hasn't moved or removed anything for 10 s, the log says exactly what it's in the middle of, so the cause can
	 * be found ("cleanup idle with ... open").
	 */
	private static void diagnose(Minecraft mc, LocalPlayer player) {
		Vec3 at = player.position();
		if (mc.screen == null || diagAt == null || at.distanceToSqr(diagAt) > 0.04 || removed != diagRemoved) {
			diagAt = at;
			diagRemoved = removed;
			diagTicks = 0;
			return;
		}
		if (++diagTicks != 200)
			return;
		boolean baritoneOn = false;
		try {
			baritoneOn = baritone().getPathingControlManager().mostRecentInControl().isPresent();
		} catch (Throwable ignored) {
		}
		MinestructorMod.LOGGER.info("Minestructor cleanup idle with {} open: step {} of {} ({}), breaking {}, walking {} to {}, placing {}, pillar {}, door {}, baritone {}, planning {}",
				mc.screen.getClass().getSimpleName(), stepIdx + 1, plan == null ? 0 : plan.size(), plan != null && stepIdx < plan.size() ? plan.get(stepIdx) : "-",
				handBreaking, mover.busy(), mover.currentGoal(), placing, mover.towering(), DoorAssist.busy(), baritoneOn, capture != null || future != null);
	}

	/** The top block of the last own pillar came down: one block shorter (gone at 0). */
	private static void pillarBlockGone(BlockPos p) {
		if (ownPillars.isEmpty())
			return;
		int[] pl = ownPillars.get(ownPillars.size() - 1);
		if (p.getX() == pl[0] && p.getZ() == pl[2] && p.getY() == pl[1] + pl[3] - 1) {
			pl[3]--;
			if (pl[3] <= 0)
				ownPillars.remove(ownPillars.size() - 1);
		}
	}

	/** Leftover climbing dirt, minus blocks that failed twice. */
	private static List<BlockPos> remaining() {
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos p : Scaffold.leftovers())
			if (failures.getOrDefault(p, 0) < 3) // Three tries (each from another spot), not two
				out.add(p);
		return out;
	}

	/** True if there's leftover dirt the current plan neither breaks nor gave up on. */
	private static boolean unknownDirt() {
		if (plan == null)
			return false;
		Set<BlockPos> known = new HashSet<>(planSkipped);
		for (int i = stepIdx; i < plan.size(); i++)
			if (plan.get(i).kind() == CleanupPlan.Kind.BREAK)
				known.add(plan.get(i).pos());
		for (BlockPos p : remaining())
			if (!known.contains(p))
				return true;
		return false;
	}

	private static void finish(Level level) {
		List<BlockPos> left = new ArrayList<>(Scaffold.leftovers());
		// Dirt with no open side at all (under a wall, inside the floor) can't be reached without breaking the
		// build, and nobody can see it: said once, separately, instead of as a failure.
		List<BlockPos> buried = new ArrayList<>();
		Set<BlockPos> leftSet = new HashSet<>(left);
		for (BlockPos p : left)
			if (buried(level, p, leftSet))
				buried.add(p);
		left.removeAll(buried);
		if (!buried.isEmpty()) {
			BuildController.say(Component.literal(buried.size() + " climbing dirt block" + (buried.size() == 1 ? " is" : "s are")
					+ " sealed in under the build (no open side), so I left " + (buried.size() == 1 ? "it" : "them") + " where " + (buried.size() == 1 ? "it is" : "they are") + ".")
					.withStyle(ChatFormatting.GRAY));
			MinestructorMod.LOGGER.info("Minestructor cleanup: left {} sealed-in blocks: {}", buried.size(), buried);
		}
		if (!left.isEmpty()) {
			StringBuilder where = new StringBuilder();
			for (int i = 0; i < Math.min(5, left.size()); i++)
				where.append(i == 0 ? "" : ", ").append(BlockPlacer.fmt(left.get(i)));
			BuildController.say(Component.literal("Left " + left.size() + " climbing dirt block" + (left.size() == 1 ? "" : "s") + " I couldn't find a way to (" + where
					+ (left.size() > 5 ? ", ..." : "") + ").").withStyle(ChatFormatting.YELLOW));
			MinestructorMod.LOGGER.info("Minestructor cleanup: finished with {} left: {}", left.size(), left);
		}
		endedStranded = stranded;
		if (stranded && Minecraft.getInstance().player != null) {
			strandedAt = standCell(level, Minecraft.getInstance().player);
			BuildController.say(Component.literal("I'm stuck up at " + BlockPlacer.fmt(strandedAt)
					+ ": I can't get down from here, not even by building a way down with dirt, without breaking part of the build, so I'm staying put. Please help me down, then press Resume to finish the cleanup.")
					.withStyle(ChatFormatting.RED));
		}
		Scaffold.forgetGone();
		cancel();
	}

	// ------------------------------------------------------------------ sub-steps

	/** Sends the shared mover along {@code path} for the current step. */
	private static void moveTo(Level level, LocalPlayer player, List<BlockPos> path, boolean exact, Move why) {
		moving = why;
		walkGoal = path.isEmpty() ? null : path.get(path.size() - 1);
		mover.follow(level, player, path, exact);
	}

	/**
	 * The mover's result for the current step. Arrived: a walk step is done, a pillar is the bot's own pillar
	 * now, and a walk to a step's spot carries on with the step. Not arrived: that spot is blocked for the
	 * next plans (and a pillar's base), the block counts a failure, and it plans again from where it is.
	 */
	private static void moverTick(Minecraft mc, LocalPlayer player, Level level) {
		CarefulMover.Result r = mover.tick(mc, player, level);
		if (r == CarefulMover.Result.RUNNING)
			return;
		CleanupPlan.Step cur = plan != null && stepIdx < plan.size() ? plan.get(stepIdx) : null;
		if (r == CarefulMover.Result.ARRIVED) {
			if (moving == Move.STEP_WALK)
				advance();
			else if (moving == Move.TOWER && cur != null && cur.kind() == CleanupPlan.Kind.PILLAR) {
				ownPillars.add(new int[] { cur.stand().getX(), cur.stand().getY(), cur.stand().getZ(), cur.height() });
				advance();
			}
			return;
		}
		if (r != CarefulMover.Result.FAILED)
			return;
		BlockPos at = mover.failedAt();
		if (at != null)
			blockedStands.add(at);
		if (cur != null && cur.kind() == CleanupPlan.Kind.PILLAR)
			blockedStands.add(cur.stand()); // the pillar's base too
		if (cur != null && cur.kind() == CleanupPlan.Kind.BREAK)
			failures.merge(cur.pos(), 1, Integer::sum);
		replan(moving == Move.TOWER ? "the pillar didn't go up" : "couldn't get somewhere");
	}

	/**
	 * (user, 22:21: "while it's removing the stuff it says removing climbing dirt"): the status names what's being
	 * taken down: wrong blocks or blocks where nothing belongs (Scaffold.breakAlso), climbing dirt, or both.
	 */
	private static String what() {
		boolean dirt = false, other = false;
		Level level = Minecraft.getInstance().level;
		for (BlockPos p : remaining()) {
			boolean also = Scaffold.isAlsoBreak(p) && (level == null || !Scaffold.isScaffoldItem(level.getBlockState(p).getBlock().asItem()));
			if (also)
				other = true;
			else
				dirt = true;
			if (dirt && other)
				break;
		}
		return other && dirt ? "Removing wrong blocks and climbing dirt" : other ? "Removing wrong blocks" : "Removing climbing dirt";
	}

	/** Turning onto the face, one right-click with dirt, then a check that the block is there. */
	private static void placeTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		BlockPos p = placeTarget;
		if (p == null || placeHit == null) {
			placing = false;
			return;
		}
		if (!handAimed) {
			if (!look.step(player))
				return;
			look.hold(player);
			handAimed = true;
			mc.options.keyShift.setDown(true); // Crouched at the edge (a crouched click still places the dirt)
			if (!ClickGuard.place(level, player, placeHit, p, null, "cleanup")) { // Dirt in the hand, into its own spot
				placing = false;
				fail(p, "the click wouldn't put dirt in its spot");
				return;
			}
			net.minecraft.world.InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, placeHit);
			if (r.consumesAction())
				player.swing(InteractionHand.MAIN_HAND);
			timer = 0;
			return;
		}
		look.hold(player);
		if (timer < 6)
			return;
		placing = false;
		if (!level.getBlockState(p).canBeReplaced())
			advance();
		else
			fail(p, "the dirt didn't go down");
	}

	/** The face of a block next to {@code p} the bot can see and reach, to place a block at {@code p} against. */
	static @Nullable BlockHitResult placeHitFor(Level level, LocalPlayer player, BlockPos p) { // Package, BuildRunner uses it too
		Vec3 eye = player.getEyePosition();
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
			BlockPos nb = p.relative(d);
			if (level.getBlockState(nb).getCollisionShape(level, nb).isEmpty())
				continue;
			Vec3 face = Vec3.atCenterOf(p).add(d.getStepX() * 0.5, d.getStepY() * 0.5, d.getStepZ() * 0.5);
			if (eye.distanceTo(face) > 4.5)
				continue;
			Vec3 to = face.add(face.subtract(eye).normalize().scale(0.2));
			BlockHitResult r = level.clip(new net.minecraft.world.level.ClipContext(eye, to, net.minecraft.world.level.ClipContext.Block.OUTLINE,
					net.minecraft.world.level.ClipContext.Fluid.NONE, player));
			if (r.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && r.getBlockPos().equals(nb) && r.getDirection() == d.getOpposite())
				return r;
		}
		return null;
	}

	private static void handBreakTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		BlockPos p = breakTarget;
		if (p == null || breakHit == null) {
			handBreaking = false;
			return;
		}
		boolean gone = !isDirt(level, p);
		// Gone on our screen isn't gone in the world until the server agrees: a break it refuses is put back
		// a moment later. It waits 6 ticks (no clicking) and looks again; only then does it count. The last two blocks
		// of a cleanup had been counted, the list emptied, and both were still standing.
		if (gone) {
			if (++breakConfirm < 6)
				return;
			breakConfirm = 0;
			handBreaking = false;
			removed++;
			pillarBlockGone(p);
			advance();
			return;
		}
		if (breakConfirm > 0) {
			breakConfirm = 0;
			timer = Math.min(timer, 60); // it came back: break it again (and a block that keeps coming back fails)
			MinestructorMod.LOGGER.info("Minestructor cleanup: {} came back after breaking (the server put it back)", BlockPlacer.fmt(p));
		}
		if (timer > 100) {
			handBreaking = false;
			fail(p, "it wouldn't break");
			return;
		}
		if (!handAimed) {
			if (!look.step(player))
				return;
			handAimed = true;
		}
		look.hold(player);
		mc.options.keyShift.setDown(true); // Crouched while breaking (no sliding off)
		mc.gameMode.continueDestroyBlock(p, breakHit.getDirection());
		player.swing(InteractionHand.MAIN_HAND);
	}

	// ------------------------------------------------------------------ helpers

	/**
	 * The face to click on block {@code d} from where the bot really is, aimed like the planner aims (the
	 * centre, and the middle of each face turned towards the eye, 0.45 out), so what the plan says is in sight
	 * is found in sight here too (the placer's own check aims only 0.25 out and missed blocks seen past an edge:
	 * log "can't see it from ..." over and over). Then the placer's check as a fallback. Null if hidden.
	 */
	static @Nullable BlockHitResult liveHit(Level level, LocalPlayer player, BlockPos d) {
		Vec3 eye = player.getEyePosition();
		Vec3 c = Vec3.atCenterOf(d);
		List<Vec3> aims = new ArrayList<>(List.of(c, c.add(Math.signum(eye.x - c.x) * 0.45, 0, 0), c.add(0, Math.signum(eye.y - c.y) * 0.45, 0),
				c.add(0, 0, Math.signum(eye.z - c.z) * 0.45)));
		// (test feedback: "it could have just looked up and seen the dirt to break it"): then a 3x3 grid of points on
		// every face turned towards the eye, so a block partly hidden (behind a ladder, past an edge) is still found where
		// it shows, like a player aiming at the visible part.
		double[] g = { -0.35, 0, 0.35 };
		double sx = Math.signum(eye.x - c.x), sy = Math.signum(eye.y - c.y), sz = Math.signum(eye.z - c.z);
		for (double u : g)
			for (double v : g) {
				if (sx != 0)
					aims.add(c.add(sx * 0.49, u, v));
				if (sy != 0)
					aims.add(c.add(u, sy * 0.49, v));
				if (sz != 0)
					aims.add(c.add(u, v, sz * 0.49));
			}
		for (Vec3 aim : aims) {
			if (eye.distanceTo(aim) > 4.5)
				continue;
			Vec3 to = eye.add(aim.subtract(eye).normalize().scale(5.0));
			BlockHitResult r = level.clip(new net.minecraft.world.level.ClipContext(eye, to, net.minecraft.world.level.ClipContext.Block.OUTLINE,
					net.minecraft.world.level.ClipContext.Fluid.NONE, player));
			if (r.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && r.getBlockPos().equals(d) && eye.distanceTo(r.getLocation()) <= 4.5)
				return r;
		}
		return BlockPlacer.visibleHit(level, player, d);
	}

	/** True if every side of {@code p} is covered by a block with a hitbox that isn't climbing dirt itself. */
	private static boolean buried(Level level, BlockPos p, Set<BlockPos> dirt) {
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
			BlockPos q = p.relative(d);
			if (dirt.contains(q) || level.getBlockState(q).getCollisionShape(level, q).isEmpty())
				return false;
		}
		return true;
	}

	/** Climbing dirt, or grass that grew on it. Nothing else is ever broken by the cleanup. */
	private static boolean isDirt(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return !s.isAir() && (Scaffold.isScaffoldItem(s.getBlock().asItem()) || s.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK)
				|| Scaffold.isAlsoBreak(p) && !s.canBeReplaced()); // A wrong block in the build
	}

	/** The block the feet are in (one up when standing on the low step of a stair or a slab). */
	static BlockPos standCell(Level level, LocalPlayer player) {
		BlockPos f = BlockPos.containing(player.getX(), player.getY() + 0.1, player.getZ());
		// A ladder has a collision shape too, but a bot in a ladder's block is in it, not on top of it (it was
		// reported a block higher on the top rung, so "couldn't get to" the rung it was on).
		if (!level.getBlockState(f).getCollisionShape(level, f).isEmpty() && !CarefulMover.isLadder(level, f)
				&& level.getBlockState(f.above()).getCollisionShape(level, f.above()).isEmpty())
			return f.above();
		return f;
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
