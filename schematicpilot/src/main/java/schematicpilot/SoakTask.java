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
	private enum Step { GO, PLACE, DIG, FETCH }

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
	private Step step = Step.GO;
	private int ticks;
	private int tries;
	private int had;
	/** Dug out and still on its way up through the water. */
	private int out;
	private static final int AT_A_TIME = 32;
	private static final int RISES = 40;
	private static final int RISEN = 200;
	private static final int FETCH_LIMIT = 400;

	SoakTask(Pilot pilot, Supply.Batch batch) {
		super(pilot);
		this.powder = batch.options().getFirst();
		this.hard = batch.recipe().result();
		this.before = count();
		this.goal = before + batch.times();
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

	@Override
	void tick() {
		ticks++;
		switch (step) {
			case GO -> go();
			case PLACE -> place();
			case DIG -> dig();
			case FETCH -> fetch();
		}
	}

	private void go() {
		if (walker.active()) {
			walker.tick();
			return;
		}
		if (around(terrain.feet()).size() >= ENOUGH) {
			enter(Step.PLACE);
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

	private void place() {
		if (!terrain.player.onGround() || !bag.settled()) {
			return;
		}
		if (out == 0) {
			had = count();
		}
		int left = Math.min(goal - had - out, bag.count(s -> s.is(powder)));
		if (left <= 0 && out > 0) {
			enter(Step.FETCH);
			return;
		}
		if (left <= 0 || bag.room(hard) <= 0) {
			finish(goal <= count() ? "Done: hardened " + (count() - before) + " " + Rules.name(hard) + "."
					: left <= 0 ? "Ran out of " + Rules.name(powder) + "." : CraftTask.FULL + " There is no room for " + Rules.name(hard) + ".");
			return;
		}
		if (spots.isEmpty()) {
			List<BlockPos> wet = around(terrain.feet());
			if (wet.size() < Math.min(ENOUGH, left)) {
				if (ticks > STEP_LIMIT) {
					enter(Step.GO);
				}
				return;
			}
			// In the shallows it does not sink out of reach.
			wet.sort(java.util.Comparator.comparing(p -> Rules.water(terrain.state(p.below()))));
			spots.addAll(wet.subList(0, Math.min(Math.min(wet.size(), MAX_SPOTS), Math.min(left, bag.room(hard)))));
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
		List<BlockPos> left = spots.stream().filter(this::solid).toList();
		if (left.isEmpty() && ticks > bag.answer()) {
			spots.forEach(terrain::gone);
			out += spots.size();
			spots.clear();
			enter(out >= AT_A_TIME ? Step.FETCH : Step.PLACE);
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
		if (count() < had + out && (collect(s -> s.is(hard), 8) || ticks <= RISES || ticks <= FETCH_LIMIT && swims())) {
			return;
		}
		walker.cancel();
		out = 0;
		tries = count() > had ? 0 : tries + 1;
		if (tries > TRIES) {
			finish("The " + Rules.name(hard) + " did not come into the bag.");
			return;
		}
		enter(around(terrain.feet()).size() >= ENOUGH ? Step.PLACE : Step.GO);
	}

	private boolean swims() {
		return !terrain.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, terrain.player.getBoundingBox().inflate(8), e -> e.isAlive() && e.getItem().is(hard)).isEmpty();
	}

	/** Under water it is out of reach, but it comes up by itself. */
	@Override
	protected boolean fetches(BlockPos lies) {
		return ticks > RISEN || !Rules.water(terrain.state(lies.above()));
	}
}