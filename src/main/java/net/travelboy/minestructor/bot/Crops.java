package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AttachedStemBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

/**
 * Farming knowledge: what counts as a farm block, what's ripe, how each crop is harvested, and
 * which seed replants it.
 * <p>
 * Ripeness uses block-state ages ({@code CropBlock#isMaxAge}, NetherWart AGE 3, sweet berry AGE
 * >= 2). Melons/pumpkins are only harvested when an attached stem faces them (so decorative
 * pumpkins elsewhere are left alone). Column plants (sugar cane, bamboo, cactus) are cut at the
 * SECOND block, which drops everything above and leaves the base to regrow. Generic
 * {@code CropBlock} subclasses (including modded crops) are supported through {@code asItem()},
 * which for crops is their seed item.
 *
 * <h2>Every kind of farm</h2>
 * User, 24 Oct 20:03: "need to program in the multiple types of farms, like for sugar cane farms you never break the bottom
 * block cause it needs it to grow, you only break melon and pumpkin blocks and not the stems, bamboo should favor a sword as
 * a tool cause it's faster, and it doesn't break the bottom block, you know like that but for all farms". The rules, farm by
 * farm:
 * <ul>
 *   <li><b>Wheat, carrots, potatoes, beetroot</b> (farmland), <b>nether wart</b> (soul sand): broken when fully grown,
 *       replanted with the same seed. By hand (a tool wears for nothing).</li>
 *   <li><b>Melons, pumpkins</b>: only the fruit, only where an attached stem points at it; never the stems. With an axe
 *       (faster). A missing stem is replanted from its seeds like a crop.</li>
 *   <li><b>Sugar cane, cactus, bamboo</b>: cut at the second block, never the bottom one (it regrows); everything above
 *       comes down with it. Bamboo with a sword (it breaks at once), else an axe; cactus and cane by hand (a sword or axe
 *       would wear for nothing).</li>
 *   <li><b>Cocoa</b> (on jungle logs): picked when ripe, and a bean planted back on the same side of the same log.</li>
 *   <li><b>Sweet berries, glow berries</b> (cave vines): picked with a right-click, the bush or vine stays.</li>
 *   <li><b>Torchflowers, pitcher plants</b>: never harvested (they don't give their seeds back).</li>
 * </ul>
 * Kelp (underwater) isn't farmed.
 */
final class Crops {
	/** How a task is carried out. */
	enum Kind {
		/** Break and replant the same seed (wheat, carrots, potatoes, beetroot, nether wart). */
		CROP,
		/** Break the fruit, leave the stem (melon, pumpkin). */
		FRUIT,
		/** Break the second block of a column so the bottom regrows (sugar cane, bamboo, cactus). */
		COLUMN,
		/** Right-click to pick (sweet berries, glow berries). */
		BERRY,
		/** Empty soil that should have a crop: plant it. */
		PLANT,
		/** A ripe cocoa pod: break it (planted back later). */
		COCOA,
		/** The empty spot of a cocoa pod beside its jungle log: plant a bean on the log's side. */
		COCOA_PLANT
	}

	/** Something to do at {@code pos} (the crop block, or for PLANT the air above the soil); {@code seed} replants it. */
	record Task(Kind kind, BlockPos pos, @Nullable Item seed) {
	}

	private Crops() {
	}

	/** A block that belongs to a farm (used to find farms automatically); each column plant is counted once, at its base. */
	static boolean isFarmCell(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		Block b = s.getBlock();
		if (s.is(Blocks.FARMLAND) || b instanceof NetherWartBlock || b instanceof SweetBerryBushBlock || b instanceof StemBlock || b instanceof AttachedStemBlock)
			return true;
		if (b instanceof CocoaBlock || hasBerries(s))
			return true; // Cocoa on jungle logs, glow berry vines
		if (b instanceof SugarCaneBlock || b instanceof BambooStalkBlock || b instanceof CactusBlock)
			return !level.getBlockState(p.below()).is(b); // count each column once
		return false;
	}

	/** The seed that plants this crop (wheat → wheat seeds, carrots → carrot, ...), or null if it isn't a replantable crop. */
	static @Nullable Item seedOf(BlockState s) {
		Block b = s.getBlock();
		if (b == Blocks.WHEAT)
			return Items.WHEAT_SEEDS;
		if (b == Blocks.CARROTS)
			return Items.CARROT;
		if (b == Blocks.POTATOES)
			return Items.POTATO;
		if (b == Blocks.BEETROOTS)
			return Items.BEETROOT_SEEDS;
		if (b == Blocks.NETHER_WART)
			return Items.NETHER_WART;
		if (b == Blocks.TORCHFLOWER_CROP)
			return Items.TORCHFLOWER_SEEDS;
		// Stems (a trampled or broken one is planted back from its seeds), cocoa
		if (b == Blocks.MELON_STEM || b == Blocks.ATTACHED_MELON_STEM)
			return Items.MELON_SEEDS;
		if (b == Blocks.PUMPKIN_STEM || b == Blocks.ATTACHED_PUMPKIN_STEM)
			return Items.PUMPKIN_SEEDS;
		if (b instanceof CocoaBlock)
			return Items.COCOA_BEANS;
		if (b instanceof CropBlock) {
			ItemStack clone = new ItemStack(b.asItem());
			return clone.isEmpty() || clone.is(Items.AIR) ? null : clone.getItem();
		}
		return null;
	}

