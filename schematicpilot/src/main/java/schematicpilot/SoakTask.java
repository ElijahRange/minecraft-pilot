package schematicpilot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Makes concrete out of its powder: puts a few at a time into the water of a pond, where they are hard at once, and digs them out again. */
final class SoakTask extends Task {
	private enum Step { GO, IN, PLACE, DIG, FETCH, BACK }

	static final String DRY = "There is no water within reach";
	private static final int AROUND = 3;
	private static final int MAX_SPOTS = 8;
	private static final int ENOUGH = 3;
	private static final double REACH = 4;
	private static final int TRIES = 5;
	private static final int STEP_LIMIT = 200;
	private static final int BY_HAND = 80;
	private static final double EYES = 1.62;

	private final Item powder;
	private final Item hard;
	private final int before;
	private final int goal;
	private final Fast fast;
	private final List<BlockPos> spots = new ArrayList<>();
	private final Set<BlockPos> dry = new HashSet<>();
	private final Dive dive;
	/**
	 * The water it stands in, up to the chest, with more of it all around. What it digs out of the eight blocks around it comes into the
	 * bag by itself from there. From the bank it had to fetch every single one. Null when it works from the bank.
	 */
	private BlockPos pool;
	/** The first one of all is what it stands on in there, because without ground under the feet digging takes five times as long. It is dug out last. */
	private BlockPos footing;
	/** The next ones go into the water around that, two blocks from the middle. What it digs out drifts for ten blocks, and this keeps it in reach. */
	private final List<BlockPos> fence = new ArrayList<>();
	private static final int WORTH_FENCING = 48;
	/** The corners of the ring and its sides take turns. The ones that stay fill the others up again. */
	private int turn;
	/** It did not get to its place in the water. */
	private boolean fromBank;
	private static final int POOL_NEAR = 8;
	private static final int COMES = 14;
	/** Where it stood by the water, and goes back to after a dive. */
	private BlockPos stand;
	private Step step = Step.GO;
	private int ticks;
	private int tries;
	private int had;
	/** Dug out and still on its way up through the water. */
	private int out;
	private static final int AT_A_TIME = 64;
	private static final int RISES = 40;
	private static final int RISEN = 200;
	/** For the last of all there is nothing to go on with instead, so it takes its time. */
	private static final int LAST_LIMIT = 800;
	private static final int LAST_FAR = 14;
	private static final int FETCH_LIMIT = 400;

	SoakTask(Pilot pilot, Supply.Batch batch) {
		super(pilot);
		this.powder = batch.options().getFirst();
		this.hard = batch.recipe().result();
		this.before = count();
		this.goal = before + batch.times();
		this.dive = new Dive(pilot);
		this.fast = new Fast(pilot.mc, terrain, hands.placer, pilot.tricks.on(Tricks.Kind.REACH));
	}

	private int count() {
		return bag.count(s -> s.is(hard));
	}

	@Override
	String status() {
		return "Hardening concrete in water, " + Math.max(0, goal - count()) + " to go";
	}

	private void enter(Step next) {
		step = next;
		ticks = 0;
	}

