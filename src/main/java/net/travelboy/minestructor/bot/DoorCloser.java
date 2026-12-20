package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Closes the doors behind the bot while it takes the climbing dirt down.
 *
 * <h2>What</h2>
 * During the scaffold cleanup Baritone may open any door, fence gate or trapdoor it needs to get
 * through. This class watches every one within 3 blocks of the player: the first time it sees one
 * it remembers whether it was open; one that was closed then and is open now (or that the schematic
 * wants closed and is open) goes on the to-close list. Between two blocks of the cleanup
 * ({@link #tick}, called by {@link Scaffold}), a listed door within reach, visible, and not with the
 * player standing in it, is closed: smooth turn onto it, one right-click (never while sneaking, which
 * would place the held block instead), checked a few ticks later, retried once. Doors left behind out
 * of reach are walked back to and closed when the dirt is all gone ({@link #finishing}).
 *
 * <h2>Why</h2>
 * Feature request: "during cleanups it should feel free to open and close doors, but close them
 * behind it". The build leaves doors in their walking state and sets their final state just before
 * the cleanup; the cleanup's walking then left them open again.
 *
 * <h2>Porting notes</h2>
 * {@link Doors#toggleable}, {@link BlockPlacer#visibleHit}, {@code MultiPlayerGameMode#useItemOn},
 * Baritone {@code GoalNear}; door halves via {@code DOUBLE_BLOCK_HALF}.
 */
final class DoorCloser {
	private enum Stage {
		IDLE, WALK, AIM, WAIT
	}

	/** Whether each door/gate/trapdoor seen during this cleanup was open when first seen (doors by lower half). */
	private static final Map<BlockPos, Boolean> firstSeen = new HashMap<>();
	private static final Set<BlockPos> toClose = new LinkedHashSet<>();
	private static final Map<BlockPos, Integer> tries = new HashMap<>();
	private static Stage stage = Stage.IDLE;
	private static @Nullable BlockPos door;
	private static @Nullable BlockHitResult hit;
	private static final SmoothLook look = new SmoothLook();
	private static int timer;
	private static int closed;

	private DoorCloser() {
	}

	/** Forgets everything (start of a cleanup). */
	/** The player is standing in a door or gate it opened and still has to shut. */
	static boolean inOpenDoorway(LocalPlayer player, Level level) {
		return openDoorway(player, level) != null;
	}

	/** The door or gate it opened, still has to shut and is standing in, or null. */
	static @org.jetbrains.annotations.Nullable BlockPos openDoorway(LocalPlayer player, Level level) {
		for (BlockPos p : toClose)
			if (stillOpen(level, p) && inDoorway(player, level, p))
				return p;
		return null;
	}

	/**
	 * A spot two blocks clear of the door or gate on the side {@code toward} is on (along the way through it), to step
	 * to before working: "within a block of the animal" can still be the gateway when the animal stands just inside.
	 */
	static BlockPos clearOf(Level level, BlockPos door, net.minecraft.world.phys.Vec3 toward) {
		BlockState s = level.getBlockState(door);
		net.minecraft.core.Direction.Axis axis = s.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
				? s.getValue(BlockStateProperties.HORIZONTAL_FACING).getAxis() : net.minecraft.core.Direction.Axis.Z;
		double along = axis == net.minecraft.core.Direction.Axis.X ? toward.x - (door.getX() + 0.5) : toward.z - (door.getZ() + 0.5);
		net.minecraft.core.Direction d = net.minecraft.core.Direction.fromAxisAndDirection(axis,
				along >= 0 ? net.minecraft.core.Direction.AxisDirection.POSITIVE : net.minecraft.core.Direction.AxisDirection.NEGATIVE);
		return door.relative(d, 2);
	}

	static void reset() {
		firstSeen.clear();
		toClose.clear();
		tries.clear();
		stage = Stage.IDLE;
		door = null;
		closed = 0;
	}

	/** How many doors were closed during this cleanup. */
	static int closedCount() {
		return closed;
	}

	/** Every tick during the cleanup: notes doors near the player and which ones were opened. */
	static void observe(LocalPlayer player, Level level) {
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		BlockPos c = player.blockPosition();
		for (BlockPos p : BlockPos.betweenClosed(c.offset(-3, -2, -3), c.offset(3, 3, 3))) {
			BlockState s = level.getBlockState(p);
			if (!Doors.toggleable(s))
				continue;
			if (s.getBlock() instanceof DoorBlock && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)
				continue;
			BlockPos key = p.immutable();
			boolean open = s.getValue(BlockStateProperties.OPEN);
			Boolean was = firstSeen.putIfAbsent(key, open);
			boolean wantClosed = false;
			if (schematic != null) {
				BlockState want = schematic.getBlockState(key);
				wantClosed = want.getBlock() == s.getBlock() && want.hasProperty(BlockStateProperties.OPEN) && !want.getValue(BlockStateProperties.OPEN);
			}
			if (open && ((was != null && !was) || wantClosed) && tries.getOrDefault(key, 0) < 2)
				toClose.add(key);
		}
	}

	/** True while a door is being walked to, turned onto or checked. */
	static boolean busy() {
		return stage != Stage.IDLE;
	}

	/** True if doors are still waiting to be closed. */
	static boolean pending() {
		return !toClose.isEmpty() || busy();
	}

	/**
	 * Between two cleanup blocks: works on closing a door. Returns true while busy (the cleanup waits).
	 * With {@code walkBack} (all the dirt is gone), doors out of reach are walked back to; otherwise
	 * only doors already within reach are closed.
	 */
	static boolean tick(LocalPlayer player, Level level, boolean walkBack) {
		return tick(player, level, walkBack, false);
	}

	/**
	 * As {@link #tick(LocalPlayer, Level, boolean)}; with {@code jobWalking} (a job is walking somewhere), doors and gates
	 * on the next steps of Baritone's path are left open (shutting one it is about to go through only made it open it
	 * again). Every other open one is shut at once, so animals can't walk out while the bot works elsewhere.
	 */
	static boolean tick(LocalPlayer player, Level level, boolean walkBack, boolean jobWalking) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode == null)
			return false;
		switch (stage) {
			case IDLE -> {
				toClose.removeIf(p -> !stillOpen(level, p));
				BlockPos best = null;
				BlockHitResult bestHit = null;
				for (BlockPos p : toClose) {
					// Walking: also not while it still brushes the gate block. Baritone cuts the corner past the gatepost, and
					// shutting the gate then (it was no longer "on the path") pinned it against the fence until it gave up.
					if (inDoorway(player, level, p) || (jobWalking && (onPathAhead(player, p)
							|| player.getBoundingBox().inflate(0.35, 0, 0.35).intersects(new AABB(p)))))
						continue;
					BlockHitResult h = BlockPlacer.visibleHit(level, player, p);
					if (h != null) {
						best = p;
						bestHit = h;
						break;
					}
				}
				if (best != null) {
					door = best;
					hit = bestHit;
					look.aim(player, bestHit.getLocation());
					stage = Stage.AIM;
					timer = 0;
					return true;
				}
				if (walkBack && !toClose.isEmpty()) {
					BlockPos target = nearest(player, toClose);
					door = target;
					BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(target, 2));
					stage = Stage.WALK;
					timer = 0;
					return true;
				}
				return false;
			}
			case WALK -> {
				timer++;
				boolean walking = BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive();
				if (walking && timer < 600)
					return true;
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
				// Walking back often ends right in the doorway (the goal is "within 2 blocks", the gateway included), where
				// it can't be shut: step a couple of blocks clear and try again instead of leaving it open.
				if (door != null && inDoorway(player, level, door) && tries.getOrDefault(door, 0) < 2) {
					tries.merge(door, 1, Integer::sum);
					BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalRunAway(2, door));
					stage = Stage.WALK;
					timer = 0;
					return true;
				}
				if (door != null && (inDoorway(player, level, door) || BlockPlacer.visibleHit(level, player, door) == null))
					giveUp(door, "couldn't get back to it");
				stage = Stage.IDLE;
				return true;
			}
			case AIM -> {
				if (door == null || hit == null || !stillOpen(level, door)) {
					stage = Stage.IDLE;
					return true;
				}
				if (!look.step(player))
					return true;
				look.hold(player);
				mc.options.keyShift.setDown(false); // sneaking would place the held block instead of using the door
				if (player.isCrouching() && ++timer < 10)
					return true;
				if (!ClickGuard.toggle(mc, player, hit, "door closer")) { // Never a crouched click with a block in the hand
					if (++timer < 20)
						return true;
					stage = Stage.IDLE;
					return true;
				}
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND);
				stage = Stage.WAIT;
				timer = 0;
				return true;
			}
			case WAIT -> {
				look.hold(player);
				if (++timer < 6)
					return true;
				if (door != null) {
					if (!stillOpen(level, door)) {
						closed++;
						toClose.remove(door);
					} else {
						int n = tries.merge(door, 1, Integer::sum);
						if (n >= 2)
							giveUp(door, "it didn't close");
					}
				}
				stage = Stage.IDLE;
				return true;
			}
			default -> {
				return false;
			}
		}
	}

	/** Cleanup ended or was stopped: stop walking/turning (the list is kept until {@link #reset}). */
	static void cancel() {
		if (stage == Stage.WALK)
			try {
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		stage = Stage.IDLE;
	}

	private static void giveUp(BlockPos p, String why) {
		toClose.remove(p);
		tries.put(p, 2);
		MinestructorMod.LOGGER.info("Minestructor cleanup: left the door at {} open ({})", BlockPlacer.fmt(p), why);
	}

	private static boolean stillOpen(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return Doors.toggleable(s) && s.getValue(BlockStateProperties.OPEN);
	}

	/** True if the player's body overlaps the door's block(s) or stands right next to its centre (closing would shut it on itself). */
	private static boolean inDoorway(LocalPlayer player, Level level, BlockPos p) {
		AABB body = player.getBoundingBox();
		List<BlockPos> cells = new ArrayList<>(List.of(p));
		if (level.getBlockState(p).getBlock() instanceof DoorBlock)
			cells.add(p.above());
		for (BlockPos q : cells)
			if (body.intersects(new AABB(q)))
				return true;
		Vec3 c = Vec3.atBottomCenterOf(p);
		return Math.hypot(player.getX() - c.x, player.getZ() - c.z) < 1.0 && Math.abs(player.getY() - c.y) < 1.5;
	}

	/** The door or gate (lower half) is on the next 8 steps of Baritone's current path, feet or head height. */
	private static boolean onPathAhead(LocalPlayer player, BlockPos door) {
		try {
			java.util.Optional<baritone.api.pathing.calc.IPath> path = BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().getPath();
			if (path.isEmpty())
				return false;
			java.util.List<baritone.api.utils.BetterBlockPos> pos = path.get().positions();
			BlockPos feet = player.blockPosition();
			int start = 0;
			double best = Double.MAX_VALUE;
			for (int i = 0; i < pos.size(); i++) {
				double d = pos.get(i).distSqr(feet);
				if (d < best) {
					best = d;
					start = i;
				}
			}
			for (int i = start; i < pos.size() && i <= start + 8; i++) {
				BlockPos c = pos.get(i);
				if (c.equals(door) || c.above().equals(door) || c.equals(door.above()))
					return true;
			}
		} catch (Throwable ignored) {
			// no path: nothing ahead
		}
		return false;
	}

	private static BlockPos nearest(LocalPlayer player, Set<BlockPos> set) {
		BlockPos best = null;
		for (BlockPos p : set)
			if (best == null || p.distSqr(player.blockPosition()) < best.distSqr(player.blockPosition()))
				best = p;
		return best;
	}
}
