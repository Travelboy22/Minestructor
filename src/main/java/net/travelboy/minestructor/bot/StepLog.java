package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How long every building step takes, for tuning and for the simulator's clock.
 *
 * <h2>Why</h2>
 * Test feedback: "keep working and making that simulator good so you can figure out how to make this a really efficient
 * and fast builder, cause 2 blocks a minute is awful". The bot's log says what it did, not how long each part
 * took, so the offline simulator could count blocks and dirt but not time, and couldn't say what's slow.
 *
 * <h2>What goes in</h2>
 * {@code logs/minestructor-steps.csv} in the game folder (started fresh at 5 MB, the old one kept as
 * {@code minestructor-steps.1.csv}), one line per:
 * <ul>
 *   <li><b>planner step</b> ({@link BuildRunner}): WALK, PILLAR, BUILD, SUPPORT, BREAK, and PLAN (copying the world and
 *       planning), with the game ticks it took, the blocks walked or climbed, and whether it worked;</li>
 *   <li><b>placer block</b> ({@link BlockPlacer}): the block, whether it went in, the ticks in all and per phase
 *       (planning, walking, turning, placing, checking...), so a slow block shows where its time went.</li>
 * </ul>
 * Columns: {@code time,source,kind,x,y,z,ticks,ok,size,detail}. Ticks are counted where the step is ticked (20 a second
 * when the game keeps up), so a lag spike doesn't look like a slow step. Writing never throws; a failure is reported once.
 * {@link #placedTotal} (blocks the placer put in this session) goes in the heartbeat, so progress shows while the
 * build's "blocks to go" is only counted at round boundaries.
 *
 * <p>The CSV file is a development tool, so it is only written while {@link BuildRunner#DEV_DUMPS} is on (off in
 * releases). The placed-block count is kept either way.
 */
public final class StepLog {
	private static final long MAX_BYTES = 5L * 1024 * 1024;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
	private static @Nullable BufferedWriter out;
	private static long written = 0;
	private static boolean broken = false;
	private static long lastFlush = 0;

	// the placer's current block
	private static @Nullable BlockPos pPos;
	private static String pWhat = "", pLabel = "";
	private static int pPlacedAtStart, pTicks;
	private static final Map<String, Integer> pPhases = new LinkedHashMap<>();
	private static int placedTotal = 0;

	private StepLog() {
	}

	/** Blocks the placer put in this session (every planner block goes through it too). */
	static int placedTotal() {
		return placedTotal;
	}

	/** A block the build runner placed itself (not through the placer). */
	static void countPlaced() {
		placedTotal++;
	}

	/** One tick of the placer: {@code pos} its current block (null between blocks), {@code phase} its step. */
	static void placerTick(@Nullable BlockPos pos, String what, String label, String phase, int placedNow) {
		if (pos == null ? pPos != null : !pos.equals(pPos))
			placerFlush(placedNow);
		if (pos == null)
			return;
		if (pPos == null) {
			pPos = pos;
			pWhat = what;
			pLabel = label;
			pPlacedAtStart = placedNow;
			pTicks = 0;
			pPhases.clear();
		}
		pTicks++;
		pPhases.merge(phase, 1, Integer::sum);
	}

	/** The placer's block is finished (or the batch stopped): one line for it. */
	static void placerFlush(int placedNow) {
		BlockPos p = pPos;
		if (p == null)
			return;
		boolean ok = placedNow > pPlacedAtStart;
		if (ok)
			placedTotal += placedNow - pPlacedAtStart;
		StringBuilder d = new StringBuilder(pWhat);
		for (Map.Entry<String, Integer> e : pPhases.entrySet())
			d.append(' ').append(e.getKey()).append(':').append(e.getValue());
		write("placer", pLabel, p, pTicks, ok, 0, d.toString());
		pPos = null;
	}

	/** One planner step finished. */
	static void runner(String kind, BlockPos p, int ticks, boolean ok, int size, String detail) {
		write("runner", kind, p, ticks, ok, size, detail);
	}

	private static void write(String source, String kind, BlockPos p, int ticks, boolean ok, int size, String detail) {
		if (broken || !BuildRunner.DEV_DUMPS)
			return;
		try {
			if (out == null || written > MAX_BYTES)
				open();
			String line = LocalDateTime.now().format(TIME) + "," + source + "," + kind + "," + p.getX() + "," + p.getY() + "," + p.getZ() + "," + ticks + ","
					+ (ok ? 1 : 0) + "," + size + "," + detail.replace(',', ';').replace('\n', ' ') + "\n";
			out.write(line);
			written += line.length();
			long now = System.currentTimeMillis();
			if (now - lastFlush > 2000) {
				out.flush();
				lastFlush = now;
			}
		} catch (Exception e) {
			broken = true;
			MinestructorMod.LOGGER.warn("Minestructor: couldn't write the step log", e);
		}
	}

	private static void open() throws java.io.IOException {
		Path dir = Minecraft.getInstance().gameDirectory.toPath().resolve("logs");
		Files.createDirectories(dir);
		Path f = dir.resolve("minestructor-steps.csv");
		if (out != null) {
			out.close();
			out = null;
			Files.move(f, dir.resolve("minestructor-steps.1.csv"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		}
		boolean fresh = !Files.exists(f) || Files.size(f) > MAX_BYTES;
		if (fresh && Files.exists(f))
			Files.move(f, dir.resolve("minestructor-steps.1.csv"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		out = Files.newBufferedWriter(f, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		written = Files.size(f);
		if (written == 0) {
			out.write("time,source,kind,x,y,z,ticks,ok,size,detail\n");
			written = 1;
		}
	}
}
