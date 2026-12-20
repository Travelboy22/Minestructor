package net.travelboy.minestructor.bot;

import net.minecraft.ChatFormatting;
import net.travelboy.minestructor.compat.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.travelboy.minestructor.compat.GizmoStyle;
import net.travelboy.minestructor.compat.Gizmos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.AABB;

import org.jetbrains.annotations.Nullable;

/**
 * Marking areas by walking their corners, and drawing the saved survival areas in the world.
 *
 * <h2>Marking</h2>
 * {@link #start(Target)} enters marking mode for the base ("Set bounds of base") or a farm ("Add
 * farm"). The player walks to one corner and presses B ({@link MinestructorClient} routes B to
 * {@link #markHere()} while marking), then to the opposite corner and presses B again. While
 * marking, a yellow box follows the player from the first corner and a banner shows the size. The
 * result goes to {@link BaseData#setBounds} or {@link BaseData#addFarm}; corners in a straight line
 * are rejected for the base. N cancels.
 * <p>
 * The box covers the floor block under the lower corner up to head height above the higher one,
 * exactly what {@link BaseData#inBounds} uses, so what you see is what counts.
 *
 * <h2>Outlines (every tick, inside the gizmo collection)</h2>
 * Base (green) when the outline option is on, the survival tab is open, base chests/workstations
 * are being selected, or a survival task runs. Farms (light green) in the farm screen, the survival
 * tab, or while farming. The mine entrance (cyan, 1x2) in the mine screen, the survival tab, or
 * while mining.
 */
public final class BaseMarker {
	/** What is being marked. */
	public enum Target {
		BASE, FARM, PEN
	}

	/** Outline colours (ARGB). */
	private static final int GREEN = 0xFF5FD35F;
	private static final int FARM_GREEN = 0xFFB8E04A;
	private static final int CYAN = 0xFF4AD8E8;
	private static final int PEN_BROWN = 0xFFD8A060;
	private static final int YELLOW = 0xFFFFD84A;

	/** Marking state: on/off, what is being marked, and the first corner (null until set). */
	private static boolean active = false;
	private static Target target = Target.BASE;
	private static @Nullable BlockPos first;

	private BaseMarker() {
	}

	/** True while marking anything. */
	public static boolean isActive() {
		return active;
	}

	/** True while marking this kind of area. */
	public static boolean isActive(Target t) {
		return active && target == t;
	}

	/** True once the first corner is set. */
	public static boolean hasFirstCorner() {
		return first != null;
	}

	/** Starts marking the base. */
	public static void start() {
		start(Target.BASE);
	}

