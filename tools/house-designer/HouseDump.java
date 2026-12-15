package net.travelboy.minestructor.bot;

import java.io.*;
import java.util.*;

/**
 * Offline test harness for MedievalHouse.
 * Designs one house and writes it as "x y z blockstate" lines (first line: a # header with the description,
 * block count, anchor and milliseconds) for render.py.
 *
 * Usage: java -cp out net.travelboy.minestructor.bot.HouseDump SEED out.txt [CANDIDATES=30]
 */
public class HouseDump {
	public static void main(String[] a) throws Exception {
		int seed = Integer.parseInt(a[0]);
		int cands = a.length > 2 ? Integer.parseInt(a[2]) : 30;
		long t0 = System.nanoTime();
		MedievalHouse.Result r = MedievalHouse.design(seed, cands, null, null);
		long t1 = System.nanoTime();
		try (PrintWriter w = new PrintWriter(new FileWriter(a[1]))) {
			w.println("# " + r.description + " | blocks " + r.blocks.size() + " | anchor " + r.anchorX + " " + r.anchorZ + " | ms " + (t1 - t0) / 1000000);
			for (Map.Entry<Long, String> e : r.blocks.entrySet())
				w.println(MedievalHouse.unpackX(e.getKey()) + " " + MedievalHouse.unpackY(e.getKey()) + " " + MedievalHouse.unpackZ(e.getKey()) + " " + e.getValue());
		}
		System.out.println(seed + ": " + r.description + " | " + r.blocks.size() + " blocks | " + (t1 - t0) / 1000000 + " ms");
	}
}