	/** Can this seed be planted on this soil? (Nether wart on soul sand, everything else on farmland.) */
	static boolean soilFits(BlockState soil, Item seed) {
		if (seed == Items.NETHER_WART)
			return soil.is(Blocks.SOUL_SAND);
		return soil.is(Blocks.FARMLAND);
	}

	/** True for farmland and soul sand. */
	static boolean isSoil(BlockState s) {
		return s.is(Blocks.FARMLAND) || s.is(Blocks.SOUL_SAND);
	}

	/** What to do with the block at {@code p} right now (harvest kinds only), or null if nothing. */
	static @Nullable Task taskAt(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		Block b = s.getBlock();
		if (b == Blocks.TORCHFLOWER_CROP || b == Blocks.PITCHER_CROP)
			return null; // They don't give their seeds back
		if (b instanceof CropBlock c) {
			return c.isMaxAge(s) ? new Task(Kind.CROP, p, seedOf(s)) : null;
		}
		if (b instanceof CocoaBlock)
			return s.getValue(CocoaBlock.AGE) >= CocoaBlock.MAX_AGE ? new Task(Kind.COCOA, p, Items.COCOA_BEANS) : null;
		if (hasBerries(s)) // Glow berries on cave vines
			return new Task(Kind.BERRY, p, null);
		if (b instanceof NetherWartBlock) {
			return s.getValue(NetherWartBlock.AGE) >= 3 ? new Task(Kind.CROP, p, Items.NETHER_WART) : null;
		}
		if (b instanceof SweetBerryBushBlock) {
			return s.getValue(SweetBerryBushBlock.AGE) >= 2 ? new Task(Kind.BERRY, p, null) : null;
		}
		if (s.is(Blocks.PUMPKIN) || s.is(Blocks.MELON)) {
			for (Direction d : Direction.Plane.HORIZONTAL) {
				BlockState n = level.getBlockState(p.relative(d));
				if (n.getBlock() instanceof AttachedStemBlock && n.getValue(AttachedStemBlock.FACING) == d.getOpposite())
					return new Task(Kind.FRUIT, p, null);
			}
			return null;
		}
		if (b instanceof SugarCaneBlock || b instanceof BambooStalkBlock || b instanceof CactusBlock) {
			// The second block of a column: breaking it drops everything above and leaves the bottom to regrow.
			if (level.getBlockState(p.below()).is(b) && !level.getBlockState(p.below(2)).is(b))
				return new Task(Kind.COLUMN, p, null);
			return null;
		}
		return null;
	}

	/** Cave vines carrying glow berries. */
	static boolean hasBerries(BlockState s) {
		return (s.is(Blocks.CAVE_VINES) || s.is(Blocks.CAVE_VINES_PLANT)) && s.hasProperty(BlockStateProperties.BERRIES) && s.getValue(BlockStateProperties.BERRIES);
	}

	/**
	 * The tool to harvest {@code s} with, best first (bamboo: a sword breaks it at once, else an axe; melons and
	 * pumpkins: an axe; cocoa: an axe), an empty list for "by hand, no tool" (cactus, cane, crops: a tool would only wear),
	 * or null for "whatever is in hand".
	 */
	static java.util.@Nullable List<net.minecraft.tags.TagKey<Item>> toolFor(BlockState s) {
		Block b = s.getBlock();
		if (b instanceof BambooStalkBlock)
			return java.util.List.of(net.minecraft.tags.ItemTags.SWORDS, net.minecraft.tags.ItemTags.AXES);
		if (s.is(Blocks.MELON) || s.is(Blocks.PUMPKIN) || b instanceof CocoaBlock)
			return java.util.List.of(net.minecraft.tags.ItemTags.AXES);
		if (b instanceof CactusBlock || b instanceof SugarCaneBlock || b instanceof CropBlock || b instanceof NetherWartBlock)
			return java.util.List.of();
		return null;
	}

	/** The jungle log a cocoa pod (or its spot, facing {@code facing}) hangs on. */
	static BlockPos cocoaLog(BlockPos pod, Direction facing) {
		return pod.relative(facing);
	}

	/** The crop growing on this soil right now (to remember for replanting), or null. */
	static @Nullable Item cropOn(Level level, BlockPos soil) {
		return seedOf(level.getBlockState(soil.above()));
	}
}
