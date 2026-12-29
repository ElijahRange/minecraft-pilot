package schematicpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/** Works out how to get items: from chests, from the land around, by crafting and by smelting. */
final class Supply {
	/** Items a block nearby gives when dug, with the blocks to dig. */
	static final Map<String, List<String>> DIGS = new HashMap<>();
	/** Blocks that only a tool with silk touch gives, with the tool it takes. Empty when any will do. */
	static final Map<String, String> SILK = Map.of("stone", "_pickaxe", "deepslate", "_pickaxe", "packed_ice", "", "blue_ice", "", "ice", "",
			"grass_block", "", "podzol", "", "mycelium", "", "clay", "");
	/** Items that come from ore, with the ore's name. */
	static final Map<String, String> ORES = Map.of("coal", "coal", "raw_iron", "iron", "raw_copper", "copper", "raw_gold", "gold",
			"diamond", "diamond", "emerald", "emerald", "redstone", "redstone", "lapis_lazuli", "lapis", "quartz", "quartz");
	private static final Map<String, Integer> ORE_COST = Map.of("coal", 300, "iron", 500, "copper", 300, "gold", 1500, "diamond", 4000,
			"emerald", 9000, "redstone", 500, "lapis", 1000, "quartz", 200);
	private static final List<String> PLAIN = List.of("sand", "red_sand", "gravel", "andesite", "diorite", "granite", "tuff", "calcite", "sandstone",
			"red_sandstone", "netherrack", "soul_sand", "soul_soil", "blackstone", "basalt", "end_stone", "moss_block", "mud", "dandelion", "poppy",
			"blue_orchid", "allium", "azure_bluet", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip", "oxeye_daisy", "cornflower",
			"lily_of_the_valley", "lilac", "rose_bush", "peony", "sunflower", "pumpkin", "brown_mushroom", "red_mushroom", "cactus", "sugar_cane");
	static final int RADIUS = 48;
	private static final int DOWN = 24;
	private static final int UP = 24;
	private static final int LOG_COST = 40;
	private static final int DIG_COST = 25;
	private static final int CRAFT_COST = 5;
	private static final int SMELT_COST = 220;
	private static final int STRIP_COST = 20;
	/** One in ten gives a flint. */
	private static final int SIFT_COST = 100;
	private static final int SOAK_COST = 25;
	/** For what lies inside the rock, with the way there. */
	private static final double HIDDEN_COST = DIG_COST * 6;
	/** What only shears give, besides leaves. */
	private static final Set<String> SHEARED = Set.of("dead_bush", "fern", "short_grass", "short_dry_grass", "bush", "vine");
	/** What animals give. Those are the player's, so it neither looks for them nor goes round them. All wool belongs here as well. Only the ink of squid it gets by itself. */
	private static final Set<String> ANIMAL = Set.of("leather", "rabbit_hide", "glow_ink_sac", "feather", "egg", "milk_bucket", "honeycomb", "honey_bottle",
			"turtle_scute", "armadillo_scute");
	/** Where to look for things that it cannot get, or that did not grow anywhere near. */
	private static final Map<String, String> PLACES = Map.of(
			"dead_bush", "it grows in deserts, badlands, swamps and old growth taigas, and takes shears",
			"black_dye", "it is made of ink sacs, from the squid in rivers and seas",
			"blaze_rod", "blaze rods come from the blazes in a Nether fortress",
			"ochre_froglight", "a frog makes it out of a small magma cube",
			"verdant_froglight", "a frog makes it out of a small magma cube",
			"pearlescent_froglight", "a frog makes it out of a small magma cube");
	private static final double NO = 1.0e9;
	private static final int WORK_LIMIT = 40000;
	private static final int TRIES = 3;
	private static final int DEPTH = 10;
	private static final int ROOT_DEPTH = 4;
	private static final int REORDERS = 3;
	/** Blocks that are only dug where they lie open. */
	private static final Set<String> OPEN = new HashSet<>(PLAIN);

	static {
		PLAIN.forEach(id -> DIGS.put(id, List.of(id)));
		DIGS.put("cobblestone", List.of("stone"));
		DIGS.put("cobbled_deepslate", List.of("deepslate"));
		DIGS.put("dirt", List.of("dirt", "grass_block"));
		DIGS.put("clay_ball", List.of("clay"));
		OPEN.add("clay");
		DIGS.put("glowstone_dust", List.of("glowstone"));
	}

	/** options holds the item chosen for each place in the grid. */
	record Batch(Recipes.Recipe recipe, List<Item> options, int times) { }

	static final class Plan {
		final Map<Item, Integer> take = new LinkedHashMap<>();
		final Map<Item, Integer> gather = new LinkedHashMap<>();
		final List<Batch> make = new ArrayList<>();
		/** Items asked for that cannot be got, with how many and what is lacking. */
		final Map<Item, Integer> missing = new LinkedHashMap<>();
		final Map<Item, String> why = new HashMap<>();
		private Map<Item, Integer> bag = new HashMap<>();
		private Map<Item, Integer> chests = new HashMap<>();
		/** Those of the missing items of which not even one can be got. */
		final Set<Item> none = new HashSet<>();
		/** Carried already and set aside for the build. */
		private final Map<Item, Integer> kept = new HashMap<>();
		private boolean table;
		private int furnaces;
		private Item lacking;

