package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.materials.MaterialCache;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads schematic placements from Forgematica (the NeoForge port of Litematica) and compares them
 * to the real world, producing a {@link MaterialReport}.
 *
 * <h2>How</h2>
 * Litematica keeps a "schematic world" ({@code SchematicWorldHandler.getSchematicWorld()}): a
 * client-side fake level containing every enabled placement's blocks at their world positions.
 * {@link #analyze} walks every enabled sub-region box of the chosen placement, block by block, and
 * for each non-air schematic block compares the real world's state:
 * <ul>
 *   <li>Two-part blocks (beds, doors, tall plants; see {@link MultiBlocks}) are counted once, at
 *       their primary part, and listed as "specials" for {@link BlockPlacer}.</li>
 *   <li>Blocks whose item decides the state (torches, signs, banners, heads; see
 *       {@link PlacementSim#itemDecidesPlacement}) are also specials.</li>
 *   <li>Everything else is "regular" (Baritone's job), capped at
 *       {@link MaterialReport#MAX_PENDING_REGULAR} listed positions (counts stay exact).</li>
 *   <li>A non-air, non-replaceable block where the schematic wants something else is "wrong" and
 *       must be broken first; up to 64 distinct wrong states are kept for tool selection.</li>
 *   <li>Positions in unloaded chunks are counted separately and never treated as done.</li>
 * </ul>
 * The item for each state comes from Litematica's {@code MaterialCache#getRequiredBuildItemForState}
 * (the same mapping its material list uses, e.g. a wall torch needs a torch, a double slab needs 2
 * slabs).
 *
 * <h2>Performance</h2>
 * The scan is a straight triple loop on the client thread. Placements above
 * {@link #LARGE_VOLUME} positions trigger a warning in the UI (it can hitch briefly).
 * {@link BuildController} re-runs the analysis periodically ({@link BotConfig#progressRecountTicks}).
 *
 * <h2>Porting notes</h2>
 * Uses Forgematica classes {@code DataManager}, {@code SchematicPlacementManager},
 * {@code SchematicPlacement#getSubRegionBoxes(RequiredEnabled.PLACEMENT_ENABLED)}, {@code Box},
 * {@code MaterialCache}, {@code WorldSchematic}. These mirror Litematica's API; when updating
 * Forgematica check these signatures first.
 */
public final class PlacementReader {
	/** Above this many positions we warn that the scan may cause a short hitch. */
	public static final long LARGE_VOLUME = 2_000_000L;

	private PlacementReader() {
	}

	/** The placement selected in Litematica, or the only placement if there is just one. */
	/**
	 * The placement to build: the one selected in Litematica's placement list, or the only placement
	 * if there is exactly one. Null when there are none, or several with none selected.
	 */
	public static @Nullable SchematicPlacement pickPlacement() {
		SchematicPlacementManager mgr = DataManager.getSchematicPlacementManager();
		SchematicPlacement selected = mgr.getSelectedSchematicPlacement();
		if (selected != null)
			return selected;
		List<SchematicPlacement> all = mgr.getAllSchematicsPlacements();
		return all.size() == 1 ? all.get(0) : null;
	}

	/** Number of loaded placements in Litematica. */
	public static int placementCount() {
		return DataManager.getSchematicPlacementManager().getAllSchematicsPlacements().size();
	}

	/**
	 * Index of the placement in Litematica's list (what Baritone's {@code buildOpenLitematic(int)}
	 * expects), or -1 if the placement was removed.
	 */
	public static int indexOf(SchematicPlacement placement) {
		return DataManager.getSchematicPlacementManager().getAllSchematicsPlacements().indexOf(placement);
	}

	/** Total number of positions in all enabled sub-region boxes (for the "large scan" warning). */
	public static long volume(SchematicPlacement placement) {
		long total = 0;
		for (Box box : placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
			BlockPos a = box.getPos1(), b = box.getPos2();
			if (a == null || b == null)
				continue;
			total += (long) (Math.abs(a.getX() - b.getX()) + 1) * (Math.abs(a.getY() - b.getY()) + 1) * (Math.abs(a.getZ() - b.getZ()) + 1);
		}
		return total;
	}

	/**
	 * Compares the placement against the world and the player's inventory (see class comment).
	 *
	 * @return the report, or null when not in a world or Litematica has no schematic world yet
	 */
	/**
	 * The full block a double slab is built as, or null if {@code s} isn't a double slab (or no
	 * full block of that material exists). From the slab's id: "X_slab" -> "X_planks" (wood), "X" (stone,
	 * cobblestone, sandstone, cut copper...), "Xs" (bricks, stone bricks, tiles), "X_block" (quartz,
	 * purpur). Petrified oak slabs become oak planks.
	 */
	public static @Nullable BlockState fullBlockFor(BlockState s) {
		if (!s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE)
				|| s.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE) != net.minecraft.world.level.block.state.properties.SlabType.DOUBLE)
			return null;
		var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock());
		String path = id.getPath();
		if (!path.endsWith("_slab"))
			return null;
		String base = path.substring(0, path.length() - 5);
		if (base.equals("petrified_oak"))
			base = "oak";
		for (String cand : new String[] { base + "_planks", base, base + "s", base + "_block" }) {
			var b = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(net.minecraft.resources.Identifier.fromNamespaceAndPath(id.getNamespace(), cand));
			if (b.isPresent() && b.get() != net.minecraft.world.level.block.Blocks.AIR)
				return b.get().defaultBlockState();
		}
		return null;
	}

	/**
	 * (test feedback: "Baritone is having a difficult time building with fences"). From Baritone's source
	 * (MovementHelper): it only places against full cubes and glass ({@code canPlaceAgainst}: isBlockNormalCube), it
	 * can't stand on a fence ({@code canWalkOn}: not a full cube), and it can't walk through or hop over one (1.5 tall).
	 * So it can't stack a fence on a fence, put anything on a fence post, or reach past a fence row it has just built;
	 * it stalls ("Baritone stopped moving for 15 seconds") and the placer has to take over. Fences, walls, panes and
	 * iron bars are therefore placed by Minestructor's own placer, which clicks any face (a fence top included), once
	 * Baritone has finished their layer, like stairs. Their side connections are worked out by the world.
	 */
	static boolean thinPost(BlockState s) {
		var b = s.getBlock();
		if (b instanceof net.minecraft.world.level.block.FenceBlock || b instanceof net.minecraft.world.level.block.WallBlock)
			return true;
		String path = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath();
		return path.endsWith("glass_pane") || path.equals("iron_bars"); // panes and bars: same shape problem
	}

	/** The state Minestructor actually builds at a spot: the schematic's, except double slabs. */
	public static BlockState effective(BlockState s) {
		BlockState full = fullBlockFor(s);
		return full != null ? full : s;
	}

	/**
	 * (user, 21:55-22:03: "it has several wrongly placed blocks, a stair, another stair, and a trapdoor... shouldn't
	 * they have gotten removed? how did it happen and then not even get caught"; the world file: a trapdoor and a stair
	 * in front of the front door, two more stairs and a lantern, all where the schematic has nothing): the count only ever
	 * looked at the spots the schematic fills, so a block of the build put where nothing belongs was never seen, and
	 * Litematica showed it as an extra block. A block in an empty spot of the build is a stray when it's of a kind the
	 * build uses (checked by the caller) and could only have been put there: not the ground (dirt, grass, stone, sand,
	 * gravel, ores), trees (logs, leaves), plants, snow, ice or fluids, not the climbing dirt (the cleanup's), and nothing
	 * with contents (a chest, a furnace, a sign: maybe the player's, never broken by the bot).
	 */
	private static Set<Block> lastKinds = Set.of();

	/** A block found where the build {@code p} has nothing is a stray (from the last count's block kinds). */
	static boolean isStray(SchematicPlacement p, BlockState s) {
		return !s.isAir() && strayKind(s) && lastKinds.contains(s.getBlock()) && !SkippedItems.leftOut(p, s);
	}

	static boolean strayKind(BlockState s) {
		if (s.canBeReplaced() || !s.getFluidState().isEmpty() || s.hasBlockEntity())
			return false;
		if (Scaffold.isScaffoldItem(s.getBlock().asItem()) || NonSurvival.dirtLike(s) || s.is(net.minecraft.world.level.block.Blocks.DIRT_PATH)
				|| s.is(net.minecraft.world.level.block.Blocks.FARMLAND) || s.is(net.minecraft.world.level.block.Blocks.MUD))
			return false; // (22:20, first run: a grass block at the edge counted, the dirt tag notwithstanding)
		if (s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD) || s.is(net.minecraft.tags.BlockTags.SAND)
				|| s.is(net.minecraft.tags.BlockTags.LOGS) || s.is(net.minecraft.tags.BlockTags.LEAVES) || s.is(net.minecraft.tags.BlockTags.ICE)
				|| s.is(net.minecraft.tags.BlockTags.SNOW) || s.is(net.minecraft.tags.BlockTags.FLOWERS) || s.is(net.minecraft.tags.BlockItemTags.SAPLINGS.block()))
			return false;
		String path = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
		return !(path.endsWith("_ore") || path.equals("gravel") || path.equals("clay") || path.equals("bedrock") || path.contains("mushroom")
				|| path.equals("pointed_dripstone") || path.equals("amethyst_cluster") || path.equals("bamboo") || path.equals("sugar_cane")
				|| path.equals("cactus") || path.equals("pumpkin") || path.equals("melon") || path.equals("moss_block"));
	}

	/** Every block type in the last analysed schematic, placed or not (kept from being dug through). */
	private static Set<Block> lastTypes = Set.of();


	/**
	 * The placement's whole box. Litematica's {@code getEclosingBox()} is a field it only fills in now and
	 * then (after the world loaded it was null, so the stray dirt scan never ran: "it should have scanned them"); this
	 * joins the enabled sub-region boxes (what {@link #analyze} walks) and only falls back to it.
	 */
	static @Nullable Box enclosingBox(SchematicPlacement placement) {
		return enclosingBox(placement, false);
	}

	/** @param anyRegion every sub-region, enabled or not (for another placement's area) */
	static @Nullable Box enclosingBox(SchematicPlacement placement, boolean anyRegion) {
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		boolean any = false;
		try {
			for (Box b : placement.getSubRegionBoxes(anyRegion ? SubRegionPlacement.RequiredEnabled.ANY : SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
				BlockPos a = b.getPos1(), c = b.getPos2();
				if (a == null || c == null)
					continue;
				any = true;
				x0 = Math.min(x0, Math.min(a.getX(), c.getX()));
				y0 = Math.min(y0, Math.min(a.getY(), c.getY()));
				z0 = Math.min(z0, Math.min(a.getZ(), c.getZ()));
				x1 = Math.max(x1, Math.max(a.getX(), c.getX()));
				y1 = Math.max(y1, Math.max(a.getY(), c.getY()));
				z1 = Math.max(z1, Math.max(a.getZ(), c.getZ()));
			}
		} catch (Throwable ignored) {
		}
		if (any)
			return new Box(new BlockPos(x0, y0, z0), new BlockPos(x1, y1, z1), "minestructor");
		Box e = placement.getEclosingBox();
		return e != null && e.getPos1() != null && e.getPos2() != null ? e : null;
	}

	/** Every block type in the last analysed schematic. */
	public static Set<Block> lastTypes() {
		return lastTypes;
	}

	public static @Nullable MaterialReport analyze(SchematicPlacement placement) {
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		LocalPlayer player = mc.player;
		WorldSchematic schematicWorld = SchematicWorldHandler.getSchematicWorld();
		if (level == null || player == null || schematicWorld == null)
			return null;

		MaterialCache cache = MaterialCache.getInstance();
		Map<Item, Integer> needed = new HashMap<>();
		List<MaterialReport.Pending> specials = new ArrayList<>();
		List<MaterialReport.Pending> toFinish = new ArrayList<>();
		List<MaterialReport.Pending> regular = new ArrayList<>();
		Set<Block> multiPart = new HashSet<>();
		Set<BlockState> breakStates = new HashSet<>();
		Set<Block> types = new HashSet<>();
		List<MaterialReport.Pending> strayCands = new ArrayList<>();
		int total = 0, placed = 0, wrong = 0, unloaded = 0;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

		for (Box box : placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
			BlockPos a = box.getPos1(), b = box.getPos2();
			if (a == null || b == null)
				continue;
			int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
			int minY = Math.min(a.getY(), b.getY()), maxY = Math.max(a.getY(), b.getY());
			int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());

			for (int y = minY; y <= maxY; y++) {
				for (int x = minX; x <= maxX; x++) {
					for (int z = minZ; z <= maxZ; z++) {
						pos.set(x, y, z);
						if (!level.isLoaded(pos)) {
							unloaded++;
							continue;
						}
						BlockState expected = schematicWorld.getBlockState(pos);
						if (expected.isAir()) {
							BlockState here = level.getBlockState(pos);
							if (!here.isAir() && strayKind(here))
								strayCands.add(new MaterialReport.Pending(pos.immutable(), here, here.getBlock().asItem()));
							continue;
						}
						if (SkippedItems.leftOut(placement, expected))
							continue; // Water, lava, the dragon egg, and items the player skipped: not part of the build
						types.add(expected.getBlock());
						// Paths and farmland can't be placed: they're dirt finished with a shovel or a hoe
						// (FinishJob, after the regular blocks). Dirt (or grass) already there waits for that.
						if (NonSurvival.enabled() && NonSurvival.finishable(expected)) {
							total++;
							BlockState actual = level.getBlockState(pos);
							if (actual.is(expected.getBlock())) {
								placed++;
								continue;
							}
							boolean isFarmland = expected.is(net.minecraft.world.level.block.Blocks.FARMLAND);
							// Farmland with no water near it (now or in the schematic) would dry back to dirt:
							// dirt is as good as it gets there.
							if (isFarmland && NonSurvival.dirtLike(actual) && !NonSurvival.waterNear(level, schematicWorld, pos)) {
								placed++;
								continue;
							}
							if (NonSurvival.dirtLike(actual)) {
								toFinish.add(new MaterialReport.Pending(pos.immutable(), expected, isFarmland ? net.minecraft.world.item.Items.WOODEN_HOE
										: net.minecraft.world.item.Items.WOODEN_SHOVEL));
								continue;
							}
							// Nothing there yet: place dirt first (a regular block for Baritone).
							BlockState dirt = net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
							if (!actual.isAir() && !actual.canBeReplaced()) {
								wrong++;
								if (breakStates.size() < 64)
									breakStates.add(actual);
							}
							needed.merge(net.minecraft.world.item.Items.DIRT, 1, Integer::sum);
							if (regular.size() < MaterialReport.MAX_PENDING_REGULAR)
								regular.add(new MaterialReport.Pending(pos.immutable(), dirt, net.minecraft.world.item.Items.DIRT));
							continue;
						}
						// Non-survival blocks (option): built as something close, or skipped (NonSurvival).
						BlockState original = expected;
						if (NonSurvival.enabled()) {
							BlockState sub = NonSurvival.substitute(expected);
							if (sub == null)
								continue; // barrier, bedrock...: not part of the build
							expected = sub;
						}

						// Two-part blocks: count once, at the part you place with the item.
						if (MultiBlocks.isMultiPart(expected)) {
							multiPart.add(expected.getBlock());
							if (!MultiBlocks.isPrimary(expected))
								continue;
							total++;
							BlockPos partner = MultiBlocks.partnerPos(pos, expected);
							BlockState partnerExpected = schematicWorld.getBlockState(partner);
							// (user decision: "for doors, it doesn't have to pass the correct state test to count as
							// complete; every time it resets it had to 'complete' the build again, which was just closing the
							// doors"): whether a door is open or closed doesn't count.
							boolean ok = MultiBlocks.matches(level.getBlockState(pos), expected, true)
									&& MultiBlocks.matches(level.getBlockState(partner), partnerExpected, true);
							if (ok) {
								placed++;
								continue;
							}
							ItemStack stack = cache.getRequiredBuildItemForState(expected);
							if (stack != null && !stack.isEmpty()) {
								needed.merge(stack.getItem(), 1, Integer::sum);
								specials.add(new MaterialReport.Pending(pos.immutable(), expected, stack.getItem()));
							}
							continue;
						}

						// (user decision: "disregard double slabs and accept their planks in their place, same
						// wood; normal slabs are still slabs"): a double slab is built as its full block (spruce
						// planks for a double spruce slab, cobblestone for a double cobblestone slab...). A real double
						// slab already there counts as done too. Placed by Minestructor; Baritone skips the slab kind.
						BlockState full = fullBlockFor(expected);
						if (full != null) {
							multiPart.add(expected.getBlock());
							total++;
							BlockState actualHere = level.getBlockState(pos);
							if (PlacementPlanner.plannedMatch(actualHere, expected) || actualHere.getBlock() == full.getBlock()) {
								placed++;
								continue;
							}
							ItemStack stack = cache.getRequiredBuildItemForState(full);
							if (stack != null && !stack.isEmpty()) {
								needed.merge(stack.getItem(), 1, Integer::sum);
								specials.add(new MaterialReport.Pending(pos.immutable(), full, stack.getItem()));
							}
							continue;
						}

						// Torches, signs, banners, heads...: the item picks standing vs. wall, which Baritone can't
						// predict. Minestructor places these itself (Baritone is told to skip them).
						if (PlacementSim.itemDecidesPlacement(expected.getBlock()) || PlacementSim.orientationMatters(expected) || thinPost(expected)) {
							multiPart.add(expected.getBlock());
							total++;
							BlockState here = level.getBlockState(pos);
							// A trapdoor/gate that's right but open where it should be closed (or the other way
							// round) is still to do: the placer right-clicks it. (Doors don't count,.)
							if (PlacementPlanner.plannedMatch(here, expected) && !(Doors.toggleable(expected) && Doors.wrongOnlyOpen(here, expected))
									&& ChestPairs.ok(level, pos, here, expected)) { // A single half only while its partner isn't there
								placed++;
								continue;
							}
							ItemStack stack = cache.getRequiredBuildItemForState(expected);
							if (stack != null && !stack.isEmpty()) {
								needed.merge(stack.getItem(), stack.getCount(), Integer::sum);
								specials.add(new MaterialReport.Pending(pos.immutable(), expected, stack.getItem()));
							}
							continue;
						}

						total++;
						BlockState actual = level.getBlockState(pos);
						// (grass that spread onto the substituted dirt counts too)
						// (grass that grew over the build's dirt counts too, inside plannedMatch:)
						if (PlacementPlanner.plannedMatch(actual, expected) || (original != expected && PlacementPlanner.plannedMatch(actual, original))) {
							placed++;
							continue;
						}
						if (!actual.isAir() && !actual.canBeReplaced()) {
							wrong++;
							if (breakStates.size() < 64)
								breakStates.add(actual);
						}
						ItemStack stack = cache.getRequiredBuildItemForState(expected);
						if (stack != null && !stack.isEmpty()) {
							needed.merge(stack.getItem(), stack.getCount(), Integer::sum);
							if (regular.size() < MaterialReport.MAX_PENDING_REGULAR)
								regular.add(new MaterialReport.Pending(pos.immutable(), expected, stack.getItem()));
						}
					}
				}
			}
		}

		Map<Item, Integer> have = inventoryCounts(player);
		Map<Item, Integer> missing = new HashMap<>();
		for (Map.Entry<Item, Integer> e : needed.entrySet()) {
			int short_ = e.getValue() - have.getOrDefault(e.getKey(), 0);
			if (short_ > 0)
				missing.put(e.getKey(), short_);
		}

		lastTypes = types;
		// Only blocks of the build's own kinds (what the bot carries for it) count as strays.
		Set<Block> kinds = new HashSet<>(types);
		for (Block t : types) {
			BlockState full = fullBlockFor(t.defaultBlockState().hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE)
					? t.defaultBlockState().setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE,
							net.minecraft.world.level.block.state.properties.SlabType.DOUBLE)
					: t.defaultBlockState());
			if (full != null)
				kinds.add(full.getBlock()); // planks for a double slab
		}
		lastKinds = kinds;
		List<MaterialReport.Pending> strays = new ArrayList<>();
		for (MaterialReport.Pending s : strayCands)
			if (isStray(placement, s.state()))
				strays.add(s);
		return new MaterialReport(placement.getName(), total, placed, wrong, unloaded, MaterialReport.sortedCopy(needed), MaterialReport.sortedCopy(missing),
				specials, regular, multiPart, breakStates, toFinish, strays);
	}

	/**
	 * Item counts over the whole player inventory container (including armour and offhand slots,
	 * unlike {@link MenuClicker#counts}). Used for the "missing" calculation.
	 */
	public static Map<Item, Integer> inventoryCounts(LocalPlayer player) {
		Map<Item, Integer> have = new HashMap<>();
		Inventory inv = player.getInventory();
		for (int i = 0; i < inv.getContainerSize(); i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty())
				have.merge(s.getItem(), s.getCount(), Integer::sum);
		}
		return have;
	}
}
