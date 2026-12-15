package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/**
 * Works out how to craft something from what's in the inventory and the base chests, including the
 * in-between crafts (logs -> planks -> sticks -> torches).
 *
 * <h2>Recipe source</h2>
 * Since 1.21.2 the server no longer sends full recipes to clients; the client only knows the
 * recipes in the player's <b>recipe book</b> (unlocked recipes), as {@code RecipeDisplayEntry}s with
 * a display (shaped/shapeless grid), the result, and {@code craftingRequirements} (one
 * {@code Ingredient} per filled grid cell). {@link #recipes()} reads those first, then adds every
 * other recipe of the game from {@link RecipeBank} (read from the game's own data packs), so the
 * bot knows ALL recipes from the start. Those carry their grid layout ({@code manual}) and are
 * crafted by placing the items by hand instead of with a recipe-book click. A recipe "fits 2x2" if
 * it can be made in the inventory grid (shaped <= 2x2, or shapeless with <= 4 ingredients).
 * These are exactly the recipes the recipe-book "fill grid" button can place, which is how
 * {@link CraftJob} crafts ({@code handlePlaceRecipe}).
 *
 * <h2>Planning algorithm</h2>
 * Depth-first search with backtracking ({@link #craft}):
 * <ul>
 *   <li>To make {@code need} of an item, try its recipes, those with ingredients on hand first.
 *       {@code times = ceil(need / resultCount)}; extra output is kept as {@link #surplus}.</li>
 *   <li>For each distinct ingredient (counted per cell), take from surplus first, then stock (types
 *       may be mixed, e.g. oak and birch planks for sticks), then try to craft the remainder from
 *       one of the ingredient's options (recursively, up to {@link #MAX_DEPTH}; an item already
 *       being made higher up the chain is never made again, preventing cycles like
 *       coal <-> coal block).</li>
 *   <li>State (stock, surplus, uses, steps, missing) is snapshotted before each attempt and
 *       restored on failure, so a failed branch leaves no trace.</li>
 * </ul>
 * {@link #plan} runs this strictly first (everything must be available). If that fails it runs
 * again in "lenient" mode, where a top-level shortfall is recorded in {@code missing} instead of
 * failing, producing a useful "Missing: 3 x Stick" report. The target itself is never taken from
 * stock (we want to craft it, not count what's already there).
 *
 * <h2>Porting notes</h2>
 * {@code RecipeCollection}, {@code RecipeDisplayEntry}, {@code ShapedCraftingRecipeDisplay},
 * {@code ShapelessCraftingRecipeDisplay}, {@code SlotDisplayContext.fromLevel} and
 * {@code Ingredient#items()} (deprecated but the only client-side way to list options) are the
 * 1.21.2+ recipe-display API.
 */
final class CraftPlanner {
	/**
	 * A known crafting recipe: its recipe-book id (for handlePlaceRecipe; null when it isn't
	 * unlocked), result, one ingredient per filled cell, whether it fits the 2x2 grid, and for locked
	 * recipes the grid layout ({@code manual}) that {@link CraftJob} fills by hand.
	 */
	record Recipe(@Nullable RecipeDisplayId id, Item result, int resultCount, List<Ingredient> ingredients, boolean fits2x2, RecipeBank.@Nullable Craft manual) {
	}

	/** One planned craft: use {@code recipe} {@code times} times. */
	record Step(Recipe recipe, int times) {
	}

	/**
	 * A crafting plan.
	 *
	 * @param target   the item asked for
	 * @param produced how many of the target the steps make (can exceed the request: whole crafts)
	 * @param steps    crafts in order (ingredients before the things made from them)
	 * @param uses     items taken from the inventory / base chests
	 * @param missing  what's lacking (empty if the plan works)
	 */
	record Plan(Item target, int produced, List<Step> steps, Map<Item, Integer> uses, Map<Item, Integer> missing) {
		boolean ok() {
			return missing.isEmpty() && !steps.isEmpty();
		}

		boolean needsTable() {
			for (Step s : steps)
				if (!s.recipe().fits2x2())
					return true;
			return false;
		}
	}

	/** Maximum chain length (target -> ingredient -> ingredient...) explored. */
	private static final int MAX_DEPTH = 5;

	/** Known recipes grouped by result item (built once per planner instance). */
	private final Map<Item, List<Recipe>> byResult;
	/** Search state: what's still available, leftovers of planned crafts, items taken, planned steps, shortfalls, items being made up the chain, and lenient mode. */
	private Map<Item, Integer> stock = new HashMap<>();
	private Map<Item, Integer> surplus = new HashMap<>();
	private Map<Item, Integer> uses = new HashMap<>();
	private List<Step> steps = new ArrayList<>();
	private Map<Item, Integer> missing = new LinkedHashMap<>();
	private final Deque<Item> making = new ArrayDeque<>();
	private boolean lenient = false;

	/** Snapshots the recipe book. Create a new planner when the recipe book may have changed. */
	CraftPlanner() {
		byResult = new HashMap<>();
		for (Recipe r : recipes())
			byResult.computeIfAbsent(r.result(), k -> new ArrayList<>()).add(r);
	}

