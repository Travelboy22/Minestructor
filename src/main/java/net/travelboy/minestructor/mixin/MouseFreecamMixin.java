package net.travelboy.minestructor.mixin;

import net.minecraft.client.MouseHandler;

import net.travelboy.minestructor.bot.Freecam;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Freecam's mouse (see {@link Freecam}).
 *
 * <h2>What</h2>
 * At the start of {@code MouseHandler#turnPlayer}, while freecam is on: hands this frame's mouse
 * movement to {@link Freecam#mouse} and skips the rest, so the mouse turns the camera and never the
 * player's head (which the bot is using to aim). The game clears the accumulated movement afterwards
 * as usual.
 *
 * <h2>Porting notes</h2>
 * {@code turnPlayer(double)} is private and is only called while the mouse is grabbed and no screen
 * is open; {@code accumulatedDX/DY} are shadowed.
 */
@Mixin(MouseHandler.class)
public abstract class MouseFreecamMixin {
	@Shadow
	private double accumulatedDX;

	@Shadow
	private double accumulatedDY;

	@Inject(method = "turnPlayer", at = @At("HEAD"), cancellable = true)
	private void minestructor$freecam(CallbackInfo ci) { // 1.20.1: turnPlayer() has no argument
		if (!Freecam.enabled())
			return;
		Freecam.mouse(accumulatedDX, accumulatedDY);
		ci.cancel();
	}
}
