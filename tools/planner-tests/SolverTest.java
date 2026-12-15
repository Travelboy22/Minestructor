package net.travelboy.minestructor.bot;

import java.util.*;

public class SolverTest {
	static int SX = 60, SY = 40, SZ = 60;
	static byte[] g;
	static int idx(int x, int y, int z) { return (y * SZ + z) * SX + x; }
	static void set(int x, int y, int z, byte c) { if (x>=0&&y>=0&&z>=0&&x<SX&&y<SY&&z<SZ) g[idx(x,y,z)] = c; }
	static byte get(int x,int y,int z){ return g[idx(x,y,z)]; }

	static void ground() { g = new byte[SX*SY*SZ]; for (int x=0;x<SX;x++) for(int z=0;z<SZ;z++) for(int y=0;y<=3;y++) set(x,y,z,CleanupSolver.SOLID); }
	// house: walls x0..x1, z0..z1, floor at y=4.., walls up to yTop, roof at yTop+1 with 1-block overhang
	static void house(int x0,int z0,int x1,int z1,int yTop, boolean overhang) {
		for (int y=4;y<=yTop;y++) for (int x=x0;x<=x1;x++) for (int z=z0;z<=z1;z++)
			if (x==x0||x==x1||z==z0||z==z1) set(x,y,z,CleanupSolver.SOLID);
		// door
		set((x0+x1)/2,4,z0,CleanupSolver.DOOR); set((x0+x1)/2,5,z0,CleanupSolver.DOOR);
		// windows
		set(x0,6,(z0+z1)/2,CleanupSolver.AIR);
		int o = overhang?1:0;
		for (int x=x0-o;x<=x1+o;x++) for (int z=z0-o;z<=z1+o;z++) set(x,yTop+1,z,CleanupSolver.SOLID);
	}
	static void pillar(int x,int z,int y0,int y1){ for(int y=y0;y<=y1;y++) set(x,y,z,CleanupSolver.DIRT); }

