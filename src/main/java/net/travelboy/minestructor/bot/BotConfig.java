package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.MinestructorMod;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

/**
 * All Minestructor settings, kept separately for every world and server in
 * {@code config/minestructor/worlds/<world>/settings.properties} (see {@link WorldStore}).
 *
 * <h2>Lifecycle</h2>
 * <ul>
 *   <li>Game start: {@link #load()} sets the defaults (no world yet).</li>
 *   <li>Joining a world: {@link WorldStore} calls {@link #loadForWorld()}, which resets to defaults
 *       and then overlays that world's file, clamping every number to a safe range so a hand-edited
 *       or old file can't break anything. A world the bot was never used in just has defaults.</li>
 *   <li>Changing an option in a menu: the screen sets the field and calls {@link #save()}.</li>
 * </ul>
 * Fields are plain public statics read directly by the systems that use them (cheap, no lookups
 * in hot tick code).
 *
 * <h2>Adding a setting</h2>
 * Add the field (with a comment), its default in {@link #defaults()}, its clamped read in
 * {@link #loadForWorld()}, its write in {@link #save()}, and (if user-facing) a row in
 * {@link BuilderMenuScreen}'s options list. Decide whether {@link #resetOptions()} should keep it.
 *
 * <h2>Format</h2>
 * Java {@code Properties}; sets of ids are stored comma-separated. Keys equal field names.
 */
public final class BotConfig {
	/** Name of the per-world settings file. */
	private static final String FILE_NAME = "settings.properties";

	// --- Camera / visual comfort ---
	/** true = camera stays still while Baritone works (calmest). false = camera follows the bot (see {@link #cameraSnap}). */
	public static boolean cameraStill;
	/**
	 * Only when not {@link #cameraStill}: true = every turn is instant ("snap": the view jumps straight
	 * to where the bot needs to look), false = smooth, eased turns. Off by default (abrupt motion); the
	 * user asked for it as an option.
	 */
	public static boolean cameraSnap;
	/** When the camera follows the bot: how many ticks of rotation to average. Higher = slower, softer turns. */
	public static int smoothLookTicks;
	/** Show Baritone's path line and goal marker. */
	public static boolean showPath;

	// --- Movement / pacing ---
	/** Allow sprinting. Off by default for calmer, server-friendly movement. */
	public static boolean allowSprint;
	/** Ticks between block placements (vanilla minimum is 4). */
	public static int placeDelayTicks;
	/** Ticks between finishing one block break and starting the next (vanilla is 6). */
	public static int breakDelayTicks;
	/** Ticks between inventory moves (hotbar swaps, chest transfers). */
	public static int inventoryMoveDelayTicks;
	/** Build one layer at a time, bottom to top. */
	public static boolean buildInLayers;
	/** Non-survival blocks: build grass/podzol/paths as dirt, infested stone as stone, and skip barriers, bedrock and the like ({@link NonSurvival}). */
	public static boolean substituteImpossible;

	// --- Construction ---
	/** Build in creative mode (blocks from the creative menu). */
	public static boolean creativeMode;
	/** Plan a dirt staircase and walkways around the build instead of pillaring up everywhere. */
	public static boolean accessStairs;
	/** Remove the scaffolding when the build is finished. */
	public static boolean cleanupScaffold;
	/**
	 * Plan the regular blocks itself (order, spots, pillars, the way down) and place them like the cleanup
	 * moves, with Baritone's builder only for what the plan leaves out.
	 */
	public static boolean planBuilds;
	/** In freecam, outline the player (seen through walls) so it's always easy to find. */
	public static boolean freecamHighlight;
	/** Tallest dirt pillar the bot will build when it has no better way up. */
	public static int maxScaffoldHeight;
	/** After the first look at materials (inventory + storage chests), stop if the build can't be finished. */
	public static boolean stopIfShort;
	/** Construction may also take materials from the survival base chests. */
	public static boolean constructionUsesBase;
	/** What to do about hostile mobs while working: "fight" (fight or flee), "flee", or "off". */
	public static String defenseMode;
	/** Fight only when at most this many mobs are close. */
	public static int fightMax;
	/** Run away when health drops to this many hearts. */
	public static int fleeHearts;
	/** Dig a capped two-deep hole when cornered. */
	public static boolean shelterEnabled;
	/** How far to look for hostile mobs, in blocks. */
	public static int watchRange;
	/** Eat when the food bar is at or below this (20 = full). */
	public static int eatAt;

