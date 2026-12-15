package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;

import java.util.Set;

/**
 * Which hotbar slot an item from the main inventory goes into: no fixed slots for tools, food or
 * blocks, just a rotation, so the hotbar holds whatever was used most recently.
 *
 * <h2>What</h2>
 * {@link #bring} moves an inventory slot onto the hotbar and returns the hotbar index. It picks the
 * first empty rotating slot, else the one used longest ago, never one the caller says it still needs
 * ({@code keep}). Nothing is pinned: a tool pushed out is swapped back in the moment it's needed
 * ({@link ToolManager#swapInWhileBreaking}). {@link #tick} marks whatever slot is selected as used, so items Baritone picks itself
 * ({@code autoTool}, blocks for the builder) count too and aren't pushed out mid-job.
 * <p>
 * Rotating slots are 2-8 (indexes 1-7). Slot 1 (index 0) and slot 9 (index 8) are Baritone's: with
 * {@code allowInventory} on, Baritone puts its best pickaxe in slot 1 and its scaffolding dirt in
 * slot 9, every tick it isn't moving. Putting anything else there just makes it swap straight back
 * (an apple/dirt ping-pong seen in testing), so the rotation stays out of those two.
 *
 * <h2>Why</h2>
 * Test feedback: "why are certain hotbar slots reserved for certain items? It should just be
 * in rotation and switch to whatever it needs." Tools were forced into slots 6-8 and food into 1-5,
 * and placing used vanilla's {@code getSuitableHotbarSlot()}, which ignores both, so a block could
 * push out the pickaxe that was about to be needed, and food and tools fought over slots.
 *
 * <h2>Porting notes</h2>
 * {@code Inventory#getSelectedSlot()/setSelectedSlot()}, {@code ContainerInput.SWAP} on the player's
 * inventory menu (menu slots 9-35 = inventory 9-35; button = hotbar index). Only works while no other
 * container is open (the server rejects it otherwise).
 */
final class Hotbar {
	/** First and last rotating hotbar index (0 and 8 are Baritone's pickaxe and scaffolding slots). */
	static final int FIRST = 1, LAST = 7;
	/** When each hotbar index was last used (a tick-ish counter, higher = more recent). */
	private static final long[] lastUsed = new long[9];
	private static long clock = 0;

	private Hotbar() {
	}

	/** Called every client tick: the selected slot counts as used. */
	static void tick(LocalPlayer p) {
		if (p == null)
			return;
		ToolManager.swapInWhileBreaking(p); // The right tool comes up from the inventory when digging starts
		touch(p.getInventory().getSelectedSlot());
	}

	/** Marks a hotbar index as just used. */
	static void touch(int hotbar) {
		if (hotbar >= 0 && hotbar < 9)
			lastUsed[hotbar] = ++clock;
	}

	/**
	 * Puts inventory slot {@code invSlot} on the hotbar (if it isn't already) and returns its hotbar
	 * index, or -1 if every rotating slot is in {@code keep}. Does not change the selected slot.
	 */
	static int bring(LocalPlayer p, int invSlot, Set<Integer> keep) {
		Minecraft mc = Minecraft.getInstance();
		if (Inventory.isHotbarSlot(invSlot)) {
			touch(invSlot);
			return invSlot;
		}
		if (mc.gameMode == null || invSlot < 0)
			return -1;
		Inventory inv = p.getInventory();
		int pick = -1;
		for (int i = FIRST; i <= LAST && pick < 0; i++)
			if (!keep.contains(i) && inv.getItem(i).isEmpty())
				pick = i;
		if (pick < 0) {
			long oldest = Long.MAX_VALUE;
			for (int i = FIRST; i <= LAST; i++)
				if (!keep.contains(i) && i != inv.getSelectedSlot() && lastUsed[i] < oldest) {
					oldest = lastUsed[i];
					pick = i;
				}
		}
		if (pick < 0)
			return -1;
		mc.gameMode.handleContainerInput(p.inventoryMenu.containerId, invSlot, pick, ContainerInput.SWAP, p);
		touch(pick);
		return pick;
	}

	/** {@link #bring} and select it. Returns whether the hand now holds that slot's item. */
	static boolean bringAndSelect(LocalPlayer p, int invSlot) {
		int h = bring(p, invSlot, Set.of());
		if (h < 0)
			return false;
		p.getInventory().setSelectedSlot(h);
		return true;
	}
}
