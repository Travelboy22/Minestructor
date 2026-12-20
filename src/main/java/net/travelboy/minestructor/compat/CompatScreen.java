package net.travelboy.minestructor.compat;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * A {@link Screen} with Minecraft 26.x's method names (extractRenderState, extractBackground, event-based mouse and key
 * handlers), mapped onto 1.21.1's. Minestructor's screens extend this so their code is the same on every branch.
 */
public abstract class CompatScreen extends Screen {
	protected CompatScreen(Component title) {
		super(title);
	}

	/** True while the screen's own drawing runs: 1.21.1's Screen.render would draw the background again over it. */
	private boolean drawing = false;

	/** 26.x order: the background first, then the screen's own drawing (which ends with the widgets). */
	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		extractBackground(new GuiGraphicsExtractor(g), mouseX, mouseY, partialTick);
		drawing = true;
		try {
			extractRenderState(new GuiGraphicsExtractor(g), mouseX, mouseY, partialTick);
		} finally {
			drawing = false;
		}
	}

	@Override
	public void renderBackground(GuiGraphics g) {
		if (drawing)
			return; // already drawn, under everything
		extractBackground(new GuiGraphicsExtractor(g), 0, 0, 0f);
	}

	/** Background, then the widgets (1.21.1's Screen.render draws the background itself first). */
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		super.render(g.raw(), mouseX, mouseY, partialTick);
	}

	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		super.renderBackground(g.raw()); // 1.20.1: just the dimmed backdrop
	}

	/** The dimmed backdrop behind a menu (26.x name). */
	public void extractTransparentBackground(GuiGraphicsExtractor g) {
		super.renderBackground(g.raw()); // 1.20.1
	}

	/** 1.20.1 scrolls with one amount; 1.20.2+ (and the screens) with horizontal and vertical. */
	@Override
	public boolean mouseScrolled(double x, double y, double delta) {
		return mouseScrolled(x, y, 0, delta);
	}

	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		return super.mouseScrolled(x, y, scrollY);
	}

	@Override
	public boolean mouseClicked(double x, double y, int button) {
		return mouseClicked(new MouseButtonEvent(x, y, button), false);
	}

	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		return super.mouseClicked(event.x(), event.y(), event.button());
	}

	@Override
	public boolean mouseReleased(double x, double y, int button) {
		return mouseReleased(new MouseButtonEvent(x, y, button));
	}

	public boolean mouseReleased(MouseButtonEvent event) {
		return super.mouseReleased(event.x(), event.y(), event.button());
	}

	@Override
	public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
		return mouseDragged(new MouseButtonEvent(x, y, button), dx, dy);
	}

	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		return super.mouseDragged(event.x(), event.y(), event.button(), dx, dy);
	}

	@Override
	public boolean keyPressed(int key, int scancode, int modifiers) {
		return keyPressed(new KeyEvent(key, scancode, modifiers));
	}

	public boolean keyPressed(KeyEvent event) {
		return super.keyPressed(event.key(), event.scancode(), event.modifiers());
	}
}
