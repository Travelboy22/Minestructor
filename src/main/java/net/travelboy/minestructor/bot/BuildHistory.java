package net.travelboy.minestructor.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What happened on each build, for the drop-down under a placement in the Construction tab.
 *
 * <h2>Why</h2>
 * Feature request: "when it finishes a build, can it have an expandable drop down to see what it did, like how long
 * the build took and such".
 *
 * <h2>What's kept</h2>
 * One {@link Entry} per build (placement name + origin, {@link BuildController#buildKey}): when it was first started and
 * finished, the time spent actually building (build rounds, not counting pauses, sleep or gathering), blocks in the
 * schematic and how many it had to place, build rounds, storage trips, climbing dirt put up and taken down, nights
 * slept and deaths while it ran, and the materials it had to place (counted at the first start). Kept per world in
 * {@code build-history.json} ({@link WorldStore}), saved at each round start, at the finish and once a minute while
 * building, so a crash loses at most a minute.
 */
final class BuildHistory {
	/** One build's record (plain fields for Gson). */
	static final class Entry {
		String key = "", name = "";
		int x, y, z;
		long started, finished, activeMs;
		int totalBlocks, toPlace, rounds, trips, dirtUp, dirtDown, nights, deaths;
		boolean creative;
		Map<String, Integer> materials = new LinkedHashMap<>();
	}

	private static final String FILE_NAME = "build-history.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MMM d, h:mm a").withZone(ZoneId.systemDefault());

	private static Map<String, Entry> entries = new LinkedHashMap<>();
	private static @Nullable String loadedFor;
	private static @Nullable String current;
	private static int tripsBase;
	private static long lastTick, lastSave;

	private BuildHistory() {
	}

	/** The record for a build, or null if it has never been started here. */
	static @Nullable Entry get(String key) {
		ensureLoaded();
		return entries.get(key);
	}

	/** A build round starts (from {@link BuildController}'s start). */
	static void roundStarted(String key, String name, int x, int y, int z, MaterialReport r, boolean creative) {
		ensureLoaded();
		Entry e = entries.get(key);
		if (e == null || e.finished > 0) { // new, or built again after finishing: a fresh record
			e = new Entry();
			e.key = key;
			e.name = name;
			e.x = x;
			e.y = y;
			e.z = z;
			e.started = System.currentTimeMillis();
			e.totalBlocks = r.totalBlocks();
			e.toPlace = r.remainingBlocks();
			for (Map.Entry<Item, Integer> m : r.needed().entrySet())
				e.materials.put(BuiltInRegistries.ITEM.getKey(m.getKey()).toString(), m.getValue());
			entries.put(key, e);
		}
		e.rounds++;
		e.creative = creative;
		current = key;
		tripsBase = e.trips;
		lastTick = System.currentTimeMillis();
		save();
	}

	/** Every client tick while a build round is working: time, trips and dirt. */
	static void tickActive(boolean working) {
		long now = System.currentTimeMillis();
		Entry e = current != null ? entries.get(current) : null;
		if (e == null) {
			lastTick = now;
			return;
		}
		if (working)
			e.activeMs += Math.min(1000, Math.max(0, now - lastTick)); // a game pause or a hitch doesn't count
		lastTick = now;
		e.trips = Math.max(e.trips, tripsBase + RestockTrip.tripCount());
		e.dirtUp = Math.max(e.dirtUp, Scaffold.trackedCount());
		if (now - lastSave > 60_000)
			save();
	}

	/** The build is complete (and its climbing dirt is down). */
	static void finished(String key) {
		ensureLoaded();
		Entry e = entries.get(key);
		if (e == null || e.finished > 0)
			return;
		e.finished = System.currentTimeMillis();
		e.dirtDown += Scaffold.removedCount();
		current = null;
		save();
	}

	/** A night slept while the build's project was running. */
	static void noteNight() {
		Entry e = current != null ? entries.get(current) : null;
		if (e != null)
			e.nights++;
	}

	/** A death while the build's project was running. */
	static void noteDeath() {
		Entry e = current != null ? entries.get(current) : null;
		if (e != null)
			e.deaths++;
	}

	/** The drop-down's lines for a record. */
	static List<String> lines(Entry e) {
		List<String> out = new ArrayList<>();
		if (e.finished > 0) {
			out.add("Finished " + WHEN.format(Instant.ofEpochMilli(e.finished)));
			out.add("Took " + duration(e.finished - e.started) + " in all");
		} else {
			out.add("Not finished yet");
			out.add("Started " + WHEN.format(Instant.ofEpochMilli(e.started)));
		}
		out.add("Building: " + duration(e.activeMs) + " (" + e.rounds + " round" + (e.rounds == 1 ? "" : "s") + ")");
		out.add("Blocks: " + e.toPlace + " placed of " + e.totalBlocks);
		if (e.activeMs > 60_000 && e.finished > 0)
			out.add(String.format("Speed: %.1f blocks a minute", e.toPlace / (e.activeMs / 60000.0)));
		out.add("Storage trips: " + e.trips);
		if (e.dirtUp > 0 || e.dirtDown > 0)
			out.add("Climbing dirt: " + e.dirtUp + " up, " + e.dirtDown + " down");
		if (e.nights > 0 || e.deaths > 0)
			out.add("Nights slept: " + e.nights + ", deaths: " + e.deaths);
		out.add(e.creative ? "Mode: creative" : "Mode: survival");
		List<Map.Entry<String, Integer>> mats = new ArrayList<>(e.materials.entrySet());
		mats.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
		for (int i = 0; i < mats.size() && i < 6; i++)
			out.add("  " + mats.get(i).getValue() + " " + itemName(mats.get(i).getKey()));
		if (mats.size() > 6)
			out.add("  …and " + (mats.size() - 6) + " more kinds");
		return out;
	}

	private static String itemName(String id) {
		ResourceLocation rl = ResourceLocation.tryParse(id);
		Item it = rl == null ? null : BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
		return it != null ? MaterialReport.itemName(it) : id;
	}

	private static String duration(long ms) {
		long m = ms / 60000;
		if (m < 60)
			return m + "m " + (ms / 1000 % 60) + "s";
		long h = m / 60;
		if (h < 48)
			return h + "h " + (m % 60) + "m";
		return (h / 24) + "d " + (h % 24) + "h";
	}

	// ------------------------------------------------------------------ storage

	private static void ensureLoaded() {
		String w = WorldStore.world();
		if (w == null || w.equals(loadedFor))
			return;
		loadedFor = w;
		entries = new LinkedHashMap<>();
		current = null;
		Path f = WorldStore.file(FILE_NAME);
		if (f == null || !Files.exists(f))
			return;
		try (Reader r = Files.newBufferedReader(f)) {
			List<Entry> list = GSON.fromJson(r, new TypeToken<List<Entry>>() {
			}.getType());
			if (list != null)
				for (Entry e : list)
					if (e != null && e.key != null) {
						if (e.materials == null)
							e.materials = new LinkedHashMap<>();
						entries.put(e.key, e);
					}
		} catch (Exception ex) {
			MinestructorMod.LOGGER.warn("Minestructor: bad {}", f, ex);
		}
	}

	private static void save() {
		lastSave = System.currentTimeMillis();
		Path f = WorldStore.file(FILE_NAME);
		if (f == null)
			return;
		try {
			Files.createDirectories(f.getParent());
			try (Writer w = Files.newBufferedWriter(f)) {
				GSON.toJson(new ArrayList<>(entries.values()), w);
			}
		} catch (Exception ex) {
			MinestructorMod.LOGGER.warn("Minestructor: couldn't write {}", f, ex);
		}
	}
}
