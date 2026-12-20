package net.travelboy.minestructor.bot;

import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Blocks a build leaves out: the ones nobody builds with, and the items the player skipped on the Materials page.
 *
 * <h2>What</h2>
 * <ul>
 *   <li><b>Never built</b> ({@link #neverBuilt}): water, lava (any level) and the dragon egg. Always left out, whatever
 *       the options (user, 21:15: "for blocks like the dragon egg, the builder doesnt build those. like water and lava,
 *       we dont build with those, they just get skipped").</li>
 *   <li><b>Skipped by the player</b> ({@link #isSkipped}): per build (placement name and origin, as
 *       {@link BuildController#buildKey}), from the "Skip" button on the Materials page (user, 21:15: "on the materials
 *       page when it builds there should be a button that skips that item"). Saved in the world's folder
 *       ({@code skipped-items.json}), so it holds across restarts; "Unskip" puts the item back.</li>
 * </ul>
 * A left-out block isn't part of the build at all: {@link PlacementReader} doesn't count it (not needed, not to
 * place, not in the total), and {@link BaritoneProfile} adds it to Baritone's {@code buildSkipBlocks}, so the
 * material list, the planner, the placer and Baritone all agree.
 *
 * <h2>Porting notes</h2>
 * Blocks are matched by registry path (never-built) and items by registry id (skipped).
 */
final class SkippedItems {
	private static final Set<String> NEVER_BUILT = Set.of("water", "lava", "dragon_egg");
	private static final String FILE_NAME = "skipped-items.json";

	/** The build whose skip list is loaded, and that list. */
	private static @Nullable String loadedKey;
	private static final Set<Item> skipped = new LinkedHashSet<>();

	private SkippedItems() {
	}

	/** Water, lava and the dragon egg: never built. */
	static boolean neverBuilt(BlockState s) {
		return NEVER_BUILT.contains(BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath());
	}

	/** True if this block is left out of the build {@code p}: never built, or its item skipped by the player. */
	static boolean leftOut(@Nullable SchematicPlacement p, BlockState s) {
		if (neverBuilt(s))
			return true;
		Item item = s.getBlock().asItem();
		return p != null && item != net.minecraft.world.item.Items.AIR && isSkipped(p, item);
	}

	/** True if the player skipped {@code item} for the build {@code p}. */
	static boolean isSkipped(SchematicPlacement p, Item item) {
		load(p);
		return skipped.contains(item);
	}

	/** The items skipped for the build {@code p}, in the order they were skipped. */
	static List<Item> skippedFor(SchematicPlacement p) {
		load(p);
		return new ArrayList<>(skipped);
	}

	/** Skips {@code item} for the build {@code p} (true) or puts it back (false), and saves. */
	static void set(SchematicPlacement p, Item item, boolean skip) {
		load(p);
		boolean changed = skip ? skipped.add(item) : skipped.remove(item);
		if (!changed)
			return;
		com.google.gson.JsonObject root = readFile();
		com.google.gson.JsonArray a = new com.google.gson.JsonArray();
		for (Item it : skipped)
			a.add(BuiltInRegistries.ITEM.getKey(it).toString());
		if (a.isEmpty())
			root.remove(BuildController.buildKey(p));
		else
			root.add(BuildController.buildKey(p), a);
		writeFile(root);
		Journal.log("build", "{} {} for {}", skip ? "skipping" : "no longer skipping", MaterialReport.itemName(item), BuildController.buildKey(p));
	}

	/** Blocks Baritone's builder should leave out for the build {@code p} (never built, and the skipped items' blocks). */
	static List<Block> skipBlocks(@Nullable SchematicPlacement p) {
		List<Block> out = new ArrayList<>();
		for (Block b : BuiltInRegistries.BLOCK) {
			if (NEVER_BUILT.contains(BuiltInRegistries.BLOCK.getKey(b).getPath()))
				out.add(b);
			else if (p != null && b.asItem() != net.minecraft.world.item.Items.AIR && isSkipped(p, b.asItem()))
				out.add(b);
		}
		return out;
	}

	private static void load(SchematicPlacement p) {
		String key = WorldStore.dir() + "|" + BuildController.buildKey(p); // (the same placement name in another world is another build)
		if (key.equals(loadedKey))
			return;
		loadedKey = key;
		skipped.clear();
		if (readFile().get(BuildController.buildKey(p)) instanceof com.google.gson.JsonArray a)
			for (com.google.gson.JsonElement el : a) {
				ResourceLocation id = ResourceLocation.tryParse(el.getAsString());
				if (id != null)
					BuiltInRegistries.ITEM.getOptional(id).ifPresent(skipped::add);
			}
	}

	/** Forgets the loaded list (another world: its own file). */
	static void reset() {
		loadedKey = null;
		skipped.clear();
	}

	private static com.google.gson.JsonObject readFile() {
		java.nio.file.Path f = WorldStore.file(FILE_NAME);
		if (f == null || !java.nio.file.Files.exists(f))
			return new com.google.gson.JsonObject();
		try (java.io.Reader r = java.nio.file.Files.newBufferedReader(f)) {
			com.google.gson.JsonElement e = com.google.gson.JsonParser.parseReader(r);
			return e instanceof com.google.gson.JsonObject o ? o : new com.google.gson.JsonObject();
		} catch (Exception e) {
			return new com.google.gson.JsonObject();
		}
	}

	private static void writeFile(com.google.gson.JsonObject root) {
		java.nio.file.Path f = WorldStore.file(FILE_NAME);
		if (f == null)
			return;
		try {
			java.nio.file.Files.createDirectories(f.getParent());
			try (java.io.Writer w = java.nio.file.Files.newBufferedWriter(f)) {
				new com.google.gson.Gson().toJson(root, w);
			}
		} catch (Exception ignored) {
		}
	}
}
