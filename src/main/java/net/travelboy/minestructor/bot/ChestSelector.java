package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.travelboy.minestructor.compat.GizmoStyle;
import net.travelboy.minestructor.compat.Gizmos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import net.minecraftforge.client.event.InputEvent;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;

/**
 * Punch-to-select mode for chests, barrels and workstations, plus the in-world outlines of every
 * registered container.
 *
 * <h2>Targets</h2>
 * <ul>
 *   <li>{@link Target#CONSTRUCTION}: construction storage chests ({@link StorageChests}), orange.</li>
 *   <li>{@link Target#BASE}: survival base chests ({@link BaseData}), blue, only inside the base.</li>
 *   <li>{@link Target#STATIONS}: workstations ({@link BaseData#stations()}), purple.</li>
 * </ul>
 * A double chest is one entry (registered under whichever half was punched first) and gets one
 * outline around both halves ({@link #registeredIn}, {@link #outline}).
 *
 * <h2>How selection works</h2>
 * While active, {@link #onInteraction} intercepts NeoForge's {@code InteractionKeyMappingTriggered}
 * event for the attack key. If the crosshair is on a relevant block, the event is CANCELLED (so the
 * punch never starts breaking the chest, or instantly breaks it in creative) and the block is
 * toggled on/off the list. {@link #armed} makes holding the button toggle only once per click.
 *
 * <h2>Outlines</h2>
 * {@link #tick()} is called from the client tick, where the game's gizmo collector is open, and
 * draws {@code Gizmos.cuboid} boxes within 96 blocks for the lists relevant to what's on screen
 * (selection mode, the menu tab, a running restock/survival task). Outside a collection phase the
 * gizmo call throws IllegalStateException, which is ignored.
 *
 * <h2>Porting notes</h2>
 * {@code net.minecraft.gizmos} (Gizmos/GizmoStyle) is the 26.x debug-shape API; older versions
 * would need a render-level event with line rendering instead. HUD drawing uses
 * {@code GuiGraphicsExtractor} (26.x name of the GUI graphics context, formerly GuiGraphics).
 */
public final class ChestSelector {
	/** Which list punches add to / remove from. */
	public enum Target {
		CONSTRUCTION, BASE, STATIONS
	}

	/** Outline colours (ARGB): construction chests, base chests, workstations. */
	public static final int ORANGE = 0xFFFF8C1A;
	public static final int BLUE = 0xFF3FB4FF;
	public static final int PURPLE = 0xFFC46BFF;
	/** Selection mode on/off and which list it edits. */
	private static boolean active = false;
	private static Target target = Target.CONSTRUCTION;
	/** False while the attack key is held after a toggle, so one click = one toggle. */
	private static boolean armed = true;

	private ChestSelector() {
	}

	/** True while any selection mode is on. */
	public static boolean isActive() {
		return active;
	}

	/** True while selecting for this specific list. */
	public static boolean isActive(Target t) {
		return active && target == t;
	}

	/** The list currently (or last) being edited. */
	public static Target target() {
		return target;
	}

	/** Construction storage chests (kept for the construction tab). */
	public static void setActive(boolean on) {
		setActive(Target.CONSTRUCTION, on);
	}

