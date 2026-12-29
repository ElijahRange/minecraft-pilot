package taskpilot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;

/**
 * Digs a patch of sand in lanes, each cut down to the firm ground in one go. The digger works a few blocks ahead, what it digs falls
 * onto the lane, and the player walks through it. Three wide is what somebody picks up who walks along the middle, and the walls keep
 * most of it in there. So it never goes back for anything: what rolls away to the side stays there, or comes along in the next lane.
 *
 * Levels are the height of the block to stand on. Along a lane they never change by more than one from block to block.
 */
final class Lanes {
	/** With a slow shovel the way doesn't matter, and in narrow lanes less stays lying. */
	private static final int WIDE = 3;
	private static final int NARROW = 2;
	/** For the tests, or 0. */
	static int width;
	static int deep = 4;

	/** So many blocks without anything to dig are walked over. After more than that it is another stretch. */
	private static final int GAP = 4;
	/** A stretch with less than this isn't worth going to, nor one with less than a sand for each block of the way. */
	private static final int LEAST = 8;
	/** Dips shorter than this are left filled. Every step down costs the digger the time it is in the air, more when it is fast. */
	private static final int DIP = 1;
	private static final int DIP_FAST = 2;
	/** Blocks ahead that the digger gets at. */
	private static final int AHEAD = 6;
	/** Nobody can pick up what has just dropped, so it doesn't go there right away. */
	static int ripe = 4;
	/** From here it gets at all of the first block of a lane. */
	private static final double BESIDE = 3.3;
	/** What the player picks up to either side, and a little less to be sure. */
	private static final double ARM = 1.3;
	/** From the middle of the player to a wall. */
	private static final double BODY = 0.35;
	/** Nothing dug and no step taken for so long, and it goes on somewhere else. */
	private static final int STALLED = 100;
	/** How long it waits at the end of a lane for the last ones, when the next lane isn't beside it. */
	private static final int LAST_ONES = 12;
	/** With less than this still to come it only digs in its own lane. It may never get to the next one. */
	private static final int SPARE = 300;
	/** Straight over into the next lane, unless that takes longer than this. */
	private static final int SIDESTEP = 30;

	/** Part of a lane, by its first and last block. */
	private record Stretch(int lane, int from, int to, int work) { }

	private final Terrain terrain;
	private final Desert desert;
	private final Walker walker;
	private final Hands hands;
	private final Controls controls;
	private final int x;
	private final int z;
	private final boolean alongX;
	private final int wide;
	/** How far down each column goes, and the level to walk on for each lane. */
	private final int[] low;
	private final int[][] floor;
	private final List<Stretch> left = new ArrayList<>();
	private final int total;
	private final double worth;

	private Stretch now;
	private int way;
	/** The block of the lane to go into next. */
	private int at;
	private int lastLane = -1;
	/** From the top it goes down in steps, and those stay as a way out again. */
	private int rampFrom;
	private int rampLevel = Integer.MIN_VALUE / 2;
	/** When each block of this lane was first seen done, or -1. */
	private final int[] done = new int[Desert.SIDE];
	private int ticks;
	private int tries;
	private boolean lost;
	private int calm;
	private BlockPos calmAt = BlockPos.ZERO;
	private int calmWork;
	private int stands;
	private int underWay;
	/** Columns something is coming down in. */
	private final Set<Long> falling = new HashSet<>();
	/** For the tests. */
	String doing = "";

	/** Along x or along z, whichever brings in more for the way. */
	static Lanes plan(Pilot pilot, Desert desert, Desert.Patch patch, boolean fast) {
		Desert.Depths depths = desert.depths(patch, deep);
		Lanes one = new Lanes(pilot, desert, patch.square(), depths, true, fast);
		Lanes other = new Lanes(pilot, desert, patch.square(), depths, false, fast);
		return one.worth >= other.worth ? one : other;
	}

