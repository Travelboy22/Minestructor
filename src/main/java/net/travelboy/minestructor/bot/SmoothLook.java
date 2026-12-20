package net.travelboy.minestructor.bot;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

/**
 * Turns the player's camera gently and precisely: speeds up gradually, slows down as it gets
 * close, and finishes exactly on target (no stopping short).
 *
 * <h2>Why</h2>
 * Two hard requirements shape this class: (1) the user is sensitive to jittery or flashing motion,
 * so the camera must never snap or wobble during normal use, and (2) placements must be "legit":
 * the crosshair has to actually be on the face that gets clicked when the click is sent, because
 * the server receives the player's rotation and the click location together.
 *
 * <h2>How</h2>
 * Each instance is one "turn" owned by a job (BlockPlacer, BlockVisit, MineJob, FarmJob, ...).
 * <ul>
 *   <li>{@link #begin} turns toward a fixed yaw/pitch; {@link #aim} turns toward a world point.
 *       For a point, the target rotation is re-computed every tick from the CURRENT eye position
 *       ({@link #retarget}), so drift (still sliding after walking, stepping down a block, being
 *       pushed) is corrected and the turn still ends exactly on the point.</li>
 *   <li>{@link #step} moves the view along the straight line (in yaw/pitch space) toward the target.
 *       The speed ramps up by {@link #ACCEL} degrees/tick each tick (ease-in), is capped at
 *       {@link #MAX_STEP} (or the instance's own values), and near the end is limited to 38% of the remaining distance (ease-out,
 *       an exponential approach). It never overshoots because each step is clamped to the
 *       remaining distance.</li>
 *   <li>When within {@link #DONE} degrees the view is set exactly on target and step returns true.
 *       A safety cap of 60 ticks (3 s) also finishes the turn, in case the target keeps moving.</li>
 *   <li>{@link #hold} pins the view exactly on target; jobs call it on the tick they click so the
 *       rotation sent to the server matches the click.</li>
 * </ul>
 * Rotation is applied by setting {@code yRot}, {@code xRot} and the head rotation on the
 * LocalPlayer; the normal movement packet then carries it to the server. Yaw is accumulated
 * (not wrapped) so the camera never spins the long way around.
 *
 * <h2>Snap option</h2>
 * With the "Snap" camera mode ({@link BotConfig#snapTurns()}, opt-in, asked for by the user) every
 * {@link #step} jumps straight onto the target and reports done. The click still comes after the
 * jobs' usual hold ticks, so the server sees the final rotation before the click.
 *
 * <h2>Porting notes</h2>
 * Uses only {@code Entity#getYRot/setYRot/getXRot/setXRot}, {@code setYHeadRot} and
 * {@code getEyePosition()}; these names have been stable for many versions.
 * {@link PlacementPlanner#lookAt} converts a direction into Minecraft's yaw/pitch convention.
 */
public final class SmoothLook {
	/**
	 * Default tuning: top turning speed and acceleration per tick. Raised a little after testing
	 * (was 9 and 1.6, which felt sluggish, e.g. when lining up a hit on an animal); still eased in and
	 * out, so the motion stays smooth.
	 */
	private static final float MAX_STEP = 13f; // degrees per tick, at most
	private static final float ACCEL = 2.4f; // how quickly it speeds up
	/**
	 * (feature request: "can we speed up how fast its head turns by 35%"): every turn's top speed, acceleration
	 * and ease-out are 35% quicker (custom-speed turns too). Still eased in and out and never a snap, for the
	 * seizure-safety requirement; a 90-degree turn takes about 13 ticks instead of 17, a 180 about 18 instead of 24.
	 */
	static final float SPEEDUP = 1.6f; // ("it can turn its head a little faster"): 1.35 -> 1.6, still eased in and out
	/** Share of the remaining distance turned per tick near the end (ease-out); 0.38 as it used to. */
	private static final float EASE_OUT = 0.5f;
	/** The distance at which a turn snaps to done. */
	private static final float DONE = 0.25f; // close enough to snap

	/** This instance's top speed and acceleration (the defaults, or faster for following moving targets). */
	private final float maxStep, accel;

	/** A turn with the default (calm) speed. */
	public SmoothLook() {
		this(MAX_STEP, ACCEL);
	}

