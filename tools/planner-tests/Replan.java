package net.travelboy.minestructor.bot;
import java.io.*;
import java.util.*;
/** Solves, carries out a prefix of the plan, plans again from there (like the runner does), checks the rest. */
public class Replan {
	public static void main(String[] a) throws Exception {
		DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(a[0])));
		byte[] m = new byte[4]; in.readFully(m);
		int sx=in.readInt(), sy=in.readInt(), sz=in.readInt(), x0=in.readInt(), y0=in.readInt(), z0=in.readInt();
		int stx=in.readInt(), sty=in.readInt(), stz=in.readInt();
		int nb=in.readInt(); for (int i=0;i<nb*3;i++) in.readInt();
		if (new String(m).equals("MSC2")) { int np=in.readInt(); for (int i=0;i<np*4;i++) in.readInt(); }
		byte[] cells=new byte[sx*sy*sz]; in.readFully(cells);
		SolverTest.SX=sx; SolverTest.SY=sy; SolverTest.SZ=sz;
		int start=((sty-y0)*sz+(stz-z0))*sx+(stx-x0);
		Random rnd = new Random(a.length > 1 ? Long.parseLong(a[1]) : 1);
		byte[] w = cells.clone(); int bot = start; int rounds = 0; long total = 0;
		List<int[]> own = new ArrayList<>(); // like the runner: the bot's pillars still standing
		while (true) {
			CleanupSolver s = new CleanupSolver(sx,sy,sz,w,bot,new int[0]);
			for (int[] pl : own) s.addOwnPillar(pl[0], pl[1]);
			CleanupSolver.Result r = s.solve(20000);
			total += r.millis();
			rounds++;
			// carry out a random prefix (or everything on the last round)
			int k = rounds >= 6 ? r.steps().size() : Math.min(r.steps().size(), 20 + rnd.nextInt(120));
			List<CleanupSolver.Step> pre = r.steps().subList(0, k);
			CleanupSolver.Result part = new CleanupSolver.Result(new ArrayList<>(pre), new int[0], 0, 0, 0, false);
			String v = SolverTest.verify(w, bot, part);
			if (!v.startsWith("OK")) { System.out.println("round " + rounds + ": " + v); return; }
			// apply
			for (CleanupSolver.Step st : pre) {
				switch (st.kind()) {
					case CleanupSolver.BREAK -> { if (!own.isEmpty()) { int[] pl = own.get(own.size()-1); if (st.target() == pl[0] + (pl[1]-1)*sx*sz) { pl[1]--; if (pl[1] == 0) own.remove(own.size()-1); } } w[st.target()] = CleanupSolver.AIR; if (st.target() == bot - sx*sz) { CleanupSolver v2 = new CleanupSolver(sx,sy,sz,w,bot,new int[0]); bot = v2.landing(bot) >= 0 ? v2.landing(bot) : bot; } else bot = st.stand(); if (st.target() == bot - sx*sz) {} }
					case CleanupSolver.WALK -> bot = st.stand();
					case CleanupSolver.PLACE -> w[st.target()] = CleanupSolver.DIRT;
					case CleanupSolver.PILLAR -> { own.add(new int[]{st.stand(), st.height()}); for (int i=0;i<st.height();i++) w[st.stand()+i*sx*sz] = CleanupSolver.DIRT; bot = st.stand()+st.height()*sx*sz; }
				}
			}
			int left = 0; for (byte b : w) if (b == CleanupSolver.DIRT) left++;
			System.out.println("round " + rounds + ": did " + k + " of " + r.steps().size() + " steps, skipped " + r.skipped().length + ", dirt now " + left + ", " + r.millis() + " ms");
			if (k == r.steps().size()) { System.out.println(left == 0 ? "ALL CLEAR after " + rounds + " plans, " + total + " ms planning" : "LEFT " + left); return; }
		}
	}
}