	private Lanes(Pilot pilot, Desert desert, Desert.Square square, Desert.Depths depths, boolean alongX, boolean fast) {
		this.terrain = pilot.terrain;
		this.walker = pilot.walker;
		this.hands = pilot.hands;
		this.controls = pilot.controls;
		this.desert = desert;
		this.x = square.x();
		this.z = square.z();
		this.alongX = alongX;
		this.wide = width > 0 ? width : fast ? WIDE : NARROW;
		int side = Desert.SIDE;
		int[] top = new int[side * side];
		low = new int[side * side];
		for (int a = 0; a < side; a++) {
			for (int c = 0; c < side; c++) {
				int i = alongX ? a * side + c : c * side + a;
				top[a * side + c] = depths.top()[i];
				low[a * side + c] = depths.low()[i];
			}
		}
		floor = new int[(side + wide - 1) / wide][side];
		int steps = 0;
		int cells = 0;
		int sum = 0;
		for (int lane = 0; lane < floor.length; lane++) {
			boolean[] open = levels(lane, top, fast ? DIP_FAST : DIP);
			stretches(lane, top, open);
		}
		for (Stretch stretch : left) {
			sum += stretch.work;
			cells += stretch.to - stretch.from + 1;
			for (int a = stretch.from + 1; a <= stretch.to; a++) {
				steps += Math.abs(floor[stretch.lane][a] - floor[stretch.lane][a - 1]);
			}
		}
		total = sum;
		worth = sum / (1.0 + cells + 2 * steps + 4 * left.size());
	}

	// ---- The plan ----

	private int first(int lane) {
		return lane * wide;
	}

	private int last(int lane) {
		return Math.min(Desert.SIDE, first(lane) + wide) - 1;
	}

	/** The columns under somebody who walks along the middle: one, or two when the lane has an even width. */
	private int coreFrom(int lane) {
		return first(lane) + (last(lane) - first(lane)) / 2;
	}

	private int coreTo(int lane) {
		return first(lane) + (last(lane) - first(lane) + 1) / 2;
	}

	private BlockPos pos(int a, int c, int y) {
		return alongX ? new BlockPos(x + a, y, z + c) : new BlockPos(x + c, y, z + a);
	}

	/** Works out the level of a lane, and returns where it can be walked along. */
	private boolean[] levels(int lane, int[] top, int dip) {
		int side = Desert.SIDE;
		int[] raw = new int[side];
		boolean[] open = new boolean[side];
		for (int a = 0; a < side; a++) {
			raw[a] = Integer.MIN_VALUE;
			for (int c = coreFrom(lane); c <= coreTo(lane); c++) {
				raw[a] = Math.max(raw[a], low[a * side + c]);
			}
		}
		int[] high = new int[side];
		for (int a = 0; a < side; a++) {
			high[a] = Arrays.stream(raw, Math.max(0, a - dip), Math.min(side, a + dip + 1)).max().orElseThrow();
		}
		for (int a = 0; a < side; a++) {
			int filled = Arrays.stream(high, Math.max(0, a - dip), Math.min(side, a + dip + 1)).min().orElseThrow();
			int now = Integer.MIN_VALUE;
			for (int c = coreFrom(lane); c <= coreTo(lane); c++) {
				now = Math.max(now, top[a * side + c]);
			}
			floor[lane][a] = Math.min(filled, now);
			open[a] = true;
			for (int c = coreFrom(lane); c <= coreTo(lane); c++) {
				int level = Math.min(floor[lane][a], top[a * side + c]);
				open[a] &= floor[lane][a] - level <= 1 && desert.bears(pos(a, c, level + 1));
			}
		}
		return open;
	}

	private void stretches(int lane, int[] top, boolean[] open) {
		int from = -1;
		int to = -1;
		int work = 0;
		for (int a = 0; a <= Desert.SIDE; a++) {
			boolean goesOn = a < Desert.SIDE && open[a] && from >= 0 && Math.abs(floor[lane][a] - floor[lane][a - 1]) <= 1 && a - to <= GAP;
			if (from >= 0 && !goesOn) {
				if (work >= Math.max(LEAST, to - from + 1)) {
					left.add(new Stretch(lane, from, to, work));
				}
				from = -1;
				work = 0;
			}
			if (a == Desert.SIDE || !open[a]) {
				continue;
			}
			int here = 0;
			for (int c = first(lane); c <= last(lane); c++) {
				int i = a * Desert.SIDE + c;
				here += Math.max(0, top[i] - Math.max(low[i], floor[lane][a]));
			}
			if (here > 0) {
				from = from < 0 ? a : from;
				to = a;
				work += here;
			}
		}
	}

