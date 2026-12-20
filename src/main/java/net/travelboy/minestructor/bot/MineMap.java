package net.travelboy.minestructor.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The bot's memory of its mine: the layout it dug and what it saw down there.
 *
 * <h2>What</h2>
 * <ul>
 *   <li><b>Stairs</b>: every step of the staircase down (in order).</li>
 *   <li><b>Tunnels</b>: every finished stretch of corridor or branch (from, to; 2 high).</li>
 *   <li><b>Torches</b>: where it put torches.</li>
 *   <li><b>Hazards</b>: lava or water it ran into; tunnels near them aren't dug again.</li>
 *   <li><b>Ores</b>: ores it saw in the walls but didn't need then (by block id). When a later trip
 *       needs that ore, it goes straight back to them before digging new tunnel.</li>
 *   <li><b>Levels</b>: every mining height it has worked, with where the stairs reached it (the
 *       level's bottom), the corridor direction and how far the corridor and branches got. A trip to a
 *       height it has mined before picks up exactly where the last one stopped.</li>
 *   <li><b>Stair direction</b>, so a deeper trip carries on down the same staircase.</li>
 * </ul>
 * It also finds tunnels that are already there ({@link #findExistingTunnel}): the player's own,
 * or older ones of the bot's, as long as they're connected to the surface or the bot's stairs.
 *
 * <h2>Why</h2>
 * Feature request: "the mine should be saved in its memory, like the layout and such, that's an
 * important feature on the backend". {@link BaseData} only kept the entrance, the direction, the
 * staircase bottom and two counters, so the bot forgot everything it had seen on the way: iron left
 * in a wall, the lava pocket it turned away from, where its torches were.
 *
 * <h2>Storage</h2>
 * {@code mine.json} in this world's folder ({@link WorldStore#file}), split by dimension, loaded
 * lazily and reloaded when the world or dimension changes (like {@link Atlas}). Lists are capped so
 * the file stays small.
 *
 * <h2>Porting notes</h2>
 * Plain Gson, {@code BlockPos} and the block registry; nothing version-specific.
 */
final class MineMap {
	private static final String FILE_NAME = "mine.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int MAX_STAIRS = 400, MAX_TUNNELS = 600, MAX_TORCHES = 400, MAX_HAZARDS = 200, MAX_ORES_PER_KIND = 64;

	/** A finished stretch of tunnel, 2 high. */
	record Tunnel(BlockPos from, BlockPos to) {
	}

	/** A mining height: where it's reached from, the corridor direction, and how far it got. */
	record MineLevel(BlockPos bottom, Direction dir, int tunnel, int branches) {
	}

	/** An open tunnel found in the world: a spot in it and the way it runs. */
	record Found(BlockPos pos, Direction dir) {
	}

	private static final Map<Integer, MineLevel> levels = new LinkedHashMap<>();
	private static @Nullable Direction stairDir;
	/** Tunnel spots that couldn't be reached this session (not saved). */
	private static final java.util.Set<BlockPos> rejected = new java.util.HashSet<>();

	private static JsonObject root = new JsonObject();
	private static @Nullable String loadedWorld;
	private static String currentKey = "";
	private static final List<BlockPos> stairs = new ArrayList<>();
	private static final List<Tunnel> tunnels = new ArrayList<>();
	private static final List<BlockPos> torches = new ArrayList<>();
	private static final List<BlockPos> hazards = new ArrayList<>();
	private static final Map<String, List<BlockPos>> ores = new LinkedHashMap<>();

	private MineMap() {
	}

	// ------------------------------------------------------------------ recording

	static void addStair(BlockPos p) {
		sync();
		if (!stairs.contains(p)) {
			stairs.add(p.immutable());
			trim(stairs, MAX_STAIRS);
			save();
		}
	}

	static void addTunnel(BlockPos from, BlockPos to) {
		sync();
		Tunnel t = new Tunnel(from.immutable(), to.immutable());
		if (!tunnels.contains(t)) {
			tunnels.add(t);
			trim(tunnels, MAX_TUNNELS);
			save();
		}
	}

	static void addTorch(BlockPos p) {
		sync();
		if (!torches.contains(p)) {
			torches.add(p.immutable());
			trim(torches, MAX_TORCHES);
			save();
		}
	}

	static void addHazard(BlockPos p) {
		sync();
		for (BlockPos q : hazards)
			if (q.distSqr(p) < 4)
				return;
		hazards.add(p.immutable());
		trim(hazards, MAX_HAZARDS);
		save();
	}

	/** Remembers ores seen in the walls (not needed right now); saves once for the batch. */
	static void addOres(Level level, Collection<BlockPos> seen) {
		sync();
		boolean changed = false;
		for (BlockPos p : seen) {
			String id = BuiltInRegistries.BLOCK.getKey(level.getBlockState(p).getBlock()).toString();
			List<BlockPos> l = ores.computeIfAbsent(id, k -> new ArrayList<>());
			if (!l.contains(p)) {
				l.add(p.immutable());
				trim(l, MAX_ORES_PER_KIND);
				changed = true;
			}
		}
		if (changed)
			save();
	}

	/** Forgets an ore spot (mined, or found to be something else now). */
	static void forgetOre(BlockPos p) {
		sync();
		boolean changed = false;
		for (List<BlockPos> l : ores.values())
			changed |= l.remove(p);
		if (changed)
			save();
	}

	// ------------------------------------------------------------------ queries

	/**
	 * Remembered ore spots of these blocks within {@code r} blocks of {@code from} that are loaded and
	 * still that ore, nearest first. Spots that turned into something else are forgotten.
	 */
	static List<BlockPos> oresNear(Level level, Collection<Block> blocks, BlockPos from, int r) {
		sync();
		List<BlockPos> out = new ArrayList<>();
		List<BlockPos> gone = new ArrayList<>();
		for (Block b : blocks) {
			List<BlockPos> l = ores.get(BuiltInRegistries.BLOCK.getKey(b).toString());
			if (l == null)
				continue;
			for (BlockPos p : l) {
				if (p.distSqr(from) > (double) r * r || !level.isLoaded(p))
					continue;
				if (level.getBlockState(p).is(b))
					out.add(p);
				else
					gone.add(p);
			}
		}
		for (BlockPos p : gone)
			forgetOre(p);
		out.sort(java.util.Comparator.comparingDouble(p -> p.distSqr(from)));
		return out;
	}

	/** True if a remembered hazard is within {@code r} blocks of the box. */
	static boolean hazardNear(BlockPos a, BlockPos b, int r) {
		sync();
		BlockPos lo = net.travelboy.minestructor.compat.Inv.min(a, b).offset(-r, -r, -r), hi = net.travelboy.minestructor.compat.Inv.max(a, b).offset(r, r, r);
		for (BlockPos h : hazards)
			if (h.getX() >= lo.getX() && h.getX() <= hi.getX() && h.getY() >= lo.getY() && h.getY() <= hi.getY() && h.getZ() >= lo.getZ() && h.getZ() <= hi.getZ())
				return true;
		return false;
	}

	/** Remembered torches (for re-lighting stretches whose torches are gone). */
	static List<BlockPos> torches() {
		sync();
		return List.copyOf(torches);
	}

	/** Forgets a torch that's gone (it gets re-placed by the lighting rule). */
	static void forgetTorch(BlockPos p) {
		sync();
		if (torches.remove(p))
			save();
	}

	/** A short summary for chat ("42 steps, 120 blocks of tunnel, 14 torches, 3 ore spots"). */
	static String summary() {
		sync();
		int tunnelBlocks = 0;
		for (Tunnel t : tunnels)
			tunnelBlocks += t.from().distManhattan(t.to()) + 1;
		int oreSpots = 0;
		for (List<BlockPos> l : ores.values())
			oreSpots += l.size();
		return stairs.size() + " steps, " + tunnelBlocks + " blocks of tunnel, " + torches.size() + " torches, " + oreSpots + " ore spot" + (oreSpots == 1 ? "" : "s")
				+ " remembered";
	}

	// ------------------------------------------------------------------ levels and stairs

	/** The mining level at this height, or null. */
	static @Nullable MineLevel level(int y) {
		sync();
		return levels.get(y);
	}

	/** Saves a mining level's progress (keyed by its bottom's height). */
	static void saveLevel(BlockPos bottom, Direction dir, int tunnel, int branches) {
		sync();
		levels.put(bottom.getY(), new MineLevel(bottom.immutable(), dir, tunnel, branches));
		save();
	}

	/** The direction the staircase goes down, or null before the first step. */
	static @Nullable Direction stairDir() {
		sync();
		return stairDir;
	}

	static void setStairDir(Direction d) {
		sync();
		if (d != stairDir) {
			stairDir = d;
			save();
		}
	}

	/**
	 * The deepest remembered stair step at or above {@code y} that is still open (feet and head air,
	 * solid floor), or null. A trip carries on down from there instead of walking every step again.
	 */
	static @Nullable BlockPos deepestStairAbove(net.minecraft.world.level.Level level, int y) {
		sync();
		BlockPos best = null;
		for (BlockPos p : stairs)
			if (p.getY() >= y && (best == null || p.getY() < best.getY()) && level.isLoaded(p) && open(level, p))
				best = p;
		return best;
	}

	/** Feet and head air (or a torch) and a solid floor. */
	static boolean open(net.minecraft.world.level.Level level, BlockPos p) {
		return passable(level.getBlockState(p)) && passable(level.getBlockState(p.above()))
				&& level.getBlockState(p.below()).isFaceSturdy(level, p.below(), Direction.UP) && level.getFluidState(p).isEmpty();
	}

	private static boolean passable(net.minecraft.world.level.block.state.BlockState s) {
		return s.isAir() || s.getBlock() instanceof net.minecraft.world.level.block.TorchBlock || (s.canBeReplaced() && s.getFluidState().isEmpty());
	}

	/**
	 * Looks for a tunnel that's already there near {@code around}, at {@code y} (one up or down
	 * allowed): a 1-2 wide, 2-high passage running straight for at least 5 blocks with walls on its
	 * sides, connected through open space to the surface or to the bot's stairs (so it can actually be
	 * walked to without digging). The player's own tunnels, an old mine, or the bot's own from before
	 * its memory. Nearest first; null if none.
	 */
	static @Nullable Found findExistingTunnel(net.minecraft.world.level.Level level, BlockPos around, int y) {
		sync();
		List<Found> found = new ArrayList<>();
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dy = 0; dy <= 2; dy++) {
			int yy = y + (dy == 0 ? 0 : dy == 1 ? -1 : 1);
			for (int dx = -24; dx <= 24; dx++)
				for (int dz = -24; dz <= 24; dz++) {
					m.set(around.getX() + dx, yy, around.getZ() + dz);
					if (!level.isLoaded(m) || !open(level, m) || level.canSeeSky(m) || rejected.contains(m))
						continue;
					Direction run = tunnelRun(level, m);
					if (run != null)
						found.add(new Found(m.immutable(), run));
				}
		}
		found.sort(java.util.Comparator.comparingDouble(f -> f.pos().distSqr(around)));
		int tried = 0;
		for (Found f : found) {
			if (tried++ >= 12)
				break;
			if (hazardNear(f.pos(), f.pos(), 2))
				continue;
			if (connected(level, f.pos()))
				return f;
			rejected.add(f.pos());
		}
		return null;
	}

	/** Marks a found tunnel spot as unreachable for this session. */
	static void reject(BlockPos p) {
		rejected.add(p.immutable());
	}

	/** The direction a tunnel runs from here (5+ open blocks with walls beside them), or null. */
	private static @Nullable Direction tunnelRun(net.minecraft.world.level.Level level, BlockPos p) {
		for (Direction d : Direction.Plane.HORIZONTAL) {
			int run = 0, walled = 0;
			for (int k = 1; k <= 6; k++) {
				BlockPos q = p.relative(d, k);
				if (!open(level, q))
					break;
				run++;
				Direction l = d.getClockWise(), r = d.getCounterClockWise();
				boolean wallL = level.getBlockState(q.relative(l)).isSolidRender(level, q.relative(l)) || level.getBlockState(q.relative(l, 2)).isSolidRender(level, q.relative(l, 2));
				boolean wallR = level.getBlockState(q.relative(r)).isSolidRender(level, q.relative(r)) || level.getBlockState(q.relative(r, 2)).isSolidRender(level, q.relative(r, 2));
				boolean roof = level.getBlockState(q.above(2)).isSolidRender(level, q.above(2));
				if (wallL && wallR && roof)
					walled++;
			}
			if (run >= 5 && walled >= 4)
				return d;
		}
		return null;
	}

	/**
	 * True if open, walkable space links {@code start} to the sky or to one of the bot's stair steps
	 * (flood fill over standing spots, steps of one block up or down, at most 4000 spots).
	 */
	private static boolean connected(net.minecraft.world.level.Level level, BlockPos start) {
		java.util.Set<BlockPos> stairSet = new java.util.HashSet<>(stairs);
		java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
		java.util.Set<BlockPos> seen = new java.util.HashSet<>();
		q.add(start);
		seen.add(start);
		while (!q.isEmpty() && seen.size() < 4000) {
			BlockPos p = q.poll();
			if (level.canSeeSky(p) || stairSet.contains(p))
				return true;
			for (Direction d : Direction.Plane.HORIZONTAL)
				for (int dy = -1; dy <= 1; dy++) {
					BlockPos n = p.relative(d).offset(0, dy, 0);
					if (seen.contains(n) || !level.isLoaded(n) || !open(level, n))
						continue;
					if (dy == 1 && !passable(level.getBlockState(p.above(2))))
						continue; // no headroom to step up
					seen.add(n);
					q.add(n);
				}
		}
		return false;
	}

	/**
	 * Forgets the layout (levels, stairs, stair direction) when a new mine entrance is set or the
	 * player resets the mine. Tunnels, torches, hazards and ores stay: they're still where they are.
	 */
	static void forgetLayout() {
		sync();
		levels.clear();
		stairs.clear();
		stairDir = null;
		save();
	}

	// ------------------------------------------------------------------ storage

	private static <T> void trim(List<T> l, int max) {
		while (l.size() > max)
			l.remove(0); // oldest first
	}

	private static void sync() {
		String world = WorldStore.world();
		String key = WorldStore.placeKey();
		if (key.equals(currentKey) && Objects.equals(world, loadedWorld))
			return;
		if (!Objects.equals(world, loadedWorld)) {
			loadedWorld = world;
			root = readFile();
		}
		currentKey = key;
		stairs.clear();
		tunnels.clear();
		torches.clear();
		hazards.clear();
		ores.clear();
		levels.clear();
		stairDir = null;
		if (!(root.get(WorldStore.dimension()) instanceof JsonObject o))
			return;
		try {
			JsonElement sd = o.get("stairDir");
			if (sd != null && sd.isJsonPrimitive())
				stairDir = Direction.byName(sd.getAsString());
			if (o.get("levels") instanceof JsonArray la)
				for (JsonElement el : la) {
					String[] f = el.getAsString().split(";");
					BlockPos b = f.length == 4 ? parse(f[0]) : null;
					Direction d = f.length == 4 ? Direction.byName(f[1]) : null;
					if (b != null && d != null)
						levels.put(b.getY(), new MineLevel(b, d, Integer.parseInt(f[2]), Integer.parseInt(f[3])));
				}
			readList(o, "stairs", stairs);
			readList(o, "torches", torches);
			readList(o, "hazards", hazards);
			if (o.get("tunnels") instanceof JsonArray ta)
				for (JsonElement el : ta) {
					String[] two = el.getAsString().split(";");
					BlockPos a = two.length == 2 ? parse(two[0]) : null, b = two.length == 2 ? parse(two[1]) : null;
					if (a != null && b != null)
						tunnels.add(new Tunnel(a, b));
				}
			if (o.get("ores") instanceof JsonObject oo)
				for (Map.Entry<String, JsonElement> e : oo.entrySet()) {
					List<BlockPos> l = new ArrayList<>();
					if (e.getValue() instanceof JsonArray a)
						for (JsonElement el : a) {
							BlockPos p = parse(el.getAsString());
							if (p != null)
								l.add(p);
						}
					if (!l.isEmpty())
						ores.put(e.getKey(), l);
				}
		} catch (Exception e) {
			MinestructorMod.LOGGER.warn("Minestructor: couldn't read the mine map", e);
		}
	}

	private static void readList(JsonObject o, String name, List<BlockPos> into) {
		if (o.get(name) instanceof JsonArray a)
			for (JsonElement el : a) {
				BlockPos p = parse(el.getAsString());
				if (p != null)
					into.add(p);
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
		Path file = WorldStore.file(FILE_NAME);
		if (file == null)
			return;
		JsonObject o = new JsonObject();
		o.add("stairs", toArray(stairs));
		JsonArray ta = new JsonArray();
		for (Tunnel t : tunnels)
			ta.add(key(t.from()) + ";" + key(t.to()));
		o.add("tunnels", ta);
		o.add("torches", toArray(torches));
		o.add("hazards", toArray(hazards));
		JsonObject oo = new JsonObject();
		for (Map.Entry<String, List<BlockPos>> e : ores.entrySet())
			oo.add(e.getKey(), toArray(e.getValue()));
		o.add("ores", oo);
		if (stairDir != null)
			o.addProperty("stairDir", stairDir.getSerializedName());
		JsonArray la = new JsonArray();
		for (MineLevel l : levels.values())
			la.add(key(l.bottom()) + ";" + l.dir().getSerializedName() + ";" + l.tunnel() + ";" + l.branches());
		o.add("levels", la);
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

	private static JsonArray toArray(List<BlockPos> l) {
		JsonArray a = new JsonArray();
		for (BlockPos p : l)
			a.add(key(p));
		return a;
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
