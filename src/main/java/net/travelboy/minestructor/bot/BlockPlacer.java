package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Minestructor's own legit block placer: walks to a good spot, turns smoothly onto a visible block
 * face, right-clicks with the right item selected, and checks the result.
 *
 * <h2>Why it exists</h2>
 * Baritone's builder places blocks quickly but can't handle everything a schematic contains:
 * two-part blocks (beds, doors, tall plants), blocks whose orientation depends on exactly where
 * and from which direction you click (stairs, slabs, sideways logs, trapdoors, wall torches), and
 * placements that need a high vantage point. It also tends to "look" instantly. BlockPlacer is
 * used by {@link BuildController} for those "special" blocks and for the planned access stairs,
 * and by the survival jobs for single placements (torches in mines, farm replanting helpers).
 *
 * <h2>Usage</h2>
 * Static, single-instance. {@link #start} queues a batch of {@link MaterialReport.Pending}
 * (position + wanted state + item). {@link #tick()} is called every client tick by the owner
 * while {@link #isActive()}. Results are read from {@link #placedCount()} and {@link #problems()}
 * (human-readable lines that end up in the sidebar / chat).
 *
 * <h2>Per-block state machine ({@link Step})</h2>
 * <ol>
 *   <li><b>NEXT</b>: take the next block. Skip it if already correct or given up; report it if the
 *       item isn't in the inventory; clear its space with Baritone ({@code clearArea}) if
 *       something solid is in the way; defer it if placing it now would seal a still-empty
 *       neighbour in on all six sides (that neighbour goes first); then plan.</li>
 *   <li><b>Planning</b> ({@link #makePlans}): {@link PlacementPlanner#plan} returns candidate
 *       (stand position, click face, hit point) plans that produce the exact wanted state, sorted
 *       by cost. Clicks that previously produced a wrong result are filtered out. If no plan
 *       exists: a block floating with nothing to attach to gets a temporary dirt support (once), and
 * so does a block that still has no way after waiting (a roof row of stairs touching
 *       only each other, a top-half stair over a floor); the support goes where a click on it gives
 *       the wanted state ({@link PlacementPlanner#canPlaceAgainst});
 *       otherwise it is deferred until some other block has been placed (its support may come
 *       later in the batch); otherwise it is reported.</li>
 *   <li><b>CLEARING</b>: Baritone clears the block's space (both halves of a multi-part block),
 *       with the right tool prepared by {@link ToolManager}. Timeout 1200 ticks.</li>
 * <li><b>WALKING</b>: The shared {@link CarefulMover} (the cleanup's careful walking): a way to the spot
 *       worked out on the cleanup planner's map and walked as waypoints with no sprinting, ladders by hand, then
 *       crouched until it stops sliding; a spot on a {@code scaffoldHeight} pillar is reached by walking onto the
 *       pillar's foot and building the pillar by hand (centred, looking down, jump and place), not by Baritone. When
 *       arrived, verify the placement still works from
 *       where we actually ended up ({@link PlacementPlanner#rotationFromHere}); if not, try the
 *       next plan.</li>
 *   <li><b>TURNING</b>: smooth turn onto the exact hit point. Finishes only when the turn is done
 *       AND the player has stopped sliding, so the aim is exact at click time.</li>
 *   <li><b>PLACING</b>: hold the view for 3 ticks (so the server has the final rotation), then
 *       {@code useItemOn}. If the crosshair ray ({@code player.pick}) hits the planned block and face
 *       within 0.35 blocks of the planned point, that real hit is used, so the click is exactly
 * where the player is looking. Before clicking, the game's own placement code is asked
 *       ({@link PlacementPlanner#wouldPlace}) with the rotation the player has right now and that
 *       real hit; if the block wouldn't come out exactly right (a stair turned or upside down, a slab
 *       in the wrong half) it re-aims (twice), then tries the other plans, then re-plans. It never
 *       clicks a placement it knows is wrong.</li>
 *   <li><b>VERIFY</b>: wait for the server's block update. Correct state: done (and doors are opened
 *       or closed to match via TURN_TOGGLE / VERIFY_TOGGLE). Wrong block/state: {@link #wrongResult}
 *       breaks it and tries a different face once, then gives up on that position for the rest of
 *       the build (never loops). Nothing appeared after 20 ticks: re-plan once, then report.</li>
 *   <li><b>COOLDOWN</b>: {@link BotConfig#placeDelayTicks} between blocks.</li>
 * </ol>
 *
 * <h2>Ordering</h2>
 * Unless {@code keepOrder} is set (access stairs must be placed in order), the batch is sorted
 * bottom-up (so blocks have support), then most-enclosed first (so pockets are filled before
 * their neighbours wall them in), then nearest first.
 *
 * <h2>Memory across batches</h2>
 * {@link #mistakes}, {@link #givenUp} and {@link #badClicks} persist across batches of one build
 * and are cleared by {@link #resetBuild()} when a new build starts.
 *
 * <h2>Porting notes</h2>
 * Relies on {@code MultiPlayerGameMode#useItemOn}, {@code Entity#pick}, {@code Level#clip} with
 * {@code ClipContext}, block-state properties (DOUBLE_BLOCK_HALF, BED_PART, OPEN) and
 * Litematica's {@code SchematicWorldHandler.getSchematicWorld()} for the finished-build view.
 */
public final class BlockPlacer {
	/** The phases of placing one block; see the class comment. */
	private enum Step {
		NEXT, CLEARING, HAND_CLEAR, REMOVE, WALKING, OPEN_WAY, TOGGLE_WALK, HOP, NUDGE, TURNING, PLACING, VERIFY, TURN_TOGGLE, VERIFY_TOGGLE, COOLDOWN
	}

	/** Where to right-click a door to open/close it to match the schematic. */
	private static @Nullable BlockHitResult toggleHit;

	/** True while a batch is being worked on. */
	private static boolean active = false;
	/** Name used in status text ("block", "access stair block", "torch"...). */
	private static String label = "block";
	/** Whether plans may require building dirt pillars to reach a high block. */
	private static boolean allowPillars = true;
	/** Size of the current batch (for progress display). */
	private static int batchSize = 0;
	/** Blocks still to do in this batch, in order. Deferred blocks are re-added to the back. */
	private static final Deque<MaterialReport.Pending> queue = new ArrayDeque<>();
	/** Positions still to be filled in this batch (used to avoid sealing gaps). */
	private static final Set<BlockPos> pendingSet = new java.util.HashSet<>();
	/** How many blocks had been placed when this block was last put off (so we only retry after progress). */
	private static final Map<BlockPos, Integer> deferredAt = new HashMap<>();
	/** Blocks sent to the back because every plan would box the bot in, and the placed count then. */
	private static final Map<BlockPos, Integer> trapDeferredAt = new HashMap<>();
	/** Ticks waited for the crouch to let go before a door/trapdoor click. */
	private static int toggleWaits = 0;
	/** Blocks that already got a temporary dirt support. */
	private static final Set<BlockPos> supportTried = new java.util.HashSet<>();
	/**
	 * Temporary dirt (supports and bridges) -> the block it was put down for. Kept from batch to batch until that
	 * block is in (or given up or parked), and published to {@link Scaffold#protect} so Baritone never breaks it on the way.
	 */
	private static final Map<BlockPos, BlockPos> supportFor = new HashMap<>();

	/** Forgets supports no longer needed (their block is in, given up or parked, or the dirt is gone) and publishes the rest. */
	private static void refreshSupports(Level level) {
		supportFor.entrySet().removeIf(e -> givenUp.contains(e.getValue()) || isParked(e.getValue()) || !level.getBlockState(e.getValue()).canBeReplaced()
				|| (level.getBlockState(e.getKey()).isAir() && !queuedAt(e.getKey())));
		Scaffold.protect("placer", supportFor.keySet());
	}

	/** True if dirt for this spot is still waiting in the queue (or being placed). */
	private static boolean queuedAt(BlockPos p) {
		if (current != null && current.pos().equals(p))
			return true;
		for (MaterialReport.Pending b : queue)
			if (b.pos().equals(p))
				return true;
		return false;
	}

	/**
	 * (log watch: "no legit way" for two stacked stripped logs while the one under them never came up): what's
	 * on each side of a block, in the world and in the schematic, so the log shows what it's waiting for.
	 */
	private static String aroundDiag(Level level, BlockPos p) {
		var sw = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		StringBuilder sb = new StringBuilder();
		for (Direction d : Direction.values()) {
			BlockPos n = p.relative(d);
			String want = sw == null ? "?" : sw.getBlockState(n).getBlock().getName().getString();
			sb.append(d.getName()).append('=').append(level.getBlockState(n).getBlock().getName().getString()).append(" (wants ").append(want)
					.append(givenUp.contains(n) ? ", given up" : isParked(n) ? ", parked" : "").append(") ");
		}
		return sb.toString().trim();
	}

	/** Forgets every support (a new round, the build stopped or finished). */
	static void clearSupports() {
		supportFor.clear();
		Scaffold.protect("placer", List.of());
	}

	private static void recordSupports(BlockPos target, java.util.Collection<BlockPos> dirt) {
		for (BlockPos d : dirt)
			supportFor.put(d.immutable(), target.immutable());
		Scaffold.protect("placer", supportFor.keySet());
	}
	/** Total "fill the inner gap first" reorderings this batch; capped (500) so reordering can't loop. */
	private static int sealSwaps = 0;
	/** How many times each position came out wrong this build (2 = give up). */
	private static final Map<BlockPos, Integer> mistakes = new HashMap<>();
	/** Positions given up on this build; they are skipped and reported instead of retried. */
	private static final Set<BlockPos> givenUp = new java.util.HashSet<>();
	/**
	 * Spots with "no legit way" to place them, and how often that was found. From the second
	 * time on they're parked for {@link #PARK_MILLIS} ({@link #parkedUntil}), so they stop holding the
	 * build's lowest layer back (the blocks around them may give them a face later).
	 */
	private static final Map<BlockPos, Integer> noWay = new HashMap<>();
	private static final Map<BlockPos, Long> parkedUntil = new HashMap<>();
	private static final long PARK_MILLIS = 10 * 60_000L;
	/** How often each spot has been parked this build. */
	private static final Map<BlockPos, Integer> parks = new HashMap<>();

	/**
	 * (log watch: a spruce trapdoor at 5 -35 21 with no click from anywhere, tried round after round from 03:29 to
	 * 05:37: parked for 10 minutes after two "no legit way", then both tries again, each a one-block section, a plan that
	 * found nothing, a walk down and the placer, about 30 s; roughly 1 minute in every 10 in the endgame): a spot that has
	 * been parked before is parked again at its first failure after coming back, and for longer each time (10, 20, then
	 * 30 minutes at most), so a block that can't go in yet stops costing a minute every ten; it still comes back within
	 * half an hour (the blocks around it may give it a face by then).
	 */
	private static void noteNoWay(BlockPos pos) {
		int n = noWay.merge(pos, 1, Integer::sum);
		int before = parks.getOrDefault(pos, 0);
		if (n >= 2 || before > 0) {
			int k = parks.merge(pos, 1, Integer::sum);
			long ms = Math.min(3, k) * PARK_MILLIS;
			parkedUntil.put(pos.immutable(), System.currentTimeMillis() + ms);
			Journal.log("placer", "parked {} for {} min (time {}): no way to place it yet", fmt(pos), ms / 60_000L, k);
		}
	}
	/** "target:clickPos:face" keys of clicks that produced a wrong result; never repeated. */
	private static final Set<String> badClicks = new java.util.HashSet<>();
	/** How often each block was put off for sealing a neighbour (max 2 each, to avoid ping-pong). */
	private static final Map<BlockPos, Integer> sealSkips = new HashMap<>();
	/** How often a block was put back in the queue behind / in front of the hopper it depends on (at most twice). */
	private static final Map<BlockPos, Integer> depSwaps = new HashMap<>();
	/** The block being worked on, or null between blocks. */
	private static MaterialReport.@Nullable Pending current;
	private static Step step = Step.NEXT;
	private static int timer = 0;
	/** Re-plan attempts for the current block after nothing appeared. */
	private static int attempts = 0;
	/** Re-plans because the world changed under a plan (its own budget, so VERIFY's retries keep theirs). */
	private static int worldReplans = 0;
	/** Re-aims before this block's click because the last check said it would come out wrong (max 2). */
	private static int reaims = 0;
	/** This batch needed dirt (to climb or bridge) and there was none. */
	private static boolean outOfDirt = false;

	/** True if the last batch needed dirt to climb or bridge and had none. */
	public static boolean ranOutOfDirt() {
		return outOfDirt;
	}

	/** True while this class holds movement or sneak keys down; always released afterwards. */
	private static boolean keysHeld = false;
	/**
	 * Build blocks taken out (this build) to make room for a stair or other turned block, and how
	 * many were taken out for each target. A block is never taken out twice and a target gets at most
	 * two, so this can't loop; stairs and other turned blocks are never taken out at all.
	 */
	private static final Set<BlockPos> removedForAccess = new java.util.HashSet<>();
	private static final Map<BlockPos, Integer> removalsFor = new HashMap<>();
	/** The build block being taken out right now (REMOVE step). */
	private static @Nullable BlockPos removing;
	/** Ticks in a row the shimmy has been on the spot, in the right pose and still. */
	private static int settled = 0;
	/** Whether the current block's space has already been cleared once (to avoid break/place loops). */
	private static boolean clearedOnce = false;

	/** Candidate placements for the current block (best first) and which one is being tried. */
	private static List<PlacementPlanner.Plan> plans = new ArrayList<>();
	private static int planIndex = 0;
	private static PlacementPlanner.@Nullable Plan plan;
	private static final SmoothLook look = new SmoothLook();

	/** Blocks placed successfully this batch; also used as a "progress happened" counter for deferrals. */
	private static int placed = 0;
	/** Ticks spent waiting to be still on the ground before a click. */
	private static int unsettled = 0;
	/** Human-readable problems from this batch (shown by the owner). */
	private static final List<String> problems = new ArrayList<>();

	private BlockPlacer() {
	}

	/** True while a batch is in progress. */
	public static boolean isActive() {
		return active;
	}

	/** Blocks placed successfully in the current/last batch. */
	public static int placedCount() {
		return placed;
	}

	/** Problems reported in the current/last batch (live list; copy it if you keep it). */
	public static List<String> problems() {
		return problems;
	}

	/** Blocks left in this batch, including the one in progress. */
	public static int remaining() {
		return queue.size() + (current != null ? 1 : 0);
	}

	/** Number of blocks the current batch started with. */
	public static int batchSize() {
		return batchSize;
	}

	/**
	 * Starts placing a batch of blocks, replacing any batch in progress.
	 *
	 * @param blocks    the blocks to place (position, exact wanted state, item to use)
	 * @param what      name for messages, e.g. "block", "access stair block", "torch"
	 * @param keepOrder place in exactly the given order (access stairs); otherwise bottom-up, most
	 *                  enclosed first, then nearest
	 * @param pillarsOk whether the bot may build dirt pillars to reach a block
	 */
	public static void start(List<MaterialReport.Pending> blocks, String what, boolean keepOrder, boolean pillarsOk) {
		StepLog.placerFlush(placed); // The count starts again below
		LocalPlayer player = Minecraft.getInstance().player;
		Level level = Minecraft.getInstance().level;
		queue.clear();
		pendingSet.clear();
		deferredAt.clear();
		trapDeferredAt.clear();
		supportTried.clear();
		outOfDirt = false;
		halfTried.clear();
		topTried.clear();
		stagedHalf.clear();
		bridgeTried.clear();
		sealSkips.clear();
		depSwaps.clear();
		sealSwaps = 0;
		problems.clear();
		placed = 0;
		label = what;
		allowPillars = pillarsOk;
		List<MaterialReport.Pending> list = new ArrayList<>(blocks);
		for (MaterialReport.Pending b : list)
			pendingSet.add(b.pos());
		if (!keepOrder && level != null) {
			// Order of operations: bottom-up (so blocks have support), then the most boxed-in blocks first
			// (before their neighbours close them in), then nearest first.
			BlockPos feet = player != null ? player.blockPosition() : BlockPos.ZERO;
			Map<BlockPos, Integer> enclosure = new HashMap<>();
			for (MaterialReport.Pending b : list)
				enclosure.put(b.pos(), enclosure(level, b.pos()));
			list.sort(Comparator.<MaterialReport.Pending>comparingInt(b -> b.pos().getY())
					.thenComparing(Comparator.<MaterialReport.Pending>comparingInt(b -> enclosure.get(b.pos())).reversed())
					.thenComparingDouble(b -> b.pos().distSqr(feet)));
			list = inRows(list, feet, enclosure);
		}
		queue.addAll(list);
		batchSize = list.size();
		current = null;
		step = Step.NEXT;
		active = !queue.isEmpty();
	}

	/**
	 * (test feedback: "it's like it's picking random blocks; can't it go through the blocks that are
	 * next to each other and do them in a row or bunch?"): within each layer, the blocks are put in a
	 * walking order: start with the block nearest the player (the most boxed-in one on a tie) and always
	 * go on to the nearest block not done yet, which is the next one along the row when there is one.
	 * The next layer carries on from where the last one ended. Fewer long walks back and forth, and each
	 * new block has its neighbour from a moment ago to be placed against. (Blocks that would wall a gap in
	 * are still swapped forward at placing time, see {@link #sealedBy}.)
	 */
	private static List<MaterialReport.Pending> inRows(List<MaterialReport.Pending> sorted, BlockPos start, Map<BlockPos, Integer> enclosure) {
		// (test feedback: "get one section complete before moving on to the next") + ("make
		// sure it's still building from the ground up; you don't start a castle at the top"): strictly layer
		// by layer, bottom first; inside a layer, section by section ({@link #SECTION} x {@link #SECTION}
		// columns): start in the section nearest to where the last block went, finish that section's part of
		// the layer in walking order, then the nearest section with blocks left. The next layer
		// starts from where the last one ended. ({@code sorted} is already bottom-up.)
		List<MaterialReport.Pending> out = new ArrayList<>(sorted.size());
		BlockPos at = start;
		int i = 0;
		while (i < sorted.size()) {
			int y = sorted.get(i).pos().getY();
			List<MaterialReport.Pending> remaining = new ArrayList<>();
			while (i < sorted.size() && sorted.get(i).pos().getY() == y)
				remaining.add(sorted.get(i++));
			while (!remaining.isEmpty()) {
				MaterialReport.Pending near = null;
				double nearD = Double.MAX_VALUE;
				for (MaterialReport.Pending b : remaining) {
					double d = b.pos().distSqr(at);
					if (d < nearD) {
						nearD = d;
						near = b;
					}
				}
				long sec = sectionOf(near.pos());
				List<MaterialReport.Pending> layer = new ArrayList<>();
				for (java.util.Iterator<MaterialReport.Pending> it = remaining.iterator(); it.hasNext();) {
					MaterialReport.Pending b = it.next();
					if (sectionOf(b.pos()) == sec) {
						layer.add(b);
						it.remove();
					}
				}
				while (!layer.isEmpty()) {
					MaterialReport.Pending best = null;
					double bestD = Double.MAX_VALUE;
					for (MaterialReport.Pending b : layer) {
						double dx = b.pos().getX() - at.getX(), dz = b.pos().getZ() - at.getZ();
						// Horizontal distance; a block in the same row as the last one (dx or dz 0) wins ties.
						double d = dx * dx + dz * dz + ((dx == 0 || dz == 0) ? 0 : 0.01) - enclosure.getOrDefault(b.pos(), 0) * 0.001;
						if (d < bestD) {
							bestD = d;
							best = b;
						}
					}
					layer.remove(best);
					out.add(best);
					at = best.pos();
				}
			}
		}
		return out;
	}

	/** Width of a build section in blocks. */
	static final int SECTION = 8;

	/** The section (an 8 x 8 column of the world, any height) a position belongs to. */
	static long sectionOf(BlockPos p) {
		return ((long) Math.floorDiv(p.getX(), SECTION) << 32) ^ (Math.floorDiv(p.getZ(), SECTION) & 0xFFFFFFFFL);
	}

	/** Notices the walk to a stand spot going round in circles. */
	private static final LoopWatch walkLoop = new LoopWatch();

	/** While true, doors/gates/trapdoors aren't clicked open or closed (set by BuildController per round). */
	private static boolean deferToggles = true;
	/** The open/closed state the current toggle is for, when it isn't the schematic's (null = the schematic's). */
	private static @Nullable Boolean toggleTarget = null;

	/** Doors and fence gates a player opens by hand (open = the state to walk through them in). */
	private static boolean walkOpen(BlockState s) {
		return Doors.toggleable(s) && !(s.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock) && s.hasProperty(BlockStateProperties.OPEN);
	}

	static void setDeferToggles(boolean defer) {
		deferToggles = defer;
	}

	/** True if the block at {@code b} is its door/gate/trapdoor, right in every way except open/closed. */
	static boolean onlyToggleLeft(Level level, MaterialReport.Pending b) {
		return onlyOpenWrong(level, b);
	}

	/** Stops the batch immediately (cancels Baritone if we were using it). Mistake memory is kept. */
	public static void cancel() {
		StepLog.placerFlush(placed);
		Scaffold.clearingNow(List.of());
		Unstick.cancel();
		if (active) {
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		}
		active = false;
		queue.clear();
		current = null;
		step = Step.NEXT;
		releaseKeys();
		if (mover.busy()) {
			mover.cancel();
			Minecraft.getInstance().options.keyShift.setDown(false);
		}
		BaritoneProfile.allowBuildBreaks(false);
	}

	/** What the placer is doing right now, for the sidebar ("Walking to place oak stairs at ..."). */
	public static String activity() {
		if (current == null)
			return "Choosing the next " + label;
		String what = name(current) + " at " + fmt(current.pos());
		return switch (step) {
			case CLEARING -> "Clearing space for " + what;
			case REMOVE -> "Taking out a block in the way of " + what + " (it goes back after)";
			case OPEN_WAY -> "Opening a door in the way to " + what;
			case TOGGLE_WALK -> "Walking to the " + what + " to open or close it";
			case WALKING -> plan != null && plan.scaffoldHeight() > 0 ? "Climbing up to place " + what : "Walking to place " + what;
			case TURNING, PLACING -> "Placing " + what;
			case VERIFY, VERIFY_TOGGLE -> "Checking " + what;
			default -> "Working on " + what;
		};
	}

	// ------------------------------------------------------------------ tick

	/** Advances the current block's state machine by one tick. Call every tick while active. */
	public static void tick() {
		if (!active)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || mc.gameMode == null) {
			cancel();
			return;
		}
		// Build blocks may only be broken while deliberately clearing or taking out a blocker.
		BaritoneProfile.allowBuildBreaks(step == Step.CLEARING || step == Step.REMOVE);
		// Stuck where it can't walk out of: get out first.
		if (Unstick.busy()) {
			if (Unstick.tick(player))
				return;
			step = Step.NEXT;
			if (current != null)
				queue.addFirst(current);
			current = null;
		} else if (step == Step.NEXT && Unstick.trapped()) {
			Unstick.start(player);
			return;
		}
		MaterialReport.Pending cur = current; // Where each block's time goes
		StepLog.placerTick(cur == null ? null : cur.pos(), cur == null ? "" : MaterialReport.itemName(cur.item()), label, step.name(), placed);
		switch (step) {
			case NEXT -> next(player, level);
			case CLEARING -> clearing(player, level);
			case HAND_CLEAR -> handClearTick(Minecraft.getInstance(), player, level);
			case REMOVE -> removeTick(player, level);
			case WALKING -> walking(player, level);
			case NUDGE -> nudge(player, level);
			case HOP -> hop(player, level);
			case OPEN_WAY -> {
				// Turn smoothly onto the closed door/gate in the way, right-click it, then walk on.
				if (timer == 0) {
					if (!look.step(player))
						return;
					look.hold(player);
					// Never crouched with a block in the hand (that puts the block against the door): let go, a tick later
					if (wayHit != null && !ClickGuard.toggle(mc, player, wayHit, "placer") && Doors.toggleable(level.getBlockState(wayHit.getBlockPos())) && ++toggleWaits < 10)
						return;
					toggleWaits = 0;
					if (wayHit != null && ClickGuard.toggle(mc, player, wayHit, "placer")) {
						InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, wayHit);
						if (r.consumesAction())
							player.swing(InteractionHand.MAIN_HAND);
					}
				}
				if (++timer >= 6) {
					if (plan != null && current != null)
						walkTo(plan);
					else
						step = Step.NEXT;
				}
			}
			case TOGGLE_WALK -> {
				timer++;
				if (DoorAssist.busy())
					return; // Getting through another door on the way
				if (baritone().getCustomGoalProcess().isActive() && timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				startToggle(player, level);
			}
			case TURNING -> {
				// Finish the turn only once we've stopped sliding, so the aim stays exactly on the spot.
				// : "still" alone could wait forever when something keeps nudging the
				// player (flowing water, ice, an entity pushing). After 40 ticks on target we place anyway;
				// PLACING re-checks the crosshair against the planned face before clicking.
				boolean done = look.step(player);
				boolean still = player.getDeltaMovement().horizontalDistanceSqr() < 0.0004;
				if (done && (still || ++timer > 40)) {
					step = Step.PLACING;
					timer = 0;
				}
			}
			case PLACING -> placing(mc, player, level);
			case VERIFY -> verify(mc, player, level);
			case TURN_TOGGLE -> {
				if (look.step(player)) {
					look.hold(player);
					// The bot crouches to place; a crouched right-click with a trapdoor in the hand put a second trapdoor
					// against the first instead of opening it. Let go of the crouch and click a tick later.
					if (toggleHit != null && !ClickGuard.toggle(mc, player, toggleHit, "placer") && Doors.toggleable(level.getBlockState(toggleHit.getBlockPos()))
							&& ++toggleWaits < 10)
						return;
					toggleWaits = 0;
					if (toggleHit != null && ClickGuard.toggle(mc, player, toggleHit, "placer")) {
						InteractionResult r = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, toggleHit);
						if (r.consumesAction())
							player.swing(InteractionHand.MAIN_HAND);
					}
					step = Step.VERIFY_TOGGLE;
					timer = 0;
				}
			}
			case VERIFY_TOGGLE -> verifyToggle(level);
			case COOLDOWN -> {
				if (++timer >= BotConfig.placeDelayTicks)
					step = Step.NEXT;
			}
		}
	}

	/** NEXT step: picks the next block and decides whether to skip, clear, defer or plan it. */
	private static void next(LocalPlayer player, Level level) {
		releaseKeys();
		refreshSupports(level);
		current = queue.poll();
		if (current == null) {
			active = false;
			return;
		}
		attempts = 0;
		handClearTried = false;
		worldReplans = 0;
		reaims = 0;
		doorsOpened = 0;
		toggleWalked = false;
		clearedOnce = false;
		if (givenUp.contains(current.pos())) {
			current = null;
			step = Step.NEXT;
			return;
		}
		if (isDone(level, current)) {
			step = Step.NEXT;
			return;
		}
		// A door, gate or trapdoor that's right except open/closed gets a right-click, never a
		// "clear the space" (Baritone may not break doors in project mode: it used to wait a minute and fail).
		if (onlyOpenWrong(level, current)) {
			// (test feedback: "it just closed a door that it needed to walk through, then got stuck; why didn't
			// it know it was already open"): doors, gates and trapdoors are set open/closed only at the very end of
			// the build. Until then one that's just open or closed wrong is left as it is (an open door is the way
			// in and out); the last round of the build clicks them all right.
			if (deferToggles) {
				// (feedback: "it should know what state to have them in so it can walk through them"): during
				// the build a door or fence gate is kept OPEN, the state you walk through; a closed one gets opened.
				// Trapdoors are left as they are (open or flat, either can be the way through). The final round sets
				// every one to the schematic's state.
				if (walkOpen(level.getBlockState(current.pos())) && !level.getBlockState(current.pos()).getValue(BlockStateProperties.OPEN)) {
					toggleTarget = true;
					startToggle(player, level);
					return;
				}
				current = null;
				step = Step.NEXT;
				return;
			}
			toggleTarget = null;
			startToggle(player, level);
			return;
		}
		// A double slab goes in as two slabs. Empty spot: place one half first (bottom, or top if
		// the bottom can't be placed), then this again, which then clicks the second slab onto the first.
		if (wantsDouble(current.state()) && level.getBlockState(current.pos()).canBeReplaced() && !level.getBlockState(current.pos()).is(current.state().getBlock())) {
			net.minecraft.world.level.block.state.properties.SlabType half = halfTried.contains(current.pos())
					? net.minecraft.world.level.block.state.properties.SlabType.TOP : net.minecraft.world.level.block.state.properties.SlabType.BOTTOM;
			if (halfTried.contains(current.pos()) && topTried.contains(current.pos())) {
				// both halves tried: plan the double directly (reports it if nothing works)
			} else {
				if (half == net.minecraft.world.level.block.state.properties.SlabType.BOTTOM)
					halfTried.add(current.pos());
				else
					topTried.add(current.pos());
				queue.addFirst(current);
				queue.addFirst(new MaterialReport.Pending(current.pos(), current.state().setValue(BlockStateProperties.SLAB_TYPE, half), current.item()));
				stagedHalf.add(current.pos());
				current = null;
				step = Step.NEXT;
				return;
			}
		}
		if (!haveItem(player, current.item())) {
			problem("No " + name(current) + " in your inventory for " + fmt(current.pos()));
			current = null;
			step = Step.NEXT;
			return;
		}
		// (user, 21:19: "it broke blocks that it needed to have there in order to place hoppers against them"): a
		// hopper points into the block it's clicked against. With that block's spot empty and something still to go there
		// (a chest, a furnace), that block goes first; if it isn't in this round, the hopper waits for a later one (not
		// "no legit way", not parked). A wrong block standing there (dirt where the chest goes) is something to click: the
		// hopper goes in against it now.
		if (ChestPairs.waiting(level, current.pos(), current.state())) {
			BlockPos dep = ChestPairs.waitFor(level, current.pos(), current.state()); // Or the hopper under it
			int n = depSwaps.getOrDefault(current.pos(), 0);
			MaterialReport.Pending first = dep != null && n < 2 ? removeFromQueue(dep) : null;
			if (first != null) {
				depSwaps.put(current.pos(), n + 1);
				queue.addFirst(current);
				queue.addFirst(first);
			} else
				Journal.log("placer", "{} at {} waits for the block at {} to go in first", name(current), fmt(current.pos()), dep == null ? "?" : fmt(dep));
			current = null;
			step = Step.NEXT;
			return;
		}
		if (obstructed(level, current)) {
			// Before this spot is cleared, a hopper that points into it goes in against what stands here now (dug
			// out first, the hopper had nothing to be clicked against when this block then couldn't go in).
			MaterialReport.Pending dependent = dependentInQueue(level, current.pos());
			int n = depSwaps.getOrDefault(current.pos(), 0);
			if (dependent != null && n < 2) {
				depSwaps.put(current.pos(), n + 1);
				removeFromQueue(dependent.pos());
				queue.addFirst(current);
				queue.addFirst(dependent);
				current = null;
				step = Step.NEXT;
				return;
			}
			startClearing(current);
			return;
		}
		// Never seal a gap: if placing this would box in a spot that still needs filling, fill that spot first.
		BlockPos sealed = sealedBy(level, current.pos());
		int swaps = sealSkips.getOrDefault(current.pos(), 0);
		if (sealed != null && swaps < 2 && sealSwaps < 500) {
			sealSwaps++;
			sealSkips.put(current.pos(), swaps + 1);
			MaterialReport.Pending inner = removeFromQueue(sealed);
			queue.addFirst(current);
			if (inner != null)
				queue.addFirst(inner);
			current = null;
			step = Step.NEXT;
			return;
		}
		makePlans(player, level);
	}

	/**
	 * Plans the current block. Scaffold height is only allowed when pillars are allowed AND dirt is
	 * available. Standing far away costs more when access stairs exist (weight 8 vs 2) so the bot
	 * prefers to use the stairs instead of pillaring. See the class comment for the no-plan fallbacks.
	 */
	private static void makePlans(LocalPlayer player, Level level) {
		if (current == null)
			return;
		int scaffold = allowPillars ? Scaffold.available(player) : 0;
		double weight = BuildController.hasAccessStairs() ? 8.0 : 2.0;
		plans = new ArrayList<>(PlacementPlanner.plan(level, player, current.pos(), current.state(), current.item(), avoid(current), scaffold, weight));
		BlockPos target = current.pos();
		plans.removeIf(pl -> badClicks.contains(clickKey(target, pl.click()))); // don't repeat a click that went wrong
		// The spots the route map can walk to first (a pillar plan by its foot), in the planner's order otherwise;
		// spots it can't reach stay at the back (the map can be wrong: a pane to hop onto) instead of being tried first.
		// Not when the build planner's spot (where the bot already is) has a plan: that one goes first anyway, and
		// the check copies the area round the bot and searches it, for every block of a planned section.
		BlockPos hinted = standHint;
		boolean hintWorks = hinted != null && plans.stream().anyMatch(pl -> pl.scaffoldHeight() == 0 && pl.stand().distManhattan(hinted) <= 1);
		java.util.function.Predicate<BlockPos> canReach = plans.size() > 1 && !hintWorks ? CarefulMover.reachable(level, player, target) : null;
		if (canReach != null) {
			List<PlacementPlanner.Plan> ok = new ArrayList<>(), far = new ArrayList<>();
			for (PlacementPlanner.Plan pl : plans)
				(canReach.test(pl.scaffoldHeight() > 0 ? pl.stand().below(pl.scaffoldHeight()) : pl.stand()) ? ok : far).add(pl);
			if (!far.isEmpty())
				MinestructorMod.LOGGER.info("Minestructor placer: {} of {} spots for {} at {} can't be walked to; trying them last", far.size(), plans.size(), name(current), fmt(target));
			ok.addAll(far);
			plans = ok;
		}
		// The build planner already chose where to stand (and the bot is there): plans from that spot first.
		BlockPos hint = standHint;
		if (hint != null) {
			List<PlacementPlanner.Plan> here = new ArrayList<>(), rest = new ArrayList<>();
			for (PlacementPlanner.Plan pl : plans)
				(pl.scaffoldHeight() == 0 && pl.stand().distManhattan(hint) <= 1 ? here : rest).add(pl);
			here.sort(Comparator.comparingInt(pl -> pl.stand().distManhattan(hint)));
			here.addAll(rest);
			plans = here;
		}
		if (plans.isEmpty()) {
			BlockPos pos = current.pos();
			// Floating in the schematic with nothing to place against, now or later: add a temporary dirt support.
			// ("if it can't build it because it's not part of that layer, expand that section until it
			// makes sense"; "it could just dirt staircase its way up"): nothing to place against: first the
			// build's own blocks that lead to it from something solid, else a dirt bridge, then this.
			if (!hasSolidNeighbor(level, pos) && !hasPendingNeighbor(pos) && !bridgeTried.contains(pos) && tryBridge(player, level))
				return;
			if (!supportTried.contains(pos) && !hasSolidNeighbor(level, pos) && !hasPendingNeighbor(pos) && trySupport(player, level))
				return;
			// Otherwise wait for the blocks that will support it: retry after any other block goes in.
			Integer at = deferredAt.get(pos);
			if ((at == null || placed > at) && !queue.isEmpty()) {
				deferredAt.put(pos, placed);
				queue.addLast(current);
			} else if (!hasSolidNeighbor(level, pos) && !bridgeTried.contains(pos) && tryBridge(player, level)) {
				return; // Still nothing to place against after waiting: build the way to it
			} else if (tryRemoveBlocker(player, level)) {
				// A build block (never a stair or other turned block) hides the face or fills the
				// only good standing spot: take it out, place this, and the build puts it back.
				return;
			} else if (!supportTried.contains(pos) && trySupport(player, level)) {
				// Still no way after waiting (a roof row of stairs that only touch each other, a
				// top-half stair or slab with only a floor under it): a temporary dirt block where a click
				// gives exactly the wanted state. It's taken down with the rest of the scaffolding.
				return;
			} else if (!current.state().canSurvive(level, current.pos())) {
				problem(name(current) + " at " + fmt(current.pos()) + " has nothing to attach to yet");
			} else if (!hasSolidNeighbor(level, current.pos()) && hasPendingNeighbor(current.pos())) {
				// (test feedback: "why does it keep saying no legit way"): say the real reason.
				// Parked after twice, like "no legit way", so it stops holding every round up.
				noteNoWay(current.pos());
				problem(name(current) + " at " + fmt(current.pos()) + " is waiting for the blocks next to it (nothing to place it against yet)");
			} else if (allowPillars && !CreativeSupply.active() && Scaffold.available(player) == 0) {
				outOfDirt = true;
				problem("Can't reach " + name(current) + " at " + fmt(current.pos()) + " from the ground, and I'm out of dirt to climb on");
			} else {
				noteNoWay(current.pos());
				MinestructorMod.LOGGER.info("Minestructor placer: no legit way for {} at {} ({}): {}; around it: {}", name(current), fmt(current.pos()), current.state(),
						PlacementPlanner.lastDiag, aroundDiag(level, current.pos()));
				problem("No legit way to place " + name(current) + " at " + fmt(current.pos())
						+ " (it needs a visible block face to place against, seen from somewhere I can stand"
						+ (allowPillars ? ", or more dirt to climb)" : ")"));
			}
			current = null;
			step = Step.NEXT;
			return;
		}
		// (feature request: "when it goes somewhere to place a block, the only way out shouldn't be
		// breaking a block"): plans whose standing spot is still open to the outside after this block goes in
		// come first. If every plan would box the bot in, the block waits until other blocks are in (it may
		// become placeable from outside); only when nothing else is left is it placed from inside.
		if (!escapeOrder(level))
			return;
		planIndex = 0;
		walkTo(plans.get(0));
	}

	/**
	 * Puts plans whose spot still {@link EscapeCheck#escapes} first. Returns false when every plan
	 * would trap the bot and the block was sent to the back of the queue instead (once per block placed).
	 */
	private static boolean escapeOrder(Level level) {
		if (current == null)
			return false;
		BlockPos target = current.pos();
		boolean solid = !current.state().getCollisionShape(level, target).isEmpty();
		List<PlacementPlanner.Plan> free = new ArrayList<>(), trapped = new ArrayList<>();
		for (PlacementPlanner.Plan pl : plans)
			(EscapeCheck.escapes(level, pl.stand(), target, solid) ? free : trapped).add(pl);
		if (free.isEmpty()) {
			Integer at = trapDeferredAt.get(target);
			if ((at == null || placed > at) && !queue.isEmpty()) {
				trapDeferredAt.put(target, placed);
				MinestructorMod.LOGGER.info("Minestructor placer: {} at {} would box me in from every spot; doing other blocks first", name(current), fmt(target));
				queue.addLast(current);
				current = null;
				step = Step.NEXT;
				return false;
			}
			MinestructorMod.LOGGER.info("Minestructor placer: {} at {} can only be placed from inside; placing it anyway", name(current), fmt(target));
		}
		free.addAll(trapped);
		plans = free;
		return true;
	}

	/** The block in the way being broken by hand, and where it's clicked. */
	private static @Nullable BlockHitResult handClearHit;
	private static boolean handClearAimed = false, handClearTried = false;

	/** Has Baritone clear the block's space (both halves for beds/doors), with a suitable tool ready. */
	private static void startClearing(MaterialReport.Pending b) {
		BlockPos p = b.pos();
		// (step log: clearing one dirt block out of a stair's or slab's spot took Baritone 4-26 s): a single block in
		// the way that the bot can see from where it is, in reach, is broken by hand like a player: smooth turn, the best
		// tool on the hotbar, hold attack. Baritone's clearing only when that can't be done (out of sight, two-part blocks).
		Minecraft mc0 = Minecraft.getInstance();
		// Review: never the block under its own feet (it would drop into the spot, maybe off a bridge), and not with sand
		// or gravel on top (it falls in again); Baritone steps off / handles those.
		if (!handClearTried && !MultiBlocks.isMultiPart(b.state()) && mc0.player != null && mc0.level != null
				&& mc0.level.getBlockState(p).getDestroySpeed(mc0.level, p) >= 0
				&& !mc0.player.getBoundingBox().move(0, -0.1, 0).intersects(new AABB(p))
				&& !(mc0.level.getBlockState(p.above()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock)) {
			BlockHitResult h = visibleHit(mc0.level, mc0.player, p);
			if (h != null && mc0.player.getEyePosition().distanceTo(h.getLocation()) <= 4.4) {
				handClearHit = h;
				handClearAimed = false;
				handClearTried = true;
				look.aim(mc0.player, h.getLocation());
				step = Step.HAND_CLEAR;
				timer = 0;
				return;
			}
		}
		BlockPos q = MultiBlocks.isMultiPart(b.state()) ? MultiBlocks.partnerPos(p, b.state()) : p;
		BlockPos min = new BlockPos(Math.min(p.getX(), q.getX()), Math.min(p.getY(), q.getY()), Math.min(p.getZ(), q.getZ()));
		BlockPos max = new BlockPos(Math.max(p.getX(), q.getX()), Math.max(p.getY(), q.getY()), Math.max(p.getZ(), q.getZ()));
		Level level = Minecraft.getInstance().level;
		if (level != null)
			ToolManager.prepareFor(List.of(level.getBlockState(p), level.getBlockState(q)));
		BaritoneProfile.allowBuildBreaks(true); // Before Baritone plans the clearing
		Scaffold.clearingNow(List.of(p, q)); // Protected dirt in the block's own spot is in the way too
		baritone().getBuilderProcess().clearArea(min, max);
		clearedOnce = true;
		step = Step.CLEARING;
		timer = 0;
	}

	/** Breaking the block in the way by hand; gone (for 4 ticks: the server agrees) -> plan; 10 s -> Baritone's way. */
	private static void handClearTick(Minecraft mc, LocalPlayer player, Level level) {
		timer++;
		MaterialReport.Pending b = current;
		BlockHitResult h = handClearHit;
		if (b == null || h == null || mc.gameMode == null) {
			step = Step.NEXT;
			return;
		}
		if (!obstructed(level, b)) {
			if (++settled < 4)
				return;
			settled = 0;
			handClearHit = null;
			clearedOnce = true; // review: counts as the one clear, like Baritone's (a second obstruction is reported)
			makePlans(player, level);
			return;
		}
		settled = 0;
		if (timer > 200) {
			handClearHit = null;
			startClearing(b); // handClearTried: Baritone's way this time
			return;
		}
		if (!handClearAimed) {
			if (!look.step(player) && timer < 60)
				return;
			handClearAimed = true;
			BlockState st = level.getBlockState(b.pos());
			ToolManager.prepareFor(List.of(st));
			Item best = null;
			float bestSpeed = 1.0f;
			for (int i = 0; i < 9; i++) {
				net.minecraft.world.item.ItemStack it = player.getInventory().getItem(i);
				if (!it.isEmpty() && it.getDestroySpeed(st) > bestSpeed) {
					bestSpeed = it.getDestroySpeed(st);
					best = it.getItem();
				}
			}
			if (best != null)
				selectItem(player, best);
		}
		look.hold(player);
		mc.gameMode.continueDestroyBlock(b.pos(), h.getDirection());
		player.swing(InteractionHand.MAIN_HAND);
	}

	/** CLEARING step: waits for Baritone (max 1200 ticks), then plans or reports that it couldn't clear. */
	private static void clearing(LocalPlayer player, Level level) {
		timer++;
		boolean busy = baritone().getBuilderProcess().isActive();
		if (busy && timer < 1200)
			return;
		if (busy)
			baritone().getPathingBehavior().cancelEverything();
		Scaffold.clearingNow(List.of());
		if (current == null) {
			step = Step.NEXT;
			return;
		}
		if (obstructed(level, current)) {
			problem("Couldn't clear the space for " + name(current) + " at " + fmt(current.pos()) + " (" + level.getBlockState(current.pos()).getBlock().getName().getString()
					+ " is there)");
			current = null;
			step = Step.NEXT;
			return;
		}
		makePlans(player, level);
	}

	/** Where the build planner wants the bot to stand for the next block (null: the placer picks). */
	private static @Nullable BlockPos standHint;

	static void standHint(@Nullable BlockPos p) {
		standHint = p;
	}

	/** The careful mover shared with the cleanup (walks, ladders, pillars, settling). */
	private static final CarefulMover mover = new CarefulMover("placer");
	/** The plan's stand is on a pillar: build it by hand once on its foot. */
	private static boolean towerAfter = false;

	/** Starts walking to a plan's stand position (carefully, see {@link CarefulMover}). */
	private static void walkTo(PlacementPlanner.Plan p) {
		plan = p;
		unsettled = 0;
		baritone().getPathingBehavior().cancelEverything();
		Minecraft mc = Minecraft.getInstance();
		towerAfter = p.scaffoldHeight() > 0;
		BlockPos foot = towerAfter ? p.stand().below(p.scaffoldHeight()) : p.stand();
		if (mc.player != null && mc.level != null)
			mover.walkTo(mc.level, mc.player, foot, towerAfter); // a pillar's foot exactly
		else
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(p.stand()));
		step = Step.WALKING;
		timer = 0;
		stallAt = null;
		walkLoop.reset();
		stallTicks = 0;
	}

	/**
	 * WALKING step: once Baritone stops, checks the plan still works from where we really are and
	 * that we aren't standing inside the block's space, selects the item and starts the turn. If the
	 * plan doesn't work from here, falls back to the next plan.
	 */
	private static void walking(LocalPlayer player, Level level) {
		timer++;
		// The careful mover gets there (and up the pillar); when it's done, arrived or not, the checks below
		// decide as they did after a Baritone walk (a hop up onto a pane, the shimmy, or the next plan).
		if (mover.busy()) {
			CarefulMover.Result r = timer < 2400 ? mover.tick(Minecraft.getInstance(), player, level) : CarefulMover.Result.FAILED;
			if (r == CarefulMover.Result.RUNNING)
				return;
			if (timer >= 2400)
				mover.cancel();
			keysHeld = true; // the mover left it crouched: ours to let go of when this block is done (keySafety)
			if (r == CarefulMover.Result.ARRIVED && towerAfter && plan != null) {
				towerAfter = false;
				mover.tower(player, plan.stand().below(plan.scaffoldHeight()), plan.scaffoldHeight());
				return;
			}
			if (towerAfter || (r == CarefulMover.Result.FAILED && plan != null && plan.scaffoldHeight() > 0)) {
				towerAfter = false;
				if (plan != null)
					unreachable.put(plan.stand(), System.currentTimeMillis() + 180_000L);
				MinestructorMod.LOGGER.info("Minestructor placer: couldn't get up to {} for {} ({})", plan != null ? plan.stand() : null,
						current != null ? fmt(current.pos()) : "?", mover.failReason());
				nextPlanOrGiveUp();
				return;
			}
		}
		boolean walking = baritone().getCustomGoalProcess().isActive();
		if (walking && timer < 1200) {
			// ("it says walking to place stone, but it's not moving"): a walk that hasn't moved for
			// 3 s with a closed door, gate or trapdoor in the way opens it (like a player would) and walks
			// on; a walk stuck for 15 s gives this spot up for the next plan.
			Vec3 pos = player.position();
			// Walking round in circles (stepping off a stair and back on) gives this spot up, like a stall.
			if (walkLoop.feed(player, placed)) {
				baritone().getPathingBehavior().cancelEverything();
				MinestructorMod.LOGGER.info("Minestructor placer: walk to {} for {} at {} is going round in circles near {}", plan != null ? plan.stand() : null,
						current != null ? name(current) : "?", current != null ? fmt(current.pos()) : "?", pos);
				if (plan != null)
					unreachable.put(plan.stand(), System.currentTimeMillis() + 180_000L);
				nextPlanOrGiveUp();
				return;
			}
			if (stallAt == null || pos.distanceToSqr(stallAt) > 0.09) {
				stallAt = pos;
				stallTicks = 0;
				return;
			}
			// Doors, gates and trapdoors in the way (open or closed) are DoorAssist's job now, on every walk;
			// while it's turning onto one and clicking it, the stall doesn't count.
			if (DoorAssist.busy()) {
				stallTicks = 0;
				return;
			}
			stallTicks++;
			if (stallTicks >= 60 && needsHop(player)) {
				baritone().getPathingBehavior().cancelEverything(); // Baritone won't step onto a pane: hop up ourselves
				startHop();
				return;
			}
			if (stallTicks >= 300) {
				baritone().getPathingBehavior().cancelEverything();
				MinestructorMod.LOGGER.info("Minestructor placer: walk to {} for {} at {} stuck at {}", plan != null ? plan.stand() : null, current != null ? name(current) : "?",
						current != null ? fmt(current.pos()) : "?", pos);
				nextPlanOrGiveUp();
			}
			return;
		}
		if (walking)
			baritone().getPathingBehavior().cancelEverything();
		if (current == null || plan == null) {
			step = Step.NEXT;
			return;
		}
		// (test feedback: "way too much shimmying"): if the plan already works from right where
		// Baritone stopped, with room to spare (the zone of correctness), place from here, no shimmy.
		// With a precomputed zone, "here" counts only if the feet are inside its safe core.
		boolean here = plan.zone() != null ? plan.zone().contains(player.getX(), player.getZ())
				&& PlacementPlanner.rotationFromHere(level, player, plan, current.pos(), current.state(), current.item()) != null
				: PlacementPlanner.inZone(level, player, plan, current.pos(), current.state(), current.item(), player.getEyePosition())
						|| (!plan.needsPositioning() && PlacementPlanner.rotationFromHere(level, player, plan, current.pos(), current.state(), current.item()) != null);
		if (!plan.sneak() && !intersects(player, current) && here) {
			aimFromHere(player, level);
			return;
		}
		if (needsHop(player)) {
			startHop();
			return;
		}
		// (log: "plan 1..5 didn't work at y74, planned y76"): the walk ended somewhere else than the
		// spot (too high or too far to hop or shimmy). Shimmying can't fix that: remember the spot as
		// unreachable for a while and take the next plan (one standing block per plan now).
		if (plan.scaffoldHeight() == 0 && (Math.abs(plan.standAt().y - player.getY()) > 1.3 || horizontalOff(player, plan) > 2.5)) {
			unreachable.put(plan.stand(), System.currentTimeMillis() + 180_000L);
			MinestructorMod.LOGGER.info("Minestructor placer: couldn't get to {} for {} at {} (ended at {})", plan.standAt(), name(current), fmt(current.pos()), player.position());
			nextPlanOrGiveUp();
			return;
		}
		Unstick.noteMoved(); // It got there
		step = Step.NUDGE;
		timer = 0;
		settled = 0;
		standingUp = false;
		standFailed = false;
		onSpotTicks = 0;
	}

	/**
	 * (feature request: "can it learn to jump up glass panes: onto the block under it, then onto the
	 * pane, because it's so thin"): Baritone won't path onto thin blocks (glass panes, iron bars) and
	 * stops below. When the planned spot is up to 1.3 blocks higher and within 2 blocks sideways, the
	 * bot hops up itself.
	 */
	private static boolean needsHop(LocalPlayer player) {
		if (plan == null)
			return false;
		double dy = plan.standAt().y - player.getY();
		return dy > 0.4 && dy <= 1.3 && horizontalOff(player, plan) < 2.0;
	}

	private static void startHop() {
		step = Step.HOP;
		timer = 0;
		keysHeld = true;
	}

	/**
	 * HOP step: jump while stepping toward the planned spot (forward/back/strafe relative to the view,
	 * which doesn't turn), until the feet are up on its floor and over it, then the usual shimmy into
	 * place. 2 s without making it: the next plan.
	 */
	private static void hop(LocalPlayer player, Level level) {
		Minecraft mc = Minecraft.getInstance();
		if (current == null || plan == null) {
			step = Step.NEXT;
			return;
		}
		timer++;
		Vec3 at = plan.standAt();
		double dx = at.x - player.getX(), dz = at.z - player.getZ();
		boolean up = player.getY() >= at.y - 0.05 && player.onGround();
		if (up && Math.hypot(dx, dz) < 0.4) {
			stopMoving(mc);
			mc.options.keyJump.setDown(false);
			step = Step.NUDGE;
			timer = 0;
			settled = 0;
			standingUp = false;
			standFailed = false;
			onSpotTicks = 0;
			return;
		}
		if (timer > 40) {
			stopMoving(mc);
			mc.options.keyJump.setDown(false);
			MinestructorMod.LOGGER.info("Minestructor placer: couldn't hop up to {} for {} at {}", at, name(current), fmt(current.pos()));
			nextPlanOrGiveUp();
			return;
		}
		mc.options.keyShift.setDown(false); // jumping, not sneaking
		mc.options.keyJump.setDown(!up);
		double yaw = Math.toRadians(player.getYRot());
		double fwd = -dx * Math.sin(yaw) + dz * Math.cos(yaw);
		double left = dx * Math.cos(yaw) + dz * Math.sin(yaw);
		mc.options.keyUp.setDown(fwd > 0.05);
		mc.options.keyDown.setDown(fwd < -0.05);
		mc.options.keyLeft.setDown(left > 0.05);
		mc.options.keyRight.setDown(left < -0.05);
	}

	/** Lets go of every key this class pressed (movement and sneak). */
	private static void releaseKeys() {
		if (!keysHeld)
			return;
		keysHeld = false;
		Minecraft mc = Minecraft.getInstance();
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
		mc.options.keyShift.setDown(false);
		mc.options.keyJump.setDown(false);
	}

	/**
	 * Called every client tick (MinestructorClient): keys are never left held when this class isn't
	 * the one moving the player (a fight took over, the job was stopped, the block is done).
	 */
	public static void keySafety() {
		// The careful mover holds keys on ladders and pillars: let go when the placer isn't the one moving.
		if (mover.busy() && (!active || Guardian.active() || step != Step.WALKING)) {
			mover.cancel();
			Minecraft.getInstance().options.keyShift.setDown(false);
		}
		if (keysHeld && (!active || Guardian.active() || !(step == Step.NUDGE || step == Step.HOP || step == Step.TURNING || step == Step.PLACING || step == Step.VERIFY)))
			releaseKeys();
	}

	/** Horizontal distance from the player to the plan's exact standing point. */
	private static double horizontalOff(LocalPlayer player, PlacementPlanner.Plan p) {
		return Math.hypot(p.standAt().x - player.getX(), p.standAt().z - player.getZ());
	}

	/**
	 * NUDGE step ( holds shift; aims at the zone's safe point; makes the
	 * live check the only judge). Shift is held from the first tick (so the bot can't step off an edge)
	 * and through the click. Every tick:
	 * <ol>
	 *   <li>wait for the crouch to take effect;</li>
	 *   <li>if the plan works from the crouched eye right here (the game's own check, from exactly
	 *       where the bot is) and, with a zone, the feet are inside it: stop, still 2 ticks, aim, place;</li>
	 *   <li>a standing plan that works with the standing eye right here: let go of shift, stand up,
	 *       check again from the real eye, place (or crouch again and carry on if it doesn't);</li>
	 *   <li>otherwise a small step (forward/back/strafe relative to the view, which never turns) toward
	 *       the zone's safe point (or the planned point). On it for half a second, or 5 s gone, and still
	 *       no good: the next plan.</li>
	 * </ol>
	 */
	private static void nudge(LocalPlayer player, Level level) {
		Minecraft mc = Minecraft.getInstance();
		if (current == null || plan == null) {
			step = Step.NEXT;
			return;
		}
		timer++;
		keysHeld = true;
		BlockPos target = current.pos();
		BlockState want = current.state();
		Item item = current.item();
		PlacementPlanner.Zone zone = plan.zone();
		// A click that must be made standing (a chest half joining its partner by itself) is never tried crouched:
		// stand up here, and if it doesn't work from here, the next plan.
		if (plan.sneakRule() == PlacementPlanner.Plan.SNEAK_NEVER && !standingUp) {
			if (standFailed) {
				nextPlanOrGiveUp();
				return;
			}
			standingUp = true;
			standTicks = 0;
		}
		boolean still = player.getDeltaMovement().horizontalDistanceSqr() < 0.0004;
		boolean clear = !intersects(player, current);
		if (standingUp) {
			stopMoving(mc);
			mc.options.keyShift.setDown(false);
			if ((player.isCrouching() || !still) && ++standTicks < 40)
				return;
			if (clear && PlacementPlanner.rotationFromHere(level, player, plan, target, want, item) != null) {
				aimFromHere(player, level);
				return;
			}
			standingUp = false; // not from here after all: crouch again and keep going
			standFailed = true;
			settled = 0;
		}
		mc.options.keyShift.setDown(true);
		if (!player.isCrouching() && timer < 15) {
			stopMoving(mc);
			return; // let the crouch take effect first
		}
		boolean inside = zone == null || zone.contains(player.getX(), player.getZ());
		if (clear && inside && PlacementPlanner.rotationFromHere(level, player, plan, target, want, item) != null) {
			stopMoving(mc);
			if (still && ++settled >= 2)
				aimFromHere(player, level); // shift stays held through the turn and the click
			return;
		}
		settled = 0;
		if (!plan.sneak() && plan.sneakRule() != PlacementPlanner.Plan.SNEAK_MUST && !standFailed && clear && inside && headroomToStand(level, player)
				&& PlacementPlanner.rotationFromEye(level, player, plan, target, want, item, player.position().add(0, PlacementPlanner.STAND_EYE, 0)) != null) {
			standingUp = true;
			standTicks = 0;
			stopMoving(mc);
			return;
		}
		Vec3 at = plan.standAt();
		double dx = at.x - player.getX(), dz = at.z - player.getZ();
		boolean onSpot = Math.hypot(dx, dz) < 0.05;
		if ((onSpot && still && ++onSpotTicks > 10) || timer > 100) {
			stopMoving(mc);
			PlacementPlanner.rotationFromHere(level, player, plan, target, want, item); // fills lastFail
			MinestructorMod.LOGGER.info("Minestructor placer: plan {} for {} at {} didn't work at {} (planned {}, sneak={}, zone={}, crouching={}): {}", planIndex, name(current),
					fmt(target), player.position(), at, plan.sneak(), zone != null, player.isCrouching(), PlacementPlanner.lastFail);
			onSpotTicks = 0;
			if (worldChangedReplan(player, level))
				return;
			nextPlanOrGiveUp();
			return;
		}
		if (onSpot) {
			stopMoving(mc);
			return;
		}
		onSpotTicks = 0;
		double yaw = Math.toRadians(player.getYRot());
		double fwd = -dx * Math.sin(yaw) + dz * Math.cos(yaw);
		double left = dx * Math.cos(yaw) + dz * Math.sin(yaw);
		mc.options.keyUp.setDown(fwd > 0.03);
		mc.options.keyDown.setDown(fwd < -0.03);
		mc.options.keyLeft.setDown(left > 0.03);
		mc.options.keyRight.setDown(left < -0.03);
	}

	/** Ticks waited for the plan's crouch / stand before its click. */
	private static int sneakWait = 0;

	/** Holds shift for a plan whose click must be made sneaking, lets go of it for one that must be made standing. */
	private static void applySneakRule(Minecraft mc) {
		if (plan == null || plan.sneakRule() == PlacementPlanner.Plan.SNEAK_ANY)
			return;
		mc.options.keyShift.setDown(plan.sneakRule() == PlacementPlanner.Plan.SNEAK_MUST);
	}

	/** Room above the crouching player to stand up (1.8 tall). */
	private static boolean headroomToStand(Level level, LocalPlayer player) {
		return level.noCollision(player, player.getBoundingBox().setMaxY(player.getY() + PlacementPlanner.STAND_HEIGHT));
	}

	private static int standTicks = 0;
	/** Standing up didn't work for this plan: don't try it again (no up-and-down bobbing). */
	private static boolean standFailed = false;

	private static boolean standingUp = false;
	/** Double slabs whose bottom / top half was queued first. */
	private static final Set<BlockPos> halfTried = new java.util.HashSet<>(), topTried = new java.util.HashSet<>();
	/**
	 * Spots where the first half of a double slab is being placed. Either half there is right
	 * (the second slab goes onto it either way), so a top half where a bottom was planned is not a
	 * mistake to break, and a single slab of the same kind at a double-slab spot is not "in the way".
	 */
	private static final Set<BlockPos> stagedHalf = new java.util.HashSet<>();
	/** Blocks that already got a bridge (from the build or of dirt) toward them. */
	private static final Set<BlockPos> bridgeTried = new java.util.HashSet<>();
	/** Walk-stall watch (where the player was, ticks without moving), doors opened this block, and whether we walked to a door to toggle it. */
	private static @Nullable Vec3 stallAt;
	private static int stallTicks = 0, doorsOpened = 0;
	private static boolean toggleWalked = false;
	/** The door/gate being opened to get through (OPEN_WAY step). */
	private static @Nullable BlockHitResult wayHit;
	private static int onSpotTicks = 0;

	/** Lets go of the movement keys (not shift). */
	private static void stopMoving(Minecraft mc) {
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
	}

	/** Moves on to the next plan, or reports that there was no way to get into position. */
	private static void nextPlanOrGiveUp() {
		LocalPlayer me = Minecraft.getInstance().player;
		if (step == Step.WALKING && me != null && Minecraft.getInstance().level != null)
			Unstick.noteWalkFailed(CleanupRunner.standCell(Minecraft.getInstance().level, me));
		releaseKeys();
		planIndex++;
		if (current != null && planIndex < plans.size()) {
			walkTo(plans.get(planIndex));
		} else if (current != null) {
			problem("Couldn't get into position to place " + name(current) + " at " + fmt(current.pos()));
			// (test feedback: "it's struggling, what's going on"): this didn't count towards parking, so one block
			// that no standing spot worked for was tried again every round, for over 25 minutes (1637 blocks to go the
			// whole time), each round putting down another support dirt. Twice now parks it for 10 minutes like "no legit
			// way", so the build moves on (other blocks, or fetching materials) and comes back to it later.
			noteNoWay(current.pos());
			current = null;
			step = Step.NEXT;
		}
	}

	/** From where the player really is (and in its real pose): check the plan, select the item, start turning. */
	private static void aimFromHere(LocalPlayer player, Level level) {
		if (current == null || plan == null) {
			step = Step.NEXT;
			return;
		}
		if (!intersects(player, current)) {
			float[] rot = PlacementPlanner.rotationFromHere(level, player, plan, current.pos(), current.state(), current.item());
			if (rot != null) {
				if (!selectItem(player, current.item())) {
					problem("Lost the " + name(current) + " before placing it");
					current = null;
					step = Step.NEXT;
					return;
				}
				look.aim(player, plan.click().hit()); // look right at the spot that will be clicked
				applySneakRule(Minecraft.getInstance()); // Crouched (or standing) before the turn ends
				step = Step.TURNING;
				timer = 0; // TURNING uses the timer for its "can't stop sliding" fallback
				return;
			}
		}
		MinestructorMod.LOGGER.info("Minestructor placer: plan {} for {} at {} doesn't work from {} (eye {}): {}", planIndex, name(current), fmt(current.pos()),
				player.position(), player.getEyePosition(), PlacementPlanner.lastFail);
		if (worldChangedReplan(player, level))
			return;
		nextPlanOrGiveUp();
	}

	/**
	 * The plan failed because the world changed (the block to click on is gone, or the space is taken), not
	 * because of where the bot stands: the other plans with that click would all fail the same way, one walk each. Plans
	 * again from scratch instead (at most twice per block; {@link #attempts}).
	 *
	 * @return true if it planned again
	 */
	private static boolean worldChangedReplan(LocalPlayer player, Level level) {
		if (!PlacementPlanner.lastFailWorld || current == null || worldReplans >= 2)
			return false;
		// (review finding): the target filled up (it went in after all, or something else did) is no reason to
		// plan it again (with nothing to plan, the fallbacks could take out a neighbour or put dirt beside it).
		if (isDone(level, current)) {
			placed++;
			finishCurrent();
			return true;
		}
		if (!level.getBlockState(current.pos()).canBeReplaced()) {
			if (obstructed(level, current) && !clearedOnce) {
				startClearing(current);
				return true;
			}
			return false;
		}
		worldReplans++;
		Journal.log("placer", "{} at {}: the world changed under the plan ({}); planning again", name(current), fmt(current.pos()), PlacementPlanner.lastFail);
		releaseKeys();
		makePlans(player, level);
		return true;
	}

	/** PLACING step: holds the aim briefly, re-checks the space, then right-clicks (see class comment). */
	private static void placing(Minecraft mc, LocalPlayer player, Level level) {
		look.hold(player); // hold still for a couple of ticks so the server has our final rotation
		if (current == null || plan == null) {
			step = Step.NEXT;
			return;
		}
		// (test feedback: "it jumped, placed a stair in the wrong place and kept going"; "it walked off a
		// stair, took fall damage and placed a stair wrong"): never click in the air, while hurt, or after being
		// knocked off the spot. Wait until it's standing still on the ground again; if it ended up somewhere
		// else, go back to the planned spot (or the next plan) instead of placing from wherever it landed.
		if (unsettled < 100 && (!player.onGround() || player.hurtTime > 0 || player.fallDistance > 0.01)) { // 100+: gave up waiting (water, a ladder): place as before
			stopMoving(mc);
			timer = 0;
			if (++unsettled == 1)
				MinestructorMod.LOGGER.info("Minestructor placer: not standing still on the ground before placing {} at {} (on ground {}, hurt {}, fall {}); waiting",
						name(current), fmt(current.pos()), player.onGround(), player.hurtTime, player.fallDistance);
			if (unsettled < 100)
				return;
		}
		if (unsettled > 0 && unsettled < 100) {
			unsettled = 0;
			boolean moved = horizontalOff(player, plan) > 0.6 || Math.abs(player.getY() - plan.standAt().y) > 0.3;
			if (moved) {
				MinestructorMod.LOGGER.info("Minestructor placer: knocked off the spot for {} at {}; going back", name(current), fmt(current.pos()));
				walkTo(plan);
				return;
			}
			look.aim(player, plan.click().hit()); // same spot: re-aim and check again before clicking
			step = Step.TURNING;
			timer = 0;
			return;
		}
		// The click is made with the plan's sneak state (crouched for a chest, so it joins only the chest it's
		// clicked against; standing for a half that joins its partner by itself, and then never on a block that opens).
		if (plan.sneakRule() != PlacementPlanner.Plan.SNEAK_ANY) {
			boolean wantCrouch = plan.sneakRule() == PlacementPlanner.Plan.SNEAK_MUST;
			if (!wantCrouch && PlacementPlanner.isInteractivePublic(level.getBlockState(plan.click().clickPos()))) {
				problem("Won't click the " + level.getBlockState(plan.click().clickPos()).getBlock().getName().getString() + " standing (it would open) for " + name(current));
				nextPlanOrGiveUp();
				return;
			}
			mc.options.keyShift.setDown(wantCrouch);
			if (player.isCrouching() != wantCrouch) {
				timer = 0;
				if (++sneakWait > 40) { // 2 s and the pose hasn't changed (no room to stand?): the next plan
					sneakWait = 0;
					nextPlanOrGiveUp();
				}
				return;
			}
			sneakWait = 0;
		}
		if (++timer < 3)
			return;
		if (obstructed(level, current)) {
			if (!clearedOnce) {
				startClearing(current);
			} else {
				problem("Something keeps blocking " + name(current) + " at " + fmt(current.pos()));
				current = null;
				step = Step.NEXT;
			}
			return;
		}
		if (!player.getMainHandItem().is(current.item()) && !selectItem(player, current.item())) {
			problem("Lost the " + name(current) + " before placing it");
			current = null;
			step = Step.NEXT;
			return;
		}
		PlacementPlanner.Click c = plan.click();
		// Click exactly where the crosshair is, as long as it's on the planned block face (it should be: we just aimed there).
		BlockHitResult click = null;
		if (player.pick(PlacementPlanner.REACH + 0.5, 1f, false) instanceof BlockHitResult seen && seen.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
				&& seen.getBlockPos().equals(c.clickPos()) && seen.getDirection() == c.face() && seen.getLocation().distanceTo(c.hit()) < 0.35)
			click = seen;
		// Never click a block that would come out wrong. With the rotation the player has right
		// now (what the server will use) and the exact hit under the crosshair, the game's own placement
		// code must give the wanted state (stair facing and half, slab half, log axis...). If it doesn't,
		// turn onto the spot again (twice at most), then try the other plans from scratch.
		// And the item in the hand is the one planned, and the block lands in its own spot (ClickGuard).
		if (click == null || !PlacementPlanner.wouldPlace(level, player, click, current.pos(), current.state(), current.item())
				|| !ClickGuard.place(level, player, click, current.pos(), current.item(), "placer")) {
			MinestructorMod.LOGGER.info("Minestructor placer: last check said {} at {} would come out wrong (hit {}, yaw {}); re-aiming", name(current), fmt(current.pos()),
					click == null ? "off the planned face" : click.getLocation(), player.getYRot());
			if (++reaims <= 2) {
				look.aim(player, c.hit());
				step = Step.TURNING;
				timer = 0;
				return;
			}
			reaims = 0;
			planIndex++;
			if (planIndex < plans.size()) {
				walkTo(plans.get(planIndex));
				return;
			}
			attempts++;
			if (attempts < 2) {
				makePlans(player, level); // the world changed under us: plan again from here
				return;
			}
			problem("Couldn't line up " + name(current) + " at " + fmt(current.pos()) + " so it would come out the right way round");
			current = null;
			step = Step.NEXT;
			return;
		}
		InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, click);
		if (result.consumesAction())
			player.swing(InteractionHand.MAIN_HAND);
		step = Step.VERIFY;
		timer = 0;
	}

	/** VERIFY step: compares the world with the wanted state and decides done / toggle / retry / report. */
	private static void verify(Minecraft mc, LocalPlayer player, Level level) {
		look.hold(player);
		timer++;
		if (current == null) {
			step = Step.NEXT;
			return;
		}
		BlockPos p = current.pos();
		BlockState want = current.state();
		BlockState actual = level.getBlockState(p);

		if (actual.getBlock() == want.getBlock()) {
			if (timer < 4)
				return; // let the server settle the state
			if (halfOf(actual, want) && stagedHalf.contains(p) && !wantsDouble(want)) {
				// The first half of a double slab is down, top or bottom: the other slab goes onto
				// it next (the double is queued right behind). Never broken.
				placed++;
				finishCurrent();
				return;
			}
			if (wantsDouble(want) && halfOf(actual, want)) {
				// The second slab didn't merge (yet): try again from a fresh plan, never break the half.
				if (timer > 20) {
					attempts++;
					if (attempts < 2)
						makePlans(player, level);
					else {
						problem("Couldn't put the second slab onto " + name(current) + " at " + fmt(p));
						finishCurrent();
					}
				}
				return;
			}
			if (PlacementPlanner.plannedMatch(actual, want) && ChestPairs.ok(level, p, actual, want)) {
				// Open or close a door to match the schematic, if it opens by hand.
				// A door or gate just placed mid-build is opened (walking state); its final state comes at the end.
				if (deferToggles && walkOpen(actual) && !actual.getValue(BlockStateProperties.OPEN)) {
					BlockHitResult seen = visibleHit(level, player, p);
					if (seen != null) {
						toggleTarget = true;
						toggleHit = seen;
						look.aim(player, seen.getLocation());
						step = Step.TURN_TOGGLE;
						timer = 0;
						return;
					}
				}
				if (!deferToggles && (want.getBlock() instanceof DoorBlock || Doors.toggleable(want)) && want.hasProperty(BlockStateProperties.OPEN) && actual.hasProperty(BlockStateProperties.OPEN)
						&& actual.getValue(BlockStateProperties.OPEN) != want.getValue(BlockStateProperties.OPEN)) {
					toggleTarget = null;
					// Trapdoors and fence gates too (placed closed, then clicked open)
					if (Doors.toggleable(actual)) {
						// Look at the door like a player would, and only click it if we can actually see it.
						BlockHitResult seen = visibleHit(level, player, p);
						if (seen != null) {
							toggleHit = seen;
							look.aim(player, seen.getLocation());
							step = Step.TURN_TOGGLE;
							timer = 0;
							return;
						}
						problem("Can't see the door at " + fmt(p) + " well enough to " + (want.getValue(BlockStateProperties.OPEN) ? "open" : "close") + " it");
						placed++;
						finishCurrent();
						return;
					}
					problem(name(current) + " at " + fmt(p) + " should be " + (want.getValue(BlockStateProperties.OPEN) ? "open" : "closed") + " but can't be toggled by hand");
				}
			} else {
				wrongResult(level, p, actual);
				return;
			}
			placed++;
			finishCurrent();
			return;
		}

		// Something else ended up there (e.g. a wall torch instead of a standing one).
		if (timer >= 4 && blocking(actual)) {
			wrongResult(level, p, actual);
			return;
		}

		if (timer > 20) {
			attempts++;
			if (attempts < 2) {
				makePlans(player, level); // re-plan from scratch
			} else {
				problem("Couldn't place " + name(current) + " at " + fmt(p));
				finishCurrent();
			}
		}
	}

	/**
	 * The block came out wrong. First time: remove it and try a different face. Second time: leave it
	 * and tell the player, so we never get stuck breaking and re-placing the same block.
	 */
	private static void wrongResult(Level level, BlockPos p, BlockState actual) {
		if (current == null)
			return;
		if (plan != null)
			badClicks.add(clickKey(p, plan.click()));
		int n = mistakes.merge(p, 1, Integer::sum);
		if (n >= 2) {
			givenUp.add(p);
			problem("Placed " + name(current) + " at " + fmt(p) + " wrong twice (got " + actual.getBlock().getName().getString() + "); leaving it for you to fix");
			finishCurrent();
			return;
		}
		clearedOnce = false;
		startClearing(current);
	}

	private static String clickKey(BlockPos target, PlacementPlanner.Click c) {
		return target.asLong() + ":" + c.clickPos().asLong() + ":" + c.face();
	}

	/** Blocks this build has given up on (placed wrong twice); they're reported instead of retried. */
	/** True if this build gave up on the position (placed wrong twice); it's reported, not retried. */
	public static boolean isGivenUp(BlockPos p) {
		return givenUp.contains(p);
	}

	/** True if the spot had "no legit way" twice and is parked for a while. */
	public static boolean isParked(BlockPos p) {
		Long until = parkedUntil.get(p);
		if (until == null)
			return false;
		if (until > System.currentTimeMillis())
			return true;
		parkedUntil.remove(p);
		noWay.remove(p); // try it again from scratch
		return false;
	}

	/** How many positions this build gave up on. */
	public static int givenUpCount() {
		return givenUp.size();
	}

	/** The build the memory below belongs to (placement name and origin). */
	private static String buildKey = "";

	/**
	 * (test feedback: "it's breaking blocks and re-placing them: breaking cobble then re-placing
	 * it, breaking logs then re-placing them"): the memory of mistakes, given-up and parked spots and
	 * blocks taken out used to be wiped at the start of every project round (each round restarts the
	 * build), so a block given up on, or taken out once to make room, was tried again every round,
	 * forever. Now it's only forgotten when a different build starts.
	 */
	public static void beginBuild(String key) {
		if (!key.equals(buildKey)) {
			buildKey = key;
			resetBuild();
		}
	}

	/** Forget mistakes from an earlier build. */
	/** Forgets mistakes, given-up positions and bad clicks; called when a new build starts. */
	public static void resetBuild() {
		clearSupports();
		mistakes.clear();
		givenUp.clear();
		badClicks.clear();
		noWay.clear();
		parkedUntil.clear();
		parks.clear();
		removedForAccess.clear();
		removalsFor.clear();
	}

	/** VERIFY_TOGGLE step: after clicking a door, checks it ended up open/closed as the schematic wants. */
	private static void verifyToggle(Level level) {
		if (++timer < 6)
			return;
		if (current != null) {
			BlockState actual = level.getBlockState(current.pos());
			boolean wantOpen = toggleTarget != null ? toggleTarget : current.state().getValue(BlockStateProperties.OPEN);
			toggleTarget = null;
			if (actual.hasProperty(BlockStateProperties.OPEN) && actual.getValue(BlockStateProperties.OPEN) != wantOpen)
				problem("Couldn't " + (wantOpen ? "open" : "close") + " the " + name(current) + " at " + fmt(current.pos()));
		}
		placed++;
		finishCurrent();
	}

	/**
	 * True if the block at the target is the schematic's door, gate or trapdoor in every way
	 * except open/closed (both halves for doors), and a player can toggle it by hand.
	 */
	private static boolean onlyOpenWrong(Level level, MaterialReport.Pending b) {
		BlockState want = b.state();
		BlockState actual = level.getBlockState(b.pos());
		if (!Doors.toggleable(want) || !Doors.wrongOnlyOpen(actual, want))
			return false;
		if (MultiBlocks.isMultiPart(want)) {
			BlockPos partner = MultiBlocks.partnerPos(b.pos(), want);
			return MultiBlocks.matches(level.getBlockState(partner), partnerState(want), true);
		}
		return true;
	}

	/**
	 * Right-clicks the current door/gate/trapdoor to open or close it: from here if it's visible and in
	 * reach, else after walking up to it (once), else reported.
	 */
	private static void startToggle(LocalPlayer player, Level level) {
		if (current == null) {
			step = Step.NEXT;
			return;
		}
		releaseKeys(); // never sneaking: a sneaking click places against the door instead of using it
		BlockHitResult seen = visibleHit(level, player, current.pos());
		if (seen != null && player.getEyePosition().distanceTo(seen.getLocation()) <= PlacementPlanner.REACH) {
			toggleHit = seen;
			look.aim(player, seen.getLocation());
			step = Step.TURN_TOGGLE;
			timer = 0;
			return;
		}
		if (!toggleWalked) {
			toggleWalked = true;
			baritone().getPathingBehavior().cancelEverything();
			baritone().getCustomGoalProcess().setGoalAndPath(new baritone.api.pathing.goals.GoalNear(current.pos(), 2));
			step = Step.TOGGLE_WALK;
			timer = 0;
			return;
		}
		boolean wantOpen = toggleTarget != null ? toggleTarget : current.state().getValue(BlockStateProperties.OPEN);
		toggleTarget = null;
		problem("Can't get to the " + name(current) + " at " + fmt(current.pos()) + " to " + (wantOpen ? "open" : "close") + " it");
		finishCurrent();
	}

	/** Ends the current block (success or reported) and enters the cooldown. */
	private static void finishCurrent() {
		releaseKeys();
		if (current != null)
			pendingSet.remove(current.pos());
		current = null;
		step = Step.COOLDOWN;
		timer = 0;
	}

	// ------------------------------------------------------------------ helpers

	/** True if the block (and for multi-part blocks, its partner half) already matches what we want. */
	private static boolean isDone(Level level, MaterialReport.Pending b) {
		BlockState want = b.state();
		if (!wantsDouble(want) && stagedHalf.contains(b.pos()) && halfOf(level.getBlockState(b.pos()), want))
			return true; // The first half of a double slab is down (whichever half)
		if (MultiBlocks.isMultiPart(want)) {
			BlockPos partner = MultiBlocks.partnerPos(b.pos(), want);
			return MultiBlocks.matches(level.getBlockState(b.pos()), want, true) && MultiBlocks.matches(level.getBlockState(partner), partnerState(want), true);
		}
		BlockState actual = level.getBlockState(b.pos());
		// Right except open/closed isn't done yet for trapdoors and gates (it gets a right-click, see onlyOpenWrong).
		// Doors are two-part blocks, handled above (open or closed doesn't matter for them).
		return PlacementPlanner.plannedMatch(actual, want) && !(Doors.toggleable(want) && Doors.wrongOnlyOpen(actual, want))
				&& ChestPairs.ok(level, b.pos(), actual, want); // A single half only while its partner isn't there
	}

	/** The expected state of the other half of a two-part block (door upper half, bed head). */
	private static BlockState partnerState(BlockState primary) {
		if (primary.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF))
			return primary.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);
		if (primary.hasProperty(BlockStateProperties.BED_PART))
			return primary.setValue(BlockStateProperties.BED_PART, BedPart.HEAD);
		return primary;
	}

	/** Positions a plan must not stand in: the partner half's space for beds/doors. */
	private static Set<BlockPos> avoid(MaterialReport.Pending b) {
		Set<BlockPos> out = new java.util.HashSet<>();
		if (MultiBlocks.isMultiPart(b.state()))
			out.add(MultiBlocks.partnerPos(b.pos(), b.state()));
		// Standing blocks the walk couldn't get to lately aren't planned again for a while.
		long now = System.currentTimeMillis();
		unreachable.values().removeIf(t -> t < now);
		out.addAll(unreachable.keySet());
		return out;
	}

	/** Standing blocks Baritone couldn't reach, until when (3 minutes). */
	private static final Map<BlockPos, Long> unreachable = new HashMap<>();

	/** True if the block's space (or its other half's) holds something that has to be broken first. */
	private static boolean obstructed(Level level, MaterialReport.Pending b) {
		// ("it places the top slab, flags it as wrong and destroys it; it should just put the other
		// slab onto it"): a single slab of the same kind where a double is wanted is half done, not in the way.
		if (wantsDouble(b.state()) && halfOf(level.getBlockState(b.pos()), b.state()))
			return false;
		if (blocking(level.getBlockState(b.pos())) && !isDone(level, b))
			return true;
		return MultiBlocks.isMultiPart(b.state()) && blocking(level.getBlockState(MultiBlocks.partnerPos(b.pos(), b.state())));
	}

	/** True if the state occupies its space (not air and not replaceable like grass, snow layers, water). */
	private static boolean blocking(BlockState s) {
		return !s.isAir() && !s.canBeReplaced();
	}

	/** True if the player's hitbox overlaps the block's space (placing would fail). */
	private static boolean intersects(LocalPlayer player, MaterialReport.Pending b) {
		Level lv = Minecraft.getInstance().level;
		if (lv != null && b.state().getCollisionShape(lv, b.pos()).isEmpty())
			return false; // a torch can go where the player stands
		AABB box = player.getBoundingBox();
		if (box.intersects(new AABB(b.pos())))
			return true;
		return MultiBlocks.isMultiPart(b.state()) && box.intersects(new AABB(MultiBlocks.partnerPos(b.pos(), b.state())));
	}

	// ------------------------------------------------------------------ order of operations

	/** True if the position holds a non-replaceable block. */
	private static boolean solid(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return !s.isAir() && !s.canBeReplaced();
	}

	/**
	 * How boxed in a block will be: neighbours that are solid now, filled in this batch, or part of
	 * the finished build. Higher = place it sooner, before it gets walled in.
	 */
	private static int enclosure(Level level, BlockPos p) {
		var schematic = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		int n = 0;
		for (Direction d : Direction.values()) {
			BlockPos q = p.relative(d);
			if (pendingSet.contains(q) || TrapDetector.futureSolid(level, schematic, q))
				n++;
		}
		// Blocks that are already down to their last opening jump the queue.
		if (TrapDetector.aboutToBeTrapped(level, schematic, p))
			n += 10;
		return n;
	}

	/** If placing at {@code p} would leave a still-empty pending neighbour walled in on all six sides, returns it. */
	private static @Nullable BlockPos sealedBy(Level level, BlockPos p) {
		for (Direction d : Direction.values()) {
			BlockPos n = p.relative(d);
			if (!pendingSet.contains(n) || solid(level, n))
				continue;
			int walls = 0;
			for (Direction d2 : Direction.values()) {
				BlockPos m = n.relative(d2);
				if (m.equals(p) || solid(level, m))
					walls++;
			}
			if (walls == 6)
				return n;
		}
		return null;
	}

	/** True if any of the six neighbours is solid (something to place against now). */
	private static boolean hasSolidNeighbor(Level level, BlockPos p) {
		for (Direction d : Direction.values())
			if (solid(level, p.relative(d)))
				return true;
		return false;
	}

	/** True if any neighbour will be filled later in this batch (something to place against later). */
	private static boolean hasPendingNeighbor(BlockPos p) {
		for (Direction d : Direction.values())
			if (pendingSet.contains(p.relative(d)))
				return true;
		return false;
	}

	/**
	 * For a stair (or any other turned/special block) with no way to place it, takes out the
	 * one build block that would open a way ({@link PlacementPlanner#blockersFor}), if it's allowed:
	 * only during a build, only a block the schematic wants there and that's already right, never a
	 * stair or any turned/special block (taking those out would loop), nothing with contents (chests,
	 * signs), not the floor under the bot, never the same block twice, at most two per target, and only
	 * when one of that block is in the inventory to put it back with (glass doesn't drop itself).
	 */
	private static boolean tryRemoveBlocker(LocalPlayer player, Level level) {
		// (log watch: a dark oak stair walled in on all six sides, loose dirt east, west and on top, "No legit way"
		// from the placer and "no spot to place it from" from the planner, until the cleanup at the very end): loose dirt
		// (dirt where the schematic wants nothing, i.e. scaffolding left from an earlier support, pillar or Baritone)
		// counts as a blocker too, for any block: it's taken out and not put back (the cleanup would only take it anyway).
		if (current == null || !BuildController.isActiveWork())
			return false;
		boolean sp = special(current.state());
		BlockPos target = current.pos();
		if (removalsFor.getOrDefault(target, 0) >= 2)
			return false;
		var schematic = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		if (schematic == null)
			return false;
		BlockPos under = player.blockPosition().below();
		List<BlockPos> blockers = PlacementPlanner.blockersFor(level, player, target, current.state(), current.item(), avoid(current), p -> {
			if (p.equals(target) || p.equals(under) || removedForAccess.contains(p) || pendingSet.contains(p))
				return false;
			BlockState actual = level.getBlockState(p);
			BlockState want = PlacementReader.effective(schematic.getBlockState(p));
			if (looseDirt(actual, want))
				return true;
			if (!sp)
				return false;
			// A furnace (or smoker, blast furnace) the bot put on top of a hopper still to place, sealing it in, may
			// come out for the hopper and go back after (it was just placed: nothing in it).
			boolean furnaceOverHopper = current.state().getBlock() instanceof net.minecraft.world.level.block.HopperBlock
					&& actual.getBlock() instanceof net.minecraft.world.level.block.AbstractFurnaceBlock;
			if (actual.isAir() || (actual.hasBlockEntity() && !furnaceOverHopper) || actual.getBlock() instanceof net.minecraft.world.level.block.StairBlock)
				return false;
			if (want.isAir() || !PlacementPlanner.plannedMatch(actual, want) || (special(want) && !furnaceOverHopper))
				return false;
			Item back = want.getBlock().asItem();
			// The furnace itself comes back when broken with a pickaxe (glass doesn't, hence the check)
			if (furnaceOverHopper && net.travelboy.minestructor.compat.Inv.has(player.getInventory(), st -> st.is(net.minecraft.tags.ItemTags.PICKAXES)))
				return true;
			return back != net.minecraft.world.item.Items.AIR && haveItem(player, back);
		});
		if (blockers.isEmpty())
			return false;
		BlockPos b = blockers.get(0);
		for (BlockPos c : blockers) // Loose dirt first (nothing to put back)
			if (looseDirt(level.getBlockState(c), PlacementReader.effective(schematic.getBlockState(c)))) {
				b = c;
				break;
			}
		removalsFor.merge(target, 1, Integer::sum);
		removedForAccess.add(b);
		removing = b;
		if (looseDirt(level.getBlockState(b), PlacementReader.effective(schematic.getBlockState(b))))
			Scaffold.clearingNow(List.of(b)); // A plan may still protect it; it's in the way now
		ToolManager.prepareFor(List.of(level.getBlockState(b)));
		baritone().getPathingBehavior().cancelEverything();
		BaritoneProfile.allowBuildBreaks(true); // Before Baritone plans the removal
		baritone().getBuilderProcess().clearArea(b, b);
		step = Step.REMOVE;
		timer = 0;
		return true;
	}

	/** Dirt where the schematic wants nothing: scaffolding, free to take out. */
	private static boolean looseDirt(BlockState actual, BlockState want) {
		return want.isAir() && Scaffold.isScaffoldItem(actual.getBlock().asItem());
	}

	/** Stairs and every other block placed by its click (turned, two-part, item-decided): never taken out. */
	private static boolean special(BlockState s) {
		return s.getBlock() instanceof net.minecraft.world.level.block.StairBlock || PlacementSim.orientationMatters(s) || PlacementSim.itemDecidesPlacement(s.getBlock())
				|| MultiBlocks.isMultiPart(s);
	}

	/** REMOVE step: waits for Baritone to take the block out (max 30 s), then plans the current block again. */
	private static void removeTick(LocalPlayer player, Level level) {
		timer++;
		boolean busy = baritone().getBuilderProcess().isActive();
		if (busy && timer < 600)
			return;
		if (busy)
			baritone().getPathingBehavior().cancelEverything();
		BlockPos b = removing;
		removing = null;
		Scaffold.clearingNow(List.of());
		if (b != null && !level.getBlockState(b).isAir())
			problem("Couldn't take out the block at " + fmt(b) + " to make room for " + (current != null ? name(current) : "a block"));
		if (current == null) {
			step = Step.NEXT;
			return;
		}
		makePlans(player, level);
	}

	/** True if {@code actual} is a single (top or bottom) slab of the same kind as the slab {@code want}. */
	private static boolean halfOf(BlockState actual, BlockState want) {
		return actual.getBlock() == want.getBlock() && actual.hasProperty(BlockStateProperties.SLAB_TYPE)
				&& actual.getValue(BlockStateProperties.SLAB_TYPE) != net.minecraft.world.level.block.state.properties.SlabType.DOUBLE;
	}

	/** True for a slab the schematic wants doubled. */
	private static boolean wantsDouble(BlockState s) {
		return s.hasProperty(BlockStateProperties.SLAB_TYPE) && s.getValue(BlockStateProperties.SLAB_TYPE) == net.minecraft.world.level.block.state.properties.SlabType.DOUBLE;
	}

	/**
	 * A way to the current block when nothing next to it is solid. Searches outward from it (up
	 * to 6 steps, downward and sideways first) for a chain of empty spots ending next to something
	 * solid. First through spots the schematic itself wants filled (that's just building more of the
	 * build: "expand that section until it makes sense"), with items in the inventory for each; if there
	 * is no such chain, through spots the schematic leaves empty, filled with temporary dirt (taken down
	 * with the other scaffolding at the end). The chain is queued from the solid end, then this block.
	 */
	private static boolean tryBridge(LocalPlayer player, Level level) {
		if (current == null)
			return false;
		BlockPos target = current.pos();
		bridgeTried.add(target);
		var schematic = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		if (schematic == null)
			return false;
		// 1) the build's own blocks
		List<BlockPos> chain = bridgePath(level, target, p -> {
			BlockState want = PlacementReader.effective(schematic.getBlockState(p));
			if (want.isAir() || PlacementPlanner.plannedMatch(level.getBlockState(p), want) || !level.getBlockState(p).canBeReplaced())
				return false;
			// (test log: "building 4 blocks of the build first to reach Lantern", then "no legit way for
			// Oak Log [axis=x]: no face around it can give that block at all", every 5 s, over and over): a
			// bridge is placed in mid-air, one block against the last, so only blocks that come out right
			// whichever face they're clicked on can be bridge steps. Turned blocks (logs on their side,
			// stairs, slabs...) need a particular face and wait for their real neighbours instead.
			if (special(want))
				return false;
			Item it = buildItem(want);
			return it != null && haveItem(player, it);
		});
		if (!chain.isEmpty()) {
			queue.addFirst(current);
			for (int i = 0; i < chain.size(); i++) {
				BlockPos p = chain.get(i);
				BlockState want = PlacementReader.effective(schematic.getBlockState(p));
				queue.addFirst(new MaterialReport.Pending(p, want, buildItem(want)));
				pendingSet.add(p);
			}
			MinestructorMod.LOGGER.info("Minestructor placer: building {} blocks of the build first to reach {} at {}", chain.size(), name(current), fmt(target));
			current = null;
			step = Step.NEXT;
			return true;
		}
		// 2) temporary dirt where the build stays empty
		if (!allowPillars)
			return false;
		// Not while the build's own block under the target is still missing: that block goes in first
		// (the target is then placed on top of it), never dirt beside it to place the upper block first.
		BlockState under = PlacementReader.effective(schematic.getBlockState(target.below()));
		if (!under.isAir() && !PlacementPlanner.plannedMatch(level.getBlockState(target.below()), under))
			return false;
		if (!(CreativeSupply.active() || Scaffold.available(player) > 0)) {
			outOfDirt = true;
			return false;
		}
		// Never through a spot the finished build closes in (dirt there could never be taken down again)
		chain = bridgePath(level, target, p -> schematic.getBlockState(p).isAir() && level.getBlockState(p).canBeReplaced() && level.getFluidState(p).isEmpty()
				&& !Pockets.isPocket(level, schematic, p));
		if (!chain.isEmpty() && !CreativeSupply.active() && Scaffold.available(player) < chain.size())
			outOfDirt = true; // a dirt bridge would do, but there isn't enough dirt
		if (chain.isEmpty() || (!CreativeSupply.active() && Scaffold.available(player) < chain.size()))
			return false;
		recordSupports(target, chain);
		queue.addFirst(current);
		for (BlockPos p : chain)
			queue.addFirst(new MaterialReport.Pending(p, net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState(), net.minecraft.world.item.Items.DIRT));
		MinestructorMod.LOGGER.info("Minestructor placer: {} temporary dirt blocks to reach {} at {}", chain.size(), name(current), fmt(target));
		current = null;
		step = Step.NEXT;
		return true;
	}

	/**
	 * Shortest chain of spots accepted by {@code ok}, starting next to {@code target} and ending at a spot
	 * with a solid neighbour (other than the target), at most 6 long. Returned target side first (so
	 * queueing each with addFirst leaves the solid end at the front of the queue).
	 */
	private static List<BlockPos> bridgePath(Level level, BlockPos target, java.util.function.Predicate<BlockPos> ok) {
		Map<BlockPos, BlockPos> from = new HashMap<>();
		Deque<BlockPos> open = new ArrayDeque<>();
		Direction[] order = { Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP };
		Map<BlockPos, Integer> depth = new HashMap<>();
		for (Direction d : order) {
			BlockPos n = target.relative(d);
			if (ok.test(n) && !from.containsKey(n)) {
				from.put(n, target);
				depth.put(n, 1);
				open.add(n);
			}
		}
		while (!open.isEmpty()) {
			BlockPos p = open.poll();
			for (Direction d : Direction.values()) {
				BlockPos q = p.relative(d);
				if (!q.equals(target) && !from.containsKey(q) && solid(level, q)) {
					// p touches something solid: done. Walk back to the target.
					List<BlockPos> out = new ArrayList<>();
					for (BlockPos c = p; !c.equals(target); c = from.get(c))
						out.add(c);
					java.util.Collections.reverse(out); // target side first
					return out;
				}
			}
			int dp = depth.get(p);
			if (dp >= 6)
				continue;
			for (Direction d : order) {
				BlockPos q = p.relative(d);
				if (q.equals(target) || from.containsKey(q) || !ok.test(q))
					continue;
				from.put(q, p);
				depth.put(q, dp + 1);
				open.add(q);
			}
		}
		return List.of();
	}

	/** The item that places this schematic state (Litematica's own lookup), or null. */
	private static @Nullable Item buildItem(BlockState want) {
		var stack = fi.dy.masa.litematica.materials.MaterialCache.getInstance().getRequiredBuildItemForState(want);
		return stack == null || stack.isEmpty() ? null : stack.getItem();
	}

	/**
	 * Queues a temporary dirt support for the current block (then the block itself), if there's a
	 * spot for one and dirt to use. True if it did.
	 */
	private static boolean trySupport(LocalPlayer player, Level level) {
		if (current == null || !allowPillars || !(CreativeSupply.active() || Scaffold.available(player) > 0))
			return false;
		BlockPos support = supportSpot(level, current.pos(), current.state());
		List<BlockPos> chain = List.of();
		if (support == null) {
			// (test log: "no legit way for Oak Log [axis=z] at 44 -57 -3 ... 5: no face around it can give that
			// block at all", a row of sideways logs in mid-air; feedback: "put a dirt where it needs to in order to get
			// the orientation right, then keep placing logs on that first one"): the right spot for the dirt (at the
			// end of the row, on the log's axis) had nothing to stand on itself. It now gets a short dirt bridge
			// from the nearest solid block, then the dirt, then the first log against it; the rest of the row goes
			// on against each other. All of it is taken down with the scaffolding.
			var schematic = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
			BlockPos p = current.pos();
			for (BlockPos s : supportCandidates(level, p, current.state())) {
				List<BlockPos> c = bridgePath(level, s, q -> !q.equals(p) && schematic != null && schematic.getBlockState(q).isAir() && !Pockets.isPocket(level, schematic, q)
						&& level.getBlockState(q).canBeReplaced() && level.getFluidState(q).isEmpty());
				if (!c.isEmpty() && (CreativeSupply.active() || Scaffold.available(player) >= c.size() + 1)) {
					support = s;
					chain = c;
					break;
				}
			}
			if (support == null)
				return false;
			MinestructorMod.LOGGER.info("Minestructor placer: {} dirt blocks to set up the right face for {} at {}", chain.size() + 1, name(current), fmt(p));
		}
		supportTried.add(current.pos());
		List<BlockPos> dirt = new ArrayList<>(chain);
		dirt.add(support);
		recordSupports(current.pos(), dirt);
		queue.addFirst(current);
		queue.addFirst(new MaterialReport.Pending(support, net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState(), net.minecraft.world.item.Items.DIRT));
		for (BlockPos q : chain) // target side first: the solid end ends up at the front of the queue
			queue.addFirst(new MaterialReport.Pending(q, net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState(), net.minecraft.world.item.Items.DIRT));
		current = null;
		step = Step.NEXT;
		return true;
	}

	/**
	 * Empty spots beside {@code p} (not part of the build) that a click on gives the wanted state, in
	 * {@link #supportSpot}'s order, whether or not they have anything to stand on yet.
	 */
	private static List<BlockPos> supportCandidates(Level level, BlockPos p, BlockState want) {
		var schematic = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		List<BlockPos> out = new ArrayList<>();
		for (Direction d : new Direction[] { Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP }) {
			BlockPos s = p.relative(d);
			if (solid(level, s) || (schematic != null && !schematic.getBlockState(s).isAir()) || !level.getBlockState(s).canBeReplaced())
				continue;
			if (schematic != null && Pockets.isPocket(level, schematic, s))
				continue; // Closed in once the build is done
			if (PlacementPlanner.canPlaceAgainst(p, want, s))
				out.add(s);
		}
		return out;
	}

	/**
	 * An empty spot beside {@code p} (not part of the build) where a temporary dirt block can itself be
	 * placed, and that a click on gives the wanted state ({@link PlacementPlanner#canPlaceAgainst}): a
	 * top-half stair or slab gets it above or beside, never below. Order: the side the
	 * block's own placement prefers (below for bottom halves, above for top halves), then the side a
	 * stair faces, then the others.
	 */
	private static @Nullable BlockPos supportSpot(Level level, BlockPos p, BlockState want) {
		var schematic = fi.dy.masa.litematica.world.SchematicWorldHandler.getSchematicWorld();
		List<Direction> order = new ArrayList<>();
		boolean top = (want.hasProperty(BlockStateProperties.HALF) && want.getValue(BlockStateProperties.HALF) == net.minecraft.world.level.block.state.properties.Half.TOP)
				|| (want.hasProperty(BlockStateProperties.SLAB_TYPE) && want.getValue(BlockStateProperties.SLAB_TYPE) == net.minecraft.world.level.block.state.properties.SlabType.TOP);
		order.add(top ? Direction.UP : Direction.DOWN);
		if (want.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
			Direction f = want.getValue(BlockStateProperties.HORIZONTAL_FACING);
			order.add(f);
			order.add(f.getClockWise());
			order.add(f.getCounterClockWise());
			order.add(f.getOpposite());
		} else
			order.addAll(List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST));
		order.add(top ? Direction.DOWN : Direction.UP);
		for (Direction d : order) {
			BlockPos s = p.relative(d);
			if (solid(level, s) || (schematic != null && !schematic.getBlockState(s).isAir()))
				continue;
			if (schematic != null && Pockets.isPocket(level, schematic, s))
				continue; // Closed in once the build is done
			if (!PlacementPlanner.canPlaceAgainst(p, want, s))
				continue;
			for (Direction d2 : Direction.values()) {
				BlockPos q = s.relative(d2);
				if (!q.equals(p) && solid(level, q))
					return s;
			}
		}
		return null;
	}

	/** Removes and returns the queued block at {@code pos}, or null. */
	/** A queued block (a hopper) that has to be clicked against the block at {@code pos} and isn't in yet. */
	private static MaterialReport.@Nullable Pending dependentInQueue(Level level, BlockPos pos) {
		for (MaterialReport.Pending b : queue) {
			BlockPos dep = ChestPairs.dependsOn(b.pos(), b.state());
			if (dep != null && dep.equals(pos) && !isDone(level, b))
				return b;
		}
		return null;
	}

	private static MaterialReport.@Nullable Pending removeFromQueue(BlockPos pos) {
		for (var it = queue.iterator(); it.hasNext();) {
			MaterialReport.Pending b = it.next();
			if (b.pos().equals(pos)) {
				it.remove();
				return b;
			}
		}
		return null;
	}

	/** True if {@code other} is the second half of the double chest at {@code chest}. */
	private static boolean isOtherChestHalf(Level level, BlockPos chest, BlockPos other) {
		BlockState s = level.getBlockState(chest);
		return s.getBlock() instanceof net.minecraft.world.level.block.ChestBlock
				&& s.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) != net.minecraft.world.level.block.state.properties.ChestType.SINGLE
				&& chest.relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(s)).equals(other);
	}

	/**
	 * A ray from the eye that really hits the block at {@code p} (or the other half of a door/double
	 * chest), within reach, or null if it's hidden. Tries the centre and six offsets of +-0.3/0.25 so
	 * a partly hidden block can still be clicked on its visible part. Used for "legit" interaction:
	 * the bot only clicks what a player could actually see and reach.
	 */
	static @Nullable BlockHitResult visibleHit(Level level, LocalPlayer player, BlockPos p) {
		Vec3 eye = player.getEyePosition();
		Vec3 c = Vec3.atCenterOf(p);
		List<Vec3> aims = new ArrayList<>(List.of(c, c.add(0, 0.3, 0), c.add(0, -0.3, 0), c.add(0.25, 0, 0), c.add(-0.25, 0, 0), c.add(0, 0, 0.25), c.add(0, 0, -0.25)));
		// ("can't get to the door to close it"): an open door or a trapdoor is a thin panel at the
		// edge of its block; aim at the centres of its real shape (both door halves) as well.
		for (BlockPos q : level.getBlockState(p).getBlock() instanceof DoorBlock ? new BlockPos[] { p, p.above() } : new BlockPos[] { p })
			for (AABB box : level.getBlockState(q).getShape(level, q).toAabbs()) {
				Vec3 bc = box.getCenter().add(q.getX(), q.getY(), q.getZ());
				aims.add(bc);
				aims.add(bc.add(0, (box.maxY - box.minY) * 0.3, 0));
				aims.add(bc.add(0, -(box.maxY - box.minY) * 0.3, 0));
			}
		for (Vec3 aim : aims) {
			Vec3 to = eye.add(aim.subtract(eye).normalize().scale(PlacementPlanner.REACH + 0.5));
			BlockHitResult r = level.clip(new net.minecraft.world.level.ClipContext(eye, to, net.minecraft.world.level.ClipContext.Block.OUTLINE,
					net.minecraft.world.level.ClipContext.Fluid.NONE, player));
			boolean sameBlock = r.getBlockPos().equals(p)
					|| (level.getBlockState(p).getBlock() instanceof DoorBlock && r.getBlockPos().equals(p.above())) // either half of a door
					|| isOtherChestHalf(level, p, r.getBlockPos());
			if (r.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && sameBlock && eye.distanceTo(r.getLocation()) <= PlacementPlanner.REACH + 0.2)
				return r;
		}
		return null;
	}

	/** True if the item is available (always true in creative supply mode). */
	private static boolean haveItem(LocalPlayer player, Item item) {
		return CreativeSupply.active() || findItemSlot(player, item) >= 0;
	}

	/** Inventory index (0-35) holding the item, or -1. */
	private static int findItemSlot(LocalPlayer player, Item item) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(item))
				return i;
		return -1;
	}

	/**
	 * Puts the item in the main hand: from the creative menu in creative mode, otherwise from the
	 * hotbar or by swapping it in from the main inventory. Returns whether the hand now holds it.
	 */
	static boolean selectItem(LocalPlayer player, Item item) {
		Minecraft mc = Minecraft.getInstance();
		Inventory inv = player.getInventory();
		if (CreativeSupply.active()) {
			int slot = CreativeSupply.give(item);
			if (slot < 0)
				return false;
			inv.selected = slot;
			return true;
		}
		int slot = findItemSlot(player, item);
		if (slot < 0)
			return false;
		if (Inventory.isHotbarSlot(slot)) {
			inv.selected = slot;
			return true;
		}
		// Into the hotbar rotation (Hotbar), not vanilla's "suitable" slot, which could push out
		// the pickaxe or the scaffolding dirt.
		int hotbar = Hotbar.bring(player, slot, java.util.Set.of());
		if (hotbar < 0)
			return false;
		inv.selected = hotbar;
		return inv.getItem(hotbar).is(item);
	}

	/** Display name of the block's item. */
	private static String name(MaterialReport.Pending b) {
		return MaterialReport.itemName(b.item());
	}

	/** "x y z" for messages. Shared by many classes. */
	/** One line for the fall log: whether the placer runs, its step and the block it's on. */
	static String debugState() {
		return !active ? "idle" : step + (current != null ? " " + name(current) + " at " + fmt(current.pos()) : "");
	}

	static String fmt(BlockPos p) {
		return p.getX() + " " + p.getY() + " " + p.getZ();
	}

	/** Records a human-readable problem for the owner to show. */
	private static void problem(String text) {
		problems.add(text);
	}

	/** The local player's Baritone instance. */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
