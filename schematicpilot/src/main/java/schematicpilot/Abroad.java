package schematicpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** What it flies far for: which land has what, from the seed of the world, and which places it has been to already. */
final class Abroad {
	/** Blocks for each tick of flight, with everything around it. */
	private static final double SPEED = 1.4;
	private static final int SETTING_OUT = 300;
	/** What anything from far away costs more than the same from around here. */
	private static final double BASE = 120;
	/** A place that has been emptied stands for this much around it. */
	private static final int EMPTY = 160;
	private static final int LONGEST = 2400;

	/** A place with something to be had there. */
	record Spot(Sources.Source source, Atlas.Place place, double cost) {
		BlockPos pos() {
			return place.pos();
		}
	}

	private final Pilot pilot;
	private final long seed;
	private final BlockPos home;
	private CompletableFuture<Atlas.Survey> asked;
	private CompletableFuture<Boolean> right;
	private Atlas.Survey survey;
	private boolean over;
	private int waited;
	/** What is used up around the site, so that it has to come from somewhere else. */
	final Set<String> usedUp = new HashSet<>();
	private final Map<String, List<BlockPos>> empty = new HashMap<>();
	private Map<String, Double> costs;

	private final boolean nether;
	/** The portal here that leads to the Nether, and what there is on the other side. Null without one. */
	final BlockPos gate;
	private final Abroad through;
	private final Set<String> beyond = new HashSet<>();
	/** Walking into the portal, waiting in it and coming out again, there and back. */
	private static final int CROSSING = 1200;

	private Abroad(Pilot pilot, long seed, BlockPos centre, boolean nether, BlockPos gate, Abroad through) {
		this.pilot = pilot;
		this.seed = seed;
		this.home = centre;
		this.nether = nether;
		this.gate = gate;
		this.through = through;
		var dimension = nether ? Level.NETHER : Level.OVERWORLD;
		if (pilot.terrain.level.dimension() == dimension) {
			Map<BlockPos, String> seen = Atlas.seen(pilot.terrain.level, pilot.terrain.feet());
			right = Atlas.ask(seed, dimension, atlas -> atlas.agrees(seen));
		} else {
			right = CompletableFuture.completedFuture(null);
		}
		asked = Atlas.ask(seed, dimension, atlas -> atlas.survey(centre));
	}

	/** Null where it can't do that: without the seed, in the End, or on the roof of the Nether. */
	static Abroad of(Pilot pilot, Project project, BlockPos centre) {
		Long seed = project.seed(pilot.mc);
		var here = pilot.terrain.level.dimension();
		if (seed == null || here != Level.OVERWORLD && here != Level.NETHER) {
			return null;
		}
		int roof = pilot.terrain.level.getMinY() + pilot.terrain.level.dimensionType().logicalHeight();
		if (here == Level.NETHER && Math.max(centre.getY(), pilot.terrain.feet().getY()) >= roof) {
			// Up there is nothing, and there is bedrock in between.
			return null;
		}
		BlockPos gate = here == Level.OVERWORLD ? project.portal(centre) : null;
		return new Abroad(pilot, seed, centre, here == Level.NETHER, gate, gate == null ? null : new Abroad(pilot, seed, project.beyond(pilot.mc, gate), true, null, null));
	}

	/** Called while it waits for the map. Returns true once there is an answer, whatever it is. */
	boolean looked() {
		if (through != null && !through.looked()) {
			return false;
		}
		if (survey != null || over) {
			return true;
		}
		if (++waited > LONGEST) {
			over = true;
			Pilot.debug("no map after " + waited + " ticks");
			return true;
		}
		if (!asked.isDone() || !right.isDone()) {
			return false;
		}
		try {
			if (Boolean.FALSE.equals(right.join())) {
				over = true;
				pilot.trouble("The seed " + seed + " does not fit this world, so I don't fly anywhere for materials. Tell me the right one with /builder seed <number>.");
				return true;
			}
			survey = asked.join();
		} catch (RuntimeException e) {
			over = true;
			Pilot.debug("no map: " + e);
		}
		return true;
	}

