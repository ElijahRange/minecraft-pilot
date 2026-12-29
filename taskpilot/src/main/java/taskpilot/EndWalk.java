package taskpilot;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Walks a way and builds it on the go. Sets the speed itself, never past the middle of the next block, and sneaks all
 * the time, so there is no edge it could go over by accident. Where the way goes through the air, it waits to be flown there.
 */
final class EndWalk {
	private static final double SPEED = 0.27;
	private static final double CLOSE = 0.06;
	private static final int AHEAD = 6;
	private static final int DIG_AHEAD = 2;
	/** The server has to know that it no longer sneaks before it goes over an edge on purpose. */
	private static final int LET_GO = 3;
	private static final int PATIENCE = 120;
	private static final int TRIES = 5;
	private static final int REFUSED = 3;
	private static final double USUAL_STEP = 0.6;
	private static final double LOST = 1.3;
	static final int FAR_DOWN = 60;
	private static final double JUMP = 0.42;
	/** Ticks in the air until it is down again at the same height. */
	private static final double JUMP_TICKS = 10;

	private final Terrain terrain;
	private final Bag bag;
	private final LocalPlayer player;
	private final Controls controls;
	private final Tricks tricks;
	private final EndHands hands;
	private final Set<BlockPos> banned = new HashSet<>();
	private EndWay.Goal goal;
	/** So many blocks have to be left over. */
	private int keep;
	private double placing;
	private EndWay.Falls falls;
	/** What flying takes, or null when it has to stay on its feet. */
	private EndWay.Wings wings;
	private EndWay search;
	private long searched;
	private boolean complete;
	private List<BlockPos> steps = List.of();
	/** Which of the steps are in the air. */
	private BitSet flown = new BitSet();
	private int next;
	/** In the middle of a jump over a gap. */
	private boolean leapt;
	private BlockPos here;
	private int idle;
	private int tries;
	private int upright;
	private boolean noBlocks;
	private boolean whole;
	private boolean centred;
	/** Creatures nobody can walk through, looked up anew every tick. */
	List<AABB> solid = List.of();

	EndWalk(Pilot pilot, EndHands hands) {
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.player = pilot.terrain.player;
		this.controls = pilot.controls;
		this.tricks = pilot.tricks;
		this.hands = hands;
	}

	/** budget: how many blocks this may take. placing: what a block is worth, so it goes round when they are scarce. */
	void go(EndWay.Goal goal, int budget, double placing) {
		go(goal, budget, placing, EndWay.Falls.FREE);
	}

	void go(EndWay.Goal goal, int budget, double placing, EndWay.Falls falls) {
		go(goal, budget, placing, falls, null);
	}

	void go(EndWay.Goal goal, int budget, double placing, EndWay.Falls falls, EndWay.Wings wings) {
		this.goal = goal;
		this.falls = falls;
		this.wings = wings;
		this.keep = Math.max(0, hands.blocks() - budget);
		this.placing = placing;
		tries = 0;
		noBlocks = false;
		whole = false;
		banned.clear();
		look();
	}

	/** Rather not at all than only up to where the blocks run out. */
	void allOrNothing() {
		whole = true;
	}

	boolean active() {
		return goal != null;
	}

	boolean searching() {
		return search != null;
	}

	void cancel() {
		goal = null;
		search = null;
		steps = List.of();
	}

	private int spare() {
		return Math.max(0, hands.blocks() - keep);
	}

	/** It failed because there was nothing left to build with. */
	boolean ranOut() {
		return noBlocks;
	}

	private void look() {
		look(false);
	}

	/** aloft: from the middle of the air. */
	private void look(boolean aloft) {
		here = aloft ? player.blockPosition() : anchor();
		steps = List.of();
		next = 0;
		idle = 0;
		centred = false;
		leapt = false;
		searched = System.nanoTime();
		EndWay.Wings with = wings == null ? null : new EndWay.Wings(wings.up(), wings.down(), aloft);
		search = new EndWay(terrain, bag, here, goal, banned, solid, spare(), placing, tricks.on(Tricks.Kind.FALL) ? FAR_DOWN : 3, falls, with);
	}

	// ---- Through the air ----

