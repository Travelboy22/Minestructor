package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.travelboy.minestructor.compat.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The farm list: find farms automatically ({@link BaseData#detectFarms()}) or mark one by walking
 * its corners ({@link BaseMarker} FARM mode), see what grows in each (from remembered plots),
 * include/leave out farms for this session (click a row), remove one (×), choose the repeat
 * interval, and start a {@link FarmJob}. The "Don't farm" toggle ({@link BotConfig#noFarming})
 * stops all farming, here and in project mode; "Don't hunt" ({@link BotConfig#projHunt}) stops
 * all hunting. With both off the bot only eats the food it has.
 * <p>
 * Left-out farms are remembered by name for the session only ({@link #skipped}); farm names are
 * unique within a place.
 */
public final class FarmScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int ROW_H = 22;
	/** Repeat choices in minutes (0 = once). */
	private static final int[] INTERVALS = { 0, 5, 10, 20, 30, 60 };

	/** Farms left out this session (by name). */
	/** Farms left out this session (by name). */
	private static final Set<String> skipped = new HashSet<>();

	private final @Nullable Screen parent;
	private List<BaseData.Farm> farms = new ArrayList<>();
	/** Per-farm summary of the top 3 remembered crops, by farm name. */
	private final Map<String, String> crops = new HashMap<>();
	private int left, top, panelW, panelH;
	private String status = "";
	private @Nullable ScrollArea list;

	public FarmScreen(@Nullable Screen parent) {
		super(Component.literal("Farms"));
		this.parent = parent;
		refresh();
	}

	/** Re-reads the farm list and builds the crop summaries. */
	private void refresh() {
		farms = BaseData.farms();
		crops.clear();
		for (BaseData.Farm f : farms) {
			Map<Item, Integer> counts = new HashMap<>();
			for (BlockPos p : BlockPos.betweenClosed(f.minX(), f.minY(), f.minZ(), f.maxX(), f.maxY(), f.maxZ())) {
				Item seed = BaseData.plotCrop(p);
				if (seed != null)
					counts.merge(seed, 1, Integer::sum);
			}
			List<String> parts = new ArrayList<>();
			counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(3)
					.forEach(e -> parts.add(e.getValue() + " " + MaterialReport.itemName(e.getKey()).toLowerCase()));
			crops.put(f.name(), parts.isEmpty() ? "crops not seen yet (they're noted on the first run)" : String.join(", ", parts));
		}
	}

	/** The farms that will be worked (all minus the left-out ones). */
	private List<BaseData.Farm> chosen() {
		List<BaseData.Farm> out = new ArrayList<>();
		for (BaseData.Farm f : farms)
			if (!skipped.contains(f.name()))
				out.add(f);
		return out;
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 360, 540);
		panelH = Mth.clamp(height - 30, 230, 400);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		double keep = list != null ? list.scroll() : 0;
		list = new ScrollArea(left + 10, top + 34, panelW - 20, panelH - 130, ROW_H);
		list.setRows(farms.size());
		list.setScroll(keep);

		int y = top + panelH - 72;
		int bw = (panelW - 20 - 8) / 3;
		Button find = Button.builder(Component.literal("Find farms in base"), b -> {
			BaseData.ScanResult r = BaseData.detectFarms();
			if (r.unloadedChunks() < 0)
				status = "The base is too big to search; add farms by walking their corners instead.";
			else
				status = r.added() > 0 ? "Found " + r.added() + " new farm" + (r.added() == 1 ? "" : "s") + "." : "No new farms found" + (r.alreadyKnown() > 0 ? " (" + r.alreadyKnown() + " already listed)." : ".");
			refresh();
			rebuildWidgets();
		}).bounds(left + 10, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"Looks through the base area for farmland, nether wart, sugar cane, bamboo, cactus, berry bushes and melon/pumpkin patches, and groups them into farms."))).build();
		find.active = BaseData.hasBounds();
		addRenderableWidget(find);
		addRenderableWidget(Button.builder(Component.literal("Mark a farm"), b -> {
			BaseMarker.start(BaseMarker.Target.FARM);
			minecraft.setScreen(null);
		}).bounds(left + 14 + bw, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"Walk to one corner of the farm and press B, then to the opposite corner and press B again. Works anywhere, inside the base or not."))).build());
		Button forget = Button.builder(Component.literal("Forget all farms"), b -> {
			BaseData.clearFarms();
			status = "Farm list cleared.";
			refresh();
			rebuildWidgets();
		}).bounds(left + 18 + 2 * bw, y, panelW - 20 - 8 - 2 * bw, 20).build();
		forget.active = !farms.isEmpty() && !SurvivalController.isRunning();
		addRenderableWidget(forget);

		y += 24;
		int interval = BotConfig.farmRepeat ? BotConfig.farmInterval : 0;
		addRenderableWidget(Button.builder(Component.literal(interval == 0 ? "Repeat: once" : "Repeat: every " + interval + " min"), b -> {
			int cur = BotConfig.farmRepeat ? BotConfig.farmInterval : 0;
			int i = 0;
			for (int k = 0; k < INTERVALS.length; k++)
				if (INTERVALS[k] == cur)
					i = k;
			int next = INTERVALS[(i + 1) % INTERVALS.length];
			BotConfig.farmRepeat = next > 0;
			if (next > 0)
				BotConfig.farmInterval = next;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(left + 10, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"Once: harvest, replant and put everything away, then stop.\nEvery N minutes: keep doing that, waiting in between for the crops to grow."))).build());
		// (feature request: "a DON'T FARM button that makes it not farm at all").
		addRenderableWidget(Button.builder(Component.literal(BotConfig.noFarming ? "§cDON'T FARM§r (click to allow)" : "Farming: allowed"), b -> {
			BotConfig.noFarming = !BotConfig.noFarming;
			BotConfig.save();
			status = BotConfig.noFarming ? (BotConfig.projHunt ? "Farming is off: no farm will be made or harvested; food comes from hunting and the chests."
					: "Hunting and farming are off: it only eats the food it has (inventory and chests).") : "Farming is allowed again.";
			rebuildWidgets();
		}).bounds(left + 14 + bw, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"DON'T FARM: the bot never farms. It won't make a farm in project mode, won't harvest farms for food or materials, and \"Start farming\" is turned off. Food then comes from hunting and the chests."))).build());
		// (feature request: "turn off hunting, just use the food it has"): same switch as the
		// "Hunt animals" option. With both off, the bot only eats what it carries and what's in the chests.
		addRenderableWidget(Button.builder(Component.literal(BotConfig.projHunt ? "Hunting: on" : "§cDON'T HUNT§r"), b -> {
			BotConfig.projHunt = !BotConfig.projHunt;
			BotConfig.save();
			status = BotConfig.projHunt ? "Hunting is allowed again." : BotConfig.noFarming
					? "Hunting and farming are off: it only eats the food it has (inventory and chests)."
					: "Hunting is off: no animals are killed, for food or materials.";
			rebuildWidgets();
		}).bounds(left + 18 + 2 * bw, y, panelW - 20 - 8 - 2 * bw, 20).tooltip(Tooltip.create(Component.literal(
				"DON'T HUNT: the bot never kills animals, not for food, not for leather or feathers, not even when it's starving. (Sheep may still be sheared for wool.) With DON'T FARM too, it only eats the food it already has in its inventory and the chests."))).build());

		int by = top + panelH - 26;
		Button start = Button.builder(Component.literal("Start farming"), b -> {
			String error = SurvivalController.farm(chosen(), BotConfig.farmRepeat, BotConfig.farmInterval);
			if (error != null)
				status = error;
			else
				minecraft.setScreen(null);
		}).bounds(left + 10, by, bw, 20).build();
		start.active = !BotConfig.noFarming && !chosen().isEmpty() && !SurvivalController.isRunning() && !BuildController.isRunning();
		addRenderableWidget(start);
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(left + panelW - 10 - bw, by, bw, 20).build());
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, 0xFFB8E04A);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "FARMS", left + 10, top + 8, 0xFFD8F08A, false);
		String sub = farms.size() + " farm" + (farms.size() == 1 ? "" : "s") + " · click a farm to include or leave it out · × removes it";
		g.text(font, clip(sub, panelW - 20), left + 10, top + 20, 0xFF909090, false);
		ScrollArea l = list;
		if (l != null) {
			int cw = l.contentWidth();
			if (farms.isEmpty())
				g.text(font, BaseData.hasBounds() ? "No farms yet: use \"Find farms in base\" or \"Mark a farm\"." : "No farms yet: set the base area, or add a farm by walking its corners.",
						l.x + 6, l.y + 6, 0xFF909090, false);
			l.enableClip(g);
			int hovered = l.rowAt(mouseX, mouseY);
			for (int i = 0; i < farms.size(); i++) {
				int ry = l.rowY(i);
				if (ry + ROW_H < l.y || ry > l.y + l.h)
					continue;
				BaseData.Farm f = farms.get(i);
				boolean on = !skipped.contains(f.name());
				if (on)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x30B8E04A);
				if (i == hovered)
					g.fill(l.x, ry, l.x + cw, ry + ROW_H, 0x20FFFFFF);
				int bx = l.x + 4, byy = ry + 6;
				g.fill(bx, byy, bx + 10, byy + 10, 0xFF808080);
				g.fill(bx + 1, byy + 1, bx + 9, byy + 9, 0xFF202020);
				if (on)
					g.fill(bx + 3, byy + 3, bx + 7, byy + 7, 0xFFD8F08A);
				g.text(font, f.name() + "  " + f.sizeX() + " × " + f.sizeZ() + "  at " + f.center().getX() + " " + f.center().getZ(), l.x + 20, ry + 2, on ? 0xFFFFFFFF : 0xFF808080, false);
				g.text(font, clip(crops.getOrDefault(f.name(), ""), cw - 50), l.x + 20, ry + 12, 0xFF8A8A8A, false);
				int xx = l.x + cw - 14;
				g.text(font, "×", xx, ry + 7, mouseX >= xx - 2 && mouseX < xx + 8 && mouseY >= ry && mouseY < ry + ROW_H ? 0xFFFF7070 : 0xFFB06060, false);
			}
			l.disableClip(g);
			l.drawFrameAndBar(g);
		}
		if (!status.isEmpty())
			g.text(font, clip(status, panelW - 20), left + 10, top + panelH - 89, 0xFFE8D27A, false);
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
	public boolean mouseScrolled(double x, double y, double sx, double sy) {
		if (list != null && list.mouseScrolled(x, y, sy))
			return true;
		return super.mouseScrolled(x, y, sx, sy);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		ScrollArea l = list;
		if (l != null) {
			if (l.mouseClicked(event.x(), event.y()))
				return true;
			int row = l.rowAt(event.x(), event.y());
			if (row >= 0 && row < farms.size()) {
				BaseData.Farm f = farms.get(row);
				if (event.x() >= l.x + l.contentWidth() - 18) {
					BaseData.removeFarm(row);
					skipped.remove(f.name());
					status = f.name() + " removed.";
					refresh();
					rebuildWidgets();
				} else {
					if (!skipped.remove(f.name()))
						skipped.add(f.name());
					rebuildWidgets();
				}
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