	/** How much sand there is to dig. */
	int total() {
		return total;
	}

	/** Any way will do, over whatever there is. */
	boolean lost() {
		return lost;
	}

	// ---- Where the player is ----

	private double along() {
		return alongX ? terrain.player.getX() - x : terrain.player.getZ() - z;
	}

	private double across() {
		return alongX ? terrain.player.getZ() - z : terrain.player.getX() - x;
	}

	private double middle(int lane) {
		return (first(lane) + last(lane) + 1) / 2.0;
	}

	private boolean inside(int a) {
		return a >= now.from && a <= now.to;
	}

	private int planned(int a) {
		return Math.max(floor[now.lane][a], rampLevel - Math.abs(a - rampFrom));
	}

	/** The level it is dug down to, or will be. */
	private int level(int a) {
		if (done[a] < 0) {
			return planned(a);
		}
		int level = Integer.MIN_VALUE;
		for (int c = coreFrom(now.lane); c <= coreTo(now.lane); c++) {
			level = Math.max(level, height(a, c));
		}
		return level;
	}

	/** Never deeper than the player walks: from down there nothing would be picked up. */
	private int goal(int a, int c) {
		return Math.max(low[a * Desert.SIDE + c], planned(a));
	}

	private int height(int a, int c) {
		BlockPos pos = pos(a, c, 0);
		return desert.top(pos.getX(), pos.getZ());
	}

	private boolean finished(int a) {
		for (int c = first(now.lane); c <= last(now.lane); c++) {
			if (falling.contains(pos(a, c, 0).asLong())) {
				return false;
			}
			int height = height(a, c);
			boolean core = c >= coreFrom(now.lane) && c <= coreTo(now.lane);
			// What the server doesn't let go of can stay at the side, and is stepped over in the middle.
			if (height > goal(a, c) && (core && height > planned(a) + 1 || terrain.digger.can(pos(a, c, height)))) {
				return false;
			}
		}
		return true;
	}

	private void look() {
		falling.clear();
		for (FallingBlockEntity block : terrain.level.getEntitiesOfClass(FallingBlockEntity.class, terrain.player.getBoundingBox().inflate(AHEAD + 2, deep + 4, AHEAD + 2))) {
			falling.add(new BlockPos(block.getBlockX(), 0, block.getBlockZ()).asLong());
		}
		for (int m = 0; m <= AHEAD; m++) {
			int a = at + way * m;
			if (inside(a)) {
				done[a] = !finished(a) ? -1 : done[a] < 0 ? ticks : done[a];
			}
		}
	}

	private boolean ripe(int a) {
		return inside(a) && done[a] >= 0 && ticks - done[a] >= ripe;
	}

	/** Walking along the lane, on a part of it that is dug out. */
	private boolean on() {
		int a = (int) Math.floor(along());
		if (!inside(a) || Math.abs(across() - middle(now.lane)) > wide / 2.0 + 0.9 || (a - at) * way < -1 || (a - at) * way > 1) {
			return false;
		}
		double up = terrain.player.getY() - 1 - level(a);
		return up > -0.6 && up < 2.3 && done[a] >= 0;
	}

	// ---- Every tick ----

	/** more: how many blocks it may still dig. Returns false when all of this patch is done. */
	boolean tick(int more) {
		ticks++;
		walker.haste = true;
		if (now == null && !pick()) {
			walker.haste = false;
			return false;
		}
		look();
		if (stalled()) {
			giveUp();
			return true;
		}
		if (on()) {
			follow(more);
		} else {
			enter(more);
		}
		return true;
	}

	/** Only digs, while the player has something else to do here. Also what belongs to the lanes beside this one. */
	void digOn(int more) {
		ticks++;
		calm = 0;
		if (now == null) {
			return;
		}
		look();
		List<BlockPos> due = due();
		if (!on() && !begins()) {
			due.clear();
		}
		if (more - beside() > SPARE) {
			others(due, 2, -AHEAD);
		}
		want(due, more);
	}

