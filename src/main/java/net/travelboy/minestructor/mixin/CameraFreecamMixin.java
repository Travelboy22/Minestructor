package net.travelboy.minestructor.mixin;

import net.minecraft.client.Camera;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import net.travelboy.minestructor.bot.Freecam;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Freecam's camera placement (see {@link Freecam}).
 *
 * <h2>What</h2>
 * At the end of {@code Camera#alignWithEntity}, after the game has put the camera at the player's eyes
 * (and turned it the way the player looks), and only while freecam is on or gliding back: moves and
 * turns the camera to where {@link Freecam#update} says (the WASD-flown camera), and marks it detached when it's away from the
 * head so the player's body is drawn. Nothing else reads this camera for gameplay: the player's
 * crosshair target, Baritone and the placer all work from the player itself.
 *
 * <h2>Porting notes</h2>
 * {@code alignWithEntity(float)} is private in 26.1.2; the {@code detached} field and the protected
 * {@code setPosition(Vec3)} / {@code setRotation(float, float, float)} are shadowed.
 */
@Mixin(Camera.class)
public abstract class CameraFreecamMixin {
	@Shadow
	private boolean detached;

	@Shadow
	private @Nullable Entity entity;

	@Shadow
	protected abstract void setPosition(Vec3 position);

	@Shadow
	protected abstract void setRotation(float yRot, float xRot); // 1.20.1: no roll

	// 1.21.1: Camera.setup(level, entity, detached, mirrored, partialTicks) places the camera
	@Inject(method = "setup", at = @At("TAIL"))
	private void minestructor$freecam(net.minecraft.world.level.BlockGetter level, Entity e, boolean detachedIn, boolean mirrored, float partialTicks, CallbackInfo ci) {
		if (!Freecam.moving() || entity == null)
			return;
		Freecam.update(entity.getEyePosition(partialTicks), entity.getViewYRot(partialTicks), entity.getViewXRot(partialTicks), entity);
		setRotation(Freecam.yaw(), Freecam.pitch());
		setPosition(Freecam.position());
		detached = Freecam.detached();
	}
}
