package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.travelboy.minestructor.compat.MouseButtonEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Mining setup: where the mine starts and which way it digs (set from the player's position and
 * facing), what to go after (ore "chips", drawn by hand and hit-tested in {@link #mouseClicked}),
 * the mining style (strip / tunnel / ore finder, with an x-ray warning for the finder), height
 * (auto or fixed), branch length, trip length, torches and repeat, then Start.
 * <p>
 * Every choice is saved straight to {@link BotConfig} (per world). Changing the direction or
 * pressing "Reset progress" re-sets the entrance, which forgets the dug stairs/branches.
 */
public final class MineScreen extends net.travelboy.minestructor.compat.CompatScreen {
	/** Choice lists: heights (MIN_VALUE = auto), branch lengths, trip minutes (0 = until full). */
	private static final int[] HEIGHTS = { Integer.MIN_VALUE, 64, 48, 32, 16, 0, -16, -32, -48, -58 };
	private static final int[] BRANCHES = { 8, 16, 24, 32, 48 };
	private static final int[] TRIPS = { 5, 10, 15, 30, 60, 0 };

	private final @Nullable Screen parent;
	private int left, top, panelW, panelH;
	/** Layout of the ore chip grid (4 or 5 columns depending on width). */
	private int chipX, chipY, chipW, chipCols;
	private String status = "";

	public MineScreen(@Nullable Screen parent) {
		super(Component.literal("Mining"));
		this.parent = parent;
	}

	/** The ticked ores, from the saved ids. */
	private List<Ores> targets() {
		List<Ores> out = new ArrayList<>();
		for (String id : BotConfig.mineTargets) {
			Ores o = Ores.byId(id);
			if (o != null)
				out.add(o);
		}
		return out;
	}

	/** The saved mining style. */
	private MineJob.Mode mode() {
		return switch (BotConfig.mineMode) {
			case "tunnel" -> MineJob.Mode.TUNNEL;
			case "finder" -> MineJob.Mode.FINDER;
			default -> MineJob.Mode.STRIP;
		};
	}

	/** Next value in a list (wrapping). */
	private static int cycle(int value, int[] values) {
		int i = 0;
		for (int k = 0; k < values.length; k++)
			if (values[k] == value)
				i = k;
		return values[(i + 1) % values.length];
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 380, 560);
		panelH = Mth.clamp(height - 30, 250, 400);
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		int bw = (panelW - 20 - 8) / 3;
		int x0 = left + 10, x1 = x0 + bw + 4, x2 = x1 + bw + 4;
		int extra = Math.max(0, (panelH - 250) / 4); // spread out on taller screens

		// Entrance.
		int y = top + 34;
		addRenderableWidget(Button.builder(Component.literal("Set entrance here"), b -> {
			LocalPlayer p = Minecraft.getInstance().player;
			net.minecraft.world.level.block.state.BlockState under = p == null ? null : p.level().getBlockState(p.blockPosition().below());
			if (p != null && (!p.onGround() || under.is(net.minecraft.tags.BlockTags.LEAVES) || under.is(net.minecraft.tags.BlockTags.LOGS)))
				// Stairs can't be dug down through a tree (a new world can put you on top of one)
				status = "Stand on the ground, not on a tree, to set the entrance.";
			else if (p != null) {
				BaseData.setMineStart(p.blockPosition(), p.getDirection());
				status = "Mine entrance set at " + BlockPlacer.fmt(p.blockPosition()) + ", digging " + dirName(p.getDirection()) + ".";
			}
			rebuildWidgets();
		}).bounds(x0, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"Stand where the mine should start, facing the way it should dig, and click this. The stairs go down from here in that direction."))).build());
		Button turn = Button.builder(Component.literal("Direction: " + dirName(BaseData.mineDir())), b -> {
			BlockPos s = BaseData.mineStart();
			if (s != null)
				BaseData.setMineStart(s, BaseData.mineDir().getClockWise());
			status = "The mine will dig " + dirName(BaseData.mineDir()) + " (progress reset).";
			rebuildWidgets();
		}).bounds(x1, y, bw, 20).tooltip(Tooltip.create(Component.literal("Which way the stairs and the main tunnel go. Changing it starts the mine over."))).build();
		turn.active = BaseData.mineStart() != null;
		addRenderableWidget(turn);
		Button reset = Button.builder(Component.literal("Reset progress"), b -> {
			BlockPos s = BaseData.mineStart();
			if (s != null)
				BaseData.setMineStart(s, BaseData.mineDir());
			status = "Mine progress reset; the next trip digs new stairs from the entrance.";
			rebuildWidgets();
		}).bounds(x2, y, bw, 20).tooltip(Tooltip.create(Component.literal("Forget the stairs and tunnels dug so far and start again from the entrance."))).build();
		reset.active = BaseData.mineStart() != null && (BaseData.mineBottom() != null || BaseData.mineBranches() > 0);
		addRenderableWidget(reset);

		// Ore chips (drawn by hand, see extractRenderState).
		chipY = top + 72 + extra;
		chipCols = panelW >= 480 ? 5 : 4;
		chipW = (panelW - 20 - (chipCols - 1) * 4) / chipCols;
		chipX = left + 10;

		// How.
		int rows = (Ores.values().length + chipCols - 1) / chipCols;
		y = chipY + rows * 22 + 18 + extra;
		howY = y - 12;
		addRenderableWidget(Button.builder(Component.literal("Style: " + mode().label), b -> {
			BotConfig.mineMode = switch (BotConfig.mineMode) {
				case "strip" -> "tunnel";
				case "tunnel" -> "finder";
				default -> "strip";
			};
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x0, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"Strip mine: a main tunnel with side branches every third block; mines ores it can see in the walls and follows the veins.\n"
						+ "Tunnel: one long corridor, same ore rules.\n"
						+ "Ore finder: Baritone walks straight to the ores it knows about, including hidden ones (like x-ray). Fast, but most servers ban x-ray, so only use it where that's allowed (e.g. singleplayer)."))).build());
		String h = BotConfig.mineY == Integer.MIN_VALUE ? "Auto (Y " + autoY() + ")" : "Y " + BotConfig.mineY;
		addRenderableWidget(Button.builder(Component.literal("Height: " + h), b -> {
			BotConfig.mineY = cycle(BotConfig.mineY, HEIGHTS);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x1, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"The height to mine at. Auto picks the best one for what you ticked: diamonds and redstone near Y -58, gold -16, lapis 0, iron 16, coal and copper 48."))).build());
		Button branch = Button.builder(Component.literal("Branches: " + BotConfig.mineBranch + " long"), b -> {
			BotConfig.mineBranch = cycle(BotConfig.mineBranch, BRANCHES);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x2, y, bw, 20).tooltip(Tooltip.create(Component.literal("How long each side branch of a strip mine is (and each stretch of a tunnel)."))).build();
		branch.active = mode() != MineJob.Mode.FINDER;
		addRenderableWidget(branch);
		y += 22;
		addRenderableWidget(Button.builder(Component.literal(BotConfig.mineTrip == 0 ? "Trip: until full" : "Trip: " + BotConfig.mineTrip + " min"), b -> {
			BotConfig.mineTrip = cycle(BotConfig.mineTrip, TRIPS);
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x0, y, bw, 20).tooltip(Tooltip.create(Component.literal(
				"How long to mine before heading home to unload. It also comes back early when the inventory is full, the pickaxe wears out, or food runs out."))).build());
		addRenderableWidget(Button.builder(Component.literal("Torches: " + (BotConfig.mineTorches ? "ON" : "OFF")), b -> {
			BotConfig.mineTorches = !BotConfig.mineTorches;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x1, y, bw, 20).tooltip(Tooltip.create(Component.literal("Light the stairs and tunnels with torches (crafts some if there's coal and sticks)."))).build());
		addRenderableWidget(Button.builder(Component.literal(BotConfig.mineRepeat ? "Repeat: keep going" : "Repeat: one trip"), b -> {
			BotConfig.mineRepeat = !BotConfig.mineRepeat;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x2, y, bw, 20).tooltip(Tooltip.create(Component.literal("One trip: mine, come home, unload, stop.\nKeep going: after unloading, restock and go again until you press N."))).build());
		y += 22;
		// Out of pickaxes: home and stop (no base: stop right there), or keep going (fetch or make a new one)
		addRenderableWidget(Button.builder(Component.literal(BotConfig.stopNoTools ? "Out of pickaxes: go home and stop" : "Out of pickaxes: get another"), b -> {
			BotConfig.stopNoTools = !BotConfig.stopNoTools;
			BotConfig.save();
			rebuildWidgets();
		}).bounds(x0, y, bw * 2 + 4, 20).tooltip(Tooltip.create(Component.literal(
				"Go home and stop: when the last pickaxe breaks it heads back, unloads in the base chests and stops (with no base set it stops right where it is).\nGet another: it goes home, fetches or makes a new pickaxe, and carries on if Repeat is on."))).build());

		int by = top + panelH - 26;
		Button start = Button.builder(Component.literal("Start mining"), b -> {
			int yy = BotConfig.mineY;
			String error = SurvivalController.mine(mode(), targets(), yy, BotConfig.mineBranch, BotConfig.mineTrip, BotConfig.mineTorches, BotConfig.mineRepeat);
			if (error != null)
				status = error;
			else
				minecraft.setScreen(null);
		}).bounds(x0, by, bw, 20).build();
		start.active = !BotConfig.noMining && BaseData.mineStart() != null && !SurvivalController.isRunning() && !BuildController.isRunning();
		addRenderableWidget(start);
		// (feature request: "like the farm menu's don't farm and don't hunt, add a don't mine button").
		addRenderableWidget(Button.builder(Component.literal(BotConfig.noMining ? "\u00a7cDON'T MINE\u00a7r" : "Mining: allowed"), b -> {
			BotConfig.noMining = !BotConfig.noMining;
			BotConfig.save();
			status = BotConfig.noMining ? "Mining is off: stone, ores and coal can only come from the chests; if the build runs out, I'll say what's missing."
					: "Mining is allowed again.";
			rebuildWidgets();
		}).bounds(x1, by, bw, 20).tooltip(Tooltip.create(Component.literal(
				"DON'T MINE: the bot never digs a mine, in project mode or by hand. Whatever only mining gives (stone, cobblestone, ores, coal) comes from the chests; when it runs out, the project lists what's missing under \"Needs you\"."))).build());
		addRenderableWidget(Button.builder(Component.literal("Back"), b -> onClose()).bounds(x2, by, bw, 20).build());
	}

	/** Y of the "How" section label (depends on how many chip rows there are). */
	private int howY;

	/** The automatic height for the ticked ores. */
	private int autoY() {
		var level = Minecraft.getInstance().level;
		return Ores.autoY(targets(), level != null ? level.getMinBuildHeight() : -64);
	}

	/** "north", "east"... */
	private static String dirName(Direction d) {
		return d.getSerializedName().toLowerCase(Locale.ROOT);
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, 0xFF4AD8E8);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "MINING", left + 10, top + 8, 0xFF9AE8F2, false);
		BlockPos s = BaseData.mineStart();
		String where = s == null ? "No entrance set yet: stand where the mine should start, face the way to dig, and click \"Set entrance here\"."
				: "Entrance " + BlockPlacer.fmt(s) + ", digging " + dirName(BaseData.mineDir())
						+ (BaseData.mineBottom() != null ? " · stairs reach Y " + BaseData.mineBottom().getY() + ", " + BaseData.mineBranches() + " branch pairs done" : " · nothing dug yet");
		// The last button's answer goes here, on the top line: lower down it sat behind the "Out of pickaxes" button
		if (!status.isEmpty())
			g.text(font, clip(status, panelW - 20), left + 10, top + 20, 0xFFE8D27A, false);
		else
			g.text(font, clip(where, panelW - 20), left + 10, top + 20, s == null ? 0xFFE8D27A : 0xFF909090, false);

		g.text(font, "What to mine (click to tick)", left + 10, chipY - 12, 0xFFFFFFFF, false);
		Ores[] all = Ores.values();
		for (int i = 0; i < all.length; i++) {
			int cx = chipX + (i % chipCols) * (chipW + 4), cy = chipY + (i / chipCols) * 22;
			boolean on = BotConfig.mineTargets.contains(all[i].id());
			boolean hover = mouseX >= cx && mouseX < cx + chipW && mouseY >= cy && mouseY < cy + 20;
			g.fill(cx, cy, cx + chipW, cy + 20, on ? 0xFF2D5560 : hover ? 0xFF3A3A3A : 0xFF282828);
			g.fill(cx, cy, cx + chipW, cy + 1, on ? 0xFF4AD8E8 : 0xFF505050);
			g.fakeItem(new ItemStack(all[i].icon), cx + 2, cy + 2);
			g.text(font, clip(all[i].label, chipW - 24), cx + 21, cy + 6, on ? 0xFFFFFFFF : 0xFF9A9A9A, false);
		}
		g.text(font, "How", left + 10, howY, 0xFFFFFFFF, false);
		// Beside "How" (lower down it sat behind the "Out of pickaxes" button)
		if (mode() == MineJob.Mode.FINDER) {
			int nx = left + 10 + font.width("How") + 10;
			g.text(font, clip("Ore finder sees hidden ores (like x-ray): only use it where that's allowed.", left + panelW - 10 - nx), nx, howY,
					0xFFE0A070, false);
		}
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		Ores[] all = Ores.values();
		for (int i = 0; i < all.length; i++) {
			int cx = chipX + (i % chipCols) * (chipW + 4), cy = chipY + (i / chipCols) * 22;
			if (event.x() >= cx && event.x() < cx + chipW && event.y() >= cy && event.y() < cy + 20) {
				String id = all[i].id();
				if (!BotConfig.mineTargets.remove(id))
					BotConfig.mineTargets.add(id);
				BotConfig.save();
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
