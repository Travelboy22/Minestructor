package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Survival tab's two mob buttons (user, 24 Oct 20:54: "a button under survival called like, fight for me
 * and it kills the mobs that are currently around attacking the player, it doesn't have to seek them out, just what's
 * right there, then another thing that says hunt hostile mobs, and then that's when it hunts them. also make sure it can
 * hunt slimes").
 *
 * <h2>Fight for me ({@link Mode#GUARD})</h2>
 * Stands where it is and lets {@link Guardian} fight every mob that's coming for the player (its normal threat rules),
 * whatever the "Mobs:" setting says, and with room for up to 4 at once. Nothing is sought out. Ends once nothing has come
 * at it for 3 seconds (straight away if there was nothing to start with).
 *
 * <h2>Hunt hostile mobs ({@link Mode#HUNT})</h2>
 * Until stopped (N): picks the nearest hostile mob within {@link #RADIUS} blocks of where it started (zombies,
 * skeletons, spiders, creepers, witches, slimes and magma cubes of every size, and the like; see
 * {@link Guardian#huntable}), walks toward it with Baritone, and marks it for {@link Guardian}, which takes over as soon
 * as it's in sight within 16 blocks and fights it with the full fight code (shield, crits, creeper handling). After each
 * kill it picks up what dropped (bones, arrows, slimeballs, gunpowder...). A mob it can't get closer to for 10 seconds
 * is left alone for a minute. With nothing to hunt it walks back to where it started and waits. Below 6 hearts it
 * rests (eating when hungry) until it's back to 8, still defending itself.
 */
final class MobHuntJob {
	private MobHuntJob() {
	}

	enum Mode {
		GUARD, HUNT
	}

	private enum Stage {
		SEEK, WALK, COLLECT, HOME, REST
	}

	static final int RADIUS = 32;

	private static boolean active = false;
	private static Mode mode = Mode.GUARD;
	private static Stage stage = Stage.SEEK;
	private static BlockPos center = BlockPos.ZERO;
	private static @Nullable Mob target;
	private static Vec3 lastTargetPos = Vec3.ZERO;
	private static int killsAtStart = 0, quiet = 0, walkTicks = 0, repath = 0, epochSeen = 0, lastEatTry = -1000;
	private static int startEpoch = 0;
	private static double bestDist = 999;
	private static int noProgress = 0;
	private static @Nullable DropCollector collector;
	private static final Map<UUID, Long> skip = new HashMap<>();
	private static String finalMessage = "";
	private static final List<String> problems = new ArrayList<>();

	static boolean isActive() {
		return active;
	}

	static Mode mode() {
		return mode;
	}

	static String finalMessage() {
		return finalMessage;
	}

	static List<String> problems() {
		return problems;
	}

	/** Starts "fight for me" or "hunt hostile mobs" round the player. */
	static @Nullable String start(Mode m) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null)
			return "Not in a world.";
		if (p.getAbilities().invulnerable || p.getAbilities().instabuild)
			return "Fighting only works in survival or adventure mode.";
		active = true;
		mode = m;
		stage = Stage.SEEK;
		center = p.blockPosition();
		target = null;
		killsAtStart = Guardian.kills();
		quiet = 0;
		collector = null;
		skip.clear();
		problems.clear();
		finalMessage = "";
		epochSeen = Guardian.epoch();
		startEpoch = epochSeen;
		Guardian.equipWeapon(p);
		return null;
	}

	static void cancel() {
		if (!active)
			return;
		active = false;
		if (collector != null)
			collector.cancel();
		collector = null;
		if (target != null)
			Guardian.forget(target);
		target = null;
		stopWalking();
	}

	/** Guardian couldn't get any closer to this one: leave it alone for a minute. */
	static void giveUp(Mob m) {
		skip.put(m.getUUID(), System.currentTimeMillis() + 60_000);
		Guardian.forget(m);
		if (target == m)
			target = null;
	}

	/** Mobs killed since the start (Guardian counts them). */
	private static int kills() {
		return Guardian.kills() - killsAtStart;
	}

	static String activity() {
		if (mode == Mode.GUARD)
			return "Fighting off the mobs around you" + (kills() > 0 ? " (" + kills() + " killed)" : "");
		String k = kills() > 0 ? " · " + kills() + " killed" : "";
		return switch (stage) {
			case SEEK -> "Looking for hostile mobs" + k;
			case WALK -> "Going after a " + name(target) + k;
			case COLLECT -> "Picking up the drops" + k;
			case HOME -> "Heading back to the hunting spot" + k;
			case REST -> "Resting until my health is back" + k;
		};
	}

	private static String name(@Nullable Mob m) {
		return m == null ? "mob" : m.getType().getDescription().getString().toLowerCase(java.util.Locale.ROOT);
	}

	/** One tick (only while Guardian isn't fighting: the controller doesn't tick jobs then). */
	static void tick() {
		if (!active)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null)
			return;
		// A fight just ended (or it ran): count the kill, re-plan the walking.
		if (Guardian.epoch() != epochSeen) {
			epochSeen = Guardian.epoch();
			quiet = 0;
			if (target != null && !target.isAlive()) {
				lastTargetPos = target.position();
				target = null;
				if (mode == Mode.HUNT)
					startCollect();
			}
			repath = 0;
			if (stage == Stage.WALK || stage == Stage.HOME)
				stopWalking();
		}
		if (mode == Mode.GUARD) {
			guardTick(p);
			return;
		}
		huntTick(mc, p);
	}

	// ------------------------------------------------------------------ fight for me

	private static void guardTick(LocalPlayer p) {
		// Guardian does the fighting (forced on while this runs); this only decides when it's over: 3 s of calm.
		if (++quiet >= 60)
			finish(kills() > 0 ? "All clear: killed " + kills() + " mob" + (kills() == 1 ? "" : "s") + ", nothing else is coming at you."
					: Guardian.epoch() != startEpoch ? "All clear: nothing's coming at you any more." : "Nothing's attacking you right now.");
	}

	// ------------------------------------------------------------------ hunt hostile mobs

	private static void huntTick(Minecraft mc, LocalPlayer p) {
		// Eating and resting come first.
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return;
		}
		if (FoodManager.hungry(p) && FoodManager.hasFood(p) && p.tickCount - lastEatTry > 200) {
			lastEatTry = p.tickCount;
			stopWalking();
			FoodManager.start();
			return;
		}
		if (stage != Stage.REST && p.getHealth() < 12 && stage != Stage.COLLECT) {
			stopWalking();
			if (target != null)
				Guardian.forget(target);
			target = null;
			stage = Stage.REST;
			BuildController.say(net.minecraft.network.chat.Component.literal("Low on health; resting before I hunt again.").withStyle(net.minecraft.ChatFormatting.GRAY));
		}
		switch (stage) {
			case REST -> {
				if (p.getHealth() >= 16 || (p.getFoodData().getFoodLevel() < 18 && !FoodManager.hasFood(p) && p.getHealth() >= 12))
					stage = Stage.SEEK; // healed (or can't heal: no food to keep the hunger bar up)
			}
			case COLLECT -> {
				if (collector == null || collector.tick()) {
					collector = null;
					stage = Stage.SEEK;
				}
			}
			case SEEK -> {
				Mob m = pick(p);
				if (m != null) {
					target = m;
					Guardian.hunt(m);
					stage = Stage.WALK;
					walkTicks = 0;
					repath = 0;
					bestDist = m.distanceTo(p);
					noProgress = 0;
					return;
				}
				if (Math.sqrt(p.blockPosition().distSqr(center)) > 8) {
					stage = Stage.HOME;
					repath = 0;
				}
			}
			case HOME -> {
				Mob m = (p.tickCount % 10 == 0) ? pick(p) : null;
				if (m != null) {
					stopWalking();
					stage = Stage.SEEK;
					return;
				}
				if (Math.sqrt(p.blockPosition().distSqr(center)) <= 4) {
					stopWalking();
					stage = Stage.SEEK;
					return;
				}
				if (--repath <= 0) {
					repath = 100;
					BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(center, 2));
				}
			}
			case WALK -> {
				Mob t = target;
				if (t == null || !t.isAlive() || t.isRemoved()) {
					if (t != null && !t.isAlive()) {
						lastTargetPos = t.position();
						target = null;
						startCollect();
						return;
					}
					target = null;
					stopWalking();
					stage = Stage.SEEK;
					return;
				}
				double d = t.distanceTo(p);
				if (horiz(t.blockPosition(), center) > RADIUS + 8) { // wandered off out of the hunting area
					Guardian.forget(t);
					target = null;
					stopWalking();
					stage = Stage.SEEK;
					return;
				}
				Guardian.hunt(t); // (kept marked; Guardian takes over once it's in sight within 16)
				if (d < bestDist - 1) {
					bestDist = d;
					noProgress = 0;
				} else if (++noProgress > 200) {
					giveUp(t);
					stopWalking();
					stage = Stage.SEEK;
					return;
				}
				if (--repath <= 0) {
					repath = 20; // it moves: re-path every second
					BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(t.blockPosition(), 2));
				}
				// Another one closer and coming? Guardian handles it as a threat anyway.
			}
		}
	}

	private static void startCollect() {
		stopWalking();
		collector = new DropCollector(new AABB(lastTargetPos, lastTargetPos).inflate(5, 3, 5), null, 120);
		stage = Stage.COLLECT;
	}

	/** The nearest huntable mob within the hunting area, or null. */
	private static @Nullable Mob pick(LocalPlayer p) {
		long now = System.currentTimeMillis();
		skip.values().removeIf(t -> t < now);
		var level = p.level();
		AABB area = new AABB(center).inflate(RADIUS, 24, RADIUS);
		Mob best = null;
		double bd = Double.MAX_VALUE;
		for (Mob m : level.getEntitiesOfClass(Mob.class, area, x -> x.isAlive())) {
			if (skip.containsKey(m.getUUID()) || !Guardian.huntable(m, p))
				continue;
			if (Guardian.inDangerZone(m.blockPosition()) || BaseData.inPen(m.blockPosition()))
				continue;
			double d = m.distanceToSqr(p);
			if (d < bd) {
				bd = d;
				best = m;
			}
		}
		return best;
	}

	private static double horiz(BlockPos a, BlockPos b) {
		double dx = a.getX() - b.getX(), dz = a.getZ() - b.getZ();
		return Math.sqrt(dx * dx + dz * dz);
	}

	private static void stopWalking() {
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
	}

	private static void finish(String msg) {
		finalMessage = msg;
		cancel();
	}

	/** Hunt mode's end message (stopped with N). */
	static String summary() {
		return kills() > 0 ? "Hunted " + kills() + " hostile mob" + (kills() == 1 ? "" : "s") + "." : "Hunting stopped.";
	}
}