	/** Also what belongs to the lanes beside this one, so that the digger always has something to do. It is picked up when their turn comes. */
	private void others(List<BlockPos> due, int far, int behind) {
		int a = (int) Math.floor(along());
		for (Stretch stretch : left) {
			int apart = Math.abs(stretch.lane - now.lane);
			for (int m = behind; m <= AHEAD && apart <= far && apart > 0; m++) {
				int b = a + way * m;
				for (int c = first(stretch.lane); c <= last(stretch.lane) && b >= stretch.from && b <= stretch.to; c++) {
					column(due, b, c, Math.max(low[b * Desert.SIDE + c], floor[stretch.lane][b]));
				}
			}
		}
	}

	private boolean stalled() {
		BlockPos feet = terrain.feet();
		int work = 0;
		for (int m = 0; m <= AHEAD; m++) {
			int a = at + way * m;
			for (int c = first(now.lane); inside(a) && c <= last(now.lane); c++) {
				work += height(a, c);
			}
		}
		if (work != calmWork || feet.distSqr(calmAt) > 2) {
			calmWork = work;
			calmAt = feet;
			calm = 0;
		}
		return ++calm > STALLED;
	}

	/** Goes on behind the place where it got stuck, if there is something. */
	private void giveUp() {
		int a = at;
		while (inside(a) && done[a] >= 0) {
			a += way;
		}
		StringBuilder columns = new StringBuilder();
		for (int c = first(now.lane); c <= last(now.lane) && inside(a); c++) {
			BlockPos pos = pos(a, c, height(a, c));
			columns.append(", ").append(Terrain.id(terrain.state(pos))).append(" at ").append(pos.toShortString()).append(" down to ").append(goal(a, c)).append(terrain.digger.reaches(pos) ? "" : " too far").append(terrain.digger.can(pos) ? "" : " refused");
		}
		Pilot.debug("no further in lane " + now.lane + " at " + a + " of " + now.from + " to " + now.to + ", " + doing + ", from " + terrain.feet() + columns);
		a += way;
		boolean moved = done[at] >= 0;
		if (moved && inside(a)) {
			left.add(way > 0 ? new Stretch(now.lane, a, now.to, now.work) : new Stretch(now.lane, now.from, a, now.work));
		}
		leave();
	}

	private void leave() {
		lastLane = now.lane;
		now = null;
		walker.cancel();
		lost = false;
		tries = 0;
	}

	/** From one edge to the other, always the closest end. */
	private boolean pick() {
		double least = Double.MAX_VALUE;
		Stretch best = null;
		for (Stretch stretch : left) {
			for (int to = -1; to <= 1; to += 2) {
				double distance = Math.hypot((to > 0 ? stretch.from : stretch.to) + 0.5 - along(), middle(stretch.lane) - across());
				double cost = distance + 2 * wide * (lastLane < 0 ? Math.min(stretch.lane, floor.length - 1 - stretch.lane) : Math.max(0, Math.abs(stretch.lane - lastLane) - 1));
				if (cost < least) {
					least = cost;
					best = stretch;
					way = to;
				}
			}
		}
		if (best == null) {
			return false;
		}
		left.remove(best);
		now = best;
		at = way > 0 ? best.from : best.to;
		Arrays.fill(done, -1);
		rampLevel = Integer.MIN_VALUE / 2;
		for (int a = best.from; a <= best.to; a++) {
			// Dug out from the lane beside it.
			done[a] = finished(a) ? ticks - ripe : -1;
		}
		calm = 0;
		stands = 0;
		tries = 0;
		lost = false;
		walker.cancel();
		Pilot.debug("lane " + best.lane + (alongX ? " along x" : " along z") + ", " + best.from + " to " + best.to + ", way " + way + ", with " + best.work + ", from " + terrain.feet());
		return true;
	}

	// ---- Digging ----

	/** What the lane needs next, the closest first, and in each column from the top down. */
	private List<BlockPos> due() {
		List<BlockPos> due = new ArrayList<>();
		underWay = 0;
		for (int m = 0; m <= AHEAD; m++) {
			int a = at + way * m;
			for (int c = first(now.lane); inside(a) && c <= last(now.lane); c++) {
				column(due, a, c, goal(a, c));
			}
		}
		return due;
	}

