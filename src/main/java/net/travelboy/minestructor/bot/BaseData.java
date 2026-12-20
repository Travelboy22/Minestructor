package net.travelboy.minestructor.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import net.minecraftforge.fml.loading.FMLPaths;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Everything the bot knows about the player's survival base, persisted per world and dimension.
 *
 * <h2>Contents</h2>
 * <ul>
 *   <li><b>Bounds</b>: a 3D box from two corners the player stood in (see {@link BaseMarker}).
 *       It spans from the floor under the lower corner ({@link #minY()} = lower y - 1) to head
 *       height above the higher one ({@link #maxY()} = higher y + 2).</li>
 *   <li><b>Base chests</b> and what was inside each when last opened (with a timestamp). The base
 *       is the player's own property, so contents are remembered on disk between sessions.</li>
 *   <li><b>Workstations</b> ({@link Stations.Type}: furnaces, smokers, blast furnaces, crafting
 *       tables...) inside the base, and which furnaces were last seen in use (memory only).</li>
 *   <li><b>Farms</b>: named boxes (marked by walking two corners, or found by
 *       {@link #detectFarms()}), plus <b>plots</b>: soil position -> crop seed id, so replanting
 *       never mixes crops.</li>
 *   <li><b>Mine</b>: entrance, direction and progress (bottom of the staircase, branch pairs and
 *       tunnel segments done) so mining resumes where it stopped.</li>
 * </ul>
 *
 * <h2>Persistence</h2>
 * {@code config/minestructor/worlds/<world>/base.json}, one object per dimension id:
 * <pre>
 * { "minecraft:overworld": {
 *     "bounds": {x1,y1,z1,x2,y2,z2},          // the two corners as marked (feet positions)
 *     "chests": [[x,y,z],...],
 *     "stations": [[x,y,z,"furnace"],...],
 *     "contents": { "x,y,z": { "seen": millis, "items": { "minecraft:coal": 12 } } },
 *     "farms": [{name,x1,y1,z1,x2,y2,z2}],     // inclusive box (already expanded)
 *     "plots": { "x,y,z": "minecraft:wheat_seeds" },
 *     "mine": { x,y,z, dir, bx,by,bz, branches, tunnel },
 *     "burrow": { min, max, door, room: "x,y,z", dir } } }   // project mode's underground shelter
 * </pre>
 * Like {@link StorageChests}, every public method calls {@link #sync()} first, which re-reads the
 * file when the world changes and re-unpacks the right dimension when the place changes. Every
 * mutation is written straight back. Parsing is defensive: bad sections are skipped with a log
 * warning instead of losing the whole file, and unknown item ids (removed mods) are dropped.
 *
 * <h2>Scanning</h2>
 * Chest scans use each loaded chunk's block-entity map (fast). Workstation and farm scans walk
 * every block in the base box chunk by chunk and refuse boxes over {@link #MAX_SCAN_BLOCKS}
 * (returning {@code unloadedChunks = -1} as a "too big" signal). Unloaded chunks are counted
 * and reported, never guessed.
 */
public final class BaseData {
	/** File name inside the world folder, and the JSON (de)serializer. */
	private static final String FILE_NAME = "base.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	/** Blocks scanned at most when searching the base for workstations. */
	private static final long MAX_SCAN_BLOCKS = 4_000_000L;

	/** The current world's whole file (one entry per dimension). */
	/** The current world's whole file (one entry per dimension), and which world it was read for. */
	private static JsonObject root = new JsonObject();
	private static @Nullable String loadedWorld;

	// The current world's data, parsed from root.
	/** The place (world|dimension) whose data is currently unpacked into the fields below. */
	private static @Nullable String currentKey;
	private static @Nullable BlockPos corner1, corner2;
	private static final List<BlockPos> chests = new ArrayList<>();
	private static final Map<BlockPos, Map<Item, Integer>> contents = new HashMap<>();
	/** When each chest's contents were last seen (epoch millis), for "checked N minutes ago" displays. */
	private static final Map<BlockPos, Long> seenAt = new HashMap<>();
	private static final Map<BlockPos, Stations.Type> stations = new LinkedHashMap<>();
	/** Furnaces seen with items inside (memory only; refreshed whenever a furnace is opened). */
	private static final Set<BlockPos> furnacesInUse = new HashSet<>();
	private static final List<Farm> farms = new ArrayList<>();
	/** Animal pens (same box shape as a farm, named "Pen N"). */
	private static final List<Farm> pens = new ArrayList<>();
	/** Soil position → the crop (seed item id) that grows there, so replanting never mixes crops. */
	private static final Map<BlockPos, String> plots = new HashMap<>();
	/** Mine entrance (feet position where the player stood) and digging direction. */
	private static @Nullable BlockPos mineStart;
	/**
	 * The underground shelter project mode digs ({@link BurrowJob}): its box (stairs + room, inclusive),
	 * the lower half of its door, the room's floor centre (feet) and the direction the stairs go down.
	 * Chests and workstations inside it count as base ones even when it lies below the base box.
	 */
	private static @Nullable BlockPos burrowMin, burrowMax, burrowDoor, burrowRoom;
	private static Direction burrowDir = Direction.NORTH;
	private static Direction mineDir = Direction.NORTH;
	/** How far the mine has got: the bottom of the stairs, and how many branch pairs are done. */
	private static @Nullable BlockPos mineBottom;
	private static int mineBranches = 0;
	/** Tunnel-mode progress: 8-block segments dug so far. */
	private static int mineTunnel = 0;

	/**
	 * A farm area: an inclusive block box with a display name. {@link #box()} is the AABB used for
	 * rendering the outline; {@link #center()} is used to walk there and to de-duplicate detections.
	 */
	public record Farm(String name, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		public boolean contains(BlockPos p) {
			return p.getX() >= minX && p.getX() <= maxX && p.getY() >= minY && p.getY() <= maxY && p.getZ() >= minZ && p.getZ() <= maxZ;
		}

		public BlockPos center() {
			return new BlockPos((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
		}

		public int sizeX() {
			return maxX - minX + 1;
		}

		public int sizeZ() {
			return maxZ - minZ + 1;
		}

		public net.minecraft.world.phys.AABB box() {
			return new net.minecraft.world.phys.AABB(minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1);
		}
	}

	// ------------------------------------------------------------------ farms

	/** Copy of the farm list for the current place. */
	public static List<Farm> farms() {
		sync();
		return new ArrayList<>(farms);
	}

	/**
	 * Adds a farm from two corners the player stood in. The box spans from the floor under the lower
	 * corner (soil level) to 3 blocks above the higher one (room for tall crops like sugar cane).
	 */
	public static Farm addFarm(BlockPos a, BlockPos b) {
		sync();
		Farm f = new Farm(nextFarmName(), Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()) - 1, Math.min(a.getZ(), b.getZ()),
				Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()) + 3, Math.max(a.getZ(), b.getZ()));
		farms.add(f);
		save();
		return f;
	}

	/**
	 * The first free "Farm N" name. Names used to be "Farm " + (count + 1), which
	 * repeats after a farm is removed, and FarmScreen identifies farms by name (include/skip toggles).
	 */
	private static String nextFarmName() {
		for (int n = 1;; n++) {
			String name = "Farm " + n;
			boolean used = false;
			for (Farm f : farms)
				if (f.name().equals(name))
					used = true;
			if (!used)
				return name;
		}
	}

	/** Adds a farm with a given name (project mode's farms are called "Project farm"). See {@link #addFarm(BlockPos, BlockPos)}. */
	public static Farm addFarm(BlockPos a, BlockPos b, String baseName) {
		sync();
		String name = baseName;
		for (int n = 2;; n++) {
			boolean used = false;
			for (Farm f : farms)
				if (f.name().equals(name))
					used = true;
			if (!used)
				break;
			name = baseName + " " + n;
		}
		Farm f = new Farm(name, Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()) - 1, Math.min(a.getZ(), b.getZ()), Math.max(a.getX(), b.getX()),
				Math.max(a.getY(), b.getY()) + 3, Math.max(a.getZ(), b.getZ()));
		farms.add(f);
		save();
		return f;
	}

	/** Removes a farm by name (and its plots). */
	public static void removeFarm(String name) {
		sync();
		for (int i = 0; i < farms.size(); i++)
			if (farms.get(i).name().equals(name)) {
				removeFarm(i);
				return;
			}
	}

	/** Removes a farm (by list index) and forgets the plots inside it. */
	public static void removeFarm(int index) {
		sync();
		if (index >= 0 && index < farms.size()) {
			Farm f = farms.remove(index);
			plots.keySet().removeIf(f::contains);
			save();
		}
	}

	// ------------------------------------------------------------------ pens

	/** Copy of the pen list for the current place. */
	public static List<Farm> pens() {
		sync();
		return new ArrayList<>(pens);
	}

	/** True if {@code p} is inside a pen. */
	public static boolean inPen(BlockPos p) {
		sync();
		for (Farm f : pens)
			if (f.contains(p))
				return true;
		return false;
	}

	/** The pen {@code p} is in, or null. */
	public static @Nullable Farm penAt(BlockPos p) {
		sync();
		for (Farm f : pens)
			if (f.contains(p))
				return f;
		return null;
	}

	/** Adds a pen from two corners the player stood in (floor under the lower one to 3 above the higher). */
	public static Farm addPen(BlockPos a, BlockPos b) {
		return addPenBox(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()) - 1, Math.min(a.getZ(), b.getZ()), Math.max(a.getX(), b.getX()),
				Math.max(a.getY(), b.getY()) + 3, Math.max(a.getZ(), b.getZ()));
	}

	/** Adds a pen box (inclusive), named with the first free "Pen N". */
	public static Farm addPenBox(int x0, int y0, int z0, int x1, int y1, int z1) {
		sync();
		String name = null;
		for (int n = 1; name == null; n++) {
			String cand = "Pen " + n;
			boolean used = false;
			for (Farm f : pens)
				used |= f.name().equals(cand);
			if (!used)
				name = cand;
		}
		Farm f = new Farm(name, x0, y0, z0, x1, y1, z1);
		pens.add(f);
		save();
		return f;
	}

	/** Removes every pen. */
	public static void clearPens() {
		sync();
		pens.clear();
		save();
	}

	/** Removes every farm and plot. */
	public static void clearFarms() {
		sync();
		farms.clear();
		plots.clear();
		save();
	}

	/** The crop (seed item) remembered for a piece of soil, or null if unknown. */
	public static @Nullable Item plotCrop(BlockPos soil) {
		sync();
		String id = plots.get(soil);
		return id == null ? null : itemById(id).orElse(null);
	}

	/** Remembers what grows on a piece of soil (saved when something changed). */
	public static void rememberPlots(Map<BlockPos, Item> seen) {
		sync();
		boolean changed = false;
		for (Map.Entry<BlockPos, Item> e : seen.entrySet()) {
			String id = BuiltInRegistries.ITEM.getKey(e.getValue()).toString();
			if (!id.equals(plots.put(e.getKey().immutable(), id)))
				changed = true;
		}
		if (changed)
			save();
	}

	/** Number of remembered plots inside a farm. */
	public static int plotCount(Farm f) {
		sync();
		int n = 0;
		for (BlockPos p : plots.keySet())
			if (f.contains(p))
				n++;
		return n;
	}

	/**
	 * Finds farms inside the base: groups of farm cells ({@link Crops#isFarmCell}: farmland, nether
	 * wart, sugar cane, bamboo, cactus, berry bushes, melon/pumpkin stems) whose members are at most 3
	 * blocks apart horizontally and 2 vertically (so water channels don't split a field). Groups of at
	 * least 3 cells become farms, unless an existing farm already contains the group's centre.
	 *
	 * @return how many were added, how many were already known, and unloaded chunks (-1 = base too big)
	 */
	public static ScanResult detectFarms() {
		sync();
		Level level = Minecraft.getInstance().level;
		if (level == null || !hasBounds())
			return new ScanResult(0, 0, 0);
		if ((long) sizeX() * sizeY() * sizeZ() > MAX_SCAN_BLOCKS)
			return new ScanResult(0, 0, -1);
		List<BlockPos> cells = new ArrayList<>();
		int unloaded = 0;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int cx = minX() >> 4; cx <= maxX() >> 4; cx++) {
			for (int cz = minZ() >> 4; cz <= maxZ() >> 4; cz++) {
				if (!level.getChunkSource().hasChunk(cx, cz)) {
					unloaded++;
					continue;
				}
				int x0 = Math.max(minX(), cx << 4), x1 = Math.min(maxX(), (cx << 4) + 15);
				int z0 = Math.max(minZ(), cz << 4), z1 = Math.min(maxZ(), (cz << 4) + 15);
				for (int y = minY(); y <= maxY(); y++)
					for (int x = x0; x <= x1; x++)
						for (int z = z0; z <= z1; z++) {
							m.set(x, y, z);
							if (Crops.isFarmCell(level, m))
								cells.add(m.immutable());
						}
			}
		}
		// Group cells that are close together.
		Set<BlockPos> left = new HashSet<>(cells);
		int added = 0, known = 0;
		while (!left.isEmpty()) {
			BlockPos seed = left.iterator().next();
			List<BlockPos> group = new ArrayList<>();
			java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
			q.add(seed);
			left.remove(seed);
			while (!q.isEmpty()) {
				BlockPos c = q.poll();
				group.add(c);
				for (var it = left.iterator(); it.hasNext();) {
					BlockPos o = it.next();
					if (Math.abs(o.getX() - c.getX()) <= 3 && Math.abs(o.getZ() - c.getZ()) <= 3 && Math.abs(o.getY() - c.getY()) <= 2) {
						it.remove();
						q.add(o);
					}
				}
			}
			if (group.size() < 3)
				continue;
			int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
			for (BlockPos p : group) {
				x0 = Math.min(x0, p.getX());
				y0 = Math.min(y0, p.getY());
				z0 = Math.min(z0, p.getZ());
				x1 = Math.max(x1, p.getX());
				y1 = Math.max(y1, p.getY());
				z1 = Math.max(z1, p.getZ());
			}
			Farm f = new Farm(nextFarmName(), x0, y0 - 1, z0, x1, y1 + 3, z1);
			boolean dup = false;
			for (Farm o : farms)
				if (o.contains(f.center()))
					dup = true;
			if (dup) {
				known++;
				continue;
			}
			farms.add(f);
			added++;
		}
		if (added > 0)
			save();
		return new ScanResult(added, known, unloaded);
	}

	// ------------------------------------------------------------------ mine

	/** The mine entrance, or null if none is set. */
	public static @Nullable BlockPos mineStart() {
		sync();
		return mineStart;
	}

	/** The horizontal direction the mine digs in. */
	public static Direction mineDir() {
		sync();
		return mineDir;
	}

	/** Where the staircase reached mining height (null = not dug yet). */
	public static @Nullable BlockPos mineBottom() {
		sync();
		return mineBottom;
	}

	/** Strip mine: branch pairs finished so far. */
	public static int mineBranches() {
		sync();
		return mineBranches;
	}

	/** Tunnel mode: segments dug so far. */
	public static int mineTunnel() {
		sync();
		return mineTunnel;
	}

	/** A new mine entrance: also forgets how far the old mine got. */
	public static void setMineStart(BlockPos pos, Direction dir) {
		sync();
		mineStart = pos.immutable();
		mineDir = dir.getAxis().isHorizontal() ? dir : Direction.NORTH;
		mineBottom = null;
		mineBranches = 0;
		mineTunnel = 0;
		save();
		MineMap.forgetLayout(); // a new entrance (or the player reset the mine): its stairs and levels start over
	}

	/** Saves mining progress (called by {@link MineJob} after each segment). */
	public static void setMineProgress(@Nullable BlockPos bottom, int branches, int tunnel) {
		sync();
		mineBottom = bottom == null ? null : bottom.immutable();
		mineBranches = branches;
		mineTunnel = tunnel;
		save();
	}

	/** Forgets the mine entrance and progress. */
	/** The shelter's room floor centre (feet), or null when there's no shelter. */
	public static @Nullable BlockPos burrowRoom() {
		sync();
		return burrowRoom;
	}

	/** The lower half of the shelter's door (or doorway), or null. */
	public static @Nullable BlockPos burrowDoor() {
		sync();
		return burrowDoor;
	}

	/** The direction the shelter's stairs go down (and the room extends). */
	public static Direction burrowDir() {
		sync();
		return burrowDir;
	}

	/** True if {@code p} is inside the shelter (stairs or room). */
	public static boolean inBurrow(BlockPos p) {
		sync();
		return burrowMin != null && burrowMax != null && p.getX() >= burrowMin.getX() && p.getX() <= burrowMax.getX() && p.getY() >= burrowMin.getY()
				&& p.getY() <= burrowMax.getY() && p.getZ() >= burrowMin.getZ() && p.getZ() <= burrowMax.getZ();
	}

	/** Records the shelter (see the field comment). */
	public static void setBurrow(BlockPos min, BlockPos max, BlockPos door, BlockPos room, Direction dir) {
		sync();
		burrowMin = min.immutable();
		burrowMax = max.immutable();
		burrowDoor = door.immutable();
		burrowRoom = room.immutable();
		burrowDir = dir;
		save();
	}

	/** Forgets the shelter (it was destroyed, or the player removed it). */
	public static void clearBurrow() {
		sync();
		burrowMin = burrowMax = burrowDoor = burrowRoom = null;
		save();
	}

	public static void clearMine() {
		sync();
		mineStart = null;
		mineBottom = null;
		mineBranches = 0;
		mineTunnel = 0;
		save();
	}

	private BaseData() {
	}

	// ------------------------------------------------------------------ bounds

	/** True if the base area has been marked. */
	public static boolean hasBounds() {
		sync();
		return corner1 != null && corner2 != null;
	}

	public static @Nullable BlockPos corner1() {
		sync();
		return corner1;
	}

	public static @Nullable BlockPos corner2() {
		sync();
		return corner2;
	}

	/**
	 * Bounds accessors. These assume {@link #hasBounds()} was checked first (they would throw on a
	 * missing corner); X/Z are the corners' columns, Y is expanded (floor below, headroom above).
	 */
	public static int minX() {
		return Math.min(corner1().getX(), corner2().getX());
	}

	public static int maxX() {
		return Math.max(corner1().getX(), corner2().getX());
	}

	public static int minZ() {
		return Math.min(corner1().getZ(), corner2().getZ());
	}

	public static int maxZ() {
		return Math.max(corner1().getZ(), corner2().getZ());
	}

	/** The floor under the lower corner. */
	public static int minY() {
		return Math.min(corner1().getY(), corner2().getY()) - 1;
	}

	/** Head height above the higher corner. */
	public static int maxY() {
		return Math.max(corner1().getY(), corner2().getY()) + 2;
	}

	/** Box size along each axis (0 when no bounds). */
	public static int sizeX() {
		return hasBounds() ? maxX() - minX() + 1 : 0;
	}

	public static int sizeY() {
		return hasBounds() ? maxY() - minY() + 1 : 0;
	}

	public static int sizeZ() {
		return hasBounds() ? maxZ() - minZ() + 1 : 0;
	}

	/** "W × D × H high" for the menu. */
	public static String sizeText() {
		return sizeX() + " × " + sizeZ() + " × " + sizeY() + " high";
	}

	/** Inside the base's 3D area. */
	public static boolean inBounds(BlockPos p) {
		if (!hasBounds())
			return false;
		return p.getX() >= minX() && p.getX() <= maxX() && p.getZ() >= minZ() && p.getZ() <= maxZ() && p.getY() >= minY() && p.getY() <= maxY();
	}

	/** Sets the base area; chests and workstations outside the new area are dropped. Returns how many were dropped. */
	public static int setBounds(BlockPos a, BlockPos b) {
		sync();
		corner1 = a.immutable();
		corner2 = b.immutable();
		int before = chests.size() + stations.size();
		chests.removeIf(p -> !inBounds(p) && !inBurrow(p));
		contents.keySet().removeIf(p -> !chests.contains(p));
		seenAt.keySet().removeIf(p -> !chests.contains(p));
		stations.keySet().removeIf(p -> !inBounds(p) && !inBurrow(p));
		save();
		return before - chests.size() - stations.size();
	}

	public static void clearBounds() {
		sync();
		corner1 = null;
		corner2 = null;
		save();
	}

	/** Coordinates of the base box for the menu, or "Not set". */
	public static String boundsText() {
		if (!hasBounds())
			return "Not set";
		return "X " + minX() + ".." + maxX() + "  Y " + minY() + ".." + maxY() + "  Z " + minZ() + ".." + maxZ();
	}

	// ------------------------------------------------------------------ chests

	/** Copy of the base chest list. */
	public static List<BlockPos> chests() {
		sync();
		return new ArrayList<>(chests);
	}

	/** Number of base chests. */
	public static int chestCount() {
		sync();
		return chests.size();
	}

	/**
	 * Adds a base chest (must be a chest/barrel inside the base area, and not already registered,
	 * including as the other half of a double chest). Returns a short message ("Added" on success).
	 */
	public static String addChest(BlockPos pos) {
		sync();
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return "Not in a world.";
		BlockState s = level.getBlockState(pos);
		if (!StorageChests.isStorage(s))
			return "That isn't a chest or barrel.";
		if (!inBounds(pos) && !inBurrow(pos))
			return "That chest is outside your base area.";
		if (ChestSelector.registeredIn(level, pos, chests) != null)
			return "That chest is already a base chest.";
		chests.add(pos.immutable());
		save();
		return "Added";
	}

	/** Removes a base chest and its remembered contents. */
	public static void removeChest(BlockPos pos) {
		sync();
		chests.remove(pos);
		contents.remove(pos);
		seenAt.remove(pos);
		save();
	}

	/** Removes every base chest. */
	public static void clearChests() {
		sync();
		chests.clear();
		contents.clear();
		seenAt.clear();
		save();
	}

	/** Result of scanning the loaded world for things inside the base ({@code unloadedChunks == -1}: area too big to scan). */
	public record ScanResult(int added, int alreadyKnown, int unloadedChunks) {
	}

	/**
	 * Adds every chest and barrel inside the base area that's in a loaded chunk. Block entities are
	 * sorted bottom-up so the same half of each double chest is picked consistently; the second half
	 * of a double chest added in this scan isn't miscounted as "already known".
	 */
	public static ScanResult addAllChestsInBounds() {
		sync();
		Level level = Minecraft.getInstance().level;
		if (level == null || !hasBounds())
			return new ScanResult(0, 0, 0);
		int added = 0, known = 0, unloaded = 0;
		Set<BlockPos> addedNow = new HashSet<>();
		for (int cx = minX() >> 4; cx <= maxX() >> 4; cx++) {
			for (int cz = minZ() >> 4; cz <= maxZ() >> 4; cz++) {
				if (!level.getChunkSource().hasChunk(cx, cz)) {
					unloaded++;
					continue;
				}
				List<BlockPos> found = new ArrayList<>(level.getChunk(cx, cz).getBlockEntities().keySet());
				found.sort((a, b) -> a.getY() != b.getY() ? Integer.compare(a.getY(), b.getY()) : Long.compare(a.asLong(), b.asLong()));
				for (BlockPos p : found) {
					if (!inBounds(p))
						continue;
					BlockState s = level.getBlockState(p);
					if (!StorageChests.isStorage(s))
						continue;
					BlockPos registered = ChestSelector.registeredIn(level, p, chests);
					if (registered != null) {
						// The second half of a double chest we just added is the same chest, not an old one.
						if (!addedNow.contains(registered))
							known++;
						continue;
					}
					chests.add(p.immutable());
					addedNow.add(p.immutable());
					added++;
				}
			}
		}
		if (added > 0)
			save();
		return new ScanResult(added, known, unloaded);
	}

	// ------------------------------------------------------------------ workstations

	/** Copy of the workstation map (insertion order). */
	public static Map<BlockPos, Stations.Type> stations() {
		sync();
		return new LinkedHashMap<>(stations);
	}

	/** Number of workstations (optionally of one type). */
	public static int stationCount() {
		sync();
		return stations.size();
	}

	public static int stationCount(Stations.Type type) {
		sync();
		int n = 0;
		for (Stations.Type t : stations.values())
			if (t == type)
				n++;
		return n;
	}

	/** True if the position is a registered workstation. */
	public static boolean isStation(BlockPos pos) {
		sync();
		return stations.containsKey(pos);
	}

	/** Adds a workstation (must be a known type, inside the base, not already set). Returns a short message ("Added" on success). */
	public static String addStation(BlockPos pos) {
		sync();
		Level level = Minecraft.getInstance().level;
		if (level == null)
			return "Not in a world.";
		Stations.Type type = Stations.typeOf(level.getBlockState(pos));
		if (type == null)
			return "That isn't a workstation.";
		pos = Stations.normalize(level.getBlockState(pos), pos); // a bed is registered by its head half
		if (!inBounds(pos) && !inBurrow(pos))
			return "That " + type.label.toLowerCase() + " is outside your base area.";
		if (stations.containsKey(pos))
			return "That " + type.label.toLowerCase() + " is already set.";
		stations.put(pos.immutable(), type);
		save();
		return "Added";
	}

	/** Removes a workstation. */
	public static void removeStation(BlockPos pos) {
		sync();
		if (stations.remove(pos) != null)
			save();
	}

	/** Removes every workstation. */
	public static void clearStations() {
		sync();
		stations.clear();
		save();
	}

	/** Adds every workstation inside the base by walking all its blocks (loaded chunks only; refuses huge bases). */
	public static ScanResult addAllStationsInBounds() {
		sync();
		Level level = Minecraft.getInstance().level;
		if (level == null || !hasBounds())
			return new ScanResult(0, 0, 0);
		int added = 0, known = 0, unloaded = 0;
		long volume = (long) sizeX() * sizeY() * sizeZ();
		if (volume > MAX_SCAN_BLOCKS)
			return new ScanResult(0, 0, -1);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int cx = minX() >> 4; cx <= maxX() >> 4; cx++) {
			for (int cz = minZ() >> 4; cz <= maxZ() >> 4; cz++) {
				if (!level.getChunkSource().hasChunk(cx, cz)) {
					unloaded++;
					continue;
				}
				int x0 = Math.max(minX(), cx << 4), x1 = Math.min(maxX(), (cx << 4) + 15);
				int z0 = Math.max(minZ(), cz << 4), z1 = Math.min(maxZ(), (cz << 4) + 15);
				for (int y = minY(); y <= maxY(); y++) {
					for (int x = x0; x <= x1; x++) {
						for (int z = z0; z <= z1; z++) {
							m.set(x, y, z);
							Stations.Type t = Stations.typeOf(level.getBlockState(m));
							if (t == null)
								continue;
							if (!Stations.normalize(level.getBlockState(m), m).equals(m))
								continue; // the foot half of a bed: the head half is registered instead
							if (stations.containsKey(m)) {
								known++;
								continue;
							}
							stations.put(m.immutable(), t);
							added++;
						}
					}
				}
			}
		}
		if (added > 0)
			save();
		return new ScanResult(added, known, unloaded);
	}

	/** Records whether a furnace was in use (something in its input or output) the last time it was opened. */
	public static void noteFurnace(BlockPos pos, boolean inUse) {
		sync();
		if (inUse)
			furnacesInUse.add(pos.immutable());
		else
			furnacesInUse.remove(pos);
	}

	/** True if the furnace had something in it the last time anyone looked (unknown counts as free). */
	public static boolean furnaceKnownInUse(BlockPos pos) {
		sync();
		return furnacesInUse.contains(pos);
	}

	/** Short summary like "2 furnaces, 1 crafting table". */
	public static String stationSummary() {
		sync();
		if (stations.isEmpty())
			return "none";
		Map<Stations.Type, Integer> counts = new LinkedHashMap<>();
		for (Stations.Type t : Stations.Type.values())
			counts.put(t, 0);
		for (Stations.Type t : stations.values())
			counts.merge(t, 1, Integer::sum);
		List<String> parts = new ArrayList<>();
		for (Map.Entry<Stations.Type, Integer> e : counts.entrySet())
			if (e.getValue() > 0)
				parts.add(e.getKey().count(e.getValue()));
		return String.join(", ", parts);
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

	/** Records what's in a base chest right now (and saves it if it changed). */
	public static void remember(BlockPos pos, Map<Item, Integer> items) {
		sync();
		if (!chests.contains(pos))
			return;
		pos = key(pos);
		BlockPos other = otherHalf(pos);
		if (other != null && contents.remove(other) != null)
			save(); // the other half's stale copy of the same inventory
		Map<Item, Integer> old = contents.get(pos);
		seenAt.put(pos, System.currentTimeMillis());
		if (items.equals(old))
			return;
		contents.put(pos.immutable(), new HashMap<>(items));
		save();
	}

	/** What the bot last saw in this chest, or null if it hasn't looked yet. */
	public static @Nullable Map<Item, Integer> known(BlockPos pos) {
		sync();
		return contents.get(key(pos));
	}

	/** When the chest's contents were last seen (epoch millis), or 0 if never. */
	public static long lastSeen(BlockPos pos) {
		sync();
		return seenAt.getOrDefault(key(pos), 0L);
	}

	/** Total of an item across all base chests, from remembered contents. */
	public static int knownTotal(Item item) {
		sync();
		int n = 0;
		for (Map.Entry<BlockPos, Map<Item, Integer>> e : contents.entrySet())
			if (key(e.getKey()).equals(e.getKey())) // Each double chest once
				n += e.getValue().getOrDefault(item, 0);
		return n;
	}

	/** Every item across all checked base chests, most plentiful first. */
	public static Map<Item, Integer> totals() {
		sync();
		Map<Item, Integer> sum = new HashMap<>();
		for (Map.Entry<BlockPos, Map<Item, Integer>> ce : contents.entrySet()) {
			if (!key(ce.getKey()).equals(ce.getKey()))
				continue; // Each double chest once
			for (Map.Entry<Item, Integer> e : ce.getValue().entrySet())
				sum.merge(e.getKey(), e.getValue(), Integer::sum);
		}
		List<Map.Entry<Item, Integer>> list = new ArrayList<>(sum.entrySet());
		list.sort((a, b) -> b.getValue() != a.getValue().intValue() ? Integer.compare(b.getValue(), a.getValue())
				: MaterialReport.itemName(a.getKey()).compareTo(MaterialReport.itemName(b.getKey())));
		Map<Item, Integer> out = new LinkedHashMap<>();
		for (Map.Entry<Item, Integer> e : list)
			out.put(e.getKey(), e.getValue());
		return out;
	}

	/** Base chests whose contents are known. */
	public static int scannedCount() {
		sync();
		int n = 0;
		for (BlockPos p : chests)
			if (contents.containsKey(key(p)))
				n++;
		return n;
	}

	/** Base chests never looked inside. */
	public static int unscannedCount() {
		return chestCount() - scannedCount();
	}

	// ------------------------------------------------------------------ storage

	/**
	 * Loads the current world's base data when the world or dimension changes. Farm/mine data and
	 * bounds/chest data are parsed in separate try blocks, so a problem in one part never loses the
	 * other.
	 */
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
		corner1 = corner2 = null;
		chests.clear();
		contents.clear();
		seenAt.clear();
		stations.clear();
		furnacesInUse.clear();
		farms.clear();
		pens.clear();
		plots.clear();
		mineStart = null;
		burrowMin = burrowMax = burrowDoor = burrowRoom = null;
		burrowDir = Direction.NORTH;
		mineBottom = null;
		mineDir = Direction.NORTH;
		mineBranches = 0;
		mineTunnel = 0;
		if (!(root.get(WorldStore.dimension()) instanceof JsonObject o))
			return;
		try {
			if (o.get("farms") instanceof JsonArray fa) {
				for (JsonElement e : fa) {
					if (!(e instanceof JsonObject f))
						continue;
					farms.add(new Farm(f.get("name").getAsString(), f.get("x1").getAsInt(), f.get("y1").getAsInt(), f.get("z1").getAsInt(), f.get("x2").getAsInt(),
							f.get("y2").getAsInt(), f.get("z2").getAsInt()));
				}
			}
			if (o.get("pens") instanceof JsonArray pa)
				for (JsonElement e : pa) {
					if (!(e instanceof JsonObject f))
						continue;
					pens.add(new Farm(f.get("name").getAsString(), f.get("x1").getAsInt(), f.get("y1").getAsInt(), f.get("z1").getAsInt(), f.get("x2").getAsInt(),
							f.get("y2").getAsInt(), f.get("z2").getAsInt()));
				}
			if (o.get("plots") instanceof JsonObject po)
				for (Map.Entry<String, JsonElement> e : po.entrySet()) {
					BlockPos p = parsePos(e.getKey());
					if (p != null)
						plots.put(p, e.getValue().getAsString());
				}
			if (o.get("mine") instanceof JsonObject mo) {
				if (mo.has("x"))
					mineStart = new BlockPos(mo.get("x").getAsInt(), mo.get("y").getAsInt(), mo.get("z").getAsInt());
				if (mo.has("dir")) {
					Direction d = Direction.byName(mo.get("dir").getAsString());
					if (d != null && d.getAxis().isHorizontal())
						mineDir = d;
				}
				if (mo.has("bx"))
					mineBottom = new BlockPos(mo.get("bx").getAsInt(), mo.get("by").getAsInt(), mo.get("bz").getAsInt());
				mineBranches = mo.has("branches") ? mo.get("branches").getAsInt() : 0;
				mineTunnel = mo.has("tunnel") ? mo.get("tunnel").getAsInt() : 0;
			}
			if (o.get("burrow") instanceof JsonObject bo) {
				burrowMin = parsePos(bo.get("min").getAsString());
				burrowMax = parsePos(bo.get("max").getAsString());
				burrowDoor = parsePos(bo.get("door").getAsString());
				burrowRoom = parsePos(bo.get("room").getAsString());
				Direction d = Direction.byName(bo.get("dir").getAsString());
				burrowDir = d != null && d.getAxis().isHorizontal() ? d : Direction.NORTH;
				if (burrowMin == null || burrowMax == null || burrowDoor == null || burrowRoom == null)
					burrowMin = burrowMax = burrowDoor = burrowRoom = null;
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Bad farm/mine data for {}", key, e);
		}
		try {
			if (o.get("bounds") instanceof JsonObject b) {
				corner1 = new BlockPos(b.get("x1").getAsInt(), b.get("y1").getAsInt(), b.get("z1").getAsInt());
				corner2 = new BlockPos(b.get("x2").getAsInt(), b.get("y2").getAsInt(), b.get("z2").getAsInt());
			}
			if (o.get("chests") instanceof JsonArray a) {
				for (JsonElement e : a)
					if (e instanceof JsonArray xyz && xyz.size() == 3)
						chests.add(new BlockPos(xyz.get(0).getAsInt(), xyz.get(1).getAsInt(), xyz.get(2).getAsInt()));
			}
			if (o.get("stations") instanceof JsonArray a) {
				for (JsonElement e : a) {
					if (e instanceof JsonArray s && s.size() == 4) {
						Stations.Type t = Stations.Type.byId(s.get(3).getAsString());
						if (t != null)
							stations.put(new BlockPos(s.get(0).getAsInt(), s.get(1).getAsInt(), s.get(2).getAsInt()), t);
					}
				}
			}
			if (o.get("contents") instanceof JsonObject c) {
				for (Map.Entry<String, JsonElement> e : c.entrySet()) {
					BlockPos p = parsePos(e.getKey());
					if (p == null || !(e.getValue() instanceof JsonObject chest))
						continue;
					Map<Item, Integer> items = new HashMap<>();
					if (chest.get("items") instanceof JsonObject io) {
						for (Map.Entry<String, JsonElement> ie : io.entrySet()) {
							Optional<Item> item = itemById(ie.getKey());
							item.ifPresent(i -> items.merge(i, ie.getValue().getAsInt(), Integer::sum));
						}
					}
					contents.put(p, items);
					if (chest.has("seen"))
						seenAt.put(p, chest.get("seen").getAsLong());
				}
			}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Bad base data for {}", key, e);
		}
	}

	/** Serializes the current place's data into {@link #root} and writes the file. */
	private static void save() {
		if (currentKey == null)
			return;
		JsonObject o = new JsonObject();
		if (corner1 != null && corner2 != null) {
			JsonObject b = new JsonObject();
			b.addProperty("x1", corner1.getX());
			b.addProperty("y1", corner1.getY());
			b.addProperty("z1", corner1.getZ());
			b.addProperty("x2", corner2.getX());
			b.addProperty("y2", corner2.getY());
			b.addProperty("z2", corner2.getZ());
			o.add("bounds", b);
		}
		JsonArray a = new JsonArray();
		for (BlockPos p : chests) {
			JsonArray xyz = new JsonArray();
			xyz.add(p.getX());
			xyz.add(p.getY());
			xyz.add(p.getZ());
			a.add(xyz);
		}
		o.add("chests", a);
		JsonArray st = new JsonArray();
		for (Map.Entry<BlockPos, Stations.Type> e : stations.entrySet()) {
			JsonArray s = new JsonArray();
			s.add(e.getKey().getX());
			s.add(e.getKey().getY());
			s.add(e.getKey().getZ());
			s.add(e.getValue().id());
			st.add(s);
		}
		o.add("stations", st);
		JsonObject c = new JsonObject();
		for (Map.Entry<BlockPos, Map<Item, Integer>> e : contents.entrySet()) {
			JsonObject chest = new JsonObject();
			chest.addProperty("seen", seenAt.getOrDefault(e.getKey(), 0L));
			JsonObject items = new JsonObject();
			for (Map.Entry<Item, Integer> ie : e.getValue().entrySet())
				items.addProperty(BuiltInRegistries.ITEM.getKey(ie.getKey()).toString(), ie.getValue());
			chest.add("items", items);
			c.add(posKey(e.getKey()), chest);
		}
		o.add("contents", c);
		JsonArray fa = new JsonArray();
		for (Farm f : farms) {
			JsonObject fo = new JsonObject();
			fo.addProperty("name", f.name());
			fo.addProperty("x1", f.minX());
			fo.addProperty("y1", f.minY());
			fo.addProperty("z1", f.minZ());
			fo.addProperty("x2", f.maxX());
			fo.addProperty("y2", f.maxY());
			fo.addProperty("z2", f.maxZ());
			fa.add(fo);
		}
		o.add("farms", fa);
		JsonArray pa = new JsonArray();
		for (Farm f : pens) {
			JsonObject fo = new JsonObject();
			fo.addProperty("name", f.name());
			fo.addProperty("x1", f.minX());
			fo.addProperty("y1", f.minY());
			fo.addProperty("z1", f.minZ());
			fo.addProperty("x2", f.maxX());
			fo.addProperty("y2", f.maxY());
			fo.addProperty("z2", f.maxZ());
			pa.add(fo);
		}
		o.add("pens", pa);
		JsonObject po = new JsonObject();
		for (Map.Entry<BlockPos, String> e : plots.entrySet())
			po.addProperty(posKey(e.getKey()), e.getValue());
		o.add("plots", po);
		JsonObject mo = new JsonObject();
		if (mineStart != null) {
			mo.addProperty("x", mineStart.getX());
			mo.addProperty("y", mineStart.getY());
			mo.addProperty("z", mineStart.getZ());
		}
		mo.addProperty("dir", mineDir.getSerializedName());
		if (mineBottom != null) {
			mo.addProperty("bx", mineBottom.getX());
			mo.addProperty("by", mineBottom.getY());
			mo.addProperty("bz", mineBottom.getZ());
		}
		mo.addProperty("branches", mineBranches);
		mo.addProperty("tunnel", mineTunnel);
		o.add("mine", mo);
		if (burrowMin != null && burrowMax != null && burrowDoor != null && burrowRoom != null) {
			JsonObject bo = new JsonObject();
			bo.addProperty("min", posKey(burrowMin));
			bo.addProperty("max", posKey(burrowMax));
			bo.addProperty("door", posKey(burrowDoor));
			bo.addProperty("room", posKey(burrowRoom));
			bo.addProperty("dir", burrowDir.getSerializedName());
			o.add("burrow", bo);
		}
		Path file = WorldStore.file(FILE_NAME);
		if (file == null)
			return;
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

	/** "x,y,z" key used for positions in JSON objects. */
	private static String posKey(BlockPos p) {
		return p.getX() + "," + p.getY() + "," + p.getZ();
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

	/** Looks up an item by id string ("minecraft:coal"); empty if the id is malformed or unknown. Shared by other stores. */
	static Optional<Item> itemById(String id) {
		ResourceLocation rl = ResourceLocation.tryParse(id);
		if (rl == null)
			return Optional.empty();
		return BuiltInRegistries.ITEM.getOptional(rl);
	}
}
