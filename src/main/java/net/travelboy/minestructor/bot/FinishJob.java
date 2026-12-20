package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Turns dirt into the paths and farmland a schematic wants: right-click with a shovel (path) or a
 * hoe (farmland), like a player.
 *
 * <h2>Why</h2>
 * Feature request: paths and farmland can't be placed as blocks, so the bot "should put dirt, and
 * when it's ready turn it into paths with a shovel, in patches of connected pathways; farmland too,
 * once the conditions are right." {@link PlacementReader} has dirt placed there by the regular
 * build, then lists the dirt that still needs finishing ({@link MaterialReport#toFinish}). This job
 * finishes it.
 *
 * <h2>How</h2>
 * <ol>
 *   <li><b>Patches</b>: the targets are split into connected patches (touching sideways or
 *       diagonally, up to 1 block up or down). They're done one patch at a time, nearest patch
 *       first, and inside a patch always the nearest next spot, so a path is laid in one go.</li>
 *   <li><b>Conditions</b>: the block must be dirt-like with air above (a path or farmland needs
 *       that). Farmland also needs water within 4 blocks, or it would dry out again. A spot that
 *       isn't ready is skipped for now; a later round tries again.</li>
 *   <li><b>Click</b>: walk within reach, find a visible point on the block's top face (the ray goes
 *       into the block, the FarmJob lesson), turn smoothly onto it, and use the shovel or hoe on it.
 *       Then check it changed.</li>
 * </ol>
 * No shovel or hoe carried: the job ends and says which tool is missing. The project plans one (see
 * {@link ProjectController}).
 *
 * <h2>Porting notes</h2>
 * {@code MultiPlayerGameMode#useItemOn} with a top-face {@code BlockHitResult};
 * {@code ItemTags.SHOVELS/HOES}.
 */
final class FinishJob {
	private enum Step {
		PICK, WALK, AIM, USE, VERIFY
	}

	private static boolean active = false;
	private static final Deque<MaterialReport.Pending> queue = new ArrayDeque<>();
	private static MaterialReport.@Nullable Pending current;
	private static @Nullable BlockHitResult hit;
	private static Step step = Step.PICK;
	private static int timer, done, skipped;
	private static final SmoothLook look = new SmoothLook();
	private static final List<String> problems = new ArrayList<>();
	private static int epochSeen;

	private FinishJob() {
	}

	static boolean isActive() {
		return active;
	}

	/** Blocks finished by the last run. */
	static int doneCount() {
		return done;
	}

	static List<String> problems() {
		return problems;
	}

	/** Starts finishing these spots (path or farmland), patch by patch (see the class comment). */
	static void start(List<MaterialReport.Pending> targets) {
		LocalPlayer player = Minecraft.getInstance().player;
		queue.clear();
		problems.clear();
		done = skipped = 0;
		current = null;
		step = Step.PICK;
		epochSeen = Guardian.epoch();
		if (player == null || targets.isEmpty()) {
			active = false;
			return;
		}
		// Connected patches, nearest patch first; inside a patch a nearest-neighbour walk.
		List<MaterialReport.Pending> left = new ArrayList<>(targets);
		BlockPos from = player.blockPosition();
		while (!left.isEmpty()) {
			MaterialReport.Pending seed = left.get(0);
			for (MaterialReport.Pending p : left)
				if (p.pos().distSqr(from) < seed.pos().distSqr(from))
					seed = p;
			List<MaterialReport.Pending> patch = new ArrayList<>();
			Deque<MaterialReport.Pending> open = new ArrayDeque<>(List.of(seed));
			Set<BlockPos> seen = new HashSet<>(List.of(seed.pos()));
			left.remove(seed);
			while (!open.isEmpty()) {
				MaterialReport.Pending p = open.poll();
				patch.add(p);
				for (var it = left.iterator(); it.hasNext();) {
					MaterialReport.Pending q = it.next();
					BlockPos d = q.pos().subtract(p.pos());
					if (Math.abs(d.getX()) <= 1 && Math.abs(d.getZ()) <= 1 && Math.abs(d.getY()) <= 1 && seen.add(q.pos())) {
						open.add(q);
						it.remove();
					}
				}
			}
			// Nearest-neighbour order inside the patch.
			BlockPos at = seed.pos();
			while (!patch.isEmpty()) {
				MaterialReport.Pending next = patch.get(0);
				for (MaterialReport.Pending p : patch)
					if (p.pos().distSqr(at) < next.pos().distSqr(at))
						next = p;
				patch.remove(next);
				queue.add(next);
				at = next.pos();
			}
			from = at;
		}
		active = true;
	}

	/** Stops at once. */
	static void cancel() {
		if (active)
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		active = false;
		queue.clear();
		current = null;
	}

	/** Sidebar text. */
	static String activity() {
		MaterialReport.Pending c = current;
		String what = c != null && c.state().is(Blocks.FARMLAND) ? "Tilling farmland" : "Making paths";
		return what + " (" + done + " done, " + queue.size() + " to go)";
	}

	/** One tick. Waits while {@link Guardian} fights; after a fight the current spot starts over. */
	static void tick() {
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
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			if (current != null)
				queue.addFirst(current);
			current = null;
			step = Step.PICK;
		}
		switch (step) {
			case PICK -> {
				current = queue.poll();
				MaterialReport.Pending c = current;
				if (c == null) {
					finishRun();
					return;
				}
				String why = notReady(level, c);
				if (why != null) {
					skipped++;
					if (why.startsWith("needs water") && problems.size() < 3)
						problems.add("Farmland at " + BlockPlacer.fmt(c.pos()) + " " + why);
					return;
				}
				boolean farmland = c.state().is(Blocks.FARMLAND);
				if (!hasTool(player, farmland)) {
					problems.add("I need a " + (farmland ? "hoe" : "shovel") + " to make " + (farmland ? "the farmland" : "the paths") + ".");
					finishRun();
					return;
				}
				if (reach(player, c.pos())) {
					startAim(player, level);
				} else {
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(c.pos(), 2));
					step = Step.WALK;
					timer = 0;
				}
			}
			case WALK -> {
				MaterialReport.Pending c = current;
				if (c == null) {
					step = Step.PICK;
					return;
				}
				if (reach(player, c.pos()) && player.onGround()) {
					baritone().getPathingBehavior().cancelEverything();
					startAim(player, level);
					return;
				}
				if (baritone().getCustomGoalProcess().isActive() && ++timer < 600)
					return;
				baritone().getPathingBehavior().cancelEverything();
				if (reach(player, c.pos())) {
					startAim(player, level);
				} else {
					skipped++;
					step = Step.PICK;
				}
			}
			case AIM -> {
				if (look.step(player) && (player.getDeltaMovement().horizontalDistanceSqr() < 0.0004 || ++timer > 40)) {
					step = Step.USE;
					timer = 0;
				}
			}
			case USE -> {
				MaterialReport.Pending c = current;
				BlockHitResult h = hit;
				if (c == null || h == null) {
					step = Step.PICK;
					return;
				}
				look.hold(player);
				if (UserActivity.screenOpen())
					return;
				boolean farmland = c.state().is(Blocks.FARMLAND);
				if (!MenuClicker.selectMatching(player, st -> st.is(farmland ? ItemTags.HOES : ItemTags.SHOVELS)))
					return;
				if (++timer < 3)
					return; // let the server see the final rotation first
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, h);
				player.swing(InteractionHand.MAIN_HAND);
				step = Step.VERIFY;
				timer = 0;
			}
			case VERIFY -> {
				MaterialReport.Pending c = current;
				if (++timer < 5 || c == null)
					return;
				if (level.getBlockState(c.pos()).is(c.state().getBlock()))
					done++;
				else
					skipped++;
				step = Step.PICK;
			}
		}
	}

	/** Why a spot can't be finished right now (null = ready). */
	private static @Nullable String notReady(Level level, MaterialReport.Pending c) {
		if (level.getBlockState(c.pos()).is(c.state().getBlock()))
			return "done";
		if (!NonSurvival.dirtLike(level.getBlockState(c.pos())))
			return "isn't dirt yet";
		if (!level.getBlockState(c.pos().above()).isAir())
			return "has something on top";
		if (c.state().is(Blocks.FARMLAND) && !NonSurvival.waterNear(level, null, c.pos()))
			return "needs water within 4 blocks first";
		return null;
	}

	/** Looks for a visible point on the top face (ray into the block) and starts the turn; skips the spot if none. */
	private static void startAim(LocalPlayer player, Level level) {
		MaterialReport.Pending c = current;
		if (c == null) {
			step = Step.PICK;
			return;
		}
		Vec3 eye = player.getEyePosition();
		hit = null;
		for (double[] o : new double[][] { { 0.5, 0.5 }, { 0.25, 0.25 }, { 0.75, 0.25 }, { 0.25, 0.75 }, { 0.75, 0.75 } }) {
			Vec3 target = new Vec3(c.pos().getX() + o[0], c.pos().getY() + 0.8, c.pos().getZ() + o[1]);
			BlockHitResult seen = level.clip(new ClipContext(eye, target, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (seen.getType() == HitResult.Type.BLOCK && seen.getBlockPos().equals(c.pos()) && seen.getDirection() == Direction.UP
					&& eye.distanceTo(seen.getLocation()) <= 4.3) {
				hit = seen;
				break;
			}
		}
		if (hit == null) {
			skipped++;
			step = Step.PICK;
			return;
		}
		look.aim(player, hit.getLocation());
		step = Step.AIM;
		timer = 0;
	}

	/** True when the top of the block is within reach of the eyes. */
	private static boolean reach(LocalPlayer player, BlockPos p) {
		return player.getEyePosition().distanceTo(new Vec3(p.getX() + 0.5, p.getY() + 1.0, p.getZ() + 0.5)) <= 4.2;
	}

	/** True if a shovel (or, for farmland, a hoe) is carried. */
	private static boolean hasTool(LocalPlayer player, boolean hoe) {
		var inv = player.getInventory();
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(hoe ? ItemTags.HOES : ItemTags.SHOVELS))
				return true;
		return false;
	}

	private static void finishRun() {
		active = false;
		current = null;
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
