package net.travelboy.minestructor.compat;

import java.util.ArrayList;
import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/**
 * Minecraft 26.x's debug outlines ({@code Gizmos.cuboid}) for 1.21.1: boxes asked for during a client tick are kept a
 * moment and drawn as line boxes after the world's translucent pass. Callers ask again every tick, as on 26.x.
 */
public final class Gizmos {
	private record Box(AABB box, int color, long at) {
	}

	private static final List<Box> boxes = new ArrayList<>();
	/** How long a box stays drawn after it was last asked for (a little over two ticks). */
	private static final long KEEP_NANOS = 120_000_000L;

	private Gizmos() {
	}

	public static void cuboid(AABB box, GizmoStyle style) {
		synchronized (boxes) {
			boxes.add(new Box(box, style.color(), System.nanoTime()));
		}
	}

	/** Registered on NeoForge's event bus by the client setup. */
	public static void render(RenderLevelStageEvent event) {
		if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS)
			return;
		List<Box> now;
		long t = System.nanoTime();
		synchronized (boxes) {
			boxes.removeIf(b -> t - b.at() > KEEP_NANOS);
			if (boxes.isEmpty())
				return;
			now = new ArrayList<>(boxes);
		}
		Vec3 cam = event.getCamera().getPosition();
		PoseStack pose = event.getPoseStack();
		MultiBufferSource.BufferSource buffers = Minecraft.getInstance().renderBuffers().bufferSource();
		VertexConsumer lines = buffers.getBuffer(RenderType.lines());
		pose.pushPose();
		pose.translate(-cam.x, -cam.y, -cam.z);
		java.util.Set<AABB> drawn = new java.util.HashSet<>();
		for (Box b : now) {
			if (!drawn.add(b.box()))
				continue;
			int c = b.color();
			float a = ((c >>> 24) & 0xFF) / 255f, r = ((c >> 16) & 0xFF) / 255f, g = ((c >> 8) & 0xFF) / 255f, bl = (c & 0xFF) / 255f;
			LevelRenderer.renderLineBox(pose, lines, b.box(), r, g, bl, a == 0 ? 1f : a);
		}
		pose.popPose();
		buffers.endBatch(RenderType.lines());
	}
}
