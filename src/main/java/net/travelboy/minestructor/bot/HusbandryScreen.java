package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import org.jspecify.annotations.Nullable;

/**
 * The husbandry setup (replaces the Survival tab's "Hunt"): the pens (find, mark, forget), the rules for each kind
 * of animal as a table of click-to-cycle buttons (keep at least, up to, breed, cull extras, and the kind's extra: milk,
 * shear, eggs), the global switches (wild animals, cooking, how often), and Start. Everything is saved per world
 * ({@link BotConfig#herds}).
 */
public final class HusbandryScreen extends Screen {
	private static final int[] KEEP = { 2, 3, 4, 6, 8, 10, 12, 16 };
	private static final int[] UPTO = { 4, 6, 8, 10, 12, 16, 20, 24, 32, 48 };
	private static final int[] EVERY = { 5, 10, 15, 20, 30, 60, 0 };

	private final @Nullable Screen parent;
	private int left, top, panelW, panelH, rowY0, labelW, colW;
	/** Row pitch and button height: 22/20, or 19/18 on a short window so the table fits (see init). */
	private int rowH = 22, btnH = 20;
	private String status = "";

	public HusbandryScreen(@Nullable Screen parent) {
		super(Component.literal("Husbandry"));
		this.parent = parent;
	}

	private static int next(int v, int[] list) {
		int i = -1;
		for (int k = 0; k < list.length; k++)
			if (list[k] == v)
				i = k;
		return list[(i + 1) % list.length];
	}

	private static String plural(String kind) {
		return switch (kind) {
			case "sheep" -> "Sheep";
			case "cow" -> "Cows";
			case "pig" -> "Pigs";
			case "chicken" -> "Chickens";
			default -> "Rabbits";
		};
	}

	private static Item icon(String kind) {
		return switch (kind) {
			case "sheep" -> Items.WOOL.pick(net.minecraft.world.item.DyeColor.WHITE);
			case "cow" -> Items.LEATHER;
			case "pig" -> Items.PORKCHOP;
			case "chicken" -> Items.EGG;
			default -> Items.RABBIT_HIDE;
		};
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 400, 560);
		// Short windows (the default 854x480 and 1280x720 give 240 GUI pixels): fill the height and tighten the rows.
		boolean compact = height - 30 < 270;
		panelH = compact ? Math.max(200, height - 6) : Math.min(height - 30, 400);
		rowH = compact ? 19 : 22;
		btnH = compact ? 18 : 20;
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		int bw = (panelW - 20 - 8) / 3;
		int x0 = left + 10, x1 = x0 + bw + 4, x2 = x1 + bw + 4;

		// Pens.
		int y = top + (compact ? 30 : 32);
		addRenderableWidget(Button.builder(Component.literal("Find pens"), b -> {
			LocalPlayer p = Minecraft.getInstance().player;
			if (p != null) {
				int n = PenFinder.findAndAdd(p.level(), BaseData.hasBounds() ? BaseLayout.center() : p.blockPosition(), 64);
				status = n > 0 ? "Found " + n + " new pen" + (n == 1 ? "" : "s") + " (" + BaseData.pens().size() + " in all)."
						: "No new pens found. Pens are fenced (or walled) spaces with animals in them; stand near yours, or mark one.";
			}
			rebuildWidgets();
		}).bounds(x0, y, bw, btnH).tooltip(Tooltip.create(Component.literal(
				"Looks for farm animals within 64 blocks (of the base, or of you) standing in a space closed in by fences, walls and gates, and adds each such space as a pen."))).build());
		addRenderableWidget(Button.builder(Component.literal("Mark a pen"), b -> {
			BaseMarker.start(BaseMarker.Target.PEN);
			onClose();
			minecraft.gui.setScreen(null);
		}).bounds(x1, y, bw, btnH).tooltip(Tooltip.create(Component.literal("Walk to one corner of the pen and press B, then the opposite corner and press B."))).build());
		Button forget = Button.builder(Component.literal("Forget pens"), b -> {
			BaseData.clearPens();
			status = "Pen list cleared.";
			rebuildWidgets();
		}).bounds(x2, y, bw, btnH).build();
		forget.active = !BaseData.pens().isEmpty() && !SurvivalController.isRunning();
		addRenderableWidget(forget);

		// The rules table.
		labelW = 72;
		colW = (panelW - 20 - labelW - 4 * 3) / 5;
		rowY0 = top + (compact ? 74 : 82);
		for (int r = 0; r < BotConfig.HERD_KINDS.length; r++) {
			String kind = BotConfig.HERD_KINDS[r];
			int[] rule = BotConfig.herd(kind);
			int ry = rowY0 + r * rowH;
			int cx = left + 10 + labelW;
			addRenderableWidget(cell(cx, ry, "Keep " + rule[0], "Never fewer than this many adults: none of these is ever culled.", () -> {
				rule[0] = next(rule[0], KEEP);
				rule[1] = Math.max(rule[1], rule[0]);
			}));
			cx += colW + 3;
			addRenderableWidget(cell(cx, ry, "Up to " + rule[1], "It breeds up to this many (adults and young together) and, with Cull on, culls adults above it.", () -> {
				rule[1] = next(rule[1], UPTO);
				if (rule[1] < rule[0])
					rule[1] = rule[0];
			}));
			cx += colW + 3;
			addRenderableWidget(cell(cx, ry, rule[2] == 1 ? "Breed: on" : "Breed: off", "Feed pairs of adults their food (from the base chests) so they have young, at most every 5 minutes each.",
					() -> rule[2] = 1 - rule[2]));
			cx += colW + 3;
			addRenderableWidget(cell(cx, ry, rule[3] == 1 ? "Cull: on" : "Cull: off",
					"Cull adults above the \"up to\" number for meat (never young ones, never named or leashed ones, never below \"keep\"). With an axe or a hand, never a sword (its sweep would hit the others).",
					() -> rule[3] = 1 - rule[3]));
			cx += colW + 3;
			String extra = switch (kind) {
				case "cow" -> "Milk";
				case "sheep" -> "Shear";
				case "chicken" -> "Eggs";
				default -> null;
			};
			if (extra != null) {
				String tip = switch (kind) {
					case "cow" -> "Milk the cows with empty buckets (fetched from the base chests); the milk goes in the chests.";
					case "sheep" -> "Shear the sheep that have wool (shears fetched from the base chests); the wool grows back.";
					default -> "Pick up the eggs lying in the pen.";
				};
				addRenderableWidget(cell(cx, ry, extra + (rule[4] == 1 ? ": on" : ": off"), tip, () -> rule[4] = 1 - rule[4]));
			}
		}

