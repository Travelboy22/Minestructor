package net.travelboy.minestructor.bot;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Replays a plan saved by the game ({@code logs/minestructor-plans/*.bin.gz}, format "MSB2", see
 * BuildRunner.dump; or "MSB3" with the click rules) exactly as BuildRunner.plan ran it, and prints the result and why each block was left out.
 * Usage: java Replay file [debug]
 */
public class Replay {
	public static void main(String[] a) throws Exception {
		if (a.length > 1 && a[1].equals("debug"))
			CleanupSolver.debug = true;
		InputStream raw = new FileInputStream(a[0]);
		if (a[0].endsWith(".gz"))
			raw = new GZIPInputStream(raw);
		DataInputStream in = new DataInputStream(new BufferedInputStream(raw));
		byte[] m = new byte[4];
		in.readFully(m);
		String fmt = new String(m);
		if (!fmt.equals("MSB2") && !fmt.equals("MSB3"))
			throw new IllegalArgumentException("not an MSB2/MSB3 file");
		boolean rules = fmt.equals("MSB3"); // A click rule byte after each target's code
		int sx = in.readInt(), sy = in.readInt(), sz = in.readInt(), x0 = in.readInt(), y0 = in.readInt(), z0 = in.readInt();
		int start = idx(in, sx, sz, x0, y0, z0);
		int nt = in.readInt();
		int[] targets = new int[nt];
		byte[] codes = new byte[nt], looks = new byte[nt];
		for (int i = 0; i < nt; i++) {
			targets[i] = idx(in, sx, sz, x0, y0, z0);
			codes[i] = in.readByte();
			if (rules)
				looks[i] = in.readByte();
		}
		byte[] cells = new byte[sx * sy * sz];
		in.readFully(cells);
		int[] blocked = new int[in.readInt()];
		for (int i = 0; i < blocked.length; i++)
			blocked[i] = idx(in, sx, sz, x0, y0, z0);
		int[] later = new int[in.readInt()];
		for (int i = 0; i < later.length; i++)
			later[i] = idx(in, sx, sz, x0, y0, z0);
		int np = in.readInt();
		List<int[]> pillars = new ArrayList<>();
		for (int i = 0; i < np; i++)
			pillars.add(new int[] { idx(in, sx, sz, x0, y0, z0), in.readInt() });
		boolean home = in.readByte() != 0;
		String summary = in.readUTF();
		System.out.println("In the game: " + summary);
		System.out.println("Box " + sx + "x" + sy + "x" + sz + " at " + x0 + " " + y0 + " " + z0 + ", start " + world(start, sx, sz, x0, y0, z0) + ", " + nt + " targets, "
				+ blocked.length + " blocked, " + later.length + " later, " + np + " pillars, come home " + home);
		BuildSolver s = new BuildSolver(sx, sy, sz, cells.clone(), start, targets, codes, blocked, later);
		s.setLook(targets, looks);
		for (int[] pl : pillars)
			s.addOwnPillar(pl[0], pl[1]);
		int total = s.todoCount;
		CleanupSolver.Result r = s.solveBuild(8000, home);
		int builds = 0;
		for (CleanupSolver.Step st : r.steps())
			if (st.kind() == BuildSolver.BUILD)
				builds++;
		int lowest = Integer.MAX_VALUE;
		int cur = start;
		for (CleanupSolver.Step st : r.steps())
			lowest = Math.min(lowest, st.stand() >= 0 ? st.stand() / (sx * sz) : Integer.MAX_VALUE);
		System.out.println("Replayed: " + builds + " of " + total + " planned, " + r.skipped().length + " left " + s.reasons(r.skipped()) + ", " + r.millis() + " ms | walks " + r.walks()
				+ " pillarBlocks " + r.pillarBlocks() + " stepDirt " + stepDirt(s) + " | start y " + (y0 + start / (sx * sz)) + ", lowest stand y " + (y0 + lowest));
		if (a.length < 3)
			for (int t : r.skipped())
				System.out.println("  left " + world(t, sx, sz, x0, y0, z0) + ": " + s.why.getOrDefault(t, "(see summary)"));
	}

	private static int stepDirt(BuildSolver s) {
		try {
			return s.getClass().getDeclaredField("stepDirt").getInt(s);
		} catch (Exception e) {
			return -1;
		}
	}

	private static int idx(DataInputStream in, int sx, int sz, int x0, int y0, int z0) throws java.io.IOException {
		int x = in.readInt() - x0, y = in.readInt() - y0, z = in.readInt() - z0;
		return (y * sz + z) * sx + x;
	}

	private static String world(int i, int sx, int sz, int x0, int y0, int z0) {
		return (x0 + i % sx) + " " + (y0 + i / (sx * sz)) + " " + (z0 + (i / sx) % sz);
	}
}