	/** The cells it now has to be flown through, down to the one where it can stand again. Null while it is on its feet. */
	List<BlockPos> flight() {
		if (goal == null || search != null || next >= steps.size() || !flown.get(next) || !at(here)) {
			return null;
		}
		return List.copyOf(steps.subList(next, down() + 1));
	}

	/** Where the part through the air ends. */
	private int down() {
		return Math.min(flown.nextClearBit(next), steps.size() - 1);
	}

	/** Has been flown there, or somewhere else. */
	void landed(boolean good) {
		if (goal == null) {
			return;
		}
		if (good && search == null && next < steps.size()) {
			int down = down();
			if (anchor().equals(steps.get(down))) {
				here = steps.get(down);
				next = down + 1;
				idle = 0;
				centred = false;
				return;
			}
		}
		if (++tries > TRIES) {
			// On foot then.
			wings = null;
			tries = 0;
		}
		look();
	}

	/** Thrown off its way in the air: the cells of a new one from there. Null while it is still looking, empty when there is none. */
	List<BlockPos> onwards() {
		if (goal == null || wings == null) {
			return List.of();
		}
		if (search == null) {
			look(true);
		}
		if (!search.run()) {
			return null;
		}
		List<BlockPos> found = take();
		if (found == null || found.isEmpty()) {
			return List.of();
		}
		return List.copyOf(steps.subList(0, down() + 1));
	}

	/** Takes over what the search has found. */
	private List<BlockPos> take() {
		List<BlockPos> found = search.steps();
		complete = search.complete();
		flown = search.flown();
		long millis = (System.nanoTime() - searched) / 1000000;
		int air = flown.cardinality();
		if (search.takes() > 3 || air > 0 || millis > 200) {
			Pilot.debug("end way from " + here.toShortString() + ": " + (found == null ? "none" : found.size() + " steps, " + air + " of them in the air, " + search.takes() + " blocks of "
					+ spare() + ", " + search.costs() + " ticks" + (complete ? "" : ", only a part")) + ", looked at " + search.looked() + " places for " + millis + " ms");
		}
		search = null;
		steps = found == null ? List.of() : found;
		return found;
	}

	private Hands.Result again(String why) {
		if (++tries > TRIES) {
			Pilot.debug("end walk gives up at " + player.blockPosition().toShortString() + ": " + why);
			cancel();
			return Hands.Result.FAILED;
		}
		Pilot.debug("end walk looks again at " + player.blockPosition().toShortString() + ": " + why);
		look();
		return Hands.Result.BUSY;
	}

	/** Whether it is on a drop or a jump that it chose itself. */
	boolean falling() {
		return goal != null && next < steps.size() && !flown.get(next) && (leapt || steps.get(next).getY() < here.getY());
	}

	/** Over nothing, but it will still come down where it wants to. */
	boolean leaping() {
		return leapt && falling() && player.getY() > steps.get(next).getY() - 0.4;
	}

	private static int far(BlockPos a, BlockPos b) {
		return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
	}

