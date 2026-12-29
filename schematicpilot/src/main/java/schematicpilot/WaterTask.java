package schematicpilot;

import java.util.HashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Fills the empty buckets at a pond, river or water hole nearby, or at a pool of the build that fills up again by itself. */
final class WaterTask extends Task {
	private static final int RADIUS = 40;
	private static final int TRIES = 6;

	private final Set<BlockPos> skipped = new HashSet<>();
	private final int before;
	private BlockPos source;
	private int waited;
	private int tries;
	/** How many were full a moment ago. */
	private int last;

	WaterTask(Pilot pilot) {
		super(pilot);
		this.before = full();
		this.last = before;
	}

	/** Another empty one, and room for it once it is full. */
	private boolean more() {
		boolean free = false;
		int most = 0;
		for (int i = 0; i < 36; i++) {
			net.minecraft.world.item.ItemStack stack = terrain.player.getInventory().getItem(i);
			free |= stack.isEmpty();
			most = Math.max(most, stack.is(Items.BUCKET) ? stack.getCount() : 0);
		}
		return most == 1 || most > 1 && free;
	}

	private int full() {
		return bag.count(s -> s.is(Items.WATER_BUCKET));
	}

	@Override
	String status() {
		return "Fetching water";
	}

	/** Still water that comes back after a bucket of it was taken. */
	@SuppressWarnings("deprecation")
	static boolean refills(Terrain terrain, BlockPos pos) {
		int beside = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			beside += Rules.water(terrain.state(pos.relative(side))) ? 1 : 0;
		}
		return beside >= 2 && (terrain.state(pos.below()).isSolid() || Rules.water(terrain.state(pos.below())));
	}

	/** Water that refills itself, or failing that any water. Of the water that belongs to the build only what refills. */
	static BlockPos find(Pilot pilot, Set<BlockPos> skipped) {
		Terrain terrain = pilot.terrain;
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos p : BlockPos.betweenClosed(feet.offset(-RADIUS, -12, -RADIUS), feet.offset(RADIUS, 12, RADIUS))) {
			if (!Rules.water(terrain.state(p)) || !(terrain.state(p).getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) || !terrain.state(p.above()).isAir() || skipped.contains(p)) {
				continue;
			}
			boolean refills = refills(terrain, p);
			if (!refills && pilot.site.test(p)) {
				continue;
			}
			double score = Math.sqrt(p.distSqr(feet)) + (refills ? 0 : 1000);
			if (score < bestScore) {
				best = p.immutable();
				bestScore = score;
			}
		}
		return best;
	}

	private static boolean sees(Terrain terrain, Vec3 eye, BlockPos water, double range) {
		Vec3 point = Vec3.atCenterOf(water).add(0, 0.3, 0);
		if (eye.distanceTo(point) > range) {
			return false;
		}
		Vec3 past = eye.add(point.subtract(eye).scale(1.05));
		BlockHitResult hit = terrain.level.clip(new ClipContext(eye, past, ClipContext.Block.OUTLINE, ClipContext.Fluid.SOURCE_ONLY, terrain.player));
		return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(water);
	}

	@Override
	void tick() {
		if (waited > 0 && full() == last) {
			waited--;
			return;
		}
		if (full() > last) {
			// The next one right here, if there is one and the water has come back.
			last = full();
			waited = 0;
			tries = 0;
			if (!more()) {
				finish("Done: filled " + (full() - before) + " buckets.");
				return;
			}
			source = null;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				skipped.add(source);
				source = null;
			}
			return;
		}
		if (source == null) {
			source = find(pilot, skipped);
			if (source == null || skipped.size() > TRIES) {
				finish(full() > before ? "Done: filled " + (full() - before) + " buckets." : "No water within reach.");
				return;
			}
		}
		if (!sees(terrain, terrain.player.getEyePosition(), source, 4.3)) {
			BlockPos goal = source;
			if (!approach(goal, PathSearch.build(java.util.List.of(goal), pos -> !terrain.water(pos)
					&& sees(terrain, new Vec3(pos.getX() + 0.5, terrain.standY(pos) + 1.62, pos.getZ() + 0.5), goal, 3.9)), false, null)) {
				skipped.add(goal);
				source = null;
			}
			return;
		}
		boolean ready = bag.equip(s -> s.is(Items.BUCKET));
		boolean aimed = Controls.lookAt(terrain.player, Vec3.atCenterOf(source).add(0, 0.3, 0));
		if (ready && aimed) {
			if (++tries > TRIES) {
				skipped.add(source);
				source = null;
				tries = 0;
				return;
			}
			Pilot.debug("fills a bucket at " + source.toShortString() + ", standing at " + terrain.feet().toShortString());
			pilot.controls.clickUse = true;
			waited = 12;
		}
	}
}