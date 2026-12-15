package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A strict check of the whole build against the schematic, block for block and property for property.
 *
 * <h2>Why</h2>
 * User, 21:55-21:56: "it has several wrongly placed blocks, a stair, another stair, and a trapdoor... even if they were
 * placed wrongly, shouldn't they have gotten removed? how did it happen and then not even get caught". The build's own
 * count ({@link PlacementReader}, through {@link PlacementPlanner#plannedMatch}) leaves out on purpose what one click can't
 * set (a stair's corner shape, open/closed, waterlogging...), and said 0 to go while Litematica showed three blocks wrong.
 * This check doesn't leave anything out, except what the world always works out by itself (redstone power, fence and
 * wall connections, leaf distance, snowy grass), so whatever the count lets through shows up in the log with what was
 * wanted, what's there and which properties differ.
 *
 * <h2>When</h2>
 * At the start of every build round and when a build finishes ({@link BuildController}); at most 40 lines a time.
 *
 * <h2>Also</h2>
 * Blocks of the build standing where the schematic has nothing ("extra", {@link PlacementReader#isStray}); a
 * double slab built as its full block (the user's choice) is right.
 */
final class BuildAudit {
	private BuildAudit() {
	}

	/** Properties the world sets by itself: a difference in these alone is never wrong. */
	private static final Set<Property<?>> WORLD_SET = Set.of(BlockStateProperties.POWERED, BlockStateProperties.POWER, BlockStateProperties.OCCUPIED,
			BlockStateProperties.DISTANCE, BlockStateProperties.PERSISTENT, BlockStateProperties.SNOWY, BlockStateProperties.NORTH, BlockStateProperties.EAST,
			BlockStateProperties.SOUTH, BlockStateProperties.WEST, BlockStateProperties.UP, BlockStateProperties.NORTH_WALL, BlockStateProperties.EAST_WALL,
			BlockStateProperties.SOUTH_WALL, BlockStateProperties.WEST_WALL, BlockStateProperties.NORTH_REDSTONE, BlockStateProperties.EAST_REDSTONE,
			BlockStateProperties.SOUTH_REDSTONE, BlockStateProperties.WEST_REDSTONE);

	/** One block that isn't what the schematic has. */
	record Diff(BlockPos pos, BlockState want, BlockState found, List<String> props) {
	}

	/** Every block of {@code p} that differs from the schematic in more than what the world sets itself. */
	static List<Diff> run(SchematicPlacement p) {
		List<Diff> out = new ArrayList<>();
		Level level = Minecraft.getInstance().level;
		WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
		if (level == null || sw == null)
			return out;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (Box box : p.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
			BlockPos a = box.getPos1(), b = box.getPos2();
			if (a == null || b == null)
				continue;
			for (int y = Math.min(a.getY(), b.getY()); y <= Math.max(a.getY(), b.getY()); y++)
				for (int x = Math.min(a.getX(), b.getX()); x <= Math.max(a.getX(), b.getX()); x++)
					for (int z = Math.min(a.getZ(), b.getZ()); z <= Math.max(a.getZ(), b.getZ()); z++) {
						m.set(x, y, z);
						if (!level.isLoaded(m))
							continue;
						BlockState want = sw.getBlockState(m);
						if (want.isAir()) {
							BlockState found = level.getBlockState(m);
							if (PlacementReader.isStray(p, found)) // A block of the build where nothing belongs
								out.add(new Diff(m.immutable(), want, found, List.of("extra")));
							continue;
						}
						if (SkippedItems.leftOut(p, want))
							continue;
						if (NonSurvival.enabled()) {
							BlockState sub = NonSurvival.substitute(want);
							if (sub == null)
								continue;
							want = sub;
						}
						BlockState found = level.getBlockState(m);
						if (found == want || NonSurvival.grassOk(found, want))
							continue;
						BlockState full = PlacementReader.fullBlockFor(want); // A double slab is built as its full block
						if (full != null && found.getBlock() == full.getBlock())
							continue;
						List<String> props = new ArrayList<>();
						if (found.getBlock() != want.getBlock())
							props.add("block");
						else
							for (Property<?> prop : want.getProperties())
								if (!WORLD_SET.contains(prop) && found.hasProperty(prop) && !found.getValue(prop).equals(want.getValue(prop)))
									props.add(prop.getName());
						if (!props.isEmpty())
							out.add(new Diff(m.immutable(), want, found, props));
					}
		}
		return out;
	}

	/** Runs the check and writes what it finds to the journal ({@code why}: when). */
	static List<Diff> log(SchematicPlacement p, String why) {
		List<Diff> d = run(p);
		if (d.isEmpty()) {
			Journal.log("build", "audit ({}): every block matches the schematic", why);
			return d;
		}
		Journal.log("build", "audit ({}): {} block{} differ{} from the schematic:", why, d.size(), d.size() == 1 ? "" : "s", d.size() == 1 ? "s" : "");
		for (int i = 0; i < d.size() && i < 40; i++) {
			Diff x = d.get(i);
			Journal.log("build", "  {} wants {} found {} ({})", BlockPlacer.fmt(x.pos()), x.want(), x.found(), String.join(", ", x.props()));
		}
		return d;
	}
}
