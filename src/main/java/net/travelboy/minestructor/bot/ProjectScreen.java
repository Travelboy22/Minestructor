package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;

import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;

import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * The Project screen: set up, start, watch and steer survival project mode
 * ({@link ProjectController}). Opened from the Project tab of {@link BuilderMenuScreen}.
 *
 * <h2>Layout</h2>
 * <ul>
 *   <li><b>Setup checklist</b> (left): what the project needs (a schematic placement, the base area,
 *       survival mode: red when missing, these block Start) and what it will make itself if absent
 *       (base chest, crafting table, furnace, bed: yellow), plus farms and the mine entrance.</li>
 *   <li><b>Status</b> (right): state, time, current goal and activity, why it paused, and the items
 *       it couldn't get ("needs you").</li>
 *   <li><b>Quick options</b>: the six most important project settings; every project setting is also
 *       in the Options tab ("Project mode" section).</li>
 *   <li><b>Buttons</b>: Start / Resume / Pause, Stop, Try again (forgets the actions the bot gave up on
 *       for now, see the attempts in ProjectController) and Back.</li>
 * </ul>
 * Everything is read fresh every frame (no cached state), so the screen can stay open while the
 * project runs. Static drawing only: no animation or blinking (seizure-safety requirement).
 *
 * <h2>Porting notes</h2>
 * Same 26.1 screen API as the other screens: {@code extractBackground} / {@code extractRenderState},
 * {@code g.text(...)}, {@code Button.builder}. Rebuild widgets after every change
 * ({@link #rebuildWidgets()}) so labels and enabled states follow.
 */
public final class ProjectScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int WHITE = 0xFFFFFFFF;
	private static final int GRAY = 0xFF909090;
	private static final int DIM = 0xFF707070;
	private static final int GREEN = 0xFF7FD67F;
	private static final int YELLOW = 0xFFE8D27A;
	private static final int RED = 0xFFE07070;
	private static final int ACCENT = 0xFF7AD0A0;

	private final @Nullable Screen parent;
	private int left, top, panelW, panelH;
	/** True on a short window: no subtitle, checklist lines don't wrap (see init). */
	private boolean compact;
	private int colW;
	/** Y of the quick options grid (its label is drawn just above). */
	private int optY;
	private String status = "";

	public ProjectScreen(@Nullable Screen parent) {
		super(Component.literal("Project mode"));
		this.parent = parent;
	}

	/**
	 * Lays out the panel (sized to the window, min 380x250) and builds the quick options and the bottom
	 * buttons. The main button's label and the enabled states follow the project state; it's disabled
	 * until {@link ProjectController#problemsBeforeStart()} is empty.
	 */
	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 380, 560);
		// Short windows (the default 854x480 and 1280x720 give 240 GUI pixels): fill the height, and the checklist goes
		// compact (no subtitle, one line per item) so it stays clear of the quick options.
		panelH = height - 30 >= 250 ? Math.min(height - 30, 400) : Math.max(200, height - 6);
		compact = panelH < 250;
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		colW = (panelW - 30) / 2;
		int bw = (panelW - 20 - 8) / 3;
		int x0 = left + 10, x1 = x0 + bw + 4, x2 = x1 + bw + 4;

		// --- Quick options (2 rows of 3) ---
		optY = top + panelH - 38 - 4 - 44;
		addRenderableWidget(option(x0, optY, bw, "Light base: " + onOff(BotConfig.projLight),
				"Place torches wherever mobs could spawn in the base (inside the base area, not inside the schematic or on farmland).", () -> BotConfig.projLight = !BotConfig.projLight));
		addRenderableWidget(option(x1, optY, bw, "Armor & shield: " + onOff(BotConfig.projArmor),
				"Make and wear iron armor and carry a shield once iron is available.", () -> BotConfig.projArmor = !BotConfig.projArmor));
		int y2 = optY + 22;
		addRenderableWidget(option(x2, optY, bw, "Night: " + switch (BotConfig.projNight) {
			case "work" -> "Keep working";
			case "base" -> "Stay in base";
			default -> "Sleep";
		}, "Sleep: sleep in a bed in the base (makes one; also sets the respawn point).\nKeep working: carry on as in daytime (the bot defends itself).\nStay in base: only safe jobs at night (in the base, crafting, smelting, mining), otherwise wait in the base.",
				() -> BotConfig.projNight = switch (BotConfig.projNight) {
					case "sleep" -> "work";
					case "work" -> "base";
					default -> "sleep";
				}));
		addRenderableWidget(option(x0, y2, bw, BotConfig.projBuild.equals("all") ? "Build: at the end" : "Build: as it goes",
				"As it goes: build parts of the schematic whenever enough materials are in the chests.\nAt the end: gather everything first, then build it in one go.",
				() -> BotConfig.projBuild = BotConfig.projBuild.equals("all") ? "ready" : "all"));
		addRenderableWidget(Button.builder(Component.literal("More options…"), b -> {
			BuilderMenuScreen.selectTab(BuilderMenuScreen.Tab.OPTIONS);
			minecraft.setScreen(new BuilderMenuScreen());
		}).bounds(x1, y2, bw * 2 + 4, 20).tooltip(Tooltip.create(Component.literal("Every project setting (hunting, diamond tools, search range, food stock, respawn...) is in the Options tab, \"Project mode\" section."))).build());

		// --- Bottom row ---
		int by = top + panelH - 26;
		int sw = (panelW - 20 - 18) / 4;
		ProjectController.State st = ProjectController.state();
		String mainLabel = switch (st) {
			case RUNNING -> "Pause";
			case PAUSED -> "Resume";
			default -> willResume() ? "Resume" : "Start";
		};
		Button main = Button.builder(Component.literal(mainLabel), b -> {
			if (ProjectController.isRunning()) {
				ProjectController.pauseFromMenu();
				rebuildWidgets();
				return;
			}
			if (ChestSelector.isActive())
				ChestSelector.setActive(ChestSelector.target(), false);
			String err = ProjectController.start();
			if (err != null) {
				status = err;
				rebuildWidgets();
			} else {
				minecraft.setScreen(null); // get out of the way so you can watch
			}
		}).bounds(left + 10, by, sw, 20).tooltip(Tooltip.create(Component.literal(
				"Start: the bot plays survival on its own until the schematic is built. It never starts by itself; N stops it any time.\nResume: carry on with the saved project (progress is kept)."))).build();
		main.active = ProjectController.isRunning() || ProjectController.problemsBeforeStart().isEmpty();
		addRenderableWidget(main);
		Button stop = Button.builder(Component.literal("Stop"), b -> {
			ProjectController.stop();
			rebuildWidgets();
		}).bounds(left + 10 + (sw + 6), by, sw, 20).build();
		stop.active = ProjectController.showSidebar();
		addRenderableWidget(stop);
		Button retry = Button.builder(Component.literal("Try again"), b -> {
			ProjectController.clearHolds();
			status = "Forgot what I gave up on; I'll try those things again.";
			rebuildWidgets();
		}).bounds(left + 10 + 2 * (sw + 6), by, sw, 20).tooltip(Tooltip.create(Component.literal(
				"When something fails repeatedly (no trees found, a recipe that doesn't work...), the bot leaves it alone for 5 to 30 minutes and does other things.\nThis makes it try everything again right away, e.g. after you fixed the problem."))).build();
		retry.active = ProjectController.showSidebar();
		addRenderableWidget(retry);
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(left + 10 + 3 * (sw + 6), by, sw, 20).build());
	}

	/** A settings button that flips/cycles a value, saves the world's settings and refreshes the labels. */
	private Button option(int x, int y, int w, String label, String tip, Runnable change) {
		return Button.builder(Component.literal(label), b -> {
			change.run();
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x, y, w, 20).tooltip(Tooltip.create(Component.literal(tip))).build();
	}

	/** "ON" / "OFF". */
	private static String onOff(boolean b) {
		return b ? "ON" : "OFF";
	}

	/** True when Start would continue the project saved for this world (same placement). */
	private static boolean willResume() {
		SchematicPlacement p = BuildController.choice();
		String saved = ProjectController.savedProjectName();
		return p != null && saved != null && saved.equals(p.getName()) && ProjectController.state() != ProjectController.State.DONE;
	}

	/** Back to the menu this screen was opened from. */
	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public boolean isPauseScreen() {
		return false; // the project keeps running while this is open (singleplayer included)
	}

	/** Dims the world and draws the panel with its accent line (static colours only). */
	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, ACCENT);
	}

	/** Draws the title, state, checklist, status column and status line, then the widgets. */
	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		int x0 = left + 10, x1 = left + 20 + colW;
		g.text(font, "PROJECT MODE", x0, top + 8, ACCENT, false);
		ProjectController.State st = ProjectController.state();
		String stLabel = Guardian.active() && ProjectController.isRunning() ? "Defending" : st.label;
		g.text(font, stLabel, left + panelW - 10 - font.width(stLabel), top + 8, st == ProjectController.State.RUNNING ? GREEN
				: st == ProjectController.State.PAUSED ? YELLOW : GRAY, false);
		if (!compact)
			g.text(font, clip("Builds a schematic from scratch: gathers, crafts, smelts, farms, mines, stays safe, then builds.", panelW - 20), x0, top + 20, DIM, false);

		int listY = top + (compact ? 22 : 36);
		drawChecklist(g, x0, listY);
		drawStatus(g, x1, listY);

		g.text(font, "Quick options", x0, optY - 11, WHITE, false);
		if (!status.isEmpty())
			g.text(font, clip(status, panelW - 20), x0, top + panelH - 38, YELLOW, false);
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	/** The setup checklist: ✔ ready, ✘ blocks Start, • the bot will take care of it. */
	private void drawChecklist(GuiGraphicsExtractor g, int x, int y) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		int lh = compact ? 10 : 11;
		g.text(font, "Setup", x, y, WHITE, false);
		y += lh + 1;
		SchematicPlacement placement = BuildController.choice();
		y = check(g, x, y, placement != null ? 1 : -1, placement != null ? "Schematic: " + placement.getName() : "Schematic: pick one in the Construction tab");
		y = check(g, x, y, BaseData.hasBounds() ? 1 : -1, BaseData.hasBounds() ? "Base: " + BaseData.sizeText() : "Base area: set it in the Project tab");
		boolean survival = p != null && !p.getAbilities().instabuild && !p.isSpectator();
		y = check(g, x, y, survival ? 1 : -1, survival ? "Survival mode" : "Needs survival mode");
		int chests = BaseData.chestCount();
		y = check(g, x, y, chests > 0 ? 1 : 0, chests > 0 ? "Base chests: " + chests : "Base chests: none (I'll make one)");
		boolean table = !Stations.live(List.of(Stations.Type.CRAFTING_TABLE)).isEmpty();
		y = check(g, x, y, table ? 1 : 0, table ? "Crafting table" : "Crafting table: I'll make one");
		boolean furnace = !Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.SMOKER, Stations.Type.BLAST_FURNACE)).isEmpty();
		y = check(g, x, y, furnace ? 1 : 0, furnace ? "Furnace" : "Furnace: I'll make one when needed");
		if (BotConfig.projNight.equals("sleep")) {
			boolean bed = SleepJob.nearestBed() != null;
			y = check(g, x, y, bed ? 1 : 0, bed ? "Bed" : "Bed: I'll make one");
		}
		int farms = BaseData.farms().size();
		y = check(g, x, y, farms > 0 ? 1 : 0, BotConfig.noFarming ? (BotConfig.projHunt ? "Farming: off (food from hunting)" : "Food: only what it has (no farming or hunting)") : farms > 0 ? "Farms: " + farms : BotConfig.projFarm ? "Farm: I'll make one" : BotConfig.projHunt ? "Farms: none (food from hunting)" : "Food: only what it has (no farm, no hunting)");
		BlockPos mine = BaseData.mineStart();
		// (feature request: "when mining is off, the mine entrance line should say no mining"): with
		// "Don't mine" on, the entrance (set or not) isn't used, so the line says so instead of the coordinates.
		if (BotConfig.noMining)
			check(g, x, y, 0, mine != null ? "Mine: off, no mining (entrance at " + BlockPlacer.fmt(mine) + " kept)" : "Mine: off, no mining");
		else
			check(g, x, y, mine != null ? 1 : 0, mine != null ? "Mine entrance: " + BlockPlacer.fmt(mine) : "Mine entrance: I'll pick one outside the base");
	}

	/** One checklist line; {@code state} 1 = ✔ green, 0 = • yellow (the bot handles it), -1 = ✘ red (blocks Start). */
	private int check(GuiGraphicsExtractor g, int x, int y, int state, String text) {
		String mark = state > 0 ? "✔" : state == 0 ? "•" : "✘";
		int color = state > 0 ? GREEN : state == 0 ? YELLOW : RED;
		g.text(font, mark, x + 2, y, color, false);
		// (test feedback: "Farming and hunting off: eats only the f..." got cut off): long lines wrap
		// onto the next line instead of ending in "…" (still clipped if they'd run into the quick options).
		if (compact) { // One line each, so all of them fit above the quick options
			g.text(font, clip(text, colW - 14), x + 12, y, state < 0 ? RED : 0xFFD0D0D0, false);
			return y + 10;
		}
		List<FormattedCharSequence> parts = font.split(Component.literal(text), colW - 14);
		for (int i = 0; i < parts.size(); i++) {
			boolean last = i == parts.size() - 1 || y + 22 > optY - 14;
			if (last && i < parts.size() - 1) {
				g.text(font, clip(text, colW - 14), x + 12, y, state < 0 ? RED : 0xFFD0D0D0, false); // no room: old behaviour
				return y + 11;
			}
			g.text(font, parts.get(i), x + 12, y, state < 0 ? RED : 0xFFD0D0D0, false);
			y += 11;
		}
		return y;
	}

	/** The status column: state, time, goal, activity, pause reason and what's missing. */
	private void drawStatus(GuiGraphicsExtractor g, int x, int y) {
		int lh = 11;
		int bottom = optY - 14;
		g.text(font, "Status", x, y, WHITE, false);
		y += lh + 1;
		ProjectController.State st = ProjectController.state();
		if (!ProjectController.showSidebar() && st != ProjectController.State.DONE) {
			String saved = ProjectController.savedProjectName();
			y = wrap(g, x, y, saved != null ? "Saved project: \"" + saved + "\". Pick that placement and press Resume to continue it." : "Not started.", GRAY, 3, bottom);
			if (!ProjectController.problemsBeforeStart().isEmpty())
				wrap(g, x, y + 2, "Before starting: " + ProjectController.problemsBeforeStart().get(0), RED, 3, bottom);
			return;
		}
		String name = ProjectController.placementName();
		g.text(font, clip("Project: " + (name != null ? name : "?"), colW), x, y, 0xFFD0D0D0, false);
		y += lh;
		long mins = ProjectController.elapsedMillis() / 60000;
		g.text(font, "Time: " + (mins / 60) + "h " + (mins % 60) + "m", x, y, GRAY, false);
		y += lh;
		MaterialReport r = ProjectController.report();
		if (r != null) {
			g.text(font, "Built: " + r.placedCorrectly() + " / " + r.totalBlocks() + " blocks", x, y, GRAY, false);
			y += lh;
		}
		if (st == ProjectController.State.RUNNING && !ProjectController.goal().isEmpty())
			y = wrap(g, x, y, "Goal: " + ProjectController.goal(), 0xFFD0D0D0, 2, bottom);
		y = wrap(g, x, y, (st == ProjectController.State.PAUSED ? "Paused: " : "Now: ") + ProjectController.activity(), st == ProjectController.State.PAUSED ? YELLOW : WHITE, 3,
				bottom);
		List<ProjectPlanner.Missing> missing = ProjectController.missing();
		if (!missing.isEmpty() && y + lh <= bottom) {
			g.text(font, "Needs you:", x, y + 2, YELLOW, false);
			y += lh + 2;
			for (int i = 0; i < missing.size() && y + lh <= bottom; i++) {
				ProjectPlanner.Missing m = missing.get(i);
				g.text(font, clip(m.count() + " × " + MaterialReport.itemName(m.item()) + " (" + m.why() + ")", colW - 6), x + 4, y, 0xFFE0B080, false);
				y += lh;
			}
		}
	}

	/** Draws wrapped text (at most {@code maxLines}, never below {@code bottom}); returns the next y. */
	private int wrap(GuiGraphicsExtractor g, int x, int y, String text, int color, int maxLines, int bottom) {
		List<FormattedCharSequence> lines = font.split(Component.literal(text), colW);
		for (int i = 0; i < lines.size() && i < maxLines && y + 11 <= bottom; i++) {
			g.text(font, lines.get(i), x, y, color, false);
			y += 11;
		}
		return y;
	}

	/** Shortens text with "…" to fit a pixel width. */
	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}
}