	private void column(List<BlockPos> due, int a, int c, int level) {
		for (int y = height(a, c); y > level; y--) {
			BlockPos pos = pos(a, c, y);
			if (terrain.digger.asked(pos)) {
				underWay++;
				// Only what goes in a single tick is sure to be gone before the one below it.
				if (terrain.digger.atOnce(pos)) {
					continue;
				}
				return;
			}
			if (!Desert.sand(terrain.state(pos)) || !terrain.digger.reaches(pos) || !terrain.digger.can(pos) || terrain.underfoot(pos) || standsOn(pos) || !terrain.mayBreak(pos)) {
				return;
			}
			due.add(pos);
			if (!terrain.digger.atOnce(pos)) {
				return;
			}
		}
	}

	/** The shulker box that is out. */
	private boolean standsOn(BlockPos pos) {
		return terrain.box != null && terrain.box.getX() == pos.getX() && terrain.box.getZ() == pos.getZ();
	}

	private void want(List<BlockPos> due, int more) {
		if (more <= 0) {
			due.removeIf(pos -> !terrain.digger.busyWith(pos));
		} else if (due.size() > more) {
			due.sort(Comparator.comparing(pos -> !terrain.digger.busyWith(pos)));
			due = due.subList(0, more);
		}
		terrain.digger.want(due);
	}

	/** What the digger has given up on after a few tries, right in the way. The attack key still gets it. Returns false when there is no such block. */
	private boolean byHand(int more) {
		int a = done[at] < 0 ? at : at + way;
		for (int c = coreFrom(now.lane); c <= coreTo(now.lane) && inside(a) && done[a] < 0 && more > 0 && terrain.player.onGround(); c++) {
			BlockPos pos = pos(a, c, height(a, c));
			if (pos.getY() > goal(a, c) && Desert.sand(terrain.state(pos)) && !terrain.digger.can(pos) && !terrain.digger.asked(pos) && terrain.mayBreak(pos) && !terrain.underfoot(pos)) {
				hands.dig(pos);
				return true;
			}
		}
		return false;
	}

	/** What this lane needs, and with too little of that to keep the digger busy what the next one does. */
	private void dig(int more) {
		List<BlockPos> due = due();
		if (due.size() < Digger.most && more - beside() > SPARE) {
			others(due, 1, -1);
		}
		want(due, more);
	}

	/** Told to the server, and not gone yet. */
	int underWay() {
		return underWay;
	}

	/** Whether a block will still go. No shulker box is put down on it. */
	boolean goes(BlockPos pos) {
		int a = alongX ? pos.getX() - x : pos.getZ() - z;
		int c = alongX ? pos.getZ() - z : pos.getX() - x;
		return now != null && inside(a) && (a - at) * way > 0 && c >= first(now.lane) && c <= last(now.lane) && pos.getY() > goal(a, c);
	}

	// ---- Walking ----

	private double along(ItemEntity item) {
		return alongX ? item.getX() - x : item.getZ() - z;
	}

	private double across(ItemEntity item) {
		return alongX ? item.getZ() - z : item.getX() - x;
	}

	/** Sand lying where the player gets to in a moment. */
	private List<ItemEntity> lying() {
		if (now == null) {
			return List.of();
		}
		double from = along() - way;
		double to = along() + way * (AHEAD + 0.5);
		double y = terrain.player.getY();
		double near = first(now.lane) - 1.5;
		double far = last(now.lane) + 2.5;
		AABB area = alongX ? new AABB(x + Math.min(from, to), y - 2, z + near, x + Math.max(from, to), y + deep + 2, z + far)
				: new AABB(x + near, y - 2, z + Math.min(from, to), x + far, y + deep + 2, z + Math.max(from, to));
		return terrain.level.getEntitiesOfClass(ItemEntity.class, area, e -> e.isAlive() && e.getItem().is(Items.SAND));
	}

