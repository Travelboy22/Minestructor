package net.travelboy.minestructor.bot;
import java.util.*;
public class Stress {
	public static void main(String[] a) {
		int fails = 0, total = 0; long maxMs = 0; int sumSk = 0;
		long from = a.length > 0 ? Long.parseLong(a[0]) : 100, to = a.length > 0 ? from + 1 : 160;
		if (a.length > 0) CleanupSolver.debug = true;
		for (long seed = from; seed < to; seed++) {
			Random r = new Random(seed);
			boolean big = seed % 3 == 0;
			SolverTest.SX = big ? 70 : 60; SolverTest.SY = big ? 50 : 40; SolverTest.SZ = big ? 70 : 60;
			SolverTest.ground();
			int hx0 = 18 + r.nextInt(4), hz0 = 18 + r.nextInt(4), w = 8 + r.nextInt(big ? 20 : 12), d = 8 + r.nextInt(big ? 20 : 12), top = 8 + r.nextInt(big ? 22 : 12);
			SolverTest.house(hx0, hz0, hx0 + w, hz0 + d, top, r.nextBoolean());
			if (r.nextBoolean()) SolverTest.house(hx0 + w + 4, hz0, hx0 + w + 10, hz0 + 8, 8, false);
			int n = 10 + r.nextInt(big ? 60 : 25);
			for (int k = 0; k < n; k++) {
				int x = hx0 - 5 + r.nextInt(w + 10), z = hz0 - 5 + r.nextInt(d + 10);
				int base = 4;
				boolean roof = x >= hx0 - 1 && x <= hx0 + w + 1 && z >= hz0 - 1 && z <= hz0 + d + 1;
				if (roof) base = top + 2;
				int h = 1 + r.nextInt(roof ? 4 : Math.max(2, top));
				SolverTest.pillar(x, z, base, Math.min(SolverTest.SY - 4, base + h - 1));
				if (r.nextInt(3) == 0) for (int t = 1; t <= 1 + r.nextInt(4); t++) SolverTest.set(x + t, Math.min(SolverTest.SY - 4, base + h - 1), z, CleanupSolver.DIRT);
			}
			int start = SolverTest.idx(6, 4, 6);
			if (a.length > 0) System.out.println("house " + hx0 + "," + hz0 + " w " + w + " d " + d + " top " + top);
			byte[] orig = SolverTest.g.clone();
			CleanupSolver s = new CleanupSolver(SolverTest.SX, SolverTest.SY, SolverTest.SZ, SolverTest.g, start, new int[0]);
			CleanupSolver.Result res = s.solve(8000);
			String v = SolverTest.verify(orig, start, res);
			total++;
			maxMs = Math.max(maxMs, res.millis());
			sumSk += res.skipped().length;
			if (!v.startsWith("OK, all") || res.timedOut()) {
				fails++;
				System.out.println("seed " + seed + ": skipped " + res.skipped().length + " " + v + (res.timedOut() ? " TIMEOUT" : "") + " ms " + res.millis());
			}
		}
		System.out.println("total " + total + " fails " + fails + " skipped " + sumSk + " max ms " + maxMs);
	}
}
