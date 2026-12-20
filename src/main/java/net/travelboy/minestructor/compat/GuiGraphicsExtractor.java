package net.travelboy.minestructor.compat;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;

/**
 * The few drawing calls Minestructor makes, under their Minecraft 26.x names, on top of 1.21.1's {@link GuiGraphics}.
 * Keeps the screen code the same on every branch.
 */
public final class GuiGraphicsExtractor {
	private final GuiGraphics g;

	public GuiGraphicsExtractor(GuiGraphics g) {
		this.g = g;
	}

	public GuiGraphics raw() {
		return g;
	}

	public void text(Font font, String s, int x, int y, int color, boolean shadow) {
		g.drawString(font, s, x, y, color, shadow);
	}

	public void text(Font font, Component s, int x, int y, int color, boolean shadow) {
		g.drawString(font, s, x, y, color, shadow);
	}

	public void text(Font font, FormattedCharSequence s, int x, int y, int color, boolean shadow) {
		g.drawString(font, s, x, y, color, shadow);
	}

	public void fill(int x1, int y1, int x2, int y2, int color) {
		g.fill(x1, y1, x2, y2, color);
	}

	public void fakeItem(ItemStack stack, int x, int y) {
		g.renderFakeItem(stack, x, y);
	}

	public void enableScissor(int x1, int y1, int x2, int y2) {
		g.enableScissor(x1, y1, x2, y2);
	}

	public void disableScissor() {
		g.disableScissor();
	}

	public int guiWidth() {
		return g.guiWidth();
	}

	public int guiHeight() {
		return g.guiHeight();
	}
}
