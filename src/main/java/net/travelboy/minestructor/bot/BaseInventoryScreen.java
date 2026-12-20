package net.travelboy.minestructor.bot;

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
import java.util.Locale;
import java.util.Map;

/**
 * Everything stored in the base chests, as last seen by the bot (or by the player opening them),
 * scrollable, most plentiful first, with stack counts. Data comes from
 * {@link BaseData#totals()}; nothing is fetched from the world, so it works from anywhere.
 */
public final class BaseInventoryScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int ROW_H = 20;

	/** One item line. */
	private record Row(Item item, int count) {
	}

	private final @Nullable Screen parent;
	private final List<Row> rows = new ArrayList<>();
	private int total;
	private int left, top, panelW, panelH;
	private List<FormattedCharSequence> footer = List.of();
	private @Nullable ScrollArea list;

	public BaseInventoryScreen(@Nullable Screen parent) {
		super(Component.literal("Base inventory"));
		this.parent = parent;
		refresh();
	}

	/** Rebuilds the rows from the remembered chest contents. */
	private void refresh() {
		rows.clear();
		total = 0;
		for (Map.Entry<Item, Integer> e : BaseData.totals().entrySet()) {
			rows.add(new Row(e.getKey(), e.getValue()));
			total += e.getValue();
		}
	}

	/** Footer explaining where the numbers come from (and what to do if nothing is set up). */
	private String note() {
		if (!BaseData.hasBounds())
			return "Set the base area in the Project tab first, then pick the base chests.";
		if (BaseData.chestCount() == 0)
			return "No base chests yet. Use \"Select all chests in base\" or \"Set inventory of base\" in the Project tab.";
		int unchecked = BaseData.unscannedCount();
		String s = "Amounts are what was in each chest the last time it was opened, by the bot or by you.";
		if (unchecked > 0)
			s += " " + unchecked + " chest" + (unchecked == 1 ? " hasn't" : "s haven't") + " been checked yet; use \"Check new chests\".";
		return s;
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 300, 480);
		panelH = Mth.clamp(height - 30, 200, 440);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		footer = font.split(Component.literal(note()), panelW - 20);
		int footerH = footer.size() * (font.lineHeight + 1) + 6;
		int listTop = top + 34;
		int listBottom = top + panelH - 30 - footerH;
		double keep = list != null ? list.scroll() : 0;
		list = new ScrollArea(left + 10, listTop, panelW - 20, Math.max(ROW_H * 2, listBottom - listTop), ROW_H);
		list.setRows(rows.size());
		list.setScroll(keep);
		addRenderableWidget(Button.builder(Component.literal("Refresh"), b -> {
			refresh();
			rebuildWidgets();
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
		g.fill(left, top, left + panelW, top + 1, ChestSelector.BLUE);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "BASE INVENTORY", left + 10, top + 8, 0xFF9FD8FF, false);
		String summary = BaseData.chestCount() + " chests, " + BaseData.scannedCount() + " checked · " + rows.size() + " kinds, " + String.format(Locale.ROOT, "%,d", total)
				+ " items";
		g.text(font, clip(summary, panelW - 20), left + 10, top + 20, 0xFFD0D0D0, false);

		ScrollArea l = list;
		if (l != null) {
			int cw = l.contentWidth();
			if (rows.isEmpty())
				g.text(font, "Nothing recorded yet.", l.x + 6, l.y + 6, 0xFF909090, false);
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
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x303FB4FF);
				g.fakeItem(new ItemStack(r.item()), l.x + 2, ry + 2);
				String count = String.format(Locale.ROOT, "%,d", r.count());
				int stacks = r.count() / Math.max(1, r.item().getDefaultMaxStackSize());
				String extra = stacks >= 2 ? "  (" + stacks + " stacks)" : "";
				int countW = font.width(count + extra);
				g.text(font, clip(MaterialReport.itemName(r.item()), cw - 40 - countW), l.x + 22, ry + 6, 0xFFFFFFFF, false);
				g.text(font, extra, l.x + cw - 6 - font.width(extra), ry + 6, 0xFF808080, false);
				g.text(font, count, l.x + cw - 6 - countW, ry + 6, 0xFFFFFFFF, false);
			}
			l.disableClip(g);
			l.drawFrameAndBar(g);

			int fy = l.y + l.h + 6;
			for (FormattedCharSequence line : footer) {
				g.text(font, line, left + 10, fy, 0xFF909090, false);
				fy += font.lineHeight + 1;
			}
		}
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	private String clip(String s, int width) {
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
