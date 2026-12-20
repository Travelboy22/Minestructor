package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelResource;

import net.minecraftforge.fml.loading.FMLPaths;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * Which world the player is in, and where that world's Minestructor data lives.
 *
 * <h2>What it does</h2>
 * Every singleplayer save and every multiplayer server gets its own data folder, so nothing the
 * bot remembers (base bounds, chests and their contents, workstations, farms, mine progress,
 * settings) ever leaks from one world into another:
 * <pre>config/minestructor/worlds/&lt;safe-name&gt;-&lt;hash&gt;/</pre>
 * Inside that folder each subsystem owns one file (for example {@code settings.properties} for
 * {@link BotConfig}, {@code base.json} for {@link BaseData}, {@code storage-chests.json} for
 * {@link StorageChests}). Data that belongs to a <i>place</i> (chests, bounds, stations) is
 * additionally keyed by dimension inside those files, using {@link #placeKey()} or
 * {@link #dimension()}.
 *
 * <h2>How worlds are identified</h2>
 * <ul>
 *   <li><b>Singleplayer:</b> {@code "sp:<save folder name>"}. The save <i>folder</i> is used, not the
 *       display name, because two saves can share a display name ("New World") but never a folder.</li>
 *   <li><b>Multiplayer:</b> {@code "mp:<address>"}, lower-cased, with the default port ":25565"
 *       and a trailing dot stripped, so "Play.Example.com:25565" and "play.example.com" are the same.</li>
 *   <li>Anything else (no integrated server and no server data, e.g. some realms/LAN edge cases)
 *       falls back to {@code "unknown"} so the mod still works, just with a shared bucket.</li>
 * </ul>
 * The id is turned into a folder name by {@link #folderName(String)}: unsafe characters become
 * underscores, the name is capped at 48 chars, and a 32-bit FNV-1a hash of the full id is appended
 * so two ids that sanitize to the same text can never collide.
 *
 * <h2>World switching</h2>
 * {@link #tick()} runs first in every client tick (see {@link MinestructorClient}). When the id
 * changes (joining, leaving, or hopping servers) {@link #onWorldChanged()} stops every running
 * activity and makes each subsystem drop its cached data and reload from the new world's folder.
 * Subsystems that cache per-world data lazily (BaseData, StorageChests) also compare their own
 * cached key on every access, so they are correct even if they are touched before this tick runs.
 *
 * <h2>Porting notes</h2>
 * <ul>
 *   <li>{@code IntegratedServer#getWorldPath(LevelResource.ROOT)} gives the save folder;
 *       {@code getWorldData().getLevelName()} is the display-name fallback.</li>
 *   <li>{@code ServerData#ip} is a public field in 26.1; older/newer versions may expose it as a
 *       method.</li>
 *   <li>{@code level.dimension().location()} was {@code location()} before the 26.x rename of
 *       {@code ResourceLocation} to {@code ResourceLocation}.</li>
 *   <li>{@code FMLPaths.CONFIGDIR} is NeoForge's config directory ({@code run/config} in dev).</li>
 * </ul>
 */
public final class WorldStore {
	/** Root of all per-world folders: {@code <config dir>/minestructor/worlds}. */
	private static final Path ROOT = FMLPaths.CONFIGDIR.get().resolve("minestructor").resolve("worlds");

	/** The world id seen on the previous tick; a difference means the player changed worlds. */
	private static @Nullable String lastWorld;

	private WorldStore() {
	}

	/**
	 * The id of the world the player is currently in.
	 *
	 * @return {@code "sp:<save folder>"}, {@code "mp:<server address>"}, {@code "unknown"} when in a
	 *         world that is neither, or {@code null} when not in a world at all (title screen,
	 *         loading). Callers treat null as "do not read or write any per-world data".
	 */
	public static @Nullable String world() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null)
			return null;
		IntegratedServer sp = mc.getSingleplayerServer();
		if (sp != null) {
			String folder;
			try {
				Path p = sp.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
				folder = p.getFileName() != null ? p.getFileName().toString() : sp.getWorldData().getLevelName();
			} catch (Exception e) {
				folder = sp.getWorldData().getLevelName();
			}
			return "sp:" + folder;
		}
		ServerData server = mc.getCurrentServer();
		if (server != null)
			return "mp:" + normalizeAddress(server.ip);
		return "unknown";
	}

	/**
	 * The current dimension id, e.g. {@code "minecraft:overworld"}, or {@code "?"} outside a world.
	 * Used to split place-bound data (chests, bounds) by dimension so a base in the Nether and one in
	 * the Overworld never mix.
	 */
	public static String dimension() {
		Minecraft mc = Minecraft.getInstance();
		return mc.level != null ? mc.level.dimension().location().toString() : "?";
	}

	/**
	 * World plus dimension ({@code "sp:MyWorld|minecraft:overworld"}): the key for anything that
	 * belongs to a physical place. Construction storage chests use this.
	 */
	public static String placeKey() {
		return world() + "|" + dimension();
	}

	/**
	 * This world's data folder ({@code config/minestructor/worlds/<folder>}), or null when not in a
	 * world. The folder is NOT created here; writers create it on first save.
	 */
	public static @Nullable Path dir() {
		String w = world();
		return w == null ? null : ROOT.resolve(folderName(w));
	}

	/**
	 * A file inside this world's data folder, e.g. {@code file("base.json")}.
	 *
	 * @return the path, or null when not in a world (callers must then skip loading/saving)
	 */
	public static @Nullable Path file(String name) {
		Path d = dir();
		return d == null ? null : d.resolve(name);
	}

	/**
	 * Called first in every client tick: notices joining, leaving and switching worlds and fires
	 * {@link #onWorldChanged()} exactly once per change. Comparing the id string each tick is cheap
	 * (a couple of field reads plus string building) and avoids depending on join/leave events whose
	 * names and timing change between NeoForge versions.
	 */
	public static void tick() {
		String now = world();
		if (Objects.equals(now, lastWorld))
			return;
		String was = lastWorld;
		lastWorld = now;
		MinestructorMod.LOGGER.info("Minestructor: world changed from {} to {}", was, now);
		onWorldChanged();
	}

	/**
	 * Forget everything from the previous world and load this one's settings.
	 * <p>
	 * Order matters: activities are stopped first (so nothing keeps acting on stale positions), then
	 * settings are reloaded (other resets may read them), then each subsystem clears its cached
	 * per-world state. When adding a new subsystem with static per-world state, add its reset here.
	 */
	private static void onWorldChanged() {
		Guardian.stop();
		Guardian.clearZones();
		BaseLayout.resetBuildZone();
		BaseMarker.cancel();
		if (ChestSelector.isActive())
			ChestSelector.setActive(ChestSelector.target(), false);
		BotConfig.loadForWorld();
		ProjectController.resetForWorld(); // before the build reset: it may end a project build round
		BuildController.resetForWorld();
		RestockTrip.resetTripCount();
		BuilderMenuScreen.resetForWorld();
		CraftScreen.resetForWorld();
		SmeltScreen.resetForWorld();
	}

	/**
	 * Normalizes a server address so trivially different spellings map to the same folder:
	 * lower-case, trimmed, default port {@code :25565} removed, trailing DNS dot removed.
	 */
	private static String normalizeAddress(String ip) {
		String a = ip.trim().toLowerCase(Locale.ROOT);
		if (a.endsWith(":25565"))
			a = a.substring(0, a.length() - 6);
		if (a.endsWith("."))
			a = a.substring(0, a.length() - 1);
		return a;
	}

	/**
	 * A safe, readable folder name that can't collide, e.g. {@code "sp_New_World-1a2b3c4d"}.
	 * <p>
	 * The readable part is the id with every non {@code [A-Za-z0-9._-]} character replaced by an
	 * underscore and capped at 48 characters (Windows path-length safety). The suffix is a 32-bit
	 * FNV-1a hash of the <i>full, unsanitized</i> id, so "sp:a/b" and "sp:a_b" still get different
	 * folders.
	 */
	private static String folderName(String world) {
		String safe = world.replace(':', '_').replaceAll("[^A-Za-z0-9._-]", "_");
		if (safe.length() > 48)
			safe = safe.substring(0, 48);
		// FNV-1a: offset basis 0x811C9DC5, prime 0x01000193 (standard 32-bit constants)
		int h = 0x811C9DC5;
		for (byte b : world.getBytes(StandardCharsets.UTF_8)) {
			h ^= b & 0xFF;
			h *= 0x01000193;
		}
		return safe + "-" + String.format("%08x", h);
	}
}
