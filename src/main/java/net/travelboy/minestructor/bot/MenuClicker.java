package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Clicks in an open container window at a steady, human pace, from a queue. Also holds the
 * inventory helpers the survival jobs share.
 *
 * <h2>Why a queue</h2>
 * Sending many container clicks in one tick looks robotic, can desync the client's view of the
 * window, and on some servers trips rate limits. Jobs therefore PLAN a set of clicks (for example
 * "move 37 iron ingots into the furnace input") and this class performs them one per few ticks
 * ({@link BotConfig#inventoryMoveDelayTicks}, minimum 2). "Quick" clicks, used when dealing out
 * single items with right-clicks, follow 1 tick apart so dealing doesn't take forever.
 *
 * <h2>Safety</h2>
 * The queue is bound to the container id that was open when the first click was queued
 * ({@link #boundId}). If that window closes or a different one opens, the queue is dropped
 * instead of clicking into the wrong window (which could throw items around in a chest the player
 * opened themselves). After the last click a short {@link #settle} delay lets the server's slot
 * updates arrive before the job reads the window contents again.
 *
 * <h2>Click vocabulary (vanilla container semantics)</h2>
 * <ul>
 *   <li>PICKUP button 0 (left click): pick up a whole stack / put down everything held / swap.</li>
 *   <li>PICKUP button 1 (right click): with an empty cursor picks up half (rounded up); while
 *       holding a stack puts down exactly one item.</li>
 *   <li>QUICK_MOVE (shift click): moves the stack to the "other side" of the window.</li>
 *   <li>SWAP with button = hotbar index: swaps a slot with that hotbar slot (number keys).</li>
 * </ul>
 *
 * <h2>Porting notes</h2>
 * In 26.1 the click types enum is {@code ContainerInput} (formerly {@code ClickType}) and the call
 * is {@code MultiPlayerGameMode#handleContainerInput} (formerly {@code handleInventoryMouseClick}).
 * Player inventory indices: 0-8 hotbar, 9-35 main, then armour/offhand (excluded everywhere here
 * by checking {@code < Inventory.INVENTORY_SIZE}).
 */
final class MenuClicker {
	/** {@code quick}: a quick follow-up click (dealing out single items), done a tick after the last. */
	private record Click(int slot, int button, ContainerInput input, boolean quick) {
	}

	/** Pending clicks, performed front to back. */
	private final Deque<Click> queue = new ArrayDeque<>();
	/** Ticks since the last click (compared against the per-click delay). */
	private int timer = 0;
	/** Ticks to wait after the final click before reporting {@link #idle()}, so the server's updates arrive. */
	private int settle = 0;
	/** The window the queued clicks are meant for; if it closes, they're dropped (never clicked into another window). */
	private int boundId = -1;

	/** Queues a click; the first click of a batch binds the queue to the currently open window. */
	private void add(Click c) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (queue.isEmpty())
			boundId = p != null ? p.containerMenu.containerId : -1;
		queue.add(c);
	}

	/** True when there is nothing queued and the post-click settle time has passed. */
	boolean idle() {
		return queue.isEmpty() && settle <= 0;
	}

	/** Drops all queued clicks (used on cancel, window change, or leaving the world). */
	void clear() {
		queue.clear();
		settle = 0;
	}

	/** Left-click a slot (pick up / put down / swap the whole stack). */
	void pickup(int slot) {
		add(new Click(slot, 0, ContainerInput.PICKUP, false));
	}

	/** Right-click with nothing held: picks up half the stack (rounded up). */
	void pickupHalf(int slot) {
		add(new Click(slot, 1, ContainerInput.PICKUP, false));
	}

	/** Right-click while holding a stack: puts one item down. Several in a row go quickly. */
	void placeOne(int slot) {
		add(new Click(slot, 1, ContainerInput.PICKUP, true));
	}

	/** Shift-click a slot (move its stack to the other side of the window, or craft-all on a result slot). */
	void quickMove(int slot) {
		add(new Click(slot, 0, ContainerInput.QUICK_MOVE, false));
	}

	/**
	 * Runs at most one click this tick. Must be called every tick by the owning job while it waits
	 * for {@link #idle()}.
	 */
	void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.gameMode == null) {
			clear();
			return;
		}
		if (queue.isEmpty()) {
			if (settle > 0)
				settle--;
			return;
		}
		if (player.containerMenu.containerId != boundId) {
			clear(); // the window closed (or changed): never click into a different one
			return;
		}
		Click next = queue.peek();
		int delay = next.quick() ? 1 : Math.max(2, BotConfig.inventoryMoveDelayTicks);
		if (++timer < delay)
			return;
		timer = 0;
		Click c = queue.poll();
		AbstractContainerMenu menu = player.containerMenu;
		if (c.slot() >= 0 && c.slot() < menu.slots.size())
			mc.gameMode.handleContainerInput(menu.containerId, c.slot(), c.button(), c.input(), player);
		if (queue.isEmpty())
			settle = 3; // give the server a moment before anyone reads the result
	}

	/**
	 * Queues clicks that move exactly {@code n} of {@code item} from the player's inventory into
	 * menu slot {@code target}, using as few clicks as possible. Source stacks are taken from the
	 * main inventory first and the hotbar last (so the player's hotbar is disturbed least).
	 * <p>
	 * For each source stack (count {@code c}, wanting {@code m} of it, leaving {@code r = c - m}):
	 * <ul>
	 *   <li>{@code r == 0}: whole stack, 2 clicks (pick up, put down).</li>
	 *   <li>{@code m == ceil(c/2)}: right-click picks up exactly that half, then put down: 2 clicks.</li>
	 *   <li>{@code m <= r}: pick up, deal {@code m} singles into the target, put the rest back.</li>
	 *   <li>otherwise (few to keep): pick up, deal the {@code r} extra into an empty "aside" slot,
	 *       then drop everything still held into the target. Falls back to dealing {@code m} singles
	 *       if there is no free slot.</li>
	 * </ul>
	 * The plan is computed from the slot contents NOW; callers must not plan two transfers into the
	 * same target before the first has been clicked (the space calculation would be stale).
	 *
	 * @return how many items were planned (may be less than {@code n} if the target has less room or
	 *         the player has fewer items; 0 if the target holds a different item)
	 */
	int planTransfer(AbstractContainerMenu menu, Inventory inv, Item item, int target, int n) {
		Slot to = menu.getSlot(target);
		ItemStack existing = to.getItem();
		int space;
		if (existing.isEmpty())
			space = Math.min(to.getMaxStackSize(), item.getDefaultMaxStackSize());
		else if (existing.is(item))
			space = Math.min(to.getMaxStackSize(existing), existing.getMaxStackSize()) - existing.getCount();
		else
			return 0;
		int remaining = Math.min(n, space);
		int planned = 0;
		List<Integer> usedAside = new ArrayList<>();
		for (int menuSlot : playerSlots(menu, inv, item)) {
			if (remaining <= 0)
				break;
			int count = menu.getSlot(menuSlot).getItem().getCount();
			int move = Math.min(count, remaining);
			int leftover = count - move;
			if (leftover == 0) {
				pickup(menuSlot); // whole stack
				pickup(target);
			} else if (move == (count + 1) / 2) {
				pickupHalf(menuSlot); // exactly half
				pickup(target);
			} else if (move <= leftover) {
				pickup(menuSlot); // deal out the few wanted, put the rest back
				for (int i = 0; i < move; i++)
					placeOne(target);
				pickup(menuSlot);
			} else {
				int aside = emptyPlayerSlot(menu, inv, usedAside);
				pickup(menuSlot);
				if (aside >= 0) {
					// Deal the few extra into a spare slot, then drop the rest in the target at once.
					usedAside.add(aside);
					for (int i = 0; i < leftover; i++)
						placeOne(aside);
					pickup(target);
				} else {
					for (int i = 0; i < move; i++)
						placeOne(target);
					pickup(menuSlot);
				}
			}
			remaining -= move;
			planned += move;
		}
		return planned;
	}

	/** An empty main-inventory slot (not hotbar) in the open window that isn't already in {@code exclude}, or -1. */
	private static int emptyPlayerSlot(AbstractContainerMenu menu, Inventory inv, List<Integer> exclude) {
		for (int i = 0; i < menu.slots.size(); i++) {
			Slot s = menu.slots.get(i);
			if (s.container == inv && s.getContainerSlot() >= 9 && s.getContainerSlot() < Inventory.INVENTORY_SIZE && s.getItem().isEmpty() && !exclude.contains(i))
				return i;
		}
		return -1;
	}

	/**
	 * Menu slot indices showing the player's own inventory that hold {@code item}: main inventory
	 * first, then the hotbar. Armour and offhand slots are skipped. Note these are MENU indices (what
	 * clicks use), which differ from player-inventory indices and from window to window.
	 */
	static List<Integer> playerSlots(AbstractContainerMenu menu, Inventory inv, Item item) {
		List<Integer> main = new ArrayList<>(), hotbar = new ArrayList<>();
		for (int i = 0; i < menu.slots.size(); i++) {
			Slot s = menu.slots.get(i);
			if (s.container != inv || !s.getItem().is(item))
				continue;
			int idx = s.getContainerSlot();
			if (idx >= Inventory.INVENTORY_SIZE)
				continue; // armour / offhand
			if (idx < 9)
				hotbar.add(i);
			else
				main.add(i);
		}
		main.addAll(hotbar);
		return main;
	}

	// ------------------------------------------------------------------ inventory helpers

	/** How many of {@code item} the player carries (hotbar + main inventory, not armour/offhand). */
	static int count(LocalPlayer player, Item item) {
		Inventory inv = player.getInventory();
		int n = 0;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.is(item))
				n += s.getCount();
		}
		return n;
	}

	/** Everything the player carries, item to total count (hotbar + main inventory). */
	static Map<Item, Integer> counts(LocalPlayer player) {
		Map<Item, Integer> out = new HashMap<>();
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty())
				out.merge(s.getItem(), s.getCount(), Integer::sum);
		}
		return out;
	}

	/**
	 * Throws a whole inventory stack on the ground (Q-drop from the inventory screen's slot), like a
	 * player making room. {@code invIndex} is the {@link Inventory} index (0-8 hotbar, 9-35 main).
	 * Only valid while no other container is open.
	 */
	static void dropStack(LocalPlayer player, int invIndex) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode == null || player.containerMenu != player.inventoryMenu)
			return;
		int menuSlot = invIndex < 9 ? 36 + invIndex : invIndex;
		mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, menuSlot, 1, ContainerInput.THROW, player);
	}

	/** Number of empty hotbar + main inventory slots. */
	static int freeSlots(LocalPlayer player) {
		Inventory inv = player.getInventory();
		int n = 0;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).isEmpty())
				n++;
		return n;
	}

	/**
	 * Puts {@code item} in the main hand. Prefers a hotbar copy (just changes the selected slot);
	 * otherwise swaps it from the main inventory into a suitable hotbar slot with a SWAP click on the
	 * player's own inventory menu (container id 0).
	 * <p>
	 * The SWAP click is only accepted by the server when no other container is open, so callers use
	 * this while no window is open.
	 *
	 * @return false if the player has no such item (or there is no game mode yet)
	 */
	static boolean selectItem(LocalPlayer player, Item item) {
		Minecraft mc = Minecraft.getInstance();
		Inventory inv = player.getInventory();
		int slot = -1;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(item)) {
				slot = i;
				if (Inventory.isHotbarSlot(i))
					break;
			}
		if (slot < 0 || mc.gameMode == null)
			return false;
		if (Inventory.isHotbarSlot(slot)) {
			inv.setSelectedSlot(slot);
			return true;
		}
		return Hotbar.bringAndSelect(player, slot); // Hotbar rotation
	}

	/** Puts the first carried stack matching {@code test} in the main hand (see {@link #selectItem}). */
	static boolean selectMatching(LocalPlayer player, java.util.function.Predicate<ItemStack> test) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (test.test(inv.getItem(i)))
				return selectItem(player, inv.getItem(i).getItem());
		return false;
	}

	/**
	 * What the inventory gained since the snapshot {@code before} (taken with {@link #counts}).
	 * Only increases are reported. Jobs use this to deposit exactly what they collected (harvest,
	 * crafted items, mined ore) without touching what the player was already carrying.
	 */
	static Map<Item, Integer> gainedSince(LocalPlayer player, Map<Item, Integer> before) {
		Map<Item, Integer> out = new HashMap<>();
		for (Map.Entry<Item, Integer> e : counts(player).entrySet()) {
			int gained = e.getValue() - before.getOrDefault(e.getKey(), 0);
			if (gained > 0)
				out.put(e.getKey(), gained);
		}
		return out;
	}
}
