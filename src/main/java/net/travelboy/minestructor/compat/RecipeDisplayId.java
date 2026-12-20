package net.travelboy.minestructor.compat;

import net.minecraft.world.item.crafting.RecipeHolder;

/**
 * Minecraft 26.x identifies an unlocked recipe by its recipe-book display id; 1.21.1 places a recipe from the book by
 * its {@link RecipeHolder}. This carries the holder under the 26.x name, so the planning code stays the same.
 */
public record RecipeDisplayId(RecipeHolder<?> holder) {
}
