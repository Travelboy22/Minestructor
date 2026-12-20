package net.travelboy.minestructor.bot;

import net.minecraft.ChatFormatting;
import com.mojang.blaze3d.platform.InputConstants;

import net.travelboy.minestructor.compat.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.InBedChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;

import org.lwjgl.glfw.GLFW;

/**
 * Freecam: watch the bot from a camera you fly around with WASD (key J, rebindable in Controls), while
 * the player itself carries on exactly as before.
 *
 * <h2>What changes, and what doesn't</h2>
 * Only what is drawn. The camera is moved after the game has placed it at the player's eyes
 * ({@code mixin/CameraFreecamMixin}), so the player's real position and head rotation, its crosshair
 * target ({@code Minecraft#hitResult}, which comes from the player, not the camera), Baritone, the
 * placer's aiming and every click stay untouched. The mouse turns the camera instead of the player
 * ({@code mixin/MouseFreecamMixin}). The movement keys (forward/back/left/right, jump, sneak, sprint,
 * whatever they're bound to) fly the camera and never reach the player ({@code mixin/KeyFreecamMixin}
 * stops your key presses from pressing the game's movement keys; the placer's own key presses for
 * shuffling into position go straight to the keys and still work). The scroll wheel sets the flying
 * speed instead of the hotbar slot; mouse clicks on the world are swallowed. While it's on, the hand,
 * the crosshair, and the chests/furnaces/crafting tables the bot opens (and the in-bed chat) are not
 * drawn; they still work, just invisibly. The player's own inventory and the chat don't open at all while it's on
 * (opened unseen, they stopped the bot); press J first to use them.
 *
 * <h2>Camera</h2>
 * Forward/back/left/right fly along where the camera looks (level, like spectator mode), jump goes
 * up, sneak goes down, sprint doubles the speed; scroll sets the speed (1 to 20 blocks a second,
 * default 6). The camera passes through blocks but stays within {@link #MAX_RANGE} blocks of the
 * player (96; it was 48): the chunks drawn are the player's, so past the view distance the far side may
 * simply not be drawn (nothing else changes). Seizure-safety requirement:
 * everything is eased, nothing jumps. Switching on, it starts at the eyes and drifts back a few
 * blocks over about half a second; switching off, it glides back to the eyes; speeding up, stopping
 * and turning are smoothed.
 *
 * <h2>Why</h2>
 * Feature request: "a key and mode that's freecam, so I can watch the bot build from afar, not
 * too far, and it shouldn't affect anything like the player turning its head to place stuff or
 * accessing inventories; it just wouldn't show that stuff in freecam mode"; then "can it be moved by
 * WASD instead, and it just doesn't affect the player when I use those keys".
 *
 * <h2>Porting notes</h2>
 * The mixins target {@code Camera#alignWithEntity(float)} (end), {@code MouseHandler#turnPlayer(double)}
 * (start) and the static {@code KeyMapping#set(InputConstants.Key, boolean)} (start). Keys are read
 * with {@code InputConstants.isKeyDown}. NeoForge events: {@code RenderHandEvent},
 * {@code RenderGuiOverlayEvent.Pre} ({@code VanillaGuiOverlay.CROSSHAIR}), {@code ScreenEvent.Render.Pre},
 * {@code InputEvent.MouseScrollingEvent}, {@code InputEvent.MouseButton.Pre}, all cancellable.
 */
public final class Freecam {
	/** How far from the player's eyes the camera may go, and how far back it starts. */
	static final double MAX_RANGE = 96, START_BACK = 4; // 96 (was 48), "double the distance the freecam can go"
	/** Flying speed limits and default (blocks per second). */
	static final double MIN_SPEED = 1, MAX_SPEED = 20, DEFAULT_SPEED = 6;
	/** Easing rates (per second): switching on/off, turning, speeding up/stopping. */
	private static final double BLEND_RATE = 5, TURN_RATE = 20, MOVE_RATE = 8;

	private static boolean enabled = false;
	/** 0 = normal view, 1 = fully in freecam (eased). */
	private static double blend = 0;
	private static float yaw, pitch, shownYaw, shownPitch;
	private static double speed = DEFAULT_SPEED;
	/** The free camera's own position and velocity (blocks / second). */
	private static Vec3 pos = Vec3.ZERO, vel = Vec3.ZERO;
	private static long lastNanos = 0;
	/** Results of the last {@link #update}, read by the camera mixin. */
	private static Vec3 camPos = Vec3.ZERO;
	private static float camYaw, camPitch;
	private static boolean camDetached;

	private Freecam() {
	}

