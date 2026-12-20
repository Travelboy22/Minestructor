package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Looking after the player's animals in their pens, by rules the player sets, instead of hunting them out.
 *
 * <h2>Why</h2>
 * User, 24 Oct 20:18: "the hunt button needs a COMPLETE revamp into the husbandry button, hunting cows and sheep and such
 * permanently removes them, and in all likelihood the player has progressed enough to have fenced in animals. gotta find a
 * way to implement that and rules for it the player can adjust".
 *
 * <h2>Rules ({@link BotConfig#herds}, per kind of animal, per pen)</h2>
 * <ul>
 *   <li><b>Keep at least</b> N adults: never culled below that.</li>
 *   <li><b>Up to</b> M animals: it breeds up to M (adults and young together) and, with <b>cull extras</b> on, culls
 *       adults above it (never the young, never a named or leashed animal).</li>
 *   <li><b>Breed</b>: feeds pairs of adults their food (wheat for cows and sheep, carrots/potatoes/beetroot for pigs, seeds
 *       for chickens, carrots or dandelions for rabbits), fetched from the base chests; each animal at most every 5
 *       minutes (the game's own wait between breedings).</li>
 *   <li>The extra: <b>milk</b> cows (empty buckets, fetched), <b>shear</b> sheep with wool (shears, fetched), pick up
 *       chicken <b>eggs</b> in the pen.</li>
 * </ul>
 * Global: hunt <b>wild</b> animals outside the pens (off by default; then it always leaves 2 of a kind), <b>cook</b> the
 * meat in the base furnaces, and <b>every</b> N minutes or one round.
 *
 * <h2>A round ({@link Stage})</h2>
 * SCAN (count each pen, work out the tasks and what to fetch) → FETCH (food, shears, buckets from the base chests, once) →
 * WORK (each task, nearest first: walk up, smooth turn, a right-click with the food / shears / bucket like a player, or
 * for a cull an axe or the hand: no sword, whose sweep would hit the animals next to it) → WILD (optional) → COLLECT (the
 * drops and eggs in each pen) → GATES (every gate it opened closed again, so nothing gets out; {@link DoorCloser}) → COOK
 * (optional) → DEPOSIT (the haul to the base chests; food, shears and buckets stay) → WAIT, or done.
 */
final class HusbandryJob {
	private enum Stage {
		SCAN, FETCH, WORK, WILD, COLLECT, GATES, COOK, DEPOSIT, WAIT, DONE
	}

	private enum Act {
		SHEAR, MILK, FEED, CULL
	}

	private record Task(Act act, int entityId, String kind) {
	}

	private static Stage stage = Stage.DONE;
	private static final List<Task> tasks = new ArrayList<>();
	private static @Nullable Task current;
	private static int timer = 0, closeTicks = 0, clickWait = 0, waitLeft = 0, collectPen = 0, gateTicks = 0;
	/**
	 * The second gate pass, after cooking and storing the haul: the walk to the furnaces and chests can lead back out
	 * through a pen gate, which the first pass (before cooking) never saw, so the animals got out.
	 */
	private static boolean gatesAfterDeposit = false;
	private static boolean fetched = false;
	private static @Nullable DropCollector collector;
	private static @Nullable DepositTrip deposit;
	private static Map<Item, Integer> invAtStart = new HashMap<>();
	/** When each animal was last fed (game time), so it isn't fed again before it can breed again. */
	private static final Map<Integer, Long> fedAt = new HashMap<>();
	private static final SmoothLook look = new SmoothLook(20f, 4f);
	private static int fed = 0, sheared = 0, milked = 0, culled = 0, rounds = 0, epochSeen = 0;
	private static final List<String> problems = new ArrayList<>();
	private static String finalMessage = "";

	private static final Set<Item> RAW = Set.of(Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.RABBIT);
	/** What the round brings home (the rest of the inventory is the player's). */
	private static final Set<Item> HAUL = new HashSet<>(List.of(Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.RABBIT, Items.COOKED_BEEF,
			Items.COOKED_PORKCHOP, Items.COOKED_MUTTON, Items.COOKED_CHICKEN, Items.COOKED_RABBIT, Items.LEATHER, Items.FEATHER, Items.EGG, Items.RABBIT_HIDE,
			Items.RABBIT_FOOT, Items.MILK_BUCKET));

	private HusbandryJob() {
	}

	static boolean isActive() {
		return stage != Stage.DONE;
	}

	static String finalMessage() {
		return finalMessage;
	}

	static List<String> problems() {
		return problems;
	}

	/** The kind ("cow"...) of an animal husbandry looks after, or null. */
	static @Nullable String kindOf(Entity e) {
		EntityType<?> t = e.getType();
		if (t == EntityType.COW || t == EntityType.MOOSHROOM)
			return "cow";
		if (t == EntityType.SHEEP)
			return "sheep";
		if (t == EntityType.PIG)
			return "pig";
		if (t == EntityType.CHICKEN)
			return "chicken";
		if (t == EntityType.RABBIT)
			return "rabbit";
		return null;
	}

	/** What each kind eats to breed, best first (for fetching; feeding asks the animal itself). */
	static List<Item> foodFor(String kind) {
		return switch (kind) {
			case "pig" -> List.of(Items.CARROT, Items.POTATO, Items.BEETROOT);
			case "chicken" -> List.of(Items.WHEAT_SEEDS, Items.BEETROOT_SEEDS, Items.MELON_SEEDS, Items.PUMPKIN_SEEDS);
			case "rabbit" -> List.of(Items.CARROT, Items.DANDELION, Items.GOLDEN_CARROT);
			default -> List.of(Items.WHEAT);
		};
	}

	// ------------------------------------------------------------------ start / stop

	/** Starts; an error, or null. */
	static @Nullable String start() {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return "Not in a world.";
		if (BaseData.pens().isEmpty() && !BotConfig.husbandWild)
			return "No pens yet. Use \"Find pens\" (stand near your animals) or \"Mark a pen\".";
		problems.clear();
		finalMessage = "";
		fed = sheared = milked = culled = rounds = 0;
		epochSeen = Guardian.epoch();
		beginRound(player);
		return null;
	}

	private static void beginRound(LocalPlayer player) {
		rounds++;
		fetched = false;
		invAtStart = MenuClicker.counts(player);
		DoorCloser.reset();
		gatesAfterDeposit = false;
		stage = Stage.SCAN;
	}

	static void cancel() {
		if (stage == Stage.DONE)
			return;
		if (stage == Stage.FETCH)
			RestockTrip.cancel();
		if (stage == Stage.WILD)
			HuntJob.cancel();
		if (stage == Stage.COOK)
			SmeltJob.cancel();
		if (collector != null)
			collector.cancel();
		DoorCloser.cancel();
		FoodManager.cancel();
		try {
			baritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		stage = Stage.DONE;
		if (finalMessage.isEmpty())
			finalMessage = summary("Stopped");
	}

	static String activity() {
		return switch (stage) {
			case SCAN -> "Counting the animals in the pens";
			case FETCH -> "Getting food, shears and buckets: " + RestockTrip.activity();
			case WORK -> current == null ? "Looking after the animals (" + tasks.size() + " things to do)" : what(current) + " (" + tasks.size() + " more to do)";
			case WILD -> "Hunting outside the pens: " + HuntJob.activity();
			case COLLECT -> "Picking up eggs, wool and drops in the pens";
			case GATES -> "Closing the gates behind me";
			case COOK -> "Cooking the meat: " + SmeltJob.activity();
			case DEPOSIT -> "Taking it to the base chests";
			case WAIT -> FoodManager.isActive() ? "Eating while the animals grow" : "Next round in " + (waitLeft / 1200) + "m " + (waitLeft % 1200 / 20) + "s · " + summary("So far");
			case DONE -> finalMessage;
		};
	}

	private static String what(Task t) {
		String a = t.kind();
		return switch (t.act()) {
			case FEED -> "Feeding a " + a + " to breed";
			case SHEAR -> "Shearing a sheep";
			case MILK -> "Milking a cow";
			case CULL -> "Culling an extra " + a;
		};
	}

	private static String summary(String head) {
		List<String> parts = new ArrayList<>();
		if (fed > 0)
			parts.add(fed / 2 + " pair" + (fed / 2 == 1 ? "" : "s") + " bred");
		if (sheared > 0)
			parts.add(sheared + " sheep sheared");
		if (milked > 0)
			parts.add(milked + " bucket" + (milked == 1 ? "" : "s") + " of milk");
		if (culled > 0)
			parts.add(culled + " culled");
		return head + ": " + (parts.isEmpty() ? "nothing needed doing" : String.join(", ", parts)) + (rounds > 1 ? " (" + rounds + " rounds)" : "") + ".";
	}

	// ------------------------------------------------------------------ tick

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
			if (current != null)
				tasks.add(current);
			current = null;
		}
		if (stage == Stage.WORK || stage == Stage.COLLECT || stage == Stage.GATES || stage == Stage.COOK || stage == Stage.DEPOSIT)
			DoorCloser.observe(player, level);
		// In and around the pens, through the gates only: no dirt steps over the fence (the animals followed over them)
		BaritoneProfile.penWork(stage == Stage.WORK || stage == Stage.COLLECT || stage == Stage.GATES);
		if (stage != Stage.WORK || current == null || current.act() != Act.FEED)
			putAwayFeed(player);
		switch (stage) {
			case SCAN -> scan(player, level);
			case FETCH -> {
				RestockTrip.tick();
				if (RestockTrip.isActive())
					return;
				fetched = true;
				stage = Stage.SCAN; // count again with what was fetched
			}
			case WORK -> workTick(mc, player, level);
			case WILD -> {
				HuntJob.tick();
				if (HuntJob.isActive())
					return;
				for (String p : HuntJob.problems())
					note(p);
				startCollect();
			}
			case COLLECT -> {
				if (shutGatesOnTheWay(mc, player, level))
					return;
				if (collector != null && !collector.tick())
					return;
				collector = null;
				collectPen++;
				nextCollect();
			}
			case GATES -> {
				if (DoorCloser.tick(player, level, true) && ++gateTicks < 60 * 20)
					return;
				DoorCloser.cancel();
				if (gatesAfterDeposit) {
					gatesAfterDeposit = false;
					endRound();
				} else
					startCook(player);
			}
			case COOK -> {
				if (shutGatesOnTheWay(mc, player, level))
					return;
				SmeltJob.tick();
				if (SmeltJob.isActive())
					return;
				for (String p : SmeltJob.problems())
					note(p);
				startDeposit(player);
			}
			case DEPOSIT -> {
				if (deposit != null) {
					if (shutGatesOnTheWay(mc, player, level))
						return;
					deposit.tick();
					if (!deposit.isDone())
						return;
					for (String p : deposit.problems())
						note(p);
					deposit = null;
				}
				gatesAfterDeposit = true; // Any gate opened on the way to the furnaces or chests, shut too
				gateTicks = 0;
				stage = Stage.GATES;
			}
			case WAIT -> {
				if (FoodManager.isActive()) {
					FoodManager.tick();
					return;
				}
				if (FoodManager.hungry(player) && FoodManager.hasFood(player) && player.tickCount % 200 == 0) {
					FoodManager.start();
					return;
				}
				if (--waitLeft <= 0)
					beginRound(player);
			}
			default -> {
			}
		}
	}

	/**
	 * While picking up drops or walking to the furnaces and chests: a gate it opened and is now past is shut right away
	 * (not at the end of the round, by when the animals had walked out). Returns true while busy at a gate; the walk
	 * it interrupted is planned again afterwards.
	 */
	private static boolean shutGatesOnTheWay(Minecraft mc, LocalPlayer player, Level level) {
		if (mc.screen != null || !DoorCloser.pending())
			return false;
		boolean walking = baritone().getCustomGoalProcess().isActive();
		if (!DoorCloser.tick(player, level, false, walking))
			return false;
		baritone().getPathingBehavior().cancelEverything();
		BlockVisit.paused();
		if (collector != null)
			collector.paused();
		return true;
	}

	// ------------------------------------------------------------------ the plan

	/** Counts each pen and makes the round's tasks; fetches what's missing first (once a round). */
	private static void scan(LocalPlayer player, Level level) {
		tasks.clear();
		current = null;
		long now = level.getGameTime();
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		Map<Item, Integer> base = BaseData.totals();
		int bucketsCarried = MenuClicker.count(player, Items.BUCKET);
		boolean shears = MenuClicker.count(player, Items.SHEARS) > 0;
		for (BaseData.Farm pen : BaseData.pens()) {
			if (!level.isLoaded(pen.center()))
				continue;
			Map<String, List<Animal>> byKind = new LinkedHashMap<>();
			for (Animal a : level.getEntitiesOfClass(Animal.class, pen.box().inflate(0.3), a -> a.isAlive())) {
				String k = kindOf(a);
				if (k != null)
					byKind.computeIfAbsent(k, x -> new ArrayList<>()).add(a);
			}
			for (Map.Entry<String, List<Animal>> e : byKind.entrySet()) {
				String kind = e.getKey();
				int[] r = BotConfig.herd(kind);
				List<Animal> adults = new ArrayList<>(), young = new ArrayList<>();
				for (Animal a : e.getValue())
					(a.isBaby() ? young : adults).add(a);
				// Cull: adults above the "up to" number, never below "keep at least", never named or leashed.
				int cull = r[3] == 1 ? Math.max(0, adults.size() - Math.max(r[0], r[1])) : 0;
				Set<Integer> culling = new HashSet<>();
				for (Animal a : adults) {
					if (culling.size() >= cull)
						break;
					if (a.hasCustomName() || a.isLeashed())
						continue;
					culling.add(a.getId());
					tasks.add(new Task(Act.CULL, a.getId(), kind));
				}
				// Breed: pairs of adults ready to (not fed in the last 5 minutes), up to the "up to" number.
				if (r[2] == 1) {
					int room = r[1] - (adults.size() - culling.size()) - young.size();
					List<Animal> ready = new ArrayList<>();
					for (Animal a : adults)
						if (!culling.contains(a.getId()) && now - fedAt.getOrDefault(a.getId(), -100_000L) > 6000)
							ready.add(a);
					int pairs = Math.max(0, Math.min(room, ready.size() / 2));
					if (pairs > 0) {
						int carried = 0;
						for (Item f : foodFor(kind))
							carried += MenuClicker.count(player, f);
						int need = pairs * 2;
						if (carried < need && !fetched)
							for (Item f : foodFor(kind))
								if (base.getOrDefault(f, 0) > 0) {
									shopping.merge(f, need - carried, Integer::sum);
									break;
								}
						int canFeed = Math.min(need, carried) / 2 * 2;
						for (int i = 0; i < canFeed; i++)
							tasks.add(new Task(Act.FEED, ready.get(i).getId(), kind));
						if (canFeed < need && fetched)
							note("Not enough food to breed the " + kind + (kind.equals("sheep") ? "" : "s") + " in " + pen.name() + " (needs " + MaterialReport.itemName(foodFor(kind).get(0)) + ")");
					}
				}
				// The extras.
				if (r[4] == 1 && kind.equals("sheep")) {
					for (Animal a : adults)
						if (!culling.contains(a.getId()) && a instanceof net.minecraft.world.entity.animal.Sheep sh && sh.readyForShearing()) {
							if (!shears && !fetched && base.getOrDefault(Items.SHEARS, 0) > 0)
								shopping.put(Items.SHEARS, 1);
							if (shears)
								tasks.add(new Task(Act.SHEAR, a.getId(), kind));
						}
				}
				if (r[4] == 1 && kind.equals("cow")) {
					if (bucketsCarried == 0 && !fetched && base.getOrDefault(Items.BUCKET, 0) > 0)
						shopping.put(Items.BUCKET, Math.min(4, base.get(Items.BUCKET)));
					for (Animal a : adults)
						if (bucketsCarried > 0 && !culling.contains(a.getId())) {
							tasks.add(new Task(Act.MILK, a.getId(), kind));
							bucketsCarried--;
						}
				}
			}
		}
		if (!shopping.isEmpty() && !fetched) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive()) {
				stage = Stage.FETCH;
				return;
			}
		}
		fetched = true;
		stage = Stage.WORK;
	}

	// ------------------------------------------------------------------ doing it

	private static void workTick(Minecraft mc, LocalPlayer player, Level level) {
		// A gate it came through is shut as soon as it's in reach, like a player shuts it behind them, even on the way to
		// the first animal: left open while it worked, the animals wandered out.
		// Any gate it opened is shut as soon as it isn't standing in it, except one on the path it is walking right now.
		boolean walking = current != null && baritone().getCustomGoalProcess().isActive();
		if (DoorCloser.pending() && DoorCloser.tick(player, level, false, walking)) {
			if (current != null)
				baritone().getPathingBehavior().cancelEverything(); // Stand still for the click; the walk is re-planned after
			return;
		}
		if (current == null) {
			if (tasks.isEmpty()) {
				if (BotConfig.husbandWild) {
					HuntJob.startAt(Set.of(EntityType.COW, EntityType.PIG, EntityType.SHEEP, EntityType.CHICKEN, EntityType.RABBIT), RAW, 8, BaseLayout.center(), 64);
					if (HuntJob.isActive()) {
						stage = Stage.WILD;
						return;
					}
				}
				startCollect();
				return;
			}
			Vec3 eye = player.getEyePosition();
			tasks.sort(Comparator.comparingDouble(t -> {
				Entity e = level.getEntity(t.entityId());
				return e == null ? 1e9 : e.distanceToSqr(eye);
			}));
			current = tasks.remove(0);
			timer = 0;
			closeTicks = 0;
			clickWait = 0;
			return;
		}
		Task t = current;
		Entity e = level.getEntity(t.entityId());
		if (!(e instanceof Animal a) || !a.isAlive() && t.act() != Act.CULL) {
			current = null;
			return;
		}
		if (done(t, a)) {
			count(t, level);
			current = null;
			baritone().getPathingBehavior().cancelEverything();
			return;
		}
		if (++timer > 600) { // 30 s: couldn't get to it
			note("Couldn't get to a " + t.kind() + " to " + t.act().name().toLowerCase() + " it");
			current = null;
			baritone().getPathingBehavior().cancelEverything();
			return;
		}
		double d = player.distanceTo(a);
		if (d < 8) {
			look.follow(player, a.getBoundingBox().getCenter());
			look.step(player);
		}
		if (d > 3.0) {
			// No wheat in hand on the way: the herd follows it, out through the gate too
			putAwayFeed(player);
			if (timer % 20 == 1 || !baritone().getCustomGoalProcess().isActive())
				// Within 2, not 1: an animal near the fence is reached across it from outside, instead of the bot walking
				// in through the gate and standing in the open gateway while it works (the herd walked out past it).
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(a.blockPosition(), 2));
			return;
		}
		// Never work from inside an open gateway: it can't shut the gate it's standing in, and the herd walks out past
		// it. Step on in toward the animal first; the gate is shut behind it once it's clear.
		BlockPos doorway = DoorCloser.openDoorway(player, level);
		if (doorway != null) {
			putAwayFeed(player);
			// Two blocks past the gate on the animal's side, not "near the animal": with the animal just inside,
			// near it was still the gateway, and it stood there until it gave up ("couldn't get to a sheep").
			if (!baritone().getCustomGoalProcess().isActive())
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalBlock(DoorCloser.clearOf(level, doorway, a.position())));
			return;
		}
		Vec3 hit = crosshairHit(player, a, 3.0);
		if (hit == null) {
			// Close enough but not clickable (the fence is in the way): walk right up to it, and keep walking. This
			// used to cancel the walk again on the next tick, so it stood at the fence until it gave up ("couldn't
			// get to a sheep to shear it").
			if (!baritone().getCustomGoalProcess().isActive() && ++closeTicks > 20) {
				closeTicks = 0;
				baritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(a.blockPosition(), 0));
			}
			return;
		}
		baritone().getPathingBehavior().cancelEverything();
		if (clickWait > 0) {
			clickWait--;
			return;
		}
		switch (t.act()) {
			case CULL -> {
				selectCullWeapon(player);
				if (player.getAttackStrengthScale(0.5f) >= 0.92f) {
					mc.gameMode.attack(player, a);
					player.swing(InteractionHand.MAIN_HAND);
				}
			}
			case FEED -> {
				if (!selectFood(player, a)) {
					current = null;
					return;
				}
				interact(mc, player, a, hit);
				fedAt.put(a.getId(), level.getGameTime());
				clickWait = 8;
			}
			case SHEAR -> {
				if (!MenuClicker.selectItem(player, Items.SHEARS)) {
					current = null;
					return;
				}
				interact(mc, player, a, hit);
				clickWait = 10;
			}
			case MILK -> {
				if (!MenuClicker.selectItem(player, Items.BUCKET)) {
					current = null;
					return;
				}
				interact(mc, player, a, hit);
				clickWait = 8;
			}
		}
	}

	/** True once the task is done (fed: clicked; sheared; milked: clicked; culled: dead). */
	private static boolean done(Task t, Animal a) {
		return switch (t.act()) {
			case CULL -> !a.isAlive();
			case SHEAR -> a instanceof net.minecraft.world.entity.animal.Sheep sh && sh.isSheared();
			case FEED, MILK -> clickWait == 1;
		};
	}

	private static void count(Task t, Level level) {
		switch (t.act()) {
			case CULL -> culled++;
			case SHEAR -> sheared++;
			case FEED -> fed++;
			case MILK -> milked++;
		}
	}

	private static void interact(Minecraft mc, LocalPlayer player, Animal a, Vec3 hit) {
		if (!mc.gameMode.interactAt(player, a, new net.minecraft.world.phys.EntityHitResult(a, hit), InteractionHand.MAIN_HAND).consumesAction()) mc.gameMode.interact(player, a, InteractionHand.MAIN_HAND); // 1.21.1: at the hit point, then the entity
		player.swing(InteractionHand.MAIN_HAND);
	}

	/**
	 * Animals follow a player holding their food, so the feed is held only while feeding: otherwise the bot walked out
	 * of the pen with wheat in its hand, the herd behind it, and they were outside before the gate shut.
	 */
	private static void putAwayFeed(LocalPlayer player) {
		Inventory inv = player.getInventory();
		if (!isFeed(inv.getItem(inv.selected)))
			return;
		int pick = -1;
		for (int i = 0; i < 9; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty()) {
				pick = i; // An empty hand is best
				break;
			}
			if (pick < 0 && !isFeed(s))
				pick = i;
		}
		if (pick >= 0)
			inv.selected = pick;
	}

	/** Breeding food of any kind looked after here (wheat, seeds, carrots...). */
	private static boolean isFeed(ItemStack s) {
		if (s.isEmpty())
			return false;
		for (String kind : BotConfig.HERD_KINDS)
			if (foodFor(kind).contains(s.getItem()))
				return true;
		return false;
	}

	/** The animal's own breeding food from the inventory into the hand. */
	private static boolean selectFood(LocalPlayer player, Animal a) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty() && a.isFood(s))
				return MenuClicker.selectItem(player, s.getItem());
		}
		return false;
	}

	/** An axe, else the bare hand (anything that isn't a sword: a sword's sweep would hit the animals next to it). */
	private static void selectCullWeapon(LocalPlayer player) {
		if (MenuClicker.selectMatching(player, s -> s.is(ItemTags.AXES)))
			return;
		Inventory inv = player.getInventory();
		if (!inv.getItem(inv.selected).is(ItemTags.SWORDS))
			return;
		for (int i = 0; i < 9; i++)
			if (!inv.getItem(i).is(ItemTags.SWORDS)) {
				inv.selected = i;
				return;
			}
	}

	/** Where the crosshair ray hits {@code e} within {@code reach} with no block in between, or null (as {@link HuntJob}). */
	private static @Nullable Vec3 crosshairHit(LocalPlayer player, Entity e, double reach) {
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

	// ------------------------------------------------------------------ after the work

	private static void startCollect() {
		collectPen = 0;
		stage = Stage.COLLECT;
		nextCollect();
	}

	/** The drops and eggs in the next pen (20 s each), then the gates. */
	private static void nextCollect() {
		List<BaseData.Farm> pens = BaseData.pens();
		Set<Item> wanted = new HashSet<>(HAUL);
		for (Item i : net.minecraft.core.registries.BuiltInRegistries.ITEM)
			if (new ItemStack(i).is(ItemTags.WOOL))
				wanted.add(i);
		boolean eggs = BotConfig.herd("chicken")[4] == 1;
		if (!eggs)
			wanted.remove(Items.EGG);
		if (collectPen < pens.size()) {
			collector = new DropCollector(pens.get(collectPen).box().inflate(1, 1, 1), wanted, 20 * 20);
			return;
		}
		gateTicks = 0;
		stage = Stage.GATES;
	}

	/** The round is over (gates shut, haul stored): stop, or wait for the next round. */
	private static void endRound() {
		if (BotConfig.husbandEvery <= 0) {
			finish(summary("Done"));
			return;
		}
		waitLeft = BotConfig.husbandEvery * 1200;
		stage = Stage.WAIT;
	}

	private static void startCook(LocalPlayer player) {
		if (BotConfig.husbandCook) {
			Map<Item, Integer> raw = new HashMap<>();
			for (Item i : RAW) {
				int n = MenuClicker.count(player, i);
				if (n > 0)
					raw.put(i, n);
			}
			if (!raw.isEmpty()) {
				SmeltJob.start(raw, BotConfig.smeltWoodFuel, 2);
				if (SmeltJob.isActive()) {
					stage = Stage.COOK;
					return;
				}
			}
		}
		startDeposit(player);
	}

	private static void startDeposit(LocalPlayer player) {
		stage = Stage.DEPOSIT;
		deposit = null;
		if (BaseData.chestCount() == 0)
			return;
		Map<Item, Integer> gained = MenuClicker.gainedSince(player, invAtStart);
		gained.keySet().removeIf(i -> !HAUL.contains(i) && !new ItemStack(i).is(ItemTags.WOOL));
		gained.values().removeIf(v -> v <= 0);
		if (!gained.isEmpty())
			deposit = new DepositTrip(gained);
	}

	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
	}

	private static void note(String p) {
		if (p != null && !p.isEmpty() && !problems.contains(p) && problems.size() < 20)
			problems.add(p);
	}

	private static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}
}
