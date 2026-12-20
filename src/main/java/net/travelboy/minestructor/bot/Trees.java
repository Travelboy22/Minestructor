package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every kind of tree, worked out from the game's own registry, and what "the whole tree" means for each.
 *
 * <h2>Why</h2>
 * User, 22:49, after the whole-acacia change: "and what about jungle trees and large oak trees and every other tree, gotta
 * make this a modular system that works with everything". Each wood grows its own way: acacia and cherry bend and fork,
 * large oak, dark oak, pale oak and jungle grow branches, spruce, jungle, dark oak and pale oak come with 2x2 trunks (dark
 * and pale oak only grow back from four saplings), mangroves stand on roots in mud and water, azaleas are oak logs with
 * azalea leaves and grow back from an azalea bush, and the nether's huge fungi are stems with wart blocks for leaves,
 * standing on nylium.
 *
 * <h2>What a kind is ({@link Kind})</h2>
 * Built once from the registry: every {@code X_log} / {@code X_stem} in the logs tag (not stripped) is a wood X. Its
 * <b>body</b> is its log and its wood ({@code X_wood} / {@code X_hyphae}), plus the mangrove's roots; its <b>leaves</b>
 * are {@code X_leaves} (or the wart block for the nether woods; oak also counts the azalea leaves); its <b>sapling</b> is
 * {@code X_sapling}, {@code X_propagule} or {@code X_fungus}. A few things the registry can't say are kept in small tables:
 * which woods only grow back from four saplings ({@link #FOUR_ONLY}), which have roots, and the wart blocks. A wood from
 * a mod that follows the same naming works without any change.
 *
 * <h2>The tree ({@link #body})</h2>
 * Every body block of the kind connected to the base through body blocks, all 26 neighbours (branches touch at corners),
 * at most {@link #SIDE} sideways and {@link #UP} up (roots: a few below), at most {@link #MAX} blocks. A log resting on
 * something solid that isn't part of a tree (stone, planks...) is a build, and stays.
 * <ul>
 *   <li><b>Base</b> ({@link #base}): the lowest body block of a column standing on the kind's ground (dirt-like, mud, or
 *       nylium; a mangrove log on its roots).</li>
 *   <li><b>Natural</b> ({@link #natural}): natural leaves (non-persistent; wart blocks for fungi) near the top of the
 *       trunk or a branch: a real tree, never a log wall or a house.</li>
 *   <li><b>Replanting</b> ({@link #replant}): the sapling that fits (an azalea for an azalea tree), on the trunk's spot, or
 *       the four spots of a 2x2 trunk (always four for dark and pale oak; a 2x2 spruce or jungle gets four when there are
 *       four, else one).</li>
 * </ul>
 */
final class Trees {
	private Trees() {
	}

	/** How far a tree reaches: sideways from the base, up, down (roots), and how many blocks at most. */
	static final int SIDE = 10, UP = 48, ROOTS_DOWN = 5, MAX = 600;

	/** Woods that only grow back from four saplings in a square. */
	private static final Set<String> FOUR_ONLY = Set.of("dark_oak", "pale_oak");

	/** One kind of tree. */
	record Kind(String id, String name, Set<Block> logs, Set<Block> body, Set<Block> rootBlocks, Set<Block> leaves, @Nullable Item sapling, boolean fourOnly,
			boolean nether) {
		/** True for a wood that stands on roots (the mangrove). */
		boolean roots() {
			return !rootBlocks.isEmpty();
		}

		/** The log item (for icons and the gathering source). */
		Item logItem() {
			for (Block b : logs)
				return b.asItem();
			return Items.OAK_LOG;
		}
	}

	private static @Nullable List<Kind> kinds;
	private static final Map<Block, Kind> byBlock = new LinkedHashMap<>();

	/** Every kind of tree, sorted by name (overworld first). */
	static List<Kind> all() {
		List<Kind> k = kinds;
		if (k == null) {
			k = build();
			kinds = k;
		}
		return k;
	}

	/** The kind a block belongs to (its log, wood or roots), or null. */
	static @Nullable Kind of(BlockState s) {
		all();
		return byBlock.get(s.getBlock());
	}

	/** The kind with this id ("oak", "jungle"...), or null. */
	static @Nullable Kind byId(String id) {
		for (Kind k : all())
			if (k.id().equals(id))
				return k;
		return null;
	}

	private static List<Kind> build() {
		List<Kind> out = new ArrayList<>();
		byBlock.clear();
		for (Block b : BuiltInRegistries.BLOCK) {
			ResourceLocation key = BuiltInRegistries.BLOCK.getKey(b);
			String path = key.getPath();
			if (path.startsWith("stripped_") || !b.defaultBlockState().is(BlockTags.LOGS))
				continue;
			boolean stem = path.endsWith("_stem");
			if (!path.endsWith("_log") && !stem)
				continue;
			String wood = path.substring(0, path.length() - 4);
			String ns = key.getNamespace();
			Set<Block> logs = new LinkedHashSet<>(List.of(b));
			Set<Block> body = new LinkedHashSet<>(logs);
			Block w = block(ns, wood + (stem ? "_hyphae" : "_wood"));
			if (w != null)
				body.add(w);
			Set<Block> rootBlocks = new LinkedHashSet<>();
			Block r = block(ns, wood + "_roots");
			if (r != null && !stem) { // mangrove roots (not the nether's "crimson roots", which are plants)
				body.add(r);
				rootBlocks.add(r);
			}
			Set<Block> leaves = new LinkedHashSet<>();
			Block l = block(ns, wood + "_leaves");
			if (l != null)
				leaves.add(l);
			if (stem) {
				Block wart = block(ns, wood.equals("crimson") ? "nether_wart_block" : wood + "_wart_block");
				if (wart != null)
					leaves.add(wart);
				Block light = block(ns, "shroomlight");
				if (light != null)
					leaves.add(light);
			}
			if (wood.equals("oak")) { // azalea trees grow oak logs
				leaves.add(Blocks.AZALEA_LEAVES);
				leaves.add(Blocks.FLOWERING_AZALEA_LEAVES);
			}
			if (leaves.isEmpty())
				continue; // no leaves of its own: not a tree (a modded decorative log)
			Item sapling = item(ns, wood + "_sapling");
			if (sapling == null)
				sapling = item(ns, wood + "_propagule");
			if (sapling == null)
				sapling = item(ns, wood + "_fungus");
			Kind k = new Kind(wood, OutdoorJob.woodName(wood), logs, body, rootBlocks, leaves, sapling, FOUR_ONLY.contains(wood), stem);
			out.add(k);
			for (Block x : body)
				byBlock.putIfAbsent(x, k);
		}
		out.sort((a, c) -> a.nether() != c.nether() ? Boolean.compare(a.nether(), c.nether()) : a.name().compareTo(c.name()));
		return out;
	}

	private static @Nullable Block block(String ns, String path) {
		ResourceLocation id = ResourceLocation.tryParse(ns + ":" + path);
		return id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).filter(x -> x != Blocks.AIR).orElse(null);
	}

	private static @Nullable Item item(String ns, String path) {
		ResourceLocation id = ResourceLocation.tryParse(ns + ":" + path);
		return id == null ? null : BuiltInRegistries.ITEM.getOptional(id).filter(x -> x != Items.AIR).orElse(null);
	}

	// ------------------------------------------------------------------ the ground

	/** True if a tree of kind {@code k} can stand on {@code s}. */
	static boolean ground(Kind k, BlockState s) {
		if (k.nether())
			return s.is(BlockTags.NYLIUM) || s.is(Blocks.NETHERRACK) || s.is(Blocks.SOUL_SOIL);
		return s.is(BlockTags.DIRT) || s.is(Blocks.MUD) || s.is(Blocks.MUDDY_MANGROVE_ROOTS) || s.is(Blocks.CLAY) || s.is(Blocks.SAND) && k.roots();
	}

	/**
	 * The base of the tree a log at {@code p} belongs to: the lowest log of its column, standing on its kind's ground (or,
	 * for a mangrove, on its own roots). Null if the column doesn't reach the ground (a branch, a bent part) or isn't a tree's.
	 */
	static @Nullable BlockPos base(Level level, BlockPos p) {
		Kind k = of(level.getBlockState(p));
		if (k == null)
			return null;
		BlockPos b = p;
		int n = 0;
		while (n++ < UP + 16 && k.logs().contains(level.getBlockState(b.below()).getBlock()))
			b = b.below();
		BlockState under = level.getBlockState(b.below());
		if (ground(k, under))
			return b;
		if (k.rootBlocks().contains(under.getBlock()))
			return b; // a mangrove trunk on its roots
		return null;
	}

	// ------------------------------------------------------------------ the tree

	/** Every block of the tree standing on {@code base} (see the class comment). */
	static Set<BlockPos> body(Level level, BlockPos base) {
		Set<BlockPos> out = new LinkedHashSet<>();
		Kind k = of(level.getBlockState(base));
		if (k == null)
			return out;
		ArrayDeque<BlockPos> q = new ArrayDeque<>();
		out.add(base.immutable());
		q.add(base.immutable());
		while (!q.isEmpty() && out.size() < MAX) {
			BlockPos c = q.poll();
			for (int dx = -1; dx <= 1; dx++)
				for (int dy = -1; dy <= 1; dy++)
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0)
							continue;
						BlockPos n = c.offset(dx, dy, dz);
						if (out.contains(n) || Math.abs(n.getX() - base.getX()) > SIDE || Math.abs(n.getZ() - base.getZ()) > SIDE || n.getY() > base.getY() + UP)
							continue;
						BlockState s = level.getBlockState(n);
						if (!k.body().contains(s.getBlock()))
							continue;
						boolean root = k.rootBlocks().contains(s.getBlock());
						if (n.getY() < base.getY() && !(root && n.getY() >= base.getY() - ROOTS_DOWN))
							continue; // below the base: only a mangrove's roots
						if (!root && !restsOnTree(k, level, n, base))
							continue;
						out.add(n.immutable());
						q.add(n.immutable());
					}
		}
		return out;
	}

	/** False if the log at {@code n} rests on something built (stone, planks...): not part of a tree. */
	private static boolean restsOnTree(Kind k, Level level, BlockPos n, BlockPos base) {
		BlockState under = level.getBlockState(n.below());
		if (under.isAir() || !under.isSolid() || k.body().contains(under.getBlock()) || under.is(BlockTags.LOGS) || under.getBlock() instanceof LeavesBlock
				|| k.leaves().contains(under.getBlock()))
			return true;
		return n.getY() <= base.getY() && ground(k, under); // the other bases of a 2x2 trunk
	}

	/** True if the tree has natural leaves (or wart blocks) round the top of its trunk or a branch: a real tree. */
	static boolean natural(Level level, Set<BlockPos> body) {
		if (body.isEmpty())
			return false;
		Kind k = of(level.getBlockState(body.iterator().next()));
		if (k == null)
			return false;
		for (BlockPos lg : body) {
			if (k.body().contains(level.getBlockState(lg.above()).getBlock()))
				continue; // only tops (where the leaves are), to keep it cheap
			for (BlockPos q : BlockPos.betweenClosed(lg.offset(-2, -1, -2), lg.offset(2, 2, 2))) {
				BlockState s = level.getBlockState(q);
				if (!k.leaves().contains(s.getBlock()) && !(s.getBlock() instanceof LeavesBlock))
					continue;
				if (!s.hasProperty(LeavesBlock.PERSISTENT) || !s.getValue(LeavesBlock.PERSISTENT))
					return true; // natural leaves, or a wart block (no such flag)
			}
		}
		return false;
	}

	/** The trunk's bases: the one base log, or the four of a 2x2 trunk (same height, all on the ground). */
	static List<BlockPos> trunk(Level level, BlockPos base) {
		Kind k = of(level.getBlockState(base));
		if (k == null)
			return List.of(base);
		for (int[] d : new int[][] { { 1, 1 }, { 1, -1 }, { -1, 1 }, { -1, -1 } }) {
			BlockPos a = base.offset(d[0], 0, 0), b = base.offset(0, 0, d[1]), c = base.offset(d[0], 0, d[1]);
			if (k.logs().contains(level.getBlockState(a).getBlock()) && k.logs().contains(level.getBlockState(b).getBlock())
					&& k.logs().contains(level.getBlockState(c).getBlock()))
				return List.of(base, a, b, c);
		}
		return List.of(base);
	}

	// ------------------------------------------------------------------ replanting

	/** What to plant back for a tree: the spots and the sapling. */
	record Replant(List<BlockPos> spots, Item sapling) {
	}

	/**
	 * How to plant the tree back, worked out BEFORE it's chopped ({@code trunk}: its bases, {@code body}: its blocks):
	 * the kind's sapling (an azalea bush for an azalea tree), on the trunk's spot or the four of a 2x2 trunk. Null if it
	 * has no sapling.
	 */
	static @Nullable Replant replant(Level level, List<BlockPos> trunk, Set<BlockPos> body) {
		if (trunk.isEmpty())
			return null;
		Kind k = of(level.getBlockState(trunk.get(0)));
		if (k == null)
			return null;
		Item sap = k.sapling();
		if (k.id().equals("oak")) { // an azalea tree: oak logs, azalea leaves
			int az = 0, flowering = 0, oak = 0;
			for (BlockPos lg : body)
				for (BlockPos q : BlockPos.betweenClosed(lg.offset(-1, 0, -1), lg.offset(1, 1, 1))) {
					Block b = level.getBlockState(q).getBlock();
					if (b == Blocks.AZALEA_LEAVES)
						az++;
					else if (b == Blocks.FLOWERING_AZALEA_LEAVES)
						flowering++;
					else if (b == Blocks.OAK_LEAVES)
						oak++;
				}
			if (az + flowering > oak)
				sap = flowering > az ? Items.FLOWERING_AZALEA : Items.AZALEA;
		}
		if (sap == null || !(sap instanceof BlockItem))
			return null;
		if (trunk.size() == 4)
			return new Replant(trunk, sap); // four (fourOnly woods need them; spruce and jungle grow big from them)
		return k.fourOnly() ? null : new Replant(List.of(trunk.get(0)), sap);
	}

	/** True if the sapling can be planted at {@code p} now (the spot is empty and its own rules allow the ground). */
	static boolean canPlant(Level level, BlockPos p, Item sapling) {
		if (!(sapling instanceof BlockItem bi) || !level.getBlockState(p).canBeReplaced())
			return false;
		return bi.getBlock().defaultBlockState().canSurvive(level, p);
	}

	/** Every sapling, propagule, fungus and azalea item of every kind (what a woodcutter picks up and keeps). */
	static Set<Item> saplings() {
		Set<Item> out = new HashSet<>();
		for (Kind k : all())
			if (k.sapling() != null)
				out.add(k.sapling());
		out.add(Items.AZALEA);
		out.add(Items.FLOWERING_AZALEA);
		for (Item i : BuiltInRegistries.ITEM)
			if (i instanceof BlockItem bi && bi.getBlock().defaultBlockState().is(BlockTags.SAPLINGS))
				out.add(i);
		return out;
	}
}
