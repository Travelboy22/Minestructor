package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalGetToBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.function.Predicate;

/**
 * Walks to a block (chest, furnace, crafting table...), turns smoothly to a visible part of it,
 * right-clicks it like a player and waits for its window to open.
 *
 * <h2>How</h2>
 * A small state machine, ticked by its owner (RestockTrip, SmeltJob, CraftJob, DepositTrip...):
 * <ol>
 *   <li><b>WALKING</b>: Baritone paths with {@code GoalGetToBlock(pos)} (stand next to the
 *       block). When Baritone stops (or after 1600 ticks), the eye must be within 4.4 blocks of
 *       the block centre (inside vanilla's ~4.5 interaction range) and some point of the block must
 *       be visible ({@link BlockPlacer#visibleHit}); otherwise the visit fails with a readable
 *       reason.</li>
 *   <li><b>TURNING</b>: {@link SmoothLook#aim} at the visible hit point. When on target and the
 *       player has no screen of their own open ({@link UserActivity}), send {@code useItemOn}
 *       with that exact hit result and swing the arm.</li>
 *   <li><b>OPENING</b>: wait up to 60 ticks for a container whose menu satisfies {@link #expect}
 *       (e.g. {@code m instanceof ChestMenu}); then wait 5 more ticks so the slot contents arrive
 *       from the server before anyone reads them.</li>
 *   <li><b>OPEN</b> / <b>FAILED</b>: terminal; the owner reads the window or the failure text.</li>
 * </ol>
 *
 * <h2>Interruptions</h2>
 * While {@link Guardian#active()} (fighting/fleeing) the visit does nothing. Guardian bumps an
 * "epoch" counter whenever it releases control; if the epoch changed since this visit last looked,
 * the player may be somewhere else entirely, so the visit closes any window and starts walking
 * again. This epoch pattern is used by every job.
 */
final class BlockVisit {
	/** Visit progress; see the class comment for what each phase does. */
	enum Phase {
		WALKING, TURNING, OPENING, OPEN, FAILED
	}

	/** The block being visited. */
	final BlockPos pos;
	/** Human name for status/failure text ("chest", "furnace", "crafting table"). */
	private final String what;
	/** Which window counts as "opened the right thing" (guards against a different menu opening). */
	private final Predicate<AbstractContainerMenu> expect;
	private final SmoothLook look = new SmoothLook();
	private Phase phase = Phase.WALKING;
	private int timer = 0;
	/** The exact face/point that will be right-clicked (computed once the player stops walking). */
	private @Nullable BlockHitResult click;
	private String failure = "";
	/** Guardian epoch when last checked; a change means a fight/escape happened and we must re-walk. */
	private int epochSeen = Guardian.epoch();
	/** Bumped when a job stops the walk for a moment (to shut a gate behind it); walks re-plan when it changes. */
	private static int pauses = 0;
	private int pausesSeen = pauses;

	/** A job stopped Baritone for a moment (to shut a gate): any visit still walking or turning plans its walk again. */
	static void paused() {
		pauses++;
	}

	/** How many such pauses so far (other walkers compare it to know when to plan their walk again). */
	static int pauses() {
		return pauses;
	}

	BlockVisit(BlockPos pos, String what, Predicate<AbstractContainerMenu> expect) {
		this.pos = pos.immutable();
		this.what = what;
		this.expect = expect;
		walk();
	}

	/** (Re)starts walking: cancels any Baritone activity and paths next to the block. */
	private void walk() {
		IBaritone b = baritone();
		b.getPathingBehavior().cancelEverything();
		b.getCustomGoalProcess().setGoalAndPath(new GoalGetToBlock(this.pos));
		phase = Phase.WALKING;
		timer = 0;
	}

	Phase phase() {
		return phase;
	}

	boolean isOpen() {
		return phase == Phase.OPEN;
	}

	boolean isFailed() {
		return phase == Phase.FAILED;
	}

	boolean isDone() {
		return phase == Phase.OPEN || phase == Phase.FAILED;
	}

	String failure() {
		return failure;
	}

	/** One-line status for the sidebar, e.g. "Walking to the chest at 10, 64, -3". */
	String activity() {
		String at = "the " + what + " at " + BlockPlacer.fmt(pos);
		return switch (phase) {
			case WALKING -> "Walking to " + at;
			case TURNING -> UserActivity.screenOpen() ? UserActivity.waitingText() + " before opening " + at : "Opening " + at;
			case OPENING -> "Opening " + at;
			case OPEN -> "Using " + at;
			case FAILED -> failure;
		};
	}

	/** Advances the visit by one tick. Owners call this every tick until {@link #isDone()}. */
	void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || mc.gameMode == null) {
			fail("Left the world");
			return;
		}
		if (Guardian.active())
			return; // a fight or escape is going on; carry on afterwards
		if (pausesSeen != pauses) {
			pausesSeen = pauses;
			if (phase == Phase.WALKING || phase == Phase.TURNING) {
				walk();
				return;
			}
		}
		if (epochSeen != Guardian.epoch()) {
			// We were interrupted by a fight or escape and may be somewhere else now: start again.
			epochSeen = Guardian.epoch();
			if (phase != Phase.FAILED) {
				close();
				walk();
				return;
			}
		}
		switch (phase) {
			case WALKING -> {
				timer++;
				boolean walking = baritone().getCustomGoalProcess().isActive();
				if (walking && timer < 1600)
					return;
				if (walking)
					baritone().getPathingBehavior().cancelEverything();
				if (player.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) > 4.4) {
					fail("Couldn't reach the " + what + " at " + BlockPlacer.fmt(pos));
					return;
				}
				BlockHitResult seen = BlockPlacer.visibleHit(level, player, pos);
				if (seen == null) {
					fail("Couldn't see the " + what + " at " + BlockPlacer.fmt(pos) + " to open it");
					return;
				}
				click = seen;
				look.aim(player, seen.getLocation());
				phase = Phase.TURNING;
				timer = 0;
			}
			case TURNING -> {
				if (look.step(player) && click != null) {
					look.hold(player);
					if (UserActivity.screenOpen())
						return; // don't open a window over the chat or a menu you're using; wait for you to close it
					mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, click);
					player.swing(InteractionHand.MAIN_HAND);
					phase = Phase.OPENING;
					timer = 0;
				}
			}
			case OPENING -> {
				AbstractContainerMenu m = player.containerMenu;
				if (m.containerId != 0 && expect.test(m)) {
					if (++timer >= 5) // let the contents arrive from the server
						phase = Phase.OPEN;
				} else if (++timer > 60) {
					fail("Couldn't open the " + what + " at " + BlockPlacer.fmt(pos) + " (is something on top of it?)");
				}
			}
			default -> {
			}
		}
	}

	/** Closes whatever container window is open (no-op when only the player inventory is "open"). */
	static void close() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null && p.containerMenu.containerId != 0)
			p.closeContainer();
	}

	/** Stops walking and closes any window; used when the owning job is cancelled. */
	void cancel() {
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		close();
	}

	/** Ends the visit with a human-readable reason (shown in the sidebar / chat by the owner). */
	private void fail(String why) {
		phase = Phase.FAILED;
		failure = why;
	}

	/** The primary (local player's) Baritone instance. */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
