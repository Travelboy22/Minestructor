package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalGetToBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A trip to the chests to fetch items (or just to look inside them).
 *
 * <h2>Modes</h2>
 * <ul>
 *   <li><b>Shopping</b> ({@link #start(Source, Map, int)}): a shopping list of items plus an
 *       optional number of "any safe food" items. Chests known to hold something on the list are
 *       visited first (nearest first), then chests never looked in. Each wanted stack is
 *       shift-clicked out, one move per {@link BotConfig#inventoryMoveDelayTicks}. Whole stacks are
 *       taken, so a trip can bring slightly more than asked. The trip ends when the list is done,
 *       the inventory is full, or the route runs out.</li>
 *   <li><b>Scan</b> ({@link #startScan}): visits every chest (or only unchecked ones) in a greedy
 *       nearest-next walking order just to record contents.</li>
 * </ul>
 * {@link Source} picks the chest list: CONSTRUCTION ({@link ConstructionStorage}, used by builds)
 * or BASE ({@link BaseData}, used by survival jobs).
 *
 * <h2>Per-chest steps ({@link Step})</h2>
 * NEXT_CHEST (drop chests that no longer exist from the list) -> WALKING (Baritone
 * {@code GoalGetToBlock}, max 1600 ticks, then must be within 4.4 blocks) -> TURNING (smooth aim at
 * a visible point; waits while the player has a screen open) -> OPENING (max 60 ticks) -> READING
 * (5 ticks for contents to arrive, then remember them) -> LOOTING -> CLOSING (4 ticks).
 * Contents are remembered again after looting, so the memory reflects what was taken.
 *
 * <h2>Interruptions</h2>
 * Pauses while {@link Guardian#active()}; on a Guardian epoch change the current chest is put back
 * at the front of the route and redone from walking.
 *
 * <h2>Note</h2>
 * Static single instance: only one trip can run at a time (BuildController and SurvivalController
 * never run together, so they share it).
 */
public final class RestockTrip {
	/** Per-chest phases; see the class comment. */
	private enum Step {
		NEXT_CHEST, WALKING, TURNING, OPENING, READING, LOOTING, CLOSING
	}

	private static boolean active = false;
	/** Items still to fetch on this trip (decremented as stacks are moved). */
	private static final Map<Item, Integer> wanted = new HashMap<>();
	/** Chests still to visit, in order. */
	private static final Deque<BlockPos> chests = new ArrayDeque<>();
	private static @Nullable BlockPos current;
	private static Step step = Step.NEXT_CHEST;
	private static int timer = 0;
	/** Next chest slot to examine while looting. */
	private static int slotIndex = 0;
	/** The exact visible point/face/block that will be right-clicked to open the chest. */
	private static Vec3 clickVec = Vec3.ZERO;
	private static Direction clickFace = Direction.UP;
	private static BlockPos clickPos = BlockPos.ZERO;
	private static final SmoothLook look = new SmoothLook();

	/** Items fetched this trip, trips this build (for the finish message), and problems to report. */
	private static int fetched = 0;
	private static int trips = 0;
	private static final List<String> problems = new ArrayList<>();

	private RestockTrip() {
	}

	/** True while a trip is running. */
	public static boolean isActive() {
		return active;
	}

	/** Items taken on the current/last trip (0 = the trip was useless). */
	public static int fetchedThisTrip() {
		return fetched;
	}

	/** Shopping trips started since the counter was last reset. */
	public static int tripCount() {
		return trips;
	}

	public static void resetTripCount() {
		trips = 0;
	}

	/** Problems from the current/last trip (unreachable, hidden or missing chests). */
	public static List<String> problems() {
		return problems;
	}

	/** How many more food items to grab on this trip (any safe food). */
	private static int foodLeft = 0;

	/** True if any registered chest has, or might have (not looked in yet), something on the list. */
	public static boolean worthTrying(Map<Item, Integer> shopping, int food) {
		return worthTrying(Source.CONSTRUCTION, shopping, food);
	}

	/** Which chest list a trip uses. */
	public enum Source {
		CONSTRUCTION, BASE
	}

	/** Which chest list the current trip uses. */
	private static Source source = Source.CONSTRUCTION;
	/** Just looking inside every chest on the route (no shopping). */
	private static boolean scanAll = false;
	private static int checked = 0;

	public static Source source() {
		return source;
	}

	public static boolean isScanning() {
		return active && scanAll;
	}

	/** Chests looked inside on this trip. */
	public static int checkedThisTrip() {
		return checked;
	}

	/** The chest list for the current source. */
	private static List<BlockPos> chestList() {
		return source == Source.BASE ? BaseData.chests() : ConstructionStorage.chests();
	}

	/** Remembered contents of a chest in the current source's store (null = never looked). */
	private static @Nullable Map<Item, Integer> knownIn(BlockPos p) {
		return source == Source.BASE ? BaseData.known(p) : ConstructionStorage.known(p);
	}

	/** Records contents in the current source's store. */
	private static void rememberIn(BlockPos p, Map<Item, Integer> items) {
		if (source == Source.BASE)
			BaseData.remember(p, items);
		else
			ConstructionStorage.remember(p, items);
	}

	/** Removes a chest that no longer exists from the current source's list. */
	private static void forget(BlockPos p) {
		if (source == Source.BASE)
			BaseData.removeChest(p);
		else
			ConstructionStorage.forget(p);
	}

	/** Shopping trip to the construction storage chests. */
	public static void start(Map<Item, Integer> shopping, int food) {
		start(Source.CONSTRUCTION, shopping, food);
	}

	/** True if a chest in {@code from} has, or might have, something on the list. */
	public static boolean worthTrying(Source from, Map<Item, Integer> shopping, int food) {
		Source was = source;
		source = from;
		try {
			return !orderChests(shopping, food).isEmpty();
		} finally {
			source = was;
		}
	}

	/**
	 * Looks inside chests just to note their contents: every chest in the list, or only the ones
	 * not checked yet. Visits them in a short walking order, nearest first.
	 */
	public static void startScan(Source from, boolean onlyUnchecked) {
		source = from;
		scanAll = true;
		epochSeen = Guardian.epoch();
		foodLeft = 0;
		wanted.clear();
		chests.clear();
		problems.clear();
		fetched = 0;
		checked = 0;
		current = null;
		step = Step.NEXT_CHEST;
		LocalPlayer player = Minecraft.getInstance().player;
		BlockPos at = player != null ? player.blockPosition() : BlockPos.ZERO;
		List<BlockPos> left = new ArrayList<>();
		for (BlockPos p : chestList())
			if (!onlyUnchecked || knownIn(p) == null)
				left.add(p);
		while (!left.isEmpty()) {
			BlockPos from0 = at;
			BlockPos next = left.stream().min(Comparator.comparingDouble(p -> p.distSqr(from0))).orElseThrow();
			left.remove(next);
			chests.add(next);
			at = next;
		}
		active = !chests.isEmpty();
	}

	/**
	 * Starts a shopping trip.
	 *
	 * @param from     which chests to use
	 * @param shopping items and amounts wanted (zero/negative amounts are ignored)
	 * @param food     how many "safe food" items to grab as well ({@link FoodManager#isSafeFood})
	 */
	public static void start(Source from, Map<Item, Integer> shopping, int food) {
		source = from;
		LocalPlayer me = Minecraft.getInstance().player;
		freeAtStart = me != null ? freeSlots(me) : KEEP_FREE + 1;
		scanAll = false;
		epochSeen = Guardian.epoch();
		checked = 0;
		foodLeft = food;
		wanted.clear();
		for (Map.Entry<Item, Integer> e : shopping.entrySet())
			if (e.getValue() > 0)
				wanted.put(e.getKey(), e.getValue());
		chests.clear();
		chests.addAll(orderChests(wanted, foodLeft));
		problems.clear();
		fetched = 0;
		current = null;
		step = Step.NEXT_CHEST;
		active = !chests.isEmpty() && (!wanted.isEmpty() || foodLeft > 0);
		if (active)
			trips++;
	}

	/** Stops the trip (stops walking and closes an open chest). */
	public static void cancel() {
		Minecraft mc = Minecraft.getInstance();
		if (active) {
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
			if (mc.player != null && mc.player.containerMenu instanceof ChestMenu)
				mc.player.closeContainer();
		}
		active = false;
		chests.clear();
		current = null;
	}

	/** Sidebar text for the current step. */
	public static String activity() {
		if (current == null)
			return scanAll ? "Checking chests" : "Heading to storage";
		String at = "chest at " + BlockPlacer.fmt(current);
		if (step == Step.TURNING && UserActivity.screenOpen())
			return UserActivity.waitingText() + " before opening the " + at;
		if (scanAll)
			return switch (step) {
				case WALKING -> "Walking to the " + at + " (" + (checked + 1) + "/" + (checked + chests.size() + 1) + ")";
				case TURNING, OPENING -> "Opening the " + at;
				case READING, LOOTING -> "Noting what's in the " + at;
				case CLOSING -> "Closing the " + at;
				default -> "Checking chests";
			};
		return switch (step) {
			case WALKING -> "Walking to the " + at;
			case TURNING, OPENING -> "Opening the " + at;
			case READING, LOOTING -> "Taking materials from the " + at;
			case CLOSING -> "Closing the " + at;
			default -> "Heading to storage";
		};
	}

	/**
	 * Route for a shopping trip: chests known to have something wanted first (nearest first), then
	 * chests never looked in (nearest first). Chests known to have nothing useful are skipped.
	 */
	/**
	 * How many of {@code shopping} the construction chests are known to hold (by what was seen in them last;
	 * chests never looked into count as nothing).
	 */
	public static int obtainable(Map<Item, Integer> shopping) {
		return obtainable(Source.CONSTRUCTION, shopping);
	}

	/** {@link #obtainable(Map)} from either chest list. */
	public static int obtainable(Source from, Map<Item, Integer> shopping) {
		Map<Item, Integer> left = new HashMap<>(shopping);
		int n = 0;
		Source was = source;
		source = from;
		try {
			for (BlockPos p : chestList()) {
				Map<Item, Integer> known = knownIn(p);
				if (known == null)
					continue;
				for (Map.Entry<Item, Integer> e : known.entrySet()) {
					int want = left.getOrDefault(e.getKey(), 0);
					if (want <= 0 || e.getValue() <= 0)
						continue;
					int take = Math.min(want, e.getValue());
					n += take;
					left.put(e.getKey(), want - take);
				}
			}
		} finally {
			source = was;
		}
		return n;
	}

	private static List<BlockPos> orderChests(Map<Item, Integer> shopping, int food) {
		LocalPlayer player = Minecraft.getInstance().player;
		BlockPos feet = player != null ? player.blockPosition() : BlockPos.ZERO;
		List<BlockPos> useful = new ArrayList<>(), unknown = new ArrayList<>();
		for (BlockPos p : chestList()) {
			Map<Item, Integer> known = knownIn(p);
			if (known == null) {
				unknown.add(p);
				continue;
			}
			boolean has = false;
			for (Map.Entry<Item, Integer> e : known.entrySet()) {
				if (e.getValue() <= 0)
					continue;
				if (shopping.containsKey(e.getKey()) || (food > 0 && FoodManager.isSafeFood(new ItemStack(e.getKey())))) {
					has = true;
					break;
				}
			}
			if (has)
				useful.add(p);
		}
		useful.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
		unknown.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
		useful.addAll(unknown);
		return useful;
	}

	// ------------------------------------------------------------------ tick

	/** Guardian epoch when last checked (a change means we were interrupted by a fight). */
	private static int epochSeen = 0;
	/** {@link BlockVisit#pauses()} when last checked: a change means the walk was stopped for a moment (a gate shut). */
	private static int pausesSeen = 0;

	/** Advances the trip by one tick (call every tick while active). */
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
		if (Guardian.active())
			return;
		if (pausesSeen != BlockVisit.pauses()) {
			pausesSeen = BlockVisit.pauses();
			if (step == Step.WALKING && current != null) {
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalGetToBlock(current));
				timer = 0;
				return;
			}
		}
		if (epochSeen != Guardian.epoch()) {
			// A fight or escape interrupted us: redo the current chest from the start.
			epochSeen = Guardian.epoch();
			if (current != null && step != Step.NEXT_CHEST) {
				if (player.containerMenu instanceof ChestMenu)
					player.closeContainer();
				chests.addFirst(current);
				current = null;
				step = Step.NEXT_CHEST;
				return;
			}
		}
		switch (step) {
			case NEXT_CHEST -> nextChest(player, level);
			case WALKING -> walking(player, level);
			case TURNING -> {
				if (look.step(player)) {
					look.hold(player);
					if (UserActivity.screenOpen())
						return; // wait until you've finished typing / closed your menu
					mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(clickVec, clickFace, clickPos, false));
					player.swing(InteractionHand.MAIN_HAND);
					step = Step.OPENING;
					timer = 0;
				}
			}
			case OPENING -> {
				if (player.containerMenu instanceof ChestMenu && player.containerMenu.containerId != 0) {
					step = Step.READING;
					timer = 0;
				} else if (++timer > 60) {
					problems.add("Couldn't open the chest at " + BlockPlacer.fmt(current) + " (is something on top of it?)");
					step = Step.NEXT_CHEST;
				}
			}
			case READING -> {
				if (++timer < 5)
					return; // let the contents arrive from the server
				if (player.containerMenu instanceof ChestMenu menu) {
					rememberIn(current, readContents(menu));
					checked++;
					slotIndex = 0;
					timer = 0;
					if (scanAll) {
						player.closeContainer(); // just looking
						step = Step.CLOSING;
					} else {
						step = Step.LOOTING;
					}
				} else {
					step = Step.NEXT_CHEST;
				}
			}
			case LOOTING -> looting(mc, player);
			case CLOSING -> {
				if (++timer >= 4)
					step = Step.NEXT_CHEST;
			}
		}
	}

	/** NEXT_CHEST: ends the trip if there's nothing left to do / no room; otherwise walks to the next chest. */
	private static void nextChest(LocalPlayer player, Level level) {
		if (!scanAll && ((wanted.isEmpty() && foodLeft <= 0) || freeSlots(player) <= keepFree())) {
			active = false;
			return;
		}
		current = chests.poll();
		if (current == null) {
			active = false;
			return;
		}
		if (!StorageChests.isStorage(level.getBlockState(current))) {
			problems.add("The chest at " + BlockPlacer.fmt(current) + " is gone; removed it from the list");
			forget(current);
			step = Step.NEXT_CHEST;
			return;
		}
		baritone().getPathingBehavior().cancelEverything();
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalGetToBlock(current));
		step = Step.WALKING;
		timer = 0;
	}

	/** WALKING: once Baritone stops, checks reach and visibility and starts the turn. */
	private static void walking(LocalPlayer player, Level level) {
		timer++;
		boolean walking = baritone().getCustomGoalProcess().isActive();
		if (walking && timer < 1600)
			return;
		if (walking)
			baritone().getPathingBehavior().cancelEverything();
		if (current == null) {
			step = Step.NEXT_CHEST;
			return;
		}
		Vec3 center = Vec3.atCenterOf(current);
		if (player.getEyePosition().distanceTo(center) > 4.4) {
			problems.add("Couldn't reach the chest at " + BlockPlacer.fmt(current));
			step = Step.NEXT_CHEST;
			return;
		}
		// Click a part of the chest we can actually see, like a player would.
		BlockHitResult seen = BlockPlacer.visibleHit(level, player, current);
		if (seen == null) {
			problems.add("Couldn't see the chest at " + BlockPlacer.fmt(current) + " to open it");
			step = Step.NEXT_CHEST;
			return;
		}
		clickFace = seen.getDirection();
		clickVec = seen.getLocation();
		clickPos = seen.getBlockPos();
		look.aim(player, clickVec);
		step = Step.TURNING;
	}

	/** LOOTING: shift-clicks one wanted stack per pause; when nothing more is wanted from this chest, records it and closes. */
	private static void looting(Minecraft mc, LocalPlayer player) {
		if (!(player.containerMenu instanceof ChestMenu menu)) {
			step = Step.NEXT_CHEST;
			return;
		}
		if (++timer < BotConfig.inventoryMoveDelayTicks)
			return;
		timer = 0;
		int chestSlots = menu.getRowCount() * 9;
		while (slotIndex < chestSlots) {
			ItemStack stack = menu.getSlot(slotIndex).getItem();
			int slot = slotIndex++;
			if (stack.isEmpty())
				continue;
			boolean forBuild = wanted.getOrDefault(stack.getItem(), 0) > 0;
			boolean forFood = !forBuild && foodLeft > 0 && FoodManager.isSafeFood(stack);
			if (!forBuild && !forFood)
				continue;
			// Keep KEEP_FREE slots empty (topping up stacks already carried is fine).
			if (freeSlots(player) <= keepFree() && !hasPartialStack(player, stack))
				break;
			Item item = stack.getItem();
			int count = stack.getCount();
			mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, player);
			if (forBuild) {
				int left = wanted.get(item) - count;
				if (left <= 0)
					wanted.remove(item);
				else
					wanted.put(item, left);
			} else {
				foodLeft -= count;
			}
			fetched += count;
			return; // one move per pause
		}
		// Done with this chest.
		rememberIn(current, readContents(menu));
		player.closeContainer();
		step = Step.CLOSING;
		timer = 0;
	}

	/** Item totals in the chest part of the window. */
	private static Map<Item, Integer> readContents(ChestMenu menu) {
		Map<Item, Integer> items = new HashMap<>();
		int chestSlots = menu.getRowCount() * 9;
		for (int i = 0; i < chestSlots; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (!s.isEmpty())
				items.merge(s.getItem(), s.getCount(), Integer::sum);
		}
		return items;
	}

	/**
	 * (test feedback: "it's packing a ton of items into its inventory; can it keep a little less and
	 * make more trips to storage? the totally full inventory might be causing problems"): a trip leaves
	 * this many slots empty. A full inventory leaves no room for drops (broken blocks, scaffolding taken
	 * down, logs from site clearing, items to pick up), stops the gathering jobs (they end at 2 free
	 * slots) and triggers deposits (at 5). The build simply makes another trip when it runs short.
	 */
	static final int KEEP_FREE = 9;

	/**
	 * Slots this trip leaves empty. (test log: "Heading to storage" → "Couldn't get the items or fuel
	 * out of the base chests", a fraction of a second later, for every craft and smelt): the earlier 9 free
	 * slots applied to every trip, so after a build trip had filled the inventory down to 9 free slots, the
	 * crafting, smelting, torch and food trips ended before opening a single chest. The 9 slots are only
	 * for build-material trips (the bulky ones); the small ingredient trips just keep one slot free.
	 */
	private static int keepFree() {
		// (test log: "Missing materials: 14x cobblestone" and the build retried every 10 minutes, all
		// morning, with the cobblestone in the storage chests): with 9 or fewer slots free already, a build trip
		// couldn't take a single stack, and the build never even started one. It may now always use some of
		// the room there is: it stops one slot short of where it started, never fuller than 1 slot free.
		if (source != Source.CONSTRUCTION)
			return 1;
		// "one slot short of where it started" made every trip take a single stack (64 items, trip after
		// trip). Build trips now only shop for the next layers (BuildController), which keeps the load modest
		// by itself, so they keep 9 free when there's room for that and otherwise fill down to 2 free.
		return freeAtStart > KEEP_FREE + 3 ? KEEP_FREE : 2;
	}

	/** Free inventory slots when the current trip started. */
	private static int freeAtStart = KEEP_FREE + 1;

	private static int freeSlots(LocalPlayer player) {
		Inventory inv = player.getInventory();
		int n = 0;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).isEmpty())
				n++;
		return n;
	}

	/** True if the inventory has a non-full stack this item could merge into (so a full inventory can still take it). */
	private static boolean hasPartialStack(LocalPlayer player, ItemStack like) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (ItemStack.isSameItemSameComponents(s, like) && s.getCount() < s.getMaxStackSize())
				return true;
		}
		return false;
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
