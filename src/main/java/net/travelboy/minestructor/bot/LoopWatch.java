package net.travelboy.minestructor.bot;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Notices the bot walking round in a small circle without getting anywhere.
 *
 * <h2>What</h2>
 * {@link #feed} is called every tick with a progress number (blocks placed, say). Every 10 ticks it samples the
 * player's position; it reports a loop when, over the last 20 seconds, nothing progressed, the player never left a
 * 3-block-wide patch, and went up and down at least 4 times (or came back to the same spot over and over).
 *
 * <h2>Why</h2>
 * Test feedback: "Baritone was trying to walk past a block, but the block underneath was a stair, which
 * brought it down, then it went back up and looped again". The existing stuck checks only catch standing still
 * ("Baritone stopped moving for 15 seconds"); a bot stepping off a stair and climbing back on is always moving, so it
 * could circle for a minute or more. One instance per watcher (build rounds, the placer's walks).
 */
final class LoopWatch {
	private static final int EVERY = 10, WINDOW = 40; // 40 samples x 10 ticks = 20 s
	private final Deque<Vec3> samples = new ArrayDeque<>();
	private long lastProgress = Long.MIN_VALUE;
	private int tick = 0;

	/** Forgets everything (a new walk or round). */
	void reset() {
		samples.clear();
		lastProgress = Long.MIN_VALUE;
		tick = 0;
	}

	/** Feeds one tick; returns true (once, then resets) when the player is looping without progress. */
	boolean feed(LocalPlayer p, long progress) {
		if (progress != lastProgress) {
			lastProgress = progress;
			samples.clear();
		}
		if (++tick % EVERY != 0)
			return false;
		samples.addLast(p.position());
		if (samples.size() > WINDOW)
			samples.removeFirst();
		if (samples.size() < WINDOW)
			return false;
		double minX = 1e9, maxX = -1e9, minZ = 1e9, maxZ = -1e9;
		int turns = 0, lastDir = 0;
		Vec3 prev = null;
		for (Vec3 v : samples) {
			minX = Math.min(minX, v.x);
			maxX = Math.max(maxX, v.x);
			minZ = Math.min(minZ, v.z);
			maxZ = Math.max(maxZ, v.z);
			if (prev != null) {
				double dy = v.y - prev.y;
				int dir = dy > 0.3 ? 1 : dy < -0.3 ? -1 : 0;
				if (dir != 0 && dir != lastDir) {
					if (lastDir != 0)
						turns++;
					lastDir = dir;
				}
			}
			prev = v;
		}
		boolean small = maxX - minX <= 3 && maxZ - minZ <= 3;
		double moved = 0;
		prev = null;
		for (Vec3 v : samples) {
			if (prev != null)
				moved += v.distanceTo(prev);
			prev = v;
		}
		// Up and down repeatedly, or plenty of walking that stays on the same few blocks.
		if (small && (turns >= 4 || moved > 12)) {
			samples.clear();
			return true;
		}
		return false;
	}
}
