package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/**
 * "After placing this block from there, can I still get out without breaking part of the build?"
 *
 * <h2>What</h2>
 * {@link #escapes} flood-fills the space the player's body (2 blocks tall) can move through, starting at
 * the planned standing block, with the block about to be placed counted as solid. The body can go in
 * all six directions: walking, dropping, and going up (a jump, or a dirt pillar, which the bot can
 * always do). Counted as open:
 * <ul>
 *   <li>anything without a hitbox (air, torches, flowers, an unbuilt doorway);</li>
 *   <li>doors, fence gates and trapdoors (Baritone and the placer open them);</li>
 *   <li>anything that isn't part of the build: terrain and climbing dirt may be dug freely.</li>
 * </ul>
 * Closed = a solid block where the schematic wants a block (the build itself), and the new block.
 * The spot "escapes" when the fill reaches a column that's open all the way up ({@link #SKY} blocks:
 * pillar out), wanders {@link #FAR} blocks away, or covers more than {@link #MAX_CELLS} cells (a space
 * that big isn't a trap).
 *
 * <h2>Why</h2>
 * Feature request: "a planning system so that when it goes to a place to place a block, the
 * only way out won't be to break a block". The planner picked the closest working standing spot, which
 * for a roof or the last wall block is often inside: the block went in and the bot was sealed in a box
 * of its own build, so Baritone broke a block to leave. {@link BlockPlacer#makePlans} now prefers plans
 * whose spot still escapes; if none do, the block waits until after other blocks (the way out might be
 * placed from outside later) and is only placed from inside as a last resort.
 *
 * <h2>Limits</h2>
 * Only Minestructor's own placer is planned this way. Blocks Baritone's builder places, it places from
 * wherever it likes; there it only has the high cost of breaking build blocks.
 */
final class EscapeCheck {
	/** Height of the open column above a cell that counts as "can pillar out". */
	static final int SKY = 24;
	/** Horizontal distance (blocks) from the start that counts as "got away". */
	static final int FAR = 20;
	/** Cells explored before giving up and calling it open (no trap is this big). */
	static final int MAX_CELLS = 1500;

	private EscapeCheck() {
	}

	/**
	 * True if a player standing at {@code stand} can still get out after {@code placed} gets a block
	 * ({@code placedSolid}: the new block has a hitbox) without breaking a block of the build.
	 */
	static boolean escapes(Level level, BlockPos stand, @Nullable BlockPos placed, boolean placedSolid) {
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		if (schematic == null)
			return true;
		BlockPos block = placedSolid ? placed : null;
		ArrayDeque<BlockPos> todo = new ArrayDeque<>();
		Set<BlockPos> seen = new HashSet<>();
		todo.add(stand);
		seen.add(stand);
		while (!todo.isEmpty()) {
			BlockPos p = todo.poll();
			if (Math.abs(p.getX() - stand.getX()) + Math.abs(p.getZ() - stand.getZ()) >= FAR || seen.size() > MAX_CELLS)
				return true;
			if (openAbove(level, schematic, p, block))
				return true;
			for (Direction d : Direction.values()) {
				BlockPos n = p.relative(d);
				if (!seen.contains(n) && fits(level, schematic, n, block)) {
					seen.add(n);
					todo.add(n);
				}
			}
		}
		return false;
	}

	/** True if the body fits with its feet at {@code p} (feet and head open). */
	private static boolean fits(Level level, WorldSchematic schematic, BlockPos p, @Nullable BlockPos block) {
		return open(level, schematic, p, block) && open(level, schematic, p.above(), block);
	}

	/** True if the column above the head is open for {@link #SKY} blocks (the bot can pillar out). */
	private static boolean openAbove(Level level, WorldSchematic schematic, BlockPos feet, @Nullable BlockPos block) {
		BlockPos.MutableBlockPos q = feet.above(2).mutable();
		for (int i = 0; i < SKY; i++, q.move(Direction.UP))
			if (!open(level, schematic, q, block))
				return false;
		return true;
	}

	/** True if the bot may pass through {@code p} without breaking a block of the build. */
	private static boolean open(Level level, WorldSchematic schematic, BlockPos p, @Nullable BlockPos block) {
		if (p.equals(block))
			return false;
		BlockState s = level.getBlockState(p);
		if (s.getCollisionShape(level, p).isEmpty() || Doors.toggleable(s))
			return true;
		return schematic.getBlockState(p).isAir(); // not part of the build: free to dig
	}
}
