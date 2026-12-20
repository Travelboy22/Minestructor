package net.travelboy.minestructor.bot;

import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns "I need these items" into an ordered list of concrete actions: gather/mine/farm/hunt raw
 * materials, smelt, craft. This is the reasoning core of project mode.
 *
 * <h2>Algorithm</h2>
 * A depth-first resolver over a VIRTUAL stock (inventory + base chests, consumed as the plan
 * allocates it):
 * <ol>
 *   <li>Take what's already in stock (and leftovers of planned crafts).</li>
 *   <li>Otherwise try the ways to get the rest, in this order: crafts that can be made from stock
 *       right now; smelts whose input is in stock; the item's raw source in the world
 *       ({@link ItemSources}); smelting it from something obtainable; crafting it from things that
 *       are obtainable. The first way that works completely ("strict") wins.</li>
 *   <li>If no way works completely, the first way is used anyway in "lenient" mode, where items
 *       that truly can't be obtained are recorded as {@link Missing} instead of failing, so the
 *       rest of the plan still proceeds (the project builds around what the player must supply).</li>
 * </ol>
 * State is snapshotted before each attempt and restored on failure. Cycles (coal <-> coal block)
 * are prevented by never making an item that is already being made higher up the chain, the depth
 * is capped at {@link #MAX_DEPTH} and the total work at {@link #BUDGET} (so planning can never
 * freeze the game).
 *
 * <h2>Special cases</h2>
 * <ul>
 *   <li>Ingredients that accept several items (a tag such as "any planks") take from whatever is in
 *       stock, mixed. If none is in stock and they are all planks or logs, the plan gathers "any
 *       wood" ({@link #anyWood}) instead of insisting on one tree type; the next re-plan then uses
 *       the logs that were actually collected.</li>
 *   <li>Raw sources that need a pickaxe tier the bot doesn't own first plan that pickaxe (which can
 *       recursively need cobblestone, which needs a wooden pickaxe, which needs wood...). This
 *       produces the natural survival progression from an empty inventory.</li>
 *   <li>Smelting adds fuel: one coal per 8 items. Missing fuel is planned as wood (always
 *       obtainable); the smelt job is then allowed to burn wood.</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * The plan is recomputed from scratch before every decision ({@link ProjectController}), so it
 * always reflects the real world: nothing it says is remembered, only the first ready action is
 * executed, then the world (and the plan) has changed.
 */
final class ProjectPlanner {
	sealed interface Action permits Craft, Smelt, Gather, Missing {
		/** Stable identity of the action (for merging and for the attempt tracker). */
		String key();
	}

	/** Craft {@code times} times. */
	record Craft(RecipeBank.Craft recipe, int times) implements Action {
		public String key() {
			return "craft:" + id(recipe.result());
		}
	}

	/** Smelt {@code count} of {@code input} into {@code output}. */
	record Smelt(Item input, Item output, int count) implements Action {
		public String key() {
			return "smelt:" + id(input);
		}
	}

	/** Collect {@code count} of the source's items from the world. */
	record Gather(ItemSources.Source source, int count) implements Action {
		public String key() {
			return source.kind().name().toLowerCase() + ":" + source.label();
		}
	}

	/** Can't be obtained by the bot: the player has to supply it. */
	record Missing(Item item, int count, String why) implements Action {
		public String key() {
			return "missing:" + id(item);
		}
	}

	/** Result of planning: actions in order (dependencies first) and the fuel the smelts need. */
	record Plan(List<Action> actions, int fuelItems) {
		List<Missing> missing() {
			List<Missing> out = new ArrayList<>();
			for (Action a : actions)
				if (a instanceof Missing m)
					out.add(m);
			return out;
		}

		boolean onlyMissing() {
			for (Action a : actions)
				if (!(a instanceof Missing))
					return false;
			return true;
		}
	}

	private static final int MAX_DEPTH = 9;
	/**
	 * Most {@link #need} calls one plan may make. The search tries alternatives with backtracking, so
	 * an unusual recipe graph (modded items, huge schematics) could in theory take very long; past
	 * this budget every further strict attempt fails and lenient ones record the item as missing, so
	 * planning always finishes within a few milliseconds instead of freezing the game.
	 */
	private static final int BUDGET = 40_000;

