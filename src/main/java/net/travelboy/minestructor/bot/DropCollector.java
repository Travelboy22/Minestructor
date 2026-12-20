package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.AABB;

import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Walks over nearby dropped items to pick them up, after breaking blocks or killing an animal.
 * <p>
 * Breaking a block a few blocks away leaves its drop out of pickup range (about 1 block around the
 * player), so gathering jobs call this afterwards. It repeatedly paths onto the nearest wanted
 * {@code ItemEntity} inside {@code area} (Baritone {@code GoalBlock}), until none are left, the
 * inventory is full, or the time runs out. {@code wanted == null} collects everything.
 */
final class DropCollector {
	private final AABB area;
	private final @Nullable Set<Item> wanted;
	private final int maxTicks;
	private int ticks = 0;
	private @Nullable ItemEntity chasing;
	private int epochSeen = Guardian.epoch();
	private boolean done = false;
	/** Items Baritone couldn't get to (entity ids), left alone for the rest of this pickup. */
	private final Set<Integer> unreachable = new HashSet<>();

	/**
	 * @param area     where to look for drops
	 * @param wanted   the items worth walking to (null = everything)
	 * @param maxTicks give up after this many ticks (20 per second)
	 */
	DropCollector(AABB area, @Nullable Set<Item> wanted, int maxTicks) {
		this.area = area;
		this.wanted = wanted;
		this.maxTicks = maxTicks;
	}

	/** True once finished (nothing left, inventory full, time up, or cancelled). */
	boolean isDone() {
		return done;
	}

	/** Stops (cancels Baritone if still walking). */
	void cancel() {
		if (!done)
			try {
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		done = true;
	}

	/**
	 * One tick; returns true when finished. Waits while {@link Guardian} fights (after a fight it
	 * re-targets). Re-paths every 3 seconds to the nearest wanted drop (drops slide and get pushed).
	 */
	/** Baritone was stopped for a moment (a gate shut behind): pick the next item afresh, not "unreachable". */
	void paused() {
		chasing = null;
	}

	boolean tick() {
		if (done)
			return true;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || ++ticks > maxTicks || MenuClicker.freeSlots(player) == 0) {
			cancel();
			return true;
		}
		if (Guardian.active())
			return false;
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			chasing = null;
		}
		var goal = BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess();
		// Baritone stopped without getting there (a ledge, water, a hole): skip
		// that item instead of re-targeting it every tick until the time runs out.
		if (chasing != null && chasing.isAlive() && !goal.isActive() && chasing.distanceTo(player) > 1.5)
			unreachable.add(chasing.getId());
		if (chasing != null && (!chasing.isAlive() || chasing.distanceTo(player) < 1.0 || unreachable.contains(chasing.getId())))
			chasing = null;
		if (chasing != null && goal.isActive() && ticks % 60 != 0)
			return false;
		List<ItemEntity> items = mc.level.getEntitiesOfClass(ItemEntity.class, area,
				e -> e.isAlive() && !unreachable.contains(e.getId()) && (wanted == null || wanted.contains(e.getItem().getItem())));
		if (items.isEmpty()) {
			cancel();
			return true;
		}
		items.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
		chasing = items.get(0);
		goal.setGoalAndPath(new GoalBlock(chasing.blockPosition()));
		return false;
	}
}