	// --- Survival ---
	/** Always draw the base area outline in the world (not just while the menu is open). */
	public static boolean showBaseBounds;
	/** Always draw the workstation outlines in the world (not just while the menu is open). */
	public static boolean showStations;
	/** Burn planks and sticks when there's no coal (never logs). */
	public static boolean smeltWoodFuel;
	/** Stripped logs go in as plain logs and are stripped where they stand (no strip jobs). */
	public static boolean stripInPlace;
	/** The build planner takes its own dirt back down before it moves on (when nothing needs it any more). */
	public static boolean tidyDirt;
	/** Torches in reach go in from where the bot stands, between the plan's blocks. */
	public static boolean torchesOnTheWay;
	/** Items ticked in the smelting list (item ids), and every item that has been shown there. */
	public static Set<String> smeltChosen = new LinkedHashSet<>();
	/** Every item id that has ever appeared in the smelting list (so new items can default to ticked). */
	public static Set<String> smeltSeen = new LinkedHashSet<>();
	/** Farming: keep going (wait, then harvest again), and how many minutes between rounds. */
	public static boolean farmRepeat;
	/** Minutes between farm rounds when {@link #farmRepeat} is on (1..120). */
	public static int farmInterval;
	/**
	 * "Don't farm": the bot never farms at all: no farm made, no harvesting for food or materials, and
	 * "Start farming" is off. Food then comes from hunting and the chests. (feature request).
	 */
	public static boolean noFarming;
	/**
	 * "Don't mine": the bot never mines (no mine trips in project mode, "Start mining" off). Whatever only mining
	 * gives (stone, ores, coal) must come from the chests; if it runs out it says what's missing..
	 */
	public static boolean noMining;
	/** Mining: style ("strip", "tunnel", "finder"), targets (ore ids), height (Integer.MIN_VALUE = automatic), branch length, trip length (0 = until full), torches, keep going. */
	public static String mineMode;
	/** Ore ids from {@link Ores} (lower-case enum names, e.g. "iron"). */
	public static Set<String> mineTargets = new LinkedHashSet<>();
	/** Mining height; {@code Integer.MIN_VALUE} means automatic ({@link Ores#autoY}). */
	public static int mineY;
	/** Strip-mine branch length in blocks (4..64). */
	public static int mineBranch;
	/** Minutes per mining trip before returning home; 0 = until the inventory is full. */
	public static int mineTrip;
	/** Place torches in dark tunnel spots. */
	public static boolean mineTorches;
	/** After depositing, go back for another mining trip. */
	public static boolean mineRepeat;
	/**
	 * The Survival tab's outdoor work ({@link OutdoorJob}): wood ("any" or "oak", "spruce"...), radius round where
	 * the player starts, amount (0 = until stopped), replanting; the surface block to gather (item id); the animals to hunt
	 * ("all", "cow", "pig", "sheep", "chicken", "rabbit") and cooking the meat at the base.
	 */
	public static String woodType;
	public static int woodRadius, woodAmount;
	public static boolean woodReplant;
	public static String gatherItem;
	public static int gatherRadius, gatherAmount;
	public static String huntWhat;
	public static int huntRadius, huntAmount;
	public static boolean huntCook;
	/**
	 * When the tool a Survival task needs runs out (axes for chopping, pickaxes for mining, shovels for sand and
	 * gravel...), take the haul home and stop there (no base set: stop where it is). Off: keep going (by hand, or mining
	 * fetches and makes new pickaxes).
	 */
	public static boolean stopNoTools;
	/**
	 * Husbandry rules per animal ("cow", "sheep", "pig", "chicken", "rabbit" -> {keep at least, up to, breed 0/1,
	 * cull extras 0/1, extra 0/1}: the extra is milking for cows, shearing for sheep, picking up eggs for chickens), and the
	 * global ones: hunt wild animals outside the pens, cook the meat, minutes between rounds (0 = one round).
	 */
	public static java.util.Map<String, int[]> herds = new java.util.LinkedHashMap<>();
	public static boolean husbandWild, husbandCook;
	public static int husbandEvery;
	/** The animals husbandry looks after, in order. */
	public static final String[] HERD_KINDS = { "cow", "sheep", "pig", "chicken", "rabbit" };

