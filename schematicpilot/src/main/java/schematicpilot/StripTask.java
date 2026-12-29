package schematicpilot;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Takes the bark off logs that are not for placing, such as those for shelves. The game only does that to a log that stands, so a few
 * at a time are put down around the player, clicked with an axe and dug out again. Gravel for flint is put down and dug out the same
 * way, over and over, as one in ten gives a flint and the others come back as they were.
 */
final class StripTask extends Task {
	private enum Step { PLACE, STRIP, DIG, FETCH }

	private static final int MAX_SPOTS = 6;
	/** With fewer around it, it looks for a better place first. */
	private static final int ENOUGH = 4;
	private static final int TRIES = 4;
	private static final int STEP_LIMIT = 200;
	private static final int APPEARS = 20;
	/** The server has to know that the player sneaks. */
	private static final int SNEAKING = 3;

	private final Item log;
	private final Item bare;
	private final boolean sifts;
	private final int before;
	private final int goal;
	private final Fast fast;
	private final List<BlockPos> spots = new ArrayList<>();
	private final List<BlockPos> dug = new ArrayList<>();
	private Step step = Step.PLACE;
	private int ticks;
	private int tries;
	private int had;
	private int clicked;
	private int sneaking;

	StripTask(Pilot pilot, Supply.Batch batch) {
		super(pilot);
		this.log = batch.options().getFirst();
		this.bare = batch.recipe().result();
		this.sifts = batch.recipe().kind() == Recipes.Kind.SIFT;
		this.before = count();
		this.goal = before + batch.times();
		this.fast = new Fast(pilot.mc, terrain, hands.placer, pilot.tricks.on(Tricks.Kind.REACH));
		if (sifts) {
			// With silk touch it would stay gravel for ever.
			bag.bare = s -> s.is(Block.byItem(log));
			bag.lucky = s -> s.is(Block.byItem(log));
		}
	}

	/** What has to be back in the bag before the next round. */
	private int back() {
		return sifts ? bag.count(s -> s.is(bare) || s.is(log)) : count();
	}

	private int count() {
		return bag.count(s -> s.is(bare));
	}

	@Override
	String status() {
		return (sifts ? "Digging gravel for flint, " : "Stripping logs, ") + Math.max(0, goal - count()) + " to go";
	}

	private void enter(Step next) {
		step = next;
		ticks = 0;
		clicked = 0;
		sneaking = 0;
	}

	@Override
	void tick() {
		ticks++;
		switch (step) {
			case PLACE -> place();
			case STRIP -> strip();
			case DIG -> dig();
			case FETCH -> fetch();
		}
	}

	private void place() {
		if (walker.active()) {
			walker.tick();
			return;
		}
		if (!terrain.player.onGround() || !bag.settled()) {
			return;
		}
		int left = goal <= count() ? 0 : sifts ? bag.count(s -> s.is(log)) : Math.min(goal - count(), bag.count(s -> s.is(log)));
		if (left <= 0 || !sifts && bag.count(Bag::strips) == 0 || bag.room(bare) <= 0) {
			finish(goal <= count() ? "Done: " + (sifts ? "got " + (count() - before) + " flint." : "stripped " + (count() - before) + " logs.")
					: bag.room(bare) <= 0 ? CraftTask.FULL + " There is no room for " + Rules.name(bare) + "."
					: left <= 0 ? "Ran out of " + Rules.name(log) + (sifts ? "." : " while stripping.") : "My last axe is used up.");
			return;
		}
		if (spots.isEmpty()) {
			List<BlockPos> free = around(terrain.feet());
			if (free.size() < ENOUGH && tries++ < TRIES || free.isEmpty()) {
				if (tries > TRIES + 1) {
					finish("I found no place for that.");
					return;
				}
				walker.start(new PathSearch.Goal() {
					@Override
					public boolean reached(BlockPos pos) {
						return around(pos).size() >= ENOUGH;
					}

					@Override
					public double estimate(BlockPos pos) {
						return 0;
					}
				}, false, null);
				return;
			}
			had = back();
			spots.addAll(free.subList(0, Math.min(Math.min(free.size(), MAX_SPOTS), Math.min(left, bag.room(bare)))));
			ticks = 0;
		}
		if (!bag.hold(log)) {
			if (ticks > STEP_LIMIT) {
				finish("I could not take " + Rules.name(log) + " into my hand.");
			}
			return;
		}
		spots.removeIf(spot -> !fast.place(new Placer.Job(spot, Block.byItem(log).defaultBlockState(), s -> s.is(log), log, false)));
		spots.forEach(spot -> {
			bag.spent();
			// Known as its own, so that it is cleared away should the job end here.
			terrain.placed.add(spot);
		});
		fast.finish();
		if (spots.isEmpty()) {
			if (++tries > TRIES) {
				finish("I found no place for that.");
			}
			return;
		}
		enter(sifts ? Step.DIG : Step.STRIP);
	}

