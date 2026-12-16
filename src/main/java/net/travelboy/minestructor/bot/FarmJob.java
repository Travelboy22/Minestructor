package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Farming: harvests what's ripe in the chosen farms, picks up the drops, replants every empty plot
 * with the same crop that grew there before (never mixing), puts the harvest in the base chests,
 * and (if asked) waits and does it all again.
 *
 * <h2>Stages</h2>
 * SCAN (find ripe tasks, and remember soil -> crop for every planted plot in {@link BaseData}) ->
 * HARVEST -> COLLECT (walk to item drops in and around the farms, max 60 s) -> SEEDS (fetch missing
 * seeds from base chests if they have any) -> PLANT (empty soil whose crop is remembered; trampled
 * dirt is tilled first when a hoe is carried, and still tilled when the seeds have run out, so a
 * farm is always one whole field) -> DEPOSIT (everything gained except enough seed to
 * replant every known plot, max 64 per type) -> WAIT (eat if hungry) -> SCAN again, or DONE.
 *
 * <h2>Working a task ({@link Phase})</h2>
 * PICK the nearest remaining task (skip it if no longer needed) -> WALK with Baritone
 * {@code GoalNear(pos, 2)} until within {@link #REACH} and on the ground (max 600 ticks, else the
 * task is counted as skipped) -> AIM smoothly at a visible point (for planting: the exact top face
 * of the soil, which must be visible) -> ACT: break by holding attack
 * ({@code continueDestroyBlock} each tick, max 120 ticks; an axe is selected for melons/pumpkins),
 * right-click berries, or right-click the soil top with the seed. A freshly harvested crop is
 * replanted on the spot when the seed is carried. -> VERIFY (5 ticks).
 *
 * <h2>Interruptions</h2>
 * On a Guardian epoch change the current task is put back and the phase restarts from PICK.
 */
final class FarmJob {
	enum Stage {
		SCAN, HARVEST, COLLECT, SEEDS, PLANT, DEPOSIT, WAIT, DONE
	}

	/** Steps of one task; see the class comment. */
	private enum Phase {
		PICK, WALK, AIM, ACT, VERIFY
	}

	/** Interaction distance used (slightly under vanilla 4.5 for margin). */
	private static final double REACH = 4.2;
	/** Farms bigger than this many blocks are skipped (protects against scanning a huge mis-marked box). */
	private static final int MAX_FARM_BLOCKS = 200_000;

	private static Stage stage = Stage.DONE;
	private static Phase phase = Phase.PICK;
	private static final List<BaseData.Farm> farms = new ArrayList<>();
	private static boolean repeat = false;
	private static int intervalTicks = 6000;
	/** Remaining tasks for the current stage, the task in progress, and where to click it. */
	private static final List<Crops.Task> tasks = new ArrayList<>();
	/**
	 * Plots whose click point wasn't in plain view from where the bot stood (a neighbour's crop in the line of sight, a
	 * low angle across the field): tried again after the rest, from right beside them, up to twice. They used to be
	 * dropped at once as "out of reach", leaving gaps in a fully reachable field.
	 */
	private static final List<Crops.Task> deferred = new ArrayList<>();
	private static final Map<BlockPos, Integer> retries = new HashMap<>();
	/** The current task is a retry: walk right up to it (within 1.5 blocks) before aiming. */
	private static boolean needClose = false;
	private static Crops.@Nullable Task current;
	private static @Nullable BlockHitResult aimHit;
	private static final SmoothLook look = new SmoothLook();
	private static int timer = 0;
	/** Ticks spent collecting drops, and the drop being walked to. */
	private static int collectTicks = 0;
	private static @Nullable ItemEntity chasing;
	private static @Nullable DepositTrip deposit;
	/** Inventory at the start of the round (so only the harvest is deposited). */
	private static Map<Item, Integer> invAtStart = new HashMap<>();
	/** Counters for the final message, and ticks left in the WAIT stage. */
	private static int harvested = 0, planted = 0, rounds = 0, skipped = 0;
	private static int waitLeft = 0;
	private static final List<String> problems = new ArrayList<>();
	private static String finalMessage = "";
	/** Every cocoa pod seen in the farms (spot -> the side its jungle log is on), to plant a bean back after picking. */
	private static final Map<BlockPos, Direction> cocoaSpots = new HashMap<>();
	/** Guardian epoch when last checked (a change means a fight interrupted us). */
	private static int epochSeen = 0;

	private FarmJob() {
	}

