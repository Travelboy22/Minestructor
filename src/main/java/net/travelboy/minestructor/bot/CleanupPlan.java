package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.tags.FluidTags;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The whole climbing-dirt cleanup, planned in advance: every block in order, where the bot stands for
 * each, how it gets there, and every climbing pillar it has to put up on the way (whose blocks then
 * become part of the plan and come down too).
 *
 * <h2>How</h2>
 * <ol>
 *   <li><b>Snapshot</b> ({@link Capture}, on the game thread, a slice per tick so nothing stutters): the
 *       area around the dirt (20 blocks around, 6 below, 8 above, the bot included) is copied into a compact
 *       grid, one code per block: air (anything without a hitbox, or one no higher than a carpet), solid, half
 * (a bottom slab, a bed: stood on half a block lower), climbing dirt, a door or fence gate
 *       (passable: they open), a fence/wall (solid, but nothing to stand on), water, lava.
 *       Trapdoors count by their real shape (Baritone never opens them).</li>
 *   <li><b>Plan</b> ({@link #plan}, on a background thread): {@link CleanupSolver} plays the whole cleanup out
 *       on that grid with a simulated bot (all the rules are described there), and its steps are turned
 *       back into world positions. The bot's own pillars still standing from earlier plans are passed in
 *, so a new plan keeps riding them down instead of treating them as ordinary dirt.</li>
 *   <li><b>Run</b>: {@link CleanupRunner} carries the steps out and plans again whenever the real world
 *       doesn't go along.</li>
 * </ol>
 *
 * <h2>Why</h2>
 * Feature request: "an extremely robust and complicated and wonderful way of calculating the
 * order of operations necessary to remove all the scaffolding dirt from a build: the order, how it gets
 * there, and if it needs to place dirt to get there, it includes that dirt in the plan, the whole thing".
 */
final class CleanupPlan {
	// Grid codes.
	static final byte AIR = 0, SOLID = 1, DIRT = 2, DOOR = 3, FENCE = 4, WATER = 5, LAVA = 6, HALF = 7, LADDER = 8;

	/** What a step does. */
	enum Kind {
		/** Break {@code pos} standing at {@code stand}. */
		BREAK,
		/** Walk to {@code stand}. */
		WALK,
		/** Walk to {@code stand} and pillar up {@code height} blocks (the feet end at stand + height). */
		PILLAR,
		/** Put a dirt block at {@code pos} standing at {@code stand} (building a way down when boxed in). */
		PLACE
	}

	/** @param path for a WALK, the spots on the way, one move apart, ending at {@code stand}; else empty */
	record Step(Kind kind, BlockPos pos, BlockPos stand, int height, List<BlockPos> path) {
		Step(Kind kind, BlockPos pos, BlockPos stand, int height) {
			this(kind, pos, stand, height, List.of());
		}

		/** Where the bot's feet are once this step is done. */
		BlockPos endStand() {
			return kind == Kind.PILLAR ? stand.above(height) : stand;
		}

		@Override
		public String toString() {
			return switch (kind) {
				case BREAK -> "break " + BlockPlacer.fmt(pos) + " from " + BlockPlacer.fmt(stand);
				case WALK -> "walk to " + BlockPlacer.fmt(stand);
				case PILLAR -> "pillar " + height + " up at " + BlockPlacer.fmt(stand);
				case PLACE -> "place dirt at " + BlockPlacer.fmt(pos) + " from " + BlockPlacer.fmt(stand);
			};
		}
	}

	/** A finished plan. */
	record Result(List<Step> steps, Set<BlockPos> skipped, int pillarBlocks, int walks, long millis, boolean stranded) {
		String summary() {
			int breaks = 0;
			for (Step s : steps)
				if (s.kind() == Kind.BREAK)
					breaks++;
			return breaks + " blocks to break (" + pillarBlocks + " of them climbing pillars it will put up), " + walks + " walks"
					+ (skipped.isEmpty() ? "" : ", " + skipped.size() + " it can't plan a way to") + "; planned in " + millis + " ms";
		}
	}

	/** Reach used by the plan, eye to block centre (a little under the game's, for margin). */
	static final double REACH = 4.0;
	static final double EYE = 1.62;
	static final int MAX_DROP = 3, CLIMB_SIDE = 4, CLIMB_MAX = 24;
	/** How far around the dirt the snapshot reaches (sideways, below, above). */
	static final int MARGIN_SIDE = 20, MARGIN_DOWN = 6, MARGIN_UP = 8;
	/** The copy also takes in the whole build, this far round it (and below it), up to this many blocks. */
	static final int BUILD_MARGIN = 8, BUILD_MARGIN_DOWN = 4, MAX_CELLS_WITH_BUILD = 600_000;
	/** Planning limits: steps, cells per spots search, time. */
	static final int MAX_STEPS = 20000, MAX_CELLS = 12000;
	/** The user's real 446-block house plans in ~5 s offline; plenty of room on a slower machine. */
	static final long MAX_MILLIS = 25000;

	// ------------------------------------------------------------------ snapshot

	/** The copied area: origin, size, one code per block. Immutable once captured. */
	static final class Snapshot {
		final int x0, y0, z0, sx, sy, sz;
		final byte[] cells;
		/**
		 * The bottom-half stairs in the area, by cell: their facing (1 N, 2 E, 3 S, 4 W, as the look rules), 0 for
		 * anything else. A stair is a full block in {@link #cells}; walked up the way it faces it's two half steps, no jump.
		 */
		final byte[] stairs;
		/**
		 * Cells with something in them that has no hitbox but can't be built into either (a torch, a flower, a
		 * sign, a button): the bot walks through them, but dirt can't go there, so no pillar, step or support may use them.
		 */
		final java.util.BitSet noFill = new java.util.BitSet();

		Snapshot(int x0, int y0, int z0, int sx, int sy, int sz) {
			this.x0 = x0;
			this.y0 = y0;
			this.z0 = z0;
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
			this.cells = new byte[sx * sy * sz];
			this.stairs = new byte[sx * sy * sz];
		}
	}

	/** Copies the area around the dirt into a {@link Snapshot}, a budget of blocks per call (game thread). */
	static final class Capture {
		final Snapshot snap;
		final Set<BlockPos> dirt;
		private int index = 0;

		/** The box round two spots (for {@link CarefulMover}'s routes): no climbing dirt in it, just the world. */
		static Capture area(BlockPos a, BlockPos b, int side, int down, int up) {
			return area(a, b, side, down, up, Set.of());
		}

		/** The same with climbing dirt (coded {@link CleanupSolver#DIRT}) in it. */
		static Capture area(BlockPos a, BlockPos b, int side, int down, int up, Set<BlockPos> dirt) {
			int x0 = Math.min(a.getX(), b.getX()) - side, x1 = Math.max(a.getX(), b.getX()) + side;
			int y0 = Math.min(a.getY(), b.getY()) - down, y1 = Math.max(a.getY(), b.getY()) + up;
			int z0 = Math.min(a.getZ(), b.getZ()) - side, z1 = Math.max(a.getZ(), b.getZ()) + side;
			return new Capture(new Snapshot(x0, y0, z0, x1 - x0 + 1, y1 - y0 + 1, z1 - z0 + 1), dirt);
		}

		private Capture(Snapshot snap, Set<BlockPos> dirt) {
			this.snap = snap;
			this.dirt = dirt;
		}

		Capture(Set<BlockPos> dirt, BlockPos player) {
			this.dirt = dirt;
			int minX = player.getX(), minY = player.getY(), minZ = player.getZ(), maxX = minX, maxY = minY, maxZ = minZ;
			for (BlockPos p : dirt) {
				minX = Math.min(minX, p.getX());
				minY = Math.min(minY, p.getY());
				minZ = Math.min(minZ, p.getZ());
				maxX = Math.max(maxX, p.getX());
				maxY = Math.max(maxY, p.getY());
				maxZ = Math.max(maxZ, p.getZ());
			}
			minX -= MARGIN_SIDE;
			minZ -= MARGIN_SIDE;
			maxX += MARGIN_SIDE;
			maxZ += MARGIN_SIDE;
			minY -= MARGIN_DOWN;
			maxY += MARGIN_UP;
			// The whole build too (and a margin of ground round it), not only the area round the dirt. The box
			// round the dirt cut the house off above its lower floors, so the way out (stairs, the door) wasn't in the
			// plan: it thought a bot in a room with a ladder was boxed in ("I can't get down from here") and would have
			// paused the project instead of finishing. Left out only if that would make the copy huge.
			int[] b = BaseLayout.buildBox;
			if (b != null) {
				int nx0 = Math.min(minX, b[0] - BUILD_MARGIN), ny0 = Math.min(minY, b[1] - BUILD_MARGIN_DOWN), nz0 = Math.min(minZ, b[2] - BUILD_MARGIN);
				int nx1 = Math.max(maxX, b[3] + BUILD_MARGIN), ny1 = Math.max(maxY, b[4] + 2), nz1 = Math.max(maxZ, b[5] + BUILD_MARGIN);
				if ((long) (nx1 - nx0 + 1) * (ny1 - ny0 + 1) * (nz1 - nz0 + 1) <= MAX_CELLS_WITH_BUILD) {
					minX = nx0;
					minY = ny0;
					minZ = nz0;
					maxX = nx1;
					maxY = ny1;
					maxZ = nz1;
				}
			}
			snap = new Snapshot(minX, minY, minZ, maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1);
		}

		/** Copies up to {@code budget} more blocks; true when done. */
		boolean step(Level level, int budget) {
			Snapshot s = snap;
			int total = s.cells.length;
			BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
			int end = Math.min(total, index + budget);
			for (; index < end; index++) {
				int x = index % s.sx, rest = index / s.sx, z = rest % s.sz, y = rest / s.sz;
				m.set(s.x0 + x, s.y0 + y, s.z0 + z);
				s.cells[index] = code(level, m, dirt.contains(m));
				if (s.cells[index] == AIR) {
					BlockState st = level.getBlockState(m);
					if (!st.isAir() && !st.canBeReplaced() && st.getFluidState().isEmpty())
						s.noFill.set(index);
				}
				if (s.cells[index] == SOLID)
					s.stairs[index] = stairFacing(level.getBlockState(m));
			}
			return index >= total;
		}

		/** How far along the copy is (0..1). */
		double progress() {
			return snap.cells.length == 0 ? 1 : index / (double) snap.cells.length;
		}
	}

	/**
	 * The grid code a block will have once placed (for the build planner): from its shape in Litematica's copy
	 * of the schematic, like {@link #code} does for the world.
	 */
	static byte wantCode(BlockState s, net.minecraft.world.level.BlockGetter g, BlockPos p) {
		if (s.isAir() || !s.getFluidState().isEmpty())
			return AIR;
		if (Doors.toggleable(s) && !(s.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock))
			return DOOR;
		if (s.getBlock() instanceof net.minecraft.world.level.block.LadderBlock)
			return LADDER;
		net.minecraft.world.phys.shapes.VoxelShape shape = s.getCollisionShape(g, p);
		if (shape.isEmpty())
			return AIR;
		// Glass panes and iron bars too. Their collision reaches the top of the block, so they read as full blocks
		// you can stand on, but Baritone won't stand on them (test feedback: "it's pausing for maybe 5 seconds at a time,
		// then continuing": every pause was a walk to a spot on top of a glass pane it had just placed, refused after
		// Baritone's 2 s search, then the next try).
		if (s.getBlock() instanceof FenceBlock || s.getBlock() instanceof WallBlock || s.getBlock() instanceof FenceGateBlock
				|| s.getBlock() instanceof net.minecraft.world.level.block.IronBarsBlock)
			return FENCE;
		double top = shape.max(net.minecraft.core.Direction.Axis.Y);
		if (top <= 0.25)
			return AIR;
		if (top <= 0.75)
			return HALF;
		return SOLID;
	}

	/** A bottom-half stair's facing (1 N, 2 E, 3 S, 4 W), 0 for anything else. */
	static byte stairFacing(BlockState s) {
		if (!(s.getBlock() instanceof net.minecraft.world.level.block.StairBlock)
				|| s.getValue(net.minecraft.world.level.block.StairBlock.HALF) != net.minecraft.world.level.block.state.properties.Half.BOTTOM)
			return 0;
		return switch (s.getValue(net.minecraft.world.level.block.StairBlock.FACING)) {
			case NORTH -> 1;
			case EAST -> 2;
			case SOUTH -> 3;
			case WEST -> 4;
			default -> 0;
		};
	}

	/** The grid code for one block of the real world. */
	static byte code(Level level, BlockPos p, boolean trackedDirt) {
		// Below the world's floor counts as solid. It used to read as air (void), so the copied area had a
		// whole layer of fake "ground" under the bedrock, which the planner could take for the ground around the build.
		if (p.getY() < level.getMinBuildHeight())
			return SOLID;
		if (level.isOutsideBuildHeight(p))
			return AIR;
		if (!level.isLoaded(p))
			return SOLID;
		if (trackedDirt)
			return DIRT;
		BlockState s = level.getBlockState(p);
		FluidState f = s.getFluidState();
		if (!f.isEmpty())
			return f.is(FluidTags.LAVA) ? LAVA : WATER;
		// Baritone opens doors and fence gates on its way but never trapdoors, so a trapdoor counts by its
		// real shape (open = air, closed = solid) instead of as a passable door.
		if (Doors.toggleable(s) && !(s.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock))
			return DOOR;
		if (s.getBlock() instanceof net.minecraft.world.level.block.LadderBlock)
			return LADDER; // Climbable, holds the bot at any height, see-through
		net.minecraft.world.phys.shapes.VoxelShape shape = s.getCollisionShape(level, p);
		if (shape.isEmpty())
			return AIR;
		// Glass panes and iron bars too. Their collision reaches the top of the block, so they read as full blocks
		// you can stand on, but Baritone won't stand on them (test feedback: "it's pausing for maybe 5 seconds at a time,
		// then continuing": every pause was a walk to a spot on top of a glass pane it had just placed, refused after
		// Baritone's 2 s search, then the next try).
		if (s.getBlock() instanceof FenceBlock || s.getBlock() instanceof WallBlock || s.getBlock() instanceof FenceGateBlock
				|| s.getBlock() instanceof net.minecraft.world.level.block.IronBarsBlock)
			return FENCE;
		// How high the top is matters for walking. A carpet or thin snow is walked over like air; a bottom slab
		// or a bed is half a block (stepping from it onto a full block one higher is a 1.5-block climb: the bot got
		// stuck on a tower after the plan sent it from a slab onto a top slab); anything higher is a full block.
		double top = shape.max(net.minecraft.core.Direction.Axis.Y);
		if (top <= 0.25)
			return AIR;
		if (top <= 0.75)
			return HALF;
		return SOLID;
	}

	// ------------------------------------------------------------------ planning (background thread)

	/**
	 * Plans the whole cleanup with {@link CleanupSolver} (see there for how) and turns its steps back into
	 * world positions. Runs without touching the world.
	 *
	 * @param snap          the copied area (its DIRT cells are the dirt to remove)
	 * @param start         the block the bot's feet are in
	 * @param blockedStands spots Baritone couldn't get to: never walked to or pillared from
	 */
	static Result plan(Snapshot snap, BlockPos start, Set<BlockPos> blockedStands, List<int[]> ownPillars) {
		long t0 = System.currentTimeMillis();
		List<Integer> blocked = new ArrayList<>();
		for (BlockPos b : blockedStands) {
			int i = local(snap, b);
			if (i >= 0)
				blocked.add(i);
		}
		int startIdx = local(snap, start);
		if (startIdx < 0)
			return new Result(List.of(), Set.of(), 0, 0, 0, false);
		CleanupSolver solver = new CleanupSolver(snap.sx, snap.sy, snap.sz, snap.cells, startIdx, blocked.stream().mapToInt(Integer::intValue).toArray());
		solver.setStairs(snap.stairs);
		solver.setNoFill(snap.noFill);
		for (int[] pl : ownPillars) { // The bot's own pillars still standing, oldest first
			int b = local(snap, new BlockPos(pl[0], pl[1], pl[2]));
			if (b >= 0)
				solver.addOwnPillar(b, pl[3]);
		}
		CleanupSolver.Result r = solver.solve(MAX_MILLIS);
		List<Step> steps = new ArrayList<>();
		for (CleanupSolver.Step st : r.steps()) {
			switch (st.kind()) {
				case CleanupSolver.BREAK -> steps.add(new Step(Kind.BREAK, world(snap, solver, st.target()), world(snap, solver, st.stand()), 0));
				case CleanupSolver.WALK -> {
					List<BlockPos> path = new ArrayList<>();
					if (st.path() != null)
						for (int c : st.path())
							path.add(world(snap, solver, c));
					steps.add(new Step(Kind.WALK, world(snap, solver, st.stand()), world(snap, solver, st.stand()), 0, path));
				}
				case CleanupSolver.PLACE -> steps.add(new Step(Kind.PLACE, world(snap, solver, st.target()), world(snap, solver, st.stand()), 0));
				default -> steps.add(new Step(Kind.PILLAR, world(snap, solver, st.stand()), world(snap, solver, st.stand()), st.height()));
			}
		}
		Set<BlockPos> skipped = new HashSet<>();
		for (int i : r.skipped())
			skipped.add(world(snap, solver, i));
		return new Result(steps, skipped, r.pillarBlocks(), r.walks(), System.currentTimeMillis() - t0, r.stranded());
	}

	/** Index of a world position in the snapshot, or -1 outside it. */
	static int local(Snapshot s, BlockPos p) {
		int x = p.getX() - s.x0, y = p.getY() - s.y0, z = p.getZ() - s.z0;
		if (x < 0 || y < 0 || z < 0 || x >= s.sx || y >= s.sy || z >= s.sz)
			return -1;
		return (y * s.sz + z) * s.sx + x;
	}

	static BlockPos world(Snapshot s, CleanupSolver solver, int i) {
		return new BlockPos(s.x0 + solver.x(i), s.y0 + solver.y(i), s.z0 + solver.z(i));
	}

	private static final int[][] DIRS = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };

	static double[] eye(BlockPos s) {
		return new double[] { s.getX() + 0.5, s.getY() + EYE, s.getZ() + 0.5 };
	}

	static double dist(double[] e, BlockPos d) {
		double x = d.getX() + 0.5 - e[0], y = d.getY() + 0.5 - e[1], z = d.getZ() + 0.5 - e[2];
		return Math.sqrt(x * x + y * y + z * z);
	}

	static long col(int x, int z) {
		return ((long) x << 32) ^ (z & 0xffffffffL);
	}
}
