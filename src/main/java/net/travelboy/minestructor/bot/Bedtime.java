package net.travelboy.minestructor.bot;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/**
 * When the bot can sleep, and when it has to leave for bed to be there right then.
 *
 * <h2>What</h2>
 * In vanilla a bed works from day time 12542 to 23459 (the evening dusk to just before sunrise), or
 * any time during a thunderstorm. {@link #canSleepNow} checks that; {@link #ticksUntilSleep} says how
 * long until the window opens; {@link #travelTicks} estimates the walk to the bed from where the bot
 * is (sideways and up/down distance, with detours and a safety margin); and {@link #timeToHeadHome}
 * says "leave now" when the walk would take about as long as the time left.
 *
 * <h2>Why</h2>
 * Feature request: "make it absolutely prioritize sleep; look at how close it is to night, judge how
 * long it'll take to get to a bed, and get there the moment it can sleep". The bot used to notice the
 * night only once it was dark, wherever it was (deep in the mine, out at the far crafting table), and
 * then walked home through the mobs; one such walk got it killed.
 *
 * <h2>Porting notes</h2>
 * {@code Level#getOverworldClockTime()} (26.1's name for the day time) and {@code isThundering()}.
 */
final class Bedtime {
	/** First and last day time (0-23999) a bed can be used in clear weather. */
	static final int SLEEP_FROM = 12542, SLEEP_TO = 23459;
	/**
	 * Extra time to be in bed early: a fight on the way, a slow path. (log watch: it stood by the bed 40-58 s every
	 * night, about 3 minutes in a half hour of building): 30 s was on top of the walk estimate's own 10 s and its 30%
	 * detour allowance. Now 8 s. Arriving a little late costs nothing: beds work from 12542, monsters only start
	 * spawning at about 13188 (over 30 s later).
	 */
	private static final int MARGIN = 100; // 5 s (was 8)
	/**
	 * Walking pace the estimate assumes, in blocks per second (Baritone walks and sprints in bursts). (log watch,
	 * 43 nights: from "start BED_WAIT" to "start SLEEP" took 34 s (median), and the heartbeat by the bed still read "can
	 * sleep in 25-32 s": it got there in a few seconds and stood ~25 s, about 18 minutes over the night, 4% of the time):
	 * 5 blocks a second, and 3 s (was 10) for doors, turning and getting into bed. It still arrives before beds work; a
	 * few seconds late would cost nothing either (monsters only from about 13188, over 30 s after 12542).
	 */
	private static final double PACE = 5.0;

	private Bedtime() {
	}

	/** The time of day, 0-23999. */
	static long timeOfDay(Level level) {
		return Math.floorMod(level.getOverworldClockTime(), 24000L);
	}

	/**
	 * (test feedback: "it started raining, it ran to the bed and couldn't sleep"): night by the clock. The game's
	 * {@code isDarkOutside()} is also true when rain darkens the sky in the middle of the day, so rain sent the bot to bed,
	 * and a bed can't be used then (only at night or in a thunderstorm).
	 */
	static boolean night(Level level) {
		long t = timeOfDay(level);
		return t >= SLEEP_FROM && t <= SLEEP_TO;
	}

	/** True if a bed can be used right now. */
	static boolean canSleepNow(Level level) {
		if (level.isThundering())
			return true;
		long t = timeOfDay(level);
		return t >= SLEEP_FROM && t <= SLEEP_TO;
	}

	/** Ticks until a bed can be used (0 when it already can). */
	static long ticksUntilSleep(Level level) {
		if (canSleepNow(level))
			return 0;
		long t = timeOfDay(level);
		return t < SLEEP_FROM ? SLEEP_FROM - t : 24000 - t + SLEEP_FROM;
	}

	/**
	 * Estimated ticks to walk from the player to the bed: sideways distance with 30% for detours,
	 * height difference at 1.5 blocks per block (stairs, ladders of dirt), at {@link #PACE}, plus 10 s
	 * for doors, turning and getting into bed.
	 */
	static int travelTicks(LocalPlayer player, BlockPos bed) {
		BlockPos p = player.blockPosition();
		double side = Math.sqrt(Math.pow(p.getX() - bed.getX(), 2) + Math.pow(p.getZ() - bed.getZ(), 2));
		double blocks = side * 1.3 + Math.abs(p.getY() - bed.getY()) * 1.5;
		return (int) (blocks / PACE * 20) + 60; // Was + 200
	}

	/** True when the bot should head for the bed now to be in it when sleeping becomes possible. */
	static boolean timeToHeadHome(Level level, LocalPlayer player, BlockPos bed) {
		return ticksUntilSleep(level) <= travelTicks(player, bed) + MARGIN;
	}

	/** "1m 20s" for chat. */
	static String fmt(long ticks) {
		long s = Math.max(0, ticks / 20);
		return s >= 60 ? (s / 60) + "m " + (s % 60) + "s" : s + "s";
	}
}
