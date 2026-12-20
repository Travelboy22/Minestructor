package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Crafts a recipe by placing the ingredients in the grid by hand, for recipes that aren't in the
 * player's recipe book yet (project mode).
 *
 * <h2>Why</h2>
 * {@link CraftJob} uses recipe-book placement, which the server refuses for locked recipes. Vanilla
 * still lets anyone craft any recipe by putting items in the grid themselves (unless a server turns
 * on {@code doLimitedCrafting}), and that is what this does, with paced clicks
 * ({@link MenuClicker}).
 *
 * <h2>How</h2>
 * GATHER the ingredients from the base chests ({@link RestockTrip}) -> GO_TO_TABLE when the recipe
 * needs the 3x3 grid ({@link BlockVisit}); small recipes use the inventory's own 2x2 grid (no
 * screen needs to be open) -> CRAFT in rounds: each round puts {@code k} items into every used
 * cell (pick up a stack, right-click the cell k times, put the rest back), shift-clicks the result
 * (which crafts all k at once), then shift-clicks anything left in the grid back -> DONE.
 * {@code k} is capped at 16 per round and by the smallest stack available, so the click count
 * stays reasonable. Grid slots: crafting table result 0, cells 1..9; inventory result 0, cells 1..4.
 */
final class ManualCraftJob {
	private enum Stage {
		GATHER, GO_TO_TABLE, CRAFT, DONE
	}

	private enum Phase {
		FILL, TAKE, CLEAN
	}

	private static Stage stage = Stage.DONE;
	private static Phase phase = Phase.FILL;
	private static RecipeBank.@Nullable Craft recipe;
	private static int timesLeft;
	private static int made;
	private static int round;
	private static int resultBefore;
	private static int timer;
	private static int epochSeen;
	private static boolean table;
	private static @Nullable BlockVisit visit;
	private static final MenuClicker clicker = new MenuClicker();
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();

	private ManualCraftJob() {
	}

	/** True while a hand-craft is going on. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** How the last craft ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** Problems met (from the ingredient fetch). */
	static List<String> problems() {
		return problems;
	}

