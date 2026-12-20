package net.travelboy.minestructor.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockPos;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The bot's map memory for expeditions ({@link ExpeditionJob}): where it found things far from the
 * base, and where it dug in for the night.
 *
 * <h2>What</h2>
 * <ul>
 *   <li><b>Places</b>: a key mapped to up to 16 positions (newest first):
 *       {@code "block:<id>"} for resource blocks seen on the surface (logs, sand, clay, cactus,
 *       cocoa, pumpkins, exposed ores...), {@code "animal:<id>"} for herds, {@code "biome:<id>"} for
 *       biomes passed through, {@code "village"} for villages. The next expedition for something
 *       already seen walks straight there instead of exploring (see {@link ExpeditionJob}).</li>
 *   <li><b>Camps</b>: up to 64 temporary night shelters (the surface spot above a 3-deep pocket).
 *       A later night nearby reuses one instead of digging a new hole.</li>
 * </ul>
 *
 * <h2>Why</h2>
 * The user asked for long trips to be planned and for the coordinates of the temporary bases to be
 * remembered. Re-exploring for a jungle that was found last time, or digging a fresh hole next to
 * yesterday's, would waste a whole game day.
 *
 * <h2>Storage</h2>
 * {@code atlas.json} in this world's folder ({@link WorldStore#file}), split by dimension:
 * {@code { "<dimension>": { "places": { key: ["x,y,z", ...] }, "camps": ["x,y,z", ...] } }}.
 * Loaded lazily and reloaded when the world or dimension changes, like {@link BaseData}.
 *
 * <h2>Porting notes</h2>
 * Plain Gson and {@code BlockPos}; nothing version-specific.
 */
final class Atlas {
	private static final String FILE_NAME = "atlas.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int MAX_PER_PLACE = 16;
	private static final int MAX_CAMPS = 64;

	private static JsonObject root = new JsonObject();
	private static @Nullable String loadedWorld;
	private static String currentKey = "";
	private static final Map<String, List<BlockPos>> places = new LinkedHashMap<>();
	private static final List<BlockPos> camps = new ArrayList<>();
	/** Places recorded with {@link #rememberQuiet} since the last {@link #flush()}. */
	private static boolean dirty = false;

	private Atlas() {
	}

	/** Remembers that {@code key} was found at {@code p} and saves (duplicates within 32 blocks are skipped). */
	static void remember(String key, BlockPos p) {
		if (rememberQuiet(key, p, 32))
			save();
	}

	/**
	 * Records {@code key} at {@code p} without writing the file yet (the world survey records a lot;
	 * {@link #flush()} saves). A spot within {@code sameWithin} blocks of a known one counts as the
	 * same place.
	 *
	 * @return true if it was a new place
	 */
	static boolean rememberQuiet(String key, BlockPos p, int sameWithin) {
		sync();
		List<BlockPos> l = places.computeIfAbsent(key, k -> new ArrayList<>());
		for (BlockPos q : l)
			if (q.distSqr(p) < (double) sameWithin * sameWithin)
				return false;
		l.add(0, p.immutable());
		while (l.size() > MAX_PER_PLACE)
			l.remove(l.size() - 1);
		dirty = true;
		return true;
	}

	/** Saves what {@link #rememberQuiet} recorded. */
	static void flush() {
		if (dirty)
			save();
	}

	/** How many places of a key are known. */
	static int count(String key) {
		sync();
		return places.getOrDefault(key, List.of()).size();
	}

	/** Forgets a place (it turned out to be used up or unreachable). */
	static void forget(String key, BlockPos p) {
		sync();
		List<BlockPos> l = places.get(key);
		if (l != null && l.removeIf(q -> q.distSqr(p) < 32 * 32))
			save();
	}

	/** The remembered spot for {@code key} nearest to {@code from}, or null. */
	static @Nullable BlockPos nearestPlace(String key, BlockPos from) {
		sync();
		BlockPos best = null;
		for (BlockPos q : places.getOrDefault(key, List.of()))
			if (best == null || q.distSqr(from) < best.distSqr(from))
				best = q;
		return best;
	}

