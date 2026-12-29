package schematicpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Says what a build would take, without changing anything. */
final class Preview {
	private static final int LINES = 40;
	/** Measured in the test games, walking about included. */
	private static final double PLACE_TICKS = 20;
	/** Several at once. The way up and down makes the difference then: 1 a block for a hut, 4 for a shop, 13 for a tower of 95. */
	private static final double FAST_TICKS = 2;
	private static final double TICKS_PER_MINUTE = 1200;
	private static final int SHOW_TICKS = 600;

	/** Cells looked at in one tick, so a big schematic does not hold up the game. */
	private static final long SLICE_NANOS = 12_000_000;

	private static int showing;
	/** A count that is still going on. */
	private static Preview counting;

	private final Minecraft mc;
	private final Project project;
	private final Litematic file;
	private final List<String> lines = new ArrayList<>();
	private final List<String> notes = new ArrayList<>();
	private final Map<Item, Integer> needs = new LinkedHashMap<>();
	private final Map<String, Integer> impossible = new LinkedHashMap<>();
	private final Map<BlockState, Rules.Cost> costs = new IdentityHashMap<>();
	private Blueprint plan;
	private Pilot pilot;
	/** Where it would fly for what is not to be had here, or null. */
	private Abroad abroad;
	/** Whether it has a place in this world to compare with. */
	private boolean placed;
	private int cursor;
	private int total;
	private int there;
	private int dig;
	private int kept;
	private int unseen;
	private int toPlace;
	private double ticks;
	private boolean water;
	/** Water dries up here, as in the Nether. */
	private final boolean dry;
	private int dried;

	private Preview(Minecraft mc, Project project) {
		this.mc = mc;
		this.project = project;
		dry = BuildTask.driesUp(mc);
		file = project.schematic(mc);
		if (file == null) {
			lines.add(project.file() == null ? "No schematic loaded. Type /builder load <name>." : "Could not read " + project.file() + ".litematic. Load it again to see why.");
			return;
		}
		lines.add((file.name.isBlank() ? project.file() : file.name) + (file.author.isBlank() ? "" : " by " + file.author) + ", " + file.regions.size()
				+ (file.regions.size() == 1 ? " region" : " regions"));
		notes.addAll(file.notes);
		String problem = project.problem(mc);
		if (problem != null) {
			lines.add(problem);
			if (!problem.startsWith("Choose")) {
				return;
			}
		}
		placed = problem == null;
		plan = placed ? project.blueprint(mc) : new Blueprint(file, BlockPos.ZERO,
				net.minecraft.world.level.block.Rotation.values()[project.turns()], Rules.swapper(project.swaps()), project.water());
		lines.add("Size " + plan.sizeX + " x " + plan.sizeY + " x " + plan.sizeZ + " (x, height, z), turned " + project.turns() * 90 + " degrees");
		if (placed) {
			lines.add("From " + plan.corner.toShortString() + " to " + plan.far().toShortString());
		}
		if (plan.leftDry() > 0) {
			notes.add(dryNote(plan));
		}
		if (plan.overlaps > 0) {
			notes.add("Its regions overlap and want different things in " + plan.overlaps + " places. There a block wins over air, and otherwise the later region.");
		}
		if (plan.orphans > 0) {
			notes.add(plan.orphans + " halves of doors, beds, tall plants or pistons are left out, because the other half is not in the schematic.");
		}
		pilot = new Pilot(mc);
		abroad = placed && pilot.wings.ready() ? Abroad.of(pilot, project, plan.corner.offset(plan.sizeX / 2, 0, plan.sizeZ / 2)) : null;
	}

	static String dryNote(Blueprint plan) {
		return "There is water in " + plan.leftDry() + " places of this build. I leave that to you and build the rest dry. /builder water on makes me pour it.";
	}

	/** Everything at once, however long it takes. */
	static List<String> describe(Minecraft mc, Project project) {
		Preview preview = new Preview(mc, project);
		preview.count(Long.MAX_VALUE);
		return preview.result();
	}

	/** Counts a little every tick and says the result in chat when it is done. */
	static void start(Minecraft mc, Project project) {
		counting = new Preview(mc, project);
		if (!proceed()) {
			Pilot.say(mc, "Counting, this is a big one.");
		}
	}

	/** Returns whether the count is over. */
	private static boolean proceed() {
		Preview preview = counting;
		if (!preview.count(SLICE_NANOS) || preview.abroad != null && !preview.abroad.looked()) {
			return false;
		}
		counting = null;
		preview.result().forEach(line -> Pilot.say(preview.mc, line));
		return true;
	}

