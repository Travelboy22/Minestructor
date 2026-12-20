package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;

import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.travelboy.minestructor.compat.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Full material list for the chosen placement, scrollable: what's still needed, how much is in the
 * inventory, how much the bot has seen in the usable chests ({@link ConstructionStorage}), how much
 * more can be crafted from what's there ("Craft", through any number of steps: logs -> planks ->
 * stairs), and what's still short after that (in red). In creative mode only "needed" is shown.
 * Scales with the window.
 * <p>
 * (feature request: "it should say craftable for stairs if it has the logs or planks, and not
 * count it as missing; second order too, logs -> planks -> stairs"). The crafting check
 * ({@link #craftable}) shares one pool of materials across the whole list, so the same logs are
 * never counted for both the stairs and the planks.
 * <p>
 * The placement is re-analysed when the screen opens and on "Refresh" (not every frame), so
 * opening it on a huge schematic costs one scan.
 */
public final class MaterialsScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int ROW_H = 20;
	/** Width of each number column. */
	private static final int NUM_COL = 64;

	/** One material line. */
	private record Row(Item item, int needed, int inventory, int chests, int craftable, int shortBy, boolean skipped) {
	}

	/** Width of the Skip / Unskip column at the right end of each row. */
	private static final int SKIP_W = 46;

	private final @Nullable Screen parent;
	private final List<Row> rows = new ArrayList<>();
	private @Nullable MaterialReport report;
	private boolean creative;
	private int unscanned;
	private int left, top, panelW, panelH;
	private List<FormattedCharSequence> footer = List.of();
	private @Nullable ScrollArea list;

	public MaterialsScreen(@Nullable Screen parent) {
		super(Component.literal("Materials"));
		this.parent = parent;
		refresh();
	}

	/** Re-analyses the placement and rebuilds the rows. */
	private void refresh() {
		rows.clear();
		SchematicPlacement p = BuildController.choice();
		Minecraft mc = Minecraft.getInstance();
		report = p == null ? null : PlacementReader.analyze(p);
		creative = BuildController.creativeMode();
		unscanned = ConstructionStorage.unscannedCount();
		if (report == null || mc.player == null)
			return;
		Map<Item, Integer> inv = PlacementReader.inventoryCounts(mc.player);
		// One shared pool: inventory + what's known to be in the usable chests.
		Map<Item, Integer> pool = new java.util.HashMap<>(inv);
		for (net.minecraft.core.BlockPos c : ConstructionStorage.chests()) {
			Map<Item, Integer> k = ConstructionStorage.known(c);
			if (k != null)
				for (Map.Entry<Item, Integer> e : k.entrySet())
					pool.merge(e.getKey(), e.getValue(), Integer::sum);
		}
		// First every line takes what's there as-is, then what's left over is used for crafting.
		Map<Item, Integer> direct = new java.util.LinkedHashMap<>();
		for (Map.Entry<Item, Integer> e : report.needed().entrySet()) {
			int take = Math.min(e.getValue(), pool.getOrDefault(e.getKey(), 0));
			pool.merge(e.getKey(), -take, Integer::sum);
			direct.put(e.getKey(), take);
		}
		for (Map.Entry<Item, Integer> e : report.needed().entrySet()) {
			Item item = e.getKey();
			int need = e.getValue();
			int have = inv.getOrDefault(item, 0);
			int inChests = ConstructionStorage.knownTotal(item);
			int rest = need - direct.getOrDefault(item, 0);
			int craft = creative || rest <= 0 ? 0 : craftable(item, rest, pool);
			int shortBy = creative ? 0 : Math.max(0, rest - craft);
			rows.add(new Row(item, need, have, inChests, craft, shortBy, false));
		}
		// The items skipped for this build, at the end (greyed out, with Unskip).
		for (Item item : SkippedItems.skippedFor(p))
			rows.add(new Row(item, 0, inv.getOrDefault(item, 0), ConstructionStorage.knownTotal(item), 0, 0, true));
	}

	/**
	 * How many of {@code item} (up to {@code max}) can be made from {@code pool}: crafted and smelted in
	 * any order and number of steps ({@link #madeFromStock}), or stripped with an axe; what that uses is
	 * taken out of the pool.
	 */
	private static int craftable(Item item, int max, Map<Item, Integer> pool) {
		int got = madeFromStock(item, max, pool);
		// Stripping a plain log with an axe ("it doesn't think it has the stripped oak logs"): a
		// change made in the world, one for one; the project does it (StripJob).
		Item plainLog = StripJob.plainFor(item);
		if (got < max && plainLog != null)
			got += takeFrom(pool, plainLog, max - got);
		return got;
	}

	/**
	 * How many of {@code item} (up to {@code max}) the project's planner can make from the pool alone:
	 * crafting and smelting mixed, any number of steps, with fuel for the smelting (sand -> glass ->
	 * glass panes; logs -> charcoal, + sticks -> torches). Plans that would need gathering or
	 * that miss something don't count. What the best plan uses is taken out of the pool.
	 */
	private static int madeFromStock(Item item, int max, Map<Item, Integer> pool) {
		ProjectPlanner best = tryMake(item, max, pool);
		int got = best != null ? max : 0;
		if (best == null) {
			int lo = 0, hi = max - 1;
			while (lo < hi) {
				int mid = (lo + hi + 1) / 2;
				ProjectPlanner p = tryMake(item, mid, pool);
				if (p != null) {
					lo = mid;
					best = p;
				} else {
					hi = mid - 1;
				}
			}
			got = lo;
			if (got > 0 && best == null)
				best = tryMake(item, got, pool);
		}
		if (best == null || got <= 0)
			return 0;
		pool.clear();
		pool.putAll(best.stockLeft());
		return got;
	}

	/** A planner that made {@code n} of {@code item} from the pool only (no gathering, nothing missing), or null. */
	private static @Nullable ProjectPlanner tryMake(Item item, int n, Map<Item, Integer> pool) {
		ProjectPlanner p = new ProjectPlanner(RecipeBank.get(), pool, 4, java.util.Set.of());
		ProjectPlanner.Plan plan = p.plan(Map.of(item, n));
		for (ProjectPlanner.Action a : plan.actions())
			if (a instanceof ProjectPlanner.Gather || a instanceof ProjectPlanner.Missing)
				return null;
		return p;
	}

	/** Takes up to {@code n} of {@code item} out of the pool; returns how many. */
	private static int takeFrom(Map<Item, Integer> pool, Item item, int n) {
		int t = Math.min(n, Math.max(0, pool.getOrDefault(item, 0)));
		if (t > 0)
			pool.merge(item, -t, Integer::sum);
		return t;
	}

	/** The explanatory footer (where chest numbers come from). */
	private String note() {
		if (creative)
			return "Creative mode: everything comes from the creative menu, so nothing can run short.";
		if (ConstructionStorage.count() == 0)
			return "No storage chests are selected, so only your inventory counts. Use \"Select chests\" in the menu to add some, or turn on \"Use base\" to include the base chests.";
		String craft = " \"Make\" is how many more can be made from what's there: crafted (any number of steps), stripped with an axe, or smelted. Project mode does that itself; for a normal build, make them first.";
		if (unscanned > 0)
			return unscanned + " storage chest" + (unscanned == 1 ? " hasn't" : "s haven't") + " been checked yet; the bot looks inside on its first trip." + craft;
		return "Chest amounts are from the bot's last look inside each chest." + craft;
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 440, 720);
		panelH = Mth.clamp(height - 30, 220, 440);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		footer = font.split(Component.literal(note()), panelW - 20);
		int footerH = footer.size() * (font.lineHeight + 1) + 6;
		int listTop = top + 46;
		int listBottom = top + panelH - 30 - footerH;
		list = new ScrollArea(left + 10, listTop, panelW - 20, Math.max(ROW_H * 2, listBottom - listTop), ROW_H);
		list.setRows(rows.size());
		addRenderableWidget(Button.builder(Component.literal("Refresh"), b -> {
			refresh();
			if (list != null)
				list.setRows(rows.size());
		}).bounds(left + 10, top + panelH - 26, 90, 20).build());
		addRenderableWidget(Button.builder(Component.literal(parent != null ? "Back" : "Close"), b -> onClose()).bounds(left + panelW - 100, top + panelH - 26, 90, 20)
				.build());
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, 0xFFE8B04A);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "MATERIALS", left + 10, top + 8, 0xFFE8B04A, false);
		if (report == null) {
			g.text(font, "No placement chosen. Pick one in the Minestructor menu.", left + 10, top + 30, 0xFFE0A0A0, false);
			super.extractRenderState(g, mouseX, mouseY, a);
			return;
		}
		int craftKinds = 0, shortKinds = 0;
		for (Row r : rows) {
			if (r.craftable() > 0)
				craftKinds++;
			if (r.shortBy() > 0)
				shortKinds++;
		}
		String summary = report.placementName() + ": " + report.placedCorrectly() + "/" + report.totalBlocks() + " placed, " + report.needed().size() + " kinds still needed"
				+ (creative ? "" : " (" + craftKinds + " can be made, " + shortKinds + " short)");
		g.text(font, clip(summary, panelW - 20), left + 10, top + 20, 0xFFD0D0D0, false);

		ScrollArea l = list;
		if (l == null)
			return;
		int cw = l.contentWidth();
		// Number columns, right-aligned, evenly spaced from the right edge.
		int colShort = l.x + cw - 8 - SKIP_W; // The Skip column on the right
		int colCraft = colShort - NUM_COL;
		int colChest = colCraft - NUM_COL;
		int colInv = colChest - NUM_COL;
		int colNeed = creative ? colShort : colInv - NUM_COL;
		if (creative)
			colInv = colShort - NUM_COL - 8;
		int nameMax = (creative ? colInv : colNeed) - NUM_COL - l.x - 20;

		int hy = top + 34;
		g.text(font, "Item", l.x + 22, hy, 0xFF909090, false);
		right(g, "Needed", creative ? colInv - NUM_COL : colNeed, hy, 0xFF909090);
		right(g, "Inventory", creative ? colShort : colInv, hy, 0xFF909090);
		if (!creative) {
			right(g, "Chests", colChest, hy, 0xFF909090);
			right(g, "Make", colCraft, hy, 0xFF909090);
			right(g, "Short", colShort, hy, 0xFF909090);
		}

		l.enableClip(g);
		int hovered = l.rowAt(mouseX, mouseY);
		for (int i = 0; i < rows.size(); i++) {
			int ry = l.rowY(i);
			if (ry + ROW_H < l.y || ry > l.y + l.h)
				continue;
			Row r = rows.get(i);
			if (i % 2 == 0)
				g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x20FFFFFF);
			if (i == hovered)
				g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x30E8B04A);
			g.fakeItem(new ItemStack(r.item()), l.x + 2, ry + 2);
			int ty = ry + 6;
			int nameColor = r.skipped() ? 0xFF707070 : r.shortBy() > 0 ? 0xFFE07070 : r.craftable() > 0 ? 0xFFE8D27A : 0xFFFFFFFF;
			g.text(font, clip(MaterialReport.itemName(r.item()) + (r.skipped() ? " (skipped)" : ""), Math.max(40, nameMax)), l.x + 22, ty, nameColor, false);
			// Skip / Unskip, a small button at the right end of the row.
			int bx = l.x + cw - SKIP_W, bw = SKIP_W - 4;
			boolean overSkip = i == hovered && mouseX >= bx && mouseX < bx + bw;
			g.fill(bx, ry + 3, bx + bw, ry + ROW_H - 3, overSkip ? 0xFF5A4A2A : 0xFF333333);
			String lbl = r.skipped() ? "Unskip" : "Skip";
			g.text(font, lbl, bx + (bw - font.width(lbl)) / 2, ty, r.skipped() ? 0xFF7FD67F : 0xFFE8B04A, false);
			if (r.skipped())
				continue; // no numbers: not part of the build
			if (creative) {
				right(g, String.valueOf(r.needed()), colInv - NUM_COL, ty, 0xFFFFFFFF);
				right(g, "∞", colShort, ty, 0xFF7FD67F);
			} else {
				right(g, String.valueOf(r.needed()), colNeed, ty, 0xFFFFFFFF);
				right(g, String.valueOf(r.inventory()), colInv, ty, r.inventory() >= r.needed() ? 0xFF7FD67F : 0xFFD0D0D0);
				right(g, String.valueOf(r.chests()), colChest, ty, r.chests() > 0 ? 0xFFD0D0D0 : 0xFF707070);
				right(g, r.craftable() > 0 ? String.valueOf(r.craftable()) : "-", colCraft, ty, r.craftable() > 0 ? 0xFFE8D27A : 0xFF707070);
				right(g, r.shortBy() > 0 ? String.valueOf(r.shortBy()) : "-", colShort, ty, r.shortBy() > 0 ? 0xFFE07070 : 0xFF707070);
			}
		}
		l.disableClip(g);
		l.drawFrameAndBar(g);

		// Footer note, wrapped so it never gets cut off.
		int fy = l.y + l.h + 6;
		for (FormattedCharSequence line : footer) {
			g.text(font, line, left + 10, fy, 0xFF909090, false);
			fy += font.lineHeight + 1;
		}
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	/** Draws right-aligned text. */
	private void right(GuiGraphicsExtractor g, String s, int rightX, int y, int color) {
		g.text(font, s, rightX - font.width(s), y, color, false);
	}

	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, width - font.width("…")) + "…";
	}

	@Override
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		if (list != null && list.mouseScrolled(x, y, scrollY))
			return true;
		return super.mouseScrolled(x, y, scrollX, scrollY);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		// The Skip / Unskip button of a row.
		ScrollArea l = list;
		SchematicPlacement p = BuildController.choice();
		if (l != null && p != null) {
			int i = l.rowAt((int) event.x(), (int) event.y());
			int bx = l.x + l.contentWidth() - SKIP_W;
			if (i >= 0 && i < rows.size() && event.x() >= bx && event.x() < bx + SKIP_W - 4) {
				Row r = rows.get(i);
				SkippedItems.set(p, r.item(), !r.skipped());
				BuildController.onSkipsChanged();
				refresh();
				l.setRows(rows.size());
				return true;
			}
		}
		if (list != null && list.mouseClicked(event.x(), event.y()))
			return true;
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
