package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;

import org.jetbrains.annotations.Nullable;

/**
 * After a death, walks back to where the player died and picks up the dropped items (project mode).
 * <p>
 * Dropped items last 5 minutes, so this runs right after respawning. It's skipped when the death
 * spot is in another dimension, more than 300 blocks away, in the void, or in lava (nothing would be
 * left). Baritone walks to within 2 blocks ({@code GoalNear}, max 3 minutes), then a
 * {@link DropCollector} sweeps an 8-block area for 40 seconds. Guardian protects the trip as usual
 * (whatever killed the player may still be around).
 */
final class RecoverJob {
	private enum Stage {
		WALK, COLLECT, DONE
	}

	private static Stage stage = Stage.DONE;
	private static @Nullable BlockPos where;
	private static int timer;
	private static int epochSeen;
	private static @Nullable DropCollector collector;
	private static String finalMessage = "";

	private RecoverJob() {
	}

	/** True while going back for the items or picking them up. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** How the recovery ended (also why it was skipped). */
	static String finalMessage() {
		return finalMessage;
	}

	/** Starts going back to {@code deathPos} (if it's worth it). */
	static void start(BlockPos deathPos, String deathDimension) {
		LocalPlayer p = Minecraft.getInstance().player;
		finalMessage = "";
		if (p == null || !WorldStore.dimension().equals(deathDimension)) {
			finish("Died in another dimension; the items there are lost.");
			return;
		}
		if (p.blockPosition().distManhattan(deathPos) > 300 || deathPos.getY() < p.level().getMinBuildHeight()) {
			finish("Too far (or fell out of the world); the items are lost.");
			return;
		}
		if (!p.level().getFluidState(deathPos).isEmpty() && p.level().getFluidState(deathPos).is(net.minecraft.tags.FluidTags.LAVA)) {
			finish("Died in lava; the items burned.");
			return;
		}
		if (Guardian.inDangerZone(deathPos)) {
			finish("The items are where the mobs are; not going back for them.");
			return;
		}
		where = deathPos;
		timer = 0;
		epochSeen = Guardian.epoch();
		BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(deathPos, 2));
		stage = Stage.WALK;
	}

	/** Stops at once. */
	static void cancel() {
		if (stage != Stage.DONE)
			try {
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		if (collector != null)
			collector.cancel();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
			case WALK -> "Going back for the dropped items at " + (where != null ? BlockPlacer.fmt(where) : "?");
			case COLLECT -> "Picking up the dropped items";
			case DONE -> finalMessage;
		};
	}

	/**
	 * Called every client tick by {@link ProjectController}. WALK (max 3 minutes; re-paths after a fight)
	 * -> COLLECT (everything within 8 blocks, 40 s). Waits while {@link Guardian} fights.
	 */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null || where == null) {
			cancel();
			return;
		}
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch() && stage == Stage.WALK) {
			epochSeen = Guardian.epoch();
			BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(where, 2));
		}
		switch (stage) {
			case WALK -> {
				timer++;
				if (BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive() && timer < 3600)
					return;
				if (p.blockPosition().distManhattan(where) > 8) {
					finish("Couldn't get back to where I died.");
					return;
				}
				collector = new DropCollector(new AABB(where).inflate(8, 4, 8), null, 800);
				stage = Stage.COLLECT;
			}
			case COLLECT -> {
				if (collector != null && !collector.tick())
					return;
				collector = null;
				finish("Picked up what was left at the death spot.");
			}
			default -> {
			}
		}
	}

	/** Ends with a message. */
	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
	}
}
