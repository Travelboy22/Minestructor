package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;

import org.jetbrains.annotations.Nullable;

/**
 * Helpers for blocks made of two parts that are placed with a single item: beds (foot + head),
 * doors and tall plants (lower + upper half).
 * <p>
 * Baritone's builder can't place these correctly (it treats each half as its own block), so the
 * schematic analysis routes them to {@link BlockPlacer} and Baritone is told to ignore them. Parts
 * are identified purely by blockstate properties ({@code DOUBLE_BLOCK_HALF}, {@code BED_PART}), so
 * modded two-part blocks that use the same properties work too.
 */
public final class MultiBlocks {
	private MultiBlocks() {
	}

	/** True for states with a DOUBLE_BLOCK_HALF or BED_PART property. */
	public static boolean isMultiPart(BlockState state) {
		return state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) || state.hasProperty(BlockStateProperties.BED_PART);
	}

	/** The part you actually place with the item (door/plant lower half, bed foot). */
	public static boolean isPrimary(BlockState state) {
		if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF))
			return state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER;
		if (state.hasProperty(BlockStateProperties.BED_PART))
			return state.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT;
		return true;
	}

	/** Position of the other part. */
	public static BlockPos partnerPos(BlockPos pos, BlockState state) {
		if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF))
			return state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER ? pos.above() : pos.below();
		if (state.hasProperty(BlockStateProperties.BED_PART)) {
			Direction facing = state.getValue(HorizontalDirectionalBlock.FACING);
			return state.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT ? pos.relative(facing) : pos.relative(facing.getOpposite());
		}
		return pos;
	}

	/** Facing the player must look toward when placing (beds face away from the player), or null if direction doesn't matter. */
	public static @Nullable Direction requiredFacing(BlockState state) {
		return state.hasProperty(HorizontalDirectionalBlock.FACING) ? state.getValue(HorizontalDirectionalBlock.FACING) : null;
	}

	/**
	 * True if {@code actual} counts as the schematic's {@code expected} state. Properties that change
	 * by themselves in a live world (POWERED, OCCUPIED) are ignored, and so is OPEN when
	 * {@code ignoreOpen} is set. Stricter than {@link PlacementPlanner#plannedMatch} (used for the
	 * two halves of multi-part blocks, whose other properties must match exactly).
	 */
	public static boolean matches(BlockState actual, BlockState expected, boolean ignoreOpen) {
		if (actual == expected)
			return true;
		if (actual.getBlock() != expected.getBlock())
			return false;
		for (Property<?> prop : expected.getProperties()) {
			if (prop == BlockStateProperties.POWERED || prop == BlockStateProperties.OCCUPIED)
				continue;
			if (ignoreOpen && prop == BlockStateProperties.OPEN)
				continue;
			if (!actual.hasProperty(prop) || !actual.getValue(prop).equals(expected.getValue(prop)))
				return false;
		}
		return true;
	}
}
