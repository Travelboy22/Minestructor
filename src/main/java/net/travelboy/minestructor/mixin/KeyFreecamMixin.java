package net.travelboy.minestructor.mixin;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.KeyMapping;

import net.travelboy.minestructor.bot.Freecam;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Freecam's keys (see {@link Freecam}).
 *
 * <h2>What</h2>
 * {@code KeyMapping.set(key, pressed)} is how a physical key press reaches the game's key bindings.
 * While freecam is on, a <b>press</b> of a key bound to moving the player (forward/back/left/right,
 * jump, sneak, sprint) is stopped here, so it flies the camera ({@link Freecam} reads the keyboard
 * itself) and the player never moves. Releases always go through, so a key held before switching on
 * can't get stuck. The bot's own key presses (the placer's shuffling, holding sneak) set the bindings
 * directly with {@code setDown}, not through here, so they keep working.
 *
 * <h2>Porting notes</h2>
 * Static {@code KeyMapping#set(InputConstants.Key, boolean)}, called by {@code KeyboardHandler} and
 * {@code MouseHandler}.
 */
@Mixin(KeyMapping.class)
public abstract class KeyFreecamMixin {
	@Inject(method = "set(Lcom/mojang/blaze3d/platform/InputConstants$Key;Z)V", at = @At("HEAD"), cancellable = true)
	private static void minestructor$freecam(InputConstants.Key key, boolean state, CallbackInfo ci) {
		if (state && Freecam.swallowsKey(key))
			ci.cancel();
	}
}
