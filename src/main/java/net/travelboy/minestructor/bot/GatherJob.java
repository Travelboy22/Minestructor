package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Collects a raw material from the surface: chops trees, digs sand / gravel / clay / dirt, picks
 * flowers, pumpkins and so on (project mode).
 *
 * <h2>How</h2>
 * <ol>
 *   <li><b>SCAN</b>: looks for target blocks in loaded chunks around the base (radius
 *       {@link BotConfig#projRadius}), a few chunks per tick so the game never stutters, spiralling
 *       outward. Only the band near each column's surface is checked (from the
 *       {@code MOTION_BLOCKING_NO_LEAVES} heightmap the client has): blocks you'd see walking around,
 *       never buried ones (no x-ray). Candidates must be exposed to air and outside
 *       {@link BaseLayout#isProtected protected areas}.</li>
 * <li>Logs count only as part of a natural tree ({@link Trees}, Every kind): a trunk standing on its
 *       ground with natural (non-persistent) leaves round its tops. Player-built log walls are never touched.</li>
 *   <li><b>CLEAR</b>: Baritone breaks the nearest candidate: for a tree, every block of it ({@link Trees#body}: branches,
 * bends, 2x2 trunks, roots), the block otherwise ({@code clearArea}), with the right tool prepared
 *       ({@link ToolManager}).</li>
 *   <li><b>COLLECT</b>: picks up the drops ({@link DropCollector}); for trees also saplings, sticks
 * and apples. The tree is planted back with its sapling when enough are carried (four for a 2x2 trunk).</li>
 * </ol>
 * Ends when the wanted amount was gathered, the inventory is (almost) full, nothing more is found
 * within range, or after 6 minutes (the controller re-plans and may come back).
 */
final class GatherJob {
	private enum Stage {
		SCAN, PICK, CLEAR, CLEANUP, COLLECT, REPLANT, DONE
	}

	/** Blocks that were empty around the tree before chopping (to find Baritone's scaffolding after). */
	private static final Set<BlockPos> airBefore = new HashSet<>();
	/**
	 * Take Baritone's tree scaffolding down afterwards: only for gathering near the base ({@link #start}),
	 * not on an expedition, where a few blocks of dirt to get over a hill are fine to leave.
	 */
	private static boolean tidy = false, tidyStart = false;
	/**
	 * A run for the Survival tab's woodcutting / gathering ({@link OutdoorJob}, {@link #startSurvival}). Trees are
	 * chopped inside the base too (a tree farm usually is: the natural-tree check already keeps log walls safe), its
	 * scaffolding there is taken down, and every chopped single trunk that couldn't be replanted is reported
	 * ({@link #takeUnplanted}), so the job can plant it once saplings have dropped.
	 */
	private static boolean survival = false, survivalStart = false;
	/** Chopped trees with no sapling planted yet (where and what), and every chopped trunk spot. */
	private static final List<Trees.Replant> unplanted = new ArrayList<>();
	private static final List<BlockPos> chopped = new ArrayList<>();

	/** The chopped trees the last runs couldn't replant (and forgets them here). */
	static List<Trees.Replant> takeUnplanted() {
		List<Trees.Replant> out = new ArrayList<>(unplanted);
		unplanted.clear();
		return out;
	}

	/** Every trunk chopped since the last call (for picking up saplings around them later). */
	static List<BlockPos> takeChopped() {
		List<BlockPos> out = new ArrayList<>(chopped);
		chopped.clear();
		return out;
	}

	/**
	 * A Survival-tab run ({@link OutdoorJob}): {@code count} of the source's items within {@code radius} blocks of
	 * {@code c}, chopping trees in the base too and tidying up its scaffolding.
	 */
	static void startSurvival(ItemSources.Source src, int count, BlockPos c, int radius) {
		tidyStart = true;
		survivalStart = true;
		startAt(src, count, c, radius);
	}

	/** True if a tree base at {@code p} may be chopped (in a survival run, inside the base too). */
	private static boolean treeAllowed(BlockPos p) {
		if (survival)
			return !BaseLayout.inBuildBox(p, 2) && !BaseLayout.inFarm(p);
		return !BaseLayout.isProtected(p);
	}

	/** At most this many blocks count as tree scaffolding (more is something else, left alone). */
	private static final int MAX_SCAFFOLD = 12;
	/** Scaffolding left by the chop, to break before moving on (top first). */
	private static final java.util.ArrayDeque<BlockPos> scaffold = new java.util.ArrayDeque<>();

	private static final int MAX_TICKS = 6 * 60 * 20;

	private static Stage stage = Stage.DONE;
	private static ItemSources.@Nullable Source source;
	private static Set<Block> blocks = Set.of();
	private static Set<Item> goalItems = Set.of();
	private static int goal;
	private static int startCount;
	private static boolean trees;
	private static int ticks;
	private static int timer;
	private static int epochSeen;
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();

	// scanning
	private static BlockPos center = BlockPos.ZERO;
	private static int ring;
	private static int maxRing;
	private static final List<int[]> ringChunks = new ArrayList<>();
	private static int ringIndex;
	private static final List<BlockPos> candidates = new ArrayList<>();
	private static final Set<BlockPos> blacklist = new HashSet<>();
	private static boolean scanExhausted;

	// current target
	private static @Nullable BlockPos target;
	private static BlockPos clearMin = BlockPos.ZERO, clearMax = BlockPos.ZERO;
	private static @Nullable DropCollector collector;
	/** How to plant the current tree back (worked out before chopping it), or null. */
	private static Trees.@Nullable Replant replantPlan;

	private GatherJob() {
	}

	/** True while a gathering run is going on. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** How the last run ended (for chat / the sidebar). */
	static String finalMessage() {
		return finalMessage;
	}

	/** Problems met during the last run (unreachable spots...), for the controller to report. */
	static List<String> problems() {
		return problems;
	}

	/**
	 * Forgets the blacklist of unreachable spots (new world, or a fresh project). Within one project
	 * the list is kept across runs on purpose, so a tree Baritone can't reach isn't tried every time.
	 */
	static void reset() {
		blacklist.clear();
	}

	/** Items gathered so far on this run. */
	static int gathered() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p == null ? 0 : Math.max(0, countGoal(p) - startCount);
	}

	/** Radius of the current search (blocks), for messages. */
	private static int searchRadius = 0;
	/** True if the last run found none of its blocks anywhere in range (see {@link #nothingFound()}). */
	private static boolean nothingFound = false;

	/**
	 * Starts gathering {@code count} of the source's items around the base (within
	 * {@link BotConfig#projRadius}).
	 */
	static void start(ItemSources.Source src, int count) {
		tidyStart = true;
		// Dirt comes from one pit away from everything else, dug down a few blocks, instead of holes all
		// over the base.
		if (src.items().contains(Items.DIRT)) {
			BlockPos pit = pitSpot(null);
			if (pit != null) {
				startAt(src, count, pit, 16);
				pitCenter = pit;
				pitsTried = 0;
				return;
			}
		}
		startAt(src, count, BaseLayout.center(), BotConfig.projRadius);
	}

	/** Sideways radius and depth of a dirt pit (7x7, 3 deep: about 150 dirt). */
	private static final int PIT_RADIUS = 3, PIT_DEPTH = 3;
	/** Atlas key the current dirt pit is remembered under. */
	private static final String PIT_KEY = "pit:dirt";
	/** The dirt pit this run digs (null = an ordinary run). */
	private static @Nullable BlockPos pitCenter;
	private static int pitsTried = 0;

	/**
	 * The dirt pit: the remembered one if it's loaded, else a new spot 16-48 blocks from the base
	 * centre on grass or dirt, at least 10 blocks from anything else going on
	 * ({@link BaseLayout#nearWork}), dry, and not in a danger zone. Remembered in the {@link Atlas}.
	 *
	 * @param not a pit to skip (just used up), or null
	 */
	private static @Nullable BlockPos pitSpot(@Nullable BlockPos not) {
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return null;
		BlockPos c = BaseLayout.center();
		BlockPos known = Atlas.nearestPlace(PIT_KEY, c);
		if (known != null && !known.equals(not) && level.isLoaded(known) && known.distSqr(c) < 64 * 64)
			return known;
		for (int r = 16; r <= 48; r += 4)
			for (int a = 0; a < 16; a++) {
				double ang = Math.PI * 2 * a / 16;
				int x = c.getX() + (int) Math.round(Math.cos(ang) * r), z = c.getZ() + (int) Math.round(Math.sin(ang) * r);
				if (!level.getChunkSource().hasChunk(x >> 4, z >> 4))
					continue;
				BlockPos top = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1, z);
				BlockState st = level.getBlockState(top);
				if (!(st.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK) || st.is(net.minecraft.world.level.block.Blocks.DIRT)) || top.equals(not)
						|| (not != null && top.distSqr(not) < 64))
					continue;
				if (BaseLayout.nearWork(top, 10) || BaseLayout.nearWater(level, top, 6) || Guardian.inDangerZone(top) || Guardian.inWetZone(top))
					continue;
				Atlas.remember(PIT_KEY, top);
				return top;
			}
		return null;
	}

	/**
	 * True if the last run ended because none of its blocks exist in range (not merely "got some").
	 * The project then sends an expedition ({@link ExpeditionJob}) to find them further away.
	 */
	static boolean nothingFound() {
		return nothingFound;
	}

	/** The source of the last run (for sending an expedition after it), or null. */
	static ItemSources.@Nullable Source lastSource() {
		return source;
	}

	/** How many the last run was asked to gather. */
	static int lastGoal() {
		return goal;
	}

	/**
	 * Starts gathering {@code count} of the source's items within {@code radius} blocks of {@code c}
	 * (an expedition gathers around the place it found, far from the base).
	 */
	static void startAt(ItemSources.Source src, int count, BlockPos c, int radius) {
		LocalPlayer player = Minecraft.getInstance().player;
		problems.clear();
		finalMessage = "";
		nothingFound = false;
		pitCenter = null;
		tidy = tidyStart; // only runs from start() (near the base), never an expedition's (startAt)
		tidyStart = false;
		survival = survivalStart;
		survivalStart = false;
		searchRadius = Math.max(16, radius);
		if (player == null || src.blocks().isEmpty()) {
			stage = Stage.DONE;
			finalMessage = "Nothing to gather.";
			return;
		}
		source = src;
		blocks = src.blocks();
		goalItems = src.items();
		trees = false;
		for (Block b : blocks)
			if (b.defaultBlockState().is(BlockTags.LOGS))
				trees = true;
		goal = Math.max(1, count);
		startCount = countGoal(player);
		ticks = 0;
		epochSeen = Guardian.epoch();
		center = c;
		ring = -1;
		maxRing = Math.max(1, searchRadius / 16);
		ringChunks.clear();
		ringIndex = 0;
		candidates.clear();
		scanExhausted = false;
		target = null;
		collector = null;
		stage = Stage.SCAN;
	}

	/** Stops at once: cancels Baritone (and with it the clear-area process), any sapling placement and the drop pickup. */
	static void cancel() {
		if (stage != Stage.DONE) {
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
			BlockPlacer.cancel();
			ChopHelper.cancel();
		}
		if (collector != null)
			collector.cancel();
		stage = Stage.DONE;
	}

	/** One line for the sidebar: what's being looked for / chopped / picked up, with progress. */
	static String activity() {
		String what = source != null ? source.label().toLowerCase() : "materials";
		return switch (stage) {
			case SCAN -> "Looking for " + what + " (" + Math.max(0, ring) * 16 + " blocks out)";
			case PICK, CLEAR -> (trees ? "Chopping a tree" : "Collecting " + what) + (target != null ? " at " + BlockPlacer.fmt(target) : "") + " (" + gathered() + "/" + goal + ")";
			case CLEANUP -> "Taking down the scaffolding (" + scaffold.size() + " left)";
			case COLLECT -> "Picking up " + what + " (" + gathered() + "/" + goal + ")";
			case REPLANT -> "Planting a sapling";
			case DONE -> finalMessage;
		};
	}

	/**
	 * Called every client tick by {@link ProjectController} while the job runs. Waits while
	 * {@link Guardian} fights; after a fight (epoch change) the current target goes back into the
	 * candidate list and the job re-picks from where the player now is. Stages: SCAN (a few chunks per
	 * tick), PICK (nearest candidate, start Baritone's clearArea), CLEAR (wait for Baritone, max 45 s),
	 * COLLECT (drops), REPLANT (sapling).
	 */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || mc.gameMode == null) {
			cancel();
			return;
		}
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			if (stage == Stage.CLEAR || stage == Stage.CLEANUP || stage == Stage.COLLECT || stage == Stage.REPLANT) {
				ChopHelper.cancel();
				BlockPlacer.cancel();
				stage = Stage.PICK; // re-pick from where we are now; the target is still a candidate if not done
				if (target != null && !candidates.contains(target))
					candidates.add(target);
			}
		}
		if (++ticks > MAX_TICKS) {
			finish("Gathered " + gathered() + " " + label() + " (stopping to re-plan).");
			return;
		}
		switch (stage) {
			case SCAN -> scanStep(level, trees ? 2 : 6); // A tree check follows the whole tree: fewer chunks a tick
			case PICK -> pick(player, level);
			case CLEAR -> {
				timer++;
				// A tree is chopped by hand, deciding at once what to cut next (Baritone only for what can't be
				// reached from the ground)
				if (trees && treeTick(player, level))
					return;
				if (!trees && baritone().getBuilderProcess().isActive() && timer < 900)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (trees) {
					int left = logsLeft(level);
					if (left > 0 && target != null)
						problems.add("Left " + left + " log" + (left == 1 ? "" : "s") + " of the tree at " + BlockPlacer.fmt(target) + " out of reach");
				}
				if (target != null && stillTarget(level, target) && timer >= 900) {
					blacklist.add(target);
					problems.add("Couldn't reach the " + label() + " at " + BlockPlacer.fmt(target));
				} else if (target != null && stillTarget(level, target)) {
					blacklist.add(target); // Baritone gave up on it
				}
				// Scaffolding Baritone put up to reach the tree: take it down first (its drops are collected below).
				scaffold.clear();
				if (trees && tidy) {
					List<BlockPos> found = new ArrayList<>();
					// Never the build's dirt access stairs or anything in the base: only the pillar next to the tree.
					for (BlockPos q : airBefore)
						if (scaffoldBlock(level.getBlockState(q)) && !BaseLayout.inBuildBox(q, 3) && (survival || !BaseData.inBounds(q)) && !BaseData.inBurrow(q))
							found.add(q);
					found.sort(Comparator.comparingInt((BlockPos q) -> q.getY()).reversed());
					if (found.size() <= MAX_SCAFFOLD)
						scaffold.addAll(found);
				}
				if (!scaffold.isEmpty()) {
					stage = Stage.CLEANUP;
					timer = 0;
					BlockPos s0 = scaffold.peek();
					ToolManager.prepareFor(List.of(level.getBlockState(s0)));
					baritone().getBuilderProcess().clearArea(s0, s0);
					return;
				}
				startCollect();
			}
			case CLEANUP -> {
				timer++;
				if (baritone().getBuilderProcess().isActive() && timer < 300)
					return;
				baritone().getPathingBehavior().cancelEverything();
				scaffold.poll();
				while (!scaffold.isEmpty() && !scaffoldBlock(level.getBlockState(scaffold.peek())))
					scaffold.poll();
				if (!scaffold.isEmpty()) {
					BlockPos s0 = scaffold.peek();
					baritone().getBuilderProcess().clearArea(s0, s0);
					timer = 0;
					return;
				}
				startCollect();
			}
			case COLLECT -> {
				if (collector != null && !collector.tick())
					return;
				collector = null;
				if (trees && target != null && !stillTarget(level, target))
					chopped.add(target);
				Trees.Replant plan = replantPlan;
				if (trees && plan != null && tryReplant(player, level, plan)) {
					stage = Stage.REPLANT;
					return;
				}
				// Not enough saplings carried yet: planted later, once the leaves have dropped some
				if (survival && trees && plan != null && plantable(level, plan))
					unplanted.add(plan);
				stage = Stage.PICK;
			}
			case REPLANT -> {
				BlockPlacer.tick();
				if (!BlockPlacer.isActive())
					stage = Stage.PICK;
			}
			default -> {
			}
		}
	}

	/** Blocks Baritone builds pillars and bridges with. */
	private static boolean scaffoldBlock(BlockState s) {
		return s.is(net.minecraft.world.level.block.Blocks.DIRT) || s.is(net.minecraft.world.level.block.Blocks.COBBLESTONE)
				|| s.is(net.minecraft.world.level.block.Blocks.COBBLED_DEEPSLATE) || s.is(net.minecraft.world.level.block.Blocks.NETHERRACK);
	}

	/** Starts picking up the drops around the cleared area (wood, saplings, sticks, apples, scaffolding). */
	private static void startCollect() {
		Set<Item> wanted = new HashSet<>(goalItems);
		wanted.add(Items.DIRT);
		wanted.add(Items.COBBLESTONE);
		if (trees) {
			wanted.add(Items.STICK);
			wanted.add(Items.APPLE);
			wanted.add(Items.COCOA_BEANS); // jungle trunks
			wanted.addAll(Trees.saplings()); // Propagules, fungi, azaleas too
			for (Trees.Kind k : Trees.all())
				for (Block b : k.body())
					wanted.add(b.asItem()); // wood blocks and mangrove roots
		}
		AABB area = new AABB(clearMin.getX(), clearMin.getY(), clearMin.getZ(), clearMax.getX() + 1, clearMax.getY() + 1, clearMax.getZ() + 1).inflate(4, 3, 4);
		collector = new DropCollector(area, wanted, 240);
		stage = Stage.COLLECT;
	}

	/** The source's label in lower case ("oak logs", "sand"...), for messages. */
	private static String label() {
		return source != null ? source.label().toLowerCase() : "material";
	}

	/** Ends the run with a message (cancels whatever is still going on). */
	private static void finish(String message) {
		finalMessage = message;
		cancel();
		stage = Stage.DONE;
	}

	// ------------------------------------------------------------------ picking

	/**
	 * Ends the run when the goal is met or the inventory is full; otherwise drops stale candidates,
	 * takes the nearest one and hands it to Baritone's {@code clearArea}: the whole trunk for a tree
	 * ({@link Trees#body}), the single block otherwise. The right tool is prepared first.
	 */
	private static void pick(LocalPlayer player, Level level) {
		if (gathered() >= goal) {
			finish("Gathered " + gathered() + " " + label() + ".");
			return;
		}
		if (MenuClicker.freeSlots(player) <= 1) {
			finish("Inventory full after gathering " + gathered() + " " + label() + ".");
			return;
		}
		// Spots in an area it just had to run from (too many mobs) are dropped for this run.
		candidates.removeIf(p -> blacklist.contains(p) || !level.isLoaded(p) || !stillTarget(level, p) || Guardian.inDangerZone(p) || Guardian.inWetZone(p));
		if (candidates.isEmpty()) {
			// The dirt pit is dug out: start a new one nearby instead of giving up (or sending an expedition).
			BlockPos used = pitCenter;
			if (scanExhausted && used != null && pitsTried < 4) {
				Atlas.forget(PIT_KEY, used);
				BlockPos next = pitSpot(used);
				if (next != null) {
					pitsTried++;
					pitCenter = next;
					center = next;
					ring = -1;
					ringChunks.clear();
					ringIndex = 0;
					scanExhausted = false;
					stage = Stage.SCAN;
					return;
				}
			}
			if (scanExhausted) {
				nothingFound = gathered() == 0;
				finish(gathered() > 0 ? "Gathered " + gathered() + " " + label() + "; no more found within " + searchRadius + " blocks."
						: "No " + label() + " found within " + searchRadius + " blocks.");
				return;
			}
			stage = Stage.SCAN;
			return;
		}
		BlockPos feet = player.blockPosition();
		candidates.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
		BlockPos p = candidates.remove(0);
		target = p;
		replantPlan = null;
		List<BlockState> states = new ArrayList<>();
		if (trees) {
			// The whole tree, not just the straight part of the trunk
			treeLogs.clear();
			treeLogs.addAll(Trees.body(level, p)); // Whatever kind of tree
			chopTries = 0;
			extraLeaves.clear();
			helpTries = 0;
			treeTicks = 0;
			fallbackTries = 0;
			ChopHelper.cancel();
			ChopHelper.newTree();
			BlockPos[] box = bounds(treeLogs);
			clearMin = box[0];
			clearMax = box[1];
			// Remember what's empty around the tree, so pillars Baritone builds to reach the top can be
			// taken down afterwards ("when it uses dirt to scaffold up a tree, get rid of it").
			airBefore.clear();
			for (BlockPos q : BlockPos.betweenClosed(clearMin.offset(-3, -1, -3), clearMax.offset(3, 3, 3)))
				if (!level.getBlockState(q).isSolid())
					airBefore.add(q.immutable());
			states.add(level.getBlockState(p));
			replantPlan = Trees.replant(level, Trees.trunk(level, p), treeLogs); // Before it's gone
		} else {
			clearMin = p;
			clearMax = p;
			states.add(level.getBlockState(p));
		}
		ToolManager.prepareFor(states);
		baritone().getPathingBehavior().cancelEverything();
		if (trees)
			fallback = false; // TreeTick decides (by hand first)
		else
			baritone().getBuilderProcess().clearArea(clearMin, clearMax);
		timer = 0;
		stage = Stage.CLEAR;
	}

	/**
	 * (user, 22:42: "the chopper is bad. it should be picking trees and completely chopping the tree down, then
	 * moving to the next one. right now it's just breaking like 3 logs and moving onto the next tree"; the world: acacias,
	 * each with its bent part and branches, 2 to 8 logs, left floating): it only ever cleared the straight column above the
	 * base log, and acacia, big oak, dark oak, jungle and cherry trees grow sideways from there. Now the tree is every log
	 * connected to the base log (sideways and diagonally too, as branches grow), and Baritone's builder is given exactly
	 * those logs to break ({@link LogSchematic}: nothing else in the box counts, so the leaves are left to decay instead of
	 * being broken one by one). Logs still standing afterwards (out of reach the first time) get a second go.
	 */
	private static final Set<BlockPos> treeLogs = new HashSet<>();
	private static int chopTries = 0;
	/** Hands Baritone's builder the tree's logs still standing (breaking only those). */
	private static void chopLogs() {
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return;
		Set<BlockPos> left = new HashSet<>();
		for (BlockPos q : treeLogs)
			if (Trees.of(level.getBlockState(q)) != null)
				left.add(q);
		if (left.isEmpty())
			return;
		lastLeft = left.size();
		stallTicks = 0;
		Set<BlockPos> breakSet = new HashSet<>(left);
		for (BlockPos q : extraLeaves)
			if (level.getBlockState(q).getBlock() instanceof LeavesBlock)
				breakSet.add(q); // Only leaves found to be in the way
		BlockPos[] b = bounds(breakSet);
		baritone().getBuilderProcess().build("minestructor tree", new LogSchematic(b[0], b[1], breakSet), b[0]);
	}

	/** Logs of the current tree still standing. */
	private static int logsLeft(Level level) {
		int left = 0;
		for (BlockPos q : treeLogs)
			if (Trees.of(level.getBlockState(q)) != null)
				left++;
		return left;
	}

	/**
	 * (user, 24 Oct 19:43, about an earlier 5-second wait: "it should be instantaneous, this is a chopping tree
	 * thing, it should be quick with the decision making. why can't it just stand under a tree and break the logs above
	 * it, it was struggling with that"): the tree is chopped by hand ({@link ChopHelper}) from the start, one log after
	 * the other with no waiting: whatever log is in view from where it stands is cut at once (lowest first); when none is,
	 * it walks to the nearest spot that sees one (straight under the trunk once its bottom log is gone, which sees every
	 * log above within reach), breaking only leaves really in the way. Baritone's builder is only used for logs no spot on
	 * the ground can reach (high up a tall tree: it builds itself up), and the hand chop takes over again as soon as
	 * something comes into view.
	 *
	 * @return true while the tree isn't done (the CLEAR stage goes on)
	 */
	private static boolean treeTick(LocalPlayer player, Level level) {
		treeTicks++;
		if (ChopHelper.isActive() && ChopHelper.tick() && treeTicks < TREE_MAX_TICKS)
			return true;
		List<BlockPos> logs = standingLogs(level);
		if (logs.isEmpty() || treeTicks >= TREE_MAX_TICKS) {
			ChopHelper.cancel();
			return false;
		}
		boolean building = baritone().getBuilderProcess().isActive();
		if (building && timer % 10 != 0)
			return true; // the builder is climbing: look again twice a second
		if (ChopHelper.start(level, player, logs)) {
			if (building)
				baritone().getPathingBehavior().cancelEverything();
			fallback = false;
			return true;
		}
		if (building)
			return true;
		if (fallback && ++fallbackTries > 3)
			return false; // the builder couldn't either: leave it
		// nothing on the ground reaches: the builder, with only the leaves between the eye and the nearest log
		extraLeaves.addAll(ChopHelper.blockingLeaves(level, player, logs));
		chopLogs();
		fallback = true;
		return true;
	}

	/** The builder is working on logs out of reach from the ground, and how often it has. */
	private static boolean fallback = false;
	private static int fallbackTries = 0;

	/** The logs of the current tree still standing. */
	private static List<BlockPos> standingLogs(Level level) {
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos q : treeLogs)
			if (Trees.of(level.getBlockState(q)) != null)
				out.add(q);
		return out;
	}

	/**
	 * (replaces the earlier rings of leaves: user, 24 Oct 19:38, "it's breaking leaves when it doesn't need to"):
	 * leaves found to be in the way of a log (and only those), the stall clock (no log down for {@link #STALL_TICKS}),
	 * the helper's goes at this tree, and the time spent on it.
	 */
	private static final Set<BlockPos> extraLeaves = new HashSet<>();
	private static int lastLeft = 0, stallTicks = 0, helpTries = 0, treeTicks = 0;
	private static final int STALL_TICKS = 100, MAX_HELP = 12, TREE_MAX_TICKS = 4 * 60 * 20;

	/** The box round a set of positions. */
	private static BlockPos[] bounds(Set<BlockPos> ps) {
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		for (BlockPos p : ps) {
			x0 = Math.min(x0, p.getX());
			y0 = Math.min(y0, p.getY());
			z0 = Math.min(z0, p.getZ());
			x1 = Math.max(x1, p.getX());
			y1 = Math.max(y1, p.getY());
			z1 = Math.max(z1, p.getZ());
		}
		return new BlockPos[] { new BlockPos(x0, y0, z0), new BlockPos(x1, y1, z1) };
	}

	/** A Baritone schematic that is only the given logs, each wanted as air (everything else: not part of it). */
	private static final class LogSchematic implements baritone.api.schematic.ISchematic {
		private final BlockPos origin;
		private final int wx, hy, lz;
		private final Set<BlockPos> logs;

		LogSchematic(BlockPos min, BlockPos max, Set<BlockPos> logs) {
			this.origin = min;
			this.wx = max.getX() - min.getX() + 1;
			this.hy = max.getY() - min.getY() + 1;
			this.lz = max.getZ() - min.getZ() + 1;
			this.logs = Set.copyOf(logs);
		}

		@Override
		public boolean inSchematic(int x, int y, int z, BlockState current) {
			return logs.contains(origin.offset(x, y, z));
		}

		@Override
		public BlockState desiredState(int x, int y, int z, BlockState current, List<BlockState> approxPlaceable) {
			return logs.contains(origin.offset(x, y, z)) ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : current;
		}

		@Override
		public int widthX() {
			return wx;
		}

		@Override
		public int heightY() {
			return hy;
		}

		@Override
		public int lengthZ() {
			return lz;
		}
	}

	/**
	 * Plants the tree back (its sapling on the trunk's spot, or the four spots of a 2x2 trunk) when enough
	 * saplings are carried and every spot will take one, placed legitimately by {@link BlockPlacer}. True if placing started.
	 */
	private static boolean tryReplant(LocalPlayer player, Level level, Trees.Replant plan) {
		if (MenuClicker.count(player, plan.sapling()) < plan.spots().size() || !(plan.sapling() instanceof BlockItem bi) || !plantable(level, plan))
			return false;
		List<MaterialReport.Pending> todo = new ArrayList<>();
		for (BlockPos q : plan.spots())
			todo.add(new MaterialReport.Pending(q, bi.getBlock().defaultBlockState(), plan.sapling()));
		BlockPlacer.start(todo, "sapling", true, false);
		return BlockPlacer.isActive();
	}

	/** A tree that grows on roots in water and mud (the mangrove). */
	private static boolean rootTree(Level level, BlockPos base) {
		Trees.Kind k = Trees.of(level.getBlockState(base));
		return k != null && k.roots();
	}

	/** Every spot of the plan is empty and its ground takes the sapling. */
	static boolean plantable(Level level, Trees.Replant plan) {
		for (BlockPos q : plan.spots())
			if (!Trees.canPlant(level, q, plan.sapling()))
				return false;
		return true;
	}

	/** True if the block at {@code p} is still one of the wanted blocks (someone may have taken it). */
	private static boolean stillTarget(Level level, BlockPos p) {
		return blocks.contains(level.getBlockState(p).getBlock());
	}

	/** How many of the wanted items the inventory holds (gain = this minus the count at the start). */
	private static int countGoal(LocalPlayer p) {
		int n = 0;
		for (Item i : goalItems)
			n += MenuClicker.count(p, i);
		return n;
	}

	// ------------------------------------------------------------------ scanning

	/**
	 * Scans up to {@code chunksPerTick} chunks of the current ring, moving outward ring by ring
	 * (ring 0 = the centre chunk). After finishing a ring with some candidates it hands over to
	 * PICK (nearest first); the next ring is scanned when those run out.
	 */
	private static void scanStep(Level level, int chunksPerTick) {
		for (int k = 0; k < chunksPerTick; k++) {
			if (ringIndex >= ringChunks.size()) {
				if (ring >= 0 && !candidates.isEmpty() && (candidates.size() >= 6 || ring >= 2)) {
					stage = Stage.PICK;
					return;
				}
				if (ring >= maxRing) {
					scanExhausted = true;
					stage = Stage.PICK;
					return;
				}
				buildRing(++ring);
				continue;
			}
			int[] c = ringChunks.get(ringIndex++);
			scanChunk(level, c[0], c[1]);
		}
	}

	/** The chunk coordinates of square ring {@code r} around the centre chunk (r = 0: just the centre). */
	private static void buildRing(int r) {
		ringChunks.clear();
		ringIndex = 0;
		int cx = center.getX() >> 4, cz = center.getZ() >> 4;
		if (r == 0) {
			ringChunks.add(new int[] { cx, cz });
			return;
		}
		for (int dx = -r; dx <= r; dx++)
			for (int dz = -r; dz <= r; dz++)
				if (Math.max(Math.abs(dx), Math.abs(dz)) == r)
					ringChunks.add(new int[] { cx + dx, cz + dz });
	}

	/**
	 * Checks one loaded chunk's surface band: from each column's top (client heightmap
	 * {@code MOTION_BLOCKING_NO_LEAVES}) down 6 blocks (16 for trees). The first wanted block per column
	 * becomes a candidate if it is exposed and unprotected; for logs the trunk base is used and the
	 * column must belong to a natural tree. Unloaded chunks are skipped (never loaded by us).
	 */
	private static void scanChunk(Level level, int cx, int cz) {
		if (!level.getChunkSource().hasChunk(cx, cz))
			return;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		int depth = trees || blocks.contains(net.minecraft.world.level.block.Blocks.COCOA) ? 16 : 6; // cocoa hangs low on tall jungle trunks
		for (int x = cx << 4; x < (cx << 4) + 16; x++) {
			for (int z = cz << 4; z < (cz << 4) + 16; z++) {
				int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
				for (int y = top + 1; y >= top - depth; y--) {
					m.set(x, y, z);
					BlockState s = level.getBlockState(m);
					if (!blocks.contains(s.getBlock()))
						continue;
					BlockPos p = m.immutable();
					// A survival run keeps to its circle (a tree farm: not the forest next to it)
					if (survival && (long) (p.getX() - center.getX()) * (p.getX() - center.getX()) + (long) (p.getZ() - center.getZ()) * (p.getZ() - center.getZ())
							> (long) searchRadius * searchRadius)
						break;
					if (trees) {
						BlockPos base = Trees.base(level, p); // Any kind of tree
						if (base != null && !candidates.contains(base) && !blacklist.contains(base) && treeAllowed(base) && !Guardian.inDangerZone(base)
								&& Trees.natural(level, Trees.body(level, base))
								&& (!BaseLayout.nearWater(level, base, 2) || rootTree(level, base)) && !Guardian.inWetZone(base)) // (mangroves stand in water)
							candidates.add(base);
						break; // one candidate per column
					}
					// (test feedback: dug under a tree standing in water and nearly drowned): nothing within
					// 2 blocks of water is gathered; there's always another tree or patch a bit further on.
					if (blacklist.contains(p) || candidates.contains(p) || !exposed(level, p) || BaseLayout.isProtected(p) || Guardian.inDangerZone(p)
							|| BaseLayout.nearWater(level, p, 2) || Guardian.inWetZone(p) || Scaffold.isTracked(p))
						continue; // (never the build's own scaffolding or dirt stairs)
					// Dirt pit: only inside it, and only PIT_DEPTH deep. Other ground digging (sand, gravel...)
					// stays 8 blocks away from the base, the build and the rest.
					BlockPos pit = pitCenter;
					if (pit != null) {
						if (Math.abs(p.getX() - pit.getX()) > PIT_RADIUS || Math.abs(p.getZ() - pit.getZ()) > PIT_RADIUS || p.getY() <= pit.getY() - PIT_DEPTH
								|| p.getY() > pit.getY() + 2)
							continue;
					} else if (groundBlock(s) && BaseLayout.nearWork(p, 8)) {
						continue;
					}
					candidates.add(p);
					break;
				}
			}
		}
	}

	/** Ground the bot digs holes in (as opposed to plants and trees it just picks or chops). */
	private static boolean groundBlock(BlockState s) {
		return s.is(BlockTags.DIRT) || s.is(BlockTags.SAND) || s.is(net.minecraft.world.level.block.Blocks.GRAVEL) || s.is(net.minecraft.world.level.block.Blocks.CLAY)
				|| s.is(net.minecraft.world.level.block.Blocks.SANDSTONE) || s.is(net.minecraft.world.level.block.Blocks.RED_SANDSTONE)
				|| s.is(net.minecraft.world.level.block.Blocks.TERRACOTTA);
	}

	/** True if any side of {@code p} touches air, fluid or a non-colliding block, i.e. the player could see it (no x-ray). */
	private static boolean exposed(Level level, BlockPos p) {
		for (Direction d : Direction.values()) {
			BlockState n = level.getBlockState(p.relative(d));
			if (n.isAir() || !n.getFluidState().isEmpty() || n.getCollisionShape(level, p.relative(d)).isEmpty())
				return true;
		}
		return false;
	}

	/** The primary Baritone instance (the local player's). */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}

}
