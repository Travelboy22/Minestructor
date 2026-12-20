package net.travelboy.minestructor.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The chests (and barrels) the player marked as <b>construction</b> storage, and what was inside
 * each the last time the bot looked.
 *
 * <h2>Persistence</h2>
 * Kept per world/server in {@code config/minestructor/worlds/<world>/storage-chests.json}. The
 * file holds one object per dimension id:
 * <pre>{ "minecraft:overworld": { "chests": [[x,y,z],...], "contents": { "x,y,z": { "minecraft:stone": 64 } } } }</pre>
 * The file is read once per world and the active dimension's part is unpacked into
 * {@link #chests}/{@link #contents} whenever the place changes ({@link #sync()}, called at the
 * top of every public method, so callers never see another world's chests). Every change is
 * written straight back (files are small).
 *
 * <h2>Contents memory</h2>
 * {@link #remember} is called whenever a listed chest is opened (by the bot during a restock trip,
 * or by the player, via {@link ContainerWatcher}). The remembered totals let the bot plan trips
 * and report shortfalls without walking to every chest.
 *
 * <h2>Related</h2>
 * Base (survival) chests live in {@link BaseData}; {@link ConstructionStorage} merges the two
 * lists for builds when "use base chests" is on.
 */
public final class StorageChests {
	/** File name inside the world folder, and the JSON (de)serializer. */
	private static final String FILE_NAME = "storage-chests.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** The current world's whole file (one entry per dimension). */
	/** The current world's whole file (one entry per dimension). */
	private static JsonObject worldData = new JsonObject();
	/** Which world {@link #worldData} was read for. */
	private static @Nullable String loadedWorld;
	/** The current place (world + dimension). */
	private static @Nullable String currentPlace;
	/** Chests in the current dimension, in the order they were added. */
	private static final List<BlockPos> chests = new ArrayList<>();
	/** Last seen contents per chest (missing = never looked inside). */
	private static final Map<BlockPos, Map<Item, Integer>> contents = new HashMap<>();

	private StorageChests() {
	}

	/** World + dimension: other classes use it to notice a change of place. */
	static String key() {
		return WorldStore.placeKey();
	}

	// ------------------------------------------------------------------ registry

	/** Copy of the chest list for the current place. */
	public static List<BlockPos> list() {
		sync();
		return new ArrayList<>(chests);
	}

	/** Number of construction chests in the current place. */
	public static int count() {
		sync();
		return chests.size();
	}

	/**
	 * Adds the container at {@code pos}. Refuses non-containers, duplicates, and the second half of
	 * a double chest whose first half is already listed (one position per double chest).
	 *
	 * @return a short message for the player
	 */
	public static String add(BlockPos pos) {
		sync();
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return "Not in a world.";
		BlockState s = level.getBlockState(pos);
		if (!isStorage(s))
			return "That isn't a chest or barrel.";
		if (chests.contains(pos))
			return "That chest is already on the list.";
		if (s.getBlock() instanceof ChestBlock && s.getValue(ChestBlock.TYPE) != ChestType.SINGLE && chests.contains(pos.relative(ChestBlock.getConnectedDirection(s))))
			return "The other half of that double chest is already on the list.";
		chests.add(pos.immutable());
		save();
		return "Added the chest at " + BlockPlacer.fmt(pos) + " (" + chests.size() + " total).";
	}

	/** Removes a chest and its remembered contents. */
	public static void remove(BlockPos pos) {
		sync();
		chests.remove(pos);
		contents.remove(pos);
		save();
	}

	/** Removes every construction chest in the current place. */
	public static void clear() {
		sync();
		chests.clear();
		contents.clear();
		save();
	}

	/** True for blocks that can be used as storage (chests, trapped chests, barrels). */
	public static boolean isStorage(BlockState s) {
		return s.getBlock() instanceof ChestBlock || s.getBlock() instanceof BarrelBlock;
	}

	// ------------------------------------------------------------------ remembered contents

	/**
	 * One key per chest inventory. Both halves of a double chest can be on the list, and the
	 * window shows all 54 slots whichever half was clicked, so the contents used to be stored under
	 * whichever half was opened: counted twice, and the other half's copy went stale (items the bot had
	 * long taken out still "in stock", so it never made them). The lower position of the two halves is
	 * the key; the other half's old copy is dropped.
	 */
	private static BlockPos key(BlockPos pos) {
		Level level = Minecraft.getInstance().level;
		if (level == null || !level.isLoaded(pos))
			return pos;
		net.minecraft.world.level.block.state.BlockState s = level.getBlockState(pos);
		if (s.getBlock() instanceof net.minecraft.world.level.block.ChestBlock
				&& s.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
			BlockPos o = pos.relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(s));
			if (chests.contains(o) && o.asLong() < pos.asLong())
				return o;
		}
		return pos;
	}

	/** The other half of a registered double chest, or null. */
	private static @Nullable BlockPos otherHalf(BlockPos pos) {
		Level level = Minecraft.getInstance().level;
		if (level == null || !level.isLoaded(pos))
			return null;
		net.minecraft.world.level.block.state.BlockState s = level.getBlockState(pos);
		if (s.getBlock() instanceof net.minecraft.world.level.block.ChestBlock
				&& s.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
			BlockPos o = pos.relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(s));
			return chests.contains(o) ? o : null;
		}
		return null;
	}

	/** Records what was seen in a listed chest (ignored for unlisted positions; only saves on change). */
	public static void remember(BlockPos pos, Map<Item, Integer> items) {
		sync();
		if (!chests.contains(pos))
			return;
		pos = key(pos);
		BlockPos other = otherHalf(pos);
		if (other != null && contents.remove(other) != null)
			save(); // the other half's stale copy of the same inventory
		if (items.equals(contents.get(pos)))
			return;
		contents.put(pos.immutable(), new HashMap<>(items));
		save();
	}

	/** What the bot last saw in this chest, or null if it hasn't looked yet. */
	public static @Nullable Map<Item, Integer> known(BlockPos pos) {
		sync();
		return contents.get(key(pos));
	}

	/** Total of an item across all chests the bot has looked in. */
	public static int knownTotal(Item item) {
		sync();
		int n = 0;
		for (BlockPos p : chests) {
			Map<Item, Integer> m = key(p).equals(p) ? contents.get(p) : null; // Each double chest once
			if (m != null)
				n += m.getOrDefault(item, 0);
		}
		return n;
	}

	/** Listed chests the bot has never looked inside. */
	public static int unscannedCount() {
		sync();
		int n = 0;
		for (BlockPos p : chests)
			if (!contents.containsKey(key(p)))
				n++;
		return n;
	}

	// ------------------------------------------------------------------ storage

	/**
	 * Loads the right file and dimension whenever the world or dimension changes. Malformed entries
	 * are skipped with a warning; unknown item ids (removed mods) are dropped.
	 */
	private static void sync() {
		String world = WorldStore.world();
		String place = WorldStore.placeKey();
		if (place.equals(currentPlace) && java.util.Objects.equals(world, loadedWorld))
			return;
		if (!java.util.Objects.equals(world, loadedWorld)) {
			loadedWorld = world;
			worldData = readFile();
		}
		currentPlace = place;
		chests.clear();
		contents.clear();
		if (!(worldData.get(WorldStore.dimension()) instanceof JsonObject o))
			return;
		try {
			if (o.get("chests") instanceof JsonArray a)
				for (JsonElement e : a)
					if (e instanceof JsonArray xyz && xyz.size() == 3)
						chests.add(new BlockPos(xyz.get(0).getAsInt(), xyz.get(1).getAsInt(), xyz.get(2).getAsInt()));
			if (o.get("contents") instanceof JsonObject c) {
				for (Map.Entry<String, JsonElement> e : c.entrySet()) {
					BlockPos p = parsePos(e.getKey());
					if (p == null || !(e.getValue() instanceof JsonObject io))
						continue;
					Map<Item, Integer> items = new HashMap<>();
					for (Map.Entry<String, JsonElement> ie : io.entrySet()) {
						Optional<Item> item = BaseData.itemById(ie.getKey());
						item.ifPresent(i -> items.merge(i, ie.getValue().getAsInt(), Integer::sum));
					}
					contents.put(p, items);
				}
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Bad storage chest data for {}", place, e);
		}
	}

	/** Reads this world's file, or an empty object if it's missing or unreadable. */
	private static JsonObject readFile() {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null || !Files.exists(file))
			return new JsonObject();
		try (Reader r = Files.newBufferedReader(file)) {
			JsonElement e = GSON.fromJson(r, JsonElement.class);
			if (e instanceof JsonObject o)
				return o;
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not read {}", file, e);
		}
		return new JsonObject();
	}

	/** Writes the current dimension's chests and contents into the world file. */
	private static void save() {
		Path file = WorldStore.file(FILE_NAME);
		if (file == null)
			return;
		JsonObject o = new JsonObject();
		JsonArray arr = new JsonArray();
		for (BlockPos p : chests) {
			JsonArray xyz = new JsonArray();
			xyz.add(p.getX());
			xyz.add(p.getY());
			xyz.add(p.getZ());
			arr.add(xyz);
		}
		o.add("chests", arr);
		JsonObject c = new JsonObject();
		for (Map.Entry<BlockPos, Map<Item, Integer>> e : contents.entrySet()) {
			JsonObject io = new JsonObject();
			for (Map.Entry<Item, Integer> ie : e.getValue().entrySet())
				io.addProperty(BuiltInRegistries.ITEM.getKey(ie.getKey()).toString(), ie.getValue());
			c.add(e.getKey().getX() + "," + e.getKey().getY() + "," + e.getKey().getZ(), io);
		}
		o.add("contents", c);
		worldData.add(WorldStore.dimension(), o);
		try {
			Files.createDirectories(file.getParent());
			try (Writer w = Files.newBufferedWriter(file)) {
				GSON.toJson(worldData, w);
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Could not write {}", file, e);
		}
	}

	/** Parses an "x,y,z" key, or null if malformed. */
	private static @Nullable BlockPos parsePos(String s) {
		String[] parts = s.split(",");
		if (parts.length != 3)
			return null;
		try {
			return new BlockPos(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()), Integer.parseInt(parts[2].trim()));
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
