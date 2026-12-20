package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lights up the base with torches so no hostile mob can spawn inside it (project mode).
 *
 * <h2>The spawning rule it targets</h2>
 * Since 1.18, overworld monsters only spawn where the BLOCK light is 0, on a block that allows
 * spawning ({@code BlockState#isValidSpawn}, e.g. not glass, slabs or leaves) with two free blocks
 * above. A spot is "dark" when its block light is below {@link BotConfig#projLightLevel} (1 = just
 * stop spawns, 8 = bright).
 *
 * <h2>How</h2>
 * <ol>
 *   <li><b>SCAN</b> every column of the base (96 columns per tick) for dark spawnable spots,
 *       skipping the schematic's box (the build will be there) and farms.</li>
 *   <li><b>PLACE</b>: take the dark spot nearest the player, put a standing torch right on it with
 *       {@link BlockPlacer} (legit placement), wait for the light to update, and drop every spot that
 *       is now lit (a torch lights about 13 blocks around, so few torches are needed). Spots that
 *       can't be lit are skipped.</li>
 *   <li>Torches come from the inventory or the base chests; when there are none the job ends and
 *       the planner crafts more (coal/charcoal + sticks).</li>
 * </ol>
 */
final class LightJob {
	private enum Stage {
		SCAN, FETCH, PLACE, SETTLE, DONE
	}

	private static Stage stage = Stage.DONE;
	private static int scanX, scanZ;
	private static final List<BlockPos> dark = new ArrayList<>();
	private static final Set<BlockPos> skip = new HashSet<>();
	private static @Nullable BlockPos current;
	private static int timer;
	private static int placed;
	private static int epochSeen;
	private static String finalMessage = "";
	private static boolean outOfTorches;

	private LightJob() {
	}

	/** True while lighting is going on. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** How the last run ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** True if the last run ended because there were no torches. */
	static boolean outOfTorches() {
		return outOfTorches;
	}

	/** Starts a lighting run: scans the whole base, then lights the dark spots nearest-first. */
	static void start() {
		dark.clear();
		placed = 0;
		outOfTorches = false;
		finalMessage = "";
		epochSeen = Guardian.epoch();
		if (!BaseData.hasBounds()) {
			finish("No base area.");
			return;
		}
		scanX = BaseData.minX();
		scanZ = BaseData.minZ();
		stage = Stage.SCAN;
	}

	/** Stops at once (a torch fetch or a placement in progress is cancelled too). */
	static void cancel() {
		if (stage == Stage.FETCH)
			RestockTrip.cancel();
		if (stage == Stage.PLACE)
			BlockPlacer.cancel();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		return switch (stage) {
			case SCAN -> "Looking for dark spots in the base";
			case FETCH -> "Getting torches: " + RestockTrip.activity();
			case PLACE, SETTLE -> "Lighting the base (" + placed + " torch" + (placed == 1 ? "" : "es") + ", " + dark.size() + " dark spot" + (dark.size() == 1 ? "" : "s") + " left)";
			case DONE -> finalMessage;
		};
	}

	/**
	 * Quick check used by the planner: is any part of the base dark? (Samples a coarse grid so it's
	 * cheap enough to call every decision.)
	 */
	static boolean baseHasDarkSpots() {
		Level level = Minecraft.getInstance().level;
		if (level == null || !BaseData.hasBounds())
			return false;
		for (int x = BaseData.minX(); x <= BaseData.maxX(); x += 2)
			for (int z = BaseData.minZ(); z <= BaseData.maxZ(); z += 2)
				for (int y = BaseData.maxY(); y >= BaseData.minY(); y--) {
					BlockPos p = new BlockPos(x, y, z);
					if (!skip.contains(p) && isDark(level, p))
						return true;
				}
		return false;
	}

	/**
	 * Called every client tick by {@link ProjectController}. Waits while {@link Guardian} fights (after a
	 * fight a placement in progress is dropped and the job re-picks). SCAN finds dark spots, FETCH gets
	 * torches from the base chests, PLACE puts one torch, SETTLE waits half a second for the client's
	 * light engine and drops every spot that's lit now.
	 */
	static void tick() {
		if (stage == Stage.DONE)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (player == null || level == null) {
			cancel();
			return;
		}
		if (Guardian.active())
			return;
		if (epochSeen != Guardian.epoch()) {
			epochSeen = Guardian.epoch();
			if (stage == Stage.PLACE) {
				BlockPlacer.cancel();
				stage = Stage.SETTLE;
				timer = 0;
			}
		}
		switch (stage) {
			case SCAN -> scan(level);
			case FETCH -> {
				RestockTrip.tick();
				if (!RestockTrip.isActive())
					placeNext(player, level);
			}
			case PLACE -> {
				BlockPlacer.tick();
				if (BlockPlacer.isActive())
					return;
				if (current != null) {
					if (level.getBlockState(current).is(Blocks.TORCH))
						placed++;
					else
						skip.add(current);
				}
				stage = Stage.SETTLE;
				timer = 0;
			}
			case SETTLE -> {
				if (++timer < 10)
					return; // let the client's light engine catch up
				dark.removeIf(p -> !isDark(level, p) || skip.contains(p));
				placeNext(player, level);
			}
			default -> {
			}
		}
	}

	/** Scans the next 96 base columns (all heights) for dark spots; when the whole base is done, starts placing. */
	private static void scan(Level level) {
		int columns = 0;
		while (columns++ < 96) {
			if (scanX > BaseData.maxX()) {
				placeNext(Minecraft.getInstance().player, level);
				return;
			}
			for (int y = BaseData.maxY(); y >= BaseData.minY(); y--) {
				BlockPos p = new BlockPos(scanX, y, scanZ);
				if (!skip.contains(p) && isDark(level, p))
					dark.add(p);
			}
			if (++scanZ > BaseData.maxZ()) {
				scanZ = BaseData.minZ();
				scanX++;
			}
		}
	}

	/**
	 * A spot a monster could spawn on, that isn't lit enough (see class comment). Also false for
	 * unloaded positions, the schematic box and farms.
	 */
	static boolean isDark(Level level, BlockPos feet) {
		if (!level.isLoaded(feet))
			return false;
		if (level.getBrightness(LightLayer.BLOCK, feet) >= BotConfig.projLightLevel)
			return false;
		BlockState below = level.getBlockState(feet.below());
		if (!below.isValidSpawn(level, feet.below(), EntityTypes.ZOMBIE))
			return false;
		if (!free(level, feet) || !free(level, feet.above()))
			return false;
		// (test feedback): no torches in or on the player's own buildings (that's their house to light).
		return !BaseLayout.inBuildBox(feet, 0) && !BaseLayout.inFarm(feet) && !BaseLayout.inFarm(feet.below()) && !BaseLayout.nearPlayerBuild(feet);
	}

	/** True if {@code p} has no collision, no fluid and no torch (a spawn needs two such blocks). */
	private static boolean free(Level level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return s.getCollisionShape(level, p).isEmpty() && s.getFluidState().isEmpty() && !s.is(Blocks.TORCH) && !s.is(Blocks.WALL_TORCH);
	}

	/**
	 * Places a torch on the nearest remaining dark spot (standing torch, legit placement via
	 * {@link BlockPlacer}); fetches torches from the base chests first if none are carried, and ends with
	 * {@link #outOfTorches()} set if there are none anywhere (the planner then crafts more).
	 */
	private static void placeNext(@Nullable LocalPlayer player, Level level) {
		if (player == null) {
			cancel();
			return;
		}
		dark.removeIf(p -> !isDark(level, p) || skip.contains(p));
		if (dark.isEmpty()) {
			finish(placed > 0 ? "The base is lit (" + placed + " torch" + (placed == 1 ? "" : "es") + ")." : "The base is already lit.");
			return;
		}
		if (MenuClicker.count(player, Items.TORCH) == 0) {
			if (stage != Stage.FETCH && BaseData.totals().getOrDefault(Items.TORCH, 0) > 0) {
				RestockTrip.start(RestockTrip.Source.BASE, Map.of(Items.TORCH, Math.min(64, BaseData.totals().get(Items.TORCH))), 0);
				if (RestockTrip.isActive()) {
					stage = Stage.FETCH;
					return;
				}
			}
			outOfTorches = true;
			finish("Out of torches with " + dark.size() + " dark spot" + (dark.size() == 1 ? "" : "s") + " left.");
			return;
		}
		BlockPos feet = player.blockPosition();
		dark.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
		current = dark.remove(0);
		BlockPlacer.start(List.of(new MaterialReport.Pending(current, Blocks.TORCH.defaultBlockState(), Items.TORCH)), "torch", true, false);
		stage = Stage.PLACE;
	}

	/** Ends the run with a message. */
	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
	}

	/** Forget skipped spots (new project / world). */
	static void reset() {
		skip.clear();
	}
}
