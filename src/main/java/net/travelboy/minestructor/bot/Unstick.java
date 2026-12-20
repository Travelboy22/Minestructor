package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

import org.jetbrains.annotations.Nullable;

/**
 * Getting out of a spot it can't walk out of.
 *
 * <h2>Why</h2>
 * Test feedback / log watch: walking to a glass pane, the bot dropped 2.7 blocks into a closed-in spot at -40 -52 6 and
 * stayed there: every walk after that failed ("couldn't get there (at -40 -52 6)"), 10 s each, every spot of every block,
 * for minutes, and nothing noticed it was stuck rather than unlucky.
 *
 * <h2>How</h2>
 * {@link #noteWalkFailed} is told each failed walk with where the bot stood. Three in a row from the same spot within a
 * minute means it's trapped there: {@link #start} has Baritone take it back toward the base like a player gets out of
 * a hole, allowed to pillar up with its dirt or break a block of the build in the way (the build puts it back later).
 * It gives up after 60 s. A walk that gets anywhere ({@link #noteMoved}) resets the count.
 */
final class Unstick {
	private static @Nullable BlockPos failCell;
	private static int fails = 0;
	private static long lastFail = 0;
	private static boolean active = false;
	private static int timer = 0;

	private Unstick() {
	}

	/** A walk failed with the bot standing at {@code cell}. */
	static void noteWalkFailed(BlockPos cell) {
		long now = System.currentTimeMillis();
		if (cell.equals(failCell) && now - lastFail < 60_000)
			fails++;
		else {
			failCell = cell.immutable();
			fails = 1;
		}
		lastFail = now;
	}

	/** A walk got where it was going. */
	static void noteMoved() {
		fails = 0;
		failCell = null;
	}

	/** Three failed walks in a row from the same spot: it can't walk out of there. */
	static boolean trapped() {
		return fails >= 3;
	}

	static boolean busy() {
		return active;
	}

	/** Going back down to the ground (not just away), and the height that counts as down. */
	private static boolean downMode = false;
	private static int downY = 0;

	/**
	 * (log watch, fresh world: on the roof frame, plan after plan "0 of 14 blocks planned", the bot on a beam 20
	 * blocks up that the placer had climbed to, no way down the planner could see; the placer took every block and climbed
	 * on): back down to the ground near the base, the way {@link #start} gets out of a hole; done once it's within 2 blocks
	 * of the ground's height there (not when it's merely 6 blocks away).
	 */
	static void startDown(LocalPlayer player) {
		BlockPos goal = BaseLayout.surfaceClusterCenter();
		if (goal == null)
			goal = player.blockPosition().offset(12, 0, 12);
		start(player, goal, "can't plan anything from up here: going back down to the ground first, toward {}");
		downMode = true;
		downY = goal.getY();
	}

	/** Has Baritone get it out, toward the base, breaking or pillaring as needed. */
	static void start(LocalPlayer player) {
		BlockPos goal = BaseLayout.surfaceClusterCenter();
		if (goal == null || goal.distManhattan(player.blockPosition()) < 4)
			goal = player.blockPosition().offset(12, 0, 12);
		start(player, goal, "stuck (three walks in a row went nowhere): getting out toward {}, breaking or pillaring as needed");
	}

	private static void start(LocalPlayer player, BlockPos goal, String why) {
		downMode = false;
		Journal.log("build", "at {}: " + why, BlockPlacer.fmt(player.blockPosition()), BlockPlacer.fmt(goal));
		Minecraft.getInstance().options.keyShift.setDown(false);
		BaritoneProfile.carefulWalk(false);
		BaritoneProfile.allowBuildBreaks(true);
		BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(goal, 3));
		active = true;
		timer = 0;
		failStart = player.blockPosition().immutable();
		fails = 0;
		failCell = null;
	}

	/** Every tick while {@link #busy}: true while still getting out. */
	static boolean tick(LocalPlayer player) {
		if (!active)
			return false;
		timer++;
		boolean going = BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive();
		// Out once it has got a few blocks away (it only has to be somewhere it can walk from again), or after 60 s.
		boolean away = downMode ? player.getY() <= downY + 2 : failStart != null && player.blockPosition().distManhattan(failStart) >= 6;
		if (going && timer < 1200 && !away)
			return true;
		cancel();
		return false;
	}

	private static @Nullable BlockPos failStart;

	static void cancel() {
		if (!active)
			return;
		active = false;
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		BaritoneProfile.allowBuildBreaks(false);
	}
}
