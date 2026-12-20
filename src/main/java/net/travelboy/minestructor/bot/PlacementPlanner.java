package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CakeBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DiodeBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Works out how to place a block in an exact orientation: which neighbouring face to click, where
 * on that face, which way to look, and where to stand.
 *
 * <h2>Why simulate instead of hard-coding rules</h2>
 * The orientation of most blocks is decided by the click: stairs use the clicked face and hit
 * height plus the player's facing, logs use the clicked face's axis, torches pick wall vs floor,
 * doors pick the hinge from where you click, beds and doors need room for their other half. Rather
 * than re-implement each block, the planner asks the game's own placement code
 * ({@link PlacementSim#predict}, which runs the item's {@code getPlacementState}) "if I clicked
 * here, looking this way, what would appear?" and keeps only clicks that produce exactly the state
 * the schematic wants. This automatically supports modded blocks that follow vanilla patterns.
 *
 * <h2>Algorithm ({@link #plan})</h2>
 * <ol>
 *   <li>Enumerate candidate clicks ({@link #clicks}): every face of a solid, non-interactive
 *       neighbour touching the target, at a 3x3 grid of points (offsets -0.3/0/+0.3).</li>
 *   <li>Filter to clicks that CAN produce the wanted state for some facing (4 yaws x 3 pitches).
 *       This prunes the search cheaply before considering stand positions.</li>
 *   <li>Enumerate stand spots ({@link #spots}) in a 9x9x6 box around the target: two passable
 *       blocks for feet/head, on sturdy ground or on top of a dirt pillar up to
 *       {@link BotConfig#maxScaffoldHeight}. Spots inside the finished build cost extra (+6) since
 *       standing there may later be impossible.</li>
 *   <li>For each spot, each working click within {@link #REACH}: compute the exact look rotation
 *       from that eye to the hit point, re-run the simulation with THAT rotation (legit: looking
 *       straight at the point must give the right block), and require line of sight to that exact
 *       face ({@link #lineOfSight}). Keep the cheapest click per spot.</li>
 *   <li>The point the ray really lands on (it can differ from the grid point on a stair or slab
 * neighbour) must give the right block too.</li>
 *   <li>Score = eye distance + scaffold height x weight (+6 in-build) + {@link #robustnessCost}: a
 *       facing that doesn't survive 12 degrees of yaw drift either way costs +2 (6 degrees) or +8,
 *       and a stair/slab/trapdoor half that flips if the hit moves 0.07 up or down costs +8, so the
 *       bot stands where nothing can come out turned or upside down; return the best six.
 *       Stairs, slabs and trapdoors get a finer 6x6 grid of click points that keeps off the middle
 *       line of side faces (the bottom/top boundary).</li>
 * </ol>
 * The player's rotation is temporarily changed during simulation (the item code reads it) and is
 * always restored in a {@code finally} block, so this never visibly moves the camera.
 *
 * <h2>Porting notes</h2>
 * Depends on {@code BlockPlaceContext}, {@code BlockItem#updatePlacementContext},
 * {@code BlockState#canSurvive}, {@code isFaceSturdy}, {@code getCollisionShape},
 * {@code Level#clip}, block property constants in {@code BlockStateProperties}, and Litematica's
 * {@code WorldSchematic} (the "finished build" world). The list in {@link #isSelfCorrecting} may
 * need new entries when Mojang adds blockstate properties that the world fixes up by itself.
 */
public final class PlacementPlanner {
	/**
	 * Maximum eye-to-hit distance used for planning. Vanilla survival reach is 4.5 blocks; 4.3 leaves
	 * a margin for the player not stopping exactly on the planned spot.
	 */
	public static final double REACH = 4.3;
	/** Click-point offsets on a face (a 3x3 grid), so top/bottom halves and hinge sides can be chosen. */
	private static final double[] OFFSETS = {0.0, -0.3, 0.3};
	/**
	 * Finer click points for blocks whose half comes from the hit height (stairs, slabs,
	 * trapdoors). They never sit on the middle line of a side face (hit y exactly .5 is the boundary
	 * between bottom and top half, where the slightest drift flips the result).
	 */
	private static final double[] FINE_OFFSETS = {-0.4, -0.27, -0.14, 0.14, 0.27, 0.4};
	/** Yaw margins (degrees) a facing must survive: ideal, and the least that's still accepted cheaply. */
	private static final float YAW_MARGIN_GOOD = 12f, YAW_MARGIN_OK = 6f;
	/** How far (blocks) the hit point may drift on a side face without flipping a stair or slab's half. */
	private static final double HIT_DRIFT = 0.07;

	/** One way to click: on {@code face} of {@code clickPos}, at {@code hit}. */
	public record Click(BlockPos clickPos, Direction face, Vec3 hit) {
	}

	/**
	 * A complete plan: get to {@code stand} (the feet block, for pathing; on a {@code scaffoldHeight}
	 * tall pillar if > 0), then to the exact point {@code standAt} in it (it can be off the
	 * block centre, and its height is the real floor: a slab, a stair step, a carpet...), crouch if
	 * {@code sneak}, look at {@code yaw}/{@code pitch} (straight at {@code click.hit}) and right-click.
	 * {@code natural} and {@code lineOfSight} are always true for plans this class returns.
	 */
	public record Plan(BlockPos stand, int scaffoldHeight, Click click, float yaw, float pitch, boolean natural, boolean lineOfSight, Vec3 standAt, boolean sneak,
			@Nullable Zone zone, int sneakRule) {
		/** The click may be made either way (as before). */
		public static final int SNEAK_ANY = 0;
		/** The click must be made sneaking (a chest: so it joins only the partner it's clicked against). */
		public static final int SNEAK_MUST = 1;
		/** The click must be made standing (a chest half joining its partner on its own; never on a block that opens). */
		public static final int SNEAK_NEVER = 2;

		public Plan(BlockPos stand, int scaffoldHeight, Click click, float yaw, float pitch, boolean natural, boolean lineOfSight, Vec3 standAt, boolean sneak,
				@Nullable Zone zone) {
			this(stand, scaffoldHeight, click, yaw, pitch, natural, lineOfSight, standAt, sneak, zone, SNEAK_ANY);
		}

		/** The same plan with its zone of correctness (and the safe point in it as {@code standAt}). */
		Plan withZone(Zone z, Vec3 safe) {
			return new Plan(stand, scaffoldHeight, click, yaw, pitch, natural, lineOfSight, safe, sneak, z, sneakRule);
		}

		/** The sneak state the click is to be checked with (null: whatever the player's is). */
		@Nullable
		Boolean forcedSneak() {
			return sneakRule == SNEAK_MUST ? Boolean.TRUE : sneakRule == SNEAK_NEVER ? Boolean.FALSE : null;
		}

		/** True if the plan needs the exact spot or a crouch (Baritone only gets near the block centre). */
		public boolean needsPositioning() {
			return sneak || Math.abs(standAt.x - (stand.getX() + 0.5)) > 0.06 || Math.abs(standAt.z - (stand.getZ() + 0.5)) > 0.06;
		}
	}

	/** A place to stand: feet position, dirt pillar height needed (0 = on the ground), and whether it's inside the build. */
	private record Spot(BlockPos feet, int scaffoldHeight, boolean inBuild) {
	}

	/**
	 * An exact standing point (feet on the real floor height) and whether the player fits there
	 * standing and/or crouching.
	 */
	private record FineSpot(Vec3 feet, BlockPos cell, boolean inBuild, boolean canStand, boolean canCrouch) {
	}

	/** Eye heights and body heights, standing and crouching (vanilla player). */
	static final double STAND_EYE = 1.62, CROUCH_EYE = 1.27, STAND_HEIGHT = 1.8, CROUCH_HEIGHT = 1.5;
	/** Offsets from the block centre tried for exact standing points. */
	private static final double[] SUB = {0.0, -0.25, 0.25};
	/** Ray casts the exhaustive search may spend on one block (keeps a tick from stalling). */
	private static final int FINE_CLIP_BUDGET = 9000;

	private PlacementPlanner() {
	}

	/**
	 * Finds plans to place {@code want} at {@code target} with {@code item}, best first (at most 6).
	 * <p>
	 * Two passes (feature request: "consider every possible angle, every way of shifting, placing
	 * while sneaking, standing on top of a stair or a half slab next to it, above, below, upside down,
	 * where the player has to be and how to get there"):
	 * <ol>
	 *   <li><b>Quick</b>: block centres on whole-block floors (or a dirt pillar), standing.</li>
	 *   <li><b>Exhaustive</b>, when the quick pass found nothing or only plans that are borderline
	 *       (could flip with a little drift): every floor the player can really stand on around the
	 *       target, including slabs, stair steps (front and back), carpets, snow layers, farmland, path
	 *       blocks, chests (the top of each collision box at that spot), at the centre and 0.25 off it
	 *       on each side, standing and crouching (eye 1.62 / 1.27, room for 1.8 / 1.5), and, crouched
	 *       only, also clicking faces of blocks that would otherwise open or toggle (chests, tables,
	 *       doors, trapdoors, fence gates...: vanilla places against those while sneaking). The player's
	 *       body must fit there exactly ({@code Level#noCollision}) and rest on something, and must not
	 *       overlap the block being placed (the game refuses to place into the player).</li>
	 * </ol>
	 * Every candidate goes through the same legit checks: the game's own placement code with the exact
	 * look, the face visible from that eye, the real ray landing point, and the drift checks of
	 * {@link #robustnessCost}. Small extra costs prefer simple plans (crouching +0.5, off-centre +0.3).
	 *
	 * @param avoid             positions the player must not stand in (e.g. a bed's other half)
	 * @param scaffoldAvailable dirt blocks available for a pillar (0 = ground spots only)
	 * @param scaffoldWeight    cost per pillar block (higher when access stairs exist, so stairs win)
	 * @return an empty list if the item isn't a block item, the state can't survive there, or no
	 *         legit click exists from any reachable spot
	 */
	public static List<Plan> plan(Level level, LocalPlayer player, BlockPos target, BlockState want, Item item, Set<BlockPos> avoid, int scaffoldAvailable,
			double scaffoldWeight) {
		List<Plan> out = new ArrayList<>();
		if (!(item instanceof BlockItem blockItem))
			return out;
		if (!want.canSurvive(level, target))
			return out;
		ItemStack stack = new ItemStack(item);
		// A chest is checked for the click as it will really be made: sneaking (the placer crouches for it), so it
		// joins only a partner it's clicked against; a half whose partner is already there and can't be joined that way gets
		// a second go standing, on a face that doesn't open (it then joins the partner beside it by itself).
		want = ChestPairs.planningWant(level, target, want);
		boolean chest = ChestPairs.isChest(want);
		boolean noSneak = false;
		Boolean keepForced = PlacementSim.forcedSneak;
		if (chest)
			PlacementSim.forcedSneak = Boolean.TRUE;

		float origYaw = player.getYRot(), origPitch = player.getXRot();
		try {
			// 1) Which clicks can produce the wanted state at all (some rotation)? Faces of blocks that
			//    would open when clicked are kept apart: they only work while crouching.
			boolean fine = halfFromHit(want);
			List<Click> working = new ArrayList<>();
			List<Click> crouchOnly = new ArrayList<>();
			for (Click click : clicks(level, target, fine, true, want)) {
				if (!canProduce(level, player, blockItem, stack, click, target, want))
					continue;
				if (isInteractive(level.getBlockState(click.clickPos())))
					crouchOnly.add(click);
				else
					working.add(click);
			}
			if (working.isEmpty() && crouchOnly.isEmpty() && ChestPairs.isHalf(want)) {
				// (b) standing, the partner beside it already: any click on a face that doesn't open.
				PlacementSim.forcedSneak = Boolean.FALSE;
				for (Click click : clicks(level, target, fine, true, want))
					if (!isInteractive(level.getBlockState(click.clickPos())) && canProduce(level, player, blockItem, stack, click, target, want))
						working.add(click);
				noSneak = !working.isEmpty();
				if (!noSneak)
					PlacementSim.forcedSneak = Boolean.TRUE;
			}
			if (working.isEmpty() && crouchOnly.isEmpty()) {
				lastDiag = "no face around it can give that block at all (" + clicks(level, target, fine, true, want).size() + " click points tried)";
				return out;
			}
			int rule = !chest ? Plan.SNEAK_ANY : noSneak ? Plan.SNEAK_NEVER : Plan.SNEAK_MUST;

			record Scored(Plan plan, double score, boolean robust) {
			}
			List<Scored> scored = new ArrayList<>();
			// Torches, flowers and the like have no hitbox: the player may stand right in their space
			// (a mine torch at the bot's feet sent it walking elsewhere, and Baritone put dirt down
			// to stand on, which the torch then went on, and the next dig broke).
			boolean standInside = want.getCollisionShape(level, target).isEmpty();

			// 2) Quick pass: block centres, standing.
			if (!working.isEmpty())
				for (Spot spot : spots(level, target, avoid, standInside)) {
					if (spot.scaffoldHeight() > scaffoldAvailable)
						continue;
					Vec3 feet = new Vec3(spot.feet().getX() + 0.5, spot.feet().getY(), spot.feet().getZ() + 0.5);
					Vec3 eye = feet.add(0, STAND_EYE, 0);
					double base = spot.scaffoldHeight() * scaffoldWeight + (spot.inBuild() ? 6 : 0);
					Candidate c = bestFrom(level, player, blockItem, stack, target, want, eye, working, base, null);
					if (c != null)
						scored.add(new Scored(new Plan(spot.feet(), spot.scaffoldHeight(), c.click(), c.look()[0], c.look()[1], true, true, feet, false, null, rule), c.score(),
								c.robust()));
				}

			// 3) Exhaustive pass when nothing (or nothing drift-proof) turned up.
			boolean anyRobust = false;
			for (Scored sc : scored)
				anyRobust |= sc.robust();
			if (!anyRobust) {
				int[] budget = {FINE_CLIP_BUDGET};
				// The six best scores so far (max-heap: peek = the sixth best), for pruning.
				java.util.PriorityQueue<Double> top = new java.util.PriorityQueue<>(Comparator.reverseOrder());
				for (Scored sc : scored) {
					top.add(sc.score());
					if (top.size() > 6)
						top.poll();
				}
				List<Click> all = new ArrayList<>(working);
				all.addAll(crouchOnly);
				Vec3 center = Vec3.atCenterOf(target);
				List<FineSpot> fineSpots = fineSpots(level, player, target, want, avoid, standInside);
				fineSpots.sort(Comparator.comparingDouble(fs -> fs.feet().add(0, STAND_EYE, 0).distanceTo(center)));
				for (FineSpot fs : fineSpots) {
					if (budget[0] <= 0)
						break;
					// Can't beat the sixth best plan so far even with a click right at the target: skip.
					if (top.size() >= 6 && fs.feet().add(0, CROUCH_EYE, 0).distanceTo(center) - 0.9 + (fs.inBuild() ? 6 : 0) >= top.peek())
						continue;
					// ("way too much shimmying"): spots that need an exact position or a crouch cost more.
					double off = Math.abs(fs.feet().x - (fs.cell().getX() + 0.5)) + Math.abs(fs.feet().z - (fs.cell().getZ() + 0.5)) > 0.01 ? 1.0 : 0;
					double base = (fs.inBuild() ? 6 : 0) + off;
					Candidate best = null;
					boolean crouched = false;
					if (fs.canStand() && !working.isEmpty())
						best = bestFrom(level, player, blockItem, stack, target, want, fs.feet().add(0, STAND_EYE, 0), working, base, budget);
					if (fs.canCrouch() && !noSneak) { // A standing-only click isn't made crouched
						Candidate c = bestFrom(level, player, blockItem, stack, target, want, fs.feet().add(0, CROUCH_EYE, 0), all, base + 1.0, budget);
						if (c != null && (best == null || c.score() < best.score())) {
							best = c;
							crouched = true;
						}
					}
					if (best != null) {
						scored.add(new Scored(new Plan(fs.cell(), 0, best.click(), best.look()[0], best.look()[1], true, true, fs.feet(), crouched, null, rule), best.score(),
								best.robust()));
						top.add(best.score());
						if (top.size() > 6)
							top.poll();
					}
				}
			}

			scored.sort(Comparator.comparingDouble(Scored::score));
			// 4) The zone of correctness of the best candidates, worked out before moving at all.
			//    A plan whose zone has no safe core is dropped; the rest are ranked again with the distance
			//    from the block centre (where Baritone stops) to the safe point, so a plan that needs no
			//    shuffling at all wins when it exists.
			record Zoned(Plan plan, double score) {
			}
			List<Zoned> zoned = new ArrayList<>();
			for (int i = 0; i < scored.size() && i < 14; i++) {
				Plan p = scored.get(i).plan();
				if (p.scaffoldHeight() > 0) {
					zoned.add(new Zoned(p, scored.get(i).score())); // on a pillar not built yet: checked on arrival instead
					continue;
				}
				Zone z = zoneFor(level, player, blockItem, stack, target, want, p, standInside);
				if (z == null) {
					// No safe core (a narrow gap to click through) isn't "impossible": keep the plan,
					// checked live on the spot, just behind the plans with a zone.
					zoned.add(new Zoned(p, scored.get(i).score() + 1.5));
					continue;
				}
				Vec3 safe = z.safePoint().add(0, p.standAt().y, 0);
				double shuffle = Math.hypot(safe.x - (p.stand().getX() + 0.5), safe.z - (p.stand().getZ() + 0.5));
				zoned.add(new Zoned(p.withZone(z, safe), scored.get(i).score() + shuffle * 2));
			}
			zoned.sort(Comparator.comparingDouble(Zoned::score));
			// One plan per standing block (log: six "different" plans that all walked to the same
			// unreachable spot, one after the other).
			Set<BlockPos> seenStands = new java.util.HashSet<>();
			zoned.removeIf(z -> !seenStands.add(z.plan().stand()));
			lastDiag = working.size() + " working clicks (+" + crouchOnly.size() + " crouched), " + scored.size() + " standing spots that see one, " + zoned.size() + " plans";
			for (int i = 0; i < zoned.size() && out.size() < 6; i++)
				out.add(zoned.get(i).plan());
			return out;
		} finally {
			player.setYRot(origYaw);
			player.setXRot(origPitch);
			PlacementSim.forcedSneak = keepForced;
		}
	}

	/**
	 * (feature request: "if it has to remove blocks from the build to place a stair correctly,
	 * that's ok, but not stairs, that would just cause a loop"): when {@link #plan} finds nothing, which
	 * single block, if taken out, would open a way? Two kinds, both only among blocks
	 * {@code removable} accepts (the caller excludes stairs and every other turned/special block):
	 * <ul>
	 *   <li><b>in the line of sight</b>: from a spot where the player fits, the exact look at a working
	 *       click would give the right block, but the ray hits this block first;</li>
	 *   <li><b>in the body's way</b>: the one block that fills the feet or head space of an otherwise
	 *       good standing spot (sturdy floor below, the click visible from there).</li>
	 * </ul>
	 * Ranked by the best plan each would allow (distance + robustness), at most 5. The caller takes the
	 * first out, plans again, and puts it back afterwards (it's still in the schematic).
	 */
	public static List<BlockPos> blockersFor(Level level, LocalPlayer player, BlockPos target, BlockState want, Item item, Set<BlockPos> avoid,
			java.util.function.Predicate<BlockPos> removable) {
		List<BlockPos> out = new ArrayList<>();
		if (!(item instanceof BlockItem blockItem) || !want.canSurvive(level, target))
			return out;
		ItemStack stack = new ItemStack(item);
		float origYaw = player.getYRot(), origPitch = player.getXRot();
		java.util.Map<BlockPos, Double> best = new java.util.HashMap<>();
		int clips = 0;
		try {
			// Faces of blocks that open when clicked (a chest a hopper goes into) count too, clicked crouched (the
			// log, 19:59: the furnace over the hopper was never found as the block in the way: every click the hopper has is
			// onto the chest, and those were left out here).
			List<Click> working = new ArrayList<>();
			for (Click click : clicks(level, target, halfFromHit(want), true, want))
				if (canProduce(level, player, blockItem, stack, click, target, want))
					working.add(click);
			if (working.isEmpty())
				return out;
			for (int dy = -4; dy <= 1 && clips < 6000; dy++)
				for (int dx = -4; dx <= 4 && clips < 6000; dx++)
					for (int dz = -4; dz <= 4 && clips < 6000; dz++) {
						BlockPos feet = target.offset(dx, dy, dz), head = feet.above();
						if (feet.equals(target) || head.equals(target) || avoid.contains(feet) || avoid.contains(head))
							continue;
						BlockPos below = feet.below();
						if (!level.getBlockState(below).isFaceSturdy(level, below, Direction.UP))
							continue;
						// At most one block in the body's way, and only a removable one.
						BlockPos inWay = null;
						boolean ok = true;
						for (BlockPos c : new BlockPos[] { feet, head })
							if (!passable(level, c)) {
								if (inWay != null || !removable.test(c))
									ok = false;
								inWay = c;
							}
						if (!ok)
							continue;
						Vec3 standEye = eyeAt(feet);
						for (Click click : working) {
							Vec3 eye = isInteractive(level.getBlockState(click.clickPos())) ? new Vec3(feet.getX() + 0.5, feet.getY() + CROUCH_EYE, feet.getZ() + 0.5) : standEye;
							double dist = eye.distanceTo(click.hit());
							if (dist > REACH)
								continue;
							float[] look = lookAt(eye, click.hit());
							player.setYRot(look[0]);
							player.setXRot(look[1]);
							if (!produces(level, player, blockItem, stack, click, target, want))
								continue;
							clips++;
							Vec3 to = click.hit().add(click.hit().subtract(eye).normalize().scale(0.05));
							BlockHitResult r = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
							boolean visible = r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(click.clickPos()) && r.getDirection() == click.face();
							BlockPos candidate = null;
							if (visible && inWay != null)
								candidate = inWay; // a good spot, if that one block weren't standing in it
							else if (!visible && inWay == null && r.getType() == HitResult.Type.BLOCK && !r.getBlockPos().equals(target)
									&& removable.test(r.getBlockPos()))
								candidate = r.getBlockPos(); // that block hides the face
							if (candidate == null)
								continue;
							double score = dist + robustnessCost(level, player, blockItem, stack, click, target, want, look);
							best.merge(candidate.immutable(), score, Math::min);
						}
					}
		} finally {
			player.setYRot(origYaw);
			player.setXRot(origPitch);
		}
		best.entrySet().stream().sorted(java.util.Map.Entry.comparingByValue()).limit(5).forEach(e -> out.add(e.getKey()));
		return out;
	}

	/**
	 * (feature request: "it shouldn't be random, it should be cold, calculating and certain:
	 * the mod has calculated the location where it needs to be, with a margin of error, a zone where
	 * anywhere in that box is the correct place to stand, and then it places the stair").
	 * <p>
	 * A plan's zone of correctness: a 9x9 grid of feet positions, 0.1 blocks apart, over the standing
	 * block (centre +-0.4) at the plan's floor height and pose. A grid point is good when the body fits
	 * there and, from that eye, the plan's click passes every check (exact look gives the right block,
	 * face visible, the real ray landing point right too). The <b>core</b> is every good point whose eight
	 * neighbours are good as well: anywhere within 0.1 blocks of a core point is certain to work. The
	 * safe point is the core point nearest the block centre.
	 */
	public record Zone(double x0, double z0, double step, int n, boolean[] good) {
		private boolean ok(int i, int j) {
			return i >= 0 && j >= 0 && i < n && j < n && good[i * n + j];
		}

		private boolean core(int i, int j) {
			for (int a = -1; a <= 1; a++)
				for (int b = -1; b <= 1; b++)
					if (!ok(i + a, j + b))
						return false;
			return true;
		}

		/** True if the feet at (x, z) are inside the core (within the margin of a safe point). */
		public boolean contains(double x, double z) {
			int i = (int) Math.round((x - x0) / step), j = (int) Math.round((z - z0) / step);
			return core(i, j);
		}

		/** True if the zone has a core at all. */
		boolean usable() {
			for (int i = 0; i < n; i++)
				for (int j = 0; j < n; j++)
					if (core(i, j))
						return true;
			return false;
		}

		/** The core point nearest the middle of the grid (the block centre). */
		Vec3 safePoint() {
			double cx = x0 + step * (n - 1) / 2.0, cz = z0 + step * (n - 1) / 2.0;
			Vec3 best = null;
			double bestD = Double.MAX_VALUE;
			for (int i = 0; i < n; i++)
				for (int j = 0; j < n; j++)
					if (core(i, j)) {
						double x = x0 + i * step, z = z0 + j * step;
						double d = Math.hypot(x - cx, z - cz);
						if (d < bestD) {
							bestD = d;
							best = new Vec3(x, 0, z);
						}
					}
			return best == null ? new Vec3(cx, 0, cz) : best;
		}
	}

	/** Works out the plan's zone of correctness (see {@link Zone}), or null if it has no safe core. */
	private static @Nullable Zone zoneFor(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, BlockPos target, BlockState want, Plan p, boolean standInside) {
		int n = 9;
		double step = 0.1;
		double h = p.standAt().y;
		double cx = p.stand().getX() + 0.5, cz = p.stand().getZ() + 0.5;
		double x0 = cx - 0.4, z0 = cz - 0.4;
		double eyeH = p.sneak() ? CROUCH_EYE : STAND_EYE, height = p.sneak() ? CROUCH_HEIGHT : STAND_HEIGHT;
		net.minecraft.world.phys.shapes.VoxelShape placed = want.getCollisionShape(level, target).move(target.getX(), target.getY(), target.getZ());
		boolean[] good = new boolean[n * n];
		for (int i = 0; i < n; i++)
			for (int j = 0; j < n; j++) {
				double x = x0 + i * step, z = z0 + j * step;
				AABB body = new AABB(x - 0.3, h + 1e-4, z - 0.3, x + 0.3, h + height, z + 0.3);
				if (!level.noCollision(player, body))
					continue;
				if (level.noCollision(player, new AABB(x - 0.3, h - 0.06, z - 0.3, x + 0.3, h - 1e-4, z + 0.3)))
					continue; // nothing under the feet here
				if (!standInside && !placed.isEmpty() && intersectsShape(placed, body))
					continue;
				good[i * n + j] = worksFrom(level, player, blockItem, stack, target, want, p.click(), new Vec3(x, h + eyeH, z));
			}
		Zone z = new Zone(x0, z0, step, n, good);
		return z.usable() ? z : null;
	}

	/** True if the click passes every legit check from {@code eye} (look, visibility, real landing point). */
	private static boolean worksFrom(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, BlockPos target, BlockState want, Click click, Vec3 eye) {
		if (eye.distanceTo(click.hit()) > REACH)
			return false;
		float[] look = lookAt(eye, click.hit());
		player.setYRot(look[0]);
		player.setXRot(look[1]);
		if (!produces(level, player, blockItem, stack, click, target, want))
			return false;
		BlockHitResult seen = visibleHit(level, player, eye, click);
		return seen != null && produces(level, player, blockItem, stack, new Click(click.clickPos(), click.face(), seen.getLocation()), target, want);
	}

	/** Why the last {@link #rotationFromEye} check failed (for the log). */
	static String lastFail = "";
	/**
	 * The last {@link #rotationFromEye} failure was the world, not the spot: the block to click on isn't there
	 * (gone, or never really placed) or the target space is taken. Every plan with that click fails the same way, so
	 * the placer plans again from scratch instead of walking to each of the other spots first.
	 */
	static boolean lastFailWorld = false;

	/** Why the last {@link #plan} came out as it did (for the log when a block has no legit way). */
	static String lastDiag = "";

	/** The best click from one eye position, with its look, score and whether it's drift-proof. */
	private record Candidate(Click click, float[] look, double score, boolean robust) {
	}

	/** Yaws (every 22.5 degrees) and pitches used to check whether a click can produce the state at all. */
	private static final float[] ANY_YAWS = new float[16];
	private static final float[] ANY_PITCHES = {0f, 45f, -45f, 80f, -80f};
	static {
		for (int i = 0; i < 16; i++)
			ANY_YAWS[i] = -180f + i * 22.5f;
	}

	/** True if the click produces {@code want} with some rotation (cheap pre-filter before stand spots). */
	/** {@link #isInteractive} for the placer (a block a plain right-click would open or toggle). */
	static boolean isInteractivePublic(BlockState s) {
		return isInteractive(s);
	}

	private static boolean canProduce(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, Click click, BlockPos target, BlockState want) {
		for (float yaw : ANY_YAWS)
			for (float pitch : ANY_PITCHES) {
				player.setYRot(yaw);
				player.setXRot(pitch);
				if (produces(level, player, blockItem, stack, click, target, want))
					return true;
			}
		return false;
	}

	/**
	 * The cheapest legit click from {@code eye}: within reach, the exact look produces {@code want}, the
	 * face is visible, the real landing point produces it too; cost = distance + {@code base} +
	 * {@link #robustnessCost}. {@code budget} (ray casts left, may be null) is spent per visibility check.
	 */
	private static @Nullable Candidate bestFrom(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, BlockPos target, BlockState want, Vec3 eye,
			List<Click> clicks, double base, int @Nullable [] budget) {
		Candidate best = null;
		// Nearest clicks first: the first legit, drift-proof one can't be beaten by anything further away.
		List<Click> near = new ArrayList<>();
		for (Click click : clicks)
			if (eye.distanceTo(click.hit()) <= REACH)
				near.add(click);
		near.sort(Comparator.comparingDouble(c -> eye.distanceTo(c.hit())));
		for (Click click : near) {
			double dist = eye.distanceTo(click.hit());
			double score = dist + base;
			if (best != null && score >= best.score())
				break;
			// Legit only: looking straight at the click point must produce the right block...
			float[] look = lookAt(eye, click.hit());
			player.setYRot(look[0]);
			player.setXRot(look[1]);
			if (!produces(level, player, blockItem, stack, click, target, want))
				continue;
			// ...that exact face must be visible from the eye (no placing through blocks), and the point the
			// ray really lands on must give the right block too.
			if (budget != null && budget[0]-- <= 0)
				break;
			BlockHitResult seen = visibleHit(level, player, eye, click);
			if (seen == null)
				continue;
			Click real = new Click(click.clickPos(), click.face(), seen.getLocation());
			if (!produces(level, player, blockItem, stack, real, target, want))
				continue;
			double risk = robustnessCost(level, player, blockItem, stack, real, target, want, look);
			score += risk;
			if (best != null && score >= best.score())
				continue;
			best = new Candidate(click, look, score, risk == 0);
		}
		return best;
	}

	/**
	 * Every exact standing point within reach of the target (see {@link #plan}, exhaustive
	 * pass). For each block column around the target, the candidate floor heights are the tops of the
	 * collision boxes of the block at that height and of the full block below; at each of the 3x3
	 * points (centre, 0.25 off), the player's box (0.6 wide, 1.8 standing / 1.5 crouched) must be free
	 * of blocks and entities and rest on something, and mustn't overlap the block to place or the
	 * {@code avoid} positions.
	 */
	private static List<FineSpot> fineSpots(Level level, LocalPlayer player, BlockPos target, BlockState want, Set<BlockPos> avoid, boolean standInside) {
		List<FineSpot> out = new ArrayList<>();
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		Vec3 center = Vec3.atCenterOf(target);
		net.minecraft.world.phys.shapes.VoxelShape placed = want.getCollisionShape(level, target).move(target.getX(), target.getY(), target.getZ());
		List<AABB> avoidBoxes = new ArrayList<>();
		for (BlockPos a : avoid)
			avoidBoxes.add(new AABB(a));
		for (int dy = -5; dy <= 2; dy++)
			for (int dx = -4; dx <= 4; dx++)
				for (int dz = -4; dz <= 4; dz++) {
					BlockPos cell = target.offset(dx, dy, dz);
					if (!level.isLoaded(cell))
						continue;
					java.util.TreeSet<Double> floors = new java.util.TreeSet<>();
					for (AABB box : level.getBlockState(cell).getCollisionShape(level, cell).toAabbs())
						if (box.maxY > 0.001 && box.maxY <= 1.0)
							floors.add(cell.getY() + box.maxY);
					BlockPos below = cell.below();
					var belowBlock = level.getBlockState(below).getBlock();
					// Not on top of a pane, bars, fence or wall: Baritone never walks there, so the walk to it fails.
					boolean thinTop = belowBlock instanceof net.minecraft.world.level.block.IronBarsBlock || belowBlock instanceof net.minecraft.world.level.block.FenceBlock
							|| belowBlock instanceof net.minecraft.world.level.block.WallBlock;
					if (!thinTop)
						for (AABB box : level.getBlockState(below).getCollisionShape(level, below).toAabbs())
							if (box.maxY >= 0.999)
								floors.add((double) cell.getY());
					for (double h : floors) {
						if (h >= cell.getY() + 1.0 - 1e-6)
							continue; // that floor belongs to the cell above
						for (double ox : SUB)
							for (double oz : SUB) {
								double x = cell.getX() + 0.5 + ox, z = cell.getZ() + 0.5 + oz;
								Vec3 feet = new Vec3(x, h, z);
								if (feet.add(0, CROUCH_EYE, 0).distanceTo(center) > REACH + 0.9)
									continue;
								AABB crouchBox = new AABB(x - 0.3, h + 1e-4, z - 0.3, x + 0.3, h + CROUCH_HEIGHT, z + 0.3);
								if (!level.noCollision(player, crouchBox))
									continue;
								// Something to stand on under the feet.
								if (level.noCollision(player, new AABB(x - 0.3, h - 0.06, z - 0.3, x + 0.3, h - 1e-4, z + 0.3)))
									continue;
								if (!standInside && !placed.isEmpty() && placed.bounds().intersects(crouchBox) && intersectsShape(placed, crouchBox))
									continue;
								boolean blocked = false;
								for (AABB a : avoidBoxes)
									blocked |= a.intersects(crouchBox);
								if (blocked)
									continue;
								AABB standBox = new AABB(x - 0.3, h + 1e-4, z - 0.3, x + 0.3, h + STAND_HEIGHT, z + 0.3);
								boolean canStand = level.noCollision(player, standBox)
										&& (standInside || placed.isEmpty() || !intersectsShape(placed, standBox));
								BlockPos feetCell = BlockPos.containing(x, h + 1e-3, z);
								boolean inBuild = wanted(schematic, feetCell) || wanted(schematic, feetCell.above());
								out.add(new FineSpot(feet, feetCell, inBuild, canStand, true));
							}
					}
				}
		return out;
	}

	/** True if any box of the shape overlaps {@code box}. */
	private static boolean intersectsShape(net.minecraft.world.phys.shapes.VoxelShape shape, AABB box) {
		for (AABB b : shape.toAabbs())
			if (b.intersects(box))
				return true;
		return false;
	}

	/**
	 * Re-checks a plan from where the player actually ended up standing (Baritone rarely stops at the
	 * exact block centre). Same legit rules as planning.
	 *
	 * @return the {yaw, pitch} to use, or null if the plan no longer works from here
	 */
	/**
	 * The best legit click for {@code target} from exactly where the player's eye is now (crouched or not), and
	 * the look for it ({@code lookOut}: yaw, pitch), or null. The same checks as {@link #plan} (the item itself says
	 * what the click gives, the face seen from the eye, the drift margins), without searching for somewhere to stand:
	 * the build planner already put the bot on its spot. The player's rotation is put back afterwards.
	 */
	public static @Nullable Click quickClick(Level level, LocalPlayer player, BlockPos target, BlockState want, Item item, float[] lookOut) {
		return quickClickFrom(level, player, target, want, item, player.getEyePosition(), lookOut);
	}

	/**
	 * {@link #quickClick} from another eye position (a point of the same standing spot the runner can step to
	 * first): the same checks, the player's own eye only swapped for {@code eye}.
	 */
	public static @Nullable Click quickClickFrom(Level level, LocalPlayer player, BlockPos target, BlockState want, Item item, Vec3 eye, float[] lookOut) {
		if (!(item instanceof BlockItem blockItem)) {
			lastDiag = "the held item isn't a block"; // (review): not the reason from an earlier block
			return null;
		}
		if (!want.canSurvive(level, target)) {
			lastDiag = "it can't stay there (nothing it can hang on / stand on yet)";
			return null;
		}
		want = ChestPairs.planningWant(level, target, want); // (the fast path clicks sneaking: the player's real state)
		ItemStack stack = new ItemStack(item);
		float origYaw = player.getYRot(), origPitch = player.getXRot();
		try {
			// (log watch: "no click from the planned spot" for a row of logs, then the placer walked 10-12 s to
			// another spot): the build planner counts a face as usable if any of a few points on it is in reach and sight,
			// but for blocks whose half doesn't matter only the middle of each face was tried here. All the fine points.
			// Review: the middle points first (cheap: most blocks are found there), the fine points only when nothing in
			// sight works from them.
			Candidate c = null;
			for (int pass = 0; pass < 2 && c == null; pass++) {
				boolean fine = pass == 1;
				List<Click> working = new ArrayList<>();
				for (Click click : clicks(level, target, fine, true, want))
					if ((player.isShiftKeyDown() || !isInteractive(level.getBlockState(click.clickPos()))) && canProduce(level, player, blockItem, stack, click, target, want))
						working.add(click);
				if (working.isEmpty()) {
					lastDiag = "no face around it can give that block (" + clicks(level, target, fine, true, want).size() + " click points)";
					continue;
				}
				c = bestFrom(level, player, blockItem, stack, target, want, eye, working, 0, null);
				if (c == null) {
					int inReach = 0;
					for (Click k : working)
						if (eye.distanceTo(k.hit()) <= REACH)
							inReach++;
					lastDiag = working.size() + " clicks can give it, " + inReach + " in reach from the eye at " + eye + ", none in sight with the right look";
				}
			}
			if (c == null)
				return null;
			lookOut[0] = c.look()[0];
			lookOut[1] = c.look()[1];
			return c.click();
		} finally {
			player.setYRot(origYaw);
			player.setXRot(origPitch);
		}
	}

	public static float @Nullable [] rotationFromHere(Level level, LocalPlayer player, Plan plan, BlockPos target, BlockState want, Item item) {
		return rotationFromEye(level, player, plan, target, want, item, player.getEyePosition());
	}

	/**
	 * True if {@code eye} is inside the plan's "zone of correctness": the plan works from there
	 * AND from every point 0.06 blocks around it, so the little drift of standing still, crouching or
	 * the server's rounding can't spoil it. {@link BlockPlacer} stops shimmying as soon as it's in it.
	 */
	public static boolean inZone(Level level, LocalPlayer player, Plan plan, BlockPos target, BlockState want, Item item, Vec3 eye) {
		if (rotationFromEye(level, player, plan, target, want, item, eye) == null)
			return false;
		double d = 0.06;
		for (double[] o : new double[][] { { d, 0 }, { -d, 0 }, { 0, d }, { 0, -d } })
			if (rotationFromEye(level, player, plan, target, want, item, eye.add(o[0], 0, o[1])) == null)
				return false;
		return true;
	}

	/** {@link #rotationFromHere} from any eye position (the player's rotation is restored afterwards). */
	public static float @Nullable [] rotationFromEye(Level level, LocalPlayer player, Plan plan, BlockPos target, BlockState want, Item item, Vec3 eye) {
		// Checked with the sneak state the plan's click will be made with, for the chest the click must give now.
		Boolean keep = PlacementSim.forcedSneak;
		if (plan.forcedSneak() != null)
			PlacementSim.forcedSneak = plan.forcedSneak();
		try {
			return rotationFromEye0(level, player, plan, target, ChestPairs.planningWant(level, target, want), item, eye);
		} finally {
			PlacementSim.forcedSneak = keep;
		}
	}

	private static float @Nullable [] rotationFromEye0(Level level, LocalPlayer player, Plan plan, BlockPos target, BlockState want, Item item, Vec3 eye) {
		lastFailWorld = false; // Never a leftover from an earlier check
		if (!(item instanceof BlockItem blockItem))
			return null;
		ItemStack stack = new ItemStack(item);
		if (eye.distanceTo(plan.click().hit()) > REACH + 0.3) {
			lastFail = "out of reach (" + String.format("%.2f", eye.distanceTo(plan.click().hit())) + ")";
			return null;
		}
		float origYaw = player.getYRot(), origPitch = player.getXRot();
		try {
			// Same legit rules as planning, checked again from exactly where we ended up standing.
			float[] look = lookAt(eye, plan.click().hit());
			player.setYRot(look[0]);
			player.setXRot(look[1]);
			if (!produces(level, player, blockItem, stack, plan.click(), target, want)) {
				BlockState got = PlacementSim.predict(level, player, blockItem, stack, new BlockHitResult(plan.click().hit(), plan.click().face(), plan.click().clickPos(), false), target);
				// Nothing there to click on, or the target taken by something else (a half slab or candle the
				// click is meant to add to doesn't count)
				BlockState tgt = level.getBlockState(target);
				lastFailWorld = got == null && (level.getBlockState(plan.click().clickPos()).canBeReplaced() || (!tgt.canBeReplaced() && !tgt.is(want.getBlock())));
				// What's actually there, so a "would place null" can be explained (nothing to click on, or the target taken).
				lastFail = "the look would place " + got + " (face " + plan.click().face() + " of " + plan.click().clickPos().toShortString() + "; there: "
						+ level.getBlockState(plan.click().clickPos()).getBlock().getName().getString() + ", at the target: "
						+ level.getBlockState(target).getBlock().getName().getString() + ")";
				return null;
			}
			BlockHitResult seen = visibleHit(level, player, eye, plan.click());
			if (seen == null) {
				Vec3 to = plan.click().hit().add(plan.click().hit().subtract(eye).normalize().scale(0.05));
				BlockHitResult r = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
				lastFail = "face hidden: the ray hits " + level.getBlockState(r.getBlockPos()).getBlock().getName().getString() + " at " + r.getBlockPos().toShortString() + " ("
						+ r.getDirection() + ")";
				return null;
			}
			// The exact point the ray lands on from here must give the right block as well.
			if (!produces(level, player, blockItem, stack, new Click(plan.click().clickPos(), plan.click().face(), seen.getLocation()), target, want)) {
				lastFail = "the real landing point " + seen.getLocation() + " gives a different block";
				return null;
			}
			lastFail = "";
			return look;
		} finally {
			player.setYRot(origYaw);
			player.setXRot(origPitch);
		}
	}

	// ------------------------------------------------------------------ simulation

	/** True if this click, with the player's CURRENT rotation, would place a state matching {@code want}. */
	private static boolean produces(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, Click click, BlockPos target, BlockState want) {
		BlockHitResult hit = new BlockHitResult(click.hit(), click.face(), click.clickPos(), false);
		// Ask the item itself what this exact click would place (standing vs. wall torch, stair half and facing, door hinge...).
		BlockState predicted = PlacementSim.predict(level, player, blockItem, stack, hit, target);
		if (predicted != null && ChestPairs.isChest(want) && ChestPairs.isChest(predicted)
				&& predicted.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) != want.getValue(net.minecraft.world.level.block.ChestBlock.TYPE))
			return false; // The click gives exactly the single chest or the half (planningWant) asked for
		return predicted != null && plannedMatch(predicted, want);
	}

	/**
	 * Extra cost for a plan that only just works (extends the 8-degree check):
	 * <ul>
	 *   <li>blocks whose facing comes from the player's look (stairs, furnaces, beds...): the yaw must
	 *       still give the same block {@link #YAW_MARGIN_GOOD} degrees either side (free), or at least
	 *       {@link #YAW_MARGIN_OK} (+2), else +8;</li>
	 *   <li>blocks whose half comes from the hit height (stairs, slabs, trapdoors) clicked on a side
	 *       face: the hit may move {@link #HIT_DRIFT} up or down without flipping the half, else +8.</li>
	 * </ul>
	 * The player's rotation is put back to {@code look} afterwards.
	 */
	private static double robustnessCost(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, Click real, BlockPos target, BlockState want, float[] look) {
		double cost = 0;
		player.setXRot(look[1]);
		if (facingFromLook(want)) {
			if (works(level, player, blockItem, stack, real, target, want, look[0], YAW_MARGIN_GOOD))
				cost += 0;
			else if (works(level, player, blockItem, stack, real, target, want, look[0], YAW_MARGIN_OK))
				cost += 2;
			else
				cost += 8;
		}
		player.setYRot(look[0]);
		if (halfFromHit(want) && real.face().getAxis().isHorizontal()) {
			Click up = new Click(real.clickPos(), real.face(), real.hit().add(0, HIT_DRIFT, 0));
			Click down = new Click(real.clickPos(), real.face(), real.hit().add(0, -HIT_DRIFT, 0));
			if (!produces(level, player, blockItem, stack, up, target, want) || !produces(level, player, blockItem, stack, down, target, want))
				cost += 8;
		}
		player.setYRot(look[0]);
		return cost;
	}

	/** True if the click still produces {@code want} with the yaw turned {@code margin} degrees either way. */
	private static boolean works(Level level, LocalPlayer player, BlockItem blockItem, ItemStack stack, Click click, BlockPos target, BlockState want, float yaw, float margin) {
		player.setYRot(yaw - margin);
		boolean left = produces(level, player, blockItem, stack, click, target, want);
		player.setYRot(yaw + margin);
		boolean right = produces(level, player, blockItem, stack, click, target, want);
		player.setYRot(yaw);
		return left && right;
	}

	/** Blocks whose top/bottom half is decided by where on the face you click: stairs, slabs, trapdoors. */
	static boolean halfFromHit(BlockState s) {
		if (s.hasProperty(BlockStateProperties.SLAB_TYPE))
			return s.getValue(BlockStateProperties.SLAB_TYPE) != net.minecraft.world.level.block.state.properties.SlabType.DOUBLE;
		return s.hasProperty(BlockStateProperties.HALF);
	}

	/** Blocks whose facing comes from the direction the player looks (stairs, furnaces, chests, beds...). */
	static boolean facingFromLook(BlockState s) {
		return s.hasProperty(BlockStateProperties.HORIZONTAL_FACING) || s.hasProperty(BlockStateProperties.FACING);
	}

	/**
	 * The last check before the right-click. With the player's CURRENT rotation and the hit the
	 * crosshair really has, would the game place exactly {@code want}? {@link BlockPlacer} never clicks
	 * when this says no (it re-aims or re-plans instead), so a stair can't come out turned or upside down.
	 */
	public static boolean wouldPlace(Level level, LocalPlayer player, BlockHitResult hit, BlockPos target, BlockState want, Item item) {
		if (!(item instanceof BlockItem blockItem))
			return false;
		Click c = new Click(hit.getBlockPos(), hit.getDirection(), hit.getLocation());
		// The player's real sneak state (forcedSneak is null outside planning) and what the click must give now.
		return produces(level, player, blockItem, new ItemStack(item), c, target, ChestPairs.planningWant(level, target, want));
	}

	/**
	 * Whether a temporary block at {@code support} (empty now) would let {@code want} be placed
	 * at {@code target} by clicking it. Rules of the vanilla placement code (the game can't be asked
	 * about a block that isn't there yet):
	 * <ul>
	 *   <li>half from the hit (stairs, slabs, trapdoors): a bottom half needs the support below or
	 *       beside (lower half of its side), a top half above or beside (upper half);</li>
	 *   <li>trapdoors clicked on a side take that side as their facing;</li>
	 *   <li>axis blocks (logs, pillars, chains) take the clicked face's axis;</li>
	 *   <li>blocks attached to a face (buttons, wall torches, levers) attach to the support's face.</li>
	 * </ul>
	 * Facing from the look (stairs) works from any side: the player picks where to stand.
	 */
	public static boolean canPlaceAgainst(BlockPos target, BlockState want, BlockPos support) {
		Direction d = null;
		for (Direction dir : Direction.values())
			if (target.relative(dir).equals(support))
				d = dir;
		if (d == null)
			return false;
		Direction face = d.getOpposite(); // the support's face pointing at the target
		if (halfFromHit(want)) {
			boolean top = want.hasProperty(BlockStateProperties.SLAB_TYPE) ? want.getValue(BlockStateProperties.SLAB_TYPE) == net.minecraft.world.level.block.state.properties.SlabType.TOP
					: want.getValue(BlockStateProperties.HALF) == net.minecraft.world.level.block.state.properties.Half.TOP;
			if (top && face == Direction.UP)
				return false; // clicking the top of a block below always gives a bottom half
			if (!top && face == Direction.DOWN)
				return false; // clicking the underside of a block above always gives a top half
			if (want.getBlock() instanceof TrapDoorBlock && face.getAxis().isHorizontal() && want.getValue(BlockStateProperties.HORIZONTAL_FACING) != face)
				return false;
		}
		if (want.hasProperty(BlockStateProperties.AXIS) && !(want.getBlock() instanceof StairBlock))
			return want.getValue(BlockStateProperties.AXIS) == face.getAxis();
		if (want.hasProperty(BlockStateProperties.ATTACH_FACE)) {
			var af = want.getValue(BlockStateProperties.ATTACH_FACE);
			if (af == net.minecraft.world.level.block.state.properties.AttachFace.FLOOR)
				return face == Direction.UP;
			if (af == net.minecraft.world.level.block.state.properties.AttachFace.CEILING)
				return face == Direction.DOWN;
			return face.getAxis().isHorizontal() && want.getValue(BlockStateProperties.HORIZONTAL_FACING) == face;
		}
		return true;
	}

	/**
	 * Like an exact state match, but ignores properties the world fixes up by itself after placing
	 * (see {@link #isSelfCorrecting}). Used both for prediction and for verifying real placements.
	 */
	public static boolean plannedMatch(BlockState placed, BlockState want) {
		if (NonSurvival.grassOk(placed, want))
			return true; // grass grew over the build's dirt: fine
		if (placed.getBlock() != want.getBlock())
			return false;
		// Half of a double chest may stand single until its other half goes in (see isSelfCorrecting); joined
		// the wrong way round it's wrong.
		if (want.getBlock() instanceof net.minecraft.world.level.block.ChestBlock && want.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)
				&& placed.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)) {
			var wt = want.getValue(net.minecraft.world.level.block.ChestBlock.TYPE);
			var pt = placed.getValue(net.minecraft.world.level.block.ChestBlock.TYPE);
			if (wt != pt && pt != net.minecraft.world.level.block.state.properties.ChestType.SINGLE)
				return false;
		}
		for (Property<?> prop : want.getProperties()) {
			if (isSelfCorrecting(want, prop))
				continue;
			if (!placed.hasProperty(prop) || !placed.getValue(prop).equals(want.getValue(prop)))
				return false;
		}
		return true;
	}

	/**
	 * Properties that can't (or needn't) be set by the click because the world recalculates them:
	 * redstone power and connections, waterlogging, bed occupancy, door OPEN (toggled afterwards by
	 * BlockPlacer), stair SHAPE (from neighbouring stairs), snowy grass, leaf DISTANCE/PERSISTENT,
	 * wall posts and fence/pane/wall side connections.
	 */
	private static boolean isSelfCorrecting(BlockState state, Property<?> prop) {
		if (prop == BlockStateProperties.POWERED || prop == BlockStateProperties.OCCUPIED || prop == BlockStateProperties.WATERLOGGED)
			return true;
		if (prop == BlockStateProperties.OPEN && state.getBlock() instanceof DoorBlock)
			return true; // handled by opening the door afterwards
		// (user, 21:19: "it broke blocks that it needed to have there in order to place hoppers against them";
		// log, small house: "no legit way for Chest [type=left] ... no face around it can give that block at all", twice,
		// after it had cleared the chests' spots, so the hoppers that face into them had nothing to be clicked against):
		// a chest put down alone is single; it only becomes the left or right half of a double chest when its other half
		// goes in next to it. So the half isn't something one click can give: a single chest is right so far (plannedMatch
		// still says no to one joined the wrong way). What one click must give is ChestPairs.planningWant (exact,
		// checked strictly in produces), and whether a single half is still right is ChestPairs.ok (only while its partner
		// spot is empty).
		if (prop == net.minecraft.world.level.block.ChestBlock.TYPE && state.getBlock() instanceof net.minecraft.world.level.block.ChestBlock)
			return true;
		// (test log: "no legit way for Spruce Trapdoor [open=true]: no face around it can give that block at
		// all (108 click points tried)"; feedback: "just right-click them into place once you've figured out the
		// orientation"): a trapdoor or fence gate is always placed closed, so an open one could never be planned.
		// Open/closed is now set afterwards with a right-click, like doors (not iron trapdoors: no hand toggle).
		if (prop == BlockStateProperties.OPEN && Doors.toggleable(state))
			return true;
		if (state.getBlock() instanceof StairBlock && prop == StairBlock.SHAPE)
			return true; // depends on neighbouring stairs
		if (prop == BlockStateProperties.SNOWY || prop == BlockStateProperties.DISTANCE || prop == BlockStateProperties.PERSISTENT)
			return true; // snowy grass, leaf decay distance, player-placed leaves
		if (prop == BlockStateProperties.NORTH_REDSTONE || prop == BlockStateProperties.EAST_REDSTONE || prop == BlockStateProperties.SOUTH_REDSTONE
				|| prop == BlockStateProperties.WEST_REDSTONE || prop == BlockStateProperties.POWER)
			return true; // redstone dust connects and powers by itself
		if (prop == BlockStateProperties.UP && state.getBlock() instanceof net.minecraft.world.level.block.WallBlock)
			return true; // wall posts
		// Fence/pane/wall connections update from neighbours.
		return prop == BlockStateProperties.NORTH || prop == BlockStateProperties.EAST || prop == BlockStateProperties.SOUTH || prop == BlockStateProperties.WEST
				|| prop == BlockStateProperties.NORTH_WALL || prop == BlockStateProperties.EAST_WALL || prop == BlockStateProperties.SOUTH_WALL
				|| prop == BlockStateProperties.WEST_WALL;
	}

	/**
	 * Every face of a solid neighbour that touches the target, with nine click points on each.
	 * Neighbours that are air, replaceable, shapeless or interactive (would open instead of place) are
	 * skipped.
	 */
	private static List<Click> clicks(Level level, BlockPos target, boolean fine, boolean withInteractive, BlockState want) {
		double[] offsets = fine ? FINE_OFFSETS : OFFSETS;
		List<Click> out = new ArrayList<>();
		// (log: every "no legit way" slab wanted type=double): a double slab is a single slab with a
		// second one clicked onto it. When the target already holds a single slab of the same kind, its own
		// faces are clicks too (the game merges them); the simulation keeps the ones that really do.
		BlockState here = level.getBlockState(target);
		if (want.hasProperty(BlockStateProperties.SLAB_TYPE) && here.getBlock() == want.getBlock() && here.hasProperty(BlockStateProperties.SLAB_TYPE)
				&& here.getValue(BlockStateProperties.SLAB_TYPE) != net.minecraft.world.level.block.state.properties.SlabType.DOUBLE) {
			for (Direction face : Direction.values()) {
				Vec3 center = Vec3.atCenterOf(target).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
				for (double a : FINE_OFFSETS)
					for (double b : FINE_OFFSETS)
						out.add(new Click(target, face, switch (face.getAxis()) {
							case Y -> center.add(a, 0, b);
							case X -> center.add(0, a, b);
							case Z -> center.add(a, b, 0);
						}));
			}
		}
		for (Direction dir : Direction.values()) {
			BlockPos neighbor = target.relative(dir);
			BlockState ns = level.getBlockState(neighbor);
			if (ns.isAir() || ns.canBeReplaced() || ns.getShape(level, neighbor).isEmpty() || (!withInteractive && isInteractive(ns)))
				continue;
			Direction face = dir.getOpposite(); // the neighbour's face pointing at the target
			// (log watch, 19:46-19:49: every chest after the first and the hopper into a chest: "0 working clicks (+9
			// crouched), 0 standing spots that see one, 0 plans": the clicks onto the partner chest's side were right, but
			// none was ever "in sight"): the click points sat on the full block's face, and a chest's face is 1/16 in from
			// it (its box is 14/16 wide, 14/16 tall), so the line-of-sight ray (to 0.05 past the point) stopped short of the
			// chest and hit nothing. Now the points sit on the neighbour's real outline: its face where its box ends, spread
			// over the box's width and height (a full block comes out the same as before).
			net.minecraft.world.phys.AABB bb = ns.getShape(level, neighbor).bounds();
			double fx = face.getStepX() > 0 ? bb.maxX : face.getStepX() < 0 ? bb.minX : (bb.minX + bb.maxX) / 2;
			double fy = face.getStepY() > 0 ? bb.maxY : face.getStepY() < 0 ? bb.minY : (bb.minY + bb.maxY) / 2;
			double fz = face.getStepZ() > 0 ? bb.maxZ : face.getStepZ() < 0 ? bb.minZ : (bb.minZ + bb.maxZ) / 2;
			Vec3 center = new Vec3(neighbor.getX() + fx, neighbor.getY() + fy, neighbor.getZ() + fz);
			double ex = bb.maxX - bb.minX, ey = bb.maxY - bb.minY, ez = bb.maxZ - bb.minZ;
			for (double a : offsets) {
				for (double b : offsets) {
					Vec3 hit = switch (face.getAxis()) {
						case Y -> center.add(a * ex, 0, b * ez);
						case X -> center.add(0, a * ey, b * ez);
						case Z -> center.add(a * ex, b * ey, 0);
					};
					out.add(new Click(neighbor, face, hit));
				}
			}
		}
		return out;
	}

	/**
	 * Blocks that do something when right-clicked; clicking them would open or toggle them instead of
	 * placing against them (vanilla only places against these while sneaking, which we don't do).
	 */
	private static boolean isInteractive(BlockState s) {
		var b = s.getBlock();
		return b instanceof BaseEntityBlock || b instanceof DoorBlock || b instanceof TrapDoorBlock || b instanceof FenceGateBlock || b instanceof ButtonBlock
				|| b instanceof LeverBlock || b instanceof BedBlock || b instanceof CraftingTableBlock || b instanceof AnvilBlock || b instanceof NoteBlock
				|| b instanceof DiodeBlock || b instanceof BellBlock || b instanceof CakeBlock;
	}

	/**
	 * Places the player could stand within reach of the target: feet and head passable, feet on a
	 * sturdy top face, or above a column of passable non-fluid blocks that a dirt pillar could fill
	 * (up to {@link BotConfig#maxScaffoldHeight}). Spots overlapping {@code avoid}, or the target
	 * unless it has no hitbox ({@code standInside}), are excluded.
	 */
	private static List<Spot> spots(Level level, BlockPos target, Set<BlockPos> avoid, boolean standInside) {
		List<Spot> out = new ArrayList<>();
		WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
		Vec3 center = Vec3.atCenterOf(target);
		for (int dy = -4; dy <= 1; dy++) {
			for (int dx = -4; dx <= 4; dx++) {
				for (int dz = -4; dz <= 4; dz++) {
					BlockPos feet = target.offset(dx, dy, dz);
					BlockPos head = feet.above();
					if ((!standInside && (feet.equals(target) || head.equals(target))) || avoid.contains(feet) || avoid.contains(head))
						continue;
					if (eyeAt(feet).distanceTo(center) > REACH + 0.9)
						continue;
					if (!passable(level, feet) || !passable(level, head))
						continue;
					boolean inBuild = wanted(schematic, feet) || wanted(schematic, head);

					BlockPos below = feet.below();
					if (level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) {
						out.add(new Spot(feet, 0, inBuild));
						continue;
					}
					// Scaffold: find the ground under this spot.
					int height = 0;
					BlockPos p = below;
					boolean ok = false;
					while (height < BotConfig.maxScaffoldHeight) {
						if (p.equals(target) || avoid.contains(p) || !passable(level, p) || !level.getFluidState(p).isEmpty())
							break;
						height++;
						if (wanted(schematic, p))
							inBuild = true;
						BlockPos under = p.below();
						if (level.getBlockState(under).isFaceSturdy(level, under, Direction.UP)) {
							ok = true;
							break;
						}
						p = under;
					}
					if (ok)
						out.add(new Spot(feet, height, inBuild));
				}
			}
		}
		return out;
	}

	/** True if the player can occupy the position (empty collision shape). */
	private static boolean passable(Level level, BlockPos p) {
		return level.getBlockState(p).getCollisionShape(level, p).isEmpty();
	}

	/** True if the finished build has a block at {@code p} (Litematica's schematic world). */
	private static boolean wanted(@Nullable WorldSchematic schematic, BlockPos p) {
		return schematic != null && !schematic.getBlockState(p).isAir();
	}

	/**
	 * True if a ray from {@code eye} to just past the click point first hits exactly the planned block
	 * and face, i.e. the face is really visible (no placing through or around other blocks).
	 */
	public static boolean lineOfSight(Level level, LocalPlayer player, Vec3 eye, Click click) {
		return visibleHit(level, player, eye, click) != null;
	}

	/**
	 * The ray from {@code eye} toward the click point, if it first hits exactly the planned block and
	 * face (else null). Its location is where a real click from there would land.
	 */
	public static @Nullable BlockHitResult visibleHit(Level level, LocalPlayer player, Vec3 eye, Click click) {
		Vec3 to = click.hit().add(click.hit().subtract(eye).normalize().scale(0.05));
		BlockHitResult r = level.clip(new ClipContext(eye, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		return r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(click.clickPos()) && r.getDirection() == click.face() ? r : null;
	}

	/** Eye position when standing centred on {@code feet} (standing eye height 1.62). */
	public static Vec3 eyeAt(BlockPos feet) {
		return new Vec3(feet.getX() + 0.5, feet.getY() + 1.62, feet.getZ() + 0.5);
	}

	/**
	 * The {yaw, pitch} that points from {@code eye} at {@code target}, in Minecraft's convention
	 * (yaw 0 = south/+Z, increasing clockwise when seen from above; pitch +90 = straight down).
	 */
	public static float[] lookAt(Vec3 eye, Vec3 target) {
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		float yaw = (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0f;
		float pitch = (float) (-(Mth.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * Mth.RAD_TO_DEG));
		return new float[]{Mth.wrapDegrees(yaw), Mth.clamp(pitch, -90f, 90f)};
	}
}