	/**
	 * (feature request: "in freecam the player hitbox should be highlighted so the freecam can always see
	 * where the player is, with a setting to turn it off"): true if {@code entity} should get the glowing outline
	 * (the same one the Glowing effect gives, visible through walls): the local player, while freecam is on and
	 * "Freecam outline" is on in the options. Asked by {@code mixin/GlowFreecamMixin}; only the drawing changes.
	 */
	public static boolean outlines(net.minecraft.world.entity.Entity entity) {
		return enabled && BotConfig.freecamHighlight && entity == Minecraft.getInstance().player;
	}

	/** True while freecam is switched on (it may still be gliding in). */
	public static boolean enabled() {
		return enabled;
	}

	/** True while the camera is moved at all (on, or still gliding back after switching off). */
	public static boolean moving() {
		return enabled || blend > 0.001;
	}

	/** Toggles freecam (the J key). */
	public static void toggle() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null)
			return;
		if (enabled) {
			enabled = false;
			return;
		}
		enabled = true;
		if (blend < 0.001) {
			// Start exactly at the normal view (same eyes, same direction), a few blocks back so the bot is in
			// view; the blend makes the move gradual.
			yaw = shownYaw = mc.player.getYRot();
			pitch = shownPitch = Mth.clamp(mc.player.getXRot(), -89f, 89f);
			pos = mc.player.getEyePosition().add(forward(yaw, pitch).scale(-START_BACK));
			vel = Vec3.ZERO;
		}
		lastNanos = 0;
		// Movement keys you were already holding stop moving the player now (they fly the camera instead).
		for (KeyMapping k : new KeyMapping[]{mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight, mc.options.keyJump, mc.options.keySprint})
			if (held(k))
				k.setDown(false);
		BuildController.say(Component.literal("Freecam on: WASD to fly, space/shift up and down, mouse to look, scroll for speed. Press J to go back.")
				.withStyle(ChatFormatting.GRAY));
	}

	/** Switches freecam off (N, leaving the world): glides back to the normal view. */
	public static void off() {
		enabled = false;
	}

	/** Mouse movement while freecam is on (from {@code MouseFreecamMixin}): turns the camera, not the player. */
	public static void mouse(double dx, double dy) {
		Minecraft mc = Minecraft.getInstance();
		double ss = mc.options.sensitivity().get() * 0.6 + 0.2;
		double sens = ss * ss * ss * 8.0;
		double x = dx * sens * 1 /* 1.21.1 has no horizontal invert */;
		double y = dy * sens * (mc.options.invertYMouse().get() ? -1 : 1);
		yaw += (float) (x * 0.15);
		pitch = Mth.clamp(pitch + (float) (y * 0.15), -89f, 89f);
	}

	/**
	 * Called by the camera mixin every frame, after the game put the camera at the player's eyes.
	 * Flies the camera from the movement keys, eases everything (see the class comment) and works out
	 * where the camera goes.
	 *
	 * @param eyes      the player's interpolated eye position this frame
	 * @param viewYaw   the normal view's yaw (the player's head)
	 * @param viewPitch the normal view's pitch
	 * @param entity    the camera entity (unused for now; kept for the mixin's call)
	 */
	public static void update(Vec3 eyes, float viewYaw, float viewPitch, Entity entity) {
		long now = System.nanoTime();
		double dt = lastNanos == 0 ? 0 : Math.min(0.1, (now - lastNanos) / 1e9);
		lastNanos = now;
		lookBehindScreen();
		blend += ((enabled ? 1 : 0) - blend) * ease(BLEND_RATE, dt);
		if (!enabled && blend < 0.001)
			blend = 0;
		double turn = ease(TURN_RATE, dt);
		shownYaw += Mth.wrapDegrees(yaw - shownYaw) * turn;
		shownPitch += (pitch - shownPitch) * turn;

		// Fly: wanted velocity from the keys, eased in and out.
		Vec3 want = enabled ? keysVelocity() : Vec3.ZERO;
		vel = vel.lerp(want, ease(MOVE_RATE, dt));
		pos = pos.add(vel.scale(dt));
		Vec3 off = pos.subtract(eyes);
		if (off.length() > MAX_RANGE) {
			pos = eyes.add(off.normalize().scale(MAX_RANGE)); // stay near the player
			vel = Vec3.ZERO;
		}

		// Blend between the normal view and the free camera.
		camYaw = viewYaw + Mth.wrapDegrees(shownYaw - viewYaw) * (float) blend;
		camPitch = viewPitch + (shownPitch - viewPitch) * (float) blend;
		camPos = eyes.lerp(pos, blend);
		camDetached = camPos.distanceTo(eyes) > 0.6; // closer than that the player's own head would fill the view
	}

	/** The velocity the movement keys ask for (level forward/sideways from the camera's yaw, up/down). */
	private static Vec3 keysVelocity() {
		Minecraft mc = Minecraft.getInstance();
		if ((mc.screen != null && !hiddenScreen()) || !mc.isWindowActive())
			return Vec3.ZERO;
		double f = (held(mc.options.keyUp) ? 1 : 0) - (held(mc.options.keyDown) ? 1 : 0);
		double r = (held(mc.options.keyRight) ? 1 : 0) - (held(mc.options.keyLeft) ? 1 : 0);
		double u = (held(mc.options.keyJump) ? 1 : 0) - (held(mc.options.keyShift) ? 1 : 0);
		if (f == 0 && r == 0 && u == 0)
			return Vec3.ZERO;
		double y = Math.toRadians(shownYaw);
		Vec3 fwd = new Vec3(-Math.sin(y), 0, Math.cos(y));
		Vec3 right = new Vec3(-Math.cos(y), 0, -Math.sin(y));
		Vec3 dir = fwd.scale(f).add(right.scale(r)).add(0, u, 0);
		double s = speed * (held(mc.options.keySprint) ? 2 : 1);
		return dir.normalize().scale(s);
	}

	/** True if the physical key bound to {@code k} is held (read straight from the keyboard). */
	private static boolean held(KeyMapping k) {
		InputConstants.Key key = k.getKey();
		if (key.getType() != InputConstants.Type.KEYSYM || key.getValue() == InputConstants.UNKNOWN.getValue())
			return false;
		return InputConstants.isKeyDown(Minecraft.getInstance().getWindow().getWindow(), key.getValue());
	}

	/**
	 * True while freecam is on and the open screen is one freecam hides (a chest, furnace, table the bot
	 * opened, or the in-bed chat).
	 */
	static boolean hiddenScreen() {
		Screen sc = Minecraft.getInstance().screen;
		return enabled && (sc instanceof AbstractContainerScreen<?> || sc instanceof InBedChatScreen);
	}

	/** Whether freecam itself is holding the mouse while a hidden screen is open, and the last cursor position. */
	private static boolean holdingMouse = false;
	private static double lastX, lastY;

	/**
	 * (test feedback: "I lost mouse control when the player went to sleep in the bed"): any screen frees the
	 * cursor and stops the mouse turning the view; the in-bed chat stays open all night (and chests stay open
	 * a while). While freecam hides such a screen, freecam holds the mouse itself (cursor hidden and
	 * captured, without closing the screen, which would get the player out of bed) and turns the camera
	 * from the cursor's movement. When the screen closes the game grabs the mouse as usual; switching
	 * freecam off with the screen still open hands the cursor back.
	 */
	private static void lookBehindScreen() {
		Minecraft mc = Minecraft.getInstance();
		boolean want = hiddenScreen() && !MouseFree.isFree() && mc.isWindowActive();
		if (want && !holdingMouse) {
			holdingMouse = true;
			lastX = mc.mouseHandler.xpos();
			lastY = mc.mouseHandler.ypos();
			InputConstants.grabOrReleaseMouse(mc.getWindow().getWindow(), GLFW.GLFW_CURSOR_DISABLED, lastX, lastY);
			return;
		}
		if (!want && holdingMouse) {
			holdingMouse = false;
			if (mc.screen != null) // freecam off (or window lost focus) with the screen still open: give the cursor back
				InputConstants.grabOrReleaseMouse(mc.getWindow().getWindow(), GLFW.GLFW_CURSOR_NORMAL, mc.mouseHandler.xpos(), mc.mouseHandler.ypos());
			return;
		}
		if (holdingMouse) {
			double x = mc.mouseHandler.xpos(), y = mc.mouseHandler.ypos();
			mouse(x - lastX, y - lastY);
			lastX = x;
			lastY = y;
		}
	}

	/** Clicks never reach a screen freecam hides (no hidden "Leave Bed" or slot clicks). */
	public static void onScreenClick(ScreenEvent.MouseButtonPressed.Pre event) {
		if (hiddenScreen())
			event.setCanceled(true);
	}

	/** Nor releases. */
	public static void onScreenRelease(ScreenEvent.MouseButtonReleased.Pre event) {
		if (hiddenScreen())
			event.setCanceled(true);
	}

	/** The movement keys fly the camera instead of going to a hidden screen; Escape still works. */
	public static void onScreenKey(ScreenEvent.KeyPressed.Pre event) {
		if (hiddenScreen() && swallowsKeyCode(event.getKeyCode()))
			event.setCanceled(true);
	}

	/** No typing into the hidden in-bed chat (WASD and space would end up in its text box). */
	public static void onScreenChar(ScreenEvent.CharacterTyped.Pre event) {
		if (hiddenScreen())
			event.setCanceled(true);
	}

	/** True if a key code is bound to one of the movement keys freecam uses. */
	private static boolean swallowsKeyCode(int code) {
		Minecraft mc = Minecraft.getInstance();
		for (KeyMapping k : new KeyMapping[]{mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight, mc.options.keyJump, mc.options.keyShift,
				mc.options.keySprint})
			if (k.getKey().getType() == InputConstants.Type.KEYSYM && k.getKey().getValue() == code)
				return true;
		return false;
	}

	/**
	 * True if a press of {@code key} must not reach the game's key bindings (from {@code KeyFreecamMixin}):
	 * while freecam is on, the keys bound to moving the player fly the camera instead.
	 */
	public static boolean swallowsKey(InputConstants.Key key) {
		if (!enabled || Minecraft.getInstance().screen != null)
			return false;
		Minecraft mc = Minecraft.getInstance();
		for (KeyMapping k : new KeyMapping[]{mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight, mc.options.keyJump, mc.options.keyShift,
				mc.options.keySprint})
			if (k.getKey().equals(key))
				return true;
		return false;
	}

	/** Where the camera goes this frame (after {@link #update}). */
	public static Vec3 position() {
		return camPos;
	}

	public static float yaw() {
		return camYaw;
	}

	public static float pitch() {
		return camPitch;
	}

	/** True when the player's body should be drawn (the camera is away from its head). */
	public static boolean detached() {
		return camDetached;
	}

	/** Leaving the world: back to normal at once (nothing to glide back to). */
	static void reset() {
		enabled = false;
		blend = 0;
		vel = Vec3.ZERO;
		lastNanos = 0;
	}

	/** Every client tick: drop out when there's no player (left the world). */
	static void tick() {
		if (Minecraft.getInstance().player == null && (enabled || blend > 0))
			reset();
	}

	// ------------------------------------------------------------------ events

	/** No hand in freecam. */
	public static void onRenderHand(RenderHandEvent event) {
		if (moving())
			event.setCanceled(true);
	}

	/** No crosshair in freecam (it's where the player looks, not the camera). */
	public static void onGuiLayer(RenderGuiOverlayEvent.Pre event) {
		if (enabled && VanillaGuiOverlay.CROSSHAIR.id().equals(event.getOverlay().id()))
			event.setCanceled(true);
	}

	/**
	 * (feature request: "in freecam I can still open the inventory when I can't see it, and that stops it from
	 * building, and it also stops when I open the text chat; disable opening chat and inventory in freecam"): while
	 * freecam is on, the player's own inventory (survival or creative) and the chat (T, or / for a command) don't open.
	 * The bot never opens those itself; the in-bed chat the game opens when the bot lies down still opens, and the
	 * bot's chests, furnaces and tables are untouched.
	 */
	public static void onScreenOpening(ScreenEvent.Opening event) {
		if (!enabled)
			return;
		Screen s = event.getNewScreen();
		if ((s instanceof net.minecraft.client.gui.screens.ChatScreen && !(s instanceof InBedChatScreen))
				|| s instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen
				|| s instanceof net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen)
			event.setCanceled(true);
	}

	/** Chests, furnaces, tables (any container screen) and the in-bed chat aren't drawn in freecam. */
	public static void onScreenRender(ScreenEvent.Render.Pre event) {
		if (hiddenScreen())
			event.setCanceled(true);
	}

	/** Scroll sets the flying speed instead of changing the hotbar slot. */
	public static void onScroll(InputEvent.MouseScrollingEvent event) {
		if (!enabled)
			return;
		speed = Mth.clamp(speed + event.getScrollDelta(), MIN_SPEED, MAX_SPEED);
		event.setCanceled(true);
	}

	/** Clicks on the world do nothing in freecam (no accidental breaking or using). */
	public static void onMouseButton(InputEvent.MouseButton.Pre event) {
		if (enabled && Minecraft.getInstance().screen == null)
			event.setCanceled(true);
	}

	/** Small static banner at the top while freecam is on (no flashing). */
	public static void renderHud(GuiGraphicsExtractor g, DeltaTracker delta) {
		Minecraft mc = Minecraft.getInstance();
		if (!enabled || mc.options.hideGui || mc.player == null)
			return;
		String text = "Freecam: WASD fly, mouse look, scroll speed (" + (int) speed + "), J back";
		int w = mc.font.width(text);
		int x = (mc.getWindow().getGuiScaledWidth() - w) / 2;
		int y = MouseFree.isFree() ? 18 : 3;
		g.fill(x - 4, y, x + w + 4, y + 12, 0xA0101010);
		g.text(mc.font, text, x, y + 2, 0xFF9FD3E8, false);
	}

	/** Exponential easing factor for a rate (per second) over {@code dt} seconds. */
	private static double ease(double rate, double dt) {
		return 1 - Math.exp(-rate * dt);
	}

	/** The look direction for a yaw/pitch (Minecraft's convention). */
	private static Vec3 forward(float yawDeg, float pitchDeg) {
		double y = Math.toRadians(yawDeg), p = Math.toRadians(pitchDeg);
		return new Vec3(-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p));
	}
}
