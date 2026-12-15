package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * When Baritone can't get at a log of the tree it's chopping, walk to where the log can be seen, and break only the
 * leaves that are really in the way.
 *
 * <h2>Why</h2>
 * User, 24 Oct 19:38, about an earlier version (leaves touching the logs broken with them, more when stuck): "it's breaking leaves when
 * it doesn't need to, it should just walk to where it can see the logs of the tree and cut them. unless it has to cut
 * leaves, in which case then it only breaks the ones it has to to get to the logs". Baritone's builder (given just the logs,
 *) breaks every log it can see; the trouble is a log hidden behind leaves from wherever it chose to stand, which it
 * never breaks a leaf to see.
 *
 * <h2>How</h2>
 * {@link GatherJob} chops every tree with it from the start, one log after the other, deciding at once: a log in
 * view from where the player stands is cut right away (lowest first). Otherwise, for the lowest logs still standing, it
 * looks at every spot within reach that the player could stand on (solid ground that isn't the tree, two free blocks
 * above; straight under the trunk once its bottom log is gone) and, from the eye there, at the middle of each face:
 * <ol>
 *   <li>a spot with a clear view of a log: walk there (Baritone, to that block) and cut it;</li>
 *   <li>else the spot whose view is blocked by the fewest of the tree's leaves (and nothing else): walk there, break those
 *       leaves nearest first (each one is in plain view once the one before is gone), then the log;</li>
 *   <li>else (out of reach from the ground: high in a tall tree) nothing here: {@link #blockingLeaves} gives the builder the
 *       leaves between the player's eye and the nearest log, and nothing more.</li>
 * </ol>
 * Breaking is like a player: a smooth turn onto the block's visible face ({@link SmoothLook}, never a snap), the best tool
 * on the hotbar, the attack held until it's gone. Never persistent (player-placed) leaves.
 */
final class ChopHelper {
	private ChopHelper() {
	}

	private enum Stage {
		WALK, AIM, BREAK, DONE
	}

	/**
	 * Planning uses a shorter reach than breaking: a spot is planned from the middle of its block, but the player
	 * stands anywhere in it, so a log "just in reach" from the middle was out of reach from where it really stood.
	 */
	private static final double REACH = 3.9, BREAK_REACH = 4.5;
	/**
	 * (user, 24 Oct 19:46: "it's just standing there after it chopped the first two blocks of log. what went wrong"):
	 * a planned spot that didn't work (the log not in view or reach once there, or no way to walk there) is never planned
	 * again for that log; it used to plan the same spot over and over, standing still. Forgotten with the tree.
	 */
	private static final Set<String> failed = new java.util.HashSet<>();
	private static @Nullable BlockPos planLog;

	/** A new tree: every spot may be tried again. */
	static void newTree() {
		failed.clear();
	}

	private static String key(BlockPos stand, BlockPos log) {
		return stand.asLong() + ":" + log.asLong();
	}
	private static final int WALK_TICKS = 400, BREAK_TICKS = 200;

	private static Stage stage = Stage.DONE;
	private static @Nullable BlockPos stand;
	/** What to break from {@link #stand}, in order (leaves in the way, then the log). */
	private static final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
	private static @Nullable BlockHitResult hit;
	private static final SmoothLook look = new SmoothLook();
	private static int timer = 0, leavesBroken = 0;

	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** Leaves broken so far (for the log). */
	static int leavesBroken() {
		return leavesBroken;
	}

	static void cancel() {
		if (stage != Stage.DONE) {
			Minecraft mc = Minecraft.getInstance();
			mc.options.keyAttack.setDown(false);
			try {
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		}
		stage = Stage.DONE;
		queue.clear();
	}

	/**
	 * Finds a spot to get at one of {@code logs} (cases 1 and 2 of the class comment) and starts. False if there's no such
	 * spot (case 3).
	 */
	static boolean start(Level level, LocalPlayer player, Collection<BlockPos> logs) {
		cancel();
		List<BlockPos> sorted = new ArrayList<>(logs);
		sorted.sort((a, b) -> a.getY() != b.getY() ? Integer.compare(a.getY(), b.getY()) : Double.compare(a.distSqr(player.blockPosition()), b.distSqr(player.blockPosition())));
		// A log in view from right here is cut at once, no walking (lowest first: what's above doesn't fall)
		if (player.onGround())
			for (BlockPos log : sorted)
				if (faceHit(level, player, log) != null) {
					stand = player.blockPosition();
					planLog = log;
					queue.clear();
					queue.add(log);
					log("cutting {} from here", log);
					nextTarget(level, player);
					return stage != Stage.DONE;
				}
		// else the best spot for one of the lowest logs: a clear view nearest by, or the fewest leaves in the way
		Plan best = null;
		int tried = 0;
		for (BlockPos log : sorted) {
			if (tried++ >= 8)
				break;
			Plan p = bestPlan(level, player, log);
			if (p != null && (best == null || p.leaves().size() < best.leaves().size()
					|| p.leaves().size() == best.leaves().size() && p.walk() < best.walk()))
				best = p;
		}
		if (best == null) {
			log("no spot on the ground sees any of the {} logs left", logs.size());
			return false;
		}
		stand = best.stand();
		planLog = best.log();
		log("walking to {} for the log at {} ({} leaves in the way)", best.stand(), best.log(), best.leaves().size());
		queue.clear();
		queue.addAll(best.leaves());
		queue.add(best.log());
		timer = 0;
		stage = Stage.WALK;
		if (!player.blockPosition().equals(stand))
			BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(stand));
		return true;
	}

	/** One way to a log: where to stand, the leaves to break first (nearest first), the log, and how far away the spot is. */
	private record Plan(BlockPos stand, List<BlockPos> leaves, BlockPos log, double walk) {
	}

	/** The best spot for {@code log}: a clear view if there is one, else the fewest leaves in the way (null: none). */
	private static @Nullable Plan bestPlan(Level level, LocalPlayer player, BlockPos log) {
		Plan best = null;
		int r = 4;
		for (int dy = -6; dy <= 1; dy++)
			for (int dx = -r; dx <= r; dx++)
				for (int dz = -r; dz <= r; dz++) {
					BlockPos feet = log.offset(dx, dy, dz);
					if (!standable(level, feet) || failed.contains(key(feet, log)))
						continue;
					Vec3 eye = new Vec3(feet.getX() + 0.5, feet.getY() + player.getEyeHeight(), feet.getZ() + 0.5);
					if (eye.distanceTo(Vec3.atCenterOf(log)) > REACH + 0.5)
						continue;
					List<BlockPos> blocking = viewBlockers(level, player, eye, log);
					if (blocking == null)
						continue;
					double walk = Math.sqrt(feet.distSqr(player.blockPosition()));
					if (best == null || blocking.size() < best.leaves().size() || blocking.size() == best.leaves().size() && walk < best.walk())
						best = new Plan(feet.immutable(), blocking, log, walk);
				}
		return best;
	}

	/** True if the player could stand at {@code feet}: solid ground under it, nothing solid in the two blocks. */
	private static boolean standable(Level level, BlockPos feet) {
		BlockPos below = feet.below();
		BlockState under = level.getBlockState(below);
		if (under.getCollisionShape(level, below).isEmpty() || under.getBlock() instanceof LeavesBlock || !under.getFluidState().isEmpty() || Trees.of(under) != null)
			return false; // (never on the tree itself: it would cut the log under its own feet)
		for (BlockPos q : new BlockPos[] { feet, feet.above() }) {
			BlockState s = level.getBlockState(q);
			if (!s.getCollisionShape(level, q).isEmpty() || !s.getFluidState().isEmpty())
				return false;
		}
		return true;
	}

	/**
	 * The leaves between {@code eye} and the best face of {@code log} (empty: a clear view), nearest first; null if
	 * something else is in the way from every face (a trunk, the ground, someone's block) or it's out of reach.
	 */
	private static @Nullable List<BlockPos> viewBlockers(Level level, LocalPlayer player, Vec3 eye, BlockPos log) {
		List<BlockPos> best = null;
		Vec3 c = Vec3.atCenterOf(log);
		for (Vec3 aim : new Vec3[] { c.add(0.49, 0, 0), c.add(-0.49, 0, 0), c.add(0, 0.49, 0), c.add(0, -0.49, 0), c.add(0, 0, 0.49), c.add(0, 0, -0.49) }) {
			if (eye.distanceTo(aim) > REACH)
				continue;
			List<BlockPos> leaves = new ArrayList<>();
			Vec3 from = eye;
			boolean ok = false;
			for (int i = 0; i < 6; i++) {
				BlockHitResult r = level.clip(new ClipContext(from, aim.add(aim.subtract(eye).normalize().scale(0.2)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
				if (r.getType() != HitResult.Type.BLOCK)
					break;
				BlockPos hp = r.getBlockPos();
				if (hp.equals(log)) {
					ok = true;
					break;
				}
				BlockState s = level.getBlockState(hp);
				if (!(s.getBlock() instanceof LeavesBlock) || s.hasProperty(LeavesBlock.PERSISTENT) && s.getValue(LeavesBlock.PERSISTENT))
					break; // a trunk, the ground, someone's hedge: not this way
				leaves.add(hp.immutable());
				// on past this leaf block
				from = r.getLocation().add(aim.subtract(eye).normalize().scale(0.02));
				Vec3 step = aim.subtract(eye).normalize().scale(0.05);
				int guard = 0;
				while (net.minecraft.core.BlockPos.containing(from).equals(hp) && guard++ < 40)
					from = from.add(step);
			}
			if (ok && (best == null || leaves.size() < best.size()))
				best = leaves;
			if (best != null && best.isEmpty())
				return best;
		}
		return best;
	}

	/**
	 * Case 3: the leaves between the player's eye now and the nearest of {@code logs} (only leaves, at most 4), for the
	 * builder to break; empty if none are in the way or the way is blocked by something else.
	 */
	static Set<BlockPos> blockingLeaves(Level level, LocalPlayer player, Collection<BlockPos> logs) {
		Vec3 eye = player.getEyePosition();
		List<BlockPos> sorted = new ArrayList<>(logs);
		sorted.sort((a, b) -> Double.compare(Vec3.atCenterOf(a).distanceTo(eye), Vec3.atCenterOf(b).distanceTo(eye)));
		for (BlockPos log : sorted) {
			List<BlockPos> l = viewBlockersAnyRange(level, player, eye, log);
			if (l != null && !l.isEmpty())
				return new LinkedHashSet<>(l.subList(0, Math.min(4, l.size())));
		}
		return Set.of();
	}

	/** {@link #viewBlockers} without the reach limit (the builder walks closer by itself). */
	private static @Nullable List<BlockPos> viewBlockersAnyRange(Level level, LocalPlayer player, Vec3 eye, BlockPos log) {
		Vec3 c = Vec3.atCenterOf(log);
		List<BlockPos> leaves = new ArrayList<>();
		Vec3 from = eye;
		Vec3 dir = c.subtract(eye).normalize();
		for (int i = 0; i < 12; i++) {
			BlockHitResult r = level.clip(new ClipContext(from, c, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (r.getType() != HitResult.Type.BLOCK)
				return leaves;
			BlockPos hp = r.getBlockPos();
			if (hp.equals(log))
				return leaves;
			BlockState s = level.getBlockState(hp);
			if (!(s.getBlock() instanceof LeavesBlock) || s.hasProperty(LeavesBlock.PERSISTENT) && s.getValue(LeavesBlock.PERSISTENT))
				return null;
			leaves.add(hp.immutable());
			from = r.getLocation();
			int guard = 0;
			while (BlockPos.containing(from).equals(hp) && guard++ < 40)
				from = from.add(dir.scale(0.05));
		}
		return leaves;
	}

	/** One tick; false when done (whatever happened: the caller checks the logs). */
	static boolean tick() {
		if (stage == Stage.DONE)
			return false;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || mc.gameMode == null) {
			cancel();
			return false;
		}
		if (Guardian.active())
			return true;
		var goal = BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess();
		switch (stage) {
			case WALK -> {
				timer++;
				BlockPos s = stand;
				boolean there = s != null && player.blockPosition().equals(s) && player.onGround();
				if (!there && goal.isActive() && timer < WALK_TICKS)
					return true;
				if (!there && s != null && planLog != null) {
					failed.add(key(s, planLog)); // couldn't get there: not this spot again
					log("couldn't walk to {} (stopped at {})", s, player.blockPosition());
				}
				goal.setGoal(null);
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
				nextTarget(level, player);
			}
			case AIM -> {
				if (++timer > 60 || look.step(player)) {
					look.hold(player);
					timer = 0;
					stage = Stage.BREAK;
				}
			}
			case BREAK -> {
				look.hold(player);
				BlockPos t = queue.peek();
				BlockHitResult h = hit;
				if (t == null || h == null) {
					cancel();
					return false;
				}
				BlockState s = level.getBlockState(t);
				if (s.isAir() || ++timer > BREAK_TICKS) {
					mc.options.keyAttack.setDown(false);
					if (s.isAir() && queue.size() > 1)
						leavesBroken++; // (the last one in the queue is the log)
					queue.poll();
					nextTarget(level, player);
					return stage != Stage.DONE;
				}
				mc.gameMode.continueDestroyBlock(t, h.getDirection());
				player.swing(InteractionHand.MAIN_HAND);
			}
			default -> {
			}
		}
		return stage != Stage.DONE;
	}

	/** Aims at the next block of the queue from where the player is (or ends if it can't be seen from here). */
	private static void nextTarget(Level level, LocalPlayer player) {
		while (!queue.isEmpty() && level.getBlockState(queue.peek()).isAir())
			queue.poll();
		BlockPos t = queue.peek();
		if (t == null) {
			stage = Stage.DONE;
			return;
		}
		BlockHitResult h = faceHit(level, player, t);
		if (h == null) {
			// not from here after all: this spot is never planned for this log again, and the caller decides afresh
			BlockPos s = stand;
			if (s != null && planLog != null) {
				failed.add(key(s, planLog));
				failed.add(key(player.blockPosition(), planLog));
			}
			log("can't see {} from {} after all", t, player.blockPosition());
			stage = Stage.DONE;
			return;
		}
		hit = h;
		selectBest(player, level.getBlockState(t));
		look.aim(player, h.getLocation());
		timer = 0;
		stage = Stage.AIM;
	}

	/**
	 * The point to hit on {@code p} from the player's eye now: the middle of a face (as planned), then the placer's
	 * own aim points; within {@link #BREAK_REACH} and really the first thing the ray meets. Null if hidden or too far.
	 */
	static @Nullable BlockHitResult faceHit(Level level, LocalPlayer player, BlockPos p) {
		Vec3 eye = player.getEyePosition();
		Vec3 c = Vec3.atCenterOf(p);
		for (Vec3 aim : new Vec3[] { c.add(0, -0.49, 0), c.add(0.49, 0, 0), c.add(-0.49, 0, 0), c.add(0, 0, 0.49), c.add(0, 0, -0.49), c.add(0, 0.49, 0), c }) {
			if (eye.distanceTo(aim) > BREAK_REACH)
				continue;
			Vec3 to = aim.add(aim.subtract(eye).normalize().scale(0.3));
			BlockHitResult r = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(p) && eye.distanceTo(r.getLocation()) <= BREAK_REACH)
				return r;
		}
		BlockHitResult v = BlockPlacer.visibleHit(level, player, p);
		return v != null && eye.distanceTo(v.getLocation()) <= BREAK_REACH ? v : null;
	}

	private static void log(String msg, Object... args) {
		Object[] a = new Object[args.length];
		for (int i = 0; i < args.length; i++)
			a[i] = args[i] instanceof BlockPos b ? BlockPlacer.fmt(b) : args[i];
		net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor chop: " + msg, a);
	}

	/** The fastest tool on the hotbar for this block (ToolManager has put the right ones there). */
	private static void selectBest(LocalPlayer player, BlockState s) {
		ToolManager.prepareFor(List.of(s));
		Inventory inv = player.getInventory();
		int best = inv.getSelectedSlot();
		float speed = inv.getItem(best).getDestroySpeed(s);
		for (int i = 0; i < 9; i++) {
			float v = inv.getItem(i).getDestroySpeed(s);
			if (v > speed) {
				speed = v;
				best = i;
			}
		}
		inv.setSelectedSlot(best);
	}
}
