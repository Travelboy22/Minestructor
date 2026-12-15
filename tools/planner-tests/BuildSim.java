package net.travelboy.minestructor.bot;

import java.util.*;

/**
 * The build the way the game runs it: a section at a time (the lowest two unfinished layers, 8x8 columns,
 * lowest layer first, then the current section, then the nearest), the rest of the build handed to the planner as
 * "later" blocks, the bot's standing pillars handed from plan to plan, and (with interruptions on) a third of the plans
 * cut off at a random step (night, eating, a fight, the player) and planned again from wherever the bot is. Every
 * executed step is checked independently; after every cut-off the bot must still be able to get home.
 */
public class BuildSim {
	static final int SECTION = 8;

	// ---- The clock. Game ticks per step (20 a second), from the code's own timings until the game's step log
	// (logs/minestructor-steps.csv) gives measured ones. Blocks the plans leave out go to the placer at its measured pace.
	static double T_PLAN = 20, T_WALK0 = 8, T_WALK = 5, T_PILLAR0 = 10, T_PILLAR = 12, T_BUILD = 30, T_SUPPORT = 15, T_BREAK = 25, T_PLACER = 180;
	static long ticks;
	static int placerBlocks;
	static double[] byKind = new double[8];

	static double cost(CleanupSolver.Step x) {
		return switch (x.kind()) {
			case CleanupSolver.WALK -> T_WALK0 + T_WALK * (x.path() != null ? x.path().length : 1);
			case CleanupSolver.PILLAR -> T_PILLAR0 + T_PILLAR * x.height();
			case BuildSolver.BUILD -> T_BUILD;
			case BuildSolver.SUPPORT -> T_SUPPORT;
			case CleanupSolver.BREAK -> T_BREAK;
			default -> 0;
		};
	}

	/** The world as the replay has it. */
	static final class State {
		final int sx, sy, sz;
		final byte[] g;
		int bot;
		final List<int[]> pillars = new ArrayList<>(); // {base, height}
		final CleanupSolver geo;
		BuildSolver checker; // Checks the look rules on the same grid

		State(int sx, int sy, int sz, byte[] g, int bot) {
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
			this.geo = new CleanupSolver(sx, sy, sz, g, bot, new int[0]);
			this.g = geo.g; // the replay works on the geometry helper's own copy
			this.bot = bot;
		}
	}

	static int sectionKey(CleanupSolver s, int i) {
		return Math.floorDiv(s.x(i), SECTION) * 100000 + Math.floorDiv(s.z(i), SECTION);
	}

	static String run(String name, int sx, int sy, int sz, byte[] grid, int start, int[] targets, byte[] codes, boolean interrupt, long seed, boolean print) {
		return run(name, sx, sy, sz, grid, start, targets, codes, null, interrupt, seed, print);
	}

