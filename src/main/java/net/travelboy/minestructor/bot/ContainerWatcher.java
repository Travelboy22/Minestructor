package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * Keeps the bot's memory of chests and furnaces up to date whenever a known one is opened, by the
 * bot or by the player.
 *
 * <h2>How</h2>
 * A container window doesn't say which block it belongs to, so this class links them:
 * <ol>
 *   <li>{@link #onRightClickBlock} (NeoForge client event) notes the position of a right-clicked
 *       chest/barrel/workstation. The note expires after 60 ticks.</li>
 *   <li>{@link #tick()}: when a chest or furnace menu opens while a note exists, that menu is bound
 *       to the noted position. Every 10 ticks while open, and once more when it closes, a snapshot
 *       is recorded: chest contents go to {@link BaseData#remember} / {@link StorageChests#remember}
 *       (whichever lists contain that chest, either half of a double chest), and furnaces go to
 *       {@link BaseData#noteFurnace} (in use = input or output not empty).</li>
 * </ol>
 * Windows opened without a right-click (server commands, plugins) are ignored because their
 * position is unknown. Snapshots wait until the server has sent the contents ({@code stateId != 0},
 * or 40 ticks).
 */
public final class ContainerWatcher {
	/** Last right-clicked container position (and its age in ticks), waiting for its window to open. */
	private static @Nullable BlockPos clicked;
	private static int clickedAge = 0;
	/** The position and menu of the window currently being watched. */
	private static @Nullable BlockPos open;
	private static int openId = -1;
	private static @Nullable AbstractContainerMenu openMenu;
	/** Ticks since the watched window opened (snapshot every 10). */
	private static int timer = 0;

	private ContainerWatcher() {
	}

	/** Remembers which container the local player just right-clicked. */
	public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
		if (!event.getLevel().isClientSide() || event.getEntity() != Minecraft.getInstance().player)
			return;
		BlockPos p = event.getPos();
		var state = event.getLevel().getBlockState(p);
		if (StorageChests.isStorage(state) || Stations.typeOf(state) != null) {
			clicked = p.immutable();
			clickedAge = 0;
		}
	}

	/** Binds newly opened windows to their block and snapshots their contents (see class comment). */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null) {
			clicked = open = null;
			openMenu = null;
			openId = -1;
			return;
		}
		if (clicked != null && ++clickedAge > 60)
			clicked = null;

		AbstractContainerMenu menu = player.containerMenu;
		boolean watched = menu.containerId != 0 && (menu instanceof ChestMenu || menu instanceof AbstractFurnaceMenu);
		if (watched) {
			if (open == null || menu.containerId != openId) {
				if (clicked == null)
					return; // a window we don't know the position of (e.g. opened by a plugin command)
				open = clicked;
				clicked = null;
				openId = menu.containerId;
				openMenu = menu;
				timer = 0;
			}
			if (++timer % 10 == 0)
				snapshot(mc.level, menu);
		} else if (open != null) {
			// Just closed: record the final state as last seen.
			if (openMenu != null)
				snapshot(mc.level, openMenu);
			open = null;
			openMenu = null;
			openId = -1;
		}
	}

	/** Records the window's current contents into whichever lists know its block. */
	private static void snapshot(Level level, AbstractContainerMenu menu) {
		BlockPos at = open;
		if (at == null || (menu.getStateId() == 0 && timer < 40))
			return; // contents haven't arrived from the server yet
		if (menu instanceof AbstractFurnaceMenu furnace) {
			if (BaseData.isStation(at))
				BaseData.noteFurnace(at, inUse(furnace));
			return;
		}
		if (!(menu instanceof ChestMenu chest))
			return;
		Map<Item, Integer> items = read(chest);
		BlockPos base = ChestSelector.registeredIn(level, at, BaseData.chests());
		if (base != null)
			BaseData.remember(base, items);
		BlockPos storage = ChestSelector.registeredIn(level, at, StorageChests.list());
		if (storage != null)
			StorageChests.remember(storage, items);
	}

	/** Something is smelting, waiting to smelt, or waiting to be collected. */
	static boolean inUse(AbstractFurnaceMenu menu) {
		return !menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem().isEmpty() || !menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem().isEmpty();
	}

	/** Item totals in the container part of a chest menu (not the player's inventory rows). */
	static Map<Item, Integer> read(ChestMenu menu) {
		Map<Item, Integer> items = new HashMap<>();
		int slots = menu.getRowCount() * 9;
		for (int i = 0; i < slots; i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (!s.isEmpty())
				items.merge(s.getItem(), s.getCount(), Integer::sum);
		}
		return items;
	}
}
