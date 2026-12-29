package taskpilot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * The way between the pit and the ground beside it: a staircase in the rock outside (see Well). It is dug from below, and
 * only when somebody has to go up. Decides every time from the blocks that are there, so it carries on with a staircase
 * that is half finished or damaged.
 */
final class Passage {
	private enum Mode { UP, EXTEND, DOWN }

	private enum Leg { NONE, FLY, PLAIN, ENTER, SPIRAL, OUT, TOP, EXIT, STACK, HOP }

	private static final int OVERLAP = 12;
	/** Levels walked in one go. A walk only gets a few new plans before it gives up. */
	private static final int PIECE = 8;
	/** The staircase stays closed this far below the ground until somebody really goes out. */
	private static final int ROOF = 4;
	private static final int CLOSE_LIMIT = 80;
	private static final int FILL_LIMIT = 40;
	private static final int ATTEMPTS = 6;
	private static final int STACKS = 4;
	private static final int STACK_AT_ONCE = 60;
	private static final int HOPS = 6;
	/** Blocks kept back from the building, to close the openings with. */
	private static final int FOR_DOORS = 6;
	/** With no pickaxe left it still digs this many blocks by hand to get to a part that is open. */
	private static final int BY_HAND = 14;
	private static final float FIT = 16;
	private static final int REST_LIMIT = 1200;
	private static final double UP = 21;

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final Hands hands;
	private final Walker walker;
	private final LocalPlayer player;
	private final AreaTask home;
	private final ChunkTask chunk;
	private final int rank;
	private final Trek trek;
	private final int ground;

	private Mode mode;
	private Leg leg = Leg.NONE;
	private int level;
	/** Going up for good, so nothing may be left in the pit. */
	private boolean last;
	private Survey.Place place;
	/** The last one it used, so nothing else digs into it. */
	private Survey.Place known;
	/** Places that did not work out. */
	private final Set<Well> skip = new HashSet<>();
	private final Set<Well> skippedBefore = new HashSet<>();
	private int attempts;
	private int stacks;
	private int hops;
	private boolean walked;
	/** How often it has looked for a way through the air: first right to the chests, and then to anywhere up there. */
	private int flights;
	private static final int MAX_FLIGHTS = 2;
	private static final double BESIDE = 4;
	private boolean trekked;
	private boolean fromTop;
	private boolean rested;
	private int resting;

	/** Cells to fill once they are behind the player. */
	private final List<BlockPos> open = new ArrayList<>();
	private int closing;
	private boolean wasIn;
	private BlockPos opening;
	private final Set<BlockPos> unfillable = new HashSet<>();
	private BlockPos filling;
	private int fillTicks;

	private int ticks;
	private int began;

