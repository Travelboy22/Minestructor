package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Digs the starter shelter of project mode: a little underground room under the base, reached by a
 * dirt staircase and closed with a door, like a player's first-night hole in the ground.
 *
 * <h2>Why</h2>
 * Before the base is lit, standing in it at night just means waiting for the mobs. In a
 * closed room underground nothing can spawn next to the bot (the room is lit and has solid walls)
 * and nothing can walk in (the door), and the night isn't wasted: the room holds the first crafting
 * table, chest and furnace, and the mine starts from its back wall, so the bot can craft, smelt and
 * mine for stone all night.
 *
 * <h2>Layout ({@link #plan})</h2>
 * From a natural surface spot in the base (sky above it, 2+ blocks in from the edge, away from the
 * schematic and farms), heading in one horizontal direction {@code d}:
 * <pre>
 *   surface E  step1  step2  step3  step4  DOOR  room (3 deep x 3 wide x 2 high)
 *              (each step one lower, 3 high)   ^ at step4's level
 * </pre>
 * The room's floor is 5 blocks below the surface. A spot is used only if every block to dig is
 * ordinary diggable terrain (no fluid, no bedrock, no chest or other block entity), every step has
 * solid ground, and the room and doorway are completely enclosed by full solid blocks (no cave, no
 * water next to them), checked from the loaded world before digging. The nearest such spot to the
 * base's chests/workstations is chosen (at most ~400 columns are tried, so it never stalls).
 *
 * <h2>Stages</h2>
 * FETCH a wooden door from the base chests if one is stored but not carried -> DIG each step, the
 * doorway and the room with Baritone's {@code clearArea} (one box at a time, each checked, one
 * retry) -> DOOR: stand on the last step, aim at the floor of the doorway and place the door (it
 * faces down the stairs, so it opens into the room) -> TORCH on the room floor if one is carried ->
 * the shelter is recorded in {@link BaseData#setBurrow} (its chests/stations count as base ones) and
 * becomes the mine entrance if none is set. Without a door the doorway is sealed with two blocks of
 * dirt at night instead ({@link #startEnter}).
 *
 * <h2>Entering at night ({@link #startEnter})</h2>
 * Walk into the room, then shut it: close the door if it's open (right-click, legit aim), or fill the
 * doorway with dirt/cobblestone when there's no door; place a torch if the room is dark. In the
 * morning Baritone simply opens the door (or digs the dirt out) on the way out.
 */
final class BurrowJob {
	private enum Stage {
		FETCH, DIG, DOOR, TORCH, ENTER_WALK, ENTER_SHUT, DONE
	}

	/** A planned shelter: entrance, direction, the boxes to dig in order, the doorway, the room. */
	record Plan(BlockPos entrance, Direction dir, List<BlockPos[]> boxes, BlockPos door, BlockPos room, BlockPos min, BlockPos max) {
	}

	private static final int STEPS = 4;

	private static Stage stage = Stage.DONE;
	private static @Nullable Plan plan;
	private static final Deque<BlockPos[]> boxes = new ArrayDeque<>();
	private static BlockPos @Nullable [] box;
	private static final Set<String> retried = new HashSet<>();
	private static int timer;
	private static int sub;
	private static int epochSeen;
	private static boolean success;
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();
	private static final SmoothLook look = new SmoothLook();
	private static @Nullable BlockHitResult click;

	private BurrowJob() {
	}

	/** True while digging, furnishing or entering the shelter. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** True if the last run finished its job (shelter dug / entered and shut). */
	static boolean succeeded() {
		return success;
	}

	/** True if the last run tried to put the door in and couldn't (the project holds off retrying). */
	static boolean doorFailed() {
		return doorFailed;
	}

	private static boolean doorFailed = false;

	/** How the last run ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** Problems met during the last run. */
	static List<String> problems() {
		return problems;
	}

	// ------------------------------------------------------------------ queries

	/** True when a shelter exists (recorded and its room still open). */
	static boolean exists() {
		BlockPos room = BaseData.burrowRoom();
		Level level = Minecraft.getInstance().level;
		if (room == null || level == null)
			return false;
		// Only forget the shelter when it's really been filled in: both the floor spot and the
		// head space solid, natural blocks. A chest, furnace or table put in the room (or a block the
		// player dropped there) used to count as "filled in", and a new shelter was dug every time.
		if (level.isLoaded(room) && filled(level, room) && filled(level, room.above())) {
			BaseData.clearBurrow();
			return false;
		}
		return true;
	}

	/** A solid, ordinary block (not a chest, workstation or anything with a block entity). */
	private static boolean filled(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return s.isCollisionShapeFullBlock(level, p) && !s.hasBlockEntity() && Stations.typeOf(s) == null;
	}

	/** True if the shelter has a door in its doorway. */
	static boolean hasDoor() {
		BlockPos d = BaseData.burrowDoor();
		Level level = Minecraft.getInstance().level;
		return d != null && level != null && level.getBlockState(d).getBlock() instanceof DoorBlock;
	}

	/** True if the shelter's room has light (a torch in it). */
	static boolean isLit() {
		Level level = Minecraft.getInstance().level;
		return level != null && roomLit(level);
	}

	/** True if the player is inside the shelter's room (not on the stairs). */
	static boolean inRoom(LocalPlayer player) {
		BlockPos room = BaseData.burrowRoom();
		if (room == null)
			return false;
		BlockPos f = player.blockPosition();
		return f.getY() == room.getY() && Math.abs(f.getX() - room.getX()) <= 1 && Math.abs(f.getZ() - room.getZ()) <= 1;
	}

	/**
	 * A free floor spot in the room for a chest, crafting table or furnace, or null. The middle lane
	 * (door -> back wall, where the mine starts) is kept clear; chests never go next to a chest.
	 */
	/**
	 * True if {@code p} is one of the room's four furniture slots (the corners off the walkway; the
	 * same positions {@link #freeSlot} hands out), so {@link BaseLayout} may put a paired chest or a
	 * second furnace there without blocking the way from the door to the middle.
	 */
	static boolean isSlot(BlockPos p) {
		BlockPos room = BaseData.burrowRoom();
		if (room == null || !exists())
			return false;
		Direction d = BaseData.burrowDir();
		Direction side = d.getClockWise();
		int[][] order = { { 1, -1 }, { 1, 1 }, { 0, 1 }, { 0, -1 } };
		for (int[] o : order)
			if (room.relative(d, o[0]).relative(side, o[1]).equals(p))
				return true;
		return false;
	}

	static @Nullable BlockPos freeSlot(boolean chest) {
		BlockPos room = BaseData.burrowRoom();
		Level level = Minecraft.getInstance().level;
		if (room == null || level == null || !exists())
			return null;
		Direction d = BaseData.burrowDir();
		Direction side = d.getClockWise();
		int[][] order = { { 1, -1 }, { 1, 1 }, { 0, 1 }, { 0, -1 } }; // (along d from the centre, sideways)
		for (int[] o : order) {
			BlockPos p = room.relative(d, o[0]).relative(side, o[1]);
			if (!level.getBlockState(p).isAir() || !level.getBlockState(p.above()).isAir())
				continue;
			boolean nextToChest = false;
			for (Direction n : Direction.Plane.HORIZONTAL)
				if (level.getBlockState(p.relative(n)).getBlock() instanceof ChestBlock)
					nextToChest = true;
			if (chest && nextToChest)
				continue;
			return p;
		}
		return null;
	}

	// ------------------------------------------------------------------ planning

	/** Finds a spot and lays out the shelter (see the class comment), or null if the base has none. */
	static @Nullable Plan plan() {
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return null;
		BlockPos cluster = BaseLayout.clusterCenter();
		List<BlockPos> columns = new ArrayList<>();
		for (int x = BaseData.minX() + 2; x <= BaseData.maxX() - 2; x++)
			for (int z = BaseData.minZ() + 2; z <= BaseData.maxZ() - 2; z++)
				columns.add(new BlockPos(x, 0, z));
		columns.sort((a, b) -> Double.compare(dist2(a, cluster), dist2(b, cluster)));
		// (test feedback): keep the shelter away from water, so neither digging it nor mining from it
		// opens into a lake or river. The nearest spot with no water/lava within WATER_CLEARANCE blocks
		// wins; the nearest spot that merely fits is the fallback (bases by the sea still get one).
		int tried = 0;
		Plan fallback = null;
		for (BlockPos col : columns) {
			if (tried++ > 400)
				break;
			BlockPos e = BaseLayout.groundAt(col);
			if (!BaseLayout.standable(level, e) || !level.canSeeSky(e) || BaseLayout.inBuildBox(e, 3) || BaseLayout.inFarm(e.below()) || BaseLayout.nearPlayerBuild(e))
				continue; // not by the player's house either
			for (Direction d : Direction.Plane.HORIZONTAL) {
				Plan p = layout(e, d);
				if (!fits(level, p))
					continue;
				int c = BaseLayout.WATER_CLEARANCE;
				if (BaseLayout.fluidsIn(level, p.min().offset(-c, -2, -c), p.max().offset(c, 2, c)) == 0)
					return p;
				if (fallback == null)
					fallback = p;
			}
		}
		return fallback;
	}

	private static double dist2(BlockPos a, BlockPos b) {
		double dx = a.getX() - b.getX(), dz = a.getZ() - b.getZ();
		return dx * dx + dz * dz;
	}

	/** The shelter's geometry from entrance {@code e} heading {@code d}. */
	private static Plan layout(BlockPos e, Direction d) {
		List<BlockPos[]> bx = new ArrayList<>();
		for (int i = 1; i <= STEPS; i++) {
			BlockPos s = e.relative(d, i).below(i);
			bx.add(new BlockPos[] { s, s.above(2) });
		}
		BlockPos door = e.relative(d, STEPS + 1).below(STEPS);
		bx.add(new BlockPos[] { door, door.above() });
		Direction side = d.getClockWise();
		BlockPos room = door.relative(d, 2);
		BlockPos r1 = door.relative(d, 1).relative(side, -1), r2 = door.relative(d, 3).relative(side, 1).above();
		bx.add(new BlockPos[] { r1, r2 });
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (BlockPos[] b : bx)
			for (BlockPos q : b) {
				minX = Math.min(minX, q.getX());
				minY = Math.min(minY, q.getY());
				minZ = Math.min(minZ, q.getZ());
				maxX = Math.max(maxX, q.getX());
				maxY = Math.max(maxY, q.getY());
				maxZ = Math.max(maxZ, q.getZ());
			}
		return new Plan(e, d, bx, door, room, new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ));
	}

	/** Every position a box covers. */
	private static List<BlockPos> cells(BlockPos[] b) {
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos q : BlockPos.betweenClosed(b[0], b[1]))
			out.add(q.immutable());
		return out;
	}

	/** The safety and diggability checks of the class comment. */
	private static boolean fits(Level level, Plan p) {
		Set<BlockPos> interior = new HashSet<>();
		for (BlockPos[] b : p.boxes())
			interior.addAll(cells(b));
		for (BlockPos q : interior) {
			if (!level.isLoaded(q) || q.getX() < BaseData.minX() + 2 || q.getX() > BaseData.maxX() - 2 || q.getZ() < BaseData.minZ() + 2 || q.getZ() > BaseData.maxZ() - 2)
				return false;
			BlockState s = level.getBlockState(q);
			if (!s.getFluidState().isEmpty() || s.getDestroySpeed(level, q) < 0 || level.getBlockEntity(q) != null || BaseLayout.inBuildBox(q, 1) || BaseLayout.inFarm(q))
				return false;
			// no water or lava right next to anything we dig
			for (Direction n : Direction.values())
				if (!level.getFluidState(q.relative(n)).isEmpty())
					return false;
		}
		// Every step needs ground to stand on.
		for (int i = 0; i < STEPS; i++) {
			BlockPos floor = p.boxes().get(i)[0].below();
			if (!level.getBlockState(floor).isCollisionShapeFullBlock(level, floor))
				return false;
		}
		// The room and the doorway: completely enclosed by full solid blocks.
		Set<BlockPos> closed = new HashSet<>(cells(p.boxes().get(STEPS)));
		closed.addAll(cells(p.boxes().get(STEPS + 1)));
		for (BlockPos q : closed)
			for (Direction n : Direction.values()) {
				BlockPos o = q.relative(n);
				if (interior.contains(o))
					continue;
				BlockState s = level.getBlockState(o);
				if (!s.isCollisionShapeFullBlock(level, o) || level.getBlockEntity(o) != null)
					return false;
			}
		return true;
	}

	// ------------------------------------------------------------------ digging

	/**
	 * Digs (or finishes) the shelter. With a shelter already recorded but no door, only places the
	 * door (when one is available).
	 */
	static void start() {
		LocalPlayer player = Minecraft.getInstance().player;
		problems.clear();
		finalMessage = "";
		success = false;
		doorFailed = false;
		retried.clear();
		epochSeen = Guardian.epoch();
		if (player == null) {
			finish("Not in a world.");
			return;
		}
		if (exists()) {
			// Only the door is missing.
			plan = null;
			fetchDoorThen(player, Stage.DOOR);
			return;
		}
		plan = plan();
		if (plan == null) {
			finish("Couldn't find a safe spot for a shelter in the base (it needs solid ground about 6 blocks deep, away from caves and water).");
			return;
		}
		boxes.clear();
		boxes.addAll(plan.boxes());
		fetchDoorThen(player, Stage.DIG);
	}

	/** Gets a wooden door from the base chests if one is stored and none is carried, then goes on with {@code next}. */
	private static void fetchDoorThen(LocalPlayer player, Stage next) {
		// A door (if none is carried) and a few torches (if the room will need lighting and none are carried).
		Map<Item, Integer> shopping = new java.util.LinkedHashMap<>();
		if (door(player) == null)
			for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
				if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.WOODEN_DOORS)) {
					shopping.put(e.getKey(), 1);
					break;
				}
		Level level = Minecraft.getInstance().level;
		if (MenuClicker.count(player, Items.TORCH) == 0 && BaseData.totals().getOrDefault(Items.TORCH, 0) > 0 && (level == null || !roomLit(level)))
			shopping.put(Items.TORCH, Math.min(8, BaseData.totals().get(Items.TORCH)));
		if (!shopping.isEmpty()) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive()) {
				afterFetch = next;
				stage = Stage.FETCH;
				return;
			}
		}
		begin(next);
	}

	private static Stage afterFetch = Stage.DIG;

	/** Enters a stage (DIG starts the first box; DOOR walks to the last step). */
	private static void begin(Stage next) {
		switch (next) {
			case DIG -> {
				stage = Stage.DIG;
				nextBox();
			}
			case DOOR -> startDoor();
			default -> stage = next;
		}
	}

	private static void nextBox() {
		box = boxes.poll();
		if (box == null) {
			Plan p = plan;
			if (p != null) {
				BaseData.setBurrow(p.min(), p.max(), p.door(), p.room(), p.dir());
				if (BaseData.mineStart() == null)
					BaseData.setMineStart(p.room(), p.dir()); // night mining starts from the room's back wall
			}
			startDoor();
			return;
		}
		baritone().getPathingBehavior().cancelEverything();
		ToolManager.prepareForArea(box[0], box[1]);
		baritone().getBuilderProcess().clearArea(box[0], box[1]);
		timer = 0;
	}

	/** Walks onto the last step to put the door in (skips to the torch when there's no door). */
	private static void startDoor() {
		LocalPlayer player = Minecraft.getInstance().player;
		BlockPos d = BaseData.burrowDoor();
		if (player == null || d == null || door(player) == null || hasDoor()) {
			startTorch();
			return;
		}
		// (test feedback: a loop of "Couldn't reach the shelter's doorway to put the door in"):
		// a doorway plugged with dirt or cobblestone on a night without a door (ENTER_SHUT) had no floor to
		// click; the plug comes out first.
		Level level = Minecraft.getInstance().level;
		if (level != null && (isPlug(level.getBlockState(d)) || isPlug(level.getBlockState(d.above())))) {
			ToolManager.prepareForArea(d, d.above());
			baritone().getBuilderProcess().clearArea(d, d.above());
			sub = -1;
			timer = 0;
			stage = Stage.DOOR;
			return;
		}
		BlockPos step = d.relative(BaseData.burrowDir().getOpposite());
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(step));
		sub = 0;
		timer = 0;
		stage = Stage.DOOR;
	}

	/** Blocks the doorway gets plugged with when there's no door (see ENTER_SHUT). */
	private static boolean isPlug(BlockState s) {
		return s.is(Blocks.DIRT) || s.is(Blocks.COBBLESTONE) || s.is(Blocks.COBBLED_DEEPSLATE) || s.is(Blocks.GRASS_BLOCK);
	}

	/** Puts a torch on the room floor if one is carried and the room isn't lit yet. */
	private static void startTorch() {
		LocalPlayer player = Minecraft.getInstance().player;
		BlockPos room = BaseData.burrowRoom();
		Level level = Minecraft.getInstance().level;
		if (player == null || room == null || level == null || MenuClicker.count(player, Items.TORCH) == 0 || roomLit(level)) {
			done();
			return;
		}
		BlockPos spot = room.relative(BaseData.burrowDir(), -1).relative(BaseData.burrowDir().getClockWise(), -1);
		if (!level.getBlockState(spot).isAir()) {
			done();
			return;
		}
		BlockPlacer.start(List.of(new MaterialReport.Pending(spot, Blocks.TORCH.defaultBlockState(), Items.TORCH)), "torch", true, false);
		stage = Stage.TORCH;
	}

	/** True if any block of the room has block light (a torch already there). */
	private static boolean roomLit(Level level) {
		BlockPos room = BaseData.burrowRoom();
		return room != null && level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, room) >= 8;
	}

	private static void done() {
		success = true;
		finish(plan != null ? "Dug a shelter at " + BlockPlacer.fmt(plan.room()) + (hasDoor() ? ", with a door." : " (no door yet; I'll block the doorway at night).")
				: hasDoor() ? "Put a door on the shelter." : "The shelter is ready.");
	}

	// ------------------------------------------------------------------ entering

	/** Walks into the shelter's room to spend the night there, then shuts it (see the class comment). */
	static void startEnter() {
		problems.clear();
		finalMessage = "";
		success = false;
		epochSeen = Guardian.epoch();
		BlockPos room = BaseData.burrowRoom();
		LocalPlayer player = Minecraft.getInstance().player;
		if (room == null || player == null) {
			finish("There's no shelter.");
			return;
		}
		if (inRoom(player)) {
			stage = Stage.ENTER_SHUT;
			sub = 0;
			return;
		}
		baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(room));
		timer = 0;
		stage = Stage.ENTER_WALK;
	}

	// ------------------------------------------------------------------ tick

	/** Stops at once. */
	static void cancel() {
		if (stage == Stage.FETCH)
			RestockTrip.cancel();
		if (stage == Stage.TORCH || stage == Stage.ENTER_SHUT)
			BlockPlacer.cancel();
		if (stage != Stage.DONE)
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
			case FETCH -> "Getting a door: " + RestockTrip.activity();
			case DIG -> "Digging a shelter for the night (" + boxes.size() + " parts left)";
			case DOOR -> "Putting a door on the shelter";
			case TORCH -> "Lighting the shelter";
			case ENTER_WALK -> "Going into the shelter for the night";
			case ENTER_SHUT -> "Shutting the shelter";
			case DONE -> finalMessage;
		};
	}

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
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			switch (stage) {
				case DIG -> {
					if (box != null)
						boxes.addFirst(box);
					nextBox();
					return;
				}
				case DOOR -> {
					startDoor();
					return;
				}
				case ENTER_WALK, ENTER_SHUT -> {
					startEnter();
					return;
				}
				default -> {
				}
			}
		}
		switch (stage) {
			case FETCH -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive())
					begin(afterFetch);
			}
			case DIG -> {
				timer++;
				if (baritone().getBuilderProcess().isActive() && timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (box != null) {
					boolean clear = true;
					for (BlockPos q : cells(box))
						if (!level.getBlockState(q).getCollisionShape(level, q).isEmpty())
							clear = false;
					if (!clear) {
						String key = box[0].toShortString();
						if (retried.add(key)) {
							boxes.addFirst(box);
						} else {
							finish("Couldn't dig the shelter at " + BlockPlacer.fmt(box[0]) + ".");
							return;
						}
					}
				}
				nextBox();
			}
			case DOOR -> doorTick(mc, player, level);
			case TORCH -> {
				BlockPlacer.tick();
				if (!BlockPlacer.isActive())
					done();
			}
			case ENTER_WALK -> {
				timer++;
				if (baritone().getCustomGoalProcess().isActive() && timer < 2400)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (!inRoom(player)) {
					finish("Couldn't get into the shelter.");
					return;
				}
				stage = Stage.ENTER_SHUT;
				sub = 0;
			}
			case ENTER_SHUT -> shutTick(mc, player, level);
			default -> {
			}
		}
	}

	/** DOOR: from the last step, aim at the doorway's floor and place the door (it faces into the room). */
	private static void doorTick(Minecraft mc, LocalPlayer player, Level level) {
		BlockPos d = BaseData.burrowDoor();
		Item item = door(player);
		if (d == null || item == null) {
			startTorch();
			return;
		}
		switch (sub) {
			case -1 -> {
				// Taking the doorway plug out, then the normal door step.
				if (baritone().getBuilderProcess().isActive() && ++timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (isPlug(level.getBlockState(d)) || isPlug(level.getBlockState(d.above()))) {
					problems.add("Couldn't clear the shelter's doorway to put the door in.");
					doorFailed = true;
					startTorch();
					return;
				}
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(d.relative(BaseData.burrowDir().getOpposite())));
				sub = 0;
				timer = 0;
			}
			case 0 -> {
				timer++;
				if (baritone().getCustomGoalProcess().isActive() && timer < 1200)
					return;
				baritone().getPathingBehavior().cancelEverything();
				click = floorHit(level, player, d);
				if (click == null) {
					problems.add("Couldn't reach the shelter's doorway to put the door in.");
					doorFailed = true;
					startTorch();
					return;
				}
				look.aim(player, click.getLocation());
				sub = 1;
			}
			case 1 -> {
				if (!look.step(player) || click == null)
					return;
				look.hold(player);
				if (UserActivity.screenOpen() || !MenuClicker.selectItem(player, item))
					return;
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, click);
				player.swing(InteractionHand.MAIN_HAND);
				sub = 2;
				timer = 0;
			}
			default -> {
				if (++timer < 6)
					return;
				if (!hasDoor()) {
					problems.add("The door didn't go in.");
					doorFailed = true;
				}
				startTorch();
			}
		}
	}

	/**
	 * ENTER_SHUT: close the door if it's open (or fill an empty doorway with two blocks of dirt or
	 * cobblestone), then light the room if it's dark.
	 */
	private static void shutTick(Minecraft mc, LocalPlayer player, Level level) {
		BlockPos d = BaseData.burrowDoor();
		if (d == null) {
			finish("There's no shelter.");
			return;
		}
		BlockState s = level.getBlockState(d);
		switch (sub) {
			case 0 -> {
				if (s.getBlock() instanceof DoorBlock) {
					if (!s.getValue(DoorBlock.OPEN)) {
						sub = 4; // closed already
						return;
					}
					click = BlockPlacer.visibleHit(level, player, d);
					if (click == null || player.getEyePosition().distanceTo(click.getLocation()) > 4.4) {
						finish("Couldn't reach the shelter door to close it.");
						return;
					}
					look.aim(player, click.getLocation());
					sub = 1;
				} else if (s.isAir() || s.canBeReplaced()) {
					Item fill = MenuClicker.count(player, Items.DIRT) >= 2 ? Items.DIRT : MenuClicker.count(player, Items.COBBLESTONE) >= 2 ? Items.COBBLESTONE : null;
					if (fill == null || !(fill instanceof BlockItem bi)) {
						problems.add("No door and nothing to block the shelter's doorway with.");
						sub = 4;
						return;
					}
					BlockState st = bi.getBlock().defaultBlockState();
					BlockPlacer.start(List.of(new MaterialReport.Pending(d.above(), st, fill), new MaterialReport.Pending(d, st, fill)), "block in the doorway", true, false);
					sub = 3;
				} else {
					sub = 4; // already blocked
				}
			}
			case 1 -> {
				if (!look.step(player) || click == null)
					return;
				look.hold(player);
				if (UserActivity.screenOpen())
					return;
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, click);
				player.swing(InteractionHand.MAIN_HAND);
				sub = 2;
				timer = 0;
			}
			case 2 -> {
				if (++timer >= 6)
					sub = 4;
			}
			case 3 -> {
				BlockPlacer.tick();
				if (!BlockPlacer.isActive())
					sub = 4;
			}
			default -> {
				if (!roomLit(level) && MenuClicker.count(player, Items.TORCH) > 0) {
					plan = null;
					startTorch();
					return;
				}
				success = true;
				finish("In the shelter for the night.");
			}
		}
	}

	// ------------------------------------------------------------------ helpers

	/** A wooden door carried, or null. */
	private static @Nullable Item door(LocalPlayer player) {
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++) {
			ItemStack st = player.getInventory().getItem(i);
			if (st.is(ItemTags.WOODEN_DOORS))
				return st.getItem();
		}
		return null;
	}

	/** A visible hit on the top face of the block under {@code pos} (the doorway's floor), within reach, or null. */
	private static @Nullable BlockHitResult floorHit(Level level, LocalPlayer player, BlockPos pos) {
		BlockPos floor = pos.below();
		Vec3 eye = player.getEyePosition();
		Vec3 target = new Vec3(pos.getX() + 0.5, pos.getY() + 0.001, pos.getZ() + 0.5);
		if (eye.distanceTo(target) > 4.4)
			return null;
		BlockHitResult hit = level.clip(new ClipContext(eye, target.add(0, -0.01, 0), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(floor) || hit.getDirection() != Direction.UP)
			return null;
		return hit;
	}

	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
	}

	/** The primary Baritone instance (the local player's). */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