	/** Every item that has at least one known crafting recipe. */
	List<Item> craftableItems() {
		return new ArrayList<>(byResult.keySet());
	}

	/**
	 * Every item that could be crafted at all from {@code available}, ignoring amounts: an item is
	 * reachable when some recipe has, for every ingredient, an option that is available or itself
	 * reachable (repeated until nothing new is found). A cheap, optimistic filter so the Craft screen
	 * only runs full plans where they can succeed.
	 */
	java.util.Set<Item> reachableFrom(Map<Item, Integer> available) {
		java.util.Set<Item> have = new java.util.HashSet<>();
		for (Map.Entry<Item, Integer> e : available.entrySet())
			if (e.getValue() > 0)
				have.add(e.getKey());
		java.util.Set<Item> made = new java.util.HashSet<>();
		boolean changed = true;
		while (changed) {
			changed = false;
			for (Map.Entry<Item, List<Recipe>> e : byResult.entrySet()) {
				if (made.contains(e.getKey()))
					continue;
				for (Recipe r : e.getValue()) {
					boolean ok = true;
					for (Ingredient ing : groups(r).keySet()) {
						boolean any = false;
						for (Item i : options(ing))
							if (have.contains(i) || made.contains(i)) {
								any = true;
								break;
							}
						if (!any) {
							ok = false;
							break;
						}
					}
					if (ok) {
						made.add(e.getKey());
						changed = true;
						break;
					}
				}
			}
		}
		return made;
	}

	/** Known recipes that make {@code item} (empty if none). */
	List<Recipe> recipesFor(Item item) {
		return byResult.getOrDefault(item, List.of());
	}

