package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.travelboy.minestructor.compat.MouseButtonEvent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The setup screen for one of the Survival tab's outdoor tasks ({@link OutdoorJob}): chopping trees, gathering a
 * surface block, or hunting for food. What to go after is a row of chips (click one), then the area (a circle round where
 * the player stands when pressing Start), how much (or until stopped) and the task's own switch (replanting saplings /
 * cooking the meat at the base). Every choice is saved to {@link BotConfig} (per world), like the mining screen.
 */
public final class OutdoorScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int[] RADII = { 16, 24, 32, 48, 64, 96, 128, 160 };
	private static final int[] AMOUNTS = { 16, 32, 64, 128, 256, 512, 1024, 0 };

	private final @Nullable Screen parent;
	private final OutdoorJob.Kind kind;
	private int left, top, panelW, panelH;
	private int chipX, chipY, chipW, chipCols;
	private int textY;
	private String status = "";

	public OutdoorScreen(@Nullable Screen parent, OutdoorJob.Kind kind) {
		super(Component.literal(kind.label));
		this.parent = parent;
		this.kind = kind;
	}

	// ------------------------------------------------------------------ the chips

	/** One chip: its saved value, label and icon. */
	private record Chip(String value, String label, Item icon) {
	}

	private List<Chip> chips() {
		List<Chip> out = new ArrayList<>();
		switch (kind) {
			case TREES -> {
				out.add(new Chip("any", "Any tree", Items.OAK_LOG));
				for (Trees.Kind k : Trees.all()) // Every kind the game has (mods' too)
					out.add(new Chip(k.id(), k.name(), k.logItem()));
			}
			case GATHER -> {
				for (Item i : OutdoorJob.gatherables()) {
					ItemSources.Source s = ItemSources.sourceOf(i);
					out.add(new Chip(BuiltInRegistries.ITEM.getKey(i).toString(), s != null ? s.label() : MaterialReport.itemName(i), i));
				}
			}
			case HUNT -> {
				out.add(new Chip("all", "Any animal", Items.COOKED_BEEF));
				out.add(new Chip("cow", "Cows", Items.BEEF));
				out.add(new Chip("pig", "Pigs", Items.PORKCHOP));
				out.add(new Chip("sheep", "Sheep", Items.MUTTON));
				out.add(new Chip("chicken", "Chickens", Items.CHICKEN));
				out.add(new Chip("rabbit", "Rabbits", Items.RABBIT));
			}
		}
		return out;
	}

	private String chosen() {
		return switch (kind) {
			case TREES -> BotConfig.woodType;
			case GATHER -> BotConfig.gatherItem;
			case HUNT -> BotConfig.huntWhat;
		};
	}

	private void choose(String v) {
		switch (kind) {
			case TREES -> BotConfig.woodType = v;
			case GATHER -> BotConfig.gatherItem = v;
			case HUNT -> BotConfig.huntWhat = v;
		}
		BotConfig.save();
	}

	private int radius() {
		return switch (kind) {
			case TREES -> BotConfig.woodRadius;
			case GATHER -> BotConfig.gatherRadius;
			case HUNT -> BotConfig.huntRadius;
		};
	}

	private int amount() {
		return switch (kind) {
			case TREES -> BotConfig.woodAmount;
			case GATHER -> BotConfig.gatherAmount;
			case HUNT -> BotConfig.huntAmount;
		};
	}

	private static int cycle(int value, int[] values) {
		int i = -1;
		for (int k = 0; k < values.length; k++)
			if (values[k] == value)
				i = k;
		return values[(i + 1) % values.length];
	}

	// ------------------------------------------------------------------ widgets

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 380, 560);
		panelH = Mth.clamp(height - 30, 250, 400);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		int bw = (panelW - 20 - 8) / 3;
		int x0 = left + 10, x1 = x0 + bw + 4, x2 = x1 + bw + 4;
		int extra = Math.max(0, (panelH - 250) / 4);

		// The chips (drawn by hand in extractRenderState).
		List<Chip> all = chips();
		chipCols = panelW >= 480 ? 5 : 4;
		chipW = (panelW - 20 - (chipCols - 1) * 4) / chipCols;
		chipX = left + 10;
		chipY = top + 46;
		int rows = Math.max(1, (all.size() + chipCols - 1) / chipCols);
		int y = chipY + rows * 22 + 8 + extra;

		addRenderableWidget(Button.builder(Component.literal("Area: " + radius() + " blocks"), b -> {
			int r = cycle(radius(), RADII);
			switch (kind) {
				case TREES -> BotConfig.woodRadius = r;
				case GATHER -> BotConfig.gatherRadius = r;
				case HUNT -> BotConfig.huntRadius = r;
			}
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x0, y, bw, 20).tooltip(Tooltip.create(Component.literal(kind == OutdoorJob.Kind.TREES
				? "How far from where you stand when you press Start it goes for trees. Small for a tree farm (stand in the middle of it), bigger for a forest."
				: kind == OutdoorJob.Kind.HUNT ? "How far from where you stand when you press Start it looks for animals."
						: "How far from where you stand when you press Start it looks for the block."))).build());
		int amt = amount();
		String unit = kind == OutdoorJob.Kind.HUNT ? " meat" : "";
		addRenderableWidget(Button.builder(Component.literal(amt == 0 ? "Amount: until I stop it" : "Amount: " + amt + unit), b -> {
			int a = cycle(amount(), AMOUNTS);
			switch (kind) {
				case TREES -> BotConfig.woodAmount = a;
				case GATHER -> BotConfig.gatherAmount = a;
				case HUNT -> BotConfig.huntAmount = a;
			}
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x1, y, bw, 20).tooltip(Tooltip.create(Component.literal(kind == OutdoorJob.Kind.HUNT
				? "How much raw meat to bring home, or keep going until you press N (it waits for the animals to breed when there are none left to hunt)."
				: kind == OutdoorJob.Kind.TREES ? "How many logs to bring home, or keep going until you press N (it waits for the trees to grow back when none are left)."
						: "How many to bring home, or keep going until there's none left in the area or you press N."))).build());
		if (kind == OutdoorJob.Kind.TREES)
			addRenderableWidget(Button.builder(Component.literal("Replant saplings: " + (BotConfig.woodReplant ? "ON" : "OFF")), b -> {
				BotConfig.woodReplant = !BotConfig.woodReplant;
				BotConfig.save();
				rebuildWidgets();
			}).bounds(x2, y, bw, 20).tooltip(Tooltip.create(Component.literal(
					"ON: a sapling of the same wood goes back where each tree stood (one-block trunks; big 2x2 trees need four and are left), as soon as it has one: the leaves drop them as they fall."))).build());
		else if (kind == OutdoorJob.Kind.HUNT) {
			Button c = Button.builder(Component.literal("Cook it: " + (BotConfig.huntCook ? "ON" : "OFF")), b -> {
				BotConfig.huntCook = !BotConfig.huntCook;
				BotConfig.save();
				rebuildWidgets();
			}).bounds(x2, y, bw, 20).tooltip(Tooltip.create(Component.literal(
					"ON: before unloading, the raw meat goes through your base furnaces and the cooked food goes in the base chests (needs workstations set in the Project tab)."))).build();
			addRenderableWidget(c);
		}
		// (user, 24 Oct 19:57: "add a stop when it runs out of tools, like axes for trees and pickaxes for mining, and
		// it returns home. or in lieu of home, stop where it is")
		if (kind != OutdoorJob.Kind.HUNT) {
			y += 22;
			addRenderableWidget(toolButton(x0, y, bw * 2 + 4));
		}
		textY = y + 28;

		int by = top + panelH - 26;
		String verb = switch (kind) {
			case TREES -> "Start chopping";
			case GATHER -> "Start gathering";
			case HUNT -> "Start hunting";
		};
		Button start = Button.builder(Component.literal(verb), b -> {
			String error = startTask();
			if (error != null) {
				status = error;
				rebuildWidgets();
			} else
				minecraft.setScreen(null);
		}).bounds(x0, by, bw, 20).build();
		start.active = !SurvivalController.isRunning() && !BuildController.isRunning() && !ProjectController.isRunning();
		addRenderableWidget(start);
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(x2, by, bw, 20).build());
	}

	/** The "out of tools" switch (shared by every Survival task that wears tools out). */
	Button toolButton(int x, int y, int w) {
		return Button.builder(Component.literal(BotConfig.stopNoTools ? "Out of tools: go home and stop" : "Out of tools: keep going"), b -> {
			BotConfig.stopNoTools = !BotConfig.stopNoTools;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x, y, w, 20).tooltip(Tooltip.create(Component.literal(
				"Go home and stop: when the last axe (or shovel, or pickaxe) breaks, it takes what it has to the base chests and stops at the base; with no base set it stops right where it is. It won't start without one.\nKeep going: it carries on by hand (mining fetches or makes a new pickaxe)."))).build();
	}

	/** Starts the task with the saved choices; an error, or null. */
	private @Nullable String startTask() {
		switch (kind) {
			case TREES -> {
				ItemSources.Source s = OutdoorJob.woodSource(BotConfig.woodType);
				if (s == null)
					return "Pick a kind of tree.";
				return SurvivalController.gather(s, BotConfig.woodAmount, BotConfig.woodRadius, BotConfig.woodReplant);
			}
			case GATHER -> {
				ResourceLocation id = ResourceLocation.tryParse(BotConfig.gatherItem);
				Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
				ItemSources.Source s = item == null ? null : ItemSources.sourceOf(item);
				if (s == null || s.kind() != ItemSources.Kind.SURFACE)
					return "Pick something to gather.";
				return SurvivalController.gather(s, BotConfig.gatherAmount, BotConfig.gatherRadius, false);
			}
			case HUNT -> {
				return SurvivalController.hunt(OutdoorJob.animalsFor(BotConfig.huntWhat), BotConfig.huntAmount, BotConfig.huntRadius, BotConfig.huntCook);
			}
		}
		return null;
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	// ------------------------------------------------------------------ drawing

	private int accent() {
		return switch (kind) {
			case TREES -> 0xFF7FD67F;
			case GATHER -> 0xFFE8D27A;
			case HUNT -> 0xFFE8907A;
		};
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, accent());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		String title = switch (kind) {
			case TREES -> "CHOP TREES";
			case GATHER -> "GATHER";
			case HUNT -> "HUNT FOR FOOD";
		};
		g.text(font, title, left + 10, top + 8, accent(), false);
		String sub = switch (kind) {
			case TREES -> "A tree farm or a forest: stand in it and press Start.";
			case GATHER -> "Sand, gravel, clay and the like from the surface around you.";
			case HUNT -> "Cows, pigs, sheep, chickens and rabbits around you.";
		};
		g.text(font, clip(sub, panelW - 20), left + 10, top + 20, 0xFFA0A0A0, false);
		g.text(font, kind == OutdoorJob.Kind.HUNT ? "Which animals (click one)" : kind == OutdoorJob.Kind.TREES ? "Which trees (click one)" : "What (click one)", left + 10,
				chipY - 12, 0xFFFFFFFF, false);
		List<Chip> all = chips();
		String sel = chosen();
		for (int i = 0; i < all.size(); i++) {
			Chip c = all.get(i);
			int cx = chipX + (i % chipCols) * (chipW + 4), cy = chipY + (i / chipCols) * 22;
			boolean on = c.value().equals(sel);
			boolean hover = mouseX >= cx && mouseX < cx + chipW && mouseY >= cy && mouseY < cy + 20;
			g.fill(cx, cy, cx + chipW, cy + 20, on ? 0xFF2F4A2F : hover ? 0xFF3A3A3A : 0xFF282828);
			g.fill(cx, cy, cx + chipW, cy + 1, on ? accent() : 0xFF505050);
			g.fakeItem(new ItemStack(c.icon()), cx + 2, cy + 2);
			g.text(font, clip(c.label(), chipW - 24), cx + 21, cy + 6, on ? 0xFFFFFFFF : 0xFF9A9A9A, false);
		}

		List<String> lines = new ArrayList<>();
		switch (kind) {
			case TREES -> {
				lines.add("Takes each tree down completely before the next: branches, bends, 2x2 trunks and mangrove roots too, any kind of tree (only real ones with natural leaves: never your log walls). It takes down any dirt it climbed on, picks up the logs, saplings and apples, and plants the tree back (four saplings for a 2x2 trunk).");
			}
			case GATHER -> {
				lines.add("Only blocks you could see from the surface (no digging blind), never inside your base, a farm or near your chests, and nothing next to water. It stops when there's none left in the area.");
			}
			case HUNT -> {
				lines.add("Only adults, never named or leashed animals, never in your base or pens, and always 2 of each kind left to breed. When none are left to hunt it waits for them to breed, if you asked for more.");
			}
		}
		int n = BaseData.chestCount();
		lines.add(n > 0 ? "It takes the haul to your " + n + " base chest" + (n == 1 ? "" : "s") + " whenever the inventory fills, then carries on."
				: "No base chests set (Project tab): it stops when the inventory is full.");
		int y = textY;
		// Down to the buttons when there's no status line; lines 10 apart instead of 11 when that makes it all fit, and
		// a cut-short text ends in "…" rather than mid-sentence.
		int bottom = top + panelH - (status.isEmpty() ? 30 : 44);
		List<String> wrapped = new ArrayList<>();
		for (String l : lines)
			wrapped.addAll(wrap(l, panelW - 20));
		int lh = textY + wrapped.size() * 11 - 2 <= bottom ? 11 : 10;
		for (int i = 0; i < wrapped.size(); i++) {
			boolean lastRoom = y + lh + 9 > bottom;
			String w = wrapped.get(i);
			if (lastRoom && i < wrapped.size() - 1)
				w = clip(w + " " + wrapped.get(i + 1), panelW - 20);
			g.text(font, w, left + 10, y, 0xFF909090, false);
			y += lh;
			if (lastRoom)
				break;
		}
		if (!status.isEmpty())
			g.text(font, clip(status, panelW - 20), left + 10, top + panelH - 40, 0xFFE8D27A, false);
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	/** Word-wraps {@code s} to {@code width} pixels. */
	private List<String> wrap(String s, int width) {
		List<String> out = new ArrayList<>();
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

	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		List<Chip> all = chips();
		for (int i = 0; i < all.size(); i++) {
			int cx = chipX + (i % chipCols) * (chipW + 4), cy = chipY + (i / chipCols) * 22;
			if (event.x() >= cx && event.x() < cx + chipW && event.y() >= cy && event.y() < cy + 20) {
				choose(all.get(i).value());
				status = "";
				rebuildWidgets();
				return true;
			}
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