	/** Starts crafting {@code times} crafts of {@code r}; returns an error, or null if it started. */
	static @Nullable String start(RecipeBank.Craft r, int times) {
		LocalPlayer player = Minecraft.getInstance().player;
		problems.clear();
		finalMessage = "";
		if (player == null)
			return "Not in a world.";
		table = !r.small();
		if (table && Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty())
			return "Needs a crafting table in the base.";
		recipe = r;
		timesLeft = Math.max(1, times);
		made = 0;
		round = 0;
		epochSeen = Guardian.epoch();
		clicker.clear();
		visit = null;
		// Fetch what's missing from the base chests.
		Map<Item, Integer> inv = MenuClicker.counts(player);
		Map<Item, Integer> base = BaseData.totals();
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		for (Map.Entry<List<Item>, Integer> g : r.groups().entrySet()) {
			int need = g.getValue() * timesLeft;
			for (Item i : g.getKey())
				need -= inv.getOrDefault(i, 0);
			if (need <= 0)
				continue;
			Item best = null;
			for (Item i : g.getKey())
				if (best == null || base.getOrDefault(i, 0) > base.getOrDefault(best, 0))
					best = i;
			if (best != null && base.getOrDefault(best, 0) > 0)
				shopping.merge(best, need, Integer::sum);
		}
		stage = Stage.GATHER;
		if (!shopping.isEmpty()) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive())
				return null;
		}
		afterGather();
		return null;
	}

	/**
	 * Stops at once: cancels the fetch or the walk, drops queued clicks and closes the crafting table
	 * (vanilla puts grid items back in the inventory when it closes).
	 */
	static void cancel() {
		if (stage == Stage.GATHER)
			RestockTrip.cancel();
		if (visit != null)
			visit.cancel();
		visit = null;
		clicker.clear();
		if (table)
			BlockVisit.close();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		String name = recipe != null ? MaterialReport.itemName(recipe.result()) : "item";
		return switch (stage) {
			case GATHER -> "Getting ingredients for " + name + ": " + RestockTrip.activity();
			case GO_TO_TABLE -> visit != null ? visit.activity() : "Going to the crafting table";
			case CRAFT -> "Crafting " + name + " by hand (" + made + " made)";
			case DONE -> finalMessage;
		};
	}

	/**
	 * Ingredients are in the inventory: walk to the crafting table (3x3 recipes) or craft right away in
	 * the inventory's own 2x2 grid.
	 */
	private static void afterGather() {
		problems.addAll(RestockTrip.problems());
		if (table) {
			List<BlockPos> tables = Stations.live(List.of(Stations.Type.CRAFTING_TABLE));
			if (tables.isEmpty()) {
				finish("The crafting table is gone.");
				return;
			}
			visit = new BlockVisit(tables.get(0), "crafting table", m -> m instanceof CraftingMenu);
			stage = Stage.GO_TO_TABLE;
		} else {
			stage = Stage.CRAFT;
			phase = Phase.FILL;
		}
	}

	/**
	 * Called every client tick by {@link ProjectController}. Waits while {@link Guardian} fights; after a
	 * fight the table is visited again (3x3) or the 2x2 grid is emptied and the round restarted.
	 */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.gameMode == null) {
			cancel();
			return;
		}
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			clicker.clear();
			if (stage == Stage.CRAFT && table) {
				afterGather(); // walk back to the table (closing it returned the grid items)
				return;
			}
			if (stage == Stage.CRAFT && player.containerMenu instanceof InventoryMenu inv) {
				// The 2x2 grid keeps its items when no screen is open, so a round cut
				// short left ingredients in it (and maybe a stack on the cursor) that the next round would
				// have added to. Put everything back first, then start the round over.
				returnCarried(inv, player.getInventory());
				for (int s = 1; s <= 4; s++)
					if (!inv.getSlot(s).getItem().isEmpty())
						clicker.quickMove(s);
			}
			phase = Phase.FILL;
		}
		switch (stage) {
			case GATHER -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive())
					afterGather();
			}
			case GO_TO_TABLE -> {
				if (visit == null) {
					finish("Lost the crafting table.");
					return;
				}
				visit.tick();
				if (visit.isFailed()) {
					finish(visit.failure());
					return;
				}
				if (visit.isOpen()) {
					stage = Stage.CRAFT;
					phase = Phase.FILL;
				}
			}
			case CRAFT -> craftTick(player);
			default -> {
			}
		}
	}

	/**
	 * One tick of crafting with the grid open. FILL: per used cell choose a source stack, shrink
	 * {@code k} so every cell can get {@code k} (cells sharing a stack each need k from it), then queue
	 * "pick up stack, right-click the cell k times, put the rest back". TAKE: shift-click the result
	 * (crafts all k). CLEAN: count the gain, shift-click leftovers out of the grid, next round. Ends when
	 * done, out of ingredients, the window closed, or after 64 rounds.
	 */
	private static void craftTick(LocalPlayer player) {
		RecipeBank.Craft r = recipe;
		AbstractContainerMenu menu = player.containerMenu;
		boolean right = table ? menu instanceof CraftingMenu : menu instanceof InventoryMenu;
		if (r == null || !right) {
			finish(made > 0 ? "Crafted " + made + " " + name() + " (the window closed)." : "The crafting window closed.");
			return;
		}
		clicker.tick();
		if (!clicker.idle())
			return;
		switch (phase) {
			case FILL -> {
				if (timesLeft <= 0) {
					finish("Crafted " + made + " " + name() + ".");
					return;
				}
				if (++round > 64) {
					finish("Gave up crafting " + name() + " after many rounds.");
					return;
				}
				int k = fillGrid(clicker, menu, player.getInventory(), r, Math.min(16, timesLeft), table);
				if (k < 0) {
					finish("That recipe doesn't fit this grid.");
					return;
				}
				if (k == 0) {
					finish(made > 0 ? "Crafted " + made + " " + name() + "; ran out of ingredients." : "Not enough ingredients to craft " + name() + ".");
					return;
				}
				resultBefore = MenuClicker.count(player, r.result());
				pendingK = k;
				phase = Phase.TAKE;
				timer = 0;
			}
			case TAKE -> {
				ItemStack out = menu.getSlot(0).getItem();
				if (out.is(r.result())) {
					clicker.quickMove(0);
					phase = Phase.CLEAN;
					timer = 0;
				} else if (++timer > 30) {
					finish("The grid didn't make " + name() + " (the recipe may need different items).");
				}
			}
			case CLEAN -> {
				int gained = MenuClicker.count(player, r.result()) - resultBefore;
				if (gained <= 0 && ++timer < 30)
					return;
				made += Math.max(0, gained);
				timesLeft -= Math.max(1, pendingK);
				// Anything left in the grid goes back to the inventory.
				int cells = table ? 9 : 4;
				for (int s = 1; s <= cells; s++)
					if (!menu.getSlot(s).getItem().isEmpty())
						clicker.quickMove(s);
				phase = Phase.FILL;
			}
		}
	}

	private static int pendingK = 0;

	/**
	 * Queues the clicks that put {@code k} sets of a recipe's ingredients into the open crafting grid
	 * (the 3x3 table when {@code table}, else the inventory's 2x2), the way a player does it: per used
	 * cell, pick up a stack, right-click the cell {@code k} times, put the rest back. Shaped recipes
	 * keep their layout from the grid's top-left corner; shapeless ones fill cells in order.
	 * Shared by this job and {@link CraftJob} (for recipes that aren't unlocked in the recipe book).
	 *
	 * @param maxK most sets wanted (callers cap it at 16 to keep the click count reasonable)
	 * @return the number of sets queued ({@code <= maxK}, limited by the ingredient stacks carried),
	 *         0 if an ingredient is missing, -1 if the recipe doesn't fit this grid
	 */
	static int fillGrid(MenuClicker clicker, AbstractContainerMenu menu, Inventory inv, RecipeBank.Craft r, int maxK, boolean table) {
		int k = maxK;
		int gridW = table ? 3 : 2;
		List<int[]> plan = new ArrayList<>(); // {cellSlot, sourceSlot}
		Map<Integer, Integer> reserved = new HashMap<>();
		for (int i = 0; i < r.cells().size(); i++) {
			List<Item> opts = r.cells().get(i);
			if (opts.isEmpty())
				continue;
			int row = r.w() == 0 ? i / gridW : i / r.w();
			int col = r.w() == 0 ? i % gridW : i % r.w();
			if (row >= gridW || col >= gridW)
				return -1;
			int cell = 1 + row * gridW + col;
			int src = sourceSlot(menu, inv, opts, reserved);
			if (src < 0)
				return 0;
			int avail = menu.getSlot(src).getItem().getCount() - reserved.getOrDefault(src, 0);
			k = Math.min(k, avail);
			reserved.merge(src, 1, Integer::sum); // at least one per cell from this stack
			plan.add(new int[] { cell, src });
		}
		// Several cells may share one stack: each needs k from it.
		Map<Integer, Integer> uses = new HashMap<>();
		for (int[] p : plan)
			uses.merge(p[1], 1, Integer::sum);
		for (Map.Entry<Integer, Integer> e : uses.entrySet())
			k = Math.min(k, menu.getSlot(e.getKey()).getItem().getCount() / e.getValue());
		if (k <= 0 || plan.isEmpty())
			return 0;
		for (int[] p : plan) {
			clicker.pickup(p[1]);
			for (int j = 0; j < k; j++)
				clicker.placeOne(p[0]);
			clicker.pickup(p[1]); // put the rest back
		}
		return k;
	}

	/** A player-inventory slot (menu index) holding one of {@code opts}, preferring the biggest stack. */
	private static int sourceSlot(AbstractContainerMenu menu, Inventory inv, List<Item> opts, Map<Integer, Integer> reserved) {
		int best = -1, bestCount = 0;
		for (int i = 0; i < menu.slots.size(); i++) {
			Slot s = menu.slots.get(i);
			if (s.container != inv || s.getContainerSlot() >= Inventory.INVENTORY_SIZE)
				continue;
			ItemStack st = s.getItem();
			if (st.isEmpty() || !opts.contains(st.getItem()))
				continue;
			int c = st.getCount() - reserved.getOrDefault(i, 0);
			if (c > bestCount) {
				bestCount = c;
				best = i;
			}
		}
		return best;
	}

	/** Puts a stack held on the cursor back into the player's inventory (same item first, else an empty slot). */
	private static void returnCarried(AbstractContainerMenu menu, Inventory inv) {
		ItemStack carried = menu.getCarried();
		if (carried.isEmpty())
			return;
		int empty = -1;
		for (int i = 0; i < menu.slots.size(); i++) {
			Slot s = menu.slots.get(i);
			if (s.container != inv || s.getContainerSlot() >= Inventory.INVENTORY_SIZE)
				continue;
			ItemStack st = s.getItem();
			if (ItemStack.isSameItemSameComponents(st, carried) && st.getCount() < st.getMaxStackSize()) {
				clicker.pickup(i);
				return;
			}
			if (st.isEmpty() && empty < 0)
				empty = i;
		}
		if (empty >= 0)
			clicker.pickup(empty);
	}

	/** The result's display name, for messages. */
	private static String name() {
		return recipe != null ? MaterialReport.itemName(recipe.result()) : "item";
	}

	/** Ends the job with a message (closes the table, drops queued clicks). */
	private static void finish(String message) {
		finalMessage = message;
		clicker.clear();
		if (table)
			BlockVisit.close();
		visit = null;
		stage = Stage.DONE;
	}
}
