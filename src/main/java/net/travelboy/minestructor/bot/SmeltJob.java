package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Auto-smelting with a chosen number of furnaces, picked close together and only ones that aren't
 * already in use. The work is split evenly across them.
 *
 * <h2>Round structure ({@link Stage})</h2>
 * <ol>
 *   <li><b>Plan</b> ({@link #nextRound()}): replace furnaces that vanished or turned out busy with
 *       spares; work out how much of each queued item is available (inventory + remembered base
 *       chest contents) and can be smelted by the chosen furnaces; split it into per-furnace chunks
 *       of an even share (max one stack); assign chunks to furnaces with blast furnaces and smokers
 *       choosing first (so ores go to blast furnaces, food to smokers); pick fuel per furnace (best
 *       fuel first, enough for the chunk, chunk shrunk to what the fuel covers); reserve 2 inventory
 *       slots per furnace.</li>
 *   <li><b>GATHER</b>: a {@link RestockTrip} (BASE source) for whatever inputs/fuel aren't already
 *       carried. Afterwards the plan is fitted to what actually arrived ({@link #beginLoading()}).</li>
 *   <li><b>LOAD</b>: visit each furnace ({@link BlockVisit}); if it holds someone else's items, is
 *       lit, or has different fuel, it's marked busy and the chunk is reassigned to a spare
 *       ({@link #reassign}); otherwise clear our own leftovers and move the exact input and fuel
 *       amounts in with {@link MenuClicker#planTransfer}. Ready time = items x cook time + 2 s.</li>
 *   <li><b>WAIT</b>: idle (eating if hungry) until the latest furnace should be done.</li>
 *   <li><b>COLLECT</b>: visit each ready furnace, shift-click results out (up to 3 tries if the
 *       inventory fills), count what was smelted. A furnace still burning gets a later ready time;
 *       one that ran out of fuel gives its input back and the item is dropped from the queue (no
 *       loop). Up to 4 extra WAIT/COLLECT cycles.</li>
 *   <li><b>DEPOSIT</b>: store everything gained since the round began ({@link DepositTrip}), then
 *       plan the next round. The job ends when the queue is empty or nothing more can be done.</li>
 * </ol>
 *
 * <h2>Furnace choice</h2>
 * {@link #freeFurnaces}: registered furnace-type stations that can smelt at least one queued item
 * and aren't in use (not lit, not remembered as holding items). {@link #pickCluster}: the n
 * candidates that sit closest together, preferring groups near the player.
 *
 * <h2>Background smelting (project mode)</h2>
 * (test feedback: "it just stands there while it's smelting"). Project mode doesn't stand next
 * to the furnaces any more. Once a round is loaded and the wait is long enough to be worth it
 * ({@link #canPark()}, more than {@link #MIN_PARK_TICKS}), the owner {@link #park()}s the job and
 * does other work: chopping, mining stone, crafting and so on. The job keeps its plan and stays
 * {@link #isActive() active}. While parked, nothing ticks it. Its clock catches up from the world's
 * game time ({@link #catchUp()}), because furnaces cook on game ticks.
 * {@link #readyToCollect()} tells the owner when to come back. The next {@link #tick()} unparks the
 * job and carries on with COLLECT as usual. {@link #pendingOutputs()} reports what is cooking so the
 * owner's planner doesn't gather or smelt the same thing again. The survival "Smelt" button never
 * parks, so it behaves exactly as before.
 *
 * <h2>Timing note</h2>
 * {@link #ticks} only advances while the job is ticked (or, while parked, by game time), so time spent
 * suspended for a fight makes the wait longer, never shorter. A furnace whose chunk was unloaded
 * while the bot was far away cooks slower than game time says. COLLECT then finds it still burning
 * and simply comes back later (see {@link #collectStep}).
 */
final class SmeltJob {
	/** Round stages; see the class comment. */
	enum Stage {
		GATHER, LOAD, WAIT, COLLECT, DEPOSIT, DONE
	}

	/** One furnace's share of a round. */
	/** One furnace's share of a round: where, what, how many, which fuel, and its progress. */
	private static final class Load {
		BlockPos pos;
		Stations.Type type;
		final Item input;
		int count;
		@Nullable
		Item fuel;
		int fuelCount;
		boolean loaded;
		int inFurnace; // our items sitting in the input slot after loading
		long readyAt;
		boolean finished;

		Load(BlockPos pos, Stations.Type type, Item input, int count) {
			this.pos = pos;
			this.type = type;
			this.input = input;
			this.count = count;
		}
	}

	/** Fuels the bot will use, best first. Wood only if allowed. */
	/** Fuels the bot will use, best first. Wood only if allowed (it's usually wanted for building). */
	private static final List<Item> GOOD_FUEL = List.of(Items.COAL, Items.CHARCOAL, Items.COAL_BLOCK, Items.BLAZE_ROD, Items.DRIED_KELP_BLOCK);

	private static Stage stage = Stage.DONE;
	/** Items still to smelt (decremented as results are collected). */
	private static final Map<Item, Integer> queue = new LinkedHashMap<>();
	private static boolean allowWood = false;
	/** The furnaces this job uses, and nearby free ones to swap in if one turns out to be busy. */
	private static final List<BlockPos> chosen = new ArrayList<>();
	private static final List<BlockPos> spares = new ArrayList<>();
	private static final Set<BlockPos> busy = new HashSet<>();
	/** Furnaces this job has loaded (their leftovers are ours to collect). */
	private static final Set<BlockPos> ours = new HashSet<>();
	/** This round's loads, and which one is being visited. */
	private static final List<Load> loads = new ArrayList<>();
	private static int loadIndex = 0;
	private static @Nullable BlockVisit visit;
	private static final MenuClicker clicker = new MenuClicker();
	/** Progress within the open furnace window, and whether to close it once queued clicks finish. */
	private static int menuStep = 0;
	private static boolean endVisitAfterClicks = false;
	private static @Nullable DepositTrip deposit;
	/** Inventory snapshot at the start of the round, so exactly the gains are deposited. */
	private static Map<Item, Integer> invAtStart = new HashMap<>();
	/** Job clock (ticks while running), items smelted, rounds started, and extra wait cycles this round. */
	private static long ticks = 0;
	private static int smelted = 0;
	private static int rounds = 0;
	private static int waitRounds = 0;
	private static final List<String> problems = new ArrayList<>();
	private static String finalMessage = "";
	/** Background smelting: the job is waiting while its owner does other work (see the class comment). */
	private static boolean parked = false;
	/** World game time when {@link #ticks} was last caught up while parked. */
	private static long parkedGameTime = 0;
	/** A wait shorter than this (15 s) isn't worth leaving for: just wait by the furnaces. */
	static final int MIN_PARK_TICKS = 300;

	private SmeltJob() {
	}

	/** True while the job runs. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static List<String> problems() {
		return problems;
	}

	static String finalMessage() {
		return finalMessage;
	}

	/** Number of furnaces currently assigned to the job. */
	static int furnaceCount() {
		return chosen.size();
	}

	// ------------------------------------------------------------------ furnace choice

	/** Furnaces that could smelt at least one of these items and aren't known to be in use (not burning, nothing left in them). */
	static List<BlockPos> freeFurnaces(Level level, Collection<Item> items) {
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos p : Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER))) {
			Stations.Type t = BaseData.stations().get(p);
			if (t == null || !fitsAny(level, t, items) || inUse(level, p))
				continue;
			out.add(p);
		}
		return out;
	}

	/** Burning right now (visible from outside), or had something in it the last time anyone looked. */
	static boolean inUse(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		if (s.hasProperty(AbstractFurnaceBlock.LIT) && s.getValue(AbstractFurnaceBlock.LIT))
			return true;
		// (log: "All the furnaces that can smelt these are busy" all night, 15 fruitless smelts):
		// a base furnace holding leftovers (usually the bot's own, from a smelt that got cut short) was
		// remembered as "in use" forever, so none was ever free again. A base furnace that isn't burning
		// is free: loading clears its leftovers out first.
		if (isBaseFurnace(p))
			return false;
		return BaseData.furnaceKnownInUse(p);
	}

	/** A furnace registered as a base workstation (the bot's own, or adopted with the player's base). */
	static boolean isBaseFurnace(BlockPos p) {
		return BaseData.stations().get(p) != null;
	}

	private static boolean fitsAny(Level level, Stations.Type t, Collection<Item> items) {
		for (Item i : items)
			if (Stations.canSmeltIn(level, t, new ItemStack(i)))
				return true;
		return false;
	}

	/**
	 * The {@code n} furnaces that sit closest together (so the bot doesn't run around the base),
	 * preferring groups nearer the player.
	 */
	static List<BlockPos> pickCluster(List<BlockPos> candidates, int n, BlockPos player) {
		if (candidates.size() <= n)
			return new ArrayList<>(candidates);
		List<BlockPos> best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos center : candidates) {
			List<BlockPos> group = new ArrayList<>(candidates);
			group.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
			group = new ArrayList<>(group.subList(0, n));
			double spread = 0;
			for (BlockPos p : group)
				spread += Math.sqrt(p.distSqr(center));
			double score = spread * 4 + Math.sqrt(center.distSqr(player));
			if (score < bestScore) {
				bestScore = score;
				best = group;
			}
		}
		return best;
	}

	// ------------------------------------------------------------------ start / stop

	/**
	 * Starts smelting. If nothing can start (no items, no free furnaces) the job stays DONE and
	 * {@link #finalMessage()} explains why.
	 *
	 * @param what         item -> how many to smelt
	 * @param woodAsFuel   allow logs, planks and sticks as fuel
	 * @param furnaceCount how many furnaces to split the work across (capped by how many are free)
	 */
	static void start(Map<Item, Integer> what, boolean woodAsFuel, int furnaceCount) {
		start(what, woodAsFuel, furnaceCount, Map.of());
	}

	/**
	 * Fuel the build still needs for itself (item -> count), never burnt. Logs and planks used to go in the
	 * furnace by kind alone (planks first, then sticks, then any log), so the logs or planks the next layers of the
	 * build needed could end up as fuel while the planner had counted other wood for it.
	 */
	private static Map<Item, Integer> fuelReserve = Map.of();

	/** {@link #start(Map, boolean, int)}, never burning {@code keep} (item -> count the build still needs). */
	static void start(Map<Item, Integer> what, boolean woodAsFuel, int furnaceCount, Map<Item, Integer> keep) {
		fuelReserve = Map.copyOf(keep);
		queue.clear();
		for (Map.Entry<Item, Integer> e : what.entrySet())
			if (e.getValue() > 0)
				queue.put(e.getKey(), e.getValue());
		allowWood = woodAsFuel;
		problems.clear();
		smelted = 0;
		rounds = 0;
		finalMessage = "";
		chosen.clear();
		spares.clear();
		busy.clear();
		ours.clear();
		parked = false;
		stage = Stage.DONE;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null || queue.isEmpty()) {
			finalMessage = "Nothing to smelt.";
			return;
		}
		List<BlockPos> free = freeFurnaces(level, queue.keySet());
		if (free.isEmpty()) {
			finalMessage = Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER)).isEmpty()
					? "There are no furnaces set. Use \"Find all\" or \"Select\" under Workstations."
					: "All the furnaces that can smelt these are busy right now.";
			return;
		}
		int n = Math.max(1, Math.min(furnaceCount, free.size()));
		chosen.addAll(pickCluster(free, n, player.blockPosition()));
		for (BlockPos p : free)
			if (!chosen.contains(p))
				spares.add(p);
		BlockPos c = centroid(chosen);
		spares.sort(Comparator.comparingDouble(p -> p.distSqr(c)));
		invAtStart = MenuClicker.counts(player);
		nextRound();
	}

	/** Stops everything the job is doing (trip, visit, deposit, clicks, eating). */
	static void cancel() {
		RestockTrip.cancel();
		if (visit != null)
			visit.cancel();
		if (deposit != null)
			deposit.cancel();
		visit = null;
		deposit = null;
		clicker.clear();
		FoodManager.cancel();
		parked = false;
		stage = Stage.DONE;
	}

	/** Sidebar text, including round number, furnaces working and time left. */
	static String activity() {
		return switch (stage) {
			case GATHER -> "Round " + rounds + ": " + RestockTrip.activity();
			case LOAD -> "Round " + rounds + ": loading furnaces" + (visit != null ? " (" + visit.activity() + ")" : "");
			case WAIT -> {
				if (FoodManager.isActive())
					yield "Eating while the furnaces work";
				long left = Math.max(0, latestReady() - ticks) / 20;
				yield "Round " + rounds + ": " + activeLoads() + " furnace" + (activeLoads() == 1 ? "" : "s") + " smelting, about " + (left / 60) + "m " + (left % 60)
						+ "s left (" + smelted + " done)";
			}
			case COLLECT -> "Round " + rounds + ": collecting results" + (visit != null ? " (" + visit.activity() + ")" : "");
			case DEPOSIT -> "Round " + rounds + ": " + (deposit != null ? deposit.activity() : "putting things away");
			case DONE -> finalMessage;
		};
	}

	// ------------------------------------------------------------------ background smelting

	/**
	 * True when the furnaces are loaded and the wait is long enough that the owner may go and do
	 * something else ({@link #park()}). Not while eating.
	 */
	static boolean canPark() {
		return stage == Stage.WAIT && !parked && !FoodManager.isActive() && latestReady() - ticks > MIN_PARK_TICKS;
	}

	/** Leaves the furnaces working: the job stops being ticked until {@link #readyToCollect()}. */
	static void park() {
		if (stage != Stage.WAIT)
			return;
		parked = true;
		parkedGameTime = gameTime();
	}

	/** True while the job waits in the background. */
	static boolean isParked() {
		return parked && stage == Stage.WAIT;
	}

	/** Parked and the furnaces should be done: time to go back and collect (then keep ticking the job). */
	static boolean readyToCollect() {
		if (!isParked())
			return false;
		catchUp();
		return ticks >= latestReady();
	}

	/** Seconds until the parked furnaces should be done (0 if not parked). */
	static long secondsLeft() {
		if (!isParked())
			return 0;
		catchUp();
		return Math.max(0, latestReady() - ticks) / 20;
	}

	/**
	 * What the loaded furnaces will give (result item, count), for the owner's stock: the inputs are
	 * no longer in the inventory or a chest, and the results aren't anywhere yet.
	 */
	static Map<Item, Integer> pendingOutputs() {
		Map<Item, Integer> out = new HashMap<>();
		if (stage == Stage.DONE)
			return out;
		for (Load l : loads) {
			if (!l.loaded || l.finished || l.inFurnace <= 0)
				continue;
			Item result = RecipeBank.get().smeltResult(l.input);
			if (result != null)
				out.merge(result, l.inFurnace, Integer::sum);
		}
		return out;
	}

	/** Adds the game ticks that passed while parked to the job clock (furnaces cook on game time). */
	private static void catchUp() {
		if (!parked)
			return;
		long now = gameTime();
		if (now > parkedGameTime)
			ticks += now - parkedGameTime;
		parkedGameTime = now;
	}

	/** The world's game time, or the last known value when there's no world. */
	private static long gameTime() {
		Level level = Minecraft.getInstance().level;
		return level != null ? level.getGameTime() : parkedGameTime;
	}

	// ------------------------------------------------------------------ planning

	/** Plans the next round, or finishes if there's nothing more that can be smelted. */
	private static void nextRound() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null) {
			finish("Stopped.");
			return;
		}
		loads.clear();
		loadIndex = 0;
		queue.entrySet().removeIf(e -> e.getValue() <= 0);
		if (queue.isEmpty()) {
			finish(smelted > 0 ? "Smelting done: " + smelted + " items smelted." : "Nothing to smelt.");
			return;
		}
		// Furnaces that vanished or turned out busy get swapped for nearby free ones.
		for (int i = 0; i < chosen.size(); i++) {
			BlockPos p = chosen.get(i);
			Stations.Type t = BaseData.stations().get(p);
			boolean gone = t == null || Stations.typeOf(level.getBlockState(p)) != t;
			if (gone || busy.contains(p)) {
				BlockPos sub = takeSpare(level);
				if (sub != null)
					chosen.set(i, sub);
				else
					chosen.remove(i--);
			}
		}
		if (chosen.isEmpty()) {
			finish((smelted > 0 ? "Smelted " + smelted + " items; " : "") + "no free furnaces are left to use.");
			return;
		}

		Map<Item, Integer> inv = MenuClicker.counts(player);
		Map<Item, Integer> base = BaseData.totals();
		Map<Item, Integer> avail = new LinkedHashMap<>();
		int total = 0;
		for (Map.Entry<Item, Integer> e : queue.entrySet()) {
			boolean fits = false;
			for (BlockPos f : chosen)
				if (Stations.canSmeltIn(level, BaseData.stations().get(f), new ItemStack(e.getKey())))
					fits = true;
			if (!fits)
				continue;
			int a = Math.min(e.getValue(), inv.getOrDefault(e.getKey(), 0) + base.getOrDefault(e.getKey(), 0));
			if (a > 0) {
				avail.put(e.getKey(), a);
				total += a;
			}
		}
		if (total == 0) {
			finish(smelted > 0 ? "Smelting done: " + smelted + " items smelted (the rest isn't in the base chests)."
					: "None of the chosen items are in your inventory or the checked base chests, or the chosen furnaces can't smelt them.");
			return;
		}

		// Split evenly: each furnace gets about the same share, at most a stack per round.
		int share = Math.max(1, Math.min(64, (total + chosen.size() - 1) / chosen.size()));
		List<Load> chunks = new ArrayList<>();
		for (Map.Entry<Item, Integer> e : avail.entrySet()) {
			int a = e.getValue();
			int cap = Math.min(share, e.getKey().getDefaultMaxStackSize());
			while (a > 0) {
				int c = Math.min(cap, a);
				chunks.add(new Load(BlockPos.ZERO, Stations.Type.FURNACE, e.getKey(), c));
				a -= c;
			}
		}

		Map<Item, Integer> fuelLeft = new LinkedHashMap<>();
		for (Item f : fuelCandidates(level, allowWood)) {
			int n = inv.getOrDefault(f, 0) + base.getOrDefault(f, 0) - fuelReserve.getOrDefault(f, 0);
			if (n > 0 && !queue.containsKey(f))
				fuelLeft.put(f, n);
		}
		int slotsLeft = MenuClicker.freeSlots(player) - 1;
		String stopReason = null;
		// Special furnaces pick first, so ores go to blast furnaces and food to smokers.
		List<BlockPos> order = new ArrayList<>(chosen);
		order.sort(Comparator.comparingInt(p -> order(BaseData.stations().get(p))));
		for (BlockPos f : order) {
			Stations.Type type = BaseData.stations().get(f);
			Load chunk = null;
			for (Load c : chunks) {
				if (Stations.canSmeltIn(level, type, new ItemStack(c.input))) {
					chunk = c;
					break;
				}
			}
			if (chunk == null)
				continue;
			int count = chunk.count;
			Item fuel = null;
			int fuelCount = 0;
			for (Map.Entry<Item, Integer> fe : fuelLeft.entrySet()) {
				double per = itemsPerFuel(level, fe.getKey());
				if (per <= 0 || fe.getValue() <= 0)
					continue;
				int canDo = (int) Math.floor(Math.min(fe.getValue(), fe.getKey().getDefaultMaxStackSize()) * per);
				if (canDo <= 0)
					continue;
				count = Math.min(count, canDo);
				fuel = fe.getKey();
				fuelCount = (int) Math.ceil(count / per);
				break;
			}
			if (fuel == null || count <= 0) {
				stopReason = (smelted > 0 ? "Smelted " + smelted + " items, then ran out of fuel" : "There's no fuel in the base chests or your inventory")
						+ (allowWood ? "." : " (turn on \"Wood fuel\" to burn planks).");
				break;
			}
			if (slotsLeft < 2) {
				stopReason = "My inventory is too full to carry things to the furnaces. Make some room and try again.";
				break;
			}
			slotsLeft -= 2;
			chunks.remove(chunk);
			Load l = new Load(f, type, chunk.input, count);
			l.fuel = fuel;
			l.fuelCount = fuelCount;
			loads.add(l);
			fuelLeft.merge(fuel, -fuelCount, Integer::sum);
		}
		if (loads.isEmpty()) {
			finish(stopReason != null ? stopReason : smelted > 0 ? "Smelting done: " + smelted + " items smelted." : "The chosen furnaces can't smelt these items.");
			return;
		}
		rounds++;
		waitRounds = 0;

		// Fetch whatever isn't already in the inventory.
		Map<Item, Integer> need = new LinkedHashMap<>();
		for (Load l : loads) {
			need.merge(l.input, l.count, Integer::sum);
			if (l.fuel != null)
				need.merge(l.fuel, l.fuelCount, Integer::sum);
		}
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		for (Map.Entry<Item, Integer> e : need.entrySet()) {
			int s = e.getValue() - inv.getOrDefault(e.getKey(), 0);
			if (s > 0)
				shopping.put(e.getKey(), s);
		}
		stage = Stage.GATHER;
		if (!shopping.isEmpty()) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive())
				return;
		}
		beginLoading();
	}

	/** The nearest spare furnace that is still free, or null. */
	private static @Nullable BlockPos takeSpare(Level level) {
		while (!spares.isEmpty()) {
			BlockPos p = spares.remove(0);
			if (!busy.contains(p) && !inUse(level, p) && BaseData.stations().get(p) != null)
				return p;
		}
		return null;
	}

	/** Average position (used to sort spares by closeness to the chosen group). */
	private static BlockPos centroid(List<BlockPos> ps) {
		long x = 0, y = 0, z = 0;
		for (BlockPos p : ps) {
			x += p.getX();
			y += p.getY();
			z += p.getZ();
		}
		int n = Math.max(1, ps.size());
		return new BlockPos((int) (x / n), (int) (y / n), (int) (z / n));
	}

	/** Assignment priority: blast furnace, then smoker, then furnace. */
	private static int order(Stations.@Nullable Type t) {
		return t == Stations.Type.BLAST_FURNACE ? 0 : t == Stations.Type.SMOKER ? 1 : 2;
	}

	/** Fuels to consider, best first: {@link #GOOD_FUEL}, plus planks and sticks when wood is allowed (never logs). */
	static List<Item> fuelCandidates(Level level, boolean wood) {
		List<Item> out = new ArrayList<>(GOOD_FUEL);
		if (wood) {
			// Planks first, then sticks.
			// (test feedback: "it shouldn't use logs for fuel, using planks is fine"): logs are never burnt. A log
			// smelts 1.5 items but its 4 planks smelt 6, so burning a log wastes three quarters of it. The project
			// crafts the logs it needs for fuel into planks first (ProjectController.startSmelt), as the planner counts them.
			List<Item> planks = new ArrayList<>();
			for (Item i : net.minecraft.core.registries.BuiltInRegistries.ITEM) // 1.21.1: no fuel list; NeoForge burn times
				if (new ItemStack(i).getBurnTime(net.minecraft.world.item.crafting.RecipeType.SMELTING) > 0)
				if (!out.contains(i) && new ItemStack(i).is(ItemTags.PLANKS))
					planks.add(i);
			out.addAll(planks);
			out.add(Items.STICK);
		}
		return out;
	}

	/** Items one piece of fuel smelts (the same in every furnace type). */
	static double itemsPerFuel(Level level, Item fuel) {
		return new ItemStack(fuel).getBurnTime(net.minecraft.world.item.crafting.RecipeType.SMELTING) / 200.0;
	}

	/** After gathering: fit the plan to what actually made it into the inventory, then start loading. */
	private static void beginLoading() {
		LocalPlayer player = Minecraft.getInstance().player;
		Level level = Minecraft.getInstance().level;
		if (player == null || level == null)
			return;
		Map<Item, Integer> inv = MenuClicker.counts(player);
		for (Load l : loads) {
			l.count = Math.min(l.count, inv.getOrDefault(l.input, 0));
			inv.merge(l.input, -l.count, Integer::sum);
			if (l.fuel != null) {
				l.fuelCount = Math.min(l.fuelCount, inv.getOrDefault(l.fuel, 0));
				inv.merge(l.fuel, -l.fuelCount, Integer::sum);
				l.count = Math.min(l.count, (int) Math.floor(l.fuelCount * itemsPerFuel(level, l.fuel)));
			}
		}
		loads.removeIf(l -> l.count <= 0);
		if (loads.isEmpty()) {
			problems.addAll(RestockTrip.problems());
			goDeposit("Couldn't get the items or fuel out of the base chests.");
			queue.clear(); // don't keep trying
			return;
		}
		stage = Stage.LOAD;
		loadIndex = 0;
		visit = null;
	}

	// ------------------------------------------------------------------ tick

	/** Advances the job by one tick. */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		if (parked) {
			catchUp(); // the time spent doing other work counts
			parked = false;
		}
		ticks++;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null) {
			cancel();
			return;
		}
		switch (stage) {
			case GATHER -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive()) {
					problems.addAll(RestockTrip.problems());
					beginLoading();
				}
			}
			case LOAD -> tickFurnaces(player, true);
			case WAIT -> {
				if (FoodManager.isActive()) {
					FoodManager.tick();
					return;
				}
				if (!player.getAbilities().instabuild && FoodManager.hungry(player) && FoodManager.hasFood(player)) {
					FoodManager.start();
					return;
				}
				if (ticks >= latestReady()) {
					stage = Stage.COLLECT;
					loadIndex = 0;
					visit = null;
				}
			}
			case COLLECT -> tickFurnaces(player, false);
			case DEPOSIT -> {
				if (deposit == null) {
					nextRound();
					return;
				}
				deposit.tick();
				if (deposit.isDone()) {
					problems.addAll(deposit.problems());
					deposit = null;
					invAtStart = MenuClicker.counts(player);
					nextRound();
				}
			}
			default -> {
			}
		}
	}

	/** Visits each furnace in turn, either loading it or collecting from it. */
	/** LOAD / COLLECT: visits the next furnace that needs it and runs one window step. */
	private static void tickFurnaces(LocalPlayer player, boolean loading) {
		while (loadIndex < loads.size() && skip(loads.get(loadIndex), loading))
			loadIndex++;
		if (loadIndex >= loads.size()) {
			visit = null;
			if (loading) {
				if (activeLoads() == 0) {
					goDeposit(null);
					return;
				}
				stage = Stage.WAIT;
			} else {
				if (activeLoads() > 0 && waitRounds++ < 4)
					stage = Stage.WAIT;
				else
					goDeposit(null);
			}
			return;
		}
		Load l = loads.get(loadIndex);
		if (visit == null) {
			visit = new BlockVisit(l.pos, l.type.label.toLowerCase(), m -> m instanceof AbstractFurnaceMenu);
			menuStep = 0;
			endVisitAfterClicks = false;
			clicker.clear();
			return;
		}
		visit.tick();
		if (visit.isFailed()) {
			problems.add(visit.failure());
			if (loading) {
				busy.add(l.pos);
				reassign(l);
			} else {
				l.finished = true;
			}
			visit = null;
			loadIndex++;
			return;
		}
		if (!visit.isOpen())
			return;
		if (!(player.containerMenu instanceof AbstractFurnaceMenu menu)) {
			visit = null;
			loadIndex++;
			return;
		}
		clicker.tick();
		if (!clicker.idle())
			return;
		if (endVisitAfterClicks) {
			endVisit();
			return;
		}
		if (loading)
			loadStep(player, menu, l);
		else
			collectStep(menu, l);
	}

	/** Whether a load needs no visit in this pass (already loaded / finished / not ready yet). */
	private static boolean skip(Load l, boolean loading) {
		return loading ? l.loaded || l.finished : !l.loaded || l.finished || l.readyAt > ticks;
	}

	/** A furnace turned out to be busy: move its share to the nearest free spare (added to the end of this round). */
	private static void reassign(Load l) {
		Level level = Minecraft.getInstance().level;
		l.finished = true;
		if (level == null)
			return;
		BlockPos sub = null;
		for (int i = 0; i < spares.size(); i++) {
			BlockPos p = spares.get(i);
			Stations.Type t = BaseData.stations().get(p);
			if (t != null && !busy.contains(p) && !inUse(level, p) && Stations.canSmeltIn(level, t, new ItemStack(l.input))) {
				sub = spares.remove(i);
				break;
			}
		}
		int idx = chosen.indexOf(l.pos);
		if (sub == null) {
			if (idx >= 0)
				chosen.remove(idx);
			problems.add("No other free furnace to use instead; " + l.count + " " + MaterialReport.itemName(l.input) + " will wait for the next round");
			return;
		}
		if (idx >= 0)
			chosen.set(idx, sub);
		Load moved = new Load(sub, BaseData.stations().get(sub), l.input, l.count);
		moved.fuel = l.fuel;
		moved.fuelCount = l.fuelCount;
		loads.add(moved);
	}

	/** One step of loading an open furnace (0: check / clear leftovers, 1: input, 2: fuel, 3: verify). */
	private static void loadStep(LocalPlayer player, AbstractFurnaceMenu menu, Load l) {
		ItemStack input = menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem();
		ItemStack fuel = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem();
		ItemStack result = menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem();
		switch (menuStep) {
			case 0 -> {
				boolean mine = ours.contains(l.pos) || (isBaseFurnace(l.pos) && !menu.isLit());
				boolean otherFuel = !fuel.isEmpty() && (l.fuel == null || !fuel.is(l.fuel));
				if (mine && otherFuel && !menu.isLit())
					clicker.quickMove(AbstractFurnaceMenu.FUEL_SLOT); // leftover fuel of another kind: take it out
				if (!mine && (!input.isEmpty() || !result.isEmpty() || otherFuel || menu.isLit())) {
					// Someone else's smelting: leave it alone and use another furnace.
					problems.add("The " + l.type.label.toLowerCase() + " at " + BlockPlacer.fmt(l.pos) + " is in use; used another one");
					BaseData.noteFurnace(l.pos, true);
					busy.add(l.pos);
					reassign(l);
					endVisit();
					return;
				}
				if (!result.isEmpty())
					clicker.quickMove(AbstractFurnaceMenu.RESULT_SLOT); // our own leftovers from before
				if (!input.isEmpty() && !input.is(l.input))
					clicker.quickMove(AbstractFurnaceMenu.INGREDIENT_SLOT);
				menuStep = 1;
			}
			case 1 -> {
				clicker.planTransfer(menu, player.getInventory(), l.input, AbstractFurnaceMenu.INGREDIENT_SLOT, l.count);
				menuStep = 2;
			}
			case 2 -> {
				if (l.fuel != null && l.fuelCount > 0 && (fuel.isEmpty() || fuel.is(l.fuel)))
					clicker.planTransfer(menu, player.getInventory(), l.fuel, AbstractFurnaceMenu.FUEL_SLOT, l.fuelCount);
				menuStep = 3;
			}
			default -> {
				l.inFurnace = input.is(l.input) ? input.getCount() : 0;
				l.loaded = l.inFurnace > 0;
				if (l.loaded) {
					ours.add(l.pos);
				} else {
					problems.add("Couldn't put " + MaterialReport.itemName(l.input) + " in the " + l.type.label.toLowerCase() + " at " + BlockPlacer.fmt(l.pos));
					l.finished = true;
				}
				l.readyAt = ticks + (long) l.inFurnace * Stations.cookTicks(l.type) + 40;
				endVisit();
			}
		}
	}

	/** Takes results out of an open furnace and decides whether it's finished, still going, or out of fuel. */
	private static void collectStep(AbstractFurnaceMenu menu, Load l) {
		ItemStack input = menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem();
		ItemStack fuel = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem();
		ItemStack result = menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem();
		if (!result.isEmpty() && menuStep < 3) {
			clicker.quickMove(AbstractFurnaceMenu.RESULT_SLOT);
			menuStep++;
			return;
		}
		int remaining = input.is(l.input) ? input.getCount() : 0;
		int done = Math.max(0, l.inFurnace - remaining);
		smelted += done;
		queue.merge(l.input, -done, Integer::sum);
		l.inFurnace = remaining;
		if (remaining == 0) {
			l.finished = true;
		} else if (menu.isLit() || !fuel.isEmpty()) {
			l.readyAt = ticks + (long) remaining * Stations.cookTicks(l.type) + 40; // still going: come back later
		} else {
			// Out of fuel: take the rest back so it can go home.
			clicker.quickMove(AbstractFurnaceMenu.INGREDIENT_SLOT);
			problems.add("The " + l.type.label.toLowerCase() + " at " + BlockPlacer.fmt(l.pos) + " ran out of fuel with " + remaining + " "
					+ MaterialReport.itemName(l.input) + " left");
			queue.remove(l.input); // don't loop on it
			l.finished = true;
		}
		menuStep = 0;
		endVisit();
	}

	/** Closes the furnace (after queued clicks finish) and moves to the next load. */
	private static void endVisit() {
		if (!clicker.idle()) {
			endVisitAfterClicks = true;
			return;
		}
		endVisitAfterClicks = false;
		BlockVisit.close();
		visit = null;
		loadIndex++;
	}

	/** Loads that are in a furnace and not yet finished. */
	private static int activeLoads() {
		int n = 0;
		for (Load l : loads)
			if (l.loaded && !l.finished)
				n++;
		return n;
	}

	/** When the last active furnace should be done (job ticks). */
	private static long latestReady() {
		long t = ticks;
		for (Load l : loads)
			if (l.loaded && !l.finished)
				t = Math.max(t, l.readyAt);
		return t;
	}

	/** Moves to DEPOSIT with everything gained this round (optionally noting a problem). */
	private static void goDeposit(@Nullable String note) {
		if (note != null)
			problems.add(note);
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null) {
			finish("Stopped.");
			return;
		}
		BlockVisit.close();
		Map<Item, Integer> gained = MenuClicker.gainedSince(player, invAtStart);
		stage = Stage.DEPOSIT;
		deposit = gained.isEmpty() ? null : new DepositTrip(gained);
		if (deposit != null && deposit.isDone()) {
			problems.addAll(deposit.problems());
			deposit = null;
		}
	}

	/** Ends the job with a final message. */
	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
		parked = false;
		visit = null;
		deposit = null;
		clicker.clear();
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
	}
}