	/** It can go and get things right now, or as soon as the elytra is mended. */
	boolean ready() {
		return looked() && survey != null && (pilot.terrain.flies.getAsBoolean() || mends && pilot.wings.mendable());
	}

	/** Somebody sees to it that a worn elytra is mended before a trip. */
	boolean mends;

	private boolean spent(String item, BlockPos pos) {
		return empty.getOrDefault(item, List.of()).stream().anyMatch(p -> Math.hypot(p.getX() - pos.getX(), p.getZ() - pos.getZ()) < EMPTY);
	}

	/** Nothing more of it is to be had there. */
	void spend(String item, BlockPos pos) {
		empty.computeIfAbsent(item, k -> new ArrayList<>()).add(pos);
		costs = null;
	}

	/** The place that takes the least time for so many of them, the flight from here included. Null when there is none. */
	Spot best(String item, int count, BlockPos from) {
		if (survey == null) {
			return null;
		}
		if (beyond.contains(item)) {
			return through.best(item, count, through.home);
		}
		Spot best = null;
		for (Sources.Source source : Sources.of(item)) {
			if (source.nether() != nether || source.deadly() || source.built() || source.wet() || source.each() < 0.04 || source.tool().equals("silk") && !pilot.bag.hasSilk(Sources.kind(source.block()))) {
				continue;
			}
			for (Atlas.Place place : survey.of(source.place())) {
				if (spent(item, place.pos())) {
					continue;
				}
				double cost = SETTING_OUT + place.distance(from) / SPEED + count * source.effort();
				if (best == null || cost < best.cost) {
					best = new Spot(source, place, cost);
				}
			}
		}
		return best;
	}

	/** Blocks in the air for something from far away, there and home again, or -1 when it is nowhere to be had. */
	double way(String item, BlockPos from) {
		Spot spot = best(item, 64, from);
		return spot == null ? -1 : !beyond.contains(item) ? 2 * spot.place().distance(from)
				: 2 * (spot.place().distance(through.home) + Math.hypot(gate.getX() - from.getX(), gate.getZ() - from.getZ()));
	}

	/** Comes from the Nether, or does so in less time. */
	boolean beyond(String item) {
		return beyond.contains(item);
	}

	/** The nearest river, lake or sea it has not been to. */
	BlockPos water(BlockPos from, Set<BlockPos> been) {
		BlockPos best = null;
		for (String land : new String[] {"river", "ocean", "lukewarm_ocean", "warm_ocean", "cold_ocean", "deep_ocean", "deep_cold_ocean", "deep_lukewarm_ocean", "swamp", "mangrove_swamp"}) {
			for (Atlas.Place place : survey == null ? List.<Atlas.Place>of() : survey.of(land)) {
				if (!been.contains(place.pos()) && (best == null || place.distance(from) < Math.hypot(best.getX() - from.getX(), best.getZ() - from.getZ()))) {
					best = place.pos();
				}
			}
		}
		return best;
	}

	/** The same from somewhere out there, where the way from home no longer counts. */
	Map<String, Double> costs(BlockPos from) {
		Map<String, Double> now = new HashMap<>();
		for (String item : Sources.items()) {
			Spot spot = beyond.contains(item) ? null : best(item, 64, from);
			if (spot != null) {
				now.put(item, spot.cost / 64);
			}
		}
		return now;
	}

	/** Everything it knows a place for, with the ticks one of it costs when a stack is fetched. */
	Map<String, Double> costs() {
		if (costs == null) {
			costs = new HashMap<>();
			beyond.clear();
			for (String item : Sources.items()) {
				Spot spot = best(item, 64, home);
				Spot other = through == null || through.survey == null ? null : through.best(item, 64, through.home);
				double crossing = other == null ? 0 : other.cost + CROSSING + 2 * Math.hypot(gate.getX() - home.getX(), gate.getZ() - home.getZ()) / SPEED;
				if (other != null && (spot == null || crossing < spot.cost)) {
					beyond.add(item);
					costs.put(item, BASE + crossing / 64);
				} else if (spot != null) {
					costs.put(item, BASE + spot.cost / 64);
				}
			}
			Pilot.debug("abroad: places for " + costs.size() + " things");
		}
		return costs;
	}
}