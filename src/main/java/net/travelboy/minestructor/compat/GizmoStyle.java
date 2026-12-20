package net.travelboy.minestructor.compat;

/** Minecraft 26.x's outline style: a colour (ARGB) and a line width (1.21.1 draws lines one pixel wide). */
public record GizmoStyle(int color, float width) {
	public static GizmoStyle stroke(int color, float width) {
		return new GizmoStyle(color, width);
	}
}
