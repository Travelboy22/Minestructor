package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.display.FurnaceRecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.Level;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pick what to smelt and how much of each: every smeltable item in the inventory and the base
 * chests (smeltability from {@link Stations#smeltable}, outputs from unlocked furnace recipes in
 * the recipe book where known), with per-row tick box, amount controls (− / + / typed number /
 * Max; Shift = 8, Ctrl = 64, mouse wheel over the number = ±1), a furnace-count selector with
 * "N of M free" and an ETA, and Start.
 *
 * <h2>Memory</h2>
 * Ticked items persist per world in {@link BotConfig#smeltChosen}; items seen for the first time
 * start ticked if they're ores/food (blast furnace / smoker inputs) or sand, so logs and
 * cobblestone aren't smelted by accident. Amounts and the furnace count are remembered for the
 * session ({@link #resetForWorld()} clears them).
 * <p>
 * The amount controls are drawn by hand inside the scroll list (not widgets) and hit-tested in
 * {@link #mouseClicked}; a single shared {@link EditBox} is moved onto a row when its number is
 * clicked.
 */
public final class SmeltScreen extends Screen {
	private static final int ROW_H = 20;
	private static final int LIST_TOP = 50;

	/** One smeltable item: how many are available (inventory + base chests) and what it becomes (null = unknown). */
	private record Row(Item item, int available, @Nullable Item output) {
	}

	/** Amounts chosen per item while playing in this world. */
	/** Amounts chosen per item, and the chosen furnace count (-1 = not chosen yet), for this session. */
	private static final Map<Item, Integer> amounts = new HashMap<>();
	private static int furnacesWanted = -1;

	/** Registry id string of an item (used for the persisted tick set). */
	private static String id(Item item) {
		return BuiltInRegistries.ITEM.getKey(item).toString();
	}

	/** Whether the item is ticked. */
	private static boolean isChosen(Item item) {
		return BotConfig.smeltChosen.contains(id(item));
	}

	/** Ticks/unticks an item (caller saves). */
	private static void setChosen(Item item, boolean on) {
		if (on)
			BotConfig.smeltChosen.add(id(item));
		else
			BotConfig.smeltChosen.remove(id(item));
	}

	/** Forgets session amounts (world change). */
	public static void resetForWorld() {
		amounts.clear();
		furnacesWanted = -1;
	}

	private final @Nullable Screen parent;
	private final List<Row> rows = new ArrayList<>();
	private int left, top, panelW, panelH;
	private String status = "";
	private String summary = "";
	private int freeFurnaces = 0;
	private int totalFurnaces = 0;
	private List<FormattedCharSequence> footer = List.of();
	private @Nullable ScrollArea list;
	private @Nullable EditBox amountBox;
	private int editingRow = -1;

	public SmeltScreen(@Nullable Screen parent) {
		super(Component.literal("Smelting"));
		this.parent = parent;
		refresh();
	}

	/** Rebuilds the rows, applies first-seen defaults, and estimates how many items the available fuel covers. */
	private void refresh() {
		rows.clear();
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null)
			return;
		Map<Item, Integer> all = new HashMap<>(MenuClicker.counts(player));
		for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet())
			all.merge(e.getKey(), e.getValue(), Integer::sum);
		Map<Item, Item> outputs = furnaceOutputs(level, player);
		for (Map.Entry<Item, Integer> e : all.entrySet()) {
			ItemStack s = new ItemStack(e.getKey());
			if (!Stations.smeltable(level, s))
				continue;
			rows.add(new Row(e.getKey(), e.getValue(), outputs.get(e.getKey())));
			if (BotConfig.smeltSeen.add(id(e.getKey())) && defaultOn(level, s))
				setChosen(e.getKey(), true);
			amounts.merge(e.getKey(), e.getValue(), (old, avail) -> Math.min(old, avail));
		}
		BotConfig.save();
		rows.sort((a, b) -> {
			boolean ca = isChosen(a.item()), cb = isChosen(b.item());
			if (ca != cb)
				return ca ? -1 : 1;
			return Integer.compare(b.available(), a.available());
		});
		double fuelItems = 0;
		for (Item f : SmeltJob.fuelCandidates(level, BotConfig.smeltWoodFuel))
			fuelItems += all.getOrDefault(f, 0) * SmeltJob.itemsPerFuel(level, f);
		summary = "Fuel for about " + (int) fuelItems + " items" + (BotConfig.smeltWoodFuel ? " (wood included)" : "");
		updateFurnaces();
	}

	/** How many furnaces are free for the ticked items, and keep the chosen number within that. */
	private void updateFurnaces() {
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return;
		List<Item> ticked = new ArrayList<>();
		for (Row r : rows)
			if (isChosen(r.item()))
				ticked.add(r.item());
		totalFurnaces = Stations.live(List.of(Stations.Type.FURNACE, Stations.Type.BLAST_FURNACE, Stations.Type.SMOKER)).size();
		freeFurnaces = ticked.isEmpty() ? 0 : SmeltJob.freeFurnaces(level, ticked).size();
		if (furnacesWanted < 0) {
			int total = selectedTotal();
			furnacesWanted = Math.max(1, (total + 15) / 16); // about 16 items each to start with
		}
		furnacesWanted = Mth.clamp(furnacesWanted, 1, Math.max(1, freeFurnaces));
	}

	/** Chosen amount for a row (defaults to all available, clamped). */
	private int amountOf(Row r) {
		return Mth.clamp(amounts.getOrDefault(r.item(), r.available()), 0, r.available());
	}

	/** Total items to smelt over all ticked rows. */
	private int selectedTotal() {
		int n = 0;
		for (Row r : rows)
			if (isChosen(r.item()))
				n += amountOf(r);
		return n;
	}

	/** Raw ores, ore blocks, food and sand start ticked; things like logs and cobblestone don't. */
	private static boolean defaultOn(Level level, ItemStack s) {
		return Stations.canSmeltIn(level, Stations.Type.BLAST_FURNACE, s) || Stations.canSmeltIn(level, Stations.Type.SMOKER, s) || s.is(Items.SAND)
				|| s.is(Items.RED_SAND);
	}

	/** What each furnace input turns into, from the recipe book (only recipes you've unlocked). */
	private static Map<Item, Item> furnaceOutputs(Level level, LocalPlayer player) {
		Map<Item, Item> out = new HashMap<>();
		ContextMap ctx = SlotDisplayContext.fromLevel(level);
		for (RecipeCollection c : player.getRecipeBook().getCollections()) {
			for (RecipeDisplayEntry e : c.getRecipes()) {
				if (!(e.display() instanceof FurnaceRecipeDisplay f))
					continue;
				try {
					ItemStack result = f.result().resolveForFirstStack(ctx);
					if (result.isEmpty())
						continue;
					for (ItemStack in : f.ingredient().resolveForStacks(ctx))
						out.putIfAbsent(in.getItem(), result.getItem());
				} catch (Exception ignored) {
				}
			}
		}
		return out;
	}

	private String note() {
		if (BaseData.stationCount() == 0)
			return "Set your furnaces first: \"Find all\" or \"Select\" under Workstations in the Project tab.";
		return "Click a row to tick it. − / + change the amount (Shift: 8, Ctrl: 64), click the number to type one, Max uses all. The work is split evenly across free furnaces next to each other; results go to the base chests.";
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 360, 540);
		panelH = Mth.clamp(height - 30, 220, 440);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		footer = font.split(Component.literal(note()), panelW - 20);
		int footerH = Math.min(3, footer.size()) * (font.lineHeight + 1) + 6;
		int listTop = top + LIST_TOP;
		int listBottom = top + panelH - 30 - footerH - 12;
		double keep = list != null ? list.scroll() : 0;
		list = new ScrollArea(left + 10, listTop, panelW - 20, Math.max(ROW_H * 2, listBottom - listTop), ROW_H);
		list.setRows(rows.size());
		list.setScroll(keep);

		// Furnace count.
		int fy = top + 31;
		int fx = left + 10 + font.width("Furnaces to use:") + 6;
		addRenderableWidget(Button.builder(Component.literal("−"), b -> {
			furnacesWanted = Math.max(1, furnacesWanted - 1);
		}).bounds(fx, fy, 16, 14).build());
		addRenderableWidget(Button.builder(Component.literal("+"), b -> {
			furnacesWanted = Math.min(Math.max(1, freeFurnaces), furnacesWanted + 1);
		}).bounds(fx + 16 + 24, fy, 16, 14).tooltip(Tooltip.create(Component.literal(
				"How many furnaces to split the smelting across. The bot picks furnaces next to each other that aren't burning or holding anything."))).build());

		// Amount typing box (shown when you click a number).
		amountBox = new EditBox(font, 0, 0, 42, 14, Component.literal("Amount"));
		amountBox.setFilter(s -> s.matches("\\d{0,5}"));
		amountBox.setVisible(false);
		amountBox.setResponder(s -> {
			if (editingRow >= 0 && editingRow < rows.size() && !s.isEmpty()) {
				Row r = rows.get(editingRow);
				amounts.put(r.item(), Mth.clamp(Integer.parseInt(s), 0, r.available()));
			}
		});
		addRenderableWidget(amountBox);

		int by = top + panelH - 26;
		// "Wood fuel: OFF" gets the width its label needs; the four short buttons share the rest
		int ww = font.width("Wood fuel: OFF") + 16;
		int bw = (panelW - 20 - 4 * 4 - ww) / 4;
		int x = left + 10;
		addRenderableWidget(Button.builder(Component.literal("All"), b -> {
			for (Row r : rows)
				setChosen(r.item(), true);
			BotConfig.save();
			updateFurnaces();
		}).bounds(x, by, bw, 20).build());
		x += bw + 4;
		addRenderableWidget(Button.builder(Component.literal("None"), b -> {
			for (Row r : rows)
				setChosen(r.item(), false);
			BotConfig.save();
			updateFurnaces();
		}).bounds(x, by, bw, 20).build());
		x += bw + 4;
		addRenderableWidget(Button.builder(Component.literal("Wood fuel: " + (BotConfig.smeltWoodFuel ? "ON" : "OFF")), b -> {
			BotConfig.smeltWoodFuel = !BotConfig.smeltWoodFuel;
			BotConfig.save();
			refresh();
			rebuildWidgets();
		}).bounds(x, by, ww, 20).tooltip(Tooltip.create(Component.literal("Also burn planks and sticks when there's no coal or charcoal (never logs: make them into planks first)."))).build());
		x += ww + 4;
		Button start = Button.builder(Component.literal("Start"), b -> startSmelting()).bounds(x, by, bw, 20).build();
		start.active = !SurvivalController.isRunning() && !BuildController.isRunning() && BaseData.stationCount() > 0;
		addRenderableWidget(start);
		x += bw + 4;
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(x, by, bw, 20).build());
	}

	/** Starts the smelt job with the ticked rows (closing the menu) or explains why it can't. */
	private void startSmelting() {
		stopEditing();
		Map<Item, Integer> what = new HashMap<>();
		for (Row r : rows)
			if (isChosen(r.item()) && amountOf(r) > 0)
				what.put(r.item(), amountOf(r));
		if (what.isEmpty()) {
			status = "Tick at least one item (with an amount above 0) first.";
			return;
		}
		if (freeFurnaces == 0) {
			status = totalFurnaces == 0 ? "No furnaces are set." : "All the furnaces that can smelt these are in use right now.";
			return;
		}
		SurvivalController.smelt(what, BotConfig.smeltWoodFuel, furnacesWanted);
		if (SurvivalController.isRunning())
			minecraft.setScreen(null);
	}

	@Override
	public void onClose() {
		stopEditing();
		minecraft.setScreen(parent);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, ChestSelector.PURPLE);
	}

	// Row layout, measured from the right edge of the row.
	/** Row control sizes, laid out from the right edge: [−][ number ][+][Max]. */
	private static final int MAX_W = 26, PM_W = 12, BOX_W = 42, GAP = 3;

	private int maxX(ScrollArea l) {
		return l.x + l.contentWidth() - 4 - MAX_W;
	}

	private int plusX(ScrollArea l) {
		return maxX(l) - GAP - PM_W;
	}

	private int boxX(ScrollArea l) {
		return plusX(l) - GAP - BOX_W;
	}

	private int minusX(ScrollArea l) {
		return boxX(l) - GAP - PM_W;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "SMELTING", left + 10, top + 8, 0xFFE0B0FF, false);
		String right = summary;
		g.text(font, clip(right, panelW - 100), left + panelW - 10 - Math.min(font.width(right), panelW - 100), top + 8, 0xFFB0B0B0, false);

		// Furnace count line.
		int fy = top + 34;
		g.text(font, "Furnaces to use:", left + 10, fy, 0xFFFFFFFF, false);
		int fx = left + 10 + font.width("Furnaces to use:") + 6;
		String n = String.valueOf(furnacesWanted);
		g.text(font, n, fx + 16 + (24 - font.width(n)) / 2, fy, 0xFFFFFFFF, false);
		int total = selectedTotal();
		String info = freeFurnaces + " of " + totalFurnaces + " free";
		if (total > 0 && freeFurnaces > 0) {
			int each = (total + furnacesWanted - 1) / furnacesWanted;
			long secs = (long) each * 10;
			info += "  ·  " + total + " items, ~" + each + " each, about " + (secs >= 60 ? (secs / 60) + "m " : "") + (secs % 60) + "s";
		}
		g.text(font, clip(info, left + panelW - 10 - (fx + 62)), fx + 62, fy, 0xFF909090, false);

		ScrollArea l = list;
		if (l != null) {
			int cw = l.contentWidth();
			if (rows.isEmpty())
				g.text(font, "Nothing smeltable in your inventory or the checked base chests.", l.x + 6, l.y + 6, 0xFF909090, false);
			l.enableClip(g);
			int hovered = l.rowAt(mouseX, mouseY);
			for (int i = 0; i < rows.size(); i++) {
				int ry = l.rowY(i);
				if (ry + ROW_H < l.y || ry > l.y + l.h)
					continue;
				Row r = rows.get(i);
				boolean on = isChosen(r.item());
				if (on)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x40C46BFF);
				else if (i % 2 == 0)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x18FFFFFF);
				if (i == hovered)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x20FFFFFF);
				// Tick box.
				int bx = l.x + 4, byy = ry + 5;
				g.fill(bx, byy, bx + 10, byy + 10, 0xFF808080);
				g.fill(bx + 1, byy + 1, bx + 9, byy + 9, 0xFF202020);
				if (on)
					g.fill(bx + 3, byy + 3, bx + 7, byy + 7, 0xFFE0B0FF);
				g.fakeItem(new ItemStack(r.item()), l.x + 18, ry + 2);

				// Amount controls.
				int ty = ry + 6;
				int textColor = on ? 0xFFFFFFFF : 0xFF808080;
				smallButton(g, minusX(l), ry + 3, PM_W, "−", mouseX, mouseY);
				smallButton(g, plusX(l), ry + 3, PM_W, "+", mouseX, mouseY);
				smallButton(g, maxX(l), ry + 3, MAX_W, "Max", mouseX, mouseY);
				if (editingRow != i) {
					int box = boxX(l);
					g.fill(box, ry + 3, box + BOX_W, ry + 17, 0xFF101010);
					g.fill(box, ry + 3, box + BOX_W, ry + 4, 0xFF505050);
					String amt = String.valueOf(amountOf(r));
					g.text(font, amt, box + (BOX_W - font.width(amt)) / 2, ty, textColor, false);
				}

				// Output and name.
				int outEnd = minusX(l) - 6;
				int outX = outEnd - 104;
				if (r.output() != null) {
					g.text(font, "→", outX, ty, 0xFF909090, false);
					g.fakeItem(new ItemStack(r.output()), outX + 10, ry + 2);
					g.text(font, clip(MaterialReport.itemName(r.output()), outEnd - (outX + 28)), outX + 28, ty, 0xFFB0B0B0, false);
				}
				String name = MaterialReport.itemName(r.item());
				String of = " (" + r.available() + ")";
				int nameMax = outX - (l.x + 38) - 4;
				String shownName = clip(name, nameMax - font.width(of));
				g.text(font, shownName, l.x + 38, ty, textColor, false);
				g.text(font, of, l.x + 38 + font.width(shownName), ty, 0xFF808080, false);
			}
			l.disableClip(g);
			l.drawFrameAndBar(g);
			int sy = l.y + l.h + 4;
			if (!status.isEmpty())
				g.text(font, clip(status, panelW - 20), left + 10, sy, 0xFFE8D27A, false);
			sy += 12;
			for (int i = 0; i < footer.size() && i < 3; i++) {
				g.text(font, footer.get(i), left + 10, sy, 0xFF909090, false);
				sy += font.lineHeight + 1;
			}
		}
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	/** Draws a small hand-made button inside a list row. */
	private void smallButton(GuiGraphicsExtractor g, int x, int y, int w, String label, int mx, int my) {
		boolean hover = mx >= x && mx < x + w && my >= y && my < y + 14;
		g.fill(x, y, x + w, y + 14, hover ? 0xFF6A6A6A : 0xFF3C3C3C);
		g.fill(x, y, x + w, y + 1, 0xFF7A7A7A);
		g.text(font, label, x + (w - font.width(label)) / 2, y + 3, 0xFFFFFFFF, false);
	}

	private String clip(String s, int width) {
		if (width <= 0)
			return "";
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	/** Shows the typing box over a row's number. */
	private void startEditing(int row) {
		ScrollArea l = list;
		if (l == null || amountBox == null)
			return;
		editingRow = row;
		amountBox.setX(boxX(l));
		amountBox.setY(l.rowY(row) + 3);
		amountBox.setValue(String.valueOf(amountOf(rows.get(row))));
		amountBox.setVisible(true);
		setFocused(amountBox);
		amountBox.setFocused(true);
	}

	/** Hides the typing box. */
	private void stopEditing() {
		if (amountBox != null) {
			amountBox.setVisible(false);
			amountBox.setFocused(false);
		}
		editingRow = -1;
	}

	/** Amount step for a click: 64 with Ctrl, 8 with Shift, else 1. */
	private int step(MouseButtonEvent e) {
		return e.hasControlDown() ? 64 : e.hasShiftDown() ? 8 : 1;
	}

	@Override
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		ScrollArea l = list;
		if (l != null) {
			// Wheel over the amount box changes the amount.
			int row = l.inside(x, y) ? (int) ((y - l.y + l.scroll()) / ROW_H) : -1;
			if (row >= 0 && row < rows.size() && x >= boxX(l) && x < boxX(l) + BOX_W && editingRow < 0) {
				Row r = rows.get(row);
				amounts.put(r.item(), Mth.clamp(amountOf(r) + (scrollY > 0 ? 1 : -1), 0, r.available()));
				return true;
			}
			stopEditing();
			if (l.mouseScrolled(x, y, scrollY))
				return true;
		}
		return super.mouseScrolled(x, y, scrollX, scrollY);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (amountBox != null && amountBox.isVisible() && amountBox.isMouseOver(event.x(), event.y()))
			return super.mouseClicked(event, doubleClick);
		stopEditing();
		ScrollArea l = list;
		if (l != null) {
			if (l.mouseClicked(event.x(), event.y()))
				return true;
			int row = l.rowAt(event.x(), event.y());
			if (row >= 0 && row < rows.size()) {
				Row r = rows.get(row);
				double x = event.x();
				if (x >= minusX(l) && x < minusX(l) + PM_W) {
					amounts.put(r.item(), Math.max(0, amountOf(r) - step(event)));
				} else if (x >= plusX(l) && x < plusX(l) + PM_W) {
					amounts.put(r.item(), Math.min(r.available(), amountOf(r) + step(event)));
					if (!isChosen(r.item()))
						setChosen(r.item(), true);
				} else if (x >= maxX(l) && x < maxX(l) + MAX_W) {
					amounts.put(r.item(), r.available());
					if (!isChosen(r.item()))
						setChosen(r.item(), true);
				} else if (x >= boxX(l) && x < boxX(l) + BOX_W) {
					if (!isChosen(r.item()))
						setChosen(r.item(), true);
					startEditing(row);
				} else {
					setChosen(r.item(), !isChosen(r.item()));
				}
				BotConfig.save();
				updateFurnaces();
				status = "";
				return true;
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		if (list != null && list.mouseDragged(event.y()))
			return true;
		return super.mouseDragged(event, dx, dy);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		if (list != null)
			list.mouseReleased();
		return super.mouseReleased(event);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
