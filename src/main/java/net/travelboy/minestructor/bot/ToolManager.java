package net.travelboy.minestructor.bot;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Makes sure the right tool is on the hotbar before anything gets broken: a shovel for dirt, a
 * pickaxe for stone, a diamond (or better) pickaxe for obsidian, and so on.
 *
 * <h2>How</h2>
 * For each distinct block type to break, picks the inventory item that (1) can harvest it
 * ({@code isCorrectToolForDrops}) and then (2) mines it fastest ({@code getDestroySpeed}), ignoring
 * tools within 10 durability of breaking (same threshold as Baritone's item saver). Tools that are
 * only in the main inventory are swapped into the hotbar rotation ({@link Hotbar}, No fixed
 * tool slots). Baritone's {@code autoTool} then selects the right one while mining.
 * <p>
 * If nothing can harvest a block that needs a tool, the player is warned once per block type per
 * build (very slow mining, and possibly no drop).
 */
public final class ToolManager {
	/** Block types already warned about this build. */
	private static final Set<Block> warned = new HashSet<>();

	private ToolManager() {
	}

	/** Forget earlier warnings (call at the start of a build). */
	public static void reset() {
		warned.clear();
	}

	/**
	 * Puts the best tool for each of these blocks on the hotbar (if it isn't already there). Does
	 * nothing in creative (instant breaking) or for unbreakable blocks. Uses SWAP clicks on the
	 * player's inventory menu, so call it while no container is open.
	 */
	public static void prepareFor(Collection<BlockState> toBreak) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.gameMode == null || toBreak.isEmpty() || p.getAbilities().instabuild)
			return; // creative breaks everything instantly
		Inventory inv = p.getInventory();

		// Best tool (by mining speed, then by whether it gets the drop) for each block type.
		Set<Integer> wantedSlots = new LinkedHashSet<>();
		Set<Block> seen = new HashSet<>();
		for (BlockState state : toBreak) {
			if (state.isAir() || !seen.add(state.getBlock()) || state.getDestroySpeed(p.level(), p.blockPosition()) < 0)
				continue;
			int best = -1;
			float bestSpeed = 1.0f; // bare hand
			boolean bestCorrect = !state.requiresCorrectToolForDrops();
			for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
				ItemStack s = inv.getItem(i);
				if (s.isEmpty() || nearlyBroken(s))
					continue;
				float speed = s.getDestroySpeed(state);
				boolean correct = s.isCorrectToolForDrops(state);
				// Between two equal tools, the more worn one first, so worn tools get used up.
				boolean moreWorn = best >= 0 && speed == bestSpeed && s.getDamageValue() > inv.getItem(best).getDamageValue();
				if ((correct && !bestCorrect) || (correct == bestCorrect && (speed > bestSpeed || moreWorn))) {
					best = i;
					bestSpeed = speed;
					bestCorrect = correct;
				}
			}
			if (best >= 0)
				wantedSlots.add(best);
			if (state.requiresCorrectToolForDrops() && !bestCorrect && warned.add(state.getBlock()))
				BuildController.say(Component.literal("I don't have the right tool for " + state.getBlock().getName().getString()
						+ "; breaking it will be very slow" + (state.getDestroySpeed(p.level(), p.blockPosition()) > 20 ? " (a diamond pickaxe or better is needed)" : "") + ".")
						.withStyle(ChatFormatting.YELLOW));
		}

		// Move tools that aren't on the hotbar yet into the hotbar rotation (no fixed tool slots),
		// never pushing out another tool this same job needs.
		Set<Integer> keep = new HashSet<>();
		for (int slot : wantedSlots)
			if (Inventory.isHotbarSlot(slot))
				keep.add(slot);
		for (int slot : wantedSlots)
			if (!Inventory.isHotbarSlot(slot)) {
				int h = Hotbar.bring(p, slot, keep);
				if (h < 0)
					break;
				keep.add(h);
			}
	}

	/**
	 * {@link #prepareFor} for every block in the box from {@code a} to {@code b} (inclusive), so
	 * whatever digs there next (Baritone's {@code clearArea}) finds the right tool on the hotbar.
	 * (test feedback: "it mined stone with seeds"): a pickaxe that had ended up in the main
	 * inventory (a fresh craft, a restock) was never moved to the hotbar before mining or digging,
	 * so Baritone, which only picks from the hotbar, dug with whatever was in hand.
	 */
	public static void prepareForArea(net.minecraft.core.BlockPos a, net.minecraft.core.BlockPos b) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null)
			return;
		List<BlockState> states = new ArrayList<>();
		for (net.minecraft.core.BlockPos q : net.minecraft.core.BlockPos.betweenClosed(a, b)) {
			if (states.size() > 512)
				break;
			states.add(mc.level.getBlockState(q));
		}
		prepareFor(states);
	}

	/**
	 * (test feedback: "it's using a pickaxe to mine dirt"; "the tools don't have to stay in the hotbar,
	 * they can just be swapped in when needed, why weren't they being swapped"): Baritone's autoTool only picks
	 * from the hotbar, and nothing brought a tool up from the main inventory once digging had started (only
	 * {@link #prepareFor}, before some jobs). Called every client tick: while the player is breaking a block,
	 * if the best tool for it is in the main inventory, it's swapped into the hotbar rotation ({@link Hotbar})
	 * and selected, so autoTool keeps it for the rest of the dig. Once per block (so it can't fight Baritone),
	 * never with a screen open, never in creative.
	 */
	static void swapInWhileBreaking(LocalPlayer p) {
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.core.BlockPos pos = mc.gameMode == null || mc.level == null || mc.gui.screen() != null || p.getAbilities().instabuild || !mc.gameMode.isDestroying()
				? null : destroyPos(mc);
		if (pos == null) {
			lastSwapFor = null;
			return;
		}
		if (pos.equals(lastSwapFor))
			return;
		lastSwapFor = pos;
		BlockState state = mc.level.getBlockState(pos);
		Inventory inv = p.getInventory();
		int best = bestToolSlot(p, inv, state);
		if (best < 0 || Inventory.isHotbarSlot(best))
			return; // already on the hotbar (autoTool picks it) or nothing better than a hand
		ItemStack held = inv.getItem(inv.getSelectedSlot());
		if (!held.isEmpty() && held.getDestroySpeed(state) >= inv.getItem(best).getDestroySpeed(state) && (held.isCorrectToolForDrops(state) || !state.requiresCorrectToolForDrops()))
			return; // what's in hand is as good
		int h = Hotbar.bring(p, best, java.util.Set.of());
		if (h >= 0)
			inv.setSelectedSlot(h);
	}

	/**
	 * The block being broken right now: the game mode's own {@code destroyBlockPos} (by reflection; the camera's
	 * crosshair isn't it while Baritone turns only the bot, not the camera), else the crosshair block.
	 */
	private static net.minecraft.core.@org.jspecify.annotations.Nullable BlockPos destroyPos(Minecraft mc) {
		try {
			if (destroyField == null) {
				destroyField = net.minecraft.client.multiplayer.MultiPlayerGameMode.class.getDeclaredField("destroyBlockPos");
				destroyField.setAccessible(true);
			}
			Object v = destroyField.get(mc.gameMode);
			if (v instanceof net.minecraft.core.BlockPos bp)
				return bp.immutable();
		} catch (Throwable ignored) {
			// fall back to the crosshair
		}
		return mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK ? hit.getBlockPos() : null;
	}

	private static java.lang.reflect.@org.jspecify.annotations.Nullable Field destroyField;

	/** The block {@link #swapInWhileBreaking} last acted on (once per block). */
	private static net.minecraft.core.@org.jspecify.annotations.Nullable BlockPos lastSwapFor;

	/** Inventory index of the best usable tool for {@code state} (the same choice as {@link #prepareFor}), or -1. */
	private static int bestToolSlot(LocalPlayer p, Inventory inv, BlockState state) {
		int best = -1;
		float bestSpeed = 1.0f;
		boolean bestCorrect = !state.requiresCorrectToolForDrops();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty() || nearlyBroken(s))
				continue;
			float speed = s.getDestroySpeed(state);
			boolean correct = s.isCorrectToolForDrops(state);
			if ((correct && !bestCorrect) || (correct == bestCorrect && speed > bestSpeed)) {
				best = i;
				bestSpeed = speed;
				bestCorrect = correct;
			}
		}
		return bestSpeed > 1.0f || (bestCorrect && state.requiresCorrectToolForDrops()) ? best : -1;
	}

	/**
	 * A tool with no uses left. Tools used to be left alone with 10 or fewer uses (Baritone's
	 * item saver, now off), which left a pile of almost-used-up tools; now they're used until they break.
	 */
	private static boolean nearlyBroken(ItemStack s) {
		return s.isDamageableItem() && s.getMaxDamage() - s.getDamageValue() <= 0;
	}
}