	/** How much lies ahead in this lane. */
	int ahead() {
		return now == null ? 0 : count(item -> {
			double c = across(item);
			return inside((int) Math.floor(along(item))) && (along(item) - along()) * way > -1 && c > first(now.lane) - 0.5 && c < last(now.lane) + 1.5;
		});
	}

	/** And in the lanes that are left. */
	private int beside() {
		return count(item -> {
			int a = (int) Math.floor(along(item));
			double c = across(item);
			return left.stream().anyMatch(s -> a >= s.from && a <= s.to && c >= first(s.lane) && c < last(s.lane) + 1);
		});
	}

	private int count(Predicate<ItemEntity> which) {
		double y = terrain.player.getY();
		AABB area = new AABB(x - 1, y - 16, z - 1, x + Desert.SIDE + 1, y + 16, z + Desert.SIDE + 1);
		return terrain.level.getEntitiesOfClass(ItemEntity.class, area, e -> e.isAlive() && e.getItem().is(Items.SAND) && which.test(e)).stream().mapToInt(e -> e.getItem().getCount()).sum();
	}

	/** Which line to walk along to come past the most of what lies there. */
	private double line(int a) {
		int near = coreFrom(now.lane);
		int far = coreTo(now.lane);
		while (near >= first(now.lane) && flush(a, near - 1)) {
			near--;
		}
		while (far <= last(now.lane) && flush(a, far + 1)) {
			far++;
		}
		double from = near + BODY;
		double to = far + 1 - BODY;
		double middle = Math.clamp(middle(now.lane), from, to);
		List<double[]> things = new ArrayList<>();
		for (ItemEntity item : lying()) {
			double ahead = (along(item) - along()) * way;
			double up = item.getY() - terrain.player.getY();
			if (ahead > -0.3 && ahead < 3.5 && up > -0.7) {
				things.add(new double[] {across(item), item.getItem().getCount()});
			}
		}
		double best = middle;
		double most = covers(things, middle);
		for (double[] thing : things) {
			for (int hand = -1; hand <= 1; hand += 2) {
				double line = Math.clamp(thing[0] + hand * ARM, from, to);
				double covers = covers(things, line);
				if (covers > most + 1.0e-6 || covers > most - 1.0e-6 && Math.abs(line - middle) < Math.abs(best - middle)) {
					most = covers;
					best = line;
				}
			}
		}
		return best;
	}

	private static double covers(List<double[]> things, double line) {
		double sum = 0;
		for (double[] thing : things) {
			sum += Math.abs(thing[0] - line) <= ARM + 0.01 ? thing[1] : 0;
		}
		return sum;
	}

	/** Beside the middle it is just as high, here and at the next block, so the player can walk there too. */
	private boolean flush(int a, int c) {
		for (int m = 0; m <= 1; m++) {
			int b = inside(a + way * m) ? a + way * m : a;
			if (height(b, c) != level(b) || !desert.stands(pos(b, c, level(b) + 1))) {
				return false;
			}
		}
		return true;
	}

	/** Along the lane, as far as it has been dug out for long enough. */
	private void follow(int more) {
		walker.cancel();
		lost = false;
		tries = 0;
		int a = (int) Math.floor(along());
		at = a;
		dig(more);
		int free = 0;
		while (free < AHEAD && ripe(a + way * (free + 1)) && level(a + way * (free + 1)) - level(a + way * free) <= 1) {
			free++;
		}
		if (free == 0 && byHand(more)) {
			doing = "HAND";
			return;
		}
		boolean end = !inside(a + way);
		double goal = a + way * free + 0.5;
		double far = (goal - along()) * way;
		doing = end ? "END" : free == 0 ? "FRONT" : "LANE";
		if (end && far < 0.4 && ++stands > (next() ? 0 : LAST_ONES)) {
			leave();
			return;
		}
		if (far < 0.15 && Math.abs(across() - line(a)) < 0.3) {
			return;
		}
		double step = Math.min(far, 1.5);
		double toA = along() + way * step;
		double toC = line(a);
		steer(toA, toC);
		controls.pace = far > 1.6 ? Tricks.DASH : far > 0.8 ? Tricks.RUN : Tricks.WALK;
		int next = inside(a + way) ? a + way : a;
		controls.step = terrain.strides;
		controls.jump = !terrain.strides && level(next) > level(a) && Math.abs(next + 0.5 - along()) < 1.1 && terrain.player.onGround();
	}

