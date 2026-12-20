package net.travelboy.minestructor.compat;

/** Minecraft 1.21+'s frame-timing object for HUD layers; 1.20.1's overlays only get the partial tick. */
public final class DeltaTracker {
	private final float partialTick;

	public DeltaTracker(float partialTick) {
		this.partialTick = partialTick;
	}

	public float getGameTimeDeltaPartialTick(boolean runsNormally) {
		return partialTick;
	}
}
