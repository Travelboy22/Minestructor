package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.goals.GoalXZ;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Keeps the player alive while the bot works: notices hostile mobs, then fights, flees, or digs an
 * emergency shelter, and hands control back when it's safe.
 *
 * <h2>Priority</h2>
 * {@link #tick()} runs FIRST every client tick (before the build, survival and project
 * controllers). It only acts while one of them is doing active work (or while it is itself active),
 * and not while the player sleeps in a bed (project mode). When it engages it calls
 * {@code suspendForThreat()} on all three controllers, closes windows, stops eating and cancels
 * Baritone. When the danger is over, {@link #release()} increments {@link #epoch()} and calls
 * {@code resumeAfterThreat()}; every job compares the epoch with the one it last saw and re-plans
 * its current step, since the fight may have moved the player far away. Project mode reuses the
 * same mechanism for its eating breaks ({@link #interruptJobs()}).
 *
 * <h2>Threat detection ({@link #threats})</h2>
 * A mob is "dangerous" if it's an {@code Enemy} (neutral mobs only once aggressive; endermen only
 * when provoked). It counts as a threat only when it's a DIRECT threat: within 3 blocks, or in line
 * of sight, coming for us ({@link #targetingMe}, or a creeper swelling / within 5) and able to reach
 * us (not more than 4 blocks above/below unless close or an archer), within
 * {@link BotConfig#watchRange} (archers: {@link #ARCHER_RANGE}). Water mobs (drowned, guardians) in
 * the water don't count while we're dry, and a drowned is only an "archer" with a trident. The
 * client can't see a mob's target, so {@link #targetingMe} infers it: the mob is aggressive or using
 * an item (drawing a bow) AND facing the player (view vector dot direction-to-player > 0.85).
 * Engagement happens when the nearest threat is within 8 blocks, when the player just got hurt, or
 * when an archer is aiming. Hostile mobs just wandering about are ignored.
 *
 * <h2>Air and water</h2>
 * Never fights while swimming (it flees to dry land instead), and whenever it's under water with
 * less than half its air it swims straight up before anything else.
 *
 * <h2>Danger zones ({@link #inDangerZone})</h2>
 * When it has to run from a crowd (more than it can take on), the crowd's centre
 * becomes a zone (radius 24) that gathering, hunting, fetching water and item recovery avoid for 5
 * minutes, so it doesn't walk straight back into the same mobs once it's safe.
 *
 * <h2>Modes</h2>
 * <ul>
 * <li><b>FIGHTING</b> (defense mode "fight", the mobs within 10 no stronger than it can take on, 
 *       health at least {@link BotConfig#fleeHearts}): equip the best sword/axe; targets far away
 *       (usually archers) are approached with Baritone {@code GoalNear} (re-pathed every second;
 *       if 6 re-paths make no progress, flee out of its line of fire instead); up close, the view
 *       tracks the target smoothly ({@link #trackLook}, max ~10°/tick), W is held to close in,
 *       attacks happen only at >= 92% attack charge, line of sight and aim within 25°. A swelling
 *       creeper makes it back off. A shield in the offhand is raised while an archer draws on us.
 *       Re-evaluated every second; fights longer than 60 s turn into fleeing.</li>
 *   <li><b>FLEEING</b>: sprint is temporarily allowed; Baritone heads for the base centre
 *       ({@code GoalXZ}) if outside the base, else {@code GoalRunAway(24)} from up to 8 threats.
 *       Calm (released) after 3 s with nothing within 16 blocks and no archer aiming.</li>
 *   <li><b>SHELTERING</b> (when cornered and {@link BotConfig#shelterEnabled}): dig two blocks
 *       straight down (only if those blocks are breakable, not containers, not near fluids, with a
 *       sturdy floor below), cap the hole by placing a block against a visible rim face from
 *       inside, wait (eating if hungry) until nothing is within 10 blocks for 10 s (max 5 min),
 *       open the cap and climb out with Baritone.</li>
 * </ul>
 * All camera movement uses smoothing ({@link SmoothLook} / {@link #trackLook}); movement keys are
 * always released when a mode ends ({@link #releaseKeys}).
 *
 * <h2>Porting notes</h2>
 * Entity APIs used: {@code Mob#isAggressive}, {@code isUsingItem}, {@code getViewVector},
 * {@code EnderMan#isCreepy}, {@code Creeper#getSwellDir/getSwelling}, {@code RangedAttackMob},
 * {@code NeutralMob}, {@code Enemy}; key mappings via {@code KeyMapping#setDown}.
 */
public final class Guardian {
	/** What the Guardian is doing (IDLE = not in control). */
	public enum Mode {
		IDLE, FIGHTING, FLEEING, SHELTERING
	}

	/** Emergency shelter steps. */
	private enum Shelter {
		DIG_FIRST, DIG_SECOND, CAP, WAIT, OPEN, CLIMB
	}

	/** Blocks fine for capping a hole (cheap, solid, don't fall). */
	/** Blocks fine for capping a hole (cheap, solid, don't fall). */
	private static final Set<Item> CAP_BLOCKS = Set.of(Items.DIRT, Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.STONE, Items.NETHERRACK, Items.ANDESITE,
			Items.DIORITE, Items.GRANITE, Items.TUFF, Items.DEEPSLATE, Items.BLACKSTONE, Items.END_STONE, Items.MUD, Items.CLAY, Items.OAK_PLANKS,
			Items.SPRUCE_PLANKS, Items.BIRCH_PLANKS);

	private static Mode mode = Mode.IDLE;
	/** Incremented whenever the Guardian gives control back; jobs compare it to know they were interrupted. */
	private static int epoch = 0;
	/** Ticks in the current mode, ticks of calm, a general timer, and health last tick (to detect hurt). */
	private static int modeTicks = 0;
	private static int calmTicks = 0;
	private static int timer = 0;
	private static float lastHealth = -1;
	/** The mob being fought, and how many threats are within 10 blocks. */
	private static @Nullable Mob target;
	private static int threatCount = 0;
	/** Whether sprint was force-enabled for fleeing, and the value to put back. */
	private static boolean sprintSet = false;
	/** True while holding jump to get back up for air. */
	private static boolean breathing = false;
	private static boolean savedSprint = false;

	private static Shelter shelter = Shelter.DIG_FIRST;
	/** Shelter progress: current step and the original feet position (the hole's top). */
	private static BlockPos shelterTop = BlockPos.ZERO;
	private static final SmoothLook look = new SmoothLook();
	private static boolean lookStarted = false;

	private Guardian() {
	}

	/** True while the Guardian is in control (jobs must not act). */
	public static boolean active() {
		return mode != Mode.IDLE;
	}

	/** Current mode. */
	public static Mode mode() {
		return mode;
	}

	/** Goes up every time a fight or escape ends, so jobs know to re-plan their walking. */
	public static int epoch() {
		return epoch;
	}

	/**
	 * Some other interruption stopped the jobs (project mode paused a task to eat): bump the epoch so
	 * every job re-plans its current step exactly as it does after a fight (re-path, re-open...).
	 */
	static void interruptJobs() {
		epoch++;
	}

	/** Sidebar text for the current mode. */
	public static String activity() {
		return switch (mode) {
			case IDLE -> "";
			case FIGHTING -> "Fighting " + (threatCount > 1 ? threatCount + " mobs" : "a " + entityName(target));
			case FLEEING -> "Running from " + threatCount + " mob" + (threatCount == 1 ? "" : "s") + (BaseData.hasBounds() && !inBase() ? " towards the base" : "");
			case SHELTERING -> switch (shelter) {
				case DIG_FIRST, DIG_SECOND -> "Digging an emergency shelter";
				case CAP -> "Sealing the shelter";
				case WAIT -> "Hiding until the mobs leave (" + threatCount + " nearby)";
				case OPEN, CLIMB -> "Climbing out of the shelter";
			};
		};
	}


	/** Lower-case display name of a mob ("zombie"). */
	private static String entityName(@Nullable Mob m) {
		return m == null ? "mob" : m.getType().getDescription().getString().toLowerCase(Locale.ROOT);
	}

	// ------------------------------------------------------------------ threat detection

	/** Hostile and actually dangerous right now: enemies, neutral mobs only once they're angry, endermen only when provoked. */
	static boolean dangerous(Mob m) {
		if (!m.isAlive())
			return false;
		if (m.getFirstPassenger() instanceof Mob r && r != m && r.isAlive() && r instanceof Enemy && !provoked(m))
			return false; // A mount carrying a hostile rider: the rider is the one to fight
		if (provoked(m) || blocking(m))
			return true; // It hit us (bee, llama, wolf...), or it's standing in our way
		if (m instanceof EnderMan e)
			return e.isCreepy();
		if (!(m instanceof Enemy))
			return false;
		if (m instanceof NeutralMob)
			return m.isAggressive();
		return true;
	}

	// ------------------------------------------------------------------ Fighting back, mobs in the way

	/**
	 * (feature request: "if a mob gets in the way, just hit it until it goes away or is dead; and if it
	 * attacks you, like a llama or a bee, kill it till it's dead"). Two kinds of mob that aren't hostile become
	 * targets for the normal fight code:
	 * <ul>
	 *   <li><b>Provoked</b>: it hurt us (the game's last attacker, a llama whose spit hit us, or an angry
	 *       neutral mob right next to us when we took damage). Fought until dead (remembered 2 minutes).</li>
	 *   <li><b>Blocking</b>: the bot has been trying to walk for 2 seconds without moving and a mob stands right
	 *       in front of it. Hit until it's 4+ blocks away or dead (remembered 20 seconds).</li>
	 * </ul>
	 * Never villagers, wandering traders, pets (tamed), named or leashed mobs, or other players.
	 */
	private static final java.util.Map<java.util.UUID, Long> provokedUntil = new java.util.HashMap<>();
	private static final java.util.Map<java.util.UUID, Long> blockingUntil = new java.util.HashMap<>();
	/** Ticks the bot has been trying to walk without getting anywhere (for {@link #blocking}). */
	private static int stuckTicks = 0;
	private static Vec3 stuckFrom = Vec3.ZERO;

	private static boolean provoked(Mob m) {
		Long t = provokedUntil.get(m.getUUID());
		return t != null && t > System.currentTimeMillis();
	}

	private static boolean blocking(Mob m) {
		Long t = blockingUntil.get(m.getUUID());
		LocalPlayer p = Minecraft.getInstance().player;
		return t != null && t > System.currentTimeMillis() && p != null && m.distanceTo(p) < 4;
	}

	/** True for mobs the bot may never attack on its own account. */
	private static boolean offLimits(Mob m, LocalPlayer player) {
		if (m.hasCustomName() || m.isLeashed())
			return true;
		// By class name (these classes moved packages between versions): villagers and traders, and pets.
		for (Class<?> c = m.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
			String n = c.getSimpleName();
			if (n.equals("AbstractVillager"))
				return true;
			if (n.equals("TamableAnimal") && call(m, "isTame"))
				return true;
			if (n.equals("AbstractHorse") && call(m, "isTamed"))
				return true;
		}
		return false;
	}

	/**
	 * A farm animal that's the player's: in a pen, in the base, or anywhere while husbandry runs. Never hit for standing in
	 * the way (Baritone walks round it or waits): a cow in the pen gate was being hit to clear the path.
	 */
	private static boolean ownAnimal(Mob m) {
		if (!(m instanceof net.minecraft.world.entity.animal.Animal))
			return false;
		BlockPos p = m.blockPosition();
		return HusbandryJob.isActive() || BaseData.inPen(p) || (BaseData.hasBounds() && BaseData.inBounds(p));
	}

	/** Calls a no-argument boolean method by name (false if it isn't there). */
	private static boolean call(Object o, String method) {
		try {
			return (Boolean) o.getClass().getMethod(method).invoke(o);
		} catch (Throwable t) {
			return false;
		}
	}

	/** Called every tick before threats are counted: notes who hurt us and who stands in our way. */
	private static void noteAttackersAndBlockers(LocalPlayer player, ClientLevel level, boolean hurt) {
		long now = System.currentTimeMillis();
		provokedUntil.values().removeIf(t -> t < now);
		blockingUntil.values().removeIf(t -> t < now);
		if (hurt) {
			Mob attacker = null;
			if (player.getLastHurtByMob() instanceof Mob m && m.isAlive() && m.distanceTo(player) < 16)
				attacker = m;
			if (attacker == null) // a llama's spit: its owner
				for (net.minecraft.world.entity.Entity spit : level.getEntities(player, player.getBoundingBox().inflate(2.5),
						e -> e.getClass().getSimpleName().equals("LlamaSpit")))
					if (spit instanceof net.minecraft.world.entity.TraceableEntity te && te.getOwner() instanceof Mob m && m.isAlive())
						attacker = m;
			if (attacker == null) { // an angry neutral mob right next to us (bee, wolf, golem, piglin...)
				double best = 4.5;
				for (Mob m : level.getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(4.5), m -> m.isAlive() && m.isAggressive()
						&& !(m instanceof Enemy && !(m instanceof NeutralMob)))) {
					double d = m.distanceTo(player);
					if (d < best) {
						best = d;
						attacker = m;
					}
				}
			}
			if (attacker != null && !offLimits(attacker, player) && !provoked(attacker)) {
				provokedUntil.put(attacker.getUUID(), now + 120_000);
				BuildController.say(net.minecraft.network.chat.Component.literal(attacker.getName().getString() + " attacked me; fighting back.")
						.withStyle(net.minecraft.ChatFormatting.RED));
			}
		}
		// Blocked: trying to walk (Baritone has a path) but not moving for 2 s, with a mob right in front.
		boolean walking = false;
		try {
			walking = baritone().getPathingBehavior().isPathing();
		} catch (Throwable ignored) {
		}
		if (!walking || active()) {
			stuckTicks = 0;
			stuckFrom = player.position();
			return;
		}
		if (player.position().distanceToSqr(stuckFrom) > 0.25) {
			stuckTicks = 0;
			stuckFrom = player.position();
			return;
		}
		if (++stuckTicks < 40)
			return;
		stuckTicks = 0;
		Vec3 look = Vec3.directionFromRotation(0, player.getYRot());
		for (Mob m : level.getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(1.8, 1.0, 1.8), m -> m.isAlive() && !offLimits(m, player) && !ownAnimal(m))) {
			Vec3 to = m.position().subtract(player.position());
			if (to.horizontalDistance() < 0.6 || to.normalize().dot(look) > 0.2) { // touching us, or ahead of us
				blockingUntil.put(m.getUUID(), now + 20_000);
				BuildController.say(net.minecraft.network.chat.Component.literal(m.getName().getString() + " is in my way; pushing it off.")
						.withStyle(net.minecraft.ChatFormatting.GRAY));
				break;
			}
		}
	}

	/** How far away archers (skeletons and the like) are noticed once they're aiming at us. */
	private static final double ARCHER_RANGE = 24;

	/** Dangerous mobs that can actually get at us (see class comment), nearest first. */
	private static List<Mob> threats(LocalPlayer player, ClientLevel level, double range) {
		// Only mobs that can actually get at us: in sight, or right next to us (not ones behind walls or in caves below).
		// Archers count from further away, but only once they've turned on us.
		double scan = Math.max(range, ARCHER_RANGE);
		// (test feedback): only DIRECT threats now. It used to go after any hostile mob in sight
		// (a drowned swimming in a lake, minding its own business), wasting health and nearly drowning.
		// A mob counts when it's right next to us, or when it's coming for us (in attack mode and facing
		// us) and can actually reach us. Water mobs only matter when we're in the water too (or they're
		// on top of us), and mobs far above or below can't get to us soon.
		boolean playerWet = player.isInWater();
		List<Mob> out = new ArrayList<>(level.getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(scan), m -> {
			if (!dangerous(m))
				return false;
			double d = m.distanceTo(player);
			if (d < 3)
				return true;
			if (provoked(m) || blocking(m)) // No need for it to look like it's coming
				return d <= Math.max(range, 16) && player.hasLineOfSight(m);
			// Phantoms (test feedback: "phantoms were fighting it and it was just ignoring them"):
			// they fly high, so the height rule below dropped them, and they don't show the usual attack
			// signs. One counts when it's close, swooping at us, or when we've just been hit.
			if (phantom(m))
				return d <= 24 && player.hasLineOfSight(m) && (d < 10 || swooping(m, player) || player.hurtTime > 0);
			if (aquatic(m) && m.isInWater() && !playerWet)
				return false;
			if (!player.hasLineOfSight(m))
				return false;
			boolean coming = targetingMe(m, player) || (m instanceof Creeper c && (c.getSwellDir() > 0 || d < 5))
					|| (slime(m) && d < 8 && facing(m, player)) // Slimes never show the "aggressive" flag
					|| (rider(m) && d < 16) || (spear(m) && d < 8 && facing(m, player)); // Horsemen, spears
			if (!coming)
				return false;
			if (!isArcher(m) && Math.abs(m.getY() - player.getY()) > 4 && d > 6)
				return false;
			return d <= range || isArcher(m);
		}));
		out.sort(Comparator.comparingDouble(m -> m.distanceToSqr(player)));
		return out;
	}

	/**
	 * Best guess at whether a mob has picked us as its target: it's in attack mode and facing us
	 * (an archer drawing its bow at us is a sure sign). The client can't see a mob's target
	 * directly, but it does see these.
	 */
	static boolean targetingMe(Mob m, LocalPlayer player) {
		if (!m.isAggressive() && !m.isUsingItem())
			return false;
		Vec3 view = m.getViewVector(1f).normalize();
		Vec3 toMe = player.getEyePosition().subtract(m.getEyePosition()).normalize();
		return view.dot(toMe) > 0.85;
	}

	/** True for a phantom. */
	static boolean phantom(Mob m) {
		return m.getType() == net.minecraft.world.entity.EntityTypes.PHANTOM;
	}

	/** A phantom diving at us: moving down and toward the player. */
	private static boolean swooping(Mob m, LocalPlayer player) {
		Vec3 v = m.getDeltaMovement();
		Vec3 toMe = player.position().subtract(m.position());
		return v.y < -0.05 && v.lengthSqr() > 0.01 && v.normalize().dot(toMe.normalize()) > 0.6;
	}

	/** Mobs that live in water (drowned, guardians): out of the water they rarely matter. */
	private static boolean aquatic(Mob m) {
		return m instanceof net.minecraft.world.entity.monster.zombie.Drowned || m instanceof net.minecraft.world.entity.monster.Guardian;
	}

	// ------------------------------------------------------------------ danger zones

	/** An area where there were too many mobs to handle; avoided by the jobs until {@code until}. */
	private record Zone(BlockPos center, int radius, long until) {
	}

	private static final List<Zone> zones = new ArrayList<>();

	/**
	 * True if {@code p} is in an area the bot recently had to run from (too many mobs). Jobs that choose
	 * where to go (gathering, hunting, fetching water, recovering items) skip such places for 5 minutes,
	 * so "too many mobs -> run -> safe -> back to work" doesn't walk straight back into the same crowd.
	 */
	public static boolean inDangerZone(BlockPos p) {
		long now = System.currentTimeMillis();
		zones.removeIf(z -> z.until() < now);
		for (Zone z : zones)
			if (z.center().distSqr(p) <= (double) z.radius() * z.radius())
				return true;
		return false;
	}

	/** Remembers the crowd we're running from as a zone to avoid (centre of the nearest few, radius 24). */
	private static void markDanger(LocalPlayer player) {
		List<Mob> near = threats(player, (ClientLevel) player.level(), BotConfig.watchRange);
		if (near.isEmpty())
			return;
		long x = 0, y = 0, z = 0;
		int n = Math.min(8, near.size());
		for (int i = 0; i < n; i++) {
			x += near.get(i).getBlockX();
			y += near.get(i).getBlockY();
			z += near.get(i).getBlockZ();
		}
		BlockPos c = new BlockPos((int) (x / n), (int) (y / n), (int) (z / n));
		zones.add(new Zone(c, 24, System.currentTimeMillis() + 5 * 60_000));
		BuildController.say(net.minecraft.network.chat.Component.literal("Too many mobs around " + BlockPlacer.fmt(c) + "; I'll stay away from there for a few minutes.")
				.withStyle(net.minecraft.ChatFormatting.GRAY));
	}

	/** Forgets all danger zones and wet zones (world change). */
	static void clearZones() {
		zones.clear();
		wetZones.clear();
	}

	/** Places where the bot ended up in water while working (see {@link #markWet}). */
	private static final List<Zone> wetZones = new ArrayList<>();

	/**
	 * Remembers a spot where work led into water (digging under water, a tree standing in a lake, low
	 * air): radius 8 for 10 minutes. Gathering and hunting skip targets there ({@link #inWetZone}).
	 * Farming is unaffected, since it needs water.
	 */
	static void markWet(BlockPos p) {
		wetZones.add(new Zone(p.immutable(), 8, System.currentTimeMillis() + 10 * 60_000));
	}

	/** True if {@code p} is in a recently marked wet zone. */
	static boolean inWetZone(BlockPos p) {
		long now = System.currentTimeMillis();
		wetZones.removeIf(z -> z.until() < now);
		for (Zone z : wetZones)
			if (z.center().distSqr(p) <= (double) z.radius() * z.radius())
				return true;
		return false;
	}

	/** True for ranged attackers (skeletons, strays, pillagers, witches...). */
	private static boolean isArcher(Mob m) {
		// (test feedback): drowned count as ranged attackers in the code, but only the ones holding a
		// trident can hit from afar; the rest were "archers" noticed from 24 blocks away.
		if (m instanceof net.minecraft.world.entity.monster.zombie.Drowned)
			return m.getMainHandItem().is(net.minecraft.world.item.Items.TRIDENT);
		return m instanceof RangedAttackMob;
	}

	/** Number of threats within {@code d} blocks. */
	private static int countWithin(List<Mob> threats, LocalPlayer player, double d) {
		int n = 0;
		for (Mob m : threats)
			if (m.distanceTo(player) <= d)
				n++;
		return n;
	}

	// ------------------------------------------------------------------ tick

	/** Called first every client tick: detects threats and runs the current mode (see class comment). */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		ClientLevel level = mc.level;
		if (player == null || level == null || mc.gameMode == null) {
			if (active())
				stop();
			lastHealth = -1;
			return;
		}
		// (test feedback: after dying in an emergency shelter it respawned and kept trying to dig out
		// of that hole 100 blocks away, forever). Death ends whatever the guard was doing, without
		// resuming anything; the project handles the respawn itself.
		if (player.isDeadOrDying()) {
			if (active())
				cleanup();
			lastHealth = -1;
			return;
		}
		// Also while the project paused ITSELF ("died 3 times", "I still need..."): the player may be away.
		boolean working = BuildController.isActiveWork() || SurvivalController.isRunning() || ProjectController.isRunning() || ProjectController.isResting()
				|| ProjectController.pausedByBot();
		float health = player.getHealth();
		boolean hurt = lastHealth >= 0 && health < lastHealth;
		lastHealth = health;
		if (!working && !active())
			return;
		// Asleep in a bed (project mode): the game doesn't allow sleeping with monsters close, and damage
		// wakes the player up, so there's nothing to do from bed. Fighting starts after waking if needed.
		if (player.isSleeping() && !active())
			return;
		noteKills();
		if ((BotConfig.defenseMode.equals("off") && !SurvivalController.forcesFight()) || player.getAbilities().invulnerable || player.getAbilities().instabuild) {
			if (active())
				release();
			return;
		}
		// Running out of air (under water, a fight in a lake): swim straight up first, nothing else.
		if (active() && player.isUnderWater() && player.getAirSupply() < player.getMaxAirSupply() * 0.5) {
			mc.options.keyUp.setDown(false);
			mc.options.keyJump.setDown(true);
			breathing = true;
			return;
		}
		if (breathing) {
			mc.options.keyJump.setDown(false);
			breathing = false;
		}
		noteAttackersAndBlockers(player, level, hurt);
		List<Mob> threats = threats(player, level, BotConfig.watchRange);
		threatCount = countWithin(threats, player, 10);
		danger = danger(threats, player);
		if (!active()) {
			Mob near = threats.isEmpty() ? null : threats.get(0);
			boolean archerAiming = false;
			for (Mob m : threats)
				if (isArcher(m) && targetingMe(m, player))
					archerAiming = true;
			// React to anything close, to an archer taking aim at us, or to anything in range once we're getting hurt.
			boolean phantomDiving = false;
			for (Mob m : threats)
				if (phantom(m) && (swooping(m, player) || m.distanceTo(player) <= 10))
					phantomDiving = true;
			boolean ours = near != null && (provoked(near) || blocking(near));
			// "Fight for me" / "Hunt hostile mobs": anything coming for us is fought straight away
			if (near != null && (near.distanceTo(player) <= 8 || hurt || archerAiming || phantomDiving || ours || SurvivalController.forcesFight()))
				engage(player, threats);
			return;
		}
		modeTicks++;
		switch (mode) {
			case FIGHTING -> fightTick(mc, player, threats);
			case FLEEING -> fleeTick(player, threats);
			case SHELTERING -> shelterTick(mc, player, level, threats);
			default -> {
			}
		}
	}

	/** Takes control from the jobs and starts fighting or fleeing. */
	private static void engage(LocalPlayer player, List<Mob> threats) {
		BuildController.suspendForThreat();
		SurvivalController.suspendForThreat();
		ProjectController.suspendForThreat();
		FoodManager.cancel();
		BlockVisit.close();
		baritone().getPathingBehavior().cancelEverything();
		modeTicks = 0;
		calmTicks = 0;
		if (shouldFight(player))
			startFight(player);
		else
			startFlee();
		Mob first = threats.isEmpty() ? null : threats.get(0);
		// Those already said why; and hunting mobs or standing guard, fighting is the job (no line per mob)
		boolean quiet = mode == Mode.FIGHTING && (SurvivalController.forcesFight() || first != null && (provoked(first) || blocking(first)));
		if (!quiet)
			BuildController.say(net.minecraft.network.chat.Component.literal(mode == Mode.FIGHTING ? "Hostile mob nearby; fighting it." : "Too many mobs; running away.")
					.withStyle(net.minecraft.ChatFormatting.RED));
	}

	/** Fight only in "fight" mode, when we can take them on (how strong they are, not how many). */
	private static boolean shouldFight(LocalPlayer player) {
		return canTakeOn(player, mode == Mode.FIGHTING ? 1.25 : 1.0); // already fighting: a little more before giving up
	}

	// ------------------------------------------------------------------ Fight when it stands a chance

	/*
	 * (user, 24 Oct 21:04: "i told it to fight for me and there were just like 8 slimes which it totally could have
	 * skilfully killed, just slowly back while hitting them, but it ran away, don't make it so fearful when it stands a
	 * chance"). The run-or-fight choice counted heads (more than "Fight at most", 4 for Fight for me, meant run). Now each
	 * mob within 10 blocks weighs what it can do to us, in zombies (danger): a small slime 0.1, a medium one 0.4, a big one
	 * 0.9; magma cubes a bit more; spiders, skeletons 1-1.2; witches, creepers 1.5-2; vindicators, brutes, ravagers, the
	 * warden far more. We can take on (capacity) "Fight at most" zombies, times our gear (sword tier, armor points, a
	 * shield: up to about 2.6x), times health (full from 16 health down to 0.35x), times 1.6 when the player asked for the
	 * fight (Fight for me, Hunt hostile mobs). Health under the "Run away at" hearts still means run (with Fight for me,
	 * under 3 hearts at most), except from mobs that can't really hurt (danger under 0.5). Once fighting it takes a
	 * quarter more before giving up (no flip-flopping), and while running it turns back to fight once the chasers are
	 * down to 80% of what it can take (slimes are slow; it outruns the big ones and fights the rest). In a crowd (2+ within
	 * 4.5 blocks) it backs away from their middle while hitting, so they come at it from the front one or two at a time.
	 */

	private static double danger = 0;

	/** What the mobs within 10 blocks can do to us, in zombies. */
	private static double danger(List<Mob> threats, LocalPlayer player) {
		double sum = 0;
		for (Mob m : threats)
			if (m.distanceTo(player) <= 10)
				sum += weight(m);
		return sum;
	}

	/** One mob, in zombies. */
	static double weight(Mob m) {
		double extra = (rider(m) ? 0.6 : 0) + (spear(m) ? 0.5 : 0); // A horseman charges; a spear reaches far
		return baseWeight(m) + extra;
	}

	private static double baseWeight(Mob m) {
		String id = m.getType().getDescriptionId();
		id = id.substring(id.lastIndexOf('.') + 1);
		if (slime(m)) {
			int size = Math.max(1, Math.round(m.getBbWidth() / 0.52f));
			boolean magma = id.contains("magma");
			return size <= 1 ? (magma ? 0.3 : 0.1) : size == 2 ? (magma ? 0.7 : 0.4) : (magma ? 1.4 : 0.9);
		}
		return switch (id) {
			case "silverfish", "endermite", "bat" -> 0.3;
			case "cave_spider" -> 0.9;
			case "zombie", "husk", "drowned", "zombie_villager", "spider" -> m.isBaby() ? 1.3 : 1.0;
			case "skeleton", "stray", "bogged", "pillager", "parched" -> 1.2;
			case "witch", "blaze", "hoglin", "zombified_piglin", "piglin" -> 1.5;
			case "creeper", "enderman", "zoglin", "wither_skeleton", "breeze" -> 2.0;
			case "vindicator", "evoker", "piglin_brute" -> 3.0;
			case "ravager" -> 5.0;
			case "warden", "wither", "ender_dragon", "elder_guardian" -> 50.0;
			default -> 1.2;
		};
	}

	/** How many zombies' worth we can take on right now (see the comment above). */
	private static double capacity(LocalPlayer player) {
		double gear = 1.0;
		int w = weaponScore(player.getMainHandItem());
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			w = Math.max(w, weaponScore(inv.getItem(i))); // (equipped when the fight starts)
		if (w > 0) {
			int tier = w % 10 == 0 ? 1 : w % 10; // 1 wood .. 6 netherite
			gear += (w >= 20 ? 0.15 : 0.05) + tier * 0.1;
		}
		gear += Math.min(20, player.getArmorValue()) / 20.0 * 0.8;
		boolean shield = player.getOffhandItem().is(Items.SHIELD);
		for (int i = 0; i < Inventory.INVENTORY_SIZE && !shield; i++)
			shield = inv.getItem(i).is(Items.SHIELD);
		if (shield)
			gear += 0.3;
		double health = Mth.clamp(player.getHealth() / 16.0, 0.35, 1.0);
		double asked = SurvivalController.forcesFight() ? 1.6 : 1.0;
		return BotConfig.fightMax * gear * health * asked;
	}

	/** True if we stand a chance against what's around (with {@code margin} times our capacity). */
	private static boolean canTakeOn(LocalPlayer player, double margin) {
		boolean forced = SurvivalController.forcesFight();
		if (!BotConfig.defenseMode.equals("fight") && !forced)
			return false;
		if (player.isInWater())
			return false; // never fight while swimming (slow swings, no air): get out to dry land first
		int floor = forced ? Math.min(BotConfig.fleeHearts, 3) * 2 : BotConfig.fleeHearts * 2;
		if (player.getHealth() < floor && danger >= 0.5)
			return false;
		return danger <= capacity(player) * margin;
	}

	/**
	 * (user, 24 Oct 21:13: "when the slimes are just a little too far away it'll just look at them instead of taking
	 * one step forward or simply looking and attacking something closer"). Two fixes: in a crowd (kite) a target just out
	 * of reach (over 2.8 to its hitbox) gets a step in when we're facing it (kiting only ever backed off or stood); and when
	 * the target can't be hit yet but the swing is ready, a threat within reach whose hitbox the crosshair is on (or
	 * within 15° of its middle), in sight, is hit instead (inSights). The camera isn't turned for it.
	 */
	private static @Nullable Mob inSights(LocalPlayer player, List<Mob> threats, Mob t) {
		Vec3 eye = player.getEyePosition();
		Vec3 view = player.getViewVector(1f);
		Vec3 end = eye.add(view.scale(REACH_HIT));
		Mob best = null;
		double bestGap = 99;
		for (Mob m : threats) {
			if (m == t)
				continue;
			double g = gap(player, m);
			if (g > REACH_HIT || !player.hasLineOfSight(m))
				continue;
			boolean onIt = m.getBoundingBox().inflate(0.1).clip(eye, end).isPresent();
			if (!onIt) {
				Vec3 to = m.getBoundingBox().getCenter().subtract(eye).normalize();
				onIt = view.dot(to) > Math.cos(Math.toRadians(15));
			}
			if (onIt && g < bestGap) {
				bestGap = g;
				best = m;
			}
		}
		return best;
	}


	// ------------------------------------------------------------------ fighting

	/** Enters FIGHTING with the best weapon in hand. */
	private static void startFight(LocalPlayer player) {
		mode = Mode.FIGHTING;
		modeTicks = 0;
		equipWeapon(player);
	}

	/** One tick of fighting (see class comment, and below). */
	private static void fightTick(Minecraft mc, LocalPlayer player, List<Mob> threats) {
		// Re-think every second: too many mobs or too hurt means run.
		if (modeTicks % 20 == 0 && !shouldFight(player)) {
			releaseKeys(mc);
			startFlee();
			return;
		}
		target = pickTarget(player, threats);
		if (target == null || target.distanceTo(player) > ARCHER_RANGE + 4) {
			releaseKeys(mc);
			stopApproach();
			if (++calmTicks > (SurvivalController.huntingMobs() ? 15 : 40)) // On to the next one sooner when hunting
				release();
			return;
		}
		calmTicks = 0;
		if (modeTicks > 1200) { // a long, losing fight: get out
			releaseKeys(mc);
			stopApproach();
			startFlee();
			return;
		}
		if (modeTicks % 20 == 1)
			equipShield(mc, player); // A carried shield goes in the off hand
		Mob t = target;
		double d = player.distanceTo(t);
		ClientLevel level = (ClientLevel) player.level();
		int arrowEta = incomingProjectile(player, level); // Ticks until something shot at us arrives (-1: none)

		// A phantom: no walking after it (it's in the air). Stand still behind the shield, keep it in view,
		// and hit it as it swoops in. It leaves and comes back; the fight ends once it's gone.
		if (phantom(t)) {
			stopApproach();
			setMove(mc, player, 0, 0);
			mc.options.keyJump.setDown(false);
			float off = trackLook(player, t.getBoundingBox().getCenter());
			if (d <= 3.2 && off < 30 && player.hasLineOfSight(t) && player.getAttackStrengthScale(0.5f) >= 0.9f && lowerShieldToHit(mc, player))
				hit(mc, player, t);
			else if (!(d <= 3.2 && off < 30))
				shield(mc, player, true);
			return;
		}

		// Far away (an archer, usually): walk up to it with Baritone, which handles the terrain safely; the shield up
		// while it draws on us or an arrow is on its way.
		// Only when it's alone out there and not coming to us anyway; with others about, or a mob walking up to us,
		// hold ground (the close-range footwork below) and let them come: walking at a crowd puts us in their reach.
		if (d > 5 && !closing(player, t) && crowdAround(player, threats, t) == 0) {
			setMove(mc, player, 0, 0);
			mc.options.keyJump.setDown(false);
			shield(mc, player, (isArcher(t) && t.isUsingItem() && targetingMe(t, player)) || (arrowEta >= 0 && arrowEta <= 12));
			if (--approachTimer <= 0) {
				approachTimer = 20;
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(t.blockPosition(), 2));
				// Not getting any closer (it's up on a ledge, across water...): get out of its line of fire instead.
				if (d >= lastApproachDist - 0.5 && ++stuckApproaches >= 6) {
					stopApproach();
					if (SurvivalController.huntingMobs() && provoked(t) && !targetingMe(t, player)) { // A hunted one out of reach: leave it
						MobHuntJob.giveUp(t);
						releaseKeys(mc);
						release();
						return;
					}
					startFlee();
					return;
				}
				if (d < lastApproachDist - 0.5)
					stuckApproaches = 0;
				lastApproachDist = d;
			}
			return;
		}
		stopApproach();
		float angleOff = trackLook(player, t.getBoundingBox().getCenter());
		boolean los = player.hasLineOfSight(t);
		double gap = gap(player, t); // Reach counts to its hitbox (a big slime is 2 blocks wide)
		boolean canHit = gap <= REACH_HIT && angleOff < 25 && los;
		float charge = player.getAttackStrengthScale(0.5f);
		boolean grounded = player.onGround() && !player.isInWater() && !player.onClimbable();
		mc.options.keySprint.setDown(false);
		if (player.isSprinting())
			player.setSprinting(false); // a sprinting hit can't be a critical one or sweep
		boolean shieldOk = hasShield(player);

		// A creeper whose fuse is lit within 6.5 blocks. With a shield and facing it: block it (a raised shield takes
		// the blast from the front). Otherwise: get away from it, everything else comes second.
		Creeper fuse = null;
		for (Mob m : threats)
			if (m instanceof Creeper c && swelling(c) && m.distanceTo(player) < 6.5 && (fuse == null || m.distanceTo(player) < fuse.distanceTo(player)))
				fuse = c;
		boolean blockBlast = fuse != null && fuse == t && shieldOk && angleOff < 40 && d < 5.5;
		boolean escaping = fuse != null && !blockBlast;
		if (t instanceof Creeper && creeperBackoff > 0)
			creeperBackoff--;

		// --- Movement: one push from the target (keep it just outside its own reach, inside ours), plus a push
		// away from every other mob that's close enough to hit us (stronger for the ones that hurt more, wherever they are:
		// beside or behind us too), plus a wide berth round creepers. Turned into the movement keys relative to the view.
		Vec3 move = steer(player, t, threats, fuse, escaping, d, charge, angleOff);
		Vec3 f = viewFlat(player), l = new Vec3(f.z, 0, -f.x);
		boolean roomToStrafe = true; // Never strafe into another mob
		for (Mob m : threats)
			if (m != t && bbGap(player, m) < 4)
				roomToStrafe = false;
		if (move.lengthSqr() < 0.09 && !escaping && roomToStrafe && (isArcher(t) || charge < 0.6f)) {
			if (--strafeTimer <= 0) { // nothing to step for: strafe (arrows and lunges miss), side switched every 1.5-2.5 s
				strafeSide = -strafeSide;
				strafeTimer = 30 + player.getRandom().nextInt(20);
			}
			move = move.add(l.scale(0.6 * strafeSide));
		}
		double af = move.dot(f), al = move.dot(l);
		int fwd = af > 0.3 ? 1 : af < -0.3 ? -1 : 0;
		int side = al > 0.3 ? 1 : al < -0.3 ? -1 : 0;
		setMove(mc, player, fwd, side);
		mc.options.keyJump.setDown(player.horizontalCollision && grounded && (fwd > 0 || escaping)); // a step in the way

		// --- Shield first where it has to be: the blast, something shot at us landing within half a second (it takes 5
		// ticks to come up), an archer close by drawing on us (unless our swing is ready first).
		boolean projectile = arrowEta >= 0 && arrowEta <= 10;
		boolean archerDraw = isArcher(t) && t.isUsingItem() && targetingMe(t, player) && !(canHit && charge >= 0.95f);
		if (shieldOk && (blockBlast || projectile || archerDraw)) {
			shield(mc, player, true);
			return;
		}

		// --- The swing. Several mobs in reach: hit from the ground (a full-charge ground hit with a sword sweeps all of
		// them). One that can't hit us yet: a critical hit (half again the damage) by jumping when the swing is nearly ready
		// and hitting on the way down. Always at full charge (a half-charged swing does a fraction of the damage).
		boolean othersClose = false;
		for (Mob m : threats)
			if (m != t && bbGap(player, m) < 2.5)
				othersClose = true;
		boolean critOk = !escaping && !othersClose && !(t instanceof Creeper) && !isArcher(t) && bbGap(player, t) > meleeReach(t) + 0.2
				&& player.getFoodData().getFoodLevel() > 6 && headroom(player);
		if (critOk && grounded && charge >= 0.78f && gap <= REACH_HIT + 0.3 && angleOff < 30 && !player.isUsingItem()) {
			mc.options.keyJump.setDown(true); // up; the hit comes on the way down
			critJump = true;
			return;
		}
		boolean falling = !player.onGround() && player.getDeltaMovement().y < 0 && player.fallDistance > 0;
		if (critJump && !player.onGround() && !falling)
			return; // still going up: wait for the top
		if (canHit && charge >= 0.92f && (falling || !critJump || player.onGround()) && lowerShieldToHit(mc, player)) {
			hit(mc, player, t);
			if (t instanceof Creeper)
				creeperBackoff = 14; // knocked back: keep out of its trigger range till the next swing
			critJump = false;
			return;
		}
		// The target is out of reach but another one is in reach under the crosshair: hit that one meanwhile
		if (!canHit && charge >= 0.92f && !critJump) {
			Mob alt = inSights(player, threats, t);
			if (alt != null && lowerShieldToHit(mc, player)) {
				hit(mc, player, alt);
				return;
			}
		}
		if (player.onGround())
			critJump = false;
		// Between swings, the shield up only when something in front can hit us right now (blocking slows
		// walking to a crawl, so otherwise stepping out of reach is better); up straight after the swing so it's ready
		// (5 ticks) well before the next.
		boolean meleeFront = false;
		for (Mob m : threats)
			if (!(m instanceof Creeper) && bbGap(player, m) <= meleeReach(m) + 0.4 && offAngle(player, m) < 70)
				meleeFront = true;
		shield(mc, player, shieldOk && meleeFront && charge < 0.8f && !escaping);
	}

	// ------------------------------------------------------------------ Footwork

	/*
	 * (user, 24 Oct 21:18: "it's getting reamed by these mobs. needs to take into account the direction it's facing
	 * when fighting mobs, also the zombie was really destroying it, and the creeper was all it could focus on"). The close
	 * fight was rebuilt round one movement vector (steer):
	 *  - the target: kept just outside ITS melee reach (a zombie hits when the gap between hitboxes is under about 0.83,
	 *    a slime by its size) and inside ours (2.65 between hitboxes); a creeper target at 3.05-3.4 blocks, centre to
	 *    centre (its fuse lights inside 3), closing only when the swing is nearly ready, backing out for 14 ticks after
	 *    each hit;
	 *  - every other mob near enough to hit us soon pushes us away from it, weighted by how much it hurts and how close it
	 *    is, wherever it stands (beside or behind us as much as in front): the bot side-steps or backs out of a pincer
	 *    instead of trading hits with two;
	 *  - creepers: a quiet one closer than 4.5 blocks pushes us off (hard by 3, where its fuse lights); a lit one (fuse) within 6.5 makes the escape the main
	 *    thing (straight away from it, the others only nudge), unless we carry a shield and face it within 5.5, which
	 *    blocks the blast;
	 *  - strafing only when there's nothing to step for.
	 * Targets: creepers no longer jump the queue. A quiet creeper scores high only near its trigger range (to knock it
	 * back), a lit one only when we can block it; a zombie hitting us now outranks a creeper 4 blocks off. The shield
	 * between swings comes up only when something in front of us can hit us now (a raised shield slows walking to a crawl:
	 * otherwise stepping out of reach is better), right after the swing so it's up in time. Crit jumps only when nothing
	 * else is within 2.5 blocks and the target can't hit us yet (no time hanging in the air next to a zombie).
	 */

	/** True while a creeper's fuse is burning. */
	static boolean swelling(Creeper c) {
		return c.getSwellDir() > 0 || c.getSwelling(0f) > 0.05f;
	}

	/** The flat view direction. */
	private static Vec3 viewFlat(LocalPlayer player) {
		float yaw = player.getYRot() * Mth.DEG_TO_RAD;
		return new Vec3(-Mth.sin(yaw), 0, Mth.cos(yaw));
	}

	/** Degrees between where we look (sideways) and the mob. */
	private static double offAngle(LocalPlayer player, Mob m) {
		Vec3 to = m.position().subtract(player.position());
		if (to.horizontalDistanceSqr() < 1e-4)
			return 0;
		float want = (float) (Mth.atan2(-to.x, to.z) * Mth.RAD_TO_DEG);
		return Math.abs(Mth.wrapDegrees(want - player.getYRot()));
	}

	/** Gap between our hitbox and its, sideways (and up/down when they don't overlap in height). */
	static double bbGap(LocalPlayer player, net.minecraft.world.entity.Entity m) {
		net.minecraft.world.phys.AABB a = player.getBoundingBox(), b = m.getBoundingBox();
		double dx = Math.max(0, Math.max(a.minX - b.maxX, b.minX - a.maxX));
		double dz = Math.max(0, Math.max(a.minZ - b.maxZ, b.minZ - a.maxZ));
		double dy = Math.max(0, Math.max(a.minY - b.maxY, b.minY - a.maxY));
		return Math.sqrt(dx * dx + dz * dz + dy * dy);
	}

	/** How far (hitbox to hitbox) its melee hit reaches: about 0.83 for most mobs; slimes by size; 0 if it doesn't melee. */
	static double meleeReach(Mob m) {
		if (slime(m)) {
			int size = Math.max(1, Math.round(m.getBbWidth() / 0.52f));
			return Math.max(0.1, 0.6 * size - (m.getBbWidth() / 2 + 0.3));
		}
		if (spear(m))
			return 3.2; // A spear reaches about as far as our sword: no staying out of it
		return 0.83; // the game's melee reach: the attacker's hitbox grown by sqrt(2.04) - 0.6 sideways
	}

	/** Where to move this tick (see the comment above), as a flat vector; small means stay. */
	private static Vec3 steer(LocalPlayer player, Mob t, List<Mob> threats, @Nullable Creeper fuse, boolean escaping, double d, float charge, float angleOff) {
		Vec3 me = player.position();
		Vec3 move = Vec3.ZERO;
		if (escaping && fuse != null)
			move = away(me, fuse).scale(3.0);
		else if (t instanceof Creeper) {
			if (d < 3.05 || (creeperBackoff > 0 && d < 4.5))
				move = away(me, t).scale(1.2);
			else if (d > 3.4 && charge >= 0.8f && angleOff < 40 && clearToward(player, threats, t))
				move = away(me, t).scale(-1.0);
		} else if (spear(t) || rider(t)) {
			// A spear outreaches the gap we'd keep from a zombie: get in close and hit (the swing is faster than
			// its jab), and side-step a charge (its mount coming at us fast) instead of standing in its path.
			double bg = bbGap(player, t);
			if (bg > 1.6 && angleOff < 40 && clearToward(player, threats, t) && !charging(player, t))
				move = away(me, t).scale(-1.0);
			else if (bg < 0.4)
				move = away(me, t).scale(0.8);
			if (charging(player, t)) {
				Vec3 a = away(me, t);
				Vec3 perp = new Vec3(-a.z, 0, a.x).scale(strafeSide);
				move = move.add(perp.scale(2.2));
			}
		} else {
			double bg = bbGap(player, t);
			double hi = 2.45; // our reach between hitboxes is about 2.65
			double lo = Math.min(meleeReach(t) + 0.6, hi - 0.2);
			if (bg < lo)
				move = away(me, t).scale(1.5 + 2 * (lo - bg));
			else if (bg > hi && angleOff < 40 && !closing(player, t) && clearToward(player, threats, t))
				move = away(me, t).scale(-1.0); // A step in only if it isn't coming anyway and nobody else is that way
		}
		for (Mob m : threats) {
			if (m == t || m == fuse)
				continue;
			double push = 0;
			if (m instanceof Creeper c) {
				double dc = m.distanceTo(player);
				if (swelling(c) && dc < 7)
					push = 2.5;
				else if (dc < 4.5)
					push = (4.5 - dc); // its fuse lights inside 3: 1.5 there
			} else if (meleeReach(m) > 0) {
				// Out of arm's reach first. A wide zone (its reach + 2: it walks into reach in about a second),
				// pushing harder the closer it gets, enough to beat any pull toward the target.
				double bg = bbGap(player, m);
				double r = meleeReach(m) + 2.0;
				if (bg < r) {
					double k = (r - bg) / r;
					push = Mth.clamp(weight(m), 0.4, 2.0) * (1.0 + 3.0 * k * k);
				}
			}
			if (push > 0)
				move = move.add(away(me, m).scale(escaping ? push * 0.4 : push));
		}
		// Three or more within 5 blocks: back away from the middle of them as well, so they string out and come
		// at us from one side.
		double cx = 0, cz = 0;
		int n = 0;
		for (Mob m : threats)
			if (!(m instanceof Creeper) && m.distanceTo(player) <= 5) {
				cx += m.getX();
				cz += m.getZ();
				n++;
			}
		if (n >= 3) {
			Vec3 a = new Vec3(me.x - cx / n, 0, me.z - cz / n);
			if (a.lengthSqr() > 1e-4)
				move = move.add(a.normalize().scale(1.2));
		}
		return move;
	}

	/*
	 * (user, 24 Oct 21:28: "it's running into crowds of zombies, it's gotta prioritize staying out of arm's reach of
	 * zombies"). Staying out of reach now comes first: every other melee mob pushes from its reach + 2 blocks (not + 0.9),
	 * the push growing steeply as it closes (up to 4x its weight), always stronger than the pull toward the target; the
	 * target itself is kept 0.6 outside its reach. The bot no longer walks toward its target when the target is walking up
	 * to us anyway (closing: coming at us, a slime facing us, or moving toward us) or when another mob stands that way
	 * (clearToward); with 3+ mobs within 5 it also backs away from their middle. A far target (over 5) is walked to with
	 * Baritone only when it's alone (crowdAround) and not coming: walking at a crowd was how it ended up inside one.
	 * Strafing only with nothing else within 4.
	 */

	/*
	 * (user, 24 Oct 21:30: "it doesn't know how to fight the zombie on zombie horse mobs, it just stands there and
	 * waits to be hit"). A zombie riding a zombie horse never raises the "aggressive" flag the threat check looks for, so
	 * it only counted once within 3 blocks, and its spear hits from further than that. Now: a hostile mob riding
	 * something (rider) counts as coming for us within 16 blocks, one holding a spear (spear) within 8 when facing us;
	 * the mount itself isn't a threat while a hostile rides it (the rider is hit; it sits up high, the aim goes to its
	 * middle); weight +0.6 for a rider, +0.5 for a spear; a spear's reach counts as 3.2 between hitboxes, so instead of
	 * keeping out of it the bot closes in under it and hits, and when the mount comes at us fast (charging: over 0.25
	 * blocks a tick toward us) it side-steps across its path. They count as closing (the far branch doesn't walk at them).
	 */

	/** A hostile mob riding something (a zombie on a zombie horse, a skeleton on a spider...). */
	static boolean rider(Mob m) {
		return m.isPassenger() && m.getVehicle() != null && m instanceof Enemy;
	}

	/** Holding a spear (by item id: the class and the items are new). */
	static boolean spear(Mob m) {
		ItemStack s = m.getMainHandItem();
		return !s.isEmpty() && net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(s.getItem()).getPath().endsWith("spear");
	}

	/** It (or what it rides) is coming at us fast: a charge. */
	private static boolean charging(LocalPlayer player, Mob t) {
		net.minecraft.world.entity.Entity body = t.getVehicle() != null ? t.getVehicle() : t;
		Vec3 v = body.getDeltaMovement();
		Vec3 to = new Vec3(player.getX() - body.getX(), 0, player.getZ() - body.getZ());
		if (to.lengthSqr() < 1e-4 || to.length() > 10)
			return false;
		return new Vec3(v.x, 0, v.z).dot(to.normalize()) > 0.25;
	}

	/** The mob is coming to us anyway: in attack mode facing us, a slime facing us, or moving our way. */
	private static boolean closing(LocalPlayer player, Mob t) {
		if (isArcher(t))
			return false; // archers keep their distance; they have to be walked up to
		if (targetingMe(t, player) || (slime(t) && facing(t, player)) || rider(t)) // Horsemen come to us
			return true;
		Vec3 v = t.getDeltaMovement();
		Vec3 to = player.position().subtract(t.position());
		to = new Vec3(to.x, 0, to.z);
		return to.lengthSqr() > 1e-4 && new Vec3(v.x, 0, v.z).dot(to.normalize()) > 0.04;
	}

	/** Other threats (not the target) within 8 blocks of us. */
	private static int crowdAround(LocalPlayer player, List<Mob> threats, Mob t) {
		int n = 0;
		for (Mob m : threats)
			if (m != t && m.distanceTo(player) <= 8)
				n++;
		return n;
	}

	/** Nobody else stands between us and the target (within reach + 2.5 of us, toward it). */
	private static boolean clearToward(LocalPlayer player, List<Mob> threats, Mob t) {
		Vec3 dir = new Vec3(t.getX() - player.getX(), 0, t.getZ() - player.getZ());
		if (dir.lengthSqr() < 1e-4)
			return true;
		dir = dir.normalize();
		for (Mob m : threats) {
			if (m == t)
				continue;
			Vec3 to = new Vec3(m.getX() - player.getX(), 0, m.getZ() - player.getZ());
			if (to.lengthSqr() < 1e-4)
				return false;
			if (bbGap(player, m) < meleeReach(m) + 2.5 + (m instanceof Creeper ? 1.5 : 0) && to.normalize().dot(dir) > 0.2)
				return false;
		}
		return true;
	}

	/** The nearest mob (not a creeper) standing between us and {@code t}, as clearToward sees it; null if none. */
	private static @Nullable Mob blockerToward(LocalPlayer player, List<Mob> threats, Mob t) {
		Vec3 dir = new Vec3(t.getX() - player.getX(), 0, t.getZ() - player.getZ());
		if (dir.lengthSqr() < 1e-4)
			return null;
		dir = dir.normalize();
		Mob best = null;
		double bestGap = 99;
		for (Mob m : threats) {
			if (m == t || m instanceof Creeper)
				continue;
			Vec3 to = new Vec3(m.getX() - player.getX(), 0, m.getZ() - player.getZ());
			double g = bbGap(player, m);
			boolean inWay = to.lengthSqr() < 1e-4 || (g < meleeReach(m) + 2.5 && to.normalize().dot(dir) > 0.2);
			if (inWay && g < bestGap) {
				bestGap = g;
				best = m;
			}
		}
		return best;
	}

	/** Flat unit vector from {@code m} toward {@code me}. */
	private static Vec3 away(Vec3 me, Mob m) {
		Vec3 v = new Vec3(me.x - m.getX(), 0, me.z - m.getZ());
		double len = v.length();
		return len < 1e-3 ? new Vec3(1, 0, 0) : v.scale(1 / len);
	}

	// ------------------------------------------------------------------ Fighting well

	/*
	 * (user, 24 Oct 20:44: "make sure the self defence and angry mob hunting code is as good as you can make it, it
	 * can use shields and swords, and times incoming projectiles from skeletons, knows when a creeper will blow up and
	 * shields, hits at the perfect timing to get the good damage, everything"). On top of the fight loop above:
	 *  - a shield found in the inventory goes to the off hand when a fight starts (equipShield);
	 *  - arrows, tridents, fireballs and the like flying at us are tracked (incomingProjectile: where each one passes us
	 *    and when): the shield comes up when one lands within half a second (the shield needs 5 ticks to come up);
	 *  - an archer drawing on us close by: shield up until its shot is gone, unless our swing is ready first;
	 *  - creepers: swelling and within 5.5 blocks, shield up facing it and step back (a raised shield blocks the blast
	 *    from the front); not swelling, a hit when the swing is ready, then 14 ticks backing out of its 3-block
	 *    trigger range; it only closes in when the next swing is nearly ready;
	 *  - every hit at full charge (a half-charged swing does a fraction of the damage); with one mob in reach, a jump
	 *    when the charge is nearly full and the hit on the way down (a critical hit, 1.5x); with several, ground hits
	 *    (a sword's sweep hits them all);
	 *  - spacing at the edge of our reach (3 blocks; most mobs hit from about 2), and strafing round archers and while
	 *    the swing charges, side switched every 1.5-2.5 s;
	 *  - no movement key is pressed toward a drop, lava, fire, cactus or the like (safeStep): a fight never walks it off a
	 *    ledge;
	 *  - the shield is lowered a tick before each hit (lowerShieldToHit) and raised while waiting for the next one.
	 * The camera turns exactly as before (trackLook, ~10°/tick at most, eased): nothing here snaps it.
	 */

	// ------------------------------------------------------------------ Fight-for-me, mob hunting, slimes

	/*
	 * The Survival tab's "Fight for me" and "Hunt hostile mobs" (MobHuntJob). While either runs
	 * (SurvivalController.forcesFight) the guard fights whatever the "Mobs:" setting says, takes on up to 4 at once, and
	 * engages anything coming for us at once (not only within 8). Hunted mobs are marked like a mob that hit us (hunt),
	 * so they're fought though they haven't noticed us; one it can't get closer to is handed back (MobHuntJob.giveUp)
	 * instead of running away. Slimes and magma cubes never raise the "aggressive" flag other mobs show, so one counts
	 * as coming for us when it's within 8 and facing us. Reach is measured from the eyes to the hitbox, as the game does
	 * (gap), so wide mobs are hit from where they can be. Kills (a mob we hit that then died) are counted (kills).
	 */

	private static @Nullable Mob lastHit;
	private static int killCount = 0;

	/** Mobs we hit that then died, since the game started. */
	static int kills() {
		return killCount;
	}

	private static void noteKills() {
		Mob m = lastHit;
		if (m != null && (m.isDeadOrDying() || m.isRemoved())) {
			if (m.isDeadOrDying())
				killCount++;
			lastHit = null;
		}
	}

	/** Marks a mob to be fought though it hasn't noticed us (hunting). */
	static void hunt(Mob m) {
		provokedUntil.put(m.getUUID(), System.currentTimeMillis() + 30_000);
	}

	/** Takes a hunt mark off again. */
	static void forget(Mob m) {
		provokedUntil.remove(m.getUUID());
	}

	/**
	 * A hostile mob worth hunting: a monster that isn't neutral (no endermen, piglins, zombified piglins), not one that
	 * flies out of reach or lives in water (ghasts, phantoms, vexes, blazes, guardians, drowned in the water), not a
	 * boss or the warden, not named or leashed. Slimes and magma cubes of every size count (the small ones drop the
	 * slimeballs).
	 */
	static boolean huntable(Mob m, LocalPlayer player) {
		if (!m.isAlive() || !(m instanceof Enemy) || m instanceof NeutralMob || m instanceof EnderMan || offLimits(m, player))
			return false;
		if (aquatic(m) && m.isInWater())
			return false;
		if (m.getFirstPassenger() instanceof Mob r && r instanceof Enemy && r.isAlive())
			return false; // Hunt the rider, not its mount
		for (Class<?> c = m.getClass(); c != null && c != Object.class; c = c.getSuperclass())
			switch (c.getSimpleName()) {
				case "Ghast", "Phantom", "Vex", "Blaze", "Shulker", "Warden", "WitherBoss", "EnderDragon", "AbstractPiglin", "Guardian" -> {
					return false;
				}
				default -> {
				}
			}
		return true;
	}

	/** A slime or magma cube (by class name: the classes moved packages between versions). */
	static boolean slime(Mob m) {
		for (Class<?> c = m.getClass(); c != null && c != Object.class; c = c.getSuperclass())
			if (c.getSimpleName().equals("Slime"))
				return true;
		return false;
	}

	/** It's turned toward us (sideways only). */
	private static boolean facing(Mob m, LocalPlayer player) {
		Vec3 view = Vec3.directionFromRotation(0, m.getYRot());
		Vec3 to = player.position().subtract(m.position());
		to = new Vec3(to.x, 0, to.z);
		return to.lengthSqr() < 1e-4 || view.dot(to.normalize()) > 0.7;
	}

	/** Distance from our eyes to the nearest point of its hitbox: what the game's reach is measured to. */
	private static double gap(LocalPlayer player, net.minecraft.world.entity.Entity t) {
		Vec3 eye = player.getEyePosition();
		net.minecraft.world.phys.AABB b = t.getBoundingBox();
		Vec3 near = new Vec3(Mth.clamp(eye.x, b.minX, b.maxX), Mth.clamp(eye.y, b.minY, b.maxY), Mth.clamp(eye.z, b.minZ, b.maxZ));
		return eye.distanceTo(near);
	}

	/** Our reach for a hit (vanilla 3, a little under for margin). */
	private static final double REACH_HIT = 2.95;
	private static int creeperBackoff = 0, strafeTimer = 0, strafeSide = 1;
	private static boolean critJump = false;

	/** Hits {@code t} now (the shield already down). */
	private static void hit(Minecraft mc, LocalPlayer player, Mob t) {
		lastHit = t; // For the kill count
		mc.gameMode.attack(player, t);
		player.swing(InteractionHand.MAIN_HAND);
	}

	/** True if a shield is in the off hand. */
	private static boolean hasShield(LocalPlayer player) {
		return player.getOffhandItem().is(Items.SHIELD);
	}

	/** Holds the shield up (or lets it down). */
	private static void shield(Minecraft mc, LocalPlayer player, boolean up) {
		mc.options.keyUse.setDown(up && hasShield(player));
	}

	/** Lets the shield down to swing; true once it's down (a swing while blocking would be lost). */
	private static boolean lowerShieldToHit(Minecraft mc, LocalPlayer player) {
		mc.options.keyUse.setDown(false);
		return !player.isUsingItem();
	}

	/** Puts a shield from the inventory in the off hand (whatever was there takes its place). */
	private static void equipShield(Minecraft mc, LocalPlayer player) {
		if (hasShield(player) || mc.gameMode == null || player.isUsingItem())
			return;
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			if (!inv.getItem(i).is(Items.SHIELD))
				continue;
			int menuSlot = Inventory.isHotbarSlot(i) ? 36 + i : i; // the player menu's slot for this inventory slot
			mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, menuSlot, 40, ContainerInput.SWAP, player); // 40: the off hand
			return;
		}
	}

	/** Projectiles that hurt: arrows, tridents, fireballs, wither skulls, llama spit, shulker bullets. */
	private static final Set<net.minecraft.world.entity.EntityType<?>> PROJECTILES = Set.of(net.minecraft.world.entity.EntityTypes.ARROW,
			net.minecraft.world.entity.EntityTypes.SPECTRAL_ARROW, net.minecraft.world.entity.EntityTypes.TRIDENT, net.minecraft.world.entity.EntityTypes.FIREBALL,
			net.minecraft.world.entity.EntityTypes.SMALL_FIREBALL, net.minecraft.world.entity.EntityTypes.WITHER_SKULL, net.minecraft.world.entity.EntityTypes.LLAMA_SPIT,
			net.minecraft.world.entity.EntityTypes.SHULKER_BULLET);

	/**
	 * Ticks until the soonest projectile flying at us arrives (-1: none): its straight line passes within 1.4 blocks of our
	 * middle within the next second. Not our own, not one lying still.
	 */
	private static int incomingProjectile(LocalPlayer player, ClientLevel level) {
		Vec3 me = player.getBoundingBox().getCenter();
		int best = -1;
		for (net.minecraft.world.entity.Entity e : level.getEntities(player, player.getBoundingBox().inflate(32), x -> PROJECTILES.contains(x.getType()))) {
			if (e instanceof net.minecraft.world.entity.TraceableEntity te && te.getOwner() == player)
				continue;
			Vec3 v = e.getDeltaMovement();
			double vv = v.lengthSqr();
			if (vv < 0.04)
				continue; // lying in the ground
			Vec3 rel = me.subtract(e.position());
			double tClosest = rel.dot(v) / vv;
			if (tClosest < 0 || tClosest > 20)
				continue;
			Vec3 at = e.position().add(v.scale(tClosest));
			if (at.distanceTo(me) > 1.4)
				continue;
			int eta = (int) Math.ceil(tClosest);
			if (best < 0 || eta < best)
				best = eta;
		}
		return best;
	}

	/** Room above the head for a jump (no ceiling two blocks up). */
	private static boolean headroom(LocalPlayer player) {
		BlockPos up = player.blockPosition().above(2);
		return player.level().getBlockState(up).getCollisionShape(player.level(), up).isEmpty();
	}

	/**
	 * Presses the movement keys: {@code fwd} 1 forward, -1 back, 0 neither; {@code side} 1 left, -1 right, 0 neither
	 * (relative to the view). A key whose step would lead off a drop or into something that hurts is left up.
	 */
	private static void setMove(Minecraft mc, LocalPlayer player, int fwd, int side) {
		float yaw = player.getYRot() * Mth.DEG_TO_RAD;
		Vec3 f = new Vec3(-Mth.sin(yaw), 0, Mth.cos(yaw));
		Vec3 l = new Vec3(f.z, 0, -f.x);
		mc.options.keyUp.setDown(fwd > 0 && safeStep(player, f));
		mc.options.keyDown.setDown(fwd < 0 && safeStep(player, f.scale(-1)));
		mc.options.keyLeft.setDown(side > 0 && safeStep(player, l));
		mc.options.keyRight.setDown(side < 0 && safeStep(player, l.scale(-1)));
	}

	/** True if a step in direction {@code dir} keeps solid, harmless ground under the feet (no drop of more than 2). */
	private static boolean safeStep(LocalPlayer player, Vec3 dir) {
		var level = player.level();
		BlockPos next = BlockPos.containing(player.getX() + dir.x * 0.9, player.getY() + 0.01, player.getZ() + dir.z * 0.9);
		for (BlockPos q : new BlockPos[] { next, next.above() }) {
			BlockState s = level.getBlockState(q);
			if (hurts(s))
				return false;
		}
		for (int down = 1; down <= 3; down++) {
			BlockPos q = next.below(down);
			BlockState s = level.getBlockState(q);
			if (hurts(s) || !s.getFluidState().isEmpty() && s.getFluidState().is(net.minecraft.tags.FluidTags.LAVA))
				return false;
			if (!s.getCollisionShape(level, q).isEmpty())
				return true; // ground within a short drop
			if (!s.getFluidState().isEmpty())
				return true; // water breaks the fall
		}
		return false; // a long drop
	}

	/** Blocks that hurt to stand in or on. */
	private static boolean hurts(BlockState s) {
		return s.is(Blocks.LAVA) || s.is(Blocks.FIRE) || s.is(Blocks.SOUL_FIRE) || s.is(Blocks.MAGMA_BLOCK) || s.is(Blocks.CACTUS) || s.is(Blocks.SWEET_BERRY_BUSH)
				|| s.is(Blocks.POWDER_SNOW) || s.is(Blocks.CAMPFIRE) || s.is(Blocks.SOUL_CAMPFIRE) || s.is(Blocks.WITHER_ROSE);
	}

	/** Archers first when they're aiming at us, otherwise the nearest. */
	private static @Nullable Mob pickTarget(LocalPlayer player, List<Mob> threats) {
		if (threats.isEmpty())
			return null;
		if (hasShield(player)) // A lit creeper close by is faced and blocked when we carry a shield (else steer() runs from it)
			for (Mob m : threats)
				if (m instanceof Creeper c && m.distanceTo(player) <= 5 && swelling(c))
					return m;
		// The one that hurts most right now, not just the nearest (see targetScore)
		Mob best = null;
		double bestScore = -1;
		for (Mob m : threats) {
			double sc = targetScore(player, m);
			if (sc > bestScore) {
				bestScore = sc;
				best = m;
			}
		}
		// Out of reach with another mob in the way: fight the one in the way. The footwork never steps past a mob toward
		// the target and backs off from it, so holding on to the one behind meant backing away for good with nobody hit.
		if (best != null && !(best instanceof Creeper) && gap(player, best) > REACH_HIT && !clearToward(player, threats, best)) {
			Mob blocker = blockerToward(player, threats, best);
			if (blocker != null)
				best = blocker;
		}
		return best;
	}

	/*
	 * (user, 24 Oct 21:13: "see how it's getting its ass kicked because it didn't prioritize the big slime behind
	 * it"). The target used to be whatever was nearest within 4 blocks, kept while it stayed close: a small slime in front
	 * (harmless) held its attention while a big one hit it from behind. Now every threat gets a score and the highest is
	 * fought: how much it hurts (weight: a big slime 9 times a small one, a creeper 2 zombies...) times how soon it can hurt
	 * us (in its reach now 3x, within 4.5 blocks 1.6x, further off less with distance), times 1.5 for an archer drawing
	 * on us, up to 1.5x for one that's nearly dead (finish it: one less hitting us), divided a little for the turn it
	 * takes to face it (behind us: 1/1.35; the camera turns at its usual smooth speed, about a second for a half turn).
	 * The current target gets 1.3x so two equal mobs don't flick it back and forth, but only while it is about in our reach.
	 * A mob already within our sword reach counts 2.5x (between "close" and "in its reach"): with the target a step out
	 * of reach and another in reach in front, the bot used to back away from the one it could hit; now it turns (at the
	 * usual smooth speed) and hits that one. Small slimes (no damage) wait until nothing that hurts is near.
	 */
	private static double targetScore(LocalPlayer player, Mob m) {
		double w = weight(m);
		double gap = gap(player, m);
		if (m instanceof Creeper c) { // A creeper is kept off, not chased: worth hitting near its trigger range only
			double dc = m.distanceTo(player);
			if (swelling(c))
				return gap <= REACH_HIT ? 0.5 : 0.1;
			double sc = w * (dc < 3.6 ? 3.0 : dc < 5 ? 0.9 : 0.4);
			return m == target ? sc * 1.15 : sc;
		}
		double reachOfIt = 1.6 + m.getBbWidth() / 2; // roughly where its melee hits us from
		// In our own sword reach counts above "close": it can be hit now, while a target further off can't
		double soon = gap <= reachOfIt ? 3.0 : gap <= REACH_HIT ? 2.5 : gap <= 4.5 ? 1.6 : 4.0 / (1.0 + gap);
		if (isArcher(m) && targetingMe(m, player))
			soon = Math.max(soon, 1.5);
		if (phantom(m))
			soon = Math.max(soon, m.distanceTo(player) <= 4 ? 2.0 : 0.6);
		double hurt = m.getMaxHealth() > 0 ? 1.0 + 0.5 * (1.0 - Mth.clamp(m.getHealth() / m.getMaxHealth(), 0f, 1f)) : 1.0;
		Vec3 to = m.position().subtract(player.position());
		double turn = 0;
		if (to.horizontalDistanceSqr() > 1e-4) {
			float want = (float) (Mth.atan2(-to.x, to.z) * Mth.RAD_TO_DEG);
			turn = Math.abs(Mth.wrapDegrees(want - player.getYRot())) / 180.0; // 0 ahead .. 1 right behind
		}
		double sc = w * soon * hurt / (1.0 + 0.35 * turn);
		if (m == target && gap <= REACH_HIT + 0.5) // Kept only while it's about in reach: not over one we can hit now
			sc *= 1.3;
		return sc;
	}

	/** Approach bookkeeping for far targets: re-path countdown, re-paths without progress, distance last time. */
	private static int approachTimer = 0;
	private static int stuckApproaches = 0;
	private static double lastApproachDist = 99;

	/** Stops walking toward a far target and resets the approach bookkeeping. */
	private static void stopApproach() {
		if (approachTimer != 0 || stuckApproaches != 0) {
			try {
				baritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
		}
		approachTimer = 0;
		stuckApproaches = 0;
		lastApproachDist = 99;
	}


	/** Turns smoothly toward a point (at most ~10° per tick). Returns how far off the aim still is, in degrees. */
	private static float trackLook(LocalPlayer player, Vec3 at) {
		float[] want = PlacementPlanner.lookAt(player.getEyePosition(), at);
		float dy = Mth.wrapDegrees(want[0] - player.getYRot());
		float dp = want[1] - player.getXRot();
		float stepY = Mth.clamp(dy * 0.35f, -10f, 10f);
		float stepP = Mth.clamp(dp * 0.35f, -8f, 8f);
		player.setYRot(player.getYRot() + stepY);
		player.setXRot(Mth.clamp(player.getXRot() + stepP, -90f, 90f));
		player.setYHeadRot(player.getYRot());
		return Math.abs(Mth.wrapDegrees(want[0] - player.getYRot())) + Math.abs(want[1] - player.getXRot()) * 0.5f;
	}

	/** Puts the best sword (or axe) in hand. */
	/** Puts the best sword (or axe) in hand. */
	static void equipWeapon(LocalPlayer player) {
		Minecraft mc = Minecraft.getInstance();
		Inventory inv = player.getInventory();
		int best = -1, bestScore = 0;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			int s = weaponScore(inv.getItem(i));
			if (s > bestScore) {
				bestScore = s;
				best = i;
			}
		}
		if (best < 0 || mc.gameMode == null)
			return;
		if (Inventory.isHotbarSlot(best)) {
			inv.setSelectedSlot(best);
		} else {
			int hotbar = inv.getSelectedSlot();
			mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, best, hotbar, ContainerInput.SWAP, player);
		}
	}

	/** Weapon preference: swords over axes, then material tier; items with no uses left score 0. */
	private static int weaponScore(ItemStack s) {
		if (s.isEmpty() || (s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 0)) // used until it breaks
			return 0;
		int base = s.is(ItemTags.SWORDS) ? 20 : s.is(ItemTags.AXES) ? 10 : 0;
		if (base == 0)
			return 0;
		String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
		int tier = id.startsWith("netherite") ? 6 : id.startsWith("diamond") ? 5 : id.startsWith("iron") ? 4 : id.startsWith("copper") ? 3 : id.startsWith("stone") ? 3
				: id.startsWith("golden") ? 2 : 1;
		return base + tier;
	}

	// ------------------------------------------------------------------ running away

	/** Enters FLEEING (sprinting allowed for the escape). */
	private static void startFlee() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null && danger > capacity(p))
			markDanger(p); // a crowd, not just low health: remember the place
		mode = Mode.FLEEING;
		modeTicks = 0;
		timer = 0;
		calmTicks = 0;
		if (!sprintSet) {
			savedSprint = BaritoneAPI.getSettings().allowSprint.value;
			BaritoneAPI.getSettings().allowSprint.value = true; // running away is the one time to sprint
			sprintSet = true;
		}
	}

	/** One tick of fleeing: calm-down check, shelter when cornered, re-path every 2 s. */
	private static void fleeTick(LocalPlayer player, List<Mob> threats) {
		Mob nearest = threats.isEmpty() ? null : threats.get(0);
		double d = nearest == null ? 99 : nearest.distanceTo(player);
		boolean archerAiming = false;
		for (Mob m : threats)
			if (isArcher(m) && targetingMe(m, player))
				archerAiming = true;
		if (d > 16 && !archerAiming) {
			if (++calmTicks > 60) {
				release();
				return;
			}
		} else {
			calmTicks = 0;
		}
		// The chasers are down to what we can take (outran the big ones, healed a bit): turn and fight.
		if (modeTicks >= 40 && modeTicks % 20 == 0 && nearest != null && d < 12 && canTakeOn(player, 0.8)) {
			baritone().getPathingBehavior().cancelEverything();
			startFight(player);
			BuildController.say(net.minecraft.network.chat.Component.literal("I can take these; turning to fight.").withStyle(net.minecraft.ChatFormatting.RED));
			return;
		}
		// Can't shake them off: dig in.
		boolean cornered = (modeTicks > 100 && d < 4) || (player.getHealth() <= 6 && d < 3) || modeTicks > 1200;
		if (cornered && BotConfig.shelterEnabled && d < 8) {
			startShelter(player);
			return;
		}
		if (--timer <= 0 || !baritone().getCustomGoalProcess().isActive()) {
			timer = 40;
			if (BaseData.hasBounds() && !inBase()) {
				int cx = (BaseData.minX() + BaseData.maxX()) / 2, cz = (BaseData.minZ() + BaseData.maxZ()) / 2;
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalXZ(cx, cz));
			} else if (!threats.isEmpty()) {
				List<BlockPos> from = new ArrayList<>();
				for (int i = 0; i < threats.size() && i < 8; i++)
					from.add(threats.get(i).blockPosition());
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalRunAway(24, from.toArray(new BlockPos[0])));
			}
		}
	}

	/** True if the player stands inside the base bounds. */
	private static boolean inBase() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p != null && BaseData.inBounds(p.blockPosition());
	}

	// ------------------------------------------------------------------ emergency shelter

	/** Starts digging in, if the ground here allows it (otherwise keeps running). */
	private static void startShelter(LocalPlayer player) {
		ClientLevel level = Minecraft.getInstance().level;
		baritone().getPathingBehavior().cancelEverything();
		releaseKeys(Minecraft.getInstance());
		BlockPos feet = player.blockPosition();
		if (level == null || !canDigShelter(level, feet)) {
			// Nowhere safe to dig here; keep running.
			timer = 0;
			modeTicks = 0;
			return;
		}
		mode = Mode.SHELTERING;
		shelter = Shelter.DIG_FIRST;
		shelterTop = feet;
		modeTicks = 0;
		lookStarted = false;
		BuildController.say(net.minecraft.network.chat.Component.literal("Can't get away; digging in until it's safe.").withStyle(net.minecraft.ChatFormatting.RED));
	}

	/** True if the two blocks below are quick to break, not containers, not next to fluids, and the floor below them is solid. */
	private static boolean canDigShelter(ClientLevel level, BlockPos feet) {
		BlockPos b1 = feet.below(), b2 = feet.below(2), b3 = feet.below(3);
		for (BlockPos p : List.of(b1, b2)) {
			BlockState s = level.getBlockState(p);
			if (s.isAir() || s.getDestroySpeed(level, p) < 0 || s.getDestroySpeed(level, p) > 5 || level.getBlockEntity(p) != null || !s.getFluidState().isEmpty())
				return false;
			for (Direction d : Direction.Plane.HORIZONTAL)
				if (!level.getFluidState(p.relative(d)).isEmpty())
					return false;
		}
		BlockState floor = level.getBlockState(b3);
		return floor.isFaceSturdy(level, b3, Direction.UP) && floor.getFluidState().isEmpty();
	}

	/** One tick of the shelter sequence. */
	private static void shelterTick(Minecraft mc, LocalPlayer player, ClientLevel level, List<Mob> threats) {
		// Not at the shelter any more (respawned elsewhere, pushed out, teleported): there's nothing to
		// dig or open from here, so it's over.
		if (player.blockPosition().distSqr(shelterTop) > 36) {
			release();
			return;
		}
		switch (shelter) {
			case DIG_FIRST -> {
				if (dig(mc, player, level, shelterTop.below(), Direction.UP))
					shelter = Shelter.DIG_SECOND;
			}
			case DIG_SECOND -> {
				if (player.blockPosition().getY() > shelterTop.getY() - 1)
					return; // still falling into the first block
				if (dig(mc, player, level, shelterTop.below(2), Direction.UP)) {
					shelter = Shelter.CAP;
					timer = 0;
					lookStarted = false;
				}
			}
			case CAP -> {
				if (player.blockPosition().getY() > shelterTop.getY() - 2 || !player.onGround())
					return; // still dropping to the bottom
				if (!level.getBlockState(shelterTop).isAir()) {
					shelter = Shelter.WAIT;
					timer = 0;
					return;
				}
				if (++timer > 200) {
					shelter = Shelter.WAIT; // couldn't cap it; a 2-deep hole is still better than nothing
					timer = 0;
					return;
				}
				cap(mc, player, level);
			}
			case WAIT -> {
				releaseKeys(mc);
				if (FoodManager.isActive()) {
					FoodManager.tick();
					return;
				}
				if (FoodManager.hungry(player) && FoodManager.hasFood(player)) {
					FoodManager.start();
					return;
				}
				boolean near = countWithin(threats, player, 10) > 0;
				if (!near)
					calmTicks++;
				else
					calmTicks = 0;
				if (calmTicks > 200 || modeTicks > 6000) {
					shelter = Shelter.OPEN;
					lookStarted = false;
					timer = 0;
				}
			}
			case OPEN -> {
				// Max 10 s to break the cap; then Baritone climbs out its own way (it digs if it must).
				if (level.getBlockState(shelterTop).isAir() || dig(mc, player, level, shelterTop, Direction.DOWN) || ++timer > 200) {
					mc.options.keyAttack.setDown(false);
					shelter = Shelter.CLIMB;
					timer = 0;
					baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(shelterTop));
				}
			}
			case CLIMB -> {
				if (!baritone().getCustomGoalProcess().isActive() || ++timer > 600)
					release();
			}
		}
	}

	/** Breaks one block, looking straight at it with the best tool. Returns true once it's gone. */
	private static boolean dig(Minecraft mc, LocalPlayer player, ClientLevel level, BlockPos pos, Direction face) {
		BlockState s = level.getBlockState(pos);
		if (s.isAir()) {
			mc.options.keyAttack.setDown(false);
			lookStarted = false;
			return true;
		}
		if (!lookStarted) {
			bestToolFor(player, s);
			Vec3 at = Vec3.atCenterOf(pos).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
			look.aim(player, at);
			lookStarted = true;
		}
		if (!look.step(player))
			return false;
		look.hold(player);
		mc.gameMode.continueDestroyBlock(pos, face);
		player.swing(InteractionHand.MAIN_HAND);
		return false;
	}

	/** Selects the fastest hotbar tool for a block. */
	private static void bestToolFor(LocalPlayer player, BlockState s) {
		Inventory inv = player.getInventory();
		int best = inv.getSelectedSlot();
		float bestSpeed = inv.getItem(best).getDestroySpeed(s);
		for (int i = 0; i < 9; i++) {
			float sp = inv.getItem(i).getDestroySpeed(s);
			if (sp > bestSpeed) {
				bestSpeed = sp;
				best = i;
			}
		}
		inv.setSelectedSlot(best);
	}

	/** Places a block over the hole, clicking the side of a block at the rim that can be seen from inside. */
	private static void cap(Minecraft mc, LocalPlayer player, ClientLevel level) {
		int slot = capBlockSlot(player);
		if (slot < 0) {
			timer = 999; // nothing to cap with
			return;
		}
		Inventory inv = player.getInventory();
		if (!Inventory.isHotbarSlot(slot)) {
			int hotbar = inv.getSelectedSlot();
			mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, hotbar, ContainerInput.SWAP, player);
			return; // next tick
		}
		inv.setSelectedSlot(slot);
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos rim = shelterTop.relative(d);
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
			mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(hit, face, rim, false));
			player.swing(InteractionHand.MAIN_HAND);
			lookStarted = false;
			return;
		}
	}

	/** Inventory slot of a block usable as a cap, or -1. */
	private static int capBlockSlot(LocalPlayer player) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty() || !(s.getItem() instanceof BlockItem bi))
				continue;
			if (CAP_BLOCKS.contains(s.getItem()) && !(bi.getBlock() instanceof FallingBlock) && bi.getBlock() != Blocks.AIR)
				return i;
		}
		return -1;
	}

	// ------------------------------------------------------------------ ending

	/** Lets go of every movement/attack/use key the Guardian may have held. */
	private static void releaseKeys(Minecraft mc) {
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyJump.setDown(false);
		mc.options.keyAttack.setDown(false);
		mc.options.keyUse.setDown(false);
		mc.options.keyLeft.setDown(false); // Strafing
		mc.options.keyRight.setDown(false);
		mc.options.keySprint.setDown(false);
		critJump = false;
		creeperBackoff = 0;
	}

	/** Danger's over: hand control back to the job. */
	private static void release() {
		cleanup();
		// Not while hunting mobs or standing guard: fighting is the job there, and it said this after every kill
		if (!SurvivalController.forcesFight())
			BuildController.say(net.minecraft.network.chat.Component.literal("Safe again; back to work.").withStyle(net.minecraft.ChatFormatting.GRAY));
		BuildController.resumeAfterThreat();
		SurvivalController.resumeAfterThreat();
		ProjectController.resumeAfterThreat();
	}

	/** Stop without resuming anything (the N key, or leaving the world). */
	public static void stop() {
		if (active())
			cleanup();
	}

	/** Common end of any mode: keys released, Baritone stopped, sprint restored, epoch incremented. */
	private static void cleanup() {
		Minecraft mc = Minecraft.getInstance();
		releaseKeys(mc);
		approachTimer = 0;
		stuckApproaches = 0;
		lastApproachDist = 99;
		FoodManager.cancel();
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		if (sprintSet) {
			BaritoneAPI.getSettings().allowSprint.value = savedSprint;
			sprintSet = false;
		}
		mode = Mode.IDLE;
		target = null;
		epoch++;
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
