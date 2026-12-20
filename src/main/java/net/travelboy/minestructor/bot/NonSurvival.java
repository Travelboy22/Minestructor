package net.travelboy.minestructor.bot;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Blocks a survival player can't get (or only with great trouble), and what a build does about them
 * when the "Non-survival blocks" option ({@link BotConfig#substituteImpossible}) is on.
 *
 * <h2>Why</h2>
 * Feature request: "blocks that are nearly impossible to get, like grass blocks, should just be
 * replaced with dirt; barriers and bedrock skipped." Without this the project paused forever waiting
 * for blocks no survival player can make.
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li><b>Built as something close</b> ({@link #substitute}): grass, mycelium, podzol, path and
 *       farmland as dirt; infested stone (and its variants) as the plain block; budding amethyst as
 *       an amethyst block; petrified oak slab as an oak slab (same half). Properties shared by both
 *       blocks (a slab's half, a pillar's axis) are carried over. Grass that later spreads onto
 *       that dirt still counts as correct.</li>
 *   <li><b>Skipped</b> (counted as done, never placed): barrier, bedrock, light, structure blocks
 *       and voids, jigsaw, command blocks, test blocks, portals and portal frames, end gateway,
 *       spawners, trial spawners, vaults, reinforced deepslate, moving pistons, fire, frosted ice,
 *       bubble columns.</li>
 * </ul>
 * The same rules are used twice: by {@link PlacementReader} (what's still needed, what counts as
 * done) and by {@link BaritoneProfile} (Baritone's {@code buildSubstitutes},
 * {@code buildValidSubstitutes} and {@code buildSkipBlocks}), so the material count and the builder
 * always agree.
 *
 * <h2>Paths and farmland</h2>
 * Neither can be placed as a block: {@link #finishable} ones are built as dirt (by Baritone), then
 * turned into a path with a shovel or into farmland with a hoe by {@link FinishJob}, patch by patch.
 * Farmland only when water is within 4 blocks (or will be, per the schematic); without any, it would
 * dry back to dirt, so dirt counts as done there.
 *
 * <h2>Porting notes</h2>
 * Blocks are matched by registry path, so names that don't exist in a version are simply ignored.
 */
final class NonSurvival {
	private static final Set<String> SKIP = Set.of("barrier", "bedrock", "light", "structure_block", "structure_void", "jigsaw", "command_block", "chain_command_block",
			"repeating_command_block", "test_block", "test_instance_block", "nether_portal", "end_portal", "end_portal_frame", "end_gateway", "spawner", "trial_spawner",
			"vault", "reinforced_deepslate", "moving_piston", "fire", "soul_fire", "frosted_ice", "bubble_column");
	private static final Map<String, String> SUBSTITUTE = Map.of("grass_block", "dirt", "mycelium", "dirt", "podzol", "dirt", "dirt_path", "dirt", "farmland", "dirt",
			"budding_amethyst", "amethyst_block", "petrified_oak_slab", "oak_slab");

	private NonSurvival() {
	}

	/** True when non-survival blocks are substituted or skipped (the option). */
	static boolean enabled() {
		return BotConfig.substituteImpossible;
	}

	/**
	 * What to build instead of {@code s}: {@code s} itself when it's obtainable, another state when it
	 * has a close substitute, or null when it's skipped.
	 */
	static @Nullable BlockState substitute(BlockState s) {
		Block b = s.getBlock();
		String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
		if (SKIP.contains(path))
			return null;
		Block to = replacement(path);
		if (to == null)
			return s;
		BlockState out = to.defaultBlockState();
		for (Property<?> p : s.getProperties())
			if (out.hasProperty(p))
				out = copy(s, out, p);
		return out;
	}

	/** The replacement block for a block id path, or null. */
	private static @Nullable Block replacement(String path) {
		String to = SUBSTITUTE.get(path);
		if (to == null && path.startsWith("infested_"))
			to = path.substring("infested_".length());
		if (to == null)
			return null;
		return BuiltInRegistries.BLOCK.getOptional(ResourceLocation.withDefaultNamespace(to)).orElse(null);
	}

	private static <T extends Comparable<T>> BlockState copy(BlockState from, BlockState to, Property<T> p) {
		return to.setValue(p, from.getValue(p));
	}

	/** True for blocks that are dirt finished with a tool: dirt path (shovel) and farmland (hoe). */
	static boolean finishable(BlockState s) {
		return s.is(Blocks.DIRT_PATH) || s.is(Blocks.FARMLAND);
	}

	/** Dirt and the blocks a shovel or hoe turns into a path or farmland just the same. */
	static boolean dirtLike(BlockState s) {
		return s.is(Blocks.DIRT) || s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.COARSE_DIRT) || s.is(Blocks.ROOTED_DIRT) || s.is(Blocks.PODZOL) || s.is(Blocks.MYCELIUM);
	}

	/**
	 * True if water is (or will be, per the schematic) within farmland range of {@code pos}: 4 blocks
	 * sideways, same level or one up, like vanilla's moisture check.
	 */
	static boolean waterNear(net.minecraft.world.level.Level level, net.minecraft.world.level.@Nullable Level schematic, net.minecraft.core.BlockPos pos) {
		for (net.minecraft.core.BlockPos q : net.minecraft.core.BlockPos.betweenClosed(pos.offset(-4, 0, -4), pos.offset(4, 1, 4))) {
			if (level.getFluidState(q).is(net.minecraft.tags.FluidTags.WATER))
				return true;
			if (schematic != null && schematic.getFluidState(q).is(net.minecraft.tags.FluidTags.WATER))
				return true;
		}
		return false;
	}

	/** Blocks Baritone should treat as done (the skipped ones). */
	static List<Block> skipBlocks() {
		List<Block> out = new ArrayList<>();
		for (Block b : BuiltInRegistries.BLOCK)
			if (SKIP.contains(BuiltInRegistries.BLOCK.getKey(b).getPath()))
				out.add(b);
		return out;
	}

	/** Baritone's {@code buildSubstitutes}: block → what to build instead. */
	static Map<Block, List<Block>> substitutes() {
		Map<Block, List<Block>> out = new LinkedHashMap<>();
		for (Block b : BuiltInRegistries.BLOCK) {
			Block to = replacement(BuiltInRegistries.BLOCK.getKey(b).getPath());
			if (to != null && to != Blocks.AIR)
				out.put(b, List.of(to));
		}
		return out;
	}

	/**
	 * Baritone's {@code buildValidSubstitutes}: block → blocks that count as correct in its place (the
	 * substitute and itself). Wherever dirt counts, grass that spread onto it counts too
	 * ({@link #grassOk}).
	 *
	 * @param all false = only the dirt rule (the option is off: nothing is substituted, but grass
	 *            growing over the build's dirt still isn't "wrong")
	 */
	static Map<Block, List<Block>> validSubstitutes(boolean all) {
		Map<Block, List<Block>> out = new LinkedHashMap<>();
		if (all)
			for (Map.Entry<Block, List<Block>> e : substitutes().entrySet()) {
				List<Block> ok = new ArrayList<>(List.of(e.getValue().get(0), e.getKey()));
				if (ok.contains(Blocks.DIRT))
					for (Block g : SPREADS_ONTO_DIRT)
						if (!ok.contains(g))
							ok.add(g);
				out.put(e.getKey(), ok);
			}
		// Every soil block accepts every other soil block in its place, for Baritone too.
		for (Block soil : SOIL) {
			List<Block> ok = new ArrayList<>(out.getOrDefault(soil, List.of()));
			for (Block b : SOIL)
				if (!ok.contains(b))
					ok.add(b);
			out.put(soil, ok);
		}
		return out;
	}

	/** Blocks that grow over dirt by themselves (grass, mycelium). */
	private static final List<Block> SPREADS_ONTO_DIRT = List.of(Blocks.GRASS_BLOCK, Blocks.MYCELIUM);

	/**
	 * True when the schematic wants dirt and the world has grass (or mycelium) there: it spread onto the
	 * dirt the bot placed (or was already there). Counts as done, so the bot never breaks it to put dirt
	 * back. Feature request: "if dirt is part of the build and it turns to grass while it's being built,
	 * it shouldn't worry about it."
	 */
	static boolean grassOk(BlockState actual, BlockState expected) {
		// (feature request: "if the schematic has grass and there's dirt there, or vice versa, it should be
		// ok with that and not clear it"): dirt, grass, mycelium, podzol and coarse dirt all count as each other,
		// whichever way round, with the non-survival option on or off. (Paths and farmland stay their own thing.)
		return SOIL.contains(actual.getBlock()) && SOIL.contains(expected.getBlock());
	}

	/** Ground that counts as interchangeable. */
	static final List<Block> SOIL = List.of(Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.MYCELIUM, Blocks.PODZOL, Blocks.COARSE_DIRT);
}
