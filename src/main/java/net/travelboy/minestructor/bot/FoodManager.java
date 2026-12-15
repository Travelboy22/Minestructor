package net.travelboy.minestructor.bot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Set;

/**
 * Keeps the player fed during long jobs: when hunger gets low, picks the best safe food in the
 * inventory and eats it the normal way (holding the use key), until nearly full.
 *
 * <h2>How eating works</h2>
 * SELECT: pick the best food ({@link #bestFoodSlot}) and put it in the hand (hotbar select, or a
 * SWAP click from the main inventory) -> START: after a short delay, press and hold the use key
 * ({@code keyUse.setDown(true)}) and call {@code useItem} -> HOLD: keep holding while
 * {@code isUsingItem()} (vanilla eating takes 32 ticks; give up after 80), then release so nothing
 * else gets right-clicked -> back to SELECT. Stops at {@code max(FULL, eatAt + 2)} food or after 8
 * bites.
 * <p>
 * Callers (BuildController, Guardian while sheltering, the survival jobs) decide WHEN to eat with
 * {@link #hungry} and only start eating at safe moments; they call {@link #tick()} while
 * {@link #isActive()} and {@link #cancel()} when interrupted.
 *
 * <h2>Food choice</h2>
 * "Safe" = has the FOOD component and isn't in {@link #AVOID} (harmful effects, teleporting, or too
 * valuable to eat casually). Among safe foods: the largest nutrition that doesn't overfill, else the
 * smallest that does; hotbar items win ties.
 */
public final class FoodManager {
	/** Legacy default eat threshold (the live value is {@link BotConfig#eatAt}). */
	public static final int EAT_AT = 14;
	/** Stop eating at or above this. */
	public static final int FULL = 18;
	/** Below this, regeneration stops and starving is close: the bot pauses if it has no food at all. */
	public static final int STARVING = 6;

	/** Foods the bot never eats on its own (harmful, teleporting, or too valuable). */
	private static final Set<Item> AVOID = Set.of(Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO, Items.PUFFERFISH, Items.CHICKEN,
			Items.SUSPICIOUS_STEW, Items.CHORUS_FRUIT, Items.GOLDEN_APPLE, Items.ENCHANTED_GOLDEN_APPLE, Items.GOLDEN_CARROT);

	/** Eating phases; see the class comment. */
	private enum Step {
		SELECT, START, HOLD
	}

	private static boolean active = false;
	private static Step step = Step.SELECT;
	private static int timer = 0;
	/** Items eaten in this session (capped at 8 as a safety stop). */
	private static int bites = 0;

	private FoodManager() {
	}

	/** True while eating. */
	public static boolean isActive() {
		return active;
	}

	/** True if the player is in survival and hungry enough to eat. */
	public static boolean hungry(LocalPlayer p) {
		return !p.getAbilities().instabuild && !p.getAbilities().invulnerable && p.getFoodData().getFoodLevel() <= BotConfig.eatAt;
	}

	/** True at or below {@link #STARVING} food in survival (natural regeneration has stopped). */
	public static boolean starving(LocalPlayer p) {
		return !p.getAbilities().instabuild && !p.getAbilities().invulnerable && p.getFoodData().getFoodLevel() <= STARVING;
	}

	/** True if the bot may eat this item on its own (see {@link #AVOID}). */
	public static boolean isSafeFood(ItemStack s) {
		return !s.isEmpty() && s.has(DataComponents.FOOD) && !AVOID.contains(s.getItem());
	}

	/** Number of safe food items in the inventory. */
	public static int foodCount(LocalPlayer p) {
		int n = 0;
		Inventory inv = p.getInventory();
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++)
			if (isSafeFood(inv.getItem(i)))
				n += inv.getItem(i).getCount();
		return n;
	}

	/** True if the inventory holds any safe food. */
	public static boolean hasFood(LocalPlayer p) {
		return bestFoodSlot(p) >= 0;
	}

	/** The food that best fills the gap without wasting much: largest nutrition that still fits, else the smallest. */
	private static int bestFoodSlot(LocalPlayer p) {
		Inventory inv = p.getInventory();
		int missing = 20 - p.getFoodData().getFoodLevel();
		int best = -1, bestScore = Integer.MIN_VALUE;
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!isSafeFood(s))
				continue;
			FoodProperties f = s.get(DataComponents.FOOD);
			if (f == null)
				continue;
			int n = f.nutrition();
			int score = n <= missing ? 100 + n * 4 + (int) f.saturation() : 50 - n; // fits: bigger is better; overfills: smaller is better
			if (Inventory.isHotbarSlot(i))
				score += 1; // no swap needed
			if (score > bestScore) {
				bestScore = score;
				best = i;
			}
		}
		return best;
	}

	/** Starts an eating session. */
	public static void start() {
		active = true;
		step = Step.SELECT;
		timer = 0;
		bites = 0;
		selects = 0;
	}

	/** Food selections this session (see the retry guard in {@link #tick}). */
	private static int selects = 0;

	// Food used to have its own slots (1-5, eatingSlot); it now goes into the shared hotbar
	// rotation (Hotbar), which also keeps out of slot 9 where Baritone keeps its dirt.

	/** Stops eating immediately and releases the use key (always safe to call). */
	public static void cancel() {
		Minecraft mc = Minecraft.getInstance();
		mc.options.keyUse.setDown(false);
		if (active && mc.player != null && mc.player.isUsingItem() && mc.gameMode != null)
			mc.gameMode.releaseUsingItem(mc.player);
		active = false;
	}

	/** Advances the eating session by one tick. */
	public static void tick() {
		if (!active)
			return;
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.gameMode == null) {
			cancel();
			return;
		}
		switch (step) {
			case SELECT -> {
				if (p.getFoodData().getFoodLevel() >= Math.max(FULL, BotConfig.eatAt + 2) || bites >= 8) {
					cancel();
					return;
				}
				int slot = bestFoodSlot(p);
				if (slot < 0) {
					cancel();
					return;
				}
				Inventory inv = p.getInventory();
				if (++selects > 4) {
					// Something keeps putting another item in that slot: give up for now instead of
					// flipping items back and forth forever.
					cancel();
					return;
				}
				if (Inventory.isHotbarSlot(slot)) {
					inv.setSelectedSlot(slot);
				} else {
					int hotbar = Hotbar.bring(p, slot, java.util.Set.of()); // Hotbar rotation
					if (hotbar >= 0)
						inv.setSelectedSlot(hotbar);
				}
				step = Step.START;
				timer = 0;
			}
			case START -> {
				if (++timer < BotConfig.inventoryMoveDelayTicks)
					return;
				if (!isSafeFood(p.getMainHandItem())) {
					step = Step.SELECT;
					return;
				}
				// Eat it the normal way: start using and keep the use button held.
				mc.options.keyUse.setDown(true);
				mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
				step = Step.HOLD;
				timer = 0;
			}
			case HOLD -> {
				timer++;
				if (p.isUsingItem() && timer < 80) {
					mc.options.keyUse.setDown(true);
					return;
				}
				mc.options.keyUse.setDown(false); // let go right away so nothing else gets right-clicked
				if (timer >= 80 && p.isUsingItem())
					mc.gameMode.releaseUsingItem(p);
				bites++;
				selects = 0; // that one worked: the retry guard only counts selections that didn't
				step = Step.SELECT;
				timer = 0;
			}
		}
	}
}