	Hands.Result tick() {
		if (goal == null) {
			return Hands.Result.DONE;
		}
		if (search != null) {
			stand();
			if (!search.run()) {
				return Hands.Result.BUSY;
			}
			int looked = search.looked();
			int needs = search.needs();
			List<BlockPos> found = take();
			if (found == null) {
				noBlocks = spare() < 8;
				Pilot.debug("no way from " + here.toShortString() + " after " + looked + " places, " + hands.blocks() + " blocks");
				cancel();
				return Hands.Result.FAILED;
			}
			if (whole && needs > spare()) {
				noBlocks = true;
				Pilot.debug("end way from " + here.toShortString() + " would take about " + needs + " blocks of " + spare());
				cancel();
				return Hands.Result.FAILED;
			}
		}
		if (next < steps.size() && flown.get(next)) {
			// The rest is up to whoever has the elytra.
			stand();
			return ++idle > PATIENCE + 3 * hands.answer() ? again("cannot take off") : Hands.Result.BUSY;
		}
		if (next < steps.size() && at(steps.get(next))) {
			here = steps.get(next++);
			leapt = false;
			idle = 0;
			tries = Math.max(0, tries - (next % 8 == 0 ? 1 : 0));
		}
		if (next >= steps.size()) {
			stand();
			if (complete) {
				cancel();
				return Hands.Result.DONE;
			}
			return again("the way was only part of it");
		}
		if (flown.get(next)) {
			stand();
			return Hands.Result.BUSY;
		}
		BlockPos to = steps.get(next);
		int far = far(here, to);
		if (falling() && !player.onGround() && (leapt || player.getY() < here.getY() - 0.1)) {
			// Below the edge there is no way back, whatever has come into the column since.
			controls.sneak = false;
			move(to, far > 1 ? far / JUMP_TICKS : SPEED);
			return Hands.Result.BUSY;
		}
		leapt = false;
		if (player.onGround() && lost(to)) {
			return again("off course");
		}
		if (++idle > PATIENCE + 3 * hands.answer()) {
			banned.add(to.below());
			return again("stuck before " + to.toShortString());
		}
		String trouble = work();
		if (trouble != null) {
			return noBlocks ? again(trouble + ", no blocks") : again(trouble);
		}
		boolean down = to.getY() < here.getY() || far > 1;
		upright = down ? upright + 1 : 0;
		controls.sneak = !down;
		stepHeight(to.getY() > here.getY() ? 1 : USUAL_STEP);
		centred |= Math.hypot(player.getX() - here.getX() - 0.5, player.getZ() - here.getZ() - 0.5) < 0.1;
		if (centred && clear(here, to) && (!down || upright > LET_GO || !player.onGround())) {
			move(to, far > 1 ? far / JUMP_TICKS : SPEED);
			if (far > 1 && player.onGround()) {
				leapt = true;
				Vec3 speed = player.getDeltaMovement();
				player.setDeltaMovement(speed.x, JUMP, speed.z);
			}
		} else {
			move(here);
		}
		return Hands.Result.BUSY;
	}

	private boolean at(BlockPos feet) {
		return Math.abs(player.getX() - feet.getX() - 0.5) < CLOSE && Math.abs(player.getZ() - feet.getZ() - 0.5) < CLOSE
				&& Math.abs(player.getY() - feet.getY()) < 0.2 && player.onGround();
	}

	/** Pushed or teleported away from the line between two blocks. */
	private boolean lost(BlockPos to) {
		Vec3 a = Vec3.atBottomCenterOf(here);
		Vec3 b = Vec3.atBottomCenterOf(to);
		Vec3 p = player.position();
		double low = Math.min(a.y, b.y) - 0.7;
		double high = Math.max(a.y, b.y) + 0.7;
		return Math.min(p.distanceTo(new Vec3(a.x, p.y, a.z)), p.distanceTo(new Vec3(b.x, p.y, b.z))) > LOST || p.y < low || p.y > high;
	}

	private int kind(BlockPos pos) {
		return EndWay.kind(terrain.level, pos, terrain.state(pos));
	}

	private boolean free(BlockPos pos) {
		if ((kind(pos) & EndWay.FREE) == 0) {
			return false;
		}
		AABB cell = new AABB(pos).deflate(0.05);
		return solid.stream().noneMatch(cell::intersects);
	}

	boolean floor(BlockPos pos) {
		return (kind(pos) & EndWay.FLOOR) != 0;
	}

	/** Every cell the body passes on one step. */
	private static List<BlockPos> passed(BlockPos from, BlockPos to) {
		List<BlockPos> cells = new ArrayList<>();
		int far = far(from, to);
		if (far > 1) {
			for (int i = 0; i <= far; i++) {
				int x = from.getX() + (to.getX() - from.getX()) * i / far;
				int z = from.getZ() + (to.getZ() - from.getZ()) * i / far;
				for (int y = from.getY() + 2; y >= (i == 0 ? from.getY() + 2 : i == far ? to.getY() : from.getY()); y--) {
					cells.add(new BlockPos(x, y, z));
				}
			}
			return cells;
		}
		int top = Math.max(from.getY(), to.getY()) + 1;
		for (int y = top; y >= to.getY(); y--) {
			cells.add(to.atY(y));
		}
		if (to.getY() > from.getY()) {
			cells.add(from.above(2));
		}
		if (from.getX() != to.getX() && from.getZ() != to.getZ()) {
			for (int y = 0; y < 2; y++) {
				cells.add(new BlockPos(from.getX(), from.getY() + y, to.getZ()));
				cells.add(new BlockPos(to.getX(), from.getY() + y, from.getZ()));
			}
		}
		return cells;
	}

	private boolean clear(BlockPos from, BlockPos to) {
		return floor(to.below()) && passed(from, to).stream().allMatch(this::free);
	}

