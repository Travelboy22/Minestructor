package net.travelboy.minestructor.bot;

import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import net.neoforged.neoforge.client.event.InputEvent;

/**
 * "Free mouse" mode: gives the player their mouse back while the bot keeps working, so they can use
 * other programs (key K, rebindable in Controls).
 *
 * <h2>Why</h2>
 * Opening chat (or any screen) to get the cursor makes the bot wait at every chest, crafting table,
 * door and bed ({@link UserActivity}: a container opening would replace the screen and lose a typed
 * message). In free mode NO screen is open, so nothing waits: the game simply doesn't hold the
 * mouse. The bot never used the real mouse anyway; it aims by setting the camera rotation itself
 * ({@link SmoothLook}), and the vanilla crosshair in the middle of the screen still shows exactly
 * where it is looking.
 *
 * <h2>How</h2>
 * <ul>
 *   <li>On: {@code MouseHandler#releaseMouse()} shows the cursor; "pause on lost focus" is switched
 *       off (and put back afterwards) so the game doesn't open the pause menu when you click into
 *       another window.</li>
 *   <li>While on: every tick the mouse is released again if the game grabbed it (vanilla grabs it
 *       whenever a screen closes, e.g. after the bot used a chest); clicks on the game window with
 *       no screen open are swallowed ({@link #onMouseButton}), so clicking into the window to focus
 *       it neither grabs the mouse nor punches a block.</li>
 *   <li>Off (K again, N, leaving the world): the mouse is grabbed again and the setting restored.</li>
 *   <li>A small static banner at the top of the screen says the mouse is free and how to get it back
 *       (no flashing, seizure-safety requirement).</li>
 * </ul>
 *
 * <h2>Porting notes</h2>
 * {@code MouseHandler#releaseMouse/grabMouse/isMouseGrabbed}, {@code Options#pauseOnLostFocus},
 * NeoForge {@code InputEvent.MouseButton.Pre} (cancelable). Vanilla's {@code grabMouse} does nothing
 * while the game window isn't focused, so working in another program is never interrupted.
 */
public final class MouseFree {
	private static boolean free = false;
	private static boolean savedPauseOnLostFocus = true;

	private MouseFree() {
	}

	/** True while the mouse is given to the player. */
	public static boolean isFree() {
		return free;
	}

	/** Toggles free mode (the K key). */
	public static void toggle() {
		if (free)
			off();
		else
			on();
	}

	/** Releases the mouse (see the class comment). */
	public static void on() {
		Minecraft mc = Minecraft.getInstance();
		if (free || mc.player == null)
			return;
		free = true;
		savedPauseOnLostFocus = mc.options.pauseOnLostFocus;
		mc.options.pauseOnLostFocus = false;
		mc.mouseHandler.releaseMouse();
		BuildController.say(Component.literal("Mouse released: the bot keeps working, use your mouse elsewhere. Press K in the game to take it back.")
				.withStyle(ChatFormatting.GRAY));
	}

	/** Takes the mouse back and restores "pause on lost focus". */
	public static void off() {
		if (!free)
			return;
		free = false;
		Minecraft mc = Minecraft.getInstance();
		mc.options.pauseOnLostFocus = savedPauseOnLostFocus;
		if (mc.gui.screen() == null && mc.player != null)
			mc.mouseHandler.grabMouse();
	}

	/** Every client tick: keep the mouse released while free (vanilla re-grabs it when a screen closes). */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		if (!free)
			return;
		if (mc.player == null) {
			off();
			return;
		}
		if (mc.gui.screen() == null && mc.mouseHandler.isMouseGrabbed())
			mc.mouseHandler.releaseMouse();
	}

	/**
	 * Swallows mouse clicks on the game window while free and no screen is open, so a click that only
	 * meant to focus the window doesn't grab the mouse or hit something. Screens (the menu, chests the
	 * player opens) still get their clicks.
	 */
	public static void onMouseButton(InputEvent.MouseButton.Pre event) {
		if (free && Minecraft.getInstance().gui.screen() == null)
			event.setCanceled(true);
	}

	/** HUD banner while free (static text, top centre). */
	public static void renderHud(GuiGraphicsExtractor g, DeltaTracker delta) {
		Minecraft mc = Minecraft.getInstance();
		if (!free || mc.gui.hud.isHidden() || mc.player == null)
			return;
		String text = "Mouse free: press K to take it back";
		int w = mc.font.width(text);
		int x = (mc.getWindow().getGuiScaledWidth() - w) / 2;
		g.fill(x - 4, 3, x + w + 4, 15, 0xA0101010);
		g.text(mc.font, text, x, 5, 0xFFE8D27A, false);
	}
}
