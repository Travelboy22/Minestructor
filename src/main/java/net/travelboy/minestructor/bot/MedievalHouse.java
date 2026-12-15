package net.travelboy.minestructor.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * (user, 24 Oct 21:49: "look up and learn about minecraft medieval rustic houses, and create an incredible
 * intricate and wonderful generator that can create amazing looking houses like that ... a loading bar in game when the
 * player clicks random house ... go full power on this").
 *
 * <p>A medieval / rustic house designer in plain Java (no game classes, so it can be run and checked outside the game;
 * {@link HouseGenerator} turns its output into block states, a schematic and a placement). Block states come out as
 * strings ({@code minecraft:spruce_stairs[facing=north,half=bottom,shape=straight]}) in house coordinates: the front
 * (door) wall faces north (-z), the house lies to the south of the door.
 *
 * <h2>What the builders' guides teach, and how it's used here</h2>
 * <ul>
 *   <li><b>Massing</b>: never a plain box. A main hall (ridge along its length) plus, often, a cross-gabled wing to the
 *       back or front (L and T plans), sometimes a storey lower; dormers on the front slope of wide roofs.</li>
 *   <li><b>A stone base</b>: a raised foundation (1-2 blocks, steps up to the door), a flared plinth of stone-brick
 *       stairs, a ground storey of mixed stone (cobblestone, mossy cobblestone, stone, andesite, stone bricks, cracked)
 *       with more moss near the ground, or a timber ground storey on a stone course.</li>
 *   <li><b>Timber framing</b>: log posts at every corner and evenly along each wall (3-4 apart), horizontal beams at
 *       every floor and wall top (sill and plate), a mid rail in blank panels; plaster (white terracotta, calcite, mud
 *       bricks, stripped birch...) or stone between.</li>
 *   <li><b>Jetties</b>: upper storeys sticking out a block over the front and back, the overhang carried on corbels
 *       (upside-down stairs) under the posts.</li>
 *   <li><b>Steep roofs</b> with overhangs: stairs, steeper than 45° on most (full blocks under the stairs where the roof
 *       rises two a step), two roof woods mixed for texture, a full-block ridge, eave and barge trim under the
 *       overhangs, timber-framed gables with a small window; valleys where the wing meets the hall.</li>
 *   <li><b>Depth and detail</b>: windows in each wall panel with trapdoor shutters, sills of upside-down stairs, flower
 *       pots or leafy window boxes; a stone chimney up a gable end with a lit campfire on top and a hearth inside; a
 *       door canopy with hanging lanterns; a path, a lantern post, bushes and flowers, a woodpile.</li>
 *   <li><b>Inside</b>: plank floors on log joists (beams show from below), a staircase between floors with a rail
 *       round the well, hanging lanterns, a kitchen corner (crafting table, furnace, smoker, barrels, chests), a table
 *       with chairs, beds, a chest at the foot, bookshelves, carpets.</li>
 * </ul>
 *
 * <h2>How</h2>
 * {@link #design} makes {@code candidates} random designs and keeps the one that scores best (proportions, roof height
 * against wall height, windows per wall, features, size the builder can manage). Each design: choose a palette and the
 * volumes; per storey, the union of the volumes' floor plans is the storey mask, its outline (8-neighbour) is the wall,
 * straight wall runs get evenly spaced posts and panels; windows, the door, decor go into panels; each volume's roof is a
 * profile across its span ({@code rise} steps from the eaves) rendered where it isn't inside another volume; fix-ups set
 * stair corner shapes (the game's rule) and fence/pane/wall connections from the neighbours, so the schematic matches
 * what the game would make.
 */
public final class MedievalHouse {
	private MedievalHouse() {
	}

	// ================================================================== public API

	/** How far the ground drops below the player's feet level at an offset from where they stand (house axes). */
	public interface Terrain {
		/** Air blocks below y = 0 here before solid ground (0: solid ground right under y = 0), or -1 if unknown. */
		int drop(int dx, int dz);
	}

	/** Progress for a loading bar. */
	public interface Progress {
		void update(double fraction, String stage);
	}

	/** A finished design. */
	public static final class Result {
		/** Block states by packed position ({@link #pack}); air isn't listed. */
		public final Map<Long, String> blocks;
		/** Where the player stood: the spot in front of the steps (house coordinates). */
		public final int anchorX, anchorY, anchorZ;
		public final String description;
		public final int seed, storeys;
		public final double score;
		public final int candidates;

		Result(Map<Long, String> blocks, int ax, int ay, int az, String description, int seed, int storeys, double score, int candidates) {
			this.blocks = blocks;
			this.anchorX = ax;
			this.anchorY = ay;
			this.anchorZ = az;
			this.description = description;
			this.seed = seed;
			this.storeys = storeys;
			this.score = score;
			this.candidates = candidates;
		}
	}

	/** Designs {@code candidates} houses from {@code seed} and returns the best. */
	public static Result design(int seed, int candidates, Terrain terrain, Progress progress) {
		Random master = new Random(seed);
		Plan best = null;
		double bestScore = -1e9;
		for (int i = 0; i < candidates; i++) {
			int s = master.nextInt(1 << 30);
			Plan p = new Plan(s, terrain);
			try {
				p.build();
			} catch (RuntimeException ex) {
				continue; // an odd combination: skip it
			}
			double sc = p.score();
			if (sc > bestScore) {
				bestScore = sc;
				best = p;
			}
			if (progress != null)
				progress.update((i + 1) / (double) (candidates + 1), "Designing: " + (i + 1) + " of " + candidates + " ideas" + (best != null ? " (best so far: " + best.shortName() + ")" : ""));
		}
		if (best == null)
			throw new IllegalStateException("no design worked");
		if (progress != null)
			progress.update(candidates / (double) (candidates + 1), "Finishing touches");
		best.fixups();
		Map<Long, String> out = new HashMap<>();
		for (Map.Entry<Long, B> e : best.g.entrySet())
			out.put(e.getKey(), e.getValue().toString());
		return new Result(out, best.anchorX, 0, best.anchorZ, best.describe(), seed, best.storeys, bestScore, candidates);
	}

	// ================================================================== positions

	/** Packs a position (x, z in -1000..1000, y in -1000..1000). */
	public static long pack(int x, int y, int z) {
		return ((long) (x + 1048576) << 42) | ((long) (y + 1048576) << 21) | (long) (z + 1048576);
	}

	public static int unpackX(long k) {
		return (int) ((k >>> 42) & 0x1FFFFF) - 1048576;
	}

	public static int unpackY(long k) {
		return (int) ((k >>> 21) & 0x1FFFFF) - 1048576;
	}

	public static int unpackZ(long k) {
		return (int) (k & 0x1FFFFF) - 1048576;
	}

	/** The four sides, with their offsets. */
	enum D {
		N(0, -1, "north"), E(1, 0, "east"), S(0, 1, "south"), W(-1, 0, "west");

		final int dx, dz;
		final String name;

		D(int dx, int dz, String name) {
			this.dx = dx;
			this.dz = dz;
			this.name = name;
		}

		D cw() {
			return values()[(ordinal() + 1) % 4];
		}

		D ccw() {
			return values()[(ordinal() + 3) % 4];
		}

		D opp() {
			return values()[(ordinal() + 2) % 4];
		}

		boolean alongX() {
			return dx != 0;
		}

		static D of(String n) {
			for (D d : values())
				if (d.name.equals(n))
					return d;
			return N;
		}
	}

	// ================================================================== block states

	/** A block state: id and properties. Immutable. */
	static final class B {
		final String id;
		final TreeMap<String, String> p;

		B(String id) {
			this(id, new TreeMap<>());
		}

		B(String id, TreeMap<String, String> p) {
			this.id = id;
			this.p = p;
		}

		B with(String k, String v) {
			TreeMap<String, String> q = new TreeMap<>(p);
			q.put(k, v);
			return new B(id, q);
		}

		String get(String k) {
			return p.get(k);
		}

		boolean is(String suffix) {
			return id.endsWith(suffix);
		}

		@Override
		public String toString() {
			if (p.isEmpty())
				return "minecraft:" + id;
			StringBuilder sb = new StringBuilder("minecraft:").append(id).append('[');
			boolean first = true;
			for (Map.Entry<String, String> e : p.entrySet()) {
				if (!first)
					sb.append(',');
				sb.append(e.getKey()).append('=').append(e.getValue());
				first = false;
			}
			return sb.append(']').toString();
		}
	}

	static B b(String id) {
		return new B(id);
	}

	static B stairs(String id, D facing, boolean top) {
		return b(id).with("facing", facing.name).with("half", top ? "top" : "bottom").with("shape", "straight").with("waterlogged", "false");
	}

	static B log(String id, char axis) {
		return b(id).with("axis", String.valueOf(axis));
	}

	static B slab(String id, String type) {
		return b(id).with("type", type).with("waterlogged", "false");
	}

	static B trapdoor(String id, D facing, boolean top, boolean open) {
		return b(id).with("facing", facing.name).with("half", top ? "top" : "bottom").with("open", String.valueOf(open)).with("powered", "false").with("waterlogged",
				"false");
	}

	static B lantern(boolean hanging) {
		return b("lantern").with("hanging", String.valueOf(hanging)).with("waterlogged", "false");
	}

	static B facing(String id, D f) {
		return b(id).with("facing", f.name);
	}

	/** True for blocks with full, solid faces (what fences, panes and walls join to). */
	static boolean full(B s) {
		if (s == null)
			return false;
		String id = s.id;
		if (id.endsWith("_stairs") || id.endsWith("_slab") || id.endsWith("_door") || id.endsWith("_trapdoor") || id.endsWith("_fence") || id.endsWith("_fence_gate")
				|| id.endsWith("_pane") || id.endsWith("_wall") || id.endsWith("lantern") || id.endsWith("campfire") || id.endsWith("_carpet") || id.endsWith("_bed")
				|| id.startsWith("potted_") || id.equals("flower_pot") || id.endsWith("_pressure_plate") || id.equals("chest") || id.endsWith("leaves") || id.equals("iron_bars")
				|| id.equals("ladder") || id.equals("cauldron") || id.equals("composter") || id.equals("torch") || id.equals("wall_torch") || isPlant(id) || id.equals("chain") || id.equals("lectern"))
			return false;
		return true;
	}

	static boolean isPlant(String id) {
		return id.equals("poppy") || id.equals("dandelion") || id.equals("cornflower") || id.equals("oxeye_daisy") || id.equals("azure_bluet") || id.equals("allium")
				|| id.equals("lily_of_the_valley") || id.equals("short_grass") || id.equals("fern") || id.equals("sweet_berry_bush") || id.equals("red_tulip")
				|| id.equals("white_tulip") || id.equals("pink_tulip") || id.equals("orange_tulip");
	}

	// ================================================================== palettes

	/** A material scheme. */
	static final class Palette {
		String name;
		String frame; // log id for posts and beams
		String[] infill; // upper storey wall fill (weighted list)
		int[] infillW;
		boolean groundStone; // ground storey of mixed stone
		String roofA, roofB; // roof stairs materials (B mixed in for texture)
		double roofMix;
		String roofFull; // full block for ridge and steep fill
		String trim; // wood family for trim stairs, trapdoors, fences, doors
		String floor; // floor planks
		String[] chimney;
		String plinth; // plinth stairs material
		String desc, roofName;
	}

	static final String[] STONE = { "cobblestone", "mossy_cobblestone", "stone", "andesite", "stone_bricks", "cracked_stone_bricks", "mossy_stone_bricks" };

	/** A wall scheme: frame, infill, trim wood, floor, chimney, and the odds of a stone ground storey. */
	record Walls(String name, String desc, String frame, String[] infill, int[] infillW, String trim, String floor, String[] chimney, String plinth, double stoneGround) {
	}

	/** A roof scheme: main stairs, the odd one mixed in, the full block for ridge and steep steps. */
	record Roof(String name, String a, String b, double mix, String full, String frameClash) {
	}

	static final Walls[] WALLS = {
			new Walls("tudor", "dark oak and white plaster", "dark_oak_log", new String[] { "calcite" }, new int[] { 1 }, "dark_oak", "spruce_planks",
					new String[] { "stone_bricks", "cracked_stone_bricks", "mossy_stone_bricks", "cobblestone" }, "stone_brick", 0.6),
			new Walls("cottage", "spruce and old plaster", "spruce_log", new String[] { "white_terracotta", "calcite" }, new int[] { 8, 2 }, "spruce", "oak_planks",
					new String[] { "cobblestone", "mossy_cobblestone", "stone", "andesite" }, "cobblestone", 0.6),
			new Walls("stone", "oak beams and stone", "stripped_oak_log", new String[] { "stone_bricks", "cobblestone", "andesite", "cracked_stone_bricks", "mossy_stone_bricks" },
					new int[] { 5, 3, 2, 1, 1 }, "spruce", "oak_planks", new String[] { "bricks" }, "stone_brick", 0.3),
			new Walls("mud", "oak and mud brick", "oak_log", new String[] { "mud_bricks", "packed_mud" }, new int[] { 7, 3 }, "spruce", "spruce_planks",
					new String[] { "bricks" }, "cobblestone", 0.5),
			new Walls("highland", "spruce and fieldstone", "spruce_log", new String[] { "cobblestone", "mossy_cobblestone", "stone", "andesite" }, new int[] { 6, 3, 2, 2 },
					"spruce", "spruce_planks", new String[] { "stone_bricks", "cobblestone", "mossy_cobblestone" }, "cobblestone", 0.3),
			new Walls("birch", "dark oak and birch", "dark_oak_log", new String[] { "stripped_birch_wood", "birch_planks" }, new int[] { 4, 1 }, "dark_oak", "dark_oak_planks",
					new String[] { "stone_bricks", "cracked_stone_bricks", "cobblestone" }, "stone_brick", 0.6),
			new Walls("sandstone", "spruce and warm plaster", "spruce_log", new String[] { "smooth_sandstone", "sandstone" }, new int[] { 8, 1 }, "spruce", "spruce_planks",
					new String[] { "cobblestone", "stone_bricks", "mossy_cobblestone" }, "stone_brick", 0.6),
			new Walls("brick", "dark oak and brick", "dark_oak_log", new String[] { "bricks" }, new int[] { 1 }, "dark_oak", "oak_planks",
					new String[] { "stone_bricks", "cobblestone" }, "stone_brick", 0.5),
	};

	static final Roof[] ROOFS = {
			new Roof("dark oak", "dark_oak", "spruce", 0.1, "dark_oak_planks", "dark_oak_log"),
			new Roof("spruce", "spruce", "dark_oak", 0.1, "spruce_planks", "spruce_log"),
			new Roof("slate", "deepslate_tile", "cobbled_deepslate", 0.15, "deepslate_tiles", ""),
			new Roof("tile", "brick", "mud_brick", 0.15, "bricks", ""),
			new Roof("old stone", "stone_brick", "mossy_stone_brick", 0.3, "stone_bricks", ""),
	};
	static final int[] ROOF_W = { 5, 4, 3, 2, 1 };

	static Palette palette(Random r) {
		Palette p = new Palette();
		Walls w = WALLS[r.nextInt(WALLS.length)];
		Roof rf;
		do {
			int sum = 0;
			for (int x : ROOF_W)
				sum += x;
			int k = r.nextInt(sum), i = 0;
			while (k >= ROOF_W[i])
				k -= ROOF_W[i++];
			rf = ROOFS[i];
		} while (rf.frameClash().equals(w.frame()) && r.nextDouble() < 0.8 || (w.name().equals("brick") && rf.name().equals("tile")));
		p.name = w.name();
		p.desc = w.desc();
		p.frame = w.frame();
		p.infill = w.infill();
		p.infillW = w.infillW();
		p.trim = w.trim();
		p.floor = w.floor();
		p.chimney = w.chimney();
		p.plinth = w.plinth();
		p.roofA = rf.a();
		p.roofB = rf.b();
		p.roofMix = rf.mix();
		p.roofFull = rf.full();
		p.roofName = rf.name();
		p.groundStone = r.nextDouble() < w.stoneGround();
		return p;
	}

	// ================================================================== a design

	/** One volume: a block of storeys with a gable roof. */
	static final class Vol {
		int x0, x1, z0, z1; // footprint (ground storey)
		int storeys; // 0 for a dormer
		boolean ridgeX; // ridge along x
		int ov; // roof overhang
		int[] rise; // roof rise per step from the eaves
		boolean main, dormer, jetty, shed;
		D shedUp; // lean-to: the way its roof rises (toward the main house)
		int wallTop; // y of the top plate
		int dormerBase; // dormers: y of the main wall top they stand on
		// top-storey rectangle (with jetty)
		int tx0, tx1, tz0, tz1;
	}

	static final class Plan {
		final int seed;
		final Random r;
		final Terrain terrain;
		final Map<Long, B> g = new HashMap<>();
		Palette pal;
		int fh; // foundation height (floor level of the ground storey is y = fh - 1)
		int[] h; // storey heights
		int[] F; // floor block level of each storey (F[k]), F[storeys] = top plate of the tallest
		int storeys;
		Vol main, wing, lean;
		final List<Vol> vols = new ArrayList<>();
		final List<Vol> dormers = new ArrayList<>();
		int doorX = -1, anchorX, anchorZ;
		boolean oriel;
		boolean jetty, shutters, potBoxes, leafBoxes, canopy, plinth, chimneyOn, midRail;
		int chimneyX = Integer.MIN_VALUE, chimneyZ, chimneySide; // side: -1 west end, +1 east end
		int windows, wallLen, doorPanels;
		final Set<Long> reserved = new HashSet<>(); // interior cells kept free (per storey, packed with y = floor level)
		int postSpacing;
		String wingDesc = "";

		Plan(int seed, Terrain t) {
			this.seed = seed;
			this.r = new Random(seed);
			this.terrain = t;
		}

		// ---------------------------------------------------------- grid helpers

		B get(int x, int y, int z) {
			return g.get(pack(x, y, z));
		}

		void put(int x, int y, int z, B s) {
			g.put(pack(x, y, z), s);
		}

		boolean empty(int x, int y, int z) {
			return !g.containsKey(pack(x, y, z));
		}

		void putIfEmpty(int x, int y, int z, B s) {
			g.putIfAbsent(pack(x, y, z), s);
		}

		void remove(int x, int y, int z) {
			g.remove(pack(x, y, z));
		}

		<T> T pick(T[] items, int[] w) {
			int sum = 0;
			for (int x : w)
				sum += x;
			int k = r.nextInt(sum);
			for (int i = 0; i < items.length; i++) {
				k -= w[i];
				if (k < 0)
					return items[i];
			}
			return items[items.length - 1];
		}

		String stoneAt(int y) {
			// more moss low down
			int[] w = { 40, 12 + Math.max(0, 2 - y) * 8, 10, 10, 14, 6, 4 + Math.max(0, 2 - y) * 3 };
			return pick(STONE, w);
		}

		B infill() {
			return b(pick(pal.infill, pal.infillW));
		}

		String roofStairs() {
			return (r.nextDouble() < pal.roofMix ? pal.roofB : pal.roofA) + "_stairs";
		}

		String chimneyBlock() {
			return pal.chimney[r.nextInt(pal.chimney.length)];
		}

		int drop(int x, int z) {
			if (terrain == null)
				return 0;
			int d = terrain.drop(x - anchorX, z - anchorZ);
			return d < 0 ? 0 : Math.min(d, 8);
		}

		// ---------------------------------------------------------- the plan

		void choose() {
			pal = palette(r);
			fh = r.nextDouble() < 0.55 ? 1 : 2;
			int span = new int[] { 7, 9, 9, 11 }[r.nextInt(4)];
			int len = span + 2 + r.nextInt(7);
			storeys = r.nextDouble() < 0.22 ? 1 : (r.nextDouble() < 0.18 && span <= 9 ? 3 : 2);
			h = new int[storeys];
			h[0] = r.nextDouble() < 0.5 ? 5 : 4;
			for (int k = 1; k < storeys; k++)
				h[k] = 4;
			F = new int[storeys + 1];
			F[0] = fh - 1;
			for (int k = 0; k < storeys; k++)
				F[k + 1] = F[k] + h[k];
			postSpacing = r.nextDouble() < 0.6 ? 4 : 5;
			jetty = storeys >= 2 && r.nextDouble() < 0.6;
			shutters = r.nextDouble() < 0.7;
			double box = r.nextDouble();
			potBoxes = box < 0.45;
			leafBoxes = box >= 0.45 && box < 0.75;
			canopy = r.nextDouble() < 0.75;
			plinth = r.nextDouble() < 0.6;
			chimneyOn = r.nextDouble() < 0.8;
			midRail = r.nextDouble() < 0.3;

			main = new Vol();
			main.main = true;
			main.x0 = 0;
			main.x1 = len - 1;
			main.z0 = 0;
			main.z1 = span - 1;
			main.storeys = storeys;
			main.ridgeX = true;
			main.ov = 1;
			main.jetty = jetty;
			vols.add(main);

			// A cross-gabled wing: back (most) or front, at one end or in the middle.
			if (r.nextDouble() < 0.6 && len >= 9) {
				Vol w = new Vol();
				int ws = Math.min(span - 2, new int[] { 5, 7, 7, 9 }[r.nextInt(4)]);
				if (ws % 2 == 0)
					ws--;
				ws = Math.max(5, ws);
				int depth = 3 + r.nextInt(5);
				boolean back = r.nextDouble() < 0.55;
				int where = r.nextInt(3); // 0 west end, 1 middle, 2 east end
				int wx0 = where == 0 ? 0 : where == 2 ? len - ws : (len - ws) / 2;
				w.x0 = wx0;
				w.x1 = wx0 + ws - 1;
				if (back) {
					w.z0 = main.z1 + 1;
					w.z1 = main.z1 + depth;
				} else {
					w.z0 = -depth;
					w.z1 = -1;
				}
				w.storeys = storeys >= 2 && r.nextDouble() < 0.5 ? storeys - 1 : storeys;
				w.ridgeX = false;
				w.ov = 1;
				wing = w;
				vols.add(w);
				wingDesc = (back ? "a " : "a front ") + (w.storeys < storeys ? "lower " : "") + "cross-gabled wing";
			}
			// A lean-to on one end (a one-storey outshot with a sloping roof), on two-storey houses.
			if (storeys >= 2 && r.nextDouble() < 0.4) {
				boolean east = r.nextBoolean();
				boolean blocked = wing != null && (east ? wing.x1 >= main.x1 - 1 : wing.x0 <= main.x0 + 1) && wing.z1 < 0;
				if (!blocked) {
					Vol l = new Vol();
					l.shed = true;
					int depth = 3;
					int wl = Math.max(4, span - 2 - r.nextInt(2));
					int zoff = main.z0 + (span - wl) / 2 + (r.nextBoolean() ? 0 : (span - wl) % 2);
					if (east) {
						l.x0 = main.x1 + 1;
						l.x1 = main.x1 + depth;
						l.shedUp = D.W;
					} else {
						l.x0 = main.x0 - depth;
						l.x1 = main.x0 - 1;
						l.shedUp = D.E;
					}
					l.z0 = zoff;
					l.z1 = zoff + wl - 1;
					l.storeys = 1;
					l.ov = 1;
					l.ridgeX = false;
					lean = l;
					vols.add(l);
				}
			}
			for (Vol v : vols) {
				v.wallTop = F[v.storeys];
				v.tx0 = v.x0;
				v.tx1 = v.x1;
				v.tz0 = v.z0;
				v.tz1 = v.z1;
				if (v.jetty && v.storeys >= 2) {
					v.tz0--;
					v.tz1++;
				}
			}
			// Roof profiles: aim for a roof about as tall as the walls (steeper than 45° on most).
			for (Vol v : vols)
				v.rise = riseFor(v);
			// Dormers on the front slope of a wide main roof (not over a front wing).
			int halfSteps = (main.tz1 - main.tz0 + 2 * main.ov) / 2;
			if (halfSteps >= 5 && r.nextDouble() < 0.55) {
				int n = len >= 13 ? 1 + r.nextInt(2) : 1;
				for (int i = 0; i < n; i++) {
					int c = n == 1 ? len / 2 : (i == 0 ? len / 3 : len - 1 - len / 3);
					if (wing != null && wing.z1 < 0 && c >= wing.x0 - 2 && c <= wing.x1 + 2)
						continue;
					Vol d = new Vol();
					d.dormer = true;
					d.x0 = c - 1;
					d.x1 = c + 1;
					d.z0 = main.tz0;
					d.z1 = main.tz0 + 3;
					d.tx0 = d.x0;
					d.tx1 = d.x1;
					d.tz0 = d.z0;
					d.tz1 = d.z1;
					d.ridgeX = false;
					d.ov = 1;
					d.dormerBase = main.wallTop;
					d.wallTop = main.wallTop + 3; // three rows of wall: a window two high
					d.rise = new int[] { 1, 1, 1 };
					dormers.add(d);
				}
				// keep them only if their ridge stays well under the main ridge
				dormers.removeIf(d -> d.wallTop + 3 >= mainRidge() - 1);
			}
		}

		int mainRidge() {
			int steps = (main.tz1 - main.tz0 + 2 * main.ov) / 2;
			int y = main.wallTop + 1;
			for (int i = 0; i < steps && i < main.rise.length; i++)
				y += main.rise[i];
			return y;
		}

		/** Rise per step from the eave for a volume: as tall as its walls or so, steep where it's narrow. */
		int[] riseFor(Vol v) {
			if (v.shed)
				return new int[] { 1, 1, 1, 1, 1, 1, 1, 1 };
			int span = v.ridgeX ? v.tz1 - v.tz0 + 1 : v.tx1 - v.tx0 + 1;
			int steps = (span + 2 * v.ov) / 2;
			int wallH = v.wallTop - F[0];
			double target = wallH * (0.8 + r.nextDouble() * 0.45);
			int[] best = null;
			double bestErr = 1e9;
			for (int pattern = 0; pattern < 4; pattern++) {
				int[] rise = new int[steps];
				for (int i = 0; i < steps; i++)
					rise[i] = switch (pattern) {
						case 0 -> 1; // 45°
						case 1 -> i == 0 ? 1 : (i % 2 == 1 ? 2 : 1); // 1,2,1,2: about 56°
						case 2 -> i == 0 ? 1 : 2; // steep
						default -> i < steps / 2 ? 2 : 1; // steep low, easing at the top (a bell)
					};
				int total = 0;
				for (int x : rise)
					total += x;
				double err = Math.abs(total - target) + (pattern == 0 ? 0.6 : 0) + r.nextDouble() * 0.8;
				if (err < bestErr) {
					bestErr = err;
					best = rise;
				}
			}
			return best;
		}

		/** The storey masks: true where storey k's floor plan is. */
		boolean inStorey(int k, int x, int z) {
			for (Vol v : vols) {
				if (v.storeys <= k)
					continue;
				int x0 = v.x0, x1 = v.x1, z0 = v.z0, z1 = v.z1;
				if (v.jetty && k >= 1) {
					z0--;
					z1++;
				}
				if (x >= x0 && x <= x1 && z >= z0 && z <= z1)
					return true;
			}
			return false;
		}

		boolean wallCell(int k, int x, int z) {
			if (!inStorey(k, x, z))
				return false;
			for (int dx = -1; dx <= 1; dx++)
				for (int dz = -1; dz <= 1; dz++)
					if ((dx != 0 || dz != 0) && !inStorey(k, x + dx, z + dz))
						return true;
			return false;
		}

		/** Outside sides of a wall cell (orthogonal neighbours not in the storey). */
		List<D> outsides(int k, int x, int z) {
			List<D> out = new ArrayList<>(2);
			for (D d : D.values())
				if (!inStorey(k, x + d.dx, z + d.dz))
					out.add(d);
			return out;
		}

		int minX = -20, maxX = 60, minZ = -30, maxZ = 60;

		void bounds() {
			minX = Integer.MAX_VALUE;
			maxX = Integer.MIN_VALUE;
			minZ = Integer.MAX_VALUE;
			maxZ = Integer.MIN_VALUE;
			for (Vol v : vols) {
				minX = Math.min(minX, v.x0 - 3);
				maxX = Math.max(maxX, v.x1 + 3);
				minZ = Math.min(minZ, Math.min(v.z0, v.tz0) - 3);
				maxZ = Math.max(maxZ, Math.max(v.z1, v.tz1) + 3);
			}
		}

		/** A straight wall run through (x, z) at storey k: start corner, length, axis direction, outward side. */
		static final class Run {
			int sx, sz; // start (corner) cell
			int len;
			D along, out;
			int[] posts; // indices of posts
		}

		final Map<String, Run> runCache = new HashMap<>();

		Run runAt(int k, int x, int z) {
			List<D> outs = outsides(k, x, z);
			if (outs.size() != 1)
				return null;
			D out = outs.get(0);
			D along = out.cw();
			int sx = x, sz = z;
			while (true) {
				int nx = sx - along.dx, nz = sz - along.dz;
				if (!wallCell(k, nx, nz))
					break;
				sx = nx;
				sz = nz;
				List<D> o2 = outsides(k, sx, sz);
				if (o2.size() != 1 || o2.get(0) != out)
					break; // a corner: the run starts here
			}
			String key = k + ":" + sx + ":" + sz + ":" + out;
			Run cached = runCache.get(key);
			if (cached != null)
				return cached;
			int ex = sx, ez = sz, len = 1;
			while (true) {
				int nx = ex + along.dx, nz = ez + along.dz;
				if (!wallCell(k, nx, nz))
					break;
				ex = nx;
				ez = nz;
				len++;
				List<D> o2 = outsides(k, ex, ez);
				if (o2.size() != 1 || o2.get(0) != out)
					break;
			}
			Run run = new Run();
			run.sx = sx;
			run.sz = sz;
			run.len = len;
			run.along = along;
			run.out = out;
			int panels = Math.max(1, Math.round((len - 1) / (float) postSpacing));
			run.posts = new int[panels + 1];
			for (int j = 0; j <= panels; j++)
				run.posts[j] = Math.round(j * (len - 1) / (float) panels);
			runCache.put(key, run);
			return run;
		}

		int indexIn(Run run, int x, int z) {
			return (x - run.sx) * run.along.dx + (z - run.sz) * run.along.dz;
		}

		boolean isPost(Run run, int i) {
			for (int p : run.posts)
				if (p == i)
					return true;
			return false;
		}

		// ---------------------------------------------------------- build

		/** Windows and the door, decided per run and storey before building: cells (packed, y = first window row). */
		final Map<Long, Integer> windowCells = new HashMap<>(); // packed (x, k, z) -> rows (1 or 2)
		final Set<String> doneRuns = new HashSet<>();

		void build() {
			choose();
			bounds();
			placeDoorAnchor();
			foundation();
			for (int k = 0; k < storeys; k++)
				planOpenings(k);
			planOriel();
			for (int k = 0; k < storeys; k++)
				walls(k);
			for (int k = 0; k < storeys; k++)
				floorAbove(k);
			roofs();
			dormerWalls();
			if (chimneyOn)
				chimney();
			door();
			buildOriel();
			windowsDecor();
			jettyDetail();
			stairsInside();
			furnish();
			exterior();
		}

		/** The door: the main front wall's ground storey, in the panel nearest the middle that's clear of a front wing. */
		void placeDoorAnchor() {
			int z = main.z0;
			Run run = runAt(0, main.x0 + 1, z);
			if (run == null)
				throw new IllegalStateException("no front run");
			List<int[]> panels = new ArrayList<>();
			for (int j = 0; j + 1 < run.posts.length; j++) {
				int a = run.posts[j] + 1, bb = run.posts[j + 1] - 1;
				if (bb < a)
					continue;
				int c = (a + bb) / 2;
				int x = run.sx + c * run.along.dx;
				if (wing != null && wing.z1 < 0 && x >= wing.x0 - 1 && x <= wing.x1 + 1)
					continue;
				panels.add(new int[] { a, bb, x });
			}
			if (panels.isEmpty())
				throw new IllegalStateException("no door panel");
			int mid = (main.x0 + main.x1) / 2;
			panels.sort((p, q) -> Math.abs(p[2] - mid) - Math.abs(q[2] - mid));
			int[] p = panels.get(r.nextDouble() < 0.7 ? 0 : Math.min(1, panels.size() - 1));
			doorX = p[2];
			doorPanels = panels.size();
			anchorX = doorX;
			anchorZ = main.z0 - fh - 1;
		}

		void foundation() {
			for (int x = minX; x <= maxX; x++)
				for (int z = minZ; z <= maxZ; z++) {
					if (!inStorey(0, x, z))
						continue;
					boolean edge = wallCell(0, x, z);
					for (int y = 0; y <= F[0]; y++) {
						if (y == F[0] && !edge)
							put(x, y, z, b(pal.floor));
						else
							put(x, y, z, b(stoneAt(y)));
					}
					int d = drop(x, z);
					for (int y = -1; y >= -d; y--)
						put(x, y, z, b(stoneAt(y)));
				}
			// A flared plinth of stairs round the base.
			if (plinth)
				for (int x = minX; x <= maxX; x++)
					for (int z = minZ; z <= maxZ; z++) {
						if (inStorey(0, x, z))
							continue;
						for (D d : D.values())
							if (inStorey(0, x + d.dx, z + d.dz) && !inStorey(0, x - d.dx, z - d.dz)) {
								if (Math.abs(x - doorX) <= 0 && z < main.z0 && z >= main.z0 - fh - 1)
									break; // the steps go here
								if (drop(x, z) == 0)
									putIfEmpty(x, 0, z, stairs(pal.plinth + "_stairs", d, false));
								break;
							}
					}
		}

		/** Decides the windows (and keeps the door panel clear) on every wall run of storey k. */
		void planOpenings(int k) {
			for (int x = minX; x <= maxX; x++)
				for (int z = minZ; z <= maxZ; z++) {
					if (!wallCell(k, x, z))
						continue;
					Run run = runAt(k, x, z);
					if (run == null)
						continue;
					String key = k + ":" + run.sx + ":" + run.sz + ":" + run.out;
					if (!doneRuns.add(key))
						continue;
					wallLen += run.len;
					boolean front = run.out == D.N || run.out == D.S;
					boolean any = false;
					List<int[]> candidates = new ArrayList<>();
					for (int j = 0; j + 1 < run.posts.length; j++) {
						int a = run.posts[j] + 1, bb = run.posts[j + 1] - 1;
						if (bb < a)
							continue;
						candidates.add(new int[] { a, bb });
					}
					Collections.shuffle(candidates, r);
					for (int[] pnl : candidates) {
						int a = pnl[0], bb = pnl[1];
						int pw = bb - a + 1;
						int cx = run.sx + ((a + bb) / 2) * run.along.dx, cz = run.sz + ((a + bb) / 2) * run.along.dz;
						if (k == 0 && run.out == D.N && cz == main.z0 && doorX >= run.sx + a * run.along.dx && doorX <= run.sx + bb * run.along.dx && run.along.dx != 0)
							continue; // the door panel
						if (nearChimney(x, z, run, a, bb, k))
							continue;
						if (junction(cx + run.out.dx, cz + run.out.dz) || junction(run.sx + a * run.along.dx + run.out.dx, run.sz + a * run.along.dz + run.out.dz)
								|| junction(run.sx + bb * run.along.dx + run.out.dx, run.sz + bb * run.along.dz + run.out.dz))
							continue; // it would look onto (or under) a lower roof
						double chance = front ? 0.55 : 0.3;
						if (!any && run.len >= 5 && candidates.indexOf(pnl) == candidates.size() - 1)
							chance = 1;
						if (r.nextDouble() > chance)
							continue;
						int w = pw == 1 ? 1 : pw == 2 ? 2 : pw == 3 ? (r.nextDouble() < 0.6 ? 1 : 3) : 2;
						int start = a + (pw - w) / 2;
						int rows = h[k] >= 5 || r.nextDouble() < 0.8 ? 2 : 1;
						for (int i = start; i < start + w; i++) {
							int wx = run.sx + i * run.along.dx, wz = run.sz + i * run.along.dz;
							windowCells.put(pack(wx, k, wz), rows);
						}
						windows++;
						any = true;
					}
				}
		}

		/** True if (x, z) is in some volume's footprint (any storey). */
		boolean junction(int x, int z) {
			for (Vol v : vols)
				if (x >= v.x0 && x <= v.x1 && z >= Math.min(v.z0, v.tz0) && z <= Math.max(v.z1, v.tz1))
					return true;
			return false;
		}

		boolean nearChimney(int x, int z, Run run, int a, int bb, int k) {
			if (!chimneyOn || run.along.dx != 0)
				return false;
			int chimX = chimneySide();
			int wallX = run.sx;
			if (wallX != (chimX < 0 ? main.x0 : main.x1))
				return false;
			int zc = (main.z0 + main.z1) / 2;
			int za = run.sz + a * run.along.dz, zb = run.sz + bb * run.along.dz;
			int lo = Math.min(za, zb), hi = Math.max(za, zb);
			return zc + 1 >= lo && zc - 1 <= hi;
		}

		int chimneySide() {
			if (chimneySide == 0) {
				// the end without a wing flush with it (either end if none)
				boolean westBlocked = wing != null && wing.x0 == main.x0 || lean != null && lean.shedUp == D.E,
						eastBlocked = wing != null && wing.x1 == main.x1 || lean != null && lean.shedUp == D.W;
				if (westBlocked && eastBlocked)
					chimneyOn = false;
				chimneySide = westBlocked && !eastBlocked ? 1 : eastBlocked && !westBlocked ? -1 : (r.nextBoolean() ? -1 : 1);
			}
			return chimneySide;
		}

		/** The walls of storey k: posts, infill (or stone), windows; the top plate row is done with the floor above. */
		void walls(int k) {
			int y0 = F[k] + 1, y1 = F[k + 1] - 1;
			for (int x = minX; x <= maxX; x++)
				for (int z = minZ; z <= maxZ; z++) {
					if (!wallCell(k, x, z))
						continue;
					List<D> outs = outsides(k, x, z);
					Run run = runAt(k, x, z);
					boolean corner = run == null;
					int i = corner ? 0 : indexIn(run, x, z);
					boolean post = corner || isPost(run, i);
					boolean stoneStorey = k == 0 && pal.groundStone;
					Integer winRows = windowCells.get(pack(x, k, z));
					for (int y = y0; y <= y1; y++) {
						int row = y - F[k]; // 1 = bottom row
						if (winRows != null && row >= 2 && row < 2 + winRows) {
							put(x, y, z, b("glass_pane"));
							continue;
						}
						if (post && !stoneStorey) {
							put(x, y, z, log(pal.frame, 'y'));
						} else if (stoneStorey) {
							if (corner && (row % 2 == 1 || pal.name.equals("stone")))
								put(x, y, z, log(pal.frame, 'y'));
							else
								put(x, y, z, b(stoneAt(y)));
						} else if (k == 0 && row == 1) {
							put(x, y, z, b(stoneAt(y))); // a stone course under the timber
						} else if (midRail && !post && row == (h[k] >= 5 ? 3 : 2) && winRows == null && run != null) {
							put(x, y, z, log(pal.frame, run.along.alongX() ? 'x' : 'z'));
						} else {
							put(x, y, z, infill());
						}
					}
				}
		}

		/** Row F[k+1]: the top plate / sill beams on the outline, floor (or ceiling) inside, joists every 3. */
		void floorAbove(int k) {
			int y = F[k + 1];
			boolean upper = k + 1 < storeys;
			for (int x = minX; x <= maxX; x++)
				for (int z = minZ; z <= maxZ; z++) {
					boolean inLow = inStorey(k, x, z), inUp = upper && inStorey(k + 1, x, z);
					if (!inLow && !inUp)
						continue;
					boolean edge = inUp ? wallCell(k + 1, x, z) : wallCell(k, x, z);
					if (edge) {
						int kk = inUp ? k + 1 : k;
						List<D> outs = outsides(kk, x, z);
						if (outs.size() == 1)
							put(x, y, z, log(pal.frame, outs.get(0).alongX() ? 'z' : 'x'));
						else
							put(x, y, z, log(pal.frame, 'y'));
					} else {
						boolean joist = (x - main.x0) % 3 == 1;
						if (joist)
							put(x, y, z, log(pal.frame, 'z'));
						else
							put(x, y, z, b(pal.floor));
					}
				}
		}

		// ---------------------------------------------------------- roofs

		/** Height of volume v's roof surface over column (x, z), or MIN if outside its roof. */
		int roofH(Vol v, int x, int z) {
			if (v.shed) {
				boolean alongX = v.shedUp.alongX();
				int u = alongX ? x : z, l = alongX ? z : x;
				int l0 = alongX ? v.tz0 : v.tx0, l1 = alongX ? v.tz1 : v.tx1;
				if (l < l0 - v.ov || l > l1 + v.ov)
					return Integer.MIN_VALUE;
				int outer = switch (v.shedUp) {
					case W -> v.tx1;
					case E -> v.tx0;
					case N -> v.tz1;
					default -> v.tz0;
				};
				int depth = alongX ? v.tx1 - v.tx0 + 1 : v.tz1 - v.tz0 + 1;
				int dist = v.shedUp == D.W || v.shedUp == D.N ? outer - u : u - outer;
				if (dist < -v.ov || dist > depth - 1)
					return Integer.MIN_VALUE;
				return v.wallTop + 1 + dist + v.ov;
			}
			int r0 = v.ridgeX ? v.tx0 : v.tz0, r1 = v.ridgeX ? v.tx1 : v.tz1;
			int s0 = v.ridgeX ? v.tz0 : v.tx0, s1 = v.ridgeX ? v.tz1 : v.tx1;
			int rr = v.ridgeX ? x : z, s = v.ridgeX ? z : x;
			int gov = v.dormer ? 1 : v.ov; // gable overhang
			if (v.dormer) {
				if (rr < r0 - gov || rr > r1 + 6)
					return Integer.MIN_VALUE; // dormers run back into the main roof
			} else if (rr < r0 - gov || rr > r1 + gov)
				return Integer.MIN_VALUE;
			if (s < s0 - v.ov || s > s1 + v.ov)
				return Integer.MIN_VALUE;
			int t = Math.min(s - (s0 - v.ov), (s1 + v.ov) - s);
			int y = v.wallTop + 1;
			for (int i = 0; i < t && i < v.rise.length; i++)
				y += v.rise[i];
			return y;
		}

		boolean isRidge(Vol v, int x, int z) {
			if (v.shed)
				return false;
			int s0 = v.ridgeX ? v.tz0 : v.tx0, s1 = v.ridgeX ? v.tz1 : v.tx1;
			int s = v.ridgeX ? z : x;
			int t = Math.min(s - (s0 - v.ov), (s1 + v.ov) - s);
			int steps = (s1 - s0 + 2 * v.ov) / 2;
			return t >= steps;
		}

		/** True if (x, y, z) is inside volume w's body (walls and attic, up to its roof surface). */
		boolean insideBody(Vol w, int x, int y, int z) {
			int x0 = w.tx0, x1 = w.tx1, z0 = w.tz0, z1 = w.tz1;
			if (w.dormer) { // only its inside, between its side walls
				x0++;
				x1--;
				if (z < z0 || z > z1 + 6 || y <= w.dormerBase)
					return false;
			} else if (z < Math.min(z0, w.z0) || z > Math.max(z1, w.z1))
				return false;
			if (x < x0 || x > x1)
				return false;
			int hr = roofH(w, x, z);
			return hr != Integer.MIN_VALUE && y >= F[0] && y < hr;
		}

		boolean hiddenFrom(Vol v, int x, int y, int z) {
			for (Vol w : allRoofVols()) {
				if (w == v)
					continue;
				if (insideBody(w, x, y, z))
					return true;
				// the same spot on a higher roof
				int hw = roofH(w, x, z);
				if (hw != Integer.MIN_VALUE && hw >= y && hw - 2 <= y && hw > roofH(v, x, z))
					return true;
			}
			return false;
		}

		List<Vol> allRoofVols() {
			return vols; // dormers are drawn by dormerWalls()
		}

		void roofs() {
			for (Vol v : allRoofVols())
				roof(v);
		}

		void roof(Vol v) {
			if (v.shed) {
				shedRoof(v);
				return;
			}
			int r0 = v.ridgeX ? v.tx0 : v.tz0, r1 = v.ridgeX ? v.tx1 : v.tz1;
			int s0 = v.ridgeX ? v.tz0 : v.tx0, s1 = v.ridgeX ? v.tz1 : v.tx1;
			int rEnd = v.dormer ? r1 + 6 : r1 + v.ov;
			for (int rr = r0 - v.ov; rr <= rEnd; rr++)
				for (int s = s0 - v.ov; s <= s1 + v.ov; s++) {
					int x = v.ridgeX ? rr : s, z = v.ridgeX ? s : rr;
					int y = roofH(v, x, z);
					if (y == Integer.MIN_VALUE)
						continue;
					if (v.dormer && y <= roofH(main, x, z))
						continue; // sunk into the main roof
					boolean ridge = isRidge(v, x, z);
					boolean lowSide = s < (s0 + s1) / 2.0;
					D up = v.ridgeX ? (lowSide ? D.S : D.N) : (lowSide ? D.E : D.W);
					if (!hiddenFrom(v, x, y, z)) {
						B blk = ridge ? b(pal.roofFull) : stairs(roofStairs(), up, false);
						put(x, y, z, blk);
					}
					// steep steps: fill under the stair down to the next step
					int sDown = lowSide ? s - 1 : s + 1;
					int xd = v.ridgeX ? x : sDown, zd = v.ridgeX ? sDown : z;
					int yDown = roofH(v, xd, zd);
					if (yDown != Integer.MIN_VALUE)
						for (int yy = yDown + 1; yy < y; yy++)
							if (!hiddenFrom(v, x, yy, z))
								put(x, yy, z, b(pal.roofFull));
					boolean eave = s == s0 - v.ov || s == s1 + v.ov;
					boolean barge = rr < r0 || (!v.dormer && rr > r1);
					// trim under the overhangs
					if (eave && v.ov > 0 && !barge && empty(x, y - 1, z) && !hiddenFrom(v, x, y - 1, z))
						put(x, y - 1, z, stairs(pal.trim + "_stairs", up.opp(), true));
					if (barge && !eave && empty(x, y - 1, z) && !hiddenFrom(v, x, y - 1, z)) {
						D in = v.ridgeX ? (rr < r0 ? D.E : D.W) : (rr < r0 ? D.S : D.N);
						put(x, y - 1, z, stairs(pal.trim + "_stairs", in, true));
					}
					// knee wall at the long walls (the gap between the plate and the roof)
					if (!v.dormer && (s == s0 || s == s1) && rr >= r0 && rr <= r1)
						for (int yy = v.wallTop + 1; yy < y - (yDown != Integer.MIN_VALUE ? 0 : 0); yy++)
							if (empty(x, yy, z) && !hiddenFrom(v, x, yy, z))
								put(x, yy, z, gableFill(v, x, yy, z, rr, s));
				}
			// Gable end walls (timber triangle with a small window).
			if (!v.dormer)
				for (int end = 0; end < 2; end++) {
					int rr = end == 0 ? r0 : r1;
					for (int s = s0; s <= s1; s++) {
						int x = v.ridgeX ? rr : s, z = v.ridgeX ? s : rr;
						int top = roofH(v, x, z);
						for (int y = v.wallTop + 1; y < top; y++) {
							if (hiddenFrom(v, x, y, z) || !empty(x, y, z))
								continue;
							put(x, y, z, gableFill(v, x, y, z, rr, s));
						}
					}
					// a small window high in the gable
					int sc = (s0 + s1) / 2;
					int wy = v.wallTop + 2;
					int x = v.ridgeX ? rr : sc, z = v.ridgeX ? sc : rr;
					if (roofH(v, x, z) > wy + 1 && get(x, wy, z) != null && !hiddenFrom(v, x, wy, z) && !(chimneyOn && v.main && rr == (chimneySide() < 0 ? main.x0 : main.x1)))
						put(x, wy, z, b("glass_pane"));
				}
			else { // dormer front gable
				int rr = r0;
				for (int s = s0; s <= s1; s++) {
					int x = s, z = rr;
					int top = roofH(v, x, z);
					for (int y = v.wallTop + 1; y < top; y++)
						if (empty(x, y, z))
							put(x, y, z, s == s0 || s == s1 ? log(pal.frame, 'y') : infill());
				}
			}
		}

		/** A lean-to roof: stairs rising toward the house, trim under the eave and the sides, the side triangles walled. */
		void shedRoof(Vol v) {
			boolean alongX = v.shedUp.alongX();
			int l0 = alongX ? v.tz0 : v.tx0, l1 = alongX ? v.tz1 : v.tx1;
			int u0 = alongX ? v.tx0 : v.tz0, u1 = alongX ? v.tx1 : v.tz1;
			for (int u = u0 - v.ov; u <= u1 + v.ov; u++)
				for (int l = l0 - v.ov; l <= l1 + v.ov; l++) {
					int x = alongX ? u : l, z = alongX ? l : u;
					int y = roofH(v, x, z);
					if (y == Integer.MIN_VALUE)
						continue;
					if (!hiddenFrom(v, x, y, z))
						put(x, y, z, stairs(roofStairs(), v.shedUp, false));
					int dist = y - v.wallTop - 1 - v.ov;
					boolean side = l < l0 || l > l1;
					if (dist == -v.ov && empty(x, y - 1, z) && !side)
						put(x, y - 1, z, stairs(pal.trim + "_stairs", v.shedUp.opp(), true));
					if (side && empty(x, y - 1, z) && !hiddenFrom(v, x, y - 1, z))
						put(x, y - 1, z, stairs(pal.trim + "_stairs", alongX ? (l < l0 ? D.S : D.N) : (l < l0 ? D.E : D.W), true));
					// side walls and the outer knee wall
					boolean wallCol = !side && dist >= 0 && (l == l0 || l == l1 || dist == 0);
					if (wallCol)
						for (int yy = v.wallTop + 1; yy < y; yy++)
							if (empty(x, yy, z) && !hiddenFrom(v, x, yy, z))
								put(x, yy, z, (l == l0 || l == l1) && dist == 0 ? log(pal.frame, 'y') : infill());
				}
		}

		/** Gable wall: posts in line with the posts below and in the middle, a tie beam on the plate, plaster between. */
		B gableFill(Vol v, int x, int y, int z, int rr, int s) {
			int s0 = v.ridgeX ? v.tz0 : v.tx0, s1 = v.ridgeX ? v.tz1 : v.tx1;
			int sc = (s0 + s1) / 2;
			if (pal.groundStone && v.storeys == 1 && pal.name.equals("highland"))
				return b(stoneAt(y));
			if (s == sc || s == s0 || s == s1 || (Math.abs(s - sc) == (s1 - s0) / 4 && (s1 - s0) >= 8))
				return log(pal.frame, 'y');
			if (y == v.wallTop + 1 + (v.rise.length > 0 && v.rise[0] >= 1 ? 1 : 0) && r.nextDouble() < 0)
				return log(pal.frame, v.ridgeX ? 'z' : 'x');
			return infill();
		}

		/**
		 * Dormers, drawn on their own: a front wall in the main wall plane (posts at the sides, a window two high, a beam on
		 * top), a 45° gable roof running back until it meets the main slope (stairs and a full-block ridge, trim under the
		 * front overhang), side walls down to the main roof, the gable triangle over the front, and the main roof opened up
		 * behind the window.
		 */
		void dormerWalls() {
			for (Vol d : dormers) {
				int c = (d.x0 + d.x1) / 2;
				int zf = d.z0, base = d.dormerBase, top = d.wallTop;
				// roof height over column x (c-2..c+2)
				java.util.function.IntUnaryOperator roofY = x -> top + 1 + (2 - Math.abs(x - c)) - 0; // c±2: top+1, c±1: top+2, c: top+3
				int ridge = top + 3;
				// how far back the dormer runs: until the main roof reaches its ridge
				int zEnd = zf;
				while (zEnd < zf + 8 && roofH(main, c, zEnd + 1) != Integer.MIN_VALUE && roofH(main, c, zEnd + 1) < ridge)
					zEnd++;
				// open the main roof inside the dormer (column c and its sides up to the dormer roof)
				for (int z = zf; z <= zEnd + 1; z++)
					for (int y = base + 1; y < ridge; y++) {
						int mh = roofH(main, c, z);
						if (mh != Integer.MIN_VALUE && y <= mh + 1 && y < roofY.applyAsInt(c))
							remove(c, y, z);
					}
				// the roof
				for (int z = zf - 1; z <= zEnd + 1; z++)
					for (int x = c - 2; x <= c + 2; x++) {
						int y = roofY.applyAsInt(x);
						int mh = roofH(main, x, z);
						if (mh != Integer.MIN_VALUE && mh >= y && z > zf)
							continue; // under the main roof here
						if (x == c)
							put(x, y, z, b(pal.roofFull));
						else
							put(x, y, z, stairs(roofStairs(), x < c ? D.E : D.W, false));
						if (z == zf - 1 && empty(x, y - 1, z))
							put(x, y - 1, z, stairs(pal.trim + "_stairs", D.S, true)); // trim under the front overhang
					}
				// front wall
				for (int y = base + 1; y <= top; y++)
					for (int x = c - 1; x <= c + 1; x++) {
						if (x != c)
							put(x, y, zf, log(pal.frame, 'y'));
						else if (y == base + 1)
							put(x, y, zf, infill());
						else if (y < top)
							put(x, y, zf, b("glass_pane"));
						else
							put(x, y, zf, b("glass_pane"));
					}
				for (int x = c - 1; x <= c + 1; x++)
					put(x, top + 1, zf, x == c ? log(pal.frame, 'x') : infill());
				put(c, top + 2, zf, infill());
				// side walls down to the main roof
				for (int z = zf + 1; z <= zEnd + 1; z++)
					for (int x : new int[] { c - 1, c + 1 }) {
						int mh = roofH(main, x, z);
						if (mh == Integer.MIN_VALUE)
							continue;
						for (int y = mh + 1; y < roofY.applyAsInt(x); y++)
							put(x, y, z, infill());
					}
				// a sill and maybe a flower pot
				putIfEmpty(c, base + 1, zf - 1, stairs(pal.trim + "_stairs", D.S, true));
			}
		}

		// ---------------------------------------------------------- chimney

		void chimney() {
			int side = chimneySide();
			int wallX = side < 0 ? main.x0 : main.x1;
			int cx = wallX + side, zc = (main.z0 + main.z1) / 2;
			int top = mainRidge() + 2;
			chimneyX = cx;
			chimneyZ = zc;
			int base = -drop(cx, zc);
			int shoulder = F[0] + 3;
			for (int y = base; y < top; y++) {
				put(cx, y, zc, b(chimneyBlock()));
				if (y < shoulder) {
					put(cx, y, zc - 1, b(chimneyBlock()));
					put(cx, y, zc + 1, b(chimneyBlock()));
					put(cx + side, y, zc, b(chimneyBlock()));
				}
			}
			String cs = pal.chimney[0].equals("bricks") ? "brick_stairs" : pal.chimney[0].equals("cobblestone") ? "cobblestone_stairs" : "stone_brick_stairs";
			put(cx, shoulder, zc - 1, stairs(cs, D.S, false));
			put(cx, shoulder, zc + 1, stairs(cs, D.N, false));
			put(cx + side, shoulder, zc, stairs(cs, side < 0 ? D.E : D.W, false));
			// clear the roof where it passes, and cap it with a campfire
			for (int y = top - 8; y < top; y++) {
				B s = get(cx, y, zc);
				if (s == null || !s.id.equals(pal.roofFull) && !s.id.endsWith("_stairs"))
					continue;
				put(cx, y, zc, b(chimneyBlock()));
			}
			put(cx, top, zc, b("campfire").with("facing", "north").with("lit", "true").with("signal_fire", "false").with("waterlogged", "false"));
			// the hearth inside
			put(wallX, F[0] + 1, zc, b("campfire").with("facing", side < 0 ? "east" : "west").with("lit", "true").with("signal_fire", "false").with("waterlogged", "false"));
			put(wallX, F[0] + 2, zc, b(chimneyBlock()));
			put(wallX - side, F[0] + 3, zc, stairs(cs, side < 0 ? D.W : D.E, true));
			reserve(0, wallX - side, zc);
		}

		// ---------------------------------------------------------- door, windows

		void door() {
			int z = main.z0;
			int y = F[0] + 1;
			B d = b(pal.trim + "_door").with("facing", "south").with("hinge", r.nextBoolean() ? "left" : "right").with("open", "false").with("powered", "false");
			put(doorX, y, z, d.with("half", "lower"));
			put(doorX, y + 1, z, d.with("half", "upper"));
			// posts both sides of the door
			for (int yy = y; yy <= y + 2 && yy < F[1]; yy++) {
				put(doorX - 1, yy, z, log(pal.frame, 'y'));
				put(doorX + 1, yy, z, log(pal.frame, 'y'));
			}
			if (h[0] >= 5)
				put(doorX, y + 2, z, log(pal.frame, 'x')); // a lintel
			// steps up from the ground
			for (int i = 0; i < fh; i++) {
				int sz = z - 1 - i, sy = F[0] - i;
				put(doorX, sy, sz, stairs(pal.plinth + "_stairs", D.S, false));
				for (int yy = sy - 1; yy >= -drop(doorX, sz); yy--)
					put(doorX, yy, sz, b(stoneAt(yy)));
			}
			reserve(0, doorX, z + 1);
			reserve(0, doorX, z + 2);
			// a canopy with lanterns
			if (canopy) {
				int cy = y + 2;
				for (int dx = -1; dx <= 1; dx++)
					putIfEmpty(doorX + dx, cy, z - 1, stairs(pal.trim + "_stairs", D.S, false));
				putIfEmpty(doorX - 1, cy - 1, z - 1, lantern(true));
				putIfEmpty(doorX + 1, cy - 1, z - 1, lantern(true));
			} else {
				putIfEmpty(doorX - 1, y + 1, z - 1, b("wall_torch").with("facing", "north"));
			}
		}

		int orielX, orielZ, orielK;
		D orielOut;

		/** A bay window: a three-wide box sticking out of an upper storey's front panel (no window there yet). */
		void planOriel() {
			if (storeys < 2 || r.nextDouble() > 0.4)
				return;
			int k = 1;
			for (int tries = 0; tries < 40; tries++) {
				int x = main.x0 + 2 + r.nextInt(Math.max(1, main.x1 - main.x0 - 3));
				int z = main.tz0;
				if (Math.abs(x - doorX) <= 1 || !wallCell(k, x, z))
					continue;
				Run run = runAt(k, x, z);
				if (run == null || run.out != D.N)
					continue;
				int i = indexIn(run, x, z);
				if (isPost(run, i) || isPost(run, i - 1) || isPost(run, i + 1))
					continue;
				if (windowCells.containsKey(pack(x - 1, k, z)) || windowCells.containsKey(pack(x, k, z)) || windowCells.containsKey(pack(x + 1, k, z)))
					continue;
				if (junction(x, z - 1) || junction(x - 1, z - 1) || junction(x + 1, z - 1))
					continue;
				orielX = x;
				orielZ = z;
				orielK = k;
				orielOut = D.N;
				oriel = true;
				windows++;
				return;
			}
		}

		void buildOriel() {
			if (!oriel)
				return;
			int k = orielK, x = orielX, z = orielZ - 1;
			int fl = F[k], top = F[k + 1];
			for (int dx = -1; dx <= 1; dx++) {
				put(x + dx, fl, z, b(pal.floor));
				for (int y = fl + 1; y < top; y++) {
					int row = y - fl;
					if (dx != 0)
						put(x + dx, y, z, row >= 2 && row <= 3 ? b("glass_pane") : log(pal.frame, 'y'));
					else
						put(x + dx, y, z, row >= 2 && row <= 3 ? b("glass_pane") : infill());
				}
				put(x + dx, top, z, stairs(roofStairs(), D.S, false)); // a little roof
			}
			put(x - 1, fl - 1, z, stairs(pal.trim + "_stairs", D.S, true)); // corbels
			put(x + 1, fl - 1, z, stairs(pal.trim + "_stairs", D.S, true));
			put(x, fl - 1, z, slab(pal.trim + "_slab", "top"));
			// open the wall behind it
			for (int y = fl + 1; y < top - 1; y++)
				remove(x, y, orielZ);
		}

		void windowsDecor() {
			String[] flowers = { "poppy", "dandelion", "cornflower", "azure_bluet", "allium", "red_tulip", "oxeye_daisy", "lily_of_the_valley", "fern" };
			for (Map.Entry<Long, Integer> e : windowCells.entrySet()) {
				int x = unpackX(e.getKey()), k = unpackY(e.getKey()), z = unpackZ(e.getKey());
				int rows = e.getValue();
				List<D> outs = outsides(k, x, z);
				if (outs.size() != 1)
					continue;
				D out = outs.get(0);
				int y0 = F[k] + 2;
				int ox = x + out.dx, oz = z + out.dz;
				// shutters beside the ends of the window
				D along = out.cw();
				boolean leftEnd = !windowCells.containsKey(pack(x - along.dx, k, z - along.dz));
				boolean rightEnd = !windowCells.containsKey(pack(x + along.dx, k, z + along.dz));
				boolean shut = shutters && r.nextDouble() < 0.6;
				if (shut)
					for (int y = y0; y < y0 + rows; y++) {
						if (leftEnd)
							putIfEmpty(ox - along.dx, y, oz - along.dz, trapdoor(pal.trim + "_trapdoor", out, false, true));
						if (rightEnd)
							putIfEmpty(ox + along.dx, y, oz + along.dz, trapdoor(pal.trim + "_trapdoor", out, false, true));
					}
				// a sill under it, and flowers
				putIfEmpty(ox, y0 - 1, oz, stairs(pal.trim + "_stairs", out.opp(), true));
				if (potBoxes && r.nextDouble() < 0.4)
					putIfEmpty(ox, y0, oz, b("potted_" + flowers[r.nextInt(flowers.length)]));
				else if (leafBoxes && r.nextDouble() < 0.4)
					putIfEmpty(ox, y0, oz, b(r.nextDouble() < 0.35 ? "flowering_azalea_leaves" : "azalea_leaves").with("persistent", "true").with("distance", "7").with("waterlogged",
							"false"));
			}
		}

		/** Under a jetty: corbels under the upper posts. */
		void jettyDetail() {
			if (!jetty)
				return;
			for (int k = 1; k < storeys; k++) {
				int y = F[k] - 1;
				for (int x = minX; x <= maxX; x++)
					for (int z = minZ; z <= maxZ; z++) {
						if (!inStorey(k, x, z) || inStorey(k - 1, x, z) || !wallCell(k, x, z))
							continue;
						List<D> outs = outsides(k, x, z);
						Run run = runAt(k, x, z);
						boolean post = run == null || isPost(run, indexIn(run, x, z));
						if (!post || outs.isEmpty())
							continue;
						D out = outs.get(0);
						if (outs.size() > 1)
							for (D o : outs)
								if (o == D.N || o == D.S)
									out = o;
						if (empty(x, y, z))
							put(x, y, z, stairs(pal.trim + "_stairs", out.opp(), true));
					}
			}
		}

		// ---------------------------------------------------------- inside

		void reserve(int k, int x, int z) {
			reserved.add(pack(x, k, z));
		}

		boolean interior(int k, int x, int z) {
			return inStorey(k, x, z) && !wallCell(k, x, z);
		}

		boolean freeCell(int k, int x, int z) {
			return interior(k, x, z) && !reserved.contains(pack(x, k, z)) && empty(x, F[k] + 1, z) && !empty(x, F[k], z);
		}

		void stairsInside() {
			for (int k = 0; k + 1 < storeys; k++) {
				int steps = h[k];
				boolean done = false;
				// candidates: rows along x by the back wall, then by the front wall; rising east or west
				int[] rows = { main.z1 - 1, main.z0 + 1, main.z1 - 2, main.z0 + 2 };
				for (int zr : rows) {
					for (int dirSign : new int[] { 1, -1 }) {
						for (int start = main.x0 + 1; start <= main.x1 - 1 && !done; start++) {
							int x0 = start, xEnd = start + dirSign * (steps - 1);
							boolean ok = true;
							for (int i = -1; i <= steps; i++) {
								int x = start + dirSign * i;
								int kk = i == steps ? k + 1 : k;
								if (!interior(kk, x, zr) || reserved.contains(pack(x, kk, zr)) || reserved.contains(pack(x, k, zr))) {
									ok = false;
									break;
								}
								if (i >= 0 && i < steps && (!interior(k + 1, x, zr)))
									ok = false;
							}
							if (!ok || Math.abs(zr - (main.z0 + 1)) < 1 && Math.abs(start - doorX) <= steps + 1)
								continue;
							// build it
							D face = dirSign > 0 ? D.E : D.W;
							for (int i = 0; i < steps; i++) {
								int x = start + dirSign * i, y = F[k] + 1 + i;
								put(x, y, zr, stairs(pal.trim + "_stairs", face, false));
								reserve(k, x, zr);
								reserve(k + 1, x, zr);
								if (y + 1 == F[k + 1] || y + 2 == F[k + 1] || y + 3 == F[k + 1])
									remove(x, F[k + 1], zr);
								if (y == F[k + 1])
									reserve(k + 1, x, zr);
							}
							reserve(k, start - dirSign, zr);
							reserve(k + 1, start + dirSign * steps, zr);
							// a rail round the well upstairs
							int zIn = zr == main.z1 - 1 || zr == main.z1 - 2 ? zr - 1 : zr + 1;
							for (int i = 0; i < steps; i++) {
								int x = start + dirSign * i;
								if (empty(x, F[k + 1], zr) && interior(k + 1, x, zIn) && !empty(x, F[k + 1], zIn))
									putIfEmpty(x, F[k + 1] + 1, zIn, b(pal.trim + "_fence"));
								reserve(k + 1, x, zIn);
							}
							done = true;
						}
						if (done)
							break;
					}
					if (done)
						break;
				}
			}
		}

		void furnish() {
			String[] colors = { "red", "white", "brown", "blue", "green", "yellow", "light_gray", "cyan", "orange" };
			for (int k = 0; k < storeys; k++) {
				List<int[]> wallSpots = new ArrayList<>(); // x, z, inward dir ordinal
				for (int x = minX; x <= maxX; x++)
					for (int z = minZ; z <= maxZ; z++) {
						if (!freeCell(k, x, z))
							continue;
						for (D d : D.values())
							if (wallCell(k, x + d.dx, z + d.dz) && inStorey(k, x - d.dx, z - d.dz)) {
								wallSpots.add(new int[] { x, z, d.opp().ordinal() });
								break;
							}
					}
				Collections.shuffle(wallSpots, r);
				int y = F[k] + 1;
				List<String> items = new ArrayList<>();
				if (k == 0) {
					items.add("crafting_table");
					items.add("furnace");
					if (r.nextBoolean())
						items.add("smoker");
					items.add("barrel");
					items.add("barrel");
					items.add("chest");
					if (r.nextBoolean())
						items.add("chest");
					if (storeys == 1) {
						items.add("bed");
						items.add("bookshelf");
					}
				} else {
					items.add("bed");
					if (r.nextBoolean())
						items.add("bed");
					items.add("chest");
					items.add("bookshelf");
					items.add("bookshelf");
					if (r.nextBoolean())
						items.add("barrel");
				}
				// bigger rooms get more (a cauldron, a loom, barrels, bookshelves, chests...)
				String[] extra = k == 0 ? new String[] { "barrel", "cauldron", "composter", "chest", "bookshelf", "loom", "barrel" }
						: new String[] { "bookshelf", "chest", "barrel", "loom", "bookshelf", "cartography_table" };
				for (int n = wallSpots.size() / 6; n > 0; n--)
					items.add(extra[r.nextInt(extra.length)]);
				int placed = 0;
				for (String it : items) {
					for (int[] sp : wallSpots) {
						int x = sp[0], z = sp[1];
						D in = D.values()[sp[2]];
						if (!freeCell(k, x, z))
							continue;
						if (it.equals("bed")) {
							int fx = x + in.dx, fz = z + in.dz;
							if (!freeCell(k, fx, fz))
								continue;
							String col = colors[r.nextInt(colors.length)];
							D f = in.opp(); // head toward the wall
							put(x, y, z, b(col + "_bed").with("facing", f.name).with("part", "head").with("occupied", "false"));
							put(fx, y, fz, b(col + "_bed").with("facing", f.name).with("part", "foot").with("occupied", "false"));
							reserve(k, x, z);
							reserve(k, fx, fz);
							// keep the cell past the foot clear
							reserve(k, fx + in.dx, fz + in.dz);
						} else if (it.equals("bookshelf")) {
							if (windowCells.containsKey(pack(x - in.dx, k, z - in.dz)))
								continue;
							put(x, y, z, b("bookshelf"));
							if (h[k] >= 4 && empty(x, y + 1, z) && !windowCells.containsKey(pack(x - in.dx, k, z - in.dz)))
								put(x, y + 1, z, b("bookshelf"));
							reserve(k, x, z);
						} else {
							B s = switch (it) {
								case "furnace", "smoker" -> facing(it, in).with("lit", "false");
								case "chest" -> facing("chest", in).with("type", "single").with("waterlogged", "false");
								case "barrel" -> b("barrel").with("facing", "up").with("open", "false");
								case "loom", "cartography_table" -> it.equals("loom") ? facing("loom", in) : b(it);
								case "composter" -> b("composter").with("level", "0");
								default -> b(it);
							};
							put(x, y, z, s);
							reserve(k, x, z);
						}
						placed++;
						break;
					}
				}
				// a table with chairs in the middle of the room (ground floor), a carpet upstairs
				int[] mid = middleSpot(k);
				if (mid != null) {
					int x = mid[0], z = mid[1];
					if (k == 0) {
						put(x, y, z, b(pal.trim + "_fence"));
						put(x, y + 1, z, b(pal.trim + "_pressure_plate").with("powered", "false"));
						reserve(k, x, z);
						for (D d : D.values())
							if (freeCell(k, x + d.dx, z + d.dz) && r.nextDouble() < 0.7) {
								put(x + d.dx, y, z + d.dz, stairs(pal.trim + "_stairs", d, false));
								reserve(k, x + d.dx, z + d.dz);
							}
					} else {
						String col = colors[r.nextInt(colors.length)];
						for (int dx = -1; dx <= 1; dx++)
							for (int dz = -1; dz <= 0; dz++)
								if (freeCell(k, x + dx, z + dz))
									put(x + dx, y, z + dz, b(col + "_carpet"));
					}
				}
				// hanging lanterns from the ceiling
				int ceil = F[k + 1] - 1;
				int lit = 0;
				List<int[]> spots = new ArrayList<>();
				for (int x = minX; x <= maxX; x++)
					for (int z = minZ; z <= maxZ; z++)
						if (interior(k, x, z) && empty(x, ceil, z) && !empty(x, ceil + 1, z) && (x + z) % 4 == 0 && empty(x, ceil - 1, z))
							spots.add(new int[] { x, z });
				Collections.shuffle(spots, r);
				for (int[] sp : spots) {
					if (lit >= 1 + wallLen / 40)
						break;
					boolean near = false;
					for (int[] o : spots.subList(0, 0))
						near = true;
					put(sp[0], ceil, sp[1], lantern(true));
					lit++;
				}
			}
		}

		/** A free interior cell with free cells round it, near the middle of storey k's plan. */
		int[] middleSpot(int k) {
			int cx = (main.x0 + main.x1) / 2, cz = (main.z0 + main.z1) / 2;
			int[] best = null;
			int bd = Integer.MAX_VALUE;
			for (int x = minX; x <= maxX; x++)
				for (int z = minZ; z <= maxZ; z++) {
					if (!freeCell(k, x, z))
						continue;
					int free = 0;
					for (int dx = -1; dx <= 1; dx++)
						for (int dz = -1; dz <= 1; dz++)
							if (freeCell(k, x + dx, z + dz))
								free++;
					if (free < 9)
						continue;
					int d = Math.abs(x - cx) + Math.abs(z - cz);
					if (d < bd) {
						bd = d;
						best = new int[] { x, z };
					}
				}
			return best;
		}

		// ---------------------------------------------------------- outside

		void exterior() {
			// a path from the steps
			String[] path = { "dirt_path", "dirt_path", "dirt_path", "coarse_dirt", "gravel", "dirt_path" };
			int pz = anchorZ;
			int plen = 4 + r.nextInt(4);
			for (int i = 0; i < plen; i++) {
				int z = pz - i;
				if (drop(doorX, z) == 0)
					put(doorX, -1, z, b(path[r.nextInt(path.length)]));
				if (r.nextDouble() < 0.35) {
					int sx = doorX + (r.nextBoolean() ? 1 : -1);
					if (drop(sx, z) == 0)
						put(sx, -1, z, b(path[r.nextInt(path.length)]));
				}
			}
			// a lantern post by the path
			int lx = doorX + (r.nextBoolean() ? 2 : -2), lz = anchorZ - 1;
			if (drop(lx, lz) == 0 && empty(lx, 0, lz)) {
				put(lx, 0, lz, b(pal.trim + "_fence"));
				put(lx, 1, lz, b(pal.trim + "_fence"));
				put(lx, 2, lz, lantern(false));
			}
			// bushes and flowers along the front, a woodpile by an end wall
			String[] flowers = { "poppy", "dandelion", "cornflower", "azure_bluet", "allium", "oxeye_daisy", "red_tulip", "lily_of_the_valley" };
			for (int x = main.x0 - 1; x <= main.x1 + 1; x++) {
				int z = main.z0 - 1 - (plinth ? 1 : 0);
				if (Math.abs(x - doorX) <= 1 || Math.abs(x - lx) <= 0 || drop(x, z) != 0 || !empty(x, 0, z))
					continue;
				if (wing != null && wing.z1 < 0 && x >= wing.x0 - 1 && x <= wing.x1 + 1)
					continue;
				double t = r.nextDouble();
				if (t < 0.22)
					put(x, 0, z, b(r.nextDouble() < 0.5 ? "oak_leaves" : "azalea_leaves").with("persistent", "true").with("distance", "7").with("waterlogged", "false"));
				else if (t < 0.45)
					put(x, 0, z, b(flowers[r.nextInt(flowers.length)]));
				else if (t < 0.55)
					put(x, 0, z, b("short_grass"));
			}
			// woodpile against the end wall without the chimney
			int side = chimneyOn ? -chimneySide() : (r.nextBoolean() ? 1 : -1);
			if (lean != null && (lean.shedUp == D.W) == (side > 0))
				side = -side;
			if (lean != null && chimneyOn && (lean.shedUp == D.W) == (side > 0))
				return;
			int wx = (side < 0 ? main.x0 : main.x1) + side * (plinth ? 2 : 1);
			int z0 = main.z0 + 1;
			for (int dz = 0; dz < 3; dz++)
				for (int y = 0; y < 2; y++)
					if (drop(wx, z0 + dz) == 0 && empty(wx, y, z0 + dz))
						put(wx, y, z0 + dz, log(r.nextDouble() < 0.7 ? "oak_log" : "spruce_log", 'x'));
			for (int dz = 0; dz < 3; dz++)
				if (drop(wx, z0 + dz) == 0 && empty(wx, 2, z0 + dz) && !empty(wx, 1, z0 + dz))
					put(wx, 2, z0 + dz, slab(pal.trim + "_slab", "bottom"));
		}

		// ---------------------------------------------------------- fix-ups

		void fixups() {
			// stair shapes (the game's rule)
			for (Map.Entry<Long, B> e : g.entrySet()) {
				B s = e.getValue();
				if (!s.id.endsWith("_stairs"))
					continue;
				long k = e.getKey();
				int x = unpackX(k), y = unpackY(k), z = unpackZ(k);
				e.setValue(s.with("shape", stairShape(s, x, y, z)));
			}
			// fences, panes, walls join their neighbours
			for (Map.Entry<Long, B> e : g.entrySet()) {
				B s = e.getValue();
				boolean fence = s.id.endsWith("_fence"), pane = s.id.endsWith("_pane") || s.id.equals("iron_bars"), wall = s.id.endsWith("_wall");
				if (!fence && !pane && !wall)
					continue;
				long k = e.getKey();
				int x = unpackX(k), y = unpackY(k), z = unpackZ(k);
				B ns = s;
				int count = 0;
				boolean[] c = new boolean[4];
				for (D d : D.values()) {
					B n = get(x + d.dx, y, z + d.dz);
					boolean j;
					if (fence)
						j = n != null && (n.id.endsWith("_fence") && !n.id.startsWith("nether") || full(n) || n.id.endsWith("_fence_gate"));
					else if (pane)
						j = n != null && (n.id.endsWith("_pane") || n.id.equals("iron_bars") || full(n) || n.id.endsWith("_wall"));
					else
						j = n != null && (n.id.endsWith("_wall") || full(n) || n.id.endsWith("_pane") || n.id.endsWith("_fence_gate"));
					c[d.ordinal()] = j;
					if (wall)
						ns = ns.with(d.name, j ? "low" : "none");
					else
						ns = ns.with(d.name, String.valueOf(j));
					if (j)
						count++;
				}
				if (wall) {
					boolean straight = (c[0] && c[2] && !c[1] && !c[3]) || (c[1] && c[3] && !c[0] && !c[2]);
					ns = ns.with("up", String.valueOf(!straight || get(x, y + 1, z) != null));
				}
				ns = ns.with("waterlogged", "false");
				e.setValue(ns);
			}
		}

		String stairShape(B s, int x, int y, int z) {
			D f = D.of(s.get("facing"));
			String half = s.get("half");
			B front = get(x + f.dx, y, z + f.dz);
			if (front != null && front.id.endsWith("_stairs") && half.equals(front.get("half"))) {
				D f1 = D.of(front.get("facing"));
				if (f1.alongX() != f.alongX() && canTake(s, x, y, z, f1.opp()))
					return f1 == f.ccw() ? "outer_left" : "outer_right";
			}
			B back = get(x - f.dx, y, z - f.dz);
			if (back != null && back.id.endsWith("_stairs") && half.equals(back.get("half"))) {
				D f2 = D.of(back.get("facing"));
				if (f2.alongX() != f.alongX() && canTake(s, x, y, z, f2))
					return f2 == f.ccw() ? "inner_left" : "inner_right";
			}
			return "straight";
		}

		boolean canTake(B s, int x, int y, int z, D face) {
			B n = get(x + face.dx, y, z + face.dz);
			return n == null || !n.id.endsWith("_stairs") || !n.get("facing").equals(s.get("facing")) || !n.get("half").equals(s.get("half"));
		}

		// ---------------------------------------------------------- judging

		double score() {
			double s = 0;
			int len = main.x1 - main.x0 + 1, span = main.z1 - main.z0 + 1;
			double aspect = len / (double) span;
			s -= Math.abs(aspect - 1.6) * 2;
			int wallH = main.wallTop - F[0];
			int roofH = mainRidge() - main.wallTop;
			double ratio = roofH / (double) wallH;
			s -= Math.abs(ratio - 1.0) * 4;
			double perWindow = wallLen / Math.max(1.0, windows);
			s -= Math.abs(perWindow - 4.5) * 0.6;
			if (wing != null)
				s += 1.0;
			if (jetty)
				s += 0.8;
			s += dormers.size() * 0.6;
			if (chimneyOn && chimneyX != Integer.MIN_VALUE)
				s += 1.0;
			if (canopy)
				s += 0.4;
			if (shutters)
				s += 0.4;
			int n = g.size();
			if (n > 5200)
				s -= (n - 5200) / 300.0;
			if (n < 900)
				s -= (900 - n) / 200.0;
			s += r.nextDouble() * 3.0; // taste
			return s;
		}

		String shortName() {
			return storeys + "-storey " + pal.name;
		}

		String describe() {
			StringBuilder sb = new StringBuilder();
			sb.append(storeys == 1 ? "a one-storey" : storeys == 2 ? "a two-storey" : "a three-storey").append(' ').append(pal.desc).append(" house");
			List<String> f = new ArrayList<>();
			if (!wingDesc.isEmpty())
				f.add(wingDesc);
			if (lean != null)
				f.add("a lean-to");
			if (oriel)
				f.add("a bay window");
			if (jetty)
				f.add("a jettied upper floor");
			if (!dormers.isEmpty())
				f.add(dormers.size() == 1 ? "a dormer" : dormers.size() + " dormers");
			if (chimneyOn)
				f.add("a stone chimney");
			if (pal.groundStone)
				f.add("a stone ground floor");
			if (!f.isEmpty()) {
				sb.append(" with ");
				for (int i = 0; i < f.size(); i++) {
					if (i > 0)
						sb.append(i == f.size() - 1 ? " and " : ", ");
					sb.append(f.get(i));
				}
			}
			return sb.toString();
		}
	}
}
