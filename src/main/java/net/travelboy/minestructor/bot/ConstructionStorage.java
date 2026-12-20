package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The chests a construction build may take from: the build's own storage chests
 * ({@link StorageChests}), plus the survival base chests ({@link BaseData}) when "Use base chests"
 * ({@link BotConfig#constructionUsesBase}) is on, and always during project mode (whose build rounds
 * fetch everything the project stored in the base chests). A chest on both lists, including the two halves
 * of one double chest registered separately, counts once ({@link ChestSelector#registeredIn}).
 * <p>
 * This is a thin view, not a store: it holds no state of its own. {@link BuildController},
 * {@link RestockTrip} (CONSTRUCTION source), {@link MaterialsScreen} and {@link Sidebar} use it so
 * they never need to know which list a chest came from.
 */
public final class ConstructionStorage {
	private ConstructionStorage() {
	}

	/**
	 * True when builds may also use the base chests: the player's setting, or always during project
	 * mode (the project stores everything it gathers in the base chests, so its build rounds must be
	 * able to fetch from them).
	 */
	public static boolean usesBase() {
		return BotConfig.constructionUsesBase || ProjectController.isRunning();
	}

	/** Construction chests first, then base chests not already covered. */
	public static List<BlockPos> chests() {
		List<BlockPos> out = new ArrayList<>(StorageChests.list());
		if (usesBase()) {
			Level level = Minecraft.getInstance().level;
			for (BlockPos p : BaseData.chests()) {
				if (level != null && ChestSelector.registeredIn(level, p, out) != null)
					continue;
				out.add(p);
			}
		}
		return out;
	}

	/** Number of chests a build may use. */
	public static int count() {
		return chests().size();
	}

	/** What was last seen in this chest (from whichever list knows it), or null. */
	public static @Nullable Map<Item, Integer> known(BlockPos p) {
		Map<Item, Integer> m = StorageChests.known(p);
		if (m == null && usesBase())
			m = BaseData.known(p);
		return m;
	}

	/** Records contents in both lists (each list ignores chests it doesn't contain). */
	public static void remember(BlockPos p, Map<Item, Integer> items) {
		StorageChests.remember(p, items);
		BaseData.remember(p, items);
	}

	/** A chest that's gone: drop it from whichever list has it. */
	public static void forget(BlockPos p) {
		if (StorageChests.list().contains(p))
			StorageChests.remove(p);
		if (BaseData.chests().contains(p))
			BaseData.removeChest(p);
	}

	/** Total of an item across all usable chests, from remembered contents. */
	public static int knownTotal(Item item) {
		int n = 0;
		for (BlockPos p : chests()) {
			Map<Item, Integer> m = known(p);
			if (m != null)
				n += m.getOrDefault(item, 0);
		}
		return n;
	}

	/** Usable chests never looked inside (the material preflight waits until this is 0). */
	public static int unscannedCount() {
		int n = 0;
		for (BlockPos p : chests())
			if (known(p) == null)
				n++;
		return n;
	}
}