	Passage(Pilot pilot, AreaTask home, ChunkTask chunk, int rank) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.hands = pilot.hands;
		this.walker = pilot.walker;
		this.player = pilot.terrain.player;
		this.home = home;
		this.chunk = chunk;
		this.rank = rank;
		this.trek = new Trek(terrain, walker);
		this.ground = new Survey(terrain, home, rank).rim();
	}

	// ---- What is where ----

	/** The usual height of the ground outside. */
	int ground() {
		return ground;
	}

	private boolean dug(BlockPos pos) {
		int owner = home.area.owner(pos.getX(), pos.getZ());
		return owner >= 0 && owner <= rank;
	}

	private boolean surface(BlockPos pos) {
		return pos.getY() >= terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ());
	}

	private boolean outside(BlockPos pos) {
		return !dug(pos) && surface(pos) && (place == null || !place.well().column(pos));
	}

	/** Not further from the pit than the staircase can be. */
	private boolean near(BlockPos pos) {
		Area.Tile tile = home.area.tile(rank);
		int size = home.area.size;
		int x = pos.getX() - home.area.minX - tile.x() * size;
		int z = pos.getZ() - home.area.minZ - tile.z() * size;
		return x >= -OVERLAP && x < size + OVERLAP && z >= -OVERLAP && z < size + OVERLAP;
	}

	/** An empty space that something can be placed into. */
	private boolean gap(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return state.canBeReplaced() && (terrain.passable(pos) || terrain.liquid(pos));
	}

	private int closed(Well well, int step) {
		int closed = 0;
		for (int i = 1; i <= Well.ROOM; i++) {
			closed += terrain.passable(well.step(step).above(i)) ? 0 : 1;
		}
		return closed;
	}

	/** Nothing to dig and nothing to fill in. lip: no walls are needed above this height. */
	private boolean whole(Well well, int step, int lip) {
		if (!terrain.floor(well.step(step)) || closed(well, step) > 0) {
			return false;
		}
		for (int y = step + 1; y <= Math.min(lip, step + Well.ROOM); y++) {
			if (gap(well.wall(step, y, true)) || gap(well.wall(step, y, false))) {
				return false;
			}
		}
		return true;
	}

	/** The staircase the player is standing in, or null. Three good steps are no coincidence. */
	private Well around() {
		BlockPos feet = terrain.feet();
		if (dug(feet)) {
			return null;
		}
		Well well = Well.under(feet);
		int step = feet.getY() - 1;
		int whole = 0;
		for (int y = step - 3; y <= step + 3; y++) {
			whole += whole(well, y, ground) ? 1 : 0;
		}
		return terrain.floor(well.step(step)) && whole >= 3 ? well : null;
	}

	boolean standingIn() {
		return around() != null;
	}

	/** The steps and the rock around the staircase. */
	boolean keeps(BlockPos pos) {
		Survey.Place at = place != null ? place : known;
		return at != null && at.well().shell(pos) && pos.getY() >= at.low() - 1 && pos.getY() <= at.top() + 1;
	}

	/** How many blocks would have to be dug to get up from this height. */
	int digs(int feet) {
		Survey.Place best = new Survey(terrain, home, rank).best(feet - 1, Integer.MAX_VALUE, Integer.MAX_VALUE, skip);
		known = best == null ? known : best;
		return best == null ? 0 : best.digs();
	}

	/** The lowest step of the part that leads all the way up already, or one above the ground when there is none. */
	int reaches(int bottom) {
		Survey.Place best = new Survey(terrain, home, rank).best(bottom, Integer.MAX_VALUE, Integer.MAX_VALUE, skip);
		return best == null ? ground + 1 : wholeFrom(best.well(), best.low(), best.top() - ROOF, best.lip());
	}

	private int wholeFrom(Well well, int low, int top, int lip) {
		int step = top + 1;
		while (step > low && whole(well, step - 1, lip)) {
			step--;
		}
		return step;
	}

	String describe() {
		Survey.Place best = new Survey(terrain, home, rank).best(Math.max(home.area.bottom, terrain.level.getMinY() + 6), Integer.MAX_VALUE, Integer.MAX_VALUE, skip);
		return best == null ? "There is no good place beside the pit for a staircase, so it stacks up blocks to get out."
				: String.format("The way out is a closed staircase in the rock beside the pit, at x %d, z %d. It gets dug when it is needed.", best.well().x(), best.well().z());
	}

	// ---- Starting and stopping ----

	/** Up to the ground outside. last: not coming back. */
	void up(boolean forGood) {
		begin(Mode.UP, Integer.MAX_VALUE);
		last = forGood;
	}

	/** Digs on from the floor of the pit to where the staircase ends, and stays there. */
	void extend() {
		begin(Mode.EXTEND, Integer.MAX_VALUE);
	}

	/** Into the pit, where the floor is that high. */
	void down(int feet) {
		begin(Mode.DOWN, feet);
	}

	private void begin(Mode what, int height) {
		cancel();
		mode = what;
		level = height;
		last = false;
		place = null;
		attempts = 0;
		stacks = 0;
		hops = 0;
		flights = 0;
		walked = what == Mode.EXTEND;
		trekked = false;
		fromTop = false;
		rested = what != Mode.UP;
		resting = 0;
		unfillable.clear();
		skippedBefore.clear();
		skippedBefore.addAll(skip);
		ticks = 0;
		began = terrain.feet().getY();
		Pilot.debug("way " + what + " from " + terrain.feet());
	}

	boolean active() {
		return mode != null;
	}

	void cancel() {
		if (!open.isEmpty()) {
			Pilot.debug("could not get at " + open + " from " + terrain.feet());
		}
		trek.cancel();
		if (mode != null) {
			walker.cancel();
		}
		known = place != null ? place : known;
		mode = null;
		leg = Leg.NONE;
		open.clear();
		closing = 0;
	}

	private Hands.Result end(Hands.Result result) {
		Pilot.debug("way " + mode + " " + result + " after " + ticks + " ticks, from y " + began + " to " + terrain.feet() + ", health " + player.getHealth());
		cancel();
		return result;
	}

	/** Call every tick. */
	Hands.Result tick() {
		if (mode == null) {
			return Hands.Result.DONE;
		}
		ticks++;
		if (trek.active()) {
			return trek.tick() == Hands.Result.FAILED ? end(Hands.Result.FAILED) : Hands.Result.BUSY;
		}
		watchOpening();
		if (close()) {
			return Hands.Result.BUSY;
		}
		if (walker.active()) {
			if (leg == Leg.SPIRAL && mend()) {
				return Hands.Result.BUSY;
			}
			Hands.Result result = walker.tick();
			if (result != Hands.Result.DONE) {
				return result == Hands.Result.FAILED ? failed() : Hands.Result.BUSY;
			}
		}
		return player.onGround() || player.isInWater() ? next() : Hands.Result.BUSY;
	}

	/** Decides what to do from where the player is now. */
	private Hands.Result next() {
		BlockPos feet = terrain.feet();
		if (leg == Leg.OUT) {
			leg = Leg.NONE;
			lid();
			return Hands.Result.BUSY;
		}
		if (mode == Mode.DOWN ? chunk.inColumn(feet) : mode == Mode.UP && outside(feet)) {
			return end(Hands.Result.DONE);
		}
		if (leg == Leg.HOP) {
			// What it couldn't get to from down in the hole says nothing about the way from up here.
			leg = Leg.NONE;
			attempts = 0;
			skip.retainAll(skippedBefore);
			place = null;
		}
		if (mode != Mode.EXTEND && flights < MAX_FLIGHTS && pilot.wings.ready()) {
			fly(flights++ == 0);
			return Hands.Result.BUSY;
		}
		if (!walked) {
			walked = true;
			if (mode == Mode.UP && around() == null) {
				leg = Leg.PLAIN;
				terrain.use(new Terrain.Rules(p -> false, p -> true, p -> true, Terrain.SAFE_DROP));
				walker.start(upwards(this::outside), false, null);
				return Hands.Result.BUSY;
			}
		}
		if (place == null && !choose(feet)) {
			return mode == Mode.UP ? stack(feet) : end(Hands.Result.FAILED);
		}
		int step = feet.getY() - 1;
		if (place.well().column(feet) && step >= place.low()) {
			if (step <= place.top() && !place.well().isStep(feet.below())) {
				// On something that lies in the way, such as a lid.
				return spiral(step);
			}
			return mode == Mode.DOWN ? goDown(feet, step) : goUp(feet, step);
		}
		return mode == Mode.DOWN ? toTop(feet) : enter(feet);
	}

	/** Straight out of the pit, or down into it. If there is no way like that, everything goes on as without an elytra. */
	private void fly(boolean first) {
		leg = Leg.FLY;
		terrain.use(new Terrain.Rules(p -> false, p -> true, p -> true, Terrain.SAFE_DROP));
		BlockPos exit = home.exit();
		boolean chests = first && !last && home.hasChests();
		boolean up = mode == Mode.UP;
		walker.fly(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return up ? outside(pos) && (!chests || PathSearch.flat(pos, exit) <= BESIDE) : chunk.inColumn(pos) && pos.getY() <= level + Terrain.SAFE_DROP;
			}

			@Override
			public double estimate(BlockPos pos) {
				return UP / 3 * Math.max(0, up ? ground + 1 - pos.getY() : pos.getY() - level);
			}

			@Override
			public double span(BlockPos pos) {
				if (!up) {
					return Math.max(0, pos.getY() - level) + (chunk.inColumn(pos) ? 0 : Math.max(0, PathSearch.flat(pos, chunk.middle()) - 11));
				}
				return Math.max(0, ground + 1 - pos.getY()) + (chests ? Math.max(0, PathSearch.flat(pos, exit) - BESIDE) : 0);
			}
		}, false, null);
	}

	private boolean choose(BlockPos feet) {
		if (attempts >= ATTEMPTS) {
			return false;
		}
		int from = mode == Mode.DOWN ? level - 1 : feet.getY() - 1;
		int carried = Math.max(0, bag.count(Bag::scaffold) - FOR_DOORS);
		Survey survey = new Survey(terrain, home, rank, mode != Mode.UP || !chunk.soft());
		Well here = around();
		if (here != null && !skip.contains(here)) {
			// On the way down only what is below matters. Without a pickaxe an unfinished part further up would cost so much
			// that the whole staircase counted as useless, and it dug its way up there by hand.
			place = survey.only(here, from, mode == Mode.DOWN ? feet.getY() : Integer.MAX_VALUE, carried);
			if (place != null && mode == Mode.DOWN) {
				place = new Survey.Place(here, place.lip(), place.low(), place.lip(), place.digs(), place.holes(), place.cost());
			}
		}
		if (place == null) {
			place = survey.best(from, Integer.MAX_VALUE, carried, skip);
		}
		return place != null;
	}

	private Hands.Result failed() {
		Leg was = leg;
		leg = Leg.NONE;
		Pilot.debug("way " + mode + ": " + was + " did not work at " + terrain.feet() + (place == null ? "" : ", staircase " + place.well()));
		if (was == Leg.PLAIN || was == Leg.FLY) {
			return Hands.Result.BUSY;
		}
		if (was == Leg.STACK && hops < HOPS) {
			return hop(terrain.feet());
		}
		if (was == Leg.STACK || was == Leg.HOP || was == Leg.EXIT || was == Leg.TOP) {
			return end(Hands.Result.FAILED);
		}
		if (mode == Mode.DOWN) {
			return exit();
		}
		return again();
	}

	/** Looks at the blocks afresh, and the second time tries somewhere else. */
	private Hands.Result again() {
		if (attempts++ % 2 == 1 && place != null) {
			skip.add(place.well());
		}
		place = null;
		return Hands.Result.BUSY;
	}

	// ---- Up ----

	private Hands.Result enter(BlockPos feet) {
		leg = Leg.ENTER;
		wasIn = dug(feet);
		opening = null;
		boolean second = attempts % 2 == 1;
		terrain.use(pitRules(Terrain.SAFE_DROP));
		stackFrom(!last && (second || bag.pickaxeUses() == 0) ? 0 : second ? 1 : 2);
		Survey.Place to = place;
		Well well = to.well();
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				int step = pos.getY() - 1;
				return step >= to.low() && step <= to.top() && well.column(pos) && well.isStep(pos.below());
			}

			@Override
			public double estimate(BlockPos pos) {
				int dx = Math.max(0, Math.max(well.x() - pos.getX(), pos.getX() - well.x() - 1));
				int dz = Math.max(0, Math.max(well.z() - pos.getZ(), pos.getZ() - well.z() - 1));
				return 4.6 * (dx + dz) + UP * Math.max(0, to.low() + 1 - pos.getY());
			}
		}, true, Bag::scaffold);
		return Hands.Result.BUSY;
	}

	private Hands.Result goUp(BlockPos feet, int step) {
		Well well = place.well();
		if (!rested && player.getHealth() < FIT && pilot.canHeal() && ++resting <= REST_LIMIT) {
			// Nothing can get in here. Further up it is an older part, where something may be waiting.
			return Hands.Result.BUSY;
		}
		rested = true;
		int top = mode == Mode.EXTEND ? Math.min(place.top() - ROOF, wholeFrom(well, step, place.top() - ROOF, place.lip())) : place.top();
		if (step >= top) {
			return mode == Mode.EXTEND ? end(Hands.Result.DONE) : leave();
		}
		if (!terrain.floor(well.step(step + 1))) {
			if (!walker.center(feet, 0.15) || mend()) {
				return Hands.Result.BUSY;
			}
			Pilot.debug("can't build the next step above " + feet);
			return again();
		}
		int to = step + 1;
		while (to < top && to < step + PIECE && terrain.floor(well.step(to + 1))) {
			to++;
		}
		return spiral(to);
	}

	private Hands.Result spiral(int step) {
		leg = Leg.SPIRAL;
		Well well = place.well();
		terrain.use(new Terrain.Rules(pos -> Survey.diggable(terrain, terrain.state(pos)), pos -> !well.open(pos), well::column, Terrain.SAFE_DROP));
		walker.start(PathSearch.at(well.stand(step)), true, null);
		return Hands.Result.BUSY;
	}

	/** From the top step onto the ground outside. */
	private Hands.Result leave() {
		leg = Leg.OUT;
		terrain.use(topRules());
		walker.start(PathSearch.within(this::outside, place.well().stand(place.top())), true, null);
		return Hands.Result.BUSY;
	}

	/** Covers the top, level with the ground, so nothing falls or walks in. */
	private void lid() {
		Well well = place.well();
		if (place.top() < place.lip() || terrain.feet().getY() <= place.lip()) {
			return;
		}
		for (int i = 0; i < 4; i++) {
			BlockPos cell = new BlockPos(well.x() + (i & 1), place.lip(), well.z() + (i >> 1));
			if (!well.isStep(cell)) {
				open.add(cell);
			}
		}
	}

	/** The last resort: straight up on blocks it stacks, first in the rock right beside the pit and then inside it. */
	private Hands.Result stack(BlockPos feet) {
		if (++stacks > STACKS) {
			return end(Hands.Result.FAILED);
		}
		leg = Leg.STACK;
		terrain.use(stackRules());
		stackFrom(Math.max(0, 3 - stacks));
		int high = feet.getY() + STACK_AT_ONCE;
		walker.start(upwards(pos -> outside(pos) || pos.getY() >= high), true, Bag::scaffold);
		return Hands.Result.BUSY;
	}

	private Terrain.Rules stackRules() {
		return new Terrain.Rules(pos -> chunk.inside(pos) || (besidePit(pos) && Survey.diggable(terrain, terrain.state(pos))),
				pos -> !chunk.inside(pos) && (dug(pos) || home.offLimits(pos)), this::near, Terrain.SAFE_DROP);
	}

	/** Out of a hole in the bedrock. It must not stack blocks in the pit, but without one or two in there it never gets to the rock beside it. */
	private Hands.Result hop(BlockPos feet) {
		hops++;
		stacks--;
		leg = Leg.HOP;
		terrain.use(stackRules());
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.getY() > feet.getY() && terrain.floor(pos.below()) && walls(pos) < 3;
			}

			@Override
			public double estimate(BlockPos pos) {
				return UP / 3 * Math.max(0, feet.getY() + 1 - pos.getY());
			}
		}, true, Bag::scaffold);
		return Hands.Result.BUSY;
	}

	private int walls(BlockPos pos) {
		int walls = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			walls += terrain.passable(pos.relative(side)) ? 0 : 1;
		}
		return walls;
	}

	private PathSearch.Goal upwards(Predicate<BlockPos> there) {
		return new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return there.test(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return UP * Math.max(0, ground + 1 - pos.getY()) / (leg == Leg.PLAIN ? 3 : 1);
			}
		};
	}

	// ---- Down ----

	private Hands.Result toTop(BlockPos feet) {
		Well well = place.well();
		BlockPos stand = well.stand(place.top());
		if (!trekked && well.distance(feet) > 4) {
			trekked = true;
			terrain.use(home.trip());
			trek.start(PathSearch.within(pos -> well.distance(pos) <= 4 && surface(pos), stand), stand, false, true);
			return Hands.Result.BUSY;
		}
		leg = Leg.TOP;
		fromTop = true;
		terrain.use(topRules());
		walker.start(PathSearch.at(stand), true, Bag::scaffold);
		return Hands.Result.BUSY;
	}

	private Hands.Result goDown(BlockPos feet, int step) {
		Well well = place.well();
		int low = Math.max(place.low(), level - 1);
		if (chunk.soft() || step <= low) {
			return exit();
		}
		int covered = place.lip() - ROOF;
		if (fromTop && step == covered) {
			fromTop = false;
			for (int i = Well.ROOM; i > 0; i--) {
				open.add(well.step(step + 1).above(i));
			}
			return Hands.Result.BUSY;
		}
		if (!terrain.floor(well.step(step - 1))) {
			// From above, a step can only be put in when there is something beside it.
			return !walker.center(feet, 0.15) || mend() ? Hands.Result.BUSY : exit();
		}
		int reach = step;
		int byHand = bag.pickaxeUses() > 0 ? Integer.MAX_VALUE : BY_HAND;
		while (reach > low && reach > step - PIECE && terrain.floor(well.step(reach - 1)) && (!fromTop || reach != covered)) {
			byHand -= closed(well, reach - 1);
			if (byHand < 0) {
				break;
			}
			reach--;
		}
		return reach == step ? exit() : spiral(reach);
	}

	/** Out of the staircase into the pit, straight through the rock in between. */
	private Hands.Result exit() {
		leg = Leg.EXIT;
		opening = null;
		terrain.use(pitRules(chunk.farthest()));
		terrain.soft = chunk.soft();
		walker.start(PathSearch.within(chunk::inColumn, chunk.middle()), true, null);
		return Hands.Result.BUSY;
	}

	// ---- What may be dug ----

	/** Between the pit and the staircase: natural rock, and what it closed its own openings with. */
	private Terrain.Rules pitRules(int drop) {
		Well well = place.well();
		return new Terrain.Rules(pos -> chunk.inside(pos) || ((well.shell(pos) || well.column(pos) || besidePit(pos)) && Survey.diggable(terrain, terrain.state(pos))),
				pos -> !chunk.inside(pos) && (dug(pos) || (well.column(pos) && well.isStep(pos)) || home.offLimits(pos)), this::near, drop);
	}

	/** How many columns from the pit it has to be to stack blocks. From 1 on nothing is left in the pit, from 2 on nothing can get at it. */
	private void stackFrom(int away) {
		terrain.noStack = pos -> (away > 0 && dug(pos)) || (away > 1 && besidePit(pos));
	}

	private boolean besidePit(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (dug(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}

	/** Around the upper end of the staircase. Digging beside it would only make a hole in the ground there. */
	private Terrain.Rules topRules() {
		Well well = place.well();
		int lip = place.lip();
		return new Terrain.Rules(pos -> well.open(pos) && Survey.diggable(terrain, terrain.state(pos)),
				pos -> dug(pos) || (pos.getY() <= lip && !well.open(pos)) || (well.column(pos) && well.isStep(pos)) || home.offLimits(pos),
				pos -> well.distance(pos) <= 8, Terrain.SAFE_DROP);
	}

	// ---- Closing and filling ----

	/** The cells to close are the last ones right beside the pit that the player goes through. */
	private void watchOpening() {
		BlockPos feet = terrain.feet();
		boolean in = dug(feet);
		if (leg == Leg.ENTER) {
			if (in) {
				wasIn = true;
				opening = null;
			} else if (wasIn && !feet.equals(opening) && (opening == null || besidePit(feet))) {
				opening = feet.immutable();
				// Over the edge of the pit there is no wall to close.
				if (mode == Mode.UP && !surface(feet)) {
					opened();
				}
			}
		} else if (leg == Leg.EXIT) {
			if (!in) {
				opening = feet.immutable();
			} else if (opening != null) {
				opened();
				opening = null;
			}
		}
	}

	private void opened() {
		// What is left of an opening before this one stays in the list: together they may be high enough to walk through.
		closing = 0;
		Pilot.debug("to be closed: " + opening);
		for (int i = 0; i < Well.ROOM; i++) {
			BlockPos cell = opening.above(i);
			if (!open.contains(cell)) {
				open.add(cell);
			}
		}
	}

	/** Fills what is open behind the player, as soon as it can be reached and nobody stands in it. Returns true while busy. */
	private boolean close() {
		BlockPos feet = terrain.feet();
		// Headroom is only dug while standing below it, so what is rock there now may still be opened.
		open.removeIf(pos -> !gap(pos) && (pos.getX() != feet.getX() || pos.getZ() != feet.getZ()));
		if (open.isEmpty() || !player.onGround()) {
			return false;
		}
		for (BlockPos cell : open) {
			// Straight above it may still have to go up.
			if ((cell.getX() == feet.getX() && cell.getZ() == feet.getZ()) || !gap(cell) || hands.fillSide(cell) == null) {
				continue;
			}
			if (++closing > CLOSE_LIMIT || bag.count(Bag::scaffold) == 0) {
				Pilot.debug("leaving open " + open);
				open.clear();
				return false;
			}
			hands.fill(cell, filler());
			return true;
		}
		return false;
	}

	/** Dirt is the quickest to dig without a tool. */
	private Predicate<ItemStack> filler() {
		Predicate<ItemStack> dirt = stack -> Bag.id(stack).equals("dirt");
		return bag.count(dirt) > 0 ? dirt : Bag::scaffold;
	}

	/** Puts in whatever is missing around the player: the next step and the walls. Returns true while busy. */
	private boolean mend() {
		BlockPos feet = terrain.feet();
		int step = feet.getY() - 1;
		Well well = place.well();
		if (!player.onGround() || !well.column(feet) || !well.isStep(feet.below()) || bag.count(Bag::scaffold) == 0) {
			return false;
		}
		for (BlockPos hole : holes(well, step, mode == Mode.DOWN ? step - 1 : step + 1)) {
			if (unfillable.contains(hole) || hands.fillSide(hole) == null) {
				continue;
			}
			if (!hole.equals(filling)) {
				filling = hole;
				fillTicks = 0;
			}
			if (++fillTicks > FILL_LIMIT) {
				Pilot.debug("can't fill " + hole + " " + Terrain.id(terrain.state(hole)));
				unfillable.add(hole);
				continue;
			}
			hands.fill(hole, Bag::scaffold);
			return true;
		}
		return false;
	}

	/** In open space the next step only holds on to the wall beside it, so that comes first. */
	private List<BlockPos> holes(Well well, int step, int next) {
		List<BlockPos> holes = new ArrayList<>();
		if (next <= place.top() && gap(well.step(next))) {
			addWalls(holes, well, next, next);
			holes.add(well.step(next));
		}
		for (int from = step - 2; from <= step + 1; from++) {
			for (int y = from + 1; y <= from + Well.ROOM; y++) {
				addWalls(holes, well, from, y);
			}
		}
		return holes;
	}

	private void addWalls(List<BlockPos> holes, Well well, int step, int y) {
		for (boolean alongX : new boolean[] {true, false}) {
			BlockPos wall = well.wall(step, y, alongX);
			if (y <= place.lip() && gap(wall)) {
				holes.add(wall);
			}
		}
	}
}