	/** The known crafting recipes from the recipe book. */
	static List<Recipe> recipes() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		List<Recipe> out = new ArrayList<>();
		if (player == null || mc.level == null)
			return out;
		ContextMap ctx = SlotDisplayContext.fromLevel(mc.level);
		for (RecipeCollection c : player.getRecipeBook().getCollections()) {
			for (RecipeDisplayEntry e : c.getRecipes()) {
				boolean small;
				if (e.display() instanceof ShapedCraftingRecipeDisplay s)
					small = s.width() <= 2 && s.height() <= 2;
				else if (e.display() instanceof ShapelessCraftingRecipeDisplay s)
					small = s.ingredients().size() <= 4;
				else
					continue;
				if (e.craftingRequirements().isEmpty() || e.craftingRequirements().get().isEmpty())
					continue;
				List<ItemStack> results;
				try {
					results = e.resultItems(ctx);
				} catch (Exception ex) {
					continue;
				}
				if (results.isEmpty() || results.get(0).isEmpty())
					continue;
				ItemStack r = results.get(0);
				out.add(new Recipe(e.id(), r.getItem(), r.getCount(), e.craftingRequirements().get(), small, null));
			}
		}
		// Every other recipe of the game (not unlocked yet): crafted by placing the items by hand.
		for (RecipeBank.Craft c : RecipeBank.get().allCrafts()) {
			if (c.bookId() != null)
				continue; // already listed above, from the recipe book
			List<Ingredient> ings = new ArrayList<>();
			for (List<Item> cell : c.cells())
				if (!cell.isEmpty())
					ings.add(Ingredient.of(cell.stream()));
			if (!ings.isEmpty())
				out.add(new Recipe(null, c.result(), c.count(), ings, c.small(), c));
		}
		return out;
	}

	// ------------------------------------------------------------------ planning

	/**
	 * Plans crafting at least {@code count} of {@code target} from {@code available}. Returns a working
	 * plan, or a plan whose {@code missing} explains the shortfall (with no steps if there is no
	 * recipe at all).
	 */
	Plan plan(Item target, int count, Map<Item, Integer> available) {
		Plan strict = run(target, count, available, false);
		if (strict != null)
			return strict;
		Plan loose = run(target, count, available, true);
		if (loose != null && !loose.missing().isEmpty())
			return loose;
		Map<Item, Integer> m = new LinkedHashMap<>();
		m.put(target, count);
		return new Plan(target, 0, List.of(), Map.of(), m);
	}

	/** One planning pass (strict or lenient); null if it fails. */
	private Plan run(Item target, int count, Map<Item, Integer> available, boolean lenientMode) {
		stock = new HashMap<>(available);
		surplus = new HashMap<>();
		uses = new HashMap<>();
		steps = new ArrayList<>();
		missing = new LinkedHashMap<>();
		making.clear();
		lenient = lenientMode;
		int before = steps.size();
		if (!craft(target, count, 0))
			return null;
		int produced = 0;
		for (Step s : steps)
			if (s.recipe().result() == target)
				produced += s.times() * s.recipe().resultCount();
		return steps.size() > before ? new Plan(target, produced, List.copyOf(steps), Map.copyOf(uses), new LinkedHashMap<>(missing)) : null;
	}

	/** Saved search state for backtracking. */
	private record Snapshot(Map<Item, Integer> stock, Map<Item, Integer> surplus, Map<Item, Integer> uses, List<Step> steps, Map<Item, Integer> missing) {
	}

	private Snapshot snapshot() {
		return new Snapshot(new HashMap<>(stock), new HashMap<>(surplus), new HashMap<>(uses), new ArrayList<>(steps), new LinkedHashMap<>(missing));
	}

	private void restore(Snapshot s) {
		stock = s.stock();
		surplus = s.surplus();
		uses = s.uses();
		steps = s.steps();
		missing = s.missing();
	}

	/** Crafts at least {@code need} of {@code item} (never takes ready-made ones). */
	private boolean craft(Item item, int need, int depth) {
		List<Recipe> rs = new ArrayList<>(recipesFor(item));
		if (rs.isEmpty() || depth > MAX_DEPTH || making.contains(item))
			return false;
		// Recipes whose ingredients are on hand first.
		rs.sort(Comparator.comparingInt(r -> -directlyAvailable(r)));
		making.push(item);
		try {
			for (Recipe r : rs) {
				Snapshot snap = snapshot();
				int times = (need + r.resultCount() - 1) / r.resultCount();
				if (useIngredients(r, times, depth)) {
					steps.add(new Step(r, times));
					int extra = times * r.resultCount() - need;
					if (extra > 0)
						surplus.merge(item, extra, Integer::sum);
					return true;
				}
				restore(snap);
			}
			return false;
		} finally {
			making.pop();
		}
	}

	/** How many of a recipe's ingredient groups are fully available right now (used to try likely recipes first). */
	private int directlyAvailable(Recipe r) {
		int n = 0;
		for (Map.Entry<Ingredient, Integer> g : groups(r).entrySet()) {
			int have = 0;
			for (Item i : options(g.getKey()))
				have += stock.getOrDefault(i, 0) + surplus.getOrDefault(i, 0);
			if (have >= g.getValue())
				n++;
		}
		return n;
	}

	/** Consumes the ingredients for {@code times} crafts of {@code r}, crafting missing ones recursively. */
	private boolean useIngredients(Recipe r, int times, int depth) {
		for (Map.Entry<Ingredient, Integer> g : groups(r).entrySet()) {
			int need = g.getValue() * times;
			List<Item> opts = options(g.getKey());
			opts.sort(Comparator.comparingInt(i -> -(stock.getOrDefault(i, 0) + surplus.getOrDefault(i, 0))));
			// Take what's on hand (mixing types is fine, e.g. oak and birch planks for sticks).
			for (Item i : opts) {
				if (need <= 0)
					break;
				need -= take(i, need);
			}
			if (need <= 0)
				continue;
			// Craft the rest from something else.
			boolean ok = false;
			for (Item i : opts) {
				if (recipesFor(i).isEmpty())
					continue;
				Snapshot snap = snapshot();
				boolean wasLenient = lenient;
				lenient = false;
				boolean made = craft(i, need, depth + 1);
				lenient = wasLenient;
				if (made) {
					// craft() kept only the extra as leftovers; the needed amount is used up right here.
					ok = true;
					break;
				}
				restore(snap);
			}
			if (!ok && lenient) {
				// For the report: name the ingredient that's lacking.
				Item first = opts.isEmpty() ? null : opts.get(0);
				if (first != null)
					missing.merge(first, need, Integer::sum);
				ok = first != null;
			}
			if (!ok)
				return false;
		}
		return true;
	}

	/** Takes up to {@code n} of an item from leftovers of earlier crafts, then from stock. */
	/** Takes up to {@code n} of an item from leftovers of earlier crafts, then from stock. */
	private int take(Item i, int n) {
		int got = 0;
		int s = surplus.getOrDefault(i, 0);
		if (s > 0) {
			int t = Math.min(s, n);
			surplus.put(i, s - t);
			got += t;
		}
		int st = stock.getOrDefault(i, 0);
		if (got < n && st > 0) {
			int t = Math.min(st, n - got);
			stock.put(i, st - t);
			uses.merge(i, t, Integer::sum);
			got += t;
		}
		return got;
	}

	/** Ingredient -> number of cells using it, for one craft. */
	private static Map<Ingredient, Integer> groups(Recipe r) {
		Map<Ingredient, Integer> g = new LinkedHashMap<>();
		for (Ingredient i : r.ingredients())
			g.merge(i, 1, Integer::sum);
		return g;
	}

	@SuppressWarnings("deprecation")
	/** Every item an ingredient accepts (e.g. all plank types). */
	private static List<Item> options(Ingredient ing) {
		List<Item> out = new ArrayList<>();
		ing.items().map(Holder::value).forEach(out::add);
		return out;
	}

	/** Readable list like "3 × Stick, 2 × Coal". */
	/** Readable list like "3 × Stick, 2 × Coal" (at most {@code max} entries, then "…"). */
	static String describe(Map<Item, Integer> items, int max) {
		List<String> parts = new ArrayList<>();
		int shown = 0;
		for (Map.Entry<Item, Integer> e : items.entrySet()) {
			if (shown++ >= max) {
				parts.add("…");
				break;
			}
			parts.add(e.getValue() + " × " + MaterialReport.itemName(e.getKey()));
		}
		return String.join(", ", parts);
	}
}