	private final RecipeBank bank;
	private final Set<String> blocked;
	private Map<Item, Integer> stock;
	private Map<Item, Integer> surplus = new HashMap<>();
	private List<Action> actions = new ArrayList<>();
	private final Deque<Item> making = new ArrayDeque<>();
	private int pickTier;
	private int fuel = 0;
	/** {@link #need} calls left (see {@link #BUDGET}). */
	private int budget = BUDGET;

	/**
	 * @param stock    inventory + base chests (copied; never modified)
	 * @param pickTier best pickaxe tier owned (0 = none)
	 * @param blocked  action keys the controller has given up on for now (failed repeatedly)
	 */
	ProjectPlanner(RecipeBank bank, Map<Item, Integer> stock, int pickTier, Set<String> blocked) {
		this.bank = bank;
		this.stock = new HashMap<>(stock);
		this.pickTier = pickTier;
		this.blocked = blocked;
	}

	/** What's left of the stock after {@link #plan} (for the Materials screen's shared pool). */
	Map<Item, Integer> stockLeft() {
		return new HashMap<>(stock);
	}

	/** Plans every demand, in order (earlier demands get first claim on the stock). */
	Plan plan(Map<Item, Integer> demands) {
		for (Map.Entry<Item, Integer> e : demands.entrySet()) {
			if (e.getValue() <= 0)
				continue;
			if (!need(e.getKey(), e.getValue(), 0, true))
				actions.add(new Missing(e.getKey(), remainingAfterStock(e.getKey(), e.getValue()), "no known way to get it"));
		}
		// Fuel for the smelts: what coal/charcoal can't cover is planned as wood.
		if (fuel > 0) {
			int coal = take(net.minecraft.world.item.Items.COAL, (fuel + 7) / 8) + take(net.minecraft.world.item.Items.CHARCOAL, (fuel + 7) / 8);
			int shortItems = fuel - coal * 8;
			if (shortItems > 0) {
				int logs = (shortItems + 5) / 6; // a log as planks smelts 6 items
				int have = takeAny(ItemSources.allLogs(), logs);
				if (logs - have > 0)
					addGather(anyWood(), logs - have);
			}
		}
		return new Plan(merge(actions), fuel);
	}

	// ------------------------------------------------------------------ resolver

	/** Everything an attempt can change, captured so a failed attempt can be undone exactly. */
	private record Snap(Map<Item, Integer> stock, Map<Item, Integer> surplus, List<Action> actions, int pickTier, int fuel) {
	}

	/** Copies the mutable planning state (before trying one way of getting an item). */
	private Snap snap() {
		return new Snap(new HashMap<>(stock), new HashMap<>(surplus), new ArrayList<>(actions), pickTier, fuel);
	}

	/** Puts back a snapshot (the attempt failed). */
	private void restore(Snap s) {
		stock = s.stock();
		surplus = s.surplus();
		actions = s.actions();
		pickTier = s.pickTier();
		fuel = s.fuel();
	}

	/** Gets {@code n} of {@code item}; returns false if impossible (in strict mode). */
	private boolean need(Item item, int n, int depth, boolean lenient) {
		n -= take(item, n);
		if (n <= 0)
			return true;
		if (depth > MAX_DEPTH || making.contains(item) || --budget < 0) {
			if (lenient)
				actions.add(new Missing(item, n, budget < 0 ? "too complex to plan" : depth > MAX_DEPTH ? "too many crafting steps" : "only made from itself"));
			return lenient;
		}
		making.push(item);
		try {
			List<Option> opts = options(item);
			for (Option o : opts) {
				Snap s = snap();
				if (o.apply(this, item, n, depth, false))
					return true;
				restore(s);
			}
			if (!lenient)
				return false;
			if (opts.isEmpty()) {
				actions.add(new Missing(item, n, blocked.contains("item:" + id(item)) ? "couldn't be found" : "no known way to get it"));
				return true;
			}
			return opts.get(0).apply(this, item, n, depth, true);
		} finally {
			making.pop();
		}
	}

	/** One way of getting an item. */
	private interface Option {
		boolean apply(ProjectPlanner p, Item item, int n, int depth, boolean lenient);
	}