	static String run(String name, int sx, int sy, int sz, byte[] grid, int start, int[] targets, byte[] codes, byte[] looks, boolean interrupt, long seed, boolean print) {
		Map<Integer, Byte> lookOf = new HashMap<>();
		if (looks != null)
			for (int i = 0; i < targets.length; i++)
				if (looks[i] != 0)
					lookOf.put(targets[i], looks[i]);
		Random rnd = new Random(seed);
		State st = new State(sx, sy, sz, grid, start);
		if (!lookOf.isEmpty()) {
			st.checker = new BuildSolver(sx, sy, sz, st.g, start, new int[0], new byte[0], new int[0]);
			int[] lt = new int[lookOf.size()];
			byte[] lb = new byte[lt.length];
			int k = 0;
			for (Map.Entry<Integer, Byte> e : lookOf.entrySet()) {
				lt[k] = e.getKey();
				lb[k++] = e.getValue();
			}
			st.checker.setLook(lt, lb);
		}
		CleanupSolver geo = st.geo;
		Map<Integer, Byte> want = new HashMap<>();
		for (int i = 0; i < targets.length; i++)
			if (st.g[targets[i]] == CleanupSolver.AIR || st.g[targets[i]] == CleanupSolver.WATER)
				want.put(targets[i], codes[i]);
		Set<Integer> abandoned = new HashSet<>();
		int plans = 0, cuts = 0, supports = 0, pillarBlocks = 0, built = 0;
		long ms = 0;
		int current = Integer.MIN_VALUE;
		ticks = 0;
		placerBlocks = 0;
		byKind = new double[8];
		for (int guard = 0; guard < 5000; guard++) {
			List<Integer> remaining = new ArrayList<>();
			for (Map.Entry<Integer, Byte> e : want.entrySet())
				if (st.g[e.getKey()] != e.getValue() && !abandoned.contains(e.getKey()) && (st.g[e.getKey()] == CleanupSolver.AIR || st.g[e.getKey()] == CleanupSolver.WATER))
					remaining.add(e.getKey());
			if (remaining.isEmpty())
				break;
			// The section, as BuildController picks it. (the game's planSection, unless OLDSECTIONS is set): only blocks
			// that can go in now or chain out from one that can (a solid neighbour, then ring by ring through blocks still to
			// place); the lowest two layers of those, one 8x8 section, plus the chain each hangs from.
			Map<Integer, Integer> parent = new HashMap<>();
			int remainingAll = remaining.size();
			if (System.getenv("OLDSECTIONS") == null) {
				Set<Integer> rem = new HashSet<>(remaining);
				Map<Integer, Integer> depth = new HashMap<>();
				ArrayDeque<Integer> q = new ArrayDeque<>();
				for (int t : remaining)
					if (solidNeighbour(st, t)) {
						depth.put(t, 0);
						q.add(t);
					}
				while (!q.isEmpty()) {
					int p = q.poll();
					for (int[] d : CHAIN) {
						int nx = geo.x(p) + d[0], ny = geo.y(p) + d[1], nz = geo.z(p) + d[2];
						if (nx < 0 || ny < 0 || nz < 0 || nx >= sx || ny >= sy || nz >= sz)
							continue;
						int nb = geo.idx(nx, ny, nz);
						if (rem.contains(nb) && !depth.containsKey(nb)) {
							depth.put(nb, depth.get(p) + 1);
							parent.put(nb, p);
							q.add(nb);
						}
					}
				}
				if (depth.isEmpty()) {
					abandoned.addAll(remaining); // nothing can go in: the game's placer and dirt supports
					placerBlocks += remaining.size();
					ticks += (long) (T_PLACER * remaining.size());
					continue;
				}
				remaining = new ArrayList<>(depth.keySet());
				final Map<Integer, Integer> dep = depth;
				remaining.sort(Comparator.comparingInt(dep::get));
			}
			int minY = Integer.MAX_VALUE;
			for (int t : remaining)
				minY = Math.min(minY, geo.y(t));
			final int my = minY;
			Map<Integer, List<Integer>> bySec = new LinkedHashMap<>();
			for (int t : remaining)
				if (geo.y(t) <= minY + 1)
					bySec.computeIfAbsent(sectionKey(geo, t), k -> new ArrayList<>()).add(t);
			int bestSec = Integer.MIN_VALUE;
			double bestD = Double.MAX_VALUE;
			for (Map.Entry<Integer, List<Integer>> e : bySec.entrySet()) {
				boolean low = e.getValue().stream().anyMatch(t -> geo.y(t) == my);
				double d = Double.MAX_VALUE;
				for (int t : e.getValue())
					d = Math.min(d, Math.abs(geo.x(t) - geo.x(st.bot)) + Math.abs(geo.z(t) - geo.z(st.bot)));
				double score = (low ? 0 : 1e9) + (e.getKey() == current ? -1 : d);
				if (score < bestD) {
					bestD = score;
					bestSec = e.getKey();
				}
			}
			current = bestSec;
			List<Integer> section = bySec.get(bestSec);
			if (!parent.isEmpty()) { // With the chain each block hangs from, solid end first
				LinkedHashSet<Integer> withChain = new LinkedHashSet<>();
				for (int t : section)
					for (Integer p = t; p != null && withChain.add(p);)
						p = parent.get(p);
				section = new ArrayList<>(withChain);
			}
			Set<Integer> secSet = new HashSet<>(section);
			int[] tg = section.stream().mapToInt(Integer::intValue).toArray();
			byte[] cd = new byte[tg.length];
			for (int i = 0; i < tg.length; i++)
				cd[i] = want.get(tg[i]);
			// Later: every build block still to place that isn't in this section (the ones left for Baritone too).
			List<Integer> lat = new ArrayList<>();
			for (Map.Entry<Integer, Byte> e : want.entrySet())
				if (!secSet.contains(e.getKey()) && st.g[e.getKey()] != e.getValue() && (st.g[e.getKey()] == CleanupSolver.AIR || st.g[e.getKey()] == CleanupSolver.WATER))
					lat.add(e.getKey());
			int[] later = lat.stream().mapToInt(Integer::intValue).toArray();
			boolean last = remainingAll == section.size();
			BuildSolver s = new BuildSolver(sx, sy, sz, st.g, st.bot, tg, cd, new int[0], later);
			if (!lookOf.isEmpty()) {
				byte[] lk = new byte[tg.length];
				for (int i = 0; i < tg.length; i++)
					lk[i] = lookOf.getOrDefault(tg[i], (byte) 0);
				s.setLook(tg, lk);
			}
			for (int[] pl : st.pillars)
				s.addOwnPillar(pl[0], pl[1]);
			if (System.getenv("PLAN") != null && Integer.parseInt(System.getenv("PLAN")) == plans + 1)
				System.out.println("plan " + (plans + 1) + " starts at " + geo.p(st.bot) + " home " + canGetHome(st) + " pillars " + st.pillars.size() + " section " + section.size() + " last " + last);
			CleanupSolver.debug = System.getenv("PLAN") != null && Integer.parseInt(System.getenv("PLAN")) == plans + 1;
			if (System.getenv("DUMPPLAN") != null && Integer.parseInt(System.getenv("DUMPPLAN")) == plans + 1)
				dumpPlan(sx, sy, sz, st.g, st.bot, tg, cd, lookOf, later, st.pillars, last);
			CleanupSolver.Result r = s.solveBuild(20000, last);
			CleanupSolver.debug = false;
			plans++;
			ms += r.millis();
			if (System.getenv("SECDEBUG") != null)
				System.out.println("plan " + plans + " section " + tg.length + " remaining " + remainingAll + " ms " + r.millis() + " steps " + r.steps().size() + " left " + r.skipped().length);
			ticks += T_PLAN;
			if (s.startedHome)
				st.pillars.clear(); // as BuildRunner does: back home, the old pillars are just climbing dirt
			List<CleanupSolver.Step> steps = r.steps();
			int upto = steps.size();
			if (interrupt && !steps.isEmpty() && rnd.nextInt(3) == 0) {
				upto = 1 + rnd.nextInt(steps.size());
				cuts++;
			}
			int before = built;
			for (int k = 0; k < upto; k++) {
				CleanupSolver.Step x = steps.get(k);
				String err = apply(st, want, x);
				if (err != null)
					return report(print, name, "FAIL plan " + plans + " step " + (k + 1) + ": " + err, targets.length, built, abandoned.size(), plans, cuts, supports, pillarBlocks, ms);
				if (System.getenv("PLAN") != null && Integer.parseInt(System.getenv("PLAN")) == plans)
					System.out.println("  step " + (k + 1) + " kind " + x.kind() + " t " + (x.target() >= 0 ? geo.p(x.target()) : "-") + " at " + geo.p(x.stand()) + " h " + x.height()
							+ " -> bot " + geo.p(st.bot) + " home " + canGetHome(st) + " pillars " + st.pillars.size());
				ticks += cost(x);
				byKind[x.kind()] += cost(x);
				if (x.kind() == BuildSolver.BUILD)
					built++;
				if (x.kind() == BuildSolver.SUPPORT)
					supports++;
				if (x.kind() == CleanupSolver.PILLAR)
					pillarBlocks += x.height();
			}
			if (upto < steps.size() && !canGetHome(st) && System.getenv("PLAN") != null) {
				BuildSolver q = new BuildSolver(st.sx, st.sy, st.sz, st.g, st.bot, new int[0], new byte[0], new int[0]);
				q.computeHome();
				for (int[] pl : st.pillars)
					q.addOwnPillar(pl[0], pl[1]);
				q.computeGround();
				q.bfs(q.bot);
				System.out.println("  anchor " + geo.p(q.anchor) + " ground " + q.ground.cardinality() + " stack " + q.stack.size() + " walk area " + q.standList.length);
				q.escapeBudget = 1_000_000;
				System.out.println("  escapeFrom alone: " + q.escapeFrom(q.bot, 0));
				// the planner's own anchor rule
				BuildSolver q2 = new BuildSolver(st.sx, st.sy, st.sz, st.g, st.bot, tg, cd, new int[0], later);
				q2.computeHome(); q2.fixAnchor();
				for (int[] pl : st.pillars) q2.addOwnPillar(pl[0], pl[1]);
				q2.computeGround(); q2.bfs(q2.bot);
				System.out.println("  with the planner's anchor " + geo.p(q2.anchor) + ": safe " + q2.safeNow() + " ground " + q2.ground.cardinality());
			}
			if (upto < steps.size() && !canGetHome(st))
				return report(print, name, "FAIL cut off after plan " + plans + " step " + upto + ": the bot can't get home from " + geo.p(st.bot), targets.length, built, abandoned.size(),
						plans, cuts, supports, pillarBlocks, ms);
			if (built == before && upto == steps.size()) {
				// The plan placed nothing of this section: the game leaves these to Baritone and the placer.
				abandoned.addAll(section);
				placerBlocks += section.size();
				ticks += (long) (T_PLACER * section.size());
			}
		}
		if (!canGetHome(st))
			return report(print, name, "FAIL ends where it can't get home: " + geo.p(st.bot), targets.length, built, abandoned.size(), plans, cuts, supports, pillarBlocks, ms);
		int left = 0;
		for (Map.Entry<Integer, Byte> e : want.entrySet())
			if (st.g[e.getKey()] != e.getValue())
				left++;
		return report(print, name, left == 0 ? "OK, all built" : "OK, " + left + " left for Baritone/the placer", targets.length, built, left, plans, cuts, supports, pillarBlocks, ms);
	}