		boolean done() {
			return take.isEmpty() && gather.isEmpty() && make.isEmpty();
		}

		int lacks() {
			return missing.values().stream().mapToInt(Integer::intValue).sum();
		}

		/** How many of an item must not be burnt, because the build or a later step needs them. */
		int keep(Item item) {
			int most = 0;
			int balance = 0;
			for (Batch batch : make) {
				balance += batch.times() * (int) batch.options().stream().filter(o -> o == item).count();
				most = Math.max(most, balance);
				balance -= batch.recipe().result() == item ? batch.times() * batch.recipe().count() : 0;
			}
			return kept.getOrDefault(item, 0) + most;
		}

		private Plan copy() {
			Plan copy = new Plan();
			copy.set(this);
			return copy;
		}

		private void set(Plan other) {
			replace(take, other.take);
			replace(gather, other.gather);
			make.clear();
			make.addAll(other.make);
			bag = new HashMap<>(other.bag);
			chests = new HashMap<>(other.chests);
			table = other.table;
			furnaces = other.furnaces;
		}

		private static void replace(Map<Item, Integer> map, Map<Item, Integer> with) {
			Map<Item, Integer> copy = new LinkedHashMap<>(with);
			map.clear();
			map.putAll(copy);
		}
	}

	/** What can be dug or chopped around here, with a cost per item in ticks. */
	private final Map<Item, Double> natural = new HashMap<>();
	private final Map<Item, Double> effort = new HashMap<>();
	/** What the player brings. */
	Set<String> never = Set.of();
	private static final String LISTED = "it is on the blacklist, so it is for you to bring";
	/** What only the End has, where this mod never goes. */
	private static final Set<String> END = Set.of("end_stone", "chorus_fruit", "chorus_flower", "shulker_shell", "dragon_egg", "dragon_head", "dragon_breath");
	/** Where to fly for what is not to be had around here, or null. */
	Abroad abroad;
	/** Not in the Overworld, where it could fly off with an elytra and the seed. */
	boolean stays;
	/** What only comes from far away. */
	final Set<Item> distant = new HashSet<>();
	/** What there was around the site when it last looked from down there. Up on the build most of that is out of sight. */
	private Set<Item> around;
	/** What only lies inside the rock around here, so that it has to dig its way there. */
	final Set<Item> hidden = new HashSet<>();
	/** What there is inside the rock or further away, as of the last look around. */
	private final Set<String> further = new HashSet<>();
	private static final List<String> TREES = List.of("oak_log", "birch_log", "spruce_log", "jungle_log", "acacia_log", "dark_oak_log", "cherry_log", "poplar_log", "mangrove_log",
			"pale_oak_log");
	private static final int LOOK_AGAIN = 400;
	private static final int NEAR = 24;
	private int lookedAt = -LOOK_AGAIN;
	private BlockPos lookedFrom = BlockPos.ZERO;
	/** Items that turned out not to be available after all, with the reason. */
	final Map<Item, String> exhausted = new HashMap<>();
	/** Items that could not be made although everything for them was there. */
	private final Set<Item> broken = new HashSet<>();
	/** Things worth saying about an item that cannot be got. */
	final Map<Item, String> notes = new HashMap<>();
	private int work;
	/** No more furnaces than this for one kind of thing, while others are to burn beside it. */
	int ovens = SmeltTask.MAX_FURNACES;
	/** As many as it makes for that. */
	int made = SmeltTask.USUAL;

	/** The same from the ground at the site, where it sees what there is. */
	void settle(Terrain terrain, Bag bag, java.util.function.Predicate<BlockPos> keepOut) {
		around = null;
		scan(terrain, bag, keepOut);
		around = new HashSet<>(natural.keySet());
		around.addAll(exhausted.keySet());
		around.removeAll(distant);
	}

