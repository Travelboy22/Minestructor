package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts a new chest, crafting table, furnace or bed in the base and registers it (project mode).
 *
 * <h2>How</h2>
 * Finds a free spot. A chest joins the tidy chest bank if one fits ({@link BaseLayout#chestSpot}: a
 * partner beside a single chest so they form a double chest, a second layer on top, or the next spot
 * in the row; an upper chest may need a 1-2 block backing column placed first). A furnace, smoker or
 * blast furnace lines up in one row with the other cookers in the base ({@link BaseLayout#stationRowSpot});
 * the first one starts that row next to the chests and table above ground
 * ({@link BaseLayout#surfaceClusterCenter}), never in the shelter. Anything else goes in the
 * shelter's room ({@link BurrowJob#freeSlot}), else near the existing chests/workstations
 * ({@link BaseLayout#findSpot}). It fetches the
 * item from the base chests if it isn't carried; places it with {@link BlockPlacer} (legit: smooth
 * look, visible face, the facing chosen so its front points toward the base centre; a bed's head
 * goes toward the centre); verifies the block is there and adds it to {@link BaseData} as a base
 * chest or workstation (a bed is stored by its head half, see {@link Stations#normalize}). Spots
 * that fail (including a bed whose head half doesn't fit) are avoided on the next try (up to 4
 * spots).
 *
 * <h2>Porting notes</h2>
 * Chests, furnaces and beds all use {@code HorizontalDirectionalBlock.FACING}; a block type with its
 * own facing property would be placed with its default facing.
 */
final class PlaceJob {
	private enum Stage {
		FETCH, PLACE, DONE
	}

	private static Stage stage = Stage.DONE;
	private static @Nullable Item item;
	private static @Nullable BlockPos spot;
	private static boolean chest;
	private static int tries;
	private static final Set<BlockPos> failed = new HashSet<>();
	private static String finalMessage = "";
	private static boolean success;

	private PlaceJob() {
	}

	/** True while placing is going on. */
	static boolean isActive() {
		return stage != Stage.DONE;
	}

	/** How the last run ended. */
	static String finalMessage() {
		return finalMessage;
	}

	/** True if the last run placed and registered the block. */
	static boolean succeeded() {
		return success;
	}

	/** Starts placing {@code what} (a chest, crafting table, furnace, bed...) in the base. */
	static void start(Item what) {
		LocalPlayer player = Minecraft.getInstance().player;
		item = what;
		chest = what == net.minecraft.world.item.Items.CHEST || what == net.minecraft.world.item.Items.BARREL;
		tries = 0;
		failed.clear();
		success = false;
		finalMessage = "";
		if (player == null || !(what instanceof BlockItem)) {
			finish("Can't place that.");
			return;
		}
		if (MenuClicker.count(player, what) == 0) {
			if (BaseData.totals().getOrDefault(what, 0) > 0) {
				RestockTrip.start(RestockTrip.Source.BASE, Map.of(what, 1), 0);
				if (RestockTrip.isActive()) {
					stage = Stage.FETCH;
					return;
				}
			}
			finish("No " + MaterialReport.itemName(what) + " to place.");
			return;
		}
		nextSpot();
	}

	/** Stops at once (fetch or placement in progress). */
	static void cancel() {
		if (stage == Stage.FETCH)
			RestockTrip.cancel();
		if (stage == Stage.PLACE)
			BlockPlacer.cancel();
		stage = Stage.DONE;
	}

	/** One line for the sidebar. */
	static String activity() {
		String name = item != null ? MaterialReport.itemName(item).toLowerCase() : "block";
		return switch (stage) {
			case FETCH -> "Getting a " + name + ": " + RestockTrip.activity();
			case PLACE -> "Setting up a " + name + " in the base: " + BlockPlacer.activity();
			case DONE -> finalMessage;
		};
	}

	/**
	 * Called every client tick by {@link ProjectController}. Waits while {@link Guardian} fights (the
	 * fetch and the placer cope with interruptions themselves). FETCH: get the item; PLACE: wait for
	 * {@link BlockPlacer}, verify, register, or try the next spot.
	 */
	static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		Level level = mc.level;
		if (stage == Stage.DONE)
			return;
		if (player == null || level == null) {
			cancel();
			return;
		}
		if (Guardian.active())
			return;
		switch (stage) {
			case FETCH -> {
				RestockTrip.tick();
				if (RestockTrip.isActive())
					return;
				if (item == null || MenuClicker.count(player, item) == 0) {
					finish("Couldn't get a " + (item != null ? MaterialReport.itemName(item) : "block") + " from the base chests.");
					return;
				}
				nextSpot();
			}
			case PLACE -> {
				BlockPlacer.tick();
				if (BlockPlacer.isActive())
					return;
				if (spot != null && item instanceof BlockItem bi && level.getBlockState(spot).is(bi.getBlock())) {
					register(level, spot);
					success = true;
					finish(MaterialReport.itemName(item) + " set up at " + BlockPlacer.fmt(spot) + ".");
					return;
				}
				if (spot != null)
					failed.add(spot);
				nextSpot();
			}
			default -> {
			}
		}
	}

	/**
	 * Picks the next free spot (avoiding failed ones), works out the facing (front toward the base
	 * centre) and starts {@link BlockPlacer}; gives up after 4 spots.
	 */
	private static void nextSpot() {
		Level level = Minecraft.getInstance().level;
		if (item == null || level == null || !(item instanceof BlockItem bi)) {
			finish("Can't place that.");
			return;
		}
		if (++tries > 4) {
			finish("Couldn't find a good spot for the " + MaterialReport.itemName(item).toLowerCase() + " in the base.");
			return;
		}
		// Tidy first: the chest bank / the furnace row next to what's already there.
		spot = null;
		BaseLayout.ChestSpot tidy = null;
		Item backingItem = null;
		LocalPlayer player = Minecraft.getInstance().player;
		if (item == Items.CHEST && player != null) {
			backingItem = backingItem(player);
			tidy = BaseLayout.chestSpot(failed, backingItem == null ? 0 : MenuClicker.count(player, backingItem));
		} else if (isCooker(Stations.typeOf(bi.getBlock().defaultBlockState()))) {
			tidy = BaseLayout.stationRowSpot(Stations.typeOf(bi.getBlock().defaultBlockState()), bi.getBlock().defaultBlockState(), failed);
		}
		if (tidy != null) {
			spot = tidy.pos();
			List<MaterialReport.Pending> batch = new ArrayList<>();
			if (backingItem instanceof BlockItem back)
				for (BlockPos b : tidy.backing())
					batch.add(new MaterialReport.Pending(b, back.getBlock().defaultBlockState(), backingItem));
			batch.add(new MaterialReport.Pending(spot, tidy.state(), item));
			BlockPlacer.start(batch, MaterialReport.itemName(item).toLowerCase(), true, false);
			if (BlockPlacer.isActive()) {
				stage = Stage.PLACE;
				return;
			}
			failed.add(spot);
			spot = null;
		}
		// Then the shelter's room (the first chest, table and furnace live there, safe at night), then
		// anywhere in the base.
		// Furnaces (smokers, blast furnaces) go up in the base, grouped with the chests and table
		// there; a new row starts next to them and later ones line up in it (stationRowSpot above).
		boolean cooker = isCooker(Stations.typeOf(bi.getBlock().defaultBlockState()));
		BlockPos inShelter = cooker && BaseData.hasBounds() ? null : BurrowJob.freeSlot(chest);
		if (inShelter != null && !failed.contains(inShelter))
			spot = inShelter;
		if (spot == null)
			spot = BaseLayout.findSpot(cooker ? BaseLayout.surfaceClusterCenter() : BaseLayout.clusterCenter(), chest, failed);
		if (spot == null) {
			finish("There's no free floor space in the base for a " + MaterialReport.itemName(item).toLowerCase() + ".");
			return;
		}
		BlockState state = bi.getBlock().defaultBlockState();
		if (state.hasProperty(HorizontalDirectionalBlock.FACING)) {
			BlockPos c = BaseLayout.center();
			int dx = c.getX() - spot.getX(), dz = c.getZ() - spot.getZ();
			Direction toCenter = Math.abs(dx) > Math.abs(dz) ? (dx > 0 ? Direction.EAST : Direction.WEST) : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
			state = state.setValue(HorizontalDirectionalBlock.FACING, toCenter);
		}
		BlockPlacer.start(List.of(new MaterialReport.Pending(spot, state, item)), MaterialReport.itemName(item).toLowerCase(), true, false);
		if (!BlockPlacer.isActive()) {
			failed.add(spot);
			nextSpot();
			return;
		}
		stage = Stage.PLACE;
	}

	/**
	 * The block used for an upper chest's backing column: whichever of cobblestone, cobbled deepslate
	 * or dirt the bot carries most of, or null.
	 */
	private static @Nullable Item backingItem(LocalPlayer player) {
		Item best = null;
		int bestN = 0;
		for (Item i : List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.DIRT)) {
			int n = MenuClicker.count(player, i);
			if (n > bestN) {
				best = i;
				bestN = n;
			}
		}
		return best;
	}

	/** Adds the placed block to the base data: storage blocks as base chests, workstations (and beds) as stations. */
	private static void register(Level level, BlockPos pos) {
		if (StorageChests.isStorage(level.getBlockState(pos)))
			BaseData.addChest(pos);
		else if (Stations.typeOf(level.getBlockState(pos)) != null)
			BaseData.addStation(pos);
	}

	/** Ends the run with a message. */
	private static void finish(String message) {
		finalMessage = message;
		stage = Stage.DONE;
	}

	/** A furnace, smoker or blast furnace (Java 17: no instanceof pattern on a value of the same type). */
	private static boolean isCooker(@Nullable Stations.Type t) {
		return t == Stations.Type.FURNACE || t == Stations.Type.SMOKER || t == Stations.Type.BLAST_FURNACE;
	}
}
