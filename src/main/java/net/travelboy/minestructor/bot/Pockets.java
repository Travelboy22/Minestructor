package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Spots the finished build closes in, where temporary dirt must never go.
 *
 * <h2>Why</h2>
 * User, 22:03: "and dirt behind the chests. why is it leaving dirt in places it can't reach later". Eight dirt blocks
 * were left at y -50 in the storage room, in the one-block gaps between the chest walls and the beams, under the ceiling
 * (z 40 and z 44, x -77..-73). The placer put them there as temporary dirt (supports and bridges for the ceiling and the
 * chests: step log, 22 Oct 23:38-23:40 and again 23 Oct 19:48-19:50), while the room was still open; then the ceiling went
 * on above them and the chests beside them, and each was left in a tunnel one block high, open only at its ends: nothing
 * could see it from anywhere it could stand, so the cleanup couldn't take it down (21:50: "8 unreachable").
 *
 * <h2>What</h2>
 * A spot is a pocket when, in the finished build, at most two of its six sides are open: the schematic has nothing there
 * and the world has nothing solid there (climbing dirt counts as open: it's coming down). A one-block tunnel, the corner
 * of a crawl space, a gap behind a wall of chests. The build's planner (BuildRunner: through the snapshot's no-fill cells)
 * and the placer (supports and dirt bridges) never put dirt in one.
 */
final class Pockets {
	private Pockets() {
	}

	/** True if the finished build closes {@code p} in (at most two open sides). */
	static boolean isPocket(Level level, WorldSchematic sw, BlockPos p) {
		int open = 0;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (Direction d : Direction.values()) {
			m.setWithOffset(p, d);
			if (!sw.getBlockState(m).isAir())
				continue; // the build puts something there
			BlockState w = level.getBlockState(m);
			if (!w.isAir() && !w.getCollisionShape(level, m).isEmpty() && !Scaffold.isScaffoldItem(w.getBlock().asItem()))
				continue; // the ground, or something else solid that stays
			if (++open > 2)
				return false;
		}
		return true;
	}
}
