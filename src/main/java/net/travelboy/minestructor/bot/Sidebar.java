package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.Item;

import java.util.List;
import java.util.Map;

/**
 * The progress sidebar drawn at the top-left of the screen while the bot works (a NeoForge GUI
 * layer registered in {@link MinestructorClient}).
 * <p>
 * Construction panel: state, placement name, mode, progress bar, current activity (up to 3
 * wrapped lines), elapsed time / rate / ETA, the top 5 materials still needed (short ones in red),
 * storage chests and trips, scaffolding, food. Survival panel: task state, base size, current
 * activity, base chest stats, food. Project panel (wins over the others while project mode is
 * working or paused, since it drives the build too): state, project name, schematic progress, goal,
 * activity, time, the "needs you" items, food.
 * <p>
 * Deliberately static: no animation, blinking or flashing colours (seizure-safety requirement).
 * Hidden when {@link BotConfig#showHud} is off or the GUI is hidden (F1). The height is computed
 * first so the translucent background is drawn once behind everything.
 */
public final class Sidebar {
	/** Panel width, padding and colour palette (ARGB). */
	private static final int WIDTH = 190;
	private static final int PAD = 5;
	private static final int BG = 0xA0101010;
	private static final int TITLE = 0xFFE8B04A;
	private static final int WHITE = 0xFFFFFFFF;
	private static final int GRAY = 0xFFA8A8A8;
	private static final int DIM = 0xFF707070;
	private static final int GREEN = 0xFF7FD67F;
	private static final int YELLOW = 0xFFE8D27A;
	private static final int RED = 0xFFE07070;
	private static final int BAR_BG = 0xFF303030;
	private static final int BAR_FG = 0xFF5FB85F;
	/**
	 * (test feedback: "the Now: line is too long to fully display and I can't see what it says"):
	 * the activity used to be cut at 3 lines. Now it wraps onto as many lines as it needs (up to this
	 * safety cap), and so do the project panel's Goal and Needs-you lines; the panel grows to fit.
	 */
	private static final int MAX_LINES = 12;

	private Sidebar() {
	}