	/**
	 * The ways to get {@code item}, best first (see the class comment): crafts from stock, smelts from
	 * stock, the raw source (unless held by the controller), smelts from obtainable input, other crafts.
	 * "Decompression" recipes (a block back into 9 items) are only offered when the block is in stock,
	 * and then first. Recipes in the player's recipe book sort before locked ones (faster to craft).
	 */
	private List<Option> options(Item item) {
		List<Option> out = new ArrayList<>();
		List<RecipeBank.Craft> crafts = new ArrayList<>(bank.craftsFor(item));
		crafts.removeIf(c -> decompression(c, item));
		crafts.sort(Comparator.comparingInt(c -> c.bookId() != null ? 0 : 1)); // unlocked recipes first
		List<Item> smeltIn = bank.smeltInputsFor(item);
		ItemSources.Source src = ItemSources.sourceOf(item);
		boolean srcOk = src != null && !blocked.contains(gatherKey(src)) && !blocked.contains("item:" + id(item));
		// a) crafts makeable from stock right now
		for (RecipeBank.Craft c : crafts)
			if (craftableFromStock(c))
				out.add((p, it, n, d, l) -> p.doCraft(c, n, d, l));
		// b) smelts with the input in stock
		for (Item in : smeltIn)
			if (stockOf(in) > 0)
				out.add((p, it, n, d, l) -> p.doSmelt(in, it, n, d, l));
		// c) raw source
		if (srcOk)
			out.add((p, it, n, d, l) -> p.doGather(src, n, d, l));
		// d) smelt from something obtainable
		for (Item in : smeltIn)
			if (stockOf(in) == 0)
				out.add((p, it, n, d, l) -> p.doSmelt(in, it, n, d, l));
		// e) any craft
		for (RecipeBank.Craft c : crafts)
			if (!craftableFromStock(c))
				out.add((p, it, n, d, l) -> p.doCraft(c, n, d, l));
		// Compressed blocks (iron block -> ingots) only when the block is actually in stock.
		for (RecipeBank.Craft c : bank.craftsFor(item))
			if (decompression(c, item) && craftableFromStock(c))
				out.add(0, (p, it, n, d, l) -> p.doCraft(c, n, d, l));
		return out;
	}

	/** "1 block -> 9 items" style recipes (planned only from stock, to avoid silly loops). */
	private static boolean decompression(RecipeBank.Craft c, Item result) {
		return c.filledCells() == 1 && c.count() >= 4 && !new ItemStack(result).is(ItemTags.PLANKS);
	}

	/** True if the virtual stock covers one craft of {@code c} right now. */
	private boolean craftableFromStock(RecipeBank.Craft c) {
		for (Map.Entry<List<Item>, Integer> g : c.groups().entrySet()) {
			int have = 0;
			for (Item i : g.getKey())
				have += stockOf(i);
			if (have < g.getValue())
				return false;
		}
		return true;
	}

	/**
	 * Plans crafting {@code n} items with {@code c}: resolves every ingredient group for the needed
	 * number of crafts, adds the craft, and keeps the overshoot (crafts make several at once) as surplus
	 * for later needs.
	 */
	private boolean doCraft(RecipeBank.Craft c, int n, int depth, boolean lenient) {
		int times = (n + c.count() - 1) / c.count();
		for (Map.Entry<List<Item>, Integer> g : c.groups().entrySet())
			if (!needAny(g.getKey(), g.getValue() * times, depth + 1, lenient))
				return false;
		actions.add(new Craft(c, times));
		int extra = times * c.count() - n;
		if (extra > 0)
			surplus.merge(c.result(), extra, Integer::sum);
		// A pickaxe planned here counts for later raw sources (no second pickaxe for the coal).
		pickTier = Math.max(pickTier, ItemSources.pickTier(new ItemStack(c.result())));
		return true;
	}

	/** Plans smelting {@code n} of {@code in} (resolving the input first) and counts the fuel. */
	private boolean doSmelt(Item in, Item out, int n, int depth, boolean lenient) {
		if (!need(in, n, depth + 1, lenient))
			return false;
		fuel += n;
		actions.add(new Smelt(in, out, n));
		return true;
	}

