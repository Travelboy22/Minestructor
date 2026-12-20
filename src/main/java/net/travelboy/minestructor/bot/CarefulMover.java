package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The careful way to get somewhere, shared by the cleanup ({@link CleanupRunner}) and the build's own placing
 * ({@link BlockPlacer}): Stage 1 of "use the cleanup code to upgrade the builder" (feature request: "the
 * movement was great, the shift to stop falling was great, it just seemed more intelligent").
 *
 * <h2>What it does</h2>
 * <ul>
 *   <li><b>Along a planned way</b> ({@link #follow}): a list of spots (from the cleanup's plan, or worked out here) is
 * walked as waypoints: one at every change of height and every 5 spots, so Baritone can't take a way
 *       of its own (it once dropped off a roof edge the plan never went near). Between waypoints Baritone walks, with
 *       sprinting off ({@link BaritoneProfile#carefulWalk}); doors on the way are {@link DoorAssist}'s job.</li>
 *   <li><b>Route planning</b> ({@link #walkTo}): for a goal with no plan behind it (the placer's standing spot), the
 *       area round the bot and the goal is copied a slice per tick ({@link CleanupPlan.Capture}) and the cleanup
 *       planner's map works out the way ({@link CleanupSolver#bfs}, the same moves: steps up, drops of at most 3,
 *       ladders, half blocks). If it finds no way (the goal on a glass pane, too far, not loaded), Baritone is sent
 *       straight there as before.</li>
 * <li><b>Ladders by hand</b> ({@link #ladderTick}): any move onto, up, down or off a ladder.</li>
 * <li><b>A step by hand when Baritone won't</b> ({@link #tryHandStep}): Baritone gave a waypoint up without
 *       moving at all, so the next spot of the planned way is stepped to like a player (the ladder move does it), then
 *       Baritone carries on from there.</li>
 * <li><b>Pillars by hand</b> ({@link #tower}): centre on the block crouched, look straight down, hold
 *       jump, put dirt under the feet each jump.</li>
 * <li><b>Settling</b>: at the end it crouches until it has stopped sliding, so momentum (stairs, slabs)
 *       can't carry it over an edge; it stays crouched (the owner lets go when it wants).</li>
 * </ul>
 * One instance per owner; {@link #tick} returns {@link Result#RUNNING} until it has {@link Result#ARRIVED} or
 * {@link Result#FAILED} (then {@link #failedAt()} is the spot it couldn't get to and {@link #failReason()} says why).
 */
final class CarefulMover {
	enum Result {
		IDLE, RUNNING, ARRIVED, FAILED
	}

	private enum Mode {
		NONE, CAPTURE, WALK, LADDER, TOWER, SETTLE
	}

	/** How far round the bot and the goal the route map reaches, and the biggest map worth copying. */
	private static final int ROUTE_SIDE = 8, ROUTE_DOWN = 6, ROUTE_UP = 6, ROUTE_MAX_CELLS = 250_000, ROUTE_MAX_DIST = 64;

	private final String who;
	private final SmoothLook look = new SmoothLook();
	private Mode mode = Mode.NONE;
	private Result last = Result.IDLE;
	/** A finished result the owner hasn't collected with {@link #tick} yet (so it is still "busy" until then). */
	private boolean pending = false;

	private final ArrayDeque<BlockPos> waypoints = new ArrayDeque<>();
	private final Set<BlockPos> byHand = new HashSet<>();
	/** The planned way being walked (empty when Baritone was sent straight there), and hand steps taken on it. */
	private final List<BlockPos> routePath = new ArrayList<>();
	private int handSteps = 0;
	/** Where the bot was when the current Baritone walk started (to tell "didn't move at all"). */
	private @Nullable Vec3 walkStartPos;
	private @Nullable BlockPos goal, finalGoal, failedAt;
	private String failReason = "";
	private boolean exactLast = false;
	private int timer = 0;

	// Baritone walk stall watch.
	private @Nullable Vec3 stallAt;
	private int stallTicks = 0;

	// Route planning.
	private CleanupPlan.@Nullable Capture capture;
	private @Nullable BlockPos routeStart;

	// Ladder.
	private int ladderTicks, ladderLimit, ladderStill;
	private double ladderBest;

	// Tower.
	private @Nullable BlockPos towerBase;
	private int towerHeight, towerTicks;
	private boolean towerLooking, towerCentering;

	// Settle.
	private int settleTicks = 0;

	CarefulMover(String who) {
		this.who = who;
	}

	/** True while it is moving the player. */
	boolean busy() {
		return mode != Mode.NONE || pending;
	}

	@Nullable
	BlockPos failedAt() {
		return failedAt;
	}

	String failReason() {
		return failReason;
	}

	/** True while it is building a pillar (for status lines). */
	boolean towering() {
		return mode == Mode.TOWER;
	}

	/** The waypoint being walked to right now (for diagnostics). */
	@Nullable
	BlockPos currentGoal() {
		return goal;
	}

	// ------------------------------------------------------------------ starting

	/**
	 * Walks along {@code path} (spots in order, the goal last; the bot's own spot may be in it). With {@code exact} the
	 * last spot must be reached exactly (the foot of a pillar), otherwise a block short on the same level is fine.
	 */
	void follow(Level level, LocalPlayer player, List<BlockPos> path, boolean exact) {
		cancelMotion();
		waypoints.clear();
		byHand.clear();
		failedAt = null;
		failReason = "";
		exactLast = exact;
		routePath.clear();
		routePath.addAll(path);
		handSteps = 0;
		BlockPos here = CleanupRunner.standCell(level, player);
		finalGoal = path.isEmpty() ? here : path.get(path.size() - 1);
		int from = Math.max(0, path.indexOf(here) + 1);
		for (int i = from; i < path.size(); i++) {
			BlockPos c = path.get(i);
			BlockPos prev = i == from ? here : path.get(i - 1);
			boolean lastOne = i == path.size() - 1;
			// A move onto, along or off a ladder is done by hand, from exactly the spot before it; a straight
			// run up or down one ladder is one move.
			if (ladderMove(level, prev, c)) {
				if (!prev.equals(here) && !prev.equals(waypoints.peekLast()))
					waypoints.add(prev); // Baritone takes it to where the ladder move starts
				BlockPos lastWp = waypoints.peekLast();
				if (lastWp != null && byHand.contains(lastWp) && c.getX() == prev.getX() && c.getZ() == prev.getZ() && lastWp.equals(prev)) {
					waypoints.pollLast(); // same ladder, same way: one move to the far end
					byHand.remove(lastWp);
				}
				waypoints.add(c);
				byHand.add(c);
				continue;
			}
			// A waypoint at every change of height and every 5 spots.
			boolean change = (i + 1 < path.size() && path.get(i + 1).getY() != c.getY()) || (i > 0 && path.get(i - 1).getY() != c.getY());
			if (lastOne || change || (i - from) % 5 == 4)
				waypoints.add(c);
		}
		if (waypoints.isEmpty() && !here.equals(finalGoal))
			waypoints.add(finalGoal);
		last = Result.RUNNING;
		nextWaypoint(player);
	}

	/**
	 * Works out a way to {@code target} first (see the class comment), then walks it; Baritone straight there if there
	 * is no planned way.
	 */
	void walkTo(Level level, LocalPlayer player, BlockPos target, boolean exact) {
		cancelMotion();
		failedAt = null;
		failReason = "";
		exactLast = exact;
		finalGoal = target;
		last = Result.RUNNING;
		BlockPos here = CleanupRunner.standCell(level, player);
		if (here.equals(target)) {
			startSettle();
			return;
		}
		if (Math.abs(here.getX() - target.getX()) + Math.abs(here.getZ() - target.getZ()) > ROUTE_MAX_DIST) {
			direct(target);
			return;
		}
		CleanupPlan.Capture c = CleanupPlan.Capture.area(here, target, ROUTE_SIDE, ROUTE_DOWN, ROUTE_UP);
		if (c.snap.cells.length > ROUTE_MAX_CELLS) {
			direct(target);
			return;
		}
		capture = c;
		routeStart = here;
		mode = Mode.CAPTURE;
	}

	/** Builds a {@code height}-block dirt pillar at {@code base} (the bot is on that block or next to it) and stands on top. */
	void tower(LocalPlayer player, BlockPos base, int height) {
		cancelMotion();
		failedAt = null;
		failReason = "";
		last = Result.RUNNING;
		Item dirtItem = null;
		for (Item it : Scaffold.items())
			if (net.travelboy.minestructor.compat.Inv.has(player.getInventory(), st -> st.is(it)))
				dirtItem = it;
		if (dirtItem == null || !BlockPlacer.selectItem(player, dirtItem)) {
			fail(base, "no dirt left to build a pillar with");
			return;
		}
		// (log watch: three build rounds in a row each spent 25 s jumping at -44 -55 6 and -45 -55 6 before "the
		// pillar didn't go up"; both stood on a spruce slab floor): a jump from a block lower than full height doesn't lift
		// the feet out of their own block, so the first dirt can never go in. Say so at once.
		net.minecraft.world.level.Level lv = player.level();
		net.minecraft.world.phys.shapes.VoxelShape floor = lv.getBlockState(base.below()).getCollisionShape(lv, base.below());
		// (review finding: farmland, paths, soul sand and chests are a little lower than a full block and do work: the cut-off
		// is the planner's own half-block line, 0.75.)
		if (!floor.isEmpty() && floor.max(net.minecraft.core.Direction.Axis.Y) <= 0.75) {
			fail(base, "can't build a pillar from a half block (" + lv.getBlockState(base.below()).getBlock().getName().getString() + ")");
			return;
		}
		towerBase = base;
		towerHeight = height;
		towerTicks = 0;
		towerLooking = true;
		towerCentering = true;
		look.begin(player, player.getYRot(), 90f);
		mode = Mode.TOWER;
	}

	/** Stops at once (lets go of the movement keys; crouch stays as it is). */
	void cancel() {
		cancelMotion();
		waypoints.clear();
		byHand.clear();
		last = Result.IDLE;
		pending = false;
	}

	private void cancelMotion() {
		if (mode == Mode.WALK)
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		if (mode == Mode.LADDER || mode == Mode.TOWER)
			releaseMoveKeys();
		BaritoneProfile.carefulWalk(false);
		capture = null;
		mode = Mode.NONE;
		pending = false;
	}

	// ------------------------------------------------------------------ ticking

	Result tick(Minecraft mc, LocalPlayer player, Level level) {
		switch (mode) {
			case NONE -> {
				pending = false;
				return last;
			}
			case CAPTURE -> captureTick(level, player);
			case WALK -> walkTick(player, level);
			case LADDER -> ladderTick(mc, player, level);
			case TOWER -> towerTick(mc, player, level);
			case SETTLE -> settleTick(mc, player);
		}
		if (mode != Mode.NONE)
			return Result.RUNNING;
		pending = false;
		return last;
	}

	private void captureTick(Level level, LocalPlayer player) {
		CleanupPlan.Capture c = capture;
		BlockPos target = finalGoal;
		if (c == null || target == null) {
			mode = Mode.NONE;
			return;
		}
		if (!c.step(level, 8000))
			return;
		capture = null;
		mode = Mode.NONE;
		List<BlockPos> path = route(c.snap, routeStart != null ? routeStart : CleanupRunner.standCell(level, player), target);
		if (path == null) {
			direct(target); // no way on the map (a pane, a spot it can't model): Baritone finds one
			return;
		}
		follow(level, player, path, exactLast);
	}

	/** The biggest map {@link #reachable} copies in one go (on the client thread). */
	private static final int REACH_MAX_CELLS = 120_000;

	/**
	 * (feature request: "make the code for deciding where to stand be perfect in its selection"): which standing
	 * spots around {@code target} the route map ({@link #walkTo}'s, the same moves) can reach from where the bot stands,
	 * so the placer tries the spots it can actually walk to first. The area is copied in one go (a few thousand blocks
	 * for a nearby target). Spots outside the copied area count as reachable (unknown). Null when it can't tell (the
	 * bot isn't on something it can stand on, or the area is too big).
	 */
	static java.util.function.@Nullable Predicate<BlockPos> reachable(Level level, LocalPlayer player, BlockPos target) {
		BlockPos here = CleanupRunner.standCell(level, player);
		if (Math.abs(here.getX() - target.getX()) + Math.abs(here.getZ() - target.getZ()) > ROUTE_MAX_DIST)
			return null;
		CleanupPlan.Capture c = CleanupPlan.Capture.area(here, target, ROUTE_SIDE, ROUTE_DOWN, ROUTE_UP);
		if (c.snap.cells.length > REACH_MAX_CELLS)
			return null;
		while (!c.step(level, REACH_MAX_CELLS)) {
		}
		CleanupPlan.Snapshot snap = c.snap;
		int fx = here.getX() - snap.x0, fy = here.getY() - snap.y0, fz = here.getZ() - snap.z0;
		if (fx < 0 || fy < 0 || fz < 0 || fx >= snap.sx || fy >= snap.sy || fz >= snap.sz)
			return null;
		CleanupSolver s = new CleanupSolver(snap.sx, snap.sy, snap.sz, snap.cells, (fy * snap.sz + fz) * snap.sx + fx, new int[0]);
		s.setStairs(snap.stairs);
		s.setNoFill(snap.noFill);
		if (!s.standable(fx, fy, fz))
			return null;
		s.bfs(s.idx(fx, fy, fz));
		return p -> {
			int x = p.getX() - snap.x0, y = p.getY() - snap.y0, z = p.getZ() - snap.z0;
			if (x < 0 || y < 0 || z < 0 || x >= snap.sx || y >= snap.sy || z >= snap.sz)
				return true;
			return s.mainStands.get(s.idx(x, y, z));
		};
	}

	/** The way from {@code from} to {@code to} on the cleanup planner's map of {@code snap}, or null. */
	private static @Nullable List<BlockPos> route(CleanupPlan.Snapshot snap, BlockPos from, BlockPos to) {
		int fx = from.getX() - snap.x0, fy = from.getY() - snap.y0, fz = from.getZ() - snap.z0;
		int tx = to.getX() - snap.x0, ty = to.getY() - snap.y0, tz = to.getZ() - snap.z0;
		if (fx < 0 || fy < 0 || fz < 0 || fx >= snap.sx || fy >= snap.sy || fz >= snap.sz || tx < 0 || ty < 0 || tz < 0 || tx >= snap.sx || ty >= snap.sy || tz >= snap.sz)
			return null;
		CleanupSolver s = new CleanupSolver(snap.sx, snap.sy, snap.sz, snap.cells, (fy * snap.sz + fz) * snap.sx + fx, new int[0]);
		s.setStairs(snap.stairs);
		s.setNoFill(snap.noFill);
		int start = s.idx(fx, fy, fz), goal = s.idx(tx, ty, tz);
		if (!s.standable(fx, fy, fz) || !s.standable(tx, ty, tz))
			return null;
		s.bfs(start);
		if (!s.mainStands.get(goal))
			return null;
		List<BlockPos> out = new ArrayList<>();
		for (int i : s.pathTo(goal))
			out.add(new BlockPos(snap.x0 + s.x(i), snap.y0 + s.y(i), snap.z0 + s.z(i)));
		return out;
	}

	private void direct(BlockPos target) {
		waypoints.clear();
		byHand.clear();
		routePath.clear(); // No planned way to step along by hand
		handSteps = 0;
		waypoints.add(target);
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null)
			nextWaypoint(player);
	}

	private void nextWaypoint(LocalPlayer player) {
		BlockPos w = waypoints.poll();
		if (w == null) {
			startSettle();
			return;
		}
		if (byHand.contains(w))
			startLadder(player, w);
		else
			startWalk(w);
	}

	private void startWalk(BlockPos g) {
		Minecraft.getInstance().options.keyShift.setDown(false); // Baritone walks upright
		goal = g;
		timer = 0;
		stallAt = null;
		stallTicks = 0;
		LocalPlayer p = Minecraft.getInstance().player;
		walkStartPos = p != null ? p.position() : null;
		mode = Mode.WALK;
		BaritoneProfile.carefulWalk(true);
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(g));
	}

	private void walkTick(LocalPlayer player, Level level) {
		if (DoorAssist.busy())
			return; // Getting through a door, gate or trapdoor on the way
		timer++;
		boolean going = baritone().getCustomGoalProcess().isActive();
		if (going && timer < 600) {
			// Not moving for 10 s (not counting doors): give this waypoint up.
			Vec3 pos = player.position();
			if (stallAt == null || pos.distanceToSqr(stallAt) > 0.09) {
				stallAt = pos;
				stallTicks = 0;
				return;
			}
			if (++stallTicks < 200)
				return;
		}
		baritone().getPathingBehavior().cancelEverything();
		BaritoneProfile.carefulWalk(false);
		mode = Mode.NONE;
		BlockPos here = CleanupRunner.standCell(level, player);
		boolean lastOne = waypoints.isEmpty();
		int tol = lastOne && exactLast ? 0 : 1;
		boolean arrived = goal != null && here.getY() == goal.getY() && Math.abs(here.getX() - goal.getX()) + Math.abs(here.getZ() - goal.getZ()) <= tol;
		if (!arrived) {
			if (tryHandStep(player, level, here))
				return;
			fail(goal, "couldn't get there (at " + BlockPlacer.fmt(here) + ")");
			return;
		}
		nextWaypoint(player);
	}

	/** At most this many hand steps per walk (then it's a real "couldn't get there"). */
	private static final int MAX_HAND_STEPS = 8;

	/**
	 * (test feedback: "it was just stuck on a cobblestone stair, then an oak log... it wasn't even moving"): the
	 * route map said the next spot was a plain step (one block over, at most one up or three down), but Baritone gave
	 * the waypoint up straight away, every time, from the same spot (the log showed the same failed first waypoint
	 * every 2 s for minutes, for every block it tried). Baritone sees something there the map doesn't, so arguing with
	 * it doesn't help: if the bot hasn't moved at all, it steps to the next spot of the planned way by hand (the ladder
	 * move: steer there, jump to go up, creep to the edge crouched and drop to go down), then gives Baritone the
	 * waypoint again from there.
	 *
	 * @return true if a hand step was started (the waypoint goes back on the list)
	 */
	private boolean tryHandStep(LocalPlayer player, Level level, BlockPos here) {
		if (routePath.isEmpty() || handSteps >= MAX_HAND_STEPS || goal == null)
			return false;
		Vec3 start = walkStartPos;
		if (start != null && player.position().distanceToSqr(start) > 0.25)
			return false; // it did move: a real failure, not a refusal
		int at = routePath.indexOf(here);
		if (at < 0 || at + 1 >= routePath.size())
			return false;
		BlockPos next = routePath.get(at + 1);
		int dx = Math.abs(next.getX() - here.getX()), dz = Math.abs(next.getZ() - here.getZ()), dy = next.getY() - here.getY();
		if (dx + dz != 1 || dy > 1 || dy < -3)
			return false;
		handSteps++;
		MinestructorMod.LOGGER.info("Minestructor {}: Baritone won't go to {} from {}; stepping to {} by hand", who, BlockPlacer.fmt(goal), BlockPlacer.fmt(here),
				BlockPlacer.fmt(next));
		if (!next.equals(goal))
			waypoints.addFirst(goal); // then on to where it was going
		startLadder(player, next);
		return true;
	}

	// ------------------------------------------------------------------ ladders

	static boolean isLadder(Level level, BlockPos p) {
		return level.getBlockState(p).getBlock() instanceof net.minecraft.world.level.block.LadderBlock;
	}

	/** A move from {@code a} to {@code b} (neighbours, or straight up/down) that starts or ends on a ladder. */
	static boolean ladderMove(Level level, BlockPos a, BlockPos b) {
		if (a.equals(b) || Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) > 1)
			return false;
		return isLadder(level, a) || isLadder(level, b);
	}

	private void startLadder(LocalPlayer player, BlockPos g) {
		baritone().getPathingBehavior().cancelEverything();
		mode = Mode.LADDER;
		goal = g;
		ladderTicks = 0;
		ladderStill = 0;
		ladderBest = Double.MAX_VALUE;
		int dy = Math.abs(g.getY() - (int) Math.floor(player.getY() + 0.1));
		ladderLimit = 100 + 25 * dy;
		double dx = g.getX() + 0.5 - player.getX(), dz = g.getZ() + 0.5 - player.getZ();
		if (Math.hypot(dx, dz) > 0.3) // a smooth turn toward where it's going (none for straight up or down)
			look.begin(player, (float) Math.toDegrees(Math.atan2(-dx, dz)), 0f);
		else
			look.begin(player, player.getYRot(), player.getXRot());
	}

	/**
	 * (test feedback: "it stops when it gets near the top and just slides back down"): a move onto, up, down or
	 * off a ladder, done like a player. Climbing: jump and crouch held (crouching on a ladder means no sliding back);
	 * off at the top: pushing toward the floor it's going to the whole way up, as a player holds W against the wall;
	 * down: let go and crouch at the wanted rung (or land); from a floor into a ladder: creep crouched to the edge over
	 * it, then drop in. Ends crouched (held on the rung). 3 s without getting closer, or too long: failed.
	 */
	private void ladderTick(Minecraft mc, LocalPlayer player, Level level) {
		BlockPos g = goal;
		if (g == null) {
			mode = Mode.NONE;
			return;
		}
		ladderTicks++;
		look.step(player);
		double gx = g.getX() + 0.5, gz = g.getZ() + 0.5;
		double feet = player.getY();
		int cellY = (int) Math.floor(feet + 0.1);
		double flat = Math.hypot(gx - player.getX(), gz - player.getZ());
		BlockPos feetCell = BlockPos.containing(player.getX(), feet + 0.1, player.getZ());
		boolean onLadder = player.onClimbable() || isLadder(level, feetCell);
		boolean goalRung = isLadder(level, g);

		boolean inCell = feetCell.equals(g) || (!goalRung && CleanupRunner.standCell(level, player).equals(g)); // Onto a stair's low step too
		if (inCell && flat < 0.35 && (player.onGround() || (goalRung && onLadder)) && Math.abs(feet - g.getY()) < 0.6) {
			releaseMoveKeys();
			mc.options.keyShift.setDown(true); // held on the rung / can't step off
			mode = Mode.NONE;
			nextWaypoint(player);
			return;
		}

		double d = Math.hypot(flat, feet - g.getY());
		if (d < ladderBest - 0.05) {
			ladderBest = d;
			ladderStill = 0;
		} else
			ladderStill++;
		if (ladderStill > 60 || ladderTicks > ladderLimit) {
			releaseMoveKeys();
			mc.options.keyShift.setDown(true); // keep holding on
			fail(g, "couldn't get there " + (goalRung || onLadder ? "on the ladder" : "by hand") + " (at " + BlockPlacer.fmt(CleanupRunner.standCell(level, player)) + ")");
			return;
		}

		if (flat >= 0.3) {
			steer(mc, player, gx, gz, 0.04);
			if (onLadder) {
				mc.options.keyJump.setDown(g.getY() > cellY || (g.getY() == cellY && feet < g.getY() - 0.02)); // climb while pushing on
				mc.options.keyShift.setDown(g.getY() <= cellY && feet <= g.getY() + 0.02); // level: don't slide meanwhile
				if (g.getY() < cellY)
					mc.options.keyShift.setDown(false);
			} else {
				mc.options.keyJump.setDown(g.getY() > cellY && player.onGround()); // up a block / onto a higher rung
				boolean creep = g.getY() <= cellY && player.onGround(); // stop at the edge over the ladder
				if (creep && flat < 0.5 && ladderStill > 10)
					creep = false; // then let go and drop in
				mc.options.keyShift.setDown(creep);
			}
			return;
		}

		if (flat > 0.15)
			steer(mc, player, gx, gz, 0.04);
		else if (feet > g.getY() + 0.2 && player.onGround())
			steer(mc, player, gx, gz, 0.0); // on the ladder's top edge: nudge off it to drop in
		else {
			mc.options.keyUp.setDown(false);
			mc.options.keyDown.setDown(false);
			mc.options.keyLeft.setDown(false);
			mc.options.keyRight.setDown(false);
		}
		if (feet < g.getY() - 0.02) {
			mc.options.keyJump.setDown(true); // climb
			mc.options.keyShift.setDown(true); // and don't slip back between pushes
		} else if (feet > g.getY() + 0.2) {
			mc.options.keyJump.setDown(false); // let go: slide down
			mc.options.keyShift.setDown(false);
		} else {
			mc.options.keyJump.setDown(false);
			mc.options.keyShift.setDown(true); // at the rung: hold on
		}
	}

	// ------------------------------------------------------------------ pillars

	private void towerTick(Minecraft mc, LocalPlayer player, Level level) {
		BlockPos base = towerBase;
		if (base == null) {
			mode = Mode.NONE;
			return;
		}
		towerTicks++;
		int topY = base.getY() + towerHeight;
		// ("it didn't get to the centre, tried jumping and hit its head"): crouched, to the middle first.
		if (towerCentering) {
			double dx = base.getX() + 0.5 - player.getX(), dz = base.getZ() + 0.5 - player.getZ();
			if (Math.hypot(dx, dz) < 0.12 || towerTicks > 60) {
				mc.options.keyUp.setDown(false);
				mc.options.keyDown.setDown(false);
				mc.options.keyLeft.setDown(false);
				mc.options.keyRight.setDown(false);
				towerCentering = false;
				return;
			}
			mc.options.keyShift.setDown(true);
			mc.options.keyJump.setDown(false);
			steer(mc, player, base.getX() + 0.5, base.getZ() + 0.5, 0.04);
			return;
		}
		if (towerLooking) {
			if (!look.step(player))
				return;
			towerLooking = false;
		}
		look.hold(player);
		BlockPos here = CleanupRunner.standCell(level, player);
		if (player.onGround() && here.getY() >= topY) {
			mc.options.keyJump.setDown(false);
			mode = Mode.NONE;
			startSettle();
			return;
		}
		if (towerTicks > 100 + towerHeight * 30 || here.getX() != base.getX() || here.getZ() != base.getZ()) {
			mc.options.keyJump.setDown(false);
			fail(base, "the pillar didn't go up (at " + BlockPlacer.fmt(here) + ")");
			return;
		}
		mc.options.keyShift.setDown(true); // Crouched on the pillar (can't step off it)
		mc.options.keyJump.setDown(true);
		BlockPos cell = BlockPos.containing(player.getX(), Math.floor(player.getY() + 0.001) - 1, player.getZ());
		if (!player.onGround() && cell.getY() >= base.getY() && cell.getY() < topY && level.getBlockState(cell).canBeReplaced()
				&& player.getY() >= cell.getY() + 1.0 && !level.getBlockState(cell.below()).getCollisionShape(level, cell.below()).isEmpty() && mc.gameMode != null) {
			BlockHitResult hit = new BlockHitResult(new Vec3(cell.getX() + 0.5, cell.getY(), cell.getZ() + 0.5), net.minecraft.core.Direction.UP, cell.below(), false);
			if (ClickGuard.place(level, player, hit, cell, null, "pillar")) { // Dirt in the hand, under the feet
				net.minecraft.world.InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				if (r.consumesAction())
					player.swing(InteractionHand.MAIN_HAND);
			}
		}
	}

	// ------------------------------------------------------------------ settling

	private void startSettle() {
		settleTicks = 0;
		mode = Mode.SETTLE;
	}

	private void settleTick(Minecraft mc, LocalPlayer player) {
		releaseMoveKeys();
		mc.options.keyShift.setDown(true);
		settleTicks++;
		boolean sliding = player.getDeltaMovement().horizontalDistanceSqr() > 1.0E-5;
		if ((settleTicks >= 4 && !sliding) || settleTicks > 40) {
			mode = Mode.NONE;
			last = Result.ARRIVED;
			pending = true;
		}
	}

	// ------------------------------------------------------------------ helpers

	private void fail(@Nullable BlockPos at, String why) {
		mode = Mode.NONE;
		BaritoneProfile.carefulWalk(false);
		waypoints.clear();
		byHand.clear();
		failedAt = at;
		failReason = why;
		last = Result.FAILED;
		pending = true;
		MinestructorMod.LOGGER.info("Minestructor {}: {} {}", who, at == null ? "?" : BlockPlacer.fmt(at), why);
	}

	private static void releaseMoveKeys() {
		Minecraft mc = Minecraft.getInstance();
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
		mc.options.keyJump.setDown(false);
	}

	/** Holds the movement keys that take the player toward (tx, tz) from where it faces (dead zone {@code thr}). */
	static void steer(Minecraft mc, LocalPlayer player, double tx, double tz, double thr) {
		double dx = tx - player.getX(), dz = tz - player.getZ();
		double yaw = Math.toRadians(player.getYRot());
		double fwd = -dx * Math.sin(yaw) + dz * Math.cos(yaw);
		double left = dx * Math.cos(yaw) + dz * Math.sin(yaw);
		mc.options.keyUp.setDown(fwd > thr);
		mc.options.keyDown.setDown(fwd < -thr);
		mc.options.keyLeft.setDown(left > thr);
		mc.options.keyRight.setDown(left < -thr);
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