	static String report(boolean print, String name, String verdict, int total, int built, int left, int plans, int cuts, int supports, int pillarBlocks, long ms) {
		double min = ticks / 20.0 / 60.0;
		String line = String.format("%-30s blocks %5d | built %5d left %4d | plans %4d (cut off %3d) | supports %3d pillarBlocks %4d | %6d ms | %5.1f min %5.1f/min | %s", name, total, built, left, plans, cuts,
				supports, pillarBlocks, ms, min, min > 0 ? (built + placerBlocks) / min : 0, verdict);
		if (print) {
			System.out.println(line);
			if (System.getenv("TIMES") != null)
				System.out.printf("   time (min): plan %.1f walk %.1f pillar %.1f build %.1f support %.1f break %.1f placer %.1f (%d blocks)%n", 0.0, byKind[1] / 1200, byKind[2] / 1200, byKind[4] / 1200,
						byKind[5] / 1200, byKind[0] / 1200, placerBlocks * T_PLACER / 1200, placerBlocks);
		}
		return verdict;
	}

	/** One step on the replay's world, checked; null if fine. */
	static String apply(State st, Map<Integer, Byte> want, CleanupSolver.Step x) {
		CleanupSolver v = st.geo;
		switch (x.kind()) {
			case CleanupSolver.WALK -> {
				int[] path = x.path() != null ? x.path() : new int[] { x.stand() };
				for (int p : path) {
					if (p == st.bot)
						continue;
					if (path.length == 1 && !v.standable(st.bot) && v.standable(p)) {
						st.bot = p; // the plan's first hop off a spot that isn't one to stand on (the runner walks it)
						continue;
					}
					if (!CleanupSolver.contains(v.moves(st.bot), p))
						return "walk " + v.p(st.bot) + " -> " + v.p(p) + " isn't a move";
					st.bot = p;
				}
				if (st.bot != x.stand())
					return "walk ended at " + v.p(st.bot) + " not " + v.p(x.stand());
			}
			case CleanupSolver.PILLAR -> {
				if (st.bot != x.stand())
					return "pillar at " + v.p(x.stand()) + " but bot at " + v.p(st.bot);
				for (int j = 0; j <= x.height() + 1; j++) {
					int c = v.up(x.stand(), j);
					if (!v.passable(v.x(c), v.y(c), v.z(c)))
						return "pillar column blocked at " + v.p(c);
					if (want.containsKey(c) && st.g[c] != want.get(c) && j < x.height())
						return "pillar through a build block still to place " + v.p(c);
				}
				for (int j = 0; j < x.height(); j++)
					st.g[v.up(x.stand(), j)] = CleanupSolver.DIRT;
				st.pillars.add(new int[] { x.stand(), x.height() });
				st.bot = v.up(x.stand(), x.height());
			}
			case BuildSolver.BUILD, BuildSolver.SUPPORT -> {
				int p = x.target();
				boolean support = x.kind() == BuildSolver.SUPPORT;
				if (support == want.containsKey(p))
					return (support ? "support on a build spot " : "not a build block ") + v.p(p);
				if (!v.passable(v.x(p), v.y(p), v.z(p)))
					return v.p(p) + " isn't empty";
				if (st.bot != x.stand())
					return "place from " + v.p(x.stand()) + " but bot at " + v.p(st.bot);
				boolean ruled = st.checker != null && !support && st.checker.look[p] != 0;
				if (ruled) {
					System.arraycopy(st.g, 0, st.checker.g, 0, st.g.length);
					if (!st.checker.canPlaceFrom(st.bot, p))
						return "can't turn " + v.p(p) + " right from " + v.p(st.bot) + " (look rule " + st.checker.look[p] + ")";
				} else if (!v.canPlaceFrom(st.bot, p))
					return "can't place " + v.p(p) + " from " + v.p(st.bot) + " (reach/sight/support)";
				st.g[p] = support ? CleanupSolver.DIRT : want.get(p);
				if (!v.standable(st.bot))
					return "placing " + v.p(p) + " left the bot inside a block";
			}
			case CleanupSolver.BREAK -> {
				int d = x.target();
				if (st.g[d] != CleanupSolver.DIRT)
					return "break " + v.p(d) + " isn't dirt";
				if (d != st.bot - v.layer) {
					// Its own temporary dirt nearby, taken back down from where it stands (supports and tidy dirt):
					// within reach and in sight from the crouched eye, and the bot still standing where it was.
					if (v.dist(v.x(st.bot) + 0.5, v.eyeY(st.bot), v.z(st.bot) + 0.5, d) > CleanupSolver.REACH || !v.visible(st.bot, d))
						return "break " + v.p(d) + " out of reach or sight from " + v.p(st.bot);
					st.g[d] = CleanupSolver.AIR;
					if (!v.standable(st.bot))
						return "taking " + v.p(d) + " down left the bot without a floor at " + v.p(st.bot);
					break;
				}
				st.g[d] = CleanupSolver.AIR;
				int land = v.landing(st.bot);
				if (land < 0)
					return "fall of more than 3 from " + v.p(st.bot);
				st.bot = land;
				// The bot's own pillar got a block shorter.
				for (int i = st.pillars.size() - 1; i >= 0; i--) {
					int[] pl = st.pillars.get(i);
					if (v.up(pl[0], pl[1] - 1) == d) {
						if (--pl[1] <= 0)
							st.pillars.remove(i);
						break;
					}
				}
			}
			default -> {
				return "unknown step kind " + x.kind();
			}
		}
		return null;
	}