	private void steer(double a, double c) {
		double dx = x + (alongX ? a : c) - terrain.player.getX();
		double dz = z + (alongX ? c : a) - terrain.player.getZ();
		controls.forward = Controls.turn(terrain.player, (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f, 20f);
	}

	/** Another lane begins right beside this place. */
	private boolean next() {
		return left.stream().anyMatch(s -> Math.min(near(s.lane, s.from), near(s.lane, s.to)) <= BESIDE);
	}

	private double near(int lane, int a) {
		return Math.hypot(a + 0.5 - along(), middle(lane) - across());
	}

	/** Nothing but steps of one block on the straight way into this lane. */
	private boolean open() {
		double fromA = along();
		double fromC = across();
		double toA = at + 0.5;
		double toC = middle(now.lane);
		int parts = (int) Math.ceil(4 * Math.hypot(toA - fromA, toC - fromC));
		int before = terrain.feet().getY() - 1;
		for (int i = 0; i <= parts && parts <= 4 * wide + 6; i++) {
			int a = (int) Math.floor(fromA + (toA - fromA) * i / parts);
			int c = (int) Math.floor(fromC + (toC - fromC) * i / parts);
			int here = height(a, c);
			if (Math.abs(here - before) > 1 || !desert.stands(pos(a, c, here + 1))) {
				return false;
			}
			before = here;
		}
		return parts > 0 && parts <= 4 * wide + 6 && terrain.player.onGround();
	}

	/** Standing where the first block of the lane can be dug out from, and not on top of it. */
	private boolean begins() {
		return near(now.lane, at) <= BESIDE && terrain.player.onGround() && begins(terrain.feet());
	}

	private boolean begins(BlockPos feet) {
		int a = alongX ? feet.getX() - x : feet.getZ() - z;
		int c = alongX ? feet.getZ() - z : feet.getX() - x;
		boolean onIt = inside(a) && c >= first(now.lane) && c <= last(now.lane) && (a - at) * way >= 0;
		return !onIt && feet.getY() - 1 >= floor[now.lane][at] - 1 && Math.hypot(a - at, c + 0.5 - middle(now.lane)) <= BESIDE - 0.1 && desert.stands(feet);
	}

	/** To the beginning of the lane, or back to where it was before something came in between. */
	private void enter(int more) {
		while (inside(at + way) && done[at] >= 0 && inside(at) && near(now.lane, at + way) < near(now.lane, at)) {
			at += way;
		}
		if (begins()) {
			if (rampLevel < terrain.feet().getY() - 2 || rampFrom != at) {
				rampFrom = at;
				rampLevel = terrain.feet().getY() - 2;
				look();
			}
			dig(more);
			if (!ripe(at)) {
				doing = byHand(more) ? "HAND" : "BEGIN";
				walker.cancel();
				return;
			}
		}
		if (!walker.active() && ripe(at) && calm < SIDESTEP && open()) {
			doing = "OVER";
			steer(at + 0.5, middle(now.lane));
			controls.pace = Tricks.RUN;
			controls.step = terrain.strides;
			controls.jump = !terrain.strides && level(at) + 1 > terrain.player.getY() + 0.6 && terrain.player.onGround();
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && ++tries > 2) {
				Pilot.debug("no way to lane " + now.lane + " at " + at);
				leave();
			}
			return;
		}
		boolean ready = ripe(at) && terrain.passable(pos(at, coreFrom(now.lane), level(at) + 1));
		doing = ready ? "IN" : "WAY";
		lost = tries == 2;
		int to = ready && ripe(at + way) ? at + way : at;
		PathSearch.Goal goal = ready ? PathSearch.at(pos(to, coreFrom(now.lane), level(to) + 1)) : PathSearch.within(this::begins, pos(at, coreFrom(now.lane), floor[now.lane][at] + 1));
		walker.start(goal, tries > 0, tries > 0 ? Bag::scaffold : null);
	}
}
