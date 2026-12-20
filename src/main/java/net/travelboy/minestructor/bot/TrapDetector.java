package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Spots blocks that are about to become impossible to place: the finished build leaves them no
 * open side, and the sides that are still open now are about to be filled in. Those blocks have to
 * be placed now, before they get walled in.
 *
 * <h2>Why</h2>
 * Baritone builds in its own order and sometimes walls in a position it hasn't filled yet (an
 * interior block of a solid wall, a block under a slab). Once all six neighbours are solid, the
 * block can never be placed legitimately. While Baritone builds, {@link BuildController} calls
 * {@link #overdue} periodically; a block that has been one step from trapped for
 * {@link #GRACE_TICKS} without Baritone placing it is handed to {@link BlockPlacer} immediately.
 * {@link BlockPlacer} also uses {@link #aboutToBeTrapped} to order its own batches.
 *
 * <h2>Definitions</h2>
 * <ul>
 *   <li><i>solid now</i>: not air and not replaceable.</li>
 *   <li><i>future solid</i>: solid now, or the schematic wants a block with collision there.</li>
 *   <li><i>about to be trapped</i>: 0 sides open when finished AND at most 1 side open now.</li>
 * </ul>
 */
public final class TrapDetector {
	/** How long (ticks) a block can sit on the edge of being trapped before the bot steps in itself. */
	private static final int GRACE_TICKS = 200;

	/** Ticks each at-risk position has been at risk (accumulated between checks). */
	private static final Map<BlockPos, Integer> atRiskSince = new HashMap<>();
	/** Positions already handed to BlockPlacer this build (never handed over twice). */
	private static final Set<BlockPos> attempted = new HashSet<>();

	private TrapDetector() {
	}

	/** Forgets all tracking; called when a build starts or stops. */
	public static void reset() {
		atRiskSince.clear();
		attempted.clear();
	}

	/** True if the position holds a non-replaceable block right now. */
	private static boolean solidNow(Level level, BlockPos q) {
		BlockState s = level.getBlockState(q);
		return !s.isAir() && !s.canBeReplaced();
	}

	/** Solid now, or will be solid once the schematic is finished. */
	public static boolean futureSolid(Level level, @Nullable WorldSchematic schematic, BlockPos q) {
		if (solidNow(level, q))
			return true;
		if (schematic == null)
			return false;
		BlockState want = schematic.getBlockState(q);
		return !want.isAir() && !want.getCollisionShape(schematic, q).isEmpty();
	}

	/** Sides of {@code p} that are open right now. */
	/** Number of sides of {@code p} that are open right now. */
	public static int openNow(Level level, BlockPos p) {
		int n = 0;
		for (Direction d : Direction.values())
			if (!solidNow(level, p.relative(d)))
				n++;
		return n;
	}

	/** Sides of {@code p} that will still be open when the build is finished. */
	/** Number of sides of {@code p} that will still be open when the build is finished. */
	public static int openWhenFinished(Level level, @Nullable WorldSchematic schematic, BlockPos p) {
		int n = 0;
		for (Direction d : Direction.values())
			if (!futureSolid(level, schematic, p.relative(d)))
				n++;
		return n;
	}

	/** True if this block will end up enclosed and has at most one open side left. */
	public static boolean aboutToBeTrapped(Level level, @Nullable WorldSchematic schematic, BlockPos p) {
		return openWhenFinished(level, schematic, p) == 0 && openNow(level, p) <= 1;
	}

	/**
	 * Called while Baritone builds: returns blocks that have been about to be trapped for a while
	 * without Baritone placing them, so the bot should place them itself right away.
	 */
	public static List<MaterialReport.Pending> overdue(Level level, MaterialReport report, int ticksSinceLastCheck) {
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		Set<BlockPos> stillAtRisk = new HashSet<>();
		List<MaterialReport.Pending> out = new ArrayList<>();
		for (MaterialReport.Pending b : report.pendingRegular()) {
			BlockPos p = b.pos();
			if (attempted.contains(p) || !aboutToBeTrapped(level, schematic, p))
				continue;
			stillAtRisk.add(p);
			int since = atRiskSince.merge(p, ticksSinceLastCheck, Integer::sum);
			if (since >= GRACE_TICKS)
				out.add(b);
		}
		atRiskSince.keySet().retainAll(stillAtRisk);
		return out;
	}

	/** Records blocks handed to BlockPlacer so {@link #overdue} won't return them again. */
	public static void markAttempted(Collection<MaterialReport.Pending> blocks) {
		for (MaterialReport.Pending b : blocks) {
			attempted.add(b.pos());
			atRiskSince.remove(b.pos());
		}
	}
}
