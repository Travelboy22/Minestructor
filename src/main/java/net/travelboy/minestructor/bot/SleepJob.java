package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalGetToBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Sleeps through the night in a bed in the base (project mode).
 *
 * <h2>How</h2>
 * Walks next to the nearest registered bed (a {@link Stations.Type#BED} workstation), turns smoothly
 * onto a visible part of it and right-clicks. If the player is asleep within 2 seconds, it waits
 * until morning (the game wakes the player up; on a server that needs more sleepers it gets out
 * again after 2 minutes, unless other players are online: see below). If sleeping isn't possible (monsters nearby, not night yet, the bed is
 * blocked), the job ends with {@link #failed()} so the controller can fall back to staying safely in
 * the base. Sleeping in the bed also sets the respawn point there, which matters after a death.
 * <p>
 * While asleep the game shows its "in bed" chat screen; the controller knows the screen is ours.
 * <p>
 * (feature request: "in multiplayer with another player online, sleeping might not pass the
 * night; then it should build the hut, and sleep in the bed all night and get up in the morning, in
 * case the server has a plugin that speeds up the night when some players sleep"): with other players
 * online ({@link #othersOnline}) it stays in bed until the game itself wakes it at dawn (or something
 * hurts it), instead of getting up after 2 minutes. A sleeper still counts for the server's sleep
 * percentage and for plugins that speed up the night. The bed alone isn't trusted to get through the
 * night then, so {@link ProjectController} still digs the shelter.
 */
final class SleepJob {
	private enum Stage {
		WALK, TURN, WAIT_SLEEP, SLEEPING, DONE
	}

	private static Stage stage = Stage.DONE;
	private static @Nullable BlockPos bed;
	private static @Nullable BlockHitResult click;
	private static final SmoothLook look = new SmoothLook();
	private static int timer;
	private static boolean failed;
	private static String finalMessage = "";

	private SleepJob() {
	}

	/** True while going to bed or sleeping. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** True if the last attempt couldn't sleep (the controller then stays safe in the base for the night). */
	static boolean failed() {
		return failed;
	}

	/** How the last attempt ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** True while lying in bed (the in-bed screen belongs to us then). */
	static boolean sleeping() {
		return stage == Stage.SLEEPING;
	}

	/**
	 * True when other players are on the server (the tab list has more than just us). Sleeping alone may
	 * not skip the night then. Single player, or a server or LAN world with nobody else on: false.
	 */
	static boolean othersOnline() {
		Minecraft mc = Minecraft.getInstance();
		try {
			return mc.getConnection() != null && mc.getConnection().getOnlinePlayers().size() > 1;
		} catch (Throwable t) {
			return false;
		}
	}

	/** Nearest registered bed that still exists, or null. */
	static @Nullable BlockPos nearestBed() {
		List<BlockPos> beds = Stations.live(List.of(Stations.Type.BED));
		return beds.isEmpty() ? null : beds.get(0);
	}

	/** Walks to the nearest registered bed to sleep in it (fails at once when there is none). */
	static void start() {
		startAt(nearestBed());
	}

	/** Sleeps in the bed at {@code at} (an expedition's camp bed), or fails when it's null. */
	static void startAt(@Nullable BlockPos at) {
		failed = false;
		finalMessage = "";
		bed = at;
		if (bed == null) {
			fail("There's no bed in the base.");
			return;
		}
		BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalGetToBlock(bed));
		timer = 0;
		stage = Stage.WALK;
	}

	/** Stops; gets out of bed when already lying in it. */
	static void cancel() {
		if (stage == Stage.WALK)
			try {
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		if (stage == Stage.SLEEPING)
			wakeUp();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
			case WALK -> "Going to bed";
			case TURN, WAIT_SLEEP -> "Getting into bed";
			case SLEEPING -> othersOnline() ? "Sleeping until morning" : "Sleeping";
			case DONE -> finalMessage;
		};
	}

	/**
	 * Called every client tick by {@link ProjectController}. WALK (max 80 s) -> TURN (smoothly onto a
	 * visible part of the bed, then one right-click) -> WAIT_SLEEP (asleep within 2 s, or it failed:
	 * monsters nearby, not night, bed blocked) -> SLEEPING until the game wakes the player in the
	 * morning; alone, it gives up after 2 minutes if the night doesn't pass, but with other players online
	 * it stays in bed all night. Waits while {@link Guardian}
	 * fights, except while already asleep.
	 */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || mc.gameMode == null) {
			stage = Stage.DONE;
			return;
		}
		if (Guardian.active() && stage != Stage.SLEEPING)
			return;
		switch (stage) {
			case WALK -> {
				timer++;
				if (BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive() && timer < 1600)
					return;
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
				if (bed == null || player.getEyePosition().distanceTo(Vec3.atCenterOf(bed)) > 4.4) {
					fail("Couldn't reach the bed.");
					return;
				}
				click = BlockPlacer.visibleHit(level, player, bed);
				if (click == null) {
					fail("Couldn't see the bed.");
					return;
				}
				look.aim(player, click.getLocation());
				stage = Stage.TURN;
			}
			case TURN -> {
				if (!look.step(player) || click == null)
					return;
				look.hold(player);
				if (UserActivity.screenOpen())
					return;
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, click);
				player.swing(InteractionHand.MAIN_HAND);
				timer = 0;
				stage = Stage.WAIT_SLEEP;
			}
			case WAIT_SLEEP -> {
				if (player.isSleeping()) {
					timer = 0;
					stage = Stage.SLEEPING;
				} else if (++timer > 40) {
					fail("Couldn't sleep (monsters nearby, or it isn't night yet).");
				}
			}
			case SLEEPING -> {
				timer++;
				if (!player.isSleeping()) {
					finalMessage = Bedtime.night(level) ? "Woke up; still night." : "Slept through the night.";
					stage = Stage.DONE;
					return;
				}
				if (othersOnline()) {
					// Stay in bed all night; the game gets us up at dawn. Safety net: if it's day on our
					// side and we're still lying here 10 s later, get up.
					if (Bedtime.night(level))
						timer = 0;
					else if (timer > 200) {
						wakeUp();
						finalMessage = "Morning: got out of bed.";
						stage = Stage.DONE;
					}
					return;
				}
				if (timer > 2400) {
					wakeUp();
					fail("Couldn't skip the night (not enough players sleeping?).");
				}
			}
			default -> {
			}
		}
	}

	/** Gets out of bed like the "Leave Bed" button (STOP_SLEEPING command packet). */
	private static void wakeUp() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null && p.isSleeping())
			p.connection.send(new ServerboundPlayerCommandPacket(p, ServerboundPlayerCommandPacket.Action.STOP_SLEEPING));
	}

	/** Ends the attempt as failed with a reason. */
	private static void fail(String why) {
		failed = true;
		finalMessage = why;
		stage = Stage.DONE;
	}
}
