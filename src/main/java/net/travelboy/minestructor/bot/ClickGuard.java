package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.travelboy.minestructor.MinestructorMod;

import org.jetbrains.annotations.Nullable;

/**
 * The last check before any right-click that puts a block down, and before any right-click meant to open or
 * shut a door, gate or trapdoor.
 *
 * <h2>Why</h2>
 * User, 21:55-22:03: "it has several wrongly placed blocks, a stair, another stair, and a trapdoor... shouldn't they
 * have gotten removed? how did it happen and then not even get caught", "-78 -60 50 is where the wrong trapdoor and stair
 * are", "and there's a stairs inside the house even". The world file showed five blocks of the build's own kinds in spots
 * the schematic leaves empty: a spruce trapdoor and a spruce stair stacked in front of the front door (-79 -59/-58 50), a
 * spruce stair at -83 -57 51, a dark oak stair at -82 -46 42 (where a temporary support had been planned two seconds before
 * the stair beside it went in) and a lantern at -75 -53 38. No placement in the logs ever targeted those spots: they are
 * where dirt was meant to go (supports, steps, pillar blocks) or the face in front of a door. Three of the clicks that put
 * dirt down (the cleanup's dirt, the build's supports, the pillar under the bot's feet) clicked with whatever was in the
 * hand once they got there, picked a moment or a whole turn earlier, and two of the door/trapdoor right-clicks happened
 * while the bot was still crouched from placing, and a crouched right-click with a block in the hand puts the block
 * against the door instead of using it.
 *
 * <h2>What</h2>
 * <ul>
 *   <li>{@link #place}: before a click that should put {@code item} (or, for null, climbing dirt) at {@code target}:
 *       the item must be in the hand (it's selected again if it isn't), and the game's own placement code must put the
 *       block exactly at {@code target} (a click on the face of a block that isn't there, or on grass or snow, puts it
 *       somewhere else). If either fails there's no click.</li>
 *   <li>{@link #toggle}: before a right-click meant to use a door, gate or trapdoor: that block must still be there, and
 *       the bot must not be crouching with a block in the hand (the crouch is let go and the click waits a tick).</li>
 * </ul>
 *
 * <h2>Porting notes</h2>
 * {@code BlockPlaceContext(Level, Player, InteractionHand, ItemStack, BlockHitResult)}, {@code BlockItem#updatePlacementContext},
 * {@code Player#isSecondaryUseActive}.
 */
final class ClickGuard {
	private ClickGuard() {
	}

	/** How many clicks it stopped (for the log). */
	static int stopped = 0;

	/**
	 * True if a right-click with {@code hit} now puts {@code item} (null: a climbing-dirt item) at {@code target}, after
	 * selecting the item again if the hand holds something else. {@code who}: for the log.
	 */
	static boolean place(Level level, LocalPlayer player, BlockHitResult hit, BlockPos target, @Nullable Item item, String who) {
		ItemStack held = player.getMainHandItem();
		boolean right = item != null ? held.is(item) : !held.isEmpty() && Scaffold.isScaffoldItem(held.getItem());
		if (!right) {
			Item want = item;
			if (want == null)
				for (Item it : Scaffold.items())
					if (net.travelboy.minestructor.compat.Inv.has(player.getInventory(), st -> st.is(it))) {
						want = it;
						break;
					}
			if (want == null || !BlockPlacer.selectItem(player, want))
				return refuse(who, target, "holding " + held.getItem() + ", not " + (item != null ? item : "climbing dirt"));
			held = player.getMainHandItem();
		}
		if (!(held.getItem() instanceof BlockItem bi))
			return refuse(who, target, "holding " + held.getItem() + ", which isn't a block");
		BlockPos lands = landsAt(level, player, bi, held, hit);
		if (lands == null)
			return refuse(who, target, "the game wouldn't place anything with that click");
		if (!lands.equals(target))
			return refuse(who, target, "the click would put it at " + BlockPlacer.fmt(lands) + " (clicked " + BlockPlacer.fmt(hit.getBlockPos()) + " " + hit.getDirection() + ")");
		return true;
	}

	/** Where the game puts the block for this click: the clicked block itself if it can be replaced, else the cell in front of the face (null: nowhere). */
	static @Nullable BlockPos landsAt(Level level, LocalPlayer player, BlockItem item, ItemStack stack, BlockHitResult hit) {
		BlockPlaceContext ctx = new BlockPlaceContext(level, player, InteractionHand.MAIN_HAND, stack, hit);
		BlockPlaceContext upd = item.updatePlacementContext(ctx);
		return upd == null ? null : upd.getClickedPos();
	}

	/**
	 * True if a right-click with {@code hit} now uses the door, gate or trapdoor there (and can't put a block down). If the
	 * bot is crouching with a block in the hand, the crouch is let go and this says no for now (try again next tick).
	 */
	static boolean toggle(Minecraft mc, LocalPlayer player, BlockHitResult hit, String who) {
		Level level = player.level();
		if (!Doors.toggleable(level.getBlockState(hit.getBlockPos())))
			return refuse(who, hit.getBlockPos(), "there's no door, gate or trapdoor there any more");
		ItemStack held = player.getMainHandItem();
		boolean couldPlace = !held.isEmpty() && held.getItem() instanceof BlockItem;
		if (couldPlace && (player.isSecondaryUseActive() || player.isShiftKeyDown() || mc.options.keyShift.isDown())) {
			mc.options.keyShift.setDown(false); // a crouched click would put the held block against it
			return false;
		}
		return true;
	}

	private static boolean refuse(String who, BlockPos target, String why) {
		stopped++;
		MinestructorMod.LOGGER.info("Minestructor {}: no click for {}: {}", who, BlockPlacer.fmt(target), why);
		return false;
	}
}
