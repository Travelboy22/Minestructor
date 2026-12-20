package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.selection.AreaSelection;
import fi.dy.masa.litematica.selection.Box;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Puts a generated house in the world as a Litematica schematic and placement.
 *
 * <p>The house itself comes from {@link MedievalHouse} (the medieval generator; it replaced the simulator's simple
 * boxes of), designed on a background thread behind {@link HouseGenScreen}'s loading bar. This class does the
 * parts that need the game, on the game thread:
 * <ul>
 *   <li>{@link #sampleTerrain}: before designing, how far the ground drops at each column round the player (so the stone
 *       foundation goes down to the ground on a slope, and paths and flowers only go where there's ground);</li>
 *   <li>{@link #place}: block-state strings to {@link BlockState}s ({@link #parse}), turned so the house lies in front of
 *       the player with its door facing them ({@link BlockState#rotate} turns facings, axes and connections), written as
 *       {@code schematics/minestructor/house_<seed>.litematic}, loaded, placed so the spot in front of the steps is where
 *       the player stood, and selected for building.</li>
 * </ul>
 */
final class HouseGenerator {
	private HouseGenerator() {
	}

	/** The turn that makes the house (built facing north, lying to the south) lie the way the player faces. */
	static Rotation rotationFor(Direction face) {
		return switch (face) {
			case SOUTH -> Rotation.NONE;
			case WEST -> Rotation.CLOCKWISE_90;
			case NORTH -> Rotation.CLOCKWISE_180;
			default -> Rotation.COUNTERCLOCKWISE_90; // east
		};
	}

	/** (x, y, z) turned about the vertical axis the way {@link BlockState#rotate} turns facings. */
	static BlockPos turn(BlockPos p, Rotation r) {
		return switch (r) {
			case NONE -> p;
			case CLOCKWISE_90 -> new BlockPos(-p.getZ(), p.getY(), p.getX());
			case CLOCKWISE_180 -> new BlockPos(-p.getX(), p.getY(), -p.getZ());
			case COUNTERCLOCKWISE_90 -> new BlockPos(p.getZ(), p.getY(), -p.getX());
		};
	}

	static final int TERRAIN_R = 40;

	/**
	 * How far the ground drops below the player's feet at each column within {@link #TERRAIN_R} (world axes): 0 when
	 * there's solid ground right under feet level (or higher ground), else the air blocks before ground (up to 8).
	 */
	static int[][] sampleTerrain(ClientLevel level, BlockPos feet) {
		int n = TERRAIN_R * 2 + 1;
		int[][] drop = new int[n][n];
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -TERRAIN_R; dx <= TERRAIN_R; dx++)
			for (int dz = -TERRAIN_R; dz <= TERRAIN_R; dz++) {
				int d = 0;
				for (int down = 1; down <= 8; down++) {
					m.set(feet.getX() + dx, feet.getY() - down, feet.getZ() + dz);
					BlockState s = level.getBlockState(m);
					if (!s.getCollisionShape(level, m).isEmpty() || !s.getFluidState().isEmpty())
						break;
					d++;
				}
				drop[dx + TERRAIN_R][dz + TERRAIN_R] = d;
			}
		return drop;
	}

	/** The terrain as the designer sees it: offsets in house axes, turned to world axes and looked up. */
	static MedievalHouse.Terrain terrainFor(int[][] drop, Rotation rot) {
		return (dx, dz) -> {
			BlockPos w = turn(new BlockPos(dx, 0, dz), rot);
			int ix = w.getX() + TERRAIN_R, iz = w.getZ() + TERRAIN_R;
			if (ix < 0 || iz < 0 || ix >= drop.length || iz >= drop.length)
				return -1;
			return drop[ix][iz];
		};
	}

	private static final Map<String, BlockState> PARSED = new HashMap<>();

	/** "minecraft:spruce_stairs[facing=north,half=bottom]" to a block state (unknown properties are left default). */
	static BlockState parse(String s) {
		BlockState cached = PARSED.get(s);
		if (cached != null)
			return cached;
		int br = s.indexOf('[');
		String id = br < 0 ? s : s.substring(0, br);
		ResourceLocation key = ResourceLocation.tryParse(id);
		Block block = key == null ? null : BuiltInRegistries.BLOCK.getOptional(key).orElse(null);
		BlockState st = block == null ? Blocks.AIR.defaultBlockState() : block.defaultBlockState();
		if (block != null && br >= 0)
			for (String kv : s.substring(br + 1, s.length() - 1).split(",")) {
				int eq = kv.indexOf('=');
				if (eq < 0)
					continue;
				Property<?> p = block.getStateDefinition().getProperty(kv.substring(0, eq));
				if (p != null)
					st = withValue(st, p, kv.substring(eq + 1));
			}
		PARSED.put(s, st);
		return st;
	}

	private static <T extends Comparable<T>> BlockState withValue(BlockState s, Property<T> p, String v) {
		return p.getValue(v).map(val -> s.setValue(p, val)).orElse(s);
	}

	/** Writes the design as a schematic, places it in front of the player and selects it. Returns the chat message. */
	static String place(MedievalHouse.Result res, Rotation rot, BlockPos feet) {
		Map<BlockPos, BlockState> turned = new HashMap<>();
		for (Map.Entry<Long, String> e : res.blocks.entrySet()) {
			long k = e.getKey();
			BlockState st = parse(e.getValue());
			if (st.isAir())
				continue;
			turned.put(turn(new BlockPos(MedievalHouse.unpackX(k), MedievalHouse.unpackY(k), MedievalHouse.unpackZ(k)), rot), st.rotate(rot));
		}
		if (turned.isEmpty())
			return "The design came out empty.";
		int mnx = Integer.MAX_VALUE, mny = Integer.MAX_VALUE, mnz = Integer.MAX_VALUE, mxx = Integer.MIN_VALUE, mxy = Integer.MIN_VALUE, mxz = Integer.MIN_VALUE;
		for (BlockPos p : turned.keySet()) {
			mnx = Math.min(mnx, p.getX());
			mny = Math.min(mny, p.getY());
			mnz = Math.min(mnz, p.getZ());
			mxx = Math.max(mxx, p.getX());
			mxy = Math.max(mxy, p.getY());
			mxz = Math.max(mxz, p.getZ());
		}
		int sx = mxx - mnx + 1, sy = mxy - mny + 1, sz = mxz - mnz + 1;
		String name = "house_" + res.seed;

		AreaSelection sel = new AreaSelection();
		sel.setName("Minestructor house " + res.seed);
		sel.addSubRegionBox(new Box(BlockPos.ZERO, new BlockPos(sx - 1, sy - 1, sz - 1), name), false);
		sel.setExplicitOrigin(BlockPos.ZERO);
		LitematicaSchematic schem = LitematicaSchematic.createEmptySchematic(sel, "Minestructor");
		if (schem == null)
			return "Couldn't create the schematic.";
		LitematicaBlockStateContainer c = schem.getSubRegionContainer(name);
		if (c == null)
			return "Couldn't create the schematic's region.";
		for (Map.Entry<BlockPos, BlockState> e : turned.entrySet()) {
			BlockPos p = e.getKey();
			c.set(p.getX() - mnx, p.getY() - mny, p.getZ() - mnz, e.getValue());
		}
		schem.getMetadata().setTotalBlocks(turned.size());
		schem.getMetadata().setDescription("Minestructor: " + res.description + " (seed " + res.seed + ")");

		Path dir = DataManager.getSchematicsBaseDirectory().toPath().resolve("minestructor"); // older Litematica: File
		try {
			Files.createDirectories(dir);
		} catch (Exception ex) {
			return "Couldn't make the folder " + dir + ": " + ex.getMessage();
		}
		if (!schem.writeToFile(dir.toFile(), name, true))
			return "Couldn't save " + name + ".litematic.";
		Path file = dir.resolve(name + LitematicaSchematic.FILE_EXTENSION);
		LitematicaSchematic loaded = SchematicHolder.getInstance().getOrLoad(file.toFile());
		if (loaded == null)
			loaded = schem;

		// The spot in front of the steps (the design's anchor) goes where the player stands.
		BlockPos anchor = turn(new BlockPos(res.anchorX, res.anchorY, res.anchorZ), rot);
		BlockPos origin = feet.offset(mnx - anchor.getX(), mny - anchor.getY(), mnz - anchor.getZ());
		SchematicPlacement placement = SchematicPlacement.createFor(loaded, origin, "Minestructor house " + res.seed, true, true);
		DataManager.getSchematicPlacementManager().addSchematicPlacement(placement, true);
		BuildController.choose(placement);
		String what = res.description.substring(0, 1).toUpperCase() + res.description.substring(1);
		return what + " (" + turned.size() + " blocks, " + sx + "×" + sz + ", the best of " + res.candidates + " designs), in front of you. Saved as schematics/minestructor/"
				+ name + ".litematic and selected: press Start to build it.";
	}
}
