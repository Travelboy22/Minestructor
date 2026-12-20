package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds the player's animal pens by themselves: farm animals standing in a space they can't walk out of, closed in
 * by fences, walls and gates.
 *
 * <h2>How</h2>
 * For every farm animal within the search radius that isn't already in a known pen: a flood fill over the ground it can
 * walk on, from where it stands, one block up or down at a time (what an animal can step). A step is a boundary when the
 * next column has a fence, wall or fence gate at foot or head height (open gates count: a pen's gate is part of its
 * fence), or no ground an animal could step to (a cliff, a drop of two or more, water). The space is a pen when the fill
 * stops before {@link #MAX_CELLS} blocks and at least {@link #MIN_FENCE} of its boundary steps are fences, walls or gates
 * (a valley closed in by hills isn't a pen). The pen is the box round the space, from the floor to three blocks above it.
 */
final class PenFinder {
	private PenFinder() {
	}

	private static final int MAX_CELLS = 2000, MIN_FENCE = 6;

	/**
	 * Adds every new pen found round {@code center} within {@code radius} blocks (sideways) to {@link BaseData}.
	 *
	 * @return how many were added
	 */
	static int findAndAdd(Level level, BlockPos center, int radius) {
		AABB area = new AABB(center).inflate(radius, 24, radius);
		List<Animal> animals = level.getEntitiesOfClass(Animal.class, area, a -> a.isAlive() && !(a instanceof TamableAnimal t && t.isTame()));
		int added = 0;
		Set<Long> covered = new HashSet<>();
		for (Animal a : animals) {
			BlockPos start = a.blockPosition();
			if (BaseData.inPen(start) || covered.contains(start.asLong()))
				continue;
			int[] box = fill(level, start, covered);
			if (box == null)
				continue;
			BaseData.addPenBox(box[0], box[1], box[2], box[3], box[4], box[5]);
			added++;
		}
		return added;
	}

	/** The box of the closed-in space round {@code start} (x0,y0,z0,x1,y1,z1), or null if it isn't a pen. */
	private static int @org.jetbrains.annotations.Nullable [] fill(Level level, BlockPos start, Set<Long> covered) {
		Set<Long> seen = new HashSet<>();
		ArrayDeque<BlockPos> q = new ArrayDeque<>();
		BlockPos s0 = floorNear(level, start, 1);
		if (s0 == null)
			return null;
		q.add(s0);
		seen.add(key(s0.getX(), s0.getZ()));
		int fence = 0;
		int x0 = s0.getX(), x1 = x0, z0 = s0.getZ(), z1 = z0, y0 = s0.getY(), y1 = y0;
		Set<BlockPos> cells = new HashSet<>();
		while (!q.isEmpty()) {
			BlockPos c = q.poll();
			cells.add(c);
			if (cells.size() > MAX_CELLS)
				return null; // open country
			x0 = Math.min(x0, c.getX());
			x1 = Math.max(x1, c.getX());
			z0 = Math.min(z0, c.getZ());
			z1 = Math.max(z1, c.getZ());
			y0 = Math.min(y0, c.getY());
			y1 = Math.max(y1, c.getY());
			for (Direction d : Direction.Plane.HORIZONTAL) {
				int nx = c.getX() + d.getStepX(), nz = c.getZ() + d.getStepZ();
				if (seen.contains(key(nx, nz)))
					continue;
				if (barrier(level, new BlockPos(nx, c.getY(), nz))) {
					fence++;
					continue;
				}
				BlockPos n = floorNear(level, new BlockPos(nx, c.getY(), nz), 1);
				if (n == null)
					continue; // a cliff, a drop, water: a boundary too, but not a fence
				seen.add(key(nx, nz));
				q.add(n);
			}
		}
		if (fence < MIN_FENCE || cells.size() < 2)
			return null;
		for (BlockPos c : cells)
			covered.add(c.asLong());
		return new int[] { x0, y0 - 1, z0, x1, y1 + 3, z1 };
	}

	/** True if a fence, wall or gate stands in this column at foot height, just below or just above. */
	private static boolean barrier(Level level, BlockPos feet) {
		for (int dy = -1; dy <= 1; dy++) {
			BlockState s = level.getBlockState(feet.above(dy));
			if (s.getBlock() instanceof FenceBlock || s.getBlock() instanceof WallBlock || s.getBlock() instanceof FenceGateBlock)
				return true;
		}
		return false;
	}

	/**
	 * Where an animal would stand in this column within {@code step} blocks up or down of {@code p}'s height: solid ground
	 * under it, room for its feet and head, no fluid. Null if there's no such place.
	 */
	private static @org.jetbrains.annotations.Nullable BlockPos floorNear(Level level, BlockPos p, int step) {
		for (int dy : new int[] { 0, 1, -1, 2, -2 }) {
			if (Math.abs(dy) > step)
				continue;
			BlockPos f = p.above(dy);
			BlockState feet = level.getBlockState(f), head = level.getBlockState(f.above()), under = level.getBlockState(f.below());
			if (!feet.getCollisionShape(level, f).isEmpty() || !head.getCollisionShape(level, f.above()).isEmpty())
				continue;
			if (!feet.getFluidState().isEmpty() || under.getCollisionShape(level, f.below()).isEmpty())
				continue;
			return f.immutable();
		}
		return null;
	}

	private static long key(int x, int z) {
		return ((long) x << 32) ^ (z & 0xffffffffL);
	}
}
