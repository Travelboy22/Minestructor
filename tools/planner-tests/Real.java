package net.travelboy.minestructor.bot;
import java.io.*;
import java.util.*;
public class Real {
	static String w(CleanupSolver s,int x0,int y0,int z0,int i){return "("+(x0+s.x(i))+","+(y0+s.y(i))+","+(z0+s.z(i))+")";}
	public static void main(String[] a) throws Exception {
		DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(a[0])));
		byte[] m = new byte[4]; in.readFully(m);
		int sx=in.readInt(), sy=in.readInt(), sz=in.readInt(), x0=in.readInt(), y0=in.readInt(), z0=in.readInt();
		int stx=in.readInt(), sty=in.readInt(), stz=in.readInt();
		int nb=in.readInt(); int[] blocked=new int[nb];
		for (int i=0;i<nb;i++){ int bx=in.readInt()-x0, by=in.readInt()-y0, bz=in.readInt()-z0; blocked[i]=(by*sz+bz)*sx+bx; }
		int[][] pillars = new int[0][];
		if (new String(m).equals("MSC2")) { int np=in.readInt(); pillars=new int[np][]; for (int i=0;i<np;i++){ int px=in.readInt()-x0, py=in.readInt()-y0, pz=in.readInt()-z0, ph=in.readInt(); pillars[i]=new int[]{(py*sz+pz)*sx+px, ph}; } }
		byte[] cells=new byte[sx*sy*sz]; in.readFully(cells);
		if (a.length>1 && a[1].equals("debug")) CleanupSolver.debug=true;
		int start=((sty-y0)*sz+(stz-z0))*sx+(stx-x0);
		SolverTest.SX=sx; SolverTest.SY=sy; SolverTest.SZ=sz; SolverTest.g=cells;
		byte[] orig=cells.clone();
		CleanupSolver s=new CleanupSolver(sx,sy,sz,cells,start,blocked);
		for (int[] pl : pillars) s.addOwnPillar(pl[0], pl[1]);
		if (pillars.length > 0) System.out.println("own pillars " + pillars.length + ", on the stack " + s.stack.size());
		System.out.println("start standable "+s.standable(stx-x0,sty-y0,stz-z0)+" reachable stands "+s.bfsList(start,100000).size());
		CleanupSolver.Result r=s.solve(20000);
		int breaks=0; for (CleanupSolver.Step st: r.steps()) if (st.kind()==CleanupSolver.BREAK) breaks++;
		System.out.printf("dirt? steps %d breaks %d walks %d pillarBlocks %d skipped %d ms %d %s%n", r.steps().size(), breaks, r.walks(), r.pillarBlocks(), r.skipped().length, r.millis(), r.timedOut()?"TIMEOUT":"");
		if (a.length>3) for (CleanupSolver.Step st: r.steps()) System.out.println("   "+(st.kind()==0?"break "+w(s,x0,y0,z0,st.target())+" from "+w(s,x0,y0,z0,st.stand()):st.kind()==1?"walk "+w(s,x0,y0,z0,st.stand()):"pillar "+st.height()+" at "+w(s,x0,y0,z0,st.stand())));
		System.out.println(SolverTest.verify(orig, start, r));
		if (a.length>2) { int k=0; for (int i: r.skipped()) { if (k++>40) break; System.out.print("("+(x0+s.x(i))+","+(y0+s.y(i))+","+(z0+s.z(i))+") "); } System.out.println(); }
	}
}