	/** Looks around for logs, soil, stone, flowers and so on. */	void scan(Terrain terrain, Bag bag, java.util.function.Predicate<BlockPos> keepOut) {
		natural.clear();
		BlockPos feet = terrain.feet();
		Set<String> seen = new HashSet<>();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-RADIUS, -DOWN, -RADIUS), feet.offset(RADIUS, UP, RADIUS))) {
			BlockState state = terrain.state(pos);
			if (!state.isAir() && !keepOut.test(pos)) {
				String id = Terrain.id(state);
				// What lies buried is of no use, except rock, which it can tunnel for.
				if (!seen.contains(id) && (!OPEN.contains(id) || exposed(terrain, pos) || wet(terrain, pos))) {
					seen.add(id);
				}
			}
		}
		// Straight down, to see whether there is rock to tunnel in.
		for (BlockPos pos = feet; terrain.level.isInWorldBounds(pos); pos = pos.below()) {
			seen.add(Terrain.id(terrain.state(pos)));
		}
		for (String id : seen) {
			if ((id.endsWith("_log") || id.endsWith("_stem")) && !id.startsWith("stripped_") && !id.endsWith("melon_stem") && !id.endsWith("pumpkin_stem")) {
				natural.put(Rules.item(id), (double) LOG_COST);
			}
		}
		DIGS.forEach((item, blocks) -> {
			if (blocks.stream().anyMatch(seen::contains)) {
				natural.put(Rules.item(item), item.equals("cobbled_deepslate") ? DIG_COST * 2.0 : DIG_COST);
			}
		});
		for (String id : seen) {
			if (sheared(id)) {
				natural.put(Rules.item(id), DIG_COST * 2.0);
			}
		}
		// What is only seen in the open may still not be to be had there, and then it lies inside the rock as well.
		if (terrain.player.tickCount - lookedAt > LOOK_AGAIN || terrain.player.tickCount < lookedAt || !feet.closerThan(lookedFrom, NEAR)) {
			lookedAt = terrain.player.tickCount;
			lookedFrom = feet.immutable();
			further.clear();
			long began = System.nanoTime();
			if (terrain.level.dimension() == Level.OVERWORLD) {
				Veins.KINDS.stream().filter(kind -> Veins.any(terrain, kind, keepOut)).forEach(further::add);
				Veins.PLANTS.stream().filter(kind -> Veins.any(terrain, kind, keepOut)).forEach(further::add);
				TREES.stream().filter(kind -> Veins.any(terrain, kind, p -> keepOut.test(p) || !Veins.grown(terrain, p))).forEach(further::add);
				if (terrain.flies.getAsBoolean()) {
					Veins.OPEN.stream().filter(kind -> !seen.contains(kind) && Veins.any(terrain, kind, keepOut)).forEach(further::add);
				}
			}
			Pilot.debug("further off or in the rock: " + further + ", looked for " + (System.nanoTime() - began) / 1_000_000 + " ms");
		}
		Veins.PLANTS.stream().filter(kind -> !seen.contains(kind) && further.contains(kind)).forEach(kind -> natural.put(Rules.item(kind), HIDDEN_COST));
		Veins.OPEN.stream().filter(kind -> !seen.contains(kind) && further.contains(kind) && terrain.flies.getAsBoolean()).forEach(kind -> natural.put(Rules.item(kind), HIDDEN_COST));
		TREES.stream().filter(kind -> !seen.contains(kind) && further.contains(kind)).forEach(kind -> natural.put(Rules.item(kind), HIDDEN_COST));
		hidden.clear();
		for (String kind : Veins.KINDS) {
			if (!seen.contains(kind) && further.contains(kind)) {
				DIGS.forEach((name, blocks) -> {
					Item item = Rules.item(name);
					if (blocks.contains(kind) && !natural.containsKey(item)) {
						natural.put(item, HIDDEN_COST);
						hidden.add(item);
					}
				});
			}
		}
		SILK.forEach((id, tool) -> {
			if (seen.contains(id) && bag.hasSilk(tool)) {
				natural.put(Rules.item(id), (double) DIG_COST);
			}
		});
		boolean rock = seen.contains("stone") || seen.contains("deepslate");
		boolean overworld = terrain.level.dimension() == Level.OVERWORLD;
		ORES.forEach((item, ore) -> {
			boolean here = ore.equals("quartz") ? seen.contains("nether_quartz_ore") : overworld && rock;
			if (here) {
				natural.put(Rules.item(item), (double) ORE_COST.get(ore));
			}
		});
		distant.clear();
		if (abroad != null && abroad.ready()) {
			abroad.costs().forEach((name, cost) -> {
				Item item = Rules.item(name);
				boolean gone = abroad.usedUp.contains(name);
				if (gone || !natural.containsKey(item) && (around == null || !around.contains(item))) {
					natural.put(item, cost);
					distant.add(item);
					hidden.remove(item);
				}
			});
			distant.removeAll(exhausted.keySet());
		}
		exhausted.keySet().forEach(natural::remove);
		natural.keySet().removeIf(item -> never.contains(Rules.name(item)));
		distant.retainAll(natural.keySet());
	}

	/** Out there, with what things cost from where it is now, and without those that were not to be had. */
	void recost(Map<String, Double> costs, Set<Item> without) {
		distant.forEach(natural::remove);
		distant.removeIf(i -> without.contains(i) || !costs.containsKey(Rules.name(i)));
		distant.forEach(i -> natural.put(i, costs.get(Rules.name(i))));
	}

	static boolean sheared(String id) {
		return id.endsWith("_leaves") || SHEARED.contains(id);
	}

	static boolean ofAnimals(Item item) {
		return Rules.name(item).endsWith("_wool") || ANIMAL.contains(Rules.name(item));
	}

	/** Four cobwebs out of old mines for every block of wool, only because it leaves the sheep alone. String that is there already may be used. */
	private static boolean detours(Item made, Item from) {
		return from == Items.STRING && made != null && Rules.name(made).endsWith("_wool");
	}

	boolean diggable(Item item) {
		return natural.containsKey(item);
	}

	void giveUp(Item item, String reason) {
		exhausted.put(item, reason);
		natural.remove(item);
	}

	/** A plan that does without going for this. */
	Plan without(Item item, java.util.function.Supplier<Plan> plan) {
		Double cost = natural.remove(item);
		try {
			return plan.get();
		} finally {
			if (cost != null) {
				natural.put(item, cost);
			}
		}
	}

	/** Gives it another try if it was given up for this reason. Always true, because either way that reason is out of date. */
	boolean allow(Item item, String reason) {
		exhausted.computeIfPresent(item, (i, why) -> why.contains(reason) ? null : why);
		return true;
	}

	/** Making it did not work, so it should not be planned again. */
	void giveUpMaking(Item item, String reason) {
		giveUp(item, reason);
		broken.add(item);
	}

	/** What could not be had from one place may be to be had from another. Returns whether anything gets another try. */
	boolean retrySome() {
		return exhausted.keySet().removeIf(item -> {
			if (chances.merge(item, 1, Integer::sum) > MAX_CHANCES) {
				return false;
			}
			broken.remove(item);
			return true;
		});
	}

	private static final int MAX_CHANCES = 3;
	private final Map<Item, Integer> chances = new HashMap<>();

	/** Blocks went up since the last tries. */
	void renew() {
		chances.clear();
	}

	/** Gives everything another try. */
	void retryAll() {
		exhausted.clear();
		broken.clear();
		chances.clear();
	}

	/** A bag that was full then may have room now. */
	void retryFull() {
		exhausted.entrySet().removeIf(e -> {
			boolean full = e.getValue().contains("nventory is full");
			if (full) {
				broken.remove(e.getKey());
			}
			return full;
		});
	}

	private List<Recipes.Recipe> recipes(Item item) {
		return broken.contains(item) || never.contains(Rules.name(item)) ? List.of() : Recipes.all().getOrDefault(item, List.of());
	}

	/**
	 * @param wanted what the build needs next
	 * @param bag what the player carries
	 * @param chests what the known chests hold
	 * @param reserve what the whole build is made of, which is not for making other things with
	 */
	Plan plan(Map<Item, Integer> wanted, Map<Item, Integer> bag, Map<Item, Integer> chests, Map<Item, Integer> reserve, boolean table, int furnaces) {
		Map<Item, Integer> lent = new HashMap<>();
		Map<Item, Integer> later = new HashMap<>(reserve);
		Plan best = plan(wanted, bag, chests, later, lent, table, furnaces);
		for (int i = 0; i < DEPTH && lend(best, wanted, bag, later, lent) | release(best, wanted, bag, chests, later); i++) {
			Plan next = plan(wanted, bag, chests, later, lent, table, furnaces);
			if (next.lacks() > best.lacks()) {
				break;
			}
			best = next;
		}
		return best;
	}

	/**
	 * Bricks made for stairs are the same bricks the walls are made of, so they were set aside for the walls as soon as they were in the
	 * bag, and it made more for the stairs, for ever. What a plan makes on the way and is there already may be used, and is made again later.
	 */
	private static boolean lend(Plan plan, Map<Item, Integer> wanted, Map<Item, Integer> bag, Map<Item, Integer> reserve, Map<Item, Integer> lent) {
		Map<Item, Integer> made = new HashMap<>();
		plan.make.forEach(batch -> made.merge(batch.recipe().result(), batch.times() * batch.recipe().count(), Integer::sum));
		boolean more = false;
		for (Map.Entry<Item, Integer> entry : made.entrySet()) {
			Item item = entry.getKey();
			int spare = Math.max(0, bag.getOrDefault(item, 0) - wanted.getOrDefault(item, 0));
			int part = reserve.getOrDefault(item, 0) > 0 ? Math.min(spare, entry.getValue()) : 0;
			if (part > lent.getOrDefault(item, 0)) {
				lent.put(item, part);
				more = true;
			}
		}
		return more;
	}

	/**
	 * The tower has 328 blocks of cobbled deepslate itself. With less than that in stock all of it counted as set aside for those, and it
	 * went mining for the bricks that came first, and once more, as what it brought was set aside as well. Used now, it is mined again later.
	 */
	private static boolean release(Plan plan, Map<Item, Integer> wanted, Map<Item, Integer> bag, Map<Item, Integer> chests, Map<Item, Integer> later) {
		boolean more = false;
		for (Map.Entry<Item, Integer> entry : plan.gather.entrySet()) {
			Item item = entry.getKey();
			int hold = Math.max(0, later.getOrDefault(item, 0) - wanted.getOrDefault(item, 0));
			int there = Math.max(0, bag.getOrDefault(item, 0) + chests.getOrDefault(item, 0) - wanted.getOrDefault(item, 0));
			int held = Math.min(hold, there);
			if (held > 0) {
				later.merge(item, -(hold - held + Math.min(held, entry.getValue())), Integer::sum);
				more = true;
			}
		}
		return more;
	}

	private Plan plan(Map<Item, Integer> wanted, Map<Item, Integer> bag, Map<Item, Integer> chests, Map<Item, Integer> reserve, Map<Item, Integer> lent,
			boolean table, int furnaces) {
		Plan best = attempt(wanted, bag, chests, reserve, lent, table, furnaces);
		for (int i = 0; i < REORDERS && !best.missing.isEmpty(); i++) {
			// Something else may have used up what only these can be made of, so let them go first.
			Map<Item, Integer> order = new LinkedHashMap<>();
			best.missing.keySet().forEach(item -> order.put(item, wanted.get(item)));
			wanted.forEach(order::putIfAbsent);
			Plan next = attempt(order, bag, chests, reserve, lent, table, furnaces);
			if (next.lacks() >= best.lacks()) {
				break;
			}
			best = next;
		}
		return best;
	}

	/**
	 * What is set aside stays in the chests as far as it lies there. Counted off what is carried first, every stack that came out of a chest to be
	 * made into something was set aside as soon as it was in the bag, and it went for the next one, until the bag was full.
	 */
	boolean shelvesFirst;

	private Plan attempt(Map<Item, Integer> wanted, Map<Item, Integer> bag, Map<Item, Integer> chests, Map<Item, Integer> reserve, Map<Item, Integer> lent,
			boolean table, int furnaces) {
		Plan plan = new Plan();
		plan.bag.putAll(bag);
		plan.chests.putAll(chests);
		plan.table = table;
		plan.furnaces = furnaces;

		// Set aside what is carried already, so it is not used up making something else.
		Map<Item, Integer> rest = new LinkedHashMap<>();
		wanted.forEach((item, count) -> {
			int have = Math.min(count, plan.bag.getOrDefault(item, 0));
			plan.bag.merge(item, -have, Integer::sum);
			plan.kept.merge(item, have, Integer::sum);
			if (count > have) {
				int stored = Math.min(count - have, plan.chests.getOrDefault(item, 0));
				if (stored > 0) {
					plan.chests.merge(item, -stored, Integer::sum);
					plan.take.merge(item, stored, Integer::sum);
				}
				if (count > have + stored) {
					rest.put(item, count - have - stored);
				}
			}
		});
		reserve.forEach((item, count) -> {
			int whole = Math.max(0, count - wanted.getOrDefault(item, 0));
			int shelved = shelvesFirst ? Math.min(whole, plan.chests.getOrDefault(item, 0)) : 0;
			if (shelved > 0) {
				plan.chests.merge(item, -shelved, Integer::sum);
			}
			int hold = whole - shelved;
			// Off what is set aside, not off all there is. Or with more in the bag than that, lending changes nothing.
			int carried = Math.max(0, Math.min(hold, plan.bag.getOrDefault(item, 0)) - lent.getOrDefault(item, 0));
			plan.bag.merge(item, -carried, Integer::sum);
			plan.kept.merge(item, carried, Integer::sum);
			plan.chests.computeIfPresent(item, (i, there) -> there - Math.min(hold - carried, there));
		});
		rate(plan.bag, plan.chests);
		rest.forEach((item, count) -> {
			plan.lacking = null;
			work = 0;
			int left = obtain(item, count, plan, new ArrayDeque<>());
			Item lacking = plan.lacking == null ? item : plan.lacking;
			// Not everything for all of them. Some are better than none.
			for (int part = left / 2; part > 0; part = Math.min(part, left)) {
				int still = obtain(item, part, plan, new ArrayDeque<>());
				left -= part - still;
				if (still > 0) {
					part /= 2;
				}
			}
			if (left > 0) {
				plan.missing.put(item, left);
				if (left == count && !plan.take.containsKey(item)) {
					plan.none.add(item);
				}
				plan.why.put(item, reason(item, lacking));
			}
		});
		return plan;
	}

	private String reason(Item item, Item lacking) {
		if (never.contains(Rules.name(item)) || never.contains(Rules.name(lacking))) {
			return never.contains(Rules.name(item)) ? LISTED : Rules.name(lacking) + " is on the blacklist, so it is for you to bring";
		}
		if (Sources.deadly(Rules.name(lacking))) {
			return Rules.name(lacking) + " only grows where the Warden is, and I don't go there";
		}
		if (END.contains(Rules.name(lacking))) {
			return Rules.name(lacking) + " only comes from the End, and I don't go there";
		}
		for (Item one : new Item[] {item, lacking}) {
			String reason = exhausted.getOrDefault(one, notes.get(one));
			if (reason != null) {
				return reason;
			}
		}
		if (ofAnimals(lacking)) {
			return Rules.name(lacking) + " comes from animals, and I leave those to you. Put some into a chest";
		}
		String cause = cause(item, lacking, ROOT_DEPTH, new HashSet<>());
		if (cause != null) {
			return cause;
		}
		if (lacking == item && SILK.containsKey(Rules.name(item)) && recipes(item).isEmpty()) {
			return "it has to be dug with silk touch, from somewhere close by";
		}
		String place = PLACES.get(Rules.name(lacking));
		List<Sources.Source> known = Sources.of(Rules.name(lacking));
		if (place == null && !known.isEmpty()) {
			// Whoever wants to go there needs to know where.
			Sources.Source source = known.stream().filter(s -> !s.tool().equals("silk") && !s.built() && !s.nether()).findFirst().orElse(known.getFirst());
			place = "there is some in " + (source.built() ? "a " : "") + source.place().replace('_', ' ') + (source.nether() ? " in the Nether" : "")
					+ (source.tool().equals("silk") ? ", and it takes Silk Touch" : "") + (source.built() || abroad == null && stays ? "" : abroad == null ? ". With an elytra and /builder seed <number> I fly there"
							: source.nether() && abroad.gate == null ? ". I know of no portal around here. Go past one that is lit, and I go there myself" : "");
		}
		return (lacking == item ? "no way to get it here" : "no way to get " + Rules.name(lacking) + " here") + (place == null ? "" : ", " + place);
	}

	private record Seen(Item item, boolean below) { }

	/** Why something was given up that would have done instead, or that it is made of. "No way to get blue_dye" is no help when the lapis did not fit in the bag. */
	private String cause(Item item, Item lacking, int depth, Set<Seen> seen) {
		boolean below = item == lacking;
		if (depth == 0 || !seen.add(new Seen(item, below))) {
			return null;
		}
		for (Recipes.Recipe recipe : Recipes.all().getOrDefault(item, List.of())) {
			for (Recipes.Ingredient ingredient : recipe.amounts().keySet()) {
				boolean here = below || ingredient.items().contains(lacking);
				for (Item option : ingredient.items()) {
					String reason = here ? exhausted.get(option) : null;
					reason = reason == null ? cause(option, here ? option : lacking, depth - 1, seen) : reason;
					if (reason != null) {
						return reason;
					}
				}
			}
		}
		return null;
	}

	/** Follows the recipes down to something that cannot be got. */
	private Item root(Item item, Plan plan, int depth) {
		if (depth < ROOT_DEPTH && recipes(item).size() > 1 || ofAnimals(item)) {
			// No single thing to blame.
			return item;
		}
		for (Recipes.Recipe recipe : recipes(item)) {
			for (Recipes.Ingredient ingredient : recipe.amounts().keySet()) {
				List<Item> items = ingredient.items();
				if (items.isEmpty() || items.stream().anyMatch(i -> effort.getOrDefault(i, NO) < NO || stock(i, plan) > 0 || unpacks(recipe, i))) {
					continue;
				}
				Item first = items.getFirst();
				return depth == 0 || Rules.name(first).endsWith("_ore") ? item : root(first, plan, depth - 1);
			}
		}
		return item;
	}

	private static int stock(Item item, Plan plan) {
		return plan.bag.getOrDefault(item, 0) + plan.chests.getOrDefault(item, 0);
	}

	/** Works out a cost for every item, so the cheapest way of making something can be tried first. */
	private void rate(Map<Item, Integer> bag, Map<Item, Integer> chests) {
		effort.clear();
		effort.putAll(natural);
		Map<Recipes.Ingredient, List<Item>> options = new HashMap<>();
		for (int pass = 0; pass < 12; pass++) {
			boolean changed = false;
			for (List<Recipes.Recipe> recipes : Recipes.all().values()) {
				for (Recipes.Recipe recipe : recipes) {
					if (broken.contains(recipe.result())) {
						continue;
					}
					double cost = cost(recipe, bag, chests, options);
					if (cost < effort.getOrDefault(recipe.result(), NO) - 0.01) {
						effort.put(recipe.result(), cost);
						changed = true;
					}
				}
			}
			if (!changed) {
				return;
			}
		}
	}

	private double cost(Recipes.Recipe recipe, Map<Item, Integer> bag, Map<Item, Integer> chests, Map<Recipes.Ingredient, List<Item>> options) {
		double total = switch (recipe.kind()) {
			case SMELT -> SMELT_COST;
			case STRIP -> STRIP_COST;
			case SIFT -> SIFT_COST;
			case SOAK -> SOAK_COST;
			case CRAFT -> CRAFT_COST;
		};
		for (Recipes.Ingredient ingredient : recipe.grid()) {
			if (ingredient == null) {
				continue;
			}
			double best = NO;
			for (Item item : options.computeIfAbsent(ingredient, Recipes.Ingredient::items)) {
				boolean stocked = bag.getOrDefault(item, 0) + chests.getOrDefault(item, 0) > 0;
				if (!stocked && unpacks(recipe, item)) {
					continue;
				}
				best = Math.min(best, stocked ? 1 : detours(recipe.result(), item) ? NO : effort.getOrDefault(item, NO));
			}
			total += best;
			if (total >= NO) {
				return NO;
			}
		}
		return total / recipe.count();
	}

	/**
	 * Blocks of nine can be made from an item and taken apart again. Taking apart only helps when the block is
	 * already there, otherwise planning would go round in circles.
	 */
	private static boolean unpacks(Recipes.Recipe recipe, Item from) {
		if (recipe.kind() != Recipes.Kind.CRAFT || recipe.amounts().size() != 1) {
			return false;
		}
		boolean back = false;
		for (Recipes.Recipe other : Recipes.all().getOrDefault(from, List.of())) {
			back |= other.kind() == Recipes.Kind.CRAFT && other.amounts().size() == 1 && other.grid().getFirst() != null
					&& other.grid().getFirst().items().contains(recipe.result());
		}
		return back && !(recipe.grid().size() == 9 && !Rules.name(recipe.result()).endsWith("_ingot")
				|| recipe.grid().size() == 1 && Rules.name(recipe.result()).endsWith("_nugget"));
	}

	/** Adds the steps for getting an item to the plan. Returns how many are still missing. */
	private int obtain(Item item, int count, Plan plan, Deque<Item> path) {
		int have = Math.min(count, plan.bag.getOrDefault(item, 0));
		plan.bag.merge(item, -have, Integer::sum);
		count -= have;
		int stored = Math.min(count, plan.chests.getOrDefault(item, 0));
		if (stored > 0) {
			plan.chests.merge(item, -stored, Integer::sum);
			plan.take.merge(item, stored, Integer::sum);
			count -= stored;
		}
		if (count == 0) {
			return 0;
		}
		if (path.contains(item) || path.size() > DEPTH || ++work > WORK_LIMIT) {
			return count;
		}
		List<Recipes.Recipe> recipes = new ArrayList<>(recipes(item));
		Map<Recipes.Recipe, Double> costs = new HashMap<>();
		Map<Recipes.Ingredient, List<Item>> options = new HashMap<>();
		recipes.forEach(r -> costs.put(r, cost(r, plan.bag, plan.chests, options)));
		recipes.removeIf(r -> costs.get(r) >= NO);
		recipes.sort(Comparator.comparingDouble(costs::get));
		boolean detour = detours(path.peek(), item);
		double dig = detour ? NO : natural.getOrDefault(item, NO);
		if (dig < NO && (recipes.isEmpty() || dig <= costs.get(recipes.getFirst()))) {
			plan.gather.merge(item, count, Integer::sum);
			return 0;
		}
		path.push(item);
		try {
			for (Recipes.Recipe recipe : recipes.subList(0, Math.min(TRIES, recipes.size()))) {
				Plan trial = plan.copy();
				if (make(recipe, count, trial, path)) {
					plan.set(trial);
					return 0;
				}
				if (plan.lacking == null) {
					plan.lacking = trial.lacking;
				}
			}
		} finally {
			path.pop();
		}
		if (dig < NO) {
			plan.gather.merge(item, count, Integer::sum);
			return 0;
		}
		if (plan.lacking == null) {
			plan.lacking = detour ? path.peek() : recipes.isEmpty() ? root(item, plan, ROOT_DEPTH) : item;
		}
		return count;
	}

	private boolean make(Recipes.Recipe recipe, int count, Plan plan, Deque<Item> path) {
		int times = (count + recipe.count() - 1) / recipe.count();
		if (recipe.needsTable() && !plan.table) {
			plan.table = true;
			if (obtain(Items.CRAFTING_TABLE, 1, plan, path) > 0) {
				return false;
			}
		}
		Map<Recipes.Ingredient, Deque<Item>> chosen = new HashMap<>();
		for (Map.Entry<Recipes.Ingredient, Integer> entry : recipe.amounts().entrySet()) {
			int needed = entry.getValue() * times;
			Item option = choose(entry.getKey(), needed, plan, path);
			List<Item> mixture = option != null && stock(option, plan) >= needed ? null : mixture(entry.getKey(), entry.getValue(), times, plan, path);
			if (mixture != null) {
				mixture.forEach(item -> obtain(item, times, plan, path));
				chosen.put(entry.getKey(), new ArrayDeque<>(mixture));
				continue;
			}
			if (option == null || obtain(option, needed, plan, path) > 0) {
				if (plan.lacking == null) {
					plan.lacking = option != null ? option : entry.getKey().items().stream().findFirst().orElse(null);
				}
				return false;
			}
			chosen.put(entry.getKey(), new ArrayDeque<>(java.util.Collections.nCopies(entry.getValue(), option)));
		}
		if (recipe.kind() == Recipes.Kind.SMELT) {
			int wanted = Math.min(SmeltTask.worth(times), made);
			// Those in the bag are counted already.
			int carried = plan.bag.getOrDefault(Items.FURNACE, 0);
			plan.bag.put(Items.FURNACE, 0);
			while (plan.furnaces < wanted) {
				if (obtain(Items.FURNACE, 1, plan, path) > 0) {
					if (plan.furnaces == 0) {
						return false;
					}
					break;
				}
				plan.furnaces++;
			}
			plan.bag.merge(Items.FURNACE, carried, Integer::sum);
			if (!fuel(times, plan, path)) {
				return false;
			}
		}
		plan.make.add(new Batch(recipe, recipe.grid().stream().map(i -> i == null ? null : chosen.get(i).poll()).toList(), times));
		int spare = times * recipe.count() - count;
		if (spare > 0) {
			plan.bag.merge(recipe.result(), spare, Integer::sum);
		}
		return true;
	}

	/** Several kinds that are in stock may do together, such as four oak and four birch planks for a chest. One entry per place in the grid. */
	private List<Item> mixture(Recipes.Ingredient ingredient, int places, int times, Plan plan, Deque<Item> path) {
		List<Item> mixture = new ArrayList<>();
		for (Item item : ingredient.items()) {
			for (int n = path.contains(item) ? 0 : stock(item, plan) / times; n > 0 && mixture.size() < places; n--) {
				mixture.add(item);
			}
		}
		return mixture.size() == places ? mixture : null;
	}

	/** Logs that are to be stripped. They are not set aside as long as there are too few of them, but not for burning either. */
	Set<Item> spared = Set.of();

	/** Coal if there is some, otherwise planks or logs, otherwise whatever is quickest to get. */
	private boolean fuel(int times, Plan plan, Deque<Item> path) {
		Item best = null;
		double bestCost = NO;
		int together = 0;
		for (Map.Entry<String, Double> fuel : SmeltTask.FUELS.entrySet()) {
			Item item = Rules.item(fuel.getKey());
			int needed = SmeltTask.pieces(times, Math.min(plan.furnaces, ovens), fuel.getValue());
			boolean stocked = stock(item, plan) >= needed;
			if (!stocked && fuel.getKey().endsWith("_planks") && spared.contains(Rules.item(fuel.getKey().replace("_planks", "_log")))) {
				continue;
			}
			together += (int) (stock(item, plan) * fuel.getValue());
			double cost = stocked ? 1 : needed * effort.getOrDefault(item, NO);
			if (cost < bestCost && !path.contains(item)) {
				best = item;
				bestCost = cost;
			}
		}
		if (bestCost > 1 && together >= times + plan.furnaces) {
			// A little of this and a little of that.
			double left = times + plan.furnaces;
			for (Map.Entry<String, Double> fuel : SmeltTask.FUELS.entrySet()) {
				Item item = Rules.item(fuel.getKey());
				int use = Math.min(stock(item, plan), (int) Math.ceil(left / fuel.getValue()));
				if (use > 0) {
					obtain(item, use, plan, path);
					left -= use * fuel.getValue();
				}
			}
			return true;
		}
		if (best == null) {
			plan.lacking = Items.COAL;
			return false;
		}
		return obtain(best, SmeltTask.pieces(times, Math.min(plan.furnaces, ovens), SmeltTask.FUELS.get(Rules.name(best))), plan, path) == 0;
	}

	/** Made of something that would do just as well, such as planks from wood when wood is made from logs. */
	private boolean detour(Item item, Recipes.Ingredient ingredient) {
		return recipes(item).stream().anyMatch(r -> r.amounts().keySet().stream().allMatch(i -> ingredient.items().containsAll(i.items())));
	}

	private Item choose(Recipes.Ingredient ingredient, int count, Plan plan, Deque<Item> path) {
		Item best = null;
		double bestCost = Double.MAX_VALUE;
		for (Item item : ingredient.items()) {
			if (path.contains(item)) {
				continue;
			}
			int stock = stock(item, plan);
			if (stock < count && detour(item, ingredient)) {
				continue;
			}
			double cost = stock >= count ? 0 : effort.getOrDefault(item, NO) - Math.min(stock, 1000) * 0.001;
			if (cost < bestCost) {
				best = item;
				bestCost = cost;
			}
		}
		return best;
	}

	/** Roughly how many ticks a plan takes. */
	double time(Plan plan) {
		double ticks = plan.take.isEmpty() ? 0 : 200;
		for (Map.Entry<Item, Integer> entry : plan.gather.entrySet()) {
			ticks += natural.getOrDefault(entry.getKey(), 0.0) * entry.getValue();
		}
		for (Batch batch : plan.make) {
			ticks += switch (batch.recipe.kind()) {
				case SMELT -> 200.0 * batch.times / Math.max(1, plan.furnaces);
				case STRIP -> STRIP_COST * batch.times;
				case SIFT -> SIFT_COST * batch.times;
				case SOAK -> SOAK_COST * batch.times;
				case CRAFT -> 40;
			};
		}
		return ticks;
	}

	/** Under water, but not too deep to dig from the surface or the bank. */
	static boolean wet(Terrain terrain, BlockPos pos) {
		for (int up = 1; up <= (terrain.rides ? 5 : 3); up++) {
			if (terrain.passable(pos.above(up))) {
				return up > 1;
			}
			if (!terrain.water(pos.above(up))) {
				return false;
			}
		}
		return false;
	}

	static boolean exposed(Terrain terrain, BlockPos pos) {
		for (Direction side : Direction.values()) {
			if (terrain.passable(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}
}