package net.travelboy.minestructor.mixin;

import net.minecraft.world.level.block.state.BlockState;

import net.travelboy.minestructor.bot.Scaffold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Makes the bot's own climbing dirt cheap for Baritone to break, while everything else stays expensive.
 *
 * <h2>What</h2>
 * Baritone prices breaking a block on its way as (time to break + {@code blockBreakAdditionalPenalty}) times a
 * per-spot multiplier from its calculation context ({@code CalculationContext.breakCostMultiplierAt}, obfuscated
 * {@code baritone.ca.b(int, int, int, BlockState)} in baritone-api-neoforge 1.18.0: 1, or "impossible" when breaking is
 * off). For a spot holding climbing dirt the bot tracks ({@link Scaffold#trackedAt}), the multiplier becomes
 * {@link #SCAFFOLD_MULTIPLIER}: with the penalty of 100, about one block of walking. "Impossible" (breaking
 * switched off, as in the cleanup, where the bot breaks the dirt itself) is left alone.
 *
 * <h2>Why</h2>
 * Question: "unless it's scaffolding dirt, then it's cheaper, right, to use scaffolding to get where it needs to
 * go?" After every block cost as much as 22 blocks of walking to break, the bot's own dirt included, which is
 * going to be taken down anyway.
 *
 * <h2>Porting notes</h2>
 * Named by its obfuscated name, {@code required: false}: with another Baritone build it's skipped (a warning in the
 * log) and the game still starts. Find the new name with {@code javap}: the class with a constructor
 * {@code (IBaritone, boolean)}; the method is the {@code double ?(int, int, int, BlockState)} that returns 1.0 or
 * 1000000.0 after checking {@code allowBreak} and {@code allowBreakAnyway}. Runs on Baritone's path thread.
 */
// Also Baritone's builder's own context (baritone.dt$a overrides the method without calling it; review finding)
// 1.11.3 (1.21.1): the walk-to-block process (ej$a) also has its own copy of the method, like the builder's (dt$a)
@Mixin(targets = { "baritone.bz", "baritone.ds$a", "baritone.ek$a" }, remap = false) // baritone-api-forge 1.10.5 (1.20.1)
public abstract class ScaffoldBreakCostMixin {
	private static final double SCAFFOLD_MULTIPLIER = 0.05;
	/** Baritone's "impossible" (its COST_INF), the value it uses itself when breaking is off. */
	private static final double NEVER = 1_000_000.0;

	@Inject(method = "b(IIILnet/minecraft/world/level/block/state/BlockState;)D", at = @At("RETURN"), cancellable = true, remap = false)
	private void minestructor$cheapScaffold(int x, int y, int z, BlockState state, CallbackInfoReturnable<Double> cir) {
		if (cir.getReturnValueD() != 1.0)
			return;
		// A block a plan still stands on or places against (the placer's support dirt, the build planner's
		// pillars and supports) is never broken on the way somewhere, tracked climbing dirt or not.
		if (Scaffold.protectedAt(x, y, z))
			cir.setReturnValue(NEVER);
		else if (Scaffold.trackedAt(x, y, z))
			cir.setReturnValue(SCAFFOLD_MULTIPLIER);
	}
}