	/** The chain neighbours: the six faces, plus (unless FACECHAIN) the twelve edge neighbours (a temporary support bridges those). */
	static final int[][] CHAIN;
	static {
		java.util.List<int[]> l = new java.util.ArrayList<>();
		for (int dx = -1; dx <= 1; dx++)
			for (int dy = -1; dy <= 1; dy++)
				for (int dz = -1; dz <= 1; dz++) {
					int n = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
					if (n == 1 || (n == 2 && System.getenv("FACECHAIN") == null))
						l.add(new int[] { dx, dy, dz });
				}
		CHAIN = l.toArray(new int[0][]);
	}

	/** Writes a plan's input as an MSB3 file (origin 0 0 0) for Replay. */
	static void dumpPlan(int sx, int sy, int sz, byte[] g, int bot, int[] tg, byte[] cd, Map<Integer, Byte> lookOf, int[] later, List<int[]> pillars, boolean home) {
		try (java.io.DataOutputStream o = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.util.zip.GZIPOutputStream(new java.io.FileOutputStream("simplan.bin.gz"))))) {
			o.writeBytes("MSB3");
			for (int v : new int[] { sx, sy, sz, 0, 0, 0 })
				o.writeInt(v);
			java.util.function.IntConsumer pos = i -> {
				try {
					o.writeInt(i % sx);
					o.writeInt(i / (sx * sz));
					o.writeInt((i / sx) % sz);
				} catch (java.io.IOException e) {
					throw new RuntimeException(e);
				}
			};
			pos.accept(bot);
			o.writeInt(tg.length);
			for (int k = 0; k < tg.length; k++) {
				pos.accept(tg[k]);
				o.writeByte(cd[k]);
				o.writeByte(lookOf.getOrDefault(tg[k], (byte) 0));
			}
			o.write(g);
			o.writeInt(0);
			o.writeInt(later.length);
			for (int l : later)
				pos.accept(l);
			o.writeInt(pillars.size());
			for (int[] pl : pillars) {
				pos.accept(pl[0]);
				o.writeInt(pl[1]);
			}
			o.writeByte(home ? 1 : 0);
			o.writeUTF("from BuildSim");
		} catch (Exception e) {
			e.printStackTrace();
		}
		System.out.println("dumped plan to simplan.bin.gz");
	}

	/** Something solid next to cell {@code t} to place against (the game's solidNeighbour). */
	static boolean solidNeighbour(State st, int t) {
		CleanupSolver v = st.geo;
		for (int[] d : new int[][] { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 } }) {
			int nx = v.x(t) + d[0], ny = v.y(t) + d[1], nz = v.z(t) + d[2];
			if (nx < 0 || ny < 0 || nz < 0 || nx >= st.sx || ny >= st.sy || nz >= st.sz)
				continue;
			byte c = st.g[v.idx(nx, ny, nz)];
			if (c == CleanupSolver.SOLID || c == CleanupSolver.DIRT || c == CleanupSolver.HALF || c == CleanupSolver.FENCE || c == CleanupSolver.DOOR)
				return true;
		}
		return false;
	}

	/** From where it is, can the bot get home (walk, ride its own pillars, break its own dirt underfoot)? */
	static boolean canGetHome(State st) {
		BuildSolver s = new BuildSolver(st.sx, st.sy, st.sz, st.g, st.bot, new int[0], new byte[0], new int[0]);
		s.computeHome();
		for (int[] pl : st.pillars)
			s.addOwnPillar(pl[0], pl[1]);
		s.computeGround();
		s.bfs(s.bot);
		if (s.safeNow())
			return true;
		s.escapeLimit = 1_000_000; // The planner's budget said no: a thorough look before calling it a fault
		s.computeGround();
		s.bfs(s.bot);
		boolean thorough = s.safeNow();
		if (thorough)
			budgetFalseAlarms++;
		return thorough;
	}

	static int budgetFalseAlarms = 0;

	// ------------------------------------------------------------------ worlds

	static void named(boolean interrupt) {
		System.out.println("== named scenarios, sections" + (interrupt ? ", with cut-offs" : ""));
		BuildTest.world(30, 24, 30);
		BuildTest.house(10, 10, 16, 16, 1, 4, 13, true);
		go("hut 7x7, door, flat roof", BuildTest.idx(5, 1, 5), interrupt, 1);
		BuildTest.world(30, 24, 30);
		BuildTest.house(8, 8, 16, 16, 1, 8, 12, true);
		for (int x = 9; x <= 15; x++)
			for (int z = 9; z <= 15; z++)
				BuildTest.want(x, 5, z, CleanupSolver.SOLID);
		go("two storeys, no stairs", BuildTest.idx(3, 1, 3), interrupt, 2);
		BuildTest.world(20, 30, 20);
		for (int y = 1; y <= 15; y++)
			for (int x = 8; x <= 10; x++)
				for (int z = 8; z <= 10; z++)
					BuildTest.want(x, y, z, CleanupSolver.SOLID);
		go("solid tower 3x3x15", BuildTest.idx(3, 1, 3), interrupt, 3);
		BuildTest.world(40, 30, 34);
		BuildTest.house(8, 8, 22, 18, 1, 6, 15, false);
		for (int k = 0; k <= 5; k++)
			for (int x = 8 + k; x <= 22 - k; x++)
				for (int z = 8; z <= 18; z++)
					if (x == 8 + k || x == 22 - k || k == 5)
						BuildTest.want(x, 7 + k, z, CleanupSolver.SOLID);
		go("house 15x11, stepped gable roof", BuildTest.idx(3, 1, 3), interrupt, 4);
		BuildTest.world(30, 20, 30);
		BuildTest.house(10, 10, 16, 16, 1, 4, -1, true);
		go("closed box, bot starts inside", BuildTest.idx(13, 1, 13), interrupt, 5);
		BuildTest.world(36, 22, 36);
		BuildTest.house(6, 6, 14, 14, 1, 5, 10, true);
		BuildTest.house(20, 20, 28, 28, 1, 5, 24, true);
		BuildTest.house(6, 20, 14, 28, 1, 9, 10, true);
		go("three houses", BuildTest.idx(17, 1, 17), interrupt, 6);
	}

	static String go(String name, int start, boolean interrupt, long seed) {
		int[] t = BuildTest.targets.stream().mapToInt(Integer::intValue).toArray();
		byte[] c = new byte[BuildTest.codes.size()];
		for (int i = 0; i < c.length; i++)
			c[i] = BuildTest.codes.get(i);
		return run(name, BuildTest.SX, BuildTest.SY, BuildTest.SZ, BuildTest.g, start, t, c, interrupt, seed, true);
	}

	/** A random little settlement: houses of random size and height, some with floors, roofs (flat or stepped), towers. */
	static String randomWorld(long seed, boolean print) {
		Random r = new Random(seed);
		BuildTest.world(44, 30, 44);
		int houses = 1 + r.nextInt(3);
		List<int[]> boxes = new ArrayList<>();
		for (int h = 0; h < houses; h++) {
			for (int tries = 0; tries < 20; tries++) {
				int w = 4 + r.nextInt(9), d = 4 + r.nextInt(9), x0 = 4 + r.nextInt(44 - 8 - w), z0 = 4 + r.nextInt(44 - 8 - d);
				boolean clash = false;
				for (int[] b : boxes)
					if (x0 <= b[2] + 3 && x0 + w >= b[0] - 3 && z0 <= b[3] + 3 && z0 + d >= b[1] - 3)
						clash = true;
				if (clash)
					continue;
				boxes.add(new int[] { x0, z0, x0 + w, z0 + d });
				int kind = r.nextInt(4), y1 = 2 + r.nextInt(7);
				if (kind == 3 && w <= 6 && d <= 6) { // a solid tower
					for (int y = 1; y <= 4 + r.nextInt(10); y++)
						for (int x = x0; x <= x0 + Math.min(w, 3); x++)
							for (int z = z0; z <= z0 + Math.min(d, 3); z++)
								BuildTest.want(x, y, z, CleanupSolver.SOLID);
					break;
				}
				int door = r.nextInt(5) == 0 ? -1 : x0 + 1 + r.nextInt(Math.max(1, w - 1));
				BuildTest.house(x0, z0, x0 + w, z0 + d, 1, y1, door, kind == 0);
				if (kind == 1) // stepped roof
					for (int k = 0; 2 * k <= w; k++)
						for (int x = x0 + k; x <= x0 + w - k; x++)
							for (int z = z0; z <= z0 + d; z++)
								if (x == x0 + k || x == x0 + w - k || 2 * k + 2 > w)
									BuildTest.want(x, y1 + 1 + k, z, CleanupSolver.SOLID);
				if (kind == 2 && y1 >= 5) { // an upper floor and a flat roof
					for (int x = x0 + 1; x < x0 + w; x++)
						for (int z = z0 + 1; z < z0 + d; z++)
							BuildTest.want(x, 1 + y1 / 2, z, r.nextInt(6) == 0 ? CleanupSolver.HALF : CleanupSolver.SOLID);
					for (int x = x0; x <= x0 + w; x++)
						for (int z = z0; z <= z0 + d; z++)
							BuildTest.want(x, y1 + 1, z, CleanupSolver.SOLID);
				}
				break;
			}
		}
		// A few bumps in the ground round the houses.
		for (int k = 0; k < 6; k++) {
			int x = r.nextInt(44), z = r.nextInt(44);
			boolean inside = false;
			for (int[] b : boxes)
				if (x >= b[0] - 1 && x <= b[2] + 1 && z >= b[1] - 1 && z <= b[3] + 1)
					inside = true;
			if (!inside)
				BuildTest.g[BuildTest.idx(x, 1, z)] = CleanupSolver.SOLID;
		}
		// Duplicate target cells (overlapping roof/floor) are fine: the planner skips repeats.
		int start = BuildTest.idx(1, 1, 1);
		int[] t = BuildTest.targets.stream().mapToInt(Integer::intValue).toArray();
		byte[] c = new byte[BuildTest.codes.size()];
		for (int i = 0; i < c.length; i++)
			c[i] = BuildTest.codes.get(i);
		return run("random world " + seed, BuildTest.SX, BuildTest.SY, BuildTest.SZ, BuildTest.g, start, t, c, true, seed, print);
	}

	public static void main(String[] a) throws Exception {
		if (a.length > 0 && a[0].equals("random")) {
			int from = Integer.parseInt(a[1]), to = Integer.parseInt(a[2]);
			int fails = 0, allBuilt = 0;
			for (int sd = from; sd < to; sd++) {
				String v = randomWorld(sd, a.length > 3);
				if (v.startsWith("FAIL")) {
					fails++;
					System.out.println("seed " + sd + ": " + v);
				} else if (v.equals("OK, all built"))
					allBuilt++;
			}
			System.out.println("random worlds " + (to - from) + ": faults " + fails + ", all built " + allBuilt);
			return;
		}
		if (a.length > 0) {
			for (String f : a)
				real(f);
			return;
		}
		named(false);
		named(true);
	}

	static void real(String file) throws Exception {
		java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(file)));
		byte[] m = new byte[4];
		in.readFully(m);
		int sx = in.readInt(), sy = in.readInt(), sz = in.readInt(), x0 = in.readInt(), y0 = in.readInt(), z0 = in.readInt();
		int stx = in.readInt() - x0, sty = in.readInt() - y0, stz = in.readInt() - z0;
		int nt = in.readInt();
		int[] t = new int[nt];
		byte[] c = new byte[nt];
		for (int i = 0; i < nt; i++) {
			int x = in.readInt() - x0, y = in.readInt() - y0, z = in.readInt() - z0;
			c[i] = in.readByte();
			t[i] = (y * sz + z) * sx + x;
		}
		byte[] g = new byte[sx * sy * sz];
		in.readFully(g);
		int start = (sty * sz + stz) * sx + stx;
		java.io.File lf = new java.io.File(file.replace(".bin", ".look"));
		byte[] looks = lf.exists() && System.getenv("NOLOOK") == null ? java.nio.file.Files.readAllBytes(lf.toPath()) : null;
		String tag = looks != null ? " (look rules)" : "";
		run(new java.io.File(file).getName() + ", sections" + tag, sx, sy, sz, g, start, t, c, looks, false, 1, true);
		run(new java.io.File(file).getName() + ", sections + cut-offs" + tag, sx, sy, sz, g, start, t, c, looks, true, 7, true);
	}
}
