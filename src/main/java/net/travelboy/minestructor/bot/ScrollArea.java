package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.util.Mth;

/**
 * A simple vertical scrolling list area with a scrollbar: mouse wheel, dragging the thumb, and
 * clicking the track all work. The owning screen draws the rows itself (using {@link #rowY},
 * clipping with {@link #enableClip}/{@link #disableClip}) and forwards mouse events; this class
 * only handles the scroll maths and draws the frame and scrollbar.
 * <p>
 * Positions are in GUI-scaled pixels. {@code scroll} is in pixels from the top.
 */
public final class ScrollArea {
	/** Scrollbar width in pixels. */
	private static final int BAR_W = 6;

	/** Area rectangle and row height. */
	public final int x, y, w, h, rowH;
	private int rows;
	private double scroll;
	private boolean dragging;
	private double dragStartY, dragStartScroll;

	public ScrollArea(int x, int y, int w, int h, int rowH) {
		this.x = x;
		this.y = y;
		this.w = w;
		this.h = h;
		this.rowH = rowH;
	}

	/** Sets the row count (keeps the scroll in range). */
	public void setRows(int rows) {
		this.rows = rows;
		scroll = Mth.clamp(scroll, 0, maxScroll());
	}

	/** Sets the scroll offset in pixels (clamped). */
	public void setScroll(double s) {
		scroll = Mth.clamp(s, 0, maxScroll());
	}

	public double scroll() {
		return scroll;
	}

	/** Largest valid scroll offset (0 when everything fits). */
	public int maxScroll() {
		return Math.max(0, rows * rowH - h);
	}

	/** True when the content is taller than the area. */
	public boolean hasBar() {
		return maxScroll() > 0;
	}

	/** Width available for row content (leaves room for the scrollbar). */
	public int contentWidth() {
		return w - BAR_W - 2;
	}

	/** True if the point is inside the area. */
	public boolean inside(double mx, double my) {
		return mx >= x && mx < x + w && my >= y && my < y + h;
	}

	/** Screen Y of a row's top edge at the current scroll. */
	public int rowY(int index) {
		return y + index * rowH - (int) Math.round(scroll);
	}

	/** Row under the mouse, or -1. */
	public int rowAt(double mx, double my) {
		if (!inside(mx, my) || mx >= x + contentWidth())
			return -1;
		int idx = (int) ((my - y + scroll) / rowH);
		return idx >= 0 && idx < rows ? idx : -1;
	}

	/** Wheel scrolling (1.5 rows per notch); returns true if handled. */
	public boolean mouseScrolled(double mx, double my, double dy) {
		if (!inside(mx, my) || !hasBar())
			return false;
		setScroll(scroll - dy * rowH * 1.5);
		return true;
	}

	/** Click on the scrollbar: starts dragging (jumping first if the track was clicked). Returns true if handled. */
	public boolean mouseClicked(double mx, double my) {
		if (!hasBar() || !inside(mx, my) || mx < x + w - BAR_W)
			return false;
		int thumbH = thumbHeight();
		int thumbY = thumbY(thumbH);
		if (my < thumbY || my > thumbY + thumbH) {
			// Clicked the track: jump so the thumb centres on the mouse.
			double frac = (my - y - thumbH / 2.0) / (h - thumbH);
			setScroll(frac * maxScroll());
		}
		dragging = true;
		dragStartY = my;
		dragStartScroll = scroll;
		return true;
	}

	/** Drags the thumb; returns true while dragging. */
	public boolean mouseDragged(double my) {
		if (!dragging)
			return false;
		int thumbH = thumbHeight();
		double perPixel = maxScroll() / (double) Math.max(1, h - thumbH);
		setScroll(dragStartScroll + (my - dragStartY) * perPixel);
		return true;
	}

	/** Ends dragging. */
	public void mouseReleased() {
		dragging = false;
	}

	/** Clips drawing to the area (call before drawing rows). */
	public void enableClip(GuiGraphicsExtractor g) {
		g.enableScissor(x, y, x + w, y + h);
	}

	/** Ends clipping. */
	public void disableClip(GuiGraphicsExtractor g) {
		g.disableScissor();
	}

	/** Draws the 1px frame and, if needed, the scrollbar (gold while dragging). */
	public void drawFrameAndBar(GuiGraphicsExtractor g) {
		g.fill(x - 1, y - 1, x + w + 1, y, 0xFF404040);
		g.fill(x - 1, y + h, x + w + 1, y + h + 1, 0xFF404040);
		g.fill(x - 1, y, x, y + h, 0xFF404040);
		g.fill(x + w, y, x + w + 1, y + h, 0xFF404040);
		if (!hasBar())
			return;
		int bx = x + w - BAR_W;
		g.fill(bx, y, x + w, y + h, 0xFF202020);
		int thumbH = thumbHeight();
		int ty = thumbY(thumbH);
		g.fill(bx, ty, x + w, ty + thumbH, dragging ? 0xFFE8B04A : 0xFF8A8A8A);
		g.fill(bx, ty, x + w - 1, ty + thumbH - 1, dragging ? 0xFFF0C870 : 0xFFB8B8B8);
	}

	/** Thumb height proportional to the visible fraction (min 12 px). */
	private int thumbHeight() {
		int content = Math.max(1, rows * rowH);
		return Mth.clamp((int) ((long) h * h / content), 12, h);
	}

	/** Thumb top for the current scroll. */
	private int thumbY(int thumbH) {
		int max = maxScroll();
		return y + (max == 0 ? 0 : (int) ((h - thumbH) * (scroll / max)));
	}
}
