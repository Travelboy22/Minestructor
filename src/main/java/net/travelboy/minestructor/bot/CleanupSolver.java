package net.travelboy.minestructor.bot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The cleanup planner's core: plans the removal of every climbing-dirt block on a grid copy of the
 * world, with a simulated bot, without touching the game (plain Java, no Minecraft classes, so it can
 * run on a background thread and be tested on its own).
 *
 * <h2>The grid</h2>
 * A box of blocks, one code each ({@link #AIR}, {@link #SOLID}, {@link #DIRT} = climbing dirt to
 * remove, {@link #DOOR} = a door or fence gate, which opens, {@link #FENCE} = solid but nothing to stand
 * on, {@link #WATER}, {@link #LAVA}). Positions are indices into the box. Outside the box counts as solid,
 * except straight above it (open sky).
 *
 * <h2>The simulation</h2>
 * Every planned step changes the grid exactly as the real step will change the world: a broken block becomes
 * air (if the bot stood on it, it drops onto what's below); a pillar fills a column with dirt and puts the bot
 * on top, and those blocks join the dirt to remove. Walking is a breadth-first search (walk, 1-block step up
 * with headroom, drop of up to 3; doors open). A block can be broken from a spot when it's within
 * {@link #REACH} of the eye and a ray from the eye reaches it through air (aimed at the centre and at the middle
 * of each face turned to the eye, exactly like the runner aims).
 *
 * <h2>The rules (hard guarantees instead of guesswork)</h2>
 * <ol>
 *   <li><b>Home ground</b>: the biggest connected area of spots that stand on something other than climbing dirt
 *       (worked out as if all the dirt were gone). <b>Every step must leave the bot able to get back to it</b>:
 *       on foot, or by breaking the dirt under its feet (each a safe drop of at most 3), also from another spot
 *       it walks to first ({@link #canEscape}). The old planner broke the dirt around the column it stood on and
 *       stranded itself 4 blocks up, after which nothing worked and 400 of 446 blocks were "left out".</li>
 *   <li><b>Top down</b>: in each structure (dirt touching by faces, edges or corners) only the top two layers may
 *       be broken. When the top really can't be got at (see 6), it's left out and the next layer becomes the top.</li>
 *   <li><b>Every move pays off</b>: a walk or a pillar is only planned when, at its end, a block can be broken right
 *       away under all the rules (checked by playing it out). So walks and pillars can never loop.</li>
 *   <li><b>Down before away</b>: standing on dirt (a pillar, a dirt structure), the bot only moves on to ground it
 *       couldn't reach without that dirt (a roof, a ledge, a higher pillar); otherwise it rides the dirt down,
 *       breaking it under its feet, before going anywhere else. No half pillars left standing.</li>
 *   <li><b>Choosing</b>: every allowed block, every spot that sees it and every pillar that would (from any spot it
 *       can walk to, the shortest pillar per column whose top sees it) are costed together (walking distance, 3 per
 *       pillar block, a little extra for standing on dirt that will go) and the cheapest is taken. Only when none
 *       exists, access pillars: a pillar onto ground it can't walk to now (a roof, a ledge) from where the block
 *       is in sight, or from where a second pillar reaches it.</li>
 *   <li><b>Leaving out</b>: only when the bot is back on home ground (or can't get back) and no allowed block has
 *       any way at all are those blocks left out (reported; they stay in the grid as solid).</li>
 * <li><b>Every walk comes with its way</b>: the spots on the way, one move apart; the runner walks them as
 *       waypoints, so Baritone can't take a way of its own (it once dropped off a roof edge the plan never went near).</li>
 * <li><b>Boxed in</b>: when a plan starts with the bot somewhere it can't get down from, it first builds a
 *       way down with dirt ({@link #placeDown}); only if even that fails is the bot reported stuck. Pillars handed over
 *       from an earlier plan that can't be got back onto become ordinary climbing dirt.</li>
 * </ol>
 *
 * <h2>Why</h2>
 * made the planner plain Java and testable; rebuilt its decisions after the user's real world
 * (a big house with a tower, 446 climbing-dirt blocks up to 36 high) was copied out of the save and replayed
 * offline: the old rules (needed blocks, deferred structures, postponing, climb guards) stranded the bot and then
 * looped pillars (the same pillar put up and taken down 85 times). The rules above replace them.
 */
class CleanupSolver { // Not final, BuildSolver extends it (same map, moves, reach, sight, pillars, escape rules)
	static final byte AIR = 0, SOLID = 1, DIRT = 2, DOOR = 3, FENCE = 4, WATER = 5, LAVA = 6;
	/**
	 * A block whose top is half way up (a bottom slab, a bed...): something to stand on, but whoever stands on
	 * it has their feet half a block lower than on a full block, so stepping from it onto a full block one higher is a
	 * 1.5-block climb nobody can make. Not passable, not see-through.
	 */
	static final byte HALF = 7;
	/**
	 * (test feedback: "it's having a really difficult time removing the dirt at the top of this ladder"): a ladder.
	 * The bot can be in it at any height (holding on, no floor needed) and climb up and down it (not see past it:); it used to
	 * count as a solid block, so a hatch with a ladder was a wall and the dirt beside it out of reach.
	 */
	static final byte LADDER = 8;
	static final int BREAK = 0, WALK = 1, PILLAR = 2, PLACE = 3;
	/**
	 * The eye is the crouched one (1.27, was the standing 1.62): the bot breaks and places crouched (so
	 * it can't slide off), and reach and sight from a crouched eye are a third of a block lower than standing. Planned
	 * with the standing eye, a block over a roof edge could be "in sight" in the plan and hidden in the game.
	 */
	static final double REACH = 4.0, EYE = 1.27;
	static final int MAX_DROP = 3, PILLAR_SIDE = 4, CLIMB_MAX = 40, MAX_CELLS = 20000;
	/** How far away (columns) an access pillar onto a roof or ledge may stand from the block it's for. */
	static final int ACCESS_RANGE = 24;
	/** Cost of one pillar block (placed, later broken, time). */
	static final double PILLAR_COST = 4.0; // (random-house sim with the cleanup counted): was 3.0

	/**
	 * One step: kind, the block broken (BREAK) or placed (PLACE), the spot stood on / walked to / pillared from, the
	 * pillar height, and for a WALK the spots on the way (each one move from the last, ending with {@code stand};
	 * the runner walks them in order, so Baritone can't take a way of its own, like a drop off a roof).
	 */
	record Step(int kind, int target, int stand, int height, int[] path) {
		Step(int kind, int target, int stand, int height) {
			this(kind, target, stand, height, null);
		}

		int endStand(CleanupSolver s) {
			return kind == PILLAR ? s.up(stand, height) : stand;
		}
	}

	/**
	 * @param stranded the bot started where it can't get back down without breaking something that isn't climbing dirt
	 * (said so in chat instead of "finished")
	 */
	record Result(List<Step> steps, int[] skipped, int pillarBlocks, int walks, long millis, boolean timedOut, boolean stranded) {
		Result(List<Step> steps, int[] skipped, int pillarBlocks, int walks, long millis, boolean timedOut) {
			this(steps, skipped, pillarBlocks, walks, millis, timedOut, false);
		}
	}

	/** Test hook: when set, decisions are printed. */
	static boolean debug = false;

	final int sx, sy, sz, n, layer;
	final byte[] g;
	/** Everything still to remove: the climbing dirt and the blocks of the plan's own pillars. */
	final BitSet dirt = new BitSet();
	final BitSet ownPillar = new BitSet();
	/**
	 * The plan's own pillars still standing, in the order they went up: {base, blocks left}. Rule 4b: they only ever
	 * come down by riding the last one down, so the bot must always be able to get back onto the top of the last one
	 * (and from its foot to the top of the one before, and so on): a pillar is never left standing.
	 */
	final List<int[]> stack = new ArrayList<>();
	int dirtCount = 0;
	int bot;
	final BitSet blocked = new BitSet();
	/** Spots a walk in the game couldn't get to lately: no walk goes through them (see BuildRunner.walkFails). */
	final BitSet noPass = new BitSet();
	/** Spots of the home ground as it was at the start, and one of them ({@link #computeHome}). */
	final BitSet home = new BitSet();
	int anchor = -1;
	/** Home ground the bot can really walk around on now (from {@link #anchor}, never standing on dirt). */
	final BitSet ground = new BitSet();
	/**
	 * Spots of the bot's walking area from which it can walk back to {@link #ground} without standing on dirt (so no
	 * break can cut the way off). Some walks are one-way (a drop off a roof edge): those spots aren't in here.
	 */
	final BitSet safe = new BitSet();
	/** With pillars standing: spots of the walking area from which the top of the last pillar can be walked to. */
	final BitSet backToTop = new BitSet();

	// Output.
	final List<Step> steps = new ArrayList<>();
	final List<Integer> skipped = new ArrayList<>();
	int pillarBlocks = 0, walks = 0;

	// Per-step analysis.
	final int[] dist;
	final int[] distStamp;
	int stamp = 0;
	int[] standList = new int[0];
	final BitSet mainStands = new BitSet();
	final int[] mainDist;
	final int[] parent, mainParent;
	final Map<Integer, int[]> byColumn = new HashMap<>();
	boolean regionHasHome = false, escapeNow = true;
	final int[] cluster;
	final int[] clusterStamp;
	final List<Integer> clusterTop = new ArrayList<>();
	final Map<Integer, int[]> spotsMemo = new HashMap<>();
	int escapeBudget = 0; // Package, for BuildSolver

	/**
	 * @param cells        the grid (copied; DIRT cells are the climbing dirt to remove)
	 * @param start        index of the block the bot's feet are in
	 * @param blockedSpots spots never to walk to or pillar from (Baritone couldn't get there)
	 */
	CleanupSolver(int sx, int sy, int sz, byte[] cells, int start, int[] blockedSpots) {
		this.sx = sx;
		this.sy = sy;
		this.sz = sz;
		this.n = sx * sy * sz;
		this.layer = sx * sz;
		this.g = cells.clone();
		for (int i = 0; i < n; i++)
			if (g[i] == DIRT) {
				dirt.set(i);
				dirtCount++;
			}
		this.bot = start;
		for (int b : blockedSpots)
			if (b >= 0 && b < n)
				blocked.set(b);
		dist = new int[n];
		distStamp = new int[n];
		mainDist = new int[n];
		parent = new int[n];
		mainParent = new int[n];
		cluster = new int[n];
		clusterStamp = new int[n];
	}

	/**
	 * A pillar the bot put up under an earlier plan and hasn't taken down yet (base spot, blocks), oldest first.
	 * Without this, planning again turned the bot's own pillars into ordinary climbing dirt and the "never leave a
	 * pillar standing, always be able to get back onto the last one" rule was lost at every new plan. Only the blocks
	 * that really are climbing dirt in the grid count (from the bottom up).
	 */
	/**
	 * (log watch, fresh world: on the roof, plan after plan "0 of 14 blocks planned", the bot on top of a 2-high dirt
	 * column the placer (Baritone) had put up; the planner only rides down the pillars it built itself, so from there it
	 * saw no safe way down, planned nothing, and the placer took every block): climbing dirt right under the bot is its
	 * own pillar, whoever put it there. Call after the handed-over pillars.
	 */
	void adoptPillarUnderBot() {
		int c = bot - layer, k = 0;
		while (c >= 0 && dirt.get(c) && !ownPillar.get(c)) {
			k++;
			c -= layer;
		}
		if (k > 0)
			addOwnPillar(c + layer, k);
	}

	void addOwnPillar(int base, int h) {
		int k = 0;
		while (k < h && base + k * layer < n && dirt.get(base + k * layer) && !ownPillar.get(base + k * layer))
			k++;
		if (k == 0)
			return;
		for (int i = 0; i < k; i++)
			ownPillar.set(base + i * layer);
		stack.add(new int[] { base, k });
	}

	// ------------------------------------------------------------------ coordinates

	int idx(int x, int y, int z) {
		return (y * sz + z) * sx + x;
	}

	int x(int i) {
		return i % sx;
	}

	int z(int i) {
		return (i / sx) % sz;
	}

	int y(int i) {
		return i / layer;
	}

	boolean inside(int x, int y, int z) {
		return x >= 0 && y >= 0 && z >= 0 && x < sx && y < sy && z < sz;
	}

	byte at(int x, int y, int z) {
		if (!inside(x, y, z))
			return (y >= sy && x >= 0 && z >= 0 && x < sx && z < sz) ? AIR : SOLID;
		return g[idx(x, y, z)];
	}

	int up(int i, int k) {
		return i + k * layer;
	}

	int column(int i) {
		return z(i) * sx + x(i);
	}

	/** Cells dirt can't go into although they can be walked through (torches, flowers, signs...). */
	java.util.BitSet noFill = new java.util.BitSet();

	void setNoFill(java.util.BitSet b) {
		noFill = b == null ? new java.util.BitSet() : b;
	}

	/** Passable, and dirt can go there (a pillar, a step, a support). */
	boolean fillable(int x, int y, int z) {
		return passable(x, y, z) && !(inside(x, y, z) && noFill.get(idx(x, y, z)));
	}

	boolean passable(int x, int y, int z) {
		byte c = at(x, y, z);
		return c == AIR || c == DOOR || c == WATER || c == LADDER;
	}

	boolean solidFloor(int x, int y, int z) {
		byte c = at(x, y, z);
		return c == SOLID || c == DIRT || c == HALF;
	}

	/** Height of the feet of the bot standing at spot {@code i} (half a block down on a {@link #HALF} block). */
	double feet(int i) {
		return feet(x(i), y(i), z(i));
	}

	double feet(int x, int y, int z) {
		return at(x, y - 1, z) == HALF ? y - 0.5 : y;
	}

	/** Height of the eye of the bot standing at spot {@code i}. */
	double eyeY(int i) {
		return feet(i) + EYE;
	}

	boolean standable(int x, int y, int z) {
		return inside(x, y, z) && passable(x, y, z) && passable(x, y + 1, z) && at(x, y, z) != WATER && (solidFloor(x, y - 1, z) || at(x, y, z) == LADDER);
	}

	boolean standable(int i) {
		return standable(x(i), y(i), z(i));
	}

	boolean seeThrough(int x, int y, int z) {
		byte c = at(x, y, z);
		return c == AIR || c == WATER; // Not past a ladder (the game's aim hits its outline: "can't see it")
	}

	/** True if the bot standing at {@code s} stands on dirt that's still to be removed. */
	boolean onDirt(int s) {
		int u = s - layer;
		return u >= 0 && dirt.get(u);
	}

	// ------------------------------------------------------------------ solve

	Result solve(long maxMillis) {
		long t0 = System.currentTimeMillis();
		boolean timedOut = false;
		int guard = 0;
		if (!standable(bot)) {
			int fix = nearbyStand(bot);
			if (fix >= 0)
				walkTo(fix); // the bot's spot as copied isn't one to stand on (half in a block): start from the nearest
		}
		computeHome();
		prepare();
		if (!escapeNow && !stack.isEmpty()) {
			// The pillars handed over from earlier plans can't be got back onto (in the game the bot came off
			// them another way, or one was left standing): from now on they're ordinary climbing dirt.
			stack.clear();
			ownPillar.clear();
			prepare();
		}
		boolean stranded = !escapeNow;
		if (stranded && placeDown()) {
			prepare();
			stranded = !escapeNow;
		}
		while (dirtCount > 0) {
			if (System.currentTimeMillis() - t0 > maxMillis || ++guard > 60000) {
				timedOut = true;
				break;
			}
			if (idle > MAX_IDLE && focus >= 0 && dirt.get(focus)) {
				// Safety net: moves keep failing to bring the goal block down in the simulation's own terms.
				if (debug)
					System.out.println("  GIVE UP on " + p(focus) + " after " + idle + " moves");
				dirt.clear(focus);
				dirtCount--;
				skipped.add(focus);
				focus = -1;
				idle = 0;
				continue;
			}
			prepare();
			if (breakHere())
				continue;
			if (onDirt(bot)) {
				// Rule 4: on dirt, only go on to ground this dirt gives access to; otherwise ride it down first.
				if (moveForWork(true) || retreat())
					continue;
			}
			if (moveForWork(false) || retreat())
				continue;
			leaveOut();
		}
		for (int i = dirt.nextSetBit(0); i >= 0; i = dirt.nextSetBit(i + 1))
			skipped.add(i);
		int[] sk = skipped.stream().mapToInt(Integer::intValue).toArray();
		return new Result(steps, sk, pillarBlocks, walks, System.currentTimeMillis() - t0, timedOut, stranded);
	}

	/** A spot to stand on next to (or just above/below) {@code i}, for a start position that isn't one; -1 if none. */
	int nearbyStand(int i) {
		for (int r = 0; r <= 2; r++)
			for (int dy = 0; dy <= 2; dy++)
				for (int sgn = 1; sgn >= -1; sgn -= 2)
					for (int dx = -r; dx <= r; dx++)
						for (int dz = -r; dz <= r; dz++) {
							int nx = x(i) + dx, ny = y(i) + dy * sgn, nz = z(i) + dz;
							if (standable(nx, ny, nz))
								return idx(nx, ny, nz);
						}
		return -1;
	}

	/**
	 * (user, 12:10: "why doesnt it walk up the internal staircase"; the house's stair well is a turning staircase,
	 * two wide, each flight under the next, ~2 blocks of air over each step): a stair is a full block in the grid, so each
	 * step up was a jump that needs 3 blocks of air over the step it jumps from, and the planner never had the bot walk up
	 * it: it built 12-14 block dirt pillars from the ground to the roof instead. A bottom stair walked up the way it faces is
	 * two half steps, no jump. Bottom stairs' facing by cell (1 N, 2 E, 3 S, 4 W), or null: unknown.
	 */
	byte[] stairs;
	/** The stair facing a step in each of {@link #DIRS} climbs (+x east, -x west, +z south, -z north). */
	static final byte[] DIR_FACING = { 2, 4, 3, 1 };

	/** The bottom stairs in the area (see {@link #stairs}). */
	void setStairs(byte[] s) {
		stairs = s == null || s.length != n ? null : s.clone();
	}

	/** (x, y, z) is a bottom stair (still there) that a step in direction {@code k} walks up. */
	boolean stairUp(int x, int y, int z, int k) {
		if (stairs == null || !inside(x, y, z))
			return false;
		int i = idx(x, y, z);
		return g[i] == SOLID && stairs[i] == DIR_FACING[k];
	}

	/** Spots no walk may go through (the bot's own spot excepted). */
	void setNoPass(int[] spots) {
		noPass.clear();
		for (int b : spots)
			if (b >= 0 && b < n && b != bot)
				noPass.set(b);
	}

	void prepare() {
		spotsMemo.clear();
		computeGround();
		bfs(bot);
		regionHasHome = false;
		for (int s : standList)
			if (ground.get(s)) {
				regionHasHome = true;
				break;
			}
		escapeNow = regionHasHome || canEscape();
		computeSafe();
		clusters();
	}

	/**
	 * Fills {@link #safe} (backwards from the ground through the walking area, never over a spot on dirt) and, with
	 * pillars standing, {@link #backToTop} (backwards from the last pillar's top).
	 */
	void computeSafe() {
		safe.clear();
		backToTop.clear();
		Map<Integer, List<Integer>> back = new HashMap<>();
		Map<Integer, List<Integer>> backAll = new HashMap<>();
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		for (int c : standList) {
			for (int to : moves(c))
				if (to >= 0 && mainStands.get(to)) {
					backAll.computeIfAbsent(to, k -> new ArrayList<>()).add(c);
					if (!onDirt(c) && !onDirt(to))
						back.computeIfAbsent(to, k -> new ArrayList<>()).add(c);
				}
			if (!onDirt(c) && ground.get(c)) {
				safe.set(c);
				todo.add(c);
			}
		}
		spread(safe, todo, back);
		if (!stack.isEmpty()) {
			int top = up(stack.get(stack.size() - 1)[0], stack.get(stack.size() - 1)[1]);
			if (mainStands.get(top)) {
				backToTop.set(top);
				todo.add(top);
				spread(backToTop, todo, backAll);
			}
		}
	}

	private static void spread(BitSet set, ArrayDeque<Integer> todo, Map<Integer, List<Integer>> back) {
		while (!todo.isEmpty()) {
			int c = todo.poll();
			List<Integer> from = back.get(c);
			if (from == null)
				continue;
			for (int f : from)
				if (!set.get(f)) {
					set.set(f);
					todo.add(f);
				}
		}
	}

	/** Quick test: a walk to, or a pillar from, spot {@code s} can't keep the bot able to get back down. */
	boolean hopeless(int s) {
		return !stack.isEmpty() && !backToTop.get(s);
	}

	// ------------------------------------------------------------------ home ground and escaping

	/**
	 * Home ground: the biggest connected area the bot can walk around in right now without ever standing on dirt
	 * (the open ground around the build, as a rule). Breaking dirt can only join more ground onto it, never cut it
	 * up, so any spot of it stays a safe place to get back to for the whole cleanup. {@link #anchor} is one of its
	 * spots; {@link #computeGround} grows it again from there after every step.
	 */
	void computeHome() {
		BitSet seen = new BitSet();
		int bestSize = 0;
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		for (int i = 0; i < n; i++) {
			if (seen.get(i) || !standable(i) || onDirt(i))
				continue;
			int size = 0;
			seen.set(i);
			todo.add(i);
			while (!todo.isEmpty()) {
				int c = todo.poll();
				size++;
				for (int to : moves(c))
					if (to >= 0 && !seen.get(to) && !onDirt(to)) {
						seen.set(to);
						todo.add(to);
					}
			}
			if (size > bestSize) {
				bestSize = size;
				anchor = i;
			}
		}
		home.clear();
		computeGround();
		home.or(ground);
	}

	/**
	 * The home ground reachable now from the anchor without ever standing on dirt. Breaking dirt can only make this
	 * bigger (it never takes away a floor that isn't dirt), so reaching it means the bot is really back.
	 */
	void computeGround() {
		ground.clear();
		if (anchor < 0 || !standable(anchor))
			return;
		int st = ++stamp;
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		distStamp[anchor] = st;
		todo.add(anchor);
		ground.set(anchor);
		while (!todo.isEmpty()) {
			int c = todo.poll();
			for (int to : moves(c))
				if (to >= 0 && distStamp[to] != st && !onDirt(to)) {
					distStamp[to] = st;
					todo.add(to);
					ground.set(to);
				}
		}
	}

	/**
	 * True if from where the bot stands it can get back to home ground: on foot, or by breaking the dirt under
	 * its feet (safe drops only), also after walking to another dirt-topped spot first. Leaves the grid as it was.
	 */
	boolean canEscape() {
		escapeBudget = 400;
		return escapeStack(bot, stack.size() - 1);
	}

	/** Back onto the top of pillar {@code k}, ride it down, and so on down the stack; then home ground. */
	private boolean escapeStack(int b, int k) {
		if (k < 0)
			return ground.isEmpty() || escapeFrom(b, 0);
		int[] pl = stack.get(k);
		int base = pl[0], h = pl[1], top = up(base, h);
		if (b != top && !reaches(b, top))
			return false;
		for (int i = 0; i < h; i++) {
			g[up(base, i)] = AIR;
			dirt.clear(up(base, i));
		}
		try {
			return standable(base) && escapeStack(base, k - 1);
		} finally {
			for (int i = 0; i < h; i++) {
				g[up(base, i)] = DIRT;
				dirt.set(up(base, i));
			}
		}
	}

	/** True if spot {@code to} can be walked to from {@code from}. */
	boolean reaches(int from, int to) {
		int saveStamp = stamp;
		int st = ++stamp;
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		distStamp[from] = st;
		todo.add(from);
		int seen = 1;
		try {
			while (!todo.isEmpty() && seen < MAX_CELLS) {
				int c = todo.poll();
				if (c == to)
					return true;
				for (int nx : moves(c))
					if (nx >= 0 && distStamp[nx] != st) {
						distStamp[nx] = st;
						todo.add(nx);
						seen++;
					}
			}
			return false;
		} finally {
			stamp = Math.max(stamp, saveStamp);
		}
	}

	/** The top block of the last pillar, or -1. */
	int stackTopBlock() {
		if (stack.isEmpty())
			return -1;
		int[] pl = stack.get(stack.size() - 1);
		return up(pl[0], pl[1] - 1);
	}

	boolean escapeFrom(int b, int depth) { // Package, for BuildSolver
		if (--escapeBudget < 0)
			return false;
		List<Integer> region = new ArrayList<>();
		if (bfsHome(b, region))
			return true;
		int tries = 0;
		for (int c : region) {
			int u = c - layer;
			if (u < 0 || !dirt.get(u) || !safeDrop(u))
				continue;
			boolean same = c == b;
			if (!same && (depth >= 3 || ++tries > 6))
				continue;
			g[u] = AIR;
			dirt.clear(u);
			try {
				int land = landing(c);
				if (land >= 0 && escapeFrom(land, same ? depth : depth + 1))
					return true;
			} finally {
				g[u] = DIRT;
				dirt.set(u);
			}
		}
		return false;
	}

	/** Breadth-first search from {@code start}; true as soon as a home spot (not on dirt) turns up; fills {@code out}. */
	private boolean bfsHome(int start, List<Integer> out) {
		int saveStamp = stamp;
		int st = ++stamp;
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		distStamp[start] = st;
		todo.add(start);
		out.add(start);
		try {
			while (!todo.isEmpty() && out.size() < MAX_CELLS) {
				int c = todo.poll();
				if (ground.get(c))
					return true;
				for (int to : moves(c))
					if (to >= 0 && distStamp[to] != st) {
						distStamp[to] = st;
						todo.add(to);
						out.add(to);
					}
			}
			return false;
		} finally {
			stamp = Math.max(stamp, saveStamp);
		}
	}

	/** Where the bot lands when the block under spot {@code s} is gone (within a safe drop), or -1. */
	int landing(int s) {
		if (at(x(s), y(s), z(s)) == LADDER)
			return s; // holding on to the ladder: no fall
		for (int k = 1; k <= MAX_DROP + 1; k++) {
			int yy = y(s) - k;
			if (yy < 0)
				break;
			if (standable(x(s), yy, z(s)))
				return idx(x(s), yy, z(s));
		}
		return -1;
	}

	/** {@link #canEscape} with the bot at {@code spot} and dirt block {@code d} broken (-1: none). */
	boolean escapesAfter(int spot, int d) {
		if (stack.isEmpty() && (ground.get(spot) || safe.get(spot)) && (d < 0 || d != spot - layer))
			return true; // it can walk home from there without standing on dirt: nothing can strand it
		int saveBot = bot;
		boolean pillarTop = d >= 0 && d == stackTopBlock();
		int[] popped = null;
		try {
			bot = spot;
			if (d >= 0) {
				g[d] = AIR;
				dirt.clear(d);
				if (pillarTop) {
					int[] pl = stack.get(stack.size() - 1);
					pl[1]--;
					if (pl[1] == 0)
						popped = stack.remove(stack.size() - 1);
				}
				if (d == spot - layer) {
					int nb = landing(spot);
					if (nb < 0)
						return false;
					bot = nb;
				}
			}
			return canEscape();
		} finally {
			bot = saveBot;
			if (d >= 0) {
				g[d] = DIRT;
				dirt.set(d);
				if (pillarTop) {
					if (popped != null)
						stack.add(popped);
					stack.get(stack.size() - 1)[1]++;
				}
			}
		}
	}

	// ------------------------------------------------------------------ the steps

	/** Rule 2: the top two layers of each structure, and the plan's own pillar blocks. */
	boolean allowed(int d) {
		if (ownPillar.get(d))
			return true;
		return y(d) >= clusterTop.get(cluster[d]) - 1;
	}

	/** Breaks the best block in sight from where the bot stands (not the one underfoot). */
	/**
	 * (user, 21:37: "it shouldnt break blocks while on ladders, that takes a while and is a waste of time"): off the
	 * ground a block takes five times as long to break, and on a ladder the bot isn't on the ground. A ladder spot costs
	 * LADDER_BREAK_COST more as a place to work from (tryTargets), so one is only chosen when it's clearly the best way to
	 * that dirt, and nothing is broken from a ladder it merely passes or starts on, only from one it chose that way.
	 */
	static final double LADDER_BREAK_COST = 10;
	int ladderSpotChosen = -1;

	boolean breakHere() {
		if (at(x(bot), y(bot), z(bot)) == LADDER && bot != ladderSpotChosen)
			return false;
		int[] under = supportColumn(bot);
		double ex = x(bot) + 0.5, ey = eyeY(bot), ez = z(bot) + 0.5;
		List<Integer> cand = new ArrayList<>();
		int bx = x(bot), by = y(bot), bz = z(bot);
		for (int yy = Math.max(0, by - 5); yy <= Math.min(sy - 1, by + 6); yy++)
			for (int xx = Math.max(0, bx - 5); xx <= Math.min(sx - 1, bx + 5); xx++)
				for (int zz = Math.max(0, bz - 5); zz <= Math.min(sz - 1, bz + 5); zz++) {
					int i = idx(xx, yy, zz);
					if (dirt.get(i) && !contains(under, i) && dist(ex, ey, ez, i) <= REACH)
						cand.add(i);
				}
		cand.sort((a, b) -> {
			if (y(a) != y(b))
				return y(b) - y(a);
			return Double.compare(dist(ex, ey, ez, a), dist(ex, ey, ez, b));
		});
		// Only climbing dirt: the plan's own pillars only come down by being ridden down (rule 4b).
		for (int pass = 0; pass < 1; pass++)
			for (int d : cand) {
				if (ownPillar.get(d) || !allowed(d) || !visible(bot, d))
					continue;
				if (escapeNow && !escapesAfter(bot, d)) {
					if (debug)
						System.out.println("    no break " + p(d) + " from " + p(bot) + ": would strand the bot");
					continue;
				}
				doBreak(d);
				return true;
			}
		return false;
	}

	void doBreak(int d) {
		steps.add(new Step(BREAK, d, bot, 0));
		if (!ownPillar.get(d)) {
			idle = 0;
			if (d == focus)
				focus = -1;
		}
		if (ownPillar.get(d) && d == stackTopBlock()) {
			int[] pl = stack.get(stack.size() - 1);
			if (--pl[1] == 0)
				stack.remove(stack.size() - 1);
		}
		ownPillar.clear(d);
		boolean underFeet = d == bot - layer;
		g[d] = AIR;
		dirt.clear(d);
		dirtCount--;
		if (underFeet) {
			int nb = landing(bot);
			if (nb >= 0)
				bot = nb;
		}
	}

	/**
	 * Rule 4: riding the dirt underfoot down (when nothing else is to be done from up here), or, on ground that
	 * isn't home ground (a roof), walking back to where it can get down (a pillar top).
	 */
	boolean retreat() {
		int[] under = supportColumn(bot);
		if (under.length > 0 && (!ownPillar.get(under[0]) || under[0] == stackTopBlock())) {
			int d = under[0];
			if (safeDrop(d) && visible(bot, d) && (!escapeNow || escapesAfter(bot, d))) {
				if (debug)
					System.out.println("  DOWN " + p(d));
				doBreak(d);
				return true;
			}
		}
		if (!stack.isEmpty()) {
			// Back onto the last pillar, to ride it down.
			int top = up(stack.get(stack.size() - 1)[0], stack.get(stack.size() - 1)[1]);
			if (top != bot && mainStands.get(top)) {
				if (debug)
					System.out.println("  BACK to pillar " + p(top));
				walkTo(top);
				return true;
			}
			return false;
		}
		if (regionHasHome)
			return false;
		for (int r : standList) {
			if (r == bot || blocked.get(r) || !onDirt(r))
				continue;
			int u = r - layer;
			if (safeDrop(u) && (!escapeNow || escapesAfter(r, u))) {
				if (debug)
					System.out.println("  BACK to " + p(r));
				walkTo(r);
				return true;
			}
		}
		return false;
	}

	void walkTo(int s) {
		steps.add(new Step(WALK, -1, s, 0, pathTo(s)));
		walks++;
		bot = s;
	}

	/** The spots from the bot to {@code s} along the last walking-area search (s included), or just {s}. */
	int[] pathTo(int s) {
		if (!mainStands.get(s) || s == bot)
			return new int[] { s };
		List<Integer> rev = new ArrayList<>();
		for (int c = s; c != -1 && c != bot && rev.size() < MAX_CELLS; c = mainParent[c])
			rev.add(c);
		int[] out = new int[rev.size()];
		for (int i = 0; i < out.length; i++)
			out[i] = rev.get(rev.size() - 1 - i);
		return out;
	}

	void putPillar(int base, int h) {
		for (int k = 0; k < h; k++) {
			int b = up(base, k);
			g[b] = DIRT;
			dirt.set(b);
			ownPillar.set(b);
			dirtCount++;
		}
		stack.add(new int[] { base, h });
		steps.add(new Step(PILLAR, -1, base, h));
		pillarBlocks += h;
		bot = up(base, h);
	}

	/** The block the last walk or pillar was for: kept as the goal until it's broken (rule 3). */
	int focus = -1;
	/** Walks and pillars since a climbing-dirt block last came down. */
	int idle = 0;
	static final int MAX_IDLE = 12;

	/**
	 * Rules 3 and 5: the cheapest walk or pillar after which an allowed block can be broken at once; then access
	 * pillars. With {@code elevatedOnly}, only spots and pillar bases the bot couldn't reach without the dirt it
	 * stands on. The block a previous move was for stays the goal until it's broken, so a chain of moves (an
	 * access pillar, then the walk or pillar on the roof) is carried through instead of wandering off.
	 */
	boolean moveForWork(boolean elevatedOnly) {
		BitSet exclude = elevatedOnly ? baseRegion() : null;
		if (focus >= 0 && dirt.get(focus) && allowed(focus)) {
			if (tryTargets(List.of(focus), exclude, false))
				return true;
		}
		focus = -1;
		// Only the climbing dirt is worth a walk or a pillar; the plan's own pillars come down by riding them down
		// (rule 4). Pillar blocks left standing somewhere are only planned for once no climbing dirt is left.
		List<Integer> targets = new ArrayList<>();
		for (int d = dirt.nextSetBit(0); d >= 0; d = dirt.nextSetBit(d + 1))
			if (!ownPillar.get(d) && allowed(d))
				targets.add(d);
		if (targets.isEmpty())
			return false; // only the plan's own pillars are left: they're ridden down (retreat)
		final int bx = x(bot), bz = z(bot);
		targets.sort((a, b) -> Integer.compare(cheb(x(a) - bx, z(a) - bz), cheb(x(b) - bx, z(b) - bz)));
		return tryTargets(targets, exclude, true) || tryTargets(targets, exclude, false) || accessPillar(targets, exclude, false)
				|| accessPillar(targets, exclude, true);
	}

	/** Walk and pillar options for {@code targets}, cheapest first, each played out before it's taken. */
	boolean tryTargets(List<Integer> targets, BitSet exclude, boolean prune) {
		final int bx = x(bot), bz = z(bot);
		// Options: {cost, kind (0 walk, 1 pillar), spot/base, height, target}.
		List<double[]> opts = new ArrayList<>();
		double best = Double.MAX_VALUE;
		for (int t : targets) {
			double lower = Math.max(0, cheb(x(t) - bx, z(t) - bz) - PILLAR_SIDE - 1);
			if (prune && lower > best + 8)
				break; // sorted by distance: nothing further can be cheaper
			for (int s : spots(t)) {
				if (s == bot || blocked.get(s) || (exclude != null && exclude.get(s)) || contains(supportColumn(s), t))
					continue;
				double cost = mainDist[s] + (onDirt(s) ? 4 : 0) + (atDeadlyEdge(s) ? 8 : 0) + (at(x(s), y(s), z(s)) == LADDER ? LADDER_BREAK_COST : 0);
				opts.add(new double[] { cost, 0, s, 0, t });
				if (safe.get(s))
					best = Math.min(best, cost);
			}
			for (double[] pc : pillarOptions(t, standList, null, exclude)) {
				opts.add(new double[] { pc[0], 1, pc[1], pc[2], t });
				if (safe.get((int) pc[1]))
					best = Math.min(best, pc[0]);
			}
		}
		opts.sort((a, b) -> Double.compare(a[0], b[0]));
		int checks = 0;
		for (double[] o : opts) {
			if (hopeless((int) o[2]))
				continue;
			// Spots it can safely walk home from are quick to check; the others need playing out (capped).
			if ((!safe.get((int) o[2]) || !stack.isEmpty()) && ++checks > 40)
				continue;
			int s = (int) o[2], h = (int) o[3], t = (int) o[4];
			if (o[1] == 0) {
				if (escapeNow && !(escapesAfter(s, -1) && escapesAfter(s, t)))
					continue;
				if (debug)
					System.out.println("  WALK " + p(s) + " for " + p(t) + " cost " + o[0]);
				walkTo(s);
				ladderSpotChosen = at(x(s), y(s), z(s)) == LADDER ? s : -1;
				focus = t;
				idle++;
				return true;
			}
			if (!pillarWorks(s, h, t))
				continue;
			if (debug)
				System.out.println("  PILLAR " + h + " at " + p(s) + " for " + p(t) + " cost " + o[0]);
			putPillar(s, h);
			focus = t;
			idle++;
			return true;
		}
		if (debug && !prune)
			System.out.println("    no walk or pillar for " + targets.size() + " targets (" + opts.size() + " options); bot " + p(bot));
		return false;
	}

	/** Puts the pillar up for a moment and checks the block can be broken from its top without stranding the bot. */
	boolean pillarWorks(int s, int h, int t) {
		int saveBot = bot;
		for (int k = 0; k < h; k++) {
			int b = up(s, k);
			g[b] = DIRT;
			dirt.set(b);
		}
		stack.add(new int[] { s, h });
		try {
			bot = up(s, h);
			if (!visible(bot, t) || dist(x(bot) + 0.5, eyeY(bot), z(bot) + 0.5, t) > REACH)
				return false;
			return !escapeNow || escapesAfter(bot, t);
		} finally {
			stack.remove(stack.size() - 1);
			for (int k = 0; k < h; k++) {
				int b = up(s, k);
				g[b] = AIR;
				dirt.clear(b);
			}
			bot = saveBot;
		}
	}

	/**
	 * Pillars that would put the eye in sight and reach of {@code t}: for each spot in {@code stands} within
	 * {@link #PILLAR_SIDE} columns, the shortest pillar that works. Each {cost, base, height}.
	 */
	List<double[]> pillarOptions(int t, int[] stands, Map<Integer, Integer> standDist, BitSet exclude) {
		List<double[]> out = new ArrayList<>();
		Map<Integer, int[]> cols = stands == standList ? byColumn : columnsOf(stands);
		int tx = x(t), tz = z(t), ty = y(t);
		for (int dx = -PILLAR_SIDE; dx <= PILLAR_SIDE; dx++)
			for (int dz = -PILLAR_SIDE; dz <= PILLAR_SIDE; dz++) {
				int cx = tx + dx, cz = tz + dz;
				if (cx < 0 || cz < 0 || cx >= sx || cz >= sz)
					continue;
				int[] list = cols.get(cz * sx + cx);
				if (list == null)
					continue;
				double hd2 = dx * dx + dz * dz;
				if (hd2 > REACH * REACH)
					continue;
				double r = Math.sqrt(REACH * REACH - hd2);
				for (int s : list) {
					// No pillar from a slab: a jump from half a block lower can't get above the first block.
					if (blocked.get(s) || (exclude != null && exclude.get(s)) || g[s] != AIR || at(x(s), y(s) - 1, z(s)) == HALF)
						continue;
					int ys = y(s);
					double mid = ty + 0.5 - ys - EYE; // the height that puts the eye level with the block's centre
					int hMin = Math.max(1, (int) Math.ceil(mid - r));
					int hMax = Math.min(CLIMB_MAX, (int) Math.floor(mid + r));
					if (hMax < hMin)
						continue;
					// The column s .. s+h+1 must be open air (pillar, feet, head).
					int free = 0;
					while (free <= hMax + 1 && ys + free < sy && g[up(s, free)] == AIR && !noFill.get(up(s, free))) // No pillar through a torch
						free++;
					for (int h = hMin; h <= hMax && h + 1 < free; h++) {
						int top = up(s, h);
						if (column(top) == column(t) && y(t) <= y(top) + 1)
							continue;
						if (dist(x(top) + 0.5, eyeY(top), z(top) + 0.5, t) > REACH || !visible(top, t))
							continue;
						int d0 = standDist == null ? mainDist[s] : standDist.getOrDefault(s, 0);
						out.add(new double[] { d0 + PILLAR_COST * h + (onDirt(s) ? 4 : 0), s, h });
						break;
					}
				}
			}
		return out;
	}

	/**
	 * Rule 5, last: a pillar onto ground it can't walk to now (a roof, a ledge) from where a block is in sight, or
	 * from where a second pillar reaches it. Only the first pillar is put up; the rest follows from up there.
	 */
	/**
	 * (user, 19:42: "if it can't reach them, then get to them, and go back down the same way ... removing the dirt
	 * is the most paramount part"; the 19:32 cleanup left 3 dirt blocks "it can't plan a way to", a 3-high stub on a
	 * balcony 4 blocks up, its front beam 3 blocks out from the stub): a landing on ground it can drop back down from to the
	 * ground it walks on was always passed over here ("not new ground, just a way back down: go down and pillar from
	 * there instead"), counting on a pillar from the ground, but from the ground no pillar reaches round the beam and the
	 * balcony's 4-block depth (the column right under the beam is taken, the next one out is 4 from the stub: no height
	 * within reach). With {@code descending}, tried after every other way has failed, such landings count too: up the
	 * access pillar onto the balcony, the stub broken from there, and its own pillar ridden back down (the way up).
	 */
	boolean accessPillar(List<Integer> targets, BitSet exclude, boolean descending) {
		Map<Integer, List<Integer>> regions = new HashMap<>(); // landing spot -> ground reachable from it
		Map<Integer, Map<Integer, Integer>> regionDist = new HashMap<>();
		int evaluations = 0;
		for (int t : targets) {
			if (evaluations > 400)
				break;
			List<double[]> cands = new ArrayList<>(); // {cost, base, h, landing}
			int tx = x(t), tz = z(t);
			for (int s : standList) {
				if (blocked.get(s) || (exclude != null && exclude.get(s)) || g[s] != AIR || hopeless(s) || at(x(s), y(s) - 1, z(s)) == HALF)
					continue;
				if (Math.abs(x(s) - tx) > ACCESS_RANGE || Math.abs(z(s) - tz) > ACCESS_RANGE || y(s) > y(t) + 2)
					continue;
				for (int h = 1; h <= CLIMB_MAX; h++) {
					if (y(s) + h + 1 >= sy || g[up(s, h)] != AIR || g[up(s, h + 1)] != AIR)
						break;
					int top = up(s, h);
					for (int[] dd : DIRS)
						for (int dy = -1; dy <= 1; dy++) {
							int nx = x(top) + dd[0], ny = y(top) + dy, nz = z(top) + dd[1];
							if (!standable(nx, ny, nz))
								continue;
							int nb = idx(nx, ny, nz);
							if (mainStands.get(nb) || blocked.get(nb))
								continue;
							if (dy == 1 && !passable(x(top), y(top) + 2, z(top)))
								continue;
							cands.add(new double[] { mainDist[s] + PILLAR_COST * h, s, h, nb });
						}
				}
			}
			cands.sort((a, b) -> Double.compare(a[0], b[0]));
			for (double[] c : cands) {
				if (++evaluations > 400)
					break;
				int s = (int) c[1], h = (int) c[2], nb = (int) c[3];
				List<Integer> region = regions.get(nb);
				if (region == null) {
					region = bfsList(nb, 6000);
					Map<Integer, Integer> dm = new HashMap<>();
					for (int r : region)
						dm.put(r, dist[r]);
					regions.put(nb, region);
					regionDist.put(nb, dm);
				}
				if (!descending && leadsToGround(region))
					continue; // not new ground, just a way back down: go down and pillar from there instead (first)
				// From the new ground directly.
				for (int r : region) {
					if (mainStands.get(r) || blocked.get(r) || dist(x(r) + 0.5, eyeY(r), z(r) + 0.5, t) > REACH || !visible(r, t) || contains(supportColumn(r), t))
						continue;
					if (accessWorks(s, h, r, t, -1, 0)) {
						if (debug)
							System.out.println("  ACCESS PILLAR " + h + " at " + p(s) + " onto " + p(nb) + " for " + p(t) + (ownPillar.get(t) ? " (own pillar)" : ""));
						putPillar(s, h);
						focus = t;
						idle++;
						return true;
					}
				}
				// From a second pillar on the new ground.
				int[] newStands = region.stream().filter(r -> !mainStands.get(r)).mapToInt(Integer::intValue).toArray();
				if (newStands.length == 0)
					continue;
				List<double[]> second = pillarOptions(t, newStands, regionDist.get(nb), null);
				second.sort((a, b) -> Double.compare(a[0], b[0]));
				int k = 0;
				for (double[] p2 : second) {
					if (++k > 4)
						break;
					if (accessWorks(s, h, -1, t, (int) p2[1], (int) p2[2])) {
						if (debug)
							System.out.println("  ACCESS PILLAR " + h + " at " + p(s) + " onto " + p(nb) + ", then pillar " + (int) p2[2] + " at " + p((int) p2[1]) + " for " + p(t));
						putPillar(s, h);
						focus = t;
						idle++;
						return true;
					}
				}
			}
		}
		return false;
	}

	boolean leadsToGround(List<Integer> region) {
		for (int r : region)
			if (ground.get(r))
				return true;
		return false;
	}

	/** Plays out an access pillar (and a second pillar, if {@code s2} >= 0) and checks {@code t} breaks from the end spot safely. */
	boolean accessWorks(int s, int h, int r, int t, int s2, int h2) {
		int saveBot = bot;
		List<Integer> placed = new ArrayList<>();
		int stackSize = stack.size();
		try {
			stack.add(new int[] { s, h });
			if (s2 >= 0)
				stack.add(new int[] { s2, h2 });
			List<Integer> cells = new ArrayList<>();
			for (int k = 0; k < h; k++)
				cells.add(up(s, k));
			if (s2 >= 0)
				for (int k = 0; k < h2; k++)
					cells.add(up(s2, k));
			for (int b : cells) {
				if (g[b] != AIR)
					return false;
				g[b] = DIRT;
				dirt.set(b);
				placed.add(b);
			}
			int end = s2 >= 0 ? up(s2, h2) : r;
			if (s2 >= 0 && (dist(x(end) + 0.5, eyeY(end), z(end) + 0.5, t) > REACH || !visible(end, t)))
				return false;
			return !escapeNow || escapesAfter(end, t);
		} finally {
			while (stack.size() > stackSize)
				stack.remove(stack.size() - 1);
			for (int b : placed) {
				g[b] = AIR;
				dirt.clear(b);
			}
			bot = saveBot;
		}
	}

	private int placeBudget;

	/**
	 * (test feedback: "it had plenty of ways to get down, and still had dirt in its inventory to work its way
	 * down"): boxed in up on the build (a roof it dropped onto, nothing to break that leads down), it builds its own way
	 * down: from a spot at the edge it puts a dirt block in the open air beside it, 1 to 4 below its feet, against any
	 * block face it can see and reach (a wall below the roof edge, as a rule), and drops onto it (at most 3), again and
	 * again, until it can get back to the ground. Lower steps first. Those blocks are climbing dirt like any other and
	 * come down with the rest of the cleanup (the plan that follows sees them). Searched with a depth and work limit.
	 */
	boolean placeDown() {
		List<Step> plan = new ArrayList<>();
		int saveBot = bot;
		placeBudget = 4000;
		if (descendByPlacing(0, plan)) {
			for (Step st : plan) {
				steps.add(st);
				if (st.kind() == WALK)
					walks++;
			}
			if (debug)
				System.out.println("  BUILT A WAY DOWN: " + plan.size() + " steps, now at " + p(bot));
			return true;
		}
		bot = saveBot;
		return false;
	}

	private boolean descendByPlacing(int depth, List<Step> plan) {
		if (--placeBudget < 0 || depth > 20)
			return false;
		computeGround();
		bfs(bot);
		for (int r : standList)
			if (ground.get(r))
				return true;
		if (canEscape())
			return true;
		List<int[]> cands = new ArrayList<>(); // {drop rank, r, P, landing, walk}
		for (int r : standList) {
			int rx = x(r), ry = y(r), rz = z(r);
			for (int[] dd : DIRS) {
				int nx = rx + dd[0], nz = rz + dd[1];
				if (!inside(nx, ry, nz) || !passable(nx, ry, nz) || !passable(nx, ry + 1, nz) || at(nx, ry, nz) == WATER)
					continue;
				for (int k = 1; k <= MAX_DROP + 1; k++) {
					int py = ry - k;
					if (py < 0 || at(nx, py, nz) != AIR)
						break; // the open column down to the new block
					int P = idx(nx, py, nz);
					if (!canPlaceFrom(r, P))
						continue;
					cands.add(new int[] { k, r, P, idx(nx, py + 1, nz), mainDist[r] });
				}
			}
		}
		// Lowest landing first (fastest down), then the shortest walk.
		cands.sort((a, b) -> a[0] != b[0] ? b[0] - a[0] : a[4] - b[4]);
		int tried = 0;
		for (int[] c : cands) {
			if (++tried > 24)
				break;
			int r = c[1], P = c[2], land = c[3];
			int[] path = pathTo(r);
			g[P] = DIRT;
			dirt.set(P);
			dirtCount++;
			boolean moves = contains(moves(r), land);
			if (moves) {
				int saveBot = bot, size = plan.size();
				if (r != bot)
					plan.add(new Step(WALK, -1, r, 0, path));
				plan.add(new Step(PLACE, P, r, 0));
				plan.add(new Step(WALK, -1, land, 0, new int[] { land }));
				bot = land;
				if (descendByPlacing(depth + 1, plan))
					return true;
				while (plan.size() > size)
					plan.remove(plan.size() - 1);
				bot = saveBot;
				computeGround();
				bfs(bot);
			}
			g[P] = AIR;
			dirt.clear(P);
			dirtCount--;
		}
		return false;
	}

	/**
	 * (replay of the 11:23 "no click from the planned spot" dump: planks at -32 -49 64 between two glass panes,
	 * "108 clicks can give it, 108 in reach, none in sight" in the game, fine in the planner): a fence, wall or glass pane
	 * beside P isn't a face at the edge of P; what a click can use is its thin post in the middle of its block, 0.4-0.45
	 * further in. The ray goes to just in front of the post, so it has to come through P (the ray test still stops at P),
	 * and straight at it: no points off to the side of a post.
	 */
	static final double POST_REACH = 0.93;

	/** True if the bot standing at {@code r} can put a block at {@code P}: against a face it can see and reach. */
	boolean canPlaceFrom(int r, int P) {
		if (P == r || P == up(r, 1))
			return false;
		double ex = x(r) + 0.5, ey = eyeY(r), ez = z(r) + 0.5;
		int[][] six = { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 } };
		for (int[] d : six) {
			int nx = x(P) + d[0], ny = y(P) + d[1], nz = z(P) + d[2];
			byte c = at(nx, ny, nz);
			if (c != SOLID && c != DIRT && c != HALF && c != FENCE)
				continue;
			if (!inside(nx, ny, nz))
				continue;
			if (!frontOf(ex, ey, ez, P, d))
				continue; // The face looks away from the eye
			// A point just inside P next to that face: the ray from the eye must get there through air.
			double k = c == FENCE && d[1] == 0 ? POST_REACH : 0.45; // A fence or pane's face is its thin post
			double tx = x(P) + 0.5 + d[0] * k, ty = y(P) + 0.5 + d[1] * k, tz = z(P) + 0.5 + d[2] * k;
			double dx = tx - ex, dy = ty - ey, dz = tz - ez;
			if (Math.sqrt(dx * dx + dy * dy + dz * dz) > REACH)
				continue;
			if (ray(ex, ey, ez, tx, ty, tz, P))
				return true;
		}
		return false;
	}

	/**
	 * (log watch, fresh world: 39 standing and sideways logs "36 clicks can give it, 36 in reach ... none in sight"
	 * from the planned spot, even after stepping to its middle; reproduced in LogSight: with the log under it in, a
	 * standing log two above the ground "could be placed" from 3-4 blocks away with the eye 0.73 below the face to click):
	 * the face of the block at {@code P + d} that a click on it uses faces back toward P, and it can only be seen from that
	 * side of its plane. The ray test to a point just inside P let long, shallow rays slip into P through its side while
	 * the real click point (on the face) is behind the block below: the game's exact check refused them.
	 */
	boolean frontOf(double ex, double ey, double ez, int P, int[] d) {
		if (d[0] != 0)
			return (ex - (x(P) + (d[0] > 0 ? 1 : 0))) * -d[0] > 0.02;
		if (d[1] != 0)
			return (ey - (y(P) + (d[1] > 0 ? 1 : 0))) * -d[1] > 0.02;
		return (ez - (z(P) + (d[2] > 0 ? 1 : 0))) * -d[2] > 0.02;
	}

	/** Rule 6: the allowed blocks have no way at all: leave them out (they stay in the grid as solid). */
	void leaveOut() {
		List<Integer> out = new ArrayList<>();
		for (int d = dirt.nextSetBit(0); d >= 0; d = dirt.nextSetBit(d + 1))
			if (allowed(d))
				out.add(d);
		if (out.isEmpty())
			for (int d = dirt.nextSetBit(0); d >= 0; d = dirt.nextSetBit(d + 1))
				out.add(d);
		for (int d : out) {
			dirt.clear(d);
			ownPillar.clear(d);
			dirtCount--;
			skipped.add(d);
		}
		if (debug && !out.isEmpty())
			System.out.println("  LEAVE OUT " + out.size() + " blocks (bot " + p(bot) + ", region " + standList.length + ", home in reach " + regionHasHome + ", ground " + ground.cardinality() + " anchor " + p(anchor) + "), e.g. " + p(out.get(0)) + " " + out.stream().map(this::p).toList());
	}

	/**
	 * The ground the bot could walk on from the bottom of the dirt column it stands on, as if that column were gone:
	 * what that dirt does NOT give access to.
	 */
	BitSet baseRegion() {
		int[] under = supportColumn(bot);
		BitSet out = new BitSet();
		if (under.length == 0)
			return out;
		int base = under[under.length - 1];
		for (int u : under)
			g[u] = AIR;
		try {
			if (standable(base))
				for (int r : bfsList(base, MAX_CELLS))
					out.set(r);
		} finally {
			for (int u : under)
				g[u] = DIRT;
		}
		return out;
	}

	// ------------------------------------------------------------------ analysis

	static final int[] EMPTY = new int[0];

	/** Structures (touching climbing dirt, not the plan's own pillars) and the top of each. */
	void clusters() {
		clusterTop.clear();
		int cs = ++stamp;
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		for (int s0 = dirt.nextSetBit(0); s0 >= 0; s0 = dirt.nextSetBit(s0 + 1)) {
			if (clusterStamp[s0] == cs || ownPillar.get(s0))
				continue;
			int c = clusterTop.size();
			int top = y(s0);
			clusterStamp[s0] = cs;
			cluster[s0] = c;
			todo.add(s0);
			while (!todo.isEmpty()) {
				int q = todo.poll();
				top = Math.max(top, y(q));
				int qx = x(q), qy = y(q), qz = z(q);
				for (int dx = -1; dx <= 1; dx++)
					for (int dy = -1; dy <= 1; dy++)
						for (int dz = -1; dz <= 1; dz++) {
							int nx = qx + dx, ny = qy + dy, nz = qz + dz;
							if (!inside(nx, ny, nz))
								continue;
							int ni = idx(nx, ny, nz);
							if (dirt.get(ni) && !ownPillar.get(ni) && clusterStamp[ni] != cs) {
								clusterStamp[ni] = cs;
								cluster[ni] = c;
								todo.add(ni);
							}
						}
			}
			clusterTop.add(top);
		}
	}

	boolean safeDrop(int d) {
		int dx = x(d), dy = y(d), dz = z(d);
		for (int k = 1; k <= MAX_DROP; k++)
			if (solidFloor(dx, dy - k, dz) || at(dx, dy - k, dz) == WATER)
				return true;
		return false;
	}

	/**
	 * True if the spot is next to a drop of more than 3 (open air beside it with nothing to land on within 4
	 * below): a slide off it hurts. Such spots cost more to walk to, so the plan prefers standing away from edges.
	 */
	boolean atDeadlyEdge(int s) {
		int sx0 = x(s), sy0 = y(s), sz0 = z(s);
		for (int[] dd : DIRS) {
			int nx = sx0 + dd[0], nz = sz0 + dd[1];
			if (!passable(nx, sy0, nz) || !passable(nx, sy0 + 1, nz))
				continue;
			boolean floor = false;
			for (int k = 1; k <= MAX_DROP + 1 && !floor; k++)
				if (solidFloor(nx, sy0 - k, nz) || at(nx, sy0 - k, nz) == WATER)
					floor = true;
			if (!floor)
				return true;
		}
		return false;
	}

	/** Spots in the bot's walking area from which {@code d} is in reach and in sight. */
	int[] spots(int d) {
		int[] m = spotsMemo.get(d);
		if (m != null)
			return m;
		List<Integer> out = new ArrayList<>();
		int dx0 = x(d), dz0 = z(d);
		for (int dx = -4; dx <= 4; dx++)
			for (int dz = -4; dz <= 4; dz++) {
				int cx = dx0 + dx, cz = dz0 + dz;
				if (cx < 0 || cz < 0 || cx >= sx || cz >= sz)
					continue;
				int[] list = byColumn.get(cz * sx + cx);
				if (list == null)
					continue;
				for (int s : list)
					if (dist(x(s) + 0.5, eyeY(s), z(s) + 0.5, d) <= REACH && visible(s, d))
						out.add(s);
			}
		int[] r = out.stream().mapToInt(Integer::intValue).toArray();
		spotsMemo.put(d, r);
		return r;
	}

	/** Dirt stacked directly under spot {@code s} (indices, top first). */
	int[] supportColumn(int s) {
		int q = s - layer;
		int count = 0;
		while (q >= 0 && dirt.get(q) && count < 64) {
			count++;
			q -= layer;
		}
		if (count == 0)
			return EMPTY;
		int[] out = new int[count];
		q = s - layer;
		for (int i = 0; i < count; i++, q -= layer)
			out[i] = q;
		return out;
	}

	static boolean contains(int[] a, int v) {
		for (int x : a)
			if (x == v)
				return true;
		return false;
	}

	static int cheb(int a, int b) {
		return Math.max(Math.abs(a), Math.abs(b));
	}

	// ------------------------------------------------------------------ walking

	static final int[][] DIRS = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };

	/** The bot's walking area: fills standList, mainStands, mainDist and byColumn. */
	void bfs(int start) {
		List<Integer> list = bfsList(start, MAX_CELLS);
		standList = list.stream().mapToInt(Integer::intValue).toArray();
		mainStands.clear();
		for (int st : standList) {
			mainStands.set(st);
			mainDist[st] = dist[st];
			mainParent[st] = parent[st];
		}
		byColumn.clear();
		byColumn.putAll(columnsOf(standList));
	}

	Map<Integer, int[]> columnsOf(int[] stands) {
		Map<Integer, List<Integer>> cols = new HashMap<>();
		for (int s : stands)
			cols.computeIfAbsent(column(s), k -> new ArrayList<>()).add(s);
		Map<Integer, int[]> out = new HashMap<>();
		for (Map.Entry<Integer, List<Integer>> e : cols.entrySet())
			out.put(e.getKey(), e.getValue().stream().mapToInt(Integer::intValue).toArray());
		return out;
	}

	/**
	 * The spots reachable in one move from {@code c} (-1 where none): walk on the same level, step or jump up (at most
	 * 1 block higher for the feet, with headroom for the jump), or drop (at most 3). Heights are the real feet
	 * heights, so a bottom slab counts as half a block: from a slab onto a full block one higher (1.5) is no move.
	 */
	int[] moves(int c) {
		int cx = x(c), cy = y(c), cz = z(c);
		double fc = feet(c);
		int[] out = new int[4];
		for (int k = 0; k < 4; k++) {
			int nx = cx + DIRS[k][0], nz = cz + DIRS[k][1];
			int to = -1;
			if (standable(nx, cy, nz) && Math.abs(feet(nx, cy, nz) - fc) <= 1.0001)
				to = idx(nx, cy, nz);
			else if (standable(nx, cy + 1, nz) && feet(nx, cy + 1, nz) - fc <= 1.0001
					&& (feet(nx, cy + 1, nz) - fc <= 0.6 || passable(cx, cy + 2, cz) || stairUp(nx, cy, nz, k))) // Up a stair, no jump
				to = idx(nx, cy + 1, nz);
			else if (inside(nx, cy, nz) && passable(nx, cy, nz) && passable(nx, cy + 1, nz)) {
				for (int d = 1; d <= MAX_DROP + 1; d++) {
					if (standable(nx, cy - d, nz)) {
						if (fc - feet(nx, cy - d, nz) <= MAX_DROP + 0.0001)
							to = idx(nx, cy - d, nz);
						break;
					}
					if (!passable(nx, cy - d, nz))
						break;
				}
			}
			out[k] = to;
		}
		// Up and down a ladder.
		if (at(cx, cy, cz) == LADDER || at(cx, cy - 1, cz) == LADDER) {
			int[] more = new int[out.length + 2];
			System.arraycopy(out, 0, more, 0, out.length);
			more[out.length] = at(cx, cy, cz) == LADDER && standable(cx, cy + 1, cz) && passable(cx, cy + 2, cz) ? idx(cx, cy + 1, cz) : -1;
			more[out.length + 1] = at(cx, cy - 1, cz) == LADDER && standable(cx, cy - 1, cz) ? idx(cx, cy - 1, cz) : -1;
			return more;
		}
		return out;
	}

	/** The spots reachable on foot from {@code start} (start included), with {@code dist} filled for the current stamp. */
	List<Integer> bfsList(int start, int cap) {
		int st = ++stamp;
		List<Integer> out = new ArrayList<>();
		ArrayDeque<Integer> todo = new ArrayDeque<>();
		distStamp[start] = st;
		dist[start] = 0;
		parent[start] = -1;
		todo.add(start);
		out.add(start);
		while (!todo.isEmpty() && out.size() < cap) {
			int c = todo.poll();
			int dc = dist[c];
			for (int to : moves(c))
				if (to >= 0 && distStamp[to] != st && !noPass.get(to)) {
					distStamp[to] = st;
					dist[to] = dc + 1;
					parent[to] = c;
					todo.add(to);
					out.add(to);
				}
		}
		return out;
	}

	// ------------------------------------------------------------------ sight

	/** A ray from the eye at spot {@code s} reaches block {@code d} (centre or the middle of a face turned to the eye). */
	boolean visible(int s, int d) {
		double ex = x(s) + 0.5, ey = eyeY(s), ez = z(s) + 0.5;
		double cx = x(d) + 0.5, cy = y(d) + 0.5, cz = z(d) + 0.5;
		if (ray(ex, ey, ez, cx, cy, cz, d))
			return true;
		if (ex != cx && ray(ex, ey, ez, cx + Math.signum(ex - cx) * 0.45, cy, cz, d))
			return true;
		if (ey != cy && ray(ex, ey, ez, cx, cy + Math.signum(ey - cy) * 0.45, cz, d))
			return true;
		return ez != cz && ray(ex, ey, ez, cx, cy, cz + Math.signum(ez - cz) * 0.45, d);
	}

	/** Voxel walk from the eye towards a point in {@code target}; true if it gets there through see-through blocks. */
	boolean ray(double fx, double fy, double fz, double tx, double ty, double tz, int target) {
		double dx = tx - fx, dy = ty - fy, dz = tz - fz;
		int x = (int) Math.floor(fx), y = (int) Math.floor(fy), z = (int) Math.floor(fz);
		int tX = x(target), tY = y(target), tZ = z(target);
		int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
		double tMaxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? x + 1 - fx : fx - x) / Math.abs(dx);
		double tMaxY = dy == 0 ? Double.MAX_VALUE : (dy > 0 ? y + 1 - fy : fy - y) / Math.abs(dy);
		double tMaxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? z + 1 - fz : fz - z) / Math.abs(dz);
		double tdX = dx == 0 ? Double.MAX_VALUE : 1 / Math.abs(dx), tdY = dy == 0 ? Double.MAX_VALUE : 1 / Math.abs(dy), tdZ = dz == 0 ? Double.MAX_VALUE : 1 / Math.abs(dz);
		for (int i = 0; i < 64; i++) {
			if (x == tX && y == tY && z == tZ)
				return true;
			if (i > 0 && !seeThrough(x, y, z))
				return false;
			if (tMaxX < tMaxY && tMaxX < tMaxZ) {
				if (tMaxX > 1.0001)
					return false;
				x += stepX;
				tMaxX += tdX;
			} else if (tMaxY < tMaxZ) {
				if (tMaxY > 1.0001)
					return false;
				y += stepY;
				tMaxY += tdY;
			} else {
				if (tMaxZ > 1.0001)
					return false;
				z += stepZ;
				tMaxZ += tdZ;
			}
		}
		return false;
	}

	double dist(double ex, double ey, double ez, int d) {
		double ax = x(d) + 0.5 - ex, ay = y(d) + 0.5 - ey, az = z(d) + 0.5 - ez;
		return Math.sqrt(ax * ax + ay * ay + az * az);
	}

	String p(int i) {
		return "(" + x(i) + "," + y(i) + "," + z(i) + ")";
	}

	static double sq(double v) {
		return v * v;
	}
}
