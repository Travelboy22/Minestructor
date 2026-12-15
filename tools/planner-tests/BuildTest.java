package net.travelboy.minestructor.bot;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Offline tests for BuildSolver: named build scenarios, a real schematic, and an independent replay check. */
public class BuildTest {
	static int SX, SY, SZ;
	static byte[] g;
	static List<Integer> targets = new ArrayList<>();
	static List<Byte> codes = new ArrayList<>();

	static int idx(int x, int y, int z) {
		return (y * SZ + z) * SX + x;
	}

	static void world(int sx, int sy, int sz) {
		SX = sx;
		SY = sy;
		SZ = sz;
		g = new byte[sx * sy * sz];
		for (int x = 0; x < sx; x++)
			for (int z = 0; z < sz; z++)
				g[idx(x, 0, z)] = CleanupSolver.SOLID;
		targets.clear();
		codes.clear();
	}

	static void want(int x, int y, int z, byte c) {
		targets.add(idx(x, y, z));
		codes.add(c);
	}

	/** Hollow box walls x0..x1, z0..z1, y0..y1 (with a 1x2 door gap on the z0 side at doorX) and an optional flat roof. */
	static void house(int x0, int z0, int x1, int z1, int y0, int y1, int doorX, boolean roof) {
		for (int y = y0; y <= y1; y++)
			for (int x = x0; x <= x1; x++)
				for (int z = z0; z <= z1; z++) {
					boolean wall = x == x0 || x == x1 || z == z0 || z == z1;
					if (!wall)
						continue;
					if (doorX >= 0 && z == z0 && x == doorX && y <= y0 + 1)
						continue;
					want(x, y, z, CleanupSolver.SOLID);
				}
		if (roof)
			for (int x = x0; x <= x1; x++)
				for (int z = z0; z <= z1; z++)
					want(x, y1 + 1, z, CleanupSolver.SOLID);
	}

	static String run(String name, int start, boolean print) {
		int[] t = targets.stream().mapToInt(Integer::intValue).toArray();
		byte[] c = new byte[codes.size()];
		for (int i = 0; i < c.length; i++)
			c[i] = codes.get(i);
		BuildSolver s = new BuildSolver(SX, SY, SZ, g, start, t, c, new int[0]);
		int total = s.todoCount;
		CleanupSolver.Result r = s.solveBuild(60000);
		int builds = 0, breaks = 0;
		for (CleanupSolver.Step st : r.steps()) {
			if (st.kind() == BuildSolver.BUILD)
				builds++;
			if (st.kind() == CleanupSolver.BREAK)
				breaks++;
		}
		String v = verify(g, start, t, c, r);
		String line = String.format("%-34s blocks %5d | built %5d left %4d | walks %4d pillarBlocks %4d rideDown %4d | %6d ms %s| %s", name, total, builds, r.skipped().length,
				r.walks(), r.pillarBlocks(), breaks, r.millis(), r.timedOut() ? "TIMEOUT " : "", v);
		if (print)
			System.out.println(line);
		if (print && System.getenv("LEFT") != null && r.skipped().length > 0) {
			TreeMap<Integer, Integer> byY = new TreeMap<>();
			for (int k : r.skipped())
				byY.merge(s.y(k), 1, Integer::sum);
			System.out.println("    left by layer: " + byY + "  e.g. " + s.p(r.skipped()[0]) + " " + s.p(r.skipped()[r.skipped().length / 2]));
			int q = r.skipped()[0];
			int spots = 0, walkSpots = 0;
			s.computeGround();
			s.bfs(s.bot);
			for (int i = 0; i < s.n; i++)
				if (s.standable(i) && s.canPlaceFrom(i, q)) {
					spots++;
					if (s.mainStands.get(i))
						walkSpots++;
				}
			System.out.println("    " + s.p(q) + ": support " + s.hasSupport(q) + ", empty " + s.passable(s.x(q), s.y(q), s.z(q)) + ", spots that see it " + spots
					+ " (walkable now " + walkSpots + "), bot ends at " + s.p(s.bot) + ", seals " + s.seals(q) + ", frontier " + s.frontierY());
		}
		return v;
	}

