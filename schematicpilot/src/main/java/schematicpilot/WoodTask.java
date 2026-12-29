package schematicpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Chops whole trees, picks up the logs and replants a sapling when it has one. */
final class WoodTask extends Task {
	private static final int RADIUS = 48;
	private static final int MAX_TREE = 256;
	private static final int DESCEND_LIMIT = 1200;
	/** Longer than this in one place without another log. By hand and in the water one takes up to 300. */
	private static final int STILL_LIMIT = 400;

	private enum Stage { FIND, CHOP, DESCEND, COLLECT, REPLANT }

	/** The log to get, such as oak_log, or null for any. */
	private final String species;
	private final int wanted;
	private final int startCount;
	private final Set<BlockPos> ignored = new HashSet<>();
	private final Set<BlockPos> tree = new HashSet<>();
	private Stage stage = Stage.FIND;
	private BlockPos current;
	private BlockPos base;
	private String sapling;
	private int timer;
	/** The tree as it was found, and how much wood there was then. */
	private final Set<BlockPos> whole = new HashSet<>();
	private int before;
	/** At least one log of it came off, or so it looked from here. */
	private boolean dug;
	private BlockPos anchor;
	private int most;
	private int still;
	/** So many leaves that grew by themselves make a tree. */
	private static final int LEAVES = 4;
	/** How far above the feet a log can be and still be cut from there. */
	private static final int ABOVE = 6;
	/** With fewer blocks to climb on it picks up what lies there first. */
	private static final int CLIMB = 12;
	private static final int COLLECT_NEAR = 6;
	private static final int NO_PLACE = 3;
	private static final int FELL_LIMIT = 100;
	private static final Comparator<BlockPos> LOWEST = Comparator.comparingInt((BlockPos pos) -> pos.getY()).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ);
	/** On the way to where several logs can be cut from at once, the lowest of them, and how often there was no such place. */
	private boolean grouped;
	private BlockPos lowest;
	private int noPlace;
	private int misses;
	private boolean fetching;
	/** How long nothing has come out with several at once. Then it goes on one after the other with this tree. */
	private int idle;
	private boolean slowly;

	WoodTask(Pilot pilot, String species, int wanted) {
		super(pilot);
		this.species = species;
		this.wanted = wanted;
		this.startCount = bag.count(this::right);
		terrain.extraBreakable = tree::contains;
	}

	private static boolean log(ItemStack stack) {
		return stack.is(ItemTags.LOGS);
	}

	private boolean right(ItemStack stack) {
		return species == null ? log(stack) : Bag.id(stack).equals(species);
	}

	private int gained() {
		return bag.count(this::right) - startCount;
	}

	@Override
	String status() {
		return "Wood " + Math.max(0, gained()) + "/" + wanted + (grove == null ? "" : ", on my way to trees at " + grove.toShortString());
	}

	@Override
	void tick() {
		if (stage != Stage.FIND && stands()) {
			giveUp("stood there for " + STILL_LIMIT / 20 + " seconds");
			return;
		}
		switch (stage) {
			case FIND -> find();
			case CHOP -> chop();
			case DESCEND -> descend();
			case COLLECT -> {
				if (++timer > 15 && !collect(s -> log(s) || s.is(ItemTags.SAPLINGS), 10)) {
					stage = Stage.REPLANT;
					timer = 0;
				}
			}
			case REPLANT -> replant();
		}
	}

	private boolean stands() {
		BlockPos feet = terrain.feet();
		// Putting the sapling back has a limit of its own.
		if (anchor == null || stage == Stage.REPLANT || gained() > most || feet.distSqr(anchor) > 9) {
			anchor = feet.immutable();
			most = gained();
			still = 0;
		}
		return ++still > STILL_LIMIT;
	}

	/** Leaves the tree alone for the rest of this start, and writes down what it was doing. */
	private void giveUp(String why) {
		BlockPos target = current != null ? current : tree.isEmpty() ? base : nearest(tree);
		var aim = pilot.mc.hitResult;
		String sees = aim instanceof net.minecraft.world.phys.EntityHitResult hit ? hit.getEntity().getType().toShortString()
				: aim instanceof net.minecraft.world.phys.BlockHitResult hit && hit.getType() != net.minecraft.world.phys.HitResult.Type.MISS
				? Terrain.id(terrain.state(hit.getBlockPos())) + " at " + hit.getBlockPos().toShortString() : "nothing";
		BlockState there = terrain.state(target);
		float speed = there.isAir() ? 0 : there.getDestroyProgress(terrain.player, terrain.level, target);
		String what = "I leave the tree at " + target.toShortString() + " alone: " + why + ". Stage " + stage + ", there is " + Terrain.id(there)
				+ (speed > 0 ? ", which takes " + (int) Math.ceil(1 / speed) + " ticks" : "") + ", I am at " + terrain.feet().toShortString() + (terrain.player.isInWater() ? " in water" : "")
				+ (terrain.player.onGround() ? "" : " off the ground") + ", hold " + Bag.id(terrain.player.getMainHandItem()) + ", look at " + sees
				+ ", got " + (gained() - before) + " logs, " + whole.stream().filter(p -> terrain.state(p).is(BlockTags.LOGS)).count() + " of " + whole.size() + " still stand.";
		Pilot.debug(what);
		Helper.note(pilot.mc, Helper.PROBLEM, what);
		pilot.spurned.addAll(tree);
		if (gained() <= before) {
			pilot.spurned.addAll(whole);
		}
		ignored.addAll(whole);
		tree.clear();
		whole.clear();
		current = null;
		anchor = null;
		walker.cancel();
		stage = Stage.FIND;
	}

	/** Trees further off that it is on its way to, and where it has been. */
	private BlockPos grove;
	private final List<BlockPos> visited = new ArrayList<>();
	private int legs;
	private int astray;
	private static final int THERE = 14;
	private static final double STRETCH = 28;
	private static final int MAX_LEGS = 40;
	private static final int MAX_ASTRAY = 4;
	private static final int MAX_GROVES = 8;
	private static final int WORTH_IT = 48;

	/** Walks to the next trees of the kind it wants. Returns false when there are none as far as the game sees. */
	private boolean seek() {
		if (grove == null) {
			Veins.Patch patch = species == null || visited.size() >= MAX_GROVES ? null : Veins.best(terrain, species, Math.min(WORTH_IT, wanted - gained()),
					p -> !ignored.contains(p) && !pilot.spurned.contains(p) && !terrain.forbidden.test(p) && Veins.grown(terrain, p), visited);
			if (patch == null) {
				return false;
			}
			grove = patch.middle();
			visited.add(grove);
			legs = 0;
			astray = 0;
			Pilot.debug("on to the " + species + " at " + grove.toShortString() + ", from " + terrain.feet().toShortString());
			return true;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && ++astray >= MAX_ASTRAY) {
				Pilot.debug("no way to the " + species + " at " + grove.toShortString() + ", from " + terrain.feet().toShortString());
				grove = null;
			}
			return true;
		}
		double away = Math.sqrt(terrain.feet().distSqr(grove));
		if (away <= THERE + 1 || ++legs > MAX_LEGS) {
			grove = null;
			return true;
		}
		walker.start(PathSearch.outside(PathSearch.closer(grove, Math.max(THERE, away - (astray == 0 ? walker.stretch(grove, STRETCH) : STRETCH / (astray + 1)))), pilot.site), true, Bag::scaffold);
		return true;
	}

	private void find() {
		if (grove != null) {
			seek();
			return;
		}
		if (dug && gained() <= before && whole.stream().anyMatch(p -> terrain.state(p).is(BlockTags.LOGS))) {
			// The server puts them back.
			giveUp("it is done with it and has no log");
		}
		anchor = null;
		if (gained() >= wanted) {
			finish("Done: gathered " + gained() + " logs.");
			return;
		}
		if (bag.full() && !bag.tossJunk(terrain.player.getYRot(), s -> !log(s)) && !bag.tossPlenty(terrain.player.getYRot(), s -> true)) {
			finish("Inventory is full. Gathered " + gained() + " logs.");
			return;
		}
		BlockPos feet = terrain.feet();
		List<BlockPos> logs = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-RADIUS, -12, -RADIUS), feet.offset(RADIUS, 16, RADIUS))) {
			BlockState state = terrain.state(pos);
			if (state.is(BlockTags.LOGS) && (species == null || Terrain.id(state).equals(species)) && !ignored.contains(pos) && !pilot.spurned.contains(pos)
					&& !terrain.forbidden.test(pos)) {
				logs.add(pos.immutable());
			}
		}
		while (!logs.isEmpty()) {
			BlockPos start = nearest(logs);
			Set<BlockPos> found = flood(start);
			boolean fine = isTree(found);
			if (!fine) {
				Pilot.debug("no tree: " + found.size() + " logs at " + start.toShortString() + ", " + (base == null ? "no soil below it" : "on " + Terrain.id(terrain.state(base.below()))));
			}
			if (fine) {
				tree.clear();
				tree.addAll(oneOf(found, start));
				isTree(tree);
				whole.clear();
				whole.addAll(tree);
				before = gained();
				dug = false;
				current = null;
				grouped = false;
				lowest = null;
				noPlace = 0;
				misses = 0;
				fetching = false;
				idle = 0;
				slowly = false;
				Pilot.debug("tree of " + tree.size() + " logs, base " + base + ", " + found.size() + " with those it touches");
				stage = Stage.CHOP;
				return;
			}
			ignored.addAll(found);
			logs.removeAll(found);
		}
		if (!seek()) {
			finish("No more trees within " + RADIUS + " blocks. Gathered " + gained() + " logs.");
		}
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
	 * In a dense forest dozens of trees touch. Cut as one, the first logs lie there for minutes. So every log goes with the trunk
	 * it is closest to, and this returns the tree that start belongs to.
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
			leaves += next.is(BlockTags.LEAVES) ? next.getValue(LeavesBlock.PERSISTENT) ? 0 : 1 : cap(next) ? 1 : 0;
		}
		return leaves;
	}

	/** What the big fungi of the Nether have for leaves. */
	private boolean cap(BlockState state) {
		return terrain.abroad && (state.is(BlockTags.WART_BLOCKS) || Terrain.id(state).equals("shroomlight"));
	}

	/** One of the big fungi, which are cut like trees. */
	static boolean fungus(String item) {
		return item.equals("crimson_stem") || item.equals("warped_stem");
	}

	private boolean rooted(BlockPos log) {
		BlockState under = terrain.state(log.below());
		return !under.is(BlockTags.LOGS) && !under.isAir() && !under.is(BlockTags.LEAVES) && !cap(under)
				&& (terrain.natural(under) || Terrain.id(under).endsWith("mangrove_roots") || Terrain.id(under).equals("pale_moss_block"));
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
			if (partOfBuilding(pos)) {
				return false;
			}
		}
		if (leaves < LEAVES || base == null) {
			return false;
		}
		sapling = baseCount == 1 && Terrain.id(terrain.state(base)).endsWith("_log") ? Terrain.id(terrain.state(base)).replace("_log", "_sapling") : null;
		return true;
	}

	/** Something built touches it. Chests, lamps and the like may well stand beside a wild tree. */
	private boolean partOfBuilding(BlockPos log) {
		for (BlockPos p : BlockPos.betweenClosed(log.offset(-1, -1, -1), log.offset(1, 1, 1))) {
			BlockState state = terrain.state(p);
			if (state.isCollisionShapeFullBlock(terrain.level, p) && !state.hasBlockEntity() && !Terrain.id(state).equals("crafting_table")
					&& !pilot.site.test(p) && DigTask.built(terrain, p)) {
				return true;
			}
		}
		return false;
	}

	private void chop() {
		tree.removeIf(pos -> !terrain.state(pos).is(BlockTags.LOGS));
		if (tree.isEmpty()) {
			dug |= current != null;
			walker.cancel();
			stage = Stage.DESCEND;
			timer = 0;
			return;
		}
		if (current != null) {
			if (hands.dig(current) == Hands.Result.FAILED) {
				drop(current);
			} else if (tree.contains(current)) {
				return;
			} else {
				dug = true;
			}
			current = null;
			return;
		}
		if (walker.far != null && !slowly) {
			fell();
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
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
			BlockPos next = nearest(tree);
			if (!approach(next, PathSearch.reach(terrain, tree), true, s -> Bag.scaffold(s) || log(s))) {
				drop(next);
			}
		}
	}

	/** Cuts all that is in reach at once, and climbs when nothing is left down here. The logs it stands on go last. */
	private void fell() {
		if (fetching) {
			fetching = collect(s -> log(s) || s.is(ItemTags.SAPLINGS), COLLECT_NEAR);
			return;
		}
		if (!pilot.far.takeGone().isEmpty()) {
			dug = true;
			idle = 0;
		}
		List<BlockPos> rest = new ArrayList<>();
		List<BlockPos> near = new ArrayList<>();
		List<BlockPos> hard = new ArrayList<>();
		BlockPos below = null;
		boolean asked = false;
		for (BlockPos pos : tree) {
			if (pilot.far.asked(pos)) {
				asked = true;
			} else if (terrain.holds(pos)) {
				below = below == null || pos.getY() > below.getY() ? pos : below;
			} else {
				rest.add(pos);
				if (pilot.far.sweeps(pos)) {
					near.add(pos);
				} else if (PathSearch.canReach(terrain, pos) && !pilot.far.suits(pos)) {
					hard.add(pos);
				}
			}
		}
		near.sort(LOWEST);
		if (walker.active()) {
			if (walker.tick(near, false) == Hands.Result.FAILED) {
				if (grouped) {
					noPlace++;
				} else if (++misses > 1) {
					ignored.addAll(tree);
					tree.clear();
				}
			}
			return;
		}
		if (!near.isEmpty() || asked) {
			misses = 0;
			if (++idle > (pilot.far.underWay() ? 2 * FELL_LIMIT : FELL_LIMIT)) {
				Pilot.debug("no log has come off for " + idle + " ticks, so one after the other");
				slowly = true;
				return;
			}
			pilot.far.sweep(near);
			return;
		}
		idle = 0;
		current = nearest(hard);
		if (current != null) {
			return;
		}
		if (rest.isEmpty()) {
			current = below;
		} else {
			climb(rest);
		}
	}

	/** Goes where many of the logs that are left can be cut from, or else at least one. */
	private void climb(List<BlockPos> rest) {
		Predicate<ItemStack> blocks = s -> Bag.scaffold(s) || log(s);
		int count = bag.count(blocks);
		if (count < CLIMB && terrain.player.onGround() && !terrain.placed.contains(terrain.feet().below()) && collect(s -> log(s) || s.is(ItemTags.SAPLINGS), COLLECT_NEAR)) {
			fetching = true;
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
		if (!approach(next, PathSearch.within(terrain, rest), true, blocks)) {
			drop(next);
		}
	}

	/** The lowest log, and with it as many as can be cut from one place beside them. count: blocks to climb on. */
	private List<BlockPos> together(List<BlockPos> rest, int count) {
		int highest = terrain.feet().getY() + count + ABOVE;
		List<BlockPos> together = new ArrayList<>();
		BlockPos low = null;
		BlockPos high = null;
		for (BlockPos pos : rest.stream().sorted(LOWEST).toList()) {
			BlockPos a = low == null ? pos : BlockPos.min(low, pos);
			BlockPos b = high == null ? pos : BlockPos.max(high, pos);
			if (low == null || pos.getY() <= highest && fits(b.getX() - a.getX(), b.getY() - a.getY(), b.getZ() - a.getZ())) {
				low = a;
				high = b;
				together.add(pos);
			}
		}
		return together;
	}

	/** Whether there is a place from which a block of logs of this size is in reach: beside it, or with a few branches in the middle of it. */
	private static boolean fits(int x, int y, int z) {
		double away = Math.min(Math.hypot(x + 0.5, z / 2.0), Math.hypot(z + 0.5, x / 2.0));
		if (x + z >= 4) {
			away = Math.min(away, Math.min(Math.hypot(x / 2.0 + 0.5, z / 2.0), Math.hypot(z / 2.0 + 0.5, x / 2.0)));
		}
		double reach = FarDig.PLAN_REACH;
		// The feet are always on a whole block.
		return away < reach && y <= 2 * Math.sqrt(reach * reach - away * away) - 0.6;
	}

	private void drop(BlockPos pos) {
		ignored.add(pos);
		tree.remove(pos);
	}

	/** Takes down the blocks that were placed to climb the tree. */
	private void descend() {
		BlockPos under = terrain.feet().below();
		// Right after a block is gone the player is still falling, which is not the same as being down.
		boolean landed = terrain.player.onGround() || terrain.player.isInWater();
		// On a bridge there is nothing below to get down to, and waiting for it took a minute each time.
		boolean down = terrain.placed.contains(under) && terrain.floor(under) && terrain.floor(under.below());
		if ((!landed || down) && ++timer < DESCEND_LIMIT) {
			if (landed && walker.center(under, 0.25)) {
				hands.dig(under);
			}
			return;
		}
		Pilot.debug("down from the tree at " + terrain.feet());
		stage = Stage.COLLECT;
		timer = 0;
	}

	/** A tree cut from a bridge drops its logs on the other side. */
	@Override
	protected Predicate<ItemStack> bridge() {
		return Bag::scaffold;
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
