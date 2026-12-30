package taskpilot;

import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;

/** Clears one chunk, or several one after the other, and brings what it finds to the chests by the bed. */
final class AreaTask extends Task {
	static final int MAX_CHUNKS = 8;
	private static final int BASE_MARGIN = 24;
	private static final int BASE_GROUND = 6;
	private static final int BASE_DOORS = 16;
	/** Above this, deepslate was put there by someone. */
	private static final int DEEPSLATE_TOP = 8;
	/** Ticks of walking for each block when everything in reach goes at once. */
	private static final double WALKING = 0.35;

	final Area area;
	private final boolean loaded;
	private Base base;
	private Supplies supplies;
	private ChunkTask chunk;
	private int rank;
	private int cleared;
	/** Nothing left to dig, only full shulker boxes to empty, or one that still stands up there. */
	private boolean emptying;
	private int unfinished;
	private boolean visiting;
	private boolean bedClaimed;

	/** The chunk the player is standing in. */
	static AreaTask here(Pilot pilot, Integer lowest) {
		BlockPos feet = pilot.terrain.feet();
		return between(pilot, feet.getX(), feet.getZ(), feet.getX(), feet.getZ(), lowest);
	}

	/** Every chunk touched by the rectangle between two corners. */
	static AreaTask between(Pilot pilot, int x1, int z1, int x2, int z2, Integer lowest) {
		int minX = Math.min(x1, x2) >> 4;
		int minZ = Math.min(z1, z2) >> 4;
		int floor = pilot.terrain.level.getMinY();
		return new AreaTask(pilot, new Area(minX << 4, minZ << 4, 16, (Math.max(x1, x2) >> 4) - minX + 1, (Math.max(z1, z2) >> 4) - minZ + 1,
				lowest == null ? floor : Math.max(floor, lowest)));
	}

	/** Starts at the chunk the player is in and goes ahead and to the right of where they look. */
	static AreaTask facing(Pilot pilot, int wide, int deep) {
		BlockPos feet = pilot.terrain.feet();
		Direction ahead = pilot.terrain.player.getDirection();
		Direction right = ahead.getClockWise();
		int dx = ahead.getStepX() * (deep - 1) + right.getStepX() * (wide - 1);
		int dz = ahead.getStepZ() * (deep - 1) + right.getStepZ() * (wide - 1);
		return between(pilot, feet.getX(), feet.getZ(), feet.getX() + 16 * dx, feet.getZ() + 16 * dz, null);
	}

	AreaTask(Pilot pilot, Area area) {
		super(pilot);
		pilot.wings.allow();
		this.area = area;
		terrain.digger = pilot.tricks.on(Tricks.Kind.MANY) ? new Digger(terrain, bag) : null;
		this.loaded = area.countX <= MAX_CHUNKS && area.countZ <= MAX_CHUNKS && area.loaded(terrain);
		if (!loaded) {
			return;
		}
		lookForBase();
		area.arrange(terrain, base == null ? null : base.middle);
		rank = area.done() - 1;
		nextChunk();
		emptying = chunk == null && supplies != null && supplies.leftovers();
	}

	/** What is dug can be seen in the world, so where it lies is enough. A trip to the chests is over soon. */
	@Override
	Map<String, Object> resumes() {
		if (visiting || emptying || chunk == null || chunk.result() != null || !chunk.steady()) {
			return null;
		}
		return new HashMap<>(Map.of("job", "area", "area", new int[] {area.minX, area.minZ, area.size, area.countX, area.countZ, area.bottom}, "bed", bedClaimed));
	}

	static AreaTask again(Pilot pilot, Map<String, Object> left) {
		int[] a = (int[]) left.get("area");
		AreaTask task = new AreaTask(pilot, new Area(a[0], a[1], a[2], a[3], a[4], a[5]));
		task.bedClaimed = (Boolean) left.get("bed");
		return task;
	}

	boolean emptying() {
		return emptying;
	}

