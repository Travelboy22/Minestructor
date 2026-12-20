package net.travelboy.minestructor.compat;

import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

/** Small helpers 1.21+ has built in and 1.20.1 lacks. */
public final class Inv {
	private Inv() {
	}

	/** Inventory#contains(Predicate) from 1.21. */
	public static boolean has(Inventory inv, Predicate<ItemStack> test) {
		for (int i = 0; i < inv.getContainerSize(); i++)
			if (test.test(inv.getItem(i)))
				return true;
		return false;
	}

	/** BlockPos.min from 1.20.2+. */
	public static BlockPos min(BlockPos a, BlockPos b) {
		return new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
	}

	/** BlockPos.max from 1.20.2+. */
	public static BlockPos max(BlockPos a, BlockPos b) {
		return new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
	}
}
