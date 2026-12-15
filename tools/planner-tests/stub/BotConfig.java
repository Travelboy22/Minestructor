package net.travelboy.minestructor.bot;

/**
 * Test-only stand-in for the mod's BotConfig, so the planners (BuildSolver reads one setting) compile and run
 * offline without Minecraft. Never copy this into the mod. TIDY=0 turns the tidy-dirt rule off, as the
 * "Tidy dirt" option does in game (on by default).
 */
final class BotConfig {
	static boolean tidyDirt = !"0".equals(System.getenv("TIDY"));

	private BotConfig() {
	}
}