	/** Returns whether every cell has been looked at. */
	private boolean count(long nanos) {
		long begin = System.nanoTime();
		while (plan != null && cursor < plan.volume()) {
			count(plan.at(cursor));
			if ((++cursor & 255) == 0 && System.nanoTime() - begin > nanos) {
				return false;
			}
		}
		return true;
	}

	private void count(BlockState want) {
		if (want == null) {
			return;
		}
		total += want.isAir() ? 0 : 1;
		if (placed) {
			BlockPos pos = plan.pos(cursor);
			Terrain terrain = pilot.terrain;
			BlockState have = null;
			if (terrain.loaded(pos)) {
				have = terrain.state(pos);
			} else {
				unseen++;
			}
			if (have != null && Rules.same(have, want)) {
				there += want.isAir() ? 0 : 1;
				return;
			}
			if (have != null && !have.isAir() && !(have.getBlock() instanceof LiquidBlock) && Rules.use(have, want) == null
					&& !Rules.partial(have, want) && !Rules.secondary(want)) {
				if (have.hasBlockEntity()) {
					kept++;
					return;
				}
				dig++;
				double hardness = Math.max(0, have.getDestroySpeed(mc.level, pos));
				ticks += 6 + hardness * (pilot.bag.canHarvest(have) ? 30 : 100) / pilot.bag.toolSpeed(have);
			}
		}
		if (want.isAir() || Rules.secondary(want)) {
			return;
		}
		Rules.Cost cost = costs.computeIfAbsent(want, Rules::cost);
		if (cost.impossible() != null) {
			impossible.merge(Terrain.id(want) + " (" + cost.impossible() + ")", 1, Integer::sum);
			return;
		}
		if (dry && cost.items().containsKey(Items.WATER_BUCKET)) {
			dried++;
			if (Rules.water(want)) {
				return;
			}
		}
		toPlace++;
		ticks += (project.fast() ? FAST_TICKS + plan.sizeY / 8.0 : PLACE_TICKS) * Math.max(1, cost.items().size());
		for (Map.Entry<Item, Integer> entry : cost.items().entrySet()) {
			if (entry.getKey() == Items.WATER_BUCKET) {
				water = !dry;
			} else {
				needs.merge(entry.getKey(), entry.getValue(), Integer::sum);
			}
		}
		for (String tool : cost.tools()) {
			if (pilot.bag.count(s -> Rules.isTool(s, tool) && Bag.sound(s)) == 0) {
				needs.put(Rules.tool(tool), 1);
			}
		}
	}

