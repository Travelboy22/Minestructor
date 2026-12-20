package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mining trips from a fixed mine entrance, in one of three styles chosen by the player.
 *
 * <h2>Trip stages ({@link Stage})</h2>
 * <ol>
 *   <li><b>PREP</b>: one {@link RestockTrip} (BASE) for the best pickaxe in the base chests (if none
 *       is carried), up to 32 torches, up to 32 throwaway blocks and up to 16 food.</li>
 *   <li><b>CRAFT</b>: if still no pickaxe, craft a stone (else wooden) one; if fewer than 8
 *       torches, craft 16 ({@link CraftJob}, run inside this job). No pickaxe at all = job ends.</li>
 *   <li><b>GO_TO_START</b>: walk to the staircase bottom if it was already dug to this height
 *       (corridor styles), else to the entrance.</li>
 *   <li><b>DESCEND</b>: a walkable staircase one block down per block forward along the mine
 *       direction. Each step: check for fluids around the next 1x3 column ({@link #hazard}), have
 *       Baritone {@code clearArea} it, walk onto it. A torch on the step wherever it's getting dark
 *       (never on dirt put down for it). Lava/water or a failed step stops the descent and mining
 *       starts at the current height instead; a broken pickaxe sends the bot home to make one.</li>
 *   <li><b>MINE</b>: see styles below. Every 2 s checks whether to go home ({@link #shouldReturn}:
 *       inventory full, pickaxe gone, hungry with no food, trip time over). Eats when hungry at a
 *       moment Baritone isn't breaking anything.</li>
 *   <li><b>RETURN</b>: Baritone back to the entrance (max 5 min).</li>
 *   <li><b>DEPOSIT</b>: store everything gained except pickaxes, torches, food and 64 throwaway
 *       blocks; then another trip (if repeating and the last trip didn't end for lack of a pickaxe
 *       or food) or DONE.</li>
 * </ol>
 *
 * <h2>Mining styles ({@link Mode})</h2>
 * <ul>
 *   <li><b>STRIP</b>: a main corridor (2 high) along the mine direction with a pair of side branches
 *       every 3 blocks, each {@link #branchLength} long, dug in 6-block segments. Progress
 *       (corridor length, finished branch pairs) is saved in {@link BaseData} after every segment.</li>
 *   <li><b>TUNNEL</b>: one corridor, 8-block segments.</li>
 *   <li><b>FINDER</b>: Baritone's {@code getMineProcess().mine(0, blocks)} goes straight for target
 *       ores it knows about, including hidden ones (x-ray behaviour; the menu warns about this
 *       because many servers forbid it). Ends when Baritone runs out of known ores.</li>
 * </ul>
 * In the corridor styles, before each segment the bot looks for target ores within 5 blocks that
 * are exposed to air AND actually visible from the eye ({@link #visibleOres}); those are mined first,
 * and mining one reveals the next block of the vein. No hidden blocks are ever targeted.
 * Segments next to lava/water are skipped; if the main corridor is blocked the mine direction
 * turns clockwise for the next trip. After each segment, torches go on its floor wherever the block
 * light is below 8, at least 6 blocks apart.
 *
 * <h2>Memory ({@link MineMap})</h2>
 * Every step, finished tunnel, torch, lava/water pocket and ore seen but not needed is saved per
 * world. Tunnels near a remembered hazard aren't dug again, and a trip for an ore first goes back to
 * the ones it remembers seeing before digging new tunnel.
 *
 * <h2>Interruptions</h2>
 * On a Guardian epoch change any torch placement is cancelled, the current segment goes back on
 * the queue, the finder restarts, and the walking/descending/mining phase restarts.
 */
final class MineJob {
	/** Mining style with its display label. */
	public enum Mode {
		STRIP("Strip mine"), TUNNEL("Tunnel"), FINDER("Ore finder");

		public final String label;

		Mode(String label) {
			this.label = label;
		}
	}

	/** Trip stages; see the class comment. */
	enum Stage {
		PREP, CRAFT, GO_TO_START, DESCEND, MINE, RETURN, DEPOSIT, DONE
	}

	/** A straight run of tunnel to dig: from, to (inclusive), 2 high; line 0 = main corridor, 1/2 = right/left branch. */
	private record Segment(BlockPos from, BlockPos to, int line) {
	}

	/** Pickaxes in order of preference (copper sits between stone and gold by mining level). */
	private static final Set<Item> PICKAXES_BEST_FIRST = new java.util.LinkedHashSet<>(List.of(Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE, Items.IRON_PICKAXE,
			Items.STONE_PICKAXE, Items.GOLDEN_PICKAXE, Items.WOODEN_PICKAXE));
	/** Blocks carried for patching/pillaring (Baritone's default throwaway list). */
	private static final Set<Item> THROWAWAY = Set.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.DIRT, Items.NETHERRACK);

	private static Stage stage = Stage.DONE;
	private static Mode mode = Mode.STRIP;
	private static final List<Ores> targets = new ArrayList<>();
	/** Settings for this run: mining height, branch length, trip limit (ticks, 0 = until full), torches, repeat, and trips made. */
	private static int targetY;
	private static int branchLength = 16;
	private static int tripTicks = 0;
	private static int tripLimit = 0;
	private static boolean torches = true;
	private static boolean repeat = false;
	private static int trips = 0;

	private static Map<Item, Integer> invAtStart = new HashMap<>();
	/**
	 * Project mode: how much this trip should bring back (any of the items in a set counts towards its
	 * number), and the inventory when mining began (after PREP, which may fetch cobblestone as
	 * throwaway blocks). Empty = no goal (a trip runs until its time is up or the inventory is full).
	 */
	record Goal(Set<Item> items, int count) {
	}

	private static final List<Goal> goals = new ArrayList<>();
	private static Map<Item, Integer> goalBase = new HashMap<>();
	private static boolean reachedGoal = false;
	/** Descent progress: the current stair block and steps dug this trip. */
	private static BlockPos stairPos = BlockPos.ZERO;
	/** Times the stairs turned aside this trip (water or lava in the way). */
	private static int stairTurns = 0;
	/** The last step floor patched with a throwaway block (each is only tried once). */
	private static @Nullable BlockPos patchedFloor;
	private static int stairSteps = 0;
	/** Planned segments still to dig and the one being dug. */
	private static final Deque<Segment> segments = new ArrayDeque<>();
	private static @Nullable Segment segment;
	/** Visible ore blocks queued for mining before the next segment. */
	private static final Deque<BlockPos> veins = new ArrayDeque<>();
	/** True once this trip has looked for remembered ores ({@link MineMap}). */
	private static boolean rememberedChecked = false;
	/** Corridor turns this trip (blocked ways); 3 = give up for this trip. */
	private static int turns = 0;
	private static int timer = 0;
	/** Sub-step within the current stage; craftStep tracks the CRAFT stage. */
	private static int phase = 0;
	private static int craftStep = 0;
	private static @Nullable DepositTrip deposit;
	/** Ore items gained (all trips), why the last trip ended, problems, final message, Guardian epoch. */
	private static int oresMined = 0;
	private static String returnReason = "";
	private static final List<String> problems = new ArrayList<>();
	private static String finalMessage = "";
	private static int epochSeen = 0;

	private MineJob() {
	}

	/** True while mining (any stage). */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static List<String> problems() {
		return problems;
	}

	static String finalMessage() {
		return finalMessage;
	}

	/**
	 * Starts mining. Requires a mine entrance ({@link BaseData#mineStart()}).
	 *
	 * @param y           the height to mine at, or {@link Integer#MIN_VALUE} to pick from the targets
	 * @param branchLen   strip-mine branch length (min 4)
	 * @param tripMinutes how long one trip lasts before heading home (0 = until full)
	 * @return an error message, or null if it started
	 */
	static @Nullable String start(Mode m, List<Ores> what, int y, int branchLen, int tripMinutes, boolean useTorches, boolean keepGoing) {
		LocalPlayer player = Minecraft.getInstance().player;
		Level level = Minecraft.getInstance().level;
		if (player == null || level == null)
			return "Not in a world.";
		if (BaseData.mineStart() == null)
			return "Set the mine entrance first (stand where the mine should start and press \"Set entrance here\").";
		if (what.isEmpty() && m == Mode.FINDER)
			return "Pick at least one thing to mine.";
		mode = m;
		targets.clear();
		targets.addAll(what);
		extraTargets.clear();
		goals.clear();
		reachedGoal = false;
		targetY = y == Integer.MIN_VALUE ? Ores.autoY(targets, level.getMinBuildHeight()) : Math.max(level.getMinBuildHeight() + 5, y);
		branchLength = Math.max(4, branchLen);
		tripLimit = tripMinutes <= 0 ? 0 : tripMinutes * 1200;
		torches = useTorches;
		repeat = keepGoing;
		trips = 0;
		oresMined = 0;
		problems.clear();
		finalMessage = "";
		epochSeen = Guardian.epoch();
		beginTrip(player);
		return null;
	}

	/** Resets per-trip state and starts with PREP. */
	private static void beginTrip(LocalPlayer player) {
		trips++;
		tripTicks = 0;
		lastOreCount = 0;
		returnReason = "";
		invAtStart = MenuClicker.counts(player);
		stage = Stage.PREP;
		phase = 0;
	}

	/** Stops everything (trip, crafting, torch placement, deposit, Baritone, the ore finder). */
	static void cancel() {
		RestockTrip.cancel();
		CraftJob.cancel();
		BlockPlacer.cancel();
		if (deposit != null)
			deposit.cancel();
		deposit = null;
		try {
			baritone().getPathingBehavior().cancelEverything();
			baritone().getMineProcess().cancel();
		} catch (Throwable ignored) {
		}
		stage = Stage.DONE;
	}

	/** Sidebar text, including ores found and time left in the trip. */
	static String activity() {
		return switch (stage) {
			case PREP -> "Getting mining supplies: " + RestockTrip.activity();
			case CRAFT -> "Crafting supplies: " + CraftJob.activity();
			case GO_TO_START -> "Walking to the mine";
			case DESCEND -> "Digging stairs down to Y " + targetY + " (now at Y " + stairPos.getY() + ")";
			case MINE -> {
				String what = switch (mode) {
					case STRIP -> "Strip mining at Y " + targetY + ", branch " + (BaseData.mineBranches() + 1);
					case TUNNEL -> "Tunnelling at Y " + targetY + ", " + BaseData.mineTunnel() + " blocks in";
					case FINDER -> "Heading for ores";
				};
				if (BlockPlacer.isActive())
					what += " (placing a torch)";
				else if (!veins.isEmpty())
					what += " (mining an ore vein)";
				long left = tripLimit > 0 ? Math.max(0, tripLimit - tripTicks) / 20 : -1;
				yield what + " · " + oresMined + " ores" + (left >= 0 ? " · " + (left / 60) + "m left" : "");
			}
			case RETURN -> "Heading home: " + returnReason;
			case DEPOSIT -> deposit != null ? deposit.activity() : "Unloading";
			case DONE -> finalMessage;
		};
	}

	// ------------------------------------------------------------------ tick

	/** Advances the job by one tick. */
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
		if (epochSeen != Guardian.epoch()) {
			// A fight or escape interrupted us: whatever was running was cancelled, so redo the current step.
			epochSeen = Guardian.epoch();
			BlockPlacer.cancel();
			if (segment != null) {
				segments.addFirst(segment); // dig that stretch again
				segment = null;
			}
			if (mode == Mode.FINDER && stage == Stage.MINE)
				startMining(player);
			if (stage == Stage.MINE || stage == Stage.DESCEND || stage == Stage.GO_TO_START || stage == Stage.RETURN)
				phase = 0;
		}
		tripTicks++;
		switch (stage) {
			case PREP -> prep(player);
			case CRAFT -> craft(player);
			case GO_TO_START -> goToStart(player);
			case DESCEND -> descend(player, level);
			case MINE -> mine(player, level);
			case RETURN -> {
				// Out of pickaxes with "stop when out of tools" on and no base to go back to: stop right here
				if (phase == 0 && returnReason.startsWith("no pickaxe") && BotConfig.stopNoTools && !BaseData.hasBounds() && BaseData.chestCount() == 0) {
					baritone().getPathingBehavior().cancelEverything();
					returnReason = "no pickaxe left, so I stopped where I was (no base set)";
					finish();
					return;
				}
				if (phase == 0) {
					BlockPos home = BaseData.mineStart();
					if (home == null) {
						goDeposit(player);
						return;
					}
					baritone().getMineProcess().cancel();
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(home));
					phase = 1;
					timer = 0;
				} else if (!baritone().getCustomGoalProcess().isActive() || ++timer > 6000) {
					goDeposit(player);
				}
			}
			case DEPOSIT -> {
				if (deposit != null) {
					deposit.tick();
					if (!deposit.isDone())
						return;
					problems.addAll(deposit.problems());
					deposit = null;
				}
				// Out of pickaxes ends it, unless "out of tools: keep going" (then the next trip fetches or makes one)
				boolean canGoAgain = repeat && (!returnReason.startsWith("no pickaxe") || !BotConfig.stopNoTools) && !returnReason.startsWith("out of food");
				if (canGoAgain)
					beginTrip(player);
				else
					finish();
			}
			default -> {
			}
		}
	}

	/** Ends the job with a summary. */
	private static void finish() {
		stage = Stage.DONE;
		finalMessage = "Mining done: " + oresMined + " ore" + (oresMined == 1 ? "" : "s") + " in " + trips + " trip" + (trips == 1 ? "" : "s")
				+ (returnReason.isEmpty() ? "." : " (last trip ended: " + returnReason + ").");
	}

	// ------------------------------------------------------------------ supplies

	/** PREP stage: one supply trip to the base chests (see class comment). */
	private static void prep(LocalPlayer player) {
		if (phase == 0) {
			Map<Item, Integer> shopping = new LinkedHashMap<>();
			Map<Item, Integer> base = BaseData.totals();
			if (bestPickaxe(player) == null) {
				for (Item p : PICKAXES_BEST_FIRST)
					if (base.getOrDefault(p, 0) > 0) {
						shopping.put(p, 1);
						break;
					}
			}
			if (torches && MenuClicker.count(player, Items.TORCH) < 32 && base.getOrDefault(Items.TORCH, 0) > 0)
				shopping.put(Items.TORCH, 32 - MenuClicker.count(player, Items.TORCH));
			int blocks = 0;
			for (Item t : THROWAWAY)
				blocks += MenuClicker.count(player, t);
			if (blocks < 32)
				for (Item t : THROWAWAY)
					if (base.getOrDefault(t, 0) > 0) {
						shopping.put(t, 32 - blocks);
						break;
					}
			int food = player.getAbilities().instabuild ? 0 : Math.max(0, 16 - FoodManager.foodCount(player));
			phase = 1;
			if ((!shopping.isEmpty() || food > 0) && BaseData.chestCount() > 0 && RestockTrip.worthTrying(RestockTrip.Source.BASE, shopping, food)) {
				RestockTrip.start(RestockTrip.Source.BASE, shopping, food);
				if (RestockTrip.isActive())
					return;
			}
		}
		if (phase == 1) {
			RestockTrip.tick();
			if (RestockTrip.isActive())
				return;
			problems.addAll(RestockTrip.problems());
			stage = Stage.CRAFT;
			craftStep = 0;
			phase = 0;
		}
	}

	/** No pickaxe? Craft one (stone, else wooden). Few torches? Craft some if there's coal and sticks to spare. */
	private static void craft(LocalPlayer player) {
		if (CraftJob.isActive()) {
			CraftJob.tick();
			return;
		}
		if (craftStep == 0) {
			craftStep = 1;
			if (bestPickaxe(player) == null) {
				for (Item p : List.of(Items.STONE_PICKAXE, Items.WOODEN_PICKAXE)) {
					if (new CraftPlanner().plan(p, 1, CraftJob.available(player)).ok() && CraftJob.start(p, 1, true) == null)
						return;
				}
			}
		}
		if (craftStep == 1) {
			craftStep = 3;
			// A spare when the pickaxe is nearly worn out (it's used until it breaks): the trip
			// carries on with the spare instead of turning back halfway down.
			ItemStack pick = bestPickaxe(player);
			if (pick != null && pick.isDamageableItem() && pick.getMaxDamage() - pick.getDamageValue() < 40 && countPickaxes(player) < 2
					&& new CraftPlanner().plan(Items.STONE_PICKAXE, 1, CraftJob.available(player)).ok() && CraftJob.start(Items.STONE_PICKAXE, 1, true) == null)
				return;
		}
		if (craftStep == 3) {
			craftStep = 2;
			if (torches && MenuClicker.count(player, Items.TORCH) < 8 && new CraftPlanner().plan(Items.TORCH, 16, CraftJob.available(player)).ok()
					&& CraftJob.start(Items.TORCH, 16, true) == null)
				return;
		}
		if (bestPickaxe(player) == null) {
			stage = Stage.DONE;
			finalMessage = "I don't have a pickaxe and can't make one. Put one in a base chest (or the materials for one) and try again.";
			return;
		}
		if (torches && MenuClicker.count(player, Items.TORCH) == 0)
			problems.add("No torches to light the mine with; mining without them");
		stage = Stage.GO_TO_START;
		phase = 0;
	}

	/** How many usable pickaxes are carried. */
	private static int countPickaxes(LocalPlayer player) {
		int n = 0;
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(ItemTags.PICKAXES))
				n++;
		return n;
	}

	/** The best pickaxe carried, or null. Used until it breaks (Baritone's item saver is off, so it won't refuse a worn pickaxe and dig with a hoe). */
	private static @Nullable ItemStack bestPickaxe(LocalPlayer player) {
		Inventory inv = player.getInventory();
		ItemStack best = null;
		int bestRank = Integer.MAX_VALUE;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.is(ItemTags.PICKAXES) || (s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 0)) // used until it breaks
				continue;
			int rank = 0;
			for (Item p : PICKAXES_BEST_FIRST) {
				if (s.is(p))
					break;
				rank++;
			}
			if (rank < bestRank) {
				bestRank = rank;
				best = s;
			}
		}
		return best;
	}

	// ------------------------------------------------------------------ getting there

	/** Where a trip starts from (see {@link #goToStart}). */
	private enum StartKind {
		LEVEL, EXISTING, STAIRS, ENTRANCE
	}

	private static StartKind startKind = StartKind.ENTRANCE;
	private static MineMap.@Nullable MineLevel startLevel;
	private static Direction startDir = Direction.NORTH;
	/** The corridor direction of the level being mined (may differ from the stairs after a blocked corridor). */
	private static Direction corridorDir = Direction.NORTH;

	/** The direction the staircase goes down: remembered, else the mine direction. */
	private static Direction stairDir() {
		Direction d = MineMap.stairDir();
		return d != null ? d : BaseData.mineDir();
	}

	/**
	 * GO_TO_START stage. (feature request: "an extremely robust system for detecting already
	 * existing shelters, mine staircases, existing player tunnels and the mine before it plans any
	 * further excavations"). Before digging anything new it checks, in order:
	 * <ol>
	 *   <li>a level it has mined at this height before ({@link MineMap#level}): walk to its bottom and
	 *       carry on where it stopped;</li>
	 *   <li>a tunnel already there at this height, connected to the surface or its stairs
	 *       ({@link MineMap#findExistingTunnel}, the player's own included): mine from it;</li>
	 *   <li>the deepest remembered stair step above this height ({@link MineMap#deepestStairAbove}):
	 *       walk down to it and only dig the rest of the stairs;</li>
	 *   <li>otherwise the entrance (re-walking any stairs that are there: open steps aren't dug again).</li>
	 * </ol>
	 */
	private static void goToStart(LocalPlayer player) {
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return;
		if (phase == 0) {
			BlockPos goal = null;
			startLevel = null;
			if (mode != Mode.FINDER) {
				MineMap.MineLevel lv = MineMap.level(targetY);
				// A mine from before the memory existed: its one level is in BaseData.
				BlockPos oldBottom = BaseData.mineBottom();
				if (lv == null && oldBottom != null && oldBottom.getY() == targetY)
					lv = new MineMap.MineLevel(oldBottom, BaseData.mineDir(), BaseData.mineTunnel(), BaseData.mineBranches());
				if (lv != null && (!level.isLoaded(lv.bottom()) || MineMap.open(level, lv.bottom()))) {
					startKind = StartKind.LEVEL;
					startLevel = lv;
					goal = lv.bottom();
				}
				if (goal == null && BaseData.mineStart() != null) {
					MineMap.Found f = MineMap.findExistingTunnel(level, BaseData.mineStart(), targetY);
					if (f != null) {
						startKind = StartKind.EXISTING;
						startDir = f.dir();
						goal = f.pos();
					}
				}
				if (goal == null) {
					BlockPos step = MineMap.deepestStairAbove(level, targetY);
					if (step != null) {
						startKind = StartKind.STAIRS;
						goal = step;
					}
				}
			}
			if (goal == null) {
				startKind = StartKind.ENTRANCE;
				goal = BaseData.mineStart();
			}
			if (goal == null) {
				stage = Stage.DONE;
				finalMessage = "The mine entrance isn't set.";
				return;
			}
			startGoal = goal;
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(goal));
			phase = 1;
			timer = 0;
			return;
		}
		BlockPos goal = startGoal;
		if (goal == null) {
			phase = 0;
			return;
		}
		if (baritone().getCustomGoalProcess().isActive() && ++timer < 6000)
			return;
		baritone().getPathingBehavior().cancelEverything();
		if (player.blockPosition().distManhattan(goal) > 3) {
			if (startKind == StartKind.EXISTING || startKind == StartKind.STAIRS) {
				// That way didn't work out: try the next option (from the entrance at worst).
				MineMap.reject(goal);
				if (startKind == StartKind.STAIRS)
					MineMap.forgetLayout(); // the remembered stairs are gone (filled in?)
				phase = 0;
				return;
			}
			stage = Stage.DONE;
			finalMessage = "Couldn't get to the mine " + (startKind == StartKind.LEVEL ? "workings" : "entrance") + " at " + BlockPlacer.fmt(goal) + ".";
			return;
		}
		phase = 0;
		if (mode == Mode.FINDER) {
			startMining(player);
			return;
		}
		switch (startKind) {
			case LEVEL -> {
				MineMap.MineLevel lv = startLevel;
				if (lv == null) {
					newLevel(player.blockPosition(), stairDir());
				} else {
					BaseData.setMineProgress(lv.bottom(), lv.branches(), lv.tunnel());
					corridorDir = lv.dir();
					problems.add("Back to the Y " + lv.bottom().getY() + " mine where I left off");
				}
				startMining(player);
			}
			case EXISTING -> {
				newLevel(goal, startDir);
				problems.add("Using the tunnel that's already at " + BlockPlacer.fmt(goal) + " instead of digging a new one");
				startMining(player);
			}
			default -> {
				if (player.blockPosition().getY() <= targetY) {
					newLevel(player.blockPosition(), stairDir());
					startMining(player);
				} else {
					stairPos = player.blockPosition();
					stairSteps = 0;
					stairTurns = 0;
					stage = Stage.DESCEND;
				}
			}
		}
	}

	private static @Nullable BlockPos startGoal;

	/** A new mining level here: fresh corridor progress, remembered in {@link MineMap}. */
	private static void newLevel(BlockPos bottom, Direction dir) {
		corridorDir = dir;
		BaseData.setMineProgress(bottom, 0, 0);
		MineMap.saveLevel(bottom, dir, 0, 0);
	}

	/** A staircase straight down along the mine direction: each step needs feet, head and headroom cleared. */
	private static void descend(LocalPlayer player, Level level) {
		Direction dir = stairDir();
		MineMap.setStairDir(dir);
		if (BlockPlacer.isActive()) {
			BlockPlacer.tick();
			return;
		}
		BlockPos next = stairPos.relative(dir).below();
		switch (phase) {
			case 0 -> {
				if (stairPos.getY() <= targetY) {
					newLevel(stairPos, dir);
					startMining(player);
					return;
				}
				// (test feedback: "now it's punching the stone with its fists"): the pickaxe broke on
				// the way down (tools are used up now) and the descent carried on by hand. No pickaxe: go home
				// and make one (the project plans it).
				if (bestPickaxe(player) == null) {
					returnReason = "no pickaxe left";
					baritone().getPathingBehavior().cancelEverything();
					stage = Stage.RETURN;
					phase = 0;
					return;
				}
				// Open air under the next step (the hill slopes down the way the stairs go, or a cave): the stairs
				// would come out of the ground. Turn into the hill like water or lava.
				if (dropAhead(level, next) && stairTurns < 3) {
					for (Direction d : new Direction[] { dir.getCounterClockWise(), dir.getClockWise() }) {
						BlockPos n = stairPos.relative(d).below();
						if (d != BaseData.mineDir().getOpposite() && !hazard(level, n, n.above(2)) && !dropAhead(level, n)) {
							stairTurns++;
							MineMap.setStairDir(d);
							problems.add("Open ground ahead at Y " + next.getY() + "; turned the stairs " + d.getName());
							return;
						}
					}
				}
				if (hazard(level, next, next.above(2))) {
					MineMap.addHazard(next);
					// Water or lava ahead (a lake, an aquifer): turn the stairs left or right and keep going down,
					// like a player would, instead of giving up near the surface. Never back the way the mine
					// came (that runs under the stairs), and only a few times.
					if (stairTurns < 3) {
						for (Direction d : new Direction[] { dir.getCounterClockWise(), dir.getClockWise() }) {
							BlockPos n = stairPos.relative(d).below();
							if (d != BaseData.mineDir().getOpposite() && !hazard(level, n, n.above(2)) && !dropAhead(level, n)) {
								stairTurns++;
								MineMap.setStairDir(d);
								problems.add("Water or lava ahead at Y " + next.getY() + "; turned the stairs " + d.getName());
								return;
							}
						}
					}
					problems.add("Hit lava or water digging down at Y " + next.getY() + "; mining from here instead");
					newLevel(stairPos, dir);
					targetY = stairPos.getY();
					startMining(player);
					return;
				}
				clear(next, next.above(2));
				phase = 1;
				timer = 0;
			}
			case 1 -> {
				if (baritone().getBuilderProcess().isActive() && ++timer < 800)
					return;
				baritone().getPathingBehavior().cancelEverything();
				// A step with no floor (dug out by an earlier trip, or a cave below) can't be walked onto: put a
				// throwaway block under it first, once.
				BlockPos floor = next.below();
				if (!level.getBlockState(floor).isFaceSturdy(level, floor, Direction.UP) && !floor.equals(patchedFloor)) {
					patchedFloor = floor.immutable();
					for (Item it : THROWAWAY)
						if (MenuClicker.count(player, it) > 0 && it instanceof net.minecraft.world.item.BlockItem bi) {
							BlockPlacer.start(List.of(new MaterialReport.Pending(patchedFloor, bi.getBlock().defaultBlockState(), it)), "step", false, false);
							return;
						}
				}
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(next));
				phase = 2;
				timer = 0;
			}
			case 2 -> {
				if (baritone().getCustomGoalProcess().isActive() && ++timer < 400)
					return;
				if (player.blockPosition().distManhattan(next) > 1) {
					problems.add("Couldn't walk down the stairs at " + BlockPlacer.fmt(next) + "; mining from here instead");
					newLevel(stairPos, dir);
					targetY = stairPos.getY();
					startMining(player);
					return;
				}
				stairPos = next;
				stairSteps++;
				phase = 0;
				MineMap.addStair(next);
				// A torch wherever the step is getting dark (not every 8th step: the stairs go down as well as
				// along, so light fades twice as fast; "the whole mine is dark").
				if (torches)
					placeTorch(level, stairPos);
			}
			default -> phase = 0;
		}
	}

	// ------------------------------------------------------------------ mining

	/** Enters MINE (starting Baritone's mine process in finder mode). */
	private static void startMining(LocalPlayer player) {
		goalBase = MenuClicker.counts(player);
		stage = Stage.MINE;
		phase = 0;
		segments.clear();
		segment = null;
		veins.clear();
		rememberedChecked = false;
		turns = 0;
		timer = 0;
		if (mode == Mode.FINDER) {
			List<Block> blocks = new ArrayList<>();
			for (Ores o : targets)
				blocks.addAll(o.blocks);
			baritone().getMineProcess().mine(0, blocks.toArray(new Block[0]));
		}
	}

	/** MINE stage: return check, eating, then veins / segments (or watching the finder). */
	private static void mine(LocalPlayer player, Level level) {
		// Keep the best pickaxe on the hotbar (Baritone's own ore finder digs without asking us first).
		if (tripTicks % 40 == 20) {
			List<BlockState> states = new ArrayList<>(List.of(Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState()));
			for (Ores o : targets)
				for (Block b : o.blocks)
					if (wanted(b.defaultBlockState()))
						states.add(b.defaultBlockState()); // (no "wrong tool" warning for ores it won't mine)
			ToolManager.prepareFor(states);
		}
		// Time to go home?
		if (tripTicks % 40 == 0) {
			String why = shouldReturn(player);
			if (why != null) {
				returnReason = why;
				BlockPlacer.cancel();
				baritone().getPathingBehavior().cancelEverything();
				baritone().getMineProcess().cancel();
				stage = Stage.RETURN;
				phase = 0;
				return;
			}
		}
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return;
		}
		if (FoodManager.hungry(player) && FoodManager.hasFood(player) && !baritone().getBuilderProcess().isActive()) {
			FoodManager.start();
			return;
		}
		if (mode == Mode.FINDER) {
			countOres(player);
			if (!baritone().getMineProcess().isActive() && ++timer > 100) {
				returnReason = "no more known ores nearby";
				stage = Stage.RETURN;
				phase = 0;
			}
			return;
		}
		if (BlockPlacer.isActive()) {
			BlockPlacer.tick();
			return;
		}
		switch (phase) {
			case 0 -> {
				// Ores showing in the walls come first (then whatever their removal reveals).
				if (veins.isEmpty()) {
					veins.addAll(visibleOres(player, level));
					// Ores this trip doesn't need: remembered for a later one (MineMap).
					MineMap.addOres(level, visibleOtherOres(player, level));
				}
				// Nothing in sight: ores seen on earlier trips that this trip needs, before new tunnel.
				if (veins.isEmpty() && !rememberedChecked) {
					rememberedChecked = true;
					for (BlockPos o : MineMap.oresNear(level, wantedBlocks(), player.blockPosition(), 48))
						if (!holdsLight(level, o))
							veins.add(o);
				}
				if (!veins.isEmpty()) {
					BlockPos ore = veins.poll();
					if (wanted(level.getBlockState(ore)) && !holdsLight(level, ore)) {
						MineMap.forgetOre(ore);
						clear(ore, ore);
						phase = 2;
						timer = 0;
					}
					return;
				}
				if (segments.isEmpty())
					planNextSegments(level);
				segment = segments.poll();
				if (segment == null) {
					returnReason = "the tunnel plan is finished";
					stage = Stage.RETURN;
					phase = 0;
					return;
				}
				// Never tunnel just under the grass (it wrecked the ground around the shelter door).
				if (nearSurface(level, segment.from(), segment.to())) {
					problems.add("Too close to the surface at " + BlockPlacer.fmt(segment.from()) + "; not digging that way");
					skipLine(segment.line());
					finishSegment();
					return;
				}
				boolean remembered = MineMap.hazardNear(segment.from(), segment.to().above(), 1);
				if (remembered || hazard(level, segment.from(), segment.to().above())) {
					if (!remembered)
						MineMap.addHazard(segment.from());
					problems.add("Lava or water ahead at " + BlockPlacer.fmt(segment.from()) + "; skipping that way");
					skipLine(segment.line());
					finishSegment();
					return;
				}
				clear(segment.from(), segment.to().above());
				phase = 1;
				timer = 0;
			}
			case 1 -> {
				if (baritone().getBuilderProcess().isActive() && ++timer < 1600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				Segment s = segment;
				if (s != null) {
					MineMap.addTunnel(s.from(), s.to());
					if (torches)
						lightSegment(level, s);
				}
				countOres(player);
				finishSegment();
				phase = 0;
			}
			case 2 -> {
				if (baritone().getBuilderProcess().isActive() && ++timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				countOres(player);
				phase = 0;
			}
			default -> phase = 0;
		}
	}

	/** Ore items counted at the last check (to add only new pickups to {@link #oresMined}). */
	private static int lastOreCount = -1;

	/** Counts ore items picked up this trip (raw ores, coal, diamonds...). */
	private static void countOres(LocalPlayer player) {
		int n = 0;
		for (Ores o : Ores.values())
			n += Math.max(0, MenuClicker.count(player, o.icon) - invAtStart.getOrDefault(o.icon, 0));
		if (lastOreCount >= 0 && n > lastOreCount)
			oresMined += n - lastOreCount;
		lastOreCount = n;
	}

	private static @Nullable String shouldReturn(LocalPlayer player) {
		if (!goals.isEmpty() && goalMet(player)) {
			reachedGoal = true;
			return "got everything this trip was for";
		}
		if (MenuClicker.freeSlots(player) <= 1)
			return "inventory full";
		if (bestPickaxe(player) == null)
			return "no pickaxe left";
		if (!player.getAbilities().instabuild && FoodManager.hungry(player) && !FoodManager.hasFood(player))
			return "out of food";
		if (tripLimit > 0 && tripTicks > tripLimit)
			return "time's up for this trip";
		return null;
	}

	/** Lays out the next stretch of tunnel and remembers progress. */
	private static void planNextSegments(Level level) {
		BlockPos bottom = BaseData.mineBottom();
		if (bottom == null)
			return;
		Direction dir = corridorDir;
		Direction side = dir.getClockWise();
		int tunnel = BaseData.mineTunnel();
		if (mode == Mode.TUNNEL) {
			BlockPos a = bottom.relative(dir, tunnel + 1), b = bottom.relative(dir, tunnel + 8);
			segments.add(new Segment(a, b, 0));
			return;
		}
		// Strip mining: corridor up to the next branch point, then a branch each side.
		int k = BaseData.mineBranches() + 1;
		int branchAt = 3 * k;
		if (tunnel < branchAt)
			segments.add(new Segment(bottom.relative(dir, tunnel + 1), bottom.relative(dir, branchAt), 0));
		BlockPos at = bottom.relative(dir, branchAt);
		for (int sign : new int[] { 1, -1 }) {
			Direction d = sign > 0 ? side : side.getOpposite();
			for (int j = 1; j <= branchLength; j += 6) {
				int end = Math.min(branchLength, j + 5);
				segments.add(new Segment(at.relative(d, j), at.relative(d, end), sign > 0 ? 1 : 2));
			}
		}
	}

	/** Records progress after a segment: corridor length, and a finished branch pair. */
	private static void finishSegment() {
		Segment s = segment;
		segment = null;
		if (s == null)
			return;
		BlockPos bottom = BaseData.mineBottom();
		if (bottom == null)
			return;
		if (s.line() == 0) {
			int reached = Math.abs(s.to().get(corridorDir.getAxis()) - bottom.get(corridorDir.getAxis()));
			BaseData.setMineProgress(bottom, BaseData.mineBranches(), Math.max(BaseData.mineTunnel(), reached));
		}
		// Both branches done (no branch segments left): count the pair.
		if (mode == Mode.STRIP && s.line() != 0) {
			boolean more = false;
			for (Segment o : segments)
				if (o.line() != 0)
					more = true;
			if (!more)
				BaseData.setMineProgress(bottom, BaseData.mineBranches() + 1, BaseData.mineTunnel());
		}
		MineMap.saveLevel(bottom, corridorDir, BaseData.mineTunnel(), BaseData.mineBranches());
	}

	/** Drops the remaining segments of a blocked line; a blocked main corridor turns the mine clockwise. */
	private static void skipLine(int line) {
		segments.removeIf(s -> s.line() == line);
		if (line == 0) {
			// The main corridor is blocked: turn this level's corridor to the right, from the same bottom.
			// This used to set a new mine entrance direction, which forgot where the stairs were
			// and dug a whole new staircase on the next trip. Never back under the stairs.
			BlockPos bottom = BaseData.mineBottom();
			if (++turns >= 3) {
				// Every way is blocked (water, lava, the surface): stop instead of digging out in all directions.
				returnReason = "no safe direction to dig from here";
				stage = Stage.RETURN;
				phase = 0;
				segments.clear();
				return;
			}
			corridorDir = corridorDir.getClockWise();
			if (corridorDir == stairDir().getOpposite())
				corridorDir = corridorDir.getClockWise();
			if (bottom != null) {
				BaseData.setMineProgress(bottom, 0, 0);
				MineMap.saveLevel(bottom, corridorDir, 0, 0);
			}
			segments.clear();
		}
	}

	/** Target ores near the player that can actually be seen (in the tunnel walls or a cave) — no x-ray. */
	private static List<BlockPos> visibleOres(LocalPlayer player, Level level) {
		List<BlockPos> out = new ArrayList<>();
		if (targets.isEmpty() && extraTargets.isEmpty())
			return out;
		Vec3 eye = player.getEyePosition();
		BlockPos c = player.blockPosition();
		for (BlockPos p : BlockPos.betweenClosed(c.offset(-5, -3, -5), c.offset(5, 4, 5))) {
			if (!wanted(level.getBlockState(p)) || holdsLight(level, p))
				continue;
			boolean exposed = false;
			for (Direction d : Direction.values())
				if (level.getBlockState(p.relative(d)).isAir())
					exposed = true;
			if (!exposed)
				continue;
			BlockHitResult r = level.clip(new ClipContext(eye, Vec3.atCenterOf(p), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(p))
				out.add(p.immutable());
			if (out.size() >= 24)
				break;
		}
		out.sort(Comparator.comparingDouble(p -> Vec3.atCenterOf(p).distanceToSqr(eye)));
		return out;
	}

	/** Exposed, visible ores around the player that this trip ISN'T after (remembered for later). */
	private static List<BlockPos> visibleOtherOres(LocalPlayer player, Level level) {
		List<BlockPos> out = new ArrayList<>();
		Vec3 eye = player.getEyePosition();
		BlockPos c = player.blockPosition();
		for (BlockPos p : BlockPos.betweenClosed(c.offset(-5, -3, -5), c.offset(5, 4, 5))) {
			BlockState st = level.getBlockState(p);
			if (wanted(st) || !Ores.isTarget(st, List.of(Ores.values())))
				continue;
			BlockHitResult r = level.clip(new ClipContext(eye, Vec3.atCenterOf(p), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(p))
				out.add(p.immutable());
			if (out.size() >= 24)
				break;
		}
		return out;
	}

	/**
	 * True if a torch or lantern stands on this block or hangs on its side: mining it would knock the
	 * light off. (test feedback: "it placed a torch on a block right before it broke it"): an ore
	 * or wanted stone in the floor under a freshly placed torch was mined next.
	 */
	private static boolean holdsLight(Level level, BlockPos p) {
		if (keepWhenClearing(level.getBlockState(p.above())) || level.getBlockState(p.below()).is(Blocks.LANTERN) || level.getBlockState(p.below()).is(Blocks.SOUL_LANTERN))
			return true;
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockState n = level.getBlockState(p.relative(d));
			if (n.hasProperty(net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING) && n.getBlock() instanceof net.minecraft.world.level.block.TorchBlock
					&& n.getValue(net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING) == d)
				return true; // a wall torch facing away from this block hangs on it
		}
		return false;
	}

	/** Every block this trip mines when it sees it (target ores and extra targets). */
	private static List<Block> wantedBlocks() {
		List<Block> out = new ArrayList<>(extraTargets);
		for (Ores o : targets)
			out.addAll(o.blocks);
		return out;
	}

	/**
	 * Extra blocks to mine when seen, besides ore targets (project mode asks for stone variants such
	 * as andesite or tuff this way). Cleared by {@link #start}; set right after starting.
	 */
	private static final java.util.Set<Block> extraTargets = new java.util.HashSet<>();

	/** Sets the extra blocks to mine when visible (see {@link #extraTargets}). */
	/**
	 * (test feedback: "it's collected more than enough cobblestone, why is it still strip mining?").
	 * A trip used to run its full time (or until the inventory was full) whatever it was for. The project
	 * now says what it needs ({@code goals}) and the trip heads home as soon as that's been mined
	 * ({@link #reachedGoal()}).
	 */
	static void setGoals(List<Goal> g) {
		goals.clear();
		goals.addAll(g);
		reachedGoal = false;
	}

	/** True if the last trip ended because it had mined everything it was for. */
	static boolean reachedGoal() {
		return reachedGoal;
	}

	/** Every goal reached: for each, the items gained since mining began add up to its count. */
	private static boolean goalMet(LocalPlayer player) {
		Map<Item, Integer> now = MenuClicker.counts(player);
		for (Goal g : goals) {
			int got = 0;
			for (Item i : g.items())
				got += Math.max(0, now.getOrDefault(i, 0) - goalBase.getOrDefault(i, 0));
			if (got < g.count())
				return false;
		}
		return true;
	}

	static void setExtraTargets(java.util.Collection<Block> blocks) {
		extraTargets.clear();
		extraTargets.addAll(blocks);
	}

	/** True for a target ore or an extra target block. */
	private static boolean wanted(BlockState s) {
		if (!(Ores.isTarget(s, targets) || extraTargets.contains(s.getBlock())))
			return false;
		// Only what the carried pickaxe actually gets a drop from (copper ore with a wooden
		// pickaxe drops nothing). Ores it can't harvest yet are remembered for later (MineMap).
		LocalPlayer player = Minecraft.getInstance().player;
		ItemStack pick = player == null ? null : bestPickaxe(player);
		return !s.requiresCorrectToolForDrops() || (pick != null && pick.isCorrectToolForDrops(s));
	}

	/** True if any column of the stretch has the surface within 20 blocks above its roof. */
	private static boolean nearSurface(Level level, BlockPos a, BlockPos b) {
		for (BlockPos p : BlockPos.betweenClosed(net.travelboy.minestructor.compat.Inv.min(a, b), net.travelboy.minestructor.compat.Inv.max(a, b))) {
			int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p.getX(), p.getZ()) - 1;
			if (p.getY() + 1 >= top - 20) // 20 blocks of rock over the tunnel at the least
				return true;
		}
		return false;
	}

	/** Lava or water in or right next to the blocks about to be dug. */
	/** No floor under the step and none under that either: a slope, a cave or a ravine, not a one-block hole. */
	private static boolean dropAhead(Level level, BlockPos step) {
		BlockPos f = step.below(), g = f.below();
		return !level.getBlockState(f).isFaceSturdy(level, f, Direction.UP) && !level.getBlockState(g).isFaceSturdy(level, g, Direction.UP);
	}

	private static boolean hazard(Level level, BlockPos a, BlockPos b) {
		BlockPos lo = net.travelboy.minestructor.compat.Inv.min(a, b).offset(-1, -1, -1), hi = net.travelboy.minestructor.compat.Inv.max(a, b).offset(1, 1, 1);
		for (BlockPos p : BlockPos.betweenClosed(lo, hi))
			if (!level.getFluidState(p).isEmpty())
				return true;
		return false;
	}

	/**
	 * Has Baritone break every block in the box (it walks there, picks tools and collects drops on the
	 * way), except light sources.
	 * <p>
	 * (test feedback: "it keeps breaking and placing the torches it put down before" when going back
	 * down the mine). Each trip re-walks the stairs and corridor it already dug, and
	 * {@code clearArea} breaks EVERYTHING in the box, the torches on the steps included, which the
	 * "torch every 8 steps" rule then put back. Now a box with nothing solid in it is skipped (Baritone
	 * isn't even started, so the caller moves straight on), and the rest is cleared with a
	 * {@link ClearKeepingLights} schematic that counts torches and lanterns as already fine.
	 */
	private static void clear(BlockPos a, BlockPos b) {
		BlockPos min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
		BlockPos max = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
		baritone().getPathingBehavior().cancelEverything();
		Level level = Minecraft.getInstance().level;
		if (level != null) {
			boolean anything = false;
			for (BlockPos p : BlockPos.betweenClosed(min, max)) {
				BlockState st = level.getBlockState(p);
				if (!st.isAir() && !keepWhenClearing(st)) {
					anything = true;
					break;
				}
			}
			if (!anything)
				return; // already open (a step or stretch dug on an earlier trip)
			ToolManager.prepareForArea(min, max); // the pickaxe onto the hotbar first (Baritone only uses the hotbar)
		}
		baritone().getBuilderProcess().build("minestructor_mine_clear", new ClearKeepingLights(max.getX() - min.getX() + 1, max.getY() - min.getY() + 1, max.getZ() - min.getZ() + 1), min);
	}

	/** Blocks a mine clearing leaves where they are: torches (standing and on walls) and lanterns. */
	private static boolean keepWhenClearing(BlockState s) {
		return s.getBlock() instanceof net.minecraft.world.level.block.TorchBlock || s.is(Blocks.LANTERN) || s.is(Blocks.SOUL_LANTERN);
	}

	/** An "all air" schematic like Baritone's clearArea, except that lights already there count as correct. */
	private record ClearKeepingLights(int widthX, int heightY, int lengthZ) implements baritone.api.schematic.ISchematic {
		@Override
		public BlockState desiredState(int x, int y, int z, BlockState current, List<BlockState> approxPlaceable) {
			return keepWhenClearing(current) ? current : Blocks.AIR.defaultBlockState();
		}
	}

	/**
	 * A torch for this step if it's dark (and we have one): on the side wall at head height, else on
	 * the floor. (test feedback: "it puts the torch on the ground before it breaks it, can't you
	 * put it on the wall"): the side walls of the staircase are never dug, and a torch up on the wall is
	 * out of the way of the feet and of Baritone's path.
	 */
	private static void placeTorch(Level level, BlockPos feet) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null || MenuClicker.count(player, Items.TORCH) == 0)
			return;
		if (level.getBrightness(LightLayer.BLOCK, feet) >= 8)
			return;
		MaterialReport.Pending t = torchAt(level, feet, stairDir(), -1);
		if (t == null)
			return;
		// No pillars: never on dirt put down just for it.
		BlockPlacer.start(List.of(t), "torch", false, false);
		MineMap.addTorch(t.pos());
	}

	/**
	 * Where a torch goes for the tunnel spot {@code feet} (running {@code along}): a wall torch at head
	 * height on a solid side wall that's not an ore, else a standing torch on the floor, else null.
	 * {@code index} is the spot's distance from the level's bottom along the main corridor (-1 when not
	 * in it): corridor walls at every 3rd block are where the branches go, so no torch there.
	 */
	private static MaterialReport.@Nullable Pending torchAt(Level level, BlockPos feet, Direction along, int index) {
		BlockPos head = feet.above();
		if (index < 0 || index % 3 != 0) {
			for (Direction side : new Direction[] { along.getClockWise(), along.getCounterClockWise() }) {
				BlockPos wall = head.relative(side);
				BlockState ws = level.getBlockState(wall);
				if (!level.getBlockState(head).isAir() || !ws.isFaceSturdy(level, wall, side.getOpposite()) || wanted(ws) || Ores.isTarget(ws, List.of(Ores.values()))
						|| ws.getBlock() instanceof net.minecraft.world.level.block.FallingBlock)
					continue;
				BlockState torch = Blocks.WALL_TORCH.defaultBlockState().setValue(net.minecraft.world.level.block.WallTorchBlock.FACING, side.getOpposite());
				return new MaterialReport.Pending(head.immutable(), torch, Items.TORCH);
			}
		}
		BlockState floor = level.getBlockState(feet.below());
		if (!level.getBlockState(feet).isAir() || !floor.isFaceSturdy(level, feet.below(), Direction.UP) || wanted(floor))
			return null;
		return new MaterialReport.Pending(feet.immutable(), Blocks.TORCH.defaultBlockState(), Items.TORCH);
	}

	/**
	 * Torches along a finished stretch wherever it's dark (block light under 8), at least 6 blocks
	 * apart, on the side walls (see {@link #torchAt}), so the whole tunnel is lit, not just its far end
	 * ("the whole mine is dark").
	 */
	private static void lightSegment(Level level, Segment s) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return;
		int have = MenuClicker.count(player, Items.TORCH);
		List<MaterialReport.Pending> spots = new ArrayList<>();
		BlockPos last = null;
		BlockPos bottom = BaseData.mineBottom();
		int len = s.from().distManhattan(s.to());
		int dx = s.to().getX() - s.from().getX(), dz = s.to().getZ() - s.from().getZ();
		Direction step = len == 0 ? corridorDir : dx > 0 ? Direction.EAST : dx < 0 ? Direction.WEST : dz > 0 ? Direction.SOUTH : Direction.NORTH;
		for (int i = 0; i <= len && spots.size() < have; i++) {
			BlockPos p = len == 0 ? s.from() : s.from().relative(step, i);
			if (last != null && last.distManhattan(p) < 6)
				continue;
			if (level.getBrightness(LightLayer.BLOCK, p) >= 8)
				continue;
			int index = s.line() == 0 && bottom != null ? Math.abs(p.get(corridorDir.getAxis()) - bottom.get(corridorDir.getAxis())) : -1;
			MaterialReport.Pending t = torchAt(level, p, step, index);
			if (t == null)
				continue;
			spots.add(t);
			last = p;
		}
		if (spots.isEmpty())
			return;
		BlockPlacer.start(spots, "torch", false, false);
		for (MaterialReport.Pending t : spots)
			MineMap.addTorch(t.pos());
	}

	// ------------------------------------------------------------------ unloading

	/** Stores the trip's gains (keeping tools, torches, food and a stack of throwaway blocks). */
	private static void goDeposit(LocalPlayer player) {
		Map<Item, Integer> gained = MenuClicker.gainedSince(player, invAtStart);
		// Keep the tools, torches, food and a stack of blocks for the next trip.
		gained.keySet().removeIf(i -> new ItemStack(i).is(ItemTags.PICKAXES) || i == Items.TORCH || FoodManager.isSafeFood(new ItemStack(i)));
		for (Item t : THROWAWAY)
			gained.computeIfPresent(t, (k, v) -> Math.max(0, v - 64));
		gained.values().removeIf(v -> v <= 0);
		stage = Stage.DEPOSIT;
		deposit = gained.isEmpty() || BaseData.chestCount() == 0 ? null : new DepositTrip(gained);
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
