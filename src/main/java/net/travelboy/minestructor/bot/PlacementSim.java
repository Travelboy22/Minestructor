package net.travelboy.minestructor.bot;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.HangingSignItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.StandingAndWallBlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;

import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * Predicts exactly what a block item would place for a given click, by asking the item itself
 * (the same code the game runs when you right-click).
 *
 * <h2>Why</h2>
 * Some items decide the block themselves rather than the block deciding its state: torches,
 * signs, banners and heads choose between a standing and a wall block; hanging signs choose
 * ceiling vs wall; scaffolding, candles and modded items have custom logic. Asking only the
 * block's {@code getStateForPlacement} (as Baritone does) gets these wrong. This class calls the
 * protected {@code BlockItem#getPlacementState(BlockPlaceContext)} via reflection.
 *
 * <h2>Fallback</h2>
 * If the reflective call is unavailable (method renamed in a future version), {@link #manual}
 * reproduces the vanilla rules for standing/wall items and plain blocks. A warning is logged once.
 *
 * <h2>Porting notes</h2>
 * NeoForge runs with Mojang's official names at runtime, so the method name
 * {@code getPlacementState} works in dev and production. If Mojang renames it, update
 * {@link #method()}; the fallback keeps the mod working meanwhile, just with less accuracy for
 * unusual items. {@code Item.BY_BLOCK} maps blocks to their items (used to find wall variants).
 */
public final class PlacementSim {
	/** Cached reflective handle to {@code BlockItem#getPlacementState}, looked up once. */
	private static @Nullable Method getPlacementState;
	private static boolean lookedUp = false;
	/** Cache: standing item -> its wall block (e.g. torch -> wall_torch). */
	private static final Map<Item, Block> wallBlocks = new HashMap<>();

	private PlacementSim() {
	}

	/**
	 * The state this click would produce at {@code target}, or null if it wouldn't place anything
	 * there (e.g. the click would place into a different block, or the space can't be replaced).
	 * Uses the player's CURRENT rotation, which the planner sets temporarily before calling.
	 */
	/**
	 * The sneak state the click will really be made with, when it isn't the player's right now (null: the player's
	 * own). A chest joins a neighbour or not depending on it, and the planner works out clicks before the bot crouches (or
	 * stands up) for them. Set only around a planning call, and put back to null after.
	 */
	static @Nullable Boolean forcedSneak;

	/** A placement context with a fixed sneak state. A named class, not an anonymous one: javac 17 rejects the anonymous
	 * subclass when the superclass constructor's parameter names clash with its synthetic ones. */
	private static final class SneakContext extends BlockPlaceContext {
		private final boolean sneaking;

		SneakContext(Level level, LocalPlayer player, ItemStack stack, BlockHitResult hit, boolean sneaking) {
			super(level, player, InteractionHand.MAIN_HAND, stack, hit);
			this.sneaking = sneaking;
		}

		@Override
		public boolean isSecondaryUseActive() {
			return sneaking;
		}
	}

	public static @Nullable BlockState predict(Level level, LocalPlayer player, BlockItem item, ItemStack stack, BlockHitResult hit, BlockPos target) {
		Boolean forced = forcedSneak;
		BlockPlaceContext ctx = forced == null ? new BlockPlaceContext(level, player, InteractionHand.MAIN_HAND, stack, hit)
				: new SneakContext(level, player, stack, hit, forced);
		if (!ctx.canPlace())
			return null;
		BlockPlaceContext updated = item.updatePlacementContext(ctx);
		if (updated == null || !updated.getClickedPos().equals(target))
			return null;

		// The item's own logic. (Skipped if the player is standing in the spot right now, because the real
		// check would refuse to place into the player; we'll be standing elsewhere when we actually place.)
		Method m = method();
		if (m != null && !player.getBoundingBox().intersects(new AABB(target))) {
			try {
				return (BlockState) m.invoke(item, updated);
			} catch (Exception e) {
				// fall through to the copy of the rules below
			}
		}
		return manual(level, item, updated, target);
	}

	/**
	 * A copy of the game's rules, used only if the item's own method can't be called. For
	 * standing/wall items it walks the nearest looking directions like vanilla
	 * {@code StandingAndWallBlockItem} does.
	 */
	private static @Nullable BlockState manual(Level level, BlockItem item, BlockPlaceContext ctx, BlockPos target) {
		if (item instanceof StandingAndWallBlockItem) {
			Block wall = wallBlockOf(item);
			Direction attach = item instanceof HangingSignItem ? Direction.UP : Direction.DOWN;
			BlockState wallState = wall != null ? wall.getStateForPlacement(ctx) : null;
			for (Direction d : ctx.getNearestLookingDirections()) {
				if (d == attach.getOpposite())
					continue;
				BlockState possible = d == attach ? item.getBlock().getStateForPlacement(ctx) : wallState;
				if (possible != null && possible.canSurvive(level, target))
					return possible;
			}
			return null;
		}
		BlockState s = item.getBlock().getStateForPlacement(ctx);
		return s != null && s.canSurvive(level, target) ? s : null;
	}

	/**
	 * The wall version of a torch/sign/banner/head item: the other block registered to the same item
	 * in {@code Item.BY_BLOCK}. (Null results aren't cached by computeIfAbsent, which only costs a
	 * rescan for items without a wall form; this path is only used by the fallback.)
	 */
	private static @Nullable Block wallBlockOf(BlockItem item) {
		return wallBlocks.computeIfAbsent(item, it -> {
			for (Map.Entry<Block, Item> e : Item.BY_BLOCK.entrySet())
				if (e.getValue() == it && e.getKey() != item.getBlock())
					return e.getKey();
			return null;
		});
	}

	/**
	 * True for blocks whose item decides the placed state (standing/wall items, or items registered to
	 * a different block). Baritone can't predict these, so {@link BuildController} routes them to
	 * {@link BlockPlacer} as "special" blocks.
	 */
	/**
	 * True for states whose direction is decided by how they're placed: stairs, logs and pillars, slabs
	 * (top or bottom), trapdoors, fence gates, furnaces and anything else with a facing, axis, half or
	 * attach-face property.
	 * (test feedback: stairs placed at the wrong angle, broken and re-placed in a loop). Baritone's
	 * builder can't aim these reliably, so they go to {@link BlockPlacer} like the other "special"
	 * blocks. It asks the game's own placement code which click gives the exact state.
	 */
	public static boolean orientationMatters(net.minecraft.world.level.block.state.BlockState s) {
		if (s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE))
			return s.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE) != net.minecraft.world.level.block.state.properties.SlabType.DOUBLE;
		return s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.AXIS)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_AXIS)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.ATTACH_FACE)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING_HOPPER)
				|| s.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.ROTATION_16);
	}

	public static boolean itemDecidesPlacement(Block block) {
		Item item = Item.BY_BLOCK.get(block);
		return item instanceof StandingAndWallBlockItem || (item instanceof BlockItem bi && bi.getBlock() != block);
	}

	/** Looks up (once) and returns the reflective placement method, or null if unavailable. */
	private static @Nullable Method method() {
		if (!lookedUp) {
			lookedUp = true;
			try {
				Method m = BlockItem.class.getDeclaredMethod("getPlacementState", BlockPlaceContext.class);
				m.setAccessible(true);
				getPlacementState = m;
			} catch (Throwable t) {
				MinestructorMod.LOGGER.warn("Minestructor: couldn't use the game's own placement check, using a copy of the rules instead", t);
			}
		}
		return getPlacementState;
	}
}
