package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.travelboy.minestructor.compat.MouseButtonEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pick something to craft: search every crafting recipe of the game (unlocked or not, see
 * {@link CraftPlanner}), see which ones the inventory plus base chests can cover (sub-crafts like
 * planks and sticks included), choose an amount (in whole crafts), and start a {@link CraftJob}.
 * <p>
 * On open it finds what is reachable at all ({@link CraftPlanner#reachableFrom}, cheap) and runs
 * {@link CraftPlanner#plan} only for those, to mark "can make" rows; the
 * selected row's plan is previewed at the bottom ("Uses ..." or "Missing ..."). The search text is
 * remembered for the session and reset on world change.
 */
public final class CraftScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int ROW_H = 20;

	/** One recipe line: result item, items per craft, and whether it can be made now. */
	private record Row(Item item, int perCraft, boolean ready) {
	}

	private static String lastSearch = "";

	/** Clears the remembered search (called on world change). */
	public static void resetForWorld() {
		lastSearch = "";
	}

	private final @Nullable Screen parent;
	private final List<Row> all = new ArrayList<>();
	private final List<Row> shown = new ArrayList<>();
	private @Nullable CraftPlanner planner;
	private Map<Item, Integer> available = new HashMap<>();
	private @Nullable Row selected;
	private int amount = 1;
	private CraftPlanner.@Nullable Plan preview;
	private String status = "";
	private int left, top, panelW, panelH;
	private @Nullable ScrollArea list;
	private @Nullable EditBox search;

	public CraftScreen(@Nullable Screen parent) {
		super(Component.literal("Crafting"));
		this.parent = parent;
		refresh();
	}

	/** Re-reads the recipe book and availability and re-sorts (can-make first, then by name). */
	private void refresh() {
		all.clear();
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null)
			return;
		planner = new CraftPlanner();
		available = CraftJob.available(player);
		// The planner knows every recipe of the game (1000+), so a full plan per row would stall the
		// screen. First a cheap pass finds what could be made AT ALL from what's here (ignoring
		// amounts, chaining crafts until nothing new appears); only those get a real plan.
		java.util.Set<Item> reachable = planner.reachableFrom(available);
		for (Item item : planner.craftableItems()) {
			List<CraftPlanner.Recipe> rs = planner.recipesFor(item);
			int per = rs.isEmpty() ? 1 : rs.get(0).resultCount();
			boolean ready = reachable.contains(item) && planner.plan(item, per, available).ok();
			all.add(new Row(item, per, ready));
		}
		all.sort((a, b) -> {
			if (a.ready() != b.ready())
				return a.ready() ? -1 : 1;
			return MaterialReport.itemName(a.item()).compareToIgnoreCase(MaterialReport.itemName(b.item()));
		});
		applyFilter();
	}

	/** Applies the search text and the "can make only" filter. */
	private void applyFilter() {
		shown.clear();
		String q = (search != null ? search.getValue() : lastSearch).trim().toLowerCase(Locale.ROOT);
		for (Row r : all) {
			if (BotConfig.craftOnlyReady && !r.ready())
				continue;
			if (!q.isEmpty() && !MaterialReport.itemName(r.item()).toLowerCase(Locale.ROOT).contains(q))
				continue;
			shown.add(r);
		}
		if (list != null)
			list.setRows(shown.size());
	}

	/** Selects a recipe (amount resets to one craft). */
	private void select(Row r) {
		selected = r;
		amount = r.perCraft();
		updatePreview();
	}

	/** Re-plans the selected recipe for the chosen amount. */
	private void updatePreview() {
		preview = selected == null || planner == null ? null : planner.plan(selected.item(), amount, available);
		status = "";
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 340, 520);
		panelH = Mth.clamp(height - 30, 220, 440);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;

		String keepText = search != null ? search.getValue() : lastSearch;
		search = new EditBox(font, left + 10, top + 20, panelW - 20 - 128, 16, Component.literal("Search"));
		search.setHint(Component.literal("Search recipes…"));
		search.setValue(keepText);
		search.setResponder(s -> {
			lastSearch = s;
			applyFilter();
		});
		addRenderableWidget(search);
		addRenderableWidget(Button.builder(Component.literal(BotConfig.craftOnlyReady ? "Show: can make" : "Show: all known"), b -> {
			BotConfig.craftOnlyReady = !BotConfig.craftOnlyReady;
			BotConfig.save();
			applyFilter();
			rebuildWidgets();
		}).bounds(left + panelW - 124, top + 19, 114, 18).tooltip(Tooltip.create(Component.literal(
				"Can make: only recipes your inventory plus base chests can cover (counting sub-crafts).\nAll known: every crafting recipe in your recipe book."))).build());

		int listTop = top + 42;
		int listBottom = top + panelH - 60;
		double keep = list != null ? list.scroll() : 0;
		list = new ScrollArea(left + 10, listTop, panelW - 20, Math.max(ROW_H * 2, listBottom - listTop), ROW_H);
		list.setRows(shown.size());
		list.setScroll(keep);

		int by = top + panelH - 26;
		int x = left + 10;
		addRenderableWidget(Button.builder(Component.literal("−"), b -> {
			if (selected != null) {
				amount = Math.max(selected.perCraft(), amount - selected.perCraft());
				updatePreview();
			}
		}).bounds(x, by, 20, 20).build());
		x += 22 + 46;
		addRenderableWidget(Button.builder(Component.literal("+"), b -> {
			if (selected != null) {
				amount = Math.min(64 * 9, amount + selected.perCraft());
				updatePreview();
			}
		}).bounds(x, by, 20, 20).build());
		x += 24;
		addRenderableWidget(Button.builder(Component.literal("×4"), b -> {
			if (selected != null) {
				amount = Math.min(64 * 9, amount * 4);
				updatePreview();
			}
		}).bounds(x, by, 26, 20).build());
		x += 30;
		int rest = left + panelW - 10 - x;
		int bw = (rest - 8) / 4; // The "Keep" toggle gets two shares: its label is the longest
		int kw = rest - 8 - 2 * bw;
		addRenderableWidget(Button.builder(Component.literal(BotConfig.craftKeepInInventory ? "Keep: inventory" : "Keep: base chests"), b -> {
			BotConfig.craftKeepInInventory = !BotConfig.craftKeepInInventory;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x, by, kw, 20).tooltip(Tooltip.create(Component.literal(
				"Where the finished items go: your inventory, or put away in the base chests. Leftover ingredients always go back to the base chests."))).build());
		x += kw + 4;
		Button craft = Button.builder(Component.literal("Craft"), b -> startCraft()).bounds(x, by, bw, 20).build();
		craft.active = !SurvivalController.isRunning() && !BuildController.isRunning();
		addRenderableWidget(craft);
		x += bw + 4;
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(x, by, bw, 20).build());
	}

	/** Starts the craft job (closing the menu) or shows why it can't. */
	private void startCraft() {
		if (selected == null) {
			status = "Pick something to craft first.";
			return;
		}
		String error = SurvivalController.craft(selected.item(), amount, BotConfig.craftKeepInInventory);
		if (error != null) {
			status = error;
			return;
		}
		minecraft.setScreen(null);
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, ChestSelector.PURPLE);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "CRAFTING", left + 10, top + 7, 0xFFE0B0FF, false);
		String count = shown.size() + " of " + all.size() + " recipes";
		g.text(font, count, left + panelW - 10 - font.width(count), top + 7, 0xFF909090, false);

		ScrollArea l = list;
		if (l != null) {
			int cw = l.contentWidth();
			if (shown.isEmpty())
				g.text(font, all.isEmpty() ? "No crafting recipes known yet (your recipe book is empty)." : BotConfig.craftOnlyReady ? "Nothing you can make right now. Try \"Show: all known\"."
						: "No matches.", l.x + 6, l.y + 6, 0xFF909090, false);
			l.enableClip(g);
			int hovered = l.rowAt(mouseX, mouseY);
			for (int i = 0; i < shown.size(); i++) {
				int ry = l.rowY(i);
				if (ry + ROW_H < l.y || ry > l.y + l.h)
					continue;
				Row r = shown.get(i);
				boolean sel = selected != null && selected.item() == r.item();
				if (sel)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x50C46BFF);
				else if (i % 2 == 0)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x18FFFFFF);
				if (i == hovered)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x30FFFFFF);
				g.fakeItem(new ItemStack(r.item()), l.x + 2, ry + 2);
				String tag = r.ready() ? "can make" : "missing items";
				g.text(font, clip(MaterialReport.itemName(r.item()) + (r.perCraft() > 1 ? "  (×" + r.perCraft() + ")" : ""), cw - 40 - font.width(tag)), l.x + 22, ry + 6,
						0xFFFFFFFF, false);
				g.text(font, tag, l.x + cw - 6 - font.width(tag), ry + 6, r.ready() ? 0xFF7FD67F : 0xFF907070, false);
			}
			l.disableClip(g);
			l.drawFrameAndBar(g);

			// Selected recipe details.
			int dy = l.y + l.h + 5;
			if (selected != null) {
				CraftPlanner.Plan p = preview;
				String line;
				int color;
				if (p == null) {
					line = "";
					color = 0xFFFFFFFF;
				} else if (p.ok()) {
					line = "Uses " + CraftPlanner.describe(p.uses(), 4) + (p.steps().size() > 1 ? "  (" + p.steps().size() + " crafting steps)" : "")
							+ (p.needsTable() ? "" : "  · no table needed");
					color = 0xFFC0C0C0;
				} else {
					line = "Missing: " + CraftPlanner.describe(p.missing(), 4);
					color = 0xFFE07070;
				}
				g.text(font, clip(MaterialReport.itemName(selected.item()) + ": " + line, panelW - 20), left + 10, dy, color, false);
			} else {
				g.text(font, "Click a recipe, set the amount, then Craft.", left + 10, dy, 0xFF909090, false);
			}
			if (!status.isEmpty())
				g.text(font, clip(status, panelW - 20), left + 10, dy + 12, 0xFFE8D27A, false);
		}
		// Amount between the − and + buttons.
		String amt = selected == null ? "-" : String.valueOf(amount);
		int ax = left + 10 + 22, by = top + panelH - 26;
		g.text(font, amt, ax + (46 - font.width(amt)) / 2, by + 6, 0xFFFFFFFF, false);
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	private String clip(String s, int width) {
		if (width <= 0)
			return "";
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	@Override
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		if (list != null && list.mouseScrolled(x, y, scrollY))
			return true;
		return super.mouseScrolled(x, y, scrollX, scrollY);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (list != null) {
			if (list.mouseClicked(event.x(), event.y()))
				return true;
			int row = list.rowAt(event.x(), event.y());
			if (row >= 0 && row < shown.size()) {
				select(shown.get(row));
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
