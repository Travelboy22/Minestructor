package net.travelboy.minestructor.bot;

import fi.dy.masa.malilib.config.ConfigManager;
import fi.dy.masa.malilib.event.InputEventHandler;

import net.travelboy.minestructor.MinestructorMod;

import java.util.Set;

/**
 * Makes sure Litematica (and MaLiLib) actually set themselves up at game start.
 *
 * <h2>What</h2>
 * Once, on the first client tick (the title screen), checks MaLiLib's config manager for the
 * "litematica" and "malilib" config handlers. Each one is missing only if that mod's
 * {@code registerModHandlers()} never ran; then it is run here, the configs are loaded and the hotkeys
 * refreshed, exactly what MaLiLib's own {@code InitializationHandler.onGameInitDone()} does.
 *
 * <h2>Why</h2>
 * Bug report: "litematica isn't loading" / "it's like the mod didn't load". The log showed Litematica's
 * classes loaded but its setup never ran (no config load, no world hooks, so no menu, hotkeys,
 * placements or overlay, and Minestructor had no schematic to work with). Cause: Forgematica and
 * MaFgLib each register their setup handler from their mod constructor, which NeoForge runs in
 * parallel on several threads, and MaLiLib keeps the handlers in a plain {@code ArrayList}. Two adds
 * at the same moment can lose one, and the lost mod is never initialized for that launch. Rare
 * (once in two weeks of logs), but it leaves the whole session dead until a restart.
 *
 * <h2>Porting notes</h2>
 * MaLiLib {@code ConfigManager#modIdSet()}, {@code ConfigManager#loadAllConfigs()},
 * {@code InputEventHandler.getKeybindManager().updateUsedKeys()}; Litematica
 * {@code fi.dy.masa.litematica.InitHandler}; MaLiLib {@code fi.dy.masa.malilib.MaLiLibInitHandler}.
 * Drop this class once Forgematica/MaFgLib register their handlers thread-safely.
 */
final class LitematicaGuard {
	private static boolean checked = false;

	private LitematicaGuard() {
	}

	/** The mods whose configs MaLiLib knows (older MaLiLib keeps this map private). */
	@SuppressWarnings("unchecked")
	private static Set<String> modIds(ConfigManager cm) {
		try {
			java.lang.reflect.Field f = ConfigManager.class.getDeclaredField("configHandlers");
			f.setAccessible(true);
			return ((java.util.Map<String, ?>) f.get(cm)).keySet();
		} catch (Exception e) {
			return Set.of("malilib", "litematica"); // can't tell: assume both set up
		}
	}

	/** Called every client tick; does its work once. */
	static void tick() {
		if (checked)
			return;
		checked = true;
		try {
			ConfigManager cm = (ConfigManager) ConfigManager.getInstance();
			Set<String> ids = modIds(cm);
			boolean fixed = false;
			if (!ids.contains("malilib")) {
				MinestructorMod.LOGGER.warn("Minestructor: MaLiLib's setup never ran this launch (start-up race); running it now.");
				new fi.dy.masa.malilib.MaLiLibInitHandler().registerModHandlers();
				fixed = true;
			}
			if (!ids.contains("litematica")) {
				MinestructorMod.LOGGER.warn("Minestructor: Litematica's setup never ran this launch (start-up race in Forgematica/MaLiLib); running it now.");
				new fi.dy.masa.litematica.InitHandler().registerModHandlers();
				fixed = true;
			}
			if (fixed) {
				cm.loadAllConfigs();
				InputEventHandler.getKeybindManager().updateUsedKeys();
			}
		} catch (Throwable t) {
			MinestructorMod.LOGGER.error("Minestructor: couldn't check Litematica's setup", t);
		}
	}
}
