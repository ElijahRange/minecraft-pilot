package taskpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * Digs straight to ore that is known from the loaded chunks, vein by vein. Keeps an eye on every ore block nearby, to
 * count what was mined and to notice ore that was never there.
 */
final class OreHunt {
	enum Next { BUSY, FOUND, NONE }

	private static final Map<String, Set<String>> DROPS = Map.of("copper", Set.of("raw_copper"), "iron", Set.of("raw_iron"),
			"gold", Set.of("raw_gold", "gold_nugget"), "lapis", Set.of("lapis_lazuli"), MineTask.NETHERITE, Set.of("ancient_debris"));
	private static final int WATCH = 7;
	private static final double DROP_RANGE = 10;
	/** What is gone from this close by is in the bag. */
	private static final double PICKED_UP = 4;
	private static final int WATCH_EVERY = 8;
	/** A lagging server can put a block back this long after it was broken. */
	private static final int UNDO_TICKS = 60;
	private static final int RETRY_TICKS = 1200;
	private static final int PLAN_AGAIN = 20;
	private static final int PLAN_ANYWAY = 200;
	private static final int MAX_WALKS = 4;
	private static final int FAKE_VEINS = 4;
	/** Time to spend on planning in one tick, while there is something else to do and while waiting for it. */
	private static final long ASIDE_NANOS = 3_000_000;
	private static final long WAITING_NANOS = 10_000_000;
	private static final int PLAN_RANGE = 6;
	private static final int DROPS_LAND = 20;
	private static final int DROPS_LATE = 30;
	/** So few steps before the vein it begins to dig it out and to look for the next one. */
	private static final int NEARLY_THERE = 3;

	private final Terrain terrain;
	private final Bag bag;
	private final Hands hands;
	private final Walker walker;
	private final String ore;
	private final OreScan scan;

	/** Ore to leave alone, and until when. */
	private final Map<BlockPos, Integer> skipped = new HashMap<>();
	private final Set<BlockPos> watched = new HashSet<>();
	/** Ore the pickaxe has been on. */
	private final Set<BlockPos> worked = new HashSet<>();
	private final Map<BlockPos, Integer> justMined = new HashMap<>();

	private OrePlan plan;
	private Vein vein;
	/** The way to the vein, until it sets off. */
	private List<PathSearch.Node> route;
	private BlockPos digging;
	private int walks;
	private int ticks;
	private int lastNone = -PLAN_ANYWAY;
	private int changesAtNone;
	private boolean everNone;
	/** Its last plan only found ore that it can't get to. What lies behind that wasn't looked at. */
	private boolean blocked;

	private int minedHere;
	private int fakeHere;
	/** Drops of this ore in the bag, and how many came in since the last vein was chosen. Packing them away doesn't count. */
	private int carried;
	private int got;
	/** A drop came out of the last vein, whether or not it could be picked up. */
	private boolean sawDrop;
	private boolean unchecked;
	/** Blocks taken off the count although their drops still lie there. The way to the next vein may lead past them. */
	private int owed;
	/** Those drops themselves, each with how many it holds. Only that tells them from what the next vein gives. */
	private final Map<ItemEntity, Integer> left = new HashMap<>();
	/** Picked up and counted already, but the bag only hears of it a moment later. */
	private int expected;
	private int waited;
	private int realVeins;
	private int fakeVeins;
	private long slowestPlan;

	OreHunt(Pilot pilot, String ore) {
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.hands = pilot.hands;
		this.walker = pilot.walker;
		this.ore = ore;
		this.scan = new OreScan(terrain, ore);
	}

	/** Blocks the digger has dug out. Whoever only looks at what is under the crosshair would miss those. */
	void dug(Set<BlockPos> gone) {
		for (BlockPos pos : gone) {
			if (watched.contains(pos)) {
				worked.add(pos);
			}
		}
	}

