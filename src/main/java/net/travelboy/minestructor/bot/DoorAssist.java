package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.calc.IPath;
import baritone.api.utils.BetterBlockPos;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Gets the bot through doors, fence gates and trapdoors on every walk it makes, whatever job it's doing.
 *
 * <h2>What</h2>
 * Every tick while Minestructor drives Baritone ({@link BaritoneProfile#isApplied}) and some Baritone process is in
 * control: when the bot hasn't moved for 1.5 s, it looks for a door, gate or trapdoor within 2 blocks that is in
 * the way of where it's heading (the next spots of Baritone's path, or, with no path, straight ahead), <b>open or
 * closed</b>: one whose hitbox now blocks that step while the other state (opened, or closed) wouldn't. Without a
 * path it also takes any closed one right next to it. It then turns smoothly onto it (seizure-safe camera) and
 * right-clicks it like a player, never while sneaking, and lets Baritone walk on; Baritone is not stopped, so the
 * job's goal stays as it is. A door clicked 4 times within 30 s is left alone for a while (no flapping open and
 * shut against Baritone's own door handling). Doors that should be closed again are closed by the job: behind it
 * in the cleanup ({@link DoorCloser}), or as the build's final door states ({@link BlockPlacer}'s toggles).
 *
 * <h2>Why</h2>
 * (test feedback: "it's stuck at a door that it's not opening; make it so it doesn't have to worry about
 * doors, it can open and close them as needed"). Door handling was spread over three places (the placer's walks,
 * the cleanup's walks, the placer's door clicks), each only for CLOSED doors on its own walks: a walk to a door to
 * close it had none at all and stood at another door until it timed out ("Can't get to the Spruce Door at 28 -60
 * -2 to close it"), and an open door whose panel stood across the way was never touched. This one helper replaces
 * all of them.
 *
 * <h2>Porting notes</h2>
 * Baritone {@code IPathingBehavior#getPath}, {@code IPath#positions}, {@code IPathingControlManager#mostRecentInControl};
 * vanilla {@code BlockState#getCollisionShape}, {@code BlockStateProperties.OPEN}, {@code MultiPlayerGameMode#useItemOn}.
 */
final class DoorAssist {
	private enum Stage {
		IDLE, AIM, WAIT
	}

	private static Stage stage = Stage.IDLE;
	private static @Nullable Vec3 stillAt;
	private static int stillTicks, timer;
	private static @Nullable BlockPos door;
	private static @Nullable BlockHitResult hit;
	private static final SmoothLook look = new SmoothLook();
	/** Recent clicks per door (game ticks), for the flapping guard. */
	private static final Map<BlockPos, ArrayDeque<Long>> clicks = new HashMap<>();

	private static final int STALL_TICKS = 30, FLAP_CLICKS = 4, FLAP_WINDOW = 600;

	private DoorAssist() {
	}

	/** True while it's turning onto a door or just clicked one (callers leave the controls alone). */
	static boolean busy() {
		return stage != Stage.IDLE;
	}

	static void reset() {
		stage = Stage.IDLE;
		stillAt = null;
		stillTicks = 0;
		door = null;
		hit = null;
	}

	static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || mc.gameMode == null || !BaritoneProfile.isApplied()) {
			reset();
			return;
		}
		if (stage == Stage.AIM) {
			if (door == null || hit == null || !Doors.toggleable(level.getBlockState(door))) {
				reset();
				return;
			}
			// (log watch, fresh world: the build froze for 6+ minutes on "walking (step 1 of 7)" next to the house's
			// doors and trapdoors; the walk waits while this is busy, and this waited for a turn that never finished while
			// Baritone turned the head too): at most 2 s to turn onto the door, then let it go.
			if (++timer > 40) {
				reset();
				return;
			}
			if (!look.step(player))
				return;
			look.hold(player);
			mc.options.keyShift.setDown(false); // a sneaking click would place the held block against the door
			// Letting go of the key the same tick was too late (the crouch is read before the click); wait for it
			if (!ClickGuard.toggle(mc, player, hit, "door assist"))
				return;
			boolean wasOpen = level.getBlockState(door).getValue(BlockStateProperties.OPEN);
			InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
			if (r.consumesAction())
				player.swing(InteractionHand.MAIN_HAND);
			clicks.computeIfAbsent(door, k -> new ArrayDeque<>()).add(level.getGameTime());
			MinestructorMod.LOGGER.info("Minestructor: {} the {} at {} that was in the way", wasOpen ? "closing" : "opening",
					level.getBlockState(door).getBlock().getName().getString(), BlockPlacer.fmt(door));
			stage = Stage.WAIT;
			timer = 0;
			return;
		}
		if (stage == Stage.WAIT) {
			if (++timer < 10)
				return;
			reset();
			return;
		}
		IBaritone b;
		try {
			b = BaritoneAPI.getProvider().getPrimaryBaritone();
			if (b.getPathingControlManager().mostRecentInControl().isEmpty()) {
				stillAt = null;
				return;
			}
		} catch (Throwable t) {
			return;
		}
		Vec3 pos = player.position();
		if (stillAt == null || pos.distanceToSqr(stillAt) > 0.04) {
			stillAt = pos;
			stillTicks = 0;
			return;
		}
		if (++stillTicks < STALL_TICKS)
			return;
		stillTicks = 0;
		BlockPos d = inTheWay(level, player, b);
		if (d == null || flapping(d, level.getGameTime()))
			return;
		BlockHitResult seen = BlockPlacer.visibleHit(level, player, d);
		if (seen == null)
			return;
		door = d;
		hit = seen;
		look.aim(player, seen.getLocation());
		stage = Stage.AIM;
		timer = 0;
	}

	/** True if the door was clicked {@link #FLAP_CLICKS} times in the last {@link #FLAP_WINDOW} ticks. */
	private static boolean flapping(BlockPos d, long now) {
		ArrayDeque<Long> q = clicks.get(d);
		if (q == null)
			return false;
		while (!q.isEmpty() && now - q.peekFirst() > FLAP_WINDOW)
			q.pollFirst();
		return q.size() >= FLAP_CLICKS;
	}

	/** The door, gate or trapdoor (doors by their lower half) standing in the way of the bot's next step, or null. */
	static @Nullable BlockPos inTheWay(Level level, LocalPlayer player, IBaritone b) {
		BlockPos feet = player.blockPosition();
		Set<BlockPos> near = new LinkedHashSet<>();
		for (int dy = -1; dy <= 2; dy++)
			for (int dx = -2; dx <= 2; dx++)
				for (int dz = -2; dz <= 2; dz++) {
					BlockPos c = feet.offset(dx, dy, dz);
					if (Doors.toggleable(level.getBlockState(c)))
						near.add(lower(level, c));
				}
		if (near.isEmpty())
			return null;
		List<Vec3> heading = heading(player, b);
		AABB box = player.getBoundingBox();
		for (Vec3 to : heading) {
			Vec3 step = new Vec3(to.x - player.getX(), 0, to.z - player.getZ());
			double len = step.length();
			if (len < 0.05)
				continue;
			Vec3 dir = step.scale(1.0 / len);
			for (double t = 0.2; t <= Math.min(len, 1.6) + 1e-6; t += 0.2) {
				AABB moved = box.move(dir.scale(t)).move(0, to.y - player.getY() > 0.5 ? 1.0 : 0.0, 0).deflate(0.02);
				for (BlockPos d : near)
					if (blocks(level, d, moved, false) && !blocks(level, d, moved, true))
						return d;
			}
		}
		// No path to follow (Baritone found none, maybe because of the door): any closed one right next to it.
		if (heading.isEmpty() || b.getPathingBehavior().getPath().isEmpty())
			for (BlockPos d : near)
				if (!level.getBlockState(d).getValue(BlockStateProperties.OPEN) && d.distManhattan(feet) <= 2)
					return d;
		return null;
	}

	/** Where the bot is heading: the next few spots of Baritone's path, else a block straight ahead. */
	private static List<Vec3> heading(LocalPlayer player, IBaritone b) {
		List<Vec3> out = new ArrayList<>();
		try {
			Optional<IPath> path = b.getPathingBehavior().getPath();
			if (path.isPresent()) {
				List<BetterBlockPos> pos = path.get().positions();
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
				for (int i = start + 1; i < pos.size() && i <= start + 3; i++)
					out.add(Vec3.atBottomCenterOf(pos.get(i)));
			}
		} catch (Throwable ignored) {
		}
		if (out.isEmpty()) {
			double yaw = Math.toRadians(player.getYRot());
			out.add(player.position().add(-Math.sin(yaw) * 1.2, 0, Math.cos(yaw) * 1.2));
		}
		return out;
	}

	/** True if the door at {@code d} (both halves), as it is or toggled, has a hitbox inside {@code box}. */
	private static boolean blocks(Level level, BlockPos d, AABB box, boolean toggled) {
		for (BlockPos q : level.getBlockState(d).getBlock() instanceof DoorBlock ? new BlockPos[] { d, d.above() } : new BlockPos[] { d }) {
			BlockState s = level.getBlockState(q);
			if (!s.hasProperty(BlockStateProperties.OPEN))
				continue;
			if (toggled)
				s = s.setValue(BlockStateProperties.OPEN, !s.getValue(BlockStateProperties.OPEN));
			for (AABB part : s.getCollisionShape(level, q).toAabbs())
				if (part.move(q.getX(), q.getY(), q.getZ()).intersects(box))
					return true;
		}
		return false;
	}

	private static BlockPos lower(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		if (s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)
			return p.below();
		return p.immutable();
	}
}