	/** Starts marking (ends chest selection) and shows instructions in the action bar. */
	public static void start(Target t) {
		if (ChestSelector.isActive())
			ChestSelector.setActive(ChestSelector.target(), false);
		active = true;
		target = t;
		first = null;
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null)
			p.displayClientMessage(Component.literal("Walk to one corner of your " + (t == Target.FARM ? "farm" : t == Target.PEN ? "animal pen" : "base") + " and press B"), true);
	}

	/** Cancels marking (no-op if not marking). */
	public static void cancel() {
		if (!active)
			return;
		active = false;
		first = null;
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null)
			p.displayClientMessage(Component.literal("Marking cancelled"), true);
	}

	/** B while marking: set a corner where the player is standing. */
	public static void markHere() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (!active || p == null)
			return;
		BlockPos here = p.blockPosition();
		if (first == null) {
			first = here;
			p.displayClientMessage(Component.literal("First corner set at " + BlockPlacer.fmt(here) + ". Walk to the opposite corner and press B"), true);
			return;
		}
		BlockPos a = first;
		active = false;
		first = null;
		if (target == Target.PEN) {
			BaseData.Farm f = BaseData.addPen(a, here);
			BuildController.say(Component.literal(f.name() + " added: " + f.sizeX() + " × " + f.sizeZ() + ".").withStyle(ChatFormatting.GREEN));
			mc.setScreen(new HusbandryScreen(new BuilderMenuScreen()));
			return;
		}
		if (target == Target.FARM) {
			BaseData.Farm f = BaseData.addFarm(a, here);
			BuildController.say(Component.literal(f.name() + " added: " + f.sizeX() + " × " + f.sizeZ() + ".").withStyle(ChatFormatting.GREEN));
			mc.setScreen(new FarmScreen(new BuilderMenuScreen()));
			return;
		}
		if (a.getX() == here.getX() || a.getZ() == here.getZ()) {
			BuildController.say(Component.literal("Those two corners are in a line, not opposite corners of an area. Try \"Set bounds of base\" again.")
					.withStyle(ChatFormatting.YELLOW));
			mc.setScreen(new BuilderMenuScreen());
			return;
		}
		int dropped = BaseData.setBounds(a, here);
		BuildController.say(Component.literal("Base area set: " + BaseData.sizeText() + " (" + BaseData.boundsText() + ").").withStyle(ChatFormatting.GREEN));
		if (dropped > 0)
			BuildController.say(Component.literal(dropped + " base chest" + (dropped == 1 ? "/workstation was" : "s/workstations were") + " outside the new area and "
					+ (dropped == 1 ? "was" : "were") + " removed from the list.").withStyle(ChatFormatting.GRAY));
		mc.setScreen(new BuilderMenuScreen());
	}

	/** Called every client tick (inside the gizmo collection). */
	/** Called every client tick (inside the gizmo collection): draws the marking box or the saved areas. */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) {
			active = false;
			first = null;
			return;
		}
		// The Project screen counts as the survival tab here: its checklist is about the base.
		boolean menuSurvival = mc.screen instanceof BuilderMenuScreen && (BuilderMenuScreen.tab() == BuilderMenuScreen.Tab.PROJECT || BuilderMenuScreen.tab() == BuilderMenuScreen.Tab.SURVIVAL) || mc.screen instanceof ProjectScreen;
		try {
			if (active) {
				BlockPos here = p.blockPosition();
				Gizmos.cuboid(box(first == null ? here : first, here), GizmoStyle.stroke(YELLOW, 2.5f));
				return;
			}
			if (BaseData.hasBounds() && (BotConfig.showBaseBounds || menuSurvival || ChestSelector.isActive(ChestSelector.Target.BASE)
					|| ChestSelector.isActive(ChestSelector.Target.STATIONS) || SurvivalController.isRunning()))
				Gizmos.cuboid(box(BaseData.corner1(), BaseData.corner2()), GizmoStyle.stroke(GREEN, 2.0f));
			boolean farmsShown = mc.screen instanceof FarmScreen || menuSurvival || SurvivalController.state() == SurvivalController.State.FARMING;
			if (farmsShown)
				for (BaseData.Farm f : BaseData.farms())
					Gizmos.cuboid(f.box().inflate(0.02), GizmoStyle.stroke(FARM_GREEN, 2.0f));
			boolean pensShown = mc.screen instanceof HusbandryScreen || menuSurvival || SurvivalController.state() == SurvivalController.State.HUSBANDRY;
			if (pensShown)
				for (BaseData.Farm f : BaseData.pens())
					Gizmos.cuboid(f.box().inflate(0.02), GizmoStyle.stroke(PEN_BROWN, 2.0f));
			BlockPos mine = BaseData.mineStart();
			boolean mineShown = mc.screen instanceof MineScreen || menuSurvival || SurvivalController.state() == SurvivalController.State.MINING;
			if (mine != null && mineShown)
				Gizmos.cuboid(new AABB(mine.getX(), mine.getY(), mine.getZ(), mine.getX() + 1, mine.getY() + 2, mine.getZ() + 1).inflate(0.02), GizmoStyle.stroke(CYAN, 2.5f));
		} catch (IllegalStateException ignored) {
			// no gizmo collector right now
		}
	}

	/**
	 * The 3D box for two corners you stood in: from the floor block under the lower corner up to
	 * head height above the higher one. Exactly the space that counts as the base.
	 */
	private static AABB box(BlockPos a, BlockPos b) {
		int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
		int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());
		int minY = Math.min(a.getY(), b.getY()), maxY = Math.max(a.getY(), b.getY());
		return new AABB(minX, minY - 1, minZ, maxX + 1, maxY + 3, maxZ + 1).inflate(0.01);
	}

	/** Top-centre hint while marking. */
	/** HUD layer: the marking banner with live size. */
	public static void renderHud(GuiGraphicsExtractor g, DeltaTracker delta) {
		Minecraft mc = Minecraft.getInstance();
		if (!active || mc.options.hideGui || mc.player == null)
			return;
		String what = target == Target.FARM ? "farm" : target == Target.PEN ? "pen" : "base";
		String line1, line2;
		if (first == null) {
			line1 = "Marking the " + what + ": corner 1 of 2";
			line2 = "Stand in one corner of your " + what + " and press B.  (N cancels)";
		} else {
			BlockPos h = mc.player.blockPosition();
			int sx = Math.abs(h.getX() - first.getX()) + 1, sz = Math.abs(h.getZ() - first.getZ()) + 1;
			int sy = Math.abs(h.getY() - first.getY()) + 4;
			line1 = "Marking the " + what + ": corner 2 of 2  (" + sx + " × " + sz + " × " + sy + " high)";
			line2 = "Walk to the opposite corner (go up for more height) and press B.  (N cancels)";
		}
		ChestSelector.drawBanner(g, mc.font, line1, line2, YELLOW, 0xFFFFE890);
	}
}