	/** Digs and places what the next few steps need. Returns what is wrong, or null. */
	private String work() {
		BlockPos from = here;
		Set<BlockPos> body = new HashSet<>();
		body.add(here);
		body.add(here.above());
		for (int i = next; i < Math.min(steps.size(), next + AHEAD); i++) {
			if (flown.get(i)) {
				return null;
			}
			BlockPos to = steps.get(i);
			List<BlockPos> cells = passed(from, to);
			boolean soon = i < next + DIG_AHEAD;
			for (BlockPos cell : cells) {
				int kind = kind(cell);
				if ((kind & EndWay.FREE) != 0) {
					continue;
				}
				if (cell.equals(here.below())) {
					// Not while standing on it.
					return null;
				}
				if ((kind & EndWay.DIG) == 0) {
					banned.add(cell);
					return "cannot get through " + cell.toShortString();
				}
				if (!soon) {
					return null;
				}
				if (!hands.dug(cell)) {
					hands.dig(cell);
					return null;
				}
			}
			BlockPos floor = to.below();
			int kind = kind(floor);
			if ((kind & EndWay.FLOOR) == 0) {
				if ((kind & EndWay.OPEN) == 0) {
					if ((kind & EndWay.DIG) == 0) {
						banned.add(floor);
						return "nothing to stand on at " + floor.toShortString();
					}
					if (soon && !hands.dug(floor)) {
						hands.dig(floor);
					}
					return null;
				}
				if (body.contains(floor)) {
					return null;
				}
				EndHands.Put put = hands.place(floor);
				if (hands.refused(floor) >= REFUSED) {
					banned.add(floor);
					return "the server refuses a block at " + floor.toShortString();
				}
				if (put == EndHands.Put.NONE) {
					noBlocks = true;
					return i == next ? "nothing left to place" : null;
				}
				if (put != EndHands.Put.WAITING) {
					return null;
				}
			}
			body.addAll(cells);
			from = to;
		}
		return null;
	}

	private void stepHeight(double value) {
		// Tricks sets it anew after this in every tick.
		controls.climb = value > USUAL_STEP;
		AttributeInstance height = player.getAttribute(Attributes.STEP_HEIGHT);
		if (height != null && height.getBaseValue() != value) {
			height.setBaseValue(value);
		}
	}

	void stop() {
		stepHeight(USUAL_STEP);
		// Nothing holds it at an edge any more once the sneak key is let go.
		player.setDeltaMovement(0, player.getDeltaMovement().y, 0);
	}

	private void move(BlockPos to) {
		move(to, SPEED);
	}

	private void move(BlockPos to, double speed) {
		double dx = to.getX() + 0.5 - player.getX();
		double dz = to.getZ() + 0.5 - player.getZ();
		double far = Math.hypot(dx, dz);
		double part = far > speed ? speed / far : 1;
		player.setDeltaMovement(dx * part, player.getDeltaMovement().y, dz * part);
	}

	/** Stays in the middle of the block below. */
	void stand() {
		controls.sneak = true;
		upright = 0;
		stepHeight(USUAL_STEP);
		move(anchor());
	}

	/** For opening something, which does not work while sneaking. */
	boolean standUpright() {
		controls.sneak = false;
		move(anchor());
		return ++upright > LET_GO;
	}

	/** Where the feet belong: over the nearest block that carries the player, also when lifted off it a little. */
	BlockPos anchor() {
		AABB box = player.getBoundingBox();
		int y = Mth.floor(player.getY() + 0.1);
		for (int down = 0; down <= 3; down++) {
			BlockPos best = null;
			double nearest = Double.MAX_VALUE;
			for (int x = Mth.floor(box.minX + 0.01); x <= Mth.floor(box.maxX - 0.01); x++) {
				for (int z = Mth.floor(box.minZ + 0.01); z <= Mth.floor(box.maxZ - 0.01); z++) {
					BlockPos feet = new BlockPos(x, y - down, z);
					double distance = Math.hypot(x + 0.5 - player.getX(), z + 0.5 - player.getZ());
					if (distance < nearest && floor(feet.below())) {
						best = feet;
						nearest = distance;
					}
				}
			}
			if (best != null) {
				return best;
			}
		}
		return player.blockPosition();
	}
}
