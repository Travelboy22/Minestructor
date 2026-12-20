package net.travelboy.minestructor.bot;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * The resources the miner can go after: display name, the item that drops (used as the icon and
 * for counting what was mined), the best Y level to dig at, and the blocks they come from
 * (stone and deepslate variants).
 * <p>
 * Best heights follow the 1.18+ ore distribution (e.g. diamonds/redstone near the bottom of the
 * world, iron around 16, coal/copper around 48). {@link #autoY} picks one height for a mix of
 * targets: -58 if diamonds or redstone are wanted, otherwise the average, never closer than 6
 * blocks to the world floor (bedrock).
 * <p>
 * To support a new ore (or modded ore), add an entry with its blocks; everything else (the menu
 * chips, visibility checks, the ore finder) picks it up automatically.
 */
public enum Ores {
	COAL("Coal", Items.COAL, 48, Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE),
	IRON("Iron", Items.RAW_IRON, 16, Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE),
	COPPER("Copper", Items.RAW_COPPER, 48, Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE),
	GOLD("Gold", Items.RAW_GOLD, -16, Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE),
	REDSTONE("Redstone", Items.REDSTONE, -58, Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE),
	LAPIS("Lapis lazuli", Items.LAPIS_LAZULI, 0, Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE),
	DIAMOND("Diamonds", Items.DIAMOND, -58, Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE),
	EMERALD("Emeralds", Items.EMERALD, 32, Blocks.EMERALD_ORE, Blocks.DEEPSLATE_EMERALD_ORE),
	QUARTZ("Nether quartz", Items.QUARTZ, 15, Blocks.NETHER_QUARTZ_ORE),
	DEBRIS("Ancient debris", Items.ANCIENT_DEBRIS, 15, Blocks.ANCIENT_DEBRIS);

	public final String label;
	public final Item icon;
	public final int bestY;
	public final List<Block> blocks;

	Ores(String label, Item icon, int bestY, Block... blocks) {
		this.label = label;
		this.icon = icon;
		this.bestY = bestY;
		this.blocks = List.of(blocks);
	}

	/** Lower-case id stored in {@link BotConfig#mineTargets}. */
	public String id() {
		return name().toLowerCase(Locale.ROOT);
	}

	/** Looks up an ore by id, or null. */
	public static @Nullable Ores byId(String id) {
		for (Ores o : values())
			if (o.id().equals(id))
				return o;
		return null;
	}

	/** True if the block is one of the targets' ore blocks. */
	public static boolean isTarget(BlockState s, Collection<Ores> targets) {
		for (Ores o : targets)
			if (o.blocks.contains(s.getBlock()))
				return true;
		return false;
	}

	/** A good height for a mix of targets: the deepest-needed ones win (diamonds and redstone sit near the bottom). */
	public static int autoY(Collection<Ores> targets, int worldMinY) {
		if (targets.isEmpty())
			return 16;
		int sum = 0;
		int min = Integer.MAX_VALUE;
		for (Ores o : targets) {
			sum += o.bestY;
			min = Math.min(min, o.bestY);
		}
		int y = targets.contains(DIAMOND) || targets.contains(REDSTONE) ? -58 : sum / targets.size();
		return Math.max(worldMinY + 6, y);
	}
}