	/**
	 * Plans collecting {@code n} from a raw source. If the source needs a better pickaxe than the plan
	 * has so far, that pickaxe is planned first (recursively), except diamond with "Diamond tools: never".
	 */
	private boolean doGather(ItemSources.Source src, int n, int depth, boolean lenient) {
		if (src.pickTier() > pickTier) {
			// "Diamond tools: never" (BotConfig.projDiamond): don't plan a diamond pickaxe for this; the
			// item ends up in the "needs you" list instead (e.g. obsidian).
			if (src.pickTier() >= 4 && BotConfig.projDiamond.equals("never"))
				return false;
			Item pick = ItemSources.pickaxe(src.pickTier());
			if (!need(pick, 1, depth + 1, lenient))
				return false;
			pickTier = Math.max(pickTier, src.pickTier());
		}
		addGather(src, n);
		return true;
	}

	/** Gets {@code n} items accepted by an ingredient (any mix of its options). */
	private boolean needAny(List<Item> options, int n, int depth, boolean lenient) {
		if (options.size() == 1)
			return need(options.get(0), n, depth, lenient);
		List<Item> opts = new ArrayList<>(options);
		opts.sort(Comparator.comparingInt(i -> -stockOf(i)));
		for (Item i : opts) {
			if (n <= 0)
				break;
			n -= take(i, n);
		}
		if (n <= 0)
			return true;
		// Coal or charcoal (torches, early on): with logs in stock, smelting charcoal beats a mining
		// trip for coal (the first night's torches come from the first day's trees).
		if (opts.contains(net.minecraft.world.item.Items.CHARCOAL) && takeAnyCount(ItemSources.allLogs()) >= n) {
			Snap s = snap();
			if (need(net.minecraft.world.item.Items.CHARCOAL, n, depth, false))
				return true;
			restore(s);
		}
		// Craftable from stock right now (e.g. the planks whose logs we have)?
		for (Item i : opts) {
			Snap s = snap();
			if (makeableFromStockOnly(i, n, depth))
				return true;
			restore(s);
		}
		// All wood: gather any tree instead of insisting on one kind, but only when the ingredient really
		// takes any kind (sticks, a crafting table, a chest). (test feedback: "it's still chopping
		// a ton of wood it doesn't need; is it confusing one type of wood for another?"): dark oak planks
		// accept dark oak logs, dark oak wood and their stripped versions, which are all "logs", so this
		// shortcut gathered ANY tree for them. Oak logs never made dark oak planks, so the next plan
		// asked for wood again, forever.
		if (woodKinds(opts) <= 1) {
			for (Item i : opts) {
				Snap s = snap();
				if (need(i, n, depth, false))
					return true;
				restore(s);
			}
			return lenient && need(opts.get(0), n, depth, true);
		}
		if (allPlanks(opts)) {
			addGather(anyWood(), (n + 3) / 4);
			surplus.merge(opts.get(0), ((n + 3) / 4) * 4 - n, Integer::sum);
			return true;
		}
		if (allLogs(opts)) {
			addGather(anyWood(), n);
			return true;
		}
		for (Item i : opts) {
			Snap s = snap();
			if (need(i, n, depth, false))
				return true;
			restore(s);
		}
		return lenient && need(opts.get(0), n, depth, true);
	}

