package net.travelboy.minestructor.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;

import net.travelboy.minestructor.bot.Freecam;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Freecam's player outline (see {@link Freecam#outlines}).
 *
 * <h2>What</h2>
 * {@code Minecraft#shouldEntityAppearGlowing} decides which entities get the glowing outline (the one
 * the Glowing effect and spectators' outline key use, drawn through walls). While freecam is on with
 * "Freecam outline" enabled, it answers yes for the local player. Purely visual: nothing is sent to
 * the server and the player gets no effect.
 *
 * <h2>Porting notes</h2>
 * {@code shouldEntityAppearGlowing(Entity)} is public on {@code Minecraft} in 26.1.2.
 */
@Mixin(Minecraft.class)
public abstract class GlowFreecamMixin {
	@Inject(method = "shouldEntityAppearGlowing", at = @At("HEAD"), cancellable = true)
	private void minestructor$freecamOutline(Entity entity, CallbackInfoReturnable<Boolean> cir) {
		if (Freecam.outlines(entity))
			cir.setReturnValue(true);
	}
}