	/** What the file leaves out comes last, because long lists scroll the first lines out of sight. */
	private List<String> result() {
		if (plan != null) {
			if (water) {
				needs.put(Items.WATER_BUCKET, 1);
			}
			lines.add(total + " blocks in all, " + (placed ? there + " already in place, " : "") + toPlace + " to place, " + dig + " to clear first");
			if (kept > 0) {
				lines.add(kept + " chests or similar are in the way. They are left alone, so move them yourself.");
			}
			if (unseen > 0) {
				lines.add(unseen + " positions are too far away to see from here, so these numbers are not complete.");
			}
			materials(lines, pilot, project, plan, needs, ticks, placed, abroad);
			impossible.forEach((name, count) -> lines.add("Cannot be placed: " + count + " " + name));
			if (dried > 0) {
				lines.add("Impossible here: " + dried + " blocks that are or hold water, because it dries up at once.");
			}
		}
		lines.addAll(notes);
		return lines;
	}
	private static void materials(List<String> lines, Pilot pilot, Project project, Blueprint plan, Map<Item, Integer> needs, double ticks, boolean placed, Abroad abroad) {
		if (needs.isEmpty()) {
			return;
		}
		Map<Item, Integer> bag = pilot.bag.counts();
		if (project.boxes()) {
			pilot.bag.packed().forEach((item, count) -> bag.merge(item, count, Integer::sum));
		}
		Map<Item, Integer> chests = new HashMap<>();
		if (project.boxes()) {
			project.crates.values().forEach(c -> c.forEach((item, count) -> chests.merge(item, count, Integer::sum)));
		}
		boolean unopened = project.chests.containsValue(null);
		project.chests.values().forEach(c -> {
			if (c != null) {
				c.forEach((item, count) -> chests.merge(item, count, Integer::sum));
			}
		});
		Supply supply = new Supply();
		supply.abroad = abroad;
		supply.never = project.blacklist();
		supply.scan(pilot.terrain, pilot.bag, p -> placed && plan.inside(p));
		Map<Item, Integer> asked = new LinkedHashMap<>();
		needs.entrySet().stream().sorted(Map.Entry.<Item, Integer>comparingByValue(Comparator.reverseOrder())).forEach(e -> asked.put(e.getKey(), e.getValue()));
		boolean fill = asked.containsKey(Items.WATER_BUCKET) && bag.getOrDefault(Items.WATER_BUCKET, 0) == 0;
		if (fill) {
			asked.remove(Items.WATER_BUCKET);
			asked.put(Items.BUCKET, 1);
		}
		Supply.Plan steps = supply.plan(asked, bag, chests, Map.of(), false, 0);
		lines.add("Materials (needed, carried, in chests):");
		int shown = 0;
		for (Map.Entry<Item, Integer> entry : asked.entrySet()) {
			if (++shown > LINES) {
				lines.add("... and " + (asked.size() - LINES) + " more kinds");
				break;
			}
			Item item = entry.getKey();
			int missing = steps.missing.getOrDefault(item, 0);
			lines.add("  " + Rules.name(item) + ": " + entry.getValue() + ", " + bag.getOrDefault(item, 0) + ", " + chests.getOrDefault(item, 0)
					+ (missing > 0 ? "  - you need to bring " + missing + " (" + steps.why.get(item) + ")" : ""));
		}
		if (unopened) {
			lines.add("Some chests have not been opened yet. /builder chest scan looks inside them.");
		}
		if (!steps.gather.isEmpty()) {
			String near = steps.gather.entrySet().stream().filter(e -> !supply.distant.contains(e.getKey())).map(e -> e.getValue() + " " + Rules.name(e.getKey())).collect(Collectors.joining(", "));
			if (!near.isEmpty()) {
				lines.add("I would gather: " + near);
			}
			for (boolean beyond : new boolean[] {false, true}) {
				String far = steps.gather.entrySet().stream().filter(e -> supply.distant.contains(e.getKey()) && abroad.beyond(Rules.name(e.getKey())) == beyond).map(e -> {
					Abroad.Spot spot = abroad.best(Rules.name(e.getKey()), e.getValue(), plan.corner);
					return e.getValue() + " " + Rules.name(e.getKey()) + (spot == null ? "" : " (" + spot.source().place().replace('_', ' ') + (beyond ? "" : ", " + (int) spot.place().distance(plan.corner) + " blocks away") + ")");
				}).collect(Collectors.joining(", "));
				if (!far.isEmpty()) {
					lines.add(beyond ? "I would go through the portal at " + abroad.gate.toShortString() + " for: " + far : "I would fly for: " + far);
				}
			}
		}
		if (fill && WaterTask.find(pilot, java.util.Set.of()) == null) {
			lines.add("The build has water in it, and there is no water near here to fill a bucket.");
		}
		double minutes = (ticks + supply.time(steps)) / TICKS_PER_MINUTE;
		lines.add("Rough time: " + (minutes < 1.5 ? "about a minute" : minutes < 90 ? "about " + Math.round(minutes) + " minutes"
				: "about " + Math.round(minutes / 60) + " hours") + (steps.missing.isEmpty() ? "" : ", not counting what you need to bring"));
	}

	/** Draws the edges of the build with particles for half a minute. */
	static void show() {
		showing = SHOW_TICKS;
	}

	static void onTick(Minecraft mc) {
		if (counting != null) {
			if (mc.level == null || mc.level != counting.pilot.terrain.level) {
				counting = null;
			} else if (Project.current(mc).schematic(mc) != counting.file || counting.placed && Project.current(mc).placed() != counting.plan) {
				counting = null;
				Pilot.say(mc, "The plan has changed. Type /builder preview again.");
			} else {
				proceed();
			}
		}
		if (showing <= 0 || mc.level == null || mc.player == null) {
			return;
		}
		Project project = Project.current(mc);
		if (--showing % 8 != 0 || project.problem(mc) != null) {
			return;
		}
		Blueprint plan = project.blueprint(mc);
		double[] x = {plan.corner.getX(), plan.far().getX() + 1};
		double[] y = {plan.corner.getY(), plan.far().getY() + 1};
		double[] z = {plan.corner.getZ(), plan.far().getZ() + 1};
		for (int a = 0; a < 2; a++) {
			for (int b = 0; b < 2; b++) {
				line(mc, x[0], y[a], z[b], x[1], y[a], z[b]);
				line(mc, x[a], y[0], z[b], x[a], y[1], z[b]);
				line(mc, x[a], y[b], z[0], x[a], y[b], z[1]);
			}
		}
	}

	private static void line(Minecraft mc, double x1, double y1, double z1, double x2, double y2, double z2) {
		double length = Math.abs(x2 - x1) + Math.abs(y2 - y1) + Math.abs(z2 - z1);
		int points = (int) Math.min(64, Math.max(1, length));
		for (int i = 0; i <= points; i++) {
			double t = (double) i / points;
			mc.level.addAlwaysVisibleParticle(ParticleTypes.END_ROD, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, z1 + (z2 - z1) * t, 0, 0, 0);
		}
	}
}