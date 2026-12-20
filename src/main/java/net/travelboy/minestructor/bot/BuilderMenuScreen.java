package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;

import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.travelboy.minestructor.compat.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * The Minestructor menu (opened with B), in four tabs (Construction, Project, Survival, Options).
 * <ul>
 *   <li><b>Construction</b>: pick a Litematica placement (scrollable list), choose survival or
 *       creative supply, select construction storage chests (and whether base chests count),
 *       quick build options, view the material list, and start / pause / resume / stop.</li>
 *   <li><b>Project</b> (the old Survival tab): mark the base area, base chests and workstations, check
 *       chest contents, and open project mode.</li>
 * <li><b>Survival</b>: open-ended tasks, each with its own setup screen: chop trees, mine,
 *       gather ({@link OutdoorScreen}, {@link MineScreen}), farm and hunt ({@link FarmScreen}), smelt and
 *       craft ({@link SmeltScreen}, {@link CraftScreen}).</li>
 *   <li><b>Options</b>: every setting as a click-to-cycle list (left click forward, right click
 *       back), with the hovered option's explanation shown at the bottom. Saved per world.</li>
 * </ul>
 *
 * <h2>Layout</h2>
 * Designed for a 370x262 panel ({@link #BASE_W}/{@link #BASE_H}). The panel grows with the window
 * up to 560x380: columns get wider proportionally, and vertical positions written for the base
 * size are spread out by {@link #vy(int)} (a linear stretch below the tab row), so taller windows
 * get more breathing room without hand-tuned layouts per size. Bottom-row buttons are four equal
 * slots ({@link #bottomX(int)}).
 * <p>
 * The whole widget tree is rebuilt ({@code rebuildWidgets()}) after every action, so button labels
 * and enabled states always reflect the current state. The selected tab and scroll position are
 * static so they survive closing and reopening the menu.
 *
 * <h2>Porting notes</h2>
 * 26.x screen API: rendering overrides are {@code extractBackground} / {@code extractRenderState}
 * with a {@code GuiGraphicsExtractor} (formerly {@code renderBackground} / {@code render} with
 * {@code GuiGraphics}); mouse input arrives as {@code MouseButtonEvent}. The menu is not a pause
 * screen, so the bot keeps working (and the game keeps running in singleplayer) while it's open.
 */
public final class BuilderMenuScreen extends net.travelboy.minestructor.compat.CompatScreen {
	/** The menu tabs. */
	public enum Tab {
		CONSTRUCTION, PROJECT, SURVIVAL, OPTIONS
	}

	/** Layout constants: base panel size, list row heights, tab button width, accent colour. */
	private static final int BASE_W = 370;
	private static final int BASE_H = 262;
	private static final int ROW_H = 22;
	private static final int TAB_W = 62; // Four tabs now
	private static final int OPT_H = 18;
	private static final int GOLD = 0xFFE8B04A;

	/** Remembered between openings: the open tab and the placement list scroll. */
	private static Tab tab = Tab.CONSTRUCTION;
	private static double savedScroll = 0;

	/** One-line feedback shown near the bottom (cleared on tab change). */
	private String status = "";
	/** Computed layout: panel rectangle, the two columns, and the vertical stretch factor. */
	private int left, top, panelW, panelH;
	private int colL, colLW, colR, colRW;
	private float sy = 1f;
	private @Nullable ScrollArea list;

	public BuilderMenuScreen() {
		super(Component.literal("Minestructor"));
	}

	/** The open tab (other classes use it to decide which outlines to draw). */
	public static Tab tab() {
		return tab;
	}

	/** Opens on this tab next time (the Project screen's "More options…" uses it). */
	public static void selectTab(Tab t) {
		tab = t;
	}

	/** Forgets the scroll position when the world changes (the placement list is different). */
	public static void resetForWorld() {
		savedScroll = 0;
	}

	/** A vertical position in the layout (designed for the smallest panel), spread out on taller panels. */
	private int vy(int v) {
		return top + Math.round(30 + (v - 30) * sy);
	}

	/** Height of a row button: 19, less when the panel is squeezed below its design height (see init). */
	private int bh() {
		return sy >= 1f ? 19 : Math.max(14, Math.round(21 * sy) - 2);
	}

	/** Computes the layout for the current window size and builds the widgets for the open tab. */
	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, BASE_W, 560);
		// A window shorter than the layout was designed for (the default 854x480 window and 1280x720 give 240 GUI pixels
		// at the automatic GUI scale): fill the height and squeeze the rows together (bh) instead of running off screen.
		panelH = height - 24 >= BASE_H ? Math.min(height - 24, 380) : Math.min(BASE_H, height - 8);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		sy = (panelH - 70) / (float) (BASE_H - 70);
		colL = left + 10;
		colLW = (panelW - 32) * 174 / 338;
		colR = colL + colLW + 12;
		colRW = left + panelW - 10 - colR;

		addRenderableWidget(Button.builder(Component.literal("Construction"), b -> switchTo(Tab.CONSTRUCTION)).bounds(tabX(Tab.CONSTRUCTION), top + 4, tabW(Tab.CONSTRUCTION), 18).build());
		// (user, 22:25: "rename the survival tab to Project, and add a new tab after it called survival, then the options tab")
		addRenderableWidget(Button.builder(Component.literal("Project"), b -> switchTo(Tab.PROJECT)).bounds(tabX(Tab.PROJECT), top + 4, TAB_W, 18).build());
		addRenderableWidget(Button.builder(Component.literal("Survival"), b -> switchTo(Tab.SURVIVAL)).bounds(tabX(Tab.SURVIVAL), top + 4, TAB_W, 18).build());
		addRenderableWidget(Button.builder(Component.literal("Options"), b -> switchTo(Tab.OPTIONS)).bounds(tabX(Tab.OPTIONS), top + 4, TAB_W, 18).build());

		switch (tab) {
			case CONSTRUCTION -> initConstruction();
			case PROJECT -> initProject();
			case SURVIVAL -> initSurvival();
			case OPTIONS -> initOptions();
		}
	}

	/** X of a tab button. */
	private int tabX(Tab t) {
		int x = left + 10;
		for (Tab o : Tab.values()) {
			if (o == t)
				break;
			x += tabW(o) + 4;
		}
		return x;
	}

	/** (user, 24 Oct 21:37: the Construction label scrolled): that tab is wider than the others. */
	private int tabW(Tab t) {
		return t == Tab.CONSTRUCTION ? Math.max(TAB_W, font.width("Construction") + 12) : TAB_W;
	}

	/** Y of the bottom button row, width of one bottom slot, and X of slot {@code i} (0..3). */
	private int bottomY() {
		return top + panelH - 28;
	}

	private int bottomW() {
		return (panelW - 20 - 18) / 4;
	}

	private int bottomX(int i) {
		return left + 10 + i * (bottomW() + 6);
	}

	/** Switches tabs (keeping the placement list scroll) and rebuilds. */
	private void switchTo(Tab t) {
		if (tab == t)
			return;
		if (list != null)
			savedScroll = list.scroll();
		tab = t;
		status = "";
		list = null;
		optList = null;
		rebuildWidgets();
	}

	// ================================================================== options tab

	/** One row in the options list: a section header (label only) or a setting that cycles through values. */
	/** One row in the options list: a section header (label only, value == null) or a setting with a tooltip, a value text and a change action (+1 / -1). */
	private record Opt(String label, String tip, java.util.function.Supplier<String> value, java.util.function.IntConsumer change) {
		boolean header() {
			return value == null;
		}
	}

	private static Opt header(String label) {
		return new Opt(label, "", null, d -> {
		});
	}

	/** Next/previous value in a fixed list (unknown current values start from the first). */
	private static int cycle(int value, int[] values, int dir) {
		int i = 0;
		for (int k = 0; k < values.length; k++)
			if (values[k] == value)
				i = k;
		return values[Math.floorMod(i + dir, values.length)];
	}

	private static String cycle(String value, String[] values, int dir) {
		int i = 0;
		for (int k = 0; k < values.length; k++)
			if (values[k].equals(value))
				i = k;
		return values[Math.floorMod(i + dir, values.length)];
	}

	/**
	 * The full options list. To add an option: add the {@link BotConfig} field, then a row here
	 * (label, tooltip, value text, change action). Changes are saved by the click handler.
	 */
	private static List<Opt> options() {
		List<Opt> o = new java.util.ArrayList<>();
		o.add(header("Mobs"));
		o.add(new Opt("When hostile mobs come", "Fight or flee: fights when it can win, runs when outnumbered or hurt.\nRun away: never fights, always runs.\nIgnore: does nothing about mobs (not recommended).",
				() -> switch (BotConfig.defenseMode) {
					case "flee" -> "Run away";
					case "off" -> "Ignore";
					default -> "Fight or flee";
				}, d -> BotConfig.defenseMode = cycle(BotConfig.defenseMode, new String[] { "fight", "flee", "off" }, d)));
		o.add(new Opt("Fight at most", // Counted in zombies, scaled by gear and health
				"How much it takes on before running, counted in zombies: a small slime is a tenth, a skeleton 1.2, a creeper 2. A better sword, armor and a shield let it take on up to about 2.5 times this, low health less; Fight for me and Hunt hostile mobs another 1.6 times.",
				() -> BotConfig.fightMax + " zombie" + (BotConfig.fightMax == 1 ? "" : "s"), d -> BotConfig.fightMax = cycle(BotConfig.fightMax, new int[] { 1, 2, 3, 4, 5, 6 }, d)));
		o.add(new Opt("Run away at", "Stop fighting and run when health drops to this.", () -> BotConfig.fleeHearts + " hearts",
				d -> BotConfig.fleeHearts = cycle(BotConfig.fleeHearts, new int[] { 2, 3, 4, 5, 6, 7, 8, 10 }, d)));
		o.add(new Opt("Emergency shelter", "When it can't get away: dig two blocks down, seal the hole with a block, wait until it's safe, then climb out.",
				() -> onOff(BotConfig.shelterEnabled), d -> BotConfig.shelterEnabled = !BotConfig.shelterEnabled));
		o.add(new Opt("Watch for mobs within", "How far away it starts paying attention to hostile mobs. Skeletons and other archers are noticed from up to 24 blocks once they aim at you.",
				() -> BotConfig.watchRange + " blocks", d -> BotConfig.watchRange = cycle(BotConfig.watchRange, new int[] { 8, 12, 16, 24, 32 }, d)));
		o.add(new Opt("Stop when hurt by other things", "Stop and hand control back after damage that isn't from a mob (falling, fire, cactus...).",
				() -> onOff(BotConfig.pauseOnDamage), d -> BotConfig.pauseOnDamage = !BotConfig.pauseOnDamage));
		o.add(header("Food"));
		o.add(new Opt("Eat when food is at", "Stop and eat when the food bar drops to this (20 is full).", () -> BotConfig.eatAt + " / 20",
				d -> BotConfig.eatAt = cycle(BotConfig.eatAt, new int[] { 8, 10, 12, 14, 16, 18 }, d)));
		o.add(header("Movement and camera"));
		o.add(new Opt("Camera", "Still: your view stays calm while the bot works (it still faces every block it places).\nFollow smoothly: your view turns with the bot, eased.\nSnap: the view jumps straight to where the bot needs to look (abrupt, fastest).",
				BotConfig::cameraLabel, BotConfig::cycleCamera));
		o.add(new Opt("Camera turning", "How gently the view turns when following the bot smoothly.", () -> switch (BotConfig.smoothLookTicks) {
			case 5 -> "Quick";
			case 15 -> "Soft";
			case 20 -> "Very soft";
			default -> "Normal";
		}, d -> BotConfig.smoothLookTicks = cycle(BotConfig.smoothLookTicks, new int[] { 5, 10, 15, 20 }, d)));
		o.add(new Opt("Sprint while working", "Sprint while walking around (it always sprints when running from mobs).", () -> onOff(BotConfig.allowSprint),
				d -> BotConfig.allowSprint = !BotConfig.allowSprint));
		o.add(new Opt("Show Baritone's path", "Draw the line Baritone plans to walk.", () -> onOff(BotConfig.showPath), d -> BotConfig.showPath = !BotConfig.showPath));
		o.add(new Opt("Inventory speed", "How quickly items are moved in chests, furnaces and the crafting grid.", () -> switch (BotConfig.inventoryMoveDelayTicks) {
			case 2 -> "Fast";
			case 5 -> "Calm";
			default -> "Normal";
		}, d -> BotConfig.inventoryMoveDelayTicks = cycle(BotConfig.inventoryMoveDelayTicks, new int[] { 2, 3, 5 }, d)));
		o.add(header("Construction"));
		o.add(new Opt("Use base chests", "Construction also takes materials from the survival base chests.", () -> onOff(BotConfig.constructionUsesBase), d -> {
			BotConfig.constructionUsesBase = !BotConfig.constructionUsesBase;
			BuildController.onChestsChanged();
		}));
		o.add(new Opt("Placing speed", "Pause between placing blocks.", () -> switch (BotConfig.placeDelayTicks) {
			case 4 -> "Fast";
			case 7 -> "Calm";
			case 10 -> "Slow";
			default -> "Normal";
		}, d -> BotConfig.placeDelayTicks = cycle(BotConfig.placeDelayTicks, new int[] { 4, 5, 7, 10 }, d)));
		o.add(new Opt("Access stairs", "Build one dirt staircase and walkways to reach high spots, instead of dirt pillars everywhere. Not used while \"Plan the build\" is on (it places just the dirt it needs).", () -> onOff(BotConfig.accessStairs),
				d -> BotConfig.accessStairs = !BotConfig.accessStairs));
		o.add(new Opt("Plan the build", "Work out the order, where to stand, the pillars and the way down for the regular blocks myself, and place them carefully (crouched, no sprinting). Baritone only does what the plan can't.",
				() -> onOff(BotConfig.planBuilds), d -> BotConfig.planBuilds = !BotConfig.planBuilds));
		o.add(new Opt("Remove scaffolding", "Take the dirt scaffolding down when the build is finished.", () -> onOff(BotConfig.cleanupScaffold),
				d -> BotConfig.cleanupScaffold = !BotConfig.cleanupScaffold));
		o.add(new Opt("Freecam outline", "In freecam (J), outline the player so you can always see where it is, even through walls.", () -> onOff(BotConfig.freecamHighlight),
				d -> BotConfig.freecamHighlight = !BotConfig.freecamHighlight));
		o.add(new Opt("Non-survival blocks", "Blocks you can't get in survival.\nSubstitute: grass, mycelium, podzol, paths and farmland are built as dirt, infested stone as plain stone;\nbarriers, bedrock, command and structure blocks, portals, spawners and light blocks are skipped.\nNeed them: they count as needed like any other block (you'd have to supply them).",
				() -> BotConfig.substituteImpossible ? "Substitute / skip" : "Need them", d -> BotConfig.substituteImpossible = !BotConfig.substituteImpossible));
		o.add(new Opt("Stop if short", "After the first look at materials, stop and list what's missing if the build can't be finished.", () -> onOff(BotConfig.stopIfShort),
				d -> BotConfig.stopIfShort = !BotConfig.stopIfShort));
		o.add(header("Survival"));
		o.add(new Opt("Wood as smelting fuel", "Burn planks and sticks when there's no coal or charcoal (logs are made into planks first, never burnt).", () -> onOff(BotConfig.smeltWoodFuel),
				d -> BotConfig.smeltWoodFuel = !BotConfig.smeltWoodFuel));
		o.add(new Opt("Crafted items go to", "Where finished crafts end up.", () -> BotConfig.craftKeepInInventory ? "Inventory" : "Base chests",
				d -> BotConfig.craftKeepInInventory = !BotConfig.craftKeepInInventory));
		o.add(new Opt("Farming", "Farm once, or keep farming every few minutes.", () -> BotConfig.farmRepeat ? "Every " + BotConfig.farmInterval + " min" : "Once", d -> {
			int cur = BotConfig.farmRepeat ? BotConfig.farmInterval : 0;
			int next = cycle(cur, new int[] { 0, 5, 10, 20, 30, 60 }, d);
			BotConfig.farmRepeat = next > 0;
			if (next > 0)
				BotConfig.farmInterval = next;
		}));
		o.add(new Opt("Mining trips", "Mine one trip, or keep going (restock and go again) until stopped.", () -> BotConfig.mineRepeat ? "Keep going" : "One trip",
				d -> BotConfig.mineRepeat = !BotConfig.mineRepeat));
		o.add(new Opt("Light mines with torches", "Place torches on the mine stairs and in the tunnels.", () -> onOff(BotConfig.mineTorches),
				d -> BotConfig.mineTorches = !BotConfig.mineTorches));
		o.add(header("Project mode"));
		o.add(new Opt("Light the base", "Place torches wherever mobs could spawn inside the base (not inside the schematic or on farmland).", () -> onOff(BotConfig.projLight),
				d -> BotConfig.projLight = !BotConfig.projLight));
		o.add(new Opt("Torches until", "No spawns: just enough light that nothing can spawn (block light 1+, the 1.18+ rule).\nBright: a well-lit base (block light 8+, more torches).",
				() -> BotConfig.projLightLevel >= 8 ? "Bright" : "No spawns", d -> BotConfig.projLightLevel = BotConfig.projLightLevel >= 8 ? 1 : 8));
		o.add(new Opt("Armor and shield", "Make and wear iron armor and carry a shield once iron is available.", () -> onOff(BotConfig.projArmor),
				d -> BotConfig.projArmor = !BotConfig.projArmor));
		o.add(new Opt("Diamond tools", "When needed: only for blocks that need a diamond pickaxe (obsidian...).\nAlways: upgrade to a diamond pickaxe as soon as there are diamonds.\nNever: never make one; such blocks are left for you.",
				() -> switch (BotConfig.projDiamond) {
					case "never" -> "Never";
					case "always" -> "Always";
					default -> "When needed";
				}, d -> BotConfig.projDiamond = cycle(BotConfig.projDiamond, new String[] { "needed", "always", "never" }, d)));
		o.add(new Opt("Dig a shelter", "Early on, dig a small room underground (a staircase down and a door) to spend the nights in, with the first chest, crafting table and furnace. At night it stays there and mines or crafts from it.",
				() -> onOff(BotConfig.projBurrow), d -> BotConfig.projBurrow = !BotConfig.projBurrow));
		o.add(new Opt("Make a farm", "When the base has no farm, till a patch of grass or dirt (next to water if there is some), plant seeds and farm it for food. Hunting is then only for emergencies.",
				() -> onOff(BotConfig.projFarm), d -> BotConfig.projFarm = !BotConfig.projFarm));
		// The same switch as the mine menu's DON'T MINE button.
		o.add(new Opt("Mining", "Allowed: digs a mine for stone, ores and coal when the project needs them.\nDon't mine: never mines; those come from the chests, and when they run out the project says what's missing.",
				() -> BotConfig.noMining ? "Don't mine" : "Allowed", d -> BotConfig.noMining = !BotConfig.noMining));
		// The same switch as the farm menu's DON'T FARM button.
		o.add(new Opt("Farming", "Allowed: farms are made (see \"Make a farm\") and harvested for food.\nDon't farm: never farm at all, no farm made and none harvested; food comes from hunting and the chests.",
				() -> BotConfig.noFarming ? "Don't farm" : "Allowed", d -> BotConfig.noFarming = !BotConfig.noFarming));
		o.add(new Opt("Hunt animals", "Hunt for food, leather and wool (adults only, never named or leashed animals, never inside the base, and always leaving two of each kind).\nOff: never kills animals, not even when starving (same as DON'T HUNT in the farm menu). With farming off too, it only eats the food it has.",
				() -> onOff(BotConfig.projHunt), d -> BotConfig.projHunt = !BotConfig.projHunt));
		o.add(new Opt("At night", "Sleep: sleep in a bed in the base (makes one).\nKeep working: carry on as in daytime.\nStay in base: only safe jobs at night, otherwise wait in the base.",
				() -> switch (BotConfig.projNight) {
					case "work" -> "Keep working";
					case "base" -> "Stay in base";
					default -> "Sleep";
				}, d -> BotConfig.projNight = cycle(BotConfig.projNight, new String[] { "sleep", "work", "base" }, d)));
		o.add(new Opt("Build", "As it goes: build parts whenever enough materials are in stock.\nAt the end: gather everything first, then build in one go.",
				() -> BotConfig.projBuild.equals("all") ? "At the end" : "As it goes", d -> BotConfig.projBuild = BotConfig.projBuild.equals("all") ? "ready" : "all"));
		o.add(new Opt("Search range", "How far from the base it looks for trees, sand, animals and the like.", () -> BotConfig.projRadius + " blocks",
				d -> BotConfig.projRadius = cycle(BotConfig.projRadius, new int[] { 32, 64, 96, 128, 192, 256 }, d)));
		o.add(new Opt("Expeditions", "When something isn't anywhere near the base (cocoa beans only grow in jungles, for example), pack food, a bed and blocks and go exploring for it,\ndigging in for the nights and remembering the places and camps for next time.",
				() -> onOff(BotConfig.projExplore), d -> BotConfig.projExplore = !BotConfig.projExplore));
		o.add(new Opt("Expedition range", "How far from the base an expedition may go.", () -> BotConfig.projExploreRadius + " blocks",
				d -> BotConfig.projExploreRadius = cycle(BotConfig.projExploreRadius, new int[] { 500, 1000, 1500, 2000, 3000 }, d)));
		o.add(new Opt("Expedition time", "How long an expedition may take before it turns back (real minutes; a Minecraft day is 20).", () -> BotConfig.projExploreMinutes + " min",
				d -> BotConfig.projExploreMinutes = cycle(BotConfig.projExploreMinutes, new int[] { 20, 30, 45, 60, 90, 120 }, d)));
		o.add(new Opt("Food to keep", "How many food items to keep in stock (inventory + base chests); below this it cooks, bakes, farms or hunts.", () -> BotConfig.projFoodStock + " items",
				d -> BotConfig.projFoodStock = cycle(BotConfig.projFoodStock, new int[] { 8, 16, 24, 32, 48, 64 }, d)));
		o.add(new Opt("Respawn after dying", "Respawn by itself and go back for the dropped items. It pauses after 3 deaths in 20 minutes either way.", () -> onOff(BotConfig.projRespawn),
				d -> BotConfig.projRespawn = !BotConfig.projRespawn));
		o.add(header("Display"));
		o.add(new Opt("Base outline always on", "Keep the green outline of the base visible in the world all the time.", () -> onOff(BotConfig.showBaseBounds),
				d -> BotConfig.showBaseBounds = !BotConfig.showBaseBounds));
		o.add(new Opt("Workstation outlines always on", "Keep the purple outlines of the workstations (furnaces, crafting tables...) visible in the world all the time.",
				() -> onOff(BotConfig.showStations), d -> BotConfig.showStations = !BotConfig.showStations));
		o.add(new Opt("Sidebar", "The progress panel on the left of the screen.", () -> onOff(BotConfig.showHud), d -> BotConfig.showHud = !BotConfig.showHud));
		return o;
	}

	private @Nullable ScrollArea optList;
	private List<Opt> opts = List.of();

	/** Builds the options tab (scroll list + Defaults/Close). */
	private void initOptions() {
		opts = options();
		double keep = optList != null ? optList.scroll() : 0;
		optList = new ScrollArea(left + 10, top + 30, panelW - 20, panelH - 30 - 50, OPT_H);
		optList.setRows(opts.size());
		optList.setScroll(keep);
		addRenderableWidget(Button.builder(Component.literal("Defaults"), btn -> {
			BotConfig.resetOptions();
			status = "All options are back to their defaults for this world.";
			rebuildWidgets();
		}).bounds(bottomX(0), bottomY(), bottomW(), 20).tooltip(Tooltip.create(Component.literal("Put every option on this page back to its default (for this world)."))).build());
		addRenderableWidget(Button.builder(Component.literal("Close"), btn -> onClose()).bounds(bottomX(3), bottomY(), bottomW(), 20).build());
	}

	/** Draws the options list, value boxes (ON green / OFF red / others gold) and the hovered tooltip. */
	private void drawOptions(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		ScrollArea l = optList;
		if (l == null)
			return;
		int cw = l.contentWidth();
		int valW = Math.max(110, cw / 3);
		int hovered = l.rowAt(mouseX, mouseY);
		l.enableClip(g);
		for (int i = 0; i < opts.size(); i++) {
			int ry = l.rowY(i);
			if (ry + OPT_H < l.y || ry > l.y + l.h)
				continue;
			Opt o = opts.get(i);
			if (o.header()) {
				g.text(font, o.label(), l.x + 2, ry + 6, GOLD, false);
				g.fill(l.x + 4 + font.width(o.label()) + 4, ry + 10, l.x + cw - 2, ry + 11, 0xFF3A3A3A);
				continue;
			}
			if (i == hovered)
				g.fill(l.x, ry, l.x + cw, ry + OPT_H, 0x20FFFFFF);
			g.text(font, clip(o.label(), cw - valW - 16), l.x + 8, ry + 5, 0xFFFFFFFF, false);
			int vx = l.x + cw - valW - 2;
			g.fill(vx, ry + 2, vx + valW, ry + OPT_H - 2, i == hovered ? 0xFF505050 : 0xFF303030);
			g.fill(vx, ry + 2, vx + valW, ry + 3, 0xFF6A6A6A);
			String v = o.value().get();
			g.text(font, v, vx + (valW - font.width(v)) / 2, ry + 5, v.equals("OFF") ? 0xFFB07070 : v.equals("ON") ? 0xFF7FD67F : 0xFFFFE0A0, false);
		}
		l.disableClip(g);
		l.drawFrameAndBar(g);
		// Explain the hovered option at the bottom.
		if (status.isEmpty() && hovered >= 0 && hovered < opts.size() && !opts.get(hovered).header()) {
			String tip = opts.get(hovered).tip().replace('\n', ' ');
			List<net.minecraft.util.FormattedCharSequence> lines = font.split(Component.literal(tip), panelW - 20);
			for (int k = 0; k < lines.size() && k < 2; k++)
				g.text(font, lines.get(k), left + 10, top + panelH - 50 + k * 10 + 2, 0xFF909090, false);
		} else if (status.isEmpty()) {
			g.text(font, "Click a setting to change it (right-click goes back). Saved for this world.", left + 10, top + panelH - 46, 0xFF707070, false);
		}
	}

	// ================================================================== construction tab

	/** Builds the construction tab. Mode can't be changed while a build is running. */
	private void initConstruction() {
		boolean locked = BuildController.isRunning();

		// --- Placement list (left column, scrollable) ---
		double keep = list != null ? list.scroll() : savedScroll;
		list = new ScrollArea(colL, vy(42), colLW, vy(190) - vy(42), ROW_H); // Room for the random-house button
		list.setRows(listRows(BuildController.placements()).size()); // With any open drop-downs
		list.setScroll(keep);

		// (user, 24 Oct 21:40: "when the player clicks a button under the placements menu, it generates a random home")
		Button house = Button.builder(Component.literal("Random house"), btn -> {
			if (minecraft.player != null)
				minecraft.setScreen(new HouseGenScreen(this)); // The medieval designer, behind a loading bar
		}).bounds(colL, vy(194), colLW, bh()).tooltip(Tooltip.create(Component.literal(
				"Designs a medieval house (stone footings, timber frame and plaster, steep roofs with dormers, wings and lean-tos, a chimney, shutters and window boxes, furnished rooms), saves it in schematics/minestructor and places it right in front of you, door facing you. It's selected, ready to build.")))
				.build();
		house.active = !locked;
		addRenderableWidget(house);

		// --- Mode (right column) ---
		Button mode = Button.builder(Component.literal("Mode: " + (BuildController.creativeMode() ? "Creative" : "Survival")), btn -> {
			BuildController.setCreativeMode(!BuildController.creativeMode());
			if (BuildController.creativeMode() && !CreativeSupply.canUse())
				status = "Creative mode needs you to be in creative (/gamemode creative).";
			rebuildWidgets();
		}).bounds(colR, vy(42), colRW, bh()).tooltip(Tooltip.create(Component.literal(
				"Survival: uses your inventory and storage chests.\nCreative: takes blocks from the creative menu as needed (you must be in creative)."))).build();
		mode.active = !locked;
		addRenderableWidget(mode);

		// --- Storage chests ---
		boolean selecting = ChestSelector.isActive(ChestSelector.Target.CONSTRUCTION);
		addRenderableWidget(Button.builder(Component.literal(selecting ? "Stop selecting chests" : "Select chests"), btn -> {
			ChestSelector.setActive(ChestSelector.Target.CONSTRUCTION, !selecting);
			if (!selecting)
				onClose(); // go punch some chests
			else
				rebuildWidgets();
		}).bounds(colR, vy(76), colRW, bh()).tooltip(Tooltip.create(Component.literal(
				"Walk around and punch chests or barrels to add them to the bot's storage (punch again to remove).\nSelected chests get an orange outline. Press B when you're done."))).build());
		int halfC = (colRW - 4) / 2;
		Button clear = Button.builder(Component.literal("Forget chests"), btn -> {
			StorageChests.clear();
			status = "Storage chest list cleared.";
			rebuildWidgets();
		}).bounds(colR, vy(97), halfC, bh()).build();
		clear.active = StorageChests.count() > 0;
		addRenderableWidget(clear);
		addRenderableWidget(Button.builder(Component.literal("Use base: " + onOff(BotConfig.constructionUsesBase)), btn -> {
			BotConfig.constructionUsesBase = !BotConfig.constructionUsesBase;
			BotConfig.save();
			BuildController.onChestsChanged();
			rebuildWidgets();
		}).bounds(colR + halfC + 4, vy(97), colRW - halfC - 4, bh()).tooltip(Tooltip.create(Component.literal(
				"ON: the build also takes materials from your survival base chests (set in the Project tab), as well as the chests picked here.\nOFF: only the chests picked here."))).build());

		// --- Options ---
		addRenderableWidget(Button.builder(Component.literal("Access stairs: " + onOff(BotConfig.accessStairs)), btn -> {
			BotConfig.accessStairs = !BotConfig.accessStairs;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colR, vy(131), colRW, bh()).tooltip(Tooltip.create(Component.literal(
				"Build one dirt staircase and walkways around the build to reach high spots,\ninstead of dirt pillars everywhere."))).build());
		addRenderableWidget(Button.builder(Component.literal("Remove scaffolding: " + onOff(BotConfig.cleanupScaffold)), btn -> {
			BotConfig.cleanupScaffold = !BotConfig.cleanupScaffold;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colR, vy(152), colRW, bh()).build());
		addCameraButton(colR, vy(173), colRW);
		addRenderableWidget(Button.builder(Component.literal("Stop if short: " + onOff(BotConfig.stopIfShort)), btn -> {
			BotConfig.stopIfShort = !BotConfig.stopIfShort;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colR, vy(194), colRW, bh()).tooltip(Tooltip.create(Component.literal(
				"ON: after the first check of your inventory and storage chests, stop and list what's missing if the build can't be finished.\nOFF: build as much as possible and wait for more materials."))).build());

		// --- Bottom row ---
		BuildController.State s = BuildController.state();
		String mainLabel = switch (s) {
			case IDLE, DONE -> "Start";
			case PAUSED, WAITING_MATERIALS -> "Resume";
			default -> "Pause";
		};
		Button main = Button.builder(Component.literal(mainLabel), btn -> {
			if (BuildController.isActiveWork()) {
				BuildController.pauseFromMenu();
				rebuildWidgets();
			} else {
				if (ChestSelector.isActive())
					ChestSelector.setActive(ChestSelector.target(), false);
				BuildController.startFromMenu();
				if (BuildController.isRunning())
					onClose(); // get out of the way so you can watch
				else
					rebuildWidgets();
			}
		}).bounds(bottomX(0), bottomY(), bottomW(), 20).build();
		main.active = (BuildController.isRunning() || BuildController.choice() != null) && !SurvivalController.isRunning() && !ProjectController.isRunning();
		addRenderableWidget(main);
		Button stop = Button.builder(Component.literal("Stop"), btn -> {
			BuildController.stopFromMenu();
			rebuildWidgets();
		}).bounds(bottomX(1), bottomY(), bottomW(), 20).build();
		stop.active = BuildController.state() != BuildController.State.IDLE;
		addRenderableWidget(stop);
		addRenderableWidget(Button.builder(Component.literal("Materials"), btn -> minecraft.setScreen(new MaterialsScreen(this))).bounds(bottomX(2), bottomY(), bottomW(), 20)
				.build());
		addRenderableWidget(Button.builder(Component.literal("Close"), btn -> onClose()).bounds(bottomX(3), bottomY(), bottomW(), 20).build());
	}

	// ================================================================== survival tab

	/** Builds the survival tab. Most buttons need base bounds first. */
	/** The Project tab (the old Survival tab): the base, its chests and workstations, and project mode. */
	private void initProject() {
		boolean busy = SurvivalController.isRunning() || BuildController.isRunning() || ProjectController.isRunning();
		boolean bounds = BaseData.hasBounds();
		int wL = colLW, colW = colRW;

		// --- Base area ---
		Button setBounds = Button.builder(Component.literal(BaseMarker.isActive(BaseMarker.Target.BASE) ? "Cancel marking" : bounds ? "Set bounds again" : "Set bounds of base"),
				btn -> {
					if (BaseMarker.isActive()) {
						BaseMarker.cancel();
						rebuildWidgets();
					} else {
						BaseMarker.start();
						onClose(); // go walk the corners
					}
				}).bounds(colL, vy(64), wL, bh()).tooltip(Tooltip.create(Component.literal(
						"Walk to one corner of your base and press B, then walk to the opposite corner and press B again.\nThe base is the 3D box between them: from the floor under the lower corner to head height above the higher one,\nso stand on the top floor for the second corner if your base has several. The survival bot stays inside it wherever it can, and treats every chest in it as yours."))).build();
		addRenderableWidget(setBounds);
		int halfL = (wL - 8) / 3; // three buttons in this row: Outline, Edit…, Clear
		Button showBounds = Button.builder(Component.literal((BotConfig.showBaseBounds ? "Outline ON" : "Outline OFF")), btn -> {
			BotConfig.showBaseBounds = !BotConfig.showBaseBounds;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colL, vy(85), halfL, bh()).tooltip(Tooltip.create(Component.literal(
				"ON: the green outline of the base stays visible in the world all the time.\nOFF: it only shows while this tab is open or a survival task is running."))).build();
		showBounds.active = bounds;
		addRenderableWidget(showBounds);
		Button editBounds = Button.builder(Component.literal("Edit…"), btn -> minecraft.setScreen(new BaseBoundsScreen(this))).bounds(colL + halfL + 4, vy(85), halfL, bh())
				.tooltip(Tooltip.create(Component.literal("Type the X, Y and Z of each corner (fine adjustments after marking them by walking)."))).build();
		editBounds.active = bounds;
		addRenderableWidget(editBounds);
		Button clearBounds = Button.builder(Component.literal("Clear"), btn -> {
			BaseData.clearBounds();
			status = "Base area cleared (base chests are kept).";
			rebuildWidgets();
		}).bounds(colL + 2 * (halfL + 4), vy(85), wL - 2 * (halfL + 4), bh()).build();
		clearBounds.active = bounds;
		addRenderableWidget(clearBounds);

		// --- Base chests ---
		Button selectAll = Button.builder(Component.literal("Select all chests in base"), btn -> {
			BaseData.ScanResult r = BaseData.addAllChestsInBounds();
			String msg = r.added() > 0 ? "Added " + r.added() + " chest" + (r.added() == 1 ? "" : "s") + "." : "No new chests found.";
			if (r.alreadyKnown() > 0)
				msg += " " + r.alreadyKnown() + " already listed.";
			if (r.unloadedChunks() > 0)
				msg += " " + r.unloadedChunks() + " chunk" + (r.unloadedChunks() == 1 ? " isn't" : "s aren't") + " loaded; walk closer and try again.";
			status = msg;
			rebuildWidgets();
		}).bounds(colL, vy(124), wL, bh()).tooltip(Tooltip.create(Component.literal(
				"Adds every chest and barrel inside the base area (in loaded chunks) as a base chest. Base chests get a blue outline."))).build();
		selectAll.active = bounds;
		addRenderableWidget(selectAll);
		boolean selecting = ChestSelector.isActive(ChestSelector.Target.BASE);
		Button punch = Button.builder(Component.literal(selecting ? "Stop selecting chests" : "Set inventory of base"), btn -> {
			ChestSelector.setActive(ChestSelector.Target.BASE, !selecting);
			if (!selecting)
				onClose(); // go punch some chests
			else
				rebuildWidgets();
		}).bounds(colL, vy(145), wL, bh()).tooltip(Tooltip.create(Component.literal(
				"Pick the base chests yourself: walk around and punch chests or barrels inside the base to add them (punch again to remove).\nPress B when you're done."))).build();
		punch.active = bounds;
		addRenderableWidget(punch);
		int half = (wL - 4) / 2;
		Button forget = Button.builder(Component.literal("Forget chests"), btn -> {
			BaseData.clearChests();
			status = "Base chest list cleared.";
			rebuildWidgets();
		}).bounds(colL, vy(166), half, bh()).build();
		forget.active = BaseData.chestCount() > 0 && !SurvivalController.isRunning();
		addRenderableWidget(forget);
		addRenderableWidget(Button.builder(Component.literal("Base inventory"), btn -> minecraft.setScreen(new BaseInventoryScreen(this)))
				.bounds(colL + half + 4, vy(166), wL - half - 4, bh()).build());
		Button check = Button.builder(Component.literal(BaseData.unscannedCount() > 0 ? "Check new chests (" + BaseData.unscannedCount() + ")" : "Check all chests again"), btn -> {
			SurvivalController.checkBaseChests(BaseData.unscannedCount() > 0);
			if (SurvivalController.isRunning())
				onClose();
			else
				rebuildWidgets();
		}).bounds(colL, vy(187), wL, bh()).tooltip(Tooltip.create(Component.literal(
				"The bot walks to each base chest, opens it and notes what's inside, so later tasks know what you have.\nChests you open yourself are noted automatically too."))).build();
		check.active = !busy && BaseData.chestCount() > 0;
		addRenderableWidget(check);

		// --- Workstations (right column) ---
		int halfR = (colW - 4) / 2;
		Button findStations = Button.builder(Component.literal("Find all"), btn -> {
			BaseData.ScanResult r = BaseData.addAllStationsInBounds();
			if (r.unloadedChunks() < 0) {
				status = "The base area is too big to search; select workstations by punching them instead.";
			} else {
				String msg = r.added() > 0 ? "Found " + r.added() + " new workstation" + (r.added() == 1 ? "" : "s") + ": " + BaseData.stationSummary() + "."
						: "No new workstations found.";
				if (r.unloadedChunks() > 0)
					msg += " " + r.unloadedChunks() + " chunk" + (r.unloadedChunks() == 1 ? " isn't" : "s aren't") + " loaded.";
				status = msg;
			}
			rebuildWidgets();
		}).bounds(colR, vy(42), halfR, bh()).tooltip(Tooltip.create(Component.literal(
				"Finds every furnace, blast furnace, smoker, crafting table, stonecutter, smithing table and anvil inside the base area. They get a purple outline."))).build();
		findStations.active = bounds;
		addRenderableWidget(findStations);
		boolean pickingStations = ChestSelector.isActive(ChestSelector.Target.STATIONS);
		Button pickStations = Button.builder(Component.literal(pickingStations ? "Done" : "Select"), btn -> {
			ChestSelector.setActive(ChestSelector.Target.STATIONS, !pickingStations);
			if (!pickingStations)
				onClose();
			else
				rebuildWidgets();
		}).bounds(colR + halfR + 4, vy(42), colW - halfR - 4, bh()).tooltip(Tooltip.create(Component.literal(
				"Pick workstations yourself: punch furnaces, crafting tables and the like inside the base to add or remove them. Press B when done."))).build();
		pickStations.active = bounds;
		addRenderableWidget(pickStations);
		Button forgetStations = Button.builder(Component.literal("Forget all"), btn -> {
			BaseData.clearStations();
			status = "Workstation list cleared.";
			rebuildWidgets();
		}).bounds(colR, vy(63), halfR, bh()).build();
		forgetStations.active = BaseData.stationCount() > 0 && !SurvivalController.isRunning();
		addRenderableWidget(forgetStations);
		Button showStations = Button.builder(Component.literal(BotConfig.showStations ? "Outline ON" : "Outline OFF"), btn -> {
			BotConfig.showStations = !BotConfig.showStations;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colR + halfR + 4, vy(63), colW - halfR - 4, bh()).tooltip(Tooltip.create(Component.literal(
				"ON: the purple outlines of the workstations stay visible in the world all the time.\nOFF: they only show while this tab is open or a survival task is running."))).build();
		showStations.active = BaseData.stationCount() > 0;
		addRenderableWidget(showStations);

		// --- Quick options ---
		String mobs = switch (BotConfig.defenseMode) {
			case "flee" -> "Run away";
			case "off" -> "Ignore";
			default -> "Fight or flee";
		};
		addRenderableWidget(Button.builder(Component.literal("Mobs: " + mobs), btn -> {
			BotConfig.defenseMode = cycle(BotConfig.defenseMode, new String[] { "fight", "flee", "off" }, 1);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colR, vy(166), colW, bh()).tooltip(Tooltip.create(Component.literal(
				"Fight or flee: fights when it can win, runs (towards the base) when outnumbered or hurt, and digs in if it can't get away.\nRun away: never fights. Ignore: does nothing about mobs."))).build());
		addRenderableWidget(Button.builder(Component.literal("All options…"), btn -> switchTo(Tab.OPTIONS)).bounds(colR, vy(187), colW, bh()).build());

		// --- Bottom row ---
		Button stop = Button.builder(Component.literal("Stop task"), btn -> {
			SurvivalController.stop();
			rebuildWidgets();
		}).bounds(bottomX(0), bottomY(), bottomW(), 20).build();
		stop.active = SurvivalController.isRunning();
		addRenderableWidget(stop);
		addRenderableWidget(Button.builder(Component.literal(ProjectController.showSidebar() ? "Project (" + ProjectController.state().label.toLowerCase() + ")…" : "Project mode…"),
				btn -> minecraft.setScreen(new ProjectScreen(this))).bounds(bottomX(1), bottomY(), bottomW() * 2 + 6, 20).tooltip(Tooltip.create(Component.literal(
						"Project mode: pick a schematic, set the base, and the bot plays survival by itself until it's built: gathering, farming, smelting, crafting tools and armor, lighting the base, defending itself."))).build());
		addRenderableWidget(Button.builder(Component.literal("Close"), btn -> onClose()).bounds(bottomX(3), bottomY(), bottomW(), 20).build());
	}

	/**
	 * The Survival tab: open-ended work out in the world (chopping trees, mining, gathering), food (farming,
	 * hunting) and the base workstations (smelting, crafting). Each opens its own setup screen with a Start button.
	 */
	private void initSurvival() {
		int wL = colLW, colW = colRW;
		int halfR = (colW - 4) / 2;
		boolean free = !SurvivalController.isRunning() && !BuildController.isRunning() && !ProjectController.isRunning();

		addRenderableWidget(Button.builder(Component.literal("Chop trees…"), btn -> minecraft.setScreen(new OutdoorScreen(this, OutdoorJob.Kind.TREES)))
				.bounds(colL, vy(42), wL, bh()).tooltip(Tooltip.create(Component.literal(
						"Chop down a tree farm or a forest around you: whole trunks, logs, saplings and apples picked up, saplings planted back, the wood taken to the base chests. Until you stop it, or a set amount.")))
				.build());
		addRenderableWidget(Button.builder(Component.literal("Mine…"), btn -> minecraft.setScreen(new MineScreen(this))).bounds(colL, vy(63), wL, bh())
				.tooltip(Tooltip.create(Component.literal(
						"Set where your mine starts and what to look for; the bot gets supplies from the base chests, digs down and strip-mines or tunnels, then brings it all home (once, or trip after trip).")))
				.build());
		addRenderableWidget(Button.builder(Component.literal("Gather…"), btn -> minecraft.setScreen(new OutdoorScreen(this, OutdoorJob.Kind.GATHER)))
				.bounds(colL, vy(84), wL, bh()).tooltip(Tooltip.create(Component.literal(
						"Collect sand, gravel, flint, clay, dirt, pumpkins, sugar cane and the like from the surface around you.")))
				.build());

		addRenderableWidget(Button.builder(Component.literal("Farm…"), btn -> minecraft.setScreen(new FarmScreen(this))).bounds(colL, vy(124), wL, bh())
				.tooltip(Tooltip.create(Component.literal(
						"Find or mark your farms, then harvest what's ripe, replant the same crop in every spot, and put the harvest in the base chests (once, or every few minutes).")))
				.build());
		// (user, 24 Oct 20:18: "the hunt button needs a COMPLETE revamp into the husbandry button")
		addRenderableWidget(Button.builder(Component.literal("Husbandry…"), btn -> minecraft.setScreen(new HusbandryScreen(this)))
				.bounds(colL, vy(145), wL, bh()).tooltip(Tooltip.create(Component.literal(
						"Look after the animals in your pens by your rules: breed them up to a number, cull the extras for meat (never below a number you set), shear sheep, milk cows, pick up eggs, close the gates behind it. Wild animals only if you allow it.")))
				.build());

		// (user, 24 Oct 20:54: "fight for me ... kills the mobs that are currently around attacking the player ... then
		// another thing that says hunt hostile mobs")
		int halfL = (wL - 4) / 2;
		Button guard = Button.builder(Component.literal("Fight for me"), btn -> {
			String err = SurvivalController.fightMobs(false);
			if (err != null) {
				status = err;
				rebuildWidgets();
			} else
				onClose();
		}).bounds(colL, vy(185), halfL, bh()).tooltip(Tooltip.create(Component.literal(
				"Kill the mobs that are coming at you right now (with a sword and shield if you carry them), without going looking for more. Stops once nothing has come at you for 3 seconds.")))
				.build();
		guard.active = free;
		addRenderableWidget(guard);
		String huntLabel = font.width("Hunt hostile mobs") <= wL - halfL - 10 ? "Hunt hostile mobs" : "Hunt mobs";
		Button huntMobs = Button.builder(Component.literal(huntLabel), btn -> {
			String err = SurvivalController.fightMobs(true);
			if (err != null) {
				status = err;
				rebuildWidgets();
			} else
				onClose();
		}).bounds(colL + halfL + 4, vy(185), wL - halfL - 4, bh()).tooltip(Tooltip.create(Component.literal(
				"Hunt hostile mobs: seek out zombies, skeletons, spiders, creepers, slimes and the like within " + MobHuntJob.RADIUS
						+ " blocks of where you stand, kill them and pick up what they drop. Leaves endermen, piglins and other neutral mobs alone. Rests when hurt. Until you press N.")))
				.build();
		huntMobs.active = free;
		addRenderableWidget(huntMobs);

		Button smelt = Button.builder(Component.literal("Smelt…"), btn -> minecraft.setScreen(new SmeltScreen(this))).bounds(colR, vy(42), halfR, bh()).tooltip(
				Tooltip.create(Component.literal("Smelt ores, food, sand and more with your furnaces, using items and fuel from the base chests."))).build();
		smelt.active = BaseData.stationCount() > 0;
		addRenderableWidget(smelt);
		addRenderableWidget(Button.builder(Component.literal("Craft…"), btn -> minecraft.setScreen(new CraftScreen(this)))
				.bounds(colR + halfR + 4, vy(42), colW - halfR - 4, bh()).tooltip(Tooltip.create(Component.literal(
						"Craft anything in your recipe book from what's in the base chests, including the steps in between (logs → planks → sticks)."))).build());

		String mobs = switch (BotConfig.defenseMode) {
			case "flee" -> "Run away";
			case "off" -> "Ignore";
			default -> "Fight or flee";
		};
		addRenderableWidget(Button.builder(Component.literal("Mobs: " + mobs), btn -> {
			BotConfig.defenseMode = cycle(BotConfig.defenseMode, new String[] { "fight", "flee", "off" }, 1);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(colR, vy(84), colW, bh()).tooltip(Tooltip.create(Component.literal(
				"Fight or flee: fights when it can win, runs (towards the base) when outnumbered or hurt, and digs in if it can't get away.\nRun away: never fights. Ignore: does nothing about mobs."))).build());

		Button stop = Button.builder(Component.literal("Stop task"), btn -> {
			SurvivalController.stop();
			rebuildWidgets();
		}).bounds(bottomX(0), bottomY(), bottomW(), 20).build();
		stop.active = SurvivalController.isRunning();
		addRenderableWidget(stop);
		Button base = Button.builder(Component.literal("Set up the base…"), btn -> switchTo(Tab.PROJECT)).bounds(bottomX(1), bottomY(), bottomW() * 2 + 6, 20)
				.tooltip(Tooltip.create(Component.literal("The base area, its chests and workstations (Project tab): where the haul goes and what Smelt and Craft use.")))
				.build();
		addRenderableWidget(base);
		addRenderableWidget(Button.builder(Component.literal("Close"), btn -> onClose()).bounds(bottomX(3), bottomY(), bottomW(), 20).build());
		if (!free && !SurvivalController.isRunning())
			status = ProjectController.isRunning() ? "Project mode is running; these tasks wait until it's stopped." : "A construction build is running; these tasks wait until it's stopped.";
	}

	/** The camera comfort toggle (Still / Follow smoothly / Snap). */
	private void addCameraButton(int x, int y, int w) {
		addRenderableWidget(Button.builder(Component.literal("Camera: " + BotConfig.cameraLabel()), btn -> {
			BotConfig.cycleCamera(1);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x, y, w, bh()).tooltip(Tooltip.create(Component.literal(
				"Still: your screen stays calm while Baritone walks and builds. The server still sees the bot looking at every block it places;\nonly your own view doesn't turn. Follow smoothly: your view turns with the bot, eased. Snap: the view jumps straight to each target\n(abrupt). Takes effect on the next start."))).build());
	}

	// ================================================================== drawing

	@Override
	public void removed() {
		if (list != null)
			savedScroll = list.scroll();
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, GOLD);
		g.fill(left + 6, top + 24, left + panelW - 6, top + 25, 0xFF3A3A3A);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		String title = "MINESTRUCTOR";
		g.text(font, title, left + panelW - 10 - font.width(title), top + 4, GOLD, false);
		String st = Guardian.active() ? "Defending" : ProjectController.showSidebar() ? "Project: " + ProjectController.state().label : tab == Tab.CONSTRUCTION ? BuildController.state().label
				: tab == Tab.SURVIVAL || tab == Tab.PROJECT ? SurvivalController.state().label : "Settings";
		st = clip(st, Math.max(20, left + panelW - 10 - (tabX(Tab.OPTIONS) + TAB_W + 6))); // Four tabs, less room
		g.text(font, st, left + panelW - 10 - font.width(st), top + 14, 0xFFB0B0B0, false);

		switch (tab) {
			case CONSTRUCTION -> drawConstruction(g, mouseX, mouseY);
			case PROJECT -> drawProject(g);
			case SURVIVAL -> drawSurvival(g);
			case OPTIONS -> drawOptions(g, mouseX, mouseY);
		}

		if (!status.isEmpty()) {
			String s = font.width(status) > panelW - 20 ? font.plainSubstrByWidth(status, panelW - 30) + "…" : status;
			g.text(font, s, left + 10, top + panelH - 42, 0xFFE8D27A, false);
		}
		super.extractRenderState(g, mouseX, mouseY, a);

		// Underline the open tab.
		int tx = tabX(tab);
		g.fill(tx, top + 23, tx + tabW(tab), top + 25, GOLD);
	}

	/** Section labels for the construction tab. */
	private void drawConstruction(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		g.text(font, "Placement to build" + (BuildController.isRunning() ? " (locked)" : ""), colL, vy(42) - 12, 0xFFFFFFFF, false);
		drawPlacementList(g, mouseX, mouseY);
		g.text(font, "Mode", colR, vy(42) - 12, 0xFFFFFFFF, false);
		String storage = "Storage chests: " + StorageChests.count() + (BotConfig.constructionUsesBase ? " + " + BaseData.chestCount() + " base" : "");
		g.text(font, clip(storage, colRW), colR, vy(76) - 12, 0xFFFFFFFF, false);
		g.text(font, "Options", colR, vy(131) - 11, 0xFFFFFFFF, false);
	}

	/** Section labels and base info for the survival tab. */
	private void drawProject(GuiGraphicsExtractor g) {
		g.text(font, "Base area", colL, vy(30), 0xFFFFFFFF, false);
		if (BaseData.hasBounds()) {
			g.text(font, clip(BaseData.sizeText(), colLW), colL, vy(42), 0xFF7FD67F, false);
			g.text(font, clip(BaseData.boundsText(), colLW), colL, vy(42) + 10, 0xFF8A8A8A, false);
		} else if (BaseMarker.isActive(BaseMarker.Target.BASE)) {
			g.text(font, "Marking corners…", colL, vy(42), 0xFFFFD84A, false);
		} else {
			g.text(font, "Not set yet. Start here:", colL, vy(42), 0xFFE8D27A, false);
			g.text(font, "walk the two corners.", colL, vy(42) + 10, 0xFF8A8A8A, false);
		}
		int n = BaseData.chestCount();
		String chests = "Base chests: " + n + (n > 0 ? " (" + BaseData.scannedCount() + " checked)" : "");
		g.text(font, clip(chests, colLW), colL, vy(124) - 12, BaseData.hasBounds() ? 0xFFFFFFFF : 0xFF707070, false);
		g.text(font, clip("Workstations: " + BaseData.stationCount(), colRW), colR, vy(42) - 12, BaseData.hasBounds() ? 0xFFFFFFFF : 0xFF707070, false);
		g.text(font, clip("Mining, chopping, farming and hunting: Survival tab", colRW), colR, vy(100), 0xFF8A8A8A, false);
		g.text(font, "Options", colR, vy(166) - 12, 0xFFFFFFFF, false);
	}

	/** The Survival tab's headings, what's set up, and what the bot is doing now. */
	private void drawSurvival(GuiGraphicsExtractor g) {
		g.text(font, "Out in the world", colL, vy(42) - 12, 0xFFFFFFFF, false);
		g.text(font, "Food", colL, vy(124) - 12, 0xFFFFFFFF, false);
		g.text(font, "Mobs", colL, vy(185) - 12, 0xFFFFFFFF, false);
		String farms = BaseData.farms().size() + " farm" + (BaseData.farms().size() == 1 ? "" : "s");
		g.text(font, clip(farms, colLW - font.width("Food") - 8), colL + font.width("Food") + 8, vy(124) - 12, 0xFF8A8A8A, false);
		g.text(font, "At the base", colR, vy(42) - 12, 0xFFFFFFFF, false);
		if (BaseData.stationCount() == 0)
			g.text(font, clip("Smelt needs workstations (Project tab)", colRW), colR, vy(63), 0xFF8A8A8A, false);
		g.text(font, "Now", colR, vy(108), 0xFFFFFFFF, false);
		int y = vy(108) + 12;
		String now = SurvivalController.isRunning() || SurvivalController.showSidebar() ? SurvivalController.activity() : "Nothing. Pick a task on the left.";
		for (String line : wrapText(now, colRW)) {
			if (y > bottomY() - 30)
				break;
			g.text(font, line, colR, y, SurvivalController.isRunning() ? 0xFF7FD67F : 0xFF8A8A8A, false);
			y += 11;
		}
		int chests = BaseData.chestCount();
		g.text(font, clip(chests > 0 ? chests + " base chest" + (chests == 1 ? "" : "s") + " to unload into" : "No base chests yet (Project tab)", colRW), colR,
				bottomY() - 24, chests > 0 ? 0xFF8A8A8A : 0xFFE8D27A, false);
	}

	/** Word-wraps {@code s} to {@code width} pixels. */
	private List<String> wrapText(String s, int width) {
		List<String> out = new java.util.ArrayList<>();
		StringBuilder line = new StringBuilder();
		for (String word : s.split(" ")) {
			String next = line.isEmpty() ? word : line + " " + word;
			if (font.width(next) > width && !line.isEmpty()) {
				out.add(line.toString());
				line = new StringBuilder(word);
			} else
				line = new StringBuilder(next);
		}
		if (!line.isEmpty())
			out.add(line.toString());
		return out;
	}

	/** Placements whose build-history drop-down is open (by build key). */
	private static final java.util.Set<String> expanded = new java.util.HashSet<>();
	/** Width of the drop-down arrow's click area at the right of a placement row. */
	private static final int ARROW_W = 16;

	/**
	 * The list's rows: each placement is one row, followed by its history (two lines per row) when its drop-down is
	 * open. {@code {placement index, -1}} is a placement, {@code {placement index, k}} its history lines 2k and 2k+1.
	 */
	private List<int[]> listRows(List<SchematicPlacement> all) {
		List<int[]> rows = new java.util.ArrayList<>();
		for (int i = 0; i < all.size(); i++) {
			rows.add(new int[] { i, -1 });
			String key = BuildController.buildKey(all.get(i));
			BuildHistory.Entry e = expanded.contains(key) ? BuildHistory.get(key) : null;
			if (e != null) {
				int n = BuildHistory.lines(e).size();
				for (int k = 0; k < (n + 1) / 2; k++)
					rows.add(new int[] { i, k });
			}
		}
		return rows;
	}

	/** The scrollable placement list (name + origin; the chosen one highlighted; A history drop-down each). */
	private void drawPlacementList(GuiGraphicsExtractor g, int mouseX, int mouseY) {
		ScrollArea l = list;
		if (l == null)
			return;
		List<SchematicPlacement> all = BuildController.placements();
		List<int[]> rows = listRows(all);
		l.setRows(rows.size());
		g.fill(l.x, l.y, l.x + l.w, l.y + l.h, 0x60000000);
		if (all.isEmpty()) {
			g.text(font, "No placements loaded.", l.x + 4, l.y + 6, 0xFFE0A0A0, false);
			g.text(font, "Load a schematic with", l.x + 4, l.y + 20, 0xFFA8A8A8, false);
			g.text(font, "Litematica (M), then", l.x + 4, l.y + 32, 0xFFA8A8A8, false);
			g.text(font, "reopen this menu.", l.x + 4, l.y + 44, 0xFFA8A8A8, false);
			l.drawFrameAndBar(g);
			return;
		}
		SchematicPlacement choice = BuildController.choice();
		boolean locked = BuildController.isRunning();
		int hovered = l.rowAt(mouseX, mouseY);
		int cw = l.contentWidth();
		l.enableClip(g);
		for (int r = 0; r < rows.size(); r++) {
			int ry = l.rowY(r);
			if (ry + ROW_H < l.y || ry > l.y + l.h)
				continue;
			SchematicPlacement p = all.get(rows.get(r)[0]);
			int detail = rows.get(r)[1];
			String key = BuildController.buildKey(p);
			BuildHistory.Entry e = BuildHistory.get(key);
			if (detail >= 0) {
				// History lines, two to a row, indented under their placement.
				g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x40000000);
				List<String> lines = e != null ? BuildHistory.lines(e) : List.of();
				for (int j = 0; j < 2; j++) {
					int li = detail * 2 + j;
					if (li < lines.size())
						g.text(font, clip(lines.get(li), cw - 16), l.x + 12, ry + 2 + j * 10, li == 0 && e != null && e.finished > 0 ? 0xFF7FD67F : 0xFFB8B8B8, false);
				}
				continue;
			}
			boolean selected = p == choice;
			boolean onArrow = e != null && r == hovered && mouseX >= l.x + cw - ARROW_W;
			if (selected)
				g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x60E8B04A);
			else if (r == hovered && !locked && !onArrow)
				g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x30FFFFFF);
			BlockPos o = p.getOrigin();
			int textW = cw - 6 - (e != null ? ARROW_W : 0);
			String name = (selected ? "▶ " : "") + p.getName();
			g.text(font, clip(name, textW), l.x + 4, ry + 2, selected ? 0xFFFFE0A0 : 0xFFFFFFFF, false);
			String sub = o.getX() + " " + o.getY() + " " + o.getZ() + (p.isEnabled() ? "" : "  (disabled)")
					+ (e != null ? (e.finished > 0 ? "  ✔ built" : "  started") : "");
			g.text(font, clip(sub, textW), l.x + 4, ry + 12, 0xFF8A8A8A, false);
			if (e != null) {
				if (onArrow)
					g.fill(l.x + cw - ARROW_W, ry, l.x + cw, ry + ROW_H, 0x40FFFFFF);
				g.text(font, expanded.contains(key) ? "▼" : "◀", l.x + cw - ARROW_W + 4, ry + 7, 0xFFE8B04A, false);
			}
		}
		l.disableClip(g);
		l.drawFrameAndBar(g);
	}

	// ================================================================== input

	/**
	 * (feature request: "B opens the construction menu, can we also have B close it"): the menu key (B unless
	 * changed in Controls) closes the menu too. The menu has no text boxes, so the key never needs to be typed here.
	 */
	@Override
	public boolean keyPressed(net.travelboy.minestructor.compat.KeyEvent event) {
		if (MinestructorClient.KEY_MENU.matches(event.key(), event.scancode())) {
			onClose();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		if (list != null && list.mouseScrolled(x, y, scrollY))
			return true;
		if (optList != null && optList.mouseScrolled(x, y, scrollY))
			return true;
		return super.mouseScrolled(x, y, scrollX, scrollY);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (optList != null) {
			if (optList.mouseClicked(event.x(), event.y()))
				return true;
			int row = optList.rowAt(event.x(), event.y());
			if (row >= 0 && row < opts.size() && !opts.get(row).header()) {
				opts.get(row).change().accept(event.button() == 1 ? -1 : 1);
				BotConfig.save();
				status = "";
				return true;
			}
		}
		if (list != null) {
			if (list.mouseClicked(event.x(), event.y()))
				return true;
			int row = list.rowAt(event.x(), event.y());
			List<SchematicPlacement> all = BuildController.placements();
			List<int[]> rows = listRows(all);
			if (row >= 0 && row < rows.size() && rows.get(row)[0] < all.size()) {
				SchematicPlacement p = all.get(rows.get(row)[0]);
				String key = BuildController.buildKey(p);
				boolean hasHistory = BuildHistory.get(key) != null;
				// The arrow (or a history line) opens and closes the drop-down; the rest of the row selects.
				if (hasHistory && (rows.get(row)[1] >= 0 || event.x() >= list.x + list.contentWidth() - ARROW_W)) {
					if (!expanded.remove(key))
						expanded.add(key);
					return true;
				}
				if (rows.get(row)[1] < 0 && !BuildController.isRunning()) {
					BuildController.choose(p);
					status = "Selected \"" + p.getName() + "\".";
					rebuildWidgets();
					return true;
				}
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		if (list != null && list.mouseDragged(event.y()))
			return true;
		if (optList != null && optList.mouseDragged(event.y()))
			return true;
		return super.mouseDragged(event, dx, dy);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		if (list != null)
			list.mouseReleased();
		if (optList != null)
			optList.mouseReleased();
		return super.mouseReleased(event);
	}

	@Override
	public boolean isPauseScreen() {
		return false; // the bot keeps working while the menu is open
	}

	/** Shortens text with "…" to fit a pixel width. */
	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	private static String onOff(boolean b) {
		return b ? "ON" : "OFF";
	}
}
