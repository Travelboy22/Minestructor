package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Makes a crop farm in the base (project mode), so food comes from farming rather than hunting.
 *
 * <h2>Why</h2>
 * Hunting is slow, depends on animals being around, and runs out (it always leaves two of a kind).
 * A farm keeps producing forever, right inside the lit base: wheat for bread (and more seeds),
 * or carrots/potatoes when the bot has some. Testing showed hunting alone wasn't a dependable food
 * source, so project mode now sets up a farm early and hunts only in emergencies.
 *
 * <h2>How</h2>
 * <ol>
 *   <li><b>Spot</b>: {@link BaseLayout#farmPlot}. Farmland must be wet (water within 4 blocks) or
 *       crops barely grow and bare farmland dries back to dirt, so every cell is within 4 blocks of
 *       water: around a pond already in the base, or around a hole in the middle of a flat patch that
 *       the bot fills with a water bucket.</li>
 *   <li><b>FETCH</b>: a hoe, the seeds and (when water must be poured) a bucket from the base
 *       chests when not carried ({@link RestockTrip}).</li>
 *   <li><b>FILL</b> (only for a new hole, with an empty bucket): walk to the nearest still water on
 *       the surface within {@link BotConfig#projRadius} of the base, aim at it and fill the bucket.</li>
 *   <li><b>DIG</b> the centre block out (Baritone {@code clearArea} on that one block) and
 *       <b>POUR</b>: stand next to it, aim at the bottom of the hole, empty the bucket. One poured
 *       source block is all a farm needs.</li>
 *   <li><b>CLEAR</b>: grass and flowers standing on the cells are removed row by row with
 *       Baritone's {@code clearArea} (a hoe can only till soil with air above it). Only those exact
 *       positions are cleared, never anything around them.</li>
 *   <li><b>REGISTER</b>: the patch becomes a farm in {@link BaseData} and every cell is remembered as
 *       a plot of the chosen crop ({@link BaseData#rememberPlots}).</li>
 *   <li><b>PLANT</b>: {@link FarmJob} does the rest exactly as for the player's own farms: it tills
 *       every remembered plot with the hoe (legit aim at the top face), plants, and puts away what
 *       it doesn't need. From then on the controller harvests it every few minutes.</li>
 * </ol>
 * Waits while {@link Guardian} fights; after a fight the current row is cleared again.
 */
final class FarmSetupJob {
	private enum Stage {
		FETCH, FILL, DIG, POUR, CLEAR, PLANT, DONE
	}

	private static Stage stage = Stage.DONE;
	private static List<BlockPos> cells = List.of();
	/** Name prefix of the farms project mode makes (see {@link #dropEmptyFarms}). */
	static final String PROJECT_FARM = "Project farm";
	/** The farm registered by the current run, or null. */
	private static @Nullable String farmName;
	/** Where water has to be poured (the hole), or null when the plot already has water. */
	private static @Nullable BlockPos waterAt;
	/** The water source the bucket is being filled at, and the turn used for filling/pouring. */
	private static @Nullable BlockPos fillAt;
	private static final SmoothLook look = new SmoothLook();
	/** FILL/POUR sub-steps: 0 walk, 1 turn, 2 used (waiting for the result). */
	private static int sub;
	private static Item seed = Items.WHEAT_SEEDS;
	private static final Deque<BlockPos[]> rows = new ArrayDeque<>();
	private static BlockPos @Nullable [] row;
	private static int timer;
	private static int epochSeen;
	private static boolean success;
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();

	private FarmSetupJob() {
	}

	/** True while setting up. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** True if the last run made a farm (registered, and something planted or tilled). */
	static boolean succeeded() {
		return success;
	}

	/** How the last run ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** Problems met (fetch, clearing, planting). */
	static List<String> problems() {
		return problems;
	}

	/** Starts making a farm planted with {@code crop} (wheat seeds, carrot, potato or beetroot seeds). */
	static void start(Item crop) {
		LocalPlayer player = Minecraft.getInstance().player;
		problems.clear();
		finalMessage = "";
		success = false;
		seed = crop;
		if (player == null) {
			finish("Not in a world.");
			return;
		}
		BaseLayout.FarmPlot plot = BaseLayout.farmPlot();
		if (plot == null) {
			finish("There's no flat patch of grass or dirt in the base for a farm (it needs about 3x3 at least, away from the build and the chests).");
			return;
		}
		cells = plot.cells();
		farmName = null;
		waterAt = plot.waterAt();
		epochSeen = Guardian.epoch();
		// Fetch what isn't carried: a hoe, and seeds for every cell (as many as the chests have).
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		if (!carriesHoe(player)) {
			Item hoe = null;
			for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
				if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.HOES))
					hoe = e.getKey();
			if (hoe == null) {
				finish("I need a hoe to make the farm.");
				return;
			}
			shopping.put(hoe, 1);
		}
		if (waterAt != null && !carriesWater(player) && MenuClicker.count(player, Items.BUCKET) == 0) {
			Item bucket = BaseData.totals().getOrDefault(Items.WATER_BUCKET, 0) > 0 ? Items.WATER_BUCKET
					: BaseData.totals().getOrDefault(Items.BUCKET, 0) > 0 ? Items.BUCKET : null;
			if (bucket == null) {
				finish("The base has no water for a farm, and I need a bucket to bring some.");
				return;
			}
			shopping.put(bucket, 1);
		}
		int needSeeds = cells.size() - MenuClicker.count(player, seed);
		int stored = BaseData.totals().getOrDefault(seed, 0);
		if (needSeeds > 0 && stored > 0)
			shopping.put(seed, Math.min(needSeeds, stored));
		stage = Stage.FETCH;
		if (!shopping.isEmpty()) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive())
				return;
		}
		afterFetch(player);
	}

	/** Stops at once (fetch, Baritone, or the planting job). */
	static void cancel() {
		if (stage == Stage.FETCH)
			RestockTrip.cancel();
		if (stage == Stage.CLEAR || stage == Stage.FILL || stage == Stage.DIG || stage == Stage.POUR)
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		if (stage == Stage.PLANT)
			FarmJob.cancel();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
			case FETCH -> "Getting a hoe and seeds: " + RestockTrip.activity();
			case FILL -> "Filling a bucket with water" + (fillAt != null ? " at " + BlockPlacer.fmt(fillAt) : "");
			case DIG -> "Digging a water hole for the farm";
			case POUR -> "Pouring water for the farm";
			case CLEAR -> "Clearing plants off the new farm plot (" + rows.size() + " rows left)";
			case PLANT -> "Making the farm: " + FarmJob.activity();
			case DONE -> finalMessage;
		};
	}

	/** After fetching: check the hoe and seeds, then clear the plants standing on the cells. */
	private static void afterFetch(LocalPlayer player) {
		problems.addAll(RestockTrip.problems());
		if (!carriesHoe(player)) {
			finish("Couldn't get a hoe out of the base chests.");
			return;
		}
		if (MenuClicker.count(player, seed) == 0) {
			finish("No " + MaterialReport.itemName(seed) + " to plant.");
			return;
		}
		if (waterAt != null) {
			if (carriesWater(player)) {
				startDig();
				return;
			}
			if (MenuClicker.count(player, Items.BUCKET) == 0) {
				finish("Couldn't get a bucket out of the base chests.");
				return;
			}
			fillAt = nearestWater(player);
			if (fillAt == null) {
				finish("No water found within " + BotConfig.projRadius + " blocks to fill the bucket.");
				return;
			}
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(fillAt, 2));
			sub = 0;
			timer = 0;
			stage = Stage.FILL;
			return;
		}
		startClear();
	}

	/** Water is carried: dig out the hole's block (if it's still there), then pour. */
	private static void startDig() {
		Level level = Minecraft.getInstance().level;
		if (waterAt == null || level == null) {
			startClear();
			return;
		}
		if (level.getBlockState(waterAt).isAir()) {
			startPour();
			return;
		}
		baritone().getPathingBehavior().cancelEverything();
		ToolManager.prepareForArea(waterAt, waterAt);
		baritone().getBuilderProcess().clearArea(waterAt, waterAt);
		timer = 0;
		stage = Stage.DIG;
	}

	/** Walk next to the hole to pour the water in. */
	private static void startPour() {
		if (waterAt == null) {
			startClear();
			return;
		}
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(waterAt, 2));
		sub = 0;
		timer = 0;
		stage = Stage.POUR;
	}

	/** Clear the plants on the cells, then register and plant. */
	private static void startClear() {
		planRows();
		stage = Stage.CLEAR;
		nextRow();
	}

	/** Groups the cells that have a plant on top into straight runs along X (one clearArea each). */
	private static void planRows() {
		rows.clear();
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return;
		Map<String, List<BlockPos>> byRow = new LinkedHashMap<>();
		for (BlockPos c : cells)
			if (!level.getBlockState(c.above()).isAir())
				byRow.computeIfAbsent(c.getZ() + "," + c.getY(), k -> new ArrayList<>()).add(c.above());
		for (List<BlockPos> r : byRow.values()) {
			r.sort((a, b) -> Integer.compare(a.getX(), b.getX()));
			BlockPos start = r.get(0), prev = r.get(0);
			for (int i = 1; i <= r.size(); i++) {
				BlockPos p = i < r.size() ? r.get(i) : null;
				if (p == null || p.getX() != prev.getX() + 1) {
					rows.add(new BlockPos[] { start, prev });
					if (p != null)
						start = p;
				}
				if (p != null)
					prev = p;
			}
		}
	}

	/** Starts clearing the next run, or registers the farm when none are left. */
	private static void nextRow() {
		row = rows.poll();
		if (row == null) {
			register();
			return;
		}
		baritone().getPathingBehavior().cancelEverything();
		baritone().getBuilderProcess().clearArea(row[0], row[1]);
		timer = 0;
	}

	/** Makes the patch a farm, remembers every cell as a plot of the crop, and hands over to FarmJob. */
	private static void register() {
		int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE, y = cells.get(0).getY();
		for (BlockPos c : cells) {
			minX = Math.min(minX, c.getX());
			maxX = Math.max(maxX, c.getX());
			minZ = Math.min(minZ, c.getZ());
			maxZ = Math.max(maxZ, c.getZ());
		}
		// addFarm takes the corners as feet positions (the box starts one below, at soil level).
		BaseData.Farm farm = BaseData.addFarm(new BlockPos(minX, y + 1, minZ), new BlockPos(maxX, y + 1, maxZ), PROJECT_FARM);
		farmName = farm.name();
		Map<BlockPos, Item> plots = new LinkedHashMap<>();
		for (BlockPos c : cells)
			plots.put(c, seed);
		BaseData.rememberPlots(plots);
		FarmJob.start(List.of(farm), false, 0);
		if (!FarmJob.isActive()) {
			BaseData.removeFarm(farm.name()); // nothing tilled: don't leave an empty "farm" behind
			finish("Couldn't start planting the farm (" + FarmJob.finalMessage() + ").");
			return;
		}
		stage = Stage.PLANT;
	}

	/** Called every client tick by {@link ProjectController}. Waits while {@link Guardian} fights. */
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
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			if (stage == Stage.CLEAR && row != null) {
				rows.addFirst(row); // clear that run again from where we are now
				nextRow();
				return;
			}
			if (stage == Stage.FILL && fillAt != null) {
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(fillAt, 2));
				sub = 0;
				timer = 0;
				return;
			}
			if (stage == Stage.DIG) {
				startDig();
				return;
			}
			if (stage == Stage.POUR) {
				startPour();
				return;
			}
		}
		switch (stage) {
			case FETCH -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive())
					afterFetch(player);
			}
			case FILL -> {
				if (fillAt == null) {
					finish("Lost the water.");
					return;
				}
				// Aim at the water surface (just under the top of the block) and use the empty bucket.
				Vec3 point = new Vec3(fillAt.getX() + 0.5, fillAt.getY() + 0.85, fillAt.getZ() + 0.5);
				if (useTick(mc, player, point, Items.BUCKET, 3600)) {
					if (carriesWater(player)) {
						startDig();
					} else if (sub == 3) {
						finish("Couldn't fill the bucket at " + BlockPlacer.fmt(fillAt) + ".");
					}
				}
			}
			case DIG -> {
				timer++;
				if (baritone().getBuilderProcess().isActive() && timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (waterAt != null && !level.getBlockState(waterAt).isAir()) {
					finish("Couldn't dig the water hole at " + BlockPlacer.fmt(waterAt) + ".");
					return;
				}
				startPour();
			}
			case POUR -> {
				if (waterAt == null) {
					startClear();
					return;
				}
				// Aim at the top of the block under the hole: the bucket puts the water into the hole.
				Vec3 point = new Vec3(waterAt.getX() + 0.5, waterAt.getY() + 0.02, waterAt.getZ() + 0.5);
				if (useTick(mc, player, point, Items.WATER_BUCKET, 1200)) {
					if (level.getFluidState(waterAt).isSource()) {
						startClear();
					} else if (sub == 3) {
						finish("Couldn't pour the water at " + BlockPlacer.fmt(waterAt) + ".");
					}
				}
			}
			case CLEAR -> {
				timer++;
				if (baritone().getBuilderProcess().isActive() && timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (timer >= 600 && row != null)
					problems.add("Couldn't clear the grass at " + BlockPlacer.fmt(row[0]));
				nextRow();
			}
			case PLANT -> {
				FarmJob.tick();
				if (FarmJob.isActive())
					return;
				problems.addAll(FarmJob.problems());
				int farmland = 0;
				for (BlockPos c : cells)
					if (level.getBlockState(c).is(Blocks.FARMLAND))
						farmland++;
				success = farmland > 0;
				// (test feedback): a farm that didn't get a single block tilled is removed again, so the
				// bot doesn't "look over" an empty farm forever and tries again later instead.
				if (!success && farmName != null)
					BaseData.removeFarm(farmName);
				finish(success ? "Made a " + cells.size() + "-plot farm with " + MaterialReport.itemName(seed).toLowerCase() + " (" + farmland + " tilled)."
						: "Couldn't till the farm (" + FarmJob.finalMessage() + ").");
			}
			default -> {
			}
		}
	}

	/**
	 * One tick of "walk there, turn smoothly onto {@code point}, use {@code item} once" (filling or
	 * emptying the bucket). Returns true once the use has been sent and had a moment to land (sub 2 ->
	 * the caller checks the result; it sets sub 3 = give up when it didn't work), or when walking /
	 * reaching failed (sub 3).
	 */
	private static boolean useTick(Minecraft mc, LocalPlayer player, Vec3 point, Item item, int walkTicks) {
		switch (sub) {
			case 0 -> {
				timer++;
				if (baritone().getCustomGoalProcess().isActive() && timer < walkTicks)
					return false;
				baritone().getPathingBehavior().cancelEverything();
				if (player.getEyePosition().distanceTo(point) > 4.2) {
					sub = 3;
					return true;
				}
				look.aim(player, point);
				sub = 1;
				return false;
			}
			case 1 -> {
				if (!look.step(player))
					return false;
				look.hold(player);
				if (UserActivity.screenOpen() || mc.gameMode == null || !MenuClicker.selectItem(player, item))
					return false;
				mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
				player.swing(InteractionHand.MAIN_HAND);
				sub = 2;
				timer = 0;
				return false;
			}
			case 2 -> {
				if (++timer < 6)
					return false;
				sub = 3; // checked by the caller now; if it worked the caller moves on
				return true;
			}
			default -> {
				return true;
			}
		}
	}

	/** True if a water bucket is carried. */
	private static boolean carriesWater(LocalPlayer player) {
		return MenuClicker.count(player, Items.WATER_BUCKET) > 0;
	}

	/**
	 * The nearest still water source on the surface (air above it) in loaded chunks within
	 * {@link BotConfig#projRadius} of the base, from the client heightmap (water you can see, not
	 * underground), or null.
	 */
	private static @Nullable BlockPos nearestWater(LocalPlayer player) {
		Level level = player.level();
		BlockPos c = BaseLayout.center();
		int r = BotConfig.projRadius;
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (int cx = (c.getX() - r) >> 4; cx <= (c.getX() + r) >> 4; cx++)
			for (int cz = (c.getZ() - r) >> 4; cz <= (c.getZ() + r) >> 4; cz++) {
				if (!level.getChunkSource().hasChunk(cx, cz))
					continue;
				for (int x = cx << 4; x < (cx << 4) + 16; x++)
					for (int z = cz << 4; z < (cz << 4) + 16; z++) {
						int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
						BlockPos p = new BlockPos(x, y, z);
						if (!level.getFluidState(p).is(net.minecraft.world.level.material.Fluids.WATER) || !level.getFluidState(p).isSource() || !level.getBlockState(p.above()).isAir())
							continue;
						if ((waterAt != null && p.equals(waterAt)) || Guardian.inDangerZone(p))
							continue;
						double d = p.distSqr(player.blockPosition());
						if (d < bestD) {
							bestD = d;
							best = p;
						}
					}
			}
		return best;
	}

	/**
	 * Removes project-made farms that have nothing farm-like in them any more (no farmland or crops at
	 * all, e.g. left over from a run that never got to tilling), so a new one gets made. The player's
	 * own farms are never touched (only farms named {@link #PROJECT_FARM}).
	 */
	static void dropEmptyFarms() {
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return;
		for (BaseData.Farm f : BaseData.farms()) {
			if (!f.name().startsWith(PROJECT_FARM) || (long) f.sizeX() * f.sizeZ() > 4096)
				continue;
			boolean any = false, loaded = true;
			for (BlockPos p : BlockPos.betweenClosed(f.minX(), f.minY(), f.minZ(), f.maxX(), f.minY() + 1, f.maxZ())) {
				if (!level.isLoaded(p)) {
					loaded = false;
					break;
				}
				if (Crops.isFarmCell(level, p) || Crops.isSoil(level.getBlockState(p))) {
					any = true;
					break;
				}
			}
			if (loaded && !any)
				BaseData.removeFarm(f.name());
		}
	}

	/** True if the player carries any hoe. */
	private static boolean carriesHoe(LocalPlayer player) {
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (player.getInventory().getItem(i).is(ItemTags.HOES))
				return true;
		return false;
	}

	/** Ends the run with a message. */
	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
	}

	/** The primary Baritone instance (the local player's). */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
