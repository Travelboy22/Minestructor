package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Spatial rules for project mode: which places belong to the player (never dug, never built on by
 * gathering), and where new things (chests, crafting table, furnace) may be put in the base.
 *
 * <h2>Protected areas</h2>
 * Gathering ({@link GatherJob}) and hunting never touch: the base box, the schematic's box (+2),
 * farms, and anything within 3 blocks of a registered chest or workstation. This keeps the bot from
 * chopping the player's log house or digging up their sand path.
 *
 * <h2>Free spots</h2>
 * {@link #findSpot} searches outward from a point (usually the existing workstation cluster) for a
 * floor position inside the base: sturdy block below, two air blocks (so a chest can open), at least
 * two blocks in from the base edge (room to walk around the edge), outside the schematic box and
 * farms, not next to a chest (so a new chest never merges into a double chest by accident), and
 * not on a bed or a station.
 *
 * <h2>Chest bank and furnace row</h2>
 * (test feedback: chests "all over the place"). New chests grow a tidy bank ({@link #chestSpot}):
 * <ol>
 *   <li>A single base chest gets a partner beside it, with the same facing, so the two become a
 *       double chest.</li>
 *   <li>A double chest standing on the floor gets a second layer on top. Placing against a chest would
 *       open it instead (no sneaking), so an upper chest is placed against a block behind it. If there
 *       isn't one, a 1-2 block backing column (cobblestone, cobbled deepslate or dirt) goes in first.
 *       A chest under a chest still opens, because a chest doesn't block the lid.</li>
 *   <li>Otherwise the row of doubles is extended sideways.</li>
 * </ol>
 * Only when none of these fits does {@link #findSpot} start a new bank. Extra furnaces line up
 * beside the existing ones ({@link #stationRowSpot}). In the shelter only its furniture slots
 * ({@link BurrowJob#isSlot}) are used, and nothing is stacked there (the low ceiling would stop the
 * lid).
 *
 * <h2>The player's own buildings</h2>
 * (test feedback: "if the player already has a house... don't mess with it, placing blocks in
 * random places"). {@link #nearPlayerBuild} is true within 2 blocks (horizontally, any height) of a
 * block a player builds with: planks, wooden stairs, slabs and fences, doors, trapdoors, glass and
 * panes, beds, wool, carpets, bricks, stone bricks, banners, lanterns, barrels. Natural terrain and the
 * bot's own materials (cobblestone, dirt, torches, the shelter) don't count.
 * Nothing new is put there: no chest or furnace spots, no farm or shelter, no
 * torches. The bot also never breaks such blocks (see {@link BaritoneProfile}). The base is
 * scanned at most once a minute ({@link #buildZone}).
 *
 * <h2>Keeping away from water</h2>
 * {@link #fluidsIn} counts water and lava in a box. The shelter and the mine entrance prefer spots
 * with none within {@link #WATER_CLEARANCE} blocks. They still stay near the base: the nearest such
 * spot wins, and a dry spot is only a preference, so a base by the sea still gets a shelter.
 *
 * <h2>Farm spots</h2>
 * {@link #farmPlot} picks a spot for a new crop farm where every cell is within 4 blocks of water (an
 * existing pond in the base, or a hole the bot fills from a water bucket).
 */
final class BaseLayout {
	private BaseLayout() {
	}

	/** The schematic box being built in project mode (inclusive), or null. Set by ProjectController. */
	static int @Nullable [] buildBox;

	/** True if {@code p} is inside the schematic box grown by {@code margin} blocks on every side (false when no project runs). */
	static boolean inBuildBox(BlockPos p, int margin) {
		int[] b = buildBox;
		return b != null && p.getX() >= b[0] - margin && p.getX() <= b[3] + margin && p.getY() >= b[1] - margin && p.getY() <= b[4] + margin
				&& p.getZ() >= b[2] - margin && p.getZ() <= b[5] + margin;
	}

	/** True if {@code p} is inside any registered farm (its soil/crop rectangle). */
	static boolean inFarm(BlockPos p) {
		for (BaseData.Farm f : BaseData.farms())
			if (f.contains(p))
				return true;
		return false;
	}

	/** True if the bot must not dig or gather here (see class comment). */
	static boolean isProtected(BlockPos p) {
		if (BaseData.inBounds(p) || inBuildBox(p, 2) || inFarm(p))
			return true;
		for (BlockPos c : BaseData.chests())
			if (c.distManhattan(p) <= 3)
				return true;
		for (BlockPos s : BaseData.stations().keySet())
			if (s.distManhattan(p) <= 3)
				return true;
		return false;
	}

	/**
	 * True if {@code p} is within {@code m} blocks (sideways) of where the bot or the player does other
	 * things: the base area, the schematic, farms, chests and stations, the mine entrance, the shelter,
	 * or the player's own buildings. Digging for dirt, sand or gravel stays out of these ("it
	 * should mine dirt in a place a bit away from where it's doing other stuff").
	 */
	static boolean nearWork(BlockPos p, int m) {
		if (BaseData.hasBounds() && p.getX() >= BaseData.minX() - m && p.getX() <= BaseData.maxX() + m && p.getZ() >= BaseData.minZ() - m
				&& p.getZ() <= BaseData.maxZ() + m)
			return true;
		if (inBuildBox(p, m) || inFarm(p) || nearPlayerBuild(p))
			return true;
		for (BaseData.Farm f : BaseData.farms())
			for (int dx = -m; dx <= m; dx += m)
				for (int dz = -m; dz <= m; dz += m)
					if (f.contains(p.offset(dx, 0, dz)))
						return true;
		List<BlockPos> spots = new ArrayList<>(BaseData.chests());
		spots.addAll(BaseData.stations().keySet());
		if (BaseData.mineStart() != null)
			spots.add(BaseData.mineStart());
		if (BaseData.burrowRoom() != null)
			spots.add(BaseData.burrowRoom());
		for (BlockPos s : spots)
			if (Math.abs(s.getX() - p.getX()) <= m && Math.abs(s.getZ() - p.getZ()) <= m)
				return true;
		return false;
	}

	/** Centre of the base (or the player position when no base is set). */
	static BlockPos center() {
		if (BaseData.hasBounds())
			return new BlockPos((BaseData.minX() + BaseData.maxX()) / 2, (BaseData.minY() + BaseData.maxY()) / 2, (BaseData.minZ() + BaseData.maxZ()) / 2);
		var p = Minecraft.getInstance().player;
		return p != null ? p.blockPosition() : BlockPos.ZERO;
	}

	/** Where new base things should cluster: the average of existing chests/stations, else the base centre. */
	static BlockPos clusterCenter() {
		List<BlockPos> ps = new ArrayList<>(BaseData.chests());
		ps.addAll(BaseData.stations().keySet());
		if (ps.isEmpty())
			return groundAt(center());
		long x = 0, y = 0, z = 0;
		for (BlockPos p : ps) {
			x += p.getX();
			y += p.getY();
			z += p.getZ();
		}
		return new BlockPos((int) (x / ps.size()), (int) (y / ps.size()), (int) (z / ps.size()));
	}

	/**
	 * Like {@link #clusterCenter()} but only counting what's above ground in the base (not the shelter's
	 * room), at floor height. Where the furnace row starts.
	 */
	static BlockPos surfaceClusterCenter() {
		List<BlockPos> ps = new ArrayList<>();
		for (BlockPos c : BaseData.chests())
			if (!BaseData.inBurrow(c))
				ps.add(c);
		for (BlockPos s : BaseData.stations().keySet())
			if (!BaseData.inBurrow(s))
				ps.add(s);
		if (ps.isEmpty())
			return groundAt(center());
		long x = 0, z = 0;
		for (BlockPos p : ps) {
			x += p.getX();
			z += p.getZ();
		}
		return groundAt(new BlockPos((int) (x / ps.size()), center().getY(), (int) (z / ps.size())));
	}

	/** Standing height at a column inside the base (first floor from the top), or the position itself. */
	static BlockPos groundAt(BlockPos p) {
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return p;
		for (int y = BaseData.maxY(); y >= BaseData.minY(); y--) {
			BlockPos f = new BlockPos(p.getX(), y, p.getZ());
			if (standable(level, f))
				return f;
		}
		return p;
	}

	/**
	 * True if a player can stand with their feet at {@code feet}: a sturdy top face below, no collision at
	 * feet and head height, and no fluid. Also the test for "a block placed here can be opened/used"
	 * (the air above a new chest is what lets its lid open).
	 */
	static boolean standable(Level level, BlockPos feet) {
		return level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP) && level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
				&& level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty() && level.getFluidState(feet).isEmpty();
	}

	/**
	 * A free floor spot in the base near {@code near} for a new block (see class comment), or null.
	 *
	 * @param chest true when placing a chest (extra rule: no chest next to it)
	 */
	static @Nullable BlockPos findSpot(BlockPos near, boolean chest, Set<BlockPos> avoid) {
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return null;
		Map<BlockPos, Stations.Type> stations = BaseData.stations();
		Set<BlockPos> seen = new HashSet<>();
		ArrayDeque<BlockPos> q = new ArrayDeque<>();
		BlockPos start = groundAt(new BlockPos(Math.max(BaseData.minX() + 2, Math.min(BaseData.maxX() - 2, near.getX())), near.getY(),
				Math.max(BaseData.minZ() + 2, Math.min(BaseData.maxZ() - 2, near.getZ()))));
		q.add(start);
		seen.add(start);
		int checked = 0;
		while (!q.isEmpty() && checked++ < 6000) {
			BlockPos p = q.poll();
			if (good(level, p, chest, stations, avoid))
				return p;
			for (Direction d : Direction.Plane.HORIZONTAL) {
				BlockPos n = p.relative(d);
				// follow the floor up or down one block
				for (int dy : new int[] { 0, 1, -1 }) {
					BlockPos m = n.offset(0, dy, 0);
					if (!BaseData.inBounds(m) || !seen.add(m))
						continue;
					if (Math.abs(m.getX() - start.getX()) > 24 || Math.abs(m.getZ() - start.getZ()) > 24)
						continue;
					if (standable(level, m)) {
						q.add(m);
						break;
					}
				}
			}
		}
		return null;
	}

	/**
	 * The {@link #findSpot} rules for one candidate (see the class comment): standable, not in
	 * {@code avoid}, 2+ blocks in from the base edge, outside the schematic (+1) and farms, not standing
	 * on a workstation or storage block, not next to a bed, and (for chests) no chest beside it, which
	 * would silently merge the two into one double chest.
	 */
	/**
	 * A planned crop farm: the soil cells to till, and where water still has to be poured
	 * ({@code waterAt}, a soil block to dig out and fill with a water bucket), or null when the cells
	 * are already next to a water source.
	 */
	record FarmPlot(List<BlockPos> cells, @Nullable BlockPos waterAt) {
	}

	/**
	 * A spot for a new crop farm in the base. Farmland must be WET (water within 4 blocks
	 * horizontally, on the same level) or crops barely grow and empty farmland dries back to dirt, so
	 * every cell of the plot is within 4 blocks of water:
	 * <ol>
	 *   <li>Around a still water source already in the base (a pond, a river bend): the soil cells at
	 *       the water's level within 4 blocks of it (up to 9x9).</li>
	 *   <li>Otherwise a flat square of soil with a centre block to be dug out and filled from a water
	 *       bucket ({@code waterAt}): radius 4, 3 or 2 (9x9, 7x7, 5x5), whichever square is the most
 *       solid (each missing cell counts against it twice).</li>
	 * </ol>
	 * A cell is grass, dirt or farmland with air or a small plant above (plants get cleared), outside
	 * the schematic box (+1) and farms, not within 2 blocks of a chest or workstation, and 2+ blocks
	 * in from the base edge. The most cells wins, existing water first; ties go to the spot
	 * nearest the chests/workstations. At least 9 cells, else null.
	 */
	static @Nullable FarmPlot farmPlot() {
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return null;
		BlockPos cluster = clusterCenter();
		// 1) Existing water.
		List<BlockPos> best = List.of();
		double bestScore = 0;
		for (int x = BaseData.minX() + 2; x <= BaseData.maxX() - 2; x++)
			for (int z = BaseData.minZ() + 2; z <= BaseData.maxZ() - 2; z++)
				for (int y = BaseData.maxY(); y >= BaseData.minY(); y--) {
					BlockPos w = new BlockPos(x, y, z);
					BlockState st = level.getBlockState(w);
					if (!(st.is(Blocks.WATER) && st.getFluidState().isSource()) || !level.getBlockState(w.above()).isAir())
						continue;
					List<BlockPos> cells = cellsAround(level, w, 4);
					double score = cells.size() - Math.sqrt(cluster.distSqr(w)) * 0.05;
					if (cells.size() >= 9 && score > bestScore) {
						bestScore = score;
						best = cells;
					}
					break; // only the top of each column
				}
		if (!best.isEmpty())
			return new FarmPlot(best, null);
		// 2) A dry patch with a water hole to make in the middle. (test feedback: the farm "looked
		// terrible", tilled spots with grass between): every missing cell in the square (a bump, a dip, a
		// tree) costs twice what a cell gains, so a smaller solid square beats a big patchy one.
		BlockPos bestCenter = null;
		bestScore = -Double.MAX_VALUE; // any plot of 9+ cells beats none
		for (int r = 4; r >= 2; r--) {
			int square = (2 * r + 1) * (2 * r + 1) - 1;
			for (int cx = BaseData.minX() + 2 + r; cx <= BaseData.maxX() - 2 - r; cx += 2)
				for (int cz = BaseData.minZ() + 2 + r; cz <= BaseData.maxZ() - 2 - r; cz += 2) {
					BlockPos center = groundAt(new BlockPos(cx, 0, cz)).below();
					if (!farmCell(level, center))
						continue; // the hole itself must be diggable soil
					List<BlockPos> cells = cellsAround(level, center, r);
					cells.remove(center);
					int holes = square - cells.size();
					double score = cells.size() - 2.0 * holes - Math.sqrt(cluster.distSqr(center)) * 0.05;
					if (cells.size() >= 9 && score > bestScore) {
						bestScore = score;
						best = cells;
						bestCenter = center;
					}
				}
		}
		return bestCenter != null ? new FarmPlot(best, bestCenter) : null;
	}

	/** Usable farm cells at {@code center}'s level within {@code r} blocks of it (square). */
	private static List<BlockPos> cellsAround(Level level, BlockPos center, int r) {
		List<BlockPos> cells = new ArrayList<>();
		for (int dx = -r; dx <= r; dx++)
			for (int dz = -r; dz <= r; dz++) {
				BlockPos soil = center.offset(dx, 0, dz);
				if (level.isLoaded(soil) && BaseData.inBounds(soil) && soil.getX() >= BaseData.minX() + 2 && soil.getX() <= BaseData.maxX() - 2
						&& soil.getZ() >= BaseData.minZ() + 2 && soil.getZ() <= BaseData.maxZ() - 2 && farmCell(level, soil))
					cells.add(soil);
			}
		return cells;
	}

	/** One usable farm cell (see {@link #farmPlot}). */
	private static boolean farmCell(Level level, BlockPos soil) {
		BlockState st = level.getBlockState(soil);
		if (!(st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.DIRT) || st.is(Blocks.FARMLAND)))
			return false;
		BlockState above = level.getBlockState(soil.above());
		// Air, grass/ferns (replaceable) or a flower: FarmSetupJob clears them. Flowers used to make
		// a cell unusable, which left grass gaps all through the farm.
		boolean clearable = above.canBeReplaced() || above.is(BlockTags.SMALL_FLOWERS);
		if (!above.isAir() && !(clearable && above.getFluidState().isEmpty()))
			return false;
		if (inBuildBox(soil, 1) || inFarm(soil) || inFarm(soil.above()) || nearPlayerBuild(soil))
			return false;
		for (BlockPos c : BaseData.chests())
			if (c.distManhattan(soil) <= 2)
				return false;
		for (BlockPos sp : BaseData.stations().keySet())
			if (sp.distManhattan(soil) <= 2)
				return false;
		return true;
	}

	private static boolean good(Level level, BlockPos p, boolean chest, Map<BlockPos, Stations.Type> stations, Set<BlockPos> avoid) {
		if (!standable(level, p) || avoid.contains(p))
			return false;
		if (p.getX() < BaseData.minX() + 2 || p.getX() > BaseData.maxX() - 2 || p.getZ() < BaseData.minZ() + 2 || p.getZ() > BaseData.maxZ() - 2)
			return false;
		if (inBuildBox(p, 1) || inFarm(p) || inFarm(p.below()) || nearPlayerBuild(p))
			return false;
		BlockState below = level.getBlockState(p.below());
		if (Stations.typeOf(below) != null || StorageChests.isStorage(below))
			return false;
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockState n = level.getBlockState(p.relative(d));
			if (chest && n.getBlock() instanceof ChestBlock)
				return false;
			if (stations.containsKey(p.relative(d)) && stations.get(p.relative(d)) == Stations.Type.BED)
				return false;
		}
		return true;
	}

	// ------------------------------------------------------------------ chest bank / furnace row

	/**
	 * Where the next chest goes in the bank (see the class comment): the chest's position and exact
	 * state (facing, and the LEFT/RIGHT half when it joins a partner), plus backing blocks to place
	 * first, bottom one first.
	 */
	record ChestSpot(BlockPos pos, BlockState state, List<BlockPos> backing) {
	}

	/**
	 * The next tidy chest position next to the existing base chests, or null when none fits.
	 * Partners for single chests first, then a second layer on doubles, then extending a row.
	 *
	 * @param avoid         positions that failed before
	 * @param backingBlocks how many backing blocks the bot carries (spots needing more are skipped)
	 */
	static @Nullable ChestSpot chestSpot(Set<BlockPos> avoid, int backingBlocks) {
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return null;
		List<BlockPos> chests = new ArrayList<>();
		for (BlockPos c : BaseData.chests())
			if (level.isLoaded(c) && level.getBlockState(c).is(Blocks.CHEST))
				chests.add(c); // plain chests only (a trapped chest never pairs with one)
		// 1) A partner beside a single chest.
		for (BlockPos c : chests) {
			BlockState cs = level.getBlockState(c);
			if (cs.getValue(ChestBlock.TYPE) != ChestType.SINGLE)
				continue;
			Direction f = cs.getValue(ChestBlock.FACING);
			for (Direction side : new Direction[] { f.getClockWise(), f.getCounterClockWise() }) {
				ChestSpot spot = chestAt(level, c.relative(side), f, c, avoid, backingBlocks);
				if (spot != null)
					return spot;
			}
		}
		// 2) A second layer on a double chest that stands on the floor.
		for (BlockPos c : chests) {
			BlockState cs = level.getBlockState(c);
			if (cs.getValue(ChestBlock.TYPE) == ChestType.SINGLE)
				continue;
			Direction f = cs.getValue(ChestBlock.FACING);
			BlockPos partner = c.relative(ChestBlock.getConnectedDirection(cs));
			for (BlockPos half : new BlockPos[] { c, partner }) {
				if (level.getBlockState(half.below()).getBlock() instanceof ChestBlock)
					continue; // already the upper layer
				ChestSpot spot = chestAt(level, half.above(), f, null, avoid, backingBlocks);
				if (spot != null)
					return spot;
			}
		}
		// 3) Extend the row of doubles sideways (on the floor).
		for (BlockPos c : chests) {
			BlockState cs = level.getBlockState(c);
			if (cs.getValue(ChestBlock.TYPE) == ChestType.SINGLE || level.getBlockState(c.below()).getBlock() instanceof ChestBlock)
				continue;
			Direction f = cs.getValue(ChestBlock.FACING);
			BlockPos partner = c.relative(ChestBlock.getConnectedDirection(cs));
			Direction along = partner.getX() > c.getX() ? Direction.EAST : partner.getX() < c.getX() ? Direction.WEST
					: partner.getZ() > c.getZ() ? Direction.SOUTH : Direction.NORTH;
			for (BlockPos s : new BlockPos[] { partner.relative(along), c.relative(along.getOpposite()) }) {
				ChestSpot spot = chestAt(level, s, f, null, avoid, 0);
				if (spot != null)
					return spot;
			}
		}
		return null;
	}

	/**
	 * Checks one chest position for the bank. {@code partner} is the single chest it should join (null =
	 * it stays single for now). Rules: inside the base (or a shelter slot), free with air above (the
	 * lid), open in front, no other single chest beside it that it could join by mistake, and support
	 * from the floor, or (on top of a chest) from a block behind it, possibly a backing column to
	 * place first.
	 */
	private static @Nullable ChestSpot chestAt(Level level, BlockPos s, Direction f, @Nullable BlockPos partner, Set<BlockPos> avoid, int backingBlocks) {
		if (avoid.contains(s) || !level.isLoaded(s) || !placeableArea(s))
			return null;
		if (!free(level, s) || !level.getBlockState(s.above()).isAir() || !free(level, s.relative(f)))
			return null;
		for (Direction side : new Direction[] { f.getClockWise(), f.getCounterClockWise() }) {
			BlockPos n = s.relative(side);
			if (n.equals(partner))
				continue;
			BlockState ns = level.getBlockState(n);
			if (ns.getBlock() instanceof ChestBlock && ns.getValue(ChestBlock.FACING) == f && ns.getValue(ChestBlock.TYPE) == ChestType.SINGLE)
				return null; // it could join that one instead
		}
		List<BlockPos> backing = new ArrayList<>();
		BlockState below = level.getBlockState(s.below());
		if (below.getBlock() instanceof ChestBlock) {
			// Upper layer: only two high, and never in the shelter (its ceiling would stop the lid).
			if (level.getBlockState(s.below(2)).getBlock() instanceof ChestBlock || BaseData.inBurrow(s))
				return null;
			BlockPos b1 = s.relative(f.getOpposite());
			if (!supportBlock(level, b1)) {
				if (!free(level, b1) || !placeableArea(b1))
					return null;
				BlockPos b0 = b1.below();
				if (!supportBlock(level, b0)) {
					if (!free(level, b0) || !placeableArea(b0) || !level.getBlockState(b0.below()).isFaceSturdy(level, b0.below(), Direction.UP))
						return null;
					backing.add(b0);
				}
				backing.add(b1);
			}
			if (backing.size() > backingBlocks)
				return null;
		} else if (!below.isFaceSturdy(level, s.below(), Direction.UP) || StorageChests.isStorage(below) || Stations.typeOf(below) != null) {
			return null;
		}
		BlockState state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, f);
		if (partner != null) {
			BlockState joined = null;
			for (ChestType t : new ChestType[] { ChestType.LEFT, ChestType.RIGHT }) {
				BlockState st = state.setValue(ChestBlock.TYPE, t);
				if (s.relative(ChestBlock.getConnectedDirection(st)).equals(partner))
					joined = st;
			}
			if (joined == null)
				return null;
			state = joined;
		}
		return new ChestSpot(s, state, backing);
	}

	/**
	 * A spot beside an existing furnace-type station of the same kind, facing the same way (a tidy
	 * row), or null. {@code type} is the station kind being placed.
	 */
	static @Nullable ChestSpot stationRowSpot(Stations.Type type, BlockState placing, Set<BlockPos> avoid) {
		Level level = Minecraft.getInstance().level;
		if (level == null || !placing.hasProperty(HorizontalDirectionalBlock.FACING))
			return null;
		for (java.util.Map.Entry<BlockPos, Stations.Type> e : BaseData.stations().entrySet()) {
			// One row for all the cookers (furnaces, smokers, blast furnaces), in the base, not in the
			// shelter's room ("it was placing the furnaces exclusively in the shelter").
			if (!isCooker(e.getValue()) || !isCooker(type) || BaseData.inBurrow(e.getKey()) || !level.isLoaded(e.getKey()))
				continue;
			BlockState st = level.getBlockState(e.getKey());
			if (!st.hasProperty(HorizontalDirectionalBlock.FACING))
				continue;
			Direction f = st.getValue(HorizontalDirectionalBlock.FACING);
			for (Direction side : new Direction[] { f.getClockWise(), f.getCounterClockWise() }) {
				BlockPos s = e.getKey().relative(side);
				if (avoid.contains(s) || !placeableArea(s) || !free(level, s) || !free(level, s.above()) || !free(level, s.relative(f)))
					continue;
				BlockState below = level.getBlockState(s.below());
				if (!below.isFaceSturdy(level, s.below(), Direction.UP) || StorageChests.isStorage(below) || Stations.typeOf(below) != null)
					continue;
				return new ChestSpot(s, placing.setValue(HorizontalDirectionalBlock.FACING, f), List.of());
			}
		}
		return null;
	}

	private static boolean isCooker(Stations.Type t) {
		return t == Stations.Type.FURNACE || t == Stations.Type.SMOKER || t == Stations.Type.BLAST_FURNACE;
	}

	/** Inside the base (2+ in from the edge) or a shelter furniture slot; outside the schematic (+1) and farms. */
	private static boolean placeableArea(BlockPos p) {
		boolean inBase = BaseData.hasBounds() && BaseData.inBounds(p) && p.getX() >= BaseData.minX() + 2 && p.getX() <= BaseData.maxX() - 2
				&& p.getZ() >= BaseData.minZ() + 2 && p.getZ() <= BaseData.maxZ() - 2;
		if (BaseData.inBurrow(p))
			return BurrowJob.isSlot(p);
		return inBase && !inBuildBox(p, 1) && !inFarm(p) && !inFarm(p.below()) && !nearPlayerBuild(p);
	}

	/** Air or something replaceable without fluid (grass, flowers): a block can go here. */
	private static boolean free(Level level, BlockPos p) {
		BlockState st = level.getBlockState(p);
		return (st.isAir() || st.canBeReplaced()) && level.getFluidState(p).isEmpty();
	}

	/** A solid, non-interactive block a chest can be placed against (stone, dirt, planks...). */
	private static boolean supportBlock(Level level, BlockPos p) {
		BlockState st = level.getBlockState(p);
		return !st.isAir() && !st.canBeReplaced() && st.isCollisionShapeFullBlock(level, p) && !st.hasBlockEntity() && Stations.typeOf(st) == null;
	}

	// ------------------------------------------------------------------ the player's buildings

	/** Columns (x/z packed as a long) within 2 blocks of a player-built block, and when they were scanned. */
	private static Set<Long> buildZone = Set.of();
	private static long buildZoneAt = 0;
	private static String buildZoneKey = "";

	/** True if {@code p} is within 2 blocks (horizontally, any height) of the player's buildings (see the class comment). */
	static boolean nearPlayerBuild(BlockPos p) {
		return buildZone().contains(columnKey(p.getX(), p.getZ()));
	}

	/** Forgets the scan (world change, new bounds). */
	static void resetBuildZone() {
		buildZone = Set.of();
		buildZoneAt = 0;
		buildZoneKey = "";
	}

	/** The cached zone, rescanned when older than a minute or when the base moved. Bases over 4,000,000 blocks aren't scanned. */
	private static Set<Long> buildZone() {
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return Set.of();
		String key = BaseData.minX() + "," + BaseData.minY() + "," + BaseData.minZ() + "," + BaseData.maxX() + "," + BaseData.maxY() + "," + BaseData.maxZ();
		long now = System.currentTimeMillis();
		if (key.equals(buildZoneKey) && now - buildZoneAt < 60_000)
			return buildZone;
		buildZoneKey = key;
		buildZoneAt = now;
		Set<Long> zone = new HashSet<>();
		if ((long) (BaseData.maxX() - BaseData.minX() + 1) * (BaseData.maxY() - BaseData.minY() + 9) * (BaseData.maxZ() - BaseData.minZ() + 1) <= 4_000_000) {
			BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
			for (int x = BaseData.minX(); x <= BaseData.maxX(); x++)
				for (int z = BaseData.minZ(); z <= BaseData.maxZ(); z++) {
					for (int y = BaseData.minY() - 4; y <= BaseData.maxY() + 4; y++) {
						m.set(x, y, z);
						if (!level.isLoaded(m) || BaseData.inBurrow(m))
							continue;
						if (playerBlock(level.getBlockState(m))) {
							for (int dx = -2; dx <= 2; dx++)
								for (int dz = -2; dz <= 2; dz++)
									zone.add(columnKey(x + dx, z + dz));
							break;
						}
					}
				}
		}
		buildZone = zone;
		return zone;
	}

	private static long columnKey(int x, int z) {
		return ((long) x << 32) ^ (z & 0xffffffffL);
	}

	/** A block a player builds with (see the class comment); never the bot's own materials. */
	static boolean playerBlock(BlockState s) {
		if (s.isAir())
			return false;
		if (s.is(BlockTags.PLANKS) || s.is(BlockTags.WOODEN_STAIRS) || s.is(BlockTags.WOODEN_SLABS) || s.is(BlockTags.WOODEN_FENCES) || s.is(BlockTags.DOORS)
				|| s.is(BlockTags.TRAPDOORS) || s.is(BlockTags.BEDS) || s.is(BlockTags.WOOL) || s.is(BlockTags.WOOL_CARPETS) || s.is(BlockTags.STONE_BRICKS)
				|| s.is(BlockTags.BANNERS) || s.is(BlockTags.IMPERMEABLE))
			return true; // IMPERMEABLE = glass and stained glass
		net.minecraft.world.level.block.Block b = s.getBlock();
		if (b == Blocks.BRICKS || b == Blocks.LANTERN || b == Blocks.SOUL_LANTERN || b == Blocks.BARREL || b == Blocks.BOOKSHELF)
			return true;
		return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath().endsWith("glass_pane");
	}

	// ------------------------------------------------------------------ keeping away from water

	/** How far (blocks) the shelter and the mine's first stretch preferably stay from water or lava. */
	static final int WATER_CLEARANCE = 6;

	/**
	 * Water and lava blocks in the box from {@code a} to {@code b} (inclusive; unloaded parts count as
	 * none). Used to put the shelter and the mine entrance where a stray dig won't open into water
	 * (see {@link BurrowJob#plan} and the project's mine entrance choice).
	 */
	static int fluidsIn(Level level, BlockPos a, BlockPos b) {
		int n = 0;
		for (BlockPos p : BlockPos.betweenClosed(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()), Math.max(a.getX(), b.getX()),
				Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()))) {
			if (level.isLoaded(p) && !level.getFluidState(p).isEmpty())
				n++;
		}
		return n;
	}

	/** True if there's water within {@code r} blocks of {@code p} horizontally (2 below to 1 above). */
	static boolean nearWater(Level level, BlockPos p, int r) {
		for (BlockPos q : BlockPos.betweenClosed(p.offset(-r, -2, -r), p.offset(r, 1, r)))
			if (level.isLoaded(q) && level.getFluidState(q).is(net.minecraft.tags.FluidTags.WATER))
				return true;
		return false;
	}

	/** The nearest spot to stand on dry ground within {@code r} blocks (4 down to 6 up), or null. */
	static @Nullable BlockPos nearestDry(Level level, BlockPos from, int r) {
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (BlockPos q : BlockPos.betweenClosed(from.offset(-r, -4, -r), from.offset(r, 6, r))) {
			if (!level.isLoaded(q) || !standable(level, q) || !level.getFluidState(q.below()).isEmpty())
				continue;
			double d = q.distSqr(from);
			if (d < bestD) {
				bestD = d;
				best = q.immutable();
			}
		}
		return best;
	}
}
