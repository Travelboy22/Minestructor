package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.process.IBuilderProcess;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The construction brain: runs a whole schematic build from start to finish.
 *
 * <h2>Responsibilities</h2>
 * <ul>
 *   <li>Analyses the chosen Litematica placement ({@link PlacementReader#analyze}) into a
 *       {@link MaterialReport}, and re-analyses it after every step and periodically while
 *       Baritone builds ({@link #recount()}).</li>
 *   <li>Fetches missing materials (and food) from storage chests ({@link RestockTrip}, sources from
 *       {@link ConstructionStorage}).</li>
 *   <li>Builds planned dirt access stairs ({@link AccessPlanner}) so tall builds don't need
 *       pillars everywhere.</li>
 * <li>Builds the regular blocks it carries the items for to its own plan first ({@link BuildRunner},
 *       {@link BuildSolver}: order, spots, pillars, the way down, placed carefully), when "Plan the build" is on.</li>
 *   <li>Lets Baritone's builder place regular blocks ({@code buildOpenLitematic}), configured by
 *       {@link BaritoneProfile} to skip the "special" blocks.</li>
 *   <li>Places the special blocks itself ({@link BlockPlacer}) and takes over whenever Baritone
 *       gets stuck, plus rescues blocks that are about to be walled in ({@link TrapDetector}).</li>
 *   <li>Eats when hungry ({@link FoodManager}), pauses on non-mob damage, yields to
 *       {@link Guardian} during fights (DEFENDING), and removes its dirt scaffolding at the end
 *       ({@link Scaffold}).</li>
 *   <li>Works in survival or creative (materials pulled from the creative menu by
 *       {@link CreativeSupply}).</li>
 * </ul>
 *
 * <h2>Control flow</h2>
 * {@link #tick()} runs every client tick (after Guardian, before SurvivalController). Each state
 * ticks its worker; when the worker finishes, the controller recounts and calls
 * {@link #decideNext(boolean)}, the single decision point. decideNext checks, in order:
 * complete -> only given-up blocks left -> material preflight (stop early if the inventory plus
 * all chests can't finish the build, when {@link BotConfig#stopIfShort}) -> no-progress guard
 * (4 rounds without a newly placed block = stuck) -> restock trip -> access stairs -> regular
 * blocks (Baritone, or BlockPlacer if Baritone is stuck) -> special blocks -> unloaded chunks.
 *
 * <h2>States</h2>
 * IDLE, BUILDING (Baritone), PLACING (BlockPlacer), ACCESS (stairs), RESTOCKING, EATING,
 * CLEANING (scaffold removal), DEFENDING (Guardian in charge), PAUSED, WAITING_MATERIALS, DONE.
 * "Active work" states are the ones where the bot moves; only those react to hunger/damage.
 *
 * <h2>Interaction with other controllers</h2>
 * Only one of BuildController / SurvivalController / project mode may run at a time (each refuses
 * to start while another runs). Guardian calls {@link #suspendForThreat()} /
 * {@link #resumeAfterThreat()}. {@link WorldStore} calls {@link #resetForWorld()} on world changes.
 * <p>
 * {@link ProjectController} (survival project mode) runs its builds through this class as "project
 * rounds" ({@link #startForProject()}, {@link #stopQuietly()}, see {@link #projectRound}): the same
 * machinery, with survival forced, the base chests as storage, no preflight stop, no stop on damage,
 * and quieter chat. When a round pauses itself, the project ends it and plans again. The menu's
 * Start refuses while a project runs; its Pause/Stop act on the project.
 *
 * <h2>Porting notes</h2>
 * Baritone API: {@code IBuilderProcess#buildOpenLitematic(int)}, {@code isActive/isPaused/pause},
 * {@code getMinLayer()}, {@code IPathingBehavior#cancelEverything()}. Litematica:
 * {@code DataManager.getSchematicPlacementManager()}. Chat output uses
 * {@code ChatComponent#addClientSystemMessage} (client-only, never sent to the server).
 */
public final class BuildController {
	/** Build states with their sidebar labels; see the class comment. */
	public enum State {
		IDLE("Idle"), BUILDING("Building"), PLACING("Placing tricky blocks"), FINISHING("Finishing paths and farmland"), ACCESS("Building access stairs"), RESTOCKING("Fetching materials"),
		EATING("Eating"), CLEANING("Removing scaffolding"), DEFENDING("Defending"), PAUSED("Paused"), WAITING_MATERIALS("Out of materials"), DONE("Done");

		public final String label;

		State(String label) {
			this.label = label;
		}
	}

	/** Current build state. */
	private static State state = State.IDLE;
	/** chosen: picked in the menu; placement: the one actually being built (set by start()). */
	private static @Nullable SchematicPlacement chosen; // picked in the menu
	private static @Nullable SchematicPlacement placement; // being built

	/**
	 * The next section to build to plan, from the build itself (not the inventory): of the regular blocks it
	 * can plan ({@link BuildRunner#plannable}, not given up or parked), the lowest two unfinished layers, then the 8x8
	 * patch with a block in the lowest layer, the current patch first, else the nearest.
	 */
	/**
	 * When nothing it carries can go in yet (every such block would hang in the air), what the blocks that CAN go
	 * in now need, lowest first (at most 64 blocks' worth): the round waits for (and shops for) these instead.
	 */
	private static Map<Item, Integer> placeableNeed = Map.of();
	private static String lastFloatingNote = "";

	/**
	 * (simulated, 100 random settlements with the game's way of picking sections: 48 built completely, against 73
	 * when the planner was simply given the lowest layers): the chains only went through blocks sharing a face, so a
	 * stepped roof (each step touching the one under it only along an edge) never chained, and went to the placer's slow
	 * ways. The planner can do those (a temporary dirt support where one touches only along an edge, rule 8), so the
	 * chains go through the twelve edge neighbours too: 62 of the 100.
	 */
	private static final int[][] CHAIN;
	static {
		List<int[]> l = new ArrayList<>();
		for (int dx = -1; dx <= 1; dx++)
			for (int dy = -1; dy <= 1; dy++)
				for (int dz = -1; dz <= 1; dz++) {
					int n = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
					if (n == 1 || n == 2)
						l.add(new int[] { dx, dy, dz });
				}
		CHAIN = l.toArray(new int[0][]);
	}

	/** Something solid next to {@code p} to place a block against (the world as it is now). */
	private static boolean solidNeighbour(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos p) {
		return solidNeighbour(level, p, (byte) 0);
	}

	/**
	 * (log watch: the roof frame's standing logs with only a beam beside them, the block under them still to build,
	 * were handed out section after section: the planner placed nothing ("nothing to place it against"), the placer said
	 * "No legit way", 25 times in 10 minutes): something solid on a side the block's click rule ({@link
	 * BuildRunner#lookRule}, {@link BuildSolver#look}) can use: a standing log only counts the block under or over it, a
	 * sideways log one along its axis, a bottom half not the block above, a top half not the block below. Such a block
	 * waits for the block it really goes against (or a temporary support from the planner).
	 */
	/** On a side its rule can use, something is there now or the schematic will put something there. */
	private static boolean ruleSupportComing(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos p, byte rule) {
		fi.dy.masa.litematica.world.WorldSchematic sw = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
			if (!ruleSide(rule, d.getStepX(), d.getStepY(), d.getStepZ()))
				continue;
			net.minecraft.core.BlockPos n = p.relative(d);
			if (level.isLoaded(n) && !level.getBlockState(n).getCollisionShape(level, n).isEmpty())
				return true;
			if (sw != null && !sw.getBlockState(n).getCollisionShape(sw, n).isEmpty())
				return true;
		}
		return false;
	}

	private static boolean ruleSide(byte rule, int dx, int dy, int dz) {
		int axis = (rule & BuildSolver.LOOK_AXIS) >> 5;
		if (axis != 0 && (axis == 1 ? dx : axis == 2 ? dy : dz) == 0)
			return false;
		if ((rule & BuildSolver.LOOK_BOTTOM) != 0 && dy == 1)
			return false;
		if ((rule & BuildSolver.LOOK_TRAP) != 0 && dy == 0 && BuildSolver.dirOf(-dx, -dz) != (rule & BuildSolver.LOOK_FACING))
			return false; // A trapdoor faces away from the side it's clicked onto
		return (rule & BuildSolver.LOOK_TOP) == 0 || dy != -1;
	}

	/** Something solid along one of the 12 edges of {@code p} (a temporary dirt block between can join them). */
	private static boolean solidEdge(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos p,
			Map<net.minecraft.core.BlockPos, MaterialReport.Pending> cand) {
		MaterialReport.Pending me = cand.get(p);
		byte rule = me == null ? 0 : BuildRunner.lookRule(me.state());
		fi.dy.masa.litematica.world.WorldSchematic sw = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		for (int[] d : CHAIN) {
			if (Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]) != 2)
				continue;
			net.minecraft.core.BlockPos n = p.offset(d[0], d[1], d[2]);
			if (!level.isLoaded(n) || level.getBlockState(n).getCollisionShape(level, n).isEmpty() || CarefulMover.isLadder(level, n))
				continue;
			// (log watch: one-block roof sections, "nothing to place it against", round after round): the edge only
			// helps if one of the two cells between (the ones sharing that edge) can take the temporary dirt (empty, and
			// nothing of the build goes there) or is in the section itself; a block whose bridges are both blocks of other
			// materials waits for those.
			for (int axis = 0; axis < 3; axis++) {
				if (d[axis] == 0)
					continue;
				int bx = axis == 0 ? d[0] : 0, by = axis == 1 ? d[1] : 0, bz = axis == 2 ? d[2] : 0;
				if (rule != 0 && !ruleSide(rule, bx, by, bz))
					continue; // A prop there is no use to it (a standing log beside a free cell, say)
				net.minecraft.core.BlockPos b = p.offset(bx, by, bz);
				if (cand.containsKey(b))
					return true;
				boolean free = level.getBlockState(b).canBeReplaced() && (sw == null || sw.getBlockState(b).isAir());
				if (free)
					return true;
			}
		}
		return false;
	}

	private static boolean solidNeighbour(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos p, byte rule) {
		if (rule != 0 && !ruleSupportComing(level, p, rule))
			rule = 0; // nothing it could go against will ever be there: the planner props it up with dirt (any side will do to start)
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
			if (rule != 0 && !ruleSide(rule, d.getStepX(), d.getStepY(), d.getStepZ()))
				continue;
			net.minecraft.core.BlockPos n = p.relative(d);
			if (level.isLoaded(n) && !level.getBlockState(n).getCollisionShape(level, n).isEmpty() && !CarefulMover.isLadder(level, n))
				return true;
		}
		return false;
	}

	/**
	 * The next section for the build planner, chosen so every block in it can actually go in.
	 * <p>
	 * (test feedback: "it keeps saying there's no block to place it against, while there's plenty of blocks it can
	 * place; why isn't it planning the blocks it can place first, placing them so the next block has something to place
	 * against"; replayed from the saved plans: 0 of 5 planned, "nothing to place it against" for all 5): the section was
	 * the lowest two layers of an 8x8 patch, and one it carries materials for. With oak planks in hand, that was
	 * five planks hanging in the air: their neighbours were other blocks of the house it had no materials for, so the
	 * planner had nothing to place them against, and the placer propped them up with dirt instead. Now it works outward
	 * from what's already there, like a player:
	 * <ol>
	 *   <li>the blocks it can place (a full block or bottom slab, carries the item) that touch something solid now;</li>
	 *   <li>then, one ring at a time, the ones touching those (they'll have something once those are in), and so on;</li>
	 *   <li>of those, the lowest two layers of one 8x8 section (the current one, else the nearest), plus the chain each of
	 *       them hangs from, in order (the planner places from what's solid outwards).</li>
	 * </ol>
	 * Blocks reachable by no chain (floating, their supports needing other materials) aren't chosen. If that's all it
	 * carries, the round gets the materials for the blocks that can go in now ({@link #placeableNeed}) instead.
	 */
	/** The last "section well above the lowest open layer" note (logged once per situation). */
	private static String lastHighNote = "";
	/** The last "no chest has it" note (logged once per situation). */
	private static String lastNoChestNote = "";
	/** The shortage a round was last stopped for, and when. */
	private static String lowStopKey = "";
	private static long lowStopAt = 0;

	/** The last round stopped only so the project gets the bottom layer's materials going. */
	static boolean waitingForLowLayer() {
		return !lowStopKey.isEmpty() && System.currentTimeMillis() - lowStopAt < 10 * 60_000L && waitingFor.keySet().toString().equals(lowStopKey);
	}

	/**
	 * When the section is more than {@code gap} layers above the lowest open layer, the items that layer (and the
	 * one above) needs and none of which is carried; empty otherwise. Logs the situation once.
	 */
	private static Map<Item, Integer> lowLayerShort(MaterialReport r, List<MaterialReport.Pending> section, Map<Item, Integer> carried, int gap) {
		int lowOpen = Integer.MAX_VALUE, secLow = Integer.MAX_VALUE;
		for (MaterialReport.Pending b : r.pendingRegular())
			if (!BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.isParked(b.pos()))
				lowOpen = Math.min(lowOpen, b.pos().getY());
		for (MaterialReport.Pending b : section)
			secLow = Math.min(secLow, b.pos().getY());
		if (secLow == Integer.MAX_VALUE || lowOpen == Integer.MAX_VALUE || secLow <= lowOpen + gap)
			return Map.of();
		Map<Item, Integer> lowNeed = new LinkedHashMap<>();
		for (MaterialReport.Pending b : r.pendingRegular())
			if (b.pos().getY() <= lowOpen + 1 && !BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.isParked(b.pos()))
				lowNeed.merge(b.item(), 1, Integer::sum);
		Map<Item, Integer> lowShort = new LinkedHashMap<>();
		LocalPlayer me = Minecraft.getInstance().player;
		lowNeed.forEach((k, v) -> {
			if (StripInPlace.carriedFor(me, k, carried) == 0) // none at all (a partly short layer still gets built, no ping-pong); Plain logs count for stripped
				lowShort.put(k, v);
		});
		String note = secLow + " " + lowOpen + " " + lowShort;
		if (!note.equals(lastHighNote))
			Journal.log("build", "section at y {} while y {} is still open; that layer needs {} (short: {})", secLow, lowOpen, lowNeed, lowShort);
		lastHighNote = note;
		return lowShort;
	}

	private static List<MaterialReport.Pending> planSection(LocalPlayer player, MaterialReport r) {
		placeableNeed = Map.of();
		net.minecraft.world.level.Level level = player.level();
		List<MaterialReport.Pending> open = new ArrayList<>();
		for (MaterialReport.Pending b : r.pendingRegular())
			if (!BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.isParked(b.pos()) && BuildRunner.plannable(level, b))
				open.add(b);
		// (test feedback: "it's skipping placing the stairs, what's going on"): stairs, slabs and the other turned
		// blocks were never part of a section; they waited for the "in their layer" pass, which only comes once every plain
		// block below them is in, and a couple of blocks it can't place anywhere kept that from ever happening while it
		// built on up the roof. Now the ones that are full blocks or bottom-half shaped (stairs, slabs, sideways logs) are
		// in the section like the rest, in the same outward order; the placer gets them the right way round as it always
		// has. Two-part blocks (doors, beds) still wait for the end.
		for (MaterialReport.Pending b : r.pendingSpecials())
			if (!BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.isParked(b.pos()) && !MultiBlocks.isMultiPart(b.state()) && BuildRunner.plannable(level, b))
				open.add(b);
		// (log watch, fresh world: two lanterns planned, "it can't stay there (nothing it can hang on / stand on
		// yet)", then "the block didn't go in", 4 times each in 2 minutes): blocks that need something to hang on or stand on
		// (lanterns, torches, carpets, ...) wait until it's there; until then they'd only fail.
		open.removeIf(b -> !b.state().canSurvive(level, b.pos()));
		open.removeIf(b -> recentlyLeftOut(b.pos()));
		open.removeIf(b -> ChestPairs.waiting(level, b.pos(), b.state())); // A hopper waits for the block it points into
		if (open.isEmpty())
			return List.of();
		Map<Item, Integer> carried = CreativeSupply.active() ? Map.of() : PlacementReader.inventoryCounts(player);
		Map<net.minecraft.core.BlockPos, MaterialReport.Pending> cand = new HashMap<>();
		for (MaterialReport.Pending b : open)
			if (CreativeSupply.active() || StripInPlace.carriedFor(player, b.item(), carried) > 0) // Plain logs for stripped ones
				cand.put(b.pos(), b);
		// Rings outward from what's solid now, through blocks it can place.
		Map<net.minecraft.core.BlockPos, Integer> depth = new HashMap<>();
		Map<net.minecraft.core.BlockPos, net.minecraft.core.BlockPos> parent = new HashMap<>();
		java.util.ArrayDeque<net.minecraft.core.BlockPos> q = new java.util.ArrayDeque<>();
		// (review): blocks whose rule is dropped (treated as 0): see the second round below.
		java.util.Set<net.minecraft.core.BlockPos> freed = new java.util.HashSet<>();
		for (int round = 0; round < 2; round++) {
			depth.clear(); // round 2: the whole chain again, with the freed blocks' rules dropped
			parent.clear();
			for (Map.Entry<net.minecraft.core.BlockPos, MaterialReport.Pending> e : cand.entrySet())
				if (solidNeighbour(level, e.getKey(), freed.contains(e.getKey()) ? 0 : BuildRunner.lookRule(e.getValue().state()))) {
					depth.put(e.getKey(), 0);
					q.add(e.getKey());
				}
			while (!q.isEmpty()) {
				net.minecraft.core.BlockPos p = q.poll();
				for (int[] d : CHAIN) {
					net.minecraft.core.BlockPos n = p.offset(d[0], d[1], d[2]);
					MaterialReport.Pending nb = cand.get(n);
					// N is placed against p: only on a side its click rule can use (none along an edge for a turned block)
					byte rule = nb == null || freed.contains(n) ? 0 : BuildRunner.lookRule(nb.state());
					if (rule != 0 && !ruleSupportComing(level, n, rule))
						rule = 0; // never anything it could go against: the planner props it up
					if (nb != null && rule != 0 && (Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]) != 1 || !ruleSide(rule, -d[0], -d[1], -d[2])))
						continue;
					if (cand.containsKey(n) && !depth.containsKey(n)) {
						depth.put(n, depth.get(p) + 1);
						parent.put(n, p);
						q.add(n);
					}
				}
			}
			if (round == 1)
				break;
			// (review: two standing logs stacked, beams only beside them, nothing under the lower one): each one's
			// "support coming" is the other, so neither was ever reached and both went to the slow placer. A block whose
			// usable sides only have other unreached blocks of this kind coming drops its rule: the planner props it up
			// with dirt (as it does when nothing will ever be there) and the rest of the stack goes on it.
			for (Map.Entry<net.minecraft.core.BlockPos, MaterialReport.Pending> e : cand.entrySet()) {
				net.minecraft.core.BlockPos p = e.getKey();
				byte rule = BuildRunner.lookRule(e.getValue().state());
				if (depth.containsKey(p) || rule == 0)
					continue;
				boolean onlyUnreached = true;
				boolean propRoom = false;
				fi.dy.masa.litematica.world.WorldSchematic sw = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
				for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
					if (!ruleSide(rule, d.getStepX(), d.getStepY(), d.getStepZ()))
						continue;
					net.minecraft.core.BlockPos n = p.relative(d);
					boolean worldSolid = level.isLoaded(n) && !level.getBlockState(n).getCollisionShape(level, n).isEmpty();
					boolean coming = sw != null && !sw.getBlockState(n).getCollisionShape(sw, n).isEmpty();
					if (worldSolid || (coming && (!cand.containsKey(n) || depth.containsKey(n)))) {
						onlyUnreached = false;
						break;
					}
					if (level.isLoaded(n) && level.getBlockState(n).canBeReplaced() && (sw == null || sw.getBlockState(n).isAir()))
						propRoom = true;
				}
				// (log watch, 03:29-03:34: standing roof-frame logs 15-20 blocks up, "planner couldn't plan its section",
				// "No legit way to place Stripped Oak Log", four sections in a row, ~4 minutes; replayed: 0 of 6, "nothing to place
				// it against" for all): a standing log between two other standing logs of the same column (both still to place,
				// the column's foot waiting for planks it didn't carry) had its rule dropped, so it counted as placeable against
				// the beam beside it. But the planner only props a block up with dirt where nothing of the build goes, and both its
				// usable sides are build blocks: nothing could ever hold it. A rule is only dropped if one usable side has room
				// for the prop (empty now, nothing of the build there): the case of nothing under the lower log).
				if (onlyUnreached && propRoom)
					freed.add(p);
			}
			if (freed.isEmpty())
				break;
		}
		if (depth.isEmpty() && !cand.isEmpty()) {
			// (simulated: random houses with stepped roofs left 72 and 105 blocks to the slow placer): nothing it
			// carries touches anything solid by a face (a stepped roof: each row only meets the one below along an edge, and
			// a block can't be placed against an edge). The planner props such blocks up with temporary dirt itself
			// (BuildSolver.addSupports), so the lowest ones touching something solid along an edge are handed to it and the
			// rest chain on from them. Simulated: 72 -> 2 and 105 -> 2 left over.
			int lowY = Integer.MAX_VALUE;
			List<net.minecraft.core.BlockPos> edge = new ArrayList<>();
			for (net.minecraft.core.BlockPos p : cand.keySet())
				if (solidEdge(level, p, cand)) {
					if (p.getY() < lowY) {
						lowY = p.getY();
						edge.clear();
					}
					if (p.getY() == lowY)
						edge.add(p);
				}
			for (net.minecraft.core.BlockPos p : edge) {
				depth.put(p, 0);
				q.add(p);
			}
			while (!q.isEmpty()) {
				net.minecraft.core.BlockPos p = q.poll();
				for (int[] d : CHAIN) {
					net.minecraft.core.BlockPos n = p.offset(d[0], d[1], d[2]);
					MaterialReport.Pending nb = cand.get(n);
					byte rule = nb == null || freed.contains(n) ? 0 : BuildRunner.lookRule(nb.state());
					if (rule != 0 && !ruleSupportComing(level, n, rule))
						rule = 0;
					if (nb != null && rule != 0 && (Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]) != 1 || !ruleSide(rule, -d[0], -d[1], -d[2])))
						continue;
					if (cand.containsKey(n) && !depth.containsKey(n)) {
						depth.put(n, depth.get(p) + 1);
						parent.put(n, p);
						q.add(n);
					}
				}
			}
		}
		if (depth.isEmpty()) {
			// Nothing it carries can go in yet: what the blocks that can go in now need, lowest first.
			List<MaterialReport.Pending> now = new ArrayList<>();
			for (MaterialReport.Pending b : open)
				if (solidNeighbour(level, b.pos(), BuildRunner.lookRule(b.state())))
					now.add(b);
			now.sort(java.util.Comparator.comparingInt(b -> b.pos().getY()));
			Map<Item, Integer> need = new LinkedHashMap<>();
			for (int i = 0; i < now.size() && i < 64; i++)
				need.merge(now.get(i).item(), 1, Integer::sum);
			placeableNeed = need;
			String note = cand.size() + " " + need;
			if (!cand.isEmpty() && !note.equals(lastFloatingNote)) // once per situation, not every decision
				Journal.log("build", "none of the {} blocks it has materials for can go in yet (nothing to place them against); needs {} first", cand.size(), need);
			lastFloatingNote = note;
			return List.of();
		}
		List<MaterialReport.Pending> eligible = new ArrayList<>();
		for (net.minecraft.core.BlockPos p : depth.keySet())
			eligible.add(cand.get(p));
		List<MaterialReport.Pending> low = lowestLayer(eligible);
		Map<Long, List<MaterialReport.Pending>> bySection = new LinkedHashMap<>();
		for (MaterialReport.Pending b : low)
			bySection.computeIfAbsent(BlockPlacer.sectionOf(b.pos()), k -> new ArrayList<>()).add(b);
		int minY = Integer.MAX_VALUE;
		for (MaterialReport.Pending b : low)
			minY = Math.min(minY, b.pos().getY());
		net.minecraft.core.BlockPos feet = player.blockPosition();
		long best = Long.MIN_VALUE;
		double bestScore = Double.MAX_VALUE;
		for (Map.Entry<Long, List<MaterialReport.Pending>> e : bySection.entrySet()) {
			if (stalledSections.contains(e.getKey()))
				continue; // Planned nothing there; others first
			boolean lowest = false;
			double d = Double.MAX_VALUE;
			for (MaterialReport.Pending b : e.getValue()) {
				lowest |= b.pos().getY() == minY;
				d = Math.min(d, b.pos().distSqr(feet));
			}
			double score = (lowest ? 0 : 1e12) + (e.getKey() == currentSection ? -1 : d);
			if (score < bestScore) {
				bestScore = score;
				best = e.getKey();
			}
		}
		if (best == Long.MIN_VALUE)
			return List.of(); // Every low section planned nothing: the placer's ways this round
		currentSection = best;
		// The chosen blocks with the chain each hangs from, solid end first.
		java.util.LinkedHashSet<net.minecraft.core.BlockPos> withChain = new java.util.LinkedHashSet<>();
		for (MaterialReport.Pending b : bySection.get(best))
			for (net.minecraft.core.BlockPos p = b.pos(); p != null && withChain.add(p);)
				p = parent.get(p);
		List<MaterialReport.Pending> out = new ArrayList<>();
		for (net.minecraft.core.BlockPos p : withChain)
			out.add(cand.get(p));
		out.sort(java.util.Comparator.comparingInt(b -> depth.get(b.pos())));
		return out;
	}

	/** A build to plan is running (in the PLACING state), and the last one placed nothing. */
	private static boolean ownBuild = false, ownBuildStalled = false;
	/** The section last handed to the build planner, and (if it placed nothing) the section to finish by hand next. */
	private static List<MaterialReport.Pending> lastOwnSection = List.of(), stalledSection = List.of();
	/**
	 * (review finding): sections the planner placed nothing in, skipped by {@link #planSection} until the build moves
	 * on, so after the placer's go at one the planner really gets the next section (it used to pick the same one again).
	 */
	private static final java.util.Set<Long> stalledSections = new java.util.HashSet<>();
	/**
	 * Stairs, slabs and logs the build planner left out or couldn't place this round: the "in their layer" pass
	 * (the placer's own ways) gets them after all, so they can't hold the layers above up.
	 */
	private static final java.util.Set<net.minecraft.core.BlockPos> stalledSpecials = new java.util.HashSet<>();

	/** The build planner left this block out (or a step for it failed). */
	static void noteLeftOut(net.minecraft.core.BlockPos p) {
		stalledSpecials.add(p.immutable());
	}

	/** The build planner found no spot to place this block from. */
	static void noteNoSpot(net.minecraft.core.BlockPos p) {
		leftOutAt.put(p.immutable(), System.currentTimeMillis());
	}

	/**
	 * Blocks the build planner found no spot to place from, and when (log watch, 10:25-10:29: 15 plans in a
	 * row of the same one block, -20 -56 59, a hole in a wall with climbing dirt in its only open side: "no spot to place it
	 * from"; each time "can't plan anything from up here: going back down", ~15 s, and the round ended; the placer did the
	 * rest in between, which counted as progress, so the skip was cleared and it was picked again). Kept out of the
	 * sections for 5 minutes; the placer's own ways still get them (stalledSpecials).
	 */
	private static final Map<net.minecraft.core.BlockPos, Long> leftOutAt = new HashMap<>();
	private static final long LEFT_OUT_MILLIS = 5 * 60_000L;

	private static boolean recentlyLeftOut(net.minecraft.core.BlockPos p) {
		Long t = leftOutAt.get(p);
		return t != null && System.currentTimeMillis() - t < LEFT_OUT_MILLIS;
	}
	private static long ownBuildSaidAt = 0;

	/** The build's box (cached per placement) and the last check of it. */
	private static fi.dy.masa.litematica.selection.@Nullable Box onBuildBox;
	private static @Nullable SchematicPlacement onBuildFor;
	private static int onBuildTicks = 0;

	/**
	 * Up on the build (inside its box, a block and a half or more above its lowest layer) Baritone doesn't
	 * sprint, while it builds or walks there (sprint momentum on stairs and roofs slid the bot off). Checked 4 times a
	 * second.
	 */
	private static void updateOnBuild(LocalPlayer player) {
		if (++onBuildTicks % 5 != 0)
			return;
		SchematicPlacement p = placement;
		if (p == null) {
			BaritoneProfile.onBuild(false);
			return;
		}
		if (onBuildFor != p) {
			onBuildFor = p;
			onBuildBox = PlacementReader.enclosingBox(p);
		}
		fi.dy.masa.litematica.selection.Box b = onBuildBox;
		if (b == null || b.getPos1() == null || b.getPos2() == null) {
			BaritoneProfile.onBuild(false);
			return;
		}
		double x = player.getX(), y = player.getY(), z = player.getZ();
		boolean inside = x >= Math.min(b.getPos1().getX(), b.getPos2().getX()) - 1 && x <= Math.max(b.getPos1().getX(), b.getPos2().getX()) + 2
				&& z >= Math.min(b.getPos1().getZ(), b.getPos2().getZ()) - 1 && z <= Math.max(b.getPos1().getZ(), b.getPos2().getZ()) + 2;
		BaritoneProfile.onBuild(inside && y >= Math.min(b.getPos1().getY(), b.getPos2().getY()) + 1.5);
	}

	/** The placement being built (or cleaned up), or null. */
	static @Nullable SchematicPlacement placement() {
		return placement;
	}
	/** Latest analysis of the placement being built (or of the last one printed). */
	private static @Nullable MaterialReport report;
	/** Why the build is PAUSED / WAITING_MATERIALS (shown in the sidebar). */
	private static @Nullable String pauseReason;
	/** Creative-supply mode (materials from the creative menu); mirrored in {@link BotConfig#creativeMode}. */
	private static boolean creative = false;

	/** Health on the previous tick, to detect damage (pause when hurt by something that isn't a mob). */
	private static float lastHealth = -1;
	/** Ticks since the last periodic re-analysis while Baritone builds. */
	private static int ticksSinceRecount = 0;
	/** placedCorrectly at the previous decision, and how many decisions in a row saw no progress. */
	private static int lastPlacedAtDecision = -1;
	private static int noProgressRounds = 0;
	/** Access stairs: whether planning was attempted this build, and whether any were actually built. */
	private static boolean accessTried = false;
	private static boolean accessBuilt = false;
	/** The last restock trip fetched nothing; don't repeat trips until materials get used or chests change. */
	private static boolean lastTripUseless = false;
	/**
	 * When the last chest trip ended and how many blocks were in by then (log watch, 10:16-10:18: 8 trips a second
	 * apart: back from a trip, the Baritone round paused at once ("Missing materials ... stone_bricks"), which used up the
	 * "build first after a trip" turn, and the next decision went to the chests again).
	 */
	private static long tripEndAt = 0;
	private static int tripEndPlaced = -1;
	/**
	 * What the build stopped for when it ran out of materials (the planned section's blocks, else the lowest
	 * unfinished layer). The project waits until it has more of these before it starts another round.
	 */
	private static Map<Item, Integer> waitingFor = Map.of();

	/** See {@link #waitingFor}; empty unless the last round ended out of materials. */
	static Map<Item, Integer> waitingFor() {
		return waitingFor;
	}
	/** In creative, Baritone got stuck once and we restocked the hotbar and retried; only do that once. */
	private static boolean creativeRetried = false;

	// stats for the sidebar
	/** Timing for the sidebar: start, total paused time, current pause start, blocks placed at start, finish time. */
	private static long startMillis = 0;
	private static long pausedMillis = 0;
	private static long pauseStarted = 0;
	private static int placedAtStart = 0;
	private static long doneAt = 0;

	private BuildController() {
	}

	// ------------------------------------------------------------------ info for the menu and sidebar

	/** Current state (for the menu and sidebar). */
	public static State state() {
		return state;
	}

	/** Latest material report, or null. */
	public static @Nullable MaterialReport report() {
		return report;
	}

	/** Why the build is paused, or null. */
	public static @Nullable String pauseReason() {
		return pauseReason;
	}

	/** Whether creative-supply mode is selected. */
	public static boolean creativeMode() {
		return creative;
	}

	/** Selects survival/creative mode and saves it to this world's settings. */
	public static void setCreativeMode(boolean on) {
		creative = on;
		BotConfig.creativeMode = on;
		BotConfig.save();
	}

	/**
	 * Joined, left or switched worlds: cancel anything running and drop every reference to the old
	 * world (placement, report, scaffold tracking, placer memory, trap and tool state). The placement
	 * objects belong to Litematica's per-world data, so holding on to them would be wrong.
	 */
	public static void resetForWorld() {
		if (state != State.IDLE) {
			FoodManager.cancel();
			BlockPlacer.cancel();
			BuildRunner.cancel();
			ownBuild = false;
			FinishJob.cancel();
			RestockTrip.cancel();
			Scaffold.cancelCleanup();
			BaritoneProfile.restore();
		}
		state = State.IDLE;
		placement = null;
		chosen = null;
		report = null;
		pauseReason = null;
		projectRound = false;
		creative = BotConfig.creativeMode;
		startMillis = 0;
		doneAt = 0;
		Scaffold.clearTracking(); // Protection too
		BlockPlacer.resetBuild();
		BuildRunner.resetForWorld(); // Its kept pillars belong to the old world
		stalledSections.clear();
		stalledSpecials.clear();
		inLayerTried.clear();
		TrapDetector.reset();
		ToolManager.reset();
	}

	/** Finishing paths/farmland got nowhere last time (see {@link FinishJob}); reset when the world changes. */
	private static boolean finishStuck = false;

	/** True if access stairs were built this build (makes far stand spots cheaper than pillaring). */
	public static boolean hasAccessStairs() {
		return accessBuilt;
	}

	/** True while a build is in progress, including paused / waiting for materials. */
	public static boolean isRunning() {
		return isActiveWork() || state == State.PAUSED || state == State.WAITING_MATERIALS;
	}

	/** True while the bot is actually moving and placing (scaffold blocks are tracked then). */
	public static boolean isActiveWork() {
		return state == State.BUILDING || state == State.PLACING || state == State.FINISHING || state == State.ACCESS || state == State.RESTOCKING || state == State.CLEANING
				|| state == State.EATING || state == State.DEFENDING;
	}

	/** What we were doing when Guardian took over (EATING is mapped to what eating interrupted). */
	private static State stateBeforeThreat = State.BUILDING;

	/**
	 * A hostile mob showed up (called by {@link Guardian}): stop placing / pathing / restocking and
	 * enter DEFENDING. Does nothing when not doing active work.
	 */
	public static void suspendForThreat() {
		if (!isActiveWork() || state == State.DEFENDING)
			return;
		stateBeforeThreat = state == State.EATING ? resumeAfterFood : state;
		FoodManager.cancel();
		stopWorkFor(State.DEFENDING);
	}

	/**
	 * The danger is over (called by {@link Guardian}): recount and decide afresh, since the fight may
	 * have moved the player or even broken blocks. Scaffold cleanup resumes directly.
	 */
	public static void resumeAfterThreat() {
		if (state != State.DEFENDING)
			return;
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null)
			lastHealth = player.getHealth();
		if (stateBeforeThreat == State.CLEANING) {
			completeOrClean();
		} else {
			recount();
			decideNext(false);
		}
	}

	/** Whether the "can inventory + chests finish the build?" check has run for this build. */
	private static boolean preflightDone = false;
	/** Food bookkeeping: state to return to after eating, whether the current trip is for food, and whether the last food trip found nothing. */
	private static State resumeAfterFood = State.BUILDING;
	private static boolean foodTrip = false;
	private static int foodBeforeTrip = 0;
	private static boolean lastFoodTripUseless = false;

	/** Show the sidebar while running and for a little while after finishing. */
	public static boolean showSidebar() {
		return isRunning() || (state == State.DONE && System.currentTimeMillis() - doneAt < 20_000);
	}

	/**
	 * True while the current build round was started by {@link ProjectController} (survival project
	 * mode). Such a round:
	 * <ul>
	 *   <li>always runs in survival ({@link #creative} is forced off for the round, the saved setting is
	 *       untouched and restored afterwards),</li>
	 *   <li>fetches from the base chests ({@link ConstructionStorage#usesBase()} is true while a project
	 *       runs),</li>
	 *   <li>skips the "can inventory + chests finish it?" preflight ({@link BotConfig#stopIfShort}):
	 *       the project gathers what's missing, a partial build is the point,</li>
	 *   <li>ignores {@link BotConfig#pauseOnDamage} (fights are the Guardian's; the project has its own
	 *       health rule, resting in the base),</li>
	 *   <li>keeps chat free of menu hints ("press Start / Resume") and of the "out of materials" lists,
	 *       because the project decides what happens next (see {@link #forAudience}).</li>
	 * </ul>
	 * When the round pauses itself (out of materials, stuck, starving), the project notices the
	 * PAUSED / WAITING_MATERIALS state, calls {@link #stopQuietly()} and plans again.
	 */
	private static boolean projectRound = false;

	/** True while a project-mode build round is running (see {@link #projectRound}). */
	public static boolean projectRound() {
		return projectRound;
	}

	/**
	 * Starts a build round for {@link ProjectController} on {@link #choice()} (the project chooses its
	 * placement first). Bypasses the menu's checks (the project already made them).
	 *
	 * @return null when the round started (or the schematic turned out complete: state DONE), else why not
	 */
	static @Nullable String startForProject() {
		if (Minecraft.getInstance().player == null)
			return "Not in a world.";
		if (isRunning())
			return "A build is already running.";
		if (choice() == null)
			return "The schematic placement isn't loaded.";
		state = State.IDLE; // a DONE from an earlier round must not look like this round's result
		projectRound = true;
		creative = false;
		start();
		if (state == State.IDLE) {
			endProjectRound();
			return "The build didn't start (see the messages above).";
		}
		return null;
	}

	/**
	 * Ends a project build round without the usual chat ("Stopped.") and returns to IDLE. Used by
	 * {@link ProjectController} after a round paused itself, and when the project stops.
	 */
	static void stopQuietly() {
		if (state != State.IDLE && state != State.DONE) {
			FoodManager.cancel();
			BlockPlacer.cancel();
			BuildRunner.cancel();
			ownBuild = false;
			FinishJob.cancel();
			RestockTrip.cancel();
			Scaffold.cancelCleanup();
			try {
				baritone().getPathingBehavior().cancelEverything(); // also resets Baritone's builder
			} catch (Throwable ignored) {
			}
			BaritoneProfile.restore();
		}
		state = State.IDLE;
		placement = null;
		pauseReason = null;
		pauseStarted = 0;
		endProjectRound();
	}

	/** Back to normal construction behaviour after a project round. */
	private static void endProjectRound() {
		if (!projectRound)
			return;
		projectRound = false;
		creative = BotConfig.creativeMode;
	}

	/**
	 * Drops sentences that point at menu buttons ("press Start", "open the menu (B) to resume") during
	 * a project round, where they'd be wrong: the project carries on by itself.
	 */
	private static String forAudience(String message) {
		if (!projectRound)
			return message;
		StringBuilder out = new StringBuilder();
		for (String sentence : message.split("(?<=[.!])\\s+"))
			if (!sentence.matches(".*\\b(Start|Resume|menu)\\b.*"))
				out.append(out.length() > 0 ? " " : "").append(sentence);
		return out.toString();
	}

	/** Every placement loaded in Litematica. */
	public static List<SchematicPlacement> placements() {
		return DataManager.getSchematicPlacementManager().getAllSchematicsPlacements();
	}

	/** The placement the next build will use: the one picked in the menu, else Litematica's selection, else the only one. */
	public static @Nullable SchematicPlacement choice() {
		if (placement != null && isRunning())
			return placement;
		if (chosen != null && placements().contains(chosen))
			return chosen;
		return PlacementReader.pickPlacement();
	}

	/** Picks a placement in the menu (also selects it in Litematica so it gets highlighted). */
	public static void choose(SchematicPlacement p) {
		chosen = p;
		DataManager.getSchematicPlacementManager().setSelectedSchematicPlacement(p); // Litematica highlights it too
	}

	/** One-line description of what the build is doing right now (sidebar). */
	public static String activity() {
		return switch (state) {
			case IDLE -> "Idle. Press B to open the menu.";
			case BUILDING -> {
				Optional<Integer> layer = Optional.empty();
				try {
					layer = builder().getMinLayer();
				} catch (Throwable ignored) {
				}
				yield "Baritone is building" + layer.map(l -> " (layer " + l + ")").orElse("");
			}
			case PLACING -> ownBuild ? BuildRunner.activity() : BlockPlacer.activity();
			case FINISHING -> FinishJob.activity();
			case ACCESS -> "Access stairs " + BlockPlacer.placedCount() + "/" + BlockPlacer.batchSize() + ": " + BlockPlacer.activity();
			case RESTOCKING -> RestockTrip.activity();
			case EATING -> {
				LocalPlayer p = Minecraft.getInstance().player;
				yield "Eating" + (p != null ? " (food " + p.getFoodData().getFoodLevel() + "/20)" : "");
			}
			case CLEANING -> Scaffold.activity();
			case DEFENDING -> Guardian.activity();
			case PAUSED, WAITING_MATERIALS -> pauseReason != null ? pauseReason : state.label;
			case DONE -> "Finished!";
		};
	}

	/** Build time so far, excluding time spent paused. */
	public static long elapsedMillis() {
		if (startMillis == 0)
			return 0;
		long end = state == State.DONE ? doneAt : System.currentTimeMillis();
		long paused = pausedMillis + (pauseStarted > 0 ? end - pauseStarted : 0);
		return Math.max(0, end - startMillis - paused);
	}

	/** Placement rate since the start (0 until there's enough data). */
	public static double blocksPerMinute() {
		if (report == null)
			return 0;
		double minutes = elapsedMillis() / 60000.0;
		int done = report.placedCorrectly() - placedAtStart;
		return minutes < 0.2 || done <= 0 ? 0 : done / minutes;
	}

	/** Estimated seconds left, or -1 if unknown. */
	public static long etaSeconds() {
		double rate = blocksPerMinute();
		if (report == null || rate <= 0)
			return -1;
		return (long) (report.remainingBlocks() / rate * 60);
	}

	// ------------------------------------------------------------------ actions (menu and keys)

	/** Start button: starts a new build, or resumes a paused one. Refuses while a survival task runs. */
	public static void startFromMenu() {
		if (ProjectController.isRunning()) {
			say(Component.literal("Project mode is running; it builds by itself. Stop or pause it first (N or the Project screen).").withStyle(ChatFormatting.YELLOW));
			return;
		}
		if (SurvivalController.isRunning()) {
			say(Component.literal("A survival task is running. Stop it first (N or the Survival tab).").withStyle(ChatFormatting.YELLOW));
			return;
		}
		if (state == State.IDLE || state == State.DONE)
			start();
		else if (state == State.PAUSED || state == State.WAITING_MATERIALS)
			resume();
	}

	/** Pause button. */
	public static void pauseFromMenu() {
		if (projectRound) {
			ProjectController.pauseFromMenu(); // pausing just the round would only make the project start another
			return;
		}
		if (isActiveWork())
			pause("Paused by you");
	}

	/** Stop key / button: cancel everything and give control back. */
	public static void stopFromMenu() {
		if (projectRound) {
			ProjectController.stop(); // ends the round too (quietly)
			return;
		}
		if (state == State.IDLE)
			return;
		stop("Stopped.");
	}

	/** Prints the material list for the chosen placement in chat. */
	public static void printMaterials() {
		SchematicPlacement p = choice();
		if (p == null) {
			explainNoPlacement();
			return;
		}
		MaterialReport r = PlacementReader.analyze(p);
		if (r == null)
			return;
		report = r;
		printReport(r, 40);
	}

	/** The key a build's scaffolding (and the placer's memory) is saved under: placement name and origin. */
	static String buildKey(SchematicPlacement p) {
		return p.getName() + "@" + p.getOrigin().getX() + "," + p.getOrigin().getY() + "," + p.getOrigin().getZ();
	}

	/** Called when chests are added in the menu, so a useless earlier trip doesn't stop new ones. */
	public static void onChestsChanged() {
		lastTripUseless = false;
	}

	// ------------------------------------------------------------------ lifecycle

	/**
	 * Begins a build of {@link #choice()}: analyses it, resets all per-build state, prints a short
	 * summary (food / materials warnings) and makes the first decision.
	 */
	private static void start() {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return;
		if (creative && !CreativeSupply.canUse()) {
			say(Component.literal("Creative mode is selected, but you're not in creative. Switch game mode or pick Survival in the menu.").withStyle(ChatFormatting.RED));
			return;
		}

		SchematicPlacement p = choice();
		if (p == null) {
			explainNoPlacement();
			return;
		}
		if (PlacementReader.volume(p) > PlacementReader.LARGE_VOLUME)
			say(Component.literal("This schematic is very large; the first scan may pause the game briefly.").withStyle(ChatFormatting.YELLOW));

		MaterialReport r = PlacementReader.analyze(p);
		if (r == null)
			return;
		report = r;
		if (r.isComplete()) {
			// (test feedback: "it says welcome back, the build is done, even though there's still a ton of dirt to
			// get rid of"): a finished build with climbing dirt still standing (the game was closed mid-cleanup) goes
			// on to the cleanup instead of ending here.
			Scaffold.beginBuild(buildKey(p));
			Scaffold.configure(r.needed());
			// With the build area not loaded yet it can't tell, so it goes on to the cleanup (which waits for it).
			if (!BotConfig.cleanupScaffold || creative || (Scaffold.areaReady(p) && !Scaffold.hasLeftoversNear(p))) {
				say(Component.literal("\"" + r.placementName() + "\" is already fully built.").withStyle(ChatFormatting.GREEN));
				state = State.DONE;
				doneAt = System.currentTimeMillis();
				return;
			}
			say(Component.literal("\"" + r.placementName() + "\" is built; taking the climbing dirt down.").withStyle(ChatFormatting.AQUA));
		}

		placement = p;
		waitingFor = Map.of();
		stalledSection = List.of();
		lastOwnSection = List.of();
		stalledSections.clear();
		stalledSpecials.clear();
		BlockPlacer.clearSupports(); // A new round: last round's supports aren't anyone's any more
		lastPlacedAtDecision = -1;
		noProgressRounds = 0;
		accessTried = false;
		accessBuilt = false;
		lastTripUseless = false;
		creativeRetried = false;
		startMillis = System.currentTimeMillis();
		pausedMillis = 0;
		pauseStarted = 0;
		placedAtStart = r.placedCorrectly();
		BuildHistory.roundStarted(buildKey(p), r.placementName(), p.getOrigin().getX(), p.getOrigin().getY(), p.getOrigin().getZ(), r, creative);
		Scaffold.beginBuild(buildKey(p));
		Scaffold.configure(r.needed());
		RestockTrip.resetTripCount();
		ToolManager.reset();
		TrapDetector.reset();
		// Keep the placer's memory (given up, parked, taken out) across project rounds of the same
		// build; only a different build starts from scratch (each round restarts the build).
		String buildKey = p.getName() + "@" + p.getOrigin().getX() + "," + p.getOrigin().getY() + "," + p.getOrigin().getZ();
		if (!buildKey.equals(lastBuildKey)) {
			inLayerTried.clear();
			lastBuildKey = buildKey;
		}
		BlockPlacer.beginBuild(buildKey);
		BuildRunner.resetBuild(); // A new round: its old pillars are climbing dirt now
		try {
			BuildAudit.log(p, "round start"); // What the build's own count lets through
		} catch (RuntimeException e) {
			net.travelboy.minestructor.MinestructorMod.LOGGER.warn("Minestructor audit failed", e);
		}
		preflightDone = false;
		retryWait = 0;
		lastProblems = List.of();
		lastHealth = player.getHealth();

		if (!r.isComplete())
			say(Component.literal("Building \"" + r.placementName() + "\" in " + (creative ? "creative" : "survival") + " mode: " + r.remainingBlocks() + " blocks to go.")
					.withStyle(ChatFormatting.GREEN));
		if (!projectRound && !creative && !player.getAbilities().instabuild && FoodManager.foodCount(player) == 0)
			say(Component.literal("You have no food on you. I'll eat when hungry, so bring some" + (ConstructionStorage.count() > 0 ? " or keep some in a storage chest." : "."))
					.withStyle(ChatFormatting.YELLOW));
		if (!projectRound && !creative && !r.hasEverything()) {
			if (ConstructionStorage.count() > 0)
				say(Component.literal("You're short on some materials; I'll check your storage chests.").withStyle(ChatFormatting.GRAY));
			else
				say(Component.literal("You're short on some materials; I'll build what I can. (Add storage chests in the menu so I can fetch more.)").withStyle(ChatFormatting.YELLOW));
		}
		decideNext(false);
	}

	/** Interrupts whatever is going on (placing, Baritone, a chest trip, cleanup) to do something else first. */
	/** Interrupts whatever is going on (placing, Baritone, a chest trip, cleanup) to do something else first. */
	private static void stopWorkFor(State next) {
		if (next == State.EATING)
			resumeAfterFood = state;
		BlockPlacer.cancel();
		BuildRunner.cancel();
		ownBuild = false;
		FinishJob.cancel();
		RestockTrip.cancel();
		Scaffold.cancelCleanup();
		IBuilderProcess b = builder();
		if (b.isActive())
			b.pause();
		baritone().getPathingBehavior().cancelEverything();
		state = next;
	}

	/** Pauses with a reason (cancels everything, restores Baritone's settings, tells the player). */
	private static void pause(String reason) {
		FoodManager.cancel();
		BlockPlacer.cancel();
		BuildRunner.cancel();
		ownBuild = false;
		FinishJob.cancel();
		RestockTrip.cancel();
		Scaffold.cancelCleanup();
		IBuilderProcess b = builder();
		if (b.isActive())
			b.pause();
		baritone().getPathingBehavior().cancelEverything();
		BaritoneProfile.restore();
		enterPause(State.PAUSED, reason);
		say(Component.literal(forAudience(reason + ". Open the menu (B) to resume.")).withStyle(ChatFormatting.YELLOW));
	}

	/** Sets a paused state and starts the paused-time clock. */
	private static void enterPause(State s, String reason) {
		state = s;
		pauseReason = reason;
		if (pauseStarted == 0)
			pauseStarted = System.currentTimeMillis();
	}

	/** Resumes a paused build from a fresh analysis (or starts over if the placement was lost). */
	private static void resume() {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return;
		if (placement == null) {
			start();
			return;
		}
		if (pauseStarted > 0) {
			pausedMillis += System.currentTimeMillis() - pauseStarted;
			pauseStarted = 0;
		}
		recount();
		if (report == null)
			return;
		lastPlacedAtDecision = -1;
		noProgressRounds = 0;
		lastTripUseless = false;
		lastFoodTripUseless = false;
		creativeRetried = false;
		lastHealth = player.getHealth();
		pauseReason = null;
		say(Component.literal("Resuming.").withStyle(ChatFormatting.GREEN));
		decideNext(false);
	}

	/** Stops the build completely and returns to IDLE. */
	private static void stop(String message) {
		FoodManager.cancel();
		BlockPlacer.cancel();
		BuildRunner.cancel();
		ownBuild = false;
		BlockPlacer.clearSupports(); // Stopped: nothing depends on its dirt now
		Scaffold.clearProtection();
		FinishJob.cancel();
		RestockTrip.cancel();
		Scaffold.cancelCleanup();
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		BaritoneProfile.restore();
		state = State.IDLE;
		placement = null;
		pauseReason = null;
		say(Component.literal(forAudience(message)).withStyle(ChatFormatting.GRAY));
		endProjectRound();
	}

	/** Called every client tick. */
	/**
	 * Called every client tick. Handles leaving the world, defers to Guardian while DEFENDING, applies
	 * the damage and hunger rules, then ticks the current state's worker and decides what's next when
	 * it finishes.
	 */
	/** The state last written to the bot's log. */
	private static State journalState = State.IDLE;

	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (state != journalState) { // Every build state change goes in the bot's log
			MaterialReport jr = report;
			Journal.log("build", "{} -> {}{}{}", journalState, state, jr != null ? " (" + jr.remainingBlocks() + " blocks to go)" : "",
					state == State.PAUSED || state == State.WAITING_MATERIALS ? ": " + pauseReason : "");
			journalState = state;
		}
		BuildHistory.tickActive(placement != null && state != State.IDLE && state != State.DONE && state != State.PAUSED && state != State.WAITING_MATERIALS);

		// Left the world: drop everything quietly.
		if (player == null || mc.level == null) {
			if (state != State.IDLE) {
				BlockPlacer.cancel();
				BuildRunner.cancel();
				ownBuild = false;
				FinishJob.cancel();
				RestockTrip.cancel();
				Scaffold.cancelCleanup();
				BaritoneProfile.restore();
				state = State.IDLE;
				placement = null;
				report = null;
				endProjectRound();
			}
			return;
		}
		if (!isActiveWork()) {
			BaritoneProfile.onBuild(false);
			return;
		}
		updateOnBuild(player);
		if (state == State.DEFENDING) {
			lastHealth = player.getHealth(); // the Guardian is in charge until it's safe
			return;
		}

		// Safety: pause when hurt (by something that isn't a mob; mobs are the Guardian's job).
		float health = player.getHealth();
		if (BotConfig.pauseOnDamage && !projectRound && lastHealth >= 0 && health < lastHealth && !SurvivalController.fromMob(player)) {
			lastHealth = health;
			pause("Took damage");
			return;
		}
		lastHealth = health;

		// Hunger: stop and eat (or go get food) before it becomes a problem.
		if (state != State.EATING && !CreativeSupply.active() && FoodManager.hungry(player)) {
			if (FoodManager.hasFood(player)) {
				stopWorkFor(State.EATING);
				FoodManager.start();
				say(Component.literal("Getting hungry; stopping to eat.").withStyle(ChatFormatting.GRAY));
				return;
			}
			if (FoodManager.starving(player) && state != State.RESTOCKING) {
				if (ConstructionStorage.count() > 0 && !lastFoodTripUseless && freeSlots(player) >= 1 && RestockTrip.worthTrying(Map.of(), 16)) {
					stopWorkFor(State.RESTOCKING);
					foodTrip = true;
					foodBeforeTrip = FoodManager.foodCount(player);
					RestockTrip.start(Map.of(), 16);
					if (RestockTrip.isActive()) {
						say(Component.literal("I'm starving and out of food; going to the storage chests for some.").withStyle(ChatFormatting.YELLOW));
						return;
					}
				}
				pause("I'm starving and have no food. Give me some (or put food in a storage chest)");
				return;
			}
		}

		switch (state) {
			case EATING -> {
				FoodManager.tick();
				if (!FoodManager.isActive()) {
					say(Component.literal("Done eating (food " + player.getFoodData().getFoodLevel() + "/20). Back to work.").withStyle(ChatFormatting.GRAY));
					if (resumeAfterFood == State.CLEANING) {
						completeOrClean();
					} else {
						recount();
						decideNext(false);
					}
				}
			}
			case PLACING, ACCESS -> {
				// A build to plan (BuildRunner) runs in the PLACING state.
				if (ownBuild) {
					BuildRunner.tick();
					if (BuildRunner.active())
						return;
					ownBuild = false;
					int n = BuildRunner.placedCount();
					if (n == 0) {
						ownBuildStalled = true; // nothing went in to plan: the placer's own ways for now
						stalledSection = lastOwnSection; // That same section, not the whole build
						for (MaterialReport.Pending b : lastOwnSection)
							noteLeftOut(b.pos()); // (review finding): its stairs too, in their layer, not at the very end
						if (!lastOwnSection.isEmpty())
							stalledSections.add(BlockPlacer.sectionOf(lastOwnSection.get(0).pos()));
					} else
						net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor build: section done, {} placed to plan", n);
					recount();
					decideNext(false);
					return;
				}
				if (retryWait > 0) {
					// Nothing went in last round: give the world a moment (blocks settling, server lag) before trying again.
					if (--retryWait == 0) {
						recount();
						decideNext(false);
					}
					return;
				}
				BlockPlacer.tick();
				if (!BlockPlacer.isActive()) {
					reportPlacerResults();
					if (state == State.ACCESS)
						accessBuilt = BlockPlacer.placedCount() > 0;
					// (test feedback: "if it runs out of dirt, why doesn't it just go get some more"):
					// a placer round that needed dirt to climb (or bridge) and had none ends the round, so the
					// storage trip (or, in project mode, the project) gets more before trying again.
					if (BlockPlacer.ranOutOfDirt() && !CreativeSupply.active()) {
						say(Component.literal("Out of dirt to climb on; getting more first.").withStyle(ChatFormatting.YELLOW));
						recount();
						if (projectRound) {
							waitForMaterials(report);
							return;
						}
						lastTripUseless = false; // a storage trip may have dirt now
					}
					if (state == State.PLACING && BlockPlacer.placedCount() == 0 && noProgressRounds < 3) {
						retryWait = 40 + 40 * noProgressRounds;
						return;
					}
					recount();
					decideNext(false);
				}
			}
			case FINISHING -> {
				FinishJob.tick();
				if (!FinishJob.isActive()) {
					for (String problem : FinishJob.problems())
						say(Component.literal(problem).withStyle(ChatFormatting.YELLOW));
					if (FinishJob.doneCount() == 0)
						finishStuck = true; // nothing could be finished now (no tool, no water...): don't loop on it
					else if (FinishJob.doneCount() > 0)
						say(Component.literal("Finished " + FinishJob.doneCount() + " path/farmland block" + (FinishJob.doneCount() == 1 ? "" : "s") + ".").withStyle(ChatFormatting.GREEN));
					recount();
					decideNext(false);
				}
			}
			case RESTOCKING -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive()) {
					int got = RestockTrip.fetchedThisTrip();
					if (foodTrip) {
						lastFoodTripUseless = FoodManager.foodCount(player) <= foodBeforeTrip;
						foodTrip = false;
					}
					lastTripUseless = got == 0;
					tripEndAt = System.currentTimeMillis();
					tripEndPlaced = report != null ? report.placedCorrectly() : -1;
					say(Component.literal(got > 0 ? "Fetched " + got + " items from storage." : "The storage chests don't have what's missing.")
							.withStyle(got > 0 ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
					for (String problem : RestockTrip.problems())
						say(Component.literal(problem).withStyle(ChatFormatting.YELLOW));
					recount();
					justRestocked = true; // Build with it before going again
					decideNext(false);
				}
			}
			case CLEANING -> {
				Scaffold.tick();
				// (log watch, 13:04-13:30: the backlog of 565 dirt blocks came down 47-72 at a time, ~5 minutes of every
				// 10, about 4-6 s a block: half the time cleaning, 824 -> 781 to go in 10 minutes): a mid-build cleanup takes at
				// most 3 minutes, then building goes on; what's left comes down in the next ones (or at the end).
				if (midCleaning && !endgameCleaning && Scaffold.isCleaning() && System.currentTimeMillis() - midCleanAt > MID_CLEAN_MAX_MS) {
					Journal.log("build", "mid-build cleanup: 3 minutes up, back to building");
					Scaffold.cancelCleanup();
				}
				if (!Scaffold.isCleaning()) {
					if (midCleaning) { // Back to building
						midCleaning = false;
						if (endgameCleaning)
							endgameLastRemoved = Scaffold.removedCount();
						endgameCleaning = false;
						Scaffold.cleanOnly(null);
						Scaffold.breakAlso(null);
						if (wrongBreaking) { // The mid-build cleanup's own schedule as it was
							wrongBreaking = false;
							midCleanAt = wrongKeepMid;
						}
						say(Component.literal("Took down " + Scaffold.removedCount() + " climbing dirt blocks in the finished floors; back to building.").withStyle(ChatFormatting.GRAY));
						Journal.log("build", "mid-build cleanup done: {} removed", Scaffold.removedCount());
						BuildRunner.forgetPillars();
						recount();
						decideNext(false);
					} else
						finish();
				}
			}
			case BUILDING -> {
				IBuilderProcess b = builder();
				if (b.isActive() && !b.isPaused()) {
					// Walking round in a small loop (off a stair and back on) counts as stuck too.
					boolean looping = buildLoop.feed(player, report == null ? 0 : report.placedCorrectly());
					if (looping)
						say(Component.literal("Baritone is walking in circles without placing anything; taking over.").withStyle(ChatFormatting.GRAY));
					if (looping || standingStill(player)) {
						// (test feedback: "Baritone was just standing still, I had to move it"):
						// the builder can stay "active" with nothing it thinks it can do. Treat it as stuck,
						// so our own placer takes the blocks it can reach and the rest gets re-planned.
						say(Component.literal("Baritone stopped moving for " + STILL_LIMIT / 20 + " seconds; taking over.").withStyle(ChatFormatting.GRAY));
						baritone().getPathingBehavior().cancelEverything();
						recount();
						decideNext(true);
						return;
					}
					if (++ticksSinceRecount >= BotConfig.progressRecountTicks) {
						int waited = ticksSinceRecount;
						ticksSinceRecount = 0;
						recount();
						// ("if it doesn't have the right tool it should stop what it's doing and go make
						// it"): in a project round, a block in the way that needs a tool nobody carries (the
						// pickaxe broke) ends the round, so the project makes one instead of punching stone.
						String noTool = report == null || !projectRound ? null : missingTool(player, report.breakStates());
						if (noTool != null) {
							say(Component.literal("I need " + noTool + " to keep building; going to make one.").withStyle(ChatFormatting.YELLOW));
							baritone().getPathingBehavior().cancelEverything();
							waitForMaterials(report);
							return;
						}
						if (CreativeSupply.active() && report != null)
							CreativeSupply.stockHotbar(upcomingItems(report));
						// Blocks about to be walled in that Baritone hasn't placed: place them now, before it's too late.
						if (report != null) {
							List<MaterialReport.Pending> risky = placeable(player, TrapDetector.overdue(player.level(), report, waited));
							if (!risky.isEmpty()) {
								TrapDetector.markAttempted(risky);
								b.pause();
								say(Component.literal(risky.size() + " block" + (risky.size() == 1 ? " is" : "s are") + " about to be boxed in; placing "
										+ (risky.size() == 1 ? "it" : "them") + " first.").withStyle(ChatFormatting.AQUA));
								startPlacer(player, report, risky, "about-to-be-boxed-in block");
								return;
							}
							// Baritone moved past a layer with stairs/slabs/turned blocks in it: stop and
							// place them now (they're skipped by Baritone), then Baritone carries on.
							List<MaterialReport.Pending> due = dueSpecials(player, report);
							if (!due.isEmpty()) {
								markInLayerTried(due, report);
								b.pause();
								say(Component.literal("Layer done; placing its " + due.size() + " stair" + (due.size() == 1 ? "" : "s") + "/turned block"
										+ (due.size() == 1 ? "" : "s") + " before Baritone builds on.").withStyle(ChatFormatting.GRAY));
								startPlacer(player, report, due, "stair/turned block");
								return;
							}
						}
					}
					return;
				}
				// Baritone finished, gave up (paused), or was cancelled (#stop).
				boolean stuck = b.isActive() && b.isPaused();
				baritone().getPathingBehavior().cancelEverything();
				recount();
				decideNext(stuck);
			}
			default -> {
			}
		}
	}

	/** Ticks the Baritone builder may stand still (no movement, no digging, no new block) before {@link #standingStill} fires: 15 s. */
	private static final int STILL_LIMIT = 300;
	private static int stillTicks = 0;
	private static net.minecraft.world.phys.@org.jetbrains.annotations.Nullable Vec3 stillAnchor;
	private static int stillPlaced = -1;
	private static float stillYaw, stillPitch;

	/**
	 * Watchdog for the Baritone builder: true once the player has stayed within half a block
	 * for {@link #STILL_LIMIT} ticks without digging, turning, swinging or the build gaining a block. Waiting
	 * that's out of the bot's hands (a fight, an open screen, eating) resets it.
	 */
	private static boolean standingStill(LocalPlayer player) {
		Minecraft mc = Minecraft.getInstance();
		int placedNow = report == null ? -1 : report.placedCorrectly();
		net.minecraft.world.phys.Vec3 at = player.position();
		boolean busy = Guardian.active() || UserActivity.screenOpen() || player.isUsingItem() || player.swinging
				|| (mc.gameMode != null && mc.gameMode.isDestroying());
		// Turning counts as doing something too (Baritone places several blocks from one spot).
		boolean turned = Math.abs(net.minecraft.util.Mth.wrapDegrees(player.getYRot() - stillYaw)) > 3 || Math.abs(player.getXRot() - stillPitch) > 3;
		if (busy || turned || stillAnchor == null || at.distanceToSqr(stillAnchor) > 0.25 || placedNow != stillPlaced) {
			stillYaw = player.getYRot();
			stillPitch = player.getXRot();
			stillAnchor = at;
			stillPlaced = placedNow;
			stillTicks = 0;
			return false;
		}
		if (++stillTicks < STILL_LIMIT)
			return false;
		stillTicks = 0;
		stillAnchor = null;
		return true;
	}

	/**
	 * The kind of tool missing for these blocks ("a pickaxe"...): one of them needs a tool to drop and
	 * no tool of that kind is carried at all. A tool that's merely too weak (obsidian with a stone
	 * pickaxe) doesn't count, since making "a pickaxe" wouldn't help there.
	 */
	private static @Nullable String missingTool(LocalPlayer player, java.util.Collection<net.minecraft.world.level.block.state.BlockState> states) {
		var inv = player.getInventory();
		for (net.minecraft.world.level.block.state.BlockState st : states) {
			if (!st.requiresCorrectToolForDrops() || st.getDestroySpeed(player.level(), player.blockPosition()) < 0)
				continue;
			net.minecraft.tags.TagKey<Item> kind = st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE) ? net.minecraft.tags.ItemTags.PICKAXES
					: st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE) ? net.minecraft.tags.ItemTags.AXES
							: st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL) ? net.minecraft.tags.ItemTags.SHOVELS : null;
			if (kind == null)
				continue;
			boolean carried = false;
			for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE && !carried; i++)
				carried = inv.getItem(i).is(kind);
			if (!carried)
				return kind == net.minecraft.tags.ItemTags.PICKAXES ? "a pickaxe" : kind == net.minecraft.tags.ItemTags.AXES ? "an axe" : "a shovel";
		}
		return null;
	}

	/** Works out what to do next, based on a fresh report. This is the bot's main decision point. */
	private static void decideNext(boolean baritoneStuck) {
		LocalPlayer player = Minecraft.getInstance().player;
		MaterialReport r = report;
		if (player == null || r == null || placement == null) {
			stop("Lost track of the build.");
			return;
		}
		if (r.isComplete() || doneWithLeftovers(r, placement)) {
			completeOrClean();
			return;
		}
		// Only blocks we've given up on (placed wrong twice) are left: finish and list them.
		int givenUp = 0;
		for (MaterialReport.Pending b : r.pendingRegular())
			if (BlockPlacer.isGivenUp(b.pos()))
				givenUp++;
		for (MaterialReport.Pending b : r.pendingSpecials())
			if (BlockPlacer.isGivenUp(b.pos()))
				givenUp++;
		if (givenUp > 0 && r.remainingBlocks() <= givenUp && r.unloadedBlocks() == 0) {
			say(Component.literal("Everything is built except " + givenUp + " block" + (givenUp == 1 ? "" : "s")
					+ " I couldn't place correctly (see the messages above); please fix " + (givenUp == 1 ? "it" : "those") + " by hand.").withStyle(ChatFormatting.YELLOW));
			completeOrClean();
			return;
		}
		// Only dirt waiting to become paths/farmland is left, and finishing it just didn't work (no shovel or
		// hoe, no water yet): finish the build and say what's left.
		if (finishStuck && r.remainingRegularBlocks() <= 0 && r.pendingSpecials().isEmpty() && r.unloadedBlocks() == 0 && !r.toFinish().isEmpty()) {
			say(Component.literal("Everything is built; " + r.toFinish().size() + " spot" + (r.toFinish().size() == 1 ? " is" : "s are")
					+ " still plain dirt where the schematic has a path or farmland (see the messages above).").withStyle(ChatFormatting.YELLOW));
			completeOrClean();
			return;
		}
		Scaffold.configure(r.needed());

		// First look at materials: if the inventory plus the storage chests can't cover the build, say so and stop.
		if (!creative && !preflightDone && BotConfig.stopIfShort && !projectRound) {
			if (r.hasEverything()) {
				preflightDone = true;
			} else if (ConstructionStorage.unscannedCount() == 0) {
				preflightDone = true;
				Map<Item, Integer> shortfall = shortfall(player, r);
				if (!shortfall.isEmpty()) {
					reportShortfall(player, r, shortfall);
					stop("Build stopped. Gather the missing items (Materials in the menu shows the full list), then press Start.");
					return;
				}
			}
		}

		// Guard against looping without getting anywhere.
		// Coming back from a storage trip isn't a failed round (four trips in a row used to end the
		// whole build as "not making progress" before Baritone had placed anything).
		// A stray taken down is progress too (progressMark)
		if (r.progressMark() == lastPlacedAtDecision && !justRestocked) {
			noProgressRounds++;
		} else if (r.progressMark() == lastPlacedAtDecision) {
			// Back from a storage trip, nothing placed yet: not a failed round, but not progress either. It used
			// to clear "the last trip was useless" and "planning placed nothing" too, so an empty trip, a plan with
			// nothing to do and another empty trip followed each other every second (trips 76, 77, 78...).
			noProgressRounds = 0;
		} else {
			noProgressRounds = 0;
			ownBuildStalled = false; // The build moved on: planning it may work again
			stalledSections.clear(); // Every section gets another go
			finishStuck = false; // the world changed: finishing may work now
			lastPlacedAtDecision = r.progressMark();
			lastTripUseless = false; // materials got used, so another trip may help now
		}
		// (log watch, 16:55-17:09: still never fired): rounds with nothing placed end in the guard below (out of
		// materials / stuck) before the cleanup further down is reached, so stuck at the very end the cleanup goes first.
		boolean stuckAtEnd = endgameStuck(r);
		if (r.remainingBlocks() <= ENDGAME_LEFT && System.currentTimeMillis() - endgameSaidAt > 3 * 60_000L) {
			endgameSaidAt = System.currentTimeMillis(); // So the log shows why it does or doesn't start
			Journal.log("build", "end check: {} to go (lowest {}), nothing new placed for {} s, stuck {}, tracked dirt {}", r.remainingBlocks(),
					progressPlaced, (System.currentTimeMillis() - progressAt) / 1000, stuckAtEnd, Scaffold.trackedCount());
		}
		// Blocks of the build where nothing belongs come down before anything else is decided (the guard just
		// below would otherwise call a build with only strays left "stuck", since nothing more gets placed)
		if (!r.strays().isEmpty() && startWrongBreak(player, r))
			return;
		if (stuckAtEnd && startMidCleanup(player, r))
			return;
		if (stuckAtEnd && finishWithLeftovers(r))
			return;
		if (noProgressRounds >= 4) {
			// (log: "I'm stuck with 4168 blocks left" in a project round that had simply used up its
			// dirt and cobblestone): out of materials isn't stuck. The project goes and gets more.
			if (!hasEverything(r))
				waitForMaterials(r);
			else
				giveUp(r);
			return;
		}

		// (test feedback: "it should plan out a manageable low section first, then get the materials it needs to
		// build it"): with "Plan the build" on, the next section is chosen from the build itself (the lowest two
		// unfinished layers of an 8x8 patch, of the blocks it can plan: an empty spot, a full block or bottom slab),
		// not from what happens to be in the inventory; its materials go to the top of the shopping list.
		// Climbing dirt in the finished layers comes down first, so the bot can walk the stairs and floors again.
		if (startMidCleanup(player, r))
			return;
		if (startWrongBreak(player, r))
			return;
		List<MaterialReport.Pending> ownSection = BotConfig.planBuilds && !ownBuildStalled ? planSection(player, r) : List.of();

		// 1) Survival: fetch what's missing from the storage chests.
		// (test feedback: "the walkway levels are a waste of time when it could just plan the build and place just
		// the dirt it needs"): no access stairs or walkway rings while the build is planned (BuildSolver puts down its own
		// pillars and staircases where they're needed); only with "Plan the build" off.
		AccessPlanner.Result access = (!accessTried && BotConfig.accessStairs && !BotConfig.planBuilds) ? AccessPlanner.plan(player.level(), placement, r) : null;
		// A trip whenever there's room for anything (it was only with 10+ free slots, so a fairly full
		// inventory meant no trip at all: "Missing 14x cobblestone" for hours with stacks of it in storage).
		// And it shops for the next layers first (bottom up, about 256 blocks' worth), not the whole build,
		// so upper-wall materials don't fill the slots the bottom layer needs.
		boolean afterTrip = justRestocked;
		justRestocked = false;
		// (test log: "Going to the storage chests (trip 1..4)", 64 items each, then "the build isn't making
		// progress", and the project put everything back): straight after a trip, build first; only go again
		// when a round has actually run.
		// Not again within a minute of the last trip while nothing has gone in since.
		boolean tripTooSoon = r.placedCorrectly() == tripEndPlaced && System.currentTimeMillis() - tripEndAt < 60_000L;
		if (!creative && ConstructionStorage.count() > 0 && !lastTripUseless && !afterTrip && !tripTooSoon && freeSlots(player) >= 2) {
			Map<Item, Integer> shopping = new LinkedHashMap<>();
			Map<Item, Integer> carriedNow = PlacementReader.inventoryCounts(player);
			// The planned section's materials first.
			Map<Item, Integer> sectionNeed = new LinkedHashMap<>();
			for (MaterialReport.Pending b : ownSection)
				sectionNeed.merge(b.item(), 1, Integer::sum);
			if (ownSection.isEmpty())
				placeableNeed.forEach((k, v) -> sectionNeed.merge(k, v, Integer::sum)); // What can go in now, first
			for (Map.Entry<Item, Integer> e : sectionNeed.entrySet()) {
				int want = e.getValue() - carriedNow.getOrDefault(e.getKey(), 0);
				if (want > 0)
					shopping.put(e.getKey(), want);
			}
			// (log watch: 3 trips in 6 minutes on the roof, 90, 64 and 24 items, 17+ slots free): once it goes, it
			// shops for the next ~512 blocks (the "is it worth the walk" test below still looks at ~256), so trips are
			// bigger and fewer.
			for (Map.Entry<Item, Integer> e : ProjectController.nextLayersNeed(r, 512).entrySet()) {
				if (shopping.containsKey(e.getKey()))
					continue;
				int want = e.getValue() - carriedNow.getOrDefault(e.getKey(), 0);
				if (want > 0)
					shopping.put(e.getKey(), want);
			}
			if (shopping.isEmpty())
				shopping.putAll(r.missing()); // the next layers are covered: the rest of the build, as before
			// Stripped logs the chests don't hold are fetched as plain logs (stripped where they stand).
			Map<Item, Integer> asPlain = StripInPlace.shopPlain(player, shopping, carriedNow); // Minus the plain logs it carries
			if (asPlain != shopping) {
				shopping.clear();
				shopping.putAll(asPlain);
			}
			// (log: "Can't reach the Glass Pane from the ground, and I'm out of dirt to climb on", and
			// every high standing spot unreachable): always carry dirt to climb with (32, plus what planned
			// access stairs need), on top of what the build itself still needs. It used to stay in the chests.
			int dirtWanted = Math.max(32, access != null ? access.dirtNeeded() : 0);
			int dirtShort = dirtWanted - Scaffold.available(player);
			if (dirtShort > 0)
				shopping.merge(Items.DIRT, dirtShort, Integer::sum);
			// Top up food too, so the bot never runs out mid-build.
			int food = FoodManager.foodCount(player) < 8 && !lastFoodTripUseless ? 16 : 0;
			// (log watch, fresh world: "Going to the storage chests (trip 1..4)" in the first minute, a trip after
			// every 2-4 block section with hundreds of items carried): any shortfall at all against the next ~256 blocks'
			// worth sent it, and that window moves on with every block placed, so something was always a little short.
			// Now only when it's worth the walk: nothing it carries can go in now, or it carries under half of what the
			// next layers need, or it's low on climbing dirt, or out of food.
			int needTotal = 0, covered = 0;
			for (Map.Entry<Item, Integer> e : ProjectController.nextLayersNeed(r, 256).entrySet()) {
				needTotal += e.getValue();
				covered += Math.min(e.getValue(), StripInPlace.carriedFor(player, e.getKey(), carriedNow)); // Plain logs too
			}
			// (log watch: "chest trip: carries 37 of the next 320" every 2 minutes, 64 items fetched each time: the
			// chests didn't have what the roof needed, which gets crafted): short only counts if the chests can make a
			// real difference (32+ of what it needs, by what was seen in them).
			Map<Item, Integer> buildShopping = new LinkedHashMap<>(shopping);
			buildShopping.keySet().removeIf(Scaffold::isScaffoldItem); // climbing dirt has its own reason below
			boolean shortAndThere = covered * 2 < needTotal && RestockTrip.obtainable(buildShopping) >= 32;
			// (log watch, 09:26: "chest trip: nothing it carries can go in", 17 s, then "Out of materials" and the
			// project crafted the 6 cobblestone slabs it needed): with nothing it carries placeable, the trip is only worth it
			// if the chests are known to hold some of what the placeable blocks need (or of the shopping list); otherwise the
			// round ends at once below and the project makes them.
			boolean emptyAndThere = ownSection.isEmpty() && (RestockTrip.obtainable(placeableNeed) > 0 || RestockTrip.obtainable(buildShopping) > 0
					|| RestockTrip.obtainable(RestockTrip.Source.BASE, placeableNeed) > 0);
			if (ownSection.isEmpty() && !emptyAndThere && placeableNeed.isEmpty())
				emptyAndThere = true; // nothing known to be needed: the old way (look in the chests)
			boolean worthWalk = emptyAndThere || shortAndThere || Scaffold.available(player) < 8 || FoodManager.foodCount(player) == 0;
			// (log watch, fresh world: roof-frame logs 7 blocks up handed out while the upper floor under them was still
			// open: no floor to stand on, every pillar column through the unbuilt floor, "planner couldn't plan its section;
			// placing its 13 blocks by hand"): building well above the lowest open layer is only because that layer's
			// materials aren't carried. Then they're worth the walk, and they go first on the list.
			Map<Item, Integer> lowShort = lowLayerShort(r, ownSection, carriedNow, 2);
			// (log watch, 07:35-07:53: "chest trip: the layer below needs [stone_bricks, stone]" five times, each
			// fetching one stack of something else, while the project's plan was empty because it counted the base chests,
			// where smelting ahead leaves its stone): the trip goes where the chests are known to hold some of it
			// (the construction chests first, else the base chests), and not at all if neither does.
			RestockTrip.Source tripFrom = RestockTrip.Source.CONSTRUCTION;
			if (!lowShort.isEmpty()) {
				int inBuild = RestockTrip.obtainable(lowShort), inBase = inBuild > 0 ? 0 : RestockTrip.obtainable(RestockTrip.Source.BASE, lowShort);
				if (inBuild == 0 && inBase > 0)
					tripFrom = RestockTrip.Source.BASE;
				if (inBuild == 0 && inBase == 0) {
					String key = lowShort.keySet().toString();
					if (!key.equals(lastNoChestNote))
						Journal.log("build", "the layer below needs {}, but no chest it knows has any: no trip for it", lowShort.keySet());
					lastNoChestNote = key;
					lowShort = Map.of();
				}
			}
			if (!lowShort.isEmpty()) {
				worthWalk = true;
				Map<Item, Integer> first = new LinkedHashMap<>(lowShort);
				shopping.forEach((k, v) -> first.merge(k, v, Integer::max));
				shopping.clear();
				shopping.putAll(first);
			}
			if (worthWalk && (!shopping.isEmpty() || food > 0) && RestockTrip.worthTrying(shopping, food)) {
				Journal.log("build", "chest trip: {}", ownSection.isEmpty() ? "nothing it carries can go in" : shortAndThere ? "carries " + covered + " of the next " + needTotal
						: Scaffold.available(player) < 8 ? "low on climbing dirt" : FoodManager.foodCount(player) == 0 ? "no food" : "the layer below needs " + lowShort.keySet());
				baritone().getPathingBehavior().cancelEverything();
				foodTrip = food > 0;
				foodBeforeTrip = FoodManager.foodCount(player);
				RestockTrip.start(tripFrom, shopping, food);
				if (RestockTrip.isActive()) {
					state = State.RESTOCKING;
					say(Component.literal("Going to the storage chests for materials (trip " + RestockTrip.tripCount() + ").").withStyle(ChatFormatting.AQUA));
					return;
				}
			}
		}

		// 2) Planned access: a dirt staircase and walkways instead of pillaring everywhere.
		if (access != null) {
			accessTried = true;
			if (!access.blocks().isEmpty()) {
				int have = Scaffold.available(player);
				if (have >= access.dirtNeeded()) {
					baritone().getPathingBehavior().cancelEverything();
					BaritoneProfile.apply(r.multiPartBlocks(), false);
					BlockPlacer.start(access.blocks(), "access stair block", true, false);
					state = State.ACCESS;
					say(Component.literal("Building dirt access stairs with " + access.tierFeet().size() + " walkway level" + (access.tierFeet().size() == 1 ? "" : "s")
							+ " (" + access.dirtNeeded() + " dirt). I'll remove them when the build is done.").withStyle(ChatFormatting.AQUA));
					return;
				}
				say(Component.literal("Access stairs need " + access.dirtNeeded() + " dirt and you have " + have + "; I'll climb with dirt pillars where needed instead.")
						.withStyle(ChatFormatting.YELLOW));
			}
		}

		// 3) Regular blocks: Baritone first; our own placer for whatever Baritone can't manage.
		if (r.remainingRegularBlocks() > 0) {
			// Stairs, slabs and the other blocks Minestructor places itself go in as soon as
			// Baritone has finished their layer, before the next layers box them in or cut off the way up.
			List<MaterialReport.Pending> due = nearestSection(player, dueSpecials(player, r));
			if (!due.isEmpty()) {
				markInLayerTried(due, r);
				say(Component.literal("Placing " + due.size() + " stair" + (due.size() == 1 ? "" : "s") + ", slab" + (due.size() == 1 ? "" : "s")
						+ " and other turned blocks in their layer myself.").withStyle(ChatFormatting.GRAY));
				startPlacer(player, r, due, "stair/turned block");
				return;
			}
			// The planned section (chosen above, from the build), built to its own plan (BuildRunner) with
			// the materials it carries; none for it: get them (the project gathers what the storage chests don't have).
			// Blocks it can't plan (a wrong block to break first, shapes it doesn't model) go to Baritone and the placer.
			// (test feedback: "what happened to the 8x8 area from before, it's been walking from one side of the build
			// to the other to place single blocks"): when the build planner couldn't plan its section, the round went to
			// Baritone's builder for the WHOLE schematic, which works layer by layer across the entire build, and to the
			// placer with blocks from anywhere in the layer. Now the placer gets that same section first (what it can place
			// with what it carries); the planner then gets the next section. A block that fails twice is parked, so this
			// can't go round in circles. Baritone's whole-build builder is only the last resort.
			if (ownBuildStalled && !stalledSection.isEmpty()) {
				java.util.Set<net.minecraft.core.BlockPos> stillPending = new java.util.HashSet<>();
				for (MaterialReport.Pending b : r.pendingRegular())
					stillPending.add(b.pos());
				for (MaterialReport.Pending b : r.pendingSpecials())
					if (!MultiBlocks.isMultiPart(b.state()))
						stillPending.add(b.pos()); // (review finding): the section's stairs, slabs and logs go by hand too
				Map<Item, Integer> carriedNow = new HashMap<>(PlacementReader.inventoryCounts(player));
				List<MaterialReport.Pending> mine = new ArrayList<>();
				for (MaterialReport.Pending b : stalledSection)
					if (stillPending.contains(b.pos()) && !BlockPlacer.isParked(b.pos()) && !BlockPlacer.isGivenUp(b.pos())
							&& (CreativeSupply.active() || carriedNow.merge(b.item(), -1, Integer::sum) >= 0))
						mine.add(b);
				stalledSection = List.of();
				ownBuildStalled = false; // after this, the planner gets the next section
				if (!mine.isEmpty()) {
					Journal.log("build", "planner couldn't plan its section; placing its {} blocks by hand there", mine.size());
					startPlacer(player, r, mine, "block");
					return;
				}
			}
			// Nothing it carries can go in yet (it would all hang in the air): get what the blocks that can go in
			// now need, instead of propping floating blocks up with dirt.
			if (BotConfig.planBuilds && ownSection.isEmpty() && !placeableNeed.isEmpty() && !ownBuildStalled && !CreativeSupply.active()) {
				waitingFor = placeableNeed;
				waitForMaterials(r);
				return;
			}
			// (log watch: "section at y -42 while y -61 is still open; that layer needs ... (short: stone_bricks=39,
			// stone=28)", the chests had none, and it went on building the log frame 18 blocks up with the slow placer): far
			// above an open bottom layer whose materials it doesn't have at all and couldn't fetch, the round ends out of
			// those, so the project smelts and crafts them and the build goes on from the bottom. Once per shortage per 10
			// minutes: if the project can't make them, it keeps building what it can rather than waiting round after round.
			if (projectRound && !ownSection.isEmpty() && placement != null && !CreativeSupply.active()) {
				// (log watch, 11:05-11:17: "section at y -48 .. -46 while y -52 is still open; that layer needs oak 28,
				// spruce 7, dark oak planks 63 (short: all of them)", no chest had any, and the round built on up the roof over
				// the open floor for 12 minutes, pillar up, a block or two, pillar down, ~8 a minute, while the project never got
				// to craft the planks): the round stops for them from 3 layers above (was 6).
				Map<Item, Integer> lowShort = lowLayerShort(r, ownSection, PlacementReader.inventoryCounts(player), 3);
				long now = System.currentTimeMillis();
				String key = lowShort.keySet().toString();
				if (!lowShort.isEmpty() && !(key.equals(lowStopKey) && now - lowStopAt < 10 * 60_000L)) {
					lowStopKey = key;
					lowStopAt = now;
					Journal.log("build", "stopping this round to get {} for the open layers below first", lowShort);
					waitingFor = lowShort;
					waitForMaterials(r);
					return;
				}
			}
			if (!ownSection.isEmpty() && placement != null) {
				Map<Item, Integer> have = new HashMap<>(PlacementReader.inventoryCounts(player));
				List<MaterialReport.Pending> section = new ArrayList<>();
				boolean axe = StripInPlace.enabled() && StripInPlace.hasAxe(player);
				for (MaterialReport.Pending b : ownSection) {
					Item use = b.item();
					Item plain = axe && have.getOrDefault(use, 0) <= 0 ? StripInPlace.plainFor(use) : null;
					if (plain != null && have.getOrDefault(plain, 0) > 0)
						use = plain; // A plain log for a stripped one (stripped where it stands)
					if (CreativeSupply.active() || have.merge(use, -1, Integer::sum) >= 0)
						section.add(b);
				}
				if (section.isEmpty()) {
					// Remember what the section needs, so the project doesn't start round after empty round.
					Map<Item, Integer> need = new LinkedHashMap<>();
					for (MaterialReport.Pending b : ownSection)
						need.merge(b.item(), 1, Integer::sum);
					waitingFor = need;
					waitForMaterials(r);
					return;
				}
				java.util.Set<net.minecraft.core.BlockPos> inSection = new java.util.HashSet<>();
				for (MaterialReport.Pending b : section)
					inSection.add(b.pos());
				List<net.minecraft.core.BlockPos> later = new ArrayList<>();
				for (MaterialReport.Pending b : r.pendingRegular())
					if (!inSection.contains(b.pos()))
						later.add(b.pos());
				for (MaterialReport.Pending b : r.pendingSpecials())
					if (!inSection.contains(b.pos()))
						later.add(b.pos());
				// Come down at the end unless more of the build can be planned with what it carries after this section.
				Map<Item, Integer> left = new HashMap<>(have);
				boolean last = true;
				for (MaterialReport.Pending b : r.pendingRegular())
					if (!inSection.contains(b.pos()) && !BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.isParked(b.pos())
							&& (CreativeSupply.active() || left.getOrDefault(b.item(), 0) > 0) && BuildRunner.plannable(player.level(), b)) {
						last = false;
						break;
					}
				if (CreativeSupply.active())
					CreativeSupply.stockHotbar(upcomingItems(r));
				baritone().getPathingBehavior().cancelEverything();
				BaritoneProfile.apply(r.multiPartBlocks(), accessBuilt);
				BlockPlacer.setDeferToggles(true);
				BuildRunner.start(placement, section, later, last);
				lastOwnSection = List.copyOf(section);
				ownBuild = true;
				state = State.PLACING;
				lastHealth = player.getHealth();
				if (System.currentTimeMillis() - ownBuildSaidAt > 60_000) {
					ownBuildSaidAt = System.currentTimeMillis();
					say(Component.literal("Building to my own plan, a section at a time.").withStyle(ChatFormatting.AQUA));
				}
				return;
			}
			List<MaterialReport.Pending> placeable = placeable(player, r.pendingRegular());
			if (baritoneStuck || noProgressRounds >= 1) {
				if (baritoneStuck && CreativeSupply.active() && !creativeRetried && CreativeSupply.stockHotbar(upcomingItems(r))) {
					creativeRetried = true; // Baritone may just have needed a block in the hotbar
					beginBaritone(player, r);
					return;
				}
				// Spots with no legit way to place them (twice) are parked, so they don't keep the
				// batch on the same few blocks round after round while Baritone waits for other materials.
				// One section at a time, and the carried materials go to that section's blocks (placeable()
				// used to hand them to the first spots in the report, scattered over the whole layer).
				List<MaterialReport.Pending> open = new ArrayList<>(r.pendingRegular());
				open.removeIf(b -> BlockPlacer.isParked(b.pos()) || BlockPlacer.isGivenUp(b.pos()));
				// (test feedback: "it's breaking and replacing the same cobblestone over and over, and it's so
				// far up; the bottom layers aren't even close to done"): the batch used to be the lowest layer of the
				// blocks it CARRIES the item for. With the bottom layers waiting for stone, that was cobblestone way up
				// the walls, floating, and Baritone's paths to the bottom layer dug straight through it (cobblestone
				// counted as terrain), so the placer put it back, every 6 s. Now only blocks at most one layer above
				// the lowest unfinished layer of the whole build are placed; if none of those can be placed with
				// what's carried, the round ends and the project fetches or makes the missing materials first.
				int lowestUnfinished = Integer.MAX_VALUE;
				for (MaterialReport.Pending b : open)
					lowestUnfinished = Math.min(lowestUnfinished, b.pos().getY());
				final int ceiling = lowestUnfinished == Integer.MAX_VALUE ? Integer.MAX_VALUE : lowestUnfinished + 1;
				Map<Item, Integer> carried = PlacementReader.inventoryCounts(player);
				open.removeIf(b -> b.pos().getY() > ceiling || (!CreativeSupply.active() && carried.getOrDefault(b.item(), 0) <= 0));
				// (test feedback: "it places two dirt blocks so it can place the top block first, then the
				// bottom block, instead of putting the bottom block first"): a block isn't placed while the build
				// block right under it is still missing and can't go in now (no item for it). It used to be reached
				// with a temporary dirt bridge, a glass pane above a wall block waiting for stone; now it waits, and
				// is placed on top of its real block once that's in.
				java.util.Set<net.minecraft.core.BlockPos> missing = new java.util.HashSet<>();
				for (MaterialReport.Pending b : r.pendingRegular())
					missing.add(b.pos());
				for (MaterialReport.Pending b : r.pendingSpecials())
					missing.add(b.pos());
				java.util.Set<net.minecraft.core.BlockPos> going = new java.util.HashSet<>();
				for (MaterialReport.Pending b : open)
					going.add(b.pos());
				open.removeIf(b -> missing.contains(b.pos().below()) && !going.contains(b.pos().below()));
				List<MaterialReport.Pending> batch = sectionBatch(player, lowestLayer(open));
				if (!batch.isEmpty()) {
					// (test feedback: "why is it saying it's short some materials, why doesn't it just go get what it
					// needs"): it does: this round places what it carries, then the project gathers, crafts or smelts the
					// rest (or a storage trip fetches it). The message said it as if it were stuck.
					say(Component.literal(hasEverything(r) ? "Placing the blocks Baritone can't reach or turn myself."
							: projectRound ? "Placing what I carry now; I'll get the rest for these layers next." : "Placing what I carry now; then I'll fetch more.")
							.withStyle(ChatFormatting.GRAY));
					startPlacer(player, r, batch, "block");
					return;
				}
				if (!hasEverything(r)) {
					waitForMaterials(r);
					return;
				}
				giveUp(r);
				return;
			}
			if (placeable.isEmpty() && !hasEverything(r)) {
				waitForMaterials(r);
				return;
			}
			beginBaritone(player, r);
			return;
		}

		// 3b) Dirt that has to become paths or farmland: before the specials, so crops can go on farmland.
		if (!r.toFinish().isEmpty() && !finishStuck) {
			FinishJob.start(r.toFinish());
			if (FinishJob.isActive()) {
				baritone().getPathingBehavior().cancelEverything();
				state = State.FINISHING;
				lastHealth = player.getHealth();
				say(Component.literal("Turning " + r.toFinish().size() + " dirt block" + (r.toFinish().size() == 1 ? "" : "s") + " into paths/farmland, patch by patch.")
						.withStyle(ChatFormatting.AQUA));
				return;
			}
		}

		// 4) Only two-part blocks left (beds, doors, tall plants).
		if (!r.pendingSpecials().isEmpty()) {
			List<MaterialReport.Pending> specials = placeable(player, r.pendingSpecials());
			if (!specials.isEmpty()) {
				startPlacer(player, r, specials, "special block (bed, door, torch...)");
				// The rest of the build is in place: no breaking on the way to these (see BaritoneProfile).
				BaritoneProfile.finishingTouches(true);
				return;
			}
			// What's left has nothing to attach to (and never will: everything else is built); that's stuck, not
			// out of materials.
			int floating = 0;
			for (MaterialReport.Pending b : r.pendingSpecials())
				if (!BlockPlacer.isGivenUp(b.pos()) && !b.state().canSurvive(player.level(), b.pos()))
					floating++;
			if (floating > 0 && r.remainingRegularBlocks() <= 0) {
				say(Component.literal(floating + " block" + (floating == 1 ? " has" : "s have") + " nothing to attach to (torches, lanterns and the like whose wall or floor isn't in the schematic).")
						.withStyle(ChatFormatting.YELLOW));
				giveUp(r);
				return;
			}
			waitForMaterials(r);
			return;
		}

		if (r.unloadedBlocks() > 0) {
			stop("The rest of the schematic is outside loaded chunks. Walk closer and press Start in the menu.");
			return;
		}
		if (!r.strays().isEmpty()) // Only strays left, and they couldn't be taken down
			say(Component.literal(r.strays().size() + " block" + (r.strays().size() == 1 ? "" : "s") + " of the build stand where the schematic has nothing and I couldn't take "
					+ (r.strays().size() == 1 ? "it" : "them") + " down: " + strayList(r) + ".").withStyle(ChatFormatting.YELLOW));
		stop("Stopped with " + r.remainingBlocks() + " blocks left. Press Start in the menu to try again.");
	}

	/** "Spruce Stairs at x y z, ..." (at most 6). */
	private static String strayList(MaterialReport r) {
		StringBuilder sb = new StringBuilder();
		int i = 0;
		for (MaterialReport.Pending b : r.strays()) {
			if (i++ >= 6) {
				sb.append(", ...");
				break;
			}
			sb.append(i == 1 ? "" : ", ").append(b.state().getBlock().getName().getString()).append(" at ").append(BlockPlacer.fmt(b.pos()));
		}
		return sb.toString();
	}

	/**
	 * Hands the build to Baritone's builder ({@code buildOpenLitematic(index)}), after stocking the
	 * hotbar (creative), preparing tools for wrong blocks, and applying the build profile.
	 */
	private static void beginBaritone(LocalPlayer player, MaterialReport r) {
		int index = placement == null ? -1 : PlacementReader.indexOf(placement);
		if (index < 0) {
			stop("That placement disappeared. Pick it again in the menu.");
			return;
		}
		if (CreativeSupply.active())
			CreativeSupply.stockHotbar(upcomingItems(r));
		// Right tools for any wrong blocks Baritone has to break, plus the ground it digs through on the
		// way (dirt, stone, wood): Baritone only uses tools on the hotbar (it dug dirt with a pickaxe).
		List<net.minecraft.world.level.block.state.BlockState> toBreak = new ArrayList<>(r.breakStates());
		toBreak.add(net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState());
		if (net.travelboy.minestructor.compat.Inv.has(player.getInventory(), st -> st.is(net.minecraft.tags.ItemTags.PICKAXES)))
			toBreak.add(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()); // (no "wrong tool" warning without one)
		toBreak.add(net.minecraft.world.level.block.Blocks.OAK_LOG.defaultBlockState());
		ToolManager.prepareFor(toBreak);
		BaritoneProfile.apply(r.multiPartBlocks(), accessBuilt);
		builder().buildOpenLitematic(index);
		buildLoop.reset();
		stillAnchor = null;
		stillTicks = 0;
		state = State.BUILDING;
		ticksSinceRecount = 0;
		lastHealth = player.getHealth();
	}

	/** Hands a batch of blocks to {@link BlockPlacer} and enters PLACING. */
	private static void startPlacer(LocalPlayer player, MaterialReport r, List<MaterialReport.Pending> blocks, String what) {
		baritone().getPathingBehavior().cancelEverything();
		BaritoneProfile.apply(r.multiPartBlocks(), accessBuilt);
		retryWait = 0;
		// Doors, gates and trapdoors get their final open/closed click only once nothing else is left.
		boolean onlyToggles = true;
		for (MaterialReport.Pending b : r.pendingRegular())
			if (!BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.onlyToggleLeft(player.level(), b))
				onlyToggles = false;
		for (MaterialReport.Pending b : r.pendingSpecials())
			if (!BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.onlyToggleLeft(player.level(), b))
				onlyToggles = false;
		BlockPlacer.setDeferToggles(!onlyToggles);
		BlockPlacer.start(blocks, what, false, true);
		state = State.PLACING;
		lastHealth = player.getHealth();
		// The plural goes on the noun, before any note in brackets: "special blocks (bed, door, torch...)"
		int note = what.indexOf(" (");
		String label = blocks.size() == 1 ? what : note < 0 ? what + "s" : what.substring(0, note) + "s" + what.substring(note);
		say(Component.literal("Placing " + blocks.size() + " " + label + " myself.").withStyle(ChatFormatting.AQUA));
	}

	/** The blocks at the lowest unfinished height (plus one), so lower ones can support upper ones. */
	/**
	 * (feature request: "an extremely robust way for our mod to do the stairs instead of
	 * Baritone"): the special blocks (stairs, slabs, trapdoors, logs on their side, doors, torches...)
	 * whose layer Baritone has finished: every regular block still to place is higher up. They used to
	 * wait for the very end of the build, by when walls and roof often hid every face to click (and a
	 * staircase that isn't there yet is no way up for Baritone either). Placing them right after their
	 * layer gives the neighbours to click against and an open view from above. A spot tried this way
	 * is tried again only after the build has gained 16 blocks ({@link #inLayerTried}), so a stair that
	 * can't go in yet doesn't stop Baritone over and over.
	 */
	private static List<MaterialReport.Pending> dueSpecials(LocalPlayer player, MaterialReport r) {
		if (r.pendingSpecials().isEmpty())
			return List.of();
		int minRegular = Integer.MAX_VALUE;
		for (MaterialReport.Pending b : r.pendingRegular())
			if (!BlockPlacer.isGivenUp(b.pos()) && !BlockPlacer.isParked(b.pos()))
				minRegular = Math.min(minRegular, b.pos().getY());
		if (minRegular == Integer.MAX_VALUE)
			return List.of(); // no regular blocks left: the specials step after Baritone handles them all
		List<MaterialReport.Pending> due = new ArrayList<>();
		for (MaterialReport.Pending b : r.pendingSpecials()) {
			if (b.pos().getY() >= minRegular || BlockPlacer.isGivenUp(b.pos()) || BlockPlacer.isParked(b.pos()))
				continue;
			// (log watch: "Placing 271 stairs, slabs and other turned blocks in their layer myself", then 9 minutes
			// of climbing up for each one, placing it and dropping back down): the ones the build planner takes (
			// stairs, slabs, logs) are left to it; it plans where to stand for each, the right way round (BuildSolver's
			// look rules), and walks along the roof from one to the next. This pass keeps the rest (fences, panes, torches).
			if (BotConfig.planBuilds && !MultiBlocks.isMultiPart(b.state()) && BuildRunner.plannable(player.level(), b) && !stalledSpecials.contains(b.pos()))
				continue;
			Integer at = inLayerTried.get(b.pos());
			if (at != null && r.placedCorrectly() < at + 16)
				continue;
			// (test feedback: "you see that message, placing 2 stairs, placing 1 stair? nothing happened when it said
			// that, it was just standing there"): right after a planned section, the report is from before it, so the
			// stairs the planner had just put in were handed to the placer, which found them done: two empty rounds, a few
			// seconds and two messages each time. What's already right in the world isn't due.
			if (PlacementPlanner.plannedMatch(player.level().getBlockState(b.pos()), b.state()))
				continue;
			due.add(b);
		}
		return placeable(player, due);
	}

	/**
	 * (test feedback: "do you see how it just decided to go and run around to the other side to place stairs, even
	 * though there were stairs right there that it could place"; step log: -54 -48 -1, then -52 -48 11, then back to
	 * -50 -47 0): the in-layer pass handed the placer every due stair of the whole build, which it orders by height
	 * first, so the lowest ones anywhere came before the one next to it a block higher. Now one 8x8 section at a time:
	 * the one it's in (or last worked), else the nearest; the next round takes the next nearest.
	 */
	private static List<MaterialReport.Pending> nearestSection(LocalPlayer player, List<MaterialReport.Pending> blocks) {
		if (blocks.isEmpty())
			return blocks;
		Map<Long, List<MaterialReport.Pending>> bySection = new LinkedHashMap<>();
		for (MaterialReport.Pending b : blocks)
			bySection.computeIfAbsent(BlockPlacer.sectionOf(b.pos()), k -> new ArrayList<>()).add(b);
		net.minecraft.core.BlockPos feet = player.blockPosition();
		long best = Long.MIN_VALUE;
		double bestD = Double.MAX_VALUE;
		for (Map.Entry<Long, List<MaterialReport.Pending>> e : bySection.entrySet()) {
			double d = Double.MAX_VALUE;
			for (MaterialReport.Pending b : e.getValue())
				d = Math.min(d, b.pos().distSqr(feet));
			if (e.getKey() == currentSection)
				d = -1;
			if (d < bestD) {
				bestD = d;
				best = e.getKey();
			}
		}
		return bySection.get(best);
	}

	/** Remembers when these were tried in their layer (the build's placed count then). */
	private static void markInLayerTried(List<MaterialReport.Pending> due, MaterialReport r) {
		for (MaterialReport.Pending b : due)
			inLayerTried.put(b.pos(), r.placedCorrectly());
	}

	/** The build the in-layer memory belongs to. */
	private static String lastBuildKey = "";

	/** Special blocks tried in their layer, with the build's placed count at the time. */
	private static final Map<net.minecraft.core.BlockPos, Integer> inLayerTried = new HashMap<>();

	/**
	 * (test feedback: "it's placing blocks that aren't connected and crazy far away from each other;
	 * get one section complete before moving on"): of these blocks, the placeable ones of a single
	 * section ({@link BlockPlacer#sectionOf}, 8 x 8 columns). Sections with blocks in the lowest layer
	 * always come first (ground up); among them, the section worked last is kept while it has
	 * anything placeable, otherwise the nearest one. Empty if none has anything placeable.
	 */
	private static List<MaterialReport.Pending> sectionBatch(LocalPlayer player, List<MaterialReport.Pending> blocks) {
		Map<Long, List<MaterialReport.Pending>> bySection = new LinkedHashMap<>();
		for (MaterialReport.Pending b : blocks)
			bySection.computeIfAbsent(BlockPlacer.sectionOf(b.pos()), k -> new ArrayList<>()).add(b);
		List<Long> order = new ArrayList<>(bySection.keySet());
		net.minecraft.core.BlockPos feet = player.blockPosition();
		Map<Long, Double> dist = new HashMap<>();
		int globalMin = Integer.MAX_VALUE;
		for (MaterialReport.Pending b : blocks)
			globalMin = Math.min(globalMin, b.pos().getY());
		for (Map.Entry<Long, List<MaterialReport.Pending>> e : bySection.entrySet()) {
			double d = Double.MAX_VALUE;
			int minY = Integer.MAX_VALUE;
			for (MaterialReport.Pending b : e.getValue()) {
				d = Math.min(d, b.pos().distSqr(feet));
				minY = Math.min(minY, b.pos().getY());
			}
			// (ground up): sections with blocks in the lowest layer come first, always; among those,
			// stick with the current section, else the nearest.
			dist.put(e.getKey(), (minY - globalMin) * 1e12 + (e.getKey() == currentSection ? -1 : d));
		}
		order.sort(java.util.Comparator.comparingDouble(dist::get));
		for (long sec : order) {
			List<MaterialReport.Pending> p = placeable(player, bySection.get(sec));
			if (!p.isEmpty()) {
				currentSection = sec;
				return p;
			}
		}
		return List.of();
	}

	/** Notices Baritone circling during a build round. */
	private static final LoopWatch buildLoop = new LoopWatch();

	/** The last decision came straight back from a storage trip. */
	private static boolean justRestocked = false;

	/** The section the placer is working through. */
	private static long currentSection = Long.MIN_VALUE;

	private static List<MaterialReport.Pending> lowestLayer(List<MaterialReport.Pending> blocks) {
		int minY = Integer.MAX_VALUE;
		for (MaterialReport.Pending b : blocks)
			minY = Math.min(minY, b.pos().getY());
		List<MaterialReport.Pending> out = new ArrayList<>();
		for (MaterialReport.Pending b : blocks)
			if (b.pos().getY() <= minY + 1)
				out.add(b);
		return out;
	}

	/** Items for the lowest few unfinished layers, most-used first (what Baritone needs on the hotbar soon). */
	private static List<Item> upcomingItems(MaterialReport r) {
		int minY = Integer.MAX_VALUE;
		for (MaterialReport.Pending b : r.pendingRegular())
			minY = Math.min(minY, b.pos().getY());
		Map<Item, Integer> counts = new HashMap<>();
		for (MaterialReport.Pending b : r.pendingRegular())
			if (b.pos().getY() <= minY + 2)
				counts.merge(b.item(), 1, Integer::sum);
		List<Item> items = new ArrayList<>(counts.keySet());
		items.sort((a, b) -> Integer.compare(counts.get(b), counts.get(a)));
		return items;
	}

	/** The blocks we can place right now: not given up, and the item is available (or creative). */
	private static List<MaterialReport.Pending> placeable(LocalPlayer player, List<MaterialReport.Pending> blocks) {
		Map<Item, Integer> have = new HashMap<>(PlacementReader.inventoryCounts(player));
		List<MaterialReport.Pending> out = new ArrayList<>();
		// (test feedback: "what's with the stripped oak log messages when it started"): with fewer items than
		// blocks, the items went to the blocks in list order. Two stripped logs went to the upper two of a stack of three
		// (-50 -48 17 and -50 -47 17), which can't go in before the bottom one (a standing log is clicked onto the block
		// under it): "no legit way", and the bottom one got none. The lowest blocks get the items first now.
		List<MaterialReport.Pending> bottomUp = new ArrayList<>(blocks);
		bottomUp.sort(java.util.Comparator.comparingInt(b -> b.pos().getY()));
		for (MaterialReport.Pending b : bottomUp) {
			if (BlockPlacer.isGivenUp(b.pos()))
				continue;
			if (BlockPlacer.onlyToggleLeft(player.level(), b)) {
				out.add(b); // Already there, only needs a click: no item needed
				continue;
			}
			// (test feedback: "it says it has nothing to attach to yet; it shouldn't even be on the list of stuff to
			// build if there's nothing to attach it to"): a block that couldn't stay put right now (a wall torch whose wall
			// isn't built, a lantern, a button, a carpet with nothing under it) isn't handed out until what it hangs on is
			// in. It used to go to the placer every round, fail ("has nothing to attach to yet"), and come back.
			if (!b.state().canSurvive(player.level(), b.pos()))
				continue;
			if (CreativeSupply.active()) {
				out.add(b);
				continue;
			}
			// One item per block: 117 dirt spots with 5 dirt carried are 5 placeable blocks, not 117
			// ("No Dirt in your inventory" for the rest).
			int n = have.getOrDefault(b.item(), 0);
			if (n > 0) {
				have.put(b.item(), n - 1);
				out.add(b);
			}
		}
		return out;
	}

	/** What the inventory and the storage chests together still can't cover. */
	private static Map<Item, Integer> shortfall(LocalPlayer player, MaterialReport r) {
		Map<Item, Integer> have = PlacementReader.inventoryCounts(player);
		Map<Item, Integer> out = new LinkedHashMap<>();
		for (Map.Entry<Item, Integer> e : r.needed().entrySet()) {
			int s = e.getValue() - have.getOrDefault(e.getKey(), 0) - ConstructionStorage.knownTotal(e.getKey());
			if (s > 0)
				out.put(e.getKey(), s);
		}
		return out;
	}

	/** Prints the preflight shortfall (up to 10 items) with need/have/chest counts. */
	private static void reportShortfall(LocalPlayer player, MaterialReport r, Map<Item, Integer> shortfall) {
		Map<Item, Integer> have = PlacementReader.inventoryCounts(player);
		say(Component.literal("Not enough materials to finish \"" + r.placementName() + "\"" + (ConstructionStorage.count() > 0 ? ", even with your storage chests" : "") + ":")
				.withStyle(ChatFormatting.RED));
		int shown = 0;
		for (Map.Entry<Item, Integer> e : shortfall.entrySet()) {
			if (shown++ >= 10) {
				say(Component.literal("  …and " + (shortfall.size() - 10) + " more.").withStyle(ChatFormatting.GRAY));
				break;
			}
			Item item = e.getKey();
			say(Component.literal("  short " + e.getValue() + " × " + MaterialReport.itemName(item) + "  (need " + r.needed().get(item) + ", have "
					+ have.getOrDefault(item, 0) + (ConstructionStorage.count() > 0 ? ", chests " + ConstructionStorage.knownTotal(item) : "") + ")").withStyle(ChatFormatting.WHITE));
		}
	}

	/** Empty hotbar + main inventory slots (a restock trip needs at least 3). */
	private static int freeSlots(LocalPlayer player) {
		int n = 0;
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (player.getInventory().getItem(i).isEmpty())
				n++;
		return n;
	}

	/** True if no materials are missing (always true in creative). */
	private static boolean hasEverything(MaterialReport r) {
		return CreativeSupply.active() || r.hasEverything();
	}

	/** No progress for several rounds: pause as "Stuck" and list what's left. */
	private static void giveUp(MaterialReport r) {
		BaritoneProfile.restore();
		enterPause(State.PAUSED, "Stuck");
		say(Component.literal("I'm stuck with " + r.remainingBlocks() + " block" + (r.remainingBlocks() == 1 ? "" : "s") + " left.").withStyle(ChatFormatting.YELLOW));
		printStuck(r, 6);
		if (!projectRound)
			say(Component.literal("Check the messages above, place those by hand or clear what's in the way, then press Resume in the menu.").withStyle(ChatFormatting.GRAY));
	}

	/** Out of materials (and the chests don't have them): pause until the player restocks. */
	private static void waitForMaterials(MaterialReport r) {
		if (waitingFor.isEmpty())
			waitingFor = ProjectController.nextLayersNeed(r, 1);
		BaritoneProfile.restore();
		enterPause(State.WAITING_MATERIALS, "Out of materials");
		if (projectRound)
			return; // the project gathers them; no list needed
		say(Component.literal("I've run out of materials" + (ConstructionStorage.count() > 0 ? ", and the storage chests don't have them either." : ".")).withStyle(ChatFormatting.YELLOW));
		printMissing(r, 8);
		say(Component.literal("Restock (or add chests in the menu), then press Resume.").withStyle(ChatFormatting.GRAY));
	}

	/** Ticks to wait before retrying after a placer round placed nothing (40, 80, 120). */
	private static int retryWait = 0;
	/** Problems printed last round, so identical repeats aren't spammed into chat. */
	private static List<String> lastProblems = List.of();

	/** Prints how many blocks the placer placed and its problems (max 6 lines, deduplicated). */
	private static void reportPlacerResults() {
		int placed = BlockPlacer.placedCount();
		if (placed > 0)
			say(Component.literal("Placed " + placed + " block" + (placed == 1 ? "" : "s") + ".").withStyle(ChatFormatting.GREEN));
		List<String> problems = BlockPlacer.problems();
		if (placed == 0 && problems.equals(lastProblems))
			return; // same problems as last round: don't repeat them in chat
		lastProblems = List.copyOf(problems);
		for (int i = 0; i < problems.size() && i < 6; i++)
			say(Component.literal(problems.get(i)).withStyle(ChatFormatting.YELLOW));
		if (problems.size() > 6)
			say(Component.literal("…and " + (problems.size() - 6) + " more problems.").withStyle(ChatFormatting.GRAY));
	}

	/**
	 * (user, 12:10: "why doesnt it walk up the internal staircase"; the latest plan's world: the stair well full of
	 * the bot's own climbing dirt, 718 tracked dirt blocks round the build; with them gone, the upper floor (192 spots) is
	 * walkable from the ground, with them the planner had it build 12-14 block pillars from the ground to the roof): the
	 * climbing dirt only came down at the very end. Now, once 20 or more tracked dirt blocks stand in the build's box below
	 * its lowest open layer (finished floors: they hold nothing up any more), the build stops for the cleanup of just those
	 * (the end-of-build cleanup, limited to them), then goes on. At most every 20 minutes.
	 * Widened to all of its dirt in the build's box that no block still to place touches; every 10 minutes, from 30.
	 */
	private static boolean midCleaning = false;
	private static long midCleanAt = 0;

	/**
	 * (log watch, 16:27-16:31: 7 blocks to go, none of them placeable (a door Baritone won't place, wool floating
	 * in the air with nothing round it in the schematic either, a log boxed in, two blocks with no spot it can walk to),
	 * the build held 10 minutes and retried, round after round, with ~360 blocks of climbing dirt still standing: the
	 * end-of-build cleanup only comes once every block is in): with 12 or fewer blocks to go and nothing placed for 10
	 * minutes, the cleanup takes all of its dirt in the build (not only the dirt far from open work, and without the
	 * 3-minute cap), and says which blocks are left for the player.
	 */
	private static int progressPlaced = -1; // the lowest count of blocks to go seen
	private static long progressAt = 0;
	private static boolean endgameCleaning = false;
	private static long endgameSaidAt = 0;
	private static final int ENDGAME_LEFT = 12;
	private static final long ENDGAME_STUCK_MS = 10 * 60_000L;

	private static boolean endgameStuck(MaterialReport r) {
		long now = System.currentTimeMillis();
		// (log watch, 16:34-16:52: never fired: the count goes 6 -> 7 -> 6 as Baritone's rounds see a door half, and every
		// change restarted the clock.) Progress is a new lowest count of blocks to go, nothing else.
		if (progressAt == 0 || progressPlaced < 0 || r.remainingBlocks() < progressPlaced) {
			boolean toggling = progressAt != 0 && finalTogglesTried != null && placement != null && finalTogglesTried.equals(buildKey(placement));
			progressPlaced = r.remainingBlocks();
			if (!toggling)
				progressAt = now; // The last open/closed round's doors don't start the 30 minutes again
		}
		return r.remainingBlocks() > 0 && r.remainingBlocks() <= ENDGAME_LEFT && now - progressAt >= ENDGAME_STUCK_MS;
	}

	/**
	 * (user, 18:56: "how do we move it into a success state when its done and its just doing nothing now", then
	 * "but keep it from doing that too early"): the house built but for 4-6 blocks it can't place (a door Baritone won't
	 * place, wool floating in mid-air in the schematic, two blocks with nowhere to stand), its climbing dirt down, and the
	 * project holding and retrying the build every 3 minutes for good. Once every way it has is used up, the build counts
	 * as finished with those blocks left for the player: the usual end (the last cleanup, "finished", the project done and
	 * resting), with the blocks and where they are said in chat. Not early, all of these:
	 * <ul>
	 * <li>12 or fewer blocks to go, and no new lowest count for 30 minutes (the progress clock: three times the
	 *       end cleanup's 10);</li>
	 * <li>an end cleanup has finished since, and it, or the last one, took nothing more down (or nothing's
	 *       left to take down);</li>
	 * <li>no wrong block it could still break (every one it saw has had its two tries).</li>
	 * </ul>
	 * The project counts it done the same way ({@link #doneWithLeftovers}); in memory only, so after a restart it waits
	 * the 30 minutes again.
	 */
	private static final long FINISH_STUCK_MS = 30 * 60_000L;
	/** The build whose last open/closed round has run before calling it finished. */
	private static @Nullable String finalTogglesTried;
	private static @Nullable String acceptedKey;
	private static int acceptedLeft = -1;

	/** The build was called finished with up to {@link #acceptedLeft} blocks left for the player. */
	static boolean doneWithLeftovers(@Nullable MaterialReport r, @Nullable SchematicPlacement p) {
		return r != null && p != null && acceptedKey != null && acceptedKey.equals(buildKey(p)) && r.remainingBlocks() <= acceptedLeft;
	}

	private static boolean finishWithLeftovers(MaterialReport r) {
		long now = System.currentTimeMillis();
		if (placement == null || now - progressAt < FINISH_STUCK_MS || r.remainingBlocks() > ENDGAME_LEFT)
			return false;
		if (endgameLastRemoved < 0 || endgameRanAt < progressAt)
			return false; // no end cleanup has finished since the last block went in
		if (endgameLastRemoved > 0 && !Scaffold.leftovers().isEmpty())
			return false; // the last one still took dirt down and there's more: the next one first
		for (net.minecraft.core.BlockPos p : wrongSince.keySet())
			if (wrongTries.getOrDefault(p, 0) < 2)
				return false; // a wrong block it can still break
		// (user, 21:09: "i think those few blocks it couldnt place were trapdoors that werent in the right state?";
		// the logs: of the 6 it listed, both doors were in the house (it opened them on its way at 12:44, 16:18 and 18:32)
		// and the two trapdoors at y -58 too (it opened its neighbours on the way at 09:19): all open where the schematic
		// has them shut, or the other way round. keeps doors open while building (the way in and out) and sets every
		// door, gate and trapdoor to the schematic's state in one last round, but only once nothing else at all is left, and
		// with a block it can never place still pending (wool floating in mid-air in the schematic) that round never came;
		// Baritone, seeing doors in the wrong state, kept asking for new ones ("missing materials for spruce_door")): before
		// calling the build finished, the blocks that are only open/closed wrong get that last round now, once.
		if (finalTogglesTried == null || !finalTogglesTried.equals(buildKey(placement))) {
			LocalPlayer player = Minecraft.getInstance().player;
			if (player != null) {
				List<MaterialReport.Pending> toggles = new ArrayList<>();
				for (MaterialReport.Pending b : r.pendingRegular())
					if (BlockPlacer.onlyToggleLeft(player.level(), b))
						toggles.add(b);
				for (MaterialReport.Pending b : r.pendingSpecials())
					if (BlockPlacer.onlyToggleLeft(player.level(), b))
						toggles.add(b);
				finalTogglesTried = buildKey(placement);
				if (!toggles.isEmpty()) {
					Journal.log("build", "before finishing: {} door{}/trapdoor{} only open or shut wrong: setting them as the schematic has them", toggles.size(),
							toggles.size() == 1 ? "" : "s", toggles.size() == 1 ? "" : "s");
					baritone().getPathingBehavior().cancelEverything();
					BaritoneProfile.apply(r.multiPartBlocks(), accessBuilt);
					BlockPlacer.setDeferToggles(false); // the schematic's open/closed, not the walking state
					BlockPlacer.start(toggles, "door and trapdoor", false, true);
					state = State.PLACING;
					say(Component.literal("Opening and shutting " + toggles.size() + " door" + (toggles.size() == 1 ? "" : "s") + " and trapdoor" + (toggles.size() == 1 ? "" : "s")
							+ " the way the schematic has them.").withStyle(ChatFormatting.AQUA));
					return true;
				}
			}
		}
		acceptedKey = buildKey(placement);
		acceptedLeft = Math.min(ENDGAME_LEFT, r.remainingBlocks() + 2); // (the count goes up and down by a door half)
		StringBuilder where = new StringBuilder();
		List<MaterialReport.Pending> left = new ArrayList<>(r.pendingRegular());
		left.addAll(r.pendingSpecials());
		for (int i = 0; i < left.size() && i < 8; i++)
			where.append(i == 0 ? "" : ", ").append(MaterialReport.itemName(left.get(i).item())).append(" at ").append(BlockPlacer.fmt(left.get(i).pos()));
		Journal.log("build", "finished with {} left for the player (nothing placed for {} min, end cleanup done): {}", r.remainingBlocks(),
				(now - progressAt) / 60_000L, where);
		say(Component.literal("The build is done except " + r.remainingBlocks() + " block" + (r.remainingBlocks() == 1 ? "" : "s")
				+ " I have no way to place (nothing to stand on or click against, or Baritone won't place it): " + where + (left.size() > 8 ? ", ..." : "")
				+ ". Please place " + (r.remainingBlocks() == 1 ? "it" : "those") + " by hand.").withStyle(ChatFormatting.YELLOW));
		completeOrClean();
		return true;
	}

	/** When the last end cleanup started, and how many blocks it took down. */
	private static long endgameRanAt = 0;
	private static int endgameLastRemoved = -1;

	private static boolean startMidCleanup(LocalPlayer player, MaterialReport r) {
		boolean endgame = endgameStuck(r);
		// (log watch, 18:26: "all 3 climbing dirt blocks come down now", "done: 0 removed", every 2 s): what's left
		// can't be reached; after an end cleanup that took nothing down, the next one waits 10 minutes.
		if (endgame && endgameLastRemoved == 0 && System.currentTimeMillis() - endgameRanAt < 10 * 60_000L)
			return false;
		if (!BotConfig.cleanupScaffold || creative || placement == null || (!endgame && System.currentTimeMillis() - midCleanAt < MID_CLEAN_EVERY_MS))
			return false;
		fi.dy.masa.litematica.selection.Box box = PlacementReader.enclosingBox(placement);
		if (box == null || box.getPos1() == null || box.getPos2() == null)
			return false;
		// (user, 12:19-12:20: "its using too much dirt, and not removing any ... all the internal dirt just seems
		// unnecessary"): not only the finished floors: any of its dirt inside the build's box that no block still to place
		// touches has done its job (a temporary support whose block is in, the stub of a pillar), so it comes down too.
		java.util.Set<net.minecraft.core.BlockPos> pending = new java.util.HashSet<>();
		for (MaterialReport.Pending b : r.pendingRegular())
			pending.add(b.pos());
		for (MaterialReport.Pending b : r.pendingSpecials())
			pending.add(b.pos());
		int x0 = Math.min(box.getPos1().getX(), box.getPos2().getX()), x1 = Math.max(box.getPos1().getX(), box.getPos2().getX());
		int z0 = Math.min(box.getPos1().getZ(), box.getPos2().getZ()), z1 = Math.max(box.getPos1().getZ(), box.getPos2().getZ());
		// (log watch, 14:31-14:52: before each cleanup 295, 351, 411 such blocks although each took 34-71 down: up on
		// the roof it took down the dirt it was still climbing on, and put it back): only dirt with nothing still to place
		// within 3 blocks comes down; the dirt round the work still going on (the way up to it, the user's "staircase to a
		// working area") stays until that work is done.
		java.util.function.Predicate<net.minecraft.core.BlockPos> only = p -> {
			if (endgame)
				return true; // Stuck at the very end: all of it; (log watch, 18:02: 273 in the build's box, 636
								// tracked): the pillars and steps round the walls too, as the end-of-build cleanup takes them
			if (p.getX() < x0 || p.getX() > x1 || p.getZ() < z0 || p.getZ() > z1)
				return false;
			for (int dx = -MID_CLEAN_CLEAR; dx <= MID_CLEAN_CLEAR; dx++)
				for (int dy = -MID_CLEAN_CLEAR; dy <= MID_CLEAN_CLEAR; dy++)
					for (int dz = -MID_CLEAN_CLEAR; dz <= MID_CLEAN_CLEAR; dz++)
						if (pending.contains(p.offset(dx, dy, dz)))
							return false; // work still going on near it
			return true;
		};
		if (endgame && placement != null)
			Scaffold.adoptStrays(placement); // Its dirt that fell off the list (as at the end of a build)
		Scaffold.cleanOnly(only);
		int n = Scaffold.leftovers().size();
		if (n < (endgame ? 1 : MID_CLEAN_MIN)) {
			if (endgame)
				Journal.log("build", "stuck at the end, but no climbing dirt of its own left in the build ({} tracked)", Scaffold.trackedCount());
			Scaffold.cleanOnly(null);
			return false;
		}
		midCleanAt = System.currentTimeMillis();
		if (endgame) {
			Journal.log("build", "stuck at the end ({} to go, nothing placed for {} min): all {} climbing dirt blocks in the build come down now",
					r.remainingBlocks(), (System.currentTimeMillis() - progressAt) / 60_000L, n);
			say(Component.literal("Nothing more I can place (" + r.remainingBlocks() + " block" + (r.remainingBlocks() == 1 ? "" : "s") + " left), so I'm taking down all my climbing dirt now.").withStyle(ChatFormatting.AQUA));
			printStuck(r, 8);
		} else
			Journal.log("build", "mid-build cleanup: {} climbing dirt blocks in the build that nothing still to place needs", n);
		baritone().getPathingBehavior().cancelEverything();
		BuildRunner.cancel();
		Scaffold.startCleanup();
		if (!Scaffold.isCleaning()) {
			if (endgame)
				Journal.log("build", "stuck at the end: the cleanup of {} dirt blocks didn't start", n);
			Scaffold.cleanOnly(null);
			return false;
		}
		midCleaning = true;
		endgameCleaning = endgame; // No 3-minute cap
		if (endgame)
			endgameRanAt = System.currentTimeMillis();
		state = State.CLEANING;
		if (!endgame)
			say(Component.literal("Taking down " + n + " climbing dirt blocks that have done their job.").withStyle(ChatFormatting.AQUA));
		return true;
	}

	/**
	 * (log watch, 15:59-16:10: stuck at 16-18 to go with "the plan is empty", 11 stripped oak logs wanted since
	 * noon and every stripped-log spot solid in the world): wrong blocks where the build wants another one (a plain log
	 * where the stripped one belongs, a log lying the wrong way, a block of dirt in a build spot) are never planned (the spot
	 * isn't empty) and only Baritone's builder would break them. Once such a block has stood there for 2 minutes, the
	 * cleanup takes it down (Scaffold.breakAlso) and the build puts the right one in. Not two-part blocks (doors, beds: the
	 * placer's) or a block of the right kind in another state (a stair's shape, a trapdoor open or shut: breaking those
	 * fixes nothing), and at most twice per spot.
	 */
	private static final Map<net.minecraft.core.BlockPos, Long> wrongSince = new HashMap<>();
	private static final Map<net.minecraft.core.BlockPos, Integer> wrongTries = new HashMap<>();
	private static long wrongBreakAt = 0, wrongKeepMid = 0;
	private static boolean wrongBreaking = false;
	private static final long WRONG_STAND_MS = 2 * 60_000L, WRONG_EVERY_MS = 2 * 60_000L;
	/** How long a stray stands before it's taken down. */
	private static final long STRAY_STAND_MS = 0L; // (22:20, first run: with 3 s the first round found nothing due and stopped)

	/** Strays the build still means to take down (not yet tried twice). */
	static boolean straysToTakeDown(MaterialReport r) {
		for (MaterialReport.Pending b : r.strays())
			if (wrongTries.getOrDefault(b.pos(), 0) < 2)
				return true;
		return false;
	}

	private static boolean startWrongBreak(LocalPlayer player, MaterialReport r) {
		if (!BotConfig.cleanupScaffold || creative || placement == null)
			return false;
		long now = System.currentTimeMillis();
		net.minecraft.world.level.Level level = player.level();
		java.util.Set<net.minecraft.core.BlockPos> seen = new java.util.HashSet<>();
		java.util.Set<net.minecraft.core.BlockPos> due = new java.util.LinkedHashSet<>();
		StringBuilder what = new StringBuilder();
		boolean anyStray = false;
		List<MaterialReport.Pending> all = new ArrayList<>(r.pendingRegular());
		all.addAll(r.pendingSpecials());
		for (MaterialReport.Pending b : all) {
			// (the big house's last doors: in the house, but the hinge on the other side from the schematic's, so
			// never counted done and never fixed; Baritone wanted new ones): doors too (breaking either half takes the
			// whole door), and a block of the right kind turned or halved wrong (a trapdoor on the top half, a stair the
			// wrong way); only open/closed (the door toggles) and what the world sets by itself (a stair's shape, fence
			// connections) never count as wrong. Beds and the like still don't.
			boolean door = b.state().getBlock() instanceof net.minecraft.world.level.block.DoorBlock;
			if (MultiBlocks.isMultiPart(b.state()) && !door)
				continue;
			net.minecraft.world.level.block.state.BlockState w = level.getBlockState(b.pos());
			if (w.canBeReplaced() || w.isAir())
				continue;
			if (!Scaffold.stillWrong(level, b.pos(), w, b.state())) // Two single chests where a double belongs count too
				continue;
			net.minecraft.core.BlockPos p = b.pos().immutable();
			seen.add(p);
			long since = wrongSince.computeIfAbsent(p, k -> now);
			if (now - since >= WRONG_STAND_MS && wrongTries.getOrDefault(p, 0) < 2) {
				due.add(p);
				if (due.size() <= 12)
					what.append(due.size() == 1 ? "" : ", ").append(w.getBlock().getName().getString()).append(" for ")
							.append(b.state().getBlock().getName().getString()).append(" at ").append(BlockPlacer.fmt(p));
			}
		}
		// Strays (a block of the build where the schematic has nothing): due after STRAY_STAND_MS, not 2 minutes
		// (nothing still to place ever goes there, so it isn't one on its way to becoming right). Twice per spot at most.
		for (MaterialReport.Pending b : r.strays()) {
			net.minecraft.world.level.block.state.BlockState w = level.getBlockState(b.pos());
			if (w.isAir() || w.canBeReplaced() || w.getBlock() != b.state().getBlock())
				continue;
			net.minecraft.core.BlockPos p = b.pos().immutable();
			seen.add(p);
			long since = wrongSince.computeIfAbsent(p, k -> now);
			if (now - since >= STRAY_STAND_MS && wrongTries.getOrDefault(p, 0) < 2) {
				due.add(p);
				anyStray = true;
				if (due.size() <= 12)
					what.append(due.size() == 1 ? "" : ", ").append(w.getBlock().getName().getString()).append(" where nothing belongs at ").append(BlockPlacer.fmt(p));
			}
		}
		wrongSince.keySet().retainAll(seen);
		if (due.isEmpty() || (now - wrongBreakAt < WRONG_EVERY_MS && !anyStray))
			return false;
		wrongBreakAt = now;
		for (net.minecraft.core.BlockPos p : due)
			wrongTries.merge(p, 1, Integer::sum);
		Journal.log("build", "{} wrong block{} in the build: taking {} down first: {}{}", due.size(), due.size() == 1 ? "" : "s",
				due.size() == 1 ? "it" : "them", what, due.size() > 12 ? ", ..." : "");
		baritone().getPathingBehavior().cancelEverything();
		BuildRunner.cancel();
		Scaffold.cleanOnly(p -> false); // just these, not the climbing dirt
		Scaffold.breakAlso(due);
		Scaffold.startCleanup();
		if (!Scaffold.isCleaning()) {
			Scaffold.cleanOnly(null);
			Scaffold.breakAlso(null);
			return false;
		}
		wrongKeepMid = midCleanAt;
		midCleanAt = now; // the 3-minute cap (and back to building after it)
		midCleaning = true;
		wrongBreaking = true;
		state = State.CLEANING;
		say(Component.literal("Taking down " + due.size() + " wrong block" + (due.size() == 1 ? "" : "s") + " in the build, to put the right ones in.").withStyle(ChatFormatting.AQUA));
		return true;
	}

	/** How often, and from how many blocks, the mid-build cleanup runs. */
	private static final long MID_CLEAN_EVERY_MS = 10 * 60_000L;
	private static final int MID_CLEAN_MIN = 30;
	/** Dirt this close (blocks, each way) to a block still to place stays. */
	private static final int MID_CLEAN_CLEAR = 3;
	/** The longest a mid-build cleanup runs. */
	private static final long MID_CLEAN_MAX_MS = 3 * 60_000L;

	/**
	 * The torches still to place (standing or on a wall), from the last count. The runner puts one in from where it
	 * stands when it's in reach (BuildRunner.startExtra).
	 */
	static List<MaterialReport.Pending> torchesToPlace() {
		MaterialReport r = report;
		if (r == null)
			return List.of();
		List<MaterialReport.Pending> out = new ArrayList<>();
		for (MaterialReport.Pending b : r.pendingSpecials())
			if (b.state().getBlock() instanceof net.minecraft.world.level.block.TorchBlock)
				out.add(b);
		for (MaterialReport.Pending b : r.pendingRegular())
			if (b.state().getBlock() instanceof net.minecraft.world.level.block.TorchBlock)
				out.add(b);
		return out;
	}

	/** The build is done: remove scaffolding if any was used, then finish. */
	private static void completeOrClean() {
		BlockPlacer.cancel();
		BuildRunner.cancel();
		ownBuild = false;
		FinishJob.cancel();
		midCleaning = false; // The end-of-build cleanup takes all of it
		endgameCleaning = false;
		Scaffold.cleanOnly(null);
		Scaffold.breakAlso(null);
		wrongBreaking = false;
		if (BotConfig.cleanupScaffold && placement != null && !creative)
			Scaffold.adoptStrays(placement); // Climbing dirt that was never tracked comes down too
		if (BotConfig.cleanupScaffold && Scaffold.hasLeftovers()) {
			baritone().getPathingBehavior().cancelEverything();
			Scaffold.startCleanup();
			if (Scaffold.isCleaning()) {
				state = State.CLEANING;
				say(Component.literal("Build complete. Removing the scaffolding.").withStyle(ChatFormatting.AQUA));
				return;
			}
		}
		finish();
	}

	/** The build is finished: stop everything and hand control straight back to the player. */
	private static void finish() {
		midCleaning = false;
		endgameCleaning = false;
		Scaffold.cleanOnly(null);
		Scaffold.breakAlso(null);
		wrongBreaking = false;
		// Forgotten only after a last look round with everything loaded finds nothing (it was forgotten with
		// ~20 untracked blocks still standing, so the next start said the project was done).
		if (report != null && report.isComplete() && placement != null && Scaffold.areaLoaded(placement) && Scaffold.adoptStrays(placement) == 0
				&& !Scaffold.hasLeftovers())
			Scaffold.forgetBuild(); // built and cleaned up: its scaffolding list isn't needed any more
		FoodManager.cancel();
		BlockPlacer.cancel();
		BuildRunner.cancel();
		ownBuild = false;
		BlockPlacer.clearSupports(); // The build is done; nothing depends on its dirt any more
		Scaffold.clearProtection();
		FinishJob.cancel();
		RestockTrip.cancel();
		Scaffold.cancelCleanup();
		if (ChestSelector.isActive())
			ChestSelector.setActive(false);
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		BaritoneProfile.restore();
		if (placement != null)
			try {
				BuildAudit.log(placement, "build finished");
			} catch (RuntimeException e) {
				net.travelboy.minestructor.MinestructorMod.LOGGER.warn("Minestructor audit failed", e);
			}
		state = State.DONE;
		doneAt = System.currentTimeMillis();
		String name = report != null ? report.placementName() : "the schematic";
		if (report != null && report.isComplete() && placement != null)
			BuildHistory.finished(buildKey(placement)); // For the drop-down in the Construction tab
		placement = null;
		pauseReason = null;
		if (Scaffold.removedCount() > 0)
			say(Component.literal("Removed " + Scaffold.removedCount() + " scaffold block" + (Scaffold.removedCount() == 1 ? "" : "s") + ".").withStyle(ChatFormatting.GRAY));
		boolean wasProject = projectRound;
		endProjectRound();
		if (wasProject)
			return; // ProjectController announces the finished project (the audit ran before placement was cleared)
		long secs = elapsedMillis() / 1000;
		say(Component.literal("Finished building \"" + name + "\" in " + (secs / 60) + "m " + (secs % 60) + "s" + (RestockTrip.tripCount() > 0 ? " (" + RestockTrip.tripCount()
				+ " storage trip" + (RestockTrip.tripCount() == 1 ? "" : "s") + ")" : "") + ". Minestructor has stopped; you're in control.").withStyle(ChatFormatting.GREEN));
	}

	/** Re-analyses the placement being built (keeps the old report if analysis isn't possible). */
	/**
	 * An item was skipped (or put back) on the Materials page: the build's count follows at once, and a running
	 * Baritone build round restarts with the new skip list (Baritone reads its settings when a build starts).
	 */
	static void onSkipsChanged() {
		recount();
		if (state == State.BUILDING && placement != null && report != null) {
			LocalPlayer player = Minecraft.getInstance().player;
			if (player != null) {
				baritone().getPathingBehavior().cancelEverything();
				decideNext(false);
			}
		}
	}

	private static void recount() {
		if (placement == null)
			return;
		MaterialReport r = PlacementReader.analyze(placement);
		if (r != null) {
			report = r;
			BaritoneProfile.setBuildBlocks(r); // Don't dig through the build's own blocks
		}
	}

	// ------------------------------------------------------------------ helpers

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}

	private static IBuilderProcess builder() {
		return baritone().getBuilderProcess();
	}

	/** Tells the player why there's nothing to build (no placements, or several and none picked). */
	private static void explainNoPlacement() {
		if (placements().isEmpty())
			say(Component.literal("No schematic is placed. Load one in Litematica first (M → Load Schematics).").withStyle(ChatFormatting.RED));
		else
			say(Component.literal("Pick which placement to build in the Minestructor menu (B).").withStyle(ChatFormatting.RED));
	}

	/** Prints a material report summary in chat. */
	private static void printReport(MaterialReport r, int maxLines) {
		say(Component.literal("\"" + r.placementName() + "\": " + r.placedCorrectly() + "/" + r.totalBlocks() + " blocks placed, " + r.remainingBlocks() + " to go.")
				.withStyle(ChatFormatting.AQUA));
		if (!r.pendingSpecials().isEmpty())
			say(Component.literal(r.pendingSpecials().size() + " of those are beds, doors or tall plants (placed by Minestructor).").withStyle(ChatFormatting.GRAY));
		if (r.wrongBlocks() > 0)
			say(Component.literal(r.wrongBlocks() + " positions have the wrong block and will be broken first.").withStyle(ChatFormatting.GRAY));
		if (creative) {
			say(Component.literal("Creative mode: materials come from the creative menu.").withStyle(ChatFormatting.GREEN));
		} else if (r.hasEverything()) {
			say(Component.literal("You have every material needed.").withStyle(ChatFormatting.GREEN));
		} else {
			printMissing(r, maxLines);
		}
	}

	private static void printMissing(MaterialReport r, int maxLines) {
		List<Map.Entry<Item, Integer>> list = r.missingSorted();
		say(Component.literal("Missing (" + r.missingItemCount() + " items):").withStyle(ChatFormatting.YELLOW));
		printItems(list, maxLines);
	}

	private static void printStuck(MaterialReport r, int maxLines) {
		List<Map.Entry<Item, Integer>> list = new ArrayList<>(r.needed().entrySet());
		if (list.isEmpty())
			return;
		say(Component.literal("Blocks still to place:").withStyle(ChatFormatting.YELLOW));
		printItems(list, maxLines);
	}

	private static void printItems(List<Map.Entry<Item, Integer>> list, int maxLines) {
		int shown = 0;
		for (Map.Entry<Item, Integer> e : list) {
			if (shown++ >= maxLines) {
				say(Component.literal("  …and " + (list.size() - maxLines) + " more.").withStyle(ChatFormatting.GRAY));
				break;
			}
			say(Component.literal("  " + e.getValue() + " × " + MaterialReport.itemName(e.getKey())).withStyle(ChatFormatting.WHITE));
		}
	}

	/**
	 * Prints a "[Minestructor]" message in the player's chat. Client-only (never sent to the
	 * server, so nobody else sees it). Used by every subsystem.
	 */
	static void say(Component message) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui == null)
			return;
		MutableComponent line = Component.literal("[Minestructor] ").withStyle(ChatFormatting.GOLD).append(message);
		mc.gui.getChat().addMessage(line);
	}
}
