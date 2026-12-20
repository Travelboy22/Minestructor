package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import net.minecraft.world.item.Item;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs the Survival-tab tasks: checking base chests, smelting, crafting, farming, mining, and chopping trees,
 * gathering surface blocks and hunting for food ({@link OutdoorJob}).
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li>Only one job runs at a time, and never alongside a construction build or project mode (each
 *       start method refuses with a readable message while something else runs). Project mode uses
 *       the same jobs, but drives them itself ({@link ProjectController}); this controller stays idle
 *       then.</li>
 *   <li>While a job runs, the {@link BaritoneProfile} is applied (calm movement, comfort camera);
 *       it's restored whenever the job ends for any reason ({@link #end}).</li>
 *   <li>When a hostile mob shows up, {@link Guardian} calls {@link #suspendForThreat()}: the job is
 *       frozen (eating stops, windows close, Baritone stops) and simply not ticked until
 *       {@link #resumeAfterThreat()}. Jobs notice the Guardian epoch change and redo their current
 *       step from a fresh position.</li>
 *   <li>Damage from anything else stops the job when {@link BotConfig#pauseOnDamage} is on (a safety
 *       net: lava, falling, suffocation).</li>
 *   <li>Each job handles its own eating ({@link FoodManager}) at safe moments.</li>
 * </ul>
 *
 * <h2>Jobs</h2>
 * Each job is a static state machine with the same small interface: {@code start(...)},
 * {@code tick()}, {@code isActive()}, {@code cancel()}, {@code activity()}, {@code finalMessage()},
 * {@code problems()}. Adding a job = add a State, a start method here, a case in {@link #tick()},
 * {@link #activity()}, and cancel calls in {@link #end} and the left-world branch of tick.
 */
public final class SurvivalController {
	/** Survival task states with sidebar labels. */
	public enum State {
		IDLE("Idle"), CHECKING_CHESTS("Checking chests"), SMELTING("Smelting"), CRAFTING("Crafting"), FARMING("Farming"), MINING("Mining"),
		WOODCUTTING("Chopping trees"), GATHERING("Gathering"), HUNTING("Hunting"), HUSBANDRY("Husbandry"),
		GUARDING("Fighting for you"), MOB_HUNTING("Hunting mobs"), DONE("Done");

		public final String label;

		State(String label) {
			this.label = label;
		}
	}

	private static State state = State.IDLE;
	/** When the last job finished (DONE is shown in the sidebar for 15 s). */
	private static long doneAt = 0;
	/** Health last tick (damage detection) and the last job's result line. */
	private static float lastHealth = -1;
	private static String lastResult = "";

	private SurvivalController() {
	}

	public static State state() {
		return state;
	}

	/** True while a job is running (including while suspended for a fight). */
	public static boolean isRunning() {
		return state != State.IDLE && state != State.DONE;
	}

	/** "Fight for me" or "Hunt hostile mobs" is running: the guard fights whatever the Mobs setting says. */
	/**
	 * The last damage came from a mob (its hit or its arrow). The option is "stop when hurt by other things": a mob
	 * the Guardian hadn't noticed yet (one behind a wall, an arrow from far off) is its to deal with, not a reason
	 * to stop the whole job. Anything else is logged with its cause.
	 */
	static boolean fromMob(net.minecraft.world.entity.player.Player player) {
		net.minecraft.world.damagesource.DamageSource src = player.getLastDamageSource();
		if (src != null && src.getEntity() instanceof net.minecraft.world.entity.Mob)
			return true;
		net.travelboy.minestructor.MinestructorMod.LOGGER.info("Minestructor: hurt by {}", src == null ? "something unknown" : src.getMsgId());
		return false;
	}

	public static boolean forcesFight() {
		return state == State.GUARDING || state == State.MOB_HUNTING;
	}

	/** "Hunt hostile mobs" is running. */
	public static boolean huntingMobs() {
		return state == State.MOB_HUNTING;
	}

	/** Whether the sidebar should show the survival panel. */
	public static boolean showSidebar() {
		return isRunning() || (state == State.DONE && System.currentTimeMillis() - doneAt < 15_000);
	}

	/** True while Guardian is handling a threat; the job isn't ticked then. */
	private static boolean suspended = false;

	/** A hostile mob showed up: freeze the job (it picks up again afterwards) while the Guardian deals with it. */
	public static void suspendForThreat() {
		if (!isRunning() || suspended)
			return;
		suspended = true;
		FoodManager.cancel();
		BlockVisit.close();
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
	}

	/** The threat is over: unfreeze the job (it re-syncs itself via the Guardian epoch). */
	public static void resumeAfterThreat() {
		if (!suspended)
			return;
		suspended = false;
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null)
			lastHealth = p.getHealth();
	}

	/** What the running job is doing (or Guardian's activity while suspended). */
	public static String activity() {
		if (suspended && Guardian.active())
			return Guardian.activity();
		return switch (state) {
			case IDLE -> "Idle. Press B to open the menu.";
			case CHECKING_CHESTS -> RestockTrip.activity();
			case SMELTING -> SmeltJob.activity();
			case CRAFTING -> CraftJob.activity();
			case FARMING -> FarmJob.activity();
			case MINING -> MineJob.activity();
			case WOODCUTTING, GATHERING, HUNTING -> OutdoorJob.activity();
			case HUSBANDRY -> HusbandryJob.activity();
			case GUARDING, MOB_HUNTING -> MobHuntJob.activity();
			case DONE -> lastResult;
		};
	}

	/**
	 * Farms the given farms (once, or again every {@code intervalMinutes}).
	 *
	 * @return an error message, or null if it started
	 */
	public static String farm(List<BaseData.Farm> farms, boolean keepGoing, int intervalMinutes) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return "Not in a world.";
		if (ProjectController.isRunning())
			return "Project mode is running (it does this by itself). Stop or pause it first.";
		if (BuildController.isRunning())
			return "A construction build is running. Stop it first.";
		if (isRunning())
			return "Already busy: " + state.label.toLowerCase() + ". Stop it first.";
		if (farms.isEmpty())
			return "There are no farms yet. Use \"Find farms in base\" or \"Mark a farm\" (Survival tab, Farm...).";
		if (BotConfig.noFarming)
			return "Farming is set to DON'T FARM. Allow it in the farm menu first.";
		BaritoneProfile.apply(Set.of(), true);
		FarmJob.start(farms, keepGoing, intervalMinutes);
		if (!FarmJob.isActive()) {
			BaritoneProfile.restore();
			return FarmJob.finalMessage();
		}
		state = State.FARMING;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal("Farming " + farms.size() + " farm" + (farms.size() == 1 ? "" : "s") + (keepGoing ? ", every " + intervalMinutes + " minutes" : "")
				+ ". Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/** Starts a mining run. Returns an error message, or null if it started. */
	public static String mine(MineJob.Mode mode, List<Ores> targets, int y, int branchLength, int tripMinutes, boolean torches, boolean keepGoing) {
		if (BotConfig.noMining)
			return "Mining is set to DON'T MINE. Allow it in the mine menu first.";
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return "Not in a world.";
		if (ProjectController.isRunning())
			return "Project mode is running (it does this by itself). Stop or pause it first.";
		if (BuildController.isRunning())
			return "A construction build is running. Stop it first.";
		if (isRunning())
			return "Already busy: " + state.label.toLowerCase() + ". Stop it first.";
		BaritoneProfile.apply(Set.of(), true);
		String error = MineJob.start(mode, targets, y, branchLength, tripMinutes, torches, keepGoing);
		if (error != null) {
			BaritoneProfile.restore();
			return error;
		}
		state = State.MINING;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal(mode.label + " started. Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/**
	 * Chops trees / gathers a surface block ({@code src}) within {@code radius} of where the player stands, until
	 * {@code amount} were gained (0 = until stopped), replanting saplings if asked and unloading at the base chests.
	 *
	 * @return an error message, or null if it started
	 */
	public static @org.jetbrains.annotations.Nullable String gather(ItemSources.Source src, int amount, int radius, boolean replant) {
		String busy = busyReason();
		if (busy != null)
			return busy;
		LocalPlayer player = Minecraft.getInstance().player;
		BaritoneProfile.apply(Set.of(), true);
		String error = OutdoorJob.startGather(src, amount, player.blockPosition(), radius, replant);
		if (error != null) {
			BaritoneProfile.restore();
			return error;
		}
		state = OutdoorJob.kind() == OutdoorJob.Kind.TREES ? State.WOODCUTTING : State.GATHERING;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal((state == State.WOODCUTTING ? "Chopping " : "Gathering ") + src.label().toLowerCase() + " within " + radius + " blocks"
				+ (amount > 0 ? " until I have " + amount : " until you stop me") + ". Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/** Hunts {@code animals} for food within {@code radius} of where the player stands (see {@link OutdoorJob}). */
	public static @org.jetbrains.annotations.Nullable String hunt(Set<net.minecraft.world.entity.EntityType<?>> animals, int amount, int radius, boolean cook) {
		String busy = busyReason();
		if (busy != null)
			return busy;
		if (!BotConfig.projHunt)
			return "Hunting is set to DON'T HUNT (Farm menu). Allow it there first.";
		LocalPlayer player = Minecraft.getInstance().player;
		BaritoneProfile.apply(Set.of(), true);
		String error = OutdoorJob.startHunt(animals, amount, player.blockPosition(), radius, cook);
		if (error != null) {
			BaritoneProfile.restore();
			return error;
		}
		state = State.HUNTING;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal("Hunting for food within " + radius + " blocks" + (amount > 0 ? " until I have " + amount + " raw meat" : " until you stop me")
				+ " (always leaving 2 of each kind, never in your base or pens). Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/** Looks after the animals in the pens by the player's rules ({@link HusbandryJob}). */
	public static @org.jetbrains.annotations.Nullable String husbandry() {
		String busy = busyReason();
		if (busy != null)
			return busy;
		LocalPlayer player = Minecraft.getInstance().player;
		BaritoneProfile.apply(Set.of(), true);
		String error = HusbandryJob.start();
		if (error != null) {
			BaritoneProfile.restore();
			return error;
		}
		state = State.HUSBANDRY;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal("Looking after the animals in " + BaseData.pens().size() + " pen" + (BaseData.pens().size() == 1 ? "" : "s")
				+ (BotConfig.husbandEvery > 0 ? ", every " + BotConfig.husbandEvery + " minutes" : "") + ". Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/**
	 * "Fight for me" (kill what's coming at the player right now, then stop) or "Hunt hostile mobs" (seek them
	 * out round here until stopped). See {@link MobHuntJob}.
	 */
	public static @org.jetbrains.annotations.Nullable String fightMobs(boolean hunt) {
		String busy = busyReason();
		if (busy != null)
			return busy;
		LocalPlayer player = Minecraft.getInstance().player;
		String error = MobHuntJob.start(hunt ? MobHuntJob.Mode.HUNT : MobHuntJob.Mode.GUARD);
		if (error != null)
			return error;
		if (hunt)
			BaritoneProfile.apply(Set.of(), true);
		state = hunt ? State.MOB_HUNTING : State.GUARDING;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal(hunt ? "Hunting hostile mobs within " + MobHuntJob.RADIUS + " blocks of here (slimes too), picking up what they drop. Press N to stop."
				: "Fighting off whatever's coming at you. Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/** Why a new task can't start now (null: it can). */
	private static @org.jetbrains.annotations.Nullable String busyReason() {
		if (Minecraft.getInstance().player == null)
			return "Not in a world.";
		if (ProjectController.isRunning())
			return "Project mode is running (it does this by itself). Stop or pause it first.";
		if (BuildController.isRunning())
			return "A construction build is running. Stop it first.";
		if (isRunning())
			return "Already busy: " + state.label.toLowerCase() + ". Stop it first.";
		return null;
	}

	/** Smelts the given items (amounts) using up to {@code furnaces} base furnaces and the base chests. Errors go to chat. */
	public static void smelt(Map<Item, Integer> what, boolean woodAsFuel, int furnaces) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null || !canStart())
			return;
		BaritoneProfile.apply(Set.of(), true);
		SmeltJob.start(what, woodAsFuel, furnaces);
		if (!SmeltJob.isActive()) {
			BaritoneProfile.restore();
			BuildController.say(Component.literal(SmeltJob.finalMessage()).withStyle(ChatFormatting.YELLOW));
			return;
		}
		state = State.SMELTING;
		lastHealth = player.getHealth();
		int total = 0;
		for (int n : what.values())
			total += n;
		int used = SmeltJob.furnaceCount();
		BuildController.say(Component.literal("Smelting " + total + " items with " + used + " furnace" + (used == 1 ? "" : "s") + ". Press N to stop.")
				.withStyle(ChatFormatting.AQUA));
	}

	/** Crafts {@code count} of an item. Returns an error message, or null if it started. */
	public static String craft(Item item, int count, boolean keepResults) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return "Not in a world.";
		if (ProjectController.isRunning())
			return "Project mode is running (it does this by itself). Stop or pause it first.";
		if (BuildController.isRunning())
			return "A construction build is running. Stop it first.";
		if (isRunning())
			return "Already busy: " + state.label.toLowerCase() + ". Stop it first.";
		BaritoneProfile.apply(Set.of(), true);
		String error = CraftJob.start(item, count, keepResults);
		if (error != null) {
			BaritoneProfile.restore();
			return error;
		}
		state = State.CRAFTING;
		lastHealth = player.getHealth();
		BuildController.say(Component.literal("Crafting " + count + " × " + MaterialReport.itemName(item) + ". Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	// ------------------------------------------------------------------ tasks

	/** Walks to the base chests (all, or only ones not checked yet) and notes what's inside. */
	public static void checkBaseChests(boolean onlyUnchecked) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null || !canStart())
			return;
		if (BaseData.chestCount() == 0) {
			BuildController.say(Component.literal("There are no base chests yet. Use \"Select all chests\" or \"Set inventory of base\" first.").withStyle(ChatFormatting.YELLOW));
			return;
		}
		BaritoneProfile.apply(Set.of(), true);
		RestockTrip.startScan(RestockTrip.Source.BASE, onlyUnchecked);
		if (!RestockTrip.isActive()) {
			BaritoneProfile.restore();
			BuildController.say(Component.literal("Every base chest has already been checked.").withStyle(ChatFormatting.GREEN));
			return;
		}
		state = State.CHECKING_CHESTS;
		lastHealth = player.getHealth();
		int n = BaseData.chestCount() - (onlyUnchecked ? BaseData.scannedCount() : 0);
		BuildController.say(Component.literal("Checking " + n + " base chest" + (n == 1 ? "" : "s") + ". Press N to stop.").withStyle(ChatFormatting.AQUA));
	}

	/** Stops the running job (N key / Stop button). */
	public static void stop() {
		if (!isRunning())
			return;
		end(state == State.MOB_HUNTING ? MobHuntJob.summary() : "Stopped.", ChatFormatting.GRAY); // The kill count
		state = State.IDLE;
	}

	/** Refuses (with a chat message) when a build or another job is running. */
	private static boolean canStart() {
		if (ProjectController.isRunning()) {
			BuildController.say(Component.literal("Project mode is running (it does this by itself). Stop or pause it first (N or the Project screen).").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		if (BuildController.isRunning()) {
			BuildController.say(Component.literal("A construction build is running. Stop it first (N or the Construction tab).").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		if (isRunning()) {
			BuildController.say(Component.literal("Already busy: " + state.label.toLowerCase() + ". Press N to stop it first.").withStyle(ChatFormatting.YELLOW));
			return false;
		}
		return true;
	}

	// ------------------------------------------------------------------ tick

	/**
	 * Called every client tick: cancels everything when the player leaves the world, does nothing
	 * while suspended, applies the damage rule, ticks the job and reports when it finishes.
	 */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null) {
			if (isRunning()) {
				SmeltJob.cancel();
				CraftJob.cancel();
				FarmJob.cancel();
				MineJob.cancel();
				OutdoorJob.cancel();
				HusbandryJob.cancel();
				MobHuntJob.cancel();
				RestockTrip.cancel();
				BaritoneProfile.restore();
				state = State.IDLE;
			}
			// Leaving the world mid-fight used to leave "suspended" set, so the next job
			// would never be ticked (it looked like Guardian was still in charge).
			suspended = false;
			return;
		}
		if (!isRunning())
			return;
		if (suspended) {
			lastHealth = player.getHealth(); // the Guardian is in charge until it's safe
			return;
		}

		float health = player.getHealth();
		if (BotConfig.pauseOnDamage && lastHealth >= 0 && health < lastHealth && !forcesFight() && !fromMob(player)) { // Getting hit is expected there
			end("Took damage, so I stopped. You're in control.", ChatFormatting.YELLOW);
			state = State.IDLE;
			return;
		}
		lastHealth = health;

		switch (state) {
			case CHECKING_CHESTS -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive()) {
					int checked = RestockTrip.checkedThisTrip();
					for (String problem : RestockTrip.problems())
						BuildController.say(Component.literal(problem).withStyle(ChatFormatting.YELLOW));
					int kinds = BaseData.totals().size();
					lastResult = "Checked " + checked + " chest" + (checked == 1 ? "" : "s") + "; " + kinds + " kinds of item stored";
					end(lastResult + ". See \"Base inventory\" in the menu.", ChatFormatting.GREEN);
					state = State.DONE;
					doneAt = System.currentTimeMillis();
				}
			}
			case SMELTING -> {
				SmeltJob.tick();
				if (!SmeltJob.isActive())
					jobDone(SmeltJob.finalMessage(), SmeltJob.problems());
			}
			case CRAFTING -> {
				CraftJob.tick();
				if (!CraftJob.isActive())
					jobDone(CraftJob.finalMessage(), CraftJob.problems());
			}
			case FARMING -> {
				FarmJob.tick();
				if (!FarmJob.isActive())
					jobDone(FarmJob.finalMessage(), FarmJob.problems());
			}
			case MINING -> {
				MineJob.tick();
				if (!MineJob.isActive())
					jobDone(MineJob.finalMessage(), MineJob.problems());
			}
			case WOODCUTTING, GATHERING, HUNTING -> {
				OutdoorJob.tick();
				if (!OutdoorJob.isActive())
					jobDone(OutdoorJob.finalMessage(), OutdoorJob.problems());
			}
			case HUSBANDRY -> {
				HusbandryJob.tick();
				if (!HusbandryJob.isActive())
					jobDone(HusbandryJob.finalMessage(), HusbandryJob.problems());
			}
			case GUARDING, MOB_HUNTING -> {
				MobHuntJob.tick();
				if (!MobHuntJob.isActive())
					jobDone(MobHuntJob.finalMessage(), MobHuntJob.problems());
			}
			default -> {
			}
		}
	}

	/** A job finished: print up to 6 problems and the result, then clean up (state DONE). */
	private static void jobDone(String message, List<String> problems) {
		int shown = 0;
		for (String p : problems) {
			if (shown++ >= 6) {
				BuildController.say(Component.literal("…and " + (problems.size() - 6) + " more.").withStyle(ChatFormatting.GRAY));
				break;
			}
			BuildController.say(Component.literal(p).withStyle(ChatFormatting.YELLOW));
		}
		lastResult = message;
		end(message, ChatFormatting.GREEN);
		state = State.DONE;
		doneAt = System.currentTimeMillis();
	}

	/** Cancels every job, stops Baritone, restores its settings, and prints a message. */
	private static void end(String message, ChatFormatting color) {
		suspended = false;
		SmeltJob.cancel();
		CraftJob.cancel();
		FarmJob.cancel();
		MineJob.cancel();
		OutdoorJob.cancel();
		HusbandryJob.cancel();
		MobHuntJob.cancel();
		RestockTrip.cancel();
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		BaritoneProfile.restore();
		BuildController.say(Component.literal(message).withStyle(color));
	}
}
