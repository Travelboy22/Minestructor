package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Survival tab's open-ended outdoor work: chopping trees (a tree farm or a forest), gathering a surface block
 * (sand, gravel, clay...) and hunting animals for food, for as long as the player wants.
 *
 * <h2>Why</h2>
 * User, 22:25: "in the survival tab we are going to put some open-ended stuff for like if the player just wants it to go
 * mining, or wants it to go chop down logs in a tree farm or forest, or if the player wants it to go farm food and replant
 * them as it goes. everything like that and make it all work". Mining ({@link MineJob}) and farming ({@link FarmJob}) were
 * already Survival tasks; chopping, gathering and hunting only existed as short project runs ({@link GatherJob},
 * {@link HuntJob}: a few minutes each, with the project deciding what came next). This is the part around them that a
 * player would otherwise do: start again, plant what was chopped, carry the haul home, wait for the trees to grow back.
 *
 * <h2>How ({@link Stage})</h2>
 * <ol>
 *   <li><b>WORK</b>: one run of the inner job, within the chosen radius of where the player stood at the start:
 *       {@link GatherJob#startSurvival} (trees inside the base count too; whole trunks; scaffolding taken down) or
 *       {@link HuntJob#startAt} (adult animals only, never named, leashed, in the base or a farm, and always 2 of a kind
 *       left nearby). A run ends after a few minutes, on a full inventory, or when nothing more is found.</li>
 *   <li><b>SWEEP</b> (trees): picks up saplings, apples, sticks and logs around the trees chopped so far (the leaves have
 *       been decaying meanwhile).</li>
 *   <li><b>PLANT</b> (trees, replant on): a matching sapling on every chopped single trunk that didn't get one at once
 *       (none was carried then), placed by {@link BlockPlacer} like any block.</li>
 *   <li><b>COOK</b> (hunting, cook on): the raw meat goes through the base furnaces ({@link SmeltJob}, which stores the
 *       cooked food itself).</li>
 *   <li><b>DEPOSIT</b>: when the inventory is nearly full or the job ends, what this job gained goes in the base chests
 *       ({@link DepositTrip}); saplings for the next replanting stay. With no base chests, a full inventory ends it.</li>
 *   <li><b>WAIT</b>: nothing left to chop or hunt in range: waits ({@link #REGROW_TICKS}) for trees to grow and animals
 *       to breed, eating if hungry, then works again; after {@link #MAX_EMPTY} empty rounds in a row it stops.</li>
 * </ol>
 * It stops when the amount asked for has been gained (0 = until the player stops it), on N, or as above. Gathering a
 * surface block doesn't wait (sand doesn't grow back): nothing left in range ends it.
 */
final class OutdoorJob {
	/** What kind of work. */
	enum Kind {
		TREES("Woodcutting"), GATHER("Gathering"), HUNT("Hunting");

		final String label;

		Kind(String label) {
			this.label = label;
		}
	}

	private enum Stage {
		WORK, SWEEP, PLANT, COOK, DEPOSIT, HOME, WAIT, DONE
	}

	/** Free inventory slots at or below which the haul goes home. */
	private static final int FULL_AT = 3;
	/** How long to wait for trees to grow back / animals to breed before looking again (4 min). */
	private static final int REGROW_TICKS = 4 * 60 * 20;
	/** Empty rounds in a row (nothing found anywhere in range) before giving up. */
	private static final int MAX_EMPTY = 6;
	/** Saplings of each kind kept for replanting (the rest go in the chests). */
	private static final int KEEP_SAPLINGS = 32;

	private static Stage stage = Stage.DONE;
	private static Kind kind = Kind.TREES;
	private static ItemSources.@Nullable Source source;
	private static Set<EntityType<?>> animals = Set.of();
	/** The items that count towards the amount (logs, sand, meat...). */
	private static Set<Item> goalItems = Set.of();
	/** Everything this job brings home (goal items plus by-products: saplings, sticks, leather...). */
	private static Set<Item> outputs = Set.of();
	private static int amount; // 0 = until stopped
	private static BlockPos center = BlockPos.ZERO;
	private static int radius;
	private static boolean replant, cook;
	/** The tool kind this job wears out (null: none), and whether running out of it ended the job (go home then). */
	private static net.minecraft.tags.@Nullable TagKey<Item> tool;
	private static boolean outOfTools = false;
	private static int homeTicks = 0;

	/** Goal items gained in earlier rounds (stored or cooked), plus the count at the start of the current round. */
	private static int doneBefore = 0;
	private static int roundStartCount = 0;
	/** Inventory when the job started or last unloaded (only what was gained since goes in the chests). */
	private static Map<Item, Integer> invAtStart = new HashMap<>();
	private static int emptyRounds = 0, rounds = 0, planted = 0, stored = 0;
	private static int waitLeft = 0;
	/** After the current SWEEP/PLANT/COOK/DEPOSIT chain: true = the job ends, false = back to work (or WAIT). */
	private static boolean ending = false, waitAfter = false;
	private static String endMessage = "";

	/** Chopped trees still to plant (spot -> sapling), and the area round everything chopped (for the sweep). */
	private static final List<Trees.Replant> stumps = new ArrayList<>();
	private static final List<BlockPos> choppedArea = new ArrayList<>();
	private static @Nullable DropCollector sweeper;
	private static @Nullable DepositTrip deposit;

	private static final List<String> problems = new ArrayList<>();
	private static String finalMessage = "";

	private OutdoorJob() {
	}

	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static Kind kind() {
		return kind;
	}

	static String finalMessage() {
		return finalMessage;
	}

	static List<String> problems() {
		return problems;
	}

	// ------------------------------------------------------------------ choices for the screens

	/** "Any tree" or one kind ("oak", "jungle"...): its log blocks and items (from {@link Trees}, so every wood works). */
	static ItemSources.@Nullable Source woodSource(String wood) {
		Set<Item> items = new HashSet<>();
		Set<net.minecraft.world.level.block.Block> blocks = new HashSet<>();
		for (Trees.Kind k : Trees.all()) {
			if (wood.equals("any") ? k.nether() : !wood.equals(k.id()))
				continue; // ("any tree" means the overworld's: the nether's fungi are picked by name)
			for (var b : k.logs()) {
				blocks.add(b);
				items.add(b.asItem());
			}
		}
		if (blocks.isEmpty())
			return null;
		Trees.Kind one = Trees.byId(wood);
		String label = wood.equals("any") ? "Wood" : (one != null ? one.name() : woodName(wood)) + (one != null && one.nether() ? " stems" : " logs");
		return new ItemSources.Source(ItemSources.Kind.SURFACE, label, items, blocks, Set.of(), 0, null);
	}

	/** Every kind of tree (ids), overworld first ({@link Trees#all}). */
	static List<String> woods() {
		List<String> out = new ArrayList<>();
		for (Trees.Kind k : Trees.all())
			out.add(k.id());
		return out;
	}

	/** "dark_oak" -> "Dark oak". */
	static String woodName(String w) {
		String s = w.replace('_', ' ');
		return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
	}

	/** Surface blocks worth gathering by hand, as items (only ones with a surface source). */
	static List<Item> gatherables() {
		List<Item> out = new ArrayList<>();
		for (Item i : List.of(Items.SAND, Items.RED_SAND, Items.GRAVEL, Items.FLINT, Items.CLAY_BALL, Items.DIRT, Items.PUMPKIN, Items.SUGAR_CANE, Items.CACTUS,
				Items.BAMBOO, Items.WHEAT_SEEDS, Items.SNOWBALL, Items.SWEET_BERRIES, Items.KELP)) {
			ItemSources.Source s = ItemSources.sourceOf(i);
			if (s != null && s.kind() == ItemSources.Kind.SURFACE && !s.blocks().isEmpty())
				out.add(i);
		}
		return out;
	}

	/** Food animals: "all" or one of cow, pig, sheep, chicken, rabbit. */
	static Set<EntityType<?>> animalsFor(String what) {
		return switch (what) {
			case "cow" -> Set.of(EntityTypes.COW);
			case "pig" -> Set.of(EntityTypes.PIG);
			case "sheep" -> Set.of(EntityTypes.SHEEP);
			case "chicken" -> Set.of(EntityTypes.CHICKEN);
			case "rabbit" -> Set.of(EntityTypes.RABBIT);
			default -> Set.of(EntityTypes.COW, EntityTypes.PIG, EntityTypes.SHEEP, EntityTypes.CHICKEN, EntityTypes.RABBIT);
		};
	}

	/** Raw meat items (what the amount counts, and what gets cooked). */
	private static final Set<Item> RAW_MEAT = Set.of(Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.RABBIT);
	/** Everything a food animal drops. */
	private static final Set<Item> ANIMAL_DROPS = Set.of(Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.RABBIT, Items.LEATHER, Items.FEATHER,
			Items.RABBIT_HIDE, Items.RABBIT_FOOT, Items.WOOL.pick(net.minecraft.world.item.DyeColor.WHITE), Items.COOKED_BEEF, Items.COOKED_PORKCHOP, Items.COOKED_MUTTON, Items.COOKED_CHICKEN,
			Items.COOKED_RABBIT, Items.EGG);

	// ------------------------------------------------------------------ start / stop

	/**
	 * Starts chopping or gathering {@code src} (trees when its blocks are logs) within {@code r} of {@code c}.
	 *
	 * @return an error, or null if it started
	 */
	static @Nullable String startGather(ItemSources.Source src, int amountWanted, BlockPos c, int r, boolean plantSaplings) {
		boolean trees = false;
		for (var b : src.blocks())
			if (b.defaultBlockState().is(BlockTags.LOGS))
				trees = true;
		kind = trees ? Kind.TREES : Kind.GATHER;
		source = src;
		animals = Set.of();
		goalItems = src.items();
		Set<Item> out = new HashSet<>(src.items());
		if (trees) {
			out.add(Items.STICK);
			out.add(Items.APPLE);
			out.add(Items.COCOA_BEANS);
			out.addAll(Trees.saplings());
			for (Trees.Kind k : Trees.all())
				for (var b : k.body())
					out.add(b.asItem());
		}
		outputs = out;
		replant = trees && plantSaplings;
		cook = false;
		return begin(amountWanted, c, r);
	}

	/** Starts hunting {@code which} for food within {@code r} of {@code c} (cooking at the base if asked). */
	static @Nullable String startHunt(Set<EntityType<?>> which, int amountWanted, BlockPos c, int r, boolean cookIt) {
		if (which.isEmpty())
			return "Pick an animal to hunt.";
		kind = Kind.HUNT;
		source = null;
		animals = which;
		goalItems = RAW_MEAT;
		Set<Item> out = new HashSet<>(ANIMAL_DROPS);
		for (Item i : BuiltInRegistries.ITEM)
			if (new ItemStack(i).is(ItemTags.WOOL))
				out.add(i);
		outputs = out;
		replant = false;
		cook = cookIt;
		return begin(amountWanted, c, r);
	}

	private static @Nullable String begin(int amountWanted, BlockPos c, int r) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return "Not in a world.";
		// The tool it wears out; with "stop when out of tools" on, it doesn't start without one
		tool = kind == Kind.HUNT || source == null ? null : ToolNeeds.toolFor(source.blocks());
		if (tool != null && BotConfig.stopNoTools && !player.getAbilities().instabuild && !ToolNeeds.has(player, tool))
			return "You have no " + ToolNeeds.name(tool) + ". Bring one, or set \"Out of tools\" to keep going by hand.";
		outOfTools = false;
		amount = Math.max(0, amountWanted);
		center = c.immutable();
		radius = Math.max(16, r);
		problems.clear();
		finalMessage = "";
		endMessage = "";
		doneBefore = 0;
		emptyRounds = 0;
		rounds = 0;
		planted = 0;
		stored = 0;
		ending = false;
		waitAfter = false;
		wrappingUp = false;
		stumps.clear();
		choppedArea.clear();
		sweeper = null;
		deposit = null;
		invAtStart = MenuClicker.counts(player);
		roundStartCount = countGoal(player);
		GatherJob.reset(); // a fresh list of unreachable spots
		GatherJob.takeUnplanted();
		GatherJob.takeChopped();
		startRound(player);
		return stage == Stage.DONE ? finalMessage : null;
	}

	/** Stops at once (whatever runs inside it too). */
	static void cancel() {
		if (stage == Stage.DONE)
			return;
		GatherJob.cancel();
		HuntJob.cancel();
		if (stage == Stage.COOK)
			SmeltJob.cancel();
		if (stage == Stage.PLANT)
			BlockPlacer.cancel();
		if (stage == Stage.HOME)
			BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoal(null);
		if (sweeper != null)
			sweeper.cancel();
		FoodManager.cancel();
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		stage = Stage.DONE;
		if (finalMessage.isEmpty())
			finalMessage = summary("Stopped");
	}

	// ------------------------------------------------------------------ status

	/** Goal items gained so far (stored, cooked or still carried). */
	private static int progress() {
		LocalPlayer p = Minecraft.getInstance().player;
		return doneBefore + (p == null ? 0 : Math.max(0, countGoal(p) - roundStartCount));
	}

	private static String what() {
		return switch (kind) {
			case TREES -> source != null ? source.label().toLowerCase() : "wood";
			case GATHER -> source != null ? source.label().toLowerCase() : "blocks";
			case HUNT -> "raw meat";
		};
	}

	private static String counter() {
		return progress() + (amount > 0 ? "/" + amount : "") + " " + what();
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
			case WORK -> (kind == Kind.HUNT ? HuntJob.activity() : GatherJob.activity()) + " · " + counter();
			case SWEEP -> "Picking up saplings and apples · " + counter();
			case PLANT -> "Planting saplings (" + stumps.size() + " tree" + (stumps.size() == 1 ? "" : "s") + " to go)";
			case COOK -> "Cooking the meat: " + SmeltJob.activity();
			case DEPOSIT -> "Taking it home to the base chests · " + counter();
			case HOME -> "Out of " + (tool != null ? ToolNeeds.name(tool) + "s" : "tools") + ": heading home";
			case WAIT -> FoodManager.isActive() ? "Eating while " + (kind == Kind.HUNT ? "the animals breed" : "the trees grow")
					: "Waiting for " + (kind == Kind.HUNT ? "the animals to breed" : "the trees to grow back") + ": looking again in " + (waitLeft / 1200) + "m "
							+ (waitLeft % 1200 / 20) + "s · " + counter();
			case DONE -> finalMessage;
		};
	}

	private static String summary(String head) {
		StringBuilder sb = new StringBuilder(head).append(": ").append(progress()).append(" ").append(what());
		if (kind == Kind.TREES && planted > 0)
			sb.append(", ").append(planted).append(" sapling").append(planted == 1 ? "" : "s").append(" planted");
		if (stored > 0)
			sb.append(", ").append(stored).append(" item").append(stored == 1 ? "" : "s").append(" put in the base chests");
		return sb.append(".").toString();
	}

	// ------------------------------------------------------------------ tick

	static void tick() {
		if (stage == Stage.DONE)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null) {
			cancel();
			return;
		}
		switch (stage) {
			case WORK -> workTick(player);
			case SWEEP -> {
				if (sweeper != null && !sweeper.tick())
					return;
				sweeper = null;
				startPlant(player, level);
			}
			case PLANT -> {
				BlockPlacer.tick();
				if (BlockPlacer.isActive())
					return;
				for (var it = stumps.iterator(); it.hasNext();) {
					Trees.Replant r = it.next();
					boolean all = true;
					for (BlockPos q : r.spots())
						if (!(r.sapling() instanceof BlockItem bi) || level.getBlockState(q).getBlock() != bi.getBlock())
							all = false;
					if (all) {
						planted += r.spots().size();
						it.remove();
					} else if (!GatherJob.plantable(level, r))
						it.remove(); // something else is there now (or half planted): nothing more to do here
				}
				afterPlant(player);
			}
			case COOK -> {
				SmeltJob.tick();
				if (SmeltJob.isActive())
					return;
				for (String p : SmeltJob.problems())
					note(p);
				invAtStart = MenuClicker.counts(player); // the cooked food went in the chests; the rest is measured from here
				roundStartCount = countGoal(player); // (banked in startCook)
				startDeposit(player);
			}
			case DEPOSIT -> {
				if (deposit != null) {
					deposit.tick();
					if (!deposit.isDone())
						return;
					for (String p : deposit.problems())
						note(p);
					stored += deposit.stored();
					deposit = null;
				}
				invAtStart = MenuClicker.counts(player);
				roundStartCount = countGoal(player); // (banked in startDeposit; the stored ones are counted already)
				wrappingUp = false;
				if (ending) {
					if (outOfTools && hasHome() && !atHome(player)) {
						stage = Stage.HOME;
						homeTicks = 0;
						BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess()
								.setGoalAndPath(new baritone.api.pathing.goals.GoalNear(BaseLayout.groundAt(BaseLayout.center()), 3));
						return;
					}
					finish(endMessage);
					return;
				}
				if (MenuClicker.freeSlots(player) <= FULL_AT) {
					finish(summary(BaseData.chestCount() == 0 ? "Inventory full (set base chests in the Project tab so I can unload)" : "Inventory still full after unloading (the base chests may be full, or the rest is your own things)"));
					return;
				}
				if (waitAfter) {
					waitAfter = false;
					stage = Stage.WAIT;
					waitLeft = REGROW_TICKS;
					return;
				}
				startRound(player);
			}
			case HOME -> {
				var goal = BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess();
				if (goal.isActive() && !atHome(player) && ++homeTicks < 3 * 60 * 20)
					return;
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
				finish(endMessage);
			}
			case WAIT -> {
				if (FoodManager.isActive()) {
					FoodManager.tick();
					return;
				}
				if (FoodManager.hungry(player) && FoodManager.hasFood(player) && player.tickCount - lastEatTry > 200) {
					lastEatTry = player.tickCount;
					FoodManager.start();
					return;
				}
				if (Guardian.active())
					return;
				if (--waitLeft <= 0)
					startRound(player);
			}
			default -> {
			}
		}
	}

	private static int lastEatTry = -1000;

	/** Starts the next run of the inner job (after a bite to eat if hungry). */
	private static void startRound(LocalPlayer player) {
		wrappingUp = false;
		if (FoodManager.hungry(player) && FoodManager.hasFood(player) && !FoodManager.isActive() && player.tickCount - lastEatTry > 200) {
			lastEatTry = player.tickCount; // (once per 10 s: food it can't eat right now never holds the job up)
			FoodManager.start();
			stage = Stage.WAIT; // eats, then the wait (1 tick) starts the round
			waitLeft = 1;
			return;
		}
		bank(player);
		int want = amount > 0 ? Math.max(1, amount - progress()) : 100_000;
		rounds++;
		if (kind == Kind.HUNT) {
			HuntJob.startAt(animals, goalItems, want, center, radius);
			if (!HuntJob.isActive()) {
				finish(HuntJob.finalMessage());
				return;
			}
		} else {
			ItemSources.Source src = source;
			if (src == null) {
				finish("Nothing to gather.");
				return;
			}
			GatherJob.startSurvival(src, want, center, radius);
			if (!GatherJob.isActive()) {
				finish(GatherJob.finalMessage());
				return;
			}
		}
		stage = Stage.WORK;
	}

	/** WORK: ticks the inner job; when it ends, decides what's next. */
	private static void workTick(LocalPlayer player) {
		boolean hunt = kind == Kind.HUNT;
		// The last axe (shovel...) broke: take the haul home and stop there (no base: stop right here)
		if (tool != null && BotConfig.stopNoTools && player.tickCount % 20 == 0 && !player.getAbilities().instabuild && !ToolNeeds.has(player, tool)) {
			GatherJob.cancel();
			HuntJob.cancel();
			for (String p : GatherJob.problems())
				note(p);
			if (kind == Kind.TREES) {
				stumps.addAll(GatherJob.takeUnplanted());
				choppedArea.addAll(GatherJob.takeChopped());
			}
			outOfTools = true;
			wrapUp(player, true, summary("Out of " + ToolNeeds.name(tool) + "s, so I " + (hasHome() ? "came home" : "stopped here")));
			return;
		}
		if (hunt) {
			HuntJob.tick();
			if (HuntJob.isActive())
				return;
		} else {
			GatherJob.tick();
			if (GatherJob.isActive())
				return;
		}
		for (String p : hunt ? HuntJob.problems() : GatherJob.problems())
			note(p);
		if (kind == Kind.TREES) {
			stumps.addAll(GatherJob.takeUnplanted());
			choppedArea.addAll(GatherJob.takeChopped());
		}
		int gainedThisRound = Math.max(0, countGoal(player) - roundStartCount);
		boolean nothing = hunt ? HuntJob.nothingFound() || gainedThisRound == 0 : GatherJob.nothingFound() || gainedThisRound == 0;
		boolean reached = amount > 0 && progress() >= amount;
		boolean full = MenuClicker.freeSlots(player) <= FULL_AT;
		emptyRounds = nothing ? emptyRounds + 1 : 0;

		if (reached) {
			wrapUp(player, true, summary("Done"));
			return;
		}
		if (full) {
			if (BaseData.chestCount() == 0) {
				wrapUp(player, true, summary("Inventory full (set base chests in the Project tab so I can unload and keep going)"));
				return;
			}
			wrapUp(player, false, "");
			return;
		}
		if (nothing) {
			if (kind == Kind.GATHER) {
				wrapUp(player, true, summary("No more " + what() + " within " + radius + " blocks"));
				return;
			}
			if (emptyRounds >= MAX_EMPTY) {
				wrapUp(player, true, summary("Nothing more to " + (hunt ? "hunt" : "chop") + " within " + radius + " blocks for a long while, so I stopped"));
				return;
			}
			waitAfter = true; // plant and unload first, then wait for things to grow back
			wrapUp(player, false, "");
			return;
		}
		// A normal round end (time's up): plant what can be planted, then straight back to work.
		if (kind == Kind.TREES && replant && !stumps.isEmpty() && carriesSaplingFor(player)) {
			wrappingUp = false;
			startPlant(player, Minecraft.getInstance().level);
			return;
		}
		startRound(player);
	}

	/** SWEEP -> PLANT -> COOK -> DEPOSIT, then the job ends ({@code end}) or goes on. */
	private static void wrapUp(LocalPlayer player, boolean end, String message) {
		wrappingUp = true;
		ending = end;
		endMessage = message;
		if (kind == Kind.TREES && !choppedArea.isEmpty()) {
			sweeper = new DropCollector(sweepBox(), outputs, 30 * 20);
			stage = Stage.SWEEP;
			return;
		}
		startPlant(player, Minecraft.getInstance().level);
	}

	/** The box round everything chopped (for picking up what the leaves dropped), at most 64 blocks across. */
	private static AABB sweepBox() {
		int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
		for (BlockPos p : choppedArea) {
			x0 = Math.min(x0, p.getX());
			z0 = Math.min(z0, p.getZ());
			y0 = Math.min(y0, p.getY());
			x1 = Math.max(x1, p.getX());
			z1 = Math.max(z1, p.getZ());
			y1 = Math.max(y1, p.getY());
		}
		choppedArea.clear();
		int cx = (x0 + x1) / 2, cz = (z0 + z1) / 2;
		x0 = Math.max(x0, cx - 32);
		x1 = Math.min(x1, cx + 32);
		z0 = Math.max(z0, cz - 32);
		z1 = Math.min(z1, cz + 32);
		return new AABB(x0 - 6, y0 - 3, z0 - 6, x1 + 7, y1 + 4, z1 + 7);
	}

	private static boolean carriesSaplingFor(LocalPlayer player) {
		for (Trees.Replant r : stumps)
			if (MenuClicker.count(player, r.sapling()) >= r.spots().size())
				return true;
		return false;
	}

	/** PLANT: a sapling on every chopped single trunk there's a matching sapling for (or on to the next stage). */
	private static void startPlant(LocalPlayer player, @Nullable Level level) {
		if (replant && level != null && !stumps.isEmpty()) {
			Map<Item, Integer> have = new HashMap<>();
			List<MaterialReport.Pending> todo = new ArrayList<>();
			for (Trees.Replant r : stumps) {
				int left = have.computeIfAbsent(r.sapling(), x -> MenuClicker.count(player, x));
				// a 2x2 tree gets its four at once or not at all (dark and pale oak grow from nothing less)
				if (left < r.spots().size() || !(r.sapling() instanceof BlockItem bi) || !GatherJob.plantable(level, r))
					continue;
				boolean loaded = true;
				for (BlockPos q : r.spots())
					loaded &= level.isLoaded(q);
				if (!loaded)
					continue;
				have.put(r.sapling(), left - r.spots().size());
				for (BlockPos q : r.spots())
					todo.add(new MaterialReport.Pending(q, bi.getBlock().defaultBlockState(), r.sapling()));
			}
			if (!todo.isEmpty()) {
				BlockPlacer.start(todo, "sapling", true, false);
				if (BlockPlacer.isActive()) {
					stage = Stage.PLANT;
					return;
				}
			}
		}
		afterPlant(player);
	}

	/** After planting: back to work when it was planting between two runs, else on to COOK / DEPOSIT. */
	private static void afterPlant(LocalPlayer player) {
		if (!wrappingUp) {
			startRound(player);
			return;
		}
		startCook(player);
	}

	/** True while a SWEEP/PLANT/COOK/DEPOSIT chain runs (set by {@link #wrapUp}, cleared when it's over). */
	private static boolean wrappingUp = false;

	private static void startCook(LocalPlayer player) {
		bank(player);
		if (kind == Kind.HUNT && cook) {
			Map<Item, Integer> raw = new HashMap<>();
			for (Item i : RAW_MEAT) {
				int n = MenuClicker.count(player, i);
				if (n > 0)
					raw.put(i, n);
			}
			if (!raw.isEmpty()) {
				SmeltJob.start(raw, BotConfig.smeltWoodFuel, 2);
				if (SmeltJob.isActive()) {
					stage = Stage.COOK;
					return;
				}
				note(SmeltJob.finalMessage());
			}
		}
		startDeposit(player);
	}

	/** DEPOSIT: what this job gained goes in the base chests (saplings for replanting stay). */
	private static void startDeposit(LocalPlayer player) {
		bank(player);
		stage = Stage.DEPOSIT;
		deposit = null;
		if (BaseData.chestCount() == 0)
			return;
		Map<Item, Integer> gained = MenuClicker.gainedSince(player, invAtStart);
		gained.keySet().removeIf(i -> !outputs.contains(i));
		if (replant)
			for (Item i : new ArrayList<>(gained.keySet()))
				if (Trees.saplings().contains(i))
					gained.computeIfPresent(i, (k, v) -> Math.max(0, Math.min(v, MenuClicker.count(player, k) - KEEP_SAPLINGS)));
		gained.values().removeIf(v -> v <= 0);
		if (!gained.isEmpty())
			deposit = new DepositTrip(gained);
	}

	private static void finish(String message) {
		wrappingUp = false;
		finalMessage = message.isEmpty() ? summary("Done") : message;
		stage = Stage.DONE;
	}

	/** A home to go back to (the base area). */
	private static boolean hasHome() {
		return BaseData.hasBounds();
	}

	/** At (or in) the base. */
	private static boolean atHome(LocalPlayer player) {
		return BaseData.inBounds(player.blockPosition()) || player.blockPosition().distSqr(BaseLayout.groundAt(BaseLayout.center())) <= 16;
	}

	/** Counts what's carried now into {@link #doneBefore} and measures from here on (before items leave the inventory). */
	private static void bank(LocalPlayer player) {
		doneBefore = progress();
		roundStartCount = countGoal(player);
	}

	private static void note(String p) {
		if (p != null && !p.isEmpty() && !problems.contains(p) && problems.size() < 30)
			problems.add(p);
	}

	private static int countGoal(LocalPlayer p) {
		int n = 0;
		for (Item i : goalItems)
			n += MenuClicker.count(p, i);
		return n;
	}
}
