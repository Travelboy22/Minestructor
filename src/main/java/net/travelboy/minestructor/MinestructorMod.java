package net.travelboy.minestructor;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.travelboy.minestructor.bot.MinestructorClient;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Minestructor's mod entry point.
 *
 * <p>Minestructor is client-only: it turns the player's own character into a bot that builds
 * Litematica schematics and plays survival, driving Baritone for pathfinding. Nothing runs on a
 * dedicated server, so the mod is declared for the client dist only and its whole setup is
 * {@link MinestructorClient#init}, which registers the key bindings, HUD layers and
 * per-tick listeners. All of the bot's code lives in {@code net.travelboy.minestructor.bot};
 * start reading at {@link MinestructorClient}.
 */
@Mod(MinestructorMod.MODID)
public final class MinestructorMod {
	public static final String MODID = "minestructor";
	public static final Logger LOGGER = LogManager.getLogger(MinestructorMod.class);

	public MinestructorMod() {
		// Forge 1.20.1 has no client-only @Mod: do nothing on a dedicated server
		if (FMLEnvironment.dist == Dist.CLIENT)
			MinestructorClient.init(FMLJavaModLoadingContext.get().getModEventBus());
	}
}