	/** Call every tick. Returns how many ore blocks were mined since the last call, less any the server put back. */
	int watch() {
		ticks++;
		scan.tick();
		int carries = bag.count(this::drop);
		int came = Math.max(0, carries - carried);
		carried = carries;
		int mined = pickedUp();
		int known = Math.min(expected, came);
		expected -= known;
		came -= known;
		if (minedHere <= 0 && owed > 0 && came > 0) {
			// Nothing has been dug since then, so these can only be the drops it had given up.
			int late = Math.min(owed, came);
			owed -= late;
			mined += late;
		} else {
			got += came;
		}
		if (mined > 0) {
			Pilot.debug("got the drops of " + mined + " after all");
		}
		var undo = justMined.entrySet().iterator();
		while (undo.hasNext()) {
			var entry = undo.next();
			if (scan.isOre(terrain.state(entry.getKey()))) {
				Pilot.debug("put back " + entry.getKey().toShortString());
				mined--;
				minedHere--;
				watched.add(entry.getKey());
				worked.add(entry.getKey());
				undo.remove();
			} else if (ticks - entry.getValue() > UNDO_TICKS) {
				undo.remove();
			}
		}
		if (Minecraft.getInstance().options.keyAttack.isDown()) {
			BlockHitResult hit = terrain.crosshair();
			if (hit != null && scan.isOre(terrain.state(hit.getBlockPos()))) {
				worked.add(hit.getBlockPos().immutable());
			}
		}
		var each = watched.iterator();
		while (each.hasNext()) {
			BlockPos pos = each.next();
			BlockState state = terrain.state(pos);
			if (scan.isOre(state)) {
				if (terrain.digger != null && terrain.digger.asked(pos)) {
					worked.add(pos);
				}
				continue;
			}
			each.remove();
			boolean dug = worked.remove(pos);
			Pilot.debug("ore gone " + pos.toShortString() + ", now " + Terrain.id(state) + (dug ? ", mined" : ""));
			if (!state.isAir() && state.getFluidState().isEmpty()) {
				fakeHere += vein != null && vein.blocks().contains(pos) ? 1 : 0;
			} else if (dug) {
				mined++;
				minedHere++;
				walks = 0;
				justMined.put(pos, ticks);
			}
		}
		if (!sawDrop && !justMined.isEmpty()) {
			sawDrop = !terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(DROP_RANGE),
					entity -> drop(entity.getItem())).isEmpty();
		}
		if (ticks % WATCH_EVERY == 0) {
			BlockPos feet = terrain.player.blockPosition();
			watched.removeIf(pos -> pos.distChessboard(feet) > WATCH + 3);
			for (BlockPos pos : scan.within(feet, WATCH)) {
				if (scan.isOre(terrain.state(pos))) {
					watched.add(pos);
				}
			}
		}
		return mined;
	}

	/** Most of the ore it dug to was not there, so the server is hiding the real ore behind fakes. */
	boolean fooled() {
		return fakeVeins >= FAKE_VEINS && fakeVeins > 2 * realVeins;
	}

	String fooledBy() {
		return fakeVeins + " of " + (fakeVeins + realVeins);
	}

	boolean busy() {
		return vein != null;
	}

	String status() {
		if (vein == null) {
			return ", xray, " + scan.total() + " known";
		}
		return ", xray, going for " + vein.size() + " at " + vein.low().toShortString();
	}

	/** Goes to the chosen vein and mines all of it. Returns false once that is done. */
	boolean tick(int wanted) {
		List<BlockPos> left = new ArrayList<>();
		for (BlockPos pos : vein.blocks()) {
			if (scan.isOre(terrain.state(pos)) && !skip(pos) && terrain.mayBreak(pos)) {
				left.add(pos);
			}
		}
		if (left.isEmpty()) {
			leave();
			return false;
		}
		boolean many = terrain.digger != null && terrain.digger.ahead;
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && walks >= MAX_WALKS) {
				left.forEach(pos -> skipped.put(pos, ticks + RETRY_TICKS));
			}
			// After the walker, so the way there comes first.
			if (many && walker.left() <= NEARLY_THERE) {
				terrain.digger.want(together(left));
				prepare(wanted - left.size());
			}
			return true;
		}
		if (digging == null || !left.contains(digging)) {
			digging = pick(left);
		}
		if (digging == null) {
			if (++walks > MAX_WALKS) {
				left.forEach(pos -> skipped.put(pos, ticks + RETRY_TICKS));
				return true;
			}
			walker.start(goal(left), true, Bag::scaffold, route);
			route = null;
			return true;
		}
		prepare(wanted - left.size());
		Hands.Result result = hands.dig(digging);
		if (result == Hands.Result.FAILED) {
			skipped.put(digging, ticks + RETRY_TICKS);
		}
		if (result != Hands.Result.BUSY) {
			digging = null;
		}
		if (many) {
			terrain.digger.want(together(left));
		}
		return true;
	}

	/** Ore for the digger to take all at once: open to the player, or behind other ore that is. What drops from it can be got at then. */
	private List<BlockPos> together(List<BlockPos> left) {
		BlockPos feet = terrain.feet();
		List<BlockPos> open = new ArrayList<>();
		Set<BlockPos> hidden = new HashSet<>();
		for (BlockPos pos : left) {
			if (!terrain.digger.reaches(pos) || !terrain.digger.can(pos) || overDrop(pos) || (walker.active() && (walker.needs(pos) || terrain.underfoot(pos)))) {
				continue;
			}
			if (Vein.beside(feet, pos) || terrain.aimAt(pos, null) != null) {
				open.add(pos);
			} else {
				hidden.add(pos);
			}
		}
		for (int i = 0; i < open.size(); i++) {
			for (Direction side : Direction.values()) {
				BlockPos next = open.get(i).relative(side);
				if (hidden.remove(next)) {
					open.add(next);
				}
			}
		}
		return open;
	}

	/** Ore in view and in reach first, then ore right beside the player that has something in front of it. */
	private BlockPos pick(List<BlockPos> left) {
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		BlockPos feet = terrain.feet();
		for (BlockPos pos : left) {
			double distance = pos.distToCenterSqr(terrain.player.getEyePosition());
			if (overDrop(pos) || distance > (terrain.farHand() ? 36 : 25)) {
				continue;
			}
			if (terrain.aimAt(pos, null) == null) {
				if (!Vein.beside(feet, pos) || !PathSearch.canReach(terrain, pos)) {
					continue;
				}
				distance += 100;
			}
			if (distance < bestDistance) {
				bestDistance = distance;
				best = pos;
			}
		}
		return best;
	}

	/** Digging this out would drop the player further than is safe. */
	private boolean overDrop(BlockPos pos) {
		return terrain.underfoot(pos) && !terrain.groundWithin(pos, Terrain.SAFE_DROP);
	}

	private PathSearch.Goal goal(List<BlockPos> left) {
		for (BlockPos pos : left) {
			if (overDrop(pos)) {
				return PathSearch.see(terrain, pos, null, true);
			}
		}
		return Vein.of(left).goal(Vein.Effort.with(terrain, bag), terrain.feet());
	}

	/** How many of the drops it had given up have come into the bag by now. */
	private int pickedUp() {
		if (owed == 0) {
			left.clear();
			return 0;
		}
		int blocks = 0;
		var each = left.entrySet().iterator();
		while (each.hasNext()) {
			var entry = each.next();
			ItemEntity item = entry.getKey();
			int now = item.isRemoved() ? 0 : item.getItem().getCount();
			int less = entry.getValue() - now;
			if (less > 0 && item.distanceTo(terrain.player) < PICKED_UP) {
				int paid = Math.min(owed, less);
				owed -= paid;
				blocks += paid;
				expected += less;
			}
			if (now == 0) {
				each.remove();
			} else {
				entry.setValue(now);
			}
		}
		return blocks;
	}

	/** Stops working on the vein. */
	void leave() {
		walker.cancel();
		vein = null;
		route = null;
		digging = null;
		unchecked = true;
		waited = 0;
	}

	/** True while the drops of the last vein may still be on their way. Slow connections get longer. */
	boolean waitForDrops() {
		if (!unchecked || minedHere <= 0) {
			return false;
		}
		var info = terrain.player.connection.getPlayerInfo(terrain.player.getUUID());
		int lag = info == null ? 0 : Math.clamp(info.getLatency() / 50, 0, 20);
		return ++waited <= (sawDrop ? DROPS_LAND : DROPS_LATE) + lag;
	}

	/**
	 * Call once the drops are picked up. Decides whether the last vein was real, and returns how many blocks to take off
	 * the count because they gave nothing.
	 */
	int checkDrops() {
		if (!unchecked) {
			return 0;
		}
		unchecked = false;
		boolean gotNothing = !bag.full() && got == 0;
		if (minedHere > 0 && (sawDrop || !gotNothing)) {
			realVeins++;
			// Every block of debris or calcite drops one, so any less means that some were lost. What other ore drops can't be told by the number.
			int without = gotNothing ? minedHere : (ore.equals(MineTask.NETHERITE) || ore.equals(OreScan.CALCITE)) && !bag.full() ? Math.max(0, minedHere - got) : 0;
			if (without == 0) {
				return 0;
			}
			Pilot.debug("could not get the drops of " + without);
			owed += without;
			for (ItemEntity item : terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(DROP_RANGE), entity -> drop(entity.getItem()))) {
				left.putIfAbsent(item, item.getItem().getCount());
			}
			minedHere = 0;
			return without;
		}
		if (minedHere > 0 || fakeHere > 0) {
			fakeVeins++;
			Pilot.debug("fake vein, " + fakeVeins + " so far and " + realVeins + " real");
		}
		return Math.max(0, minedHere);
	}

	private boolean drop(ItemStack stack) {
		String id = Bag.id(stack);
		return DROPS.getOrDefault(ore, Set.of(ore)).contains(id) || OreScan.matches(id, ore);
	}

	/** Gets a head start on choosing the next vein while finishing this one. */
	void prepare(int wanted) {
		if (wanted > 0 && scan.started() && terrain.player.onGround()) {
			planFor(wanted, ASIDE_NANOS);
		}
	}

	/** Works on the plan for the next vein from about here. */
	private OrePlan.State planFor(int wanted, long nanos) {
		long start = System.nanoTime();
		if (plan == null || plan.from.distManhattan(terrain.feet()) > PLAN_RANGE) {
			Set<BlockPos> current = vein == null ? Set.of() : Set.copyOf(vein.blocks());
			plan = new OrePlan(terrain, bag, scan, pos -> skip(pos) || current.contains(pos), wanted);
			// Sorting through all known ore is enough for one tick.
			nanos = 0;
		}
		OrePlan.State state = nanos == 0 ? OrePlan.State.RUNNING : plan.step(nanos);
		slowestPlan = Math.max(slowestPlan, System.nanoTime() - start);
		return state;
	}

	/** Chooses the next vein. NONE means there is no known ore that can be reached safely. */
	Next next(int wanted) {
		if (!scan.started() || !terrain.player.onGround()) {
			return everNone ? Next.NONE : Next.BUSY;
		}
		if (plan == null) {
			boolean maybe = !everNone || scan.changes() != changesAtNone;
			if (ticks - lastNone < (maybe ? PLAN_AGAIN : PLAN_ANYWAY)) {
				return everNone ? Next.NONE : Next.BUSY;
			}
		}
		OrePlan.State state = planFor(wanted, WAITING_NANOS);
		if (state == OrePlan.State.RUNNING) {
			return Next.BUSY;
		}
		List<Vein> none = plan.unreachable();
		for (Vein away : none) {
			away.blocks().forEach(pos -> skipped.put(pos, ticks + RETRY_TICKS));
		}
		Vein choice = state == OrePlan.State.FOUND ? plan.choice() : null;
		route = choice == null ? null : plan.route();
		plan = null;
		if (choice == null) {
			lastNone = ticks;
			blocked = !none.isEmpty();
			changesAtNone = scan.changes();
			// At the start, waits until every chunk has been read before giving up on finding any.
			everNone |= scan.finished();
			return everNone ? Next.NONE : Next.BUSY;
		}
		lastNone = -PLAN_ANYWAY;
		vein = choice;
		walks = 0;
		minedHere = 0;
		fakeHere = 0;
		sawDrop = false;
		got = 0;
		Pilot.debug("going for " + vein.size() + " at " + vein.low().toShortString() + ", " + scan.total() + " known in " + scan.chunks()
				+ " chunks, slowest tick " + String.format("%.1f ms reading, %.1f ms planning", scan.slowestMillis(), slowestPlan / 1e6));
		return Next.FOUND;
	}

	/** After NONE: plans again at once, for what lies further away. Returns false when there is nothing more. */
	boolean further() {
		if (!blocked) {
			return false;
		}
		blocked = false;
		everNone = false;
		lastNone = -PLAN_ANYWAY;
		return true;
	}

	/** How much is known, whether or not there is a way to it. */
	int known() {
		return scan.total();
	}

	BlockState sample() {
		return terrain.state(vein.blocks().getFirst());
	}

	private boolean skip(BlockPos pos) {
		return skipped.getOrDefault(pos, 0) > ticks;
	}
}
