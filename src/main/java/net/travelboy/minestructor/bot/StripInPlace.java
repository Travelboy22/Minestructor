package net.travelboy.minestructor.bot;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * Stripped logs (and stripped wood) built as plain ones and stripped where they stand.
 *
 * <h2>Why</h2>
 * Log watch, overnight: strip jobs took 42 of 457 minutes (9%): each stripped log was put down in the base, stripped,
 * broken and picked up again (PLACE 108 s, BREAK 82 s for 44 logs), and then carried to the build and placed a second
 * time. A player puts the plain log where it belongs and right-clicks it with an axe: one extra click per log.
 *
 * <h2>How</h2>
 * <ul>
 *   <li>{@link #carriedFor}: for a stripped item, the plain logs it carries count too when it has an axe, so the build
 *       plans those blocks;</li>
 *   <li>{@link #substitute}: the block to put down for a stripped target it has no stripped logs for: the plain log, the
 *       same axis (the click rule is the same, so the planner's spot and click hold);</li>
 *   <li>{@link #needsStrip}: the plain log is in place where the stripped one belongs: the runner strips it now
 *       (BuildRunner, a smooth turn onto a face it can see, the axe, a right click, a check).</li>
 * </ul>
 * The project no longer starts strip jobs while this is on ({@link BotConfig#stripInPlace}); it plans the plain logs
 * (and an axe) instead.
 */
final class StripInPlace {
	private StripInPlace() {
	}

	static boolean enabled() {
		return BotConfig.stripInPlace;
	}

	/** The plain log or wood a stripped item is made from, or null if it isn't a stripped item. */
	static @Nullable Item plainFor(Item item) {
		return StripJob.plainFor(item);
	}

	/** An axe anywhere in the inventory. */
	static boolean hasAxe(LocalPlayer player) {
		var inv = player.getInventory();
		for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++)
			if (inv.getItem(i).is(ItemTags.AXES))
				return true;
		return false;
	}

	/** How many of {@code item} it can place: for a stripped item also the plain ones, with an axe to strip them. */
	static int carriedFor(@Nullable LocalPlayer player, Item item, Map<Item, Integer> carried) {
		int n = carried.getOrDefault(item, 0);
		if (!enabled() || player == null)
			return n;
		Item plain = plainFor(item);
		if (plain == null || !hasAxe(player))
			return n;
		return n + carried.getOrDefault(plain, 0);
	}

	/** {@code carried} with every stripped item the build needs counted as above (a view for "how many can it place"). */
	static Map<Item, Integer> withPlain(@Nullable LocalPlayer player, Map<Item, Integer> carried, Iterable<Item> wanted) {
		if (!enabled() || player == null || !hasAxe(player))
			return carried;
		Map<Item, Integer> out = new HashMap<>(carried);
		for (Item it : wanted) {
			Item plain = plainFor(it);
			if (plain != null)
				out.put(it, carried.getOrDefault(it, 0) + carried.getOrDefault(plain, 0));
		}
		return out;
	}

	/** The plain block state for a stripped one (same axis), or null. */
	static @Nullable BlockState plainState(BlockState stripped, Item strippedItem) {
		Item plain = plainFor(strippedItem);
		if (!(plain instanceof BlockItem bi))
			return null;
		BlockState s = bi.getBlock().defaultBlockState();
		if (s.hasProperty(BlockStateProperties.AXIS) && stripped.hasProperty(BlockStateProperties.AXIS))
			s = s.setValue(BlockStateProperties.AXIS, stripped.getValue(BlockStateProperties.AXIS));
		return s;
	}

	/**
	 * The block to put down for {@code b}: itself, or, for a stripped log it carries none of while it carries the plain
	 * log and an axe, the plain log (the same axis).
	 */
	static MaterialReport.Pending substitute(@Nullable LocalPlayer player, MaterialReport.Pending b, Map<Item, Integer> carried) {
		if (!enabled() || player == null || carried.getOrDefault(b.item(), 0) > 0)
			return b;
		Item plain = plainFor(b.item());
		if (plain == null || carried.getOrDefault(plain, 0) <= 0 || !hasAxe(player))
			return b;
		BlockState ps = plainState(b.state(), b.item());
		return ps == null ? b : new MaterialReport.Pending(b.pos(), ps, plain);
	}

	/**
	 * A ray from the eye that really hits the log at {@code p}, within reach (log watch, 09:34: "strip in place at
	 * -38 -56 65: no face of the log in sight to strip it", twice, right after placing them: {@link BlockPlacer#visibleHit}
	 * only tries the middle and six points near it, and a log just put down at a grazing angle shows only an edge). First
	 * along the ray of the click that placed it ({@code via}: that ray runs through the new block, so it meets its near
	 * face), then the placer's points, then a 4×4 grid on every face turned toward the eye.
	 */
	static net.minecraft.world.phys.@Nullable BlockHitResult hitOn(Level level, LocalPlayer player, BlockPos p, net.minecraft.world.phys.@Nullable Vec3 via) {
		net.minecraft.world.phys.Vec3 eye = player.getEyePosition();
		if (via != null) {
			net.minecraft.world.phys.BlockHitResult r = ray(level, player, eye, via, p);
			if (r != null)
				return r;
		}
		net.minecraft.world.phys.BlockHitResult v = BlockPlacer.visibleHit(level, player, p);
		if (v != null)
			return v;
		net.minecraft.world.phys.Vec3 c = net.minecraft.world.phys.Vec3.atCenterOf(p);
		double[] g = { 0.15, 0.38, 0.62, 0.85 };
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.values()) {
			net.minecraft.world.phys.Vec3 n = new net.minecraft.world.phys.Vec3(d.getStepX(), d.getStepY(), d.getStepZ());
			net.minecraft.world.phys.Vec3 fc = c.add(n.scale(0.5));
			if (eye.subtract(fc).dot(n) <= 0)
				continue; // that face is turned away
			for (double a : g)
				for (double b : g) {
					double fx = d.getStepX() > 0 ? 1 : 0, fy = d.getStepY() > 0 ? 1 : 0, fz = d.getStepZ() > 0 ? 1 : 0;
					double x, y, z; // the face's own coordinate fixed, the other two over the grid
					if (d.getStepX() != 0) {
						x = fx; y = a; z = b;
					} else if (d.getStepY() != 0) {
						x = a; y = fy; z = b;
					} else {
						x = a; y = b; z = fz;
					}
					x += p.getX();
					y += p.getY();
					z += p.getZ();
					net.minecraft.world.phys.BlockHitResult r = ray(level, player, eye, new net.minecraft.world.phys.Vec3(x, y, z), p);
					if (r != null)
						return r;
				}
		}
		return null;
	}

	/** The ray from {@code eye} toward {@code aim} (a little past it) hits {@code p} first, within reach. */
	private static net.minecraft.world.phys.@Nullable BlockHitResult ray(Level level, LocalPlayer player, net.minecraft.world.phys.Vec3 eye,
			net.minecraft.world.phys.Vec3 aim, BlockPos p) {
		net.minecraft.world.phys.Vec3 dir = aim.subtract(eye);
		if (dir.lengthSqr() < 1.0E-6)
			return null;
		net.minecraft.world.phys.Vec3 to = eye.add(dir.normalize().scale(PlacementPlanner.REACH + 0.5));
		net.minecraft.world.phys.BlockHitResult r = level.clip(new net.minecraft.world.level.ClipContext(eye, to, net.minecraft.world.level.ClipContext.Block.OUTLINE,
				net.minecraft.world.level.ClipContext.Fluid.NONE, player));
		if (r.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && r.getBlockPos().equals(p) && eye.distanceTo(r.getLocation()) <= PlacementPlanner.REACH + 0.2)
			return r;
		return null;
	}

	/**
	 * A shopping list with the stripped logs the chests aren't known to hold asked for as plain logs (log watch,
	 * 09:26-09:34: rounds ended "Out of materials" needing stripped_oak_log=18..39 while the chest trips asked for stripped
	 * logs, which the chests don't have, and left the plain ones there).
	 * (log watch, 10:16-10:18: "Fetched 128 items from storage" on every one of 8 trips a second apart, then put
	 * away again): the plain logs it already carries are taken off; they were asked for again and again.
	 */
	static Map<Item, Integer> shopPlain(@Nullable LocalPlayer player, Map<Item, Integer> shopping, Map<Item, Integer> carried) {
		if (!enabled() || player == null || !hasAxe(player))
			return shopping;
		Map<Item, Integer> out = new java.util.LinkedHashMap<>();
		Map<Item, Integer> plainLeft = new HashMap<>(); // The plain logs it carries already count, once
		for (Map.Entry<Item, Integer> e : shopping.entrySet()) {
			Item plain = plainFor(e.getKey());
			if (plain == null) {
				out.merge(e.getKey(), e.getValue(), Integer::sum);
				continue;
			}
			int stripped = Math.min(e.getValue(), RestockTrip.obtainable(Map.of(e.getKey(), e.getValue())));
			if (stripped > 0)
				out.merge(e.getKey(), stripped, Integer::sum);
			int short_ = e.getValue() - stripped;
			int have = plainLeft.computeIfAbsent(plain, k -> carried.getOrDefault(k, 0));
			int use = Math.min(have, short_);
			plainLeft.put(plain, have - use);
			if (short_ - use > 0)
				out.merge(plain, short_ - use, Integer::sum); // Only what it doesn't carry
		}
		return out;
	}

	/** What to keep on the bot for the build: the plain logs for its stripped ones too (they used to go in the chests). */
	static Map<Item, Integer> keepPlain(Map<Item, Integer> keep) {
		if (!enabled())
			return keep;
		Map<Item, Integer> out = new HashMap<>(keep);
		for (Map.Entry<Item, Integer> e : keep.entrySet()) {
			Item plain = plainFor(e.getKey());
			if (plain != null)
				out.merge(plain, e.getValue(), Integer::sum);
		}
		return out;
	}

	/** The plain log stands where {@code target} (a stripped log) belongs, the same axis: it only needs the axe. */
	static boolean needsStrip(Level level, BlockPos pos, BlockState target, Item targetItem) {
		BlockState ps = plainState(target, targetItem);
		return ps != null && level.getBlockState(pos).equals(ps);
	}
}
