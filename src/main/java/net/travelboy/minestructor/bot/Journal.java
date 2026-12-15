package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

import net.travelboy.minestructor.MinestructorMod;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * The bot's own log: what it decided, why, and how each thing ended.
 *
 * <h2>Why</h2>
 * Feature request: "it should really have a robust logging system so you can know what went wrong and where". An
 * overnight run stopped building at 2:49 am and stood idle until 7. The game log couldn't say why: a held smelt had no
 * reason, the project's "nothing to do" didn't say what it had ruled out, and how jobs ended wasn't written down.
 *
 * <h2>What goes in</h2>
 * <ul>
 *   <li>Every project task start and end: goal, key, whether it got what it was for, and the job's closing message
 *       ({@link ProjectController}).</li>
 *   <li>Every wait, hold and pause with its reason. When the project finds nothing to do, why each kind of work was
 *       ruled out (the build's gates, the plan's first actions and which are held).</li>
 *   <li>Build state changes ({@link BuildController}).</li>
 *   <li>A heartbeat every minute while the project or a build runs: state, task, activity, position, health, food,
 *       free slots, time of day. A stall shows up as identical heartbeats.</li>
 * </ul>
 * Each line goes to the game log (as {@code [Minestructor/area]}) and to its own file, {@code logs/minestructor.log}
 * in the game folder (started fresh at 5 MB; the previous one is kept as {@code minestructor.1.log}). Lines are
 * flushed as they're written, so the file is complete even if the game crashes. Writing never throws: a logging
 * failure is reported once and then ignored.
 */
public final class Journal {
	private static final long MAX_BYTES = 5L * 1024 * 1024;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
	private static BufferedWriter out;
	private static Path file;
	private static long written = 0;
	private static boolean broken = false;
	private static long nextHeartbeat = 0;

	private Journal() {
	}

	/** Logs one line under {@code area} ("project", "build", "smelt"...), with SLF4J-style {} placeholders. */
	public static void log(String area, String message, Object... args) {
		String text = format(message, args);
		MinestructorMod.LOGGER.info("[Minestructor/{}] {}", area, text);
		write(LocalDateTime.now().format(TIME) + " [" + area + "] " + text);
	}

	/** Called every client tick: a heartbeat line once a minute while the project or a build is running. */
	public static void tick() {
		long now = System.currentTimeMillis();
		if (now < nextHeartbeat)
			return;
		nextHeartbeat = now + 60_000;
		boolean project = ProjectController.isRunning(), build = BuildController.isActiveWork();
		if (!project && !build)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null)
			return;
		long day = Math.floorMod(mc.level.getOverworldClockTime(), 24000L);
		log("heartbeat", "project={} | build={} | placed {} | at {} {} {} | health {} food {} | free slots {} | day time {}",
				project ? ProjectController.activity() : "off", BuildController.state() + (build ? " (" + BuildController.activity() + ")" : ""),
				StepLog.placedTotal(), p.getBlockX(), p.getBlockY(), p.getBlockZ(), (int) p.getHealth(), p.getFoodData().getFoodLevel(), MenuClicker.freeSlots(p), day);
	}

	private static String format(String message, Object... args) {
		if (args.length == 0)
			return message;
		StringBuilder sb = new StringBuilder(message.length() + 32);
		int a = 0, i = 0;
		while (i < message.length()) {
			int at = message.indexOf("{}", i);
			if (at < 0 || a >= args.length) {
				sb.append(message, i, message.length());
				break;
			}
			sb.append(message, i, at).append(args[a++]);
			i = at + 2;
		}
		return sb.toString();
	}

	private static synchronized void write(String line) {
		if (broken)
			return;
		try {
			if (out == null || written > MAX_BYTES)
				open();
			out.write(line);
			out.newLine();
			out.flush();
			written += line.length() + 1;
		} catch (IOException | RuntimeException e) {
			broken = true;
			MinestructorMod.LOGGER.warn("Minestructor: can't write logs/minestructor.log, carrying on without it", e);
		}
	}

	private static void open() throws IOException {
		if (out != null) {
			out.close();
			out = null;
		}
		if (file == null)
			file = Minecraft.getInstance().gameDirectory.toPath().resolve("logs").resolve("minestructor.log");
		Files.createDirectories(file.getParent());
		boolean fresh = written > MAX_BYTES || (Files.exists(file) && Files.size(file) > MAX_BYTES);
		if (fresh && Files.exists(file))
			Files.move(file, file.resolveSibling("minestructor.1.log"), StandardCopyOption.REPLACE_EXISTING);
		out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		written = Files.size(file);
		out.write("---- " + LocalDateTime.now().format(TIME) + " log opened ----");
		out.newLine();
	}
}
