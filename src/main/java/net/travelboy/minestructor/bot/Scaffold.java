package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Temporary dirt scaffolding: which blocks may be used to climb, where they were placed during a
 * build, and removing them again afterwards.
 *
 * <h2>Policy</h2>
 * Scaffolding is always dirt (cheap, quick to break with a shovel, never confused with the
 * player's building blocks). Dirt that the schematic itself still needs is held back
 * ({@link #reservedDirt}) so pillars never eat building material. In creative mode dirt is
 * unlimited.
 *
 * <h2>Tracking</h2>
 * {@link #onRightClickBlock} listens to NeoForge's client-side {@code RightClickBlock} event, which
 * fires for every placement the local player makes, including Baritone's and BlockPlacer's (both
 * go through {@code MultiPlayerGameMode#useItemOn}). While a build is actively working, every dirt
 * placement position is recorded. Only these tracked positions are ever removed, so dirt that was
 * there before the build (or that the player placed while the bot was idle) is never touched.
 *
 * <h2>Cleanup</h2>
 * {@link #startCleanup()} removes leftover tracked dirt (still dirt, and not wanted by the
 * schematic at that spot): the whole job is planned in advance by {@link CleanupPlan} (every block in
 * order, where to stand, how to get there, and any climbing pillar it needs, whose blocks are part of
 * the plan too) and carried out by {@link CleanupRunner}, which plans again whenever the world doesn't
 * go along. Dirt Baritone places while cleaning is tracked too ({@link #watch}).
 */
public final class Scaffold {
	/** Items allowed as scaffolding (currently just dirt). */
	private static final Set<Item> items = new LinkedHashSet<>(List.of(Items.DIRT)); // Dirt from the start, not only after configure()
	/** Positions where the bot placed scaffolding during the current build. */
	private static final Set<BlockPos> tracked = new HashSet<>();

	// The cleanup itself (planning and carrying it out) lives in CleanupPlan / CleanupRunner.

	private Scaffold() {
	}

	/** How much dirt the schematic itself still needs (never used up as scaffolding). */
	private static int reservedDirt = 0;

	/** Scaffolding is always dirt. Dirt the schematic still needs is held back (call after each recount). */
	public static void configure(Map<Item, Integer> stillNeeded) {
		items.clear();
		items.add(Items.DIRT);
		reservedDirt = stillNeeded.getOrDefault(Items.DIRT, 0);
	}

	/** Copy of the scaffold item list (handed to Baritone as acceptableThrowawayItems). */
	public static List<Item> items() {
		return new ArrayList<>(items);
	}

	/** True if the item is used as scaffolding. */
	public static boolean isScaffoldItem(Item item) {
		return items.contains(item);
	}

	/** Dirt available for scaffolding (unlimited in creative mode). */
	public static int available(LocalPlayer player) {
		if (CreativeSupply.active())
			return 9999;
		return Math.max(0, inInventory(player) - reservedDirt);
	}

	/** Dirt in the inventory. */
	public static int inInventory(LocalPlayer player) {
		int n = 0;
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty() && items.contains(s.getItem()))
				n += s.getCount();
		}
		return n;
	}

	/** Forgets tracked scaffold positions in memory (new world). */
	public static void clearTracking() {
		tracked.clear();
		trackedKey = null;
		refreshSnapshot();
		clearProtection();
	}

	/**
	 * The tracked climbing dirt as packed positions, for Baritone's path thread ({@code
	 * mixin/ScaffoldBreakCostMixin}): breaking it costs about one block of walking instead of the full break cost.
	 * Replaced whole on every change (never edited), so the other thread always reads a complete set.
	 */
	private static volatile Set<Long> snapshot = Set.of();

	static void refreshSnapshot() {
		Set<Long> s = new HashSet<>(tracked.size() * 2);
		for (BlockPos p : tracked)
			s.add(p.asLong());
		snapshot = s;
	}

	/** True if the bot tracks climbing dirt at (x, y, z); safe from any thread. */
	public static boolean trackedAt(int x, int y, int z) {
		Set<Long> s = snapshot;
		return !s.isEmpty() && s.contains(BlockPos.asLong(x, y, z));
	}

	/**
	 * (test feedback: "it's struggling", stuck 25 minutes on one block; the deep dive): climbing dirt that a plan
	 * still needs, never to be broken on the way somewhere. made all tracked dirt cheap for Baritone to break, the
	 * support dirt the placer had just put down included: walking to its standing spot, Baritone broke straight through
	 * that support (cheaper than going round), so the placer's click landed on air ("the look would place null"), and
	 * the next round put the support down again. Each owner ("placer", "runner") publishes the spots it depends on;
	 * {@code ScaffoldBreakCostMixin} makes them unbreakable for Baritone. Replaced whole on change, like the snapshot.
	 */
	private static final Map<String, Set<Long>> protectedBy = new HashMap<>();
	private static volatile Set<Long> protectedSnapshot = Set.of();

	/** The spots {@code owner} depends on now (replaces its earlier list; empty clears it). Client thread. */
	static synchronized void protect(String owner, java.util.Collection<BlockPos> spots) {
		Set<Long> mine = new HashSet<>();
		for (BlockPos p : spots)
			mine.add(p.asLong());
		if (mine.equals(protectedBy.getOrDefault(owner, Set.of())))
			return;
		if (mine.isEmpty())
			protectedBy.remove(owner);
		else
			protectedBy.put(owner, mine);
		Set<Long> all = new HashSet<>();
		for (Set<Long> s : protectedBy.values())
			all.addAll(s);
		protectedSnapshot = all;
	}

	/** Nothing protected any more (new world, build stopped). */
	static synchronized void clearProtection() {
		protectedBy.clear();
		protectedSnapshot = Set.of();
	}

	/**
	 * (step log: stairs spent 4-26 s "clearing space" each, with dirt in the stair's spot): the spots the placer is
	 * clearing for a block of the build right now. Dirt there is in the way, protected or not: Baritone may break it.
	 */
	private static volatile Set<Long> clearing = Set.of();

	/** The placer is clearing these spots (empty: none). */
	static void clearingNow(java.util.Collection<BlockPos> spots) {
		Set<Long> s = new HashSet<>();
		for (BlockPos p : spots)
			s.add(p.asLong());
		clearing = s;
	}

	/** True if a plan depends on the block at (x, y, z) staying; safe from any thread. */
	public static boolean protectedAt(int x, int y, int z) {
		Set<Long> s = protectedSnapshot;
		if (s.isEmpty())
			return false;
		long k = BlockPos.asLong(x, y, z);
		return s.contains(k) && !clearing.contains(k);
	}

	/** The build the tracked positions belong to (placement name and origin), or null. */
	private static @org.jspecify.annotations.Nullable String trackedKey;
	private static final String FILE_NAME = "scaffold.json";

	/**
	 * Starts tracking for a build. The same build again (the next project round, or after a restart)
	 * keeps what was tracked before, from {@code scaffold.json} in the world folder. (feature
	 * request: "don't destroy the dirt staircase every time, wait until the end of the build"): every
	 * round used to start with an empty list, so the stairs and pillars from earlier rounds were
	 * forgotten and never taken down at the end; now they stay up for the whole build and all of them
	 * come down once it's finished.
	 */
	public static void beginBuild(String key) {
		if (key.equals(trackedKey))
			return;
		tracked.clear();
		trackedKey = key;
		com.google.gson.JsonObject root = readFile();
		if (root.get(key) instanceof com.google.gson.JsonArray a)
			for (com.google.gson.JsonElement el : a) {
				String[] f = el.getAsString().split(",");
				if (f.length == 3)
					try {
						tracked.add(new BlockPos(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2])));
					} catch (NumberFormatException ignored) {
					}
			}
		refreshSnapshot();
	}

	/** The build is finished and cleaned up: forget its scaffolding for good. */
	public static void forgetBuild() {
		if (trackedKey == null)
			return;
		com.google.gson.JsonObject root = readFile();
		root.remove(trackedKey);
		writeFile(root);
		tracked.clear();
		refreshSnapshot();
	}

	/** True if the bot put this block up as scaffolding for the current build (other jobs leave it alone). */
	public static boolean isTracked(BlockPos p) {
		return tracked.contains(p);
	}

	private static void saveTracked() {
		refreshSnapshot();
		if (trackedKey == null)
			return;
		com.google.gson.JsonObject root = readFile();
		com.google.gson.JsonArray a = new com.google.gson.JsonArray();
		for (BlockPos p : tracked)
			a.add(p.getX() + "," + p.getY() + "," + p.getZ());
		root.add(trackedKey, a);
		writeFile(root);
	}

	private static com.google.gson.JsonObject readFile() {
		java.nio.file.Path f = WorldStore.file(FILE_NAME);
		if (f == null || !java.nio.file.Files.exists(f))
			return new com.google.gson.JsonObject();
		try (java.io.Reader r = java.nio.file.Files.newBufferedReader(f)) {
			com.google.gson.JsonElement e = com.google.gson.JsonParser.parseReader(r);
			return e instanceof com.google.gson.JsonObject o ? o : new com.google.gson.JsonObject();
		} catch (Exception e) {
			return new com.google.gson.JsonObject();
		}
	}

	private static void writeFile(com.google.gson.JsonObject root) {
		java.nio.file.Path f = WorldStore.file(FILE_NAME);
		if (f == null)
			return;
		try {
			java.nio.file.Files.createDirectories(f.getParent());
			try (java.io.Writer w = java.nio.file.Files.newBufferedWriter(f)) {
				new com.google.gson.Gson().toJson(root, w);
			}
		} catch (Exception ignored) {
		}
	}

	/**
	 * Records scaffold blocks placed by the bot (or Baritone) while a build is running. The placed
	 * position is the clicked block if it was replaceable (grass, snow), otherwise the block next to
	 * the clicked face.
	 */
	public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
		if (!event.getLevel().isClientSide() || !BuildController.isActiveWork())
			return;
		if (event.getEntity() != Minecraft.getInstance().player)
			return;
		ItemStack stack = event.getItemStack();
		if (stack.isEmpty() || !items.contains(stack.getItem()))
			return;
		BlockHitResult hit = event.getHitVec();
		BlockPos clicked = hit.getBlockPos();
		BlockPos placed = event.getLevel().getBlockState(clicked).canBeReplaced() ? clicked : clicked.relative(hit.getDirection());
		if (tracked.add(placed.immutable()))
			saveTracked();
	}

	/** Spots near the player seen empty during this build (a dirt appearing there later was placed by us). */
	private static final Set<BlockPos> seenEmpty = new HashSet<>();

	/**
	 * (test feedback: "it placed 5 dirt to get up to destroy 3 dirt and didn't remove the 5 it placed on the
	 * way down"): a second way of noticing climbing dirt, in case a placement didn't come through
	 * {@link #onRightClickBlock}. Every tick while a build works (cleanup included), the spots around the player
	 * (3 blocks sideways, 3 down, 2 up) that are empty are remembered; when one of them later holds scaffold
	 * dirt that the schematic doesn't want there, it's tracked like any other climbing block and comes down
	 * in the cleanup. Dirt that was already there (the ground) is never empty first, so it's never taken.
	 */
	public static void watch() {
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null || !BuildController.isActiveWork()) {
			if (!BuildController.isActiveWork())
				seenEmpty.clear();
			return;
		}
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		BlockPos c = player.blockPosition();
		boolean added = false;
		// (test feedback: "it placed dirt just outside the build area and that isn't counted"): the set used to
		// stop growing at 20,000 spots, so late in a long build nothing new was noticed. Now, when it gets that big,
		// spots far from the player are forgotten instead (a spot only matters while the bot is near it).
		if (seenEmpty.size() > 20000)
			seenEmpty.removeIf(q -> q.distManhattan(c) > 24);
		for (BlockPos q : BlockPos.betweenClosed(c.offset(-3, -3, -3), c.offset(3, 2, 3))) {
			BlockState st = level.getBlockState(q);
			if (st.isAir() || st.canBeReplaced()) {
				seenEmpty.add(q.immutable());
			} else if (items.contains(st.getBlock().asItem()) && seenEmpty.contains(q) && !tracked.contains(q)
					&& (schematic == null || schematic.getBlockState(q) != st)) {
				BlockPos imm = q.immutable();
				tracked.add(imm);
				seenEmpty.remove(imm);
				added = true;
			}
		}
		if (added)
			saveTracked();
	}

	/** Tracked positions that still hold scaffolding the schematic doesn't want there. */
	/** While set, only the leftovers it accepts count (a mid-build cleanup of the finished layers). */
	private static java.util.function.Predicate<BlockPos> only;

	/** Limits {@link #leftovers} to these (null: all of them again). */
	static void cleanOnly(java.util.function.Predicate<BlockPos> p) {
		only = p;
	}

	/**
	 * (log watch, 15:59-16:10: the build stuck at 16-18 to go, "the plan is empty", "waiting for {}", held 10 min,
	 * round after round; 11 of them stripped oak logs wanted since noon, and every one of the 347 stripped-log spots solid
	 * in the world): a wrong block where the build wants another (a plain log left where the stripped one belongs, a log
	 * the wrong way round) isn't replaceable, so the planner never takes the spot, and only Baritone's builder breaks wrong
	 * blocks, and it paused on a door first. These spots are taken down by the cleanup, like climbing dirt; the build then
	 * places the right block there.
	 */
	private static java.util.Set<BlockPos> alsoBreak = java.util.Set.of();

	/** Wrong blocks in the build the cleanup takes down too (empty: none). */
	static void breakAlso(java.util.Set<BlockPos> s) {
		alsoBreak = s == null ? java.util.Set.of() : java.util.Set.copyOf(s);
	}

	/** A wrong block the cleanup is to take down (and still the wrong one there). */
	static boolean isAlsoBreak(BlockPos p) {
		if (!alsoBreak.contains(p))
			return false;
		Level level = Minecraft.getInstance().level;
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		return level != null && schematic != null && stillWrong(level, p, level.getBlockState(p), schematic.getBlockState(p));
	}

	/** {@link #stillWrong(BlockState, BlockState)}, plus a chest that should have joined its partner beside it. */
	static boolean stillWrong(Level level, BlockPos pos, BlockState world, BlockState want) {
		return stillWrong(world, want) || !ChestPairs.ok(level, pos, world, want);
	}

	/** {@code world} isn't the block the build wants (another block, or a log lying another way). */
	static boolean stillWrong(BlockState world, BlockState want) {
		if (NonSurvival.enabled()) {
			BlockState sub = NonSurvival.substitute(want); // grass in the schematic is built as dirt: dirt is right there
			if (sub != null)
				want = sub;
		}
		if (world.getBlock() != want.getBlock())
			return true;
		// A door's hinge or facing (open/closed doesn't count); anything else turned or halved wrong.
		// What the world sets by itself or the bot toggles afterwards (open/closed, stair shape, connections) never does.
		if (want.getBlock() instanceof net.minecraft.world.level.block.DoorBlock)
			return !MultiBlocks.matches(world, want, true);
		return !PlacementPlanner.plannedMatch(world, want);
	}

	static List<BlockPos> leftovers() {
		Level level = Minecraft.getInstance().level;
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		List<BlockPos> out = new ArrayList<>();
		// (question: "be sure it's not removing dirt that's part of the build, even dirt that turned to grass"):
		// without the schematic it can't tell what belongs to the build, so nothing counts as climbing dirt then.
		if (level == null || schematic == null)
			return out;
		for (BlockPos p : tracked) {
			if (!level.isLoaded(p))
				continue;
			BlockState s = level.getBlockState(p);
			// Climbing dirt, or grass that grew on it (it's the same block we put there)
			boolean ours = !s.isAir() && (items.contains(s.getBlock().asItem()) || s.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK));
			if (!ours)
				continue;
			if (!schematic.getBlockState(p).isAir())
				continue; // The build has a block here (dirt, grass, path, farmland... anything): it's part of the build
			if (!schematicFilled(schematic, p))
				continue; // The schematic isn't filled in here yet, so it can't tell (the spot stays tracked)
			java.util.function.Predicate<BlockPos> o = only;
			if (o != null && !o.test(p))
				continue;
			out.add(p);
		}
		for (BlockPos p : alsoBreak) // Wrong blocks still standing (and still wrong: never the right block put in since)
			if (level.isLoaded(p) && !level.getBlockState(p).canBeReplaced() && stillWrong(level, p, level.getBlockState(p), schematic.getBlockState(p)) && !out.contains(p))
				out.add(p);
		return out;
	}

	/**
	 * Loads the build's tracked dirt, adds stray climbing dirt around it ({@link #adoptStrays}) and says
	 * whether any is left to take down.
	 */
	public static boolean hasLeftoversNear(fi.dy.masa.litematica.schematic.placement.SchematicPlacement p) {
		beginBuild(BuildController.buildKey(p));
		adoptStrays(p);
		return hasLeftovers();
	}

	/**
	 * (test feedback: "what about those few dirt blocks it needed to place outside of the build zone"): climbing
	 * dirt that was never tracked (placed before fixes 129/131 noticed everything, or lost with a crash) is found
	 * by where it is: every plain dirt block (not grass, coarse dirt or podzol) within the build's box widened
	 * by {@link #STRAY_MARGIN} blocks sideways and up to 3 above it, that the schematic doesn't want as dirt, is
	 * grouped with the dirt it touches (edges and corners). A group that reaches down to the build's lowest
	 * layer or below is ground (natural dirt, a hill) and left alone; a group entirely above it can only have
	 * been put there (pillars, steps, bridges, a few blocks against a wall), and is added to the tracked list
	 * to come down with the cleanup.
	 */
	public static int adoptStrays(fi.dy.masa.litematica.schematic.placement.SchematicPlacement p) {
		Level level = Minecraft.getInstance().level;
		fi.dy.masa.litematica.selection.Box box = PlacementReader.enclosingBox(p);
		if (level == null || box == null || box.getPos1() == null || box.getPos2() == null)
			return 0;
		// (test feedback: "it should have scanned them, right? why didn't it?"): run 5 s after the world loaded,
		// the build's chunks (or Litematica's copy of the schematic) weren't all there yet, so it found nothing, the
		// cleanup saw no dirt, and the project ended with ~20 blocks standing. Not before everything is loaded now.
		if (!areaLoaded(p))
			return 0;
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		int baseY = Math.min(box.getPos1().getY(), box.getPos2().getY());
		int minX = Math.min(box.getPos1().getX(), box.getPos2().getX()) - STRAY_MARGIN, maxX = Math.max(box.getPos1().getX(), box.getPos2().getX()) + STRAY_MARGIN;
		int maxY = Math.max(box.getPos1().getY(), box.getPos2().getY()) + 3;
		int minZ = Math.min(box.getPos1().getZ(), box.getPos2().getZ()) - STRAY_MARGIN, maxZ = Math.max(box.getPos1().getZ(), box.getPos2().getZ()) + STRAY_MARGIN;
		// (test feedback: "now it was just removing unrelated dirt from the surroundings"): it took the other
		// placement's climbing dirt, a few blocks from this build: that placement was switched off, so its box came back
		// empty and the "another build's area" check missed it. Dirt another build tracks, or standing in another
		// placement's box, is never this build's; anything like that already on this build's list comes off it.
		Set<BlockPos> others = trackedByOthers();
		int purged = 0;
		for (java.util.Iterator<BlockPos> it = tracked.iterator(); it.hasNext();) {
			BlockPos q = it.next();
			if (others.contains(q) || inOtherPlacement(p, List.of(q), 0)) {
				it.remove();
				purged++;
			}
		}
		if (purged > 0) {
			saveTracked();
			net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor cleanup: {} blocks on the list belong to another build; left alone", purged);
		}
		Set<BlockPos> checked = new HashSet<>();
		int added = 0;
		for (BlockPos q0 : BlockPos.betweenClosed(minX, baseY + 1, minZ, maxX, maxY, maxZ)) {
			if (checked.contains(q0) || !level.isLoaded(q0) || !strayCandidate(level, schematic, q0))
				continue;
			// The group of dirt this block belongs to (capped: a group that big is ground anyway).
			List<BlockPos> group = new ArrayList<>();
			java.util.ArrayDeque<BlockPos> todo = new java.util.ArrayDeque<>();
			BlockPos start = q0.immutable();
			todo.add(start);
			checked.add(start);
			boolean ground = false;
			while (!todo.isEmpty() && group.size() < 3000) {
				BlockPos q = todo.poll();
				group.add(q);
				if (q.getY() <= baseY)
					ground = true;
				// Dirt lying on natural rock (stone, sand, gravel, ores...) above the build's base is a hillside or a
				// ledge, not something put there (outside a superflat world, natural dirt doesn't always reach down past
				// the build's base through more dirt). A pillar standing on the ground at the base is still taken.
				BlockPos under = q.below();
				if (q.getY() - 1 > baseY && naturalRock(level.getBlockState(under)) && (schematic == null || schematic.getBlockState(under).isAir())) // (rock the build wants is the build)
					ground = true;
				for (int dx = -1; dx <= 1; dx++)
					for (int dy = -1; dy <= 1; dy++)
						for (int dz = -1; dz <= 1; dz++) {
							BlockPos n = q.offset(dx, dy, dz);
							// Only through dirt/grass the build doesn't want: climbing dirt resting on the build's own
							// lawn or planter isn't "ground" any more (natural ground still reaches down past the build's base).
							if (!checked.contains(n) && level.isLoaded(n) && strayCandidate(level, schematic, n)) {
								checked.add(n);
								todo.add(n);
							}
						}
			}
			if (ground || group.size() >= 3000)
				continue;
			// Dirt in another placement's area is that build's business (its own climbing dirt, maybe still in use).
			if (inOtherPlacement(p, group, 2))
				continue;
			boolean theirs = false;
			for (BlockPos q : group)
				if (others.contains(q))
					theirs = true;
			if (theirs)
				continue;
			for (BlockPos q : group)
				if (strayCandidate(level, schematic, q) && tracked.add(q))
					added++;
		}
		if (added > 0) {
			saveTracked();
			net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor cleanup: found {} untracked climbing dirt blocks around the build", added);
		}
		return added;
	}

	private static long notLoadedSince = 0, notLoadedLogAt = 0;
	private static boolean notLoadedLogged = false;

	/**
	 * True once every chunk the build's box covers is loaded in the world and Litematica has filled its copy
	 * of the schematic there (before that, the schematic reads as air and the world as nothing, so dirt can't be told
	 * from the build). After 30 s of waiting it goes ahead anyway (said in the log), so it can never hang on it.
	 */
	public static boolean areaReady(fi.dy.masa.litematica.schematic.placement.@org.jspecify.annotations.Nullable SchematicPlacement p) {
		if (p == null)
			return false;
		if (areaLoaded(p)) {
			notLoadedSince = 0;
			notLoadedLogged = false;
			return true;
		}
		long now = System.currentTimeMillis();
		if (notLoadedSince == 0)
			notLoadedSince = now;
		if (now - notLoadedLogAt >= 5000) { // What's missing, every 5 s while it waits
			notLoadedLogAt = now;
			net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor cleanup: waiting for the build area to load: {}", loadedWhy);
		}
		if (now - notLoadedSince < 30000)
			return false;
		if (!notLoadedLogged) {
			notLoadedLogged = true;
			net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor cleanup: the build area still isn't all loaded after 30 s ({}); going ahead", loadedWhy);
		}
		return true;
	}

	/** Last {@link #areaLoaded} answer and when (it counts blocks, so at most once a second). */
	private static long loadedCheckedAt = 0;
	private static boolean loadedLast = false;
	private static String loadedWhy = "";

	/** Starts the wait in {@link #areaReady} over. */
	static void resetLoadWait() {
		notLoadedSince = 0;
		notLoadedLogged = false;
		loadedCheckedAt = 0;
	}

	/** Why the build area doesn't count as loaded (for messages). */
	static String loadedWhy() {
		return loadedWhy;
	}

	/**
	 * The build's chunks are loaded in the world, and Litematica's copy of the schematic holds all of the
	 * schematic's blocks (counted in the placement's boxes, against the block count saved in the schematic file). A
	 * chunk-state flag was tried first, but Litematica never set it for some chunks, so it waited forever.
	 */
	static boolean areaLoaded(fi.dy.masa.litematica.schematic.placement.SchematicPlacement p) {
		long now = System.currentTimeMillis();
		if (now - loadedCheckedAt < 1000)
			return loadedLast;
		loadedCheckedAt = now;
		loadedLast = countLoaded(p);
		return loadedLast;
	}

	private static boolean countLoaded(fi.dy.masa.litematica.schematic.placement.SchematicPlacement p) {
		Level level = Minecraft.getInstance().level;
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		fi.dy.masa.litematica.selection.Box box = PlacementReader.enclosingBox(p);
		if (level == null || schematic == null || box == null || box.getPos1() == null || box.getPos2() == null) {
			loadedWhy = "no world, schematic or box";
			return false;
		}
		int cx0 = Math.min(box.getPos1().getX(), box.getPos2().getX()) >> 4, cx1 = Math.max(box.getPos1().getX(), box.getPos2().getX()) >> 4;
		int cz0 = Math.min(box.getPos1().getZ(), box.getPos2().getZ()) >> 4, cz1 = Math.max(box.getPos1().getZ(), box.getPos2().getZ()) >> 4;
		for (int cx = cx0; cx <= cx1; cx++)
			for (int cz = cz0; cz <= cz1; cz++)
				if (!level.hasChunk(cx, cz)) {
					loadedWhy = "world chunk " + cx + "," + cz + " not loaded";
					return false;
				}
		int expected = 0;
		try {
			expected = p.getSchematic().getMetadata().getTotalBlocks();
		} catch (Throwable ignored) {
		}
		int count = 0;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (fi.dy.masa.litematica.selection.Box b : p.getSubRegionBoxes(fi.dy.masa.litematica.schematic.placement.SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
			if (b.getPos1() == null || b.getPos2() == null)
				continue;
			int x0 = Math.min(b.getPos1().getX(), b.getPos2().getX()), x1 = Math.max(b.getPos1().getX(), b.getPos2().getX());
			int y0 = Math.min(b.getPos1().getY(), b.getPos2().getY()), y1 = Math.max(b.getPos1().getY(), b.getPos2().getY());
			int z0 = Math.min(b.getPos1().getZ(), b.getPos2().getZ()), z1 = Math.max(b.getPos1().getZ(), b.getPos2().getZ());
			for (int y = y0; y <= y1; y++)
				for (int x = x0; x <= x1; x++)
					for (int z = z0; z <= z1; z++)
						if (!schematic.getBlockState(m.set(x, y, z)).isAir())
							count++;
		}
		loadedWhy = "schematic copy has " + count + " of " + expected + " blocks";
		// A few blocks of slack (a block Litematica couldn't map is left out of its copy), so it can't wait forever on them.
		return expected > 0 ? count >= expected - Math.max(2, expected / 500) : count > 0;
	}

	/** Every spot the other builds' scaffolding lists hold (scaffold.json, all keys but this build's). */
	private static Set<BlockPos> trackedByOthers() {
		Set<BlockPos> out = new HashSet<>();
		com.google.gson.JsonObject root = readFile();
		for (Map.Entry<String, com.google.gson.JsonElement> e : root.entrySet()) {
			if (e.getKey().equals(trackedKey) || !(e.getValue() instanceof com.google.gson.JsonArray a))
				continue;
			for (com.google.gson.JsonElement el : a) {
				String[] f = el.getAsString().split(",");
				if (f.length == 3)
					try {
						out.add(new BlockPos(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2])));
					} catch (NumberFormatException ignored) {
					}
			}
		}
		return out;
	}

	/** Rock and loose ground that natural dirt lies on (never placed as climbing scaffolding). */
	private static boolean naturalRock(BlockState s) {
		return s.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD) || s.is(net.minecraft.tags.BlockTags.SAND) || s.is(net.minecraft.world.level.block.Blocks.GRAVEL)
				|| s.is(net.minecraft.world.level.block.Blocks.CLAY) || s.is(net.minecraft.tags.BlockItemTags.COAL_ORES.block()) || s.is(net.minecraft.tags.BlockTags.IRON_ORES)
				|| s.is(net.minecraft.tags.BlockTags.COPPER_ORES) || s.is(net.minecraft.world.level.block.Blocks.SANDSTONE) || s.is(net.minecraft.world.level.block.Blocks.TERRACOTTA)
				|| s.is(net.minecraft.world.level.block.Blocks.BEDROCK);
	}

	/** True if any of {@code group} is inside (or within {@code margin} blocks of) another placement's box. */
	private static boolean inOtherPlacement(fi.dy.masa.litematica.schematic.placement.SchematicPlacement own, List<BlockPos> group, int margin) {
		for (fi.dy.masa.litematica.schematic.placement.SchematicPlacement o : BuildController.placements()) {
			if (o == own)
				continue;
			fi.dy.masa.litematica.selection.Box b = PlacementReader.enclosingBox(o, true); // Disabled placements too
			if (b == null || b.getPos1() == null || b.getPos2() == null)
				continue;
			int x0 = Math.min(b.getPos1().getX(), b.getPos2().getX()) - margin, x1 = Math.max(b.getPos1().getX(), b.getPos2().getX()) + margin;
			int y0 = Math.min(b.getPos1().getY(), b.getPos2().getY()) - margin, y1 = Math.max(b.getPos1().getY(), b.getPos2().getY()) + margin;
			int z0 = Math.min(b.getPos1().getZ(), b.getPos2().getZ()) - margin, z1 = Math.max(b.getPos1().getZ(), b.getPos2().getZ()) + margin;
			for (BlockPos q : group)
				if (q.getX() >= x0 && q.getX() <= x1 && q.getY() >= y0 && q.getY() <= y1 && q.getZ() >= z0 && q.getZ() <= z1)
					return true;
		}
		return false;
	}

	/** How far outside the build's box (sideways) stray climbing dirt is looked for. */
	static final int STRAY_MARGIN = 6;

	/**
	 * Dirt, or grass (climbing dirt grass grew on, left standing by the walls), where the schematic wants
	 * nothing.
	 */
	private static boolean strayCandidate(Level level, @org.jspecify.annotations.Nullable WorldSchematic schematic, BlockPos q) {
		BlockState st = level.getBlockState(q);
		if (!st.is(net.minecraft.world.level.block.Blocks.DIRT) && !st.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK))
			return false;
		return schematic != null && schematic.getBlockState(q).isAir(); // Only where the build wants nothing at all
	}

	/** True if any tracked scaffolding is still standing. */
	public static boolean hasLeftovers() {
		return !leftovers().isEmpty();
	}

	// ------------------------------------------------------------------ cleanup

	/** True while cleanup runs. */
	public static boolean isCleaning() {
		return CleanupRunner.active();
	}

	/** Scaffold blocks removed by the last cleanup. */
	public static int removedCount() {
		return CleanupRunner.removed();
	}

	/** Scaffold blocks placed during this build (still standing or not). */
	public static int trackedCount() {
		return tracked.size();
	}

	/** Sidebar text while cleaning. */
	public static String activity() {
		return CleanupRunner.activity();
	}

	/**
	 * Starts removing the leftovers, planned in advance by {@link CleanupPlan} and carried out by
	 * {@link CleanupRunner} (with a shovel on the hotbar if there is one).
	 */
	public static void startCleanup() {
		List<BlockState> tools = new ArrayList<>(List.of(net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState()));
		Level lvl = Minecraft.getInstance().level;
		if (lvl != null)
			for (BlockPos p : alsoBreak)
				tools.add(lvl.getBlockState(p)); // An axe for a wrong log and so on
		ToolManager.prepareFor(tools);
		if (leftovers().isEmpty())
			return;
		CleanupRunner.start();
	}

	/** Stops cleanup immediately (tracked positions are kept, so it can be restarted). */
	public static void cancelCleanup() {
		CleanupRunner.cancel();
	}

	/** Called every tick while cleaning. */
	public static void tick() {
		CleanupRunner.tick();
	}

	/** Forgets tracked positions that no longer hold climbing dirt (end of a cleanup). */
	static void forgetGone() {
		// Forgets only spots it can see are clear (loaded, schematic filled there). It used to drop every spot
		// not counted as a leftover, including ones that just weren't loaded, so a cleanup could wipe the list.
		Level level = Minecraft.getInstance().level;
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		if (level == null || schematic == null)
			return;
		// (log watch, 17:27: "tracked dirt 0" with ~360 blocks of its climbing dirt still in the house, so the end
		// cleanup had nothing to take down): a cleanup limited by cleanOnly (the mid-build cleanups, the wrong
		// blocks: "just these, not the dirt") ended here with leftovers() limited the same way, so every tracked block the
		// limit left out (the dirt round open work, or all of it) was dropped from the list as if it were gone. Now only
		// what's really gone is forgotten: the list without the limit.
		java.util.function.Predicate<BlockPos> keepOnly = only;
		java.util.Set<BlockPos> keepAlso = alsoBreak;
		List<BlockPos> left;
		try {
			only = null;
			alsoBreak = java.util.Set.of();
			left = leftovers();
		} finally {
			only = keepOnly;
			alsoBreak = keepAlso;
		}
		java.util.Set<BlockPos> leftSet = new HashSet<>(left);
		tracked.removeIf(p -> !leftSet.contains(p) && level.isLoaded(p) && schematicFilled(schematic, p));
		saveTracked();
	}

	/** Litematica has filled its copy of the schematic at {@code p} (so an air reading there is real). */
	private static boolean schematicFilled(WorldSchematic schematic, BlockPos p) {
		int[] bb = BaseLayout.buildBox;
		if (bb == null || (p.getX() >> 4) < (bb[0] >> 4) || (p.getX() >> 4) > (bb[3] >> 4) || (p.getZ() >> 4) < (bb[2] >> 4) || (p.getZ() >> 4) > (bb[5] >> 4))
			return true; // a chunk the build doesn't touch: Litematica has nothing to fill there
		fi.dy.masa.litematica.schematic.placement.SchematicPlacement pl = BuildController.placement();
		return pl == null || areaLoaded(pl);
	}

	/** The local player's Baritone instance. */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