	/** Independent replay of the plan on a fresh copy of the world. */
	static String verify(byte[] grid0, int start, int[] t, byte[] c, CleanupSolver.Result r) {
		CleanupSolver v = new CleanupSolver(SX, SY, SZ, grid0, start, new int[0]);
		Map<Integer, Byte> want = new HashMap<>();
		for (int i = 0; i < t.length; i++)
			if (v.g[t[i]] == CleanupSolver.AIR || v.g[t[i]] == CleanupSolver.WATER)
				want.put(t[i], c[i]);
		int bot = start;
		int k = 0, supports = 0;
		for (CleanupSolver.Step st : r.steps()) {
			k++;
			switch (st.kind()) {
				case CleanupSolver.WALK -> {
					int[] path = st.path() != null ? st.path() : new int[] { st.stand() };
					for (int i = 0; i < path.length; i++) {
						int p = path[i];
						if (p == bot)
							continue;
						if (!(k == 1 && i == 0) && !CleanupSolver.contains(v.moves(bot), p))
							return "FAIL step " + k + ": walk " + v.p(bot) + " -> " + v.p(p) + " isn't a move";
						bot = p;
					}
					if (bot != st.stand())
						return "FAIL step " + k + ": walk ended at " + v.p(bot) + " not " + v.p(st.stand());
				}
				case CleanupSolver.PILLAR -> {
					if (bot != st.stand())
						return "FAIL step " + k + ": pillar at " + v.p(st.stand()) + " but bot at " + v.p(bot);
					for (int j = 0; j <= st.height() + 1; j++) {
						int cc = v.up(st.stand(), j);
						if (!v.passable(v.x(cc), v.y(cc), v.z(cc)))
							return "FAIL step " + k + ": pillar column blocked at " + v.p(cc);
						if (want.containsKey(cc) && j < st.height())
							return "FAIL step " + k + ": pillar through a target " + v.p(cc);
					}
					for (int j = 0; j < st.height(); j++)
						v.g[v.up(st.stand(), j)] = CleanupSolver.DIRT;
					bot = v.up(st.stand(), st.height());
				}
				case BuildSolver.SUPPORT -> {
					int p = st.target();
					if (want.containsKey(p))
						return "FAIL step " + k + ": support on a target " + v.p(p);
					if (!v.passable(v.x(p), v.y(p), v.z(p)) || bot != st.stand() || !v.canPlaceFrom(bot, p))
						return "FAIL step " + k + ": can't place support " + v.p(p) + " from " + v.p(bot);
					v.g[p] = CleanupSolver.DIRT;
					supports++;
				}
				case BuildSolver.BUILD -> {
					int p = st.target();
					if (!want.containsKey(p))
						return "FAIL step " + k + ": " + v.p(p) + " isn't a target";
					if (!v.passable(v.x(p), v.y(p), v.z(p)))
						return "FAIL step " + k + ": " + v.p(p) + " isn't empty";
					if (bot != st.stand())
						return "FAIL step " + k + ": place from " + v.p(st.stand()) + " but bot at " + v.p(bot);
					if (!v.canPlaceFrom(bot, p))
						return "FAIL step " + k + ": can't place " + v.p(p) + " from " + v.p(bot) + " (reach/sight/support)";
					v.g[p] = want.get(p);
					if (!v.standable(bot))
						return "FAIL step " + k + ": placing " + v.p(p) + " left the bot inside a block at " + v.p(bot);
				}
				case CleanupSolver.BREAK -> {
					int d = st.target();
					if (v.g[d] != CleanupSolver.DIRT)
						return "FAIL step " + k + ": break " + v.p(d) + " isn't dirt";
					if (d != bot - v.layer) {
						// Its own temporary dirt nearby, taken back down from where it stands (supports and tidy dirt):
						// within reach and in sight from the crouched eye, and the bot still standing where it was.
						if (v.dist(v.x(bot) + 0.5, v.eyeY(bot), v.z(bot) + 0.5, d) > CleanupSolver.REACH || !v.visible(bot, d))
							return "FAIL step " + k + ": break " + v.p(d) + " out of reach or sight from " + v.p(bot);
						v.g[d] = CleanupSolver.AIR;
						if (!v.standable(bot))
							return "FAIL step " + k + ": taking " + v.p(d) + " down left the bot without a floor at " + v.p(bot);
						continue;
					}
					v.g[d] = CleanupSolver.AIR;
					int land = v.landing(bot);
					if (land < 0)
						return "FAIL step " + k + ": fall of more than 3 from " + v.p(bot);
					bot = land;
				}
				default -> {
					return "FAIL step " + k + ": unknown kind " + st.kind();
				}
			}
		}
		Set<Integer> skipped = new HashSet<>();
		for (int s : r.skipped())
			skipped.add(s);
		int missing = 0;
		for (Map.Entry<Integer, Byte> e : want.entrySet())
			if (v.g[e.getKey()] != e.getValue() && !skipped.contains(e.getKey()))
				missing++;
		if (missing > 0)
			return "FAIL " + missing + " targets neither built nor reported";
		if (!v.standable(bot))
			return "FAIL ends inside a block";
		String sup = supports > 0 ? " (" + supports + " temporary supports)" : "";
		return (r.stranded() ? "OK but ends stranded at " + v.p(bot) : (skipped.isEmpty() ? "OK, all built" : "OK, " + skipped.size() + " left for the placer")) + sup;
	}

