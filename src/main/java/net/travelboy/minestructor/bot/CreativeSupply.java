package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

/**
 * Creative mode: takes whatever the build needs straight from the creative inventory, exactly like
 * picking it from the creative menu.
 *
 * <h2>How</h2>
 * Uses the vanilla creative-slot packet ({@code MultiPlayerGameMode#handleCreativeModeItemAdd}),
 * which the server only accepts from players in creative mode. The client inventory is updated
 * immediately as well so the item can be selected the same tick. Hotbar index 8 is reserved for
 * dirt (scaffolding), the rest is filled with the items the next layers need
 * ({@link #stockHotbar}).
 * <p>
 * Active only when the user picked "Creative" in the menu AND the player really is in creative
 * with infinite materials ({@link #canUse()}).
 *
 * <h2>Porting notes</h2>
 * Inventory-menu slot numbers: 36-44 are the hotbar (used by the creative packet).
 * {@code Inventory.getSelectionSize()} is the hotbar size (9).
 */
public final class CreativeSupply {
	/** Hotbar slot kept for dirt scaffolding. */
	/** Hotbar index kept for dirt scaffolding. */
	private static final int DIRT_SLOT = 8;

	private CreativeSupply() {
	}

	/** True if the player is in creative and the bot was told to use creative mode. */
	public static boolean active() {
		return BuildController.creativeMode() && canUse();
	}

	/** True if the player is actually in creative (the server only accepts creative items then). */
	public static boolean canUse() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		return p != null && mc.gameMode != null && mc.gameMode.getPlayerMode().isCreative() && p.hasInfiniteMaterials();
	}

	/**
	 * Puts a full stack of the item in the hotbar (if it isn't there already) and returns its hotbar
	 * index, or -1 if creative supply can't be used. Prefers an empty slot, else overwrites the
	 * selected one (never the dirt slot unless the item is dirt).
	 */
	public static int give(Item item) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.gameMode == null || !canUse() || item == Items.AIR)
			return -1;
		Inventory inv = p.getInventory();
		for (int i = 0; i < Inventory.getSelectionSize(); i++)
			if (inv.getItem(i).is(item))
				return i;
		int slot = -1;
		for (int i = 0; i < Inventory.getSelectionSize(); i++) {
			if (i != DIRT_SLOT && inv.getItem(i).isEmpty()) {
				slot = i;
				break;
			}
		}
		if (slot < 0)
			slot = item == Items.DIRT ? DIRT_SLOT : (inv.getSelectedSlot() == DIRT_SLOT ? 0 : inv.getSelectedSlot());
		put(slot, item);
		return slot;
	}

	/**
	 * Fills the hotbar with the items Baritone is about to need (most-used first),
	 * keeping the last slot for dirt.
	 */
	public static boolean stockHotbar(List<Item> wanted) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || !canUse())
			return false;
		boolean changed = false;
		Inventory inv = p.getInventory();
		List<Item> missing = new ArrayList<>();
		for (Item item : wanted) {
			boolean present = false;
			for (int i = 0; i < Inventory.getSelectionSize(); i++)
				if (inv.getItem(i).is(item))
					present = true;
			if (!present && !missing.contains(item))
				missing.add(item);
		}
		// Replace slots that hold things we don't currently need.
		int slot = 0;
		for (Item item : missing) {
			while (slot < DIRT_SLOT && wanted.contains(inv.getItem(slot).getItem()) && !inv.getItem(slot).isEmpty())
				slot++;
			if (slot >= DIRT_SLOT)
				break;
			put(slot++, item);
			changed = true;
		}
		if (!inv.getItem(DIRT_SLOT).is(Items.DIRT))
			put(DIRT_SLOT, Items.DIRT);
		return changed;
	}

	/** Sets a hotbar slot to a full stack of the item, locally and on the server (creative packet). */
	private static void put(int hotbarSlot, Item item) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.gameMode == null)
			return;
		ItemStack stack = new ItemStack(item);
		stack.setCount(stack.getMaxStackSize());
		p.getInventory().setItem(hotbarSlot, stack.copy());
		// Inventory-menu slots 36-44 are the hotbar.
		mc.gameMode.handleCreativeModeItemAdd(stack, 36 + hotbarSlot);
	}
}
