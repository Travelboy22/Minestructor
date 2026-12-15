package net.travelboy.minestructor.bot;

/**
 * Offline stress test for MedievalHouse (not to be confused with the planner tests' Stress.java).
 * Designs N houses (10 candidates each) with a fake bumpy terrain, counts failures, block-count range and how
 * often each feature shows up.
 *
 * Usage: java -cp out net.travelboy.minestructor.bot.HouseStress 300
 * Result at release: 0 failures in 300 houses, 800-2,600 blocks each.
 */
public class HouseStress {
	public static void main(String[] a) {
		int n = Integer.parseInt(a[0]);
		int fails = 0;
		long t0 = System.nanoTime();
		int min = 1 << 30, max = 0;
		long sum = 0;
		java.util.Map<String, Integer> feats = new java.util.TreeMap<>();
		for (int s = 0; s < n; s++) {
			try {
				MedievalHouse.Result r = MedievalHouse.design(s * 7919, 10, (dx, dz) -> (dx * 31 + dz * 17) % 5 == 0 ? 2 : 0, null);
				int c = r.blocks.size();
				min = Math.min(min, c);
				max = Math.max(max, c);
				sum += c;
				for (String f : new String[] { "wing", "lean-to", "bay window", "jettied", "dormer", "chimney", "stone ground", "one-storey", "three-storey" })
					if (r.description.contains(f))
						feats.merge(f, 1, Integer::sum);
			} catch (Throwable t) {
				fails++;
				if (fails < 4)
					t.printStackTrace();
			}
		}
		System.out.println("fails " + fails + " min " + min + " max " + max + " avg " + sum / Math.max(1, n - fails) + " ms/house(10 cands) "
				+ (System.nanoTime() - t0) / 1000000 / n);
		System.out.println(feats);
	}
}
