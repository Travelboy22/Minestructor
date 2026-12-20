package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Puts items away in the base chests. Used by survival jobs to store harvests, ore, smelted and
 * crafted items.
 *
 * <h2>Route</h2>
 * Planned once at construction from remembered contents: chests that already hold one of the items
 * first (keeps storage tidy), then chests with free slots (estimated from remembered stacks vs 27/54
 * capacity), then chests never looked in; each group nearest first. Chests known to be full of
 * other things are skipped.
 *
 * <h2>Moving items</h2>
 * Only the amounts given are stored, never more than the player carries (so the player's own items
 * stay put). Each move is either a shift-click of a whole stack (when the stack is no larger than
 * what's left to store) or an exact {@link MenuClicker#planTransfer} into a matching/empty chest
 * slot. After each move the inventory count is compared with before: if nothing moved, the chest is
 * full and the trip moves on. Contents are remembered when leaving each chest.
 *
 * <h2>Usage</h2>
 * Instance-based (unlike RestockTrip): {@code new DepositTrip(items)}, then {@link #tick()} until
 * {@link #isDone()}; read {@link #stored()} and {@link #problems()}.
 */
final class DepositTrip {
	/** Items still to store (capped at what the player had when the trip was created). */
	private final Map<Item, Integer> toStore = new LinkedHashMap<>();
	/** Chests still to try, in order. */
	private final Deque<BlockPos> route = new ArrayDeque<>();
	private final MenuClicker clicker = new MenuClicker();
	private final List<String> problems = new ArrayList<>();
	/** The chest currently being walked to / used. */
	private @Nullable BlockVisit visit;
	/** The item moved by the last click batch, and how many the player had before it (to measure the move). */
	private @Nullable Item moving;
	private int movingBefore = 0;
	private int stored = 0;
	private boolean done = false;

	/** Plans a deposit of up to these amounts. Finishes immediately (with a problem line) if there are no base chests. */
	DepositTrip(Map<Item, Integer> items) {
		LocalPlayer player = Minecraft.getInstance().player;
		for (Map.Entry<Item, Integer> e : items.entrySet()) {
			int have = player == null ? 0 : MenuClicker.count(player, e.getKey());
			int n = Math.min(have, e.getValue());
			if (n > 0)
				toStore.put(e.getKey(), n);
		}
		planRoute();
		done = toStore.isEmpty();
		if (!done && route.isEmpty()) {
			problems.add("There are no base chests to put things in; kept them in your inventory");
			done = true;
		}
	}

	boolean isDone() {
		return done;
	}

	int stored() {
		return stored;
	}

	List<String> problems() {
		return problems;
	}

	String activity() {
		if (visit == null)
			return "Putting things away";
		return visit.isOpen() ? "Putting things in the chest at " + BlockPlacer.fmt(visit.pos) : visit.activity();
	}

	/** Stops the trip (stops walking, closes the chest). */
	void cancel() {
		if (visit != null)
			visit.cancel();
		clicker.clear();
		done = true;
	}

	/** Orders the base chests: same item first, then roomy, then unknown (see class comment). */
	private void planRoute() {
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		LocalPlayer player = mc.player;
		BlockPos feet = player != null ? player.blockPosition() : BlockPos.ZERO;
		List<BlockPos> same = new ArrayList<>(), roomy = new ArrayList<>(), unknown = new ArrayList<>();
		for (BlockPos p : BaseData.chests()) {
			Map<Item, Integer> known = BaseData.known(p);
			if (known == null) {
				unknown.add(p);
				continue;
			}
			boolean holdsSame = false;
			for (Item i : toStore.keySet())
				if (known.getOrDefault(i, 0) > 0)
					holdsSame = true;
			int used = 0;
			for (Map.Entry<Item, Integer> e : known.entrySet())
				used += (e.getValue() + e.getKey().getDefaultMaxStackSize() - 1) / Math.max(1, e.getKey().getDefaultMaxStackSize());
			int capacity = level != null ? capacity(level, p) : 27;
			if (holdsSame)
				same.add(p);
			else if (used < capacity)
				roomy.add(p);
		}
		Comparator<BlockPos> near = Comparator.comparingDouble(p -> p.distSqr(feet));
		same.sort(near);
		roomy.sort(near);
		unknown.sort(near);
		route.addAll(same);
		route.addAll(roomy);
		route.addAll(unknown);
	}

	/** Slot capacity: 54 for a double chest, otherwise 27 (chest or barrel). */
	private static int capacity(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return s.getBlock() instanceof ChestBlock && s.getValue(ChestBlock.TYPE) != ChestType.SINGLE ? 54 : 27;
	}

	/** Advances the trip by one tick. */
	void tick() {
		if (done)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) {
			done = true;
			return;
		}
		toStore.entrySet().removeIf(e -> e.getValue() <= 0 || MenuClicker.count(player, e.getKey()) == 0);
		if (visit == null) {
			if (toStore.isEmpty()) {
				done = true;
				return;
			}
			BlockPos next = route.poll();
			if (next == null) {
				int left = 0;
				for (int n : toStore.values())
					left += n;
				problems.add("The base chests are full; kept " + left + " item" + (left == 1 ? "" : "s") + " in your inventory");
				done = true;
				return;
			}
			visit = new BlockVisit(next, "chest", m -> m instanceof ChestMenu);
			return;
		}
		visit.tick();
		if (visit.isFailed()) {
			problems.add(visit.failure());
			visit = null;
			return;
		}
		if (!visit.isOpen())
			return;
		if (!(player.containerMenu instanceof ChestMenu menu)) {
			visit = null;
			return;
		}
		clicker.tick();
		if (!clicker.idle())
			return;

		// Check how the last move went.
		if (moving != null) {
			int now = MenuClicker.count(player, moving);
			int moved = movingBefore - now;
			if (moved > 0) {
				stored += moved;
				toStore.merge(moving, -moved, Integer::sum);
			}
			Item was = moving;
			moving = null;
			if (moved <= 0) {
				// This chest has no room left for it.
				finishChest(player, menu);
				return;
			}
			if (toStore.getOrDefault(was, 0) <= 0)
				toStore.remove(was);
		}

		// Next stack to move.
		for (Map.Entry<Item, Integer> e : toStore.entrySet()) {
			Item item = e.getKey();
			int want = e.getValue();
			List<Integer> slots = MenuClicker.playerSlots(menu, player.getInventory(), item);
			if (slots.isEmpty())
				continue;
			int slot = slots.get(0);
			int count = menu.getSlot(slot).getItem().getCount();
			moving = item;
			movingBefore = MenuClicker.count(player, item);
			if (count <= want) {
				clicker.quickMove(slot);
			} else {
				int target = chestSlotFor(menu, item);
				if (target < 0) {
					moving = null;
					finishChest(player, menu);
					return;
				}
				clicker.planTransfer(menu, player.getInventory(), item, target, want);
			}
			return;
		}
		finishChest(player, menu);
	}

	/** A chest slot that can take more of {@code item}: a part-full stack of it, else an empty slot. */
	private static int chestSlotFor(ChestMenu menu, Item item) {
		int slots = menu.getRowCount() * 9;
		int empty = -1;
		for (int i = 0; i < slots; i++) {
			Slot s = menu.getSlot(i);
			ItemStack st = s.getItem();
			if (st.is(item) && st.getCount() < st.getMaxStackSize())
				return i;
			if (st.isEmpty() && empty < 0)
				empty = i;
		}
		return empty;
	}

	/** Remembers the chest's contents, closes it and moves on to the next chest. */
	private void finishChest(LocalPlayer player, ChestMenu menu) {
		if (visit != null)
			BaseData.remember(visit.pos, ContainerWatcher.read(menu));
		BlockVisit.close();
		visit = null;
	}
}