	static void named() {
		world(30, 24, 30);
		house(10, 10, 16, 16, 1, 4, 13, true);
		run("hut 7x7, door, flat roof", idx(5, 1, 5), true);

		world(30, 24, 30);
		house(8, 8, 16, 16, 1, 8, 12, true);
		for (int x = 9; x <= 15; x++)
			for (int z = 9; z <= 15; z++)
				want(x, 5, z, CleanupSolver.SOLID); // an upper floor inside
		run("two storeys, no stairs", idx(3, 1, 3), true);

		world(20, 30, 20);
		for (int y = 1; y <= 15; y++)
			for (int x = 8; x <= 10; x++)
				for (int z = 8; z <= 10; z++)
					want(x, y, z, CleanupSolver.SOLID);
		run("solid tower 3x3x15", idx(3, 1, 3), true);

		world(30, 20, 20);
		for (int y = 1; y <= 6; y++)
			for (int x = 5; x <= 19; x++)
				want(x, y, 10, CleanupSolver.SOLID);
		run("wall 15 long, 6 high", idx(3, 1, 3), true);

		world(40, 30, 34);
		house(8, 8, 22, 18, 1, 6, 15, false);
		for (int k = 0; k <= 5; k++) // a stepped gable roof
			for (int x = 8 + k; x <= 22 - k; x++)
				for (int z = 8; z <= 18; z++)
					if (x == 8 + k || x == 22 - k || k == 5)
						want(x, 7 + k, z, CleanupSolver.SOLID);
		run("house 15x11, stepped gable roof", idx(3, 1, 3), true);

		world(30, 20, 30);
		house(10, 10, 14, 14, 1, 3, -1, true); // no door at all
		run("closed box (bot outside)", idx(4, 1, 4), true);

		world(30, 20, 30);
		house(10, 10, 16, 16, 1, 4, -1, true);
		run("closed box, bot starts inside", idx(13, 1, 13), true);

		world(36, 22, 36);
		house(6, 6, 14, 14, 1, 5, 10, true);
		house(20, 20, 28, 28, 1, 5, 24, true);
		house(6, 20, 14, 28, 1, 9, 10, true);
		run("three houses", idx(17, 1, 17), true);

		world(30, 20, 30);
		for (int x = 5; x <= 25; x++)
			for (int z = 5; z <= 25; z++)
				want(x, 1, z, CleanupSolver.HALF);
		run("slab floor 21x21", idx(2, 1, 2), true);
	}

	/** A real schematic: "MSB1" sx sy sz x0 y0 z0 start(x y z) n (x y z code)*n cells. */
	static void real(String file) throws IOException {
		InputStream raw = new FileInputStream(file);
		if (file.endsWith(".gz"))
			raw = new GZIPInputStream(raw);
		DataInputStream in = new DataInputStream(new BufferedInputStream(raw));
		byte[] m = new byte[4];
		in.readFully(m);
		int sx = in.readInt(), sy = in.readInt(), sz = in.readInt(), x0 = in.readInt(), y0 = in.readInt(), z0 = in.readInt();
		int stx = in.readInt() - x0, sty = in.readInt() - y0, stz = in.readInt() - z0;
		int nt = in.readInt();
		SX = sx;
		SY = sy;
		SZ = sz;
		targets.clear();
		codes.clear();
		for (int i = 0; i < nt; i++) {
			int x = in.readInt() - x0, y = in.readInt() - y0, z = in.readInt() - z0;
			byte c = in.readByte();
			targets.add(idx(x, y, z));
			codes.add(c);
		}
		g = new byte[sx * sy * sz];
		in.readFully(g);
		run(new File(file).getName() + " (" + nt + " blocks)", idx(stx, sty, stz), true);
	}

	public static void main(String[] a) throws Exception {
		if (a.length > 0 && a[0].equals("debug"))
			CleanupSolver.debug = true;
		if (a.length > 0 && !a[0].equals("debug")) {
			for (String f : a)
				real(f);
			return;
		}
		named();
	}
}