	/** GUI layer callback: draws the construction panel, or the survival panel, or nothing. */
	public static void render(GuiGraphicsExtractor g, DeltaTracker delta) {
		Minecraft mc = Minecraft.getInstance();
		if (!BotConfig.showHud || mc.options.hideGui || mc.player == null)
			return;
		if (ProjectController.showSidebar()) {
			renderProject(g, mc); // project mode drives the build too, so its panel wins
			return;
		}
		if (!BuildController.showSidebar()) {
			if (SurvivalController.showSidebar())
				renderSurvival(g, mc);
			return;
		}
		Font font = mc.font;
		int lh = font.lineHeight + 2;
		int x = PAD + 2;
		int inner = WIDTH - PAD * 2;
		int y = PAD + 2;

		// Work out the height first so the background can be drawn behind everything.
		MaterialReport r = BuildController.report();
		List<FormattedCharSequence> activity = font.split(Component.literal(BuildController.activity()), inner - 26);
		int activityLines = Math.min(MAX_LINES, activity.size()); // The whole line, wrapped
		int materialLines = r == null ? 0 : Math.min(5, r.needed().size());
		int lines = 2 + 1 + 1 + activityLines + 1 + 1 + (materialLines > 0 ? 1 + materialLines : 1) + 3 + 2; // Two key-hint lines
		int height = lines * lh + 10 + PAD;
		g.fill(PAD - 1, PAD - 1, PAD + WIDTH, PAD + height, BG);

		// Title and state.
		BuildController.State state = BuildController.state();
		g.text(font, "MINESTRUCTOR", x, y, TITLE, false);
		String stateLabel = state.label;
		g.text(font, stateLabel, x + inner - font.width(stateLabel), y, stateColor(state), false);
		y += lh;

		// What's being built.
		String name = r != null ? r.placementName() : "?";
		g.text(font, clip(font, "Building: " + name, inner), x, y, WHITE, false);
		y += lh;
		g.text(font, "Mode: " + (BuildController.creativeMode() ? "Creative" : "Survival"), x, y, GRAY, false);
		y += lh;

		// Progress bar.
		int total = r != null ? r.totalBlocks() : 0;
		int done = r != null ? r.placedCorrectly() : 0;
		float frac = total == 0 ? 0f : Math.min(1f, done / (float) total);
		int barW = inner;
		g.fill(x, y, x + barW, y + 9, BAR_BG);
		g.fill(x, y, x + (int) (barW * frac), y + 9, BAR_FG);
		String pct = (int) Math.floor(frac * 100) + "%  " + done + "/" + total;
		g.text(font, pct, x + (barW - font.width(pct)) / 2, y + 1, WHITE, false);
		y += 9 + 4;

		// What it's doing right now.
		g.text(font, "Now:", x, y, GRAY, false);
		for (int i = 0; i < activityLines; i++)
			g.text(font, activity.get(i), x + 26, y + i * lh, WHITE, false);
		y += activityLines * lh;

		// Time, speed, estimate.
		long eta = BuildController.etaSeconds();
		double rate = BuildController.blocksPerMinute();
		String time = "Time " + clock(BuildController.elapsedMillis() / 1000) + (rate > 0 ? "  " + (int) Math.round(rate) + "/min" : "") + (eta >= 0 ? "  ETA " + clock(eta) : "");
		g.text(font, clip(font, time, inner), x, y, GRAY, false);
		y += lh + 2;

		// Materials still needed.
		if (r != null && materialLines > 0) {
			g.text(font, BuildController.creativeMode() ? "Materials (from creative menu):" : "Materials still needed:", x, y, GRAY, false);
			y += lh;
			int shown = 0;
			for (Map.Entry<Item, Integer> e : r.needed().entrySet()) {
				if (shown++ >= materialLines)
					break;
				int missing = BuildController.creativeMode() ? 0 : r.missing().getOrDefault(e.getKey(), 0);
				String label = clip(font, MaterialReport.itemName(e.getKey()), inner - 70);
				g.text(font, label, x + 4, y, missing > 0 ? RED : WHITE, false);
				String count = e.getValue() + (missing > 0 ? " (short " + missing + ")" : "");
				g.text(font, count, x + inner - font.width(count), y, missing > 0 ? RED : GRAY, false);
				y += lh;
			}
		} else {
			g.text(font, "No materials needed.", x, y, GRAY, false);
			y += lh;
		}

		// Storage and scaffolding.
		y += 2;
		int storage = ConstructionStorage.count();
		g.text(font, "Storage: " + storage + " chest" + (storage == 1 ? "" : "s") + ", " + RestockTrip.tripCount() + " trip"
				+ (RestockTrip.tripCount() == 1 ? "" : "s"), x, y, GRAY, false);
		y += lh;
		String dirt = BuildController.creativeMode() ? "unlimited" : String.valueOf(Scaffold.inInventory(mc.player));
		g.text(font, "Scaffold: " + dirt + " dirt, " + Scaffold.trackedCount() + " placed" + (BuildController.hasAccessStairs() ? ", stairs built" : ""), x, y, GRAY,
				false);
		y += lh;
		int foodLevel = mc.player.getFoodData().getFoodLevel();
		int foodItems = FoodManager.foodCount(mc.player);
		boolean creativeFood = mc.player.getAbilities().instabuild;
		String food = creativeFood ? "Food: not needed (creative)" : "Food: " + foodLevel + "/20, " + foodItems + " to eat";
		int foodColor = creativeFood ? GRAY : (foodLevel <= FoodManager.STARVING || foodItems == 0 ? RED : foodLevel <= BotConfig.eatAt ? YELLOW : GRAY);
		g.text(font, food, x, y, foodColor, false);
		y += lh + 2;

		drawHints(g, font, x, y, inner, lh);
	}

