package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Clears natural trees off the build site before (and between) build rounds.
 *
 * <h2>What</h2>
 * Finds every natural tree whose trunk stands in the schematic box or within {@link #MARGIN} blocks
 * of it, plus natural leaves and vines inside the box (canopies of trees further out), and takes
 * them down one tree at a time: logs, leaves and vines only. The drops (logs, saplings, sticks,
 * apples) are picked up, and dirt Baritone pillared up with to reach a canopy is taken down again.
 *
 * <h2>How ({@link Stage})</h2>
 * <ol>
 *   <li><b>Scan</b> ({@link #scan}): each column of the box (grown by {@link #MARGIN}) from the top
 *       of the canopy ({@code MOTION_BLOCKING} heightmap) down to the first block that isn't part of a
 *       tree or air/plants (the ground, or the build itself). Logs found there are flood-filled into
 *       whole trees (26 neighbours, up to {@link #MAX_TREE} logs). A tree counts as natural only if
 *       non-persistent leaves touch it (leaves a player places are persistent) AND it grows out of
 *       soil ({@link #rooted}) or is the floating rest of a tree already cut ({@link #floating}), so a
 *       player's log cabin, or logs placed for the build, are never taken for a tree. Any log or leaf
 *       the schematic itself wants at that spot (same block) is kept, so a trunk standing where the
 *       build wants that log is not cut down just to be put back.</li>
 *   <li><b>CLEAR</b>: the targets are grouped into connected clusters (a tree with its leaves); the
 *       nearest cluster is handed to Baritone's builder as a sparse schematic ({@link Sparse}: air on
 *       the targets, "whatever is there" everywhere else), so nothing but the tree is dug. The right
 *       tool goes onto the hotbar first.</li>
 *   <li><b>SCAFFOLD</b>: blocks Baritone put into spots that were empty before (dirt or cobblestone
 *       pillars to reach the top) come down the same way (at most {@link #MAX_SCAFFOLD}; never the
 *       build's own tracked dirt stairs ({@link Scaffold#isTracked}) or the shelter).</li>
 *   <li><b>COLLECT</b> the drops ({@link DropCollector}), then rescan for the next cluster.</li>
 * </ol>
 * A cluster that makes no progress for 30 s (out of reach, no blocks to pillar with) is skipped for
 * this run; a run that clears nothing makes {@link ProjectController} hold the job for a while.
 *
 * <h2>Why</h2>
 * Feature request: "there's still trees and leaves in the build. Can the first step be clearing the
 * build area of any trees". Gathering never touches the build box ({@link BaseLayout#isProtected}),
 * so trees standing there were left in the way of the build (and leaves hung into it).
 *
 * <h2>Porting notes</h2>
 * Baritone {@code getBuilderProcess().build(name, ISchematic, origin)}, {@code ISchematic#desiredState};
 * Litematica {@code SchematicWorldHandler.getSchematicWorld()};
 * {@code Level#getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)}, {@code LeavesBlock.PERSISTENT}.
 */
final class SiteClearJob {
	enum Stage {
		IDLE, CLEAR, SCAFFOLD, COLLECT, DONE
	}

	/** Trunks this many blocks outside the schematic box come down too (their leaves hang into it). */
	static final int MARGIN = 2;
	/** Most logs one tree may have (a giant jungle tree has a few hundred). */
	private static final int MAX_TREE = 600;
	/** Most scaffold blocks taken down after a tree (more means it wasn't just a pillar). */
	private static final int MAX_SCAFFOLD = 24;
	/** No block removed for this long: give up on the cluster for this run (30 s). */
	private static final int STALL_TICKS = 600;
	/** A run ends after 20 minutes so the controller re-plans (it starts again if trees remain). */
	private static final int MAX_TICKS = 24000;

	private static Stage stage = Stage.IDLE;
	private static Set<BlockPos> current = new HashSet<>();
	private static BlockPos min = BlockPos.ZERO, max = BlockPos.ZERO;
	private static final Set<BlockPos> airBefore = new HashSet<>();
	private static final Set<BlockPos> skipped = new HashSet<>();
	private static @Nullable DropCollector collector;
	private static int ticks, sinceProgress, lastLeft, cleared, epochSeen;
	private static String finalMessage = "";

	/** Cached result of {@link #scan} for {@link #needed} (it runs on every decision). */
	private static List<BlockPos> cache = List.of();
	private static long cacheAt = 0;

	private SiteClearJob() {
	}

	// ------------------------------------------------------------------ queries

	/**
	 * Ground in the build's air spots is dug out only before the build is under way (under a tenth
	 * placed, set by {@link ProjectController}). After that, dirt standing in an air spot is climbing dirt, and only
	 * the cleanup takes that down (carefully, by hand): this job hands its blocks to Baritone's builder, which dug
	 * through the finished build to reach them (test feedback: "it just broke blocks to get to the dirt"). It never
	 * ran as it used to, because the build's box was always missing.
	 */
	private static boolean groundAllowed = false;

	static void groundClearing(boolean on) {
		if (groundAllowed != on)
			cacheAt = 0; // scan again with the new rule
		groundAllowed = on;
	}

	/** True if trees (logs, natural leaves, vines) are on the build site. Cached 30 s. */
	static boolean needed(Level level) {
		if (System.currentTimeMillis() - cacheAt > 30_000) {
			cache = scan(level);
			cacheAt = System.currentTimeMillis();
		}
		return !cache.isEmpty();
	}

	/** Blocks still to clear, as last scanned (for messages). */
	static int remaining() {
		return cache.size();
	}

	static boolean isActive() {
		return stage != Stage.IDLE && stage != Stage.DONE;
	}

	/** Blocks removed in the last run. */
	static int clearedCount() {
		return cleared;
	}

	static String finalMessage() {
		return finalMessage;
	}

	static String activity() {
		return switch (stage) {
			case CLEAR -> "Clearing the build site (" + current.size() + " blocks, " + cleared + " cleared)";
			case SCAFFOLD -> "Taking down the scaffolding used for clearing";
			case COLLECT -> "Picking up the drops";
			default -> "Clearing trees and ground out of the build site";
		};
	}

	/** Forgets the cached scan (new project, or the box changed). */
	static void reset() {
		cancel();
		cache = List.of();
		cacheAt = 0;
		skipped.clear();
	}

	// ------------------------------------------------------------------ run

	static void start() {
		cancel();
		skipped.clear();
		ticks = 0;
		cleared = 0;
		finalMessage = "";
		epochSeen = Guardian.epoch();
		if (!next())
			finish();
	}

	static void cancel() {
		if (isActive()) {
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
			if (collector != null)
				collector.cancel();
		}
		collector = null;
		current = new HashSet<>();
		stage = Stage.IDLE;
	}

	static void tick() {
		if (!isActive())
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null) {
			cancel();
			return;
		}
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch()) {
			// After a fight: start the nearest cluster again from where we are now.
			epochSeen = Guardian.epoch();
			baritone().getPathingBehavior().cancelEverything();
			if (!next())
				finish();
			return;
		}
		if (++ticks > MAX_TICKS) {
			finish();
			return;
		}
		if (MenuClicker.freeSlots(player) <= 2 && stage != Stage.COLLECT) {
			finalMessage = "Inventory full while clearing the build site; putting things away first.";
			baritone().getPathingBehavior().cancelEverything();
			stage = Stage.DONE;
			cache = List.of();
			cacheAt = 0;
			return;
		}
		switch (stage) {
			case CLEAR, SCAFFOLD -> {
				int left = 0;
				for (BlockPos p : current)
					if (stage == Stage.CLEAR ? target(level.getBlockState(p)) : scaffoldBlock(level.getBlockState(p)))
						left++;
				if (left < lastLeft) {
					if (stage == Stage.CLEAR)
						cleared += lastLeft - left;
					lastLeft = left;
					sinceProgress = 0;
				} else
					sinceProgress++;
				boolean busy = baritone().getBuilderProcess().isActive();
				if (left > 0 && busy && sinceProgress < STALL_TICKS)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (left > 0) {
					for (BlockPos p : current)
						if (stage == Stage.CLEAR ? target(level.getBlockState(p)) : scaffoldBlock(level.getBlockState(p)))
							skipped.add(p); // out of reach for now: the rest of the run leaves it
				}
				if (stage == Stage.CLEAR && startScaffold(level))
					return;
				startCollect();
			}
			case COLLECT -> {
				if (collector != null && !collector.tick())
					return;
				collector = null;
				if (!next())
					finish();
			}
			default -> {
			}
		}
	}

	/** Picks the nearest cluster still standing and starts Baritone on it. False when none is left. */
	private static boolean next() {
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null)
			return false;
		List<BlockPos> all = scan(level);
		cache = all;
		cacheAt = System.currentTimeMillis();
		all.removeIf(skipped::contains);
		if (all.isEmpty())
			return false;
		BlockPos feet = player.blockPosition();
		BlockPos seed = all.stream().min(Comparator.comparingDouble(p -> p.distSqr(feet))).orElseThrow();
		current = cluster(seed, new HashSet<>(all));
		bounds(current);
		airBefore.clear();
		for (BlockPos q : BlockPos.betweenClosed(min.offset(-3, -1, -3), max.offset(3, 3, 3)))
			if (!level.getBlockState(q).isSolid())
				airBefore.add(q.immutable());
		ToolManager.prepareForArea(min, max);
		begin(Stage.CLEAR, "minestructor_site_clear");
		return true;
	}

	/** Scaffolding Baritone left by the tree (see the class comment). True if there's some to take down. */
	private static boolean startScaffold(Level level) {
		Set<BlockPos> found = new HashSet<>();
		for (BlockPos q : airBefore)
			if (scaffoldBlock(level.getBlockState(q)) && !Scaffold.isTracked(q) && !BaseData.inBurrow(q))
				found.add(q);
		if (found.isEmpty() || found.size() > MAX_SCAFFOLD)
			return false;
		current = found;
		bounds(current);
		ToolManager.prepareForArea(min, max);
		begin(Stage.SCAFFOLD, "minestructor_site_scaffold");
		return true;
	}

	private static void begin(Stage s, String name) {
		stage = s;
		lastLeft = current.size();
		sinceProgress = 0;
		baritone().getPathingBehavior().cancelEverything();
		baritone().getBuilderProcess().build(name, new Sparse(min, max.getX() - min.getX() + 1, max.getY() - min.getY() + 1, max.getZ() - min.getZ() + 1, current), min);
	}

	private static void startCollect() {
		Set<Item> wanted = new HashSet<>(List.of(Items.STICK, Items.APPLE, Items.DIRT, Items.COBBLESTONE, Items.COBBLED_DEEPSLATE));
		for (Item i : BuiltInRegistries.ITEM)
			if (i instanceof BlockItem bi && (bi.getBlock().defaultBlockState().is(net.minecraft.tags.BlockItemTags.SAPLINGS.block()) || bi.getBlock().defaultBlockState().is(BlockTags.LOGS)))
				wanted.add(i);
		AABB area = new AABB(min.getX(), min.getY(), min.getZ(), max.getX() + 1, max.getY() + 1, max.getZ() + 1).inflate(4, 3, 4);
		collector = new DropCollector(area, wanted, 400);
		stage = Stage.COLLECT;
	}

	private static void finish() {
		baritone().getPathingBehavior().cancelEverything();
		if (finalMessage.isEmpty()) {
			Level level = Minecraft.getInstance().level;
			cache = level == null ? List.of() : scan(level);
			cacheAt = System.currentTimeMillis();
			int left = cache.size();
			finalMessage = left == 0 ? "The build site is clear of trees and ground in the way (" + cleared + " blocks removed)."
					: ticks > MAX_TICKS ? "Cleared " + cleared + " blocks off the build site so far; " + left + " to go after a re-plan."
					: "Cleared " + cleared + " blocks off the build site; " + left + " are out of reach for now (trying again later).";
		}
		current = new HashSet<>();
		stage = Stage.DONE;
	}

	private static void bounds(Set<BlockPos> s) {
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		for (BlockPos p : s) {
			x0 = Math.min(x0, p.getX());
			y0 = Math.min(y0, p.getY());
			z0 = Math.min(z0, p.getZ());
			x1 = Math.max(x1, p.getX());
			y1 = Math.max(y1, p.getY());
			z1 = Math.max(z1, p.getZ());
		}
		min = new BlockPos(x0, y0, z0);
		max = new BlockPos(x1, y1, z1);
	}

	/** The targets connected to {@code seed} (26 neighbours): one tree with its leaves. */
	private static Set<BlockPos> cluster(BlockPos seed, Set<BlockPos> pool) {
		Set<BlockPos> out = new HashSet<>();
		Deque<BlockPos> q = new ArrayDeque<>();
		q.add(seed);
		pool.remove(seed);
		while (!q.isEmpty() && out.size() < MAX_TREE * 3) {
			BlockPos p = q.poll();
			out.add(p);
			for (int dx = -1; dx <= 1; dx++)
				for (int dy = -1; dy <= 1; dy++)
					for (int dz = -1; dz <= 1; dz++) {
						BlockPos n = p.offset(dx, dy, dz);
						if (pool.remove(n))
							q.add(n);
					}
		}
		return out;
	}

	// ------------------------------------------------------------------ scan

	/**
	 * Every tree block on the build site (see the class comment): logs of natural trees with a trunk
	 * in the box or within {@link #MARGIN}, and natural leaves and vines inside the box. Blocks the
	 * schematic wants there are left out.
	 */
	static List<BlockPos> scan(Level level) {
		int[] b = BaseLayout.buildBox;
		if (b == null)
			return new ArrayList<>();
		WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
		Set<BlockPos> logs = new HashSet<>();
		Set<BlockPos> out = new HashSet<>();
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int x = b[0] - MARGIN; x <= b[3] + MARGIN; x++)
			for (int z = b[2] - MARGIN; z <= b[5] + MARGIN; z++) {
				if (!level.isLoaded(m.set(x, b[1], z)))
					continue;
				boolean inside = x >= b[0] && x <= b[3] && z >= b[2] && z <= b[5];
				int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
				for (int y = top; y >= b[1] - 1; y--) {
					BlockState s = level.getBlockState(m.set(x, y, z));
					if (s.isAir())
						continue;
					if (isLog(s)) {
						logs.add(m.immutable());
						continue;
					}
					if (naturalLeaves(s) || s.is(Blocks.VINE)) {
						if (inside && y <= b[4] && !wanted(sw, m, s))
							out.add(m.immutable());
						continue;
					}
					if (s.canBeReplaced())
						continue; // grass, flowers, snow: look further down
					break; // the ground, or the build itself
				}
			}
		// Logs -> whole trees, natural ones only.
		Set<BlockPos> seen = new HashSet<>();
		for (BlockPos seed : logs) {
			if (seen.contains(seed))
				continue;
			Set<BlockPos> tree = new HashSet<>();
			Deque<BlockPos> q = new ArrayDeque<>();
			q.add(seed);
			seen.add(seed);
			while (!q.isEmpty() && tree.size() < MAX_TREE) {
				BlockPos p = q.poll();
				tree.add(p);
				for (int dx = -1; dx <= 1; dx++)
					for (int dy = -1; dy <= 1; dy++)
						for (int dz = -1; dz <= 1; dz++) {
							BlockPos n = p.offset(dx, dy, dz);
							if (!seen.contains(n) && level.isLoaded(n) && isLog(level.getBlockState(n))) {
								seen.add(n);
								q.add(n);
							}
						}
			}
			if (!natural(level, tree) || !(rooted(level, tree) || floating(level, tree)))
				continue; // not a tree: a player's logs (or the build's own)
			for (BlockPos p : tree)
				if (!wanted(sw, p, level.getBlockState(p)))
					out.add(p);
		}
		// (feature request: "add a stage at the start that clears all the air spots out of any blocks before
		// starting the build"): ground standing where the schematic wants air (a mound of dirt in a room, stone,
		// sand, gravel, snow, leftover pillars) is dug out too. Only natural ground and scaffold blocks, never
		// anything a player made (chests, furnaces, beds, torches...), never the build's own planned dirt stairs.
		if (sw != null && groundAllowed) // Only before the build is under way
			for (int x = b[0]; x <= b[3]; x++)
				for (int z = b[2]; z <= b[5]; z++)
					for (int y = b[1]; y <= b[4]; y++) {
						if (!level.isLoaded(m.set(x, y, z)))
							continue;
						BlockState s = level.getBlockState(m);
						if (s.isAir() || !groundBlock(s) || !sw.getBlockState(m).isAir() || Scaffold.isTracked(m))
							continue;
						out.add(m.immutable());
					}
		return new ArrayList<>(out);
	}

	/** Natural ground or scaffolding: what digs out of the schematic's air spots. */
	private static boolean groundBlock(BlockState s) {
		if (s.hasBlockEntity() || s.getDestroySpeed(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO) < 0)
			return false;
		return s.is(BlockTags.DIRT) || s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.SAND) || s.is(Blocks.GRAVEL) || s.is(Blocks.CLAY)
				|| s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.SNOW) || s.is(Blocks.ICE) || s.is(Blocks.PACKED_ICE) || s.is(Blocks.SANDSTONE) || s.is(Blocks.RED_SANDSTONE)
				|| s.is(Blocks.FARMLAND) || s.is(Blocks.DIRT_PATH) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.COBBLED_DEEPSLATE) || s.is(Blocks.MOSSY_COBBLESTONE)
				|| s.is(Blocks.TERRACOTTA) || s.is(net.minecraft.tags.BlockItemTags.COAL_ORES.block()) || s.is(BlockTags.IRON_ORES) || s.is(BlockTags.COPPER_ORES);
	}

	/** A tree log or stem (not stripped: those are a player's). */
	private static boolean isLog(BlockState s) {
		return s.is(BlockTags.LOGS) && !BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath().startsWith("stripped_");
	}

	/** Leaves that grew there (a player's leaves are persistent). */
	private static boolean naturalLeaves(BlockState s) {
		return s.getBlock() instanceof LeavesBlock && s.hasProperty(LeavesBlock.PERSISTENT) && !s.getValue(LeavesBlock.PERSISTENT);
	}

	/** Natural leaves touch the logs somewhere (a log cabin has none). */
	private static boolean natural(Level level, Set<BlockPos> tree) {
		int checked = 0;
		for (BlockPos p : tree) {
			for (BlockPos n : BlockPos.betweenClosed(p.offset(-1, -1, -1), p.offset(1, 1, 1)))
				if (naturalLeaves(level.getBlockState(n)))
					return true;
			if (++checked > 200)
				break;
		}
		return false;
	}

	/**
	 * The tree grows out of the ground: a log stands right on soil (grass, dirt, podzol, moss, mud,
	 * mangrove roots, nylium). A player's log wall or pillar usually stands on anything else, and with
	 * {@link #natural} both have to hold.
	 */
	private static boolean rooted(Level level, Set<BlockPos> tree) {
		for (BlockPos p : tree) {
			if (tree.contains(p.below()))
				continue;
			BlockState below = level.getBlockState(p.below());
			if (below.is(BlockTags.DIRT) || below.is(BlockTags.NYLIUM) || below.is(Blocks.MANGROVE_ROOTS) || below.is(Blocks.MUDDY_MANGROVE_ROOTS))
				return true;
		}
		return false;
	}

	/**
	 * What's left of a tree whose trunk was already cut (an earlier run couldn't reach the top): its
	 * logs touch nothing but air, leaves and plants. Logs a player placed always rest on or against
	 * something solid.
	 */
	private static boolean floating(Level level, Set<BlockPos> tree) {
		for (BlockPos p : tree)
			for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
				BlockPos n = p.relative(d);
				if (tree.contains(n))
					continue;
				BlockState s = level.getBlockState(n);
				if (!(s.isAir() || s.getBlock() instanceof LeavesBlock || s.canBeReplaced() || s.is(Blocks.VINE) || s.is(Blocks.COCOA) || s.is(Blocks.BEE_NEST)))
					return false;
			}
		return true;
	}

	/** True if the schematic itself has this block there (a tree in the design is kept). */
	private static boolean wanted(@Nullable WorldSchematic sw, BlockPos p, BlockState actual) {
		return sw != null && sw.getBlockState(p).getBlock() == actual.getBlock();
	}

	/** Still something to clear here. */
	private static boolean target(BlockState s) {
		return isLog(s) || naturalLeaves(s) || s.is(Blocks.VINE) || groundBlock(s); // Ground in air spots too
	}

	/** Blocks Baritone builds pillars and bridges with. */
	private static boolean scaffoldBlock(BlockState s) {
		return s.is(Blocks.DIRT) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.COBBLED_DEEPSLATE) || s.is(Blocks.NETHERRACK);
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}

	/**
	 * A schematic that wants air on the given positions and is happy with whatever is anywhere else,
	 * so Baritone's builder breaks exactly those blocks and nothing around them.
	 */
	private record Sparse(BlockPos origin, int widthX, int heightY, int lengthZ, Set<BlockPos> targets) implements baritone.api.schematic.ISchematic {
		@Override
		public BlockState desiredState(int x, int y, int z, BlockState current, List<BlockState> approxPlaceable) {
			return targets.contains(origin.offset(x, y, z)) ? Blocks.AIR.defaultBlockState() : current;
		}
	}
}
