package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;

import net.travelboy.minestructor.MinestructorMod;

/**
 * Turns off one noisy debug logger that isn't ours.
 *
 * <h2>What</h2>
 * Once, on the first client tick, sets the Fabric-API networking loggers
 * ({@code ClientPlayNetworkAddon for <name>} and its three siblings) to INFO, so their per-packet
 * DEBUG lines stop. Warnings and errors from them still show.
 *
 * <h2>Why</h2>
 * Test feedback: spam of "Handling inbound packet from channel with name
 * neoforge:auxiliary_light_data". That line is a DEBUG message from Forgified Fabric API (pulled in by
 * Forgematica), logged for every custom packet; NeoForge sends one light-data packet with every chunk,
 * so walking around produced ~2000 lines per session in debug.log and the dev console. Minestructor
 * sends no packets on that channel; this only hides the message. Harmless either way.
 *
 * <p>
 * (log watch: latest.log grew to 684 MB in 14 minutes in a fresh world): Minecraft's OpenGL debug callback
 * ({@code com.mojang.blaze3d.opengl.GlDebug}) logged "OpenGL debug message: id=1014, source=API, type=ERROR ... No
 * detailed debug message due to a non-debug context" about 60 times a frame from the moment the world loaded, at INFO.
 * Not from Minestructor (it draws only GUI rectangles through GuiGraphics); most likely the schematic overlay renderer,
 * which in a fresh world draws every block of the schematic. The context gives no detail to act on, and writing ~4000
 * lines a second slowed the game and filled the disk, so that logger is set to WARN (its INFO lines stop).
 *
 * <h2>Porting notes</h2>
 * The logger name includes the player's name (Fabric API's {@code AbstractNetworkAddon}). Log4j2
 * {@code Configurator.setLevel(String, Level)} (called by reflection) also applies to loggers created later.
 */
final class LogQuiet {
	private static boolean done = false;

	private LogQuiet() {
	}

	/** Called every client tick; does its work once. */
	static void tick() {
		if (done)
			return;
		done = true;
		try {
			// Reflection, so the build doesn't depend on log4j-core being on the compile classpath.
			Class<?> level = Class.forName("org.apache.logging.log4j.Level");
			Object info = level.getField("INFO").get(null);
			java.lang.reflect.Method setLevel = Class.forName("org.apache.logging.log4j.core.config.Configurator").getMethod("setLevel", String.class, level);
			String name = Minecraft.getInstance().getUser().getName();
			for (String side : new String[] { "ClientPlay", "ServerPlay", "ClientConfiguration", "ServerConfiguration" })
				setLevel.invoke(null, side + "NetworkAddon for " + name, info);
			setLevel.invoke(null, "com.mojang.blaze3d.opengl.GlDebug", level.getField("WARN").get(null));
		} catch (Throwable t) {
			MinestructorMod.LOGGER.debug("Minestructor: couldn't quiet the network debug log", t);
		}
	}
}