	/** The sidebar while a survival task runs: task, what it's doing, base and food. */
	private static void renderSurvival(GuiGraphicsExtractor g, Minecraft mc) {
		Font font = mc.font;
		int lh = font.lineHeight + 2;
		int x = PAD + 2;
		int inner = WIDTH - PAD * 2;
		int y = PAD + 2;
		List<FormattedCharSequence> activity = font.split(Component.literal(SurvivalController.activity()), inner - 26);
		int activityLines = Math.min(MAX_LINES, activity.size()); // The whole line, wrapped
		int lines = 1 + 1 + activityLines + 1 + 3 + 2; // Two key-hint lines
		int height = lines * lh + 8 + PAD;
		g.fill(PAD - 1, PAD - 1, PAD + WIDTH, PAD + height, BG);

		SurvivalController.State state = SurvivalController.state();
		g.text(font, "MINESTRUCTOR", x, y, TITLE, false);
		g.text(font, state.label, x + inner - font.width(state.label), y, SurvivalController.isRunning() ? GREEN : GRAY, false);
		y += lh;
		String base = BaseData.hasBounds() ? "Base: " + BaseData.sizeX() + "×" + BaseData.sizeZ() + "×" + BaseData.sizeY() : "Base: area not set";
		g.text(font, clip(font, "Survival · " + base, inner), x, y, WHITE, false);
		y += lh + 2;

		g.text(font, "Now:", x, y, GRAY, false);
		for (int i = 0; i < activityLines; i++)
			g.text(font, activity.get(i), x + 26, y + i * lh, WHITE, false);
		y += activityLines * lh + 2;

		int n = BaseData.chestCount();
		g.text(font, "Base chests: " + n + " (" + BaseData.scannedCount() + " checked)", x, y, GRAY, false);
		y += lh;
		g.text(font, "Kinds of item stored: " + BaseData.totals().size(), x, y, GRAY, false);
		y += lh;
		int foodLevel = mc.player.getFoodData().getFoodLevel();
		int foodItems = FoodManager.foodCount(mc.player);
		boolean creativeFood = mc.player.getAbilities().instabuild;
		String food = creativeFood ? "Food: not needed (creative)" : "Food: " + foodLevel + "/20, " + foodItems + " to eat";
		g.text(font, food, x, y, creativeFood ? GRAY : (foodLevel <= FoodManager.STARVING ? RED : foodLevel <= BotConfig.eatAt ? YELLOW : GRAY), false);
		y += lh + 2;
		drawHints(g, font, x, y, inner, lh);
	}