	/** The rules for one kind of animal (defaults if unset). */
	public static int[] herd(String kind) {
		return herds.computeIfAbsent(kind, k -> defaultHerd(k));
	}

	private static int[] defaultHerd(String kind) {
		return switch (kind) {
			case "sheep" -> new int[] { 4, 10, 1, 0, 1 };
			case "chicken" -> new int[] { 4, 12, 1, 1, 1 };
			default -> new int[] { 4, 10, 1, 1, 0 };
		};
	}

	private static String herdsText() {
		StringBuilder sb = new StringBuilder();
		for (String k : HERD_KINDS) {
			int[] r = herd(k);
			if (sb.length() > 0)
				sb.append(',');
			sb.append(k).append(':').append(r[0]).append(':').append(r[1]).append(':').append(r[2]).append(':').append(r[3]).append(':').append(r[4]);
		}
		return sb.toString();
	}

	private static void parseHerds(String text) {
		herds.clear();
		for (String part : text.split(",")) {
			String[] f = part.trim().split(":");
			if (f.length != 6)
				continue;
			try {
				int[] r = { Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4]), Integer.parseInt(f[5]) };
				r[0] = clamp(r[0], 2, 64);
				r[1] = clamp(r[1], r[0], 128);
				herds.put(f[0], r);
			} catch (NumberFormatException ignored) {
			}
		}
	}
	/** Crafted items stay in the inventory (else they go to the base chests). */
	public static boolean craftKeepInInventory;
	/** Crafting list shows only what can be made. */
	public static boolean craftOnlyReady;

	// --- Project mode (see ProjectController) ---
	/** Light the base with torches so mobs can't spawn inside it. */
	public static boolean projLight;
	/** Block light the base is lit to: 1 = no mob spawns (vanilla 1.18+ rule), 8 = bright. */
	public static int projLightLevel;
	/** Make and wear armor (iron) and carry a shield. */
	public static boolean projArmor;
	/** Diamond tools: "never", "needed" (only when the build needs something only diamond can mine), "always" (when diamonds are found). */
	public static String projDiamond;
	/** Hunt animals for food, leather and wool. */
	public static boolean projHunt;
	/** At night: "work" (keep going), "base" (only safe jobs: in the base or underground), "sleep" (use a bed in the base, else like "base"). */
	public static String projNight;
	/** When to build: "ready" (as materials come in) or "all" (gather everything first). */
	public static String projBuild;
	/** How far from the base to look for trees, sand and animals (blocks). */
	public static int projRadius;
	/** Go on expeditions for things that aren't anywhere near the base (cocoa beans in a jungle...). */
	public static boolean projExplore;
	/** How far an expedition may go from the base (blocks). */
	public static int projExploreRadius;
	/** How long an expedition may take before it turns back (real minutes). */
	public static int projExploreMinutes;
	/** After dying: respawn by itself and go back for the dropped items. */
	public static boolean projRespawn;
	/** Make a crop farm in the base when there is none (the main food source; hunting is only for emergencies then). */
	public static boolean projFarm;
	/** Dig an underground shelter (stairs, door, room) for the nights, holding the first table/chest/furnace; the mine starts there. */
	public static boolean projBurrow;
	/** Food items to keep in stock (inventory + base chests). */
	public static int projFoodStock;

	// --- Safety ---
	/** Pause the bot whenever the player takes damage. */
	public static boolean pauseOnDamage;

	// --- Sidebar ---
	/** Show the left-side status sidebar while the bot works. */
	public static boolean showHud;
	/** How often (ticks) to recount progress while building. */
	public static int progressRecountTicks;

	static {
		defaults();
	}

	private BotConfig() {
	}

	/** Sets every field to its default value (the values a new world starts with). */
	private static void defaults() {
		cameraStill = true;
		cameraSnap = false;
		smoothLookTicks = 10;
		showPath = true;
		allowSprint = false;
		placeDelayTicks = 5;
		breakDelayTicks = 6;
		inventoryMoveDelayTicks = 3;
		buildInLayers = true;
		substituteImpossible = true;
		creativeMode = false;
		accessStairs = true;
		cleanupScaffold = true;
		planBuilds = true;
		freecamHighlight = true;
		maxScaffoldHeight = 16;
		stopIfShort = true;
		constructionUsesBase = false;
		defenseMode = "fight";
		fightMax = 2;
		fleeHearts = 5;
		shelterEnabled = true;
		watchRange = 16;
		eatAt = 14;
		showBaseBounds = false;
		showStations = false;
		smeltWoodFuel = false;
		stripInPlace = true;
		tidyDirt = true;
		torchesOnTheWay = true;
		smeltChosen = new LinkedHashSet<>();
		smeltSeen = new LinkedHashSet<>();
		craftKeepInInventory = true;
		craftOnlyReady = true;
		farmRepeat = false;
		farmInterval = 10;
		noFarming = false;
		noMining = false;
		mineMode = "strip";
		mineTargets = new LinkedHashSet<>(java.util.List.of("coal", "iron"));
		mineY = Integer.MIN_VALUE;
		mineBranch = 16;
		mineTrip = 15;
		mineTorches = true;
		mineRepeat = false;
		woodType = "any";
		woodRadius = 32;
		woodAmount = 0;
		woodReplant = true;
		gatherItem = "minecraft:sand";
		gatherRadius = 48;
		gatherAmount = 64;
		huntWhat = "all";
		huntRadius = 64;
		huntAmount = 16;
		huntCook = true;
		stopNoTools = true;
		herds = new java.util.LinkedHashMap<>();
		husbandWild = false;
		husbandCook = true;
		husbandEvery = 10;
		pauseOnDamage = true;
		showHud = true;
		progressRecountTicks = 100;
		projLight = true;
		projLightLevel = 1;
		projArmor = true;
		projDiamond = "needed";
		projHunt = true;
		projNight = "sleep";
		projBuild = "ready";
		projRadius = 96;
		projExplore = true;
		projExploreRadius = 1000;
		projExploreMinutes = 45;
		projRespawn = true;
		projFarm = true;
		projBurrow = true;
		projFoodStock = 24;
	}

	/** Puts every option back to its default for this world (keeps the smelting picks and the build mode). */
	public static void resetOptions() {
		Set<String> chosen = smeltChosen, seen = smeltSeen, ores = mineTargets;
		boolean creative = creativeMode;
		defaults();
		smeltChosen = chosen;
		smeltSeen = seen;
		mineTargets = ores;
		creativeMode = creative;
		save();
	}

	/** At game start: just the defaults (each world loads its own settings when you join it). */
	public static void load() {
		defaults();
	}

	/** Loads the settings of the world just joined (or the defaults if it has none yet, or none when leaving). */
	public static void loadForWorld() {
		defaults();
		Path file = WorldStore.file(FILE_NAME);
		if (file == null || !Files.exists(file))
			return;
		Properties p = new Properties();
		try (Reader r = Files.newBufferedReader(file)) {
			p.load(r);
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not read {}, using defaults", file, e);
			return;
		}
		cameraStill = bool(p, "cameraStill", cameraStill);
		cameraSnap = bool(p, "cameraSnap", cameraSnap);
		smoothLookTicks = clamp(integer(p, "smoothLookTicks", smoothLookTicks), 1, 40);
		showPath = bool(p, "showPath", showPath);
		allowSprint = bool(p, "allowSprint", allowSprint);
		placeDelayTicks = clamp(integer(p, "placeDelayTicks", placeDelayTicks), 4, 40);
		breakDelayTicks = clamp(integer(p, "breakDelayTicks", breakDelayTicks), 1, 40);
		inventoryMoveDelayTicks = clamp(integer(p, "inventoryMoveDelayTicks", inventoryMoveDelayTicks), 1, 40);
		buildInLayers = bool(p, "buildInLayers", buildInLayers);
		substituteImpossible = bool(p, "substituteImpossible", substituteImpossible);
		creativeMode = bool(p, "creativeMode", creativeMode);
		accessStairs = bool(p, "accessStairs", accessStairs);
		cleanupScaffold = bool(p, "cleanupScaffold", cleanupScaffold);
		planBuilds = bool(p, "planBuilds", planBuilds);
		freecamHighlight = bool(p, "freecamHighlight", freecamHighlight);
		maxScaffoldHeight = clamp(integer(p, "maxScaffoldHeight", maxScaffoldHeight), 2, 64);
		stopIfShort = bool(p, "stopIfShort", stopIfShort);
		constructionUsesBase = bool(p, "constructionUsesBase", constructionUsesBase);
		defenseMode = p.getProperty("defenseMode", defenseMode).trim();
		if (!defenseMode.equals("fight") && !defenseMode.equals("flee") && !defenseMode.equals("off"))
			defenseMode = "fight";
		fightMax = clamp(integer(p, "fightMax", fightMax), 1, 6);
		fleeHearts = clamp(integer(p, "fleeHearts", fleeHearts), 2, 10);
		shelterEnabled = bool(p, "shelterEnabled", shelterEnabled);
		watchRange = clamp(integer(p, "watchRange", watchRange), 6, 32);
		eatAt = clamp(integer(p, "eatAt", eatAt), 6, 19);
		showBaseBounds = bool(p, "showBaseBounds", showBaseBounds);
		showStations = bool(p, "showStations", showStations);
		smeltWoodFuel = bool(p, "smeltWoodFuel", smeltWoodFuel);
		stripInPlace = bool(p, "stripInPlace", stripInPlace);
		tidyDirt = bool(p, "tidyDirt", tidyDirt);
		torchesOnTheWay = bool(p, "torchesOnTheWay", torchesOnTheWay);
		smeltChosen = list(p, "smeltChosen");
		smeltSeen = list(p, "smeltSeen");
		craftKeepInInventory = bool(p, "craftKeepInInventory", craftKeepInInventory);
		craftOnlyReady = bool(p, "craftOnlyReady", craftOnlyReady);
		farmRepeat = bool(p, "farmRepeat", farmRepeat);
		farmInterval = clamp(integer(p, "farmInterval", farmInterval), 1, 120);
		noFarming = bool(p, "noFarming", noFarming);
		noMining = bool(p, "noMining", noMining);
		mineMode = p.getProperty("mineMode", mineMode).trim();
		if (!mineMode.equals("strip") && !mineMode.equals("tunnel") && !mineMode.equals("finder"))
			mineMode = "strip"; // Validate like defenseMode, so a bad value can't confuse MineJob/MineScreen
		if (p.getProperty("mineTargets") != null)
			mineTargets = list(p, "mineTargets");
		mineY = integer(p, "mineY", mineY);
		mineBranch = clamp(integer(p, "mineBranch", mineBranch), 4, 64);
		mineTrip = clamp(integer(p, "mineTrip", mineTrip), 0, 120);
		mineTorches = bool(p, "mineTorches", mineTorches);
		mineRepeat = bool(p, "mineRepeat", mineRepeat);
		woodType = p.getProperty("woodType", woodType).trim();
		woodRadius = clamp(integer(p, "woodRadius", woodRadius), 16, 160);
		woodAmount = clamp(integer(p, "woodAmount", woodAmount), 0, 4096);
		woodReplant = bool(p, "woodReplant", woodReplant);
		gatherItem = p.getProperty("gatherItem", gatherItem).trim();
		gatherRadius = clamp(integer(p, "gatherRadius", gatherRadius), 16, 160);
		gatherAmount = clamp(integer(p, "gatherAmount", gatherAmount), 0, 4096);
		huntWhat = oneOf(p.getProperty("huntWhat", huntWhat), "all", "all", "cow", "pig", "sheep", "chicken", "rabbit");
		huntRadius = clamp(integer(p, "huntRadius", huntRadius), 16, 160);
		huntAmount = clamp(integer(p, "huntAmount", huntAmount), 0, 4096);
		huntCook = bool(p, "huntCook", huntCook);
		stopNoTools = bool(p, "stopNoTools", stopNoTools);
		if (p.getProperty("herds") != null)
			parseHerds(p.getProperty("herds"));
		husbandWild = bool(p, "husbandWild", husbandWild);
		husbandCook = bool(p, "husbandCook", husbandCook);
		husbandEvery = clamp(integer(p, "husbandEvery", husbandEvery), 0, 120);
		pauseOnDamage = bool(p, "pauseOnDamage", pauseOnDamage);
		showHud = bool(p, "showHud", showHud);
		progressRecountTicks = clamp(integer(p, "progressRecountTicks", progressRecountTicks), 20, 1200);
		projLight = bool(p, "projLight", projLight);
		projLightLevel = integer(p, "projLightLevel", projLightLevel) >= 8 ? 8 : 1;
		projArmor = bool(p, "projArmor", projArmor);
		projDiamond = oneOf(p.getProperty("projDiamond", projDiamond), "needed", "never", "needed", "always");
		projHunt = bool(p, "projHunt", projHunt);
		projNight = oneOf(p.getProperty("projNight", projNight), "sleep", "work", "base", "sleep");
		projBuild = oneOf(p.getProperty("projBuild", projBuild), "ready", "ready", "all");
		projRadius = clamp(integer(p, "projRadius", projRadius), 32, 256);
		projExplore = bool(p, "projExplore", projExplore);
		projExploreRadius = clamp(integer(p, "projExploreRadius", projExploreRadius), 250, 4000);
		projExploreMinutes = clamp(integer(p, "projExploreMinutes", projExploreMinutes), 10, 180);
		projRespawn = bool(p, "projRespawn", projRespawn);
		projFarm = bool(p, "projFarm", projFarm);
		projBurrow = bool(p, "projBurrow", projBurrow);
		projFoodStock = clamp(integer(p, "projFoodStock", projFoodStock), 4, 128);
	}

	/** Saves to the current world's settings file (does nothing outside a world). */
	public static void save() {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null)
			return;
		Properties p = new Properties();
		p.setProperty("cameraStill", String.valueOf(cameraStill));
		p.setProperty("cameraSnap", String.valueOf(cameraSnap));
		p.setProperty("smoothLookTicks", String.valueOf(smoothLookTicks));
		p.setProperty("showPath", String.valueOf(showPath));
		p.setProperty("allowSprint", String.valueOf(allowSprint));
		p.setProperty("placeDelayTicks", String.valueOf(placeDelayTicks));
		p.setProperty("breakDelayTicks", String.valueOf(breakDelayTicks));
		p.setProperty("inventoryMoveDelayTicks", String.valueOf(inventoryMoveDelayTicks));
		p.setProperty("buildInLayers", String.valueOf(buildInLayers));
		p.setProperty("substituteImpossible", String.valueOf(substituteImpossible));
		p.setProperty("creativeMode", String.valueOf(creativeMode));
		p.setProperty("accessStairs", String.valueOf(accessStairs));
		p.setProperty("cleanupScaffold", String.valueOf(cleanupScaffold));
		p.setProperty("planBuilds", String.valueOf(planBuilds));
		p.setProperty("freecamHighlight", String.valueOf(freecamHighlight));
		p.setProperty("maxScaffoldHeight", String.valueOf(maxScaffoldHeight));
		p.setProperty("stopIfShort", String.valueOf(stopIfShort));
		p.setProperty("constructionUsesBase", String.valueOf(constructionUsesBase));
		p.setProperty("defenseMode", defenseMode);
		p.setProperty("fightMax", String.valueOf(fightMax));
		p.setProperty("fleeHearts", String.valueOf(fleeHearts));
		p.setProperty("shelterEnabled", String.valueOf(shelterEnabled));
		p.setProperty("watchRange", String.valueOf(watchRange));
		p.setProperty("eatAt", String.valueOf(eatAt));
		p.setProperty("showBaseBounds", String.valueOf(showBaseBounds));
		p.setProperty("showStations", String.valueOf(showStations));
		p.setProperty("smeltWoodFuel", String.valueOf(smeltWoodFuel));
		p.setProperty("stripInPlace", String.valueOf(stripInPlace));
		p.setProperty("tidyDirt", String.valueOf(tidyDirt));
		p.setProperty("torchesOnTheWay", String.valueOf(torchesOnTheWay));
		p.setProperty("smeltChosen", String.join(",", smeltChosen));
		p.setProperty("smeltSeen", String.join(",", smeltSeen));
		p.setProperty("craftKeepInInventory", String.valueOf(craftKeepInInventory));
		p.setProperty("craftOnlyReady", String.valueOf(craftOnlyReady));
		p.setProperty("farmRepeat", String.valueOf(farmRepeat));
		p.setProperty("farmInterval", String.valueOf(farmInterval));
		p.setProperty("noFarming", String.valueOf(noFarming));
		p.setProperty("noMining", String.valueOf(noMining));
		p.setProperty("mineMode", mineMode);
		p.setProperty("mineTargets", String.join(",", mineTargets));
		p.setProperty("mineY", String.valueOf(mineY));
		p.setProperty("mineBranch", String.valueOf(mineBranch));
		p.setProperty("mineTrip", String.valueOf(mineTrip));
		p.setProperty("mineTorches", String.valueOf(mineTorches));
		p.setProperty("mineRepeat", String.valueOf(mineRepeat));
		p.setProperty("woodType", woodType);
		p.setProperty("woodRadius", String.valueOf(woodRadius));
		p.setProperty("woodAmount", String.valueOf(woodAmount));
		p.setProperty("woodReplant", String.valueOf(woodReplant));
		p.setProperty("gatherItem", gatherItem);
		p.setProperty("gatherRadius", String.valueOf(gatherRadius));
		p.setProperty("gatherAmount", String.valueOf(gatherAmount));
		p.setProperty("huntWhat", huntWhat);
		p.setProperty("huntRadius", String.valueOf(huntRadius));
		p.setProperty("huntAmount", String.valueOf(huntAmount));
		p.setProperty("huntCook", String.valueOf(huntCook));
		p.setProperty("stopNoTools", String.valueOf(stopNoTools));
		p.setProperty("herds", herdsText());
		p.setProperty("husbandWild", String.valueOf(husbandWild));
		p.setProperty("husbandCook", String.valueOf(husbandCook));
		p.setProperty("husbandEvery", String.valueOf(husbandEvery));
		p.setProperty("pauseOnDamage", String.valueOf(pauseOnDamage));
		p.setProperty("showHud", String.valueOf(showHud));
		p.setProperty("progressRecountTicks", String.valueOf(progressRecountTicks));
		p.setProperty("projLight", String.valueOf(projLight));
		p.setProperty("projLightLevel", String.valueOf(projLightLevel));
		p.setProperty("projArmor", String.valueOf(projArmor));
		p.setProperty("projDiamond", projDiamond);
		p.setProperty("projHunt", String.valueOf(projHunt));
		p.setProperty("projNight", projNight);
		p.setProperty("projBuild", projBuild);
		p.setProperty("projRadius", String.valueOf(projRadius));
		p.setProperty("projExplore", String.valueOf(projExplore));
		p.setProperty("projExploreRadius", String.valueOf(projExploreRadius));
		p.setProperty("projExploreMinutes", String.valueOf(projExploreMinutes));
		p.setProperty("projRespawn", String.valueOf(projRespawn));
		p.setProperty("projFarm", String.valueOf(projFarm));
		p.setProperty("projBurrow", String.valueOf(projBurrow));
		p.setProperty("projFoodStock", String.valueOf(projFoodStock));
		try {
			Files.createDirectories(file.getParent());
			try (Writer w = Files.newBufferedWriter(file)) {
				p.store(w, "Minestructor settings for " + WorldStore.world());
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not write {}", file, e);
		}
	}

	/** Reads a boolean property, or the default if missing. */
	private static boolean bool(Properties p, String key, boolean def) {
		String v = p.getProperty(key);
		return v == null ? def : Boolean.parseBoolean(v.trim());
	}

	/** Reads an int property, or the default if missing or malformed. */
	private static int integer(Properties p, String key, int def) {
		try {
			String v = p.getProperty(key);
			return v == null ? def : Integer.parseInt(v.trim());
		} catch (NumberFormatException e) {
			return def;
		}
	}

	/** Reads a comma-separated set of ids (empty if missing). */
	private static Set<String> list(Properties p, String key) {
		Set<String> out = new LinkedHashSet<>();
		String v = p.getProperty(key);
		if (v == null || v.isBlank())
			return out;
		Arrays.stream(v.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(out::add);
		return out;
	}

	/** {@code v} trimmed if it's one of {@code allowed}, else {@code def}. */
	private static String oneOf(String v, String def, String... allowed) {
		String t = v == null ? "" : v.trim();
		for (String a : allowed)
			if (a.equals(t))
				return t;
		return def;
	}

	/** Clamps {@code v} into [min, max]. */
	private static int clamp(int v, int min, int max) {
		return Math.max(min, Math.min(max, v));
	}

	/** The camera mode's name for the menus: "Still", "Follow smoothly" or "Snap". */
	public static String cameraLabel() {
		return cameraStill ? "Still" : cameraSnap ? "Snap" : "Follow smoothly";
	}

	/** Cycles the camera mode Still -> Follow smoothly -> Snap (backwards for d < 0). */
	public static void cycleCamera(int d) {
		int i = cameraStill ? 0 : cameraSnap ? 2 : 1;
		i = Math.floorMod(i + (d < 0 ? -1 : 1), 3);
		cameraStill = i == 0;
		cameraSnap = i == 2;
	}

	/** True when turns should be instant (snap mode). */
	public static boolean snapTurns() {
		return !cameraStill && cameraSnap;
	}
}
