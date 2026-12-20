package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An expedition: travels far from the base to find something that doesn't exist nearby, gathers
 * it, and comes back safely (project mode).
 *
 * <h2>Why</h2>
 * Some materials only exist in certain places: cocoa beans grow on jungle trees only (and brown dye
 * comes from them), cactus in deserts, bamboo in jungles, red sand in badlands and so on. When the
 * normal search ({@link GatherJob}, within {@link BotConfig#projRadius}) finds none, the project
 * used to give up. The user asked for a system that explores the world until it finds the place,
 * accounting for the dangers and the length of the trip: night camps underground, a bed carried
 * along, planning the way back, and remembering the camps' coordinates.
 *
 * <h2>Stages</h2>
 * <ol>
 *   <li><b>PREP</b>: estimate the trip (distance at ~4 blocks/s there and back, plus gathering) and
 *       pack for it from the base chests: food for the estimate (12-48 items), 32 blocks for capping
 *       camps and climbing out, 8 torches, and a bed if a spare one is stored. The plan goes to chat.
 *       With fewer than 6 food items it doesn't go.</li>
 *   <li><b>OUT</b>: a remembered place for this item ({@link Atlas}) is visited first. Otherwise it
 *       explores: a zigzag of 13 waypoints between 35-55% and 100% of
 *       {@link BotConfig#projExploreRadius} at 30-degree steps around the base, so it sweeps a wide
 *       ring instead of one straight line. Baritone walks each leg ({@code GoalXZ}; it paths in
 *       stages as chunks load). Meanwhile the loaded chunks around the bot are checked a few per tick
 *       (each once) for exposed target blocks in the surface band (no x-ray): from the client
 *       heightmap top down 16 blocks.</li>
 *   <li><b>GATHER</b>: found → the place is remembered and {@link GatherJob#startAt} gathers within
 *       48 blocks of it. Not enough there → it keeps exploring.</li>
 *   <li><b>HOME</b>: back to the base ({@code GoalNear}). It turns home early when the time budget
 *       ({@link BotConfig#projExploreMinutes}, not counting camp time) runs out, or when the food
 *       carried gets close to what the walk back needs.</li>
 *   <li><b>CAMP</b> (any time on the way, at dusk or when badly hurt): see below, then the trip
 *       continues where it left off.</li>
 * </ol>
 *
 * <h2>Night camps</h2>
 * A remembered camp within 40 blocks is reused when still intact. Otherwise a spot within 6 blocks
 * is chosen where a 3-deep shaft can be dug ({@link #shaftFits}): every dug block diggable (no
 * obsidian, no falling sand or gravel), the shaft walled in by full solid blocks, no water or lava
 * next to any of it, and a solid floor. With a bed carried it also needs a 2-long side room at the
 * bottom for the bed. The bot digs down, caps the shaft one block below the surface by placing a
 * block against the shaft walls (legit: aiming at the real face), and remembers the camp
 * ({@link Atlas#addCamp}). With a bed it places it in the side room and sleeps ({@link SleepJob},
 * retried while monsters are close), else it waits for the morning, eating as needed. Hurt badly
 * (≤ 4 hearts) it stays until healed. In the morning it picks the bed back up, opens the cap and
 * climbs out (Baritone pillars up with the packed blocks). Sleeping sets the respawn point there,
 * and that point is lost once the bed is picked up; the base bed sets it again on the next night
 * at home.
 *
 * <h2>The world survey (memory)</h2>
 * (feature request: "make a record of everything it finds, blocks, food, villages, biomes, so it
 * remembers and goes back to them"). Everything the bot sees on a trip is written into the
 * {@link Atlas}:
 * <ul>
 *   <li>One spot per kind of resource block per chunk ({@link ItemSources#surveyWorthy}: logs,
 *       sand, clay, cactus, cocoa, pumpkins, melons, flowers, exposed ores...).</li>
 *   <li>The biome at every chunk's middle.</li>
 *   <li>Herds of food animals and villages (villagers, bells) within 48 blocks.</li>
 * </ul>
 * The next expedition starts from that memory:
 * <ol>
 *   <li>The nearest remembered spot of any of the wanted blocks (or animals).</li>
 *   <li>Else the nearest remembered biome where they grow ({@link #biomeHints}: cocoa → jungles,
 *       cactus → deserts...).</li>
 *   <li>Only then the blind zigzag.</li>
 * </ol>
 * A finished trip says what it mapped. Hunting trips work the same way: when no animals are near
 * the base, it goes to a remembered herd, or looks for one with 3+ adults, and hunts there
 * ({@link HuntJob#startAt}).
 *
 * <h2>Boats</h2>
 * (feature request: "use a boat for LARGE bodies of water, that's much faster"). A boat is
 * packed, or crafted by the project before leaving. When the straight line to the current goal
 * crosses 32+ blocks of water starting right ahead (a big lake or the sea, not a river), the bot
 * places the boat and gets in, with legit aim at the water and at the boat ({@link #boatTick}). It
 * steers with the player's own keys: the boat turns with left/right and rows with forward. It gets
 * out when land is right ahead, it's stuck, or the goal is near, then breaks the boat and picks it
 * up again. Nothing else, not even camping, happens until it's ashore.
 *
 * <h2>Safety</h2>
 * {@link Guardian} still defends (the job waits while it fights, then re-paths). The project's
 * water guard and death handling apply as usual. Every step has a timeout, so a camp that can't be
 * made just means waiting where it stands (defended) until morning.
 *
 * <h2>Porting notes</h2>
 * Baritone {@code GoalXZ/GoalNear/GoalBlock} and {@code getBuilderProcess().clearArea};
 * {@code Level#getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)}; {@code getOverworldClockTime()} (26.1 name of the day time);
 * {@code BedBlock.FACING}.
 */
final class ExpeditionJob {
	private enum Stage {
		PREP, OUT, GATHER, CAMP, HOME, DONE
	}

	/** Steps of a night camp (see the class comment). */
	private enum Camp {
		GO_TOP, GO_IN, DIG, DIG_ROOM, ENTER, CAP, BED, SLEEP, WAIT, UNBED, PICKUP, OPEN, CLIMB, STAND
	}

	/** Travel speed assumed for estimates (blocks per second, with detours). */
	private static final double SPEED = 4.0;
	/** Food items assumed eaten per minute of walking. */
	private static final double FOOD_PER_MIN = 0.5;

	private static Stage stage = Stage.DONE;
	private static Stage resumeStage = Stage.OUT;
	private static ItemSources.@Nullable Source source;
	private static String key = "";
	private static String label = "";
	private static int goal;
	private static int startCount;
	private static BlockPos home = BlockPos.ZERO;
	private static final Deque<BlockPos> waypoints = new ArrayDeque<>();
	private static @Nullable BlockPos waypoint;
	private static int legStuck;
	private static long ticks, travelTicks, campTicks;
	private static int timer;
	private static int epochSeen;
	private static boolean success;
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();
	private static @Nullable BlockPos found;
	/** Atlas key of what was found ("block:<id>" or "animal:<id>"). */
	private static String foundKey = "";
	// scanning
	private static final Set<Long> scanned = new HashSet<>();
	private static final Deque<long[]> scanQueue = new ArrayDeque<>();
	private static long lastScanChunk = Long.MIN_VALUE;
	// camp
	private static Camp camp = Camp.STAND;
	private static @Nullable BlockPos campTop;
	private static @Nullable Direction roomDir;
	private static int sleepTries;
	private static boolean lookStarted;
	private static final SmoothLook look = new SmoothLook();
	private static @Nullable DropCollector collector;
	/** Hunting expedition (animals instead of blocks). */
	private static boolean hunt;
	// world survey
	private static int newPlaces, newVillages;
	private static final Set<String> newBiomes = new java.util.LinkedHashSet<>();
	// boats
	private enum Boat {
		NONE, AIM_WATER, PLACED, MOUNT, RIDE, DISMOUNT, BREAK, PICKUP
	}

	private static Boat boatStage = Boat.NONE;
	private static @Nullable net.minecraft.world.entity.vehicle.Boat boat;
	private static @Nullable BlockPos boatAt;
	private static int boatTimer, boatCooldown, boatStuck;
	private static Vec3 boatLast = Vec3.ZERO;

	private ExpeditionJob() {
	}

	/** True while an expedition runs. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** True if the last expedition came back with everything it went for. */
	static boolean succeeded() {
		return success;
	}

	static String finalMessage() {
		return finalMessage;
	}

	static List<String> problems() {
		return problems;
	}

	/** True while asleep in the camp bed (the in-bed screen is ours then). */
	static boolean sleeping() {
		return stage == Stage.CAMP && camp == Camp.SLEEP && SleepJob.sleeping();
	}

	// ------------------------------------------------------------------ start / stop

	/**
	 * Starts an expedition for {@code count} of the source's items (see the class comment). Stays DONE
	 * with {@link #finalMessage()} when it can't go (nothing to look for, not enough food...).
	 */
	static void start(ItemSources.Source src, int count) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		problems.clear();
		success = false;
		finalMessage = "";
		stage = Stage.DONE;
		hunt = src.kind() == ItemSources.Kind.HUNT;
		if (player == null || level == null || src.items().isEmpty() || (hunt ? src.animals().isEmpty() : src.blocks().isEmpty())) {
			finalMessage = "Nothing to look for.";
			return;
		}
		source = src;
		Item item = src.items().iterator().next();
		key = "item:" + BuiltInRegistries.ITEM.getKey(item);
		boatStage = Boat.NONE;
		boatCooldown = 0;
		newPlaces = 0;
		newBiomes.clear();
		newVillages = 0;
		label = MaterialReport.itemName(item).toLowerCase();
		goal = Math.max(1, count);
		startCount = countGoal(player);
		home = BaseData.hasBounds() ? BaseLayout.groundAt(BaseLayout.center()) : player.blockPosition();
		ticks = travelTicks = campTicks = 0;
		epochSeen = Guardian.epoch();
		scanned.clear();
		scanQueue.clear();
		lastScanChunk = Long.MIN_VALUE;
		found = null;
		collector = null;
		// The route: where it has seen this before (from any earlier trip's survey), then biomes where it
		// grows that it has passed through, then the exploring zigzag.
		waypoints.clear();
		BlockPos known = knownPlace(src, home);
		if (known != null)
			waypoints.add(known);
		BlockPos hinted = null;
		for (String biome : biomeHints(src)) {
			BlockPos b = Atlas.nearestPlace("biome:" + biome, home);
			if (b != null && (hinted == null || b.distSqr(home) < hinted.distSqr(home)))
				hinted = b;
		}
		if (hinted != null && (known == null || hinted.distSqr(known) > 64 * 64))
			waypoints.add(hinted);
		if (known == null && hinted != null)
			known = hinted; // for the estimate
		int r = BotConfig.projExploreRadius;
		double a0 = Math.floorMod(home.getX() * 31 + home.getZ() * 17, 360) * Math.PI / 180;
		waypoints.add(at(home, a0, r * 0.35));
		for (int k = 0; k < 12; k++)
			waypoints.add(at(home, a0 + k * Math.PI / 6, k % 2 == 0 ? r : r * 0.55));
		// Estimate and pack.
		double dist = known != null ? Math.sqrt(known.distSqr(home)) : r * 0.8;
		double minutes = Math.min(BotConfig.projExploreMinutes, 2 * dist / SPEED / 60 + 3);
		int food = (int) Math.max(12, Math.min(48, Math.ceil(minutes * FOOD_PER_MIN) + 6));
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		// Dirt to climb out of the camp shafts (the only block Baritone may pillar with), cobblestone to cap them.
		Map<Item, Integer> base = BaseData.totals();
		int dirt = MenuClicker.count(player, Items.DIRT), cobble = MenuClicker.count(player, Items.COBBLESTONE) + MenuClicker.count(player, Items.COBBLED_DEEPSLATE);
		if (dirt < 16 && base.getOrDefault(Items.DIRT, 0) > 0)
			shopping.put(Items.DIRT, Math.min(16 - dirt, base.get(Items.DIRT)));
		if (cobble < 16 && base.getOrDefault(Items.COBBLESTONE, 0) > 0)
			shopping.put(Items.COBBLESTONE, Math.min(16 - cobble, base.get(Items.COBBLESTONE)));
		if (MenuClicker.count(player, Items.TORCH) < 8 && BaseData.totals().getOrDefault(Items.TORCH, 0) > 0)
			shopping.put(Items.TORCH, 8 - MenuClicker.count(player, Items.TORCH));
		// A boat for big lakes and the sea (much faster than swimming).
		if (boatItem(player) == null)
			for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
				if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.BOATS)) {
					shopping.put(e.getKey(), 1);
					break;
				}
		if (bedItem(player) == null) {
			for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
				if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.BEDS)) {
					shopping.put(e.getKey(), 1);
					break;
				}
		}
		int carriedFood = FoodManager.foodCount(player);
		int fetchFood = Math.max(0, food - carriedFood);
		String where = known != null ? "I found it before at " + known.getX() + " " + known.getZ() + " (" + (int) dist + " blocks away)"
				: "there's none within " + BotConfig.projRadius + " blocks, so I'll explore up to " + r + " blocks out";
		say("Expedition for " + goal + " " + label + ": " + where + ". It could take about " + (int) Math.ceil(minutes) + " minutes"
				+ (minutes > 12 ? " (about " + Math.max(1, (int) Math.round(minutes / 20)) + " night" + (minutes >= 30 ? "s" : "") + " out)" : "")
				+ ". Packing food, blocks and torches" + (shopping.keySet().stream().anyMatch(i -> new ItemStack(i).is(ItemTags.BEDS)) || bedItem(player) != null ? " and a bed" : "")
				+ "; I'll dig in for the nights and remember my camps.");
		stage = Stage.PREP;
		if (!shopping.isEmpty() || fetchFood > 0) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, fetchFood);
			if (RestockTrip.isActive())
				return;
		}
		afterPrep(player);
	}

	/** Point {@code r} blocks from {@code c} at angle {@code a} (radians). */
	private static BlockPos at(BlockPos c, double a, double r) {
		return new BlockPos(c.getX() + (int) Math.round(Math.cos(a) * r), c.getY(), c.getZ() + (int) Math.round(Math.sin(a) * r));
	}

	/** After packing: enough food to go? Then set off. */
	private static void afterPrep(LocalPlayer player) {
		problems.addAll(RestockTrip.problems());
		if (FoodManager.foodCount(player) < 6) {
			finish(false, "Not enough food for an expedition (I want at least 6 to carry). I'll get food first.");
			return;
		}
		stage = Stage.OUT;
		nextWaypoint();
	}

	/** Stops everything the expedition is doing. */
	static void cancel() {
		if (stage == Stage.PREP)
			RestockTrip.cancel();
		if (stage == Stage.GATHER) {
			if (hunt)
				HuntJob.cancel();
			else
				GatherJob.cancel();
		}
		releaseBoatKeys();
		boatStage = Boat.NONE;
		Atlas.flush();
		if (stage == Stage.CAMP) {
			BlockPlacer.cancel();
			SleepJob.cancel();
			if (collector != null)
				collector.cancel();
		}
		FoodManager.cancel();
		Minecraft.getInstance().options.keyAttack.setDown(false);
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		LocalPlayer p = Minecraft.getInstance().player;
		int fromHome = p == null ? 0 : (int) Math.sqrt(p.blockPosition().distSqr(home));
		return switch (stage) {
			case PREP -> "Packing for an expedition: " + RestockTrip.activity();
			case OUT -> "Expedition for " + label + ": " + (boatStage != Boat.NONE ? boatText() : "exploring") + ", " + fromHome + " blocks from base (" + gained() + "/" + goal + ")";
			case GATHER -> "Expedition: " + (hunt ? HuntJob.activity() : GatherJob.activity());
			case HOME -> "Expedition: heading home" + (boatStage != Boat.NONE ? " (" + boatText() + ")" : "") + ", " + fromHome + " blocks to go (about " + Math.max(1, (int) Math.ceil(fromHome / SPEED / 60)) + " min)";
			case CAMP -> "Expedition camp: " + switch (camp) {
				case GO_TOP, GO_IN -> "going to the camp spot";
				case DIG, DIG_ROOM, ENTER -> "digging in for the night";
				case CAP -> "sealing the shelter";
				case BED -> "setting up the bed";
				case SLEEP -> SleepJob.sleeping() ? "sleeping" : "waiting to sleep";
				case WAIT -> "waiting for morning" + (FoodManager.isActive() ? " (eating)" : "");
				case UNBED, PICKUP -> "packing up the bed";
				case OPEN, CLIMB -> "climbing out";
				case STAND -> "no ground to dig in here; waiting for morning";
			};
			case DONE -> finalMessage;
		};
	}

	// ------------------------------------------------------------------ tick

	/** Called every client tick by {@link ProjectController}. Waits while {@link Guardian} fights. */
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
		if (Guardian.active() && !(stage == Stage.CAMP && camp == Camp.SLEEP && SleepJob.sleeping())) {
			releaseBoatKeys(); // pressed again once it's our turn
			return;
		}
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			resumeAfterInterruption();
			return;
		}
		ticks++;
		switch (stage) {
			case PREP -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive())
					afterPrep(player);
			}
			case OUT, HOME -> {
				travelTicks++;
				travel(player, level);
			}
			case GATHER -> {
				travelTicks++;
				if (hunt) {
					HuntJob.tick();
					if (HuntJob.isActive())
						return;
					problems.addAll(HuntJob.problems());
				} else {
					GatherJob.tick();
					if (GatherJob.isActive())
						return;
					problems.addAll(GatherJob.problems());
				}
				if (gained() >= goal) {
					goHome("got " + gained() + " " + label);
				} else {
					if (found != null && (hunt ? HuntJob.nothingFound() : GatherJob.nothingFound()))
						Atlas.forget(foundKey, found);
					stage = Stage.OUT; // not enough there: keep looking
					setLegGoal();
				}
			}
			case CAMP -> {
				campTicks++;
				campTick(mc, player, level);
			}
			default -> {
			}
		}
	}

	/** After a fight or an eating break: re-issue whatever the current step was waiting for. */
	private static void resumeAfterInterruption() {
		if (boatStage != Boat.NONE)
			return; // the boat steps carry on by themselves (Baritone can't steer a boat)
		switch (stage) {
			case OUT, HOME -> setLegGoal();
			case GATHER -> {
				// GatherJob copes with the epoch itself
			}
			case CAMP -> {
				lookStarted = false;
				switch (camp) {
					case DIG, DIG_ROOM, GO_TOP, GO_IN, ENTER -> startCampDig();
					case OPEN, CLIMB -> startOpen();
					default -> {
					}
				}
			}
			default -> {
			}
		}
	}

	// ------------------------------------------------------------------ travelling

	/** OUT / HOME: camp when needed, turn back when needed, look for the target, follow the legs. */
	private static void travel(LocalPlayer player, Level level) {
		// Big water: by boat (until ashore nothing else happens, not even camping).
		if (boatTick(player, level))
			return;
		boolean nearHome = player.blockPosition().distSqr(home) < 64 * 64;
		if (!(stage == Stage.HOME && nearHome) && needCamp(level, player)) {
			startCamp(player, level);
			return;
		}
		// The world survey: everything worth knowing along the way goes into the Atlas.
		if (ticks % 40 == 0)
			surveyEntities(level, player);
		if (ticks % 1200 == 0)
			Atlas.flush();
		if (stage == Stage.OUT) {
			if (travelTicks > BotConfig.projExploreMinutes * 1200L) {
				goHome("the time for this trip is up");
				return;
			}
			double backMin = Math.sqrt(player.blockPosition().distSqr(home)) / SPEED / 60;
			if (FoodManager.foodCount(player) < Math.ceil(backMin * FOOD_PER_MIN) + 3) {
				goHome("food is getting low for the way back");
				return;
			}
			BlockPos hit = hunt ? (ticks % 40 == 0 ? findAnimals(level, player) : null) : scan(level, player);
			if (hit != null && source != null) {
				found = hit;
				Atlas.remember(foundKey, hit);
				say("Found " + label + " at " + hit.getX() + " " + hit.getZ() + " (" + (int) Math.sqrt(hit.distSqr(home)) + " blocks from the base); remembering the spot.");
				baritone().getPathingBehavior().cancelEverything();
				if (hunt)
					HuntJob.startAt(source.animals(), source.items(), goal - gained(), hit, 48);
				else
					GatherJob.startAt(source, goal - gained(), hit, 48);
				if (hunt ? HuntJob.isActive() : GatherJob.isActive()) {
					stage = Stage.GATHER;
					return;
				}
			}
		} else {
			scan(level, player); // keep surveying on the way home
		}
		if (baritone().getCustomGoalProcess().isActive() && ++timer % 200 != 0)
			return;
		if (stage == Stage.HOME) {
			if (player.blockPosition().distSqr(home) < 8 * 8 || (BaseData.hasBounds() && BaseData.inBounds(player.blockPosition()))) {
				finish(gained() >= goal, gained() >= goal ? "Back from the expedition with " + gained() + " " + label + "."
						: "Back from the expedition with " + gained() + " of " + goal + " " + label + ".");
				return;
			}
			if (!baritone().getCustomGoalProcess().isActive())
				setLegGoal();
			return;
		}
		BlockPos w = waypoint;
		if (w == null) {
			nextWaypoint();
			return;
		}
		double dx = w.getX() - player.getX(), dz = w.getZ() - player.getZ();
		if (dx * dx + dz * dz < 16 * 16) {
			nextWaypoint();
			return;
		}
		if (!baritone().getCustomGoalProcess().isActive()) {
			if (++legStuck > 6) {
				problems.add("Couldn't get to " + w.getX() + " " + w.getZ() + "; trying another way");
				nextWaypoint();
			} else {
				setLegGoal();
			}
		}
	}

	/** Moves on to the next waypoint, or heads home when the route is done. */
	private static void nextWaypoint() {
		waypoint = waypoints.poll();
		legStuck = 0;
		if (waypoint == null) {
			goHome("explored as far as I'm allowed to go and found no " + label);
			return;
		}
		setLegGoal();
	}

	/** Points Baritone at the current leg's goal (the waypoint, or home). */
	private static void setLegGoal() {
		timer = 0;
		if (stage == Stage.HOME) {
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(home, 2));
		} else if (waypoint != null) {
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalXZ(waypoint.getX(), waypoint.getZ()));
		}
	}

	/** Turns for home with a reason (said in chat with the estimated time). */
	private static void goHome(String why) {
		LocalPlayer p = Minecraft.getInstance().player;
		int d = p == null ? 0 : (int) Math.sqrt(p.blockPosition().distSqr(home));
		say("Expedition: heading home (" + why + "), " + d + " blocks, about " + Math.max(1, (int) Math.ceil(d / SPEED / 60)) + " min.");
		stage = Stage.HOME;
		setLegGoal();
	}

	/**
	 * Checks a few not-yet-scanned loaded chunks around the bot (radius 5 chunks, each once) for an
	 * exposed target block in the surface band, and returns the nearest one found, or null.
	 */
	private static @Nullable BlockPos scan(Level level, LocalPlayer player) {
		ItemSources.Source src = source;
		if (src == null)
			return null;
		Set<Block> targets = hunt ? Set.of() : src.blocks();
		int pcx = player.blockPosition().getX() >> 4, pcz = player.blockPosition().getZ() >> 4;
		long pk = ((long) pcx << 32) ^ (pcz & 0xffffffffL);
		if (pk != lastScanChunk) {
			lastScanChunk = pk;
			scanQueue.clear();
			for (int r = 0; r <= 5; r++)
				for (int dx = -r; dx <= r; dx++)
					for (int dz = -r; dz <= r; dz++)
						if (Math.max(Math.abs(dx), Math.abs(dz)) == r) {
							long k = ((long) (pcx + dx) << 32) ^ ((pcz + dz) & 0xffffffffL);
							if (!scanned.contains(k))
								scanQueue.add(new long[] { pcx + dx, pcz + dz });
						}
		}
		BlockPos best = null;
		for (int n = 0; n < 3 && !scanQueue.isEmpty(); n++) {
			long[] c = scanQueue.poll();
			int cx = (int) c[0], cz = (int) c[1];
			if (!level.getChunkSource().hasChunk(cx, cz))
				continue;
			scanned.add(((long) cx << 32) ^ (cz & 0xffffffffL));
			BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
			Map<Block, BlockPos> seen = new LinkedHashMap<>();
			for (int x = cx << 4; x < (cx << 4) + 16; x++)
				for (int z = cz << 4; z < (cz << 4) + 16; z++) {
					int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
					boolean gotTarget = false;
					for (int y = top + 1; y >= top - 16; y--) {
						m.set(x, y, z);
						BlockState st = level.getBlockState(m);
						Block b = st.getBlock();
						boolean target = !gotTarget && targets.contains(b);
						boolean survey = !seen.containsKey(b) && ItemSources.surveyWorthy(st);
						if ((!target && !survey) || !exposed(level, m))
							continue;
						if (survey)
							seen.put(b, m.immutable());
						if (target) {
							gotTarget = true;
							foundKey = "block:" + BuiltInRegistries.BLOCK.getKey(b);
							if (best == null || m.distSqr(player.blockPosition()) < best.distSqr(player.blockPosition()))
								best = m.immutable();
						}
					}
				}
			// Survey: one spot per kind of block per chunk, and the biome in the middle of the chunk.
			for (Map.Entry<Block, BlockPos> e : seen.entrySet()) {
				if (Atlas.rememberQuiet("block:" + BuiltInRegistries.BLOCK.getKey(e.getKey()), e.getValue(), 48))
					newPlaces++;
				if (e.getKey() == net.minecraft.world.level.block.Blocks.BELL && Atlas.rememberQuiet("village", e.getValue(), 96)) {
					newVillages++;
					say("Found a village at " + e.getValue().getX() + " " + e.getValue().getZ() + "; noted.");
				}
			}
			int mx = (cx << 4) + 8, mz = (cz << 4) + 8;
			BlockPos mid = new BlockPos(mx, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, mx, mz), mz);
			level.getBiome(mid).unwrapKey().ifPresent(k -> {
				String id = k.location().toString();
				if (Atlas.rememberQuiet("biome:" + id, mid, 160)) {
					newPlaces++;
					newBiomes.add(k.location().getPath().replace('_', ' '));
				}
			});
		}
		return best;
	}

	/** True if a side of {@code p} touches air (so a player could see it; no x-ray). */
	private static boolean exposed(Level level, BlockPos p) {
		for (Direction d : Direction.values())
			if (level.getBlockState(p.relative(d)).isAir())
				return true;
		return false;
	}


	// ------------------------------------------------------------------ memory (the world survey)

	/** The nearest place (to the base) where any of the source's blocks or animals were seen before, or null. */
	private static @Nullable BlockPos knownPlace(ItemSources.Source src, BlockPos home) {
		BlockPos best = Atlas.nearestPlace(key, home); // older "item:" records
		if (src.kind() == ItemSources.Kind.HUNT) {
			for (net.minecraft.world.entity.EntityType<?> t : src.animals()) {
				BlockPos p = Atlas.nearestPlace("animal:" + BuiltInRegistries.ENTITY_TYPE.getKey(t), home);
				if (p != null && (best == null || p.distSqr(home) < best.distSqr(home)))
					best = p;
			}
		} else {
			for (Block b : src.blocks()) {
				BlockPos p = Atlas.nearestPlace("block:" + BuiltInRegistries.BLOCK.getKey(b), home);
				if (p != null && (best == null || p.distSqr(home) < best.distSqr(home)))
					best = p;
			}
		}
		return best;
	}

	/** Biomes where the source's blocks grow (to try remembered biomes before exploring blindly). */
	private static List<String> biomeHints(ItemSources.Source src) {
		List<String> out = new ArrayList<>();
		for (Block b : src.blocks()) {
			String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
			List<String> l = switch (id) {
				case "cocoa", "jungle_log", "melon" -> List.of("jungle", "sparse_jungle", "bamboo_jungle");
				case "bamboo" -> List.of("bamboo_jungle", "jungle");
				case "cactus" -> List.of("desert", "badlands", "wooded_badlands", "eroded_badlands");
				case "red_sand", "red_sandstone", "terracotta" -> List.of("badlands", "wooded_badlands", "eroded_badlands");
				case "sand", "sandstone" -> List.of("desert", "beach");
				case "acacia_log" -> List.of("savanna", "savanna_plateau", "windswept_savanna");
				case "dark_oak_log" -> List.of("dark_forest");
				case "spruce_log", "sweet_berry_bush" -> List.of("taiga", "old_growth_pine_taiga", "old_growth_spruce_taiga", "snowy_taiga");
				case "birch_log" -> List.of("birch_forest", "old_growth_birch_forest", "forest");
				case "cherry_log" -> List.of("cherry_grove");
				case "mangrove_log", "mud" -> List.of("mangrove_swamp");
				case "lily_pad", "blue_orchid" -> List.of("swamp", "mangrove_swamp");
				case "clay" -> List.of("river", "swamp");
				default -> List.of();
			};
			for (String x : l)
				if (!out.contains("minecraft:" + x))
					out.add("minecraft:" + x);
		}
		return out;
	}

	/** Notes herds of food animals and villages (villagers) seen within 48 blocks. */
	private static void surveyEntities(Level level, LocalPlayer player) {
		AABB box = player.getBoundingBox().inflate(48, 24, 48);
		for (net.minecraft.world.entity.Entity e : level.getEntities((net.minecraft.world.entity.Entity) null, box,
				x -> x.isAlive() && (ItemSources.FOOD_ANIMALS.contains(x.getType()) || x.getType() == net.minecraft.world.entity.EntityType.VILLAGER))) {
			if (e.getType() == net.minecraft.world.entity.EntityType.VILLAGER) {
				if (Atlas.rememberQuiet("village", e.blockPosition(), 96)) {
					newVillages++;
					newPlaces++;
					say("Found a village at " + e.getBlockX() + " " + e.getBlockZ() + "; noted.");
				}
			} else if (Atlas.rememberQuiet("animal:" + BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()), e.blockPosition(), 64)) {
				newPlaces++;
			}
		}
	}

	/**
	 * Hunting expedition: a spot with at least 3 adult animals of the wanted kinds within 48 blocks
	 * (so the hunt, which always leaves two, has something to take), or null.
	 */
	private static @Nullable BlockPos findAnimals(Level level, LocalPlayer player) {
		ItemSources.Source src = source;
		if (src == null)
			return null;
		AABB box = player.getBoundingBox().inflate(48, 24, 48);
		Map<net.minecraft.world.entity.EntityType<?>, List<net.minecraft.world.entity.animal.Animal>> by = new LinkedHashMap<>();
		for (net.minecraft.world.entity.animal.Animal a : level.getEntitiesOfClass(net.minecraft.world.entity.animal.Animal.class, box,
				a -> a.isAlive() && !a.isBaby() && !a.hasCustomName() && !a.isLeashed() && src.animals().contains(a.getType())))
			by.computeIfAbsent(a.getType(), k -> new ArrayList<>()).add(a);
		for (Map.Entry<net.minecraft.world.entity.EntityType<?>, List<net.minecraft.world.entity.animal.Animal>> e : by.entrySet())
			if (e.getValue().size() >= 3) {
				foundKey = "animal:" + BuiltInRegistries.ENTITY_TYPE.getKey(e.getKey());
				return e.getValue().get(0).blockPosition();
			}
		return null;
	}

	// ------------------------------------------------------------------ boats

	/**
	 * Crossing big water by boat (see the class comment). Returns true while the boat handles
	 * this tick (placing, riding, getting out, picking it up).
	 * <p>
	 * When a boat is carried and the straight line to the current goal runs over at least 32 blocks of
	 * water starting within 6 blocks, the bot looks at the water surface 2-5 blocks ahead and uses the
	 * boat (vanilla places it where the crosshair meets the water), looks at the boat and right-clicks
	 * it to get in. Riding, it steers with the same keys a player would (the boat turns with
	 * left/right, rows with forward) towards the goal, and gets out (sneak) once land is right ahead,
	 * it's stuck, or the goal is close. Then it breaks the boat with its best weapon (two charged hits)
	 * and picks it up again. Baritone is stopped the whole time (it can't steer boats).
	 */
	private static boolean boatTick(LocalPlayer player, Level level) {
		Minecraft mc = Minecraft.getInstance();
		if (boatCooldown > 0)
			boatCooldown--;
		switch (boatStage) {
			case NONE -> {
				if (boatCooldown > 0 || ticks % 40 != 0 || boatItem(player) == null)
					return false;
				BlockPos goalPos = legTarget();
				if (goalPos == null)
					return false;
				BlockPos spot = waterAhead(level, player, goalPos);
				if (spot == null)
					return false;
				baritone().getPathingBehavior().cancelEverything();
				boatAt = spot;
				look.aim(player, new Vec3(spot.getX() + 0.5, spot.getY() + 0.9, spot.getZ() + 0.5));
				boatStage = Boat.AIM_WATER;
				boatTimer = 0;
				say("Big water ahead; taking the boat.");
				return true;
			}
			case AIM_WATER -> {
				if (!look.step(player) && ++boatTimer < 60)
					return true;
				look.hold(player);
				Item b = boatItem(player);
				if (b == null || !MenuClicker.selectItem(player, b) || mc.gameMode == null) {
					giveUpBoat(600);
					return false;
				}
				mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
				player.swing(InteractionHand.MAIN_HAND);
				boatStage = Boat.PLACED;
				boatTimer = 0;
				return true;
			}
			case PLACED -> {
				BlockPos at = boatAt;
				if (at != null)
					for (net.minecraft.world.entity.vehicle.Boat bt : level.getEntitiesOfClass(net.minecraft.world.entity.vehicle.Boat.class,
							new AABB(at).inflate(4), x -> x.isAlive() && x.getPassengers().isEmpty())) {
						boat = bt;
						look.aim(player, bt.getBoundingBox().getCenter());
						boatStage = Boat.MOUNT;
						boatTimer = 0;
						return true;
					}
				if (++boatTimer > 30) {
					problems.add("Couldn't put the boat on the water");
					giveUpBoat(1200);
					return false;
				}
				return true;
			}
			case MOUNT -> {
				var bt = boat;
				if (bt == null || !bt.isAlive()) {
					giveUpBoat(600);
					return false;
				}
				if (player.getVehicle() == bt) {
					baritone().getPathingBehavior().cancelEverything();
					boatStage = Boat.RIDE;
					boatTimer = 0;
					boatStuck = 0;
					boatLast = bt.position();
					return true;
				}
				if (player.distanceTo(bt) > 2.8) {
					if (boatTimer % 20 == 0)
						baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(bt.blockPosition(), 1));
				} else {
					baritone().getPathingBehavior().cancelEverything();
					look.follow(player, bt.getBoundingBox().getCenter());
					if (look.step(player) && boatTimer % 10 == 0 && mc.gameMode != null) {
						look.hold(player);
						if (!mc.gameMode.interactAt(player, bt, new net.minecraft.world.phys.EntityHitResult(bt, bt.getBoundingBox().getCenter()), InteractionHand.MAIN_HAND).consumesAction()) mc.gameMode.interact(player, bt, InteractionHand.MAIN_HAND); // 1.21.1: at the hit point, then the entity
					}
				}
				if (++boatTimer > 400) {
					problems.add("Couldn't get into the boat");
					boatStage = Boat.BREAK;
					boatTimer = 0;
				}
				return true;
			}
			case RIDE -> {
				var bt = boat;
				BlockPos goalPos = legTarget();
				if (bt == null || player.getVehicle() != bt || goalPos == null) {
					releaseBoatKeys();
					boatStage = bt != null && bt.isAlive() ? Boat.BREAK : Boat.NONE;
					boatTimer = 0;
					return boatStage != Boat.NONE;
				}
				double dx = goalPos.getX() + 0.5 - bt.getX(), dz = goalPos.getZ() + 0.5 - bt.getZ();
				float want = (float) (net.minecraft.util.Mth.atan2(dz, dx) * 180 / Math.PI) - 90f;
				float diff = net.minecraft.util.Mth.wrapDegrees(want - bt.getYRot());
				mc.options.keyLeft.setDown(diff < -6);
				mc.options.keyRight.setDown(diff > 6);
				mc.options.keyUp.setDown(Math.abs(diff) < 50);
				boatTimer++;
				if (boatTimer % 20 == 0) {
					if (bt.position().distanceToSqr(boatLast) < 0.25 && Math.abs(diff) < 50)
						boatStuck++;
					else
						boatStuck = 0;
					boatLast = bt.position();
				}
				boolean arrived = dx * dx + dz * dz < 10 * 10;
				if (arrived || boatStuck >= 3 || landAhead(level, bt) || boatTimer > 6000) {
					releaseBoatKeys();
					boatStage = Boat.DISMOUNT;
					boatTimer = 0;
				}
				return true;
			}
			case DISMOUNT -> {
				boolean riding = player.isPassenger();
				mc.options.keyShift.setDown(riding && boatTimer < 60);
				if (!riding) {
					mc.options.keyShift.setDown(false);
					Guardian.equipWeapon(player);
					boatStage = Boat.BREAK;
					boatTimer = 0;
					return true;
				}
				if (++boatTimer > 80) {
					mc.options.keyShift.setDown(false);
					boatStage = Boat.RIDE; // couldn't get off here; keep going and try again
					boatTimer = 0;
					boatStuck = 0;
				}
				return true;
			}
			case BREAK -> {
				var bt = boat;
				if (bt == null || !bt.isAlive()) {
					collector = new DropCollector(new AABB(boatLast, boatLast).inflate(4, 2, 4), null, 100);
					boatStage = Boat.PICKUP;
					return true;
				}
				boatLast = bt.position();
				if (player.distanceTo(bt) > 2.8) {
					if (boatTimer % 20 == 0)
						baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(bt.blockPosition(), 1));
				} else {
					baritone().getPathingBehavior().cancelEverything();
					look.follow(player, bt.getBoundingBox().getCenter());
					if (look.step(player) && player.getAttackStrengthScale(0.5f) >= 0.92f && mc.gameMode != null) {
						look.hold(player);
						mc.gameMode.attack(player, bt);
						player.swing(InteractionHand.MAIN_HAND);
					}
				}
				if (++boatTimer > 400) {
					problems.add("Left the boat behind (couldn't break it)");
					giveUpBoat(600);
					return false;
				}
				return true;
			}
			case PICKUP -> {
				if (collector != null && !collector.tick())
					return true;
				collector = null;
				giveUpBoat(200); // done; don't take it out again straight away
				setLegGoal();
				return false;
			}
		}
		return false;
	}

	/** The current leg's goal (waypoint, or home). */
	private static @Nullable BlockPos legTarget() {
		return stage == Stage.HOME ? home : waypoint;
	}

	/**
	 * Where to put the boat: on the straight line to {@code goal}, water must start within 6 blocks and
	 * run for at least 32 (a big lake or the sea, not a river); then the first open water source 2-5
	 * blocks ahead with air above. Null when it isn't worth a boat.
	 */
	private static @Nullable BlockPos waterAhead(Level level, LocalPlayer player, BlockPos goal) {
		Vec3 from = player.position();
		double dx = goal.getX() + 0.5 - from.x, dz = goal.getZ() + 0.5 - from.z;
		double len = Math.sqrt(dx * dx + dz * dz);
		if (len < 40)
			return null;
		dx /= len;
		dz /= len;
		int first = -1, run = 0;
		for (int d = 1; d <= Math.min(96, len); d++) {
			int x = (int) Math.floor(from.x + dx * d), z = (int) Math.floor(from.z + dz * d);
			BlockPos top = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1, z);
			if (!level.isLoaded(top))
				break;
			if (level.getFluidState(top).is(net.minecraft.tags.FluidTags.WATER)) {
				if (first < 0)
					first = d;
				run = d - first + 1;
			} else if (first >= 0) {
				break;
			}
		}
		if (first < 0 || first > 6 || run < 32)
			return null;
		for (int d = Math.max(2, first); d <= first + 3; d++) {
			int x = (int) Math.floor(from.x + dx * d), z = (int) Math.floor(from.z + dz * d);
			BlockPos top = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1, z);
			if (level.getFluidState(top).isSource() && level.getBlockState(top.above()).isAir() && player.getEyePosition().distanceTo(Vec3.atCenterOf(top)) <= 4.5)
				return top;
		}
		return null;
	}

	/** True when solid land is right in front of the boat (time to get out). */
	private static boolean landAhead(Level level, net.minecraft.world.entity.vehicle.Boat bt) {
		float yaw = bt.getYRot() * (float) Math.PI / 180f;
		double fx = -Math.sin(yaw), fz = Math.cos(yaw);
		for (double d = 1.5; d <= 3.0; d += 0.75) {
			BlockPos p = BlockPos.containing(bt.getX() + fx * d, bt.getY() + 0.3, bt.getZ() + fz * d);
			BlockState st = level.getBlockState(p);
			if (!st.getCollisionShape(level, p).isEmpty() && level.getFluidState(p).isEmpty())
				return true;
			if (level.getFluidState(p).isEmpty() && level.getFluidState(p.below()).isEmpty() && !level.getBlockState(p.below()).getCollisionShape(level, p.below()).isEmpty())
				return true; // a beach: dry ground at the waterline
		}
		return false;
	}

	/** Ends boating (keys released) and waits {@code cooldown} ticks before trying again. */
	private static void giveUpBoat(int cooldown) {
		releaseBoatKeys();
		boatStage = Boat.NONE;
		boat = null;
		boatCooldown = cooldown;
	}

	/** Lets go of the steering keys. */
	private static void releaseBoatKeys() {
		Minecraft mc = Minecraft.getInstance();
		if (boatStage == Boat.RIDE || boatStage == Boat.DISMOUNT) {
			mc.options.keyLeft.setDown(false);
			mc.options.keyRight.setDown(false);
			mc.options.keyUp.setDown(false);
			mc.options.keyShift.setDown(false);
		}
	}

	/** Sidebar text while boating. */
	private static String boatText() {
		return switch (boatStage) {
			case RIDE -> "crossing the water by boat";
			case BREAK, PICKUP -> "packing up the boat";
			default -> "getting the boat out";
		};
	}

	/** A boat item carried, or null. */
	private static @Nullable Item boatItem(LocalPlayer player) {
		var inv = player.getInventory();
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(ItemTags.BOATS))
				return inv.getItem(i).getItem();
		return null;
	}

	// ------------------------------------------------------------------ night camps

	/** Dusk or night (from 18:00 game time until just before sunrise), or badly hurt with food to heal on. */
	private static boolean needCamp(Level level, LocalPlayer player) {
		long t = level.getDayTime() % 24000;
		boolean night = t >= 11800 && t < 23300;
		return night || (player.getHealth() <= 8 && FoodManager.hasFood(player));
	}

	/** True once it's daytime again (and the bot is healed up when it has food to heal on). */
	private static boolean morning(Level level, LocalPlayer player) {
		long t = level.getDayTime() % 24000;
		boolean day = t >= 23600 || t < 11800; // sunrise, once the undead start burning
		return day && (player.getHealth() >= 14 || !FoodManager.hasFood(player));
	}

	/** Starts a camp: reuse a remembered one nearby, else dig a new one, else stand guard until morning. */
	private static void startCamp(LocalPlayer player, Level level) {
		resumeStage = stage;
		stage = Stage.CAMP;
		baritone().getPathingBehavior().cancelEverything();
		sleepTries = 0;
		lookStarted = false;
		BlockPos reuse = Atlas.campNear(player.blockPosition(), 40);
		if (reuse != null && pocketIntact(level, reuse)) {
			campTop = reuse;
			roomDir = roomAt(level, reuse);
			say("Night is coming; using my old camp at " + reuse.getX() + " " + reuse.getZ() + ".");
			camp = Camp.GO_IN;
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(reuse.below(3)));
			timer = 0;
			return;
		}
		if (reuse != null)
			Atlas.forgetCamp(reuse);
		boolean bed = bedItem(player) != null;
		campTop = null;
		roomDir = null;
		BlockPos feet = player.blockPosition();
		double bestD = Double.MAX_VALUE;
		for (BlockPos q : BlockPos.betweenClosed(feet.offset(-6, -3, -6), feet.offset(6, 3, 6))) {
			if (!BaseLayout.standable(level, q) || !shaftFits(level, q))
				continue;
			Direction rd = null;
			if (bed)
				for (Direction d : Direction.Plane.HORIZONTAL)
					if (roomFits(level, q, d)) {
						rd = d;
						break;
					}
			double dd = q.distSqr(feet) - (rd != null ? 40 : 0); // a spot with room for the bed is worth a few steps
			if (dd < bestD) {
				bestD = dd;
				campTop = q.immutable();
				roomDir = rd;
			}
		}
		if (campTop == null) {
			say("Night is coming and there's no ground to dig a shelter in here; staying on guard until morning.");
			camp = Camp.STAND;
			return;
		}
		say("Night is coming; digging in at " + campTop.getX() + " " + campTop.getY() + " " + campTop.getZ() + ".");
		camp = Camp.GO_TOP;
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(campTop));
		timer = 0;
	}

	/** (Re)starts the dig from wherever the camp currently is. */
	private static void startCampDig() {
		BlockPos top = campTop;
		if (top == null) {
			camp = Camp.STAND;
			return;
		}
		Level level = Minecraft.getInstance().level;
		if (level != null && level.getBlockState(top.below()).isAir() && level.getBlockState(top.below(2)).isAir() && level.getBlockState(top.below(3)).isAir()) {
			camp = Camp.ENTER;
			baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(top.below(3)));
		} else {
			camp = Camp.DIG;
			baritone().getPathingBehavior().cancelEverything();
			ToolManager.prepareForArea(top.below(3), top.below());
			baritone().getBuilderProcess().clearArea(top.below(3), top.below());
		}
		timer = 0;
	}

	/** One tick of the camp sequence (see the class comment). */
	private static void campTick(Minecraft mc, LocalPlayer player, Level level) {
		BlockPos top = campTop;
		timer++;
		switch (camp) {
			case GO_TOP -> {
				if (baritone().getCustomGoalProcess().isActive() && timer < 600)
					return;
				startCampDig();
			}
			case GO_IN, ENTER -> {
				if (top == null) {
					camp = Camp.STAND;
					return;
				}
				if (player.blockPosition().equals(top.below(3))) {
					baritone().getPathingBehavior().cancelEverything();
					camp = Camp.CAP;
					timer = 0;
					lookStarted = false;
					return;
				}
				if (baritone().getCustomGoalProcess().isActive() && timer < 600)
					return;
				if (timer > 1200 || !baritone().getCustomGoalProcess().isActive() && timer > 100) {
					problems.add("Couldn't get into the camp shelter");
					camp = Camp.STAND;
					return;
				}
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(top.below(3)));
			}
			case DIG -> {
				if (baritone().getBuilderProcess().isActive() && timer < 800)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (top == null || !level.getBlockState(top.below()).isAir() || !level.getBlockState(top.below(2)).isAir() || !level.getBlockState(top.below(3)).isAir()) {
					problems.add("Couldn't dig the camp shelter");
					camp = Camp.STAND;
					return;
				}
				if (roomDir != null && bedItem(player) != null) {
					BlockPos b = top.below(3).relative(roomDir);
					ToolManager.prepareForArea(b, b.relative(roomDir).above());
					baritone().getBuilderProcess().clearArea(b, b.relative(roomDir).above());
					camp = Camp.DIG_ROOM;
				} else {
					roomDir = null;
					camp = Camp.ENTER;
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(top.below(3)));
				}
				timer = 0;
			}
			case DIG_ROOM -> {
				if (baritone().getBuilderProcess().isActive() && timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (top == null || roomDir == null || !level.getBlockState(top.below(3).relative(roomDir)).isAir()
						|| !level.getBlockState(top.below(3).relative(roomDir, 2)).isAir())
					roomDir = null; // no bed tonight, the shaft still works
				camp = Camp.ENTER;
				if (top != null)
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(top.below(3)));
				timer = 0;
			}
			case CAP -> {
				if (top == null)
					return;
				BlockPos capAt = top.below();
				if (!level.getBlockState(capAt).isAir() || timer > 300) {
					if (level.getBlockState(capAt).isAir())
						problems.add("Couldn't seal the camp shelter; waiting in it anyway");
					Atlas.addCamp(top);
					lookStarted = false;
					Item bed = bedItem(player);
					if (roomDir != null && bed instanceof BlockItem bi && bi.getBlock() instanceof BedBlock) {
						BlockState st = bi.getBlock().defaultBlockState().setValue(BedBlock.FACING, roomDir);
						BlockPlacer.start(List.of(new MaterialReport.Pending(top.below(3).relative(roomDir), st, bed)), "camp bed", true, false);
						camp = BlockPlacer.isActive() ? Camp.BED : Camp.WAIT;
					} else {
						camp = Camp.WAIT;
					}
					timer = 0;
					return;
				}
				placeCap(mc, player, level, capAt);
			}
			case BED -> {
				BlockPlacer.tick();
				if (BlockPlacer.isActive())
					return;
				BlockPos b = bedPos();
				camp = b != null && level.getBlockState(b).getBlock() instanceof BedBlock ? Camp.SLEEP : Camp.WAIT;
				timer = 0;
			}
			case SLEEP -> {
				BlockPos b = bedPos();
				if (SleepJob.isActive()) {
					SleepJob.tick();
					return;
				}
				if (morning(level, player)) {
					camp = Camp.UNBED;
					timer = 0;
					return;
				}
				if (b == null || !(level.getBlockState(b).getBlock() instanceof BedBlock)) {
					camp = Camp.WAIT;
					return;
				}
				// Beds work from dusk (12542); try again every 20 s while monsters are too close.
				long t = level.getDayTime() % 24000;
				if (t >= 12550 && timer >= 400 && sleepTries < 20) {
					sleepTries++;
					timer = 0;
					SleepJob.startAt(b);
				}
				eatIfHungry(player);
			}
			case WAIT, STAND -> {
				if (FoodManager.isActive()) {
					FoodManager.tick();
					return;
				}
				if (eatIfHungry(player))
					return;
				if (morning(level, player)) {
					if (camp == Camp.STAND) {
						backOnTheRoad();
					} else {
						camp = bedPos() != null && level.getBlockState(bedPos()).getBlock() instanceof BedBlock ? Camp.UNBED : Camp.OPEN;
						if (camp == Camp.OPEN)
							startOpen();
					}
					timer = 0;
				}
			}
			case UNBED -> {
				// Broken by hand (project mode forbids Baritone from breaking beds): look at it, hold attack.
				BlockPos b = bedPos();
				if (b != null && level.getBlockState(b).getBlock() instanceof BedBlock && timer < 200) {
					if (!lookStarted) {
						BlockHitResult h = BlockPlacer.visibleHit(level, player, b);
						if (h == null) {
							timer = 200;
							return;
						}
						look.aim(player, h.getLocation());
						lookStarted = true;
					}
					if (!look.step(player))
						return;
					look.hold(player);
					mc.gameMode.continueDestroyBlock(b, Direction.UP);
					player.swing(InteractionHand.MAIN_HAND);
					return;
				}
				lookStarted = false;
				if (top != null)
					collector = new DropCollector(new AABB(top.below(3)).inflate(3, 2, 3), null, 200);
				camp = Camp.PICKUP;
				timer = 0;
			}
			case PICKUP -> {
				if (collector != null && !collector.tick())
					return;
				collector = null;
				startOpen();
			}
			case OPEN -> {
				if (baritone().getBuilderProcess().isActive() && timer < 400)
					return;
				baritone().getPathingBehavior().cancelEverything();
				camp = Camp.CLIMB;
				if (top != null)
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(top));
				timer = 0;
			}
			case CLIMB -> {
				if (top != null && player.blockPosition().getY() >= top.getY() && player.onGround()) {
					backOnTheRoad();
					return;
				}
				if (baritone().getCustomGoalProcess().isActive() && timer < 800)
					return;
				if (timer > 1600) {
					problems.add("Had trouble climbing out of the camp shelter");
					backOnTheRoad();
					return;
				}
				if (top != null)
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(top));
			}
		}
	}

	/** Breaks the cap (if any) and climbs out. */
	private static void startOpen() {
		BlockPos top = campTop;
		camp = Camp.OPEN;
		timer = 0;
		Level level = Minecraft.getInstance().level;
		if (top != null && level != null && !level.getBlockState(top.below()).isAir()) {
			baritone().getPathingBehavior().cancelEverything();
			ToolManager.prepareForArea(top.below(), top.below());
			baritone().getBuilderProcess().clearArea(top.below(), top.below());
		}
	}

	/** Morning: continue the trip where it left off. */
	private static void backOnTheRoad() {
		stage = resumeStage == Stage.HOME ? Stage.HOME : Stage.OUT;
		camp = Camp.STAND;
		setLegGoal();
	}

	/** Eats when hungry (true while eating). */
	private static boolean eatIfHungry(LocalPlayer player) {
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return true;
		}
		if (!player.isSleeping() && FoodManager.hungry(player) && FoodManager.hasFood(player)) {
			FoodManager.start();
			return true;
		}
		return false;
	}

	/** The camp bed's foot position, or null without a side room. */
	private static @Nullable BlockPos bedPos() {
		return campTop == null || roomDir == null ? null : campTop.below(3).relative(roomDir);
	}

	/**
	 * Places a cap block at {@code capAt} (one below the surface, above the bot's head) against the
	 * shaft wall: looks smoothly at the real face of a wall block and right-clicks it.
	 */
	private static void placeCap(Minecraft mc, LocalPlayer player, Level level, BlockPos capAt) {
		Item block = null;
		for (Item i : List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.DIRT, Items.STONE, Items.NETHERRACK))
			if (MenuClicker.count(player, i) > 0) {
				block = i;
				break;
			}
		if (block == null) {
			timer = 999; // nothing to cap with
			return;
		}
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos rim = capAt.relative(d);
			Direction face = d.getOpposite();
			if (!level.getBlockState(rim).isFaceSturdy(level, rim, face))
				continue;
			Vec3 hit = Vec3.atCenterOf(rim).add(face.getStepX() * 0.5, 0, face.getStepZ() * 0.5);
			BlockHitResult seen = level.clip(new ClipContext(player.getEyePosition(), hit, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (seen.getType() != HitResult.Type.BLOCK || !seen.getBlockPos().equals(rim) || seen.getDirection() != face)
				continue;
			if (!lookStarted) {
				look.aim(player, hit);
				lookStarted = true;
			}
			if (!look.step(player))
				return;
			look.hold(player);
			if (!MenuClicker.selectItem(player, block))
				return;
			mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(hit, face, rim, false));
			player.swing(InteractionHand.MAIN_HAND);
			lookStarted = false;
			return;
		}
	}

	/**
	 * True if a 3-deep shaft under the surface spot {@code top} can be dug safely: the three blocks are
	 * diggable (not air, hardness ≤ 3.5, no block entity, no fluid, not sand or gravel), walled in by
	 * full solid blocks (no caves next to it), no water or lava next to any of it, and a solid floor.
	 */
	static boolean shaftFits(Level level, BlockPos top) {
		for (int i = 1; i <= 3; i++) {
			BlockPos p = top.below(i);
			if (!diggable(level, p))
				return false;
			for (Direction d : Direction.Plane.HORIZONTAL)
				if (!wall(level, p.relative(d)))
					return false;
		}
		BlockPos floor = top.below(4);
		return level.getBlockState(floor).isFaceSturdy(level, floor, Direction.UP) && level.getFluidState(floor).isEmpty();
	}

	/** True if a 2-long, 2-high side room for the bed fits at the shaft bottom towards {@code d}. */
	private static boolean roomFits(Level level, BlockPos top, Direction d) {
		BlockPos bottom = top.below(3);
		Set<BlockPos> room = new HashSet<>();
		for (int k = 1; k <= 2; k++) {
			room.add(bottom.relative(d, k));
			room.add(bottom.relative(d, k).above());
		}
		for (BlockPos p : room) {
			if (!diggable(level, p))
				return false;
			for (Direction n : Direction.values()) {
				BlockPos o = p.relative(n);
				if (room.contains(o) || o.getX() == bottom.getX() && o.getZ() == bottom.getZ())
					continue;
				if (!wall(level, o))
					return false;
			}
			if (level.getBlockState(p.above()).getBlock() instanceof FallingBlock)
				return false;
		}
		for (int k = 1; k <= 2; k++) {
			BlockPos f = bottom.relative(d, k).below();
			if (!level.getBlockState(f).isFaceSturdy(level, f, Direction.UP))
				return false;
		}
		return true;
	}

	/** A remembered camp that's still usable: the shaft is open (or capped) and dry, with a floor. */
	private static boolean pocketIntact(Level level, BlockPos top) {
		if (!level.isLoaded(top))
			return false;
		BlockState h1 = level.getBlockState(top.below());
		if (!h1.isAir() && !h1.isCollisionShapeFullBlock(level, top.below()))
			return false;
		for (int i = 2; i <= 3; i++)
			if (!level.getBlockState(top.below(i)).isAir() || !level.getFluidState(top.below(i)).isEmpty())
				return false;
		for (int i = 1; i <= 3; i++)
			for (Direction d : Direction.Plane.HORIZONTAL)
				if (!level.getFluidState(top.below(i).relative(d)).isEmpty())
					return false;
		BlockPos floor = top.below(4);
		return level.getBlockState(floor).isFaceSturdy(level, floor, Direction.UP);
	}

	/** The side room's direction at an existing camp, or null. */
	private static @Nullable Direction roomAt(Level level, BlockPos top) {
		BlockPos bottom = top.below(3);
		for (Direction d : Direction.Plane.HORIZONTAL)
			if (level.getBlockState(bottom.relative(d)).isAir() && level.getBlockState(bottom.relative(d, 2)).isAir())
				return d;
		return null;
	}

	/** A block the bot may dig out for a camp. */
	private static boolean diggable(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		float h = s.getDestroySpeed(level, p);
		return !s.isAir() && h >= 0 && h <= 3.5f && level.getBlockEntity(p) == null && s.getFluidState().isEmpty() && !(s.getBlock() instanceof FallingBlock)
				&& level.getFluidState(p).isEmpty();
	}

	/** A full solid, dry block (a shelter wall), not sand or gravel. */
	private static boolean wall(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		if (!level.getFluidState(p).isEmpty() || !s.isCollisionShapeFullBlock(level, p) || s.getBlock() instanceof FallingBlock)
			return false;
		for (Direction d : Direction.values())
			if (!level.getFluidState(p.relative(d)).isEmpty())
				return false;
		return true;
	}

	// ------------------------------------------------------------------ helpers

	/** A bed item carried, or null. */
	private static @Nullable Item bedItem(LocalPlayer player) {
		var inv = player.getInventory();
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(ItemTags.BEDS))
				return inv.getItem(i).getItem();
		return null;
	}

	private static int countGoal(LocalPlayer p) {
		int n = 0;
		ItemSources.Source src = source;
		if (src != null)
			for (Item i : src.items())
				n += MenuClicker.count(p, i);
		return n;
	}

	private static int gained() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p == null ? 0 : Math.max(0, countGoal(p) - startCount);
	}

	private static void finish(boolean ok, String message) {
		success = ok;
		String mapped = newPlaces > 0 ? " Mapped " + newPlaces + " new place" + (newPlaces == 1 ? "" : "s") + " on the way"
				+ (newBiomes.isEmpty() ? "" : " (biomes: " + String.join(", ", newBiomes) + ")") + (newVillages > 0 ? ", " + newVillages + " village" + (newVillages == 1 ? "" : "s") : "")
				+ "; I'll go straight back to them when I need what's there." : "";
		finalMessage = message + mapped;
		cancel();
	}

	private static void say(String s) {
		BuildController.say(net.minecraft.network.chat.Component.literal(s).withStyle(net.minecraft.ChatFormatting.DARK_AQUA));
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
