package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

import net.travelboy.minestructor.MinestructorMod;

/**
 * Two small movement safeguards while the bot works.
 *
 * <h2>Auto-jump off</h2>
 * Vanilla's "Auto-Jump" option makes the client jump by itself whenever the player walks into a
 * step. The placer's fine positioning (it holds the movement keys for a few ticks to shuffle onto
 * the exact spot) and Baritone both steer the player into stair steps and block edges all the time,
 * so with auto-jump on the bot hops at random: off the edge of a roof, or right before a click. While
 * any Minestructor job runs it's switched off; the player's own setting comes back afterwards.
 *
 * <h2>Fall log</h2>
 * The log never recorded movement, so a fall couldn't be traced afterwards. Now every landing after
 * a fall of more than 2.5 blocks is logged ("Minestructor fell ...") with where, how far, and what
 * the bot was doing (the build/project activity line and Baritone's state).
 *
 * <h2>Why</h2>
 * Test feedback: "it walked off a stair, hurt itself from fall damage, and placed a stair
 * incorrectly"; "it jumped, placed a stair in the wrong place and kept going". See also
 * {@link BlockPlacer}'s settle check before every click.
 *
 * <h2>Porting notes</h2>
 * {@code Options#autoJump()} (an {@code OptionInstance<Boolean>}), {@code Entity#fallDistance},
 * {@code onGround()}.
 */
final class MovementSafety {
	private static boolean overriding = false;
	private static boolean savedAutoJump = false;
	private static double maxFall = 0;
	private static double fallStartY = 0;

	private MovementSafety() {
	}

	/** Called every client tick. */
	static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		boolean working = p != null && (ProjectController.isRunning() || BuildController.isRunning() || SurvivalController.isRunning());
		try {
			if (working && !overriding) {
				savedAutoJump = mc.options.autoJump().get();
				overriding = true;
				if (savedAutoJump)
					mc.options.autoJump().set(false);
			} else if (!working && overriding) {
				overriding = false;
				if (savedAutoJump)
					mc.options.autoJump().set(true);
			} else if (working && mc.options.autoJump().get()) {
				savedAutoJump = true; // switched on again by hand mid-job: honour it afterwards, keep it off now
				mc.options.autoJump().set(false);
			}
		} catch (Throwable ignored) {
		}
		if (p == null || !working)
			return;
		double fall = p.fallDistance;
		if (fall > 0.01) {
			if (maxFall <= 0.01)
				fallStartY = p.getY() + fall;
			maxFall = Math.max(maxFall, fall);
		} else if (maxFall > 0.01) {
			if (maxFall > 2.5 && p.onGround()) {
				String doing = ProjectController.isRunning() ? ProjectController.activity() : BuildController.isRunning() ? BuildController.activity() : SurvivalController.activity();
				MinestructorMod.LOGGER.info("Minestructor fell {} blocks (from y {} to {}) at {} while: {} [placer {}]", String.format("%.1f", maxFall), String.format("%.1f", fallStartY),
						String.format("%.1f", p.getY()), BlockPlacer.fmt(p.blockPosition()), doing, BlockPlacer.debugState());
			}
			maxFall = 0;
		}
	}
}
