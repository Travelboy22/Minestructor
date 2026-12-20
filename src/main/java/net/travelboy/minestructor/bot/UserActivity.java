package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;

/**
 * Whether the real player is using a screen right now (typing in chat, in a menu, in their
 * inventory).
 *
 * <h2>Why it exists</h2>
 * The bot opens chests, furnaces and crafting tables by right-clicking them. Opening a container
 * replaces whatever screen is open, so if the player was halfway through typing a chat message the
 * message would be lost, and an open inventory would slam shut. Every job checks
 * {@link #screenOpen()} right before it would right-click a container (see {@link BlockVisit},
 * {@link RestockTrip}, {@link SmeltJob}, {@link CraftJob}) and simply waits, showing
 * {@link #waitingText()} in the sidebar, until the player closes the screen. The job then carries
 * on by itself.
 *
 * <h2>Caveat</h2>
 * {@code mc.gui.screen() != null} is also true while the bot's OWN container screen is open, so callers
 * only use this check before opening a container, never while one of their own is open.
 */
public final class UserActivity {
	private UserActivity() {
	}

	/**
	 * True when any screen is open (chat, pause menu, inventory, the Minestructor menu...). Only
	 * meaningful when the bot itself has no container open.
	 */
	public static boolean screenOpen() {
		return Minecraft.getInstance().gui.screen() != null;
	}

	/** True when the open screen is the chat box, so the status line can say "finish typing". */
	public static boolean typing() {
		return Minecraft.getInstance().gui.screen() instanceof ChatScreen;
	}

	/** Status text for the sidebar while a job is paused waiting for the player's screen to close. */
	public static String waitingText() {
		return typing() ? "Waiting for you to finish typing" : "Waiting for you to close the menu";
	}
}