	/** Like {@link #need} but only through crafts from stock (no gathering). */
	private boolean makeableFromStockOnly(Item item, int n, int depth) {
		for (RecipeBank.Craft c : bank.craftsFor(item)) {
			if (decompression(c, item) && !craftableFromStock(c))
				continue;
			int times = (n + c.count() - 1) / c.count();
			boolean ok = true;
			for (Map.Entry<List<Item>, Integer> g : c.groups().entrySet()) {
				int want = g.getValue() * times;
				List<Item> opts = new ArrayList<>(g.getKey());
				opts.sort(Comparator.comparingInt(i -> -stockOf(i)));
				for (Item i : opts) {
					if (want <= 0)
						break;
					want -= take(i, want);
				}
				if (want > 0) {
					ok = false;
					break;
				}
			}
			if (ok) {
				actions.add(new Craft(c, times));
				int extra = times * c.count() - n;
				if (extra > 0)
					surplus.merge(item, extra, Integer::sum);
				pickTier = Math.max(pickTier, ItemSources.pickTier(new ItemStack(item)));
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ stock

	/** Virtual stock of an item: what's left of the real stock plus planned leftovers. */
	private int stockOf(Item i) {
		return stock.getOrDefault(i, 0) + surplus.getOrDefault(i, 0);
	}

	/** Takes up to {@code n} from surplus, then stock. */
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
			got += t;
		}
		return got;
	}

	/** Takes up to {@code n} from any of the items, in list order. Returns how many it got. */
	/** Virtual stock of any of these items (nothing is taken). */
	private int takeAnyCount(List<Item> items) {
		int n = 0;
		for (Item i : items)
			n += stockOf(i);
		return n;
	}

	private int takeAny(List<Item> items, int n) {
		int got = 0;
		for (Item i : items) {
			if (got >= n)
				break;
			got += take(i, n - got);
		}
		return got;
	}

	/** The amount reported for an unplannable top-level demand (at least 1). */
	private int remainingAfterStock(Item item, int n) {
		return Math.max(1, n);
	}

	// ------------------------------------------------------------------ helpers

	/** Adds a gather action (merged with others of the same source at the end). */
	private void addGather(ItemSources.Source src, int n) {
		actions.add(new Gather(src, n));
	}

	/**
	 * How many tree kinds the options cover ("oak", "dark_oak", "crimson"...), counting only logs, wood
	 * and planks; 0 if none of them is wood. "Any planks" covers many, "dark oak planks' logs" one.
	 */
	private static int woodKinds(List<Item> opts) {
		Set<String> kinds = new java.util.HashSet<>();
		for (Item i : opts) {
			ItemStack st = new ItemStack(i);
			if (!st.is(ItemTags.LOGS) && !st.is(ItemTags.PLANKS))
				continue;
			String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(i).getPath();
			if (id.startsWith("stripped_"))
				id = id.substring("stripped_".length());
			for (String suffix : new String[] { "_planks", "_log", "_wood", "_stem", "_hyphae", "_block" })
				if (id.endsWith(suffix)) {
					id = id.substring(0, id.length() - suffix.length());
					break;
				}
			kinds.add(id);
		}
		return kinds.size();
	}

	/** True if every option is planks (the ingredient is "any planks"). */
	private static boolean allPlanks(List<Item> opts) {
		for (Item i : opts)
			if (!new ItemStack(i).is(ItemTags.PLANKS))
				return false;
		return true;
	}

	/** True if every option is a log (the ingredient is "any log"). */
	private static boolean allLogs(List<Item> opts) {
		for (Item i : opts)
			if (!new ItemStack(i).is(ItemTags.LOGS))
				return false;
		return true;
	}

	private static ItemSources.@Nullable Source anyWoodCache;

	/** One source for every kind of tree. */
	static ItemSources.Source anyWood() {
		if (anyWoodCache == null) {
			Set<Item> items = new LinkedHashSet<>();
			Set<Block> blocks = new LinkedHashSet<>();
			for (Item i : ItemSources.allLogs()) {
				if (!(i instanceof BlockItem bi))
					continue;
				items.add(i);
				blocks.add(bi.getBlock());
			}
			anyWoodCache = new ItemSources.Source(ItemSources.Kind.SURFACE, "Wood", items, blocks, Set.of(), 0, null);
		}
		return anyWoodCache;
	}

	/** The attempt-tracker key of a source (same as {@link Gather#key()}), e.g. "surface:Wood". */
	static String gatherKey(ItemSources.Source s) {
		return s.kind().name().toLowerCase() + ":" + s.label();
	}

	/** The registry id of an item ("minecraft:oak_log"), used in action keys. */
	static String id(Item i) {
		return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(i).toString();
	}

	/** Merges actions with the same key (summing amounts), keeping the first position. */
	private static List<Action> merge(List<Action> in) {
		Map<String, Action> out = new LinkedHashMap<>();
		for (Action a : in) {
			Action old = out.get(a.key());
			if (old == null) {
				out.put(a.key(), a);
				continue;
			}
			Action merged;
			if (a instanceof Craft c && old instanceof Craft oc)
				merged = new Craft(oc.recipe(), oc.times() + c.times());
			else if (a instanceof Smelt s && old instanceof Smelt os)
				merged = new Smelt(os.input(), os.output(), os.count() + s.count());
			else if (a instanceof Gather g && old instanceof Gather og)
				merged = new Gather(og.source(), og.count() + g.count());
			else if (a instanceof Missing m && old instanceof Missing om)
				merged = new Missing(om.item(), om.count() + m.count(), om.why());
			else
				merged = old;
			out.put(a.key(), merged);
		}
		return new ArrayList<>(out.values());
	}
}
