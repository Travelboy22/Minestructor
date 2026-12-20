package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import org.jetbrains.annotations.Nullable;

/**
 * Edit the base area's two corners by typing their X, Y and Z (opened from the Project tab's
 * "Edit…" button), for fine adjustments after marking them by walking.
 *
 * <h2>How</h2>
 * Six number fields, pre-filled with the corners as marked ({@link BaseData#corner1()} /
 * {@link BaseData#corner2()}: the positions the player stood at, i.e. feet level; the base box itself
 * reaches one block below the lower corner and two above the higher one). "Here" copies the
 * player's current position into a corner. Save validates (whole numbers, a sensible size) and calls
 * {@link BaseData#setBounds}, which also drops base chests/workstations that end up outside (the
 * count is shown). Fields that don't parse are shown in red and Save stays disabled.
 *
 * <h2>Porting notes</h2>
 * {@code EditBox} with {@code setFilter}/{@code setResponder}/{@code setTextColor}; same 26.1 screen
 * API as the other screens.
 */
public final class BaseBoundsScreen extends net.travelboy.minestructor.compat.CompatScreen {
	private static final int MAX_SIZE = 512;

	private final @Nullable Screen parent;
	private final EditBox[] fields = new EditBox[6];
	private int left, top, panelW, panelH;
	private String status = "";
	private @Nullable Button save;

	public BaseBoundsScreen(@Nullable Screen parent) {
		super(Component.literal("Base corners"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		panelW = Mth.clamp(width - 40, 320, 420);
		panelH = 170;
		left = (width - panelW) / 2;
		top = (height - panelH) / 2;
		BlockPos a = BaseData.corner1(), b = BaseData.corner2();
		int[] vals = a != null && b != null ? new int[] { a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ() } : new int[6];
		String[] keep = new String[6];
		for (int i = 0; i < 6; i++)
			keep[i] = fields[i] != null ? fields[i].getValue() : String.valueOf(vals[i]);
		int fw = (panelW - 20 - 60 - 3 * 6) / 3;
		for (int row = 0; row < 2; row++) {
			int y = top + 40 + row * 40;
			for (int c = 0; c < 3; c++) {
				int i = row * 3 + c;
				EditBox e = new EditBox(font, left + 10 + 14 + c * (fw + 6), y, fw - 14, 18, Component.literal("XYZ".charAt(c) + ""));
				e.setMaxLength(9);
				e.setFilter(s -> s.isEmpty() || s.equals("-") || s.matches("-?\\d{1,8}"));
				e.setValue(keep[i]);
				e.setResponder(s -> validate());
				fields[i] = e;
				addRenderableWidget(e);
			}
			final int corner = row;
			addRenderableWidget(Button.builder(Component.literal("Here"), btn -> {
				LocalPlayer p = minecraft.player;
				if (p == null)
					return;
				BlockPos f = p.blockPosition();
				fields[corner * 3].setValue(String.valueOf(f.getX()));
				fields[corner * 3 + 1].setValue(String.valueOf(f.getY()));
				fields[corner * 3 + 2].setValue(String.valueOf(f.getZ()));
				validate();
			}).bounds(left + panelW - 10 - 52, y - 1, 52, 20).tooltip(Tooltip.create(Component.literal("Use where you're standing now for this corner."))).build());
		}
		int by = top + panelH - 28;
		int bw = (panelW - 20 - 8) / 2;
		save = Button.builder(Component.literal("Save"), btn -> saveBounds()).bounds(left + 10, by, bw, 20).build();
		addRenderableWidget(save);
		addRenderableWidget(Button.builder(Component.literal("Back"), btn -> onClose()).bounds(left + 10 + bw + 8, by, bw, 20).build());
		validate();
	}

	/** Parses a field, or null if it isn't a whole number. */
	private @Nullable Integer value(int i) {
		try {
			return Integer.parseInt(fields[i].getValue().trim());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/** Colours bad fields red, checks the size, and enables Save only when everything is valid. */
	private boolean validate() {
		boolean ok = true;
		for (int i = 0; i < 6; i++) {
			boolean good = value(i) != null;
			fields[i].setTextColor(good ? 0xFFE0E0E0 : 0xFFE07070);
			ok &= good;
		}
		if (ok) {
			int sx = Math.abs(value(0) - value(3)) + 1, sz = Math.abs(value(2) - value(5)) + 1;
			if (sx > MAX_SIZE || sz > MAX_SIZE) {
				status = "That's " + sx + " × " + sz + "; a base can be at most " + MAX_SIZE + " blocks across.";
				ok = false;
			} else if (status.startsWith("That's")) {
				status = "";
			}
		}
		if (save != null)
			save.active = ok;
		return ok;
	}

	/** Applies the typed corners (see the class comment). */
	private void saveBounds() {
		if (!validate())
			return;
		BlockPos a = new BlockPos(value(0), value(1), value(2)), b = new BlockPos(value(3), value(4), value(5));
		int dropped = BaseData.setBounds(a, b);
		status = "Saved: " + BaseData.sizeText() + (dropped > 0 ? "; " + dropped + " chest" + (dropped == 1 ? "" : "s") + "/workstation" + (dropped == 1 ? "" : "s")
				+ " outside the new area were removed from the list." : ".");
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	/** Dims the world and draws the panel. */
	@Override
	public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		extractTransparentBackground(g);
		g.fill(left, top, left + panelW, top + panelH, 0xE0181818);
		g.fill(left, top, left + panelW, top + 1, 0xFF7FD67F);
	}

	/** Labels, the resulting box, and the status line, then the widgets. */
	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
		g.text(font, "BASE CORNERS", left + 10, top + 8, 0xFF9AE89A, false);
		g.text(font, "The two corners you stood at (feet level).", left + 10, top + 20, 0xFF909090, false);
		int fw = (panelW - 20 - 60 - 3 * 6) / 3;
		for (int row = 0; row < 2; row++) {
			int y = top + 40 + row * 40;
			g.text(font, "Corner " + (row + 1), left + 10, y - 11, 0xFFFFFFFF, false);
			for (int c = 0; c < 3; c++)
				g.text(font, "XYZ".charAt(c) + "", left + 10 + c * (fw + 6) + 2, y + 5, 0xFFB0B0B0, false);
		}
		if (!status.isEmpty())
			g.text(font, font.plainSubstrByWidth(status, panelW - 20), left + 10, top + panelH - 42, 0xFFE8D27A, false);
		else if (BaseData.hasBounds())
			g.text(font, font.plainSubstrByWidth("Now: " + BaseData.boundsText(), panelW - 20), left + 10, top + panelH - 42, 0xFF8A8A8A, false);
		super.extractRenderState(g, mouseX, mouseY, a);
	}
}