	/**
	 * A turn with its own speed, e.g. {@link HuntJob} tracking a running animal. Still eased in and
	 * out, never a snap.
	 *
	 * @param maxStep top speed in degrees per tick
	 * @param accel   speed gained per tick
	 */
	public SmoothLook(float maxStep, float accel) {
		this.maxStep = maxStep * SPEEDUP;
		this.accel = accel * SPEEDUP;
	}

	/** The world point being aimed at, or null when turning to a fixed rotation (see {@link #begin}). */
	private @Nullable Vec3 point;
	/** Current target rotation (recomputed every tick when aiming at a point). */
	private float targetYaw, targetPitch;
	/** Current turning speed in degrees per tick (ramps up from 0 by ACCEL each tick). */
	private float speed;
	/** Ticks since the turn started; used for the 60-tick safety finish. */
	private int ticks;

	/**
	 * Starts a turn toward a fixed rotation (used when there is no meaningful point, e.g. looking
	 * straight down). Resets speed so the turn eases in.
	 */
	public void begin(LocalPlayer player, float yaw, float pitch) {
		point = null;
		targetYaw = yaw;
		targetPitch = Mth.clamp(pitch, -90f, 90f);
		speed = 0;
		ticks = 0;
	}

	/**
	 * Starts a turn toward a point in the world. The rotation is recomputed from the eye position
	 * every tick until the turn completes, so the crosshair lands precisely on {@code at}.
	 * Calling this again with a new point restarts the ease-in.
	 */
	public void aim(LocalPlayer player, Vec3 at) {
		point = at;
		speed = 0;
		ticks = 0;
		retarget(player);
	}

	/**
	 * Moves the aim point without restarting the turn (keeps the current speed), for following a
	 * moving target such as an animal. Starts a normal {@link #aim} if nothing was being aimed at.
	 */
	public void follow(LocalPlayer player, Vec3 at) {
		if (point == null) {
			aim(player, at);
			return;
		}
		point = at;
		ticks = Math.min(ticks, 40); // a moving target may take longer; don't hit the 60-tick snap
		retarget(player);
	}

	/** The point currently aimed at, or null. Jobs use it to check what the crosshair should be on. */
	public @Nullable Vec3 point() {
		return point;
	}

	/** Recomputes the target rotation from the current eye position (no-op for fixed-rotation turns). */
	private void retarget(LocalPlayer player) {
		if (point == null)
			return;
		float[] r = PlacementPlanner.lookAt(player.getEyePosition(), point);
		targetYaw = r[0];
		targetPitch = Mth.clamp(r[1], -90f, 90f);
	}

	/** Degrees still to turn (the larger of the yaw and pitch differences). */
	public float remaining(LocalPlayer player) {
		retarget(player);
		return Math.max(Math.abs(Mth.wrapDegrees(targetYaw - player.getYRot())), Math.abs(targetPitch - player.getXRot()));
	}

	/**
	 * Advances the turn by one tick.
	 *
	 * @return true once the view is exactly on target (it has been snapped there with {@link #hold}),
	 *         false while still turning
	 */
	public boolean step(LocalPlayer player) {
		ticks++;
		if (BotConfig.snapTurns()) {
			hold(player); // "Snap" camera option: straight onto the target, no easing
			return true;
		}
		retarget(player);
		float dy = Mth.wrapDegrees(targetYaw - player.getYRot());
		float dp = targetPitch - player.getXRot();
		float dist = (float) Math.sqrt(dy * dy + dp * dp);
		if (dist <= DONE || ticks > 60) {
			hold(player);
			return true;
		}
		// Ease in (limited acceleration) and ease out (slow down near the end).
		float wanted = Math.min(maxStep, Math.max(0.6f * SPEEDUP, dist * EASE_OUT));
		speed = Math.min(wanted, speed + accel);
		float s = Math.min(speed, dist);
		float k = s / dist;
		player.setYRot(player.getYRot() + dy * k);
		player.setXRot(Mth.clamp(player.getXRot() + dp * k, -90f, 90f));
		player.setYHeadRot(player.getYRot());
		return false;
	}

	/**
	 * Puts the view exactly on target (re-aimed from the current eye position). Called on the tick of
	 * a click so the server sees the same rotation the click was computed for. The yaw is moved by the
	 * wrapped difference so it stays continuous with the current value.
	 */
	public void hold(LocalPlayer player) {
		retarget(player);
		player.setYRot(player.getYRot() + Mth.wrapDegrees(targetYaw - player.getYRot()));
		player.setXRot(targetPitch);
		player.setYHeadRot(player.getYRot());
	}
}