	public static void main(String[] a) {
		if (a.length > 0) { CleanupSolver.debug = true; }
		run("single tall pillar", () -> { ground(); pillar(20,20,4,16); return idx(10,4,10); });
		run("house + wall pillars + roof dirt", () -> {
			ground(); house(20,20,30,30,9,false);
			pillar(19,22,4,10); pillar(31,25,4,9); pillar(25,19,4,8);
			// dirt on the roof (climbing leftovers)
			pillar(22,11,22,13); set(27,11,27,CleanupSolver.DIRT); set(28,11,27,CleanupSolver.DIRT);
			// bridge from a pillar to the roof
			pillar(17,25,4,10); for (int x=17;x<=19;x++) set(x,10,25,CleanupSolver.DIRT);
			// heap inside
			pillar(24,24,4,5); pillar(25,24,4,4);
			return idx(10,4,10); });
		run("house with overhang + roof stuff", () -> {
			ground(); house(20,20,30,30,10,true);
			pillar(18,24,4,12); pillar(25,22,12,14); pillar(29,29,12,12); pillar(21,27,12,13);
			return idx(10,4,10); });
		run("floating dirt high up", () -> { ground(); set(20,18,20,CleanupSolver.DIRT); set(21,18,20,CleanupSolver.DIRT); set(30,12,30,CleanupSolver.DIRT); return idx(10,4,10); });
		{ // From a bottom slab, a full block one higher is a 1.5 climb: no move
			ground(); set(10,4,10,CleanupSolver.HALF); set(11,4,10,CleanupSolver.SOLID); set(11,5,10,CleanupSolver.SOLID);
			set(9,4,10,CleanupSolver.SOLID); set(10,4,9,CleanupSolver.SOLID); set(10,4,11,CleanupSolver.SOLID);
			set(9,5,10,CleanupSolver.SOLID); set(10,5,9,CleanupSolver.SOLID); set(10,5,11,CleanupSolver.SOLID);
			CleanupSolver v = new CleanupSolver(SX,SY,SZ,g,idx(10,5,10),new int[0]);
			boolean up = v.bfsList(idx(10,5,10), 1000).contains(idx(11,6,10));
			set(10,4,10,CleanupSolver.SOLID);
			CleanupSolver w = new CleanupSolver(SX,SY,SZ,g,idx(10,5,10),new int[0]);
			boolean upFull = w.bfsList(idx(10,5,10), 1000).contains(idx(11,6,10));
			System.out.println("slab step-up check: from slab " + (up ? "WRONG (allowed 1.5)" : "OK (no 1.5 climb)") + ", from full block " + (upFull ? "OK (1 step)" : "WRONG"));
		}
		{ // A ladder up through a roof hatch is a way up (and down)
			ground(); house(20,20,26,26,8,false); // walls 4..8, roof at 9
			for (int y=4;y<=9;y++) set(23,y,25,CleanupSolver.LADDER); // ladder inside against the back wall, through the roof
			CleanupSolver v = new CleanupSolver(SX,SY,SZ,g,idx(23,4,23),new int[0]);
			java.util.List<Integer> r = v.bfsList(idx(23,4,23), 100000);
			boolean roof = r.contains(idx(23,10,24)), back = new CleanupSolver(SX,SY,SZ,g,idx(23,10,24),new int[0]).bfsList(idx(23,10,24),100000).contains(idx(23,4,23));
			System.out.println("ladder check: up to the roof " + (roof ? "OK" : "WRONG") + ", back down " + (back ? "OK" : "WRONG"));
		}
		run("closed room (unreachable)", () -> { ground(); house(20,20,26,26,8,false); set(23,4,20,CleanupSolver.SOLID); set(23,5,20,CleanupSolver.SOLID); set(20,6,23,CleanupSolver.SOLID); set(23,4,23,CleanupSolver.DIRT); return idx(10,4,10); });
		run("alley between buildings", () -> { ground(); house(10,20,20,40,14,false); house(23,20,33,40,14,false); for (int z=22;z<=38;z+=4) pillar(21,z,4,4+(z%9)+3); pillar(22,30,4,16); return idx(21,4,10); });
		for (long seed=11; seed<=16; seed++) {
			final long sd = seed;
			run("BIG house, many pillars " + seed, () -> {
				SX=70; SY=50; SZ=70;
				ground(); house(20,20,45,45,28,true);
				Random r = new Random(sd);
				for (int k=0;k<60;k++) {
					int x=14+r.nextInt(38), z=14+r.nextInt(38); int base = 4;
					boolean onRoof = x>=19&&x<=46&&z>=19&&z<=46;
					if (onRoof) base = 30;
					int h = 1+r.nextInt(onRoof?4:24);
					pillar(x,z,base,Math.min(SY-3, base+h-1));
					if (r.nextInt(3)==0) for (int t=1;t<=2+r.nextInt(4);t++) set(x+t, Math.min(SY-3, base+h-1), z, CleanupSolver.DIRT);
				}
				return idx(8,4,8); });
		}
		SX=60; SY=40; SZ=60;
		for (long seed=1; seed<=6; seed++) {
			final long sd = seed;
			run("random scaffolding " + seed, () -> {
				ground(); house(20,20,32,30,10,sd%2==0);
				Random r = new Random(sd);
				for (int k=0;k<14;k++) {
					int x=14+r.nextInt(26), z=14+r.nextInt(24); int base = 4;
					if (x>=20&&x<=32&&z>=20&&z<=30) base = 12; // on the roof
					int h = 1+r.nextInt(base==4?10:3);
					pillar(x,z,base,base+h-1);
					if (r.nextBoolean()) for (int t=1;t<=2+r.nextInt(3);t++) set(x+t, base+h-1, z, CleanupSolver.DIRT); // little bridge
				}
				return idx(8,4,8); });
		}
	}

	interface W { int build(); }

	static void run(String name, W w) {
		int start = w.build();
		byte[] original = g.clone();
		int dirt0=0; for (byte b: g) if (b==CleanupSolver.DIRT) dirt0++;
		CleanupSolver s = new CleanupSolver(SX,SY,SZ,g,start,new int[0]);
		CleanupSolver.Result r = s.solve(20000);
		int breaks=0; for (CleanupSolver.Step st: r.steps()) if (st.kind()==CleanupSolver.BREAK) breaks++;
		if (CleanupSolver.debug) for (CleanupSolver.Step st : r.steps()) System.out.println("   " + (st.kind()==0?"break "+p(st.target())+" from "+p(st.stand()):st.kind()==1?"walk "+p(st.stand()):"pillar "+st.height()+" at "+p(st.stand())));
		String err = verify(original, start, r);
		System.out.printf("%-34s dirt %4d | steps %4d breaks %4d walks %3d pillarBlocks %3d skipped %3d | %5d ms%s | %s%n", name, dirt0, r.steps().size(), breaks, r.walks(), r.pillarBlocks(), r.skipped().length, r.millis(), r.timedOut()?" TIMEOUT":"", err);
	}

