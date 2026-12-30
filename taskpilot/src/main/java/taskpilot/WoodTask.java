package taskpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Chops whole trees one at a time, several logs at once, picks up the logs, packs them into the shulker boxes the player
 * carries and replants a sapling when it has one.
 */
final class WoodTask extends Task {
	private static final int RADIUS = 48;
	private static final int MAX_TREE = 256;
	private static final int DESCEND_LIMIT = 1200;
	/** Ticks at the same height after which there is no way further down here. */
	private static final int STUCK_UP = 200;
	private static final int LEAVES = 4;
	private static final int MAX_CLIMBS = 4;
	/** How far around it looks for logs once a tree is down, and before it climbs one. */
	private static final int COLLECT = 12;
	private static final int COLLECT_HEIGHT = 16;
	private static final int COLLECT_NEAR = 6;
	private static final int COLLECT_LOW = 2;
	private static final int COLLECT_SAPLING = 8;
	/** With fewer blocks to climb on, what lies up on the leaves has to wait until it comes down. */
	private static final int CLIMB = 12;
	/** Ticks until the last log has landed. */
	private static final int LANDS = 15;
	/** So many stacks of logs are worth putting a box down for, and at the end of the job. */
	private static final int WORTH_IT = 4;
	private static final int WORTH_IT_LAST = 2;
	/** Ticks until the first logs lie there, when it picks them up while the others are still coming down. */
	private static final int SOON = 1;
	/** How far above the feet a log can be and still be cut from there. */
	private static final int ABOVE = 6;
	/** A fall that doesn't hurt may be as deep as this. */
	private static final int DEEP = 64;
	/** How often it looks for a place to cut many logs from without getting there, before it takes any place it can cut one from. */
	private static final int NO_PLACE = 2;
	/** Nothing cut and no step taken for so long, and it goes on with the attack key. */
	private static final int STILL_LIMIT = 200;
	/** The thickest trunks are two by two. More than that side by side on the ground is a wall, unless it has leaves for that many. */
	private static final int TRUNK = 4;
	private static final int LEAVES_EACH = 2;
	/** What houses are made of besides logs. No carpets, paths and torches: those lie around trees as well. */
	private static final Pattern HOUSE = Pattern.compile("planks|brick|stairs|slab|_wall$|fence|door|glass|wool|concrete|_bed$|ladder|chest$|barrel|crafting_table|furnace|bookshelf|scaffolding");
	private static final Pattern WORKED = Pattern.compile("^stripped_|_wood$|_hyphae$");
	private static final Comparator<BlockPos> LOWEST = Comparator.comparingInt((BlockPos pos) -> pos.getY()).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ);

	private enum Stage { START, FIND, CHOP, DESCEND, COLLECT, REPLANT }

	/** What falls from trees, and what it cuts down to put a box there. No leaves: only somebody who wants them gets those. */
	private static final Set<String> LITTER = Set.of("stick", "shelf_mushroom", "brown_mushroom", "red_mushroom", "azalea", "flowering_azalea", "cocoa_beans",
			"leaf_litter", "wheat_seeds", "short_grass", "fern", "bush", "firefly_bush", "wildflowers", "pink_petals");

	private static final int SAPLING_TRIES = 3;

	private final int wanted;
	/** Another version has begun this. Its count goes on. */
	private boolean resumed;
	private int startCount;
	private int gained;
	/** The most boxes it has had at once. */
	private int boxes;
	private final Set<BlockPos> ignored = new HashSet<>();
	/** Kinds of things the player had with them. Those never get thrown out. */
	private final Set<String> brought = new HashSet<>();
	/** What is left of the tree it is cutting. */
	private final Set<BlockPos> tree = new HashSet<>();
	/** The same with every tree that touches it. Those are not in the way. */
	private final Set<BlockPos> grove = new HashSet<>();
	/** Null when the logs are needed in the bag. */
	private final Packer packer;
	private boolean packed;
	private boolean fetching;
	/** The logs are in the bag, now for something to plant. */
	private boolean planting;
	/** How often it has gone back for the logs it climbed on. */
	private int cleared;
	/** Leaves it is done with, whether they are gone or not. */
	private final Set<BlockPos> shaken = new HashSet<>();
	private BlockPos leaf;
	private int misses;
	/** How often it has gone up for something lying there since the tree came down. */
	private int climbs;
	private double height;
	private int still;
	private Stage stage = Stage.START;
	private BlockPos current;
	private BlockPos base;
	private String sapling;
	/** How often it has gone for one for this tree. */
	private int saplingTries;
	private int timer;
	/** Cuts several logs at once. */
	private final boolean many;
	/** The digger, while it is out of use because nothing moved with it. */
	private Digger benched;
	private Vec3 stillAt = Vec3.ZERO;
	private int unmoved;
	private int slowest;
	/** Something is left to cut from down here, so it doesn't climb yet. */
	private boolean busy;
	/** The lowest log it last looked for a place for, from which many can be cut. */
	private BlockPos lowest;
	private boolean grouped;
	private int noPlace;
	/** Leaves with logs lying on them that the digger is at. */
	private final Set<BlockPos> loose = new HashSet<>();
	/** What it has dug away further down in the column it stands on. */
	private final Set<BlockPos> sunk = new HashSet<>();

	WoodTask(Pilot pilot, int wanted, boolean pack) {
		super(pilot);
		this.wanted = wanted;
		this.thorough = true;
		this.many = pilot.tricks.on(Tricks.Kind.MANY);
		if (many) {
			terrain.digger = new Digger(terrain, bag);
			terrain.digger.ahead = true;
			walker.hold = () -> stage == Stage.CHOP && busy;
		}
		this.packer = !pack ? null : new Packer(pilot, this, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return pos.closerThan(terrain.player.blockPosition(), RADIUS);
			}

			@Override
			public boolean free(BlockPos pos) {
				return !terrain.placed.contains(pos.below()) && !terrain.besideLava(pos) && !terrain.risky(pos);
			}

			@Override
			public float away() {
				return terrain.player.getYRot();
			}
		}, WoodTask::log, "logs");
	}

	@Override
	java.util.function.Predicate<BlockPos> breakable() {
		return pos -> tree.contains(pos) || grove.contains(pos);
	}

	private static boolean log(ItemStack stack) {
		return stack.is(ItemTags.LOGS);
	}

	private int logs() {
		return bag.count(WoodTask::log) + inBoxes();
	}

	private int inBoxes() {
		int inside = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			inside += Packer.box(stack) ? Packer.inside(stack, WoodTask::log) : 0;
		}
		return inside;
	}

	@Override
	Map<String, Object> resumes() {
		if (stage != Stage.FIND || packing() || !grounded()) {
			return null;
		}
		return new HashMap<>(Map.of("job", "wood", "wanted", wanted, "gained", gained(), "own", new HashSet<>(brought), "ignored", new HashSet<>(ignored), "packed", packed));
	}

	@Override
	void takeOver(Map<String, Object> left) {
		resumed = true;
		gained = (Integer) left.get("gained");
		packed = (Boolean) left.get("packed");
		brought.addAll(Task.<String>set(left, "own"));
		ignored.addAll(Task.<BlockPos>set(left, "ignored"));
	}

	private int gained() {
		// While a box stands somewhere, what is in it is missing.
		if (stage != Stage.START && !packing()) {
			int now = bag.count(Packer::box);
			if (now > boxes) {
				// One that lay there since last time. What is in it wasn't cut just now.
				boxes = now;
				startCount = logs() - gained;
			}
			gained = logs() - startCount;
		}
		return gained;
	}

	private boolean packing() {
		return packer != null && packer.busy();
	}

	@Override
	String status() {
		return "Wood " + Math.max(0, gained()) + "/" + wanted + (packing() ? ", packing a shulker box" : "");
	}

	/** Not up on something it put there itself, and not in the air or in water. */
	private boolean grounded() {
		return terrain.player.onGround() && !terrain.placed.contains(terrain.feet().below()) && Terrain.ground(terrain.state(terrain.feet().below()));
	}

	/** Puts the logs into a box when there are enough of them. Returns true while it is busy. */
	private boolean pack(int worth) {
		if (packer == null || !grounded() || !packer.due(worth)) {
			return false;
		}
		walker.cancel();
		packed = true;
		return true;
	}

	/** What it goes to pick up. With a full bag it would only stand on it. */
	private boolean fetches(ItemStack stack) {
		return (log(stack) || packer != null && Packer.box(stack)) && (!bag.full() || bag.stacks(stack));
	}

	/** Returns true while there are logs to fetch. */
	private boolean fetch() {
		collectBelow = bag.count(bridge()) >= CLIMB ? Double.MAX_VALUE : terrain.player.getY() + COLLECT_LOW;
		return !planting && collect(this::fetches, COLLECT, COLLECT_HEIGHT);
	}

	/** Returns true while there is something to fetch. */
	private boolean pickUp() {
		if (fetch()) {
			return true;
		}
		// Only when it has none. They come down with the leaves for minutes, and fetching each one took longer than the trees.
		// Not into the last free slot: there it has to go again to make room for logs, and it went for the same one for minutes.
		planting = sapling != null && bag.freeSlots() > 1 && bag.count(s -> Bag.id(s).equals(sapling)) == 0 && (planting || ++saplingTries <= SAPLING_TRIES);
		return planting && collect(s -> Bag.id(s).equals(sapling), COLLECT_SAPLING, COLLECT_LOW);
	}

	private boolean litter(ItemStack stack) {
		String id = Bag.id(stack);
		return !brought.contains(id) && (LITTER.contains(id) || stack.is(ItemTags.SAPLINGS) || stack.getItem() instanceof BlockItem item && item.getBlock().defaultBlockState().is(BlockTags.SMALL_FLOWERS)
				|| id.equals("apple") && bag.count(Bag::food) > bag.count(s -> Bag.id(s).equals(id)));
	}

	/** Makes room for logs when packing can't. A sapling to plant gets fetched again afterwards. Returns true while it is busy. */
	private boolean tidy() {
		return packer != null && bag.full() && !packer.helps() && bag.throwOut(this::litter, terrain.player.getYRot());
	}

	private void collectNow(int waited) {
		stage = Stage.COLLECT;
		timer = waited;
		planting = false;
	}

	private void descendNow() {
		stage = Stage.DESCEND;
		timer = 0;
		still = 0;
		sunk.clear();
	}

	/** The net below the digger, the same as when mining: it goes on the old way, one block at a time, until something moves again. */
	private void watchDigger() {
		boolean gone = terrain.digger != null && !terrain.digger.takeGone().isEmpty();
		boolean stepped = (terrain.player.onGround() || terrain.player.isInWater()) && terrain.player.position().distanceToSqr(stillAt) > 0.8;
		if (stepped) {
			stillAt = terrain.player.position();
		}
		if (stepped || gone) {
			unmoved = 0;
			slowest = 0;
			if (benched != null) {
				terrain.digger = benched;
				benched = null;
			}
			return;
		}
		if (terrain.digger != null) {
			slowest = Math.max(slowest, Math.max(terrain.digger.takes(), hands.takes()));
		}
		if (++unmoved >= STILL_LIMIT + slowest && terrain.digger != null) {
			Pilot.debug("nothing has moved for " + unmoved + " ticks at " + terrain.feet() + ", " + stage + ", cutting the old way");
			terrain.digger.stop();
			benched = terrain.digger;
			terrain.digger = null;
			busy = false;
			loose.clear();
		}
	}

	@Override
	void tick() {
		watchDigger();
		if (packing()) {
			packer.tick();
			if (!packer.busy() && stage != Stage.START) {
				// There is room now for what was left lying.
				collectNow(LANDS);
			}
			return;
		}
		gained();
		switch (stage) {
			case START -> {
				// A box from last time is no wood of this time.
				if (packer != null && packer.recover()) {
					return;
				}
				startCount = logs() - gained;
				boxes = bag.count(Packer::box);
				for (int i = 0; i < 36 && !resumed; i++) {
					brought.add(Bag.id(terrain.player.getInventory().getItem(i)));
				}
				collectNow(LANDS);
			}
			case FIND -> find();
			case CHOP -> chop();
			case DESCEND -> descend();
			case COLLECT -> {
				if (++timer <= LANDS) {
					if (many && timer > SOON && !tidy() && !shake()) {
						fetch();
					}
				} else if (!tidy() && !shake() && !pickUp()) {
					if (onColumn() && climbs++ < MAX_CLIMBS) {
						// Up here for a log on the leaves. The blocks are needed again.
						descendNow();
					} else if (cleared < 2 && ownLogs()) {
						cleared++;
						stage = Stage.CHOP;
					} else if (!pack(WORTH_IT)) {
						stage = Stage.REPLANT;
						timer = 0;
					}
				}
			}
			case REPLANT -> replant();
		}
	}

	private void find() {
		if (gained() >= wanted) {
			if (!pack(packed ? 1 : WORTH_IT_LAST)) {
				finish("Done: gathered " + gained() + " logs." + (packed ? " " + inBoxes() + " logs are in your shulker boxes." : ""));
			}
			return;
		}
		// The place wasn't right for a box. It will be somewhere else by the next tree.
		if (tidy()) {
			return;
		}
		if (bag.full() && (packer == null || !packer.helps())) {
			Pilot.debug("full, picked up here: " + bag.kinds(s -> !log(s) && !brought.contains(Bag.id(s))));
			finish("Inventory is full" + (packer != null && packer.stuffed() ? ", and so are the shulker boxes" : "") + ". Gathered " + Math.max(0, gained()) + " logs.");
			return;
		}
		BlockPos feet = terrain.feet();
		List<BlockPos> logs = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-RADIUS, -12, -RADIUS), feet.offset(RADIUS, 16, RADIUS))) {
			if (terrain.state(pos).is(BlockTags.LOGS) && !ignored.contains(pos)) {
				logs.add(pos.immutable());
			}
		}
		while (!logs.isEmpty()) {
			BlockPos start = nearest(logs);
			Set<BlockPos> found = flood(start);
			Set<BlockPos> house = built(found);
			if (!house.isEmpty()) {
				ignored.addAll(house);
				logs.removeAll(house);
				found.removeAll(house);
				if (!found.contains(start)) {
					continue;
				}
			}
			if (isTree(found)) {
				grove.clear();
				grove.addAll(found);
				tree.clear();
				tree.addAll(oneOf(found, start));
				isTree(tree);
				current = null;
				fetching = false;
				misses = 0;
				climbs = 0;
				cleared = 0;
				lowest = null;
				noPlace = 0;
				Pilot.debug("tree of " + tree.size() + " logs, base " + base + ", " + found.size() + " with those it touches");
				stage = Stage.CHOP;
				return;
			}
			ignored.addAll(found);
			logs.removeAll(found);
		}
		finish("No more trees within " + RADIUS + " blocks. Gathered " + gained() + " logs.");
	}

	private Set<BlockPos> flood(BlockPos start) {
		Set<BlockPos> found = new HashSet<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();
		found.add(start);
		queue.add(start);
		while (!queue.isEmpty() && found.size() < MAX_TREE) {
			BlockPos pos = queue.poll();
			for (BlockPos next : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
				if (terrain.state(next).is(BlockTags.LOGS) && found.add(next.immutable())) {
					queue.add(next.immutable());
				}
			}
		}
		return found;
	}

	/**
	 * In a dense forest dozens of trees touch. Cut as one, the first logs lie there for minutes and are gone in the end. So
	 * every log goes with the trunk it is closest to, and this returns the tree that start belongs to.
	 */
	private Set<BlockPos> oneOf(Set<BlockPos> logs, BlockPos start) {
		List<Set<BlockPos>> trunks = trunks(logs);
		Map<BlockPos, Set<BlockPos>> owners = share(logs, trunks);
		// A branch that touches a slope or a log that lies there is no trunk.
		trunks.removeIf(trunk -> logs.stream().filter(pos -> owners.get(pos) == trunk).mapToInt(this::leaves).sum() < LEAVES);
		if (trunks.size() < 2) {
			return logs;
		}
		Map<BlockPos, Set<BlockPos>> last = share(logs, trunks);
		Set<BlockPos> one = new HashSet<>();
		for (BlockPos pos : logs) {
			if (last.get(pos) == last.get(start)) {
				one.add(pos);
			}
		}
		return one;
	}

	/** Logs of a building that touches a tree: closer to something that was built than to a trunk. */
	private Set<BlockPos> built(Set<BlockPos> logs) {
		Set<BlockPos> walls = new HashSet<>();
		for (BlockPos pos : logs) {
			if (worked(pos)) {
				walls.add(pos);
			}
		}
		List<Set<BlockPos>> trunks = trunks(logs);
		Map<BlockPos, Set<BlockPos>> owners = share(logs, trunks);
		for (Iterator<Set<BlockPos>> each = trunks.iterator(); each.hasNext();) {
			Set<BlockPos> trunk = each.next();
			if (trunk.size() > TRUNK && logs.stream().filter(pos -> owners.get(pos) == trunk).mapToInt(this::leaves).sum() < LEAVES_EACH * trunk.size()) {
				walls.addAll(trunk);
				each.remove();
			}
		}
		if (walls.isEmpty()) {
			return Set.of();
		}
		trunks.forEach(trunk -> trunk.removeAll(walls));
		trunks.add(walls);
		Map<BlockPos, Set<BlockPos>> last = share(logs, trunks);
		Set<BlockPos> house = new HashSet<>();
		for (BlockPos pos : logs) {
			if (last.get(pos) == walls) {
				house.add(pos);
			}
		}
		Pilot.debug(house.size() + " of " + logs.size() + " logs belong to a building at " + walls.iterator().next());
		return house;
	}

	private boolean worked(BlockPos log) {
		if (terrain.placed.contains(log)) {
			return false;
		}
		if (WORKED.matcher(Terrain.id(terrain.state(log))).find()) {
			return true;
		}
		for (Direction side : Direction.values()) {
			BlockPos next = log.relative(side);
			if (!terrain.placed.contains(next) && HOUSE.matcher(Terrain.id(terrain.state(next))).find()) {
				return true;
			}
		}
		return false;
	}

	/** Logs that stand on the ground, those side by side together. */
	private List<Set<BlockPos>> trunks(Set<BlockPos> logs) {
		List<Set<BlockPos>> trunks = new ArrayList<>();
		Set<BlockPos> rest = new HashSet<>();
		for (BlockPos pos : logs) {
			if (rooted(pos)) {
				rest.add(pos);
			}
		}
		while (!rest.isEmpty()) {
			Set<BlockPos> trunk = new HashSet<>();
			ArrayDeque<BlockPos> queue = new ArrayDeque<>(List.of(rest.iterator().next()));
			while (!queue.isEmpty()) {
				BlockPos pos = queue.poll();
				if (rest.remove(pos)) {
					trunk.add(pos);
					rest.stream().filter(p -> p.distChessboard(pos) <= 1).forEach(queue::add);
				}
			}
			trunks.add(trunk);
		}
		return trunks;
	}

	private static Map<BlockPos, Set<BlockPos>> share(Set<BlockPos> logs, List<Set<BlockPos>> trunks) {
		Map<BlockPos, Set<BlockPos>> owners = new HashMap<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();
		for (Set<BlockPos> trunk : trunks) {
			for (BlockPos pos : trunk) {
				owners.put(pos, trunk);
				queue.add(pos);
			}
		}
		while (!queue.isEmpty()) {
			BlockPos pos = queue.poll();
			for (BlockPos next : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
				if (logs.contains(next) && !owners.containsKey(next)) {
					owners.put(next.immutable(), owners.get(pos));
					queue.add(next.immutable());
				}
			}
		}
		return owners;
	}

	/** Leaves on this log that grew by themselves. */
	private int leaves(BlockPos log) {
		int leaves = 0;
		for (Direction side : Direction.values()) {
			BlockState next = terrain.state(log.relative(side));
			leaves += next.is(BlockTags.LEAVES) && !next.getValue(LeavesBlock.PERSISTENT) ? 1 : 0;
		}
		return leaves;
	}

	private boolean rooted(BlockPos log) {
		BlockState under = terrain.state(log.below());
		return !under.is(BlockTags.LOGS) && !under.isAir() && !under.is(BlockTags.LEAVES) && terrain.natural(under);
	}

	/** Real trees stand on soil and have leaves that grew by themselves, which keeps log cabins safe. */
	private boolean isTree(Set<BlockPos> logs) {
		int leaves = 0;
		base = null;
		int baseCount = 0;
		for (BlockPos pos : logs) {
			leaves += leaves(pos);
			if (rooted(pos)) {
				base = pos;
				baseCount++;
			}
		}
		if (leaves < LEAVES || base == null) {
			return false;
		}
		saplingTries = 0;
		sapling = baseCount == 1 ? Terrain.id(terrain.state(base)).replace("_log", "_sapling") : null;
		return true;
	}

	private void chop() {
		tree.removeIf(pos -> !terrain.state(pos).is(BlockTags.LOGS));
		if (tree.isEmpty() && !walker.stacking()) {
			walker.cancel();
			descendNow();
			return;
		}
		if (fetching) {
			fetching = collect(this::fetches, COLLECT_NEAR, COLLECT_LOW);
			return;
		}
		if (current != null) {
			if (hands.dig(current) == Hands.Result.FAILED) {
				drop(current);
			} else if (tree.contains(current)) {
				return;
			}
			current = null;
			misses = 0;
			return;
		}
		if (terrain.digger != null) {
			fell();
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && ++misses > 1) {
				ignored.addAll(tree);
				tree.clear();
			}
			return;
		}
		List<BlockPos> inReach = new ArrayList<>();
		for (BlockPos pos : tree) {
			if (PathSearch.canReach(terrain, pos)) {
				inReach.add(pos);
			}
		}
		current = nearest(inReach);
		if (current == null) {
			// Before it climbs, because it doesn't come back down until the tree is gone.
			if (grounded() && collect(this::fetches, COLLECT_NEAR, COLLECT_LOW)) {
				fetching = true;
				return;
			}
			BlockPos next = nearest(tree);
			if (!approach(next, PathSearch.reach(terrain, tree), true, s -> Bag.scaffold(s) || log(s))) {
				drop(next);
			}
		}
	}

	private void drop(BlockPos pos) {
		ignored.add(pos);
		tree.remove(pos);
	}

	/** Cuts everything in reach at once, and climbs when nothing is left down here. The logs it stands on go last. */
	private void fell() {
		Digger digger = terrain.digger;
		List<BlockPos> rest = new ArrayList<>();
		List<BlockPos> near = new ArrayList<>();
		List<BlockPos> below = new ArrayList<>();
		List<BlockPos> hard = new ArrayList<>();
		for (BlockPos pos : tree) {
			if (digger.asked(pos)) {
				continue;
			}
			boolean reach = PathSearch.canReach(terrain, pos);
			if (reach && terrain.underfoot(pos)) {
				below.add(pos);
				continue;
			}
			rest.add(pos);
			if (!reach || walker.needs(pos)) {
				continue;
			}
			(digger.can(pos) && digger.reaches(pos) && terrain.mayBreak(pos) ? near : hard).add(pos);
		}
		near.sort(LOWEST);
		busy = !near.isEmpty() || digger.waiting();
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				if (grouped) {
					noPlace++;
				} else if (++misses > 1) {
					ignored.addAll(tree);
					tree.clear();
					return;
				}
			}
			// Stacking blocks up needs the hand, and changing to the axe and back for each log takes longer than all of them together.
			if (!walker.stacks() || busy && terrain.player.onGround() && !walker.stacking()) {
				digger.want(near);
			}
			return;
		}
		if (!near.isEmpty()) {
			misses = 0;
			digger.want(near);
			return;
		}
		current = nearest(hard);
		if (current != null || rest.isEmpty() && below.isEmpty() || digger.underWay()) {
			return;
		}
		if (!rest.isEmpty()) {
			climb(rest);
		} else if (!digger.waiting()) {
			undercut(below);
		}
	}

	/** Goes where many of the logs that are left can be cut from, or else at least one. */
	private void climb(List<BlockPos> rest) {
		Predicate<ItemStack> blocks = s -> Bag.scaffold(s) || log(s);
		int count = bag.count(blocks);
		// They lie there only for a moment, so it needs them now only to climb on.
		if (grounded() && count < CLIMB && collect(this::fetches, COLLECT_NEAR, COLLECT_LOW)) {
			fetching = true;
			busy = false;
			return;
		}
		List<BlockPos> together = together(rest, count);
		BlockPos low = together.getFirst();
		grouped = noPlace < NO_PLACE && !low.equals(lowest);
		if (grouped) {
			lowest = low;
			walker.start(PathSearch.all(terrain, together), true, blocks);
			return;
		}
		BlockPos next = nearest(rest);
		if (!approach(next, PathSearch.reach(terrain, rest), true, blocks)) {
			drop(next);
		}
	}

	/** The lowest log, and with it as many as can be cut from one place beside them. count: blocks to climb on. */
	private List<BlockPos> together(List<BlockPos> rest, int count) {
		int highest = terrain.feet().getY() + count + ABOVE;
		double reach = PathSearch.planned(terrain);
		List<BlockPos> together = new ArrayList<>();
		BlockPos low = null;
		BlockPos high = null;
		for (BlockPos pos : rest.stream().sorted(LOWEST).toList()) {
			BlockPos a = low == null ? pos : BlockPos.min(low, pos);
			BlockPos b = high == null ? pos : BlockPos.max(high, pos);
			if (low == null || pos.getY() <= highest && fits(b.getX() - a.getX(), b.getY() - a.getY(), b.getZ() - a.getZ(), reach)) {
				low = a;
				high = b;
				together.add(pos);
			}
		}
		return together;
	}

	/** Whether there is a place from which a block of logs of this size is in reach: beside it, or with a few branches in the middle of it. */
	private static boolean fits(int x, int y, int z, double reach) {
		double away = Math.min(Math.hypot(x + 0.5, z / 2.0), Math.hypot(z + 0.5, x / 2.0));
		if (x + z >= 4) {
			away = Math.min(away, Math.min(Math.hypot(x / 2.0 + 0.5, z / 2.0), Math.hypot(z / 2.0 + 0.5, x / 2.0)));
		}
		// The feet are always on a whole block.
		return away < reach && y <= 2 * Math.sqrt(reach * reach - away * away) - 0.6;
	}

	/** Only the logs it stands on are left. Not when that would be a fall that hurts. */
	private void undercut(List<BlockPos> below) {
		BlockPos under = terrain.feet().below();
		if (terrain.placed.contains(under) && !below.contains(under)) {
			if (walker.center(under, 0.25)) {
				hands.dig(under);
			}
			return;
		}
		below.sort(LOWEST.reversed());
		BlockPos top = below.getFirst();
		boolean soft = pilot.tricks.on(Tricks.Kind.FALL);
		if (!terrain.groundWithin(top, soft ? DEEP : Terrain.SAFE_DROP)) {
			below.forEach(this::drop);
			return;
		}
		if (!terrain.mayBreak(top) || !terrain.digger.can(top) || !terrain.digger.reaches(top)) {
			current = top;
			return;
		}
		terrain.digger.want(top);
		if (soft) {
			terrain.digger.want(below.stream().filter(pos -> terrain.mayBreak(pos) && terrain.digger.can(pos)).toList());
		}
	}

	/** Many logs come down on the leaves, out of reach from the ground. Digs away what they lie on. Returns true while it is busy. */
	private boolean shake() {
		if (terrain.digger != null) {
			for (BlockPos pos : perches()) {
				shaken.add(pos);
				loose.add(pos);
				// Or they come to rest on the next layer, and so on all the way down.
				for (BlockPos below = pos.below(); terrain.digger.reaches(below); below = below.below()) {
					if (wild(below)) {
						loose.add(below);
					} else if (!terrain.passable(below)) {
						break;
					}
				}
			}
			loose.removeIf(pos -> !terrain.state(pos).is(BlockTags.LEAVES) || !terrain.digger.can(pos) || !terrain.digger.reaches(pos) || terrain.underfoot(pos));
			terrain.digger.want(loose);
			return !loose.isEmpty();
		}
		if (leaf == null) {
			Set<BlockPos> perches = perches();
			if (perches.isEmpty()) {
				return false;
			}
			leaf = perches.iterator().next();
			shaken.add(leaf);
		}
		if (!terrain.state(leaf).is(BlockTags.LEAVES) || hands.dig(leaf) != Hands.Result.BUSY) {
			leaf = null;
		}
		return true;
	}

	/** Leaves that nobody has put there. */
	private boolean wild(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return state.is(BlockTags.LEAVES) && !state.getValue(LeavesBlock.PERSISTENT);
	}

	private Set<BlockPos> perches() {
		Set<BlockPos> perches = new LinkedHashSet<>();
		double reach = terrain.player.blockInteractionRange();
		for (ItemEntity item : terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(reach), e -> e.isAlive() && e.onGround() && log(e.getItem()))) {
			AABB box = item.getBoundingBox();
			for (BlockPos pos : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY - 0.1, box.minZ), BlockPos.containing(box.maxX, box.minY - 0.1, box.maxZ))) {
				if (wild(pos) && !shaken.contains(pos) && !terrain.underfoot(pos) && PathSearch.canReach(terrain, pos)) {
					perches.add(pos.immutable());
				}
			}
		}
		return perches;
	}

	/** On a bridge there is nothing below to get down to, and waiting for it took a minute each time. */
	private boolean onColumn() {
		BlockPos under = terrain.feet().below();
		if (!terrain.placed.contains(under) || !terrain.floor(under)) {
			return false;
		}
		// With several at once the ones further down may be gone before the one it stands on.
		return terrain.floor(under.below()) || sunk.contains(under.below()) && terrain.groundWithin(under, pilot.tricks.on(Tricks.Kind.FALL) ? DEEP : Terrain.SAFE_DROP);
	}

	/** The blocks it has stacked up below this one, as many as it may fall down at once. */
	private List<BlockPos> column(BlockPos under) {
		List<BlockPos> column = new ArrayList<>();
		int most = pilot.tricks.on(Tricks.Kind.FALL) ? ABOVE : Terrain.SAFE_DROP;
		for (BlockPos pos = under.below(); column.size() < most - 1 && terrain.placed.contains(pos) && terrain.floor(pos) && terrain.digger.reaches(pos); pos = pos.below()) {
			column.add(pos);
		}
		return column;
	}

	/** Takes down the blocks that were placed to climb the tree. */
	private void descend() {
		if ((leaf != null || !loose.isEmpty() || terrain.player.onGround()) && shake()) {
			return;
		}
		BlockPos under = terrain.feet().below();
		// Right after a block is gone the player is still falling, which is not the same as being down.
		// With the digger it also counts as standing for one more tick.
		boolean gone = terrain.digger != null && terrain.passable(under) && !terrain.player.isInWater();
		boolean landed = terrain.player.onGround() && !gone || terrain.player.isInWater();
		still = Math.abs(terrain.player.getY() - height) > 0.5 ? 0 : still + 1;
		height = still == 0 ? terrain.player.getY() : height;
		if ((!landed || onColumn()) && ++timer < DESCEND_LIMIT && still < STUCK_UP) {
			if (landed && walker.center(under, 0.25)) {
				hands.dig(under);
				if (terrain.digger != null) {
					List<BlockPos> column = column(under);
					sunk.addAll(column);
					terrain.digger.want(column);
				}
			}
			return;
		}
		Pilot.debug("down from the tree at " + terrain.feet());
		collectNow(0);
	}

	/** Without dirt it climbs on logs. Returns true when some of them are still standing around here. */
	private boolean ownLogs() {
		for (BlockPos pos : terrain.placed) {
			if (pos.closerThan(terrain.player.blockPosition(), COLLECT) && terrain.state(pos).is(BlockTags.LOGS) && !ignored.contains(pos)) {
				tree.add(pos);
			}
		}
		current = null;
		misses = 0;
		return !tree.isEmpty();
	}

	/** A tree cut from a bridge drops its logs on the other side. */
	@Override
	protected Predicate<ItemStack> bridge() {
		// The logs come down again afterwards.
		return bag.count(Bag::scaffold) >= CLIMB ? Bag::scaffold : s -> Bag.scaffold(s) || log(s);
	}

	private void replant() {
		boolean possible = sapling != null && ++timer < 200 && terrain.state(base).canBeReplaced()
				&& bag.count(s -> Bag.id(s).equals(sapling)) > 0;
		if (!possible) {
			walker.cancel();
			stage = Stage.FIND;
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				sapling = null;
			}
			return;
		}
		if (hands.useOn(base.below(), Direction.UP, s -> Bag.id(s).equals(sapling)) == Hands.Result.FAILED) {
			if (!approach(base, PathSearch.see(terrain, base.below(), Direction.UP, true), true, null)) {
				sapling = null;
			}
		}
	}
}
