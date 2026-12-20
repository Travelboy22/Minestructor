package net.travelboy.minestructor.bot;

import net.travelboy.minestructor.compat.GuiGraphicsExtractor;
import net.travelboy.minestructor.compat.DeltaTracker;
import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;

import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.settings.KeyConflictContext;
import net.minecraftforge.common.MinecraftForge;

import net.travelboy.minestructor.MinestructorMod;

import org.lwjgl.glfw.GLFW;

/**
 * Client-side entry point: registers key mappings, HUD layers and event listeners, and runs every
 * subsystem once per client tick in a fixed order. Only ever loaded on the physical client
 * (MinestructorMod checks {@code FMLEnvironment.getDist().isClient()} before touching it), so the
 * whole mod is a client-only mod: it works on any server without server-side installation.
 *
 * <h2>Tick order ({@link #onClientTick}, ClientTickEvent.Post)</h2>
 * <ol>
 *   <li>{@link WorldStore#tick()}: notice world changes first, so nothing acts on the old world's data.</li>
 *   <li>Keys (only when no screen is open): B opens the menu (or sets a corner while marking, or
 *       finishes chest selection); N is the emergency stop for everything; K frees the mouse
 *       ({@link MouseFree}) so the player can use other programs while the bot works; J toggles
 * {@link Freecam} (watch the bot from an orbiting camera).</li>
 *   <li>{@link Guardian#tick()}: before the jobs, so a threat freezes them in the same tick.</li>
 *   <li>{@link BuildController#tick()}, {@link SurvivalController#tick()}: the two (mutually
 *       exclusive) work controllers.</li>
 *   <li>{@link ProjectController#tick()}: survival project mode. After the build controller, so it
 *       sees a project build round's new state in the same tick. N stops it first (it ends its own
 *       build round quietly).</li>
 *   <li>{@link ContainerWatcher#tick()}: records opened chest/furnace contents.</li>
 *   <li>{@link ChestSelector#tick()}, {@link BaseMarker#tick()}: in-world outlines (gizmos are only
 *       collectable during the tick).</li>
 * </ol>
 *
 * <h2>Registration</h2>
 * Mod bus: key mappings (category "Minestructor", B and N, rebindable in Controls) and three
 * above-all GUI layers (sidebar, chest-selection banner, marking banner). Game bus: the client
 * tick, and three {@code RightClickBlock} / interaction listeners (scaffold tracking, punch-to-
 * select, container watching).
 *
 * <h2>Porting notes</h2>
 * 26.x: {@code KeyMapping.Category} objects must be registered ({@code registerCategory}) and
 * {@code ResourceLocation} replaced {@code ResourceLocation}. {@code RegisterGuiOverlaysEvent#registerAboveAll}
 * takes a layer id and a {@code (GuiGraphicsExtractor, DeltaTracker)} callback.
 */
public final class MinestructorClient {
	/** The key category shown in Controls. */
	public static final String CATEGORY = "key.category.minestructor.main"; // 1.21.1: categories are plain names

	/** Opens the Minestructor menu. */
	public static final KeyMapping KEY_MENU = new KeyMapping("key.minestructor.menu", KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_B, CATEGORY);
	/** Emergency stop, works without opening the menu. */
	public static final KeyMapping KEY_STOP = new KeyMapping("key.minestructor.stop", KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_N, CATEGORY);
	/** Gives the player the mouse back while the bot works ({@link MouseFree}). */
	public static final KeyMapping KEY_MOUSE = new KeyMapping("key.minestructor.mouse", KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, CATEGORY);
	/** Freecam: watch the bot from an orbiting camera ({@link Freecam}). */
	public static final KeyMapping KEY_FREECAM = new KeyMapping("key.minestructor.freecam", KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, CATEGORY);

	private MinestructorClient() {
	}

