package net.travelboy.minestructor.bot;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where raw materials come from in the world, and which tool tier each needs. Used by
 * {@link ProjectPlanner} to turn "I need N of X" into a gathering action when X can't be (or
 * shouldn't be) crafted or smelted.
 *
 * <h2>Source kinds</h2>
 * <ul>
 *   <li>{@link Kind#MINE}: underground blocks reached by a mining trip ({@link MineJob}): ores
 *       ({@link Ores}) and stone variants (cobblestone, cobbled deepslate, andesite, diorite,
 *       granite, tuff...). Cobblestone comes free with any tunnel.</li>
 *   <li>{@link Kind#SURFACE}: blocks broken on the surface ({@link GatherJob}): trees (any log),
 *       sand, gravel (also flint), clay, dirt, flowers, pumpkins, melons, sugar cane...</li>
 *   <li>{@link Kind#FARM}: crops grown in the player's farms ({@link FarmJob}).</li>
 *   <li>{@link Kind#HUNT}: animal drops ({@link HuntJob}): meat, leather, wool, feathers.</li>
 * </ul>
 * Anything without a source (nether/end blocks, mob-only loot, enchanted items...) is reported to
 * the player as "needs you".
 *
 * <h2>Tool tiers</h2>
 * 0 = hand, 1 = wooden pickaxe, 2 = stone, 3 = iron, 4 = diamond (vanilla harvest levels).
 */
final class ItemSources {
	enum Kind {
		MINE, SURFACE, FARM, HUNT
	}

	/**
	 * A raw source: what kind of trip, the blocks (or animals) to go after, and the pickaxe tier
	 * needed (0 = none). {@code items} are all the items this source satisfies (e.g. any log).
	 */
	record Source(Kind kind, String label, Set<Item> items, Set<Block> blocks, Set<EntityType<?>> animals, int pickTier, @Nullable Ores ore) {
	}

	private ItemSources() {
	}

	/** Pickaxe tier of an item (0 if it isn't a pickaxe). */
	static int pickTier(ItemStack s) {
		if (!s.is(ItemTags.PICKAXES))
			return 0;
		if (s.is(Items.NETHERITE_PICKAXE) || s.is(Items.DIAMOND_PICKAXE))
			return 4;
		if (s.is(Items.IRON_PICKAXE))
			return 3;
		if (s.is(Items.STONE_PICKAXE) || s.is(Items.COPPER_PICKAXE))
			return 2;
		return 1; // wooden, golden
	}

	/** Pickaxe tier a block needs to drop anything (0 = none). */
	static int tierFor(BlockState s) {
		if (!s.requiresCorrectToolForDrops())
			return 0;
		if (s.is(BlockTags.NEEDS_DIAMOND_TOOL))
			return 4;
		if (s.is(BlockTags.NEEDS_IRON_TOOL))
			return 3;
		if (s.is(BlockTags.NEEDS_STONE_TOOL))
			return 2;
		return s.is(BlockTags.MINEABLE_WITH_PICKAXE) ? 1 : 0;
	}

	/** The pickaxe for a tier. */
	static Item pickaxe(int tier) {
		return switch (tier) {
			case 4 -> Items.DIAMOND_PICKAXE;
			case 3 -> Items.IRON_PICKAXE;
			case 2 -> Items.STONE_PICKAXE;
			default -> Items.WOODEN_PICKAXE;
		};
	}

	private static final Set<Item> MINE_STONES = Set.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.ANDESITE, Items.DIORITE, Items.GRANITE, Items.TUFF,
			Items.CALCITE, Items.DRIPSTONE_BLOCK, Items.SMOOTH_BASALT);

	/**
	 * True while mining is impossible (a world too shallow for a mine). Set by ProjectController.
	 */
	static boolean miningImpossible = false;

	/**
	 * Where an item comes from in the world, or null if nowhere the bot can reach. (feature request: a "Don't
	 * mine" button; "simply tell the player what it's missing should it run out while building"): with mining off
	 * (BotConfig.noMining, or a world too shallow to mine) there's no mining source, so such items are planned as
	 * missing and listed under "Needs you", instead of a mine trip that can't happen.
	 */
	static @Nullable Source sourceOf(Item item) {
		Source s = sourceOfAny(item);
		if (s != null && s.kind() == Kind.MINE && (BotConfig.noMining || miningImpossible))
			return null;
		return s;
	}

	/** {@link #sourceOf} before the mining switch. */
	private static @Nullable Source sourceOfAny(Item item) {
		// Ores (raw drops, coal, diamonds...).
		for (Ores o : Ores.values()) {
			if (o == Ores.QUARTZ || o == Ores.DEBRIS)
				continue; // nether
			if (o.icon == item) {
				int tier = 0;
				for (Block b : o.blocks)
					tier = Math.max(tier, tierFor(b.defaultBlockState()));
				return new Source(Kind.MINE, o.label, Set.of(item), new LinkedHashSet<>(o.blocks), Set.of(), tier, o);
			}
		}
		if (MINE_STONES.contains(item)) {
			Set<Block> blocks = new LinkedHashSet<>();
			if (item == Items.COBBLESTONE)
				blocks.add(Blocks.STONE);
			else if (item == Items.COBBLED_DEEPSLATE)
				blocks.add(Blocks.DEEPSLATE);
			else if (item instanceof BlockItem bi)
				blocks.add(bi.getBlock());
			return new Source(Kind.MINE, MaterialReport.itemName(item), Set.of(item), blocks, Set.of(), 1, null);
		}
		// Trees: one source for every log type (the planner asks for "any log" when the wood doesn't matter).
		if (new ItemStack(item).is(ItemTags.LOGS) && !BuiltInRegistries.ITEM.getKey(item).getPath().startsWith("stripped_")) {
			Block b = item instanceof BlockItem bi ? bi.getBlock() : null;
			if (b != null && !new ItemStack(item).is(ItemTags.NON_FLAMMABLE_WOOD))
				return new Source(Kind.SURFACE, MaterialReport.itemName(item), Set.of(item), Set.of(b), Set.of(), 0, null);
		}
		if (item == Items.FLINT)
			return new Source(Kind.SURFACE, "Flint (from gravel)", Set.of(Items.FLINT), Set.of(Blocks.GRAVEL), Set.of(), 0, null);
		if (item == Items.CLAY_BALL)
			return new Source(Kind.SURFACE, "Clay", Set.of(Items.CLAY_BALL), Set.of(Blocks.CLAY), Set.of(), 0, null);
		if (item == Items.WHEAT_SEEDS)
			return new Source(Kind.SURFACE, "Seeds (from grass)", Set.of(Items.WHEAT_SEEDS), Set.of(Blocks.SHORT_GRASS, Blocks.TALL_GRASS), Set.of(), 0, null);
		// Cocoa pods grow on jungle trunks only: usually found on an expedition (ExpeditionJob).
		if (item == Items.COCOA_BEANS)
			return new Source(Kind.SURFACE, "Cocoa beans", Set.of(Items.COCOA_BEANS), Set.of(Blocks.COCOA), Set.of(), 0, null);
		// Farm crops.
		if (isCrop(item))
			return new Source(Kind.FARM, MaterialReport.itemName(item), Set.of(item), Set.of(), Set.of(), 0, null);
		// Animals.
		Set<EntityType<?>> animals = animalsFor(item);
		if (!animals.isEmpty())
			return new Source(Kind.HUNT, MaterialReport.itemName(item), Set.of(item), Set.of(), animals, 0, null);
		// Natural surface blocks that drop themselves. The pickaxe tier comes from
		// the block (sandstone and terracotta drop nothing when broken by hand).
		// Dirt mostly lies under grass, which drops dirt too (a dirt run used to find only the odd
		// bare patch).
		if (item == Items.DIRT)
			return new Source(Kind.SURFACE, MaterialReport.itemName(item), Set.of(item), Set.of(Blocks.DIRT, Blocks.GRASS_BLOCK), Set.of(), 0, null);
		if (item instanceof BlockItem bi && SURFACE_BLOCKS.contains(bi.getBlock()))
			return new Source(Kind.SURFACE, MaterialReport.itemName(item), Set.of(item), Set.of(bi.getBlock()), Set.of(), tierFor(bi.getBlock().defaultBlockState()), null);
		return null;
	}

	/**
	 * Natural blocks found on the surface that drop THEMSELVES when broken without silk touch or
	 * shears. Clay, melon and snow blocks were listed but drop clay balls, melon
	 * slices and snowballs (the planner crafts the blocks from those instead), and vines drop nothing
	 * without shears; gathering them could never make progress.
	 */
	private static final Set<Block> SURFACE_BLOCKS = Set.of(Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.PUMPKIN,
			Blocks.SUGAR_CANE, Blocks.CACTUS, Blocks.BAMBOO, Blocks.DANDELION, Blocks.POPPY, Blocks.BLUE_ORCHID, Blocks.ALLIUM, Blocks.AZURE_BLUET,
			Blocks.RED_TULIP, Blocks.ORANGE_TULIP, Blocks.WHITE_TULIP, Blocks.PINK_TULIP, Blocks.OXEYE_DAISY, Blocks.CORNFLOWER, Blocks.LILY_OF_THE_VALLEY,
			Blocks.SUNFLOWER, Blocks.LILAC, Blocks.ROSE_BUSH, Blocks.PEONY, Blocks.MOSS_BLOCK, Blocks.MUD, Blocks.SANDSTONE, Blocks.RED_SANDSTONE,
			Blocks.TERRACOTTA, Blocks.BROWN_MUSHROOM, Blocks.RED_MUSHROOM, Blocks.LILY_PAD, Blocks.SWEET_BERRY_BUSH);

	/**
	 * Blocks worth writing down when seen on an expedition ({@link Atlas}, the world survey): every
	 * surface material the planner can gather, natural logs, cocoa, melons, berry bushes, clay,
	 * exposed ores, and village signs (bells, hay bales).
	 */
	static boolean surveyWorthy(BlockState s) {
		Block b = s.getBlock();
		if (SURFACE_BLOCKS.contains(b) || b == Blocks.COCOA || b == Blocks.MELON || b == Blocks.CLAY || b == Blocks.BELL || b == Blocks.HAY_BLOCK)
			return true;
		if (s.is(BlockTags.LOGS) && !BuiltInRegistries.BLOCK.getKey(b).getPath().startsWith("stripped_"))
			return true;
		for (Ores o : Ores.values())
			if (o.blocks.contains(b))
				return true;
		return false;
	}

	/** Items a farm can produce (also what the player may be growing). */
	static boolean isCrop(Item i) {
		return i == Items.WHEAT || i == Items.CARROT || i == Items.POTATO || i == Items.BEETROOT || i == Items.BEETROOT_SEEDS || i == Items.MELON_SLICE
				|| i == Items.NETHER_WART || i == Items.SWEET_BERRIES || i == Items.TORCHFLOWER_SEEDS;
	}

	/** Animals whose drops include the item. */
	static Set<EntityType<?>> animalsFor(Item i) {
		Set<EntityType<?>> out = new LinkedHashSet<>();
		if (i == Items.BEEF || i == Items.LEATHER)
			out.add(EntityTypes.COW);
		if (i == Items.PORKCHOP)
			out.add(EntityTypes.PIG);
		if (i == Items.MUTTON || i == Items.WOOL.pick(net.minecraft.world.item.DyeColor.WHITE))
			out.add(EntityTypes.SHEEP);
		if (i == Items.CHICKEN || i == Items.FEATHER)
			out.add(EntityTypes.CHICKEN);
		if (i == Items.RABBIT || i == Items.RABBIT_HIDE)
			out.add(EntityTypes.RABBIT);
		return out;
	}

	/** Food animals (for keeping the food stock up). */
	static final Set<EntityType<?>> FOOD_ANIMALS = Set.of(EntityTypes.COW, EntityTypes.PIG, EntityTypes.SHEEP, EntityTypes.CHICKEN, EntityTypes.RABBIT);

	/** Raw foods that are better cooked, and what they cook into. */
	static final Map<Item, Item> COOK = Map.of(Items.BEEF, Items.COOKED_BEEF, Items.PORKCHOP, Items.COOKED_PORKCHOP, Items.MUTTON, Items.COOKED_MUTTON,
			Items.CHICKEN, Items.COOKED_CHICKEN, Items.RABBIT, Items.COOKED_RABBIT, Items.COD, Items.COOKED_COD, Items.SALMON, Items.COOKED_SALMON,
			Items.POTATO, Items.BAKED_POTATO);

	/** All log items (for "any wood"). */
	static List<Item> allLogs() {
		List<Item> out = new ArrayList<>();
		for (Item i : RecipeBank.tag(ItemTags.LOGS_THAT_BURN))
			if (!BuiltInRegistries.ITEM.getKey(i).getPath().startsWith("stripped_"))
				out.add(i);
		return out;
	}
}