	/** Independent replay of the plan. */
	static String verify(byte[] grid, int start, CleanupSolver.Result r) {
		byte[] w = grid.clone();
		int bot = start;
		int i = 0;
		for (CleanupSolver.Step st : r.steps()) {
			i++;
			CleanupSolver v = new CleanupSolver(SX,SY,SZ,w,bot,new int[0]);
			switch (st.kind()) {
				case CleanupSolver.BREAK -> {
					if (bot != st.stand()) return "step "+i+": break from "+p(st.stand())+" but bot at "+p(bot);
					if (w[st.target()] != CleanupSolver.DIRT) return "step "+i+": breaking non-dirt at "+p(st.target());
					double d = v.dist(v.x(bot)+0.5, v.eyeY(bot), v.z(bot)+0.5, st.target());
					if (d > 4.5) return "step "+i+": out of reach "+d;
					if (!v.visible(bot, st.target())) return "step "+i+": can't see "+p(st.target())+" from "+p(bot);
					boolean under = st.target() == bot - SX*SZ;
					w[st.target()] = CleanupSolver.AIR;
					if (under) {
						CleanupSolver v2 = new CleanupSolver(SX,SY,SZ,w,bot,new int[0]);
						int nb=-1;
						for (int k=1;k<=3;k++){ int y=v2.y(bot)-k; if (v2.standable(v2.x(bot),y,v2.z(bot))) { nb = v2.idx(v2.x(bot),y,v2.z(bot)); break; } }
						if (nb<0) return "step "+i+": fell more than 3 after breaking "+p(st.target());
						bot = nb;
					}
				}
				case CleanupSolver.WALK -> {
					if (!v.bfsList(bot, 100000).contains(st.stand())) return "step "+i+": can't walk to "+p(st.stand())+" from "+p(bot);
					if (st.path() != null && v.standable(bot)) { // The path must be single moves, in order, ending at the spot
						int at = bot;
						for (int c : st.path()) {
							if (c == at) continue;
							boolean one = false; for (int m : v.moves(at)) if (m == c) one = true;
							if (!one) return "step "+i+": path jumps from "+p(at)+" to "+p(c);
							at = c;
						}
						if (at != st.stand()) return "step "+i+": path ends at "+p(at)+" not "+p(st.stand());
					}
					bot = st.stand();
				}
				case CleanupSolver.PLACE -> {
					if (bot != st.stand()) return "step "+i+": place from "+p(st.stand())+" but bot at "+p(bot);
					if (w[st.target()] != CleanupSolver.AIR) return "step "+i+": placing into a non-air block at "+p(st.target());
					if (!v.canPlaceFrom(bot, st.target())) return "step "+i+": can't place at "+p(st.target())+" from "+p(bot);
					w[st.target()] = CleanupSolver.DIRT;
				}
				case CleanupSolver.PILLAR -> {
					if (!v.bfsList(bot, 100000).contains(st.stand())) return "step "+i+": can't walk to pillar base "+p(st.stand());
					for (int k=0;k<=st.height()+1;k++) { int c = st.stand()+k*SX*SZ; if (k>0 && w[c]!=CleanupSolver.AIR && w[c]!=CleanupSolver.DOOR) return "step "+i+": pillar column blocked at "+p(c); }
					for (int k=0;k<st.height();k++) w[st.stand()+k*SX*SZ] = CleanupSolver.DIRT;
					bot = st.stand()+st.height()*SX*SZ;
				}
			}
		}
		int left=0; for (byte b : w) if (b==CleanupSolver.DIRT) left++;
		Set<Integer> sk = new HashSet<>(); for (int x : r.skipped()) sk.add(x);
		if (left != 0) return "OK steps, but " + left + " dirt left (" + sk.size() + " reported skipped)";
		return "OK, all dirt removed";
	}
	static String p(int i){ return "("+(i%SX)+","+(i/(SX*SZ))+","+((i/SX)%SZ)+")"; }
}