		// Global switches.
		y = rowY0 + BotConfig.HERD_KINDS.length * rowH + (compact ? 5 : 8);
		addRenderableWidget(Button.builder(Component.literal(BotConfig.husbandWild ? "Wild animals: hunt" : "Wild animals: leave"), b -> {
			BotConfig.husbandWild = !BotConfig.husbandWild;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x0, y, bw, btnH).tooltip(Tooltip.create(Component.literal(
				"Leave: only the animals in your pens are looked after.\nHunt: also hunts wild animals outside the pens and the base for meat, always leaving 2 of a kind nearby."))).build());
		addRenderableWidget(Button.builder(Component.literal("Cook the meat: " + (BotConfig.husbandCook ? "ON" : "OFF")), b -> {
			BotConfig.husbandCook = !BotConfig.husbandCook;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x1, y, bw, btnH).tooltip(Tooltip.create(Component.literal("Cook the raw meat in the base furnaces before putting it in the chests."))).build());
		addRenderableWidget(Button.builder(Component.literal(BotConfig.husbandEvery == 0 ? "One round" : "Every " + BotConfig.husbandEvery + " min"), b -> {
			BotConfig.husbandEvery = next(BotConfig.husbandEvery, EVERY);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x2, y, bw, btnH).tooltip(Tooltip.create(Component.literal(
				"One round: look after the pens once and stop.\nEvery N minutes: do it again until you press N (young animals take about 20 minutes to grow up)."))).build());

		int by = top + panelH - (compact ? 22 : 26);
		Button start = Button.builder(Component.literal("Start"), b -> {
			String err = SurvivalController.husbandry();
			if (err != null) {
				status = err;
				rebuildWidgets();
			} else
				minecraft.gui.setScreen(null);
		}).bounds(x0, by, bw, 20).build();
		start.active = !SurvivalController.isRunning() && !BuildController.isRunning() && !ProjectController.isRunning();
		addRenderableWidget(start);
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(x2, by, bw, 20).build());
	}

	/** One rule button: a label, a tooltip, and what a click changes (saved, then redrawn). */
	private Button cell(int x, int y, String label, String tip, Runnable change) {
		return Button.builder(Component.literal(label), b -> {
			change.run();
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x, y, colW, btnH).tooltip(Tooltip.create(Component.literal(tip))).build();
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(parent);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, 0xFFD8A060);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "HUSBANDRY", left + 10, top + 8, 0xFFE8C090, false);
		int pens = BaseData.pens().size();
		String sub = pens == 0 ? "No pens yet: find or mark them first." : pens + " pen" + (pens == 1 ? "" : "s") + census();
		g.text(font, clip(sub, panelW - 20), left + 10, top + 19, pens == 0 ? 0xFFE8D27A : 0xFFA0A0A0, false);
		g.text(font, "Rules for each animal (per pen)", left + 10, rowY0 - 24, 0xFFFFFFFF, false);
		int hx = left + 10 + labelW;
		String[] heads = { "At least", "Up to", "Breed", "Cull extras", "Extra" };
		for (int i = 0; i < heads.length; i++)
			g.text(font, clip(heads[i], colW), hx + i * (colW + 3), rowY0 - 12, 0xFF909090, false);
		for (int r = 0; r < BotConfig.HERD_KINDS.length; r++) {
			String kind = BotConfig.HERD_KINDS[r];
			int ry = rowY0 + r * rowH;
			g.fakeItem(new ItemStack(icon(kind)), left + 10, ry + (btnH - 16) / 2);
			g.text(font, plural(kind), left + 30, ry + (btnH - 8) / 2, 0xFFFFFFFF, false);
		}
		if (!status.isEmpty())
			g.text(font, clip(status, panelW - 20), left + 10, top + panelH - 40, 0xFFE8D27A, false);
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	/** " · 12 animals in them" (adults and young of the kinds looked after). */
	private String census() {
		var level = Minecraft.getInstance().level;
		if (level == null)
			return "";
		int n = 0;
		for (BaseData.Farm p : BaseData.pens())
			for (Animal an : level.getEntitiesOfClass(Animal.class, p.box(), x -> x.isAlive()))
				if (HusbandryJob.kindOf(an) != null)
					n++;
		return " · " + n + " animal" + (n == 1 ? "" : "s") + " in them";
	}

	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