	/** Called from the mod constructor on the client: loads default settings and registers everything. */
	public static void init(IEventBus modBus) {
		BotConfig.load();
		modBus.addListener(MinestructorClient::registerKeys);
		modBus.addListener(MinestructorClient::registerGuiLayers);
		MinecraftForge.EVENT_BUS.addListener(MinestructorClient::onClientTick);
		MinecraftForge.EVENT_BUS.addListener(net.travelboy.minestructor.compat.Gizmos::render); // world outlines (26.x has Gizmos built in)
		MinecraftForge.EVENT_BUS.addListener(Scaffold::onRightClickBlock);
		MinecraftForge.EVENT_BUS.addListener(ChestSelector::onInteraction);
		MinecraftForge.EVENT_BUS.addListener(ContainerWatcher::onRightClickBlock);
		MinecraftForge.EVENT_BUS.addListener(MouseFree::onMouseButton);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onMouseButton); // Freecam's events
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScroll);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onRenderHand);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onGuiLayer);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScreenRender);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScreenOpening); // No chat or inventory in freecam
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScreenClick); // Looking around behind hidden screens
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScreenRelease);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScreenKey);
		MinecraftForge.EVENT_BUS.addListener(Freecam::onScreenChar);
	}

	/** Registers the key category and the B / N keys. */
	private static void registerKeys(RegisterKeyMappingsEvent event) {
		event.register(KEY_MENU);
		event.register(KEY_STOP);
		event.register(KEY_MOUSE);
		event.register(KEY_FREECAM);
	}

	/** Registers the HUD layers (drawn above everything else). */
	private static void registerGuiLayers(RegisterGuiOverlaysEvent event) {
		// 1.21.1 layers draw with GuiGraphics: wrapped in the 26.x-named GuiGraphicsExtractor the HUD code uses
		event.registerAboveAll("sidebar", (gui, g, pt, w, h) -> Sidebar.render(new GuiGraphicsExtractor(g), new DeltaTracker(pt)));
		event.registerAboveAll("chest_selection", (gui, g, pt, w, h) -> ChestSelector.renderHud(new GuiGraphicsExtractor(g), new DeltaTracker(pt)));
		event.registerAboveAll("base_marking", (gui, g, pt, w, h) -> BaseMarker.renderHud(new GuiGraphicsExtractor(g), new DeltaTracker(pt)));
		event.registerAboveAll("mouse_free", (gui, g, pt, w, h) -> MouseFree.renderHud(new GuiGraphicsExtractor(g), new DeltaTracker(pt)));
		event.registerAboveAll("freecam", (gui, g, pt, w, h) -> Freecam.renderHud(new GuiGraphicsExtractor(g), new DeltaTracker(pt)));
	}

	/** Runs once per client tick; see the class comment for the order and why. */
	private static void onClientTick(TickEvent.ClientTickEvent event) {
		if (event.phase != TickEvent.Phase.END)
			return; // 1.20.1: one event per tick phase; the 1.21+ code ran after the tick (Post)
		Minecraft mc = Minecraft.getInstance();
		LitematicaGuard.tick(); // once: Litematica's setup really ran
		BlockPlacer.keySafety(); // never leave movement/sneak keys held
		LogQuiet.tick(); // once: silence the Fabric-API packet debug spam
		Hotbar.tick(mc.player); // hotbar rotation: the selected slot counts as used
		MovementSafety.tick(); // auto-jump off while working, falls logged
		Freecam.tick(); // drops out when leaving the world
		Journal.tick(); // the bot's own log: a heartbeat a minute while it works
		try {
			WorldStore.tick(); // switch to the right world's data before anything else runs
		} catch (Throwable t) {
			MinestructorMod.LOGGER.error("Minestructor world switch failed", t);
		}
		// (user, 22:25: "remove the auto startup and autobuild stuff we were using for testing"): AutoResume (
		// opening the last world, starting the project and saving/quitting on a file in the game folder) is gone.
		if (mc.player != null && mc.screen == null) {
			if (KEY_MENU.consumeClick()) {
				while (KEY_MENU.consumeClick()) {
					// one press at a time
				}
				if (BaseMarker.isActive()) {
					BaseMarker.markHere(); // B sets a base corner while marking
				} else {
					if (ChestSelector.isActive())
						ChestSelector.setActive(ChestSelector.target(), false); // B finishes chest selection
					mc.setScreen(new BuilderMenuScreen());
				}
			}
			while (KEY_MOUSE.consumeClick())
				MouseFree.toggle();
			while (KEY_FREECAM.consumeClick())
				Freecam.toggle();
			while (KEY_STOP.consumeClick()) {
				MouseFree.off();
				Freecam.off();
				Guardian.stop();
				BaseMarker.cancel();
				ProjectController.stop(); // first: it also ends its own build round quietly
				BuildController.stopFromMenu();
				SurvivalController.stop();
			}
		}
		// Each subsystem runs in its own guard, so one that throws can't stop the
		// others (e.g. Guardian failing used to stop the build loop too), and its error is logged at most
		// every 10 seconds instead of 20 times a second.
		safely("Guardian", Guardian::tick); // first: if a mob shows up, the jobs below freeze this tick
		safely("DoorAssist", DoorAssist::tick); // Doors, gates and trapdoors in the way of any walk
		safely("BuildController", BuildController::tick);
		safely("Scaffold.watch", Scaffold::watch); // Notices climbing dirt the placement event missed
		safely("SurvivalController", SurvivalController::tick);
		safely("ProjectController", ProjectController::tick); // after the build: it reacts to the round's state this tick
		safely("ContainerWatcher", ContainerWatcher::tick);
		safely("ChestSelector", ChestSelector::tick);
		safely("BaseMarker", BaseMarker::tick);
		safely("MouseFree", MouseFree::tick);
	}

	/** When each subsystem last logged an error (rate limit for {@link #safely}). */
	private static final java.util.Map<String, Long> lastError = new java.util.HashMap<>();

	/** Runs one subsystem's tick, catching and (rate-limited) logging anything it throws. */
	private static void safely(String name, Runnable tick) {
		try {
			tick.run();
		} catch (Throwable t) {
			long now = System.currentTimeMillis();
			Long last = lastError.get(name);
			if (last == null || now - last > 10_000) {
				lastError.put(name, now);
				MinestructorMod.LOGGER.error("Minestructor: {} tick failed", name, t);
			}
		}
	}
}
