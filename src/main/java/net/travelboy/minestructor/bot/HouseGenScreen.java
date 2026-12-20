package net.travelboy.minestructor.bot;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Rotation;

import org.jetbrains.annotations.Nullable;

import java.util.Random;

/**
 * The loading bar behind the Construction tab's "Random house" button (user: "feel free to give it more time,
 * like a loading bar in game when the player clicks random house").
 *
 * <p>On opening: reads the ground round the player ({@link HouseGenerator#sampleTerrain}, game thread), then designs on a
 * background thread ({@link MedievalHouse#design}: {@link #CANDIDATES} complete house designs, each judged, the best
 * kept), showing the progress and what it's working on. When it's done the game thread writes the schematic and places
 * it ({@link HouseGenerator#place}), the screen closes and the result goes to chat. Cancel closes it and drops the result.
 */
public final class HouseGenScreen extends net.travelboy.minestructor.compat.CompatScreen {
	static final int CANDIDATES = 48;

	private final @Nullable Screen parent;
	private volatile double fraction = 0;
	private volatile String stage = "Looking at the ground";
	private volatile boolean cancelled = false;
	private boolean started = false;
	private long startMs;
	private @Nullable String error;

	public HouseGenScreen(@Nullable Screen parent) {
		super(Component.literal("Designing a house"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		addRenderableWidget(Button.builder(Component.literal("Cancel"), b -> {
			cancelled = true;
			minecraft.setScreen(parent);
		}).bounds(width / 2 - 50, height / 2 + 40, 100, 20).build());
		if (started)
			return;
		started = true;
		startMs = System.currentTimeMillis();
		LocalPlayer p = minecraft.player;
		if (p == null || minecraft.level == null) {
			error = "Not in a world.";
			return;
		}
		BlockPos feet = p.blockPosition();
		Rotation rot = HouseGenerator.rotationFor(p.getDirection());
		int[][] drop = HouseGenerator.sampleTerrain(minecraft.level, feet);
		MedievalHouse.Terrain terrain = HouseGenerator.terrainFor(drop, rot);
		int seed = new Random().nextInt(1_000_000);
		Thread t = new Thread(() -> {
			try {
				MedievalHouse.Result res = MedievalHouse.design(seed, CANDIDATES, terrain, (f, s) -> {
					fraction = f;
					stage = s;
				});
				Minecraft.getInstance().execute(() -> finish(res, rot, feet));
			} catch (Throwable ex) {
				Minecraft.getInstance().execute(() -> error = "Designing failed: " + ex);
			}
		}, "Minestructor house designer");
		t.setDaemon(true);
		t.start();
	}

	/** Game thread: save and place the design, close, and report. */
	private void finish(MedievalHouse.Result res, Rotation rot, BlockPos feet) {
		if (cancelled)
			return;
		fraction = 1;
		stage = "Saving the schematic";
		String msg;
		try {
			msg = HouseGenerator.place(res, rot, feet);
		} catch (Throwable ex) {
			msg = "Couldn't place the house: " + ex;
		}
		BuildController.say(Component.literal(msg).withStyle(ChatFormatting.AQUA));
		if (minecraft.screen == this)
			minecraft.setScreen(null);
	}

	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		int w = Math.min(360, width - 40), h = 110;
		int x = (width - w) / 2, y = height / 2 - 60;
		g.fill(x, y, x + w, y + h, 0xE0181818);
		g.fill(x, y, x + w, y + 1, 0xFFD8A060);
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		int w = Math.min(360, width - 40);
		int x = (width - w) / 2, y = height / 2 - 60;
		g.text(font, "DESIGNING A HOUSE", x + 10, y + 8, 0xFFE8C090, false);
		if (error != null) {
			g.text(font, clip(error, w - 20), x + 10, y + 30, 0xFFFF7070, false);
		} else {
			// the bar
			int bx = x + 10, by = y + 26, bw = w - 20, bh = 10;
			g.fill(bx, by, bx + bw, by + bh, 0xFF303030);
			int fill = (int) Math.round(bw * Mth.clamp(fraction, 0, 1));
			g.fill(bx, by, bx + fill, by + bh, 0xFF8FCF6F);
			g.fill(bx, by, bx + fill, by + 1, 0xFFB8F098);
			String pct = (int) Math.round(fraction * 100) + "%";
			g.text(font, pct, bx + bw - font.width(pct), by + bh + 4, 0xFFA0A0A0, false);
			g.text(font, clip(stage, bw - 40), bx, by + bh + 4, 0xFFFFFFFF, false);
			String[] tips = { "Stone footings, timber frames, steep roofs...", "Shutters, window boxes, a chimney with a fire...", "Furnishing the rooms...",
					"Picking the best of " + CANDIDATES + " designs..." };
			int tip = (int) ((System.currentTimeMillis() - startMs) / 1800 % tips.length);
			g.text(font, tips[tip], bx, by + bh + 18, 0xFF8A8A8A, false);
		}
		super.extractRenderState(g, mouseX, mouseY, a);
	}

	private String clip(String s, int width) {
		if (font.width(s) <= width)
			return s;
		return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))) + "…";
	}

	@Override
	public void onClose() {
		cancelled = true;
		minecraft.setScreen(parent);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
