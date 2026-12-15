package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable snapshot of how far a placement is from finished and what materials are still needed,
 * produced by {@link PlacementReader#analyze}. Two-part blocks (beds, doors, tall plants) are
 * counted once, by their primary part.
 * <p>
 * The build loop ({@link BuildController}) uses it to decide what to do next: restock missing
 * items, let Baritone place {@link #pendingRegular}, hand {@link #pendingSpecials} to
 * {@link BlockPlacer}, prepare tools for {@link #breakStates}, and detect completion.
 *
 * @param placementName    name of the Litematica placement
 * @param totalBlocks      blocks in the schematic (loaded area only, two-part blocks counted once)
 * @param placedCorrectly  blocks that already match the schematic
 * @param wrongBlocks      positions holding a different block that must be broken first
 * @param unloadedBlocks   schematic positions in chunks that aren't loaded (not counted)
 * @param needed           items still required to place every remaining block (largest first)
 * @param missing          items still required beyond what's in the inventory (largest first)
 * @param pendingSpecials  two-part / item-decided blocks still to place (Minestructor places these itself)
 * @param pendingRegular   other blocks still to place (Baritone's job, unless it gets stuck); capped in size
 * @param multiPartBlocks  every special block type in the schematic (Baritone is told to skip them)
 * @param breakStates      kinds of wrong block that have to be broken first (for picking tools)
 * @param toFinish         dirt already in place that still has to be turned into a path (shovel) or
 *                         farmland (hoe) by {@link FinishJob}; state = the wanted block, item = the tool
 * @param strays           Blocks of the build's kinds standing where the schematic has nothing (state = what's
 *                         there): still to do (taken down), so the build isn't finished while one stands
 */
public record MaterialReport(String placementName, int totalBlocks, int placedCorrectly, int wrongBlocks, int unloadedBlocks,
		Map<Item, Integer> needed, Map<Item, Integer> missing, List<Pending> pendingSpecials, List<Pending> pendingRegular, Set<Block> multiPartBlocks,
		Set<BlockState> breakStates, List<Pending> toFinish, List<Pending> strays) {

	/** Cap on how many regular pending blocks are listed (the counts are always exact). */
	public static final int MAX_PENDING_REGULAR = 4096;

	/**
	 * A block still to place: where, the exact wanted state, and the item to place it with (for
	 * two-part blocks, the position of the part placed with the item). Also used by survival jobs to
	 * hand single placements (torches, saplings) to {@link BlockPlacer}.
	 */
	public record Pending(BlockPos pos, BlockState state, Item item) {
	}

	/** Blocks not yet matching the schematic, and stray blocks still to take down. */
	public int remainingBlocks() {
		return totalBlocks - placedCorrectly + strays.size();
	}

	/** Remaining blocks that Baritone is responsible for (not the specials, not the dirt waiting to be finished, not strays). */
	public int remainingRegularBlocks() {
		return remainingBlocks() - pendingSpecials.size() - toFinish.size() - strays.size();
	}

	/** Goes up with every block put in and every stray taken down (for "is it getting anywhere"). */
	public int progressMark() {
		return placedCorrectly - strays.size();
	}

	/** True when every loaded block matches AND no part of the schematic is in unloaded chunks. */
	public boolean isComplete() {
		return remainingBlocks() <= 0 && unloadedBlocks == 0;
	}

	/** True when the inventory holds every item still needed. */
	public boolean hasEverything() {
		return missing.isEmpty();
	}

	/** Total number of missing items (sum over all types). */
	public int missingItemCount() {
		int n = 0;
		for (int v : missing.values())
			n += v;
		return n;
	}

	/** Missing items sorted by amount, largest first. */
	public List<Map.Entry<Item, Integer>> missingSorted() {
		List<Map.Entry<Item, Integer>> list = new ArrayList<>(missing.entrySet());
		list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
		return list;
	}

	/** The item's display name in the player's language (e.g. "Oak Planks"). */
	public static String itemName(Item item) {
		return new ItemStack(item).getHoverName().getString();
	}

	/** Copy of a count map ordered by count, largest first (insertion-ordered LinkedHashMap). */
	static Map<Item, Integer> sortedCopy(Map<Item, Integer> in) {
		List<Map.Entry<Item, Integer>> list = new ArrayList<>(in.entrySet());
		list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
		Map<Item, Integer> out = new LinkedHashMap<>();
		for (Map.Entry<Item, Integer> e : list)
			out.put(e.getKey(), e.getValue());
		return out;
	}
}
