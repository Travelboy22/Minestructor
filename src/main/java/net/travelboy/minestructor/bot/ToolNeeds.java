package net.travelboy.minestructor.bot;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;

/**
 * Which kind of tool a Survival task wears out, and whether one is still left ({@link BotConfig#stopNoTools}).
 * Axes for trees, pumpkins and melons; shovels for sand, gravel, clay and dirt; pickaxes for stone and ores; nothing for
 * what a hand breaks just as fast (sugar cane, flowers). Tools are used until they break, so "left" means one
 * still in the inventory.
 */
final class ToolNeeds {
	private ToolNeeds() {
	}

	/** The tool kind for breaking these blocks (the first that has one), or null if a hand does. */
	static @Nullable TagKey<Item> toolFor(Collection<Block> blocks) {
		for (Block b : blocks) {
			BlockState s = b.defaultBlockState();
			if (s.is(BlockTags.MINEABLE_WITH_AXE))
				return ItemTags.AXES;
			if (s.is(BlockTags.MINEABLE_WITH_SHOVEL))
				return ItemTags.SHOVELS;
			if (s.is(BlockTags.MINEABLE_WITH_PICKAXE))
				return ItemTags.PICKAXES;
		}
		return null;
	}

	/** True if a tool of this kind is carried (not broken). */
	static boolean has(LocalPlayer player, TagKey<Item> kind) {
		Inventory inv = player.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty() && s.is(kind) && (!s.isDamageableItem() || s.getDamageValue() < s.getMaxDamage()))
				return true;
		}
		return false;
	}

	/** "axe", "shovel", "pickaxe"... for messages. */
	static String name(TagKey<Item> kind) {
		if (kind == ItemTags.AXES)
			return "axe";
		if (kind == ItemTags.SHOVELS)
			return "shovel";
		if (kind == ItemTags.PICKAXES)
			return "pickaxe";
		if (kind == ItemTags.HOES)
			return "hoe";
		return "tool";
	}
}
