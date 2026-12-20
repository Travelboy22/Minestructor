package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Makes stripped logs (and stripped wood) the survival way: put the log down, use an axe on it,
 * break it again.
 *
 * <h2>Why</h2>
 * Feature request: "teach it to make stripped logs". A schematic with stripped logs used to end in
 * "I still need stripped oak logs": they can't be crafted, smelted or found, only made in the
 * world with an axe.
 *
 * <h2>How ({@link Stage})</h2>
 * <ol>
 *   <li><b>FETCH</b>: the plain logs from the base chests if they aren't carried.</li>
 *   <li><b>SPOT</b>: a row of up to 6 free spots on solid ground in the base, next to the chests and
 *       workstations ({@link BaseLayout#findSpot}), away from the schematic and farms.</li>
 * <li><b>PLACE</b>: the logs go down (from one spot beside the middle of the row, farthest first, sneaking, a
 *       legit click on a face it can see; {@link BlockPlacer} for any it couldn't, or when there's no such spot).</li>
 *   <li><b>STRIP</b>: for each log, walk within reach if needed, turn smoothly onto a visible face,
 *       hold the axe and right-click it ({@code useItemOn}), then check it turned stripped.</li>
 * <li><b>BREAK</b> by hand (walk within reach, smooth turn onto a visible face, axe, hold attack until it's
 *       gone) and <b>COLLECT</b> the drops; then the next row, until the count is made or the logs run out.</li>
 * </ol>
 * The project plans the plain logs and an axe for it ({@link ProjectController}).
 *
 * <h2>Porting notes</h2>
 * {@code MultiPlayerGameMode#useItemOn}; {@code ItemTags.AXES}; item ids "stripped_" + log id.
 */
final class StripJob {
	private enum Stage {
		FETCH, SPOT, GOSTAND, SELF, PLACE, WALK, AIM, USE, VERIFY, BREAK, COLLECT, DONE
	}

	private static Stage stage = Stage.DONE;
	/** Stripped item -> how many still to make. */
	private static final Map<Item, Integer> todo = new LinkedHashMap<>();
	private static @Nullable Item stripped, plain;
	private static final List<BlockPos> row = new ArrayList<>();
	/**
	 * (test feedback: "it left a line of logs not done, I think it got interrupted somewhere"; log: the project was
	 * paused while it was putting a row down): the row it has put down and not picked up yet, kept when the job is
	 * stopped (pause, night, a fight that ends the job). The next strip job finishes that row first (strips what's still
	 * plain, breaks and picks them all up) before putting down a new one.
	 */
	private static final List<BlockPos> onGround = new ArrayList<>();
	private static final Set<BlockPos> badSpots = new HashSet<>();
	private static int rowIndex, timer, made, startCount, epochSeen, confirm;
	private static boolean breakAimed;
	/** Tries at stripping the current log (a click that didn't take is tried again, up to 3 times). */
	private static int useTries = 0;
	private static @Nullable BlockHitResult hit;
	private static @Nullable DropCollector collector;
	private static final SmoothLook look = new SmoothLook();
	private static String finalMessage = "";

	private StripJob() {
	}

	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static String finalMessage() {
		return finalMessage;
	}

	/** The plain log or wood a stripped item is made from ("stripped_oak_log" -> oak log), or null. */
	static @Nullable Item plainFor(Item strippedItem) {
		String id = BuiltInRegistries.ITEM.getKey(strippedItem).getPath();
		if (!id.startsWith("stripped_"))
			return null;
		ResourceLocation rl = ResourceLocation.tryParse("minecraft:" + id.substring("stripped_".length()));
		Item out = rl == null ? null : BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
		return out instanceof BlockItem ? out : null;
	}

	/** Starts making these stripped items (stripped item -> count). */
	static void start(Map<Item, Integer> want) {
		todo.clear();
		for (Map.Entry<Item, Integer> e : want.entrySet())
			if (e.getValue() > 0 && plainFor(e.getKey()) != null)
				todo.put(e.getKey(), e.getValue());
		made = 0;
		badSpots.clear();
		finalMessage = "";
		java.util.Arrays.fill(stageTicks, 0); // A job that was cancelled doesn't add to the next one's timing
		epochSeen = Guardian.epoch();
		stage = todo.isEmpty() ? Stage.DONE : Stage.FETCH;
		nextItem();
		// A row left from a job that was stopped: that first.
		Level level = Minecraft.getInstance().level;
		LocalPlayer player = Minecraft.getInstance().player;
		if (stage != Stage.DONE && level != null && player != null && !onGround.isEmpty()) {
			List<BlockPos> left = new ArrayList<>();
			for (BlockPos q : onGround)
				if (level.isLoaded(q) && level.getBlockState(q).is(BlockTags.LOGS))
					left.add(q);
			if (left.isEmpty())
				onGround.clear();
			else {
				row.clear();
				row.addAll(left);
				rowIndex = 0;
				timer = 0;
				startCount = stripped != null ? MenuClicker.count(player, stripped) : 0;
				stage = Stage.WALK;
			}
		}
	}

	static void cancel() {
		if (stage == Stage.SELF)
			Minecraft.getInstance().options.keyShift.setDown(false);
		if (stage != Stage.DONE) {
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
			BlockPlacer.cancel();
			RestockTrip.cancel();
		}
		if (collector != null)
			collector.cancel();
		collector = null;
		stage = Stage.DONE;
	}

	/** Sidebar text. */
	static String activity() {
		String what = stripped != null ? MaterialReport.itemName(stripped).toLowerCase() : "stripped logs";
		int left = 0;
		for (int n : todo.values())
			left += n;
		return switch (stage) {
			case FETCH -> "Getting logs to strip";
			case SPOT, GOSTAND, SELF, PLACE -> "Putting logs down to strip (" + left + " to go)";
			case WALK, AIM, USE, VERIFY -> "Stripping logs into " + what + " (" + left + " to go)";
			case BREAK, COLLECT -> "Picking up the " + what;
			case DONE -> finalMessage;
		};
	}

	private static void nextItem() {
		stripped = null;
		plain = null;
		for (Map.Entry<Item, Integer> e : todo.entrySet())
			if (e.getValue() > 0) {
				stripped = e.getKey();
				plain = plainFor(e.getKey());
				return;
			}
	}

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
		if (Guardian.active()) {
			if (stage == Stage.SELF)
				mc.options.keyShift.setDown(false); // Not sneaking through a fight
			return;
		}
		if (epochSeen != Guardian.epoch()) {
			// After a fight: carry on from the stripping step (placed logs are still there).
			epochSeen = Guardian.epoch();
			BlockPlacer.cancel();
			mc.options.keyShift.setDown(false);
			if (stage == Stage.GOSTAND || stage == Stage.SELF || stage == Stage.PLACE || stage == Stage.WALK || stage == Stage.AIM || stage == Stage.USE || stage == Stage.VERIFY)
				stage = Stage.WALK;
		}
		stageTicks[stage.ordinal()]++;
		Item p = plain, s = stripped;
		if ((p == null || s == null) && stage != Stage.COLLECT && stage != Stage.BREAK) {
			finish("Made " + made + " stripped log" + (made == 1 ? "" : "s") + ".");
			return;
		}
		switch (stage) {
			case FETCH -> {
				int carried = MenuClicker.count(player, p);
				int want = Math.min(64, todo.getOrDefault(s, 0));
				if (carried >= Math.min(want, 6) || RestockTrip.isActive()) {
					if (RestockTrip.isActive()) {
						RestockTrip.tick();
						return;
					}
					stage = Stage.SPOT;
					return;
				}
				RestockTrip.start(RestockTrip.Source.BASE, Map.of(p, want - carried), 0);
				if (!RestockTrip.isActive())
					stage = Stage.SPOT; // nothing more in the chests: use what's carried
			}
			case SPOT -> {
				int carried = MenuClicker.count(player, p);
				if (carried == 0) {
					finish(made > 0 ? "Made " + made + " stripped logs; out of " + MaterialReport.itemName(p).toLowerCase() + "."
							: "No " + MaterialReport.itemName(p).toLowerCase() + " to strip.");
					return;
				}
				if (!hasAxe(player)) {
					finish("I need an axe to strip logs.");
					return;
				}
				int n = Math.min(6, Math.min(carried, todo.getOrDefault(s, 0)));
				// (test feedback: "it's leaving some of them unstripped"; log: "I need an axe to strip logs" in the
				// middle of a row): each log takes the axe twice (strip, break), so the row is only as long as the axe has
				// uses for. Once it's broken, the next row finds no axe and the project crafts a new one.
				n = Math.min(n, Math.max(1, axeUsesLeft(player) / 2));
				if (!pickRow(level, n)) {
					finish("Couldn't find a free spot in the base to strip logs.");
					return;
				}
				startCount = MenuClicker.count(player, s);
				useTries = 0;
				onGround.clear(); // Going down now; picked up at the end of the row
				onGround.addAll(row);
				// From one spot beside the middle of the row when there is one; the placer for the rest.
				selfStand = standBeside(level);
				if (selfStand != null) {
					selfLeft.clear();
					timer = 0;
					baritone().getPathingBehavior().cancelEverything();
					stage = Stage.GOSTAND;
					return;
				}
				placeByPlacer(row, p);
			}
			case GOSTAND -> {
				BlockPos st = selfStand;
				if (st == null) {
					placeByPlacer(row, p);
					return;
				}
				if (player.blockPosition().equals(st) && player.onGround()) {
					baritone().getPathingBehavior().cancelEverything();
					selfOrder.clear();
					selfOrder.addAll(row);
					// farthest first: a log already down would hide the ground under the ones behind it
					selfOrder.sort(java.util.Comparator.comparingDouble((BlockPos q) -> -q.distSqr(st)));
					selfIdx = 0;
					selfPhase = 0;
					timer = 0;
					stage = Stage.SELF;
					return;
				}
				if (!baritone().getCustomGoalProcess().isActive())
					baritone().getCustomGoalProcess().setGoalAndPath(new baritone.api.pathing.goals.GoalBlock(st));
				if (++timer > 300) { // 15 s and not there: the placer's own ways
					baritone().getPathingBehavior().cancelEverything();
					placeByPlacer(row, p);
				}
			}
			case SELF -> {
				if (selfIdx >= selfOrder.size()) {
					mc.options.keyShift.setDown(false);
					if (!selfLeft.isEmpty())
						placeByPlacer(selfLeft, p);
					else
						stage = Stage.PLACE; // nothing left for the placer: PLACE goes straight on to stripping
					return;
				}
				BlockPos q = selfOrder.get(selfIdx);
				if (selfPhase == 0) {
					if (level.getBlockState(q).is(BlockTags.LOGS)) {
						selfNext();
						return;
					}
					BlockHitResult h = level.getBlockState(q).canBeReplaced() && !player.getBoundingBox().intersects(new AABB(q.getX(), q.getY(), q.getZ(), q.getX() + 1, q.getY() + 1, q.getZ() + 1))
							? CleanupRunner.placeHitFor(level, player, q) : null;
					if (h == null) {
						selfLeft.add(q);
						selfNext();
						return;
					}
					hit = h;
					look.aim(player, h.getLocation());
					mc.options.keyShift.setDown(true); // sneak: a click on a chest or table under the row puts the log down, doesn't open it
					selfPhase = 1;
					timer = 0;
					return;
				}
				if (selfPhase == 1) {
					if (look.step(player) || ++timer > 40) {
						selfPhase = 2;
						timer = 0;
					}
					return;
				}
				look.hold(player);
				if (UserActivity.screenOpen())
					return;
				if (selfPhase == 2) {
					if (!BlockPlacer.selectItem(player, p)) {
						selfLeft.add(q);
						selfNext();
						return;
					}
					if (++timer < 2)
						return;
					BlockHitResult h = hit;
					if (h != null)
						mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, h);
					player.swing(InteractionHand.MAIN_HAND);
					selfPhase = 3;
					timer = 0;
					return;
				}
				if (++timer < 5) // the server's answer
					return;
				if (!level.getBlockState(q).is(BlockTags.LOGS)) {
					if (++selfTries < 2) {
						selfPhase = 0; // once more (a fresh hit from here)
						timer = 0;
						return;
					}
					selfLeft.add(q);
				}
				selfNext();
			}
			case PLACE -> {
				BlockPlacer.tick();
				if (BlockPlacer.isActive())
					return;
				row.removeIf(q -> !level.getBlockState(q).is(((BlockItem) p).getBlock()));
				if (row.isEmpty()) {
					badSpots.add(lastSpot);
					stage = Stage.SPOT; // nothing went down: another spot
					if (badSpots.size() > 4)
						finish("Couldn't put logs down to strip them.");
					return;
				}
				rowIndex = 0;
				stage = Stage.WALK;
			}
			case WALK -> {
				if (rowIndex >= row.size()) {
					startBreak(level);
					return;
				}
				BlockPos q = row.get(rowIndex);
				if (!level.getBlockState(q).is(((BlockItem) p).getBlock())) {
					rowIndex++; // already stripped (or gone)
					useTries = 0;
					return;
				}
				if (player.getEyePosition().distanceTo(Vec3.atCenterOf(q)) <= 4.0) {
					hit = BlockPlacer.visibleHit(level, player, q);
					if (hit != null) {
						baritone().getPathingBehavior().cancelEverything();
						look.aim(player, hit.getLocation());
						stage = Stage.AIM;
						timer = 0;
						return;
					}
					// No face of it in sight from here (the next log of the row in the way): closer, not skipped
					// (it used to be skipped and stayed plain).
					if (!baritone().getCustomGoalProcess().isActive())
						baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(q, 1));
				} else if (!baritone().getCustomGoalProcess().isActive())
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(q, 2));
				if (++timer > 400) {
					rowIndex++;
					useTries = 0;
					timer = 0;
				}
			}
			case AIM -> {
				if (look.step(player) || ++timer > 40) {
					stage = Stage.USE;
					timer = 0;
				}
			}
			case USE -> {
				BlockHitResult h = hit;
				if (h == null) {
					stage = Stage.WALK;
					return;
				}
				look.hold(player);
				if (UserActivity.screenOpen())
					return;
				if (!MenuClicker.selectMatching(player, st -> st.is(ItemTags.AXES))) {
					// The axe broke part way through the row: pick the row up (by hand); the plain ones come back as
					// plain logs and are stripped next time, with a new axe.
					startBreak(level);
					return;
				}
				if (++timer < 3)
					return;
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, h);
				player.swing(InteractionHand.MAIN_HAND);
				stage = Stage.VERIFY;
				timer = 0;
			}
			case VERIFY -> {
				if (++timer < 6)
					return;
				// Did it take? It used to move on either way, so a click that missed left a plain log in the row.
				BlockPos q = rowIndex < row.size() ? row.get(rowIndex) : null;
				if (q != null && level.getBlockState(q).is(((BlockItem) p).getBlock()) && ++useTries < 3) {
					stage = Stage.WALK; // the same log again: walk/aim/click
					timer = 0;
					return;
				}
				useTries = 0;
				rowIndex++;
				stage = Stage.WALK;
				timer = 0;
			}
			case BREAK -> {
				// (test feedback: "there were like 4 stripped logs and a few regular logs on top"): the row used to be
				// broken with Baritone's clearArea. Outside a build round, every kind of block the build is made of is on
				// Baritone's never-break list, and stripped logs aren't "natural" there, so Baritone skipped them
				// and said "done" in two seconds. They stayed standing, and the next row went down on top of them. Now the
				// row is broken by hand, like a player: walk within reach, turn onto a visible face, axe, hold attack.
				if (rowIndex >= row.size()) {
					baritone().getPathingBehavior().cancelEverything();
					BlockPos a = row.get(0), b = row.get(row.size() - 1);
					collector = new DropCollector(new AABB(Vec3.atLowerCornerOf(net.travelboy.minestructor.compat.Inv.min(a, b)), Vec3.atLowerCornerOf(net.travelboy.minestructor.compat.Inv.max(a, b)).add(1, 1, 1)).inflate(3, 2, 3),
							Set.of(s != null ? s : p, p), 200);
					stage = Stage.COLLECT;
					return;
				}
				BlockPos q = row.get(rowIndex);
				var here = level.getBlockState(q);
				boolean ours = (p != null && here.is(((BlockItem) p).getBlock())) || (s != null && s instanceof BlockItem sb && here.is(sb.getBlock()));
				if (!ours) {
					if (!here.isAir() || ++confirm >= 6) { // gone (once the server agrees), or something else there: leave it
						confirm = 0;
						nextToBreak();
					}
					return;
				}
				confirm = 0;
				if (++timer > 400) {
					nextToBreak(); // 20 s on one log: leave it
					return;
				}
				if (hit == null) {
					if (player.getEyePosition().distanceTo(Vec3.atCenterOf(q)) > 4.0) {
						if (!baritone().getCustomGoalProcess().isActive())
							baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(q, 2));
						return;
					}
					baritone().getPathingBehavior().cancelEverything();
					hit = BlockPlacer.visibleHit(level, player, q);
					if (hit == null) {
						nextToBreak();
						return;
					}
					look.aim(player, hit.getLocation());
					breakAimed = false;
					return;
				}
				if (!breakAimed) {
					if (!look.step(player) && timer < 80)
						return;
					breakAimed = true;
				}
				look.hold(player);
				if (UserActivity.screenOpen())
					return;
				MenuClicker.selectMatching(player, st -> st.is(ItemTags.AXES)); // With the axe if there still is one, else by hand
				mc.gameMode.continueDestroyBlock(q, hit.getDirection());
				player.swing(InteractionHand.MAIN_HAND);
			}
			case COLLECT -> {
				if (collector != null && !collector.tick())
					return;
				collector = null;
				onGround.clear(); // The row is picked up
				Item st = stripped;
				if (st != null) {
					int got = Math.max(0, MenuClicker.count(player, st) - startCount);
					made += got;
					todo.merge(st, -got, Integer::sum);
					if (got == 0)
						badSpots.add(lastSpot);
				}
				if (badSpots.size() > 4) {
					finish("Stripping isn't working here (made " + made + ").");
					return;
				}
				nextItem();
				stage = stripped == null ? Stage.DONE : Stage.FETCH;
				if (stripped == null) // Through finish(), so the normal end logs its timing too (it only did on early ends)
					finish("Made " + made + " stripped log" + (made == 1 ? "" : "s") + ".");
			}
			default -> {
			}
		}
	}


	/** Where it stands to put the row down itself (beside the row's middle), and the order and state of that. */
	private static @Nullable BlockPos selfStand;
	private static final List<BlockPos> selfOrder = new ArrayList<>(), selfLeft = new ArrayList<>();
	private static int selfIdx, selfPhase, selfTries;

	private static void selfNext() {
		Minecraft.getInstance().options.keyShift.setDown(false);
		selfIdx++;
		selfPhase = 0;
		selfTries = 0;
		timer = 0;
	}

	/** The row (or what's left of it) by the placer, as it used to. */
	private static void placeByPlacer(List<BlockPos> cells, Item p) {
		List<MaterialReport.Pending> logs = new ArrayList<>();
		for (BlockPos q : cells)
			logs.add(new MaterialReport.Pending(q, ((BlockItem) p).getBlock().defaultBlockState(), p));
		BlockPlacer.start(logs, "log to strip", false, false);
		stage = Stage.PLACE;
	}

	/**
	 * (log watch: "strip job: Made 44 (... PLACE 108s ... BREAK 82s ...)": putting the logs down was the biggest
	 * part, 2.5 s a log, the placer walking to a new spot for each one, WALKING 12-48 ticks of every 26-73): a spot beside
	 * the middle of the row (one block to the side, feet and head free, solid ground) from which every log of the row is in
	 * reach; null if there's none.
	 */
	private static @Nullable BlockPos standBeside(Level level) {
		if (row.size() < 2)
			return null;
		BlockPos a = row.get(0), b = row.get(1);
		Direction along = b.getX() != a.getX() ? Direction.EAST : Direction.SOUTH; // only the row's axis matters here
		for (int mi : new int[] { row.size() / 2, (row.size() - 1) / 2 })
			for (Direction side : new Direction[] { along.getClockWise(), along.getCounterClockWise() }) {
				BlockPos c = row.get(mi).relative(side);
				if (row.contains(c))
					continue;
				if (level.getBlockState(c).getCollisionShape(level, c).isEmpty() && level.getBlockState(c.above()).getCollisionShape(level, c.above()).isEmpty()
						&& level.getBlockState(c.below()).isFaceSturdy(level, c.below(), Direction.UP) && level.getFluidState(c).isEmpty()
						&& !BaseLayout.inBuildBox(c, 1) && !BaseLayout.inFarm(c.below()))
					return c.immutable();
			}
		return null;
	}

	private static BlockPos lastSpot = BlockPos.ZERO;

	/** A row of up to {@code n} free spots on solid ground, starting at a free base spot. */
	private static boolean pickRow(Level level, int n) {
		row.clear();
		BlockPos start = null;
		// The first spot has to pass the same test as the rest (it could be the top of a log left from before).
		for (int tries = 0; tries < 8 && start == null; tries++) {
			BlockPos c = BaseLayout.findSpot(BaseLayout.surfaceClusterCenter(), false, badSpots);
			if (c == null)
				return false;
			if (spotOk(level, c))
				start = c;
			else
				badSpots.add(c.immutable());
		}
		if (start == null)
			return false;
		lastSpot = start;
		Direction best = Direction.NORTH;
		int bestLen = 0;
		for (Direction d : Direction.Plane.HORIZONTAL) {
			int len = 0;
			while (len < n && spotOk(level, start.relative(d, len)))
				len++;
			if (len > bestLen) {
				bestLen = len;
				best = d;
			}
		}
		for (int k = 0; k < Math.max(1, bestLen); k++)
			row.add(start.relative(best, k).immutable());
		return true;
	}

	private static boolean spotOk(Level level, BlockPos q) {
		return level.getBlockState(q).isAir() && level.getBlockState(q.above()).isAir() && level.getBlockState(q.below()).isFaceSturdy(level, q.below(), Direction.UP)
				&& !level.getBlockState(q.below()).is(BlockTags.LOGS) // Not on top of logs (a row that wasn't picked up)
				&& !BaseLayout.inBuildBox(q, 2) && !BaseLayout.inFarm(q) && !BaseLayout.inFarm(q.below()) && !badSpots.contains(q);
	}

	/** Breaks the row (the stripped logs and any left plain) by hand, one log at a time. */
	private static void startBreak(Level level) {
		baritone().getPathingBehavior().cancelEverything();
		rowIndex = 0;
		timer = 0;
		confirm = 0;
		hit = null;
		breakAimed = false;
		stage = Stage.BREAK;
	}

	private static void nextToBreak() {
		rowIndex++;
		timer = 0;
		hit = null;
		breakAimed = false;
	}

	/** Uses left in the best axe carried (0: none). */
	private static int axeUsesLeft(LocalPlayer player) {
		var inv = player.getInventory();
		int best = 0;
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++) {
			var st = inv.getItem(i);
			if (st.is(ItemTags.AXES))
				best = Math.max(best, st.isDamageableItem() ? st.getMaxDamage() - st.getDamageValue() : 1000);
		}
		return best;
	}

	private static boolean hasAxe(LocalPlayer player) {
		var inv = player.getInventory();
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(ItemTags.AXES))
				return true;
		return false;
	}

	private static void finish(String msg) {
		finalMessage = msg;
		// (log watch: strip jobs took ~6 minutes per 64 logs, about every 25 minutes): where the time went, per stage.
		StringBuilder t = new StringBuilder();
		for (Stage st : Stage.values())
			if (stageTicks[st.ordinal()] > 0)
				t.append(st).append(' ').append(stageTicks[st.ordinal()] / 20).append("s ");
		Journal.log("project", "strip job: {} ({}made {})", msg, t, made);
		java.util.Arrays.fill(stageTicks, 0);
		cancel();
	}

	/** Ticks spent in each stage this job. */
	private static final int[] stageTicks = new int[Stage.values().length];

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
