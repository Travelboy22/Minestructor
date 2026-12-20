package net.travelboy.minestructor.bot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import org.jetbrains.annotations.Nullable;

/**
 * Chests (single and double) and hoppers, placed the right way round.
 *
 * <h2>Why</h2>
 * User, 21:19: "it broke blocks that it needed to have there in order to place hoppers against them"; 21:26: "make a
 * robust chest, and hopper, in the right direction placing system". The small house's furnace row: chests that are the
 * halves of double chests, hoppers pointing into them. let a half go in single; this does the whole thing.
 *
 * <h2>The game's rules</h2>
 * <ul>
 *   <li><b>Chest</b>: it faces the player (the look's opposite). Sneaking and clicking the side face of a single chest
 *       of the same kind facing across that face, it joins that chest (its facing, LEFT or RIGHT from the face). Not
 *       sneaking, a single chest joins a same-kind single chest of the same facing beside it on its own. So a half of a
 *       double chest is made by a sneaking click on its partner's side (preferred), or by a plain click on something
 *       that doesn't open with the partner already standing beside it; with the partner not there yet it goes in single
 *       and is joined when the partner goes in. A wanted single chest next to a same-facing single chest has to be
 *       placed sneaking (or it joins).</li>
 *   <li><b>Hopper</b>: it points into the block whose face was clicked (clicked face's opposite; up becomes down). So
 *       that block has to be there first ({@link #dependsOn}).</li>
 * </ul>
 * The planner asks the game itself (PlacementSim, with the sneak state of the click forced, PlacementSim#forcedSneak);
 * this class only says what to ask for ({@link #planningWant}) and what counts as right so far ({@link #ok}).
 */
final class ChestPairs {
	private ChestPairs() {
	}

	/** True for a chest (or trapped chest) state. */
	static boolean isChest(BlockState s) {
		return s.getBlock() instanceof ChestBlock && s.hasProperty(ChestBlock.TYPE);
	}

	/** True for the left or right half of a double chest. */
	static boolean isHalf(BlockState s) {
		return isChest(s) && s.getValue(ChestBlock.TYPE) != ChestType.SINGLE;
	}

	/** Where the other half of a double-chest half goes. */
	static BlockPos partnerPos(BlockPos pos, BlockState half) {
		return pos.relative(ChestBlock.getConnectedDirection(half));
	}

	/**
	 * What one click has to give for {@code want} at {@code pos} right now: a half of a double chest whose partner spot
	 * has no chest yet goes in single (the right facing); joined later, from the other half. Anything else unchanged.
	 */
	static BlockState planningWant(Level level, BlockPos pos, BlockState want) {
		if (!isHalf(want))
			return want;
		BlockState partner = level.getBlockState(partnerPos(pos, want));
		if (partner.getBlock() == want.getBlock())
			return want; // the partner is there: this click has to join it
		return want.setValue(ChestBlock.TYPE, ChestType.SINGLE);
	}

	/**
	 * Whether {@code actual} at {@code pos} is right so far for {@code want}, as far as chests go (everything else is
	 * {@link PlacementPlanner#plannedMatch}'s): a half of a double chest may stand single only while its partner spot
	 * has no chest of its kind; two singles side by side where a double belongs are wrong (one gets redone).
	 */
	static boolean ok(Level level, BlockPos pos, BlockState actual, BlockState want) {
		if (!isChest(want) || !isChest(actual) || actual.getBlock() != want.getBlock())
			return true;
		ChestType wt = want.getValue(ChestBlock.TYPE), at = actual.getValue(ChestBlock.TYPE);
		if (wt == at)
			return true;
		if (wt == ChestType.SINGLE || at != ChestType.SINGLE)
			return false; // joined where it should stand alone, or joined the wrong way round
		return level.getBlockState(partnerPos(pos, want)).getBlock() != want.getBlock();
	}

	/**
	 * The block a block placed by clicking a face needs first: a hopper points into the block it was clicked against,
	 * so the one at its facing (below for a hopper facing down). Null for anything else.
	 */
	static @Nullable BlockPos dependsOn(BlockPos pos, BlockState want) {
		if (want.getBlock() instanceof HopperBlock && want.hasProperty(HopperBlock.FACING)) {
			Direction f = want.getValue(HopperBlock.FACING);
			return pos.relative(f);
		}
		return null;
	}

	/**
	 * True if {@code want} at {@code pos} has to wait: the block it must be clicked against isn't there (nothing to click)
	 * and the schematic puts something there, still to come. A wrong block there (dirt where a chest goes) still counts as
	 * something to click: the hopper goes in against it now, before that spot is cleared.
	 */
	/** The block {@code want} at {@code pos} waits for: the hopper under it, or the block it points into. */
	static @Nullable BlockPos waitFor(Level level, BlockPos pos, BlockState want) {
		fi.dy.masa.litematica.world.WorldSchematic sw0 = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		BlockPos below = pos.below();
		if (sw0 != null && !(want.getBlock() instanceof HopperBlock) && sw0.getBlockState(below).getBlock() instanceof HopperBlock
				&& !(level.getBlockState(below).getBlock() instanceof HopperBlock))
			return below;
		return dependsOn(pos, want);
	}

	static boolean waiting(Level level, BlockPos pos, BlockState want) {
		// (log watch, 19:53: "no legit way for Hopper at -81 -61 30 ... 0 standing spots that see one"; the hopper
		// row sits a block down in the ground, and the furnace on top of that hopper went in first, so the chest face it has
		// to be clicked onto could no longer be seen from anywhere): a block right on top of a hopper still to come waits
		// for the hopper (the way down to it stays open).
		fi.dy.masa.litematica.world.WorldSchematic sw0 = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		BlockPos below = pos.below();
		if (sw0 != null && !(want.getBlock() instanceof HopperBlock) && sw0.getBlockState(below).getBlock() instanceof HopperBlock
				&& !(level.getBlockState(below).getBlock() instanceof HopperBlock))
			return true;
		BlockPos dep = dependsOn(pos, want);
		if (dep == null)
			return false;
		if (!level.getBlockState(dep).canBeReplaced())
			return false;
		fi.dy.masa.litematica.world.WorldSchematic sw = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		return sw != null && !sw.getBlockState(dep).isAir();
	}
}
