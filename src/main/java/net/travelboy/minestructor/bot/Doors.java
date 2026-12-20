package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.calc.IPath;
import baritone.api.utils.BetterBlockPos;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;

import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Optional;

/**
 * Doors, fence gates and trapdoors: which ones a player can open by hand, whether one is only
 * "wrong" because it's open or closed, and which closed one stands in the bot's way.
 *
 * <h2>What</h2>
 * <ul>
 *   <li>{@link #toggleable}: wooden and copper doors and trapdoors, and every fence gate (not iron
 *       doors or iron trapdoors, which need redstone).</li>
 *   <li>{@link #wrongOnlyOpen}: the block is the schematic's block in every way except OPEN, so it
 *       needs a right-click, not breaking and re-placing.</li>
 *   <li>{@link #closedInWay}: the closed door/gate/trapdoor on the next steps of Baritone's path, or
 *       right next to the player, that stops it walking on.</li>
 * </ul>
 *
 * <h2>Why</h2>
 * Test feedback: "it says walking to place stone, but it's not moving; it might not know how to open
 * and close doors". Two things went wrong. A door of the build that Baritone had walked through was
 * left open, the schematic wants it closed, so the placer thought something was "in the way" of the
 * door and asked Baritone to break it, which Baritone may not do in project mode (doors are
 * protected): a minute lost per try ("Couldn't clear the space for Spruce Door"). And the walk to a
 * spot inside the house could stall at a closed door. {@link BlockPlacer} now right-clicks doors that
 * are only open/closed wrong, and opens a closed door in its way when its walk stalls.
 *
 * <h2>Porting notes</h2>
 * Baritone {@code IPathingBehavior#getPath()}, {@code IPath#positions()}; vanilla {@code DoorBlock},
 * {@code FenceGateBlock}, {@code TrapDoorBlock}, {@code BlockStateProperties.OPEN}.
 */
final class Doors {
	private Doors() {
	}

	/** True for a door, fence gate or trapdoor a player can open and close by hand. */
	static boolean toggleable(BlockState s) {
		if (!s.hasProperty(BlockStateProperties.OPEN))
			return false;
		if (s.is(Blocks.IRON_DOOR) || s.is(Blocks.IRON_TRAPDOOR))
			return false;
		return s.getBlock() instanceof DoorBlock || s.getBlock() instanceof FenceGateBlock || s.getBlock() instanceof TrapDoorBlock;
	}

	/** True if {@code actual} is {@code want} in every property except OPEN, and OPEN differs. */
	static boolean wrongOnlyOpen(BlockState actual, BlockState want) {
		if (actual.getBlock() != want.getBlock() || !want.hasProperty(BlockStateProperties.OPEN))
			return false;
		if (actual.getValue(BlockStateProperties.OPEN) == want.getValue(BlockStateProperties.OPEN))
			return false;
		for (Property<?> p : want.getProperties()) {
			if (p == BlockStateProperties.OPEN || p == BlockStateProperties.POWERED || p == BlockStateProperties.WATERLOGGED)
				continue;
			if (!actual.getValue(p).equals(want.getValue(p)))
				return false;
		}
		return true;
	}

	/** True if the closed door/gate/trapdoor at {@code p} blocks walking through its block. */
	private static boolean closedBarrier(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		if (!toggleable(s) || s.getValue(BlockStateProperties.OPEN))
			return false;
		// A trapdoor lying flat on the floor or ceiling doesn't stop anyone walking past.
		return !(s.getBlock() instanceof TrapDoorBlock) || !s.getCollisionShape(level, p).isEmpty();
	}

	/**
	 * The closed door, gate or trapdoor in the bot's way: on the next six steps of Baritone's path (feet
	 * or head height), else any within 2 blocks of the player at feet or head height. Null if none.
	 * Doors are returned as their lower half.
	 */
	static @Nullable BlockPos closedInWay(Level level, LocalPlayer player) {
		BlockPos feet = player.blockPosition();
		try {
			Optional<IPath> path = BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().getPath();
			if (path.isPresent()) {
				List<BetterBlockPos> pos = path.get().positions();
				int start = 0;
				double best = Double.MAX_VALUE;
				for (int i = 0; i < pos.size(); i++) {
					double d = pos.get(i).distSqr(feet);
					if (d < best) {
						best = d;
						start = i;
					}
				}
				for (int i = start; i < pos.size() && i <= start + 6; i++)
					for (BlockPos c : new BlockPos[] { pos.get(i), pos.get(i).above() })
						if (closedBarrier(level, c))
							return lower(level, c);
			}
		} catch (Throwable ignored) {
			// no Baritone path: fall back to looking around
		}
		for (int dy = 0; dy <= 1; dy++)
			for (int dx = -2; dx <= 2; dx++)
				for (int dz = -2; dz <= 2; dz++) {
					BlockPos c = feet.offset(dx, dy, dz);
					if (closedBarrier(level, c))
						return lower(level, c);
				}
		return null;
	}

	/** The lower half of a door (the half that gets clicked), or the position itself. */
	private static BlockPos lower(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		if (s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)
			return p.below();
		return p;
	}
}