	/** Water beside this place that comes back when it is taken away. Every other block, so that each has water on all sides. */
	private List<BlockPos> around(BlockPos feet) {
		List<BlockPos> wet = new ArrayList<>();
		if (!terrain.anchor(feet.below()) || !terrain.state(feet).isAir()) {
			return wet;
		}
		Vec3 eye = Vec3.atBottomCenterOf(feet).add(0, EYES, 0);
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-AROUND, -2, -AROUND), feet.offset(AROUND, -1, AROUND))) {
			if ((pos.getX() + pos.getZ() & 1) == 0 && terrain.state(pos).getBlock() instanceof LiquidBlock && Rules.water(terrain.state(pos)) && terrain.state(pos.above()).isAir()
					&& WaterTask.refills(terrain, pos) && !pilot.site.test(pos) && new AABB(pos).distanceToSqr(eye) < REACH * REACH) {
				wet.add(pos.immutable());
			}
		}
		return wet;
	}

	/** The water around the player that is there again. */
	private List<BlockPos> ring() {
		List<BlockPos> wet = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(pool.offset(-1, 0, -1), pool.offset(1, 0, 1))) {
			if (!pos.equals(pool) && (fence.isEmpty() || (pos.distManhattan(pool) & 1) == (turn & 1)) && terrain.state(pos).getBlock() instanceof LiquidBlock && Rules.water(terrain.state(pos))) {
				wet.add(pos.immutable());
			}
		}
		return wet;
	}

	@Override
	void tick() {
		ticks++;
		switch (step) {
			case GO -> go();
			case IN -> in();
			case PLACE -> place();
			case DIG -> dig();
			case FETCH -> fetch();
			case BACK -> back();
		}
	}

	private void go() {
		if (walker.active()) {
			walker.tick();
			return;
		}
		if (around(terrain.feet()).size() >= ENOUGH) {
			pool = pool();
			enter(pool == null ? Step.PLACE : Step.IN);
			return;
		}
		BlockPos water = tries++ > TRIES ? null : WaterTask.find(pilot, dry);
		if (water == null) {
			finish(DRY + " to harden " + Rules.name(powder) + " in.");
			return;
		}
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return around(pos).size() >= ENOUGH;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, Math.sqrt(pos.distSqr(water)) - AROUND);
			}
		}, true, Bag::scaffold);
		dry.add(water);
	}

	/** Open water with two more blocks of it on every side, so that all of it comes back when it is taken away. */
	private BlockPos pool() {
		if (fromBank || !pilot.tricks.on(Tricks.Kind.WATER)) {
			// Without that it can't stay at one height in there.
			return null;
		}
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-POOL_NEAR, -2, -POOL_NEAR), feet.offset(POOL_NEAR, 0, POOL_NEAR))) {
			if ((best == null || pos.distSqr(feet) < best.distSqr(feet)) && terrain.state(pos.above(2)).isAir() && open(pos)) {
				best = pos.immutable();
			}
		}
		return best;
	}

	private boolean open(BlockPos middle) {
		for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-2, 0, -2), middle.offset(2, 0, 2))) {
			if (!(terrain.state(pos).getBlock() instanceof LiquidBlock) || !Rules.water(terrain.state(pos)) || !terrain.state(pos.above()).isAir() || pilot.site.test(pos)) {
				return false;
			}
		}
		return true;
	}

	/** Stays where it is in the water. Returns true once it is there. */
	private boolean hold() {
		Vec3 at = Vec3.atBottomCenterOf(pool);
		pilot.controls.depth = pool.getY() - 0.05;
		pilot.controls.wade = at;
		Vec3 is = terrain.player.position();
		return Math.hypot(is.x - at.x, is.z - at.z) < 0.2 && Math.abs(is.y - pool.getY()) < 0.1 && terrain.player.onGround();
	}

	/** Returns true once the fence stands, or there is too little to do for one. */
	private boolean fenced() {
		if (!fence.isEmpty() || goal - count() < WORTH_FENCING || bag.count(s -> s.is(powder)) < WORTH_FENCING) {
			return true;
		}
		if (!bag.settled() || !bag.hold(powder)) {
			return false;
		}
		for (BlockPos pos : BlockPos.betweenClosed(pool.offset(-2, 0, -2), pool.offset(2, 0, 2))) {
			if (pos.distChessboard(pool) == 2 && fast.place(new Placer.Job(pos.immutable(), Block.byItem(hard).defaultBlockState(), s -> s.is(powder), powder, false))) {
				fence.add(pos.immutable());
				bag.spent();
			}
		}
		fast.finish();
		terrain.placed.addAll(fence);
		return !fence.isEmpty();
	}

	/** Over the water to its place, and down into it. */
	private void in() {
		if (ticks > STEP_LIMIT) {
			walker.cancel();
			pool = null;
			fromBank = true;
			enter(Step.BACK);
			return;
		}
		if (terrain.feet().getX() == pool.getX() && terrain.feet().getZ() == pool.getZ()) {
			walker.cancel();
			if (!solid(pool.below())) {
				if (bag.settled() && bag.hold(powder) && fast.place(new Placer.Job(pool.below(), Block.byItem(hard).defaultBlockState(), s -> s.is(powder), powder, false))) {
					fast.finish();
					bag.spent();
					footing = pool.below();
					terrain.placed.add(footing);
				}
				return;
			}
			if (hold() && fenced()) {
				enter(Step.PLACE);
			}
			return;
		}
		if (!walker.active()) {
			walker.start(PathSearch.at(pool.above()), false, null);
			return;
		}
		walker.tick();
	}

	private void place() {
		if (pool != null ? !hold() || !bag.settled() : !terrain.player.onGround() || !bag.settled()) {
			if (pool != null && ticks > STEP_LIMIT) {
				enter(Step.IN);
			}
			return;
		}
		if (pool == null) {
			stand = terrain.feet().immutable();
		}
		if (out == 0) {
			had = count();
		}
		int left = Math.min(goal - had - out, bag.count(s -> s.is(powder)));
		if (!fence.isEmpty() && (goal - had - out <= fence.size() + 1 || bag.count(s -> s.is(powder)) == 0)) {
			spots.addAll(fence);
			fence.clear();
			enter(Step.DIG);
			return;
		}
		if (footing != null && (goal - had - out <= 1 || bag.count(s -> s.is(powder)) == 0)) {
			spots.add(footing);
			footing = null;
			enter(Step.DIG);
			return;
		}
		if (left <= 0 && out > 0) {
			enter(Step.FETCH);
			return;
		}
		if (left <= 0 || bag.room(hard) <= 0) {
			finish(goal <= count() ? "Done: hardened " + (count() - before) + " " + Rules.name(hard) + "."
					: left <= 0 ? "Ran out of " + Rules.name(powder) + "." : CraftTask.FULL + " There is no room for " + Rules.name(hard) + ".");
			return;
		}
		// What is still on its way needs a place as well.
		int room = bag.room(hard) - Math.max(0, had + out - count());
		if (room <= 0) {
			enter(Step.FETCH);
			return;
		}
		if (spots.isEmpty()) {
			List<BlockPos> wet = pool == null ? around(terrain.feet()) : ring();
			if (wet.size() < Math.min(ENOUGH, left)) {
				if (ticks > STEP_LIMIT) {
					enter(Step.GO);
				}
				return;
			}
			// In the shallows it does not sink out of reach.
			wet.sort(java.util.Comparator.comparing(p -> Rules.water(terrain.state(p.below()))));
			// The fence and the footing are part of what is to be made.
			int more = Math.min(Math.min(left, goal - had - out - fence.size() - (footing == null ? 0 : 1)), room);
			spots.addAll(wet.subList(0, Math.min(Math.min(wet.size(), MAX_SPOTS), Math.max(1, more))));
			ticks = 0;
		}
		if (!bag.hold(powder)) {
			if (ticks > STEP_LIMIT) {
				finish("I could not take " + Rules.name(powder) + " into my hand.");
			}
			return;
		}
		spots.removeIf(spot -> !fast.place(new Placer.Job(spot, Block.byItem(hard).defaultBlockState(), s -> s.is(powder), powder, false)));
		fast.finish();
		spots.forEach(spot -> {
			bag.spent();
			// Known as its own, so that it is cleared away should the job end here.
			terrain.placed.add(spot);
		});
		if (spots.isEmpty()) {
			if (++tries > TRIES) {
				finish("I cannot put " + Rules.name(powder) + " into the water here.");
			}
			return;
		}
		enter(Step.DIG);
	}

	private boolean solid(BlockPos pos) {
		return !terrain.state(pos).isAir() && !(terrain.state(pos).getBlock() instanceof LiquidBlock);
	}

	private void dig() {
		if (pool != null) {
			hold();
		}
		List<BlockPos> left = spots.stream().filter(this::solid).toList();
		if (left.isEmpty() && ticks > bag.answer()) {
			spots.forEach(terrain::gone);
			out += spots.size();
			spots.clear();
			turn++;
			enter(out >= AT_A_TIME && fence.isEmpty() && footing == null ? Step.FETCH : Step.PLACE);
			return;
		}
		if (ticks > STEP_LIMIT) {
			finish("I cannot dig the " + Rules.name(hard) + " out of the water again.");
			return;
		}
		if (left.isEmpty() || ticks <= bag.answer()) {
			// Dug before the server has answered it would come back.
			return;
		}
		if (pilot.far.on() && ticks < BY_HAND) {
			pilot.far.sweep(left);
		} else {
			hands.dig(left.getFirst());
		}
	}

	private void fetch() {
		if (pool != null && ticks <= COMES && count() < had + out) {
			// The last ones are on their way into the bag.
			hold();
			return;
		}
		// At the very end it goes by what is still drifting about, not by what it has reckoned.
		boolean last = pool != null && bag.count(s -> s.is(powder)) == 0;
		boolean due = count() < had + out || last && count() < goal && ticks <= LAST_LIMIT && adrift(LAST_FAR) > 0;
		if (due && last && ticks % RISEN == 0) {
			dive.forget();
		}
		if (due && !collecting() && dive.loot(hard, true)) {
			walker.cancel();
			return;
		}
		if (due && (collect(s -> s.is(hard), last ? LAST_FAR : 8) || ticks <= RISES || ticks <= (last ? LAST_LIMIT : FETCH_LIMIT) && adrift(last ? LAST_FAR : 8) > 0)) {
			return;
		}
		walker.cancel();
		if (last && count() < goal) {
			Pilot.debug("hardening leaves " + adrift(32) + " behind after " + ticks + " ticks, " + (had + out - count()) + " short of what it reckoned");
		}
		out = 0;
		if (pool != null && (goal <= count() || bag.count(s -> s.is(powder)) == 0)) {
			finish(goal <= count() ? "Done: hardened " + (count() - before) + " " + Rules.name(hard) + "." : "Ran out of " + Rules.name(powder) + ".");
			return;
		}
		tries = count() > had ? 0 : tries + 1;
		if (tries > TRIES) {
			finish("The " + Rules.name(hard) + " did not come into the bag.");
			return;
		}
		enter(pool != null ? Step.IN : around(terrain.feet()).size() >= ENOUGH ? Step.PLACE : stand != null ? Step.BACK : Step.GO);
	}

	/** Out of the water, to the same place on the bank. */
	private void back() {
		if (stand == null) {
			enter(Step.GO);
			return;
		}
		if (ticks == 1) {
			walker.start(PathSearch.at(stand), true, Bag::scaffold);
			return;
		}
		if (walker.active() && walker.tick() != Hands.Result.FAILED && ticks <= STEP_LIMIT) {
			return;
		}
		walker.cancel();
		stand = null;
		enter(around(terrain.feet()).size() >= ENOUGH ? Step.PLACE : Step.GO);
	}

	/** So many still lie or float around here. */
	private int adrift(int far) {
		return terrain.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, terrain.player.getBoundingBox().inflate(far), e -> e.isAlive() && e.getItem().is(hard)).stream()
				.mapToInt(e -> e.getItem().getCount()).sum();
	}

	/** In the water it dives for it. Only when that has come to nothing it tries this way. */
	@Override
	protected boolean fetches(BlockPos lies) {
		return ticks > RISEN || !Rules.water(terrain.state(lies));
	}
}