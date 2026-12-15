package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Auto-crafting: plans the crafts (with in-between steps), takes the ingredients from the base
 * chests, crafts at a registered crafting table (or in the inventory's 2x2 grid when every step
 * fits), then puts the gains back in the base chests (keeping the result if asked).
 *
 * <h2>Stages</h2>
 * GATHER ({@link RestockTrip} for {@code plan.uses} minus what's carried) -> re-plan from the actual
 * inventory -> GO_TO_TABLE ({@link BlockVisit}, only if a step needs 3x3) -> CRAFT -> DEPOSIT
 * ({@link DepositTrip} of everything gained since the start) -> DONE.
 *
 * <h2>How a craft is done (legit, recipe-book style)</h2>
 * Per step: PLACE sends {@code handlePlaceRecipe(containerId, recipeId, false)} once per craft in
 * the batch, 2 ticks apart; the server's recipe placer adds one set of ingredients to the grid per
 * click (exactly what clicking a recipe in the recipe book does). The batch is capped by the
 * smallest ingredient stack size ({@link #maxBatch}) so the grid never overflows. WAIT_RESULT waits
 * for the result slot, then one shift-click crafts all sets at once. TAKE confirms the result
 * arrived in the inventory and counts the crafts.
 *
 * Recipes that aren't unlocked in the recipe book (the planner knows every recipe, see
 * {@link CraftPlanner}) can't use that click, the server refuses it. For those PLACE fills the grid
 * by hand instead ({@link ManualCraftJob#fillGrid}: pick up a stack, right-click each cell), up to
 * 16 sets per round, and leftovers are shift-clicked back after taking the result.
 *
 * <h2>Robustness</h2>
 * If the crafting table window closes mid-craft (a fight, the player opening something), the bot
 * walks back and continues, up to 3 times. Failures go to {@link #problems} and the job still
 * deposits whatever it gained.
 */
final class CraftJob {
	enum Stage {
		GATHER, GO_TO_TABLE, CRAFT, DEPOSIT, DONE
	}

	/** Sub-steps of one batch of crafts. */
	private enum Phase {
		PLACE, WAIT_RESULT, TAKE
	}

	private static Stage stage = Stage.DONE;
	/** The plan being executed (re-planned after gathering). */
	private static CraftPlanner.@Nullable Plan plan;
	/** What was asked for: item, amount, and whether to keep the results in the inventory. */
	private static Item target;
	private static int wanted;
	private static boolean keep;
	/** Inventory at the start, so only gains are deposited. */
	private static Map<Item, Integer> invAtStart = new HashMap<>();
	/** Current plan step and how many of its crafts are done. */
	private static int stepIndex = 0;
	private static int timesDone = 0;
	private static Phase phase = Phase.PLACE;
	private static int timer = 0;
	/** Result count before the shift-click (to see how many arrived). */
	private static int resultBefore = 0;
	/** Whether the plan needs the 3x3 crafting table (else the inventory grid is used). */
	private static boolean useTable = false;
	private static @Nullable BlockVisit visit;
	private static @Nullable DepositTrip deposit;
	private static final MenuClicker clicker = new MenuClicker();
	/** Target items crafted so far. */
	private static int crafted = 0;
	private static final List<String> problems = new ArrayList<>();
	private static String finalMessage = "";

	private CraftJob() {
	}

	/** True while the job runs. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static List<String> problems() {
		return problems;
	}

	static String finalMessage() {
		return finalMessage;
	}

	/** What's available to craft from: inventory plus what the base chests are known to hold. */
	static Map<Item, Integer> available(LocalPlayer player) {
		Map<Item, Integer> m = new HashMap<>(MenuClicker.counts(player));
		for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
			m.merge(e.getKey(), e.getValue(), Integer::sum);
		return m;
	}

	/**
	 * Starts crafting; returns an error message instead if it can't (no recipe, not enough
	 * materials, needs a crafting table but none is registered).
	 */
	static @Nullable String start(Item item, int count, boolean keepResults) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return "Not in a world.";
		CraftPlanner.Plan p = new CraftPlanner().plan(item, count, available(player));
		if (!p.ok())
			return p.missing().isEmpty() ? "There's no crafting recipe for " + MaterialReport.itemName(item) + "."
					: "Not enough to craft " + count + " × " + MaterialReport.itemName(item) + ". Missing: " + CraftPlanner.describe(p.missing(), 6);
		boolean tableSet = !Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty();
		if (p.needsTable() && !tableSet)
			return "That needs a crafting table. Set one with \"Find workstations\" or \"Select workstations\".";
		plan = p;
		target = item;
		wanted = count;
		keep = keepResults;
		useTable = p.needsTable();
		problems.clear();
		crafted = 0;
		finalMessage = "";
		invAtStart = MenuClicker.counts(player);
		stepIndex = 0;
		timesDone = 0;
		phase = Phase.PLACE;
		batch = 0;
		placed = 0;
		settleTicks = 0;
		retries = 0;

		Map<Item, Integer> inv = MenuClicker.counts(player);
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		for (Map.Entry<Item, Integer> e : p.uses().entrySet()) {
			int s = e.getValue() - inv.getOrDefault(e.getKey(), 0);
			if (s > 0)
				shopping.put(e.getKey(), s);
		}
		stage = Stage.GATHER;
		if (!shopping.isEmpty()) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive())
				return null;
		}
		afterGather(player);
		return null;
	}

	/** Stops the job and closes any open window. */
	static void cancel() {
		RestockTrip.cancel();
		if (visit != null)
			visit.cancel();
		if (deposit != null)
			deposit.cancel();
		visit = null;
		deposit = null;
		clicker.clear();
		BlockVisit.close();
		stage = Stage.DONE;
	}

	/** Sidebar text. */
	static String activity() {
		return switch (stage) {
			case GATHER -> "Getting ingredients: " + RestockTrip.activity();
			case GO_TO_TABLE -> visit != null ? visit.activity() : "Going to the crafting table";
			case CRAFT -> {
				CraftPlanner.Plan p = plan;
				if (p == null || stepIndex >= p.steps().size())
					yield "Crafting";
				CraftPlanner.Step s = p.steps().get(stepIndex);
				yield "Crafting " + MaterialReport.itemName(s.recipe().result()) + " (" + timesDone + "/" + s.times() + " done)" + (p.steps().size() > 1 ? ", step "
						+ (stepIndex + 1) + " of " + p.steps().size() : "");
			}
			case DEPOSIT -> deposit != null ? deposit.activity() : "Putting things away";
			case DONE -> finalMessage;
		};
	}

	/** After gathering: re-plans from the real inventory and goes to the table (or straight to crafting). */
	private static void afterGather(LocalPlayer player) {
		problems.addAll(RestockTrip.problems());
		// Re-check with what's actually in the inventory now.
		CraftPlanner.Plan p = new CraftPlanner().plan(target, wanted, MenuClicker.counts(player));
		if (!p.ok()) {
			goDeposit("Couldn't get everything out of the base chests. Still missing: " + CraftPlanner.describe(p.missing(), 6));
			return;
		}
		plan = p;
		useTable = p.needsTable();
		if (useTable) {
			List<BlockPos> tables = Stations.live(List.of(Stations.Type.CRAFTING_TABLE));
			if (tables.isEmpty()) {
				goDeposit("The crafting table is gone.");
				return;
			}
			visit = new BlockVisit(tables.get(0), "crafting table", m -> m instanceof CraftingMenu);
			stage = Stage.GO_TO_TABLE;
		} else {
			stage = Stage.CRAFT; // small recipes: the inventory's own 2×2 grid
		}
	}

	/** Advances the job by one tick. */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) {
			cancel();
			return;
		}
		switch (stage) {
			case GATHER -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive())
					afterGather(player);
			}
			case GO_TO_TABLE -> {
				if (visit == null) {
					goDeposit(null);
					return;
				}
				visit.tick();
				if (visit.isFailed()) {
					goDeposit(visit.failure());
					return;
				}
				if (visit.isOpen())
					stage = Stage.CRAFT;
			}
			case CRAFT -> craftTick(mc, player);
			case DEPOSIT -> {
				if (deposit == null) {
					finish();
					return;
				}
				deposit.tick();
				if (deposit.isDone()) {
					problems.addAll(deposit.problems());
					finish();
				}
			}
			default -> {
			}
		}
	}

	/** CRAFT stage: verifies the right window is open (re-visiting the table if it closed) and runs one phase step. */
	private static void craftTick(Minecraft mc, LocalPlayer player) {
		CraftPlanner.Plan p = plan;
		if (p == null) {
			goDeposit(null);
			return;
		}
		AbstractContainerMenu menu = player.containerMenu;
		boolean rightMenu = useTable ? menu instanceof CraftingMenu : menu instanceof InventoryMenu;
		if (!rightMenu) {
			if (useTable && visit != null && retries++ < 3) {
				// Closed on us (a mob showed up, or you opened something): go back to the table and carry on.
				visit = new BlockVisit(visit.pos, "crafting table", m -> m instanceof CraftingMenu);
				stage = Stage.GO_TO_TABLE;
				phase = Phase.PLACE;
				batch = 0;
				placed = 0;
				clicker.clear();
				return;
			}
			goDeposit(useTable ? "The crafting table closed." : null);
			return;
		}
		clicker.tick();
		if (!clicker.idle())
			return;
		if (stepIndex >= p.steps().size()) {
			goDeposit(null);
			return;
		}
		CraftPlanner.Step step = p.steps().get(stepIndex);
		Item result = step.recipe().result();
		switch (phase) {
			case PLACE -> {
				// Recipes not unlocked in the recipe book: put the items in the grid by hand (allowed by
				// vanilla unless the server enables doLimitedCrafting), up to 16 sets per round.
				RecipeBank.Craft manual = step.recipe().manual();
				if (manual != null) {
					int k = ManualCraftJob.fillGrid(clicker, menu, player.getInventory(), manual, Math.min(16, step.times() - timesDone), useTable);
					if (k <= 0) {
						goDeposit(k < 0 ? "The " + MaterialReport.itemName(result) + " recipe doesn't fit this grid." : "Ran out of ingredients for " + MaterialReport.itemName(result) + ".");
						return;
					}
					phase = Phase.WAIT_RESULT;
					timer = -4; // let the clicks reach the server
					return;
				}
				// Each recipe-book click adds one more set to the grid; one shift-click then crafts them all.
				if (++timer < 2)
					return;
				timer = 0;
				if (batch == 0)
					batch = Math.min(step.times() - timesDone, maxBatch(step.recipe()));
				mc.gameMode.handlePlaceRecipe(menu.containerId, step.recipe().id(), false);
				if (++placed >= batch) {
					phase = Phase.WAIT_RESULT;
					timer = -4; // let the grid fill on the server
				}
			}
			case WAIT_RESULT -> {
				ItemStack out = menu.getSlot(0).getItem();
				if (out.is(result)) {
					resultBefore = MenuClicker.count(player, result);
					clicker.quickMove(0);
					phase = Phase.TAKE;
					timer = 0;
				} else if (++timer > 30) {
					goDeposit("Couldn't craft " + MaterialReport.itemName(result) + ": the ingredients didn't fit the recipe.");
				}
			}
			case TAKE -> {
				int now = MenuClicker.count(player, result);
				if (now <= resultBefore) {
					if (++timer > 20) {
						goDeposit("Couldn't take the crafted " + MaterialReport.itemName(result) + " (is the inventory full?).");
					}
					return;
				}
				// Give the last items a moment to land, then count the crafts.
				if (++settleTicks < 3)
					return;
				settleTicks = 0;
				now = MenuClicker.count(player, result);
				int gained = now - resultBefore;
				if (result == target)
					crafted += gained;
				timesDone += Math.max(1, gained / Math.max(1, step.recipe().resultCount()));
				if (timesDone >= step.times()) {
					stepIndex++;
					timesDone = 0;
				}
				phase = Phase.PLACE;
				batch = 0;
				placed = 0;
				timer = 0;
				// A hand-filled grid may keep a few items (inventory too full to craft every set): put them back.
				if (step.recipe().manual() != null)
					for (int s = 1; s <= (useTable ? 9 : 4); s++)
						if (!menu.getSlot(s).getItem().isEmpty())
							clicker.quickMove(s);
			}
		}
	}

	/** Crafts in the current batch, recipe-book clicks sent so far, table re-visits, and settle ticks after taking. */
	private static int batch = 0;
	private static int placed = 0;
	private static int retries = 0;
	private static int settleTicks = 0;

	/** Most sets the grid can hold at once: limited by the smallest stack size among the ingredients. */
	private static int maxBatch(CraftPlanner.Recipe r) {
		int max = 64;
		for (var ing : r.ingredients()) {
			@SuppressWarnings("deprecation")
			var first = ing.items().findFirst();
			if (first.isPresent())
				max = Math.min(max, first.get().value().getDefaultMaxStackSize());
		}
		return Math.max(1, max);
	}

	/** Ends crafting (optionally noting a problem) and stores the gains. */
	private static void goDeposit(@Nullable String problem) {
		if (problem != null)
			problems.add(problem);
		LocalPlayer player = Minecraft.getInstance().player;
		BlockVisit.close();
		visit = null;
		stage = Stage.DEPOSIT;
		if (player == null) {
			finish();
			return;
		}
		Map<Item, Integer> gained = MenuClicker.gainedSince(player, invAtStart);
		if (keep)
			gained.remove(target);
		deposit = gained.isEmpty() ? null : new DepositTrip(gained);
		if (deposit != null && deposit.isDone()) {
			problems.addAll(deposit.problems());
			deposit = null;
		}
	}

	/** Ends the job with a final message. */
	private static void finish() {
		stage = Stage.DONE;
		deposit = null;
		String name = MaterialReport.itemName(target);
		if (crafted > 0)
			finalMessage = "Crafted " + crafted + " × " + name + (keep ? ", in your inventory." : ", put away in the base chests.");
		else
			finalMessage = "Didn't manage to craft " + name + ".";
	}
}
