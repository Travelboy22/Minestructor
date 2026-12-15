package net.travelboy.minestructor.bot;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Plans a whole build (the regular blocks) up front: which block next, where to stand for it, the climbing pillars it
 * needs, and how it gets back down. Stage 2 of "use the cleanup code to upgrade the builder": the mirror of
 * {@link CleanupSolver} ("remove these blocks safely" becomes "put these blocks safely"), and built on it, so it uses
 * the same map of the area (block codes, half blocks, ladders, doors), the same moves (walk, step up 1, drop at most
 * 3, ladders), the same reach and sight from the crouched eye ({@link #canPlaceFrom}: a face of a block next to the
 * target, in reach, seen through air), the same pillars and the same "can it still get home" test
 * ({@link #canEscape}: on foot, or riding its own pillars back down).
 *
 * <h2>Rules</h2>
 * <ol>
 *   <li><b>Home</b>: the biggest area it can walk around at the start without standing on climbing dirt (the ground
 *       round the build); one of its spots that no target will ever fill is the anchor, and home is grown from it
 *       again after every change. Floors it builds join it.</li>
 *   <li><b>Never stranded</b>: a block goes down, or a walk or pillar happens, only if afterwards the bot can still get
 *       home (on foot, or back onto its last pillar and down it, and so on).</li>
 *   <li><b>Never sealed in</b>: no block goes down that would close the last open side of a gap still to be filled
 *       (that gap could never be reached again).</li>
 *   <li><b>Roughly bottom-up</b>: only blocks at most one layer above the lowest layer that still has a block with
 *       something to stand on (the "frontier") are placed or walked to, so walls rise evenly and every block has
 *       support.</li>
 *   <li><b>From where it stands first</b>: every block of the frontier in reach and in sight from where the bot is goes
 *       down, lowest first, before it moves.</li>
 *   <li><b>Then the cheapest way to the next one</b>: among the nearest frontier blocks, a spot to stand that sees it,
 *       on foot (walking distance, more next to a deadly edge) or on a pillar it builds ({@link #PILLAR_COST} a
 *       block), plus a cost for each layer above the frontier.</li>
 *   <li><b>Pillars come down by riding them down</b>, like a player: before it goes on to a spot it can also get to
 *       from the pillar's foot, when nothing else can be done from up there, and at the end. A pillar stays only while
 *       it's the way back down from somewhere higher (a roof it stepped onto), or when it can't be got back onto;
 *       left-over pillars walled the bot into a corner of a room.</li>
 *   <li><b>Temporary supports</b>: when only blocks with nothing to place against are left in a layer (a stepped roof
 *       whose steps only touch diagonally), a dirt block goes next to each first (below it if it can, else beside or
 *       above), on a spot no target fills and that has something to place against itself; the cleanup takes them
 *       down with the climbing dirt.</li>
 *   <li>Blocks it can't place (no spot, tried three times) are left out ({@link Result#skipped}), for the placer's own
 *       planning or Baritone.</li>
 * </ol>
 * Steps: {@link #WALK} (with the way), {@link #PILLAR}, {@link #BUILD} (block, spot), {@link #SUPPORT} (a dirt block,
 * spot) and {@link #BREAK} (a block of its own pillar under its feet, riding down).
 */
final class BuildSolver extends CleanupSolver {
	static final int BUILD = 4;
	/** A temporary dirt block put down so a block with nothing to place against can go next to it (rule 8). */
	static final int SUPPORT = 5;
	/** Cost of each layer a block is above the frontier, of standing next to a deadly drop, and how many blocks to weigh. */
	static final double LAYER_WEIGHT = 8.0, EDGE_COST = 4.0;
	static final int CANDIDATES = 40, OPTION_TRIES = 30, MAX_TRIES = 3;

	/** Blocks still to place. */
	final BitSet todo = new BitSet();
	/** Every target cell (built or not): a pillar never goes through one that's still empty (left out ones included). */
	final BitSet targetCells = new BitSet();
	/**
	 * The plan started on home ground, so the pillars handed over from earlier plans no longer matter (the
	 * caller forgets them: kept, they piled up plan after plan until the way-home search ran out of budget).
	 */
	boolean startedHome = false;
	/** The build's blocks for later plans (see the constructor). */
	final BitSet later = new BitSet();
	/** The code each target becomes once placed ({@link #SOLID}, {@link #HALF}...). */
	final byte[] want;
	/**
	 * How each target has to be clicked to come out the right way round (0: any way): {@link #LOOK_FACING} bits
	 * 1-4 = the look must point north, east, south or west (stairs face the way the player looks), {@link #LOOK_BOTTOM}
	 * = a bottom half (never the underside of the block above), {@link #LOOK_TOP} = a top half (never the top of the
	 * block below), {@link #LOOK_AXIS} = a log's axis (32 x, 64 y, 96 z: only a face across that axis, as a log lies along
	 * the clicked face's direction). Null when no target has a rule.
	 */
	byte[] look;
	static final int LOOK_FACING = 7, LOOK_BOTTOM = 8, LOOK_TOP = 16, LOOK_AXIS = 96;
	/**
	 * The facing bits are a trapdoor's: clicked onto the side of a block it faces away from that block (the
	 * clicked face's direction, whatever the look), clicked onto the top or bottom of one it faces back at the player
	 * (the look's opposite). Not a stair: nothing to walk up.
	 */
	static final int LOOK_TRAP = 128;

	/** NORTH <-> SOUTH, EAST <-> WEST. */
	static int oppositeDir(int dir) {
		return dir == 0 ? 0 : (dir + 1) % 4 + 1;
	}

	/** The direction of a block offset (x, z), or 0 for an up/down one. */
	static int dirOf(int dx, int dz) {
		return dx > 0 ? EAST : dx < 0 ? WEST : dz > 0 ? SOUTH : dz < 0 ? NORTH : 0;
	}
	static final int NORTH = 1, EAST = 2, SOUTH = 3, WEST = 4;
	int todoCount = 0, built = 0;
	/** How often a block was walked to without going down; at {@link #MAX_TRIES} it's left out. */
	private final Map<Integer, Integer> tries = new HashMap<>();
	/** Blocks that didn't work from here this round (cleared when it moves). */
	private final BitSet badHere = new BitSet();
	/**
	 * Blocks with no way to them right now (no spot, or every spot would strand the bot): they don't hold the frontier
	 * down, and they're tried again after the next block goes down. Still here at the end: left out.
	 */
	private final BitSet deferred = new BitSet();
	private final List<Integer> left = new ArrayList<>();
	/**
	 * (deep dive: the planner left most sections' blocks "for later" in the real game and nothing said why): the
	 * last reason each block was set aside or given up; {@link #reasons} sums them up for the log.
	 */
	final Map<Integer, String> why = new HashMap<>();

	/** How many of the left-out blocks had each reason. */
	Map<String, Integer> reasons(int[] skipped) {
		Map<String, Integer> out = new java.util.TreeMap<>();
		int fy = frontierY();
		for (int t : skipped) {
			String r = why.get(t);
			if (r == null)
				r = !hasSupport(t) ? "nothing to place it against" : fy != Integer.MAX_VALUE && y(t) > fy + 1 ? "waiting for the layer under it" : "never got to it";
			out.merge(r, 1, Integer::sum);
		}
		return out;
	}

	/**
	 * @param targets the cells to fill (grid indices) and {@code codes} what each becomes; cells that aren't empty now
	 *                (a wrong block, climbing dirt) are not this plan's business
	 */
	BuildSolver(int sx, int sy, int sz, byte[] cells, int start, int[] targets, byte[] codes, int[] blockedSpots) {
		this(sx, sy, sz, cells, start, targets, codes, blockedSpots, new int[0]);
	}

	/**
	 * @param later the build's other blocks still to place, not in this plan (it plans a section at a time):
	 *              no pillar goes through one, no temporary support is put next to a block one of them will hold
	 *              later, and the home spot is never one of them
	 */
	BuildSolver(int sx, int sy, int sz, byte[] cells, int start, int[] targets, byte[] codes, int[] blockedSpots, int[] later) {
		super(sx, sy, sz, cells, start, blockedSpots);
		for (int f : later)
			if (f >= 0 && f < n && (g[f] == AIR || g[f] == WATER))
				this.later.set(f);
		want = new byte[n];
		for (int k = 0; k < targets.length; k++) {
			int t = targets[k];
			if (t < 0 || t >= n || codes[k] == AIR)
				continue;
			if ((g[t] == AIR || g[t] == WATER) && !todo.get(t)) {
				todo.set(t);
				targetCells.set(t);
				want[t] = codes[k];
				todoCount++;
			}
		}
	}

	/** How the targets have to be clicked ({@link #look}), in the same order as the constructor's targets. */
	void setLook(int[] targets, byte[] looks) {
		for (int k = 0; k < targets.length && k < looks.length; k++) {
			int t = targets[k];
			if (looks[k] == 0 || t < 0 || t >= n)
				continue;
			if (look == null)
				look = new byte[n];
			look[t] = looks[k];
		}
	}

	/**
	 * (log watch: the 271 stairs and slabs of the roof went to the placer one at a time, which climbed up for each,
	 * placed it and dropped back down; through the planner, the spot it chose often couldn't turn the stair right, so the
	 * placer walked off to another one): a block with a {@link #look} rule is only placed from a spot where a click on a
	 * face it can see makes it come out right: the look's direction (yaw) points the way a stair has to face, and the
	 * click is on the right half (a bottom half never on the underside of the block above, a side face in its lower
	 * half; a top half the other way round). A few points on each face are tried (the placer can aim anywhere on it).
	 */
	@Override
	boolean canPlaceFrom(int r, int P) {
		int need = look == null ? 0 : look[P];
		if (need == 0)
			return super.canPlaceFrom(r, P);
		if (P == r || P == up(r, 1))
			return false;
		if (lookFrom(x(r) + 0.5, eyeY(r), z(r) + 0.5, P, need))
			return true;
		// (roof sim, task 30: on a copy of the real house the stairs were 23% of the blocks but 41% of the placing
		// time and 63% of the dirt, mostly 169 stops that put down a dirt block to place one stair; the look rule was only
		// tried from the exact middle of the spot, and from there a stair's yaw rule often fails for all but one face): the
		// bot may stand up to STAND_OFF off the middle of its spot (its 0.6-wide body still inside its own cell), right under
		// or beside a roof stair, looking the stair's way. Sim: +7.0% blocks/min on the house copies (9 that finished both
		// ways), +4% on 24 random houses; roof dirt 3045 -> 1873. The runner steps there before the click (BuildRunner,
		// crouched step, to the point quickClickFrom finds).
		for (double[] o : STAND_OFFS)
			if (lookFrom(x(r) + 0.5 + o[0], eyeY(r), z(r) + 0.5 + o[1], P, need))
				return true;
		return false;
	}

	/** How far off the middle of its spot the bot may stand to click (its body stays inside the cell). */
	static final double STAND_OFF = 0.19;
	static final double[][] STAND_OFFS = { { STAND_OFF, 0 }, { -STAND_OFF, 0 }, { 0, STAND_OFF }, { 0, -STAND_OFF },
			{ STAND_OFF, STAND_OFF }, { STAND_OFF, -STAND_OFF }, { -STAND_OFF, STAND_OFF }, { -STAND_OFF, -STAND_OFF } };

	/** The look-rule check of {@link #canPlaceFrom} from one eye position. */
	private boolean lookFrom(double ex, double ey, double ez, int P, int need) {
		int facing = need & LOOK_FACING, axis = (need & LOOK_AXIS) >> 5; // axis 1 x, 2 y, 3 z
		boolean bottom = (need & LOOK_BOTTOM) != 0, top = (need & LOOK_TOP) != 0;
		boolean trap = (need & LOOK_TRAP) != 0;
		double[] offs = { 0, -0.35, 0.35 };
		for (int[] d : SIX) {
			if (d[1] == 1 && bottom)
				continue; // the underside of the block above makes a top half
			if (d[1] == -1 && top)
				continue; // the top of the block below makes a bottom half
			if (trap && d[1] == 0 && dirOf(-d[0], -d[2]) != facing)
				continue; // Against a side, a trapdoor faces away from the block it's clicked onto
			if (axis != 0 && (axis == 1 ? d[0] : axis == 2 ? d[1] : d[2]) == 0)
				continue; // a log lies along the direction of the face it's clicked onto
			int nx = x(P) + d[0], ny = y(P) + d[1], nz = z(P) + d[2];
			byte c = at(nx, ny, nz);
			if ((c != SOLID && c != DIRT && c != HALF && c != FENCE) || !inside(nx, ny, nz))
				continue;
			if (!frontOf(ex, ey, ez, P, d))
				continue; // The face looks away from the eye
			boolean post = c == FENCE; // A fence or pane's face is its thin post in the middle of its block
			double k = post && d[1] == 0 ? POST_REACH : 0.45;
			double cx = x(P) + 0.5 + d[0] * k, cy = y(P) + 0.5 + d[1] * k, cz = z(P) + 0.5 + d[2] * k;
			if (d[1] == 0 && (bottom || top))
				cy += bottom ? -0.25 : 0.25; // a side face: the half of it that gives the right half
			for (double a : post ? new double[] { 0 } : offs)
				for (double b : d[1] == 0 || post ? new double[] { 0 } : offs) {
					// along the face: sideways for a side face, both ways for the top or bottom face
					double tx = cx, ty = cy, tz = cz;
					if (d[1] != 0) {
						tx += a;
						tz += b;
					} else if (d[0] != 0)
						tz += a;
					else
						tx += a;
					// A trapdoor against a side ignores the look (checked above); on a top or bottom it faces the player
					int lookNeed = !trap ? facing : d[1] == 0 ? 0 : oppositeDir(facing);
					if (lookNeed != 0) {
						double hx = tx - ex, hz = tz - ez;
						int dir = Math.abs(hx) > Math.abs(hz) + 0.05 ? (hx > 0 ? EAST : WEST) : Math.abs(hz) > Math.abs(hx) + 0.05 ? (hz > 0 ? SOUTH : NORTH) : 0;
						if (dir != lookNeed)
							continue;
					}
					double dx = tx - ex, dy = ty - ey, dz = tz - ez;
					if (Math.sqrt(dx * dx + dy * dy + dz * dz) > REACH)
						continue;
					if (ray(ex, ey, ez, tx, ty, tz, P))
						return true;
				}
		}
		return false;
	}

	// ------------------------------------------------------------------ solve

	Result solveBuild(long maxMillis) {
		return solveBuild(maxMillis, true);
	}

	/**
	 * @param comeHome come back down to home ground at the end (the last section); otherwise it may end up on its
	 *                 pillar or a roof, as long as it can get home from there (the next section's plan starts there,
	 *                 with the pillars it left handed over: {@link #addOwnPillar})
	 */
	Result solveBuild(long maxMillis, boolean comeHome) {
		long t0 = System.currentTimeMillis();
		boolean timedOut = false;
		if (!standable(bot)) {
			int fix = nearbyStand(bot);
			if (fix >= 0) {
				steps.add(new Step(WALK, -1, fix, 0, new int[] { fix }));
				walks++;
				bot = fix;
			}
		}
		computeHome();
		fixAnchor();
		computeGround();
		if (ground.get(bot)) {
			startedHome = true;
			stack.clear();
		}
		int guard = 0, moves = 0, retries = 0;
		Snap beforeDown = null;
		while (todoCount > 0) {
			if (System.currentTimeMillis() - t0 > maxMillis || ++guard > 200_000) {
				timedOut = true;
				break;
			}
			if (beforeDown != null && built > beforeDown.built())
				beforeDown = null; // it came down and then placed more: that descent was worth it
			computeGround();
			bfs(bot);
			if (ground.get(bot) && !stack.isEmpty())
				stack.clear(); // back on home ground: pillars it left are just climbing dirt now (the cleanup's)
			if (placeHere())
				continue;
			badHere.clear();
			if (moveForBuild()) {
				if (++moves > 20_000)
					break;
				continue;
			}
			if (!comeHome && beforeDown == null)
				beforeDown = takeSnap();
			if (comeDown()) {
				deferred.clear();
				continue;
			}
			if (addSupports()) {
				deferred.clear();
				continue;
			}
			if (!deferred.isEmpty() && retries++ < 3) {
				deferred.clear(); // one more look at everything set aside, from where it ended up
				continue;
			}
			break;
		}
		// (measured: nearly every section ended with the bot riding its pillar down and walking home to the ground,
		// because one block it couldn't place from up there sent it down to look again; it placed nothing more, and the next
		// section had to pillar all the way back up): a descent that placed nothing is undone, so the section ends up where
		// the work was and the next one carries on from there. Only if it can still get down from up there (rule 2).
		if (!comeHome && beforeDown != null && built == beforeDown.built()) {
			Snap after = takeSnap();
			restoreSnap(beforeDown);
			if (!safeNow())
				restoreSnap(after);
			else if (debug)
				System.out.println("  undid a descent that placed nothing; staying at " + p(bot));
		}
		// The end: back home (down its pillars, or walking).
		for (int k = 0; k < 200 && comeHome; k++) {
			computeGround();
			bfs(bot);
			if (ground.get(bot) || !comeDown())
				break;
		}
		for (int t = todo.nextSetBit(0); t >= 0; t = todo.nextSetBit(t + 1))
			left.add(t);
		int[] sk = left.stream().mapToInt(Integer::intValue).toArray();
		computeGround();
		return new Result(steps, sk, pillarBlocks, walks, System.currentTimeMillis() - t0, timedOut, !safeNow());
	}

	/** Rule 1: the anchor must be a home spot no target will ever fill (nor the head room over it, nor its floor). */
	void fixAnchor() {
		// The home spot farthest from every target (out in the open, never inside the build's rooms).
		int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		for (int t = todo.nextSetBit(0); t >= 0; t = todo.nextSetBit(t + 1)) {
			x0 = Math.min(x0, x(t));
			x1 = Math.max(x1, x(t));
			z0 = Math.min(z0, z(t));
			z1 = Math.max(z1, z(t));
		}
		if (x0 == Integer.MAX_VALUE)
			return;
		int best = -1, bestD = -1;
		for (int c = home.nextSetBit(0); c >= 0; c = home.nextSetBit(c + 1)) {
			if (!keeps(c))
				continue;
			int dx = Math.max(0, Math.max(x0 - x(c), x(c) - x1)), dz = Math.max(0, Math.max(z0 - z(c), z(c) - z1));
			int d = dx + dz;
			if (d > bestD) {
				bestD = d;
				best = c;
			}
		}
		if (best >= 0) {
			anchor = best;
			computeGround();
		}
	}

	private boolean keeps(int c) {
		return !todo.get(c) && !later.get(c) && (c + layer >= n || (!todo.get(c + layer) && !later.get(c + layer))) && standable(c);
	}

	// ------------------------------------------------------------------ placing

	/**
	 * Home ground for building: the spots reachable from the anchor (never standing on climbing dirt) that can also
	 * walk back to it. The cleanup's home ground is only "reachable from the anchor", which, with the drops a build
	 * makes (into a room whose walls went up, into a pit between walls), counted a spot the bot can drop into but
	 * never get out of as home: on the real house the bot planned itself into a 4-spot hole and stopped there.
	 */
	@Override
	void computeGround() {
		super.computeGround();
		if (ground.isEmpty())
			return;
		// Backwards from the anchor, over the moves between home spots.
		Map<Integer, List<Integer>> back = new HashMap<>();
		for (int c = ground.nextSetBit(0); c >= 0; c = ground.nextSetBit(c + 1))
			for (int to : moves(c))
				if (to >= 0 && ground.get(to))
					back.computeIfAbsent(to, k -> new ArrayList<>()).add(c);
		BitSet ok = new BitSet();
		java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
		ok.set(anchor);
		q.add(anchor);
		while (!q.isEmpty()) {
			List<Integer> from = back.get(q.poll());
			if (from == null)
				continue;
			for (int f : from)
				if (!ok.get(f)) {
					ok.set(f);
					q.add(f);
				}
		}
		ground.and(ok);
	}

	/** Rule 2 check: from where it is now, can the bot get home (with the grid as it is now)? */
	boolean safeNow() {
		computeGround();
		if (ground.get(bot))
			return true;
		escapeBudget = escapeLimit;
		escapeTried.clear();
		return escapeBuild(bot, stack.size() - 1) || stairDownPath(bot) != null;
	}

	// ------------------------------------------------------------------ Dirt steps down

	/** How many spots a search for dirt steps down may look at. */
	static final int DOWN_BUDGET = 600;
	private int downNodes;

	/**
	 * (test feedback: "you don't think it's abysmal that it's only placing 1 or 2 blocks a minute"; measured: up on
	 * the build it placed 8 blocks in 23 s, but nearly every section began by dropping to the ground and building a dirt
	 * pillar 11 to 29 blocks back up): rule 2 (always able to get home) only knew walking home, digging down through its own
	 * dirt, and riding one of its own pillars down. A wall top or a roof edge counted as a trap, so it only ever stood up
	 * high on a fresh pillar from the ground. A player there just builds down: step off to the spot one lower beside them,
	 * with a dirt block put under that spot first if there's nothing there (placed against the wall or the block next to it).
	 * This finds such a way home: ordinary moves that go down, and dirt steps down (never on a build spot), until home
	 * ground. Returns the steps ({dirt cell or -1, spot}) or null; the grid is left as it was.
	 */
	List<int[]> stairDownPath(int b) {
		if (ground.isEmpty())
			return null;
		downNodes = 0;
		List<int[]> path = new ArrayList<>();
		return downSearch(b, new BitSet(), path) ? path : null;
	}

	private boolean downSearch(int c, BitSet seen, List<int[]> path) {
		if (++downNodes > DOWN_BUDGET)
			return false;
		if (ground.get(c))
			return true;
		int[] mv = moves(c);
		for (int m : mv)
			if (m >= 0 && ground.get(m)) {
				path.add(new int[] { -1, m });
				return true;
			}
		seen.set(c);
		int cx = x(c), cy = y(c), cz = z(c);
		for (int m : mv)
			if (m >= 0 && y(m) < cy && !seen.get(m)) {
				path.add(new int[] { -1, m });
				if (downSearch(m, seen, path))
					return true;
				path.remove(path.size() - 1);
			}
		for (int[] d : D4) {
			int nx = cx + d[0], nz = cz + d[1], ny = cy - 1;
			if (!inside(nx, ny - 1, nz) || !inside(nx, cy + 1, nz) || !passable(nx, cy, nz) || !passable(nx, cy + 1, nz) || !passable(nx, ny, nz))
				continue;
			int land = idx(nx, ny, nz), f = idx(nx, ny - 1, nz);
			if (seen.get(land) || blocked.get(land) || solidFloor(nx, ny - 1, nz) || !passable(nx, ny - 1, nz) || buildSpot(f) || at(nx, ny - 1, nz) == LADDER
					|| !hasSupport(f) || !canPlaceFrom(c, f))
				continue;
			g[f] = DIRT;
			dirt.set(f);
			path.add(new int[] { f, land });
			boolean ok;
			try {
				ok = standable(land) && downSearch(land, seen, path);
			} finally {
				g[f] = AIR;
				dirt.clear(f);
			}
			if (ok)
				return true;
			path.remove(path.size() - 1);
		}
		return false;
	}

	/** Goes down the way {@link #stairDownPath} found: a temporary dirt support where needed, then the step. */
	private void commitStairDown(List<int[]> path) {
		for (int[] st : path) {
			if (st[0] >= 0) {
				{ steps.add(new Step(SUPPORT, st[0], bot, 0)); planDirt.set(st[0]); }
				g[st[0]] = DIRT;
				dirt.set(st[0]);
				dirtCount++;
				stepDirt++;
			}
			steps.add(new Step(WALK, -1, st[1], 0, new int[] { st[1] }));
			walks++;
			bot = st[1];
		}
	}

	/** Everything a descent changes, to undo one that placed nothing. */
	private record Snap(byte[] g, BitSet dirt, BitSet ownPillar, int dirtCount, List<int[]> stack, int bot, int steps, int walks, int pillarBlocks, int stepDirt, int idle,
			int focus, int built) {
	}

	private Snap takeSnap() {
		List<int[]> st = new ArrayList<>();
		for (int[] pl : stack)
			st.add(pl.clone());
		return new Snap(g.clone(), (BitSet) dirt.clone(), (BitSet) ownPillar.clone(), dirtCount, st, bot, steps.size(), walks, pillarBlocks, stepDirt, idle, focus, built);
	}

	private void restoreSnap(Snap s) {
		System.arraycopy(s.g(), 0, g, 0, g.length);
		dirt.clear();
		dirt.or(s.dirt());
		ownPillar.clear();
		ownPillar.or(s.ownPillar());
		dirtCount = s.dirtCount();
		stack.clear();
		for (int[] pl : s.stack())
			stack.add(pl.clone());
		bot = s.bot();
		while (steps.size() > s.steps())
			steps.remove(steps.size() - 1);
		walks = s.walks();
		pillarBlocks = s.pillarBlocks();
		stepDirt = s.stepDirt();
		idle = s.idle();
		focus = s.focus();
		computeGround();
	}

	// ------------------------------------------------------------------ Dirt bridges

	/**
	 * (measured on a saved plan from the game: two roof blocks seven columns apart at the same height took an
	 * 11-block pillar, a ride all the way down, and a 16-block pillar): a player up there bridges across, crouched at the
	 * edge, putting a dirt block against the side of the one they stand on and stepping onto it. The spots it can get to
	 * from where it is that way (and down dirt steps), with what each costs ({@link #computeBridge}), become one more kind
	 * of way to a block ({@link #BRIDGE}).
	 */
	static final int BRIDGE = -2;
	static final int BRIDGE_MAX = 12;
	static final double BRIDGE_COST = 4.0; // Was 1.6
	private static final int BRIDGE_NODES = 6000;
	private double[] bCost;
	private int[] bPrev, bFloor, bFloorUsed, bStamp;
	/**
	 * (replayed from the game: the roof edge at -53 -43 0..9 sits on a wall with a lower roof against it outside;
	 * no ground within 3 columns had a free column up, so "no spot to place it from" for all of it): the way can also
	 * climb, like a player: a dirt pillar up onto a lower roof, a walk across it, and another pillar from there. The
	 * height of the pillar that got to each spot (0: none) and the pillar blocks on the way there.
	 */
	private int[] bPillar, bPillarUsed;
	/** The most pillar blocks on one way, and the tallest pillar to stand on that isn't onto a roof. */
	static final int CLIMB_PILLARS = 40, CLIMB_STAND = 6;
	private int bSt = 0;
	private boolean bridgeReady = false;
	private final List<Integer> bridgeCells = new ArrayList<>();
	/**
	 * (review finding): blocks whose bridge or climb didn't hold when committed (a way back through its own pillar,
	 * which is air while searching): not offered again until the bot gets somewhere new, so the same way isn't tried
	 * until the block is given up.
	 */
	private final BitSet noBridge = new BitSet();
	/** The pillar blocks the last committed way put up (taken back if the move is undone). */
	private final List<Integer> bridgePillarCells = new ArrayList<>();

	/** From the bot, every spot reachable on foot, across dirt bridges and down dirt steps (at most {@link #BRIDGE_MAX} dirt). */
	private void computeBridge() {
		if (bCost == null) {
			bCost = new double[n];
			bPrev = new int[n];
			bFloor = new int[n];
			bFloorUsed = new int[n];
			bStamp = new int[n];
			bPillar = new int[n];
			bPillarUsed = new int[n];
		}
		bSt++;
		bridgeReady = true;
		java.util.PriorityQueue<double[]> q = new java.util.PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
		bq = q;
		bStamp[bot] = bSt;
		bCost[bot] = 0;
		bPrev[bot] = -1;
		bFloor[bot] = -1;
		bFloorUsed[bot] = 0;
		bPillar[bot] = 0;
		bPillarUsed[bot] = 0;
		q.add(new double[] { 0, bot });
		int nodes = 0;
		while (!q.isEmpty() && nodes++ < BRIDGE_NODES) {
			double[] top = q.poll();
			int c = (int) top[1];
			if (top[0] > bCost[c])
				continue;
			int cx = x(c), cy = y(c), cz = z(c), fc = bFloor[c], ph = bPillar[c];
			byte oldFloor = fc >= 0 ? g[fc] : AIR; // review finding: put back what was there (water), not air
			if (fc >= 0)
				g[fc] = DIRT; // the dirt it stands on is there by now (its moves, and the faces to place against)
			for (int k = 1; k <= ph; k++)
				g[c - k * layer] = DIRT; // So is the pillar it climbed
			try {
				climbFrom(c);
				for (int m : moves(c))
					if (m >= 0 && Math.abs(x(m) - cx) + Math.abs(z(m) - cz) == 1)
						relaxBridge(c, m, -1, bCost[c] + 1); // Side moves only (no ladders: a chain is walked step by step)
				if (bFloorUsed[c] >= BRIDGE_MAX)
					continue;
				for (int[] d : D4) {
					int nx = cx + d[0], nz = cz + d[1];
					for (int down = 0; down <= 1; down++) {
						int ly = cy - down; // across (same height) or one step down
						if (!inside(nx, ly - 1, nz) || !inside(nx, cy + 1, nz) || !passable(nx, cy, nz) || !passable(nx, cy + 1, nz) || !passable(nx, ly, nz))
							continue;
						int land = idx(nx, ly, nz), f = idx(nx, ly - 1, nz);
						if (blocked.get(land) || solidFloor(nx, ly - 1, nz) || !passable(nx, ly - 1, nz) || buildSpot(f) || at(nx, ly - 1, nz) == LADDER
								|| at(nx, ly, nz) == WATER)
							continue;
						boolean support = hasSupport(f) || (fc >= 0 && Math.abs(x(f) - x(fc)) + Math.abs(y(f) - y(fc)) + Math.abs(z(f) - z(fc)) == 1);
						if (!support || !canPlaceFrom(c, f))
							continue;
						relaxBridge(c, land, f, bCost[c] + 1 + BRIDGE_COST);
					}
				}
			} finally {
				if (fc >= 0)
					g[fc] = oldFloor;
				for (int k = 1; k <= ph; k++)
					g[c - k * layer] = AIR; // a pillar only goes through air (climbFrom)
			}
		}
		bq = null;
	}

	/**
	 * Pillars up from {@code c} (standing there, its own dirt in place): onto a roof next to the pillar's top (any
	 * height), or just to stand on (at most {@link #CLIMB_STAND}) when the way here already climbed or bridged (from the
	 * ground, a plain pillar is the planner's own option). Never from a half block, nor through a block of the
	 * build or a ladder ({@link #columnFree}).
	 */
	private void climbFrom(int c) {
		int cx = x(c), cy = y(c), cz = z(c);
		if (!standable(c) || at(cx, cy - 1, cz) == HALF || at(cx, cy - 1, cz) == WATER || at(cx, cy, cz) == WATER || blocked.get(c))
			return;
		boolean climbed = bFloorUsed[c] > 0 || bPillarUsed[c] > 0;
		if (!columnCellFree(c, 0) || !columnCellFree(c, 1))
			return;
		for (int h = 1; h <= CLIMB_PILLARS - bPillarUsed[c]; h++) {
			// columnFree(c, h), a cell at a time (speed: the whole column was checked again for every height)
			if (!columnCellFree(c, h + 1) || g[up(c, h - 1)] != AIR)
				break; // (review finding: only through air: water or a door would be lost from the map while searching)
			int top = up(c, h);
			if (at(cx, cy + h, cz) == WATER || blocked.get(top))
				break;
			boolean roof = false;
			for (int[] d : D4) {
				int nx = cx + d[0], nz = cz + d[1], ty = cy + h;
				if (inside(nx, ty, nz) && standable(idx(nx, ty, nz)) && !blocked.get(idx(nx, ty, nz))) {
					roof = true;
					break;
				}
			}
			if (!roof && !(climbed && h <= CLIMB_STAND))
				continue;
			if (bStamp[top] == bSt && bCost[top] <= bCost[c] + 1 + h * PILLAR_COST)
				continue;
			bStamp[top] = bSt;
			bCost[top] = bCost[c] + 1 + h * PILLAR_COST;
			bPrev[top] = c;
			bFloor[top] = -1;
			bPillar[top] = h;
			bFloorUsed[top] = bFloorUsed[c];
			bPillarUsed[top] = bPillarUsed[c] + h;
			bridgeQueue(top, bCost[top]);
		}
	}

	private void relaxBridge(int from, int to, int floor, double cost) {
		if (bStamp[to] == bSt && bCost[to] <= cost)
			return;
		bStamp[to] = bSt;
		bCost[to] = cost;
		bPrev[to] = from;
		bFloor[to] = floor;
		bFloorUsed[to] = bFloorUsed[from] + (floor >= 0 ? 1 : 0);
		bPillar[to] = 0;
		bPillarUsed[to] = bPillarUsed[from];
		bridgeQueue(to, cost);
	}

	private java.util.PriorityQueue<double[]> bq;

	private void bridgeQueue(int to, double cost) {
		if (bq != null)
			bq.add(new double[] { cost, to });
	}

	/** Goes to {@code s} the way {@link #computeBridge} found: dirt floors placed as it goes, one step at a time. */
	private boolean commitBridge(int s) {
		List<Integer> chain = new ArrayList<>();
		for (int c = s; c >= 0 && c != bot; c = bPrev[c])
			chain.add(0, c);
		bridgeCells.clear();
		bridgePillarCells.clear();
		for (int c : chain) {
			int f = bFloor[c];
			int h = bPillar[c];
			if (h > 0) {
				// A pillar from where it stands (checked again on the real grid of this moment).
				int base = c - h * layer;
				if (base != bot || !standable(bot) || at(x(bot), y(bot) - 1, z(bot)) == HALF || at(x(bot), y(bot), z(bot)) == WATER || !columnFree(bot, h)
						|| blocked.get(up(bot, h)))
					return false;
				for (int k = 0; k < h; k++)
					if (g[up(bot, k)] != AIR)
						return false;
				putPillar(bot, h);
				for (int k = 0; k < h; k++)
					bridgePillarCells.add(up(base, k));
				continue;
			}
			// Checked again with the real grid of this moment (the floors before it in place): it must be a side step, the
			// dirt placeable from here, and the spot standable once it's down; otherwise the bridge is dropped (undone by the caller).
			if (Math.abs(x(c) - x(bot)) + Math.abs(z(c) - z(bot)) != 1)
				return false;
			if (f >= 0 && (!fillable(x(f), y(f), z(f)) || !hasSupport(f) || !canPlaceFrom(bot, f))) // Fillable
				return false;
			if (f < 0 && !contains(moves(bot), c))
				return false;
			if (f >= 0) {
				{ steps.add(new Step(SUPPORT, f, bot, 0)); planDirt.set(f); }
				g[f] = DIRT;
				dirt.set(f);
				dirtCount++;
				stepDirt++;
				bridgeCells.add(f);
			}
			if (!standable(c) || (f >= 0 && !contains(moves(bot), c)))
				return false;
			int dropped = y(bot) - y(c);
			steps.add(new Step(WALK, -1, c, 0, new int[] { c }));
			walks++;
			bot = c;
			// (simulated on the house as it stands, with interruptions: a way dropped 2 into a closed-in spot to
			// climb out of it with its next steps; stopped right there, the bot couldn't get home): a way was only checked
			// for "can it get home" where it ended. A drop of more than one (it can't climb back up) is checked where it
			// lands; if it couldn't get home from there, the way is dropped. (Forbidding such drops outright cost a third
			// of the fully built random worlds: 50 of 100 against 75.)
			if (dropped > 1 && !safeNow())
				return false;
		}
		return true;
	}

	/** The budget of one "can it get home" search ({@link #safeNow}); tests raise it to check a "can't". */
	int escapeLimit = 400;
	/** (spot, pillars left) already tried by this {@link #escapeBuild} search. */
	private final java.util.HashSet<Long> escapeTried = new java.util.HashSet<>();

	/** Dirt blocks put down for steps down (for the summary and tests). */
	int stepDirt = 0;

	/**
	 * Home from {@code b}: on foot (or down climbing dirt underfoot, {@link #escapeFrom}), or onto one of its pillars
	 * (the latest it can get to) and down it, and on from its foot. Unlike the cleanup, a pillar it can't get back
	 * onto doesn't matter: building, a pillar left standing is just climbing dirt for the cleanup later.
	 */
	private boolean escapeBuild(int b, int k) {
		// (replayed from the house as it stands in the game: one plan took 70 s, all of it here): with many of its
		// pillars standing (climbs), trying every order of getting onto them grew exponentially, each try a search
		// of the area. A spot already tried with the same pillars left is not tried again, and the search has a budget
		// (out of budget counts as "can't", the safe answer).
		if (!escapeTried.add((long) b * 1024 + (k + 1)) && escapeLimit < 100_000)
			return false;
		if (escapeFrom(b, 0))
			return true;
		for (int j = k; j >= 0; j--) {
			int[] pl = stack.get(j);
			int base = pl[0], h = pl[1], top = up(base, h);
			if (escapeBudget-- <= 0)
				return false;
			if (b != top && !reaches(b, top))
				continue;
			for (int i = 0; i < h; i++) {
				g[up(base, i)] = AIR;
				dirt.clear(up(base, i));
			}
			try {
				if (standable(base) && escapeBuild(base, j - 1))
					return true;
			} finally {
				for (int i = 0; i < h; i++) {
					g[up(base, i)] = DIRT;
					dirt.set(up(base, i));
				}
			}
		}
		return false;
	}

	/** Something solid to place against next to {@code t}. */
	boolean hasSupport(int t) {
		int tx = x(t), ty = y(t), tz = z(t);
		int[][] six = { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 } };
		for (int[] d : six) {
			int nx = tx + d[0], ny = ty + d[1], nz = tz + d[2];
			if (!inside(nx, ny, nz) || !ruleFace(t, d))
				continue;
			byte c = at(nx, ny, nz);
			if (c == SOLID || c == DIRT || c == HALF || c == FENCE)
				return true;
		}
		return false;
	}

	/**
	 * (log watch: the roof frame's hanging logs, standing logs with only side neighbours: "No legit way ... no face
	 * around it can give that block at all", 25 times in 10 minutes, and section after section the planner placed nothing
	 * and the placer couldn't either): a block next to {@code t} in direction {@code d} counts as something to place
	 * {@code t} against only if clicking it can make {@code t} come out right (its {@link #look} rule): a log lies along
	 * the clicked face's direction (a standing log needs the block under or over it), a bottom half can't be clicked onto
	 * the underside of the block above, a top half not onto the top of the block below. So a hanging log has nothing to
	 * be placed against, and the temporary supports (rule 8, {@link #addSupports}) put a dirt block under it.
	 */
	private boolean ruleFace(int t, int[] d) {
		int need = look == null ? 0 : look[t];
		if (need == 0)
			return true;
		int axis = (need & LOOK_AXIS) >> 5;
		if (axis != 0 && (axis == 1 ? d[0] : axis == 2 ? d[1] : d[2]) == 0)
			return false;
		if ((need & LOOK_BOTTOM) != 0 && d[1] == 1)
			return false;
		if ((need & LOOK_TOP) != 0 && d[1] == -1)
			return false;
		if ((need & LOOK_TRAP) != 0 && d[1] == 0 && dirOf(-d[0], -d[2]) != (need & LOOK_FACING))
			return false; // A trapdoor faces away from the side it's clicked onto
		return true;
	}

	/** Rule 4: the lowest layer with a block still to place that has something to place against. */
	int frontierY() {
		int best = Integer.MAX_VALUE;
		for (int t = todo.nextSetBit(0); t >= 0; t = todo.nextSetBit(t + 1))
			if (y(t) < best && !deferred.get(t) && hasSupport(t))
				best = y(t);
		return best;
	}

	private static final int[][] SIX = { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 } };

	/**
	 * Rule 3: placing {@code t} would leave a gap still to be filled with no way to it: no open side onto real air (a
	 * spot no target will fill), not even through one more gap still to be filled that has one. (A shaft of gaps one
	 * above the other, like the middle of a solid tower whose ring went up first, can't be reached from its top.)
	 */
	boolean seals(int t) {
		int tx = x(t), ty = y(t), tz = z(t);
		for (int[] d : SIX) {
			int qx = tx + d[0], qy = ty + d[1], qz = tz + d[2];
			if (!inside(qx, qy, qz))
				continue;
			int q = idx(qx, qy, qz);
			if (!todo.get(q) || !passable(qx, qy, qz))
				continue;
			if (!reachableGap(q, t))
				return true;
		}
		return false;
	}

	/** Gap {@code q} keeps a side onto real air, directly or through one more open gap (with {@code t} filled). */
	private boolean reachableGap(int q, int t) {
		int qx = x(q), qy = y(q), qz = z(q);
		for (int[] e : SIX) {
			int ox = qx + e[0], oy = qy + e[1], oz = qz + e[2];
			if (!inside(ox, oy, oz) || !passable(ox, oy, oz))
				continue;
			int o = idx(ox, oy, oz);
			if (o == t)
				continue;
			if (!todo.get(o))
				return true; // real air
			for (int[] f : SIX) {
				int px = ox + f[0], py = oy + f[1], pz = oz + f[2];
				if (!inside(px, py, pz) || !passable(px, py, pz))
					continue;
				int pp = idx(px, py, pz);
				if (pp != t && pp != q && !todo.get(pp))
					return true; // through one more gap
			}
		}
		return false;
	}

	/** Rule 5: every frontier block in reach and sight from here, lowest first. True if any went down. */
	boolean placeHere() {
		boolean any = false;
		int fy = frontierY();
		if (fy == Integer.MAX_VALUE)
			return false;
		for (int guard = 0; guard < 2000; guard++) {
			int bx = x(bot), by = y(bot), bz = z(bot);
			int best = -1;
			double bestScore = Double.MAX_VALUE;
			for (int yy = Math.max(0, by - 4); yy <= Math.min(sy - 1, Math.min(by + 5, fy + 1)); yy++)
				for (int xx = Math.max(0, bx - 5); xx <= Math.min(sx - 1, bx + 5); xx++)
					for (int zz = Math.max(0, bz - 5); zz <= Math.min(sz - 1, bz + 5); zz++) {
						int t = idx(xx, yy, zz);
						if (!todo.get(t) || badHere.get(t) || !passable(xx, yy, zz))
							continue;
						if (!canPlaceFrom(bot, t))
							continue;
						double sc = yy * 1000.0 - supports(t) * 10.0 + Math.abs(xx - bx) + Math.abs(zz - bz);
						if (sc < bestScore) {
							bestScore = sc;
							best = t;
						}
					}
			if (best < 0)
				break;
			if (!tryPlace(best)) {
				why.put(best, seals(best) ? "would seal a gap still to fill" : "placing it would leave no way home");
				if (debug)
					System.out.println("  no place " + p(best) + " from " + p(bot) + (seals(best) ? " (seals a gap)" : " (would strand)"));
				badHere.set(best);
				continue;
			}
			any = true;
			int nfy = frontierY();
			if (nfy == Integer.MAX_VALUE)
				break;
			fy = nfy;
		}
		return any;
	}

	private int supports(int t) {
		int k = 0;
		int tx = x(t), ty = y(t), tz = z(t);
		int[][] six = { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 } };
		for (int[] d : six)
			if (!passable(tx + d[0], ty + d[1], tz + d[2]))
				k++;
		return k;
	}

	/** Puts {@code t} down from where the bot is if rules 2 and 3 allow it. */
	boolean tryPlace(int t) {
		if (seals(t))
			return false;
		byte old = g[t];
		g[t] = want[t];
		boolean stair = look != null && (look[t] & LOOK_BOTTOM) != 0 && (look[t] & LOOK_FACING) != 0 && (look[t] & LOOK_TRAP) == 0; // A bottom stair (not a trapdoor)
		if (stair) {
			if (stairs == null)
				stairs = new byte[n];
			stairs[t] = (byte) (look[t] & LOOK_FACING);
		}
		boolean ok = standable(bot) && safeNow();
		if (!ok) {
			g[t] = old;
			if (stair)
				stairs[t] = 0;
			computeGround();
			return false;
		}
		steps.add(new Step(want[t] == DIRT && supportCells.get(t) ? SUPPORT : BUILD, t, bot, 0));
		if (want[t] == DIRT)
			planDirt.set(t);
		if (want[t] == DIRT) {
			dirt.set(t);
			dirtCount++;
		}
		todo.clear(t);
		todoCount--;
		built++;
		tries.remove(t);
		deferred.clear(); // something changed: the set-aside blocks get another look
		if (want[t] != DIRT)
			pickUpSupports(t);
		return true;
	}

	/**
	 * (user, 12:31: "any dirt that isnt being used as a staircase to get to a working area, and if its near blocks
	 * that are being built, it should really just be removed"; house sim: 577 temporary supports per house, all left for
	 * the end-of-build cleanup, ~2.4 s each there (measured in the game, 12:21), and in the way meanwhile): a temporary
	 * support beside the block just placed comes straight down from the same spot when nothing still to place (in this
	 * plan or a later one) touches it, the bot can see and reach it, isn't standing on it, and can still get home.
	 */
	private void pickUpSupports(int t) {
		for (int[] d : SUPPORT_ORDER) {
			int ux = x(t) + d[0], uy = y(t) + d[1], uz = z(t) + d[2];
			if (!inside(ux, uy, uz))
				continue;
			int u = idx(ux, uy, uz);
			if (!supportCells.get(u) || g[u] != DIRT || u == bot || u == bot - layer || ownPillar.get(u) || at(x(bot), y(bot), z(bot)) == LADDER) // Not from a ladder
				continue;
			if (supportStillNeeded(u))
				continue;
			if (dist(x(bot) + 0.5, eyeY(bot), z(bot) + 0.5, u) > REACH || !visible(bot, u))
				continue;
			g[u] = AIR;
			dirt.clear(u);
			dirtCount--;
			if (!standable(bot) || !safeNow()) {
				g[u] = DIRT;
				dirt.set(u);
				dirtCount++;
				computeGround();
				continue;
			}
			steps.add(new Step(BREAK, u, bot, 0));
			supportsPickedUp++;
		}
	}

	/** Supports taken straight back down in this plan. */
	int supportsPickedUp = 0;

	/** A block still to place (this plan's or a later one's) touches {@code u}: it may need it to be placed against. */
	private boolean supportStillNeeded(int u) {
		for (int[] d : SUPPORT_ORDER) {
			int vx = x(u) + d[0], vy = y(u) + d[1], vz = z(u) + d[2];
			if (!inside(vx, vy, vz))
				continue;
			int v = idx(vx, vy, vz);
			if (todo.get(v) || later.get(v))
				return true;
		}
		return false;
	}

	/** Cells chosen for a temporary dirt support (rule 8). */
	final BitSet supportCells = new BitSet();

	/**
	 * Rule 8: the lowest layer of blocks that have nothing to place against gets a support cell each: next to the block
	 * (below first, then the sides, then above), empty, not a target, not already a support, with something to place
	 * against itself. True if any were added.
	 */
	private static final int[][] SUPPORT_ORDER = { { 0, -1, 0 }, { 1, 0, 0 }, { -1, 0, 0 }, { 0, 0, 1 }, { 0, 0, -1 }, { 0, 1, 0 } };

	/** A support already beside {@code t} (added for a neighbour), or a block of a later section, will do (only on a side its click rule can use). */
	private boolean supportNear(int t) {
		for (int[] d : SUPPORT_ORDER) {
			int ux = x(t) + d[0], uy = y(t) + d[1], uz = z(t) + d[2];
			if (inside(ux, uy, uz) && ruleFace(t, d) && ((supportCells.get(idx(ux, uy, uz)) && todo.get(idx(ux, uy, uz))) || later.get(idx(ux, uy, uz))))
				return true;
		}
		return false;
	}

	boolean addSupports() {
		// (review): the lowest layer is taken over the blocks that actually need a support; one whose only
		// unsupported blocks already have one coming used to stop supports for every layer above.
		int low = Integer.MAX_VALUE;
		for (int t = todo.nextSetBit(0); t >= 0; t = todo.nextSetBit(t + 1))
			if (!supportCells.get(t) && !hasSupport(t) && y(t) < low && !supportNear(t))
				low = y(t);
		if (low == Integer.MAX_VALUE)
			return false;
		int[][] order = SUPPORT_ORDER;
		boolean any = false;
		for (int t = todo.nextSetBit(0); t >= 0; t = todo.nextSetBit(t + 1)) {
			if (supportCells.get(t) || hasSupport(t) || y(t) != low)
				continue;
			if (supportNear(t))
				continue;
			for (int[] d : order) {
				int ux = x(t) + d[0], uy = y(t) + d[1], uz = z(t) + d[2];
				if (!inside(ux, uy, uz) || !fillable(ux, uy, uz) || at(ux, uy, uz) == LADDER || !ruleFace(t, d)) // Fillable
					continue; // Where its click rule can use it (under a standing log, beside a sideways one)
				int u = idx(ux, uy, uz);
				if (targetCells.get(u) || later.get(u) || supportCells.get(u) || !hasSupport(u))
					continue;
				supportCells.set(u);
				targetCells.set(u);
				todo.set(u);
				want[u] = DIRT;
				todoCount++;
				any = true;
				break;
			}
		}
		return any;
	}

	// ------------------------------------------------------------------ moving

	/** A way to a spot for {@code target}: on foot ({@code base} -1), a pillar ({@code dir} -1) or a staircase (dir 0..3). */
	private record Option(int target, int stand, int base, int height, double score, int dir) {
	}

	private static final int[][] D4 = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
	/** Cost of one staircase block (a step or the filler under it; walkable, left for the cleanup). */
	static final double STAIR_COST = 4.0; // Was 1.8
	static final int STAIR_MAX = 8;
	/** The dirt the last staircase put down (to undo it). */
	private final List<Integer> stairCells = new ArrayList<>();

	private boolean buildSpot(int c) {
		return targetCells.get(c) || later.get(c);
	}

	/**
	 * (feature request: "teach it to shift-jump so it can make a staircase out of dirt going up"): a dirt
	 * staircase of {@code h} steps from {@code b} in direction {@code d}, the way a player builds one: crouched at the
	 * edge of the step it's on, a filler block against the side of that step (a rising step only touches the one below
	 * it at a corner, so it has nothing to be placed against without one), the step on top of it, then a jump up onto
	 * it. Every block must be placeable from where the bot stands then (reach, sight, something to place against), never
	 * on a build spot, with head room for each jump. With {@code commit} the steps go into the plan (SUPPORT, SUPPORT,
	 * WALK per step) and the blocks stay; otherwise it's only tried and undone. With {@code t} >= 0 the top must also be
	 * able to place {@code t}. Returns the blocks it takes, or -1 if it can't be built.
	 */
	private int stairs(int b, int d, int h, int t, boolean commit) {
		int dx = D4[d][0], dz = D4[d][1];
		int bx = x(b), by = y(b), bz = z(b);
		List<Integer> placedHere = new ArrayList<>();
		int prev = b, blocks = 0;
		boolean ok = true;
		for (int k = 1; k <= h && ok; k++) {
			int cx = bx + k * dx, cz = bz + k * dz, px = bx + (k - 1) * dx, pz = bz + (k - 1) * dz;
			int ty = by + k - 1;
			if (!inside(cx, by + k + 1, cz) || !inside(px, by + k + 1, pz) || ty < 1) {
				ok = false;
				break;
			}
			int ns = idx(cx, by + k, cz), head = idx(px, by + k + 1, pz);
			if (!passable(px, by + k + 1, pz) || buildSpot(head) || !fillable(cx, by + k, cz) || !passable(cx, by + k + 1, cz) || buildSpot(ns) || buildSpot(ns + layer)
					|| blocked.get(ns)) {
				ok = false;
				break;
			}
			int T = idx(cx, ty, cz);
			if (passable(cx, ty, cz)) {
				if (buildSpot(T) || at(cx, ty, cz) == LADDER) {
					ok = false;
					break;
				}
				if (!hasSupport(T)) {
					int S = idx(cx, ty - 1, cz);
					if (!passable(cx, ty - 1, cz) || buildSpot(S) || at(cx, ty - 1, cz) == LADDER || !canPlaceFrom(prev, S)) {
						ok = false;
						break;
					}
					g[S] = DIRT;
					dirt.set(S);
					dirtCount++;
					placedHere.add(S);
					blocks++;
					if (commit)
						{ steps.add(new Step(SUPPORT, S, prev, 0)); planDirt.set(S); }
				}
				if (!canPlaceFrom(prev, T)) {
					ok = false;
					break;
				}
				g[T] = DIRT;
				dirt.set(T);
				dirtCount++;
				placedHere.add(T);
				blocks++;
				if (commit)
					{ steps.add(new Step(SUPPORT, T, prev, 0)); planDirt.set(T); }
			} else if (!solidFloor(cx, ty, cz)) {
				ok = false;
				break;
			}
			if (!contains(moves(prev), ns)) {
				ok = false;
				break;
			}
			if (commit) {
				steps.add(new Step(WALK, -1, ns, 0, new int[] { ns }));
				walks++;
				bot = ns;
			}
			prev = ns;
		}
		if (ok && t >= 0 && !canPlaceFrom(prev, t))
			ok = false;
		if (commit && ok) {
			stairCells.clear();
			stairCells.addAll(placedHere);
			return blocks;
		}
		for (int c : placedHere) {
			g[c] = AIR;
			dirt.clear(c);
			dirtCount--;
		}
		return ok ? blocks : -1;
	}

	/** Rule 6: the cheapest way to a spot that can place one of the nearest frontier blocks. */
	/** The dirt this plan has put down (temporary supports, bridges, staircase steps and their fillers). */
	final BitSet planDirt = new BitSet();
	/** How many of them came back down before it moved on. */
	int tidied = 0;

	/**
	 * (user, 12:31: "any dirt that isnt being used as a staircase to get to a working area ... should really just be
	 * removed"; 12:38: simulate random houses and find what works): before each move to the next spot, the plan's own dirt
	 * that it can reach and see from where it stands and that nothing still to place touches (this plan's or a later one's)
	 * comes back down, as long as it isn't standing on it and can still get home; the walking reach is worked out again.
	 * Random-house sim (24 houses): about half the dirt left at the end, the cleanup's walking saved.
	 */
	private void tidy() {
		boolean any = false;
		if (at(x(bot), y(bot), z(bot)) == LADDER)
			return; // Nothing broken while hanging on a ladder (5x slower off the ground); it's tidied from the next spot

		for (int c = planDirt.nextSetBit(0); c >= 0; c = planDirt.nextSetBit(c + 1)) {
			if (g[c] != DIRT || c == bot - layer || c == bot || ownPillar.get(c))
				continue;
			if (supportStillNeeded(c))
				continue;
			if (dist(x(bot) + 0.5, eyeY(bot), z(bot) + 0.5, c) > REACH || !visible(bot, c))
				continue;
			g[c] = AIR;
			dirt.clear(c);
			dirtCount--;
			if (!standable(bot) || !safeNow()) {
				g[c] = DIRT;
				dirt.set(c);
				dirtCount++;
				computeGround();
				continue;
			}
			planDirt.clear(c);
			steps.add(new Step(BREAK, c, bot, 0));
			tidied++;
			any = true;
		}
		if (any) {
			computeGround();
			bfs(bot); // the walking reach changed
		}
	}

	boolean moveForBuild() {
		if (BotConfig.tidyDirt)
			tidy();
		int fy = frontierY();
		if (fy == Integer.MAX_VALUE)
			return false;
		// The nearest frontier blocks (and the layer above), by a quick distance.
		List<int[]> cand = new ArrayList<>();
		int bx = x(bot), bz = z(bot);
		for (int t = todo.nextSetBit(0); t >= 0; t = todo.nextSetBit(t + 1)) {
			if (y(t) > fy + 1 || deferred.get(t) || !hasSupport(t) || !passable(x(t), y(t), z(t)))
				continue;
			int d = Math.abs(x(t) - bx) + Math.abs(z(t) - bz) + (int) ((y(t) - fy) * LAYER_WEIGHT);
			cand.add(new int[] { t, d });
		}
		cand.sort((a, b) -> Integer.compare(a[1], b[1]));
		List<Option> opts = new ArrayList<>();
		bridgeReady = false; // Worked out (from here) only once a block needs it, see options()
		covStamp++; // (review): coverage worked out once per spot per move
		for (int i = 0; i < cand.size() && i < CANDIDATES; i++)
			options(cand.get(i)[0], fy, opts);
		if (opts.isEmpty() && cand.size() > CANDIDATES)
			for (int i = CANDIDATES; i < cand.size() && opts.size() < 5; i++)
				options(cand.get(i)[0], fy, opts);
		opts.sort((a, b) -> Double.compare(a.score, b.score));
		int tried = 0;
		for (Option o : opts) {
			if (++tried > OPTION_TRIES)
				break;
			int n = tries.merge(o.target, 1, Integer::sum);
			if (n > MAX_TRIES) {
				giveUp(o.target);
				return true;
			}
			boolean ok = attempt(o);
			if (debug)
				System.out.println("  try " + p(o.target) + (o.base >= 0 ? (o.dir >= 0 ? " stairs " : " pillar ") + o.height + " at " + p(o.base) : " from " + p(o.stand)) + " cost " + o.score
						+ (ok ? " OK" : " would strand"));
			if (ok)
				return true;
		}
		// Up on a pillar or on climbing dirt with nothing to do from here: come down first (rule 7), then look again.
		if ((!stack.isEmpty() || onDirt(bot)) && !ground.get(bot))
			return false;
		// Nothing worked for these: set them aside (they stop holding the frontier down) and look again.
		boolean any = false;
		java.util.Set<Integer> withWay = new java.util.HashSet<>();
		for (Option o : opts)
			withWay.add(o.target);
		for (int i = 0; i < cand.size() && i < CANDIDATES; i++)
			if (!deferred.get(cand.get(i)[0])) {
				deferred.set(cand.get(i)[0]);
				why.put(cand.get(i)[0], withWay.contains(cand.get(i)[0]) ? "every way to it would strand the bot" : "no spot to place it from (on foot, pillar or stairs)");
				any = true;
			}
		for (Option o : opts)
			if (!deferred.get(o.target)) {
				deferred.set(o.target);
				why.put(o.target, "every way to it would strand the bot");
				any = true;
			}
		return any;
	}

	/** The spots (on foot and on pillars) that can place {@code t}, best of each kind. */
	private void options(int t, int fy, List<Option> out) {
		int tx = x(t), ty = y(t), tz = z(t);
		double layerCost = (ty - fy) * LAYER_WEIGHT;
		// On foot.
		int bestWalk = -1;
		double bestWalkCost = Double.MAX_VALUE, bestWalkScore = Double.MAX_VALUE;
		double minWalkCost = Double.MAX_VALUE; // (review): the cheapest walk decides whether pillars/bridges are looked at
		for (int yy = Math.max(0, ty - 5); yy <= Math.min(sy - 1, ty + 2); yy++)
			for (int xx = Math.max(0, tx - 4); xx <= Math.min(sx - 1, tx + 4); xx++)
				for (int zz = Math.max(0, tz - 4); zz <= Math.min(sz - 1, tz + 4); zz++) {
					int s = idx(xx, yy, zz);
					if (!mainStands.get(s) || blocked.get(s) || !canPlaceFrom(s, t))
						continue;
					double c = mainDist[s] + (atDeadlyEdge(s) ? EDGE_COST : 0);
					// (step log from the game: on a roof it walked one step per stair, "walk, place, walk, place";
					// a step costs about as much time as placing a block): a spot it can place more blocks from (now)
					// counts as nearer, so it stands where one stop does several.
					double score = c;
					minWalkCost = Math.min(minWalkCost, c);
					if (COVER_BONUS > 0 && c < bestWalkScore + COVER_BONUS * 8)
						score -= COVER_BONUS * coverage(s, t, fy);
					if (score < bestWalkScore) {
						bestWalkScore = score;
						bestWalkCost = c;
						bestWalk = s;
					}
				}
		if (bestWalk >= 0)
			out.add(new Option(t, bestWalk, -1, 0, bestWalkScore + layerCost, -1)); // With its coverage
		// On a pillar (only worth it if walking doesn't do, or is far).
		if (bestWalk >= 0 && minWalkCost <= 6)
			return;
		int bestBase = -1, bestH = 0;
		double bestPillarCost = Double.MAX_VALUE;
		for (int xx = Math.max(0, tx - 3); xx <= Math.min(sx - 1, tx + 3); xx++)
			for (int zz = Math.max(0, tz - 3); zz <= Math.min(sz - 1, tz + 3); zz++) {
				int[] col = byColumn.get(zz * sx + xx);
				if (col == null)
					continue;
				for (int b : col) {
					// On dirt only to build on from the top of its own last pillar (making it taller).
					// (test feedback: "it tried jumping and placing a dirt underneath itself while on a half slab, when
					// it should know it can't do that"): never from a half block: a jump from a slab doesn't lift the feet out
					// of their own block, so there's no room to put dirt under them (the cleanup already knew).
					if (y(b) > ty || blocked.get(b) || (onDirt(b) && b != bot) || at(x(b), y(b) - 1, z(b)) == HALF)
						continue;
					int hMin = Math.max(1, ty - y(b) - 3), hMax = Math.min(CLIMB_MAX, ty - y(b) + 1);
					for (int h = hMin; h <= hMax; h++) {
						if (!columnFree(b, h))
							break;
						int top = up(b, h);
						if (!canPlaceFrom(top, t))
							continue;
						double c = mainDist[b] + h * PILLAR_COST;
						if (c < bestPillarCost) {
							bestPillarCost = c;
							bestBase = b;
							bestH = h;
						}
						break; // the lowest pillar that works from this base
					}
				}
			}
		if (bestBase >= 0)
			out.add(new Option(t, up(bestBase, bestH), bestBase, bestH, bestPillarCost + layerCost, -1));
		// On a dirt staircase (a real way up and down, and it comes in from the side: under eaves, where a
		// pillar's column is blocked).
		int sBase = -1, sDir = -1, sH = 0;
		double sCost = Double.MAX_VALUE;
		for (int d = 0; d < 4; d++)
			for (int h = 1; h <= STAIR_MAX; h++)
				for (int ox = -2; ox <= 2; ox++)
					for (int oz = -2; oz <= 2; oz++) {
						int topX = tx + ox, topZ = tz + oz, baseX = topX - h * D4[d][0], baseZ = topZ - h * D4[d][1];
						if (baseX < 0 || baseZ < 0 || baseX >= sx || baseZ >= sz)
							continue;
						int[] col = byColumn.get(baseZ * sx + baseX);
						if (col == null)
							continue;
						for (int b : col) {
							int topY = y(b) + h;
							if (topY < ty - 3 || topY > ty + 1 || blocked.get(b) || (onDirt(b) && b != bot) || topY + 1 >= sy || at(x(b), y(b) - 1, z(b)) == HALF)
								continue; // A staircase's first step from a slab would be a 1.5-block jump
							double base = mainDist[b] + (2 * h - 1) * STAIR_COST * 0.5; // a rough lower bound before trying it
							if (base >= sCost)
								continue;
							if (!canPlaceFrom(idx(topX, topY, topZ), t))
								continue;
							int blocks = stairs(b, d, h, t, false);
							if (blocks < 0)
								continue;
							double c = mainDist[b] + blocks * STAIR_COST;
							if (c < sCost) {
								sCost = c;
								sBase = b;
								sDir = d;
								sH = h;
							}
						}
					}
		if (sBase >= 0)
			out.add(new Option(t, idx(x(sBase) + sH * D4[sDir][0], y(sBase) + sH, z(sBase) + sH * D4[sDir][1]), sBase, sH, sCost + layerCost, sDir));
		// Across on a dirt bridge (or down dirt steps) from where it is, when walking doesn't reach.
		if ((bestWalk < 0 || minWalkCost > 6) && !noBridge.get(t)) {
			if (!bridgeReady)
				computeBridge(); // (speed: the search with climbing took up to a second, for every move, when most
			// moves are a short walk; now only when a block has no short walk)
			int bestB = -1;
			double bestBCost = Double.MAX_VALUE;
			for (int yy = Math.max(0, ty - 5); yy <= Math.min(sy - 1, ty + 2); yy++)
				for (int xx = Math.max(0, tx - 4); xx <= Math.min(sx - 1, tx + 4); xx++)
					for (int zz = Math.max(0, tz - 4); zz <= Math.min(sz - 1, tz + 4); zz++) {
						int s = idx(xx, yy, zz);
						if (bStamp[s] != bSt || (bFloorUsed[s] == 0 && bPillarUsed[s] == 0) || s == bot || bCost[s] >= bestBCost || !canPlaceFrom(s, t))
							continue;
						bestBCost = bCost[s];
						bestB = s;
					}
			if (bestB >= 0)
				out.add(new Option(t, bestB, -1, 0, bestBCost + layerCost, BRIDGE));
		}
	}

	/** One cell of {@link #columnFree}: {@code k} above {@code b}. */
	private boolean columnCellFree(int b, int k) {
		int yy = y(b) + k;
		if (yy >= sy)
			return false;
		int c = up(b, k);
		return fillable(x(b), yy, z(b)) && at(x(b), yy, z(b)) != LADDER && !targetCells.get(c) && !later.get(c); // Fillable
	}

	/** How much nearer a spot counts for each other block it can place from there (tests change it). */
	static double COVER_BONUS = 3.0; // Was 1.5

	/** (review): per-spot coverage cache, valid for one {@link #moveForBuild} (nothing it reads changes in one). */
	private int[] covCache, covAt;
	private int covStamp = 1;

	/** The other blocks still to place, allowed now (frontier), that {@code s} can place (at most 8). */
	private int coverage(int s, int t, int fy) {
		if (covCache == null) {
			covCache = new int[sx * sy * sz];
			covAt = new int[sx * sy * sz];
		}
		if (covAt[s] != covStamp) {
			covCache[s] = coverageAll(s, fy);
			covAt[s] = covStamp;
		}
		int all = covCache[s];
		if (all >= 9)
			return 8; // stopped early: with or without t it's 8 or more
		// Every cell was looked at, so t was counted exactly when it passes the same test.
		int sx0 = x(s), sy0 = y(s), sz0 = z(s);
		boolean inWin = Math.abs(x(t) - sx0) <= 4 && Math.abs(z(t) - sz0) <= 4 && y(t) >= sy0 - 4 && y(t) <= Math.min(sy0 + 5, fy + 1);
		if (inWin && todo.get(t) && !deferred.get(t) && hasSupport(t) && canPlaceFrom(s, t))
			all--;
		return Math.min(8, all);
	}

	/** All the blocks still to place, allowed now, that {@code s} can place (stops at 9). */
	private int coverageAll(int s, int fy) {
		int n = 0;
		int sx0 = x(s), sy0 = y(s), sz0 = z(s);
		for (int yy = Math.max(0, sy0 - 4); yy <= Math.min(this.sy - 1, Math.min(sy0 + 5, fy + 1)); yy++)
			for (int xx = Math.max(0, sx0 - 4); xx <= Math.min(this.sx - 1, sx0 + 4); xx++)
				for (int zz = Math.max(0, sz0 - 4); zz <= Math.min(this.sz - 1, sz0 + 4); zz++) {
					int c = idx(xx, yy, zz);
					if (!todo.get(c) || deferred.get(c) || !hasSupport(c) || !canPlaceFrom(s, c))
						continue;
					if (++n >= 9)
						return n;
				}
		return n;
	}

	/** The column at {@code b} is free for a pillar of {@code h} (and head room on top), and no target is in it. */
	private boolean columnFree(int b, int h) {
		for (int k = 0; k <= h + 1; k++) {
			int yy = y(b) + k;
			if (yy >= sy)
				return false;
			int c = up(b, k);
			if (!fillable(x(b), yy, z(b)) || at(x(b), yy, z(b)) == LADDER || targetCells.get(c) || later.get(c))
				return false;
		}
		return true;
	}

	/** Carries out a move in the plan if the bot can still get home afterwards (rule 2); else undoes it. */
	private boolean attempt(Option o) {
		// Rule 7: on top of its last pillar, and the next spot can be got to from the pillar's foot: ride it down first.
		int[] ridden = null;
		int rideSteps = steps.size(), rideBot = bot;
		if (!stack.isEmpty() && o.dir != BRIDGE) { // A bridge's way starts from where the bot is now
			int[] pl = stack.get(stack.size() - 1);
			int base = pl[0], h = pl[1];
			if (bot == up(base, h) && h > 0) {
				for (int k = 0; k < h; k++) {
					g[up(base, k)] = AIR;
					dirt.clear(up(base, k));
				}
				bfs(base);
				int dest = o.base >= 0 ? o.base : o.stand;
				boolean fromFoot = mainStands.get(dest) && standable(base);
				for (int k = 0; k < h; k++) {
					g[up(base, k)] = DIRT;
					dirt.set(up(base, k));
				}
				if (fromFoot) {
					ridden = new int[] { base, h };
					while (!stack.isEmpty() && stack.get(stack.size() - 1) == pl && bot == up(base, pl[1]) && pl[1] > 0)
						doBreak(bot - layer);
					if (!stack.isEmpty() && stack.get(stack.size() - 1) == pl)
						stack.remove(stack.size() - 1);
				}
				bfs(bot);
			}
		}
		int saveSteps = steps.size(), saveBot = bot, saveWalks = walks, savePillarBlocks = pillarBlocks, saveStack = stack.size();
		if (o.base < 0 && o.dir == BRIDGE) {
			if (!commitBridge(o.stand)) {
				noBridge.set(o.target);
				o = new Option(o.target, o.stand, o.base, -1, o.score, o.dir); // undo below
			}
		} else if (o.base < 0) {
			if (o.stand == bot)
				return false;
			walkTo(o.stand);
		} else {
			if (o.base != bot)
				walkTo(o.base);
			// Safe at the pillar's foot too, not only on top: stopped in between (night, a fight, eating), it must
			// still be able to get home. (A pillar's foot in a one-block pocket was "safe" only once the pillar stood.)
			if (!safeNow())
				o = new Option(o.target, o.stand, o.base, -1, o.score, o.dir); // undo below, nothing built
			else if (o.dir < 0)
				putPillar(o.base, o.height);
			else if (stairs(o.base, o.dir, o.height, -1, true) < 0)
				o = new Option(o.target, o.stand, o.base, -1, o.score, o.dir); // (can't happen: it was tried)
		}
		if (o.height >= 0 && safeNow()) {
			deferred.clear(); // from a new spot, the set-aside blocks get another look
			noBridge.clear();
			return true;
		}
		// Undo.
		if (o.dir == BRIDGE) {
			for (int c : bridgeCells) {
				g[c] = AIR;
				dirt.clear(c);
				dirtCount--;
				stepDirt--;
			}
			bridgeCells.clear();
			for (int c : bridgePillarCells) {
				g[c] = AIR;
				dirt.clear(c);
				ownPillar.clear(c);
				dirtCount--;
			}
			bridgePillarCells.clear();
			while (stack.size() > saveStack)
				stack.remove(stack.size() - 1);
		} else if (o.base >= 0 && o.height > 0 && o.dir >= 0) {
			for (int c : stairCells) {
				g[c] = AIR;
				dirt.clear(c);
				dirtCount--;
			}
			stairCells.clear();
		} else if (o.base >= 0 && o.height > 0) {
			for (int k = 0; k < o.height; k++) {
				int c = up(o.base, k);
				g[c] = AIR;
				dirt.clear(c);
				ownPillar.clear(c);
				dirtCount--;
			}
			while (stack.size() > saveStack)
				stack.remove(stack.size() - 1);
		}
		while (steps.size() > saveSteps)
			steps.remove(steps.size() - 1);
		bot = saveBot;
		walks = saveWalks;
		pillarBlocks = savePillarBlocks;
		if (ridden != null) {
			// Put the ridden pillar back as it was (the move after it didn't work out).
			int base = ridden[0], h = ridden[1];
			for (int k = 0; k < h; k++) {
				int c = up(base, k);
				g[c] = DIRT;
				dirt.set(c);
				ownPillar.set(c);
				dirtCount++;
			}
			stack.add(new int[] { base, h });
			while (steps.size() > rideSteps)
				steps.remove(steps.size() - 1);
			bot = rideBot;
		}
		computeGround();
		bfs(bot);
		return false;
	}

	private void giveUp(int t) {
		why.put(t, "tried " + MAX_TRIES + " ways, none worked"); // The last reason
		todo.clear(t);
		todoCount--;
		left.add(t);
		tries.remove(t);
	}

	/**
	 * Rule 7: down one of its pillars: the latest it can walk onto whose foot leads home (on foot or down another of its
	 * pillars), riding it down; with none standing and off home ground, walking to the nearest home spot. Never drops
	 * a pillar it may still need (riding the wrong one once left the bot in a room whose door its own pillar blocked).
	 * True if it did something.
	 */
	boolean comeDown() {
		for (int j = stack.size() - 1; j >= 0; j--) {
			int[] pl = stack.get(j);
			int base = pl[0], h = pl[1], top = up(base, h);
			if (h <= 0 || (bot != top && !mainStands.get(top)))
				continue;
			// Does its foot lead home, with this pillar gone?
			for (int k = 0; k < h; k++) {
				g[up(base, k)] = AIR;
				dirt.clear(up(base, k));
			}
			stack.remove(j);
			int saveBot = bot;
			bot = base;
			boolean ok = standable(base) && safeNow();
			bot = saveBot;
			stack.add(j, pl);
			for (int k = 0; k < h; k++) {
				g[up(base, k)] = DIRT;
				dirt.set(up(base, k));
			}
			if (!ok)
				continue;
			if (debug)
				System.out.println("  comeDown: ride pillar at " + p(base) + " h " + h);
			if (bot != top)
				walkTo(top);
			// Ride it down (doBreak only knows the last pillar of the stack: move this one there first).
			stack.remove(j);
			stack.add(pl);
			while (!stack.isEmpty() && stack.get(stack.size() - 1) == pl && bot == up(base, pl[1]) && pl[1] > 0)
				doBreak(bot - layer);
			if (!stack.isEmpty() && stack.get(stack.size() - 1) == pl)
				stack.remove(stack.size() - 1);
			return true;
		}
		if (ground.get(bot))
			return false;
		int best = -1;
		for (int s : standList)
			if (ground.get(s) && (best < 0 || mainDist[s] < mainDist[best]))
				best = s;
		if (best >= 0) {
			if (debug)
				System.out.println("  comeDown: walk home to " + p(best));
			walkTo(best);
			return true;
		}
		// No walk home: down through its own dirt (a temporary support, climbing dirt) under a spot it can walk to,
		// where breaking it lands it (a drop of at most 3) somewhere that leads home.
		int dig = -1;
		for (int c : standList) {
			int u = c - layer;
			if (u < 0 || !dirt.get(u) || !safeDrop(u) || (dig >= 0 && mainDist[c] >= mainDist[dig]))
				continue;
			g[u] = AIR;
			dirt.clear(u);
			int land = landing(c);
			int saveBot = bot;
			boolean ok = false;
			if (land >= 0) {
				bot = land;
				ok = safeNow();
				bot = saveBot;
			}
			g[u] = DIRT;
			dirt.set(u);
			if (ok)
				dig = c;
		}
		if (dig < 0) {
			// Build its way down with dirt steps, like a player off a wall top or a roof edge.
			List<int[]> down = stairDownPath(bot);
			if (down == null || down.isEmpty())
				return false;
			if (debug)
				System.out.println("  comeDown: dirt steps down, " + down.size() + " steps");
			commitStairDown(down);
			return true;
		}
		if (dig != bot)
			walkTo(dig);
		doBreak(bot - layer);
		return true;
	}
}