	/** True while farming (including waiting between rounds). */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static List<String> problems() {
		return problems;
	}

	static String finalMessage() {
		return finalMessage;
	}

	/** Starts farming the given farms, once or every {@code intervalMinutes} (min 1). */
	static void start(List<BaseData.Farm> which, boolean keepGoing, int intervalMinutes) {
		farms.clear();
		farms.addAll(which);
		repeat = keepGoing;
		intervalTicks = Math.max(1, intervalMinutes) * 1200;
		problems.clear();
		harvested = planted = rounds = skipped = 0;
		deferred.clear();
		retries.clear();
		finalMessage = "";
		epochSeen = Guardian.epoch();
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null || farms.isEmpty()) {
			stage = Stage.DONE;
			finalMessage = "No farms to work on.";
			return;
		}
		invAtStart = MenuClicker.counts(player);
		stage = Stage.SCAN;
	}

	/** Stops farming (releases the attack key, stops Baritone and any trip). */
	static void cancel() {
		RestockTrip.cancel();
		if (deposit != null)
			deposit.cancel();
		deposit = null;
		Minecraft.getInstance().options.keyAttack.setDown(false);
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		FoodManager.cancel();
		stage = Stage.DONE;
	}

	/** Sidebar text. */
	static String activity() {
		String where = current != null ? " at " + BlockPlacer.fmt(current.pos()) : "";
		return switch (stage) {
			case SCAN -> "Looking over the farms";
			case HARVEST -> "Harvesting (" + harvested + " so far, " + tasks.size() + " to go)" + where;
			case COLLECT -> "Picking up the harvest";
			case SEEDS -> "Getting seeds: " + RestockTrip.activity();
			case PLANT -> "Replanting (" + planted + " so far, " + tasks.size() + " to go)" + where;
			case DEPOSIT -> deposit != null ? deposit.activity() : "Putting the harvest away";
			case WAIT -> FoodManager.isActive() ? "Eating while the crops grow" : "Waiting for crops to grow: next round in " + (waitLeft / 1200) + "m " + (waitLeft % 1200 / 20) + "s";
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
			// A fight interrupted us: redo the current step from wherever we are now.
			epochSeen = Guardian.epoch();
			if (current != null && (stage == Stage.HARVEST || stage == Stage.PLANT))
				tasks.add(current); // Don't lose the task we were walking to / working on
			phase = Phase.PICK;
			current = null;
			mc.options.keyAttack.setDown(false);
		}
		switch (stage) {
			case SCAN -> {
				rounds++;
				scanHarvest(level);
				stage = Stage.HARVEST;
				phase = Phase.PICK;
			}
			case HARVEST -> {
				if (workTick(mc, player, level)) {
					stage = Stage.COLLECT;
					collectTicks = 0;
					chasing = null;
				}
			}
			case COLLECT -> {
				if (collectTick(player, level)) {
					scanPlant(level);
					Map<Item, Integer> shopping = seedShortage(player);
					stage = Stage.SEEDS;
					if (!shopping.isEmpty()) {
						RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
						if (RestockTrip.isActive())
							return;
					}
					stage = Stage.PLANT;
					phase = Phase.PICK;
				}
			}
			case SEEDS -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive()) {
					stage = Stage.PLANT;
					phase = Phase.PICK;
				}
			}
			case PLANT -> {
				if (workTick(mc, player, level))
					goDeposit(player);
			}
			case DEPOSIT -> {
				if (deposit != null) {
					deposit.tick();
					if (!deposit.isDone())
						return;
					problems.addAll(deposit.problems());
					deposit = null;
				}
				invAtStart = MenuClicker.counts(player);
				if (repeat) {
					stage = Stage.WAIT;
					waitLeft = intervalTicks;
				} else {
					finish();
				}
			}
			case WAIT -> {
				if (FoodManager.isActive()) {
					FoodManager.tick();
					return;
				}
				if (FoodManager.hungry(player) && FoodManager.hasFood(player)) {
					FoodManager.start();
					return;
				}
				if (--waitLeft <= 0)
					stage = Stage.SCAN;
			}
			default -> {
			}
		}
	}

	/**
	 * The right thing in hand for harvesting {@code s} ({@link Crops#toolFor}): the best tool of the first kind
	 * carried on the hotbar (brought there first), or for "by hand" a slot that holds nothing that wears (a tool used on
	 * cactus or cane would lose durability for nothing). Anything else: left as it is.
	 */
	private static void selectToolFor(LocalPlayer player, BlockState s) {
		List<net.minecraft.tags.TagKey<Item>> kinds = Crops.toolFor(s);
		if (kinds == null)
			return;
		var inv = player.getInventory();
		if (kinds.isEmpty()) {
			if (!inv.getItem(inv.getSelectedSlot()).isDamageableItem())
				return;
			for (int i = 0; i < 9; i++)
				if (!inv.getItem(i).isDamageableItem()) {
					inv.setSelectedSlot(i);
					return;
				}
			return;
		}
		ToolManager.prepareFor(List.of(s));
		for (net.minecraft.tags.TagKey<Item> k : kinds) {
			int best = -1;
			float speed = 0;
			for (int i = 0; i < 9; i++) {
				var st = inv.getItem(i);
				if (st.is(k) && st.getDestroySpeed(s) > speed) {
					speed = st.getDestroySpeed(s);
					best = i;
				}
			}
			if (best >= 0) {
				inv.setSelectedSlot(best);
				return;
			}
			if (MenuClicker.selectMatching(player, st -> st.is(k)))
				return; // (one in the main inventory: brought to the hotbar)
		}
	}

	/** Ends the job with a summary. */
	private static void finish() {
		stage = Stage.DONE;
		finalMessage = "Farming done: harvested " + harvested + ", replanted " + planted + (skipped > 0 ? " (" + skipped + " out of reach)" : "") + ".";
	}

	// ------------------------------------------------------------------ scanning

	/** Collects ripe tasks in all farms and records which crop grows on each plot. */
	private static void scanHarvest(Level level) {
		tasks.clear();
		deferred.clear();
		retries.clear();
		Map<BlockPos, Item> seen = new HashMap<>();
		for (BaseData.Farm f : farms) {
			if ((long) f.sizeX() * f.sizeZ() * (f.maxY() - f.minY() + 1) > MAX_FARM_BLOCKS)
				continue;
			for (BlockPos p : BlockPos.betweenClosed(f.minX(), f.minY(), f.minZ(), f.maxX(), f.maxY(), f.maxZ())) {
				if (!level.isLoaded(p))
					continue;
				BlockState s = level.getBlockState(p);
				if (Crops.isSoil(s)) {
					Item crop = Crops.cropOn(level, p);
					if (crop != null)
						seen.put(p.immutable(), crop);
				}
				if (s.getBlock() instanceof net.minecraft.world.level.block.CocoaBlock)
					cocoaSpots.put(p.immutable(), s.getValue(net.minecraft.world.level.block.CocoaBlock.FACING));
				Crops.Task t = Crops.taskAt(level, p);
				if (t != null)
					tasks.add(new Crops.Task(t.kind(), p.immutable(), t.seed()));
			}
		}
		BaseData.rememberPlots(seen);
	}

	/** Empty soil (or trampled dirt, if we have a hoe) where we know what grew before. */
	private static void scanPlant(Level level) {
		tasks.clear();
		deferred.clear();
		retries.clear();
		LocalPlayer player = Minecraft.getInstance().player;
		boolean hoe = player != null && hasHoe(player);
		for (BaseData.Farm f : farms) {
			if ((long) f.sizeX() * f.sizeZ() * (f.maxY() - f.minY() + 1) > MAX_FARM_BLOCKS)
				continue;
			for (BlockPos soil : BlockPos.betweenClosed(f.minX(), f.minY(), f.minZ(), f.maxX(), f.maxY(), f.maxZ())) {
				if (!level.isLoaded(soil))
					continue;
				Item seed = BaseData.plotCrop(soil);
				if (seed == null || !level.getBlockState(soil.above()).isAir())
					continue;
				BlockState s = level.getBlockState(soil);
				boolean trampled = hoe && seed != net.minecraft.world.item.Items.NETHER_WART && (s.is(Blocks.DIRT) || s.is(Blocks.GRASS_BLOCK));
				if (Crops.soilFits(s, seed) || trampled)
					tasks.add(new Crops.Task(Crops.Kind.PLANT, soil.above().immutable(), seed));
			}
		}
		// Picked cocoa pods: a bean back on the same side of the same jungle log
		for (Map.Entry<BlockPos, Direction> e : cocoaSpots.entrySet()) {
			BlockPos pod = e.getKey();
			if (level.isLoaded(pod) && level.getBlockState(pod).isAir() && level.getBlockState(Crops.cocoaLog(pod, e.getValue())).is(Blocks.JUNGLE_LOG))
				tasks.add(new Crops.Task(Crops.Kind.COCOA_PLANT, pod, net.minecraft.world.item.Items.COCOA_BEANS));
		}
	}

	/** Seeds needed for the planting tasks beyond what's carried, limited to seeds the base chests have. */
	private static Map<Item, Integer> seedShortage(LocalPlayer player) {
		Map<Item, Integer> need = new LinkedHashMap<>();
		for (Crops.Task t : tasks)
			if (t.seed() != null)
				need.merge(t.seed(), 1, Integer::sum);
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		Map<Item, Integer> base = BaseData.totals();
		for (Map.Entry<Item, Integer> e : need.entrySet()) {
			int s = e.getValue() - MenuClicker.count(player, e.getKey());
			if (s > 0 && base.getOrDefault(e.getKey(), 0) > 0)
				shopping.put(e.getKey(), s);
		}
		return shopping;
	}

	/** True if the player carries any hoe. */
	private static boolean hasHoe(LocalPlayer player) {
		var inv = player.getInventory();
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(ItemTags.HOES))
				return true;
		return false;
	}

	// ------------------------------------------------------------------ working through the tasks

	/** One tick of harvesting or planting. Returns true when every task is done. */
	private static boolean workTick(Minecraft mc, LocalPlayer player, Level level) {
		switch (phase) {
			case PICK -> {
				mc.options.keyAttack.setDown(false);
				if (tasks.isEmpty()) {
					if (deferred.isEmpty())
						return true;
					tasks.addAll(deferred); // The blocked ones again, now the rest is done
					deferred.clear();
				}
				Vec3 eye = player.getEyePosition();
				tasks.sort(Comparator.comparingDouble(t -> Vec3.atCenterOf(t.pos()).distanceToSqr(eye)));
				current = tasks.remove(0);
				if (!stillNeeded(level, player, current)) {
					current = null;
					return false;
				}
				needClose = retries.containsKey(current.pos());
				if (inReach(player, current) && (!needClose || closeTo(player, current))) {
					startAim(player, level);
				} else {
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(current.pos(), needClose ? 1 : 2));
					phase = Phase.WALK;
					timer = 0;
				}
			}
			case WALK -> {
				timer++;
				if (current != null && inReach(player, current) && (!needClose || closeTo(player, current)) && player.onGround()) {
					baritone().getPathingBehavior().cancelEverything();
					startAim(player, level);
					return false;
				}
				if (baritone().getCustomGoalProcess().isActive() && timer < 600)
					return false;
				if (current != null && inReach(player, current)) {
					startAim(player, level);
				} else {
					skipped++;
					phase = Phase.PICK;
				}
			}
			case AIM -> {
				boolean done = look.step(player);
				// Don't wait forever for "still" (water channels, being pushed); 40 ticks max.
				if (done && (player.getDeltaMovement().horizontalDistanceSqr() < 0.0004 || ++timer > 40)) {
					phase = Phase.ACT;
					timer = 0;
				}
			}
			case ACT -> act(mc, player, level);
			case VERIFY -> {
				if (++timer < 5)
					return false;
				if (current != null && (current.kind() == Crops.Kind.PLANT || current.kind() == Crops.Kind.COCOA_PLANT)) {
					if (!level.getBlockState(current.pos()).isAir())
						planted++;
				}
				phase = Phase.PICK;
			}
		}
		return false;
	}

	/** Re-checks a task right before doing it (the world may have changed, or the seed ran out). */
	private static boolean stillNeeded(Level level, LocalPlayer player, Crops.Task t) {
		if (t.kind() == Crops.Kind.COCOA_PLANT) {
			Direction f = cocoaSpots.get(t.pos());
			return f != null && level.getBlockState(t.pos()).isAir() && level.getBlockState(Crops.cocoaLog(t.pos(), f)).is(Blocks.JUNGLE_LOG)
					&& MenuClicker.count(player, net.minecraft.world.item.Items.COCOA_BEANS) > 0;
		}
		if (t.kind() == Crops.Kind.PLANT) {
			if (!level.getBlockState(t.pos()).isAir())
				return false;
			if (t.seed() == null || MenuClicker.count(player, t.seed()) == 0) {
				// (test feedback: "random farmland with grass between"): out of seeds, a plot that is
				// still grass/dirt is tilled anyway, so the whole farm becomes one neat field (wet
				// farmland stays farmland) instead of a few scattered tilled spots.
				BlockState soil = level.getBlockState(t.pos().below());
				return hasHoe(player) && t.seed() != net.minecraft.world.item.Items.NETHER_WART && (soil.is(Blocks.DIRT) || soil.is(Blocks.GRASS_BLOCK));
			}
			return true;
		}
		Crops.Task now = Crops.taskAt(level, t.pos());
		return now != null && now.kind() == t.kind();
	}

	/** Not in plain view from here: try it again later from right beside it (twice at most), else count it as skipped. */
	private static void retryLater() {
		if (current != null) {
			int n = retries.getOrDefault(current.pos(), 0);
			if (n < 2) {
				retries.put(current.pos(), n + 1);
				deferred.add(current);
			} else
				skipped++;
		}
		current = null;
		phase = Phase.PICK;
	}

	/** Standing right beside the task (within 1.5 blocks sideways), so the click looks steeply down at it. */
	private static boolean closeTo(LocalPlayer player, Crops.Task t) {
		double dx = player.getX() - (t.pos().getX() + 0.5), dz = player.getZ() - (t.pos().getZ() + 0.5);
		return dx * dx + dz * dz <= 1.5 * 1.5;
	}

	/** True if the task's click point is within reach of the eye. */
	private static boolean inReach(LocalPlayer player, Crops.Task t) {
		Vec3 target = t.kind() == Crops.Kind.PLANT ? soilTop(t.pos()) : t.kind() == Crops.Kind.COCOA_PLANT ? cocoaFace(t.pos()) : Vec3.atCenterOf(t.pos());
		return player.getEyePosition().distanceTo(target) <= REACH;
	}

	/** The middle of the jungle log's side where a cocoa pod goes (where the bean is clicked). */
	private static Vec3 cocoaFace(BlockPos pod) {
		Direction f = cocoaSpots.getOrDefault(pod, Direction.NORTH);
		return Vec3.atCenterOf(pod).add(f.getStepX() * 0.5, 0, f.getStepZ() * 0.5);
	}

	/** Centre of the soil's top face under a crop position (where seeds are clicked). */
	private static Vec3 soilTop(BlockPos cropPos) {
		return new Vec3(cropPos.getX() + 0.5, cropPos.getY(), cropPos.getZ() + 0.5);
	}

	/** Finds a visible click point for the task (or skips it) and starts the smooth turn. */
	private static void startAim(LocalPlayer player, Level level) {
		if (current == null) {
			phase = Phase.PICK;
			return;
		}
		if (current.kind() == Crops.Kind.PLANT) {
			BlockPos soil = current.pos().below();
			Vec3 top = soilTop(current.pos());
			// (test feedback): the ray used to END exactly on the soil's top surface, which the game's
			// ray test treats as a miss (the end point lies in the block above), and on farmland (15/16
			// high) it stopped short of the surface. So every planting/tilling spot was skipped as "out
			// of reach" and a new farm never got tilled. Now the ray goes a little INTO the soil and the
			// click uses the real point where it meets the top face.
			BlockHitResult seen = level.clip(new ClipContext(player.getEyePosition(), top.add(0, -0.2, 0), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (seen.getType() != HitResult.Type.BLOCK || !seen.getBlockPos().equals(soil) || seen.getDirection() != Direction.UP) {
				retryLater();
				return;
			}
			aimHit = seen;
		} else if (current.kind() == Crops.Kind.COCOA_PLANT) { // The log's side, in plain view
			Direction f = cocoaSpots.getOrDefault(current.pos(), Direction.NORTH);
			BlockPos log = Crops.cocoaLog(current.pos(), f);
			Vec3 face = cocoaFace(current.pos());
			BlockHitResult seen = level.clip(new ClipContext(player.getEyePosition(), face.add(f.getStepX() * 0.2, 0, f.getStepZ() * 0.2), ClipContext.Block.OUTLINE,
					ClipContext.Fluid.NONE, player));
			if (seen.getType() != HitResult.Type.BLOCK || !seen.getBlockPos().equals(log) || seen.getDirection() != f.getOpposite()) {
				retryLater();
				return;
			}
			aimHit = seen;
		} else {
			aimHit = BlockPlacer.visibleHit(level, player, current.pos());
			if (aimHit == null) {
				retryLater();
				return;
			}
		}
		look.aim(player, aimHit.getLocation());
		phase = Phase.AIM;
		timer = 0; // AIM uses the timer for its fallback
	}

	/** ACT phase: breaks / picks / tills / plants, holding the aim on target. */
	private static void act(Minecraft mc, LocalPlayer player, Level level) {
		look.hold(player);
		Crops.Task t = current;
		BlockHitResult hit = aimHit;
		if (t == null || hit == null) {
			phase = Phase.PICK;
			return;
		}
		switch (t.kind()) {
			case CROP, FRUIT, COLUMN, COCOA -> {
				if (level.getBlockState(t.pos()).isAir() || ++timer > 120) {
					mc.options.keyAttack.setDown(false);
					if (level.getBlockState(t.pos()).isAir())
						harvested++;
					// Freshly harvested crops: replant on the spot if we have the seed (otherwise the plant pass does it).
					if (t.kind() == Crops.Kind.CROP && t.seed() != null && MenuClicker.count(player, t.seed()) > 0)
						tasks.add(0, new Crops.Task(Crops.Kind.PLANT, t.pos(), t.seed()));
					phase = Phase.VERIFY;
					timer = 0;
					return;
				}
				if (timer == 1)
					selectToolFor(player, level.getBlockState(t.pos())); // A sword for bamboo, an axe for melons, a hand for cane...
				mc.gameMode.continueDestroyBlock(t.pos(), hit.getDirection());
				player.swing(InteractionHand.MAIN_HAND);
			}
			case COCOA_PLANT -> {
				if (!MenuClicker.selectItem(player, net.minecraft.world.item.Items.COCOA_BEANS)) {
					phase = Phase.PICK;
					return;
				}
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND);
				phase = Phase.VERIFY;
				timer = 0;
			}
			case BERRY -> {
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND);
				harvested++;
				phase = Phase.VERIFY;
				timer = 0;
			}
			case PLANT -> {
				BlockPos soil = t.pos().below();
				BlockState s = level.getBlockState(soil);
				if ((s.is(Blocks.DIRT) || s.is(Blocks.GRASS_BLOCK)) && timer == 0) {
					// Trampled: till it again first.
					if (MenuClicker.selectMatching(player, st -> st.is(ItemTags.HOES))) {
						mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
						player.swing(InteractionHand.MAIN_HAND);
					}
					timer = 1;
					return;
				}
				if (timer > 0 && timer < 5) {
					timer++;
					return; // let the tilling land
				}
				if (t.seed() == null || !MenuClicker.selectItem(player, t.seed())) {
					phase = Phase.PICK;
					return;
				}
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND);
				phase = Phase.VERIFY;
				timer = 0;
			}
		}
	}

	// ------------------------------------------------------------------ picking up drops

	/** One tick of picking up drops; returns true when done (no drops left, inventory full, or 60 s passed). */
	private static boolean collectTick(LocalPlayer player, Level level) {
		collectTicks++;
		if (collectTicks > 1200 || MenuClicker.freeSlots(player) == 0)
			return true;
		if (chasing != null && (!chasing.isAlive() || chasing.distanceTo(player) < 1.2)) {
			chasing = null;
		}
		if (chasing != null && baritone().getCustomGoalProcess().isActive() && collectTicks % 100 != 0)
			return false;
		List<ItemEntity> items = new ArrayList<>();
		for (BaseData.Farm f : farms)
			items.addAll(level.getEntitiesOfClass(ItemEntity.class, f.box().inflate(2), ItemEntity::isAlive));
		if (items.isEmpty())
			return true;
		items.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
		chasing = items.get(0);
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(chasing.blockPosition()));
		return false;
	}

	// ------------------------------------------------------------------ putting it away

	/** Stores the harvest, keeping enough seed to replant every known plot. */
	private static void goDeposit(LocalPlayer player) {
		Map<Item, Integer> gained = MenuClicker.gainedSince(player, invAtStart);
		// Keep enough seed to replant every known plot next time.
		Map<Item, Integer> keep = new HashMap<>();
		for (BaseData.Farm f : farms)
			for (BlockPos p : BlockPos.betweenClosed(f.minX(), f.minY(), f.minZ(), f.maxX(), f.maxY(), f.maxZ())) {
				Item seed = BaseData.plotCrop(p);
				if (seed != null)
					keep.merge(seed, 1, Integer::sum);
			}
		for (Map.Entry<Item, Integer> e : keep.entrySet())
			gained.computeIfPresent(e.getKey(), (k, v) -> Math.max(0, v - Math.min(64, e.getValue())));
		gained.values().removeIf(v -> v <= 0);
		stage = Stage.DEPOSIT;
		deposit = gained.isEmpty() || BaseData.chestCount() == 0 ? null : new DepositTrip(gained);
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