	/** Free places on firm ground right beside the player, so that what is dug out there comes into the bag by itself. */
	private List<BlockPos> around(BlockPos feet) {
		List<BlockPos> free = new ArrayList<>();
		if (pilot.site.test(feet) || !terrain.anchor(feet.below())) {
			return free;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (BlockPos pos : List.of(feet.relative(side), feet.relative(side).relative(side.getClockWise()))) {
				if (terrain.state(pos).isAir() && terrain.anchor(pos.below()) && !pilot.site.test(pos) && !terrain.lid(pos) && !wet(pos)) {
					free.add(pos.immutable());
				}
			}
		}
		return free;
	}

	private boolean wet(BlockPos pos) {
		for (Direction side : Direction.values()) {
			if (terrain.liquid(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}

	private void strip() {
		List<BlockPos> open = spots.stream().filter(p -> terrain.state(p).is(Block.byItem(log))).toList();
		if (open.isEmpty() && ticks > 1 || ticks > STEP_LIMIT || bag.settled() && bag.count(Bag::strips) == 0) {
			enter(Step.DIG);
			return;
		}
		// With a shield in the other hand the game takes the click for blocking, unless the player sneaks.
		boolean sneak = terrain.player.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS);
		pilot.controls.sneak = sneak;
		sneaking = sneak && terrain.player.isShiftKeyDown() ? sneaking + 1 : 0;
		if (!bag.equip(Bag::strips) || sneak && sneaking < SNEAKING || clicked > 0 && ticks - clicked <= bag.answer() + 2) {
			return;
		}
		clicked = ticks;
		// No more than the axe is good for. Its uses only show once the server has answered.
		for (BlockPos spot : open.subList(0, Math.min(open.size(), Bag.uses(terrain.player.getMainHandItem())))) {
			pilot.mc.gameMode.useItemOn(terrain.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(spot), Direction.UP, spot, false));
		}
	}

	private void dig() {
		if (spots.isEmpty()) {
			enter(Step.FETCH);
			return;
		}
		BlockPos spot = spots.getFirst();
		if (hands.dig(spot) == Hands.Result.BUSY) {
			return;
		}
		spots.removeFirst();
		ticks = 0;
		if (terrain.state(spot).isAir()) {
			dug.add(spot);
		} else if (++tries > 2 * TRIES) {
			finish("I cannot get at the " + Rules.name(bare) + " at " + spot.toShortString() + ".");
		} else {
			spots.add(spot);
		}
	}

	private void fetch() {
		dug.stream().filter(p -> !terrain.state(p).isAir() && (terrain.state(p).is(Block.byItem(bare)) || terrain.state(p).is(Block.byItem(log)))).forEach(spots::add);
		dug.removeAll(spots);
		if (!spots.isEmpty()) {
			// Dug a moment too early for the server, which has put it back.
			enter(Step.DIG);
			return;
		}
		int whole = sifts ? had : had + dug.size();
		if (back() < whole && (ticks <= APPEARS + bag.answer() || ticks <= STEP_LIMIT && collect(s -> s.is(bare) || s.is(log), 5))) {
			return;
		}
		dug.forEach(terrain::gone);
		tries = back() > (sifts ? had - dug.size() : had) ? 0 : tries + 1;
		dug.clear();
		if (tries > TRIES) {
			finish("The " + Rules.name(bare) + " did not come into the bag.");
			return;
		}
		enter(Step.PLACE);
	}
}