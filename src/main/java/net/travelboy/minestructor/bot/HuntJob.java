package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hunts animals for food, leather, wool and feathers (project mode).
 *
 * <h2>Rules (so it never wipes out a herd or hurts someone's pets)</h2>
 * Only adult animals of the wanted types, within {@link BotConfig#projRadius} of the base, that are
 * not named, not leashed, not inside the base or a farm (the player's own pens), and only while at
 * least {@link #KEEP} more of the same kind remain nearby so they can keep breeding.
 *
 * <h2>How</h2>
 * Walk up with Baritone ({@code GoalNear}, re-pathed every second as the animal moves), keeping the
 * camera on it with a quicker (still eased) turn; within 3 blocks stop and swing with the best
 * weapon whenever the crosshair is really on it and the attack is charged; if no clean swing is
 * possible for 3 s, walk right up to it; when it dies, pick up the drops
 * ({@link DropCollector}). Each animal gets 40 s, then it's skipped. Ends when enough was collected,
 * no animals are left to hunt, or after 5 minutes.
 *
 * <h2>Shearing ({@link #startShearing})</h2>
 * (test feedback: "if it needs wool, it should use shears on sheep rather than killing them").
 * In shearing mode it goes after sheep of the wanted colour that still have their wool (any
 * adult, also in the player's pens, since shearing doesn't hurt them), and right-clicks them with
 * shears once the crosshair is on them: a real interact packet with the exact hit point, like a
 * player. Then it picks up the 1-3 wool. Shears are fetched from the base chests first when not
 * carried. A sheep grows its wool back after eating grass, so the flock is never used up.
 */
final class HuntJob {
	private enum Stage {
		FETCH, FIND, CHASE, COLLECT, DONE
	}

	/** Animals of a kind always left alive nearby. */
	private static final int KEEP = 2;
	private static final int MAX_TICKS = 5 * 60 * 20;

	private static Stage stage = Stage.DONE;
	private static Set<EntityType<?>> types = Set.of();
	private static Set<Item> goalItems = Set.of();
	private static int goal;
	private static int startCount;
	private static int ticks;
	private static int timer;
	private static int epochSeen;
	private static int kills;
	private static @Nullable Animal target;
	private static Vec3 lastPos = Vec3.ZERO;
	private static final Set<Integer> skipped = new HashSet<>();
	private static @Nullable DropCollector collector;
	/** Faster than the default turn: animals move, and a slow turn kept missing the moment to swing. */
	private static final SmoothLook look = new SmoothLook(20f, 4f);
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();
	/** Shearing mode (see the class comment), the wool colour wanted, and ticks since the last shear click. */
	private static boolean shearing = false;
	private static net.minecraft.world.item.DyeColor woolColor = net.minecraft.world.item.DyeColor.WHITE;
	private static int shearWait = 0;

	private HuntJob() {
	}

	/**
	 * Starts shearing sheep of {@code color} until {@code count} of {@code items} (that colour's wool)
	 * were gained. Fetches shears from the base chests first if none are carried.
	 */
	static void startShearing(Set<Item> items, int count, net.minecraft.world.item.DyeColor color) {
		start(Set.of(EntityType.SHEEP), items, count);
		if (stage == Stage.DONE)
			return;
		shearing = true;
		woolColor = color;
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null && MenuClicker.count(p, net.minecraft.world.item.Items.SHEARS) == 0) {
			if (BaseData.totals().getOrDefault(net.minecraft.world.item.Items.SHEARS, 0) > 0) {
				RestockTrip.start(RestockTrip.Source.BASE, java.util.Map.of(net.minecraft.world.item.Items.SHEARS, 1), 0);
				if (RestockTrip.isActive()) {
					stage = Stage.FETCH;
					return;
				}
			}
			finish("No shears to shear with.");
		}
	}

	/** True while a hunt is going on. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** How the last hunt ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** Problems met during the last hunt (animals that couldn't be caught). */
	static List<String> problems() {
		return problems;
	}

	/** Where (and how far around it) animals are looked for: the base, or an expedition's find. */
	private static net.minecraft.core.BlockPos huntCenter = net.minecraft.core.BlockPos.ZERO;
	private static int huntRadius = 96;
	/** True if the last hunt found no animal it was allowed to hunt at all (see {@link #nothingFound()}). */
	private static boolean nothingFound = false;

	/** True if the last hunt ended without finding a single animal to hunt (the project may send an expedition). */
	static boolean nothingFound() {
		return nothingFound;
	}

	/** Starts hunting {@code types} around the base until {@code count} of {@code items} were gained. */
	static void start(Set<EntityType<?>> which, Set<Item> items, int count) {
		startAt(which, items, count, BaseLayout.center(), BotConfig.projRadius);
	}

	/** Starts hunting {@code types} within {@code radius} blocks of {@code center} (an expedition's find). */
	static void startAt(Set<EntityType<?>> which, Set<Item> items, int count, net.minecraft.core.BlockPos center, int radius) {
		LocalPlayer p = Minecraft.getInstance().player;
		problems.clear();
		finalMessage = "";
		nothingFound = false;
		huntCenter = center;
		huntRadius = radius;
		if (p == null || which.isEmpty()) {
			stage = Stage.DONE;
			finalMessage = "Nothing to hunt.";
			return;
		}
		types = which;
		shearing = false;
		goalItems = items;
		goal = Math.max(1, count);
		startCount = countGoal(p);
		ticks = 0;
		kills = 0;
		skipped.clear();
		epochSeen = Guardian.epoch();
		target = null;
		collector = null;
		stage = Stage.FIND;
	}

	/** Stops at once (Baritone and the drop pickup). */
	static void cancel() {
		if (stage == Stage.FETCH)
			RestockTrip.cancel();
		if (stage != Stage.DONE)
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		if (collector != null)
			collector.cancel();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
 			case FETCH -> "Getting shears: " + RestockTrip.activity();
			case FIND -> shearing ? "Looking for sheep to shear" : "Looking for animals";
			case CHASE -> shearing ? "Shearing sheep (" + gained() + "/" + goal + " wool)" : "Hunting a " + (target != null ? target.getType().getDescription().getString().toLowerCase() : "animal") + " (" + gained() + "/" + goal + ")";
			case COLLECT -> "Picking up the drops";
			case DONE -> finalMessage;
		};
	}

	/** Wanted items gained since the start (inventory count now minus at the start). */
	private static int gained() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p == null ? 0 : Math.max(0, countGoal(p) - startCount);
	}

	/**
	 * Called every client tick by {@link ProjectController}. Waits while {@link Guardian} fights; after a
	 * fight a chase starts over with a fresh target. FIND picks the nearest allowed animal and paths to
	 * it; CHASE closes in and attacks; COLLECT picks up the drops. Ends on goal, full inventory, no
	 * animals left, or 5 minutes.
	 */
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
			if (stage == Stage.CHASE)
				stage = Stage.FIND;
		}
		if (++ticks > MAX_TICKS) {
			finish("Hunted for 5 minutes (" + kills + " animals).");
			return;
		}
		switch (stage) {
			case FETCH -> {
				RestockTrip.tick();
				if (RestockTrip.isActive())
					return;
				if (MenuClicker.count(player, net.minecraft.world.item.Items.SHEARS) == 0) {
					finish("Couldn't get the shears out of the base chests.");
					return;
				}
				stage = Stage.FIND;
			}
			case FIND -> {
				if (gained() >= goal) {
					finish("Hunting done: " + kills + " animal" + (kills == 1 ? "" : "s") + ".");
					return;
				}
				if (MenuClicker.freeSlots(player) <= 1) {
					finish("Inventory full after hunting.");
					return;
				}
				target = findTarget(player, level);
				if (target == null) {
					if (shearing)
						finish(kills > 0 ? "Sheared " + kills + " sheep; no more with wool nearby." : "No sheep with " + woolColor.getName() + " wool nearby.");
					else {
						nothingFound = kills == 0;
						finish(kills > 0 ? "Hunted " + kills + " animals; no more to hunt nearby." : "No animals to hunt nearby (it always leaves a few).");
					}
					return;
				}
				if (!shearing)
					Guardian.equipWeapon(player);
				shearWait = 0;
				timer = 0;
				closeTicks = 0;
				nudge = 0;
				lastPos = target.position();
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(target.blockPosition(), 1));
				look.aim(player, target.getBoundingBox().getCenter());
				stage = Stage.CHASE;
			}
			case CHASE -> chase(mc, player);
			case COLLECT -> {
				if (collector != null && !collector.tick())
					return;
				collector = null;
				stage = Stage.FIND;
			}
			default -> {
			}
		}
	}

	/**
	 * One tick of chasing: when the animal died, collect around where it was last seen; after 40 s skip
	 * it; within 8 blocks keep the camera on it; farther than 3.2 blocks re-path to it every second;
	 * close enough: stop and attack whenever {@link #crosshairOn} says the crosshair is on it within 3
	 * blocks (vanilla entity reach) and the attack is charged (>= 92 %), so no spam-clicking. Close
	 * for 3 s without a clean swing: walk right up to it (2 s), then try again.
	 */
	private static void chase(Minecraft mc, LocalPlayer player) {
		Animal t = target;
		if (t == null) {
			stage = Stage.FIND;
			return;
		}
		if (shearing && t instanceof net.minecraft.world.entity.animal.Sheep sh && sh.isSheared()) {
			// Sheared: pick up the wool that popped out.
			kills++;
			baritone().getPathingBehavior().cancelEverything();
			collector = new DropCollector(new AABB(t.position(), t.position()).inflate(5, 3, 5), goalItems, 160);
			stage = Stage.COLLECT;
			return;
		}
		if (!t.isAlive()) {
			kills++;
			baritone().getPathingBehavior().cancelEverything();
			collector = new DropCollector(new AABB(lastPos, lastPos).inflate(5, 3, 5), null, 160);
			stage = Stage.COLLECT;
			return;
		}
		lastPos = t.position();
		if (++timer > 800) {
			skipped.add(t.getId());
			baritone().getPathingBehavior().cancelEverything();
			problems.add("Couldn't catch a " + t.getType().getDescription().getString().toLowerCase());
			stage = Stage.FIND;
			return;
		}
		double d = player.distanceTo(t);
		// Keep the camera on the animal whenever it's near, also while walking up (so the first swing
		// doesn't need a long turn), with the faster tracking turn.
		if (d < 8) {
			look.follow(player, t.getBoundingBox().getCenter());
			look.step(player);
		}
		if (d > 3.2 || nudge > 0) {
			if (nudge > 0)
				nudge--;
			if (timer % 20 == 0 || !baritone().getCustomGoalProcess().isActive())
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(t.blockPosition(), nudge > 0 ? 0 : 1));
			if (d > 3.2)
				return;
		} else {
			baritone().getPathingBehavior().cancelEverything();
		}
		// (test feedback): it used to wait until the turn "finished" before attacking, but a turn
		// toward a moving animal never finishes (the target keeps shifting by a fraction of a degree),
		// so after the first hit, when the chicken started running, it just stood there staring at it.
		// Now it swings whenever the crosshair is actually on the animal (a ray from the eyes hits its
		// hit box, nothing in between), within entity reach and with the attack charged.
		if (shearing) {
			if (shearWait > 0) {
				shearWait--; // waiting for the server to shear it (checked at the top)
				return;
			}
			Vec3 hit = crosshairHit(player, t, 3.0);
			if (hit != null && MenuClicker.selectItem(player, net.minecraft.world.item.Items.SHEARS)) {
				if (!mc.gameMode.interactAt(player, t, new net.minecraft.world.phys.EntityHitResult(t, hit), InteractionHand.MAIN_HAND).consumesAction()) mc.gameMode.interact(player, t, InteractionHand.MAIN_HAND); // 1.21.1: at the hit point, then the entity
				player.swing(InteractionHand.MAIN_HAND);
				shearWait = 10;
				closeTicks = 0;
			} else if (++closeTicks > 60) {
				closeTicks = 0;
				nudge = 40;
			}
			return;
		}
		if (crosshairOn(player, t, 3.0) && player.getAttackStrengthScale(0.5f) >= 0.92f) {
			mc.gameMode.attack(player, t);
			player.swing(InteractionHand.MAIN_HAND);
			closeTicks = 0;
		} else if (++closeTicks > 60) {
			// 3 s close by without a clean line (a fence, a height difference, a block in the way): step
			// right up to it and try again.
			closeTicks = 0;
			nudge = 40;
		}
	}

	/** Ticks spent close to the animal without landing a swing, and ticks left of "walk right up to it". */
	private static int closeTicks = 0;
	private static int nudge = 0;

	/**
	 * True if the crosshair is on {@code e}: the view ray from the eyes hits its (slightly grown) hit
	 * box within {@code reach}, and no block is in between. The same test the game uses to pick what
	 * a click hits, so the attack is exactly what a player looking there would do.
	 */
	private static boolean crosshairOn(LocalPlayer player, net.minecraft.world.entity.Entity e, double reach) {
		return crosshairHit(player, e, reach) != null;
	}

	/** Where the crosshair ray hits {@code e} (see {@link #crosshairOn}), or null if it doesn't. */
	private static @Nullable Vec3 crosshairHit(LocalPlayer player, net.minecraft.world.entity.Entity e, double reach) {
		Vec3 eye = player.getEyePosition();
		Vec3 end = eye.add(player.getViewVector(1f).scale(reach));
		var hit = e.getBoundingBox().inflate(Math.max(0.1, e.getPickRadius())).clip(eye, end);
		if (hit.isEmpty())
			return null;
		var block = player.level().clip(new net.minecraft.world.level.ClipContext(eye, hit.get(), net.minecraft.world.level.ClipContext.Block.COLLIDER,
				net.minecraft.world.level.ClipContext.Fluid.NONE, player));
		boolean clear = block.getType() == net.minecraft.world.phys.HitResult.Type.MISS || block.getLocation().distanceToSqr(eye) >= hit.get().distanceToSqr(eye) - 1e-4;
		return clear ? hit.get() : null;
	}

	/**
	 * The nearest animal that may be hunted under the class rules (adult, wanted type, not named or
	 * leashed, not in the base or a farm, not skipped, and at least {@link #KEEP} others of its kind
	 * within 32 blocks of it), searched within the hunt radius of its centre (the base, or an expedition find).
	 */
	private static @Nullable Animal findTarget(LocalPlayer player, Level level) {
		AABB area = new AABB(huntCenter).inflate(huntRadius, 64, huntRadius);
		List<Animal> all = level.getEntitiesOfClass(Animal.class, area, a -> a.isAlive() && types.contains(a.getType()));
		List<Animal> ok = new ArrayList<>();
		for (Animal a : all) {
			if (shearing) {
				// Shearing hurts nobody: any adult sheep of the colour that still has its wool (pens too).
				if (a instanceof net.minecraft.world.entity.animal.Sheep sh && sh.readyForShearing() && sh.getColor() == woolColor && !skipped.contains(a.getId())
						&& !Guardian.inDangerZone(a.blockPosition()))
					ok.add(a);
				continue;
			}
			if (a.isBaby() || a.hasCustomName() || a.isLeashed() || skipped.contains(a.getId()) || Guardian.inDangerZone(a.blockPosition()) || Guardian.inWetZone(a.blockPosition()))
				continue;
			if (BaseData.inBounds(a.blockPosition()) || BaseLayout.inFarm(a.blockPosition()) || BaseData.inPen(a.blockPosition()))
				continue; // (never in the player's pens)
			int sameNearby = 0;
			for (Animal o : all)
				if (o != a && o.getType() == a.getType() && o.distanceTo(a) < 32)
					sameNearby++;
			if (sameNearby < KEEP)
				continue;
			ok.add(a);
		}
		ok.sort(Comparator.comparingDouble(a -> a.distanceToSqr(player)));
		return ok.isEmpty() ? null : ok.get(0);
	}

	/** How many of the wanted items the inventory holds. */
	private static int countGoal(LocalPlayer p) {
		int n = 0;
		for (Item i : goalItems)
			n += MenuClicker.count(p, i);
		return n;
	}

	/** Ends the hunt with a message. */
	private static void finish(String message) {
		finalMessage = message;
		cancel();
	}

	/** The primary Baritone instance (the local player's). */
	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
