package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Locale;

/**
 * Workstation types and helpers: which block is which, how fast each furnace type cooks, and what
 * each can smelt.
 * <p>
 * Smeltability comes from the client's synced recipe property sets
 * ({@code level.recipeAccess().propertySet(FURNACE_INPUT / BLAST_FURNACE_INPUT / SMOKER_INPUT)}),
 * which the server sends to every client regardless of which recipes the player has unlocked, so
 * this works for all items including modded ones.
 *
 * <h2>Porting notes</h2>
 * {@code RecipePropertySet} and {@code recipeAccess()} were introduced in 1.21.2 when recipes
 * stopped being fully synced to clients; older versions would read the recipe manager instead.
 */
public final class Stations {
	/** Workstation kinds with display names; {@link #id()} is the lower-case name stored in base.json. */
	public enum Type {
		FURNACE("Furnace", "furnaces"), BLAST_FURNACE("Blast furnace", "blast furnaces"), SMOKER("Smoker", "smokers"), CRAFTING_TABLE("Crafting table",
				"crafting tables"), STONECUTTER("Stonecutter", "stonecutters"), SMITHING_TABLE("Smithing table", "smithing tables"), ANVIL("Anvil", "anvils"), BED("Bed", "beds");

		public final String label;
		public final String plural;

		Type(String label, String plural) {
			this.label = label;
			this.plural = plural;
		}

		/** "1 furnace" / "3 furnaces". */
		public String count(int n) {
			return n + " " + (n == 1 ? label.toLowerCase(Locale.ROOT) : plural);
		}

		/** True for the three smelting blocks. */
		public boolean isFurnace() {
			return this == FURNACE || this == BLAST_FURNACE || this == SMOKER;
		}

		public String id() {
			return name().toLowerCase(Locale.ROOT);
		}

		public static @Nullable Type byId(String id) {
			for (Type t : values())
				if (t.id().equals(id))
					return t;
			return null;
		}
	}

	private Stations() {
	}

	/** The workstation type of a block state, or null if it isn't one (lit and unlit furnaces both count). */
	public static @Nullable Type typeOf(BlockState s) {
		if (s.is(Blocks.FURNACE))
			return Type.FURNACE;
		if (s.is(Blocks.BLAST_FURNACE))
			return Type.BLAST_FURNACE;
		if (s.is(Blocks.SMOKER))
			return Type.SMOKER;
		if (s.is(Blocks.CRAFTING_TABLE))
			return Type.CRAFTING_TABLE;
		if (s.is(Blocks.STONECUTTER))
			return Type.STONECUTTER;
		if (s.is(Blocks.SMITHING_TABLE))
			return Type.SMITHING_TABLE;
		if (s.is(BlockTags.ANVIL))
			return Type.ANVIL;
		if (s.getBlock() instanceof net.minecraft.world.level.block.BedBlock)
			return Type.BED; // both halves; registration normalizes to the head (see normalize)
		return null;
	}

	/**
	 * The position a workstation is registered under: for a bed, always its HEAD half (so the two
	 * halves of one bed are never registered twice); everything else is itself.
	 */
	public static BlockPos normalize(BlockState s, BlockPos pos) {
		if (s.getBlock() instanceof net.minecraft.world.level.block.BedBlock && s.hasProperty(net.minecraft.world.level.block.BedBlock.PART)
				&& s.getValue(net.minecraft.world.level.block.BedBlock.PART) == net.minecraft.world.level.block.state.properties.BedPart.FOOT)
			return pos.relative(s.getValue(net.minecraft.world.level.block.BedBlock.FACING)).immutable();
		return pos.immutable();
	}

	/** Ticks to cook one item: 200 in a furnace, 100 in a blast furnace or smoker (vanilla values). */
	public static int cookTicks(Type t) {
		return t == Type.FURNACE ? 200 : 100;
	}

	/** The recipe type a furnace type cooks. */
	private static net.minecraft.world.item.crafting.RecipeType<? extends net.minecraft.world.item.crafting.AbstractCookingRecipe> recipeType(Type t) {
		return switch (t) {
			case BLAST_FURNACE -> net.minecraft.world.item.crafting.RecipeType.BLASTING;
			case SMOKER -> net.minecraft.world.item.crafting.RecipeType.SMOKING;
			default -> net.minecraft.world.item.crafting.RecipeType.SMELTING;
		};
	}

	/** True if this furnace type accepts the item as an ingredient (1.21.1: a recipe of its type takes it). */
	public static boolean canSmeltIn(Level level, Type t, ItemStack stack) {
		if (!t.isFurnace() || stack.isEmpty())
			return false;
		return level.getRecipeManager().getRecipeFor(recipeType(t), new net.minecraft.world.item.crafting.SingleRecipeInput(stack), level).isPresent();
	}

	/** Anything that can go in a regular furnace, blast furnace or smoker. */
	public static boolean smeltable(Level level, ItemStack stack) {
		return canSmeltIn(level, Type.FURNACE, stack) || canSmeltIn(level, Type.BLAST_FURNACE, stack) || canSmeltIn(level, Type.SMOKER, stack);
	}

	/**
	 * The set workstations of a kind that still exist (in loaded chunks), nearest first.
	 * Ones that are gone are removed from the list.
	 */
	public static List<BlockPos> live(List<Type> types) {
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		List<BlockPos> out = new ArrayList<>();
		if (level == null || mc.player == null)
			return out;
		for (Map.Entry<BlockPos, Type> e : BaseData.stations().entrySet()) {
			if (!types.contains(e.getValue()) || !level.isLoaded(e.getKey()))
				continue;
			Type now = typeOf(level.getBlockState(e.getKey()));
			if (now != e.getValue()) {
				BaseData.removeStation(e.getKey());
				continue;
			}
			out.add(e.getKey());
		}
		BlockPos feet = mc.player.blockPosition();
		out.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
		return out;
	}
}