	/**
	 * The sidebar during project mode: state, project name, schematic progress, the current goal and
	 * activity, time, what the bot couldn't get ("needs you") and food.
	 */
	private static void renderProject(GuiGraphicsExtractor g, Minecraft mc) {
		Font font = mc.font;
		int lh = font.lineHeight + 2;
		int x = PAD + 2;
		int inner = WIDTH - PAD * 2;
		int y = PAD + 2;
		ProjectController.State state = ProjectController.state();
		List<FormattedCharSequence> activity = font.split(Component.literal(ProjectController.activity()), inner - 26);
		int activityLines = Math.min(MAX_LINES, activity.size()); // The whole line, wrapped
		boolean needs = !ProjectController.missing().isEmpty();
		boolean hasGoal = state == ProjectController.State.RUNNING && !ProjectController.goal().isEmpty();
		List<FormattedCharSequence> goalText = hasGoal ? font.split(Component.literal("Goal: " + ProjectController.goal()), inner) : List.of();
		List<FormattedCharSequence> needsText = needs ? font.split(Component.literal("Needs you: " + ProjectController.describeMissing(3)), inner) : List.of();
		int goalLines = Math.min(MAX_LINES, goalText.size()), needsLines = Math.min(MAX_LINES, needsText.size());
		int lines = 2 + 1 + goalLines + activityLines + 1 + needsLines + 1 + 2; // Two key-hint lines
		int height = lines * lh + 12 + PAD;
		g.fill(PAD - 1, PAD - 1, PAD + WIDTH, PAD + height, BG);

		boolean defending = Guardian.active() && state == ProjectController.State.RUNNING;
		String label = defending ? "Defending" : state.label;
		g.text(font, "MINESTRUCTOR", x, y, TITLE, false);
		g.text(font, label, x + inner - font.width(label), y, defending ? RED : state == ProjectController.State.RUNNING ? GREEN : YELLOW, false);
		y += lh;
		String name = ProjectController.placementName();
		g.text(font, clip(font, "Project: " + (name != null ? name : "?"), inner), x, y, WHITE, false);
		y += lh;

		// Schematic progress (the running build round has the freshest count).
		MaterialReport r = BuildController.projectRound() && BuildController.report() != null ? BuildController.report() : ProjectController.report();
		int total = r != null ? r.totalBlocks() : 0;
		int done = r != null ? r.placedCorrectly() : 0;
		float frac = total == 0 ? 0f : Math.min(1f, done / (float) total);
		g.fill(x, y, x + inner, y + 9, BAR_BG);
		g.fill(x, y, x + (int) (inner * frac), y + 9, BAR_FG);
		String pct = r == null ? "analysing…" : (int) Math.floor(frac * 100) + "%  " + done + "/" + total;
		g.text(font, pct, x + (inner - font.width(pct)) / 2, y + 1, WHITE, false);
		y += 9 + 4;

		for (int i = 0; i < goalLines; i++) {
			g.text(font, goalText.get(i), x, y, GRAY, false);
			y += lh;
		}
		g.text(font, "Now:", x, y, GRAY, false);
		for (int i = 0; i < activityLines; i++)
			g.text(font, activity.get(i), x + 26, y + i * lh, state == ProjectController.State.PAUSED ? YELLOW : WHITE, false);
		y += activityLines * lh;

		g.text(font, "Time " + clock(ProjectController.elapsedMillis() / 1000), x, y, GRAY, false);
		y += lh;
		for (int i = 0; i < needsLines; i++) {
			g.text(font, needsText.get(i), x, y, YELLOW, false);
			y += lh;
		}
		int foodLevel = mc.player.getFoodData().getFoodLevel();
		int foodItems = FoodManager.foodCount(mc.player);
		g.text(font, "Food: " + foodLevel + "/20, " + foodItems + " to eat", x, y, foodLevel <= FoodManager.STARVING || foodItems == 0 ? RED : foodLevel <= BotConfig.eatAt ? YELLOW : GRAY,
				false);
		y += lh + 2;
		drawHints(g, font, x, y, inner, lh);
	}

	/** Colour of the state label: green while working, red while defending, yellow when paused. */
	private static int stateColor(BuildController.State s) {
		return switch (s) {
			case BUILDING, PLACING, FINISHING, ACCESS, RESTOCKING, CLEANING -> GREEN;
			case DEFENDING -> RED;
			case DONE -> GREEN;
			case PAUSED, WAITING_MATERIALS -> YELLOW;
			default -> GRAY;
		};
	}

	/** "m:ss" or "h:mm:ss". */
	private static String clock(long seconds) {
		long h = seconds / 3600, m = (seconds % 3600) / 60, s = seconds % 60;
		return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
	}

	/**
	 * (feature request: "next to B menu N stop, add K mouse free, so the player knows about that feature"):
	 * the key hint line, with the keys as they're actually bound (they can be changed in Controls).
	 */
	/** The key hints, on two lines (with freecam they no longer fit on one). */
	private static void drawHints(GuiGraphicsExtractor g, Font font, int x, int y, int inner, int lh) {
		g.text(font, clip(font, key(MinestructorClient.KEY_MENU) + ": menu  " + key(MinestructorClient.KEY_STOP) + ": stop", inner), x, y, DIM, false);
		g.text(font, clip(font, key(MinestructorClient.KEY_MOUSE) + ": free mouse  " + key(MinestructorClient.KEY_FREECAM) + ": freecam", inner), x, y + lh, DIM, false);
	}

	private static String key(net.minecraft.client.KeyMapping k) {
		try {
			return k.getTranslatedKeyMessage().getString().toUpperCase(java.util.Locale.ROOT);
		} catch (Throwable t) {
			return "?";
		}
	}

	/** Shortens text with "…" to fit a pixel width. */
	private static String clip(Font font, String s, int width) {
		if (font.width(s) <= width)
			return s;
		while (s.length() > 1 && font.width(s + "…") > width)
			s = s.substring(0, s.length() - 1);
		return s + "…";
	}
}