	/** Turns selection mode on/off for a list (cancels base marking) and shows an action-bar message. */
	public static void setActive(Target t, boolean on) {
		if (on && BaseMarker.isActive())
			BaseMarker.cancel();
		Target was = target;
		target = t;
		active = on;
		armed = true;
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null)
			return;
		if (on)
			p.displayClientMessage(Component.literal(switch (t) {
				case BASE -> "Selecting base chests: punch chests inside your base to add or remove them";
				case STATIONS -> "Selecting workstations: punch furnaces, crafting tables and the like to add or remove them";
				default -> "Selecting chests: punch chests to add or remove them";
			}), true);
		else
			p.displayClientMessage(Component.literal(switch (was) {
				case BASE -> "Done selecting base chests (" + BaseData.chestCount() + ")";
				case STATIONS -> "Done selecting workstations (" + BaseData.stationCount() + ")";
				default -> "Done selecting chests (" + StorageChests.count() + ")";
			}), true);
	}

	/**
	 * Intercepts left clicks on storage blocks / workstations while selecting and toggles them. The
	 * click is always cancelled for relevant blocks (even when not armed) so nothing gets broken.
	 */
	public static void onInteraction(InputEvent.InteractionKeyMappingTriggered event) {
		if (!active || !event.isAttack())
			return;
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null)
			return;
		HitResult hit = mc.hitResult;
		if (!(hit instanceof BlockHitResult bhr) || hit.getType() != HitResult.Type.BLOCK)
			return;
		BlockPos pos = bhr.getBlockPos();
		BlockState punched = mc.level.getBlockState(pos);
		boolean relevant = target == Target.STATIONS ? Stations.typeOf(punched) != null : StorageChests.isStorage(punched);
		if (!relevant)
			return;

		// Never let the punch through: it would start breaking the chest (or break it outright in creative).
		event.setCanceled(true);
		event.setSwingHand(false);
		if (!armed)
			return; // holding the button down: only toggle once per click
		armed = false;
		mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);

		if (target == Target.STATIONS) {
			Stations.Type type = Stations.typeOf(punched);
			String name = type == null ? "workstation" : type.label.toLowerCase(java.util.Locale.ROOT);
			BlockPos key = Stations.normalize(punched, pos); // either half of a bed means the bed
			if (BaseData.isStation(key)) {
				BaseData.removeStation(key);
				mc.player.displayClientMessage(Component.literal("Removed " + name + " (" + BaseData.stationCount() + " workstations)"), true);
			} else {
				String msg = BaseData.addStation(pos);
				mc.player.displayClientMessage(Component.literal(msg.equals("Added") ? "Added " + name + " (" + BaseData.stationCount() + " workstations)" : msg), true);
			}
			return;
		}
		if (target == Target.BASE) {
			BlockPos registered = registeredIn(mc.level, pos, BaseData.chests());
			if (registered != null) {
				BaseData.removeChest(registered);
				mc.player.displayClientMessage(Component.literal("Removed base chest (" + BaseData.chestCount() + " selected)"), true);
			} else {
				String msg = BaseData.addChest(pos);
				mc.player.displayClientMessage(Component.literal(msg.equals("Added") ? "Added base chest (" + BaseData.chestCount() + " selected)" : msg), true);
			}
			return;
		}
		BlockPos registered = registeredIn(mc.level, pos, StorageChests.list());
		if (registered != null) {
			StorageChests.remove(registered);
			mc.player.displayClientMessage(Component.literal("Removed chest (" + StorageChests.count() + " selected)"), true);
		} else {
			String msg = StorageChests.add(pos);
			mc.player.displayClientMessage(Component.literal(msg.startsWith("Added") ? "Added chest (" + StorageChests.count() + " selected)" : msg), true);
		}
		BuildController.onChestsChanged();
	}

	/** Called every client tick (inside the game's gizmo collection, so outlines can be drawn); re-arms the click and draws outlines. */
	public static void tick() {
		Minecraft mc = Minecraft.getInstance();
		if (!mc.options.keyAttack.isDown())
			armed = true;
		if (mc.level == null || mc.player == null)
			return;
		boolean menuConstruction = mc.screen instanceof BuilderMenuScreen && BuilderMenuScreen.tab() == BuilderMenuScreen.Tab.CONSTRUCTION;
		boolean menuSurvival = mc.screen instanceof BuilderMenuScreen && (BuilderMenuScreen.tab() == BuilderMenuScreen.Tab.PROJECT || BuilderMenuScreen.tab() == BuilderMenuScreen.Tab.SURVIVAL) || mc.screen instanceof ProjectScreen;
		boolean showConstruction = isActive(Target.CONSTRUCTION) || menuConstruction || BuildController.state() == BuildController.State.RESTOCKING;
		boolean showBase = isActive(Target.BASE) || isActive(Target.STATIONS) || menuSurvival || BaseMarker.isActive() || SurvivalController.isRunning();
		try {
			if (showConstruction)
				outlineAll(mc.level, mc.player.blockPosition(), StorageChests.list(), ORANGE);
			if (showBase)
				outlineAll(mc.level, mc.player.blockPosition(), BaseData.chests(), BLUE);
			if (showBase || BotConfig.showStations) // the "Outline" toggle in the workstations row keeps these on
				outlineAll(mc.level, mc.player.blockPosition(), new java.util.ArrayList<>(BaseData.stations().keySet()), PURPLE);
		} catch (IllegalStateException ignored) {
			// no gizmo collector right now
		}
	}

	/** Draws outlines for loaded positions within 96 blocks of the player. */
	private static void outlineAll(Level level, BlockPos near, List<BlockPos> chests, int color) {
		for (BlockPos p : chests) {
			if (p.distSqr(near) > 96 * 96 || !level.isLoaded(p))
				continue;
			Gizmos.cuboid(outline(level, p), GizmoStyle.stroke(color, 2.5f));
		}
	}

	/** The outline box: one block, or both halves of a double chest. */
	private static AABB outline(Level level, BlockPos p) {
		AABB box = new AABB(p);
		BlockState s = level.getBlockState(p);
		if (s.getBlock() instanceof ChestBlock && s.getValue(ChestBlock.TYPE) != ChestType.SINGLE)
			box = box.minmax(new AABB(p.relative(ChestBlock.getConnectedDirection(s))));
		return box.inflate(0.003);
	}

	/**
	 * The position under which this chest is listed: {@code pos} itself, or the other half of its
	 * double chest; null if neither is in the list. Used everywhere a chest is looked up, so either
	 * half of a double chest identifies it.
	 */
	public static @Nullable BlockPos registeredIn(Level level, BlockPos pos, Collection<BlockPos> list) {
		if (list.contains(pos))
			return pos;
		BlockState s = level.getBlockState(pos);
		if (s.getBlock() instanceof ChestBlock && s.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
			BlockPos other = pos.relative(ChestBlock.getConnectedDirection(s));
			if (list.contains(other))
				return other;
		}
		return null;
	}

	/** HUD layer: a small hint banner at the top of the screen while selecting. */
	public static void renderHud(GuiGraphicsExtractor g, DeltaTracker delta) {
		Minecraft mc = Minecraft.getInstance();
		if (!active || mc.options.hideGui || mc.player == null)
			return;
		switch (target) {
			case BASE -> drawBanner(g, mc.font, "Selecting base chests: " + BaseData.chestCount() + " selected",
					"Punch a chest inside your base to add or remove it. Press B when done.", BLUE, 0xFF9FD8FF);
			case STATIONS -> drawBanner(g, mc.font, "Selecting workstations: " + BaseData.stationSummary(),
					"Punch a furnace, crafting table, etc. inside your base to add or remove it. Press B when done.", PURPLE, 0xFFE0B0FF);
			default -> drawBanner(g, mc.font, "Selecting storage chests: " + StorageChests.count() + " selected", "Punch a chest to add or remove it. Press B when done.",
					ORANGE, 0xFFFFB060);
		}
	}

	/** The shared top-centre hint box (also used by {@link BaseMarker}). */
	static void drawBanner(GuiGraphicsExtractor g, Font font, String line1, String line2, int accent, int titleColor) {
		int w = Math.max(font.width(line1), font.width(line2)) + 12;
		int x = (g.guiWidth() - w) / 2, y = 6;
		g.fill(x, y, x + w, y + 26, 0xA0101010);
		g.fill(x, y, x + w, y + 1, accent);
		g.text(font, line1, x + (w - font.width(line1)) / 2, y + 4, titleColor, false);
		g.text(font, line2, x + (w - font.width(line2)) / 2, y + 15, 0xFFC0C0C0, false);
	}
}
