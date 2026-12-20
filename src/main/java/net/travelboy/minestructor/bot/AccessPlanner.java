package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Plans dirt access stairs instead of pillaring everywhere.
 *
 * <h2>What it builds</h2>
 * Looks at which remaining blocks are too high to reach from the ground (more than
 * {@link #REACH_UP} above the ground feet height), picks walkway heights ("tiers") that cover them,
 * and lays out:
 * <ul>
 *   <li>one dirt staircase winding around the build on the ring 2 blocks outside the schematic's
 *       enclosing box (each step = a support block plus a filler underneath so it can be placed
 *       against), and</li>
 *   <li>a walkway ring 1 block outside the box at each tier, starting next to the step that
 *       reaches that height.</li>
 * </ul>
 * Nothing is placed where the schematic wants a block (or directly above/below such a spot), and
 * stairs must have 3 blocks of headroom. The blocks are placed in order by {@link BlockPlacer}
 * ({@code keepOrder = true}), tracked by {@link Scaffold} (they are dirt) and removed when the
 * build is done.
 *
 * <h2>Algorithm</h2>
 * <ol>
 *   <li>Ground height = median of standable heights sampled on the 2-out ring ({@link #groundFeet}).</li>
 *   <li>Tiers: repeatedly take the highest unreachable Y, put a tier's feet REACH_UP below it, and
 *       drop every Y the tier covers (feet-1 and up).</li>
 *   <li>Steps = top tier feet - ground. If that's more than one lap of the ring, give up (null).</li>
 *   <li>Try 4 starting points x 2 directions around the ring; take the first staircase whose
 *       cells all have headroom and avoid the build ({@link #stairFits}).</li>
 * </ol>
 * Returns null when access isn't needed or can't be planned; BuildController then falls back to
 * dirt pillars chosen per block by {@link PlacementPlanner}.
 */
public final class AccessPlanner {
	/** Highest block above your feet you can comfortably place from where you stand (eye 1.62 + reach). */
	private static final int REACH_UP = 4;

	/**
	 * A planned access structure: the dirt blocks to place (in order), the feet height of each walkway
	 * tier, and the ground feet height it starts from. {@link #dirtNeeded()} is the dirt it costs.
	 */
	public record Result(List<MaterialReport.Pending> blocks, List<Integer> tierFeet, int groundFeet) {
		public int dirtNeeded() {
			return blocks.size();
		}
	}

	/** A column position on a ring around the build. */
	private record Cell(int x, int z) {
	}

	private AccessPlanner() {
	}

	/**
	 * Plans access for the placement's remaining blocks (see class comment).
	 *
	 * @return the plan, or null if every remaining block is reachable from the ground, the ground
	 *         can't be found, the build is too tall for one lap, or no staircase fits the terrain
	 */
	public static @Nullable Result plan(Level level, SchematicPlacement placement, MaterialReport report) {
		Box box = PlacementReader.enclosingBox(placement); // Litematica's own field is often null
		if (box == null || box.getPos1() == null || box.getPos2() == null)
			return null;
		int minX = Math.min(box.getPos1().getX(), box.getPos2().getX()), maxX = Math.max(box.getPos1().getX(), box.getPos2().getX());
		int minY = Math.min(box.getPos1().getY(), box.getPos2().getY()), maxY = Math.max(box.getPos1().getY(), box.getPos2().getY());
		int minZ = Math.min(box.getPos1().getZ(), box.getPos2().getZ()), maxZ = Math.max(box.getPos1().getZ(), box.getPos2().getZ());

		Integer ground = groundFeet(level, minX, maxX, minY, maxY, minZ, maxZ);
		if (ground == null)
			return null;
		int groundFeet = ground;

		// Which heights still need building that you can't reach from the ground?
		TreeSet<Integer> highYs = new TreeSet<>(Collections.reverseOrder());
		for (MaterialReport.Pending p : report.pendingRegular())
			if (p.pos().getY() > groundFeet + REACH_UP)
				highYs.add(p.pos().getY());
		for (MaterialReport.Pending p : report.pendingSpecials())
			if (p.pos().getY() > groundFeet + REACH_UP)
				highYs.add(p.pos().getY());
		if (highYs.isEmpty())
			return null;

		// Pick walkway heights: each covers roughly one block below its feet up to REACH_UP above.
		List<Integer> tiers = new ArrayList<>();
		while (!highYs.isEmpty()) {
			int top = highYs.first();
			int feet = top - REACH_UP;
			if (feet <= groundFeet + 1)
				break;
			tiers.add(feet);
			highYs.removeIf(y -> y >= feet - 1);
		}
		if (tiers.isEmpty())
			return null;
		Collections.sort(tiers);
		int topFeet = tiers.get(tiers.size() - 1);
		int steps = topFeet - groundFeet;

		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		List<Cell> stairRing = ring(minX, maxX, minZ, maxZ, 2);
		List<Cell> walkRing = ring(minX, maxX, minZ, maxZ, 1);
		if (steps >= stairRing.size())
			return null; // would wrap all the way round; too tall for one lap

		// Try a few starting corners and both directions; take the first staircase that fits the terrain.
		int n = stairRing.size();
		int[] starts = {0, n / 4, n / 2, 3 * n / 4};
		for (int start : starts) {
			for (int dir : new int[]{1, -1}) {
				List<Cell> path = new ArrayList<>();
				for (int i = 0; i <= steps; i++)
					path.add(stairRing.get(Math.floorMod(start + dir * i, n)));
				if (!stairFits(level, schematic, path, groundFeet))
					continue;
				return new Result(buildBlocks(level, schematic, path, groundFeet, tiers, walkRing), tiers, groundFeet);
			}
		}
		return null;
	}

	/**
	 * Turns a staircase path and tier list into the ordered dirt blocks to place, skipping positions
	 * that are already solid. Walkway blocks that would intrude on the build or lack headroom are
	 * skipped (the walkway simply has a gap there).
	 */
	private static List<MaterialReport.Pending> buildBlocks(Level level, @Nullable WorldSchematic schematic, List<Cell> path, int groundFeet, List<Integer> tiers,
			List<Cell> walkRing) {
		Set<BlockPos> order = new LinkedHashSet<>();
		// Staircase: step i stands on a block at groundFeet - 1 + i, with a filler underneath so each block has something to be placed against.
		for (int i = 1; i < path.size(); i++) {
			Cell c = path.get(i);
			int support = groundFeet - 1 + i;
			order.add(new BlockPos(c.x(), support - 1, c.z()));
			order.add(new BlockPos(c.x(), support, c.z()));
			// Walkway at this height, starting right next to this step and going all the way round.
			for (int feet : tiers) {
				if (support == feet - 1) {
					int startIdx = nearestIndex(walkRing, c);
					for (int k = 0; k < walkRing.size(); k++) {
						Cell w = walkRing.get((startIdx + k) % walkRing.size());
						BlockPos floor = new BlockPos(w.x(), feet - 1, w.z());
						if (wanted(schematic, floor) || wanted(schematic, floor.above()) || wanted(schematic, floor.above(2)))
							continue; // never put scaffolding where the build goes
						if (!passable(level, floor.above()) || !passable(level, floor.above(2)))
							continue; // terrain in the way
						order.add(floor);
					}
				}
			}
		}
		List<MaterialReport.Pending> out = new ArrayList<>();
		BlockState dirt = Blocks.DIRT.defaultBlockState();
		for (BlockPos p : order) {
			BlockState s = level.getBlockState(p);
			if (!s.isAir() && !s.canBeReplaced())
				continue; // already solid
			out.add(new MaterialReport.Pending(p, dirt, Items.DIRT));
		}
		return out;
	}

	/** True if the staircase starts on solid ground and every step has 3 free blocks and avoids the build. */
	private static boolean stairFits(Level level, @Nullable WorldSchematic schematic, List<Cell> path, int groundFeet) {
		// Must start from solid ground.
		Cell first = path.get(0);
		BlockPos startFloor = new BlockPos(first.x(), groundFeet - 1, first.z());
		if (!level.getBlockState(startFloor).isFaceSturdy(level, startFloor, Direction.UP))
			return false;
		for (int i = 0; i < path.size(); i++) {
			Cell c = path.get(i);
			int feet = groundFeet + i;
			BlockPos f = new BlockPos(c.x(), feet, c.z());
			if (!passable(level, f) || !passable(level, f.above()) || !passable(level, f.above(2)))
				return false; // terrain or a tree in the way (extra headroom for jumping)
			if (wanted(schematic, f) || wanted(schematic, f.above()) || wanted(schematic, f.below()))
				return false;
		}
		return true;
	}

	/** The usual height you'd stand at on the ground around the build (median of samples just outside it). */
	private static @Nullable Integer groundFeet(Level level, int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
		List<Integer> samples = new ArrayList<>();
		for (Cell c : ring(minX, maxX, minZ, maxZ, 2)) {
			for (int y = maxY + 2; y >= minY - 6; y--) {
				BlockPos feet = new BlockPos(c.x(), y, c.z());
				BlockPos below = feet.below();
				if (passable(level, feet) && passable(level, feet.above()) && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) {
					samples.add(y);
					break;
				}
			}
		}
		if (samples.isEmpty())
			return null;
		Collections.sort(samples);
		return samples.get(samples.size() / 2);
	}

	/** Cells on the rectangle {@code margin} blocks outside the box, in order around it (clockwise from the north-west corner). */
	private static List<Cell> ring(int minX, int maxX, int minZ, int maxZ, int margin) {
		int x0 = minX - margin, x1 = maxX + margin, z0 = minZ - margin, z1 = maxZ + margin;
		List<Cell> out = new ArrayList<>();
		for (int x = x0; x < x1; x++)
			out.add(new Cell(x, z0));
		for (int z = z0; z < z1; z++)
			out.add(new Cell(x1, z));
		for (int x = x1; x > x0; x--)
			out.add(new Cell(x, z1));
		for (int z = z1; z > z0; z--)
			out.add(new Cell(x0, z));
		return out;
	}

	/** Index of the cell closest (Manhattan) to {@code to}. */
	private static int nearestIndex(List<Cell> cells, Cell to) {
		int best = 0;
		int bestDist = Integer.MAX_VALUE;
		for (int i = 0; i < cells.size(); i++) {
			Cell c = cells.get(i);
			int d = Math.abs(c.x() - to.x()) + Math.abs(c.z() - to.z());
			if (d < bestDist) {
				bestDist = d;
				best = i;
			}
		}
		return best;
	}

	/** True if the position has no collision (can be walked/stood in). */
	private static boolean passable(Level level, BlockPos p) {
		return level.getBlockState(p).getCollisionShape(level, p).isEmpty();
	}

	/** True if the finished build has a block at {@code p}. */
	private static boolean wanted(@Nullable WorldSchematic schematic, BlockPos p) {
		return schematic != null && !schematic.getBlockState(p).isAir();
	}
}
