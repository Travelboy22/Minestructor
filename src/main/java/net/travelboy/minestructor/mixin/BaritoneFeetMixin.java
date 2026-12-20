package net.travelboy.minestructor.mixin;

import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;

import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Teaches Baritone where the player's feet are when standing on the low step of a stair.
 *
 * <h2>What</h2>
 * Adds a {@code playerFeet()} to Baritone's player context (obfuscated class {@code baritone.gf} in
 * baritone-api-neoforge 1.18.0, the only class implementing {@link IPlayerContext}), overriding the
 * interface's default. Same as the default, plus one case: if the block at the feet is a bottom-half
 * stair, the feet are the block above it, exactly as Baritone already does for slabs.
 *
 * <h2>Why</h2>
 * Test feedback: "something with stairs onto another block then continuing, Baritone just can't
 * get a grip on it". Baritone's default ({@code IPlayerContext.playerFeet}) takes
 * {@code floor(y + 0.1251)} and only moves up for a {@code SlabBlock}. Standing on a stair's lower step
 * (y + 0.5) the feet land inside the stair block, one below where every path node puts them (Baritone
 * plans stairs as full blocks it stands on top of). So the bot is "off the path" the moment it steps
 * onto the low half, re-plans from inside the stair, and its traverse logic sees feet lower than the
 * destination and jumps; it hops off, comes back, and loops.
 *
 * <h2>Porting notes</h2>
 * The target is named by its obfuscated name and the config is {@code required: false} with
 * {@code defaultRequire: 0}: with another Baritone build the class name differs, this mixin is simply
 * skipped (a warning in the log) and the game still starts. Find the new name with
 * {@code javap} on the jar: the one {@code final class ... implements IPlayerContext}.
 */
@Mixin(targets = "baritone.gd", remap = false) // baritone-api-neoforge 1.11.3 (1.21.1)
public abstract class BaritoneFeetMixin implements IPlayerContext {
	@Override
	public BetterBlockPos playerFeet() {
		BetterBlockPos feet = new BetterBlockPos(player().position().x, player().position().y + 0.1251, player().position().z);
		try {
			BlockState s = world().getBlockState(feet);
			if (s.getBlock() instanceof SlabBlock)
				return feet.above();
			if (s.getBlock() instanceof StairBlock && s.getValue(BlockStateProperties.HALF) == Half.BOTTOM)
				return feet.above(); // on the low step: the path thinks of the stair as a full block we stand on
		} catch (NullPointerException ignored) {
			// called while the world is gone (Baritone's own default swallows this too)
		}
		return feet;
	}
}