	/** There is another chunk after this one. */
	boolean goesOn() {
		return !emptying && (chunk == null || chunk.result() == null || rank + 1 < area.count());
	}

	// ---- The base ----

	private void lookForBase() {
		if (base != null) {
			base.scan();
			return;
		}
		base = Base.find(terrain, area, BASE_MARGIN);
		supplies = base == null ? null : new Supplies(pilot, base, this);
		terrain.doorway = pos -> base != null && PathSearch.flat(pos, base.middle) <= BASE_DOORS;
	}

	/** Null when there is no bed or chest nearby. */
	Supplies supplies() {
		return supplies;
	}

	/** The bed, or null. Looks again when there was none before. */
	BlockPos bed() {
		if (base == null || !base.hasBed()) {
			lookForBase();
		}
		return base != null && base.hasBed() ? base.bed : null;
	}

	/** Whether to go and click the bed, so the player comes back there after dying. */
	boolean claimBed() {
		return !bedClaimed && terrain.level.dimension() == Level.OVERWORLD && bed() != null;
	}

	void bedClaimed() {
		bedClaimed = true;
	}

	/** The game only lets a player respawn at a bed with nothing on top of it and room to stand next to it. */
	private boolean bedBlocked() {
		BlockPos pos = base.bed;
		BlockState state = terrain.state(pos);
		if (!(state.getBlock() instanceof BedBlock)) {
			return false;
		}
		Direction facing = state.getValue(BedBlock.FACING);
		BlockPos head = state.getValue(BedBlock.PART) == BedPart.HEAD ? pos : pos.relative(facing);
		BlockPos foot = head.relative(facing.getOpposite());
		return terrain.state(head.above()).isSuffocating(terrain.level, head.above()) || terrain.state(foot.above()).isSuffocating(terrain.level, foot.above())
				|| BedBlock.findStandUpPosition(terrain.player.getType(), terrain.level, head, facing, terrain.player.getYRot()).isEmpty();
	}

	boolean hasChests() {
		return base != null && !base.chests.isEmpty();
	}

	/** Everything it can carry is full. */
	boolean laden() {
		return chunk != null && chunk.laden();
	}

	/** It carries shulker boxes that it packs what it digs into. */
	boolean hasBoxes() {
		return emptying || chunk != null && chunk.hasBoxes();
	}

	/** Part of the staircase beside the pit. */
	boolean stairs(BlockPos pos) {
		return chunk != null && chunk.keeps(pos);
	}

	/** Uses of the pickaxe that getting out of the pit will take. */
	int reserve() {
		return chunk == null ? 0 : chunk.reserve();
	}

	/** For getting back to lost things: the staircase beside the pit, or null when there is none to look for. */
	Passage passage() {
		return chunk == null ? null : chunk.passage;
	}

	boolean soft() {
		return pilot.tricks.on(Tricks.Kind.FALL);
	}

	/** Ways to get around when going back for lost things, from careful to anything that spares the stairs. */
	Terrain.Rules rescue(int tries) {
		boolean high = atDeep(terrain.feet());
		// From high up in the wall it digs its way down first, before it jumps and gets hurt.
		int drop = pilot.tricks.on(Tricks.Kind.FALL) ? ChunkTask.ANY_DROP : tries == 0 || (high && tries == 2) ? Terrain.SAFE_DROP : ChunkTask.dropFor(terrain.player.getHealth());
		return new Terrain.Rules(p -> false, tries < 2 ? this::keep : pos -> (chunk != null && chunk.onStairs(pos)) || (!inPit(pos) && (high ? house(pos) : keep(pos))),
				p -> true, drop);
	}

	/** Where the way out of a pit should lead. */
	BlockPos exit() {
		return base != null ? base.middle : new BlockPos(area.minX, 64, area.minZ);
	}

