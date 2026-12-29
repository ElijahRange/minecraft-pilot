package taskpilot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;

/**
 * Picks which vein to go for next: the start of the round trip of a few veins that brings in the most ore for the time.
 * Legs are guessed as if everything were solid ground, and the way to a vein is really searched before it is chosen.
 */
final class OrePlan {
	enum State { RUNNING, FOUND, NONE }

	private record Spot(BlockPos pos, double effort) { }

	private static final int NODES_AT_ONCE = 100;
	private static final int MAX_BLOCKS = 300;
	private static final int MAX_VEINS = 10;
	private static final int STOPS = 4;
	private static final int MAX_SEARCHES = 6;
	/** After this many it tries once more in a hurry, and then calls the vein out of reach. */
	private static final int MAX_NODES = 12000;
	private static final double HURRY = 1.3;
	/** Caves can make the real way this much shorter than the guess, so a vein is not ruled out on the guess alone. */
	private static final double HOPE = 0.6;
	/** What a way usually turns out to cost, compared to the guess. */
	private static final double USUAL = 0.85;
	private static final double PER_VEIN = 25;
	/** With so many blocks known, sorting through all of them takes longer than a tick. Those close by are enough then. */
	private static final int PLENTY = 4000;
	private static final int CLOSE = 24;

	final BlockPos from;
	private final Terrain terrain;
	private final Bag bag;
	private final Vein.Effort effort;
	private final int wanted;
	private final List<Vein> veins;
	/** The way to each vein that was looked at. */
	private final Map<Vein, List<PathSearch.Node>> searched = new HashMap<>();
	private final List<Vein> unreachable = new ArrayList<>();
	private PathSearch search;
	private Vein searching;
	private boolean hurry;
	private int searches;
	private boolean chosen;
	private double bestRate;
	private Vein best;

	OrePlan(Terrain terrain, Bag bag, OreScan scan, Predicate<BlockPos> skip, int wanted) {
		this.terrain = terrain;
		this.bag = bag;
		this.wanted = wanted;
		this.from = terrain.feet().immutable();
		this.effort = Vein.Effort.with(terrain, bag);
		this.veins = nearestVeins(scan, skip);
	}

	private List<Vein> nearestVeins(OreScan scan, Predicate<BlockPos> skip) {
		List<Spot> all = new ArrayList<>();
		List<BlockPos> close = scan.total() < PLENTY ? new ArrayList<>() : scan.within(from, CLOSE);
		close.removeIf(skip);
		Consumer<BlockPos> add = pos -> {
			if (!skip.test(pos)) {
				int flat = Math.abs(pos.getX() - from.getX()) + Math.abs(pos.getZ() - from.getZ());
				all.add(new Spot(pos, effort.travel(flat, Math.abs(pos.getY() - from.getY()), pos.getY())));
			}
		};
		if (close.size() >= 2 * MAX_BLOCKS) {
			close.forEach(add);
		} else {
			scan.forEach(add);
		}
		PriorityQueue<Spot> nearest = new PriorityQueue<>(Math.max(1, all.size()), Comparator.comparingDouble(Spot::effort));
		nearest.addAll(all);
		// Ore that holds back water or lava fails mayBreak, so it is never part of a vein.
		Predicate<BlockPos> ore = pos -> scan.isOre(terrain.state(pos)) && !skip.test(pos) && terrain.mayBreak(pos);
		Set<BlockPos> seen = new HashSet<>();
		List<Vein> found = new ArrayList<>();
		int blocks = 0;
		while (!nearest.isEmpty() && blocks < MAX_BLOCKS) {
			BlockPos pos = nearest.poll().pos;
			if (!seen.contains(pos) && ore.test(pos)) {
				Vein vein = Vein.around(pos, seen, ore);
				blocks += vein.size();
				found.add(vein);
			}
		}
		found.sort(Comparator.comparingDouble(vein -> (vein.effortFrom(from, effort) + mining(vein)) / Math.min(vein.size(), wanted)));
		return new ArrayList<>(found.subList(0, Math.min(MAX_VEINS, found.size())));
	}

	private double mining(Vein vein) {
		return PER_VEIN + effort.ore() * vein.size();
	}

	/** Works on it for about this long. Call again next tick while it is RUNNING. */
	State step(long nanos) {
		long start = System.nanoTime();
		do {
			if (!chosen) {
				choose();
				chosen = true;
			}
			if (best == null) {
				return State.NONE;
			}
			if (searched.containsKey(best)) {
				return State.FOUND;
			}
			if (search == null || searching != best) {
				searching = best;
				hurry = false;
				search = search(best.goal(effort, from));
			}
			PathSearch.State state = search.step(NODES_AT_ONCE);
			if (state == PathSearch.State.RUNNING) {
				if (search.expanded() < MAX_NODES) {
					continue;
				}
				if (!hurry) {
					hurry = true;
					search = search(best.goal(effort, HURRY));
					continue;
				}
			}
			searches++;
			chosen = false;
			if (state == PathSearch.State.FOUND) {
				List<PathSearch.Node> route = search.path();
				Pilot.debug("vein of " + best.size() + " at " + best.low().toShortString() + " costs " + Math.round(route.getLast().cost) + ", guessed "
						+ Math.round(best.effortFrom(from, effort)) + ", " + search.expanded() + " nodes");
				searched.put(best, route);
			} else {
				Pilot.debug("vein at " + best.low().toShortString() + " can't be reached, " + search.expanded() + " nodes");
				unreachable.add(best);
				veins.remove(best);
			}
			search = null;
		} while (System.nanoTime() - start < nanos);
		return State.RUNNING;
	}

	private PathSearch search(PathSearch.Goal goal) {
		return new PathSearch(terrain, bag, from, goal, true, Math.min(64, bag.count(Bag::scaffold)));
	}

	/** The vein to go for once the plan is FOUND. */
	Vein choice() {
		return best;
	}

	/** The way to it. */
	List<PathSearch.Node> route() {
		return searched.get(best);
	}

	/** Veins that turned out to have no safe way to them. */
	List<Vein> unreachable() {
		return Collections.unmodifiableList(unreachable);
	}

	private void choose() {
		best = null;
		bestRate = 0;
		for (Vein vein : veins) {
			List<PathSearch.Node> route = searched.get(vein);
			if (route == null && searches >= MAX_SEARCHES && !searched.isEmpty()) {
				continue;
			}
			double way = route != null ? route.getLast().cost : HOPE * vein.effortFrom(from, effort);
			visit(vein, vein, way, 0, 1, new HashSet<>());
		}
	}

	/** Tries every order of the next few veins, adding up time and ore. */
	private void visit(Vein first, Vein now, double timeBefore, int oreBefore, int stop, Set<Vein> visited) {
		int ore = oreBefore + now.size();
		int spare = Math.max(0, ore - wanted);
		double time = timeBefore + mining(now) - effort.ore() * spare;
		double rate = Math.min(ore, wanted) / time;
		if (rate > bestRate) {
			bestRate = rate;
			best = first;
		}
		if (ore >= wanted || stop >= STOPS) {
			return;
		}
		visited.add(now);
		for (Vein next : veins) {
			if (!visited.contains(next)) {
				visit(first, next, time + USUAL * next.effortFrom(now, effort), ore, stop + 1, visited);
			}
		}
		visited.remove(now);
	}
}
