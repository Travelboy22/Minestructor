package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.travelboy.minestructor.compat.RecipeDisplayId;
import net.minecraft.world.level.Level;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;

import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything the bot knows about how items are made, for PLANNING (project mode).
 *
 * <h2>Sources (1.21.1)</h2>
 * On 1.21.1 the client is sent every recipe the server has, so the level's recipe manager is the whole truth
 * (vanilla and modded). Recipes the player has unlocked carry a recipe-book id ({@link RecipeDisplayId}, holding the
 * {@code RecipeHolder}) and are crafted with recipe-book clicks; the others are crafted by {@link ManualCraftJob},
 * which places the ingredients in the grid by hand (allowed unless the server enables {@code doLimitedCrafting}).
 * A built-in table ({@link #addFallbacks}) covers the bot's own survival basics in case anything can't be read.
 *
 * <h2>Shapes</h2>
 * A {@link Craft} stores the grid as {@code w x h} cells (row-major), each cell a list of
 * acceptable items (empty = empty cell). Shapeless recipes have {@code w = 0}; their cells are
 * just the ingredient list. Smelting is stored as input -> result ({@link #smeltResult}).
 *
 * <h2>Porting notes</h2>
 * The 26.x branches read recipe-book displays and the game's data packs instead (since 1.21.2 the client only gets
 * unlocked recipes). Here: {@code ShapedRecipe#getIngredients/getWidth/getHeight}, {@code ShapelessRecipe},
 * {@code SmeltingRecipe}, {@code Recipe#getResultItem(RegistryAccess)}, {@code Ingredient#getItems}.
 */
final class RecipeBank {
	/**
	 * A crafting recipe.
	 *
	 * @param result  the item made
	 * @param count   how many one craft makes
	 * @param w       grid width (0 = shapeless)
	 * @param h       grid height (0 = shapeless)
	 * @param cells   per grid cell (row-major) the acceptable items; an empty list is an empty cell
	 * @param bookId  recipe-book id when the recipe is unlocked (craftable with recipe-book clicks), else null
	 */
	record Craft(Item result, int count, int w, int h, List<List<Item>> cells, @Nullable RecipeDisplayId bookId) {
		/** Fits the inventory's 2x2 grid. */
		boolean small() {
			if (w == 0)
				return filledCells() <= 4;
			return w <= 2 && h <= 2;
		}

		/** How many grid cells hold an ingredient. */
		int filledCells() {
			int n = 0;
			for (List<Item> c : cells)
				if (!c.isEmpty())
					n++;
			return n;
		}

		/** Ingredient groups for one craft: each distinct option list and how many cells use it. */
		Map<List<Item>, Integer> groups() {
			Map<List<Item>, Integer> g = new LinkedHashMap<>();
			for (List<Item> c : cells)
				if (!c.isEmpty())
					g.merge(c, 1, Integer::sum);
			return g;
		}
	}

	private final Map<Item, List<Craft>> crafts = new HashMap<>();
	private final Map<Item, Item> smelt = new HashMap<>();
	private final Map<Item, List<Item>> smeltInputs = new HashMap<>();
	private final Set<Item> bookResults = new HashSet<>();

	private static @Nullable RecipeBank cached;
	private static long cachedAt = 0;
	private static int cachedBookSize = -1;

	private RecipeBank() {
	}

	/**
	 * The current recipe knowledge. Rebuilt when the recipe book changed size or every 30 s
	 * (cheap: a few hundred entries).
	 */
	static RecipeBank get() {
		Minecraft mc = Minecraft.getInstance();
		int bookSize = 0;
		if (mc.player != null)
			for (RecipeCollection c : mc.player.getRecipeBook().getCollections())
				bookSize += c.getRecipes().size();
		long now = System.currentTimeMillis();
		if (cached == null || bookSize != cachedBookSize || now - cachedAt > 30_000) {
			cached = build();
			cachedAt = now;
			cachedBookSize = bookSize;
		}
		return cached;
	}

	/** Forget the cache (world change, or the data-pack recipes finished loading). */
	static void reset() {
		cached = null;
	}

	/** Forget everything, including the data-pack recipes (world change: other registries, other mods' data). */
	static void resetForWorld() {
		cached = null;
	}

	/** Every known crafting recipe that makes {@code item} (empty list if none). */
	List<Craft> craftsFor(Item item) {
		return crafts.getOrDefault(item, List.of());
	}

	/** What smelting this item gives, or null. */
	@Nullable
	Item smeltResult(Item input) {
		return smelt.get(input);
	}

	/** Items that smelt into {@code result}. */
	List<Item> smeltInputsFor(Item result) {
		return smeltInputs.getOrDefault(result, List.of());
	}

	/** True if the recipe book knows at least one recipe for the item. */
	boolean inBook(Item item) {
		return bookResults.contains(item);
	}

	// ------------------------------------------------------------------ building

	/**
	 * Builds a fresh bank from the three sources, in priority order (see the class comment). A recipe
	 * seen again from a later source is merged (see {@link #addCraft}).
	 */
	private static RecipeBank build() {
		RecipeBank b = new RecipeBank();
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null)
			return b;
		// 1.21.1: the client is sent every recipe of the server (not only the unlocked ones, as since 1.21.2), so
		// the level's recipe manager is the whole truth, modded recipes included. Unlocked ones get a recipe-book id.
		RegistryAccess ra = level.registryAccess();
		try {
			for (RecipeHolder<?> h : level.getRecipeManager().getRecipes())
				b.addRecipe(h, player.getRecipeBook().contains(h) ? new RecipeDisplayId(h) : null, ra);
		} catch (Throwable t) {
			MinestructorMod.LOGGER.warn("Minestructor: couldn't read the recipes; using the built-in table", t);
		}
		b.addFallbacks();
		return b;
	}

	/**
	 * Adds one recipe: shaped and shapeless crafting become {@link Craft}s, furnace smelting becomes input -> result
	 * (blasting, smoking and campfire recipes are skipped: every one of them also exists for the plain furnace).
	 * Anything odd is ignored, so one strange modded recipe never breaks the rest.
	 */
	private void addRecipe(RecipeHolder<?> h, @Nullable RecipeDisplayId id, RegistryAccess ra) {
		try {
			if (h.value() instanceof ShapedRecipe s) {
				ItemStack r = s.getResultItem(ra);
				if (r.isEmpty())
					return;
				List<List<Item>> cells = new ArrayList<>();
				for (Ingredient ing : s.getIngredients())
					cells.add(items(ing));
				addCraft(new Craft(r.getItem(), r.getCount(), s.getWidth(), s.getHeight(), cells, id));
			} else if (h.value() instanceof ShapelessRecipe s) {
				ItemStack r = s.getResultItem(ra);
				if (r.isEmpty())
					return;
				List<List<Item>> cells = new ArrayList<>();
				for (Ingredient ing : s.getIngredients()) {
					List<Item> opts = items(ing);
					if (opts.isEmpty())
						return; // can't make sense of this ingredient
					cells.add(opts);
				}
				addCraft(new Craft(r.getItem(), r.getCount(), 0, 0, cells, id));
			} else if (h.value() instanceof SmeltingRecipe s) {
				ItemStack r = s.getResultItem(ra);
				if (r.isEmpty() || s.getIngredients().isEmpty())
					return;
				for (Item in : items(s.getIngredients().get(0)))
					addSmelt(in, r.getItem());
			}
		} catch (Throwable ignored) {
			// one odd modded recipe never breaks the rest
		}
	}

	/** The distinct items an ingredient accepts (tags resolved through the client's tags). */
	static List<Item> items(Ingredient ing) {
		List<Item> out = new ArrayList<>();
		for (ItemStack s : ing.getItems())
			if (!s.isEmpty() && !out.contains(s.getItem()))
				out.add(s.getItem());
		return out;
	}

	/** Every known crafting recipe (for the Craft screen's list). */
	List<Craft> allCrafts() {
		List<Craft> out = new ArrayList<>();
		for (List<Craft> l : crafts.values())
			out.addAll(l);
		return out;
	}

	/**
	 * Stores a recipe unless the same grid is already known for that result; a duplicate that brings a
	 * recipe-book id upgrades the stored one (so the faster recipe-book crafting is used).
	 */
	private void addCraft(Craft c) {
		List<Craft> list = crafts.computeIfAbsent(c.result(), k -> new ArrayList<>());
		for (int i = 0; i < list.size(); i++) {
			Craft o = list.get(i);
			if (o.cells().equals(c.cells()) && o.w() == c.w() && o.h() == c.h()) {
				if (o.bookId() == null && c.bookId() != null)
					list.set(i, c); // same recipe, now with a recipe-book id
				if (c.bookId() != null)
					bookResults.add(c.result());
				return;
			}
		}
		list.add(c);
		if (c.bookId() != null)
			bookResults.add(c.result());
	}

	/** Stores a smelting recipe both ways (input -> result for {@link #smeltResult}, result -> inputs for planning). */
	private void addSmelt(Item in, Item out) {
		smelt.putIfAbsent(in, out);
		List<Item> l = smeltInputs.computeIfAbsent(out, k -> new ArrayList<>());
		if (!l.contains(in))
			l.add(in);
	}

	// ------------------------------------------------------------------ built-in table

	/** Items in an item tag (resolved through the client's tag bindings). */
	static List<Item> tag(TagKey<Item> tag) {
		List<Item> out = new ArrayList<>();
		for (Item i : BuiltInRegistries.ITEM)
			if (new ItemStack(i).is(tag))
				out.add(i);
		return out;
	}

	/** The item with this id ("oak_log" or "minecraft:oak_log"), or null if it doesn't exist in this version. */
	private static @Nullable Item item(String id) {
		ResourceLocation rl = ResourceLocation.tryParse(id.contains(":") ? id : "minecraft:" + id);
		if (rl == null)
			return null;
		return BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
	}

	/**
	 * Adds a shaped recipe from a compact pattern, only if no recipe for the result is known yet.
	 * {@code key} maps pattern letters to the acceptable items for that cell (see
	 * {@link #addFallbacks} for the letters used). Skipped when any letter has no items (e.g. an item
	 * that doesn't exist in this version).
	 */
	private void fallback(String result, int count, String[] rows, Map<Character, List<Item>> key) {
		Item r = item(result);
		if (r == null || crafts.containsKey(r))
			return;
		int h = rows.length, w = 0;
		for (String row : rows)
			w = Math.max(w, row.length());
		List<List<Item>> cells = new ArrayList<>();
		for (String row : rows)
			for (int x = 0; x < w; x++) {
				char ch = x < row.length() ? row.charAt(x) : ' ';
				List<Item> opts = ch == ' ' ? List.of() : key.get(ch);
				if (opts == null || (ch != ' ' && opts.isEmpty()))
					return;
				cells.add(opts);
			}
		addCraft(new Craft(r, count, w, h, cells, null));
	}

	/** A one-item option list for a pattern key (empty if the item doesn't exist, which skips the recipe). */
	private static List<Item> one(String id) {
		Item i = item(id);
		return i == null ? List.of() : List.of(i);
	}

	/**
	 * The built-in vanilla recipes (only for results with no recipe known yet). Pattern letters:
	 * P any planks, S stick, C stone tool material, K stone crafting material, I iron ingot, D diamond,
	 * O coal or charcoal, H wheat, M the tool/armor material, Q planks of one wood, B the base block of
	 * a stairs/slab/wall, W white wool (bed). Also planks from every log/wood/stem type, the common
	 * smelts, and every burnable log -> charcoal.
	 */
	private void addFallbacks() {
		List<Item> planks = tag(ItemTags.PLANKS);
		List<Item> stoneTool = tag(ItemTags.STONE_TOOL_MATERIALS);
		List<Item> stoneCraft = tag(ItemTags.STONE_CRAFTING_MATERIALS);
		List<Item> coal = List.of(Items.COAL, Items.CHARCOAL);
		Map<Character, List<Item>> k = new HashMap<>();

		// Planks from every log type (oak_log, oak_wood, stripped_* -> oak_planks), x4.
		for (Item p : planks) {
			String id = BuiltInRegistries.ITEM.getKey(p).getPath();
			if (!id.endsWith("_planks"))
				continue;
			String wood = id.substring(0, id.length() - "_planks".length());
			List<Item> logs = new ArrayList<>();
			for (String suffix : new String[] { "_log", "_wood", "_stem", "_hyphae" }) {
				Item a = item(wood + suffix), s = item("stripped_" + wood + suffix);
				if (a != null)
					logs.add(a);
				if (s != null)
					logs.add(s);
			}
			if (wood.equals("bamboo"))
				logs.add(Items.BAMBOO_BLOCK);
			if (!logs.isEmpty() && !crafts.containsKey(p))
				addCraft(new Craft(p, 4, 0, 0, List.of(logs), null));
		}
		k.put('P', planks);
		k.put('S', one("stick"));
		k.put('C', stoneTool);
		k.put('K', stoneCraft);
		k.put('I', one("iron_ingot"));
		k.put('D', one("diamond"));
		k.put('O', coal);
		k.put('H', one("wheat"));
		fallback("stick", 4, new String[] { "P", "P" }, k);
		fallback("crafting_table", 1, new String[] { "PP", "PP" }, k);
		fallback("chest", 1, new String[] { "PPP", "P P", "PPP" }, k);
		fallback("furnace", 1, new String[] { "KKK", "K K", "KKK" }, k);
		fallback("torch", 4, new String[] { "O", "S" }, k);
		fallback("bread", 1, new String[] { "HHH" }, k);
		// A white bed needs WHITE wool (other colours make other beds, and the grid would show those).
		Map<Character, List<Item>> bed = new HashMap<>(k);
		bed.put('W', List.of(Items.WHITE_WOOL));
		fallback("white_bed", 1, new String[] { "WWW", "PPP" }, bed);
		fallback("shield", 1, new String[] { "PIP", "PPP", " P " }, k);
		fallback("ladder", 3, new String[] { "S S", "SSS", "S S" }, k);
		fallback("bucket", 1, new String[] { "I I", " I " }, k);
		String[][] tools = { { "wooden", "P" }, { "stone", "C" }, { "iron", "I" }, { "diamond", "D" } };
		for (String[] t : tools) {
			Map<Character, List<Item>> m = new HashMap<>(k);
			m.put('M', k.get(t[1].charAt(0)));
			fallback(t[0] + "_pickaxe", 1, new String[] { "MMM", " S ", " S " }, m);
			fallback(t[0] + "_axe", 1, new String[] { "MM", "MS", " S" }, m);
			fallback(t[0] + "_shovel", 1, new String[] { "M", "S", "S" }, m);
			fallback(t[0] + "_sword", 1, new String[] { "M", "M", "S" }, m);
			fallback(t[0] + "_hoe", 1, new String[] { "MM", " S", " S" }, m);
		}
		for (String a : new String[] { "iron", "diamond" }) {
			Map<Character, List<Item>> m = new HashMap<>(k);
			m.put('M', k.get(a.equals("iron") ? 'I' : 'D'));
			fallback(a + "_helmet", 1, new String[] { "MMM", "M M" }, m);
			fallback(a + "_chestplate", 1, new String[] { "M M", "MMM", "MMM" }, m);
			fallback(a + "_leggings", 1, new String[] { "MMM", "M M", "M M" }, m);
			fallback(a + "_boots", 1, new String[] { "M M", "M M" }, m);
		}
		// Fence gates for every wood: stick, planks(same wood), stick / stick, planks, stick.
		for (Item p : planks) {
			String id = BuiltInRegistries.ITEM.getKey(p).getPath();
			if (!id.endsWith("_planks"))
				continue;
			String wood = id.substring(0, id.length() - "_planks".length());
			Map<Character, List<Item>> m = new HashMap<>(k);
			m.put('Q', List.of(p));
			fallback(wood + "_fence_gate", 1, new String[] { "SQS", "SQS" }, m);
			fallback(wood + "_fence", 3, new String[] { "QSQ", "QSQ" }, m);
		}
		// Generic building patterns: X_stairs / X_slab / X_wall from X (or X_planks, X + "s").
		for (Item i : BuiltInRegistries.ITEM) {
			String id = BuiltInRegistries.ITEM.getKey(i).getPath();
			if (crafts.containsKey(i))
				continue;
			String base = null, kind = null;
			for (String suf : new String[] { "_stairs", "_slab", "_wall" })
				if (id.endsWith(suf)) {
					base = id.substring(0, id.length() - suf.length());
					kind = suf;
				}
			if (base == null)
				continue;
			Item b = null;
			// The plain name is tried LAST. "brick", "nether_brick" and "quartz" are
			// items, but their stairs/slabs/walls are made from the blocks ("bricks", "quartz_block"), and
			// bamboo stairs come from bamboo planks, not the bamboo block.
			for (String cand : new String[] { base + "s", base + "_planks", base + "_block", base }) {
				b = item(cand);
				if (b != null && b != Items.AIR)
					break;
				b = null;
			}
			if (b == null)
				continue;
			Map<Character, List<Item>> m = new HashMap<>(k);
			m.put('B', List.of(b));
			switch (kind) {
				case "_stairs" -> fallback(id, 4, new String[] { "B  ", "BB ", "BBB" }, m);
				case "_slab" -> fallback(id, 6, new String[] { "BBB" }, m);
				default -> fallback(id, 6, new String[] { "BBB", "BBB" }, m);
			}
		}
		// Common smelting (furnaces don't need unlocked recipes; this is only for planning).
		String[][] smelts = { { "raw_iron", "iron_ingot" }, { "raw_gold", "gold_ingot" }, { "raw_copper", "copper_ingot" }, { "cobblestone", "stone" },
				{ "stone", "smooth_stone" }, { "sand", "glass" }, { "red_sand", "glass" }, { "clay_ball", "brick" }, { "clay", "terracotta" },
				{ "cobbled_deepslate", "deepslate" }, { "netherrack", "nether_brick" }, { "stone_bricks", "cracked_stone_bricks" },
				{ "sandstone", "smooth_sandstone" }, { "red_sandstone", "smooth_red_sandstone" }, { "beef", "cooked_beef" }, { "porkchop", "cooked_porkchop" },
				{ "mutton", "cooked_mutton" }, { "chicken", "cooked_chicken" }, { "rabbit", "cooked_rabbit" }, { "cod", "cooked_cod" },
				{ "salmon", "cooked_salmon" }, { "potato", "baked_potato" }, { "kelp", "dried_kelp" }, { "cactus", "green_dye" } };
		for (String[] s : smelts) {
			Item in = item(s[0]), out = item(s[1]);
			if (in != null && out != null && !smelt.containsKey(in))
				addSmelt(in, out);
		}
		for (Item log : tag(ItemTags.LOGS_THAT_BURN))
			if (!smelt.containsKey(log))
				addSmelt(log, Items.CHARCOAL);
	}
}