	/** Remembers a night camp (the surface spot above the pocket). */
	static void addCamp(BlockPos top) {
		sync();
		for (BlockPos q : camps)
			if (q.distSqr(top) < 4)
				return;
		camps.add(0, top.immutable());
		while (camps.size() > MAX_CAMPS)
			camps.remove(camps.size() - 1);
		save();
	}

	/** Forgets a camp (filled in, flooded...). */
	static void forgetCamp(BlockPos top) {
		sync();
		if (camps.removeIf(q -> q.equals(top)))
			save();
	}

	/** The nearest remembered camp within {@code r} blocks of {@code from}, or null. */
	static @Nullable BlockPos campNear(BlockPos from, int r) {
		sync();
		BlockPos best = null;
		for (BlockPos q : camps)
			if (q.distSqr(from) <= (double) r * r && (best == null || q.distSqr(from) < best.distSqr(from)))
				best = q;
		return best;
	}

	/** How many camps are remembered (for messages). */
	static int campCount() {
		sync();
		return camps.size();
	}

	// ------------------------------------------------------------------ storage

	/** Loads the current world/dimension's data when it changed. */
	private static void sync() {
		String world = WorldStore.world();
		String key = WorldStore.placeKey();
		if (key.equals(currentKey) && java.util.Objects.equals(world, loadedWorld))
			return;
		if (!java.util.Objects.equals(world, loadedWorld)) {
			loadedWorld = world;
			root = readFile();
		}
		currentKey = key;
		places.clear();
		camps.clear();
		if (!(root.get(WorldStore.dimension()) instanceof JsonObject o))
			return;
		try {
			if (o.get("places") instanceof JsonObject po)
				for (Map.Entry<String, JsonElement> e : po.entrySet()) {
					List<BlockPos> l = new ArrayList<>();
					if (e.getValue() instanceof JsonArray a)
						for (JsonElement el : a) {
							BlockPos p = parse(el.getAsString());
							if (p != null)
								l.add(p);
						}
					if (!l.isEmpty())
						places.put(e.getKey(), l);
				}
			if (o.get("camps") instanceof JsonArray ca)
				for (JsonElement el : ca) {
					BlockPos p = parse(el.getAsString());
					if (p != null)
						camps.add(p);
				}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Minestructor: couldn't read the expedition map", e);
		}
	}

	private static JsonObject readFile() {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null || !Files.exists(file))
			return new JsonObject();
		try (Reader r = Files.newBufferedReader(file)) {
			JsonElement e = JsonParser.parseReader(r);
			return e instanceof JsonObject o ? o : new JsonObject();
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not read {}", file, e);
			return new JsonObject();
		}
	}

	private static void save() {
		dirty = false;
		Path file = WorldStore.file(FILE_NAME);
		if (file == null)
			return;
		JsonObject o = new JsonObject();
		JsonObject po = new JsonObject();
		for (Map.Entry<String, List<BlockPos>> e : places.entrySet()) {
			JsonArray a = new JsonArray();
			for (BlockPos p : e.getValue())
				a.add(key(p));
			po.add(e.getKey(), a);
		}
		o.add("places", po);
		JsonArray ca = new JsonArray();
		for (BlockPos p : camps)
			ca.add(key(p));
		o.add("camps", ca);
		root.add(WorldStore.dimension(), o);
		try {
			Files.createDirectories(file.getParent());
			try (Writer w = Files.newBufferedWriter(file)) {
				GSON.toJson(root, w);
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not write {}", file, e);
		}
	}

	private static String key(BlockPos p) {
		return p.getX() + "," + p.getY() + "," + p.getZ();
	}

	private static @Nullable BlockPos parse(String s) {
		String[] a = s.split(",");
		if (a.length != 3)
			return null;
		try {
			return new BlockPos(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