	/** Never dug while walking to the base or fetching things: the pit's edges and stairs, and the ground at the base. */
	boolean keep(BlockPos pos) {
		if (inPit(pos) || (chunk != null && chunk.keeps(pos))) {
			return true;
		}
		BlockState state = terrain.state(pos);
		return base != null && base.holds(pos, BASE_GROUND) && !state.is(BlockTags.LOGS) && !state.is(BlockTags.LEAVES);
	}

	// ---- A bed or a base down in the wall of the pit ----

	/** The bed down there that still has to be clicked, or null. Cheap enough to ask all the time. */
	BlockPos deepBed() {
		return !bedClaimed && base != null && base.bedDeep && base.hasBed() && terrain.level.dimension() == Level.OVERWORLD ? base.bed : null;
	}

	/** The first chest of a base down there, or null. */
	BlockPos deepChest() {
		return base != null && base.deep && !base.chests.isEmpty() ? base.chests.getFirst() : null;
	}

	/** At the bed or the chests down there. */
	boolean atDeep(BlockPos pos) {
		return base != null && ((base.deep && Deep.at(pos, base.middle)) || (base.bedDeep && Deep.at(pos, base.bed)));
	}

	/** Part of something that was built, or right beside it. For blocks outside the pit that would otherwise be fair game. */
	boolean house(BlockPos pos) {
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-1, 0, -1), pos.offset(1, 1, 1))) {
			if (built(near)) {
				return true;
			}
		}
		return false;
	}

	private boolean built(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return !state.isAir() && (Terrain.id(state).equals("deepslate") ? dressed(state, pos) : !terrain.natural(state) && !Bag.scaffold(Terrain.id(state)));
	}

	static boolean dressed(BlockState state, BlockPos pos) {
		return pos.getY() > DEEPSLATE_TOP && Terrain.id(state).equals("deepslate");
	}

	List<BlockPos> furniture() {
		List<BlockPos> all = new ArrayList<>();
		if (base != null) {
			all.addAll(base.chests);
			for (BlockPos pos : new BlockPos[] {base.bed, base.table, base.furnace}) {
				if (pos != null) {
					all.add(pos);
				}
			}
		}
		return all;
	}

	/** Too close to something that was built, or to the bed and the chests. For the staircase beside the pit. */
	boolean offLimits(BlockPos pos) {
		for (BlockPos thing : furniture()) {
			int up = pos.getY() - thing.getY();
			if (Math.abs(pos.getX() - thing.getX()) <= 2 && Math.abs(pos.getZ() - thing.getZ()) <= 2 && up >= -3 && up <= 4) {
				return true;
			}
		}
		for (Direction side : Direction.values()) {
			if (manmade(pos.relative(side))) {
				return true;
			}
		}
		return manmade(pos);
	}

	/** Unlike built(), this lets rare kinds of rock pass. */
	private boolean manmade(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return !state.isAir() && (Keepout.built(state) || dressed(state, pos));
	}

	@Override
	boolean keeps(BlockPos pos) {
		return inPit(pos) ? chunk.onStairs(pos) : keep(pos) || house(pos);
	}

	/** In the staircase a hole would only make it leak. It is a good place to heal as it is. */
	@Override
	boolean digsIn() {
		return chunk == null || !chunk.inPassage();
	}

	boolean inPit(BlockPos pos) {
		return chunk != null && chunk.inColumn(pos);
	}

	/** The rules for getting around outside the pit. */
	Terrain.Rules trip() {
		return new Terrain.Rules(p -> false, this::keep, p -> true, Terrain.SAFE_DROP);
	}

	// ---- Before starting ----

	@Override
	String check() {
		String problem = problem();
		if (problem == null && base != null && base.hasBed() && !base.bedDeep && bedBlocked()) {
			return "The bed at " + base.bed.toShortString() + " is blocked, so you couldn't respawn there if something goes wrong. Leave a free spot"
					+ " to stand next to it and nothing on top of it, then start again.";
		}
		return problem;
	}

	@Override
	String warning() {
		BlockPos bed = bed();
		if (bed == null) {
			return "There is no bed next to the area. If I die, I would respawn wherever you last slept, and might not get back to your things.";
		}
		return !base.bedDeep || (!bedBlocked() && Deep.lasts(terrain, area, bed)) ? null : "You may not be able to respawn at the bed at " + bed.toShortString()
				+ " once the chunk next to it is gone. It needs a free spot with a floor beside it, outside the chunk, or two free blocks above it.";
	}

	/** Why there is nothing it could do here, or null. */
	String problem() {
		if (area.countX > MAX_CHUNKS || area.countZ > MAX_CHUNKS) {
			return "That is too big for one go. The most is " + MAX_CHUNKS + " by " + MAX_CHUNKS + " chunks.";
		}
		if (!loaded) {
			return "Part of that area is too far away to see. Go closer, raise your render distance or choose a smaller area.";
		}
		if (emptying) {
			return null;
		}
		if (chunk == null) {
			return alreadyCleared();
		}
		if (bag.pickaxeUses() == 0 && (base == null || base.chests.isEmpty())) {
			return "You need pickaxes in your inventory.";
		}
		return null;
	}

	private String alreadyCleared() {
		return area.count() == 1 ? "This chunk is already cleared." : "These chunks are already cleared.";
	}

	/** What the player is about to agree to. */
	List<String> preview() {
		List<String> lines = new ArrayList<>();
		if (emptying) {
			lines.add(alreadyCleared() + " There are still full shulker boxes. Type "
					+ (area.count() == 1 ? "/pilot chunk start" : String.format("/pilot area %d %d %d %d start", area.minX, area.minZ, area.maxX(), area.maxZ()))
					+ " and I'll empty them into the chests by the bed.");
		}
		if (chunk == null) {
			return lines;
		}
		int blocks = 0;
		int needPickaxe = 0;
		int containers = 0;
		double ticks = 0;
		int top = terrain.level.getMaxY();
		for (BlockPos pos : BlockPos.betweenClosed(area.minX, area.bottom, area.minZ, area.maxX(), top, area.maxZ())) {
			BlockState state = terrain.state(pos);
			if (state.isAir()) {
				continue;
			}
			float hardness = state.getDestroySpeed(terrain.level, pos);
			if (state.hasBlockEntity()) {
				containers++;
			} else if (state.getFluidState().isEmpty() && hardness >= 0) {
				blocks++;
				needPickaxe += state.is(BlockTags.MINEABLE_WITH_PICKAXE) ? 1 : 0;
				double dig = hardness * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state);
				ticks += terrain.digger != null ? Digger.each(dig) + WALKING : pilot.tricks.on(Tricks.Kind.DIG) ? 1 + Math.ceil(0.7 * dig) : 6 + Math.ceil(dig);
			}
		}
		boolean one = area.count() == 1;
		String what = one ? "Chunk" : area.countX + " by " + area.countZ + " chunks,";
		lines.add(String.format("%s x %d to %d, z %d to %d, down to y %d: about %,d blocks.",
				what, area.minX, area.maxX(), area.minZ, area.maxZ(), area.bottom, blocks));
		if (area.done() > 0) {
			lines.add(area.done() + " of these chunks are already cleared.");
		}
		double hours = ticks * 1.15 / 72000;
		lines.add(String.format("Roughly %.1f hours%s with your current tools. Efficiency enchantments make it faster.",
				hours, one ? "" : String.format(" in total, %.1f per chunk,", hours / Math.max(1, area.count() - area.done()))));
		lines.add(String.format("Pickaxe uses needed: about %,d. You have %,d (Unbreaking makes them last longer).", needPickaxe, bag.pickaxeUses()));
		if (Packer.describe(bag, blocks) != null) {
			lines.add(Packer.describe(bag, blocks));
		}
		lines.add(base != null ? base.describe() : "No bed or chest found nearby, so it can't fetch new pickaxes and carries everything.");
		if (Packer.on() && hasChests() && bag.count(s -> Packer.usable(s) || Packer.full(s)) > 0) {
			lines.add(String.format("Whenever my shulker boxes are full I empty them into the chests by the bed. That is at most about %d double chests, and there are %.1f.",
					(blocks / 64 + 53) / 54, base.slots() / 54.0));
		}
		if (chunk.passage != null) {
			lines.add(chunk.passage.describe());
		}
		if (containers > 0) {
			lines.add(containers + " beds, chests, spawners or similar blocks are in there. They will be left alone and not used.");
		}
		lines.add("Everything else in there goes, including anything built there. Type "
				+ (one ? "/pilot chunk start" : String.format("/pilot area %d %d %d %d start", area.minX, area.minZ, area.maxX(), area.maxZ()))
				+ " to begin. The same command carries on after a stop.");
		return lines;
	}

	// ---- Working ----

	@Override
	String status() {
		if (visiting) {
			return supplies.status();
		}
		return chunk == null ? "Finished" : area.count() == 1 ? "Chunk: " + chunk.status()
				: "Chunk " + (rank + 1) + " of " + area.count() + ": " + chunk.status();
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	void asleep() {
		if (chunk != null) {
			chunk.asleep();
		}
	}

	@Override
	void awake() {
		if (chunk != null) {
			chunk.awake();
		}
	}

	@Override
	void tick() {
		if (emptying && !visiting) {
			visiting = true;
			terrain.use(trip());
		}
		if (visiting) {
			if (supplies.tick()) {
				visiting = false;
				if (emptying) {
					finish(alreadyCleared() + (supplies.emptied() ? " I emptied the shulker boxes." : supplies.rest()));
					return;
				}
				if (supplies.stuck() && rank + 1 < area.count()) {
					finish(chunk.result() + " " + Supplies.fullText());
					return;
				}
				advance();
			}
			return;
		}
		chunk.tick();
		if (chunk.result() == null) {
			return;
		}
		if (chunk.outcome() == ChunkTask.Outcome.STOPPED) {
			finish(chunk.result());
			return;
		}
		cleared += chunk.outcome() == ChunkTask.Outcome.CLEARED ? 1 : 0;
		unfinished += chunk.outcome() == ChunkTask.Outcome.BLOCKED ? 1 : 0;
		if (supplies != null && supplies.carriesTreasure() && !chunk.downInPit()) {
			visiting = true;
			terrain.use(trip());
			return;
		}
		advance();
	}

	private void advance() {
		String last = chunk.result();
		nextChunk();
		if (chunk != null) {
			pilot.say(last + " Going on with chunk " + (rank + 1) + " of " + area.count() + ".");
		} else if (area.count() == 1) {
			finish(last + rest());
		} else {
			int left = left();
			finish("Done: " + cleared + (cleared == 1 ? " chunk" : " chunks") + " cleared"
					+ (unfinished > 0 ? ", " + unfinished + " could not be finished" : "")
					+ (left > 0 ? String.format(". %,d blocks are left that I couldn't reach or that hold back water or lava.", left) : ".") + rest());
		}
	}

	private String rest() {
		return supplies == null ? "" : supplies.rest();
	}

	/** Counted at the very end, because each chunk also clears up what had to stay along the border before. */
	private int left() {
		int left = 0;
		for (BlockPos pos : BlockPos.betweenClosed(area.minX, area.bottom, area.minZ, area.maxX(), terrain.level.getMaxY(), area.maxZ())) {
			BlockState state = terrain.state(pos);
			left += !state.isAir() && !state.hasBlockEntity() && state.getDestroySpeed(terrain.level, pos) >= 0 ? 1 : 0;
		}
		return left;
	}

	private void nextChunk() {
		chunk = null;
		while (++rank < area.count()) {
			ChunkTask next = new ChunkTask(this, rank);
			if (next.total() > 0) {
				chunk = next;
				return;
			}
		}
	}
}
