package net.travelboy.minestructor.bot;

import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.GoalNear;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.selection.Box;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.InBedChatScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Survival project mode: given a schematic, a base, chests and workstations, the bot plays survival
 * on its own until the schematic is built.
 *
 * <h2>The loop</h2>
 * Every time nothing is running, {@link #decide()} looks at the world fresh and starts exactly ONE
 * task. Priorities, highest first:
 * <ol>
 *   <li><b>Survive</b>: dead -> respawn and recover items ({@link RecoverJob}); hurt -> rest in the
 *       base and eat; inventory nearly full -> put things away ({@link DepositTrip}); better armor
 *       or a shield in the inventory -> wear it.</li>
 *   <li><b>Night</b> ({@link BotConfig#projNight}): sleep in a base bed ({@link SleepJob}); or spend
 *       it in the underground shelter ({@link BurrowJob}: a staircase down, a door, a small room with
 *       the first chest, table and furnace), door shut, doing only safe work from there (mining from
 *       the room's back wall, crafting/smelting at stations in the shelter). The shelter is dug early
 *       on the first day (as soon as there's a table and a pickaxe), or right away if night falls
 *       first. Torches come from charcoal smelted from the first day's logs.</li>
 *   <li><b>Build site</b>: natural trees standing in or hanging into the schematic box come down
 *       first ({@link SiteClearJob}; daytime, drops picked up).</li>
 *   <li><b>Essentials</b>: a base chest and a crafting table (crafted and placed by
 *       {@link PlaceJob} if missing), a furnace once anything needs smelting or cooking.</li>
 *   <li><b>Tools</b>: a wooden pickaxe only, then straight to a stone set (pickaxe, sword, axe,
 *       shovel, hoe), the cobblestone for all of it mined together from the shelter; iron tools once
 *       there's iron; armor and a shield once iron is available ({@link BotConfig#projArmor}). A
 *       pickaxe counts until it breaks (tools are used up, then replaced). Mining goes deep (for
 *       ores) only with torches and a stone pickaxe; before that only stone (and coal) at the mine
 *       entrance's level, in short trips. Torches (charcoal from logs) and lighting the shelter come
 *       early.</li>
 *   <li><b>Food</b>: keep {@link BotConfig#projFoodStock} food items. The source is a crop farm in
 *       the base: made early ({@link FarmSetupJob}: a hoe and seeds from grass, water within 4
 *       blocks of every cell (a pond in the base, or a bucket of water poured into a dug hole, so the
 *       bucket's iron comes first then), then till and plant)
 *       when the base has none, harvested every 5 minutes ({@link FarmJob}), wheat baked into bread,
 *       raw food cooked. Hunting ({@link HuntJob}) only in an emergency (almost no food), or when
 *       farming is turned off ({@link BotConfig#projFarm}); never as a first step. Carries at least 4 (fetched from the base
 *       chests). When food runs low it jumps ahead of the tools and the project.</li>
 *   <li><b>Base</b>: light it ({@link LightJob}) if enabled.</li>
 *   <li><b>Project</b>: whatever the schematic still needs. When enough materials are in stock,
 *       build ({@link BuildController}, which fetches from the base chests).</li>
 * </ol>
 * All needs are planned together by {@link ProjectPlanner} (so stock is shared sensibly) and the
 * first READY action of the most important need is executed: craft (recipe book via
 * {@link CraftJob}, otherwise by hand via {@link ManualCraftJob}), smelt ({@link SmeltJob}), mine
 * ({@link MineJob}), gather on the surface ({@link GatherJob}), farm, or hunt. After the task the
 * world has changed, so the whole plan is made again: nothing stale is ever acted on.
 *
 * <h2>Background smelting</h2>
 * A smelt whose furnaces need more than 15 s is parked ({@link #parkSmelt}). The bot works on other
 * things while they cook, and {@link #resumeSmelt} brings it back to collect once they're done. The
 * planner counts what's cooking ({@link #withPending}), so the same items aren't gathered or smelted
 * again in the meantime.
 *
 * <h2>Never looping forever</h2>
 * Every action's gain is measured (stock of its items before vs after). An action that gains
 * nothing twice is put on hold for 5 minutes, after 4 times for 30 minutes; held actions are left
 * out of planning, so the planner picks another way (or reports the item as "needs you"). The
 * schematic is built around items that can't be obtained; when only those are left the project
 * pauses with a list for the player.
 *
 * <h2>Cracks it closes before they appear</h2>
 * <ul>
 *   <li><b>Dying</b>: respawns (like pressing the button), walks back for the drops
 *       ({@link RecoverJob}) and carries on; 3 deaths in 20 minutes pause the project. A death screen
 *       left open after respawning is closed.</li>
 *   <li><b>Hunger mid-task</b>: long outdoor tasks are frozen for an eating break
 *       ({@link #EAT_DURING}), then re-plan through {@link Guardian#interruptJobs()}.</li>
 *   <li><b>Full inventory / full chests</b>: deposits when 5 or fewer slots are free; when every base
 *       chest is full, another chest is crafted and placed first. A deposit that frees nothing is held.</li>
 *   <li><b>Locked recipes</b>: crafted by hand in the grid ({@link ManualCraftJob}).</li>
 *   <li><b>Things it can't get</b> (nether blocks, mob loot): the schematic is built around them and
 *       the project pauses with a list only when nothing else is left. Extras it can't get (armor, a
 *       bed) are simply skipped.</li>
 *   <li><b>The player's things</b>: gathering never touches the base, farms, the schematic or
 *       anything near a chest/workstation, only natural trees, and hunting leaves pets, named,
 *       leashed and penned animals alone and always leaves two of each kind
 *       ({@link BaseLayout#isProtected}). Baritone may not break base furniture or torches
 *       ({@link BaritoneProfile}).</li>
 *   <li><b>Far schematic parts</b> in unloaded chunks: walks over so they load (task TRAVEL).</li>
 *   <li><b>Equipping that fails</b> is tried at most 3 times per item; a
 *       spot that can't be built on is held like any fruitless action.</li>
 *   <li><b>Planning blow-ups</b>: the planner has a work budget, and a decision that throws waits
 *       10 s instead of crashing the tick ({@link #decideSafely}).</li>
 * </ul>
 *
 * <h2>Integration</h2>
 * Runs alongside {@link Guardian} (which suspends it during fights, see the epoch pattern) and
 * drives the survival jobs directly (not through {@link SurvivalController}, which refuses to start
 * while a project runs). The build itself runs through {@link BuildController} as a "project round"
 * ({@link BuildController#startForProject()}: survival only, base chests always usable, no "stop if
 * short", no stop on damage, no menu hints in chat). Hooks elsewhere: the N key and world changes
 * stop/reset it ({@link MinestructorClient}, {@link WorldStore}); {@link ConstructionStorage#usesBase()};
 * the Sidebar's project panel; {@link ProjectScreen}. Project state is saved per world in
 * {@code project.json} so a project can be resumed after rejoining (it never auto-starts).
 *
 * <h2>Porting notes</h2>
 * <ul>
 *   <li>Armor is recognised by its {@code DataComponents.EQUIPPABLE} slot (1.21.2+) and put on by
 *       using it ({@code gameMode.useItem}); the shield goes to the off hand with the F-key packet
 *       ({@code ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND}).</li>
 *   <li>Respawning is {@code LocalPlayer#respawn()} (what the death screen's button calls). The button
 *       doesn't close the screen itself, so a death screen still open once the new player is alive
 *       is closed explicitly, to be safe.</li>
 * <li>Night is by the clock ({@link Bedtime#night}), not {@code Level#isDarkOutside()}, which rain sets too.</li>
 * <li>The schematic box comes from {@link PlacementReader#enclosingBox} (the enabled sub-region boxes joined;
 *       Litematica's own {@code SchematicPlacement#getEclosingBox()} (sic) was often null).</li>
 * </ul>
 */
public final class ProjectController {
	public enum State {
		IDLE("Idle"), RUNNING("Working"), PAUSED("Paused"), DONE("Finished");

		public final String label;

		State(String label) {
			this.label = label;
		}
	}

	/** What the controller is doing right now. */
	enum Task {
		NONE, WAIT, DEPOSIT, FETCH, REST, NIGHT_WAIT, SLEEP, BED_WAIT, STRIP, SITE, RECOVER, PLACE, GATHER, HUNT, MINE, FARM, FARM_SETUP, BURROW, SHELTER, SMELT, CRAFT, MANUAL_CRAFT, LIGHT, BUILD,
		TRAVEL, EXPLORE
	}

	private static final String FILE_NAME = "project.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private static State state = State.IDLE;
	private static Task task = Task.NONE;
	private static String goal = "";
	/** Shown instead of "Thinking" while it waits for the build area to load. */
	private static String loadNote = "";
	private static String pauseReason = "";
	private static @Nullable String placementName;
	private static @Nullable BlockPos placementOrigin;
	private static boolean suspended = false;
	private static int taskTicks = 0;
	private static int waitTicks = 0;
	private static long startedAt = 0;

	// gain tracking for the current task
	private static @Nullable String trackKey;
	private static Set<Item> trackItems = Set.of();
	private static int trackBefore = 0;

	/** How often an action gained nothing in a row, and until when it is held (epoch millis, 0 = not held). */
	private record Attempt(int fails, long until) {
	}

	private static final Map<String, Attempt> attempts = new HashMap<>();
	private static List<ProjectPlanner.Missing> missing = List.of();
	private static @Nullable DepositTrip deposit;
	private static @Nullable MaterialReport report;
	private static long reportAt = 0;
	private static int lastBuildPlaceable = -1;
	private static int buildRounds = 0;
	private static int buildNoProgress = 0;
	/**
	 * (test feedback: "why did it double spam the blocks-to-go message" and "why did it say not making progress, it
	 * was making progress, it just stopped"): it was waiting for stone in the furnaces. The next planned section needed
	 * stone, so each build round stopped at once ("out of materials"). The project started two empty rounds back to back,
	 * then a third, and counted all three as stuck rounds ("the build isn't making progress", build held 10 minutes).
	 * Now a round that ends out of materials isn't counted as stuck. Instead the project remembers what it stopped for
	 * ({@link BuildController#waitingFor}) and how much of it was in stock, and only starts another round once it has more.
	 */
	private static Map<Item, Integer> buildWaitNeed = Map.of();
	private static int buildWaitHave = 0;
	/**
	 * (test feedback: "I left it running overnight, why is it stuck waiting for things to change"): the wait
	 * had no end. The round stopped for blocks it couldn't get more of (items held after failed tries, or a placement
	 * that wasn't really about materials), so the stock of them never grew. It never started another round, and
	 * "Nothing to do right now (waiting for things to change)" ran from 3 am to 7 am with 2504 blocks still to place. Now
	 * the wait also ends after {@link #BUILD_WAIT_MAX_MS}, and when the stock already covers everything it waited for.
	 */
	private static long buildWaitSince = 0;
	private static final long BUILD_WAIT_MAX_MS = 5 * 60_000L;

	/** How many of these blocks the stock covers. */
	private static int haveOf(Map<Item, Integer> need, Map<Item, Integer> stock) {
		int n = 0;
		for (Map.Entry<Item, Integer> e : need.entrySet())
			n += Math.min(e.getValue(), stock.getOrDefault(e.getKey(), 0));
		return n;
	}

	/** The last time a materials wait was ended because nothing makes them. */
	private static long noMakerAt = 0;

	/** Some action of the plan produces one of these items (crafted, smelted or gathered). */
	private static boolean planMakesAny(ProjectPlanner.Plan plan, Set<Item> items) {
		for (ProjectPlanner.Action a : plan.actions()) {
			boolean makes;
			if (a instanceof ProjectPlanner.Craft c)
				makes = items.contains(c.recipe().result());
			else if (a instanceof ProjectPlanner.Smelt s)
				makes = items.contains(s.output());
			else if (a instanceof ProjectPlanner.Gather g)
				makes = g.source().items().stream().anyMatch(items::contains);
			else
				makes = false;
			if (makes)
				return true;
		}
		return false;
	}

	/** No wait for materials, or there's more of what the last round ran out of. */
	private static boolean buildWaitOver(Map<Item, Integer> stock) {
		if (buildWaitNeed.isEmpty())
			return true;
		int have = haveOf(buildWaitNeed, stock), total = 0;
		for (int n : buildWaitNeed.values())
			total += n;
		// More of it, all of it, or waited long enough.
		boolean over = have > buildWaitHave || have >= total || System.currentTimeMillis() - buildWaitSince > BUILD_WAIT_MAX_MS;
		// (log watch: 3.5 minutes "Nothing to do right now (waiting for things to change)" while the furnaces made the
		// stone a stop was for, with other blocks it could have built): that stop was only to get the smelting
		// going; once the furnaces are on it, build meanwhile (233b doesn't stop the same shortage again for 10 minutes).
		if (!over && SmeltJob.isParked() && BuildController.waitingForLowLayer())
			over = true;
		if (over)
			buildWaitNeed = Map.of();
		return over;
	}
	private static int placedBeforeBuild = 0;
	/**
	 * The most blocks ever seen placed correctly. Any rise, however the round ended (bedtime,
	 * food, a fight), clears the no-progress count, not just a round that ended on its own.
	 */
	private static int progressMark = -1;
	/** Cleanup-only rounds started this session (a finished build with climbing dirt left). */
	private static int cleanupRounds = 0;

	/** Records progress seen in {@code r}; returns true (and clears the count) when it's more than ever before. */
	private static boolean noteProgress(@Nullable MaterialReport r) {
		if (r == null)
			return false;
		// A stray taken down counts as progress too (MaterialReport.progressMark)
		boolean more = progressMark >= 0 && r.progressMark() > progressMark;
		if (r.progressMark() > progressMark)
			progressMark = r.progressMark();
		if (more)
			buildNoProgress = 0;
		return more;
	}
	private static boolean sleepFailedTonight = false;
	/** Failed attempts to get into bed tonight (5 = give up for the night, see {@link #sleepFailed}). */
	private static int sleepTries = 0;
	/** Tasks bedtime doesn't interrupt: sleeping already, an expedition (it camps), getting dropped items back. */
	private static final Set<Task> NO_BED_INTERRUPT = java.util.EnumSet.of(Task.NONE, Task.SLEEP, Task.BED_WAIT, Task.EXPLORE, Task.RECOVER);
	/** Work out in the open that dusk stops when there's no bed to go to. */
	private static final Set<Task> OUTDOOR = java.util.EnumSet.of(Task.BUILD, Task.GATHER, Task.HUNT, Task.FARM, Task.FARM_SETUP, Task.LIGHT,
			Task.TRAVEL, Task.SITE);
	private static long duskSaidAt = 0;
	private static boolean wasNight = false;
	private static long darkCheckAt = 0;
	private static boolean darkCached = false;
	private static long farmedAt = 0;
	private static int restTicks = 0;
	/** Free inventory slots when the current deposit trip started (a trip that frees none is a failure). */
	private static int depositSlotsBefore = 0;
	/** The last deposit found every base chest full: make and place another chest before anything else. */
	private static boolean chestsFull = false;
	/** "straight to building" was said (once per stretch of being ready). */
	private static boolean saidReady = false;
	/** The last decision found everything for the build in stock and a bed (see {@code decide}). */
	private static boolean readyNow = false;
	/** Everything the schematic still needs is in stock (no mining then). */
	private static boolean materialsReadyNow = false;
	/** "Too shallow to mine" was said this session. */
	private static boolean saidNoMine = false;
	/** How often each armor piece / shield was tried on (equipping that fails 3 times is left alone). */
	private static final Map<Item, Integer> gearTries = new HashMap<>();
	/** Food carried when the current food fetch started. */
	private static int fetchFoodBefore = 0;
	/** The tools the current fetch is for (null = a food fetch). */
	private static @Nullable Set<Item> fetchTools;
	/** Waiting safely after the project is done (see restTick), its step and its tick counter. */
	private static boolean resting = false;
	private static int restPhase = 0;
	private static int doneTicks = 0;
	/** When a mining trip was first held back for lack of torches (0 = not held); see startMine. */
	private static long noTorchMineSince = 0;
	/** What the current hunt is for (to send an expedition after it when no animals are near). */
	private static ItemSources.@Nullable Source huntSource;
	private static int huntCount;
	/** Ticks spent breaking blocks in water (or short of air) during a job; see {@link #waterGuard}. */
	private static int wetTicks = 0;
	/** Goal label of the "get out of the water" walk (a TRAVEL task the water guard leaves alone). */
	private static final String ESCAPE_WATER = "Get out of the water";
	/**
	 * Background smelting: the goal, attempt key and outputs of the smelt that was left cooking
	 * ({@link SmeltJob#park()}), so collecting it later is reported and judged like the original task.
	 */
	private static String parkedGoal = "";
	private static @Nullable String parkedKey = null;
	private static Set<Item> parkedOutputs = Set.of();
	/** The item the current PLACE task is putting down. */
	private static @Nullable Item placing;
	/** Eating in the middle of an outdoor task (see {@link #EAT_DURING}); the task is frozen meanwhile. */
	private static boolean eatingBreak = false;
	/**
	 * Tasks that don't eat by themselves and can run for minutes. When the player gets hungry during
	 * one of these, the controller stops Baritone, eats, and then makes the job re-plan its current
	 * step exactly as after a fight ({@link Guardian#interruptJobs()}). The build, mining trips and the
	 * waits/rest handle food themselves; the short container tasks (crafting, smelting, chest trips)
	 * just finish first.
	 */
	private static final Set<Task> EAT_DURING = java.util.EnumSet.of(Task.GATHER, Task.HUNT, Task.FARM, Task.FARM_SETUP, Task.BURROW, Task.LIGHT, Task.RECOVER, Task.TRAVEL,
			Task.PLACE, Task.EXPLORE, Task.SITE);

	// death handling
	private static boolean dead = false;
	private static int deadTicks = 0;
	private static @Nullable BlockPos deathPos;
	private static String deathDim = "";
	private static final List<Long> deaths = new ArrayList<>();

	private ProjectController() {
	}

	// ------------------------------------------------------------------ info

	/** The project's state (Idle / Working / Paused / Finished). */
	public static State state() {
		return state;
	}

	/** True while the project is working (not paused). Other controllers refuse to start meanwhile. */
	public static boolean isRunning() {
		return state == State.RUNNING;
	}

	/** True while the project's current task is building the schematic (its own rules for breaking apply). */
	public static boolean building() {
		return task == Task.BUILD;
	}

	/** True while the project panel should be shown (working or paused). */
	public static boolean showSidebar() {
		return state == State.RUNNING || state == State.PAUSED;
	}

	/** What the current task is for ("A better pickaxe", "Materials for the build"...). */
	public static String goal() {
		return goal;
	}

	/** Why the project paused (empty when it didn't). */
	public static String pauseReason() {
		return pauseReason;
	}

	/** What the last plan couldn't obtain (the "needs you" list). */
	public static List<ProjectPlanner.Missing> missing() {
		return missing;
	}

	/** The last analysis of the schematic (may be up to 20 s old), or null. */
	public static @Nullable MaterialReport report() {
		return report;
	}

	/** Name of the project's schematic placement. */
	public static @Nullable String placementName() {
		return placementName;
	}

	/** Time since the project was first started (survives resuming and rejoining). */
	public static long elapsedMillis() {
		return startedAt == 0 ? 0 : System.currentTimeMillis() - startedAt;
	}

	/** One line for the sidebar. */
	public static String activity() {
		if (suspended && Guardian.active())
			return Guardian.activity();
		if (eatingBreak)
			return "Eating (back to it in a moment)";
		if (state == State.PAUSED)
			return pauseReason;
		if (state == State.DONE)
			return resting ? "The project is built! Waiting " + (BurrowJob.exists() ? "in the shelter" : "in the base") + " until you're back (press a movement key)."
					: "The project is built!";
		String line = switch (task) {
			case NONE -> loadNote.isEmpty() ? "Thinking" : loadNote; // What it's waiting for
			case WAIT -> "Waiting (" + Math.max(0, waitTicks / 20) + "s): " + goal;
			case DEPOSIT -> deposit != null ? deposit.activity() : "Putting things away";
			case FETCH -> RestockTrip.activity();
			case REST -> "Resting in the base to heal" + (FoodManager.isActive() ? " (eating)" : "");
			case NIGHT_WAIT -> "Night: staying safe in the base";
			case BED_WAIT -> {
				Level lv = Minecraft.getInstance().level;
				yield lv == null ? "Going to bed" : "By the bed: can sleep in " + Bedtime.fmt(Bedtime.ticksUntilSleep(lv));
			}
			case SLEEP -> SleepJob.activity();
			case STRIP -> StripJob.activity();
			case SITE -> SiteClearJob.activity();
			case RECOVER -> RecoverJob.activity();
			case PLACE -> PlaceJob.activity();
			case GATHER -> GatherJob.activity();
			case HUNT -> HuntJob.activity();
			case MINE -> MineJob.activity();
			case FARM -> FarmJob.activity();
			case FARM_SETUP -> FarmSetupJob.activity();
			case BURROW, SHELTER -> BurrowJob.activity();
			case SMELT -> SmeltJob.activity();
			case CRAFT -> CraftJob.activity();
			case MANUAL_CRAFT -> ManualCraftJob.activity();
			case LIGHT -> LightJob.activity();
			case BUILD -> BuildController.activity();
			case TRAVEL -> goal;
			case EXPLORE -> ExpeditionJob.activity();
		};
		if (task != Task.SMELT && SmeltJob.isParked()) {
			long left = SmeltJob.secondsLeft();
			line += left > 0 ? " (furnaces done in " + (left / 60) + "m " + (left % 60) + "s)" : " (furnaces done)";
		}
		return line;
	}

	/** True when the open in-bed screen is ours (the bot is sleeping). */
	static boolean sleeping() {
		return (task == Task.SLEEP && SleepJob.sleeping()) || (task == Task.EXPLORE && ExpeditionJob.sleeping());
	}

	// ------------------------------------------------------------------ start / stop

	/** Checks what's missing before a project can start; empty list = ready. */
	public static List<String> problemsBeforeStart() {
		List<String> out = new ArrayList<>();
		if (Minecraft.getInstance().player == null)
			out.add("Not in a world.");
		if (BuildController.choice() == null)
			out.add("Pick a schematic placement in the Construction tab.");
		if (!BaseData.hasBounds())
			out.add("Set the base area in the Project tab.");
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null && (p.getAbilities().instabuild || p.isSpectator()))
			out.add("Project mode is for survival (you're in creative or spectator).");
		return out;
	}

	/** Starts (or resumes) the project for the chosen placement. Returns an error, or null. */
	public static @Nullable String start() {
		List<String> problems = problemsBeforeStart();
		if (!problems.isEmpty())
			return problems.get(0);
		if (BuildController.isRunning())
			return "A construction build is running. Stop it first.";
		if (SurvivalController.isRunning())
			return "A survival task is running. Stop it first.";
		SchematicPlacement p = BuildController.choice();
		if (p == null)
			return "Pick a schematic placement first.";
		// Resuming = same placement as the running/paused project, or as the one saved for this world
		// (after rejoining, the in-memory state is gone but project.json remembers it).
		boolean resume = state != State.DONE && (p.getName().equals(placementName) || p.getName().equals(savedProjectName()));
		placementName = p.getName();
		placementOrigin = p.getOrigin();
		setBuildBox(p);
		if (!resume) {
			attempts.clear();
			startedAt = 0;
			deaths.clear();
			LightJob.reset();
			GatherJob.reset();
		}
		gearTries.clear();
		SiteClearJob.reset(); // the scan belongs to this placement's box
		ItemSources.miningImpossible = false; // Checked again for this world
		saidNoMine = false;
		chestsFull = false;
		dead = false;
		loadFromFile(p.getName()); // the start time of an earlier session on this placement
		if (startedAt == 0)
			startedAt = System.currentTimeMillis();
		state = State.RUNNING;
		pauseReason = "";
		task = Task.NONE;
		suspended = false;
		report = null;
		buildRounds = 0;
		buildNoProgress = 0;
		buildWaitNeed = Map.of();
		buildWaitHave = 0;
		progressMark = -1;
		cleanupRounds = 0;
		lastBuildPlaceable = -1;
		BaritoneProfile.apply(Set.of(), true);
		adoptExistingBase();
		save();
		BuildController.say(Component.literal("Project \"" + p.getName() + "\" " + (resume ? "resumed" : "started")
				+ ". I'll gather, craft, smelt, farm and mine what it needs, keep myself safe, and build it. Press N to stop.").withStyle(ChatFormatting.AQUA));
		return null;
	}

	/**
	 * (test feedback: the player may already have a house, farm, chests and furnaces in the base).
	 * On every start the base area is searched: chests become base chests, furnaces, crafting tables
	 * and beds become workstations, crop fields become farms (the same searches as the menu's "Find"
	 * buttons). So the bot uses what's there instead of building duplicates (no new farm when there's
	 * one, no new crafting table...). Their buildings are left alone ({@link BaseLayout#nearPlayerBuild}).
	 */
	private static void adoptExistingBase() {
		if (!BaseData.hasBounds())
			return;
		BaseLayout.resetBuildZone(); // look at the base afresh
		BaseData.ScanResult chests = BaseData.addAllChestsInBounds();
		BaseData.ScanResult stations = BaseData.addAllStationsInBounds();
		BaseData.ScanResult farms = BaseData.detectFarms();
		List<String> found = new ArrayList<>();
		if (chests.added() > 0)
			found.add(chests.added() + " chest" + (chests.added() == 1 ? "" : "s"));
		if (stations.added() > 0)
			found.add(stations.added() + " workstation" + (stations.added() == 1 ? "" : "s"));
		if (farms.added() > 0)
			found.add(farms.added() + " farm" + (farms.added() == 1 ? "" : "s"));
		if (!found.isEmpty())
			BuildController.say(Component.literal("Found in your base: " + String.join(", ", found) + ". I'll use them, and I'll leave your buildings alone.")
					.withStyle(ChatFormatting.GRAY));
	}

	/** Stops the project (N key, menu, world change). The saved state allows resuming later. */
	public static void stop() {
		if (isResting()) {
			endRest("Stopped waiting; you're in control.");
			return;
		}
		if (state != State.RUNNING && state != State.PAUSED)
			return;
		stopTask();
		BaritoneProfile.restore();
		state = State.IDLE;
		task = Task.NONE;
		save();
		BuildController.say(Component.literal("Project stopped. Open the Project screen to resume.").withStyle(ChatFormatting.GRAY));
	}

	/** Pause button (Project screen / construction menu): stop the task, keep the project for Resume. */
	public static void pauseFromMenu() {
		if (state == State.RUNNING)
			pause("Paused by you.");
	}

	/** True while the project is paused by the bot itself (not by you): it still defends itself then. */
	public static boolean pausedByBot() {
		return state == State.PAUSED && !pausedByUser;
	}

	/** The pause came from the Pause button (the player is there); otherwise the bot paused itself. */
	private static boolean pausedByUser = false;

	/** Stops the current task and pauses with a reason (shown in chat, the sidebar and the Project screen). */
	private static void pause(String why) {
		Journal.log("project", "paused: {}", why);
		pausedByUser = why.equals("Paused by you.");
		stopTask(false); // a smelt left cooking is collected after Resume
		BaritoneProfile.restore();
		state = State.PAUSED;
		pauseReason = why;
		task = Task.NONE;
		save();
		BuildController.say(Component.literal("Project paused: " + why).withStyle(ChatFormatting.YELLOW));
	}

	/** The schematic is complete: stop everything, mark the project done and hand control back. */
	private static void finishProject() {
		stopTask();
		state = State.DONE;
		task = Task.NONE;
		save();
		long mins = elapsedMillis() / 60000;
		// (feature request): when it's done, wait somewhere safe for the player to come back instead
		// of standing wherever the last block went. Any movement key, jump or mouse button (or N) hands
		// control back.
		resting = true;
		restPhase = 0;
		doneTicks = 0;
		// (test feedback: "and now it just broke a spruce plank"): the walk to the shelter used the player's own
		// Baritone settings (breaking allowed, nothing protected), so from up on the house it dug its way down through
		// the build. The finished build is protected now: the project profile, with no breaking at all on this walk.
		// endRest puts the player's settings back.
		BaritoneProfile.apply(Set.of(), true);
		BaritoneProfile.finishingTouches(true);
		BaritoneProfile.projectDone(true); // And no dirt put down on the way (nobody would take it down)
		BuildController.say(Component.literal("Project \"" + placementName + "\" is finished, built from scratch in survival in " + (mins / 60) + "h " + (mins % 60)
				+ "m. I'll wait " + (BurrowJob.exists() ? "in the shelter" : "in the base") + " until you're back; press any movement key (or N) to take over.")
				.withStyle(ChatFormatting.GREEN));
	}

	/** True while waiting safely after finishing the project (Guardian keeps defending). */
	public static boolean isResting() {
		return resting && state == State.DONE;
	}

	/** Ends the waiting (the player is back): hands everything back. */
	private static void endRest(@Nullable String message) {
		resting = false;
		BurrowJob.cancel();
		FoodManager.cancel();
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
		BaritoneProfile.restore();
		if (message != null)
			BuildController.say(Component.literal(message).withStyle(ChatFormatting.GREEN));
	}

	/**
	 * Waiting after the project is done: into the shelter with the door shut (or to the middle of the
	 * base when there's none), then idle there, eating when hungry and going back in if pushed out.
	 * {@link Guardian} keeps defending (see {@link #isResting()}). The player pressing any movement,
	 * jump or mouse button key ends it. The bot never presses those keys itself while waiting; the
	 * check is skipped while eating or fighting, which do.
	 */
	private static void restTick(Minecraft mc, LocalPlayer player) {
		doneTicks++;
		if (Guardian.active())
			return;
		boolean human = mc.screen == null && !FoodManager.isActive() && doneTicks > 40
				&& (mc.options.keyUp.isDown() || mc.options.keyDown.isDown() || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown()
						|| mc.options.keyJump.isDown() || mc.options.keyAttack.isDown() || mc.options.keyUse.isDown());
		if (human) {
			endRest("Welcome back! The build is done; you're in control.");
			return;
		}
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return;
		}
		if (FoodManager.hungry(player) && FoodManager.hasFood(player)) {
			FoodManager.start();
			return;
		}
		switch (restPhase) {
			case 0 -> {
				if (BurrowJob.exists()) {
					BurrowJob.startEnter();
				} else if (BaseData.hasBounds()) {
					BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(BaseLayout.groundAt(BaseLayout.center()), 2));
				}
				restPhase = 1;
			}
			case 1 -> {
				if (BurrowJob.isActive()) {
					BurrowJob.tick();
					return;
				}
				if (BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive())
					return;
				restPhase = 2;
				doneTicks = 41;
			}
			default -> {
				// Every minute: still in the shelter? (pushed out by a mob, or a fight moved us)
				if (doneTicks % 1200 == 0 && BurrowJob.exists() && !BurrowJob.inRoom(player))
					restPhase = 0;
			}
		}
	}

	/** World change: drop everything (the next world has its own project file). */
	public static void resetForWorld() {
		if (state == State.RUNNING || state == State.PAUSED)
			stopTask();
		resting = false;
		state = State.IDLE;
		task = Task.NONE;
		placementName = null;
		placementOrigin = null;
		attempts.clear();
		missing = List.of();
		report = null;
		BaseLayout.buildBox = null;
		RecipeBank.resetForWorld();
		farmPlotAt = 0;
		farmPlotCached = null;
		LightJob.reset();
		GatherJob.reset();
	}

	/**
	 * Called by {@link Guardian} when it takes over: freezes the current task (the jobs also wait by
	 * themselves while Guardian is active). Build rounds are left to {@link BuildController}'s own
	 * suspension.
	 */
	public static void suspendForThreat() {
		if (state != State.RUNNING || task == Task.BUILD)
			return; // the build handles its own suspension
		suspended = true;
		FoodManager.cancel();
	}

	/** Called by {@link Guardian} when it's safe again; the jobs re-plan through the epoch. */
	public static void resumeAfterThreat() {
		suspended = false;
	}

	/**
	 * Publishes the schematic's enclosing box to {@link BaseLayout#buildBox} (protected from gathering,
	 * lighting and placing).
	 */
	private static void setBuildBox(SchematicPlacement p) {
		Box b = PlacementReader.enclosingBox(p); // Litematica's own field is often null
		if (b == null || b.getPos1() == null || b.getPos2() == null) {
			BaseLayout.buildBox = null;
			return;
		}
		BlockPos a = b.getPos1(), c = b.getPos2();
		BaseLayout.buildBox = new int[] { Math.min(a.getX(), c.getX()), Math.min(a.getY(), c.getY()), Math.min(a.getZ(), c.getZ()), Math.max(a.getX(), c.getX()),
				Math.max(a.getY(), c.getY()), Math.max(a.getZ(), c.getZ()) };
	}

	/** The project's placement among the loaded ones: same name and origin, else just the same name (it may have been moved). */
	private static @Nullable SchematicPlacement placement() {
		for (SchematicPlacement p : BuildController.placements())
			if (p.getName().equals(placementName) && (placementOrigin == null || p.getOrigin().equals(placementOrigin)))
				return p;
		for (SchematicPlacement p : BuildController.placements())
			if (p.getName().equals(placementName))
				return p;
		return null;
	}

	// ------------------------------------------------------------------ tick

	/**
	 * Called every client tick (after the build and survival controllers). Order: leaving the world ->
	 * idle; death -> respawn (and recover items, or pause after 3 deaths in 20 minutes); creative or
	 * spectator -> pause; Guardian in charge -> wait; an eating break; then the current task is ticked,
	 * or a new one is decided when none runs.
	 */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (isResting()) {
			if (player == null || mc.level == null || player.isDeadOrDying())
				endRest(null);
			else
				restTick(mc, player);
			return;
		}
		if (state != State.RUNNING)
			return;
		if (player == null || mc.level == null) {
			stopTask();
			state = State.IDLE;
			return;
		}
		// The project's Baritone profile (protections included) is always on while the project runs. Ending a
		// build round put the player's own settings back, and the walk to the bed that started right after ran with
		// breaking allowed and nothing protected (it broke a glass pane and a cobblestone wall to get there faster).
		if (!BaritoneProfile.isApplied())
			BaritoneProfile.apply(Set.of(), true);
		// Death: stop everything; respawn and recover if allowed.
		if (player.isDeadOrDying()) {
			if (!dead) {
				dead = true;
				deadTicks = 0;
				deathPos = player.blockPosition();
				deathDim = WorldStore.dimension();
				stopTask(false); // the furnaces don't care that we died
				task = Task.NONE;
				long now = System.currentTimeMillis();
				deaths.add(now);
				BuildHistory.noteDeath();
				deaths.removeIf(t -> now - t > 20 * 60_000);
				BuildController.say(Component.literal("I died at " + BlockPlacer.fmt(deathPos) + ".").withStyle(ChatFormatting.RED));
				if (deaths.size() >= 3) {
					dead = false;
					pause("Died 3 times in 20 minutes; something here is too dangerous. Check on things, then resume.");
					return;
				}
				if (!BotConfig.projRespawn) {
					dead = false;
					pause("Died (auto-respawn is off). Respawn and resume the project.");
					return;
				}
			}
			// Like pressing "Respawn" (the button is only active after 1 s; we wait 2 s, then retry every 3 s
			// in case the packet got lost).
			if (++deadTicks % 60 == 40)
				player.respawn();
			return;
		}
		if (mc.screen instanceof DeathScreen)
			mc.setScreen(null); // respawned (a new, living player): close a death screen that stayed open
		if (player.isSpectator() || player.getAbilities().instabuild) {
			dead = false;
			pause("Not in survival any more (game mode changed, or hardcore death).");
			return;
		}
		if (dead) {
			dead = false;
			if (deathPos != null) {
				RecoverJob.start(deathPos, deathDim);
				if (RecoverJob.isActive()) {
					beginTask(Task.RECOVER, "Recover dropped items", null, Set.of());
					return;
				}
			}
		}
		if (suspended) {
			if (!Guardian.active())
				suspended = false;
			else
				return;
		}
		// Night bookkeeping.
		boolean night = Bedtime.night(mc.level); // By the clock, not the sky (rain)
		if (night && !wasNight)
			sleepFailedTonight = false;
			sleepTries = 0;
		wasNight = night;

		// Hunger during a long outdoor task: freeze it, eat, then let the job re-plan.
		if (eatingBreak) {
			if (FoodManager.isActive()) {
				FoodManager.tick();
				return;
			}
			eatingBreak = false;
			Guardian.interruptJobs();
			return;
		}
		if (EAT_DURING.contains(task) && FoodManager.hungry(player) && FoodManager.hasFood(player) && mc.screen == null
				&& player.containerMenu == player.inventoryMenu) {
			try {
				BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
			} catch (Throwable ignored) {
			}
			FoodManager.start();
			eatingBreak = FoodManager.isActive();
			if (eatingBreak)
				return;
		}

		if (waterGuard(mc, player))
			return;

		// Bedtime comes first ("absolutely prioritize sleep"): when the walk to the bed takes about
		// as long as the time left before a bed can be used, drop whatever is going on and go.
		if (taskTicks % 20 == 0 && !NO_BED_INTERRUPT.contains(task) && !Guardian.active() && bedtimeDue(player, mc.level)) {
			BlockPos bed = SleepJob.nearestBed();
			BuildController.say(Component.literal("Bedtime in " + Bedtime.fmt(Bedtime.ticksUntilSleep(mc.level)) + " and the bed is about "
					+ Bedtime.fmt(bed == null ? 0 : Bedtime.travelTicks(player, bed)) + " away; heading there now.").withStyle(ChatFormatting.AQUA));
			stopTask(false);
			beginTask(Task.BED_WAIT, "Sleep through the night", null, Set.of());
			return;
		}
		// No bed yet: outdoor work still stops in time for dusk, so the next decision can make and place a
		// bed (or get into the shelter) before the mobs come out. (log: it built through the whole
		// night with no bed, and died to zombies twice).
		if (taskTicks % 20 == 0 && OUTDOOR.contains(task) && !Guardian.active() && SleepJob.nearestBed() == null && duskDue(player, mc.level)) {
			if (System.currentTimeMillis() - duskSaidAt > 60_000)
				BuildController.say(Component.literal("It'll be dark soon and I have no bed; stopping to sort out the night.").withStyle(ChatFormatting.AQUA));
			duskSaidAt = System.currentTimeMillis();
			stopTask(false);
			endTask();
			return;
		}

		taskTicks++;
		switch (task) {
			case NONE -> decideSafely();
			case WAIT -> {
				if (--waitTicks <= 0 || SmeltJob.readyToCollect())
					endTask();
				else if (FoodManager.isActive())
					FoodManager.tick();
				else if (FoodManager.hungry(player) && FoodManager.hasFood(player))
					FoodManager.start();
			}
			case DEPOSIT -> {
				if (deposit != null) {
					deposit.tick();
					if (!deposit.isDone())
						return;
					report(deposit.problems());
					boolean full = false;
					for (String problem : deposit.problems())
						if (problem.startsWith("The base chests are full"))
							full = true;
					chestsFull = full;
					// A trip that frees no slots would just be repeated: hold it (see attempts).
					if (MenuClicker.freeSlots(player) <= depositSlotsBefore)
						fail("deposit");
					else
						attempts.remove("deposit");
					deposit = null;
				}
				endTask();
			}
			case FETCH -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive()) {
					Set<Item> tools = fetchTools;
					fetchTools = null;
					if (tools != null) {
						boolean got = false;
						Map<Item, Integer> carried = MenuClicker.counts(player);
						for (Item t : tools)
							if (carried.getOrDefault(t, 0) > 0)
								got = true;
						if (!got)
							fail("fetch:tools");
					} else if (FoodManager.foodCount(player) <= fetchFoodBefore) {
						// Judged by the food carried (the total stock doesn't change when food moves out of a chest).
						fail("fetch:food");
					}
					endTask();
				}
			}
			case REST -> restTick(player);
			case NIGHT_WAIT -> nightTick(player, night);
			case BED_WAIT -> bedWaitTick(player);
			case SITE -> {
				SiteClearJob.tick();
				if (!SiteClearJob.isActive()) {
					BuildController.say(Component.literal(SiteClearJob.finalMessage()).withStyle(ChatFormatting.GRAY));
					if (SiteClearJob.clearedCount() == 0)
						block("site", 10); // nothing reachable right now (no blocks to pillar with?): later
					endTask();
				}
			}
			case STRIP -> {
				StripJob.tick();
				if (!StripJob.isActive()) {
					String m = StripJob.finalMessage();
					if (!m.isEmpty())
						BuildController.say(Component.literal(m).withStyle(ChatFormatting.GRAY));
					endTask();
				}
			}
			case SLEEP -> {
				SleepJob.tick();
				if (!SleepJob.isActive()) {
					if (SleepJob.failed()) {
						sleepFailed();
						BuildController.say(Component.literal(SleepJob.finalMessage()).withStyle(ChatFormatting.GRAY));
					} else
						BuildHistory.noteNight();
					endTask();
				}
			}
			case RECOVER -> {
				RecoverJob.tick();
				if (!RecoverJob.isActive()) {
					BuildController.say(Component.literal(RecoverJob.finalMessage()).withStyle(ChatFormatting.GRAY));
					endTask();
				}
			}
			case PLACE -> {
				PlaceJob.tick();
				if (!PlaceJob.isActive()) {
					if (PlaceJob.succeeded()) {
						if (trackKey != null)
							attempts.remove(trackKey);
						if (placing == Items.CHEST)
							chestsFull = false; // a fresh, empty chest
					} else {
						report(List.of(PlaceJob.finalMessage()));
						if (trackKey != null)
							fail(trackKey); // no good spot / couldn't place: try other things first
					}
					placing = null;
					endTask();
				}
			}
			case GATHER -> {
				GatherJob.tick();
				if (!GatherJob.isActive()) {
					report(GatherJob.problems());
					// None anywhere near the base: go and find it (cocoa beans only grow in jungles...).
					if (GatherJob.nothingFound() && GatherJob.lastSource() != null && startExpedition(GatherJob.lastSource(), GatherJob.lastGoal()))
						return;
					endTask();
				}
			}
			case EXPLORE -> {
				ExpeditionJob.tick();
				if (!ExpeditionJob.isActive()) {
					report(ExpeditionJob.problems());
					BuildController.say(Component.literal(ExpeditionJob.finalMessage()).withStyle(ExpeditionJob.succeeded() ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
					if (!ExpeditionJob.succeeded() && trackKey != null) {
						// Not found within the expedition's range: the planner lists it as missing for an
						// hour (so the project asks the player if the build needs it) instead of looping.
						for (Item i : trackItems)
							block("item:" + ProjectPlanner.id(i), 60);
						block(trackKey, 60);
					}
					endTask();
				}
			}
			case HUNT -> {
				HuntJob.tick();
				if (!HuntJob.isActive()) {
					report(HuntJob.problems());
					// No animals anywhere near: go to a herd it saw on an earlier trip, or look for one.
					if (HuntJob.nothingFound() && huntSource != null && startExpedition(huntSource, huntCount))
						return;
					endTask();
				}
			}
			case MINE -> {
				MineJob.tick();
				if (!MineJob.isActive()) {
					report(MineJob.problems());
					if (MineJob.reachedGoal())
						BuildController.say(Component.literal("Got enough from the mine; no more mining for that.").withStyle(ChatFormatting.GREEN));
					endTask();
				}
			}
			case FARM -> {
				FarmJob.tick();
				if (!FarmJob.isActive()) {
					farmedAt = System.currentTimeMillis();
					report(FarmJob.problems());
					endTask();
				}
			}
			case FARM_SETUP -> {
				FarmSetupJob.tick();
				if (!FarmSetupJob.isActive()) {
					report(FarmSetupJob.problems());
					BuildController.say(Component.literal(FarmSetupJob.finalMessage()).withStyle(FarmSetupJob.succeeded() ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
					if (FarmSetupJob.succeeded())
						attempts.remove("farm:setup");
					else
						fail("farm:setup");
					farmedAt = System.currentTimeMillis(); // just planted: nothing to harvest for a while
					endTask();
				}
			}
			case BURROW, SHELTER -> {
				BurrowJob.tick();
				if (!BurrowJob.isActive()) {
					report(BurrowJob.problems());
					if (task == Task.BURROW) {
						BuildController.say(Component.literal(BurrowJob.finalMessage()).withStyle(BurrowJob.succeeded() ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
						if (BurrowJob.succeeded())
							attempts.remove("burrow");
						else
							fail("burrow");
						// A door that couldn't go in is held off for a while, not retried every 2 s.
						if (BurrowJob.doorFailed())
							block("burrow:door", 10);
						endTask();
					} else if (BurrowJob.succeeded()) {
						// In the shelter: wait there (eating, re-deciding every 20 s: mining and crafting in
						// the shelter are fine at night).
						task = Task.NIGHT_WAIT;
						taskTicks = 0;
						goal = "Night: in the shelter";
					} else {
						fail("shelter");
						endTask();
					}
				}
			}
			case SMELT -> {
				SmeltJob.tick();
				if (!SmeltJob.isActive()) {
					// (question: "why did the smelting job fail"): how a smelt ended wasn't written down anywhere, so a
					// smelt held after "fruitless tries" couldn't be explained afterwards. Now the log says.
					MinestructorMod.LOGGER.info("Minestructor project: smelt '{}' ended: {} {}", trackKey, SmeltJob.finalMessage(), SmeltJob.problems());
					report(SmeltJob.problems());
					endTask();
				} else if (SmeltJob.canPark()) {
					// (test feedback): don't stand by the furnaces. Leave them cooking and do other
					// work. decide() comes back to collect once they're done (see parkSmelt).
					parkSmelt();
				}
			}
			case CRAFT -> {
				CraftJob.tick();
				if (!CraftJob.isActive()) {
					report(CraftJob.problems());
					endTask();
				}
			}
			case MANUAL_CRAFT -> {
				ManualCraftJob.tick();
				if (!ManualCraftJob.isActive()) {
					report(ManualCraftJob.problems());
					endTask();
				}
			}
			case LIGHT -> {
				LightJob.tick();
				if (!LightJob.isActive()) {
					darkCheckAt = 0;
					endTask();
				}
			}
			case TRAVEL -> {
				// Walking somewhere for the next decision (e.g. so the schematic's far chunks load).
				if (!BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().isActive() || taskTicks > 3600) {
					BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
					report = null; // re-analyse: more of the schematic may be loaded now
					endTask();
				}
			}
			case BUILD -> buildTick();
		}
	}

	/**
	 * {@link #decide()} guarded: an unexpected exception is logged and the controller waits 10 s instead
	 * of crashing the tick or retrying 20 times a second.
	 */
	private static void decideSafely() {
		try {
			decide();
		} catch (Throwable t) {
			MinestructorMod.LOGGER.error("Minestructor: project decision failed", t);
			waitFor(200, "Recovering from an error (see the log)");
		}
	}

	// ------------------------------------------------------------------ deciding

	/** Picks and starts the next task (see the class comment for the priorities). */
	private static void decide() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null)
			return;
		SchematicPlacement placement = placement();
		if (placement == null) {
			pause("The schematic placement \"" + placementName + "\" isn't loaded in Litematica any more.");
			return;
		}
		if (!BaseData.hasBounds()) {
			pause("The base area isn't set.");
			return;
		}
		setBuildBox(placement);
		BaritoneProfile.apply(Set.of(), true);
		Map<Item, Integer> stock = stock(player);
		boolean night = Bedtime.night(level); // By the clock, not the sky (rain)
		boolean nightSafeOnly = night && (BotConfig.projNight.equals("base") || (BotConfig.projNight.equals("sleep") && (SleepJob.nearestBed() == null || sleepFailedTonight)));
		// Dusk with no bed counts as night already: nothing new starts out in the open.
		if (!nightSafeOnly && SleepJob.nearestBed() == null && duskDue(player, level))
			nightSafeOnly = true;

		// 1) Survive.
		if (equipGear(player))
			return; // one gear change per decision; the next tick decides again
		if (MenuClicker.freeSlots(player) <= 5 && BaseData.chestCount() > 0 && !blocked("deposit") && (!nightSafeOnly || chestInShelter())
				&& startDeposit(player, stock))
			return;
		// Full inventory and full chests: a new chest can't even be crafted (no slot for the result).
		// Make room by dropping cheap filler or junk, then the next decisions craft and place a chest.
		if (chestsFull && MenuClicker.freeSlots(player) < 2 && dropJunk(player))
			return;
		// Keep some food on the bot: the jobs eat from the inventory, so fetch from the base chests when
		// it runs low (mining trips take their own).
		int carriedFood = FoodManager.foodCount(player);
		int storedFood = Math.max(0, foodStock(player, stock) - carriedFood);
		if (carriedFood < 4 && storedFood > 0 && BaseData.chestCount() > 0 && !blocked("fetch:food") && MenuClicker.freeSlots(player) >= 2
				&& (!nightSafeOnly || chestInShelter())) {
			RestockTrip.start(RestockTrip.Source.BASE, Map.of(), Math.min(16, storedFood));
			if (RestockTrip.isActive()) {
				fetchFoodBefore = carriedFood;
				fetchTools = null;
				beginTask(Task.FETCH, "Food to carry", null, Set.of());
				return;
			}
			fail("fetch:food");
		}
		if (player.getHealth() <= 8 && FoodManager.hasFood(player)) {
			beginTask(Task.REST, "Heal up", null, Set.of());
			restTicks = 0;
			BlockPos restAt = BaseData.burrowRoom() != null && BurrowJob.exists() ? BaseData.burrowRoom() : BaseLayout.groundAt(BaseLayout.center());
			BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(restAt, 1));
			return;
		}
		// 2) Night. Sleep the moment a bed works; head for it early enough to be there then (Bedtime).
		BlockPos bedNow = SleepJob.nearestBed();
		if (BotConfig.projNight.equals("sleep") && !sleepFailedTonight && !blocked("sleep") && bedNow != null) {
			if (Bedtime.canSleepNow(level)) {
				SleepJob.start();
				if (SleepJob.isActive()) {
					beginTask(Task.SLEEP, "Sleep through the night", null, Set.of());
					return;
				}
				sleepFailed();
			} else if (Bedtime.timeToHeadHome(level, player, bedNow)) {
				beginTask(Task.BED_WAIT, "Sleep through the night", null, Set.of());
				return;
			}
		}
		// Night, no bed placed, but one in hand or craftable from what's in stock: make it and put it in
		// the shelter, then sleep, instead of waiting the whole night out. (test feedback: "it has
		// all it needs to make a bed but it's choosing to wait out the night"): crafting at night was only
		// allowed at a table inside the shelter, and the table is up in the base.
		if ((night || Bedtime.ticksUntilSleep(level) < 2400) && BotConfig.projNight.equals("sleep") && SleepJob.nearestBed() == null && !sleepFailedTonight
				&& !blocked("night:bed")) {
			Item have = bedItem(stock);
			if (have != null && !blocked("place:" + ProjectPlanner.id(have))) {
				startPlace(have, "A bed to sleep in tonight");
				return; // placing it (or, if it couldn't start, a short wait with the placement held)
			} else if (have == null) {
				ProjectPlanner.Plan p = planFor(stock, bestPickTier(player, stock), bedFor(stock), 1);
				boolean craftOnly = !p.actions().isEmpty();
				for (ProjectPlanner.Action a : p.actions())
					if (!(a instanceof ProjectPlanner.Craft))
						craftOnly = false;
				if (craftOnly && runAction(p, "A bed to sleep in tonight", player, stock, false))
					return;
			}
			block("night:bed", 3); // couldn't: shelter for now, try again in a few minutes
		}
		// No shelter yet and it's night (or about to be unsafe): dig one now, whatever else is going on.
		// (with a bed to sleep in there's no need to dig a hole for the night.)
		// (unless other players are online; then sleeping may not get through the night.)
		if (nightSafeOnly && BotConfig.projBurrow && !BurrowJob.exists() && !blocked("burrow") && (SleepJob.nearestBed() == null || SleepJob.othersOnline())) {
			BurrowJob.start();
			if (BurrowJob.isActive()) {
				beginTask(Task.BURROW, "A shelter for the night", null, Set.of());
				return;
			}
			report(List.of(BurrowJob.finalMessage()));
			fail("burrow");
		}
		// Furnaces left cooking are done: collect before anything else.
		if (resumeSmelt(nightSafeOnly))
			return;
		// The build site first: take down the trees standing in (or hanging into) the schematic box.
		// (feature request: "there's still trees and leaves in the build, can the first step be
		// clearing the build area of any trees"). Gathering never touches the build box, so nothing else
		// ever removed them. It's also the first wood of the project.
		// Ground in air spots only while the build is barely started (after that it's climbing dirt: the cleanup's job).
		MaterialReport siteReport = report;
		SiteClearJob.groundClearing(siteReport != null && !siteReport.isComplete() && siteReport.placedCorrectly() * 10L < siteReport.totalBlocks());
		if (!nightSafeOnly && !blocked("site") && MenuClicker.freeSlots(player) >= 4 && SiteClearJob.needed(level)) {
			int n = SiteClearJob.remaining();
			SiteClearJob.start();
			if (SiteClearJob.isActive()) {
				beginTask(Task.SITE, "Clear the build site", null, Set.of());
				BuildController.say(Component.literal("Clearing the build site first: " + n + " blocks (trees, and ground where the build wants empty space) are in the way.")
						.withStyle(ChatFormatting.GRAY));
				return;
			}
			block("site", 10);
		}

		// 3) Analysis of the schematic (cached a little: it can be big).
		if (report == null || System.currentTimeMillis() - reportAt > 20_000) {
			MaterialReport r = PlacementReader.analyze(placement);
			if (r != null) {
				report = r;
				reportAt = System.currentTimeMillis();
			}
		}
		MaterialReport r = report;
		if (r != null && (r.isComplete() || BuildController.doneWithLeftovers(r, placement))) {
			// Not before the build area and the schematic are loaded (else the stray dirt scan finds nothing
			// and the project is called finished with climbing dirt standing). Waits at most 30 s.
			if (BotConfig.cleanupScaffold && !Scaffold.areaReady(placement)) {
				loadNote = "Checking the build for leftover climbing dirt: waiting for it to load (" + Scaffold.loadedWhy() + ")";
				return;
			}
			loadNote = "";
			// Still not loaded after the wait: it can't look for climbing dirt, so it doesn't call the project done.
			if (BotConfig.cleanupScaffold && !Scaffold.areaLoaded(placement)) {
				Scaffold.resetLoadWait(); // after Resume it waits the full time again
				pause("I can't check the build for leftover climbing dirt: Litematica's copy of the schematic isn't fully loaded ("
						+ Scaffold.loadedWhy() + "). If its render layers are limited, set them back to all, then press Resume.");
				return;
			}
			// (test feedback: "it says welcome back, the build is done, even though there's still a ton of dirt"):
			// built, but climbing dirt still standing (the game was closed mid-cleanup): a round that only cleans up.
			// At most 3 per session, so dirt that can't be removed doesn't keep the project going for ever.
			if (BotConfig.cleanupScaffold && cleanupRounds < 3 && !blocked("build") && Scaffold.hasLeftoversNear(placement)) {
				cleanupRounds++;
				goal = "take the climbing dirt down";
				startBuild(placement);
				return;
			}
			finishProject();
			return;
		}

		// (feature request: "if it has all the materials it needs and there's a bed, it doesn't need
		// to make a little hole shelter or do any mining, it can just build the project"): everything the
		// schematic still needs is in stock (inventory + base chests) and there's a bed (or the night
		// setting doesn't need one): no shelter, no shelter door, no mine torches, no pickaxe upgrades, no
		// armor, no farm. Only the essentials and the tools to build with, then straight to building.
		boolean reserveOk = r != null && toolReserveCovered(r, stock); // Plus a spare set of stone tools
		boolean readyToBuild = r != null && r.remainingBlocks() > 0 && placeable(r, stock) >= r.remainingBlocks() && reserveOk
				&& (!BotConfig.projNight.equals("sleep") || SleepJob.nearestBed() != null);
		readyNow = readyToBuild;
		// (feature request: "when it has enough materials, it doesn't need to make a mine either"): with
		// everything the schematic still needs in stock, bed or no bed, there's no mining: no mine trips, no mine
		// torches, no pickaxe upgrades, no iron armor. (The bed only matters for the shelter, fixes 82/83/87.)
		boolean materialsReady = r != null && r.remainingBlocks() > 0 && placeable(r, stock) >= r.remainingBlocks() && reserveOk;
		materialsReadyNow = materialsReady;
		// (test feedback: "it just started building a shelter for the night, why"): the shelter is
		// for surviving the night. With a bed to sleep in it isn't needed at all, ready to build or not.
		// Not when other players are online (multiplayer): sleeping alone may not pass the night
		// there, so the shelter is still dug (and the bot sleeps in the bed all night, SleepJob).
		boolean othersOnline = SleepJob.othersOnline();
		boolean bedInstead = BotConfig.projNight.equals("sleep") && SleepJob.nearestBed() != null && !othersOnline;
		// The shelter (and its door) is skipped when the bed is enough, or when ready to build, except
		// that ready-to-build relies on the bed too when the night setting is "sleep".
		boolean skipShelter = bedInstead || (readyToBuild && !(BotConfig.projNight.equals("sleep") && othersOnline));
		if (readyToBuild && !saidReady) {
			saidReady = true;
			BuildController.say(Component.literal(skipShelter
					? "Everything for the build is here and there's a bed: skipping the shelter and the mine, straight to building."
					: "Everything for the build is here: skipping the mine. Other players are online, so a shelter comes first in case sleeping doesn't pass the night.")
					.withStyle(ChatFormatting.GREEN));
		} else if (!readyToBuild)
			saidReady = false;

		// 4) Plan every need together, most important first.
		Map<Item, Integer> demands = new LinkedHashMap<>();
		Map<Item, String> goalByItem = new HashMap<>();
		// Essentials.
		if (BaseData.chestCount() == 0)
			addDemand(demands, goalByItem, Items.CHEST, 1, "A chest for the base");
		else if (chestsFull)
			addDemand(demands, goalByItem, Items.CHEST, 1, "Another chest (the base chests are full)");
		if (Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty())
			addDemand(demands, goalByItem, Items.CRAFTING_TABLE, 1, "A crafting table for the base");
		// A door for the shelter (6 planks), early: the first night comes quickly.
		if (!skipShelter && BotConfig.projBurrow && !(BurrowJob.exists() && BurrowJob.hasDoor()) && doorOwned(stock) == null)
			addDemand(demands, goalByItem, doorItem(stock), 1, "A door for the shelter");
		// Torches early: the shelter and the mine must be lit (charcoal from the first logs, see the planner).
		if (!materialsReady && stock.getOrDefault(Items.TORCH, 0) < 8)
			addDemand(demands, goalByItem, Items.TORCH, 16 - stock.getOrDefault(Items.TORCH, 0), "Torches for the shelter and the mine");
		// Tools.
		int pick = bestPickTier(player, stock);
		// (test feedback): only ONE wooden tool (the pickaxe), then straight on to a stone set: the
		// cobblestone for all of them is planned together (mined from the shelter).
		int wantPick = Math.max(1, pick);
		// A broken pickaxe with cobblestone in stock: straight to stone, no wooden one in between.
		if (pick >= 1 || stockOf(stock, ItemTags.STONE_CRAFTING_MATERIALS) >= 3)
			wantPick = Math.max(wantPick, 2);
		if (pick >= 2 && stock.getOrDefault(Items.IRON_INGOT, 0) + stock.getOrDefault(Items.RAW_IRON, 0) >= 3)
			wantPick = Math.max(wantPick, 3);
		if (pick >= 3 && (BotConfig.projDiamond.equals("always") && stock.getOrDefault(Items.DIAMOND, 0) >= 3))
			wantPick = Math.max(wantPick, 4);
		if (pick < wantPick && !(materialsReady && pick >= 1))
			addDemand(demands, goalByItem, ItemSources.pickaxe(wantPick), 1, "A better pickaxe");
		int tier = materialsReady ? Math.max(1, pick) : Math.max(pick, wantPick); // No tool upgrades when the materials are in
		// A bed, early (it came after the build's materials, so night fell first every time and
		// the bot sat in its hole with the wool for a bed in its pocket). Any wool colour will do.
		if (BotConfig.projNight.equals("sleep") && SleepJob.nearestBed() == null && bedItem(stock) == null)
			addDemand(demands, goalByItem, bedFor(stock), 1, "A bed for the base");
		addToolDemand(demands, goalByItem, player, stock, "sword", tier, "A sword");
		addToolDemand(demands, goalByItem, player, stock, "axe", tier, "An axe");
		addToolDemand(demands, goalByItem, player, stock, "shovel", tier, "A shovel");
		// A crop farm (the food source): a hoe and something to plant.
		FarmSetupJob.dropEmptyFarms(); // a leftover project farm with nothing tilled doesn't count
		boolean wantFarm = !readyToBuild && BotConfig.projFarm && !BotConfig.noFarming && BaseData.farms().isEmpty() && !blocked("farm:setup");
		BaseLayout.FarmPlot farmPlot = wantFarm ? farmPlot() : null;
		wantFarm = farmPlot != null;
		// No water in the base: one bucket of water has to be brought (the farmland must be wet).
		boolean needBucket = farmPlot != null && farmPlot.waterAt() != null && stock.getOrDefault(Items.BUCKET, 0) + stock.getOrDefault(Items.WATER_BUCKET, 0) == 0;
		if (wantFarm) {
			if (needBucket)
				addDemand(demands, goalByItem, Items.BUCKET, 1, "A farm for the base (a bucket for water)");
			if (toolTierOwned(stock, "hoe") == 0 && tier >= 2)
				addDemand(demands, goalByItem, Items.STONE_HOE, 1, "A farm for the base"); // stone, with the other stone tools
			if (farmSeed(stock) == Items.WHEAT_SEEDS && stock.getOrDefault(Items.WHEAT_SEEDS, 0) < 8)
				addDemand(demands, goalByItem, Items.WHEAT_SEEDS, 8 - stock.getOrDefault(Items.WHEAT_SEEDS, 0), "A farm for the base");
		}
		// Food.
		Map<Item, Integer> planStock = withPending(stock);
		int food = foodStock(player, planStock);
		boolean wantFood = food < BotConfig.projFoodStock;
		// The schematic: right after the essentials, tools and food. (test feedback): it's the goal of
		// the whole project, so its materials come before the extras (armor, bed, lighting),
		// which used to keep the bot mining for extras with everything for the build in hand.
		// (test feedback: "it should be building layer by layer... building what it can, then
		// getting what it needs, then building more"): only the next layers' materials are planned
		// (bottom up, about LAYER_BATCH blocks), not the whole schematic at once. Gathering 4000 blocks'
		// worth first filled the chests and kept the bot from building while the bottom layer waited
		// for a few dirt.
		Map<Item, Integer> toStrip = new LinkedHashMap<>();
		if (r != null)
			for (Map.Entry<Item, Integer> e : nextLayersNeed(r, LAYER_BATCH).entrySet()) {
				// Stripped logs are made from plain ones with an axe (StripJob): plan the plain logs.
				Item plainLog = StripJob.plainFor(e.getKey());
				if (plainLog != null) {
					int shortBy = e.getValue() - stock.getOrDefault(e.getKey(), 0);
					if (shortBy > 0) {
						// (log watch: "Made 2 stripped logs" after every night, a trip each time, for a house with 347
						// of them): strip ahead, like the smelting: the plain logs it has spare (more than the build
						// still needs as plain logs) go for the rest of the build's stripped logs too, up to 64 at a time. The
						// strip job does them 6 at a time on one spot anyway; it's the trip that costs.
						int wholeShort = r.needed().getOrDefault(e.getKey(), 0) - stock.getOrDefault(e.getKey(), 0);
						// (review finding: the build's planks, stairs, slabs, fences and doors of this wood are crafted from these
						// logs too, and vanilla makes planks from stripped logs as well: those logs stay plain. At most half a log
						// per such block is kept back, more than any of their recipes takes.)
						String wood = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(plainLog).getPath().replace("_log", "_").replace("_stem", "_");
						int forCrafting = 0;
						for (Map.Entry<Item, Integer> nd : r.needed().entrySet()) {
							String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(nd.getKey()).getPath();
							if (id.startsWith(wood) && !id.endsWith("_log") && !id.endsWith("_wood") && !id.endsWith("_stem") && !id.endsWith("_hyphae"))
								forCrafting += (nd.getValue() + 1) / 2;
						}
						int spare = stock.getOrDefault(plainLog, 0) - r.needed().getOrDefault(plainLog, 0) - forCrafting;
						int amount = Math.max(shortBy, Math.min(64, Math.min(wholeShort, spare)));
						toStrip.put(e.getKey(), amount);
						addDemand(demands, goalByItem, plainLog, shortBy, "Logs to strip for the build");
					}
					continue;
				}
				addDemand(demands, goalByItem, e.getKey(), e.getValue(), "Materials for the next layers of the build");
			}
		if (!toStrip.isEmpty() && toolTierOwned(stock, "axe") == 0)
			addDemand(demands, goalByItem, tier >= 2 ? Items.STONE_AXE : Items.WOODEN_AXE, 1, "An axe to strip logs");
		// The spare set of stone tools' materials, on top of the build's (see toolReserveCovered). Only gathered
		// on purpose where the bot can't mine (a shallow world): elsewhere a broken tool just means mining a few
		// more cobblestone, and the reserve only decides when mining may be skipped (readiness checks above).
		if (r != null && !reserveOk && (saidNoMine || BotConfig.noMining)) {
			int[] res = toolReserve(r); // Scaled to the build
			addDemand(demands, goalByItem, Items.COBBLESTONE, res[0], "Spare cobblestone for replacement tools");
			Item plank = Items.OAK_PLANKS;
			int most = 0;
			for (Map.Entry<Item, Integer> e : stock.entrySet())
				if (e.getValue() > most && new ItemStack(e.getKey()).is(ItemTags.PLANKS)) {
					most = e.getValue();
					plank = e.getKey();
				}
			addDemand(demands, goalByItem, plank, res[1], "Spare planks for tool handles");
		}
		// Plus dirt to climb on (pillars, steps) for the parts above reach. (log: "No legit way to
		// place Stone ... or more dirt to climb" with all the dirt used by the build itself).
		if (r != null && r.remainingBlocks() > 0)
			addDemand(demands, goalByItem, Items.DIRT, 32, "Dirt to climb on while building");
		// Paths and farmland in the build are dirt finished with a shovel / a hoe (FinishJob).
		if (r != null && !r.toFinish().isEmpty()) {
			boolean shovel = false, hoe = false;
			for (MaterialReport.Pending p : r.toFinish()) {
				if (p.state().is(net.minecraft.world.level.block.Blocks.FARMLAND))
					hoe = true;
				else
					shovel = true;
			}
			if (shovel && toolTierOwned(stock, "shovel") == 0)
				addDemand(demands, goalByItem, tier >= 2 ? Items.STONE_SHOVEL : Items.WOODEN_SHOVEL, 1, "A shovel for the build's paths");
			if (hoe && toolTierOwned(stock, "hoe") == 0)
				addDemand(demands, goalByItem, tier >= 2 ? Items.STONE_HOE : Items.WOODEN_HOE, 1, "A hoe for the build's farmland");
		}
		// Armor (iron), once iron tools are under way.
		if (!materialsReady && BotConfig.projArmor && tier >= 3) {
			for (Item a : List.of(Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_HELMET, Items.IRON_BOOTS))
				if (!ownsArmorAtLeast(player, stock, a))
					addDemand(demands, goalByItem, a, 1, "Iron armor");
			if (!player.getOffhandItem().is(Items.SHIELD) && stock.getOrDefault(Items.SHIELD, 0) == 0)
				addDemand(demands, goalByItem, Items.SHIELD, 1, "A shield");
		}
		// Torches for the base lighting.
		boolean wantLight = BotConfig.projLight && baseIsDark();
		if (wantLight && stock.getOrDefault(Items.TORCH, 0) < 8)
			addDemand(demands, goalByItem, Items.TORCH, 16, "Torches to light the base");

		ProjectPlanner planner = new ProjectPlanner(RecipeBank.get(), planStock, pick, blockedKeys());
		ProjectPlanner.Plan plan = planner.plan(demands);
		missing = plan.missing();

		// 5) Things that use what's already in stock come first (cheap, and they unblock the rest).
		// Place essentials that exist as items.
		if ((BaseData.chestCount() == 0 || chestsFull) && stock.getOrDefault(Items.CHEST, 0) > 0 && !blocked("place:" + ProjectPlanner.id(Items.CHEST))) {
			startPlace(Items.CHEST, chestsFull ? "Another chest (the base chests are full)" : "A chest for the base");
			return;
		}
		if (Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty() && stock.getOrDefault(Items.CRAFTING_TABLE, 0) > 0 && !blocked("place:" + ProjectPlanner.id(Items.CRAFTING_TABLE))) {
			startPlace(Items.CRAFTING_TABLE, "A crafting table for the base");
			return;
		}
		// The shelter, as soon as there's a crafting table and a pickaxe (the room is about 5 blocks
		// down, often in stone); or just its door when that's what's missing.
		if (!skipShelter && BotConfig.projBurrow && !blocked("burrow") && !nightSafeOnly) {
			boolean exists = BurrowJob.exists();
			boolean needLight = exists && !BurrowJob.isLit() && stock.getOrDefault(Items.TORCH, 0) > 0;
			if ((!exists && pick >= 1) || (exists && !BurrowJob.hasDoor() && doorOwned(stock) != null && !blocked("burrow:door")) || needLight) {
				BurrowJob.start();
				if (BurrowJob.isActive()) {
					beginTask(Task.BURROW, !exists ? "A shelter for the night" : needLight ? "Light the shelter" : "A door for the shelter", null, Set.of());
					return;
				}
				report(List.of(BurrowJob.finalMessage()));
				fail("burrow");
			}
		}
		Item bed = bedItem(stock);
		if (SleepJob.nearestBed() == null && BotConfig.projNight.equals("sleep") && bed != null && !blocked("place:" + ProjectPlanner.id(bed))) {
			startPlace(bed, "A bed for the base");
			return;
		}
		boolean needsFurnace = Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.SMOKER, Stations.Type.BLAST_FURNACE)).isEmpty();
		boolean anySmelt = cookableFood(stock) > 0;
		for (ProjectPlanner.Action a : plan.actions())
			if (a instanceof ProjectPlanner.Smelt)
				anySmelt = true;
		if (needsFurnace && anySmelt) {
			if (stock.getOrDefault(Items.FURNACE, 0) > 0 && !blocked("place:" + ProjectPlanner.id(Items.FURNACE))) {
				startPlace(Items.FURNACE, "A furnace for the base");
				return;
			}
			if (stockOf(stock, ItemTags.STONE_CRAFTING_MATERIALS) >= 8 && Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).size() > 0) {
				if (runAction(planFor(stock, pick, Items.FURNACE, 1), "A furnace for the base", player, stock, nightSafeOnly))
					return;
			}
		}
		// More furnaces when there's a lot to smelt: a furnace is only 8 cobblestone, and SmeltJob splits
		// the work across up to 8 of them (one per 24 items, at most 4). They line up next to the first
		// one (BaseLayout.stationRowSpot).
		if (!needsFurnace && !nightSafeOnly && pick >= 2) {
			int smeltItems = cookableFood(stock);
			for (ProjectPlanner.Action a : plan.actions())
				if (a instanceof ProjectPlanner.Smelt sm)
					smeltItems += sm.count();
			int furnaces = Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.SMOKER, Stations.Type.BLAST_FURNACE)).size();
			int wantFurnaces = Math.min(4, (smeltItems + 23) / 24);
			if (furnaces < wantFurnaces) {
				String why = "Another furnace (" + smeltItems + " things to smelt)";
				if (stock.getOrDefault(Items.FURNACE, 0) > 0) {
					if (!blocked("place:" + ProjectPlanner.id(Items.FURNACE))) {
						startPlace(Items.FURNACE, why);
						return;
					}
				} else if (stockOf(stock, ItemTags.STONE_CRAFTING_MATERIALS) >= 16 && !Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty()) {
					if (runAction(planFor(stock, pick, Items.FURNACE, 1), why, player, stock, nightSafeOnly))
						return;
				}
			}
		}
		// Make the farm as soon as there's a hoe and a few seeds.
		if (wantFarm && !needBucket && !nightSafeOnly && toolTierOwned(stock, "hoe") > 0 && stock.getOrDefault(farmSeed(stock), 0) >= 4) {
			FarmSetupJob.start(farmSeed(stock));
			if (FarmSetupJob.isActive()) {
				beginTask(Task.FARM_SETUP, "A farm for the base", null, Set.of());
				return;
			}
			report(List.of(FarmSetupJob.finalMessage()));
			fail("farm:setup");
		}
		// Cook raw food when there's a furnace.
		if (!needsFurnace && cookableFood(stock) >= 4 && !blocked("cook")) {
			Map<Item, Integer> what = new LinkedHashMap<>();
			for (Map.Entry<Item, Item> e : ItemSources.COOK.entrySet())
				if (stock.getOrDefault(e.getKey(), 0) > 0)
					what.put(e.getKey(), stock.get(e.getKey()));
			if (startSmelt(what, "Cook food", "cook", new HashSet<>(ItemSources.COOK.values()), stock))
				return;
		}
		// Bread from wheat.
		if (wantFood && stock.getOrDefault(Items.WHEAT, 0) >= 3) {
			if (runAction(planFor(stock, pick, Items.BREAD, stock.get(Items.WHEAT) / 3), "Bake bread", player, stock, nightSafeOnly))
				return;
		}

		// Food first when it's running low: with a long list of ready actions (a big wall, a big
		// schematic) step 7 would otherwise never come, and the bot would work until it starves.
		// (test feedback): the player usually starts with some food, so hunting is NOT a first step any
		// more; it's only for a real emergency (hungry with nothing at all to eat, inventory or chests).
		// Otherwise the farm and mining come first, and a low stock just means harvesting the farm.
		boolean emergency = FoodManager.hungry(player) && food == 0;
		boolean foodLow = emergency || (food < Math.max(4, BotConfig.projFoodStock / 3) && !BaseData.farms().isEmpty());
		if (foodLow && !nightSafeOnly && startFood(player, stock, nightSafeOnly, emergency || !BotConfig.projFarm || BotConfig.noFarming))
			return;

		// Stripped logs for the next layers: strip the plain logs that are in stock.
		// Not with strip in place on: the plain logs go into the build and are stripped there.
		if (!nightSafeOnly && !toStrip.isEmpty() && !StripInPlace.enabled() && toolTierOwned(stock, "axe") > 0 && !blocked("strip")) {
			Map<Item, Integer> now = new LinkedHashMap<>();
			for (Map.Entry<Item, Integer> e : toStrip.entrySet()) {
				int plainHave = stock.getOrDefault(StripJob.plainFor(e.getKey()), 0);
				if (plainHave > 0)
					now.put(e.getKey(), Math.min(plainHave, e.getValue()));
			}
			if (!now.isEmpty()) {
				StripJob.start(now);
				if (StripJob.isActive()) {
					beginTask(Task.STRIP, "Stripped logs for the build", "strip", new HashSet<>(now.keySet()));
					return;
				}
			}
		}

		// Build as soon as it's worthwhile (everything for it in stock, or enough for a round "as it goes"),
		// before anything else on the list.
		// (log watch, 07:41-07:46: "idle: ... materials wait on (waiting for {stone=22, stone_bricks=37}, had 0), worth
		// building now true", "idle: the plan is empty", five minutes of "Nothing to do right now" with 3772 blocks to go): a
		// round stopped for the bottom layer's materials waits for them, but nothing in the plan was making them,
		// so it waited out the full 5 minutes. With nothing on the way, the wait is over at once.
		// (log watch, 08:05-08:12: 2675 rounds in 7 minutes, each "start BUILD" -> "Out of materials" -> this -> again,
		// 1.5 MB of log): only once per 2 minutes; in between the usual wait holds.
		if (!buildWaitNeed.isEmpty() && System.currentTimeMillis() - noMakerAt > 120_000L && !planMakesAny(plan, buildWaitNeed.keySet()) && !SmeltJob.isActive()) {
			noMakerAt = System.currentTimeMillis();
			// What the planner believes it has of them (carried / in the base chests' totals / cooking), to find out
			// why it plans nothing for them.
			StringBuilder had = new StringBuilder();
			Map<Item, Integer> carriedNow = MenuClicker.counts(player), chests = BaseData.totals(), cooking = SmeltJob.pendingOutputs();
			for (Item it : buildWaitNeed.keySet())
				had.append(MaterialReport.itemName(it)).append(' ').append(carriedNow.getOrDefault(it, 0)).append('/').append(chests.getOrDefault(it, 0)).append('/')
						.append(cooking.getOrDefault(it, 0)).append(' ');
			Journal.log("project", "nothing in the plan makes {}: building meanwhile instead of waiting (carried/base chests/cooking: {}; plan: {}; next layers want {})", buildWaitNeed.keySet(),
					had.toString().trim(), plan.actions().isEmpty() ? "empty" : plan.actions().size() + " steps", r != null ? nextLayersNeed(r, LAYER_BATCH) : "-");
			// (log watch, 08:13-08:22: "Stone Bricks 0/0/0 Oak Stairs 0/0/0 Stone 0/0/0; plan: empty", the build ending
			// at once "Out of materials" every 2 minutes, nothing placed for 9 minutes): the whole-project plan had nothing for
			// them, whatever the reason; planned on their own (as for a furnace or bread), they get made. The first item of
			// them with a way to get it starts; what has no way is logged.
			Map<Item, Integer> waited = new LinkedHashMap<>(buildWaitNeed);
			buildWaitNeed = Map.of();
			int pickNow = bestPickTier(player, stock);
			for (Map.Entry<Item, Integer> w : waited.entrySet()) {
				ProjectPlanner.Plan one = planFor(stock, pickNow, w.getKey(), Math.max(w.getValue(), stock.getOrDefault(w.getKey(), 0) + w.getValue()));
				Journal.log("project", "on its own, {} x{}: {}", MaterialReport.itemName(w.getKey()), w.getValue(), one.actions());
				if (runAction(one, "Materials for the bottom layer of the build", player, stock, nightSafeOnly))
					return;
			}
		}
		if (!nightSafeOnly && r != null && r.remainingBlocks() > 0 && buildNoProgress < 2 && !blocked("build") && buildWaitOver(stock) && shouldBuild(r, stock, plan, true)) {
			if (toolsBeforeBuild(player, stock, pick, nightSafeOnly))
				return;
			if (smeltAhead(r, stock, plan.fuelItems(), nightSafeOnly))
				return;
			startBuild(placement);
			return;
		}

		// 6) The first ready action, need by need.
		goal = "";
		for (ProjectPlanner.Action a : plan.actions()) {
			if (a instanceof ProjectPlanner.Missing)
				continue;
			String g = goalFor(a, goalByItem);
			if (startIfReady(a, g, player, stock, plan, nightSafeOnly))
				return;
		}

		// 7) Food from the world when nothing else is pressing (or when it's low).
		if (wantFood && !nightSafeOnly && startFood(player, stock, nightSafeOnly, !BotConfig.projFarm || BotConfig.noFarming))
			return;

		// 8) Base improvements with materials in hand (daytime: they're out in the open).
		if (!nightSafeOnly && wantLight && stock.getOrDefault(Items.TORCH, 0) > 0 && !blocked("light")) {
			LightJob.start();
			if (LightJob.isActive()) {
				beginTask(Task.LIGHT, "Light up the base", "light", Set.of());
				return;
			}
		}

		// 9) Build with what's there.
		if (!nightSafeOnly && r != null && !blocked("build") && buildWaitOver(stock) && shouldBuild(r, stock, plan, true)) {
			if (toolsBeforeBuild(player, stock, pick, nightSafeOnly))
				return;
			if (smeltAhead(r, stock, plan.fuelItems(), nightSafeOnly))
				return;
			startBuild(placement);
			return;
		}
		// Only unobtainable things left. Extras (armor, a bed...) that can't be had are simply skipped;
		// the project only pauses when the SCHEMATIC needs something the bot can't get.
		List<ProjectPlanner.Missing> forBuild = new ArrayList<>();
		if (r != null)
			for (ProjectPlanner.Missing m : missing)
				if (r.needed().containsKey(m.item()))
					forBuild.add(m);
		if (r != null && plan.onlyMissing() && !forBuild.isEmpty()) {
			if (placeable(r, stock) > 0 && buildNoProgress < 2 && !blocked("build") && buildWaitOver(stock)) {
				if (smeltAhead(r, stock, plan.fuelItems(), nightSafeOnly))
					return;
				startBuild(placement);
				return;
			}
			missing = forBuild;
			pause("Everything I can get is done. I still need: " + describeMissing(4) + ". Put these in a base chest and resume.");
			return;
		}
		// Every loaded block is done but part of the schematic is in unloaded chunks: go closer.
		if (r != null && r.remainingBlocks() <= 0 && r.unloadedBlocks() > 0 && !blocked("travel")) {
			int[] b = BaseLayout.buildBox;
			if (b != null) {
				fail("travel"); // judged by the next analysis; repeated trips that load nothing get held
				BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess()
						.setGoalAndPath(new GoalNear(new BlockPos((b[0] + b[3]) / 2, (b[1] + b[4]) / 2, (b[2] + b[5]) / 2), 8));
				beginTask(Task.TRAVEL, "Walk to the far part of the schematic (so it loads)", null, Set.of());
				return;
			}
		}
		if (nightSafeOnly) {
			// (test feedback): it used to stand in the open base all night ("waiting to die"). Now it
			// spends the night in the shelter with the door shut (and mines or crafts from there when it
			// has something to do; this is re-decided every 20 s).
			if (BurrowJob.exists() && !blocked("shelter")) {
				BurrowJob.startEnter();
				if (BurrowJob.isActive()) {
					beginTask(Task.SHELTER, "Night: in the shelter", null, Set.of());
					return;
				}
			}
			beginTask(Task.NIGHT_WAIT, "Night: wait in the base", null, Set.of());
			BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(BaseLayout.groundAt(BaseLayout.center()), 3));
			return;
		}
		// (log watch, 10:31-10:37, and the user at 07:44: "why is it waiting for conditions to change, i think its
		// broke"): three rounds that placed nothing held the build for 10 minutes, and with nothing else to do the bot
		// stood still the whole time. The hold is there so other work can go on; with no other work, the build gets another
		// go after 3 minutes of it.
		Attempt held = attempts.get("build");
		if (held != null && blocked("build") && r != null && r.remainingBlocks() > 0 && plan.actions().isEmpty()
				&& System.currentTimeMillis() - (held.until() - 10 * 60_000L) >= 3 * 60_000L) {
			attempts.remove("build");
			Journal.log("project", "the build is held but there's nothing else to do: trying it again now");
			waitFor(20, "Trying the build again");
			return;
		}
		// Say what was ruled out, so an idle bot can be explained afterwards.
		if (!"Nothing to do right now (waiting for things to change)".equals(lastWaitWhy))
			logIdle(r, stock, plan);
		waitFor(600, "Nothing to do right now (waiting for things to change)");
	}

	/** Why the project found nothing to do: the build's gates and the plan's first actions. */
	private static void logIdle(@Nullable MaterialReport r, Map<Item, Integer> stock, ProjectPlanner.Plan plan) {
		if (r == null) {
			Journal.log("project", "idle: no material report for the build");
			return;
		}
		Journal.log("project", "idle: {} blocks to go; build held {}, stuck rounds {}, materials wait {} (waiting for {}, had {}), worth building now {}",
				r.remainingBlocks(), blocked("build"), buildNoProgress, buildWaitOver(stock) ? "over" : "on", buildWaitNeed, buildWaitHave,
				shouldBuild(r, stock, plan, true));
		int shown = 0;
		for (ProjectPlanner.Action a : plan.actions()) {
			if (shown++ >= 8)
				break;
			Journal.log("project", "idle: plan step {}{}", a, !(a instanceof ProjectPlanner.Missing) && blocked(a.key()) ? " (held)" : "");
		}
		if (plan.actions().isEmpty())
			Journal.log("project", "idle: the plan is empty");
	}

	/** Adds a need to the combined demand list; the first need of an item names its goal. */
	private static void addDemand(Map<Item, Integer> demands, Map<Item, String> goalByItem, Item item, int n, String goalLabel) {
		if (n <= 0)
			return;
		demands.merge(item, n, Integer::sum);
		goalByItem.putIfAbsent(item, goalLabel);
	}

	/** The goal label an action works toward (by the item it produces), for chat and the sidebar. */
	private static String goalFor(ProjectPlanner.Action a, Map<Item, String> goalByItem) {
		Item i;
		if (a instanceof ProjectPlanner.Craft c)
			i = c.recipe().result();
		else if (a instanceof ProjectPlanner.Smelt s)
			i = s.output();
		else if (a instanceof ProjectPlanner.Gather g)
			i = g.source().items().isEmpty() ? null : g.source().items().iterator().next();
		else
			i = ((ProjectPlanner.Missing) a).item();
		String g = i == null ? null : goalByItem.get(i);
		return g != null ? g : "Materials for the build";
	}

	/** A plan for a single item (used for small direct needs like a furnace or bread). */
	private static ProjectPlanner.Plan planFor(Map<Item, Integer> stock, int pick, Item item, int n) {
		Map<Item, Integer> d = new LinkedHashMap<>();
		d.put(item, Math.max(1, n));
		return new ProjectPlanner(RecipeBank.get(), stock, pick, blockedKeys()).plan(d);
	}

	/**
	 * Gets a stone shovel (and an axe, if it can be crafted from stock) before building. (test
	 * feedback: "it's using a stone pickaxe to mine dirt, shouldn't it go and make a shovel"): the build
	 * check jumps ahead of the tool list as soon as the materials are in stock, so the stone tools after
	 * the pickaxe were never made, and the build's digging (dirt in the way, the ground under it) was
	 * done with the pickaxe. A shovel is one cobblestone and two sticks; mining it if needed is quick.
	 * The axe only when it's craftable right now (wood in the build area is rarer).
	 *
	 * @return true if a task started (the build waits for it)
	 */
	private static boolean toolsBeforeBuild(LocalPlayer player, Map<Item, Integer> stock, int pick, boolean nightSafeOnly) {
		// A bed before building (the build check came before the bed on the plan, so with
		// materials for the next layers in stock the bed was never made, and night after night it had
		// nowhere to sleep). Place one that's in stock, or craft one if that's only crafting.
		if (BotConfig.projNight.equals("sleep") && SleepJob.nearestBed() == null) {
			Item bed = bedItem(stock);
			if (bed != null && !blocked("place:" + ProjectPlanner.id(bed))) {
				startPlace(bed, "A bed for the base");
				return true;
			}
			if (bed == null) {
				ProjectPlanner.Plan p = planFor(stock, pick, bedFor(stock), 1);
				boolean craftOnly = !p.actions().isEmpty();
				for (ProjectPlanner.Action a : p.actions())
					if (!(a instanceof ProjectPlanner.Craft))
						craftOnly = false;
				if (craftOnly && runAction(p, "A bed for the base", player, stock, nightSafeOnly))
					return true;
			}
		}
		// Better tools left in the base chests: carry them first (log: "I don't have the right tool
		// for Stone" at the start of a build with a pickaxe in the chests). Only carried tools are used.
		Map<Item, Integer> carried = MenuClicker.counts(player);
		Map<Item, Integer> shopping = new LinkedHashMap<>();
		for (String kind : List.of("pickaxe", "shovel", "axe")) {
			Item stored = bestStoredTool(kind);
			if (stored != null && toolTierOwned(Map.of(stored, 1), kind) > toolTierOwned(carried, kind))
				shopping.put(stored, 1);
		}
		if (!shopping.isEmpty() && BaseData.chestCount() > 0 && !blocked("fetch:tools") && MenuClicker.freeSlots(player) >= shopping.size()
				&& (!nightSafeOnly || chestInShelter())) {
			RestockTrip.start(RestockTrip.Source.BASE, shopping, 0);
			if (RestockTrip.isActive()) {
				fetchTools = new HashSet<>(shopping.keySet());
				beginTask(Task.FETCH, "Tools from the base chests", null, Set.of());
				return true;
			}
			fail("fetch:tools");
		}
		// No pickaxe at all (it broke; tools are used up now): make one before building, since the build
		// digs ("if it doesn't have the right tool it should stop and go make it").
		if (toolTierOwned(carried, "pickaxe") == 0) {
			Item want = ItemSources.pickaxe(stockOf(stock, ItemTags.STONE_CRAFTING_MATERIALS) >= 3 ? 2 : 1);
			if (runAction(planFor(stock, pick, want, 1), "A new pickaxe (the old one broke)", player, stock, nightSafeOnly))
				return true;
		}
		if (pick < 2)
			return false; // no stone pickaxe yet: no stone tools either (wooden ones aren't worth it)
		if (toolTierOwned(stock, "shovel") < 2) {
			ProjectPlanner.Plan p = planFor(stock, pick, Items.STONE_SHOVEL, 1);
			boolean craftOnly = true;
			for (ProjectPlanner.Action a : p.actions())
				if (!(a instanceof ProjectPlanner.Craft))
					craftOnly = false;
			// Ready to build: only if it can be crafted from what's here (no trip to the mine for it).
			if ((craftOnly || !readyNow) && runAction(p, "A shovel for the build's digging", player, stock, nightSafeOnly))
				return true;
		}
		if (toolTierOwned(stock, "axe") < 2) {
			ProjectPlanner.Plan p = planFor(stock, pick, Items.STONE_AXE, 1);
			boolean craftOnly = true;
			for (ProjectPlanner.Action a : p.actions())
				if (!(a instanceof ProjectPlanner.Craft))
					craftOnly = false;
			if (craftOnly && runAction(p, "An axe", player, stock, nightSafeOnly))
				return true;
		}
		return false;
	}

	/** The best tool of a kind in the base chests (by tier), or null. */
	private static @Nullable Item bestStoredTool(String kind) {
		Item best = null;
		int bestT = 0;
		for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet()) {
			if (e.getValue() <= 0)
				continue;
			int t = toolTierOwned(Map.of(e.getKey(), 1), kind);
			if (t > bestT) {
				bestT = t;
				best = e.getKey();
			}
		}
		return best;
	}

	/** Starts the first ready action of a small plan (furnace, bread); true if something started. */
	private static boolean runAction(ProjectPlanner.Plan plan, String goalLabel, LocalPlayer player, Map<Item, Integer> stock, boolean nightSafeOnly) {
		for (ProjectPlanner.Action a : plan.actions())
			if (!(a instanceof ProjectPlanner.Missing) && startIfReady(a, goalLabel, player, stock, plan, nightSafeOnly))
				return true;
		return false;
	}

	// ------------------------------------------------------------------ starting actions

	/** Starts the action if it can be done right now. */
	private static boolean startIfReady(ProjectPlanner.Action a, String goalLabel, LocalPlayer player, Map<Item, Integer> stock, ProjectPlanner.Plan plan,
			boolean nightSafeOnly) {
		if (blocked(a.key()))
			return false;
		// (Java 17: no pattern switch on 1.20.1)
		if (a instanceof ProjectPlanner.Craft c) {
				RecipeBank.Craft rec = c.recipe();
				if (!craftableNow(rec, stock))
					return false;
				if (nightSafeOnly && !rec.small() && !allInShelter(Stations.Type.CRAFTING_TABLE))
					return false; // the table is out in the open
				
				if (!rec.small() && Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty())
					return false;
				int count = c.times() * rec.count();
				Item result = rec.result();
				// Recipe-book crafting (fast, legit) when the book has it and can plan it from stock.
				if (RecipeBank.get().inBook(result) && new CraftPlanner().plan(result, count, CraftJob.available(player)).ok()) {
					if (CraftJob.start(result, count, true) == null) {
						beginTask(Task.CRAFT, goalLabel, a.key(), Set.of(result));
						return true;
					}
				}
				String err = ManualCraftJob.start(rec, c.times());
				if (err == null) {
					beginTask(Task.MANUAL_CRAFT, goalLabel, a.key(), Set.of(result));
					return true;
				}
				fail(a.key());
				return false;
			} else if (a instanceof ProjectPlanner.Smelt s) {
				if (stock.getOrDefault(s.input(), 0) <= 0)
					return false;
				if (Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER)).isEmpty())
					return false;
				if (nightSafeOnly && !allInShelter(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER))
					return false;
				// Smelt every ready smelt of the plan in one go.
				Map<Item, Integer> what = new LinkedHashMap<>();
				Set<Item> outputs = new HashSet<>();
				for (ProjectPlanner.Action o : plan.actions())
					if (o instanceof ProjectPlanner.Smelt os && stock.getOrDefault(os.input(), 0) > 0 && !blocked(os.key())) {
						what.merge(os.input(), Math.min(os.count(), stock.get(os.input())), Integer::sum);
						outputs.add(os.output());
					}
				return startSmelt(what, goalLabel, a.key(), outputs, stock);
			} else if (a instanceof ProjectPlanner.Gather g) {
				ItemSources.Source src = g.source();
				if (src.pickTier() > bestPickTier(player, stock))
					return false;
				switch (src.kind()) {
					case SURFACE -> {
						// No room to carry anything: gathering would end straight away, again and again
						// (hours of 20-second wood runs with a full inventory and full chests).
						if (nightSafeOnly || MenuClicker.freeSlots(player) <= 1)
							return false;
						GatherJob.start(src, g.count());
						if (!GatherJob.isActive())
							return false;
						beginTask(Task.GATHER, goalLabel, a.key(), src.items());
						return true;
					}
					case MINE -> {
						return startMine(player, plan, goalLabel, a.key(), src);
					}
					case FARM -> {
						if (nightSafeOnly)
							return false;
						List<BaseData.Farm> farms = BaseData.farms();
						if (farms.isEmpty() || BotConfig.noFarming) { // "Don't farm" = no harvesting either
							block("item:" + ProjectPlanner.id(src.items().iterator().next()), 30);
							return false;
						}
						if (System.currentTimeMillis() - farmedAt < 5 * 60_000)
							return false; // crops need time to grow
						FarmJob.start(farms, false, 0);
						if (!FarmJob.isActive())
							return false;
						beginTask(Task.FARM, goalLabel, a.key(), src.items());
						return true;
					}
					case HUNT -> {
						if (nightSafeOnly)
							return false;
						// Wool: shear sheep instead of killing them (shears are 2 iron ingots).
						net.minecraft.world.item.DyeColor woolColor = null;
						for (Item i : src.items())
							for (net.minecraft.world.item.DyeColor c : net.minecraft.world.item.DyeColor.values())
								if (net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(i).getPath().equals(c.getName() + "_wool"))
									woolColor = c;
						if (woolColor != null) {
							if (stock.getOrDefault(Items.SHEARS, 0) > 0) {
								HuntJob.startShearing(src.items(), g.count(), woolColor);
								if (HuntJob.isActive()) {
									beginTask(Task.HUNT, goalLabel, a.key(), src.items());
									return true;
								}
							} else if (stock.getOrDefault(Items.IRON_INGOT, 0) >= 2 && !blocked("craft:shears")) {
								if (runAction(planFor(stock, bestPickTier(player, stock), Items.SHEARS, 1), "Shears (to shear sheep for wool)", player, stock, nightSafeOnly))
									return true;
								block("craft:shears", 5);
							}
						}
						if (!BotConfig.projHunt)
							return false;
						huntSource = src;
						huntCount = g.count();
						HuntJob.start(src.animals(), src.items(), g.count());
						if (!HuntJob.isActive())
							return false;
						beginTask(Task.HUNT, goalLabel, a.key(), src.items());
						return true;
					}
				}
				return false;
			} else {
				return false;
			}
	}

	/**
	 * Turns the gather task that just found nothing near the base into an expedition for the same
	 * thing ({@link ExpeditionJob}), keeping its goal, attempt key and items so the result is judged
	 * the same way. Not when expeditions are off, or one for this item failed in the last hour.
	 *
	 * @return true if the expedition started (the task is now EXPLORE)
	 */
	private static boolean startExpedition(ItemSources.Source src, int count) {
		if (!BotConfig.projExplore || src.items().isEmpty() || blocked("explore:" + ProjectPlanner.id(src.items().iterator().next())))
			return false;
		// Hunting turned off means no hunting trips either (only shearing would be allowed, at home).
		if (src.kind() == ItemSources.Kind.HUNT && !BotConfig.projHunt)
			return false;
		// A bed to take along (sleeping skips the nights out): craft a spare one first when there's none
		// stored but the wool and planks for one are (the base's own bed stays where it is).
		LocalPlayer player = Minecraft.getInstance().player;
		if (player != null && !blocked("craft:travel_bed")) {
			Map<Item, Integer> stock = stock(player);
			boolean haveBed = false;
			for (Map.Entry<Item, Integer> e : stock.entrySet())
				if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.BEDS))
					haveBed = true;
			if (!haveBed && stock.getOrDefault(Items.WHITE_WOOL, 0) >= 3 && stockOf(stock, ItemTags.PLANKS) >= 3) {
				block("craft:travel_bed", 10); // once; if it doesn't work, go without
				String g = goal, k = trackKey;
				Set<Item> items = trackItems;
				if (runAction(planFor(stock, bestPickTier(player, stock), Items.WHITE_BED, 1), "A bed to take on the expedition", player, stock, false)) {
					// The gather task's attempt isn't judged now (it comes back after the craft).
					if (k != null)
						attempts.remove(k);
					return true;
				}
				goal = g;
				trackKey = k;
				trackItems = items;
			}
		}
		// A boat for big water (5 planks of one wood, at a crafting table).
		if (player != null && !blocked("craft:travel_boat")) {
			Map<Item, Integer> stock = stock(player);
			boolean haveBoat = false;
			Item bestPlanks = null;
			int most = 0;
			for (Map.Entry<Item, Integer> e : stock.entrySet()) {
				if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.BOATS))
					haveBoat = true;
				if (new ItemStack(e.getKey()).is(ItemTags.PLANKS) && e.getValue() > most) {
					most = e.getValue();
					bestPlanks = e.getKey();
				}
			}
			Item boatItem = bestPlanks == null ? null : net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(
					net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(bestPlanks).withPath(p -> p.replace("_planks", "_boat"))).orElse(null);
			if (!haveBoat && boatItem != null && most >= 5 && !Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty()) {
				block("craft:travel_boat", 10);
				String g = goal, k = trackKey;
				Set<Item> items = trackItems;
				if (runAction(planFor(stock, bestPickTier(player, stock), boatItem, 1), "A boat for the expedition", player, stock, false)) {
					if (k != null)
						attempts.remove(k);
					return true;
				}
				goal = g;
				trackKey = k;
				trackItems = items;
			}
		}
		ExpeditionJob.start(src, count);
		if (!ExpeditionJob.isActive()) {
			report(List.of(ExpeditionJob.finalMessage()));
			block("explore:" + ProjectPlanner.id(src.items().iterator().next()), 10);
			return false;
		}
		task = Task.EXPLORE;
		taskTicks = 0;
		return true;
	}

	/**
	 * (test feedback: "it keeps mining while it's in the water and jumping, so the progress keeps
	 * resetting", and "dug underneath a tree in the water and now it's drowning"). Breaking a block
	 * while swimming is five times slower and the bobbing keeps restarting it, and digging around under
	 * water can trap the bot without air. So when the bot has been breaking blocks in water for
	 * 15 ticks, or is under water with less than 60% air, during any task except farming (the farm needs
	 * water), the task is stopped. The spot is marked wet ({@link Guardian#markWet}, so gathering and
	 * hunting stay away for 10 minutes), and Baritone walks (or digs) to the nearest dry ground. While
	 * building a schematic, only low air triggers it (a build may need work around water).
	 *
	 * @return true if it took over this tick
	 */
	private static boolean waterGuard(Minecraft mc, LocalPlayer player) {
		boolean escaping = task == Task.TRAVEL && ESCAPE_WATER.equals(goal);
		if (!player.isInWater() || escaping || task == Task.FARM || task == Task.FARM_SETUP) {
			wetTicks = 0;
			return false;
		}
		boolean lowAir = player.isUnderWater() && player.getAirSupply() < player.getMaxAirSupply() * 0.6;
		boolean digging = task != Task.BUILD && mc.gameMode != null && mc.gameMode.isDestroying();
		if (lowAir || digging)
			wetTicks++;
		else
			wetTicks = Math.max(0, wetTicks - 1);
		if (!lowAir && wetTicks < 15)
			return false;
		wetTicks = 0;
		Guardian.markWet(player.blockPosition());
		stopTask(false);
		BlockPos dry = BaseLayout.nearestDry(player.level(), player.blockPosition(), 12);
		if (dry == null && BaseData.hasBounds())
			dry = BaseLayout.groundAt(BaseLayout.center());
		if (dry != null)
			BaritoneAPI.getProvider().getPrimaryBaritone().getCustomGoalProcess().setGoalAndPath(new GoalNear(dry, 0));
		BuildController.say(Component.literal("Ended up working in water; getting out, and I'll keep away from here for a while.").withStyle(ChatFormatting.GRAY));
		task = Task.TRAVEL;
		goal = ESCAPE_WATER;
		taskTicks = 0;
		trackKey = null;
		trackItems = Set.of();
		return true;
	}

	/**
	 * Leaves the loaded furnaces working ({@link SmeltJob#park()}) and frees the bot for other tasks.
	 * The task's goal, key and outputs are kept for {@link #resumeSmelt}. It ends without being judged
	 * (nothing has come out yet, which mustn't count as a failed attempt).
	 */
	private static void parkSmelt() {
		SmeltJob.park();
		parkedGoal = goal;
		parkedKey = trackKey;
		parkedOutputs = trackItems;
		long left = SmeltJob.secondsLeft();
		BuildController.say(Component.literal("Project: the furnaces need about " + (left / 60) + "m " + (left % 60) + "s; doing other work meanwhile.")
				.withStyle(ChatFormatting.DARK_AQUA));
		trackKey = null;
		trackItems = Set.of();
		endTask();
	}

	/**
	 * Goes back to a parked smelt whose furnaces should be done (collect, deposit, next round). Not at
	 * night while a furnace stands in the open: then it waits for the morning.
	 */
	private static boolean resumeSmelt(boolean nightSafeOnly) {
		if (!SmeltJob.readyToCollect())
			return false;
		if (nightSafeOnly && !allInShelter(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER))
			return false;
		beginTask(Task.SMELT, parkedGoal.isEmpty() ? "Collect from the furnaces" : parkedGoal, parkedKey, parkedOutputs);
		return true;
	}

	/**
	 * The stock plus what the parked furnaces will give: what the planner and the food check use, so
	 * the bot doesn't mine or smelt the same thing again while it cooks. Crafting checks still use
	 * the real stock (you can't craft with ingots that are still in the furnace).
	 */
	private static Map<Item, Integer> withPending(Map<Item, Integer> stock) {
		Map<Item, Integer> pending = SmeltJob.pendingOutputs();
		if (pending.isEmpty())
			return stock;
		Map<Item, Integer> m = new HashMap<>(stock);
		pending.forEach((k, v) -> m.merge(k, v, Integer::sum));
		return m;
	}

	/**
	 * Starts {@link SmeltJob} on everything in {@code what} (input -> amount) with up to 8 furnaces; wood
	 * may be burnt when the coal/charcoal in stock can't cover it. A smelt that can't start counts as a
	 * failed attempt.
	 */
	private static boolean startSmelt(Map<Item, Integer> what, String goalLabel, String key, Set<Item> outputs, Map<Item, Integer> stock) {
		what.values().removeIf(v -> v <= 0);
		if (what.isEmpty() || SmeltJob.isActive())
			return false; // one smelt at a time; a parked one is collected first (not a failed attempt)
		int items = 0;
		for (int v : what.values())
			items += v;
		int coal = stock.getOrDefault(Items.COAL, 0) + stock.getOrDefault(Items.CHARCOAL, 0);
		boolean wood = coal * 8 < items;
		// (feature request: "for furnace fuel, turn the logs into planks first, to be more efficient with
		// the fuel"): a log smelts 1.5 items, but the 4 planks made from it smelt 1.5 each, 6 in all. When wood
		// has to make up for missing coal and the planks in stock don't cover it, the logs needed are crafted
		// into planks first (SmeltJob then burns planks before logs). Tried once per few minutes; if the craft
		// can't start, the smelt goes ahead with whatever wood there is.
		if (wood && !blocked("craft:fuel_planks")) {
			LocalPlayer player = Minecraft.getInstance().player;
			int fuelNeeded = (int) Math.ceil(Math.max(0, items - coal * 8) / 1.5);
			Item log = null;
			int logs = 0;
			Map<Item, Integer> keepWood = fuelKeep(); // Not the logs the build needs
			// (log watch: "Smelted 6 items, then ran out of fuel" making glass, then 52 oak planks crafted for the
			// build): only the planks the build doesn't need count as fuel here, the way the smelt job counts them (it never
			// burns the reserved ones). All of them used to count, so with the build's planks in stock no fuel planks were
			// made and the furnaces ran dry.
			int planks = 0;
			for (Map.Entry<Item, Integer> e : stock.entrySet())
				if (new ItemStack(e.getKey()).is(ItemTags.PLANKS))
					planks += Math.max(0, e.getValue() - keepWood.getOrDefault(e.getKey(), 0));
			for (Map.Entry<Item, Integer> e : stock.entrySet()) {
				int spare = e.getValue() - keepWood.getOrDefault(e.getKey(), 0);
				if (spare > logs && new ItemStack(e.getKey()).is(ItemTags.LOGS) && plankFor(e.getKey()) != null) {
					log = e.getKey();
					logs = spare;
				}
			}
			if (player != null && planks < fuelNeeded && log != null) {
				// (review): the planner takes from stock first and stock includes the build's planks, so asking for
				// N planks made nothing when the reserve was in stock; and with the reserve short, the crafted planks went
				// to the reserve (never burned). So it asks for what's in stock + the reserve's shortfall + the fuel.
				Item plank = plankFor(log);
				int have = stock.getOrDefault(plank, 0);
				int shortfall = Math.max(0, keepWood.getOrDefault(plank, 0) - have);
				int craftLogs = Math.min(logs, (int) Math.ceil((fuelNeeded - planks + shortfall) / 4.0));
				String g = goal, k = trackKey;
				// (log watch, 08:38-09:00: "holding 'craft:fuel_planks' for 3 min" every time planks were crafted, then the
				// next smelt inside those 3 minutes ran with whatever fuel was left: "Smelted 3 items, then ran out of fuel", two
				// such tries and 'smelt:cobblestone' was held 5 minutes, the bottom layer's stone waiting, the bot idle): the hold
				// was set before the craft, so it held back the next fuel craft even when this one worked. Now only a craft that
				// couldn't start holds it (the hold is still there so a fuel craft that keeps failing isn't retried every tick).
				if (craftLogs > 0 && runAction(planFor(stock, bestPickTier(player, stock), plank, have + craftLogs * 4), "Planks for furnace fuel (a log as planks smelts 4x as much)",
						player, stock, false))
					return true;
				block("craft:fuel_planks", 3);
				goal = g;
				trackKey = k;
			}
		}
		SmeltJob.start(what, wood, 8, fuelKeep());
		if (!SmeltJob.isActive()) {
			fail(key);
			report(List.of(SmeltJob.finalMessage()));
			return false;
		}
		beginTask(Task.SMELT, goalLabel, key, outputs);
		return true;
	}

	/**
	 * Starts one mining trip ({@link MineJob}) for every ready mining need of the plan at once: their
	 * ores, plus stone variants (andesite, tuff...) as extra targets. Without ores it strip-mines at a
	 * fixed height (Y 16, or -16 for tuff). The mine entrance is chosen automatically if not set.
	 * @param first the action that triggered it (all ready mining actions are combined anyway)
	 */
	private static boolean startMine(LocalPlayer player, ProjectPlanner.Plan plan, String goalLabel, String key, ItemSources.Source first) {
		if (BotConfig.noMining) { // "Don't mine"
			block(key, 10);
			return false;
		}
		if (materialsReadyNow) { // All the build's materials are in stock: no mine
			block(key, 10);
			return false;
		}
		if (!ensureMineEntrance())
			return false;
		// (test feedback: "in a superflat world it tried to make a mine, and when it couldn't, it just
		// died"): a mine needs MIN_MINE_DEPTH blocks of ground under the entrance; a superflat world has three
		// above bedrock. The trip went for a height below the world floor and failed over and over. Now a
		// world that shallow is noticed once: no mining at all there, said once in chat; whatever needs
		// mining comes from the chests, or shows up in the "needs you" list.
		BlockPos at = BaseData.mineStart();
		Level lvl = Minecraft.getInstance().level;
		if (at != null && lvl != null && at.getY() - lvl.getMinBuildHeight() < MIN_MINE_DEPTH + 6) {
			ItemSources.miningImpossible = true; // Such items now show as missing
			if (!saidNoMine) {
				saidNoMine = true;
				BuildController.say(Component.literal("The ground here is too shallow to mine (" + (at.getY() - lvl.getMinBuildHeight())
						+ " blocks down to the bottom of the world; a superflat world?). I won't dig a mine: stone, ores and coal can only come from the chests.")
						.withStyle(ChatFormatting.YELLOW));
			}
			block(key, 60);
			return false;
		}
		// One trip for every mining need that's ready.
		List<Ores> ores = new ArrayList<>();
		Set<Block> extra = new LinkedHashSet<>();
		Set<Item> items = new HashSet<>();
		List<MineJob.Goal> goals = new ArrayList<>();
		int tier = bestPickTier(player, stock(player));
		for (ProjectPlanner.Action o : plan.actions()) {
			if (!(o instanceof ProjectPlanner.Gather g) || g.source().kind() != ItemSources.Kind.MINE || blocked(o.key()) || g.source().pickTier() > tier)
				continue;
			items.addAll(g.source().items());
			if (!g.source().items().isEmpty())
				goals.add(new MineJob.Goal(new HashSet<>(g.source().items()), g.count()));
			if (g.source().ore() != null) {
				if (!ores.contains(g.source().ore()))
					ores.add(g.source().ore());
			} else {
				for (Block b : g.source().blocks())
					if (b != Blocks.STONE && b != Blocks.DEEPSLATE)
						extra.add(b);
			}
		}
		MineJob.Mode mode = switch (BotConfig.mineMode) {
			case "tunnel" -> MineJob.Mode.TUNNEL;
			case "finder" -> ores.isEmpty() ? MineJob.Mode.STRIP : MineJob.Mode.FINDER;
			default -> MineJob.Mode.STRIP;
		};
		// (test feedback): ores mean going deep, and that only happens with torches (no mining in the
		// dark) and a stone pickaxe at least. Plain stone is mined right at the entrance's level (the
		// shelter is already in stone), with no long staircase down; without torches only a short trip.
		Map<Item, Integer> st = stock(player);
		int torches = st.getOrDefault(Items.TORCH, 0);
		// (test feedback: "it isn't placing any torches"): mining trips started before any torches
		// were made. When torches CAN be made (coal or charcoal in stock, or logs and a furnace for
		// charcoal), make them first; the planner's torch demand does that next. Only when there's no
		// way yet (no furnace for charcoal) does a short, shallow trip go without them, for the
		// furnace's stone. A torch step that stays stuck for 5 minutes stops holding mining up.
		boolean canMakeTorches = st.getOrDefault(Items.COAL, 0) + st.getOrDefault(Items.CHARCOAL, 0) > 0
				|| (stockOf(st, ItemTags.LOGS_THAT_BURN) > 0 && !Stations.live(List.of(Stations.Type.FURNACE)).isEmpty());
		if (torches == 0 && canMakeTorches) {
			long now = System.currentTimeMillis();
			if (noTorchMineSince == 0) {
				noTorchMineSince = now;
				BuildController.say(Component.literal("Making torches before going into the mine.").withStyle(ChatFormatting.GRAY));
			}
			if (now - noTorchMineSince < 5 * 60_000)
				return false;
		} else {
			noTorchMineSince = 0;
		}
		boolean shallow = torches == 0 || tier < 2;
		if (shallow) {
			// Only what can be had at the entrance's level: stone, and coal it happens to see (for torches).
			ores.removeIf(o -> o != Ores.COAL);
			items.removeIf(i -> !(i == Items.COBBLESTONE || i == Items.COBBLED_DEEPSLATE || i == Items.COAL));
			if (items.isEmpty())
				return false;
			// Coal is only a bonus up here: the trip is for the stone.
			goals.removeIf(g -> !(g.items().contains(Items.COBBLESTONE) || g.items().contains(Items.COBBLED_DEEPSLATE)));
		}
		BlockPos entrance = BaseData.mineStart();
		int shallowY = entrance != null ? entrance.getY() : Math.max(Minecraft.getInstance().level.getMinBuildHeight() + 8, 16);
		// (test feedback: it strip mined right next to the shelter door, a few blocks under the grass,
		// and wrecked the landscape): never mine within MIN_MINE_DEPTH blocks of the surface. With the entrance in the
		// shelter (3 deep), the stairs now go on down first.
		if (entrance != null) {
			Level lv = Minecraft.getInstance().level;
			int top = lv.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, entrance.getX(), entrance.getZ()) - 1;
			shallowY = Math.min(shallowY, top - MIN_MINE_DEPTH);
		}
		int y = shallow || ores.isEmpty() ? shallowY : Integer.MIN_VALUE;
		if (ores.isEmpty() && extra.contains(Blocks.TUFF))
			y = -16;
		int trip = torches == 0 ? Math.min(3, Math.max(1, BotConfig.mineTrip)) : BotConfig.mineTrip;
		String err = MineJob.start(mode, ores, y, BotConfig.mineBranch, trip, true, false);
		if (err != null) {
			report(List.of(err));
			fail(key);
			return false;
		}
		MineJob.setExtraTargets(extra);
		MineJob.setGoals(goals);
		// Say what the trip is for, so it's clear why it's mining (e.g. a big build needs a lot of stone).
		List<String> wants = new ArrayList<>();
		for (MineJob.Goal g : goals)
			wants.add(g.count() + " " + MaterialReport.itemName(g.items().iterator().next()).toLowerCase());
		if (!wants.isEmpty())
			BuildController.say(Component.literal("Mining for " + String.join(", ", wants) + " (" + goalLabel.toLowerCase() + ").").withStyle(ChatFormatting.GRAY));
		beginTask(Task.MINE, goalLabel, key, items);
		return true;
	}

	/**
	 * Makes sure there's a mine entrance: just outside the base, facing away from it.
	 * <p>
	 * (test feedback: don't mine near water). Candidates are spots 3 blocks outside each side of
	 * the base (the middle and 6 blocks either way), on the ground, digging outward. Each is scored by
	 * the water and lava in the block of ground its staircase heads into (16 forward, 3 to each side,
	 * from the surface down 24) plus a small preference for the side away from the schematic and for
	 * the middle of a side. So it stays right by the base, just on the dry side.
	 */
	private static boolean ensureMineEntrance() {
		if (BaseData.mineStart() != null)
			return true;
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return false;
		// Preferred side: the one farthest from the schematic.
		BlockPos c = BaseLayout.center();
		int[] b = BaseLayout.buildBox;
		Direction preferred = Direction.NORTH;
		if (b != null) {
			int bx = (b[0] + b[3]) / 2 - c.getX(), bz = (b[2] + b[5]) / 2 - c.getZ();
			preferred = Math.abs(bx) > Math.abs(bz) ? (bx > 0 ? Direction.WEST : Direction.EAST) : (bz > 0 ? Direction.NORTH : Direction.SOUTH);
		}
		BlockPos best = null;
		Direction bestSide = preferred;
		double bestScore = Double.MAX_VALUE;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (int off : new int[] { 0, -6, 6 }) {
				int x = c.getX(), z = c.getZ();
				switch (side) {
					case NORTH -> {
						z = BaseData.minZ() - 3;
						x += off;
					}
					case SOUTH -> {
						z = BaseData.maxZ() + 3;
						x += off;
					}
					case WEST -> {
						x = BaseData.minX() - 3;
						z += off;
					}
					default -> {
						x = BaseData.maxX() + 3;
						z += off;
					}
				}
				BlockPos ground = null;
				for (int y = BaseData.maxY() + 8; y >= BaseData.minY() - 8; y--) {
					BlockPos p = new BlockPos(x, y, z);
					if (BaseLayout.standable(level, p)) {
						ground = p;
						break;
					}
				}
				if (ground == null || !level.isLoaded(ground.relative(side, 16)))
					continue;
				Direction across = side.getClockWise();
				int wet = BaseLayout.fluidsIn(level, ground.relative(across, -3).above(1), ground.relative(side, 16).relative(across, 3).below(24));
				double score = wet * 10.0 + (side == preferred ? 0 : 3) + Math.abs(off) * 0.25;
				if (score < bestScore) {
					bestScore = score;
					best = ground;
					bestSide = side;
				}
			}
		}
		if (best == null)
			return false;
		BaseData.setMineStart(best, bestSide);
		BuildController.say(Component.literal("Mine entrance set just outside the base at " + BlockPlacer.fmt(best) + ", digging " + bestSide.getSerializedName()
				+ (bestScore >= 10 ? " (there's water around, it'll dig carefully)." : ".")).withStyle(ChatFormatting.GRAY));
		return true;
	}

	/**
	 * Drops one stack to make room: first junk (rotten flesh, poisonous potatoes, spare
	 * saplings and seeds), else the biggest stack of cheap filler the build doesn't need (dirt,
	 * gravel, cobblestone and other common stone beyond what's planned). Returns true if it dropped
	 * something.
	 */
	private static boolean dropJunk(LocalPlayer player) {
		Inventory inv = player.getInventory();
		Map<Item, Integer> needed = report != null ? report.needed() : Map.of();
		Map<Item, Integer> carried = MenuClicker.counts(player);
		int best = -1, bestScore = 0;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack st = inv.getItem(i);
			if (st.isEmpty())
				continue;
			Item it = st.getItem();
			int spare = carried.getOrDefault(it, 0) - needed.getOrDefault(it, 0);
			int score = 0;
			if (it == Items.ROTTEN_FLESH || it == Items.POISONOUS_POTATO || it == Items.SPIDER_EYE)
				score = 1000;
			else if (st.is(ItemTags.SAPLINGS) && carried.getOrDefault(it, 0) > 8)
				score = 900;
			else if (it == Items.WHEAT_SEEDS && carried.getOrDefault(it, 0) > 32)
				score = 800;
			else if ((it == Items.DIRT || it == Items.GRAVEL || it == Items.COBBLESTONE || it == Items.COBBLED_DEEPSLATE || it == Items.ANDESITE
					|| it == Items.DIORITE || it == Items.GRANITE || it == Items.TUFF || it == Items.NETHERRACK) && spare >= st.getCount() + 64)
				score = 100 + st.getCount(); // keep a stack of each for scaffolding and the plan
			else if (spare >= st.getCount() + 64 && !st.isDamageableItem() && !FoodManager.isSafeFood(st) && it != Items.TORCH && !st.is(ItemTags.BEDS))
				score = 10 + Math.min(spare / 64, 50); // far more of it than anything needs
			if (score > bestScore) {
				bestScore = score;
				best = i;
			}
		}
		if (best < 0)
			return false;
		BuildController.say(Component.literal("No room anywhere: dropping " + inv.getItem(best).getCount() + " " + inv.getItem(best).getHoverName().getString()
				+ " to make space for a new chest.").withStyle(ChatFormatting.GRAY));
		MenuClicker.dropStack(player, best);
		return true;
	}

	/** Starts {@link PlaceJob} for an item; if it can't even start, reports why and holds that placement for 5 minutes. */
	private static void startPlace(Item item, String goalLabel) {
		PlaceJob.start(item);
		if (PlaceJob.isActive()) {
			placing = item;
			beginTask(Task.PLACE, goalLabel, "place:" + ProjectPlanner.id(item), Set.of());
		} else {
			report(List.of(PlaceJob.finalMessage()));
			block("place:" + ProjectPlanner.id(item), 5);
			waitFor(40, goalLabel);
		}
	}

	/**
	 * Gets food from the world when the stock is low: harvest the farms (at most every 5 minutes, crops
	 * need time), or hunt when {@code huntOk} (emergencies, or farming turned off; never at night when
	 * only safe work is allowed).
	 */
	private static boolean startFood(LocalPlayer player, Map<Item, Integer> stock, boolean nightSafeOnly, boolean huntOk) {
		if (!BotConfig.noFarming && !BaseData.farms().isEmpty() && System.currentTimeMillis() - farmedAt > 5 * 60_000 && !blocked("farm:food")) {
			FarmJob.start(BaseData.farms(), false, 0);
			if (FarmJob.isActive()) {
				beginTask(Task.FARM, "Food: harvest the farms", "farm:food", Set.of(Items.WHEAT, Items.CARROT, Items.POTATO, Items.BEETROOT, Items.MELON_SLICE));
				return true;
			}
		}
		if (huntOk && BotConfig.projHunt && !nightSafeOnly && !blocked("hunt:food")) {
			Set<Item> meat = Set.of(Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.RABBIT);
			HuntJob.start(ItemSources.FOOD_ANIMALS, meat, Math.max(4, BotConfig.projFoodStock - foodStock(player, stock)));
			if (HuntJob.isActive()) {
				beginTask(Task.HUNT, "Food: hunting", "hunt:food", meat);
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ building

	/**
	 * Whether to start a build round now: always when nothing is left to gather; with "Build: as it
	 * goes" also when a good chunk is placeable (at least 128 blocks or 30 % of what's left) and the
	 * stock grew by 64+ placeable blocks since the last round, so it doesn't run back and forth for a
	 * handful of blocks.
	 */
	private static boolean shouldBuild(MaterialReport r, Map<Item, Integer> stock, ProjectPlanner.Plan plan, boolean allowPartial) {
		// (22:18, first run: "idle: 6 blocks to go ... worth building now false", "the plan is empty"): blocks of the
		// build where nothing belongs need no materials, only taking down, so they never made a round "worth" starting.
		if (BuildController.straysToTakeDown(r))
			return true;
		// Everything the schematic still needs is in stock: build, whatever else is still planned (lighting,
		// armor...). (test feedback): this used to wait until the WHOLE plan was
		// done, so with every block for the build in the inventory it kept mining for extras.
		if (placeable(r, stock) >= r.remainingBlocks() && r.remainingBlocks() > 0)
			return true;
		// (test feedback: "it should build the bottom areas first and work its way up, crafting the
		// items it needs to do so, not just build high up because it has the blocks"): a partial round only
		// counts blocks that can go in from the bottom up, stopping at the first layer it can't finish with
		// what's in stock. Blocks for higher layers don't start a round while a lower layer is short; the
		// plan (nextLayersNeed, bottom up) gathers and crafts for that layer first.
		int placeable = bottomUpPlaceable(r, stock);
		if (placeable <= 0)
			return false;
		if (!allowPartial || BotConfig.projBuild.equals("all"))
			return false;
		// Layer by layer: everything for the lowest unfinished layer is in stock, build it.
		Map<Item, Integer> layer = nextLayersNeed(r, 1);
		if (!layer.isEmpty() && covers(stock, layer))
			return true;
		int remaining = r.remainingBlocks();
		boolean enough = placeable >= Math.min(remaining, 128) || placeable * 10 >= remaining * 3;
		boolean grown = lastBuildPlaceable < 0 || placeable >= lastBuildPlaceable + 64 || placeable >= remaining;
		return enough && grown;
	}

	/**
	 * (question: "does it know how to calculate materials for the loss of logs or items used as fuel"): the
	 * planner does: every smelt adds fuel, coal and charcoal first, then logs (6 items each as planks), taken from
	 * the stock only after the build's own demands have claimed theirs, and more wood is gathered if that's short. But
	 * the furnaces were then fed by kind alone, so the build's own logs and planks (the next layers', what the planner
	 * set aside) could still be burnt. This is what's kept back from the fuel: what the next layers need.
	 */
	private static Map<Item, Integer> fuelKeep() {
		MaterialReport r = report;
		return r != null ? nextLayersNeed(r, LAYER_BATCH) : Map.of();
	}

	/** How many batches of layers ahead the furnaces work, and the least worth a trip to them. */
	private static final int SMELT_AHEAD_BATCHES = 3, SMELT_AHEAD_MIN = 16;

	/**
	 * (feature request: "if it knows it's going to need a large amount of blocks for the build, can it plan to
	 * do furnace and crafting in bulk for later to save time, and just store what it doesn't need right now and use it
	 * later"): before a build round, idle furnaces get loaded with what the next few batches of layers (bottom up,
	 * {@value #SMELT_AHEAD_BATCHES} x {@value #LAYER_BATCH} blocks) will need smelted: stone from spare cobblestone, glass
	 * from sand and so on. The furnaces cook while it builds (the smelt parks, as any smelt does) and the results go in
	 * the base chests with everything else it doesn't need yet ({@link #depositable} keeps only the next batch on it),
	 * so the next batch doesn't stop for "the furnaces need 1m 41s".
	 * <p>
	 * It only uses what's already in stock (it doesn't mine for later batches), never an input the build itself still
	 * needs in those batches (cobblestone that's built with stays cobblestone), counts what the furnaces are already
	 * cooking ({@link #withPending}), and only goes for at least {@value #SMELT_AHEAD_MIN} items. Tried at most every
	 * 3 minutes.
	 *
	 * @return true if a smelt was started (the build starts at the next decision)
	 */
	private static boolean smeltAhead(@Nullable MaterialReport r, Map<Item, Integer> stock, int planFuel, boolean nightSafeOnly) {
		if (r == null || nightSafeOnly || SmeltJob.isActive() || blocked("smeltahead"))
			return false;
		// Smelting ahead burns only spare coal and charcoal (what the plan's own smelts don't need), never wood:
		// the planner doesn't count these extra smelts, so wood burnt for them would come out of the build's.
		int spareItems = (stock.getOrDefault(Items.COAL, 0) + stock.getOrDefault(Items.CHARCOAL, 0)) * 8 - planFuel;
		if (spareItems < SMELT_AHEAD_MIN)
			return false;
		if (Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER)).isEmpty())
			return false;
		Map<Item, Integer> ahead = nextLayersNeed(r, LAYER_BATCH * SMELT_AHEAD_BATCHES);
		Map<Item, Integer> have = withPending(stock);
		Map<Item, Integer> inputLeft = new HashMap<>(stock);
		Map<Item, Integer> what = new LinkedHashMap<>();
		Set<Item> outputs = new HashSet<>();
		int total = 0;
		for (Map.Entry<Item, Integer> e : ahead.entrySet()) {
			Item out = e.getKey();
			int shortBy = e.getValue() - have.getOrDefault(out, 0);
			if (shortBy <= 0)
				continue;
			for (Item in : RecipeBank.get().smeltInputsFor(out)) {
				int spare = inputLeft.getOrDefault(in, 0) - ahead.getOrDefault(in, 0);
				if (spare <= 0 || blocked("smelt:" + ProjectPlanner.id(in)))
					continue;
				int n = Math.min(Math.min(shortBy, spare), spareItems - total);
				if (n <= 0)
					break;
				what.merge(in, n, Integer::sum);
				inputLeft.merge(in, -n, Integer::sum);
				outputs.add(out);
				total += n;
				shortBy -= n;
				if (shortBy <= 0)
					break;
			}
		}
		if (total < SMELT_AHEAD_MIN)
			return false;
		block("smeltahead", 3);
		MinestructorMod.LOGGER.info("Minestructor project: smelting ahead for later layers: {}", what);
		return startSmelt(what, "Smelting ahead for later layers of the build", "smeltahead", outputs, stock);
	}

	/** How far below the surface mining happens at the least. */
	static final int MIN_MINE_DEPTH = 26; // floor 26 down = 24 blocks over the 2-high tunnel at the entrance (20 required, slack for hills)

	/** Blocks per batch of layers the project gathers for before building again. */
	private static final int LAYER_BATCH = 256;

	/**
	 * The items for the lowest unfinished layers of the schematic, bottom up: whole layers until at
	 * least {@code minBlocks} blocks are covered (always at least one layer). Blocks the placer gave up
	 * on (they need a hand fix) don't hold a layer back.
	 */
	static Map<Item, Integer> nextLayersNeed(MaterialReport r, int minBlocks) {
		java.util.TreeMap<Integer, List<MaterialReport.Pending>> byY = new java.util.TreeMap<>();
		List<MaterialReport.Pending> all = new ArrayList<>(r.pendingRegular());
		all.addAll(r.pendingSpecials());
		for (MaterialReport.Pending p : all)
			if (!BlockPlacer.isGivenUp(p.pos()) && !BlockPlacer.isParked(p.pos())) // Parked spots don't hold a layer back
				byY.computeIfAbsent(p.pos().getY(), y -> new ArrayList<>()).add(p);
		Map<Item, Integer> out = new LinkedHashMap<>();
		int blocks = 0;
		// (log watch, 08:13-08:36: "next layers want {cobblestone=270, red_wool=1}" while the build stopped round after
		// round for "the layer below needs stone_bricks 37, stone 22" ( look at the lowest open layer and the one
		// above it): the bottom layer alone had 271 blocks, over the 256, so the layer above it, with the stone, was never
		// planned, and nothing made it. The two lowest open layers always count, whatever their size.
		int lowestY = byY.isEmpty() ? 0 : byY.firstKey();
		for (Map.Entry<Integer, List<MaterialReport.Pending>> ly : byY.entrySet()) {
			List<MaterialReport.Pending> layer = ly.getValue();
			if (blocks >= minBlocks && (minBlocks <= 1 || ly.getKey() > lowestY + 1)) // (a one-block ask keeps meaning the lowest layer)
				break;
			for (MaterialReport.Pending p : layer)
				out.merge(p.item(), 1, Integer::sum);
			blocks += layer.size();
		}
		return out;
	}

	/** True if the stock has at least these counts. */
	private static boolean covers(Map<Item, Integer> stock, Map<Item, Integer> need) {
		for (Map.Entry<Item, Integer> e : need.entrySet())
			if (stock.getOrDefault(e.getKey(), 0) < e.getValue())
				return false;
		return true;
	}

	/** How many of the remaining schematic blocks the stock could place right now. */
	/**
	 * How many still-missing blocks the stock covers when building strictly from the bottom up:
	 * whole layers in order, plus what it covers of the first layer it can't finish, then nothing above.
	 * Parked and given-up spots don't hold a layer back (as in {@link #nextLayersNeed}).
	 */
	private static int bottomUpPlaceable(MaterialReport r, Map<Item, Integer> stock) {
		stock = buildView(r, stock);
		java.util.TreeMap<Integer, List<MaterialReport.Pending>> byY = new java.util.TreeMap<>();
		List<MaterialReport.Pending> all = new ArrayList<>(r.pendingRegular());
		all.addAll(r.pendingSpecials());
		for (MaterialReport.Pending p : all)
			if (!BlockPlacer.isGivenUp(p.pos()) && !BlockPlacer.isParked(p.pos()))
				byY.computeIfAbsent(p.pos().getY(), y -> new ArrayList<>()).add(p);
		Map<Item, Integer> left = new HashMap<>(stock);
		int n = 0;
		for (List<MaterialReport.Pending> layer : byY.values()) {
			boolean shortHere = false;
			for (MaterialReport.Pending p : layer) {
				int have = left.getOrDefault(p.item(), 0);
				if (have > 0) {
					left.put(p.item(), have - 1);
					n++;
				} else
					shortHere = true;
			}
			if (shortHere)
				break;
		}
		return n;
	}

	/**
	 * (question: "does it count the cobblestone it might need for tools? should we add a buffer?"): tools are
	 * planned together with the build, but replacing a worn-out tool mid-build wasn't, so "everything's here" (no
	 * mine, fixes 82/103) could be declared and the next pickaxe then ate 3 of the build's cobblestone. Instead of a
	 * percentage (it would scale with the build, not with tool use), a fixed spare set of stone tools is kept on top
	 * of what the build still needs: 7 cobblestone (pickaxe 3, axe 3, shovel 1) plus 8 for a furnace if the base has
	 * none, and 4 planks (6 sticks for the three tools = two stick crafts of 2 planks; a log counts as 4 planks).
	 * It matters when mining is off: mining is only skipped once the reserve is there too, and where mining isn't
	 * possible at all the reserve is gathered as a demand of its own. With mining on, a broken tool simply
	 * means mining a little more cobblestone.
	 */
	private static boolean toolReserveCovered(MaterialReport r, Map<Item, Integer> stock) {
		Map<Item, Integer> need = r.needed();
		int cobbleSpare = stock.getOrDefault(Items.COBBLESTONE, 0) + stock.getOrDefault(Items.COBBLED_DEEPSLATE, 0)
				- need.getOrDefault(Items.COBBLESTONE, 0) - need.getOrDefault(Items.COBBLED_DEEPSLATE, 0);
		int[] res = toolReserve(r);
		int cobbleWanted = res[0] + (Stations.live(List.of(Stations.Type.FURNACE)).isEmpty() ? 8 : 0);
		int woodSpare = 0; // in planks
		for (Map.Entry<Item, Integer> e : stock.entrySet()) {
			ItemStack st = new ItemStack(e.getKey());
			int spare = Math.max(0, e.getValue() - need.getOrDefault(e.getKey(), 0));
			if (st.is(ItemTags.PLANKS))
				woodSpare += spare;
			else if (st.is(ItemTags.LOGS) && plankFor(e.getKey()) != null)
				woodSpare += spare * 4;
		}
		return cobbleSpare >= cobbleWanted && woodSpare >= res[1];
	}

	/**
	 * (feature request: "the 7 cobblestone and 4 planks should scale with the size of the build"): the spare
	 * tools are worked out from how much digging the rest of the build will take.
	 * <ul>
	 *   <li>Blocks broken while building: about 1 for every 4 still to place ({@link #BREAKS_PER_BLOCK}): the climbing
	 *       dirt (pillars and bridges come down again), temporary supports, and the odd wrong block.</li>
	 *   <li>Who breaks them: the shovel about 70% (dirt), the pickaxe 20% (stone, cobblestone), the axe 10% (wood).</li>
	 *   <li>A stone tool lasts 131 uses, so each tool is needed ceil(its breaks / 131) times, at least once (the
	 *       old fixed set: one of each).</li>
	 *   <li>Cobblestone: 3 per pickaxe, 3 per axe, 1 per shovel. Sticks: 2 per tool; 2 planks make 4 sticks, so
	 *       planks = 2 x ceil(sticks / 4).</li>
	 * </ul>
	 * A 3,000-block build: 750 breaks, 5 shovels + 2 pickaxes + 1 axe = 14 cobblestone, 16 sticks = 8 planks. A
	 * 200-block one: the minimum, 7 cobblestone and 4 planks.
	 *
	 * @return {cobblestone, planks}
	 */
	static int[] toolReserve(MaterialReport r) {
		double breaks = Math.max(0, r.remainingBlocks()) * BREAKS_PER_BLOCK;
		int shovels = Math.max(1, (int) Math.ceil(breaks * 0.70 / STONE_TOOL_USES));
		int picks = Math.max(1, (int) Math.ceil(breaks * 0.20 / STONE_TOOL_USES));
		int axes = Math.max(1, (int) Math.ceil(breaks * 0.10 / STONE_TOOL_USES));
		int cobble = 3 * picks + 3 * axes + shovels;
		int sticks = 2 * (picks + axes + shovels);
		int planks = 2 * (int) Math.ceil(sticks / 4.0);
		return new int[] { cobble, planks };
	}

	/** Blocks broken (scaffolding, supports, mistakes) per block still to place. */
	private static final double BREAKS_PER_BLOCK = 0.25;
	/** Uses of a stone pickaxe, axe or shovel. */
	private static final int STONE_TOOL_USES = 131;

	/**
	 * The stock as far as building goes: with strip in place on and an axe owned, a stripped log the build needs can
	 * be placed with a plain one, so the plain logs count for it too (they may count twice, for the plain logs the build
	 * needs as well; the round then runs out a little early and the plan gathers more).
	 */
	private static Map<Item, Integer> buildView(MaterialReport r, Map<Item, Integer> stock) {
		if (!StripInPlace.enabled() || toolTierOwned(stock, "axe") == 0)
			return stock;
		Map<Item, Integer> out = null;
		for (Item it : r.needed().keySet()) {
			Item plain = StripInPlace.plainFor(it);
			if (plain == null || stock.getOrDefault(plain, 0) <= 0)
				continue;
			if (out == null)
				out = new HashMap<>(stock);
			out.put(it, stock.getOrDefault(it, 0) + stock.getOrDefault(plain, 0));
		}
		return out == null ? stock : out;
	}

	private static int placeable(MaterialReport r, Map<Item, Integer> stock) {
		stock = buildView(r, stock);
		int n = 0;
		for (Map.Entry<Item, Integer> e : r.needed().entrySet())
			n += Math.min(e.getValue(), stock.getOrDefault(e.getKey(), 0));
		return n;
	}

	/**
	 * Starts a build round through {@link BuildController#startForProject()} and remembers the progress
	 * before it (to detect rounds that place nothing).
	 */
	private static void startBuild(SchematicPlacement p) {
		MaterialReport r = report;
		noteProgress(r); // Blocks placed in a round that got interrupted count too
		placedBeforeBuild = r != null ? r.progressMark() : 0;
		LocalPlayer player = Minecraft.getInstance().player;
		lastBuildPlaceable = r != null && player != null ? bottomUpPlaceable(r, stock(player)) : 0; // Same measure as shouldBuild
		buildRounds++;
		BuildController.choose(p);
		String err = BuildController.startForProject();
		if (err != null) {
			report(List.of(err));
			waitFor(200, "Couldn't start the build");
			return;
		}
		beginTask(Task.BUILD, "Build the schematic", null, Set.of());
	}

	/**
	 * Watches the build round: DONE -> finished or plan again; paused itself (out of materials, stuck,
	 * starving) or stopped -> end the round quietly and plan again.
	 */
	private static void buildTick() {
		BuildController.State s = BuildController.state();
		switch (s) {
			case DONE -> {
				report = null;
				MaterialReport fresh = placement() != null ? PlacementReader.analyze(placement()) : null;
				if (fresh != null && (fresh.isComplete() || BuildController.doneWithLeftovers(fresh, placement()))) {
					// (test feedback: "when it said 'I'm staying put' it said the project was done; it shouldn't"): boxed in
					// up on the build, the cleanup isn't done: the project pauses (Resume finishes the cleanup) instead of finishing.
					if (CleanupRunner.endedStranded()) {
						pause("Stuck up on the build" + (CleanupRunner.strandedAt() != null ? " at " + BlockPlacer.fmt(CleanupRunner.strandedAt()) : "")
								+ " with climbing dirt still to take down. Help me down, then press Resume.");
						return;
					}
					finishProject();
					return;
				}
				endBuild(Map.of());
			}
			case WAITING_MATERIALS, PAUSED, IDLE -> {
				// The build paused itself (out of materials, stuck, starving) or stopped: end the round; the
				// next decision gathers what's missing or reports what's in the way.
				Map<Item, Integer> waitFor = s == BuildController.State.WAITING_MATERIALS ? BuildController.waitingFor() : Map.of();
				// The real end state, before stopping turns it into IDLE (the log only ever showed "IDLE").
				Journal.log("project", "build round ended: {}{}", s, BuildController.pauseReason() != null ? " (" + BuildController.pauseReason() + ")" : "");
				if (s != BuildController.State.IDLE)
					BuildController.stopQuietly();
				endBuild(waitFor);
			}
			default -> {
			}
		}
	}

	/**
	 * After a round: re-analyse, count rounds without progress (3 in a row -> pause, something is in the
	 * way), then plan again.
	 */
	private static void endBuild(Map<Item, Integer> waitFor) {
		report = null;
		// Out of materials: wait for more of what it stopped for; it isn't stuck.
		LocalPlayer me = Minecraft.getInstance().player;
		int waitTotal = 0;
		for (int n : waitFor.values())
			waitTotal += n;
		// (deep dive: 19 rounds in a row ended "out of materials" with the materials in stock, and none counted):
		// the build's stuck-guard ends a round "out of materials" when nothing went in, even when what it stopped for is
		// right there (one block no spot works for). With everything it waited for in stock, it isn't a materials wait:
		// it counts as a stuck round, so three in a row hold the build (and parks the block).
		if (!waitFor.isEmpty() && me != null && haveOf(waitFor, stock(me)) < waitTotal) {
			buildWaitNeed = Map.copyOf(waitFor);
			buildWaitHave = haveOf(buildWaitNeed, stock(me));
			buildWaitSince = System.currentTimeMillis();
		} else
			buildWaitNeed = Map.of();
		SchematicPlacement p = placement();
		MaterialReport fresh = p != null ? PlacementReader.analyze(p) : null;
		if (fresh != null) {
			report = fresh;
			reportAt = System.currentTimeMillis();
			boolean more = noteProgress(fresh);
			if (fresh.progressMark() <= placedBeforeBuild && !more) {
				if (buildWaitNeed.isEmpty()) // An out-of-materials round isn't a stuck round
					buildNoProgress++;
			} else {
				buildNoProgress = 0;
				attempts.remove("travel");
			}
		}
		// (test feedback: "it was just standing there, it died to a zombie"): this used to pause the
		// whole project, and a paused bot stands still and doesn't defend itself. Now the build is held for
		// 10 minutes and the project carries on (gathering what the next layers need, other work).
		if (buildNoProgress >= 3) {
			buildNoProgress = 0;
			block("build", 10);
			BuildController.say(Component.literal("The build isn't making progress (see the messages above). Working on other things for 10 minutes, then trying again.")
					.withStyle(ChatFormatting.YELLOW));
		}
		endTask();
	}

	// ------------------------------------------------------------------ small tasks

	/**
	 * Puts everything but the kit (see {@link #depositable}) into the base chests. When no chest has
	 * room it records that the chests are full (the next plans make and place another chest).
	 */
	private static boolean startDeposit(LocalPlayer player, Map<Item, Integer> stock) {
		Map<Item, Integer> give = depositable(player);
		if (give.isEmpty())
			return false;
		deposit = new DepositTrip(give);
		if (deposit.isDone()) {
			// No chest with known room (all full): remember that, so the next plans make another chest.
			report(deposit.problems());
			deposit = null;
			fail("deposit");
			if (BaseData.chestCount() > 0) {
				chestsFull = true;
				if (stock.getOrDefault(Items.CHEST, 0) > 0 && !blocked("place:" + ProjectPlanner.id(Items.CHEST))) {
					startPlace(Items.CHEST, "Another chest (the base chests are full)");
					return true;
				}
			}
			return false;
		}
		depositSlotsBefore = MenuClicker.freeSlots(player);
		beginTask(Task.DEPOSIT, "Put things away", null, Set.of());
		return true;
	}

	/** Everything in the inventory except the kit the bot keeps on it (best tools, armor, some food, torches, blocks). */
	private static Map<Item, Integer> depositable(LocalPlayer player) {
		Map<Item, Integer> inv = MenuClicker.counts(player);
		Map<Item, Integer> out = new LinkedHashMap<>();
		// (test feedback: "I filled its inventory with the materials it needed, then it opened the chest and
		// put them all back, and now it's sitting there doing nothing"): what the next layers of the build need
		// stays on the bot (about 256 blocks' worth, bottom up); only the rest goes in the chests.
		Map<Item, Integer> keepForBuild = new HashMap<>(StripInPlace.keepPlain(report != null ? nextLayersNeed(report, 256) : Map.of())); // Plain logs for stripped ones stay too
		Set<Item> keepTools = new HashSet<>();
		for (String kind : List.of("pickaxe", "axe", "shovel", "sword", "hoe")) {
			Item best = bestTool(player, kind);
			if (best != null)
				keepTools.add(best);
		}
		int foodKept = 0;
		for (Map.Entry<Item, Integer> e : inv.entrySet()) {
			Item i = e.getKey();
			int n = e.getValue();
			ItemStack st = new ItemStack(i);
			if (keepTools.contains(i) || st.is(Items.SHIELD) || isArmor(st))
				continue;
			if (FoodManager.isSafeFood(st)) {
				int keep = Math.max(0, 16 - foodKept);
				foodKept += Math.min(n, keep);
				n -= Math.min(n, keep);
			}
			int forBuild = keepForBuild.getOrDefault(i, 0);
			if (forBuild > 0) {
				int keep = Math.min(n, forBuild);
				n -= keep;
				keepForBuild.put(i, forBuild - keep);
			}
			if (i == Items.TORCH)
				n -= Math.min(n, 32);
			if (i == Items.DIRT || i == Items.COBBLESTONE || i == Items.COBBLED_DEEPSLATE)
				n -= Math.min(n, 64);
			if (n > 0)
				out.put(i, n);
		}
		return out;
	}

	/**
	 * Resting in the base: eat until the food bar is nearly full (natural regeneration needs 18+), then
	 * wait until health is back to 8 hearts, at most 90 s.
	 */
	private static void restTick(LocalPlayer player) {
		restTicks++;
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return;
		}
		if (player.getFoodData().getFoodLevel() < 18 && FoodManager.hasFood(player)) {
			FoodManager.start();
			return;
		}
		if (player.getHealth() >= 16 || restTicks > 1800 || !FoodManager.hasFood(player) && player.getFoodData().getFoodLevel() < 18)
			endTask();
	}

	/**
	 * Night in the base: eat when hungry; re-decide every 20 s (safe jobs may have become possible) and
	 * when the night ends.
	 */
	/**
	 * True when it's dark, or dusk is close enough that the bot should be heading for the shelter (or
	 * the base) now, with an extra minute to make and place a bed.
	 */
	private static boolean duskDue(LocalPlayer player, @Nullable Level level) {
		if (level == null)
			return false;
		if (Bedtime.night(level) || Bedtime.canSleepNow(level))
			return true;
		BlockPos home = BaseData.burrowRoom() != null ? BaseData.burrowRoom() : BaseLayout.center();
		return Bedtime.ticksUntilSleep(level) <= Bedtime.travelTicks(player, home) + 600 + 1200;
	}

	/** True when the bot should be on its way to bed now (see {@link Bedtime}). */
	private static boolean bedtimeDue(LocalPlayer player, @Nullable Level level) {
		if (level == null || !BotConfig.projNight.equals("sleep") || sleepFailedTonight || blocked("sleep"))
			return false;
		BlockPos bed = SleepJob.nearestBed();
		return bed != null && Bedtime.timeToHeadHome(level, player, bed);
	}

	/**
	 * A failed try to sleep (monsters nearby, the bed blocked...): try again in a minute, and only give
	 * up for the night after 5 tries (it used to give up after the first).
	 */
	private static void sleepFailed() {
		if (++sleepTries >= 5)
			sleepFailedTonight = true;
		else
			block("sleep", 1);
	}

	/**
	 * BED_WAIT: walk to the bed and wait beside it (eating if hungry) until a bed can be used, then get
	 * in. Re-paths if something pushed the bot away.
	 */
	private static void bedWaitTick(LocalPlayer player) {
		Level level = Minecraft.getInstance().level;
		BlockPos bed = SleepJob.nearestBed();
		if (level == null || bed == null) {
			endTask();
			return;
		}
		if (Bedtime.canSleepNow(level)) {
			SleepJob.start();
			if (SleepJob.isActive()) {
				beginTask(Task.SLEEP, "Sleep through the night", null, Set.of());
			} else {
				sleepFailed();
				endTask();
			}
			return;
		}
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return;
		}
		if (FoodManager.hungry(player) && FoodManager.hasFood(player)) {
			FoodManager.start();
			return;
		}
		var baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
		if ((taskTicks == 1 || taskTicks % 200 == 0) && player.blockPosition().distManhattan(bed) > 3 && !baritone.getCustomGoalProcess().isActive())
			baritone.getCustomGoalProcess().setGoalAndPath(new GoalNear(bed, 2));
		if (taskTicks > 30_000)
			endTask(); // safety net: re-decide
	}

	private static void nightTick(LocalPlayer player, boolean night) {
		if (FoodManager.isActive()) {
			FoodManager.tick();
			return;
		}
		if (FoodManager.hungry(player) && FoodManager.hasFood(player)) {
			FoodManager.start();
			return;
		}
		if (!night || taskTicks > 400)
			endTask(); // re-decide regularly: safe jobs may have become possible
	}

	/** Wears better armor and holds a shield when the inventory has them. Returns true if it did something. */
	private static boolean equipGear(LocalPlayer player) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode == null || player.containerMenu != player.inventoryMenu || mc.screen != null)
			return false;
		// Whatever is worn now went on fine: forget its tries (a replacement of the same kind may come later).
		for (EquipmentSlot es : new EquipmentSlot[] { EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.OFFHAND })
			gearTries.remove(player.getItemBySlot(es).getItem());
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!isArmor(s))
				continue;
			EquipmentSlot slot = armorSlot(s);
			if (slot == null)
				continue;
			ItemStack worn = player.getItemBySlot(slot);
			if (armorRank(s) > armorRank(worn) && gearTries.getOrDefault(s.getItem(), 0) < 3) {
				gearTries.merge(s.getItem(), 1, Integer::sum);
				if (MenuClicker.selectItem(player, s.getItem())) {
					mc.gameMode.useItem(player, InteractionHand.MAIN_HAND); // using armor puts it on (swapping out the old piece)
					waitFor(10, "Putting on " + MaterialReport.itemName(s.getItem()));
					return true;
				}
			}
		}
		if (BotConfig.projArmor && !player.getOffhandItem().is(Items.SHIELD) && MenuClicker.count(player, Items.SHIELD) > 0 && gearTries.getOrDefault(Items.SHIELD, 0) < 3) {
			gearTries.merge(Items.SHIELD, 1, Integer::sum);
			if (MenuClicker.selectItem(player, Items.SHIELD)) {
				// Same as pressing F: the shield goes to the offhand, whatever was there to the main hand.
				player.connection.send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN));
				waitFor(10, "Taking the shield in the off hand");
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ task bookkeeping

	/**
	 * Records a newly started task: its goal, its attempt key and the items whose stock measures its
	 * success. Announces new goals in chat.
	 */
	private static void beginTask(Task t, String goalLabel, @Nullable String key, Set<Item> produces) {
		LocalPlayer player = Minecraft.getInstance().player;
		boolean newGoal = !goalLabel.equals(goal);
		task = t;
		goal = goalLabel;
		taskTicks = 0;
		if (state == State.RUNNING)
			BaritoneProfile.apply(Set.of(), true); // Every task starts with the project's protections on
		trackKey = key;
		trackItems = produces;
		trackBefore = player != null ? count(stock(player), produces) : 0;
		Journal.log("project", "start {}: {} (key {}, for {})", t, goalLabel, key, produces);
		if (newGoal && t != Task.WAIT)
			BuildController.say(Component.literal("Project: " + goalLabel.toLowerCase() + " → " + activity()).withStyle(ChatFormatting.DARK_AQUA));
	}

	/**
	 * The task finished: judge it (did the stock of what it produces grow? if not it counts as a failed
	 * attempt, see {@link #fail}), clear it and save. The next tick decides again.
	 */
	private static void endTask() {
		LocalPlayer player = Minecraft.getInstance().player;
		String outcome = "";
		if (trackKey != null && player != null && !trackItems.isEmpty()) {
			int now = count(stock(player), trackItems);
			outcome = now > trackBefore ? "got " + (now - trackBefore) + " more" : "fruitless (" + now + " before and after)";
			if (now > trackBefore)
				attempts.remove(trackKey);
			else
				fail(trackKey);
		} else if (trackKey != null && task == Task.LIGHT) {
			// light: judged by whether there's still work, checked next decision
			if (LightJob.outOfTorches())
				attempts.remove(trackKey);
		}
		if (task != Task.NONE && task != Task.WAIT)
			Journal.log("project", "end {} ({}): {}{}", task, trackKey, outcome.isEmpty() ? "" : outcome + "; ", jobMessage(task));
		task = Task.NONE;
		trackKey = null;
		trackItems = Set.of();
		save();
	}

	/** The closing message of the job behind a task, for the log. */
	private static String jobMessage(Task t) {
		try {
			return switch (t) {
				case SMELT -> SmeltJob.finalMessage() + (SmeltJob.problems().isEmpty() ? "" : " " + SmeltJob.problems());
				case STRIP -> StripJob.finalMessage();
				case CRAFT -> CraftJob.finalMessage();
				case MANUAL_CRAFT -> ManualCraftJob.finalMessage();
				case GATHER -> GatherJob.finalMessage();
				case HUNT -> HuntJob.finalMessage();
				case MINE -> MineJob.finalMessage();
				case FARM -> FarmJob.finalMessage();
				case FARM_SETUP -> FarmSetupJob.finalMessage();
				case BURROW, SHELTER -> BurrowJob.finalMessage();
				case LIGHT -> LightJob.finalMessage();
				case PLACE -> PlaceJob.finalMessage();
				case RECOVER -> RecoverJob.finalMessage();
				case SITE -> SiteClearJob.finalMessage();
				case SLEEP -> SleepJob.finalMessage();
				case BUILD -> "build " + BuildController.state();
				default -> "";
			};
		} catch (RuntimeException e) {
			return "";
		}
	}

	/** Waits a while (eating if hungry) before deciding again. */
	private static String lastWaitWhy = "";

	private static void waitFor(int ticks, String why) {
		if (!why.equals(lastWaitWhy)) // Once per reason, not every 30 s
			Journal.log("project", "wait: {}", why);
		lastWaitWhy = why;
		task = Task.WAIT;
		waitTicks = ticks;
		goal = why;
		taskTicks = 0;
		trackKey = null;
	}

	/** Cancels whatever task is running. */
	private static void stopTask() {
		stopTask(true);
	}

	/**
	 * Cancels the current task. With {@code dropSmelt} false (pause, death) a smelt parked in the
	 * background is kept: the furnaces carry on either way, and resuming collects it.
	 */
	private static void stopTask(boolean dropSmelt) {
		eatingBreak = false;
		GatherJob.cancel();
		HuntJob.cancel();
		MineJob.cancel();
		FarmJob.cancel();
		FarmSetupJob.cancel();
		BurrowJob.cancel();
		if (dropSmelt || task == Task.SMELT || !SmeltJob.isParked())
			SmeltJob.cancel();
		CraftJob.cancel();
		ManualCraftJob.cancel();
		ExpeditionJob.cancel();
		StripJob.cancel();
		SiteClearJob.cancel();
		PlaceJob.cancel();
		LightJob.cancel();
		SleepJob.cancel();
		RecoverJob.cancel();
		RestockTrip.cancel();
		FoodManager.cancel();
		if (deposit != null)
			deposit.cancel();
		deposit = null;
		if (task == Task.BUILD)
			BuildController.stopQuietly();
		try {
			BaritoneAPI.getProvider().getPrimaryBaritone().getPathingBehavior().cancelEverything();
		} catch (Throwable ignored) {
		}
	}

	/** Shows up to 3 problems in chat. */
	private static void report(List<String> problems) {
		int shown = 0;
		for (String p : problems) {
			if (p == null || p.isEmpty())
				continue;
			if (shown++ >= 3)
				break;
			BuildController.say(Component.literal(p).withStyle(ChatFormatting.YELLOW));
		}
	}

	// ------------------------------------------------------------------ attempts

	/** Counts a fruitless attempt: 2 in a row hold the action for 5 minutes, 4 for 30 minutes. */
	private static void fail(String key) {
		Attempt a = attempts.getOrDefault(key, new Attempt(0, 0));
		int fails = a.fails() + 1;
		long hold = fails >= 4 ? 30 : fails >= 2 ? 5 : 0;
		attempts.put(key, new Attempt(fails, hold > 0 ? System.currentTimeMillis() + hold * 60_000 : 0));
		if (hold > 0)
			Journal.log("project", "holding '{}' for {} min after {} fruitless tries", key, hold, fails);
	}

	/** Holds an action for a fixed time (e.g. "no farms to harvest"). */
	private static void block(String key, int minutes) {
		Journal.log("project", "holding '{}' for {} min", key, minutes);
		attempts.put(key, new Attempt(99, System.currentTimeMillis() + minutes * 60_000L));
	}

	/** True while an action is held. */
	private static boolean blocked(String key) {
		Attempt a = attempts.get(key);
		return a != null && a.until() > System.currentTimeMillis();
	}

	/** The keys of all held actions (handed to the planner, which then plans around them). */
	private static Set<String> blockedKeys() {
		Set<String> out = new HashSet<>();
		long now = System.currentTimeMillis();
		for (Map.Entry<String, Attempt> e : attempts.entrySet())
			if (e.getValue().until() > now)
				out.add(e.getKey());
		return out;
	}

	/** Forgets every hold (the "Try again" button). */
	public static void clearHolds() {
		attempts.clear();
	}

	// ------------------------------------------------------------------ stock & gear helpers

	/** Inventory + base chests. */
	static Map<Item, Integer> stock(LocalPlayer player) {
		Map<Item, Integer> m = new HashMap<>(MenuClicker.counts(player));
		for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
			m.merge(e.getKey(), e.getValue(), Integer::sum);
		// Worn armor and the offhand count as owned.
		for (EquipmentSlot s : new EquipmentSlot[] { EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.OFFHAND }) {
			ItemStack st = player.getItemBySlot(s);
			if (!st.isEmpty())
				m.merge(st.getItem(), st.getCount(), Integer::sum);
		}
		return m;
	}

	/** Total stock of a set of items. */
	private static int count(Map<Item, Integer> stock, Set<Item> items) {
		int n = 0;
		for (Item i : items)
			n += stock.getOrDefault(i, 0);
		return n;
	}

	/** Total stock of the items in a tag. */
	/** The planks a log (or stem, stripped or not) is crafted into, or null. */
	private static @Nullable Item plankFor(Item log) {
		var id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(log);
		String path = id.getPath().replace("stripped_", "");
		String base = path.endsWith("_log") ? path.substring(0, path.length() - 4) : path.endsWith("_stem") ? path.substring(0, path.length() - 5)
				: path.endsWith("_wood") ? path.substring(0, path.length() - 5) : path.endsWith("_hyphae") ? path.substring(0, path.length() - 7) : null;
		if (base == null)
			return null;
		Item p = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(id.withPath(base + "_planks")).orElse(null);
		return p == null || p == Items.AIR ? null : p;
	}

	private static int stockOf(Map<Item, Integer> stock, net.minecraft.tags.TagKey<Item> tag) {
		int n = 0;
		for (Map.Entry<Item, Integer> e : stock.entrySet())
			if (new ItemStack(e.getKey()).is(tag))
				n += e.getValue();
		return n;
	}

	/** Best pickaxe tier in the inventory or base chests. */
	static int bestPickTier(LocalPlayer player, Map<Item, Integer> stock) {
		// A worn pickaxe counts until it breaks (Baritone's item saver is off, so it gets used up;
		// it used to stop counting at 10 uses left and a new one was made each time).
		int t = 0;
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty() && (!s.isDamageableItem() || s.getMaxDamage() - s.getDamageValue() > 0))
				t = Math.max(t, ItemSources.pickTier(s));
		}
		for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
			if (e.getValue() > 0)
				t = Math.max(t, ItemSources.pickTier(new ItemStack(e.getKey())));
		return t;
	}

	private static final String[] TIERS = { "wooden", "stone", "iron", "diamond" };

	/** Adds a demand for a tool of {@code kind} if none of at least the useful tier is owned. */
	private static void addToolDemand(Map<Item, Integer> demands, Map<Item, String> goals, LocalPlayer player, Map<Item, Integer> stock, String kind, int pickTier,
			String goalLabel) {
		int want = Math.min(Math.max(1, Math.min(pickTier, 3)), 3); // wooden/stone/iron (diamond only for pickaxes)
		if (want < 2)
			return; // no wooden swords, axes or shovels: they wait for stone
		if (toolTierOwned(stock, kind) >= want)
			return;
		Item tool = BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.ResourceLocation.withDefaultNamespace(TIERS[want - 1] + "_" + kind)).orElse(null);
		if (tool != null)
			addDemand(demands, goals, tool, 1, goalLabel);
	}

	/** Best tier owned of a tool kind ("sword", "axe"...): 1 wood/gold, 2 stone/copper, 3 iron, 4 diamond/netherite. */
	private static int toolTierOwned(Map<Item, Integer> stock, String kind) {
		int best = 0;
		for (Map.Entry<Item, Integer> e : stock.entrySet()) {
			if (e.getValue() <= 0)
				continue;
			String id = BuiltInRegistries.ITEM.getKey(e.getKey()).getPath();
			if (!id.endsWith("_" + kind) || (kind.equals("axe") && id.endsWith("pickaxe")))
				continue;
			int t = id.startsWith("netherite") || id.startsWith("diamond") ? 4 : id.startsWith("iron") ? 3 : id.startsWith("stone") || id.startsWith("copper") ? 2 : 1;
			best = Math.max(best, t);
		}
		return best;
	}

	/** The best carried tool of a kind (kept on the player when depositing). */
	private static @Nullable Item bestTool(LocalPlayer player, String kind) {
		Item best = null;
		int bestT = 0;
		for (Map.Entry<Item, Integer> e : MenuClicker.counts(player).entrySet()) {
			String id = BuiltInRegistries.ITEM.getKey(e.getKey()).getPath();
			if (!id.endsWith("_" + kind) || (kind.equals("axe") && id.endsWith("pickaxe")))
				continue;
			int t = id.startsWith("netherite") ? 5 : id.startsWith("diamond") ? 4 : id.startsWith("iron") ? 3 : id.startsWith("stone") || id.startsWith("copper") ? 2 : 1;
			if (t > bestT) {
				bestT = t;
				best = e.getKey();
			}
		}
		return best;
	}

	/** True for helmets, chestplates, leggings and boots (by their equippable slot; not elytra or heads). */
	static boolean isArmor(ItemStack s) {
		return !s.isEmpty() && armorSlot(s) != null;
	}

	/** The armor slot an item goes in (from its {@code EQUIPPABLE} component), or null if it isn't body armor. */
	private static @Nullable EquipmentSlot armorSlot(ItemStack s) {
		// 1.21.1: no EQUIPPABLE component yet; armor items say their slot themselves
		if (!(s.getItem() instanceof net.minecraft.world.item.ArmorItem armor))
			return null;
		EquipmentSlot slot = armor.getEquipmentSlot();
		return slot == EquipmentSlot.HEAD || slot == EquipmentSlot.CHEST || slot == EquipmentSlot.LEGS || slot == EquipmentSlot.FEET ? slot : null;
	}

	/** Armor quality by material (0 = nothing). */
	private static int armorRank(ItemStack s) {
		if (s.isEmpty() || armorSlot(s) == null)
			return 0;
		String id = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
		if (id.startsWith("netherite"))
			return 7;
		if (id.startsWith("diamond"))
			return 6;
		if (id.startsWith("iron"))
			return 5;
		if (id.startsWith("chainmail"))
			return 4;
		if (id.startsWith("copper"))
			return 3;
		if (id.startsWith("golden"))
			return 2;
		return 1; // leather, turtle...
	}

	/** True if a piece for the same slot of at least the same material rank is owned (worn, carried or in the chests). */
	private static boolean ownsArmorAtLeast(LocalPlayer player, Map<Item, Integer> stock, Item piece) {
		EquipmentSlot slot = armorSlot(new ItemStack(piece));
		int want = armorRank(new ItemStack(piece));
		for (Map.Entry<Item, Integer> e : stock.entrySet()) {
			ItemStack s = new ItemStack(e.getKey());
			if (e.getValue() > 0 && armorSlot(s) == slot && armorRank(s) >= want)
				return true;
		}
		return false;
	}

	/** Safe food items owned (inventory + chests). */
	private static int foodStock(LocalPlayer player, Map<Item, Integer> stock) {
		int n = 0;
		for (Map.Entry<Item, Integer> e : stock.entrySet())
			if (FoodManager.isSafeFood(new ItemStack(e.getKey())))
				n += e.getValue();
		return n;
	}

	/** Raw food owned that the furnace would improve. */
	private static int cookableFood(Map<Item, Integer> stock) {
		int n = 0;
		for (Item raw : ItemSources.COOK.keySet())
			n += stock.getOrDefault(raw, 0);
		return n;
	}

	/** Any bed item owned, or null. */
	/** The farm spot, re-searched at most once a minute (it scans the whole base). */
	private static BaseLayout.@Nullable FarmPlot farmPlotCached;
	private static long farmPlotAt = 0;

	private static BaseLayout.@Nullable FarmPlot farmPlot() {
		long now = System.currentTimeMillis();
		if (now - farmPlotAt > 60_000) {
			farmPlotAt = now;
			farmPlotCached = BaseLayout.farmPlot();
		}
		return farmPlotCached;
	}

	/** True if a base chest is in the shelter (so night deposits don't go out into the open). */
	private static boolean chestInShelter() {
		for (BlockPos c : BaseData.chests())
			if (BaseData.inBurrow(c))
				return true;
		return false;
	}

	/** True if every live station of these types is in the shelter (and there is at least one). */
	private static boolean allInShelter(Stations.Type... types) {
		List<BlockPos> l = Stations.live(List.of(types));
		if (l.isEmpty())
			return false;
		for (BlockPos p : l)
			if (!BaseData.inBurrow(p))
				return false;
		return true;
	}

	/** A wooden door owned (inventory or chests), or null. */
	private static @Nullable Item doorOwned(Map<Item, Integer> stock) {
		for (Map.Entry<Item, Integer> e : stock.entrySet())
			if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.WOODEN_DOORS))
				return e.getKey();
		return null;
	}

	/** The door to make: of the wood there's most of (oak by default). */
	private static Item doorItem(Map<Item, Integer> stock) {
		Item door = BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.ResourceLocation.withDefaultNamespace(mostWood(stock) + "_door")).orElse(Items.OAK_DOOR);
		return door == Items.AIR ? Items.OAK_DOOR : door;
	}

	/** What to plant in a new farm: potatoes or carrots when there are 4+ (food straight away), else wheat seeds. */
	private static Item farmSeed(Map<Item, Integer> stock) {
		if (stock.getOrDefault(Items.POTATO, 0) >= 4)
			return Items.POTATO;
		if (stock.getOrDefault(Items.CARROT, 0) >= 4)
			return Items.CARROT;
		return Items.WHEAT_SEEDS;
	}

	/** The bed to make: the colour of the wool there's most of (3+), else white. */
	private static Item bedFor(Map<Item, Integer> stock) {
		Item best = Items.WHITE_BED;
		int most = 2;
		for (Map.Entry<Item, Integer> e : stock.entrySet()) {
			String id = BuiltInRegistries.ITEM.getKey(e.getKey()).getPath();
			if (!id.endsWith("_wool") || e.getValue() <= most)
				continue;
			Item bed = BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.ResourceLocation.withDefaultNamespace(id.replace("_wool", "_bed"))).orElse(null);
			if (bed != null) {
				best = bed;
				most = e.getValue();
			}
		}
		return best;
	}

	private static @Nullable Item bedItem(Map<Item, Integer> stock) {
		for (Map.Entry<Item, Integer> e : stock.entrySet())
			if (e.getValue() > 0 && new ItemStack(e.getKey()).is(ItemTags.BEDS))
				return e.getKey();
		return null;
	}

	/**
	 * True if the real stock covers one craft of the recipe (ingredients may still be in the chests;
	 * the craft jobs fetch them).
	 */
	private static boolean craftableNow(RecipeBank.Craft c, Map<Item, Integer> stock) {
		for (Map.Entry<List<Item>, Integer> g : c.groups().entrySet()) {
			int have = 0;
			for (Item i : g.getKey())
				have += stock.getOrDefault(i, 0);
			if (have < g.getValue())
				return false;
		}
		return true;
	}

	/** Whether the base has dark spots (cached for a minute; the check walks the whole base). */
	private static boolean baseIsDark() {
		long now = System.currentTimeMillis();
		if (now - darkCheckAt > 60_000) {
			darkCheckAt = now;
			darkCached = LightJob.baseHasDarkSpots();
		}
		return darkCached;
	}

	/** The wood type there's most of as logs or planks that has a door ("oak" by default). */
	private static String mostWood(Map<Item, Integer> stock) {
		String best = "oak";
		int bestN = 0;
		for (Map.Entry<Item, Integer> e : stock.entrySet()) {
			String id = BuiltInRegistries.ITEM.getKey(e.getKey()).getPath();
			String wood = id.endsWith("_planks") ? id.substring(0, id.length() - 7) : id.endsWith("_log") && !id.startsWith("stripped_") ? id.substring(0, id.length() - 4) : null;
			if (wood == null || e.getValue() <= bestN)
				continue;
			Item d = BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.ResourceLocation.withDefaultNamespace(wood + "_door")).orElse(null);
			if (d != null && d != Items.AIR) {
				best = wood;
				bestN = e.getValue();
			}
		}
		return best;
	}

	/** "3 × Obsidian, 12 × Glass, …": the first {@code max} missing items for chat and the sidebar. */
	public static String describeMissing(int max) {
		List<String> parts = new ArrayList<>();
		for (int i = 0; i < missing.size() && i < max; i++)
			parts.add(missing.get(i).count() + " × " + MaterialReport.itemName(missing.get(i).item()));
		if (missing.size() > max)
			parts.add("…");
		return String.join(", ", parts);
	}

	// ------------------------------------------------------------------ persistence

	/**
	 * Writes {@code project.json} for this world: placement, origin, state, and start time.
	 * Called whenever a task ends and on every state change.
	 */
	private static void save() {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null || placementName == null)
			return;
		JsonObject o = new JsonObject();
		o.addProperty("placement", placementName);
		if (placementOrigin != null) {
			o.addProperty("ox", placementOrigin.getX());
			o.addProperty("oy", placementOrigin.getY());
			o.addProperty("oz", placementOrigin.getZ());
		}
		o.addProperty("state", state.name());
		o.addProperty("started", startedAt);
		try {
			Files.createDirectories(file.getParent());
			try (Writer wr = Files.newBufferedWriter(file)) {
				GSON.toJson(o, wr);
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not write {}", file, e);
		}
	}

	/** Loads the saved start time for this placement (if the file is about it). */
	private static void loadFromFile(String placement) {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null || !Files.exists(file))
			return;
		try (Reader r = Files.newBufferedReader(file)) {
			JsonElement e = GSON.fromJson(r, JsonElement.class);
			if (!(e instanceof JsonObject o) || !o.has("placement") || !placement.equals(o.get("placement").getAsString()))
				return;
			if (o.has("started") && startedAt == 0)
				startedAt = o.get("started").getAsLong();
		} catch (Exception ex) {
			MinestructorMod.LOGGER.warn("Bad project file {}", file, ex);
		}
	}

	/** The saved project for this world, if any (name, and whether it was running when last saved). */
	public static @Nullable String savedProjectName() {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null || !Files.exists(file))
			return null;
		try (Reader r = Files.newBufferedReader(file)) {
			JsonElement e = GSON.fromJson(r, JsonElement.class);
			if (e instanceof JsonObject o && o.has("placement") && o.has("state") && !o.get("state").getAsString().equals("DONE"))
				return o.get("placement").getAsString();
		} catch (Exception ignored) {
		}
		return null;
	}
}
