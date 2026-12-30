package taskpilot;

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
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.fish.AbstractFish;
import net.minecraft.world.entity.animal.squid.Squid;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Digs out one chunk of an area from the top down. Water and lava inside are filled in first and then dug out like
 * everything else. Edge blocks holding back water or lava outside the area are left standing.
 */
final class ChunkTask extends Task {
	/** How many layers the side towards a finished pit stays behind, so nothing gets knocked over the edge. */
	private static final int RAILING = 3;
	/** Reaches this far into finished chunks, for blocks that had to hold back water on this side. */
	private static final int OVERLAP = 2;
	private static final int ROOM_FOR_TRIP = 12;
	private static final int JOB_LIMIT = 700;
	private static final int CLAIM_TICKS = 60;
	/** Started no deeper in the pit than this, going up to the bed first is worth it. */
	private static final int SHALLOW = 10;
	private static final int GET_UP_AGAIN = 10;
	/** How far below the highest ground trees are still cut before anything else. */
	private static final int TREE_DEPTH = 32;
	/** Further below the way in than this, the player is in a cave and not just outside the pit. */
	private static final int CAVE_DEPTH = 5;
	/** Taking away the same block more often than this means that it keeps putting it back to get around. */
	private static final int TIMES_REMOVED = 3;
	/** Only drops far enough to be left with this much health. */
	private static final int HEALTH_AFTER_DROP = 10;
	private static final int MAX_DROP = 13;
	/** The same when falling doesn't hurt. Deeper than any pit. */
	static final int ANY_DROP = 400;
	private static final int MISSES_IN_A_ROW = 3;
	/** Blocks to have before starting on a gap in the stairs, so it doesn't run back and forth for every step. */
	private static final int MEND_BLOCKS = 120;
	/** With nothing to eat and no more health than this, it stops while there is still some left. */
	private static final float STARVED = 10;
	private static final int FETCH_RADIUS = 8;
	/** Rows are for a good part of a layer. For a few blocks here and there it goes to the closest. */
	private static final int ENOUGH_FOR_ROWS = 48;
	/** After so many ticks along a row it looks at everything else again. */
	private static final int LOOK_AROUND = 40;
	/** So many blocks in reach keep it digging while it packs, with a fast tool and with a slow one. */
	private static final int PACK_BESIDE = 80;
	private static final int PACK_BESIDE_SLOW = 24;
	private static final int FULL_LIMIT = 25;
	private static final int LIQUIDS_AT_ONCE = 40;
	private static final int LIQUID_WALKS = 4;
	private static final int LOOK_BACK = 3;
	private static final int NO_WAVE = Integer.MIN_VALUE;
	/** From the floor of the lowest one, all of these are as good in reach as one. */
	private static final int LAYERS = 3;
	/** Blocks over a cave can be dug from firm ground this far away, without ever stepping on them. */
	private static final int FROM_AFAR = 3;
	/** The whole floor from any corner of it. Bedrock is uneven, so up to a few blocks above the bottom, but not all the way up the stairs. */
	private static final double SWEEP_RADIUS = 17;
	private static final int SWEEP_HEIGHT = 6;
	/** The highest place above the bottom where it stacks blocks to get out of a hole. */
	private static final int BEDROCK = 3;
	private static final int SWEEP_LIMIT = 600;
	private static final int LAND_LIMIT = 100;
	/** Nothing dug and no step taken for this long means that it is stuck in something. */
	private static final int STILL_LIMIT = 200;
	/** How near to go for plugging without aiming: so that a good part of a lake is in reach, or if need be only the edge of it. */
	private static final double AMONG_LIQUID = 3.4;
	private static final double BESIDE_LIQUID = 4.8;
	/** Right beside it. From any further away the edge of the hole hides it. */
	private static final double AT_SWIMMER = 1.8;
	private static final int HUNT_LIMIT = 400;
	private static final int LOST_SIGHT = 10;
	/** When a deep fall hurts, the staircase follows the floor in stages this far apart, or a way back down would be missing. */
	private static final int EXTEND_EVERY = 10;
	/** Pickaxe uses on top of what digging the way up takes. */
	private static final int SPARE_USES = 20;
	/** Blocks it stacked up belong together when they are no further apart than this. */
	private static final int SAME_STACK = 2;
	private static final int UNKNOWN = Integer.MAX_VALUE;
	/** A bed no further up in the wall of the pit than this is worth climbing to at the start. */
	private static final int CLIMB_TO_BED = 24;
	private static final int CLIMB_TO_CHESTS = 128;
	/** Only a chunk this close to a bed or a chest down there has a way to it. */
	private static final int NEXT_TO = 8;

	/** BLOCKED: this chunk can't be finished, but another one might. STOPPED: there is no point in going on. */
	enum Outcome { CLEARED, BLOCKED, STOPPED }

	/** TO_STAIRS and REMOVE_STAIRS are for stairs inside the pit, UP and EXTEND for the staircase beside it, TO_BASE for chests down in the wall. */
	private enum Stage { CLEAR, DESCEND, TO_STAIRS, UP, EXTEND, TO_BASE, SUPPLY, TO_BED, CLAIM, BACK, REMOVE_STAIRS, LEAVE }

	/** Digging, and not on a way to somewhere or at a box. */
	boolean steady() {
		return stage == Stage.CLEAR && !packer.busy();
	}

	private enum Kind { FILL, STEP, MEND, DIG }

	/**
	 * Ways down when there is no ordinary route, in this order: any route that costs at most some health, a stack of sand
	 * or gravel, then right through the stairs, then through the ground beside the pit, and last the same with jumps that hurt.
	 */
	private enum Way { ROUTE, POUR, STEPS, AROUND, JUMP }

	private record Job(Kind kind, BlockPos pos) { }

	private final AreaTask home;
	private final Area area;
	private final int rank;
	private final Trek trek;
	private final int minX;
	private final int minZ;
	private final int maxX;
	private final int maxZ;
	private final int bottom;
	private final int top;
	/** Left standing inside the pit by an older version, or null. */
	final Stairs stairs;
	/** The way out through the rock beside the pit. Null while there are still stairs inside. */
	final Passage passage;
	/** What it goes up for. */
	private Stage then;
	/** Goes back down by the staircase and not over the edge. */
	private boolean byPassage;
	/** The layer from which on the staircase has to follow. */
	private int extendAt = UNKNOWN;
	private int reserve;
	private int reserveAt = UNKNOWN;
	/** Blocks that hold up steps it built from below. They stay as long as the stairs do. */
	private final Set<BlockPos> struts = new HashSet<>();
	private Outcome outcome;
	private int left;
	private final Set<BlockPos> skipped = new HashSet<>();
	private final Set<BlockPos> standOn = new HashSet<>();
	/** Water and lava that can't be plugged from anywhere yet. Tried again as digging opens up new angles. */
	private final Set<BlockPos> unfillable = new HashSet<>();
	private List<BlockPos> liquidsAhead = List.of();
	private int liquidWalks;
	private int huntTicks;
	private boolean hunting;
	private boolean keepDry;
	private int minedAtRetry;
	private final List<BlockPos> logs = new ArrayList<>();
	private final int groundTop;
	/** Leaves are left until their trees have been down for a while, because most of them disappear by themselves. */
	private boolean leavesDue;
	private Stage stage = Stage.CLEAR;
	private Job job;
	private int jobTicks;
	private int layer;
	private int total;
	private int mined;
	private boolean secondPass;
	private boolean landed;
	private int landTicks;
	private boolean collecting;
	private boolean sweeping;
	/** Taking down what it stacked up to climb out. */
	private boolean stripping;
	/** Whether it has been sent down to the floor for that, and whether it is on its way. */
	private boolean sentDown;
	private boolean goingDown;
	private int swept;
	private BlockPos last;
	private int missesInARow;
	private Descent descent;
	private Way way = Way.ROUTE;
	/** Where it ends up when a layer hangs in the air with nothing firm to go back to. */
	private BlockPos lastSpot;
	private int descentFrom = Integer.MAX_VALUE;
	private int minedAtDescent;
	private BlockPos removing;
	private final Map<BlockPos, Integer> removed = new HashMap<>();
	private boolean triedLeaving;
	/** The layer it was in when a gap in the stairs could not be closed. */
	private int mendFailedAt = Integer.MAX_VALUE;
	private boolean mending;
	private final Pillar pillar;
	private final Packer packer;
	/** Going down on the pillar it stands on, because there is no other way from there. */
	private boolean riding;
	private BlockPos rodeTo;
	private int bedTicks;
	private int asleepTicks;
	private boolean begun;
	private boolean begunDown;
	/** On the first walk to the bed, while the player is probably still watching. */
	private boolean starting;
	private final Wave waves;
	/** The layer that goes as fast as it can all around, whatever it is walking to, or NO_WAVE. */
	private int wave = NO_WAVE;
	private List<BlockPos> together = List.of();
	/** The lowest of the layers that go together, down to the layer itself when there is only one. */
	private int deep = Integer.MAX_VALUE;
	private boolean several;
	/** Everything from the layers before lies on the floor now, so it looks all over the pit for something rare. */
	private boolean gathering;
	/** Where it goes along through these layers, or null where it takes whatever is closest. */
	private Rows rows;
	private int rounds;
	/** Whether its job is the next one along a row, where it is going for that, and for how long it hasn't looked at anything else. */
	private boolean inRow;
	private BlockPos rowSpot;
	private PathSearch.Goal rowGoal;
	private int rowTicks;
	/** Since when there has been no free slot. */
	private long fullSince = Long.MAX_VALUE;
	/** Everything that may go in this tick, in reach or not. */
	private List<BlockPos> dueNow = List.of();
	private boolean overCave;
	private String apart = "";
	/** There is no way to the best spot for this one, so it goes wherever it can see it from. */
	private BlockPos noSpot;
	/** On the way back from a cave beside the pit. The way over the surface would be much longer, if there is one at all. */
	private boolean fromCave;
	private Vec3 stillAt = Vec3.ZERO;
	private int still;
	/** Ticks the slowest block takes that was begun in that time. */
	private int slowest;
	/** Digging several at once, while it goes without because nothing was moving any more. */
	private Digger benched;
	/** On the way between the pit and a bed or chests down in its wall, without climbing out. */
	private boolean direct;
	private boolean triedBed;
	private boolean saidNoWay;
	private boolean saidNoBed;
	/** The chests down there can't be reached over the surface. */
	private boolean onlyDirect;
	/** The floor of the pit when it last left the bed or the chests down there. */
	private int floorLeft = Integer.MAX_VALUE;

	ChunkTask(AreaTask home, int rank) {
		super(home.pilot);
		this.home = home;
		this.area = home.area;
		this.rank = rank;
		this.trek = new Trek(terrain, walker);
		this.pillar = new Pillar(pilot);
		this.packer = new Packer(pilot, this, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return inColumn(pos);
			}

			@Override
			public boolean free(BlockPos pos) {
				return inColumn(pos) && !onStairs(pos.below());
			}

			@Override
			public float away() {
				return farCorner();
			}

			@Override
			public boolean hauls() {
				return hauling();
			}
		}, false);
		this.waves = new Wave(terrain, walker);
		Area.Tile tile = area.tile(rank);
		this.minX = area.minX + tile.x() * area.size;
		this.minZ = area.minZ + tile.z() * area.size;
		this.maxX = minX + area.size - 1;
		this.maxZ = minZ + area.size - 1;
		this.bottom = area.bottom;
		this.top = highest();
		this.layer = top;
		// The outermost columns towards chunks that come later are not dug yet.
		this.stairs = Stairs.plan(terrain, minX + later(-1, 0), minZ + later(0, -1), maxX - later(1, 0), maxZ - later(0, 1),
				bottom, home.exit(), this::inColumn);
		this.passage = stairs == null ? new Passage(pilot, home, this, rank) : null;
		findStruts();
		terrain.use(workRules());
		int ground = bottom;
		int found = 0;
		Set<BlockPos> wood = new HashSet<>();
		for (BlockPos pos : blocks()) {
			if (!inColumn(pos)) {
				continue;
			}
			BlockState state = terrain.state(pos);
			if (state.is(BlockTags.LOGS)) {
				wood.add(pos.immutable());
			} else if (!state.is(BlockTags.LEAVES) && terrain.floor(pos)) {
				ground = Math.max(ground, pos.getY());
			}
			found += counts(pos, state, false) ? 1 : 0;
		}
		this.groundTop = ground;
		this.total = found;
		addTrees(wood);
	}

	/**
	 * Trees go first, but only ones near the surface: logs that hang together and have leaves on them. The log pillars in
	 * mineshafts go with the layer they are in. Going down for those first leaves a long climb back up.
	 */
	private void addTrees(Set<BlockPos> wood) {
		while (!wood.isEmpty()) {
			List<BlockPos> tree = new ArrayList<>();
			ArrayDeque<BlockPos> next = new ArrayDeque<>();
			BlockPos first = wood.iterator().next();
			wood.remove(first);
			next.add(first);
			boolean leaves = false;
			int lowest = first.getY();
			while (!next.isEmpty()) {
				BlockPos log = next.poll();
				tree.add(log);
				lowest = Math.min(lowest, log.getY());
				for (BlockPos beside : BlockPos.betweenClosed(log.offset(-1, -1, -1), log.offset(1, 1, 1))) {
					if (wood.remove(beside)) {
						next.add(beside.immutable());
					} else if (!leaves) {
						BlockState state = terrain.state(beside);
						leaves = state.is(BlockTags.LEAVES) && terrain.natural(state);
					}
				}
			}
			if (leaves && lowest > groundTop - TREE_DEPTH) {
				logs.addAll(tree);
			}
		}
	}

	private int later(int dx, int dz) {
		return area.laterNeighbour(rank, dx, dz) ? 1 : 0;
	}

	private Terrain.Rules workRules() {
		return new Terrain.Rules(this::inside, pos -> !inside(pos) || (stage != Stage.REMOVE_STAIRS && onStairs(pos)), this::nearRegion, Terrain.SAFE_DROP);
	}

	/** For when it can't get down any other way. The stairs don't lead down then either, and can be built up again from below. */
	private Terrain.Rules throughStairs() {
		return new Terrain.Rules(this::inside, pos -> !inside(pos), this::nearRegion, Terrain.SAFE_DROP);
	}

	/** Down through natural ground beside the pit, away from the base and from anything built there. */
	private Terrain.Rules besidePit() {
		int from = Math.max(terrain.feet().getY(), (stairs == null ? passage.ground() : stairs.landing.getY()) + 1);
		boolean high = home.atDeep(terrain.feet());
		return new Terrain.Rules(this::inside, pos -> inside(pos) ? onStairs(pos) : pos.getY() >= from || (!high && home.keep(pos)) || home.house(pos), p -> true,
				Terrain.SAFE_DROP);
	}

	/** Up and down inside the pit to what is in its wall. Nothing gets dug outside. */
	private Terrain.Rules directWay() {
		return new Terrain.Rules(this::inside, pos -> !inside(pos) || onStairs(pos), pos -> nearRegion(pos) || home.atDeep(pos), Terrain.SAFE_DROP);
	}

	private Terrain.Rules rideRules() {
		return new Terrain.Rules(pos -> inside(pos) || Bag.scaffold(Terrain.id(terrain.state(pos))), pos -> inside(pos) ? onStairs(pos) : home.house(pos),
				p -> true, Terrain.SAFE_DROP);
	}

	/** For digging into the pit from the side. Its stairs stay, and so does everything at the base. */
	private Terrain.Rules wayIn() {
		return new Terrain.Rules(this::inside, pos -> inside(pos) ? onStairs(pos) : home.keep(pos), p -> true, Terrain.SAFE_DROP);
	}

	/** Null while it is still working. */
	Outcome outcome() {
		return outcome;
	}

	int total() {
		return total;
	}

	boolean downInPit() {
		int high = stairs == null ? passage.ground() - 1 : stairs.landing.getY();
		return inColumn(terrain.feet()) && terrain.feet().getY() <= high;
	}

	/** The staircase beside the pit is not to be dug into. */
	boolean keeps(BlockPos pos) {
		return passage != null && passage.keeps(pos);
	}

	boolean inPassage() {
		return passage != null && passage.active() && !inColumn(terrain.feet());
	}

	/** Pickaxe uses it takes to get out from down here. Looked up once for each layer. */
	int reserve() {
		BlockPos deep = home.deepChest();
		if (deep != null && nextTo(deep)) {
			return 0;
		}
		if (passage != null && layer != reserveAt && downInPit()) {
			reserveAt = layer;
			reserve = passage.digs(terrain.feet().getY()) + SPARE_USES;
		}
		return reserve;
	}

	/** The highest layer that is still mostly there. */
	private int floor() {
		for (int y = top; y >= bottom; y--) {
			int solid = 0;
			int all = 0;
			for (int x = minX; x <= maxX; x++) {
				for (int z = minZ; z <= maxZ; z++) {
					if (inColumn(x, z)) {
						all++;
						solid += terrain.passable(new BlockPos(x, y, z)) ? 0 : 1;
					}
				}
			}
			if (2 * solid > all) {
				return y;
			}
		}
		return bottom - 1;
	}

	private void end(Outcome how, String message) {
		outcome = how;
		trek.cancel();
		moved();
		if (terrain.digger != null) {
			Pilot.debug("digging: " + terrain.digger.report());
		}
		finish(message);
	}

	// ---- What is where ----

	/** Everything this chunk might have to dig. Some of these columns belong to other chunks, see inColumn. */
	private Iterable<BlockPos> blocks() {
		return BlockPos.betweenClosed(minX - OVERLAP, bottom, minZ - OVERLAP, maxX + OVERLAP, top, maxZ + OVERLAP);
	}

	boolean inColumn(BlockPos pos) {
		return inColumn(pos.getX(), pos.getZ());
	}

	private boolean inColumn(int x, int z) {
		if (x < minX - OVERLAP || x > maxX + OVERLAP || z < minZ - OVERLAP || z > maxZ + OVERLAP) {
			return false;
		}
		int owner = area.owner(x, z);
		return owner >= 0 && owner <= rank;
	}

	boolean inside(BlockPos pos) {
		return pos.getY() >= bottom && inColumn(pos);
	}

	private boolean nearRegion(BlockPos pos) {
		return pos.getX() >= minX - 1 && pos.getX() <= maxX + 1 && pos.getZ() >= minZ - 1 && pos.getZ() <= maxZ + 1
				&& !area.railing(pos.getX(), pos.getZ(), rank);
	}

	/** A step that is still there, or what holds it up. */
	boolean onStairs(BlockPos pos) {
		return (isStep(pos) && solidStep(pos)) || struts.contains(pos);
	}

	/** After a restart: the blocks under steps that hang in the air. */
	private void findStruts() {
		for (int y = bottom + 1; stairs != null && y <= stairs.landing.getY(); y++) {
			BlockPos step = stairs.stepAt(y);
			BlockPos below = step.below();
			if (solidStep(step) && terrain.passable(step.above()) && solidStep(below) && below.getY() > bottom && terrain.passable(below.below())) {
				struts.add(below);
			}
		}
	}

	/** Whether the stairs lead all the way down to the layer it is working on. */
	private boolean stairsWhole() {
		return stairs != null && gaps() == 0;
	}

	private int gaps() {
		int gaps = 0;
		for (int y = Math.max(layer, bottom) + 1; y <= stairs.landing.getY(); y++) {
			gaps += solidStep(stairs.stepAt(y)) ? 0 : 1;
		}
		return gaps;
	}

	/** The lowest missing step with a good one below it, when it is down there and can build the stairs up again from it. */
	private BlockPos missingStep() {
		if (stairs == null || layer >= mendFailedAt) {
			return null;
		}
		for (int y = Math.max(layer, bottom); y < stairs.landing.getY(); y++) {
			BlockPos missing = stairs.stepAt(y + 1);
			if (solidStep(stairs.stepAt(y)) && !solidStep(missing)) {
				boolean enough = bag.count(Bag::scaffold) >= (mending ? 2 : Math.min(2 * gaps(), MEND_BLOCKS));
				return enough && terrain.feet().getY() <= missing.getY() ? missing : null;
			}
		}
		return null;
	}

	private boolean isStep(BlockPos pos) {
		return stairs != null && stairs.contains(pos);
	}

	/** A step has to stay up by itself once everything around it is gone. */
	private boolean solidStep(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return terrain.floor(pos) && !(state.getBlock() instanceof FallingBlock) && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.ICE);
	}

	private int highest() {
		int highest = bottom;
		for (int x = minX - OVERLAP; x <= maxX + OVERLAP; x++) {
			for (int z = minZ - OVERLAP; z <= maxZ + OVERLAP; z++) {
				if (inColumn(x, z)) {
					highest = Math.max(highest, terrain.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z));
				}
			}
		}
		return highest;
	}

	/** Whether a block counts towards clearing the chunk. atTheEnd: water that is left counts too. */
	private boolean counts(BlockPos pos, BlockState state, boolean atTheEnd) {
		return !state.isAir() && !state.hasBlockEntity() && state.getDestroySpeed(terrain.level, pos) >= 0
				&& (atTheEnd || state.getFluidState().isEmpty());
	}

	@Override
	String status() {
		int percent = total == 0 ? 100 : Math.min(100, mined * 100 / total);
		return switch (stage) {
			case CLEAR -> String.format("y %d, %d%% (%,d of %,d)", layer, percent, Math.min(mined, total), total) + (packer.busy() ? ", packing a shulker box" : "");
			case DESCEND -> "looking for a way down";
			case TO_STAIRS, UP -> "climbing out";
			case EXTEND -> "digging the staircase further down";
			case TO_BASE -> "going to the chests";
			case SUPPLY -> home.supplies().status();
			case TO_BED, CLAIM -> "setting the respawn point at the bed";
			case BACK -> "going to the pit";
			case REMOVE_STAIRS -> "removing the stairs";
			case LEAVE -> stairs == null ? "leaving by the stairs" : "removing the stairs";
		};
	}

	// ---- Working ----

	@Override
	void tick() {
		if (!begun) {
			begun = true;
			boolean in = passage != null && passage.standingIn();
			boolean down = in || downInPit();
			begunDown = down;
			boolean near = !down || in || (stairs == null ? passage.ground() - terrain.feet().getY() < SHALLOW
					: stairsWhole() && stairs.landing.getY() - terrain.feet().getY() < SHALLOW);
			BlockPos deep = home.deepBed();
			if (deep != null && (down || bedDue())) {
				if (!bedDue()) {
					boolean above = deep.getY() > terrain.feet().getY() + CLIMB_TO_BED;
					pilot.say(above ? "The bed at " + deep.toShortString() + " is too far above me to set your respawn point there. Stand closer to it and start again to have that done."
							: "I'll set your respawn point at the bed at " + deep.toShortString() + " when I get to it.");
				}
			} else if (near && home.claimBed()) {
				if (down && passage != null) {
					goUp(home.supplies() != null && home.supplies().needed() ? Stage.SUPPLY : Stage.TO_BED);
				} else {
					enter(Stage.TO_BED);
					starting = !down && deep == null;
				}
			} else if (home.claimBed()) {
				pilot.say("I start down here, so I'll only set your respawn point at the bed the next time I go up.");
			}
		}
		if (terrain.digger != null) {
			countGone(terrain.digger.takeGone());
		}
		watch();
		if (riding) {
			ride();
			return;
		}
		switch (stage) {
			case CLEAR -> clear();
			case DESCEND -> descend();
			case TO_STAIRS -> travel(PathSearch.at(stairs.landing.above()), stairs.landing, Stage.SUPPLY);
			case UP -> up();
			case EXTEND -> {
				// By hand it would go on for hours. New pickaxes come first.
				boolean spent = bag.pickaxeUses() == 0;
				if (spent) {
					passage.cancel();
				}
				if (spent || passage.tick() != Hands.Result.BUSY) {
					extendAt = spent ? UNKNOWN : floor() - EXTEND_EVERY;
					enter(Stage.BACK);
				}
			}
			case SUPPLY -> {
				// Standing at the chests for a while is no standstill.
				still = 0;
				if (home.supplies().tick()) {
					if (home.supplies().stuck()) {
						end(Outcome.STOPPED, Supplies.fullText());
						return;
					}
					boolean there = home.atDeep(terrain.feet());
					onlyDirect |= home.deepChest() != null && !there;
					enter(home.claimBed() && (home.deepBed() == null || there) ? Stage.TO_BED : Stage.BACK);
				}
			}
			case TO_BASE -> {
				BlockPos chest = home.deepChest();
				if (chest == null) {
					enter(Stage.CLEAR);
				} else {
					travel(Deep.steep(PathSearch.beside(terrain, chest), chest.getY()), chest, Stage.SUPPLY);
				}
			}
			case TO_BED -> {
				BlockPos bed = home.bed();
				if (bed == null) {
					enter(Stage.BACK);
				} else {
					PathSearch.Goal goal = PathSearch.beside(terrain, bed);
					travel(direct ? Deep.steep(goal, bed.getY()) : goal, bed, Stage.CLAIM);
				}
			}
			case CLAIM -> claim();
			case BACK -> {
				if (direct) {
					int y = workFloor() + Terrain.SAFE_DROP;
					travel(Deep.steep(PathSearch.within(pos -> inColumn(pos) && pos.getY() <= y, middle()), y), middle(), Stage.CLEAR);
				} else if (byPassage) {
					back();
				} else if (fromCave) {
					travel(PathSearch.within(pos -> nearRegion(pos) && pos.getY() <= layer + Terrain.SAFE_DROP, middle()), middle(), Stage.CLEAR);
				} else {
					travel(wayBack(), middle(), Stage.CLEAR);
				}
			}
			case REMOVE_STAIRS -> removeStairs();
			case LEAVE -> {
				if (passage == null) {
					leave();
				} else if (passage.tick() != Hands.Result.BUSY) {
					finishUp();
				}
			}
		}
	}

	/**
	 * Whatever it is stuck in: after a while with nothing dug and no step taken, it forgets what it was about to do and goes on
	 * the old way, one block at a time with the attack key, until something moves again. Only once each time, because the old
	 * way has limits of its own, and starting over again and again would keep it from ever reaching them.
	 */
	private void watch() {
		// A hop on the spot is no step.
		if ((terrain.player.onGround() || terrain.player.isInWater()) && terrain.player.position().distanceToSqr(stillAt) > 0.8) {
			stillAt = terrain.player.position();
			moved();
			return;
		}
		if (terrain.digger != null) {
			// Kept until something moves: the server still has to answer when the block is done, and it may need a second try.
			slowest = Math.max(slowest, Math.max(terrain.digger.takes(), hands.takes()));
		}
		if (++still >= STILL_LIMIT + slowest && terrain.digger != null) {
			Pilot.debug("nothing has moved for " + still + " ticks at " + terrain.feet() + ", stage " + stage + ", " + job + ", digging the old way");
			terrain.digger.stop();
			benched = terrain.digger;
			terrain.digger = null;
			wave = NO_WAVE;
			together = List.of();
			if (stage == Stage.CLEAR && !riding) {
				walker.cancel();
				collecting = false;
				job = null;
			}
		}
	}

	/** Something is dug, plugged or put in place, or it has got somewhere. */
	private void moved() {
		still = 0;
		slowest = 0;
		if (benched != null) {
			terrain.digger = benched;
			benched = null;
		}
	}

	/** Down where the work is. After a restart the layer is still at the top. */
	private int workFloor() {
		return Math.min(layer, floorLeft);
	}

	private boolean nextTo(BlockPos pos) {
		return pos.getX() >= minX - NEXT_TO && pos.getX() <= maxX + NEXT_TO && pos.getZ() >= minZ - NEXT_TO && pos.getZ() <= maxZ + NEXT_TO;
	}

	/** The work has come down to the bed in the wall, or began just below it, and the respawn point isn't set there yet. */
	private boolean bedDue() {
		BlockPos bed = home.deepBed();
		BlockPos feet = terrain.feet();
		if (bed == null || triedBed || !nextTo(bed) || !(nearRegion(feet) || home.atDeep(feet))) {
			return false;
		}
		int up = bed.getY() - feet.getY();
		return up >= -1 && up <= CLIMB_TO_BED && bag.count(Bag::scaffold) >= up;
	}

	private void goUp(Stage why) {
		Pilot.debug("going up with " + bag.pickaxeUses() + " uses, " + reserve() + " set aside for the way");
		enter(Stage.UP);
		then = why;
		passage.up(false);
	}

	private void up() {
		switch (passage.tick()) {
			case DONE -> enter(then);
			case FAILED -> {
				if (then == Stage.SUPPLY) {
					pilot.say("I couldn't get up to the base. I'll try again later.");
					home.supplies().putOff();
				} else {
					pilot.say("I can't get to the bed from here, so your respawn point isn't set there yet. I'll do that the next time I go up.");
				}
				enter(Stage.CLEAR);
			}
			default -> { }
		}
	}

	private void back() {
		switch (passage.tick()) {
			case DONE -> arrived();
			case FAILED -> {
				byPassage = false;
				terrain.use(home.trip());
			}
			default -> { }
		}
	}

	/** In the chunk again, but maybe only at the edge of it. */
	private void arrived() {
		boolean deep = passage != null && passage.ground() - floor() > Terrain.SAFE_DROP + 1 && terrain.feet().getY() > floor() + 1 + Terrain.SAFE_DROP;
		way = Way.ROUTE;
		enter(deep ? Stage.DESCEND : Stage.CLEAR);
	}

	boolean soft() {
		return home.soft();
	}

	private void limitDrop() {
		terrain.maxDrop = soft() ? MAX_DROP : dropFor(terrain.player.getHealth());
	}

	/** For when there is no staying up here, so it doesn't matter that it can't get back up the same way. */
	int farthest() {
		return soft() ? ANY_DROP : dropFor(terrain.player.getHealth());
	}

	private void plunge() {
		terrain.maxDrop = way == Way.AROUND ? Terrain.SAFE_DROP : farthest();
		terrain.soft = soft() && way != Way.AROUND;
	}

	static int dropFor(float health) {
		return Math.clamp((int) health - HEALTH_AFTER_DROP + Terrain.SAFE_DROP, Terrain.SAFE_DROP, MAX_DROP);
	}

	private void descend() {
		plunge();

		switch (descent.tick()) {
			case DONE -> {
				skipped.clear();
				mendFailedAt = Integer.MAX_VALUE;
				enter(Stage.CLEAR);
			}
			case FAILED -> {
				if (way == Way.JUMP) {
					end(Outcome.BLOCKED, "There is a deep drop below y " + terrain.feet().getY() + ", and I found no safe way down, not even through the ground"
							+ " beside the chunk. Give me a stack of sand or gravel to climb down on, or stand at the bottom of it inside the chunk, and start again.");
				} else {
					way = Way.values()[way.ordinal() + 1];
					lookForWay();
				}
			}
			default -> { }
		}
	}

	private void lookForWay() {
		walker.cancel();
		if (way == Way.POUR && bag.count(Bag::loose) == 0) {
			way = Way.STEPS;
		}
		boolean beside = way == Way.AROUND || way == Way.JUMP;
		Pilot.debug("looking for a way down: " + way + ", working at " + layer);
		terrain.use(way == Way.STEPS ? throughStairs() : beside ? besidePit() : workRules());
		plunge();
		PathSearch.Goal goal = beside ? inPitBelow(workFloor() + Terrain.SAFE_DROP) : PathSearch.below(terrain.feet().getY() - Terrain.SAFE_DROP - 1);
		descent = new Descent(pilot, pos -> inside(pos) && nearRegion(pos), goal, way == Way.POUR);
	}

	/** Back inside the chunk, down where the work is. Digging a long way down only gets planned in time when it heads straight there. */
	private PathSearch.Goal inPitBelow(int y) {
		return new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.getY() <= y && inColumn(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				int dx = Math.max(0, Math.max(minX - pos.getX(), pos.getX() - maxX));
				int dz = Math.max(0, Math.max(minZ - pos.getZ(), pos.getZ() - maxZ));
				return 45.0 * Math.max(0, pos.getY() - y) + 5.0 * (dx + dz);
			}
		};
	}

	/** From wherever it is, also right over the edge when falling doesn't hurt. Returns true while busy. */
	private boolean toFloor() {
		terrain.maxDrop = farthest();
		terrain.soft = soft();
		if (!walker.active()) {
			walker.start(onFloor(), true, null);
		}
		Hands.Result result = walker.tick();
		terrain.soft = false;
		limitDrop();
		if (result == Hands.Result.FAILED) {
			Pilot.debug("no way down to the floor from " + terrain.feet());
		}
		return result == Hands.Result.BUSY;
	}

	/** Off the stairs, where there is room to put a box down. */
	private PathSearch.Goal onFloor() {
		PathSearch.Goal below = inPitBelow(bottom + SWEEP_HEIGHT / 2);
		return new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return below.reached(pos) && !onStairs(pos.below());
			}

			@Override
			public double estimate(BlockPos pos) {
				return below.estimate(pos);
			}
		};
	}

	/** Mines the pillar underfoot until there is somewhere to walk to, and then carries on with whatever it was doing. */
	private void ride() {
		Hands.Result result = pillar.tick(farthest());
		if (result == Hands.Result.BUSY) {
			return;
		}
		Pilot.debug("rode the pillar down to " + terrain.feet() + ": " + result);
		riding = false;
		rodeTo = result == Hands.Result.FAILED ? terrain.feet() : null;
		if (stage == Stage.TO_BED && downInPit() && !direct) {
			pilot.say("I can't get to the bed from here, so your respawn point isn't set there yet. I'll do that the next time I go up.");
			enter(Stage.CLEAR);
		} else {
			boolean first = starting;
			enter(stage);
			starting = first;
		}
	}

	private void countGone(Set<BlockPos> gone) {
		if (gone.isEmpty()) {
			return;
		}
		moved();
		// The block of the job itself is counted by dig().
		mined += (int) gone.stream().filter(pos -> inside(pos) && (job == null || !pos.equals(job.pos))).count();
		jobTicks = 0;
		if (wave != NO_WAVE && (several && wet(deep) || bag.count(Bag::scaffold) > 0 && !liquids().isEmpty())) {
			// Water or lava came into view. That is dealt with first.
			wave = NO_WAVE;
			job = null;
			if (!collecting) {
				walker.cancel();
			}
		}
	}

	/** Time to go up. Whatever it digs from now on is missing on the way. */
	private boolean tripDue() {
		return home.supplies() != null && home.supplies().needed();
	}

	/** It has shulker boxes and chests to empty them into, so everything is worth keeping. */
	private boolean hauling() {
		return home.supplies() != null && home.supplies().unloads() && packer.active();
	}

	boolean hasBoxes() {
		return packer.active();
	}

	/** Its boxes are full, or packing doesn't work, and the bag is full too. With room in a box it would only go up for a few stones. */
	boolean laden() {
		return bag.full() && !packer.busy() && packer.active() && !packer.takes() && bag.count(s -> Packer.loaded(s) || packer.goes(s)) > 0;
	}

	/** Digs everything in reach that may go, also while it walks. sameTool: only what goes with the one in hand. */
	private void digTogether(boolean sameTool) {
		Map<BlockPos, Integer> hanging = wave == NO_WAVE ? Map.of() : hanging();
		overCave = !hanging.isEmpty();
		// On the way to something rare it would dig on for three layers and use up what the way up takes.
		dueNow = wave == NO_WAVE || tripDue() ? List.of() : dueTogether();
		together = waves.inReach(dueNow, hanging);
		if (sameTool) {
			together.removeIf(pos -> !bag.toolInHand(terrain.state(pos)));
		}
		if (onRows()) {
			rows.sort(together);
		}
		if (wave != NO_WAVE) {
			terrain.digger.want(together);
		}
	}

	private boolean onRows() {
		return rows != null && terrain.digger != null && wave == layer && layer <= rows.top && layer >= rows.low && !overCave;
	}

	/** The next block along the rows, where the ground is good enough for that, or null. */
	private BlockPos nextInRow() {
		if (terrain.digger == null || secondPass || !leavesDue || !several && !overCave(layer).isEmpty()) {
			rows = null;
			return null;
		}
		overCave = false;
		wave = layer;
		boolean fresh = rows == null || layer > rows.top || layer < rows.low;
		if (fresh) {
			rows = new Rows(terrain, minX, minZ, maxX, maxZ, layer, Math.min(deep, layer), rounds, (x, z) -> area.railing(x, z, rank));
		}
		dueNow = dueTogether();
		if (fresh && dueNow.size() < ENOUGH_FOR_ROWS) {
			rows = null;
			wave = NO_WAVE;
			return null;
		}
		rounds += fresh ? 1 : 0;
		gathering |= fresh;
		return rows.next(dueNow);
	}

	/** Goes as far along the row as it can without leaving anything behind. Returns false when it has to get at this block some other way. */
	private boolean follow(BlockPos pos, boolean inReach) {
		BlockPos spot = rows.spot(pos, dueNow, this::nearRegion);
		if (spot == null || !walker.active() && spot.equals(terrain.feet())) {
			return spot != null && inReach;
		}
		if (!spot.equals(rowSpot) || !walker.heads(rowGoal)) {
			rowSpot = spot;
			rowGoal = PathSearch.at(spot);
			walker.start(rowGoal, true, Bag::scaffold);
		}
		return true;
	}

	/** Already looks for the next place while it walks, so that it doesn't stop at every one. */
	private void lookOn() {
		if (job != null && terrain.state(job.pos).isAir()) {
			dug(job.pos);
		} else if (job != null && !terrain.digger.asked(job.pos)) {
			return;
		}
		if (terrain.player.onGround() && packDue()) {
			walker.cancel();
			job = null;
			return;
		}
		if (++rowTicks > LOOK_AROUND || tripDue()) {
			return;
		}
		BlockPos next = rows.next(dueNow);
		if (next != null) {
			job = new Job(Kind.DIG, next);
			jobTicks = 0;
			inRow = true;
			follow(next, true);
		}
	}

	/** The bag is full, and a box would help here. */
	private boolean packDue() {
		return packer.readyWhenFull() && packHere();
	}

	/** Along the rows it packs where it has enough in reach to go on digging meanwhile. It waits a little for such a place, not for long. */
	private boolean packHere() {
		if (!onRows() || !bag.full()) {
			fullSince = Long.MAX_VALUE;
			return true;
		}
		long now = terrain.level.getGameTime();
		fullSince = Math.min(fullSince, now);
		return now - fullSince > FULL_LIMIT || !together.isEmpty() && together.size() >= (terrain.digger.atOnce(together.getFirst()) ? PACK_BESIDE : PACK_BESIDE_SLOW);
	}

	/** Goes to where it gets at this block and the most others. Returns false when there is no such place. */
	private boolean goTo(BlockPos pos) {
		if (pos.equals(noSpot) || !hanging().isEmpty()) {
			return false;
		}
		BlockPos spot = waves.spot(pos, dueNow, pos.getY() > layer && !onRows() ? pos.getY() : deep, this::nearRegion);
		return spot != null && approach(pos, PathSearch.at(spot), true, Bag::scaffold);
	}

	private void clear() {
		limitDrop();
		if (packer.busy()) {
			if (packer.handsFree()) {
				digTogether(true);
			}
			packer.tick();
			return;
		}
		digTogether(false);
		if (sweeping) {
			sweeping = sweep();
			return;
		}
		if (collecting) {
			collecting = fetch();
			return;
		}
		if (walker.active()) {
			boolean onRow = onRows() && walker.heads(rowGoal);
			if (onRow) {
				lookOn();
			} else if (wave != NO_WAVE && terrain.digger.holds()) {
				return;
			}
			if ((swimsNever() ? walkDry() : walker.tick()) == Hands.Result.FAILED) {
				if (onRow) {
					rows.avoid(rowSpot);
				} else if (wave != NO_WAVE && job != null && !job.pos.equals(noSpot)) {
					noSpot = job.pos;
				} else if (job != null) {
					giveUp();
				} else if (swimsNever() && !hunting) {
					Pilot.debug("can't get that near to the liquid, trying from further away");
				} else {
					Pilot.debug("can't get to " + liquidsAhead.size() + " liquid blocks");
					liquidWalks = 0;
					unfillable.addAll(liquidsAhead);
				}
			}
			return;
		}
		if (job == null) {
			if (bedDue()) {
				triedBed = true;
				enter(Stage.TO_BED);
				return;
			}
			BlockPos deep = home.deepChest();
			boolean restockHere = deep != null && home.atDeep(terrain.feet()) && home.supplies().needed();
			if (!nearRegion(terrain.feet()) && !restockHere) {
				enter(Stage.BACK);
				return;
			}
			boolean trip = tripDue();
			boolean hauling = hauling();
			// Up there everything comes out of the boxes again, so there is no use in packing first.
			// What goes into a box in a moment must not be thrown out before.
			boolean wait = packer.readyWhenFull() && !packHere();
			if (trip && hauling ? packer.recover() : !wait && (packer.dueWhenFull() || discard(hauling))) {
				return;
			}
			if (trip) {
				if (!hauling && bag.makeRoom(farCorner(), ROOM_FOR_TRIP)) {
					return;
				}
				toChests();
				return;
			}
			if (starved()) {
				return;
			}
			if (fetch()) {
				collecting = true;
				return;
			}
			gathering = false;
			BlockPos next = onRows() ? rows.next(dueNow) : null;
			if (next == null && wave != NO_WAVE && terrain.digger.underWay()) {
				// The next job may be in another layer, and then this block would be dropped half done. Two of those can go on taking turns for ever.
				return;
			}
			inRow = next != null;
			job = next != null ? new Job(Kind.DIG, next) : nextJob();
			jobTicks = 0;
			rowTicks = 0;
			if (job == null) {
				return;
			}
		}
		if (++jobTicks > JOB_LIMIT) {
			giveUp();
			return;
		}
		work();
	}

	/** Makes room in the full bag. What a box may still take stays there, unless nothing has come to it for a while. */
	private boolean discard(boolean hauling) {
		if (packer.waits()) {
			return packer.settled() && bag.throwOut(packer::goes, farCorner());
		}
		return !hauling && bag.tossJunk(farCorner());
	}

	private void toChests() {
		if (laden()) {
			pilot.say("My shulker boxes are full. I'm taking everything up to the chests.");
		}
		BlockPos deep = home.deepChest();
		if (deep != null && nextTo(deep)) {
			enter(Stage.TO_BASE);
		} else if (passage != null) {
			goUp(Stage.SUPPLY);
		} else {
			enter(terrain.feet().getY() <= stairs.landing.getY() ? Stage.TO_STAIRS : Stage.SUPPLY);
		}
	}

	/** At the very end it goes for the few things worth it that still lie down there. Everything else stays. Returns true while busy. */
	private boolean sweep() {
		terrain.noStack = p -> false;
		if (!sentDown) {
			sentDown = true;
			// Fresh from the chests it is still up there.
			goingDown = terrain.feet().getY() > bottom + SWEEP_HEIGHT && rareInPit();
			if (goingDown) {
				Pilot.debug("going down again for what it left there");
			}
		}
		goingDown = goingDown && toFloor();
		if (goingDown) {
			return true;
		}
		terrain.noStack = pos -> pos.getY() > bottom + BEDROCK;
		collectBelow = bottom + SWEEP_HEIGHT;
		boolean busy = ++swept < SWEEP_LIMIT && fetch(SWEEP_RADIUS, 2 * SWEEP_HEIGHT);
		collectBelow = Double.MAX_VALUE;
		terrain.noStack = p -> false;
		if (busy) {
			return true;
		}
		walker.cancel();
		Pilot.debug("looked for rare things on the floor for " + swept + " ticks");
		return false;
	}

	/** Things fall into the holes between the bedrock, and those are too deep to jump out of again. */
	@Override
	protected Predicate<ItemStack> bridge() {
		return sweeping ? Bag::scaffold : null;
	}

	private boolean rareInPit() {
		return !terrain.level.getEntitiesOfClass(ItemEntity.class, new AABB(minX, bottom, minZ, maxX + 1, top + 1, maxZ + 1), e -> e.isAlive() && Bag.rare(e.getItem())).isEmpty();
	}

	private boolean fetch() {
		return fetch(gathering ? SWEEP_RADIUS : FETCH_RADIUS, FETCH_RADIUS);
	}

	/**
	 * Its own boxes and the few rare things are worth a detour, and it digs on meanwhile. Everything else it takes along when it comes
	 * past. With no slot free, it throws out something ordinary for them. Returns true while busy.
	 */
	private boolean fetch(double radius, double height) {
		Predicate<ItemStack> wanted = s -> Packer.box(s) || Bag.rare(s);
		if (collect(s -> wanted.test(s) && (!bag.full() || bag.stacks(s)), radius, height)) {
			return true;
		}
		if (!bag.full() || !lies(wanted, FETCH_RADIUS)) {
			return false;
		}
		return !Controls.turn(terrain.player, farCorner(), -25f) || bag.tossOre() != null || bag.clearSlot(farCorner());
	}

	/** Ends the job while the player still has half their health, when there is nothing to eat and no way to heal. */
	private boolean starved() {
		if (terrain.player.getHealth() > STARVED || terrain.player.getFoodData().getFoodLevel() >= Pilot.HEALS_FROM || bag.hasMeal()) {
			return false;
		}
		end(Outcome.STOPPED, "I'm out of food and down to " + Math.round(terrain.player.getHealth()) + " health at y " + terrain.feet().getY()
				+ ". Put some food in the chest by the bed or in your inventory and start again.");
		return true;
	}

	float farCorner() {
		double dx = (terrain.player.getX() < middle().getX() ? maxX + 1 : minX) - terrain.player.getX();
		double dz = (terrain.player.getZ() < middle().getZ() ? maxZ + 1 : minZ) - terrain.player.getZ();
		return (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f;
	}

	BlockPos middle() {
		return new BlockPos((minX + maxX + 1) / 2, terrain.feet().getY(), (minZ + maxZ + 1) / 2);
	}

	private void giveUp() {
		walker.cancel();
		if (job.kind == Kind.MEND) {
			Pilot.debug("can't close the gap in the stairs at " + job.pos);
			mendFailedAt = layer;
			mending = false;
			job = null;
			return;
		}
		if (job.kind == Kind.DIG && terrain.underfoot(job.pos) && standOn.add(job.pos)) {
			// Nowhere else to stand, so allow digging the block underfoot.
			return;
		}
		Pilot.debug("skipping " + job.kind + " " + job.pos + " " + Terrain.id(terrain.state(job.pos)));
		(job.kind == Kind.FILL ? unfillable : skipped).add(job.pos);
		boolean below = job.kind == Kind.DIG && terrain.feet().getY() - job.pos.getY() > Terrain.SAFE_DROP;
		job = null;
		if (below && !secondPass && ++missesInARow >= MISSES_IN_A_ROW) {
			missesInARow = 0;
			int from = terrain.feet().getY();
			// Otherwise the last way down led nowhere new.
			boolean further = from < descentFrom || mined > minedAtDescent;
			if (!further && way == Way.JUMP) {
				end(Outcome.BLOCKED, "I can't reach what is left below y " + from + ". Stand down there inside the chunk and start again.");
				return;
			}
			way = further ? Way.ROUTE : Way.values()[way.ordinal() + 1];
			descentFrom = from;
			minedAtDescent = mined;
			enter(Stage.DESCEND);
		}
	}

	/**
	 * What it stacked up comes down from the top, so that one climb is enough. From the bottom up it would climb again for every
	 * block, and take its own way up down in between. For what is too high it gets the blocks further down first.
	 */
	private BlockPos topmost(List<BlockPos> stacked) {
		BlockPos feet = terrain.feet();
		BlockPos near = stacked.stream().min(Comparator.comparingDouble(pos -> PathSearch.flat(pos, feet))).orElse(null);
		if (near == null) {
			return null;
		}
		int reach = feet.getY() + bag.count(Bag::scaffold);
		return stacked.stream()
				.filter(pos -> pos.getY() <= reach && Math.abs(pos.getX() - near.getX()) <= SAME_STACK && Math.abs(pos.getZ() - near.getZ()) <= SAME_STACK)
				.max(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingDouble(pos -> -pos.distToCenterSqr(terrain.player.position())))
				.orElseGet(() -> nearest(stacked));
	}

	/** Water and lava first, then keeping the stairs intact, then digging the highest layer. */
	private Job nextJob() {
		wave = NO_WAVE;
		boolean canFill = bag.count(Bag::scaffold) > 0;
		logs.removeIf(pos -> !terrain.state(pos).is(BlockTags.LOGS) || skipped.contains(pos));
		BlockPos log = nearest(logs.stream().filter(pos -> terrain.mayBreak(pos) && !terrain.underfoot(pos)).toList());
		if (log != null) {
			return new Job(Kind.DIG, log);
		}
		// Blocks it stacked up to climb out. Where steps are missing, they are the way back down until it is there. Up on its own way
		// to the top of them it carries on.
		boolean down = stripping || terrain.feet().getY() <= layer + Terrain.SAFE_DROP;
		boolean spare = stairs == null ? down : stairsWhole() || (down && layer >= mendFailedAt);
		BlockPos leftover = !spare ? null : topmost(terrain.placed.stream().filter(pos -> pos.getY() > layer && removable(pos) && !isStep(pos) && !terrain.underfoot(pos)).toList());
		stripping = leftover != null;
		if (leftover != null) {
			return new Job(Kind.DIG, leftover);
		}
		if (extendDue()) {
			enter(Stage.EXTEND);
			passage.extend();
			return null;
		}
		while (layer >= bottom) {
			if (!leavesDue && layer <= Math.max(bottom, groundTop - 2)) {
				leavesDue = true;
				layer = top;
			}
			if (several && (deep > layer || deep <= layer - LAYERS || wet(deep))) {
				several = false;
				gathering = true;
				deep = Integer.MAX_VALUE;
			}
			List<BlockPos> plugs = canFill ? plugs() : List.of();
			if (!plugs.isEmpty()) {
				// Up to the surface, while the blocks go in underneath.
				pilot.controls.jump |= deepInWater();
				BlockPos here = plugs.stream().filter(terrain.mason::reaches).findFirst().orElse(null);
				if (here != null) {
					return new Job(Kind.FILL, here);
				}
				List<BlockPos> free = plugs.stream().filter(pos -> swimmer(pos) == null).toList();
				if (!free.isEmpty()) {
					walkToLiquid(free, false);
				} else if (!hunt(plugs)) {
					unfillable.addAll(plugs);
				}
				return null;
			}
			if (canFill) {
				List<BlockPos> liquids = liquids();
				// Under a block that has to stay, it can only be plugged from the side, before that side is plugged too.
				List<BlockPos> covered = liquids.stream().filter(pos -> !terrain.liquid(pos.above()) && !terrain.passable(pos.above())).toList();
				if (!covered.isEmpty()) {
					liquids = covered;
				}
				Vec3 from = terrain.player.position();
				BlockPos inView = liquids.stream().filter(pos -> hands.fillSide(pos) != null)
						.min(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingDouble(pos -> pos.distToCenterSqr(from))).orElse(null);
				if (inView != null) {
					return new Job(Kind.FILL, inView);
				}
				if (!liquids.isEmpty()) {
					walkToLiquid(liquids, true);
					return null;
				}
			}
			if (!several && deep != layer) {
				// All the water that can be plugged is plugged by now.
				deep = deepest(layer);
				several = deep < layer;
				Pilot.debug(several ? "layers " + layer + " to " + deep + " together" : "layer " + layer + " alone: " + apart);
			}
			BlockPos step = stairs == null ? null : stairs.stepAt(layer);
			if (step != null && canFill && !solidStep(step) && !skipped.contains(step)) {
				BlockPos place = canHold(step) ? step : helper(step);
				if (place != null) {
					return new Job(Kind.STEP, place);
				}
			}
			BlockPos missing = missingStep();
			if (missing != null) {
				mending = true;
				return new Job(Kind.MEND, missing);
			}
			mending = false;
			BlockPos dig = nextInRow();
			inRow = dig != null;
			if (dig == null) {
				wave = NO_WAVE;
				dig = nextDig();
			}
			if (dig != null) {
				if (bag.pickaxeUses() == 0 && terrain.state(dig).requiresCorrectToolForDrops()) {
					end(Outcome.STOPPED, String.format("Out of pickaxes at y %d with about %,d blocks left in this chunk. Restock and start again.",
							layer, Math.max(0, total - mined)));
					return null;
				}
				wave = terrain.digger == null ? NO_WAVE : rows != null ? layer : dig.getY();
				dueNow = wave == NO_WAVE ? List.of() : dueTogether();
				return new Job(Kind.DIG, dig);
			}
			if (terrain.digger != null && terrain.digger.waitsAbove(layer == bottom ? bottom - 1 : layer + RAILING)) {
				// A block the server didn't take would be too far up to be found again from the next layer.
				return null;
			}
			boolean retry = !unfillable.isEmpty() && mined > minedAtRetry;
			unfillable.clear();
			huntTicks = 0;
			if (terrain.mason != null) {
				terrain.mason.forget();
			}
			if (retry) {
				minedAtRetry = mined;
				continue;
			}
			layer--;
		}
		if (terrain.digger != null && terrain.digger.waiting()) {
			return null;
		}
		if (swept == 0) {
			swept = 1;
			sweeping = true;
			return null;
		}
		if (landing()) {
			return null;
		}
		if (!secondPass || landed) {
			secondPass = true;
			landed = false;
			skipped.clear();
			if (anythingLeft()) {
				layer = top;
				return null;
			}
		}
		if (stairs != null) {
			enter(Stage.REMOVE_STAIRS);
		} else {
			enter(Stage.LEAVE);
			passage.up(true);
		}
		return null;
	}

	/** Sand and gravel still in the air would lie in the finished pit afterwards. Waits for it, and then everything is looked at once more. */
	private boolean landing() {
		AABB pit = new AABB(minX, bottom, minZ, maxX + 1, top + 1, maxZ + 1);
		if (terrain.level.getEntitiesOfClass(FallingBlockEntity.class, pit).isEmpty()) {
			landTicks = 0;
			return false;
		}
		if (++landTicks > LAND_LIMIT) {
			return false;
		}
		if (landTicks == 1) {
			Pilot.debug("waiting for what is still falling");
		}
		landed = true;
		return true;
	}

	/** Without the trick for falling, a way back down is only good for as long as the last drop at its end is a short one. */
	private boolean extendDue() {
		if (passage == null || soft() || pilot.wings.ready() || secondPass || terrain.feet().getY() > layer + Terrain.SAFE_DROP || bag.pickaxeUses() == 0) {
			return false;
		}
		if (extendAt == UNKNOWN) {
			extendAt = passage.reaches(floor()) - EXTEND_EVERY;
		}
		// Layers that go together are all gone before it asks again.
		return (several ? deep : layer) <= extendAt;
	}

	private boolean anythingLeft() {
		for (BlockPos pos : blocks()) {
			if (inside(pos) && terrain.mayBreak(pos) && !isStep(pos) && !struts.contains(pos)) {
				return true;
			}
		}
		return false;
	}

	/** The first tries to get near liquid. Only the last one may go through water. */
	private boolean swimsNever() {
		return job == null && keepDry && (hunting || (liquidWalks > 0 && liquidWalks < LIQUID_WALKS));
	}

	/** Whoever steps into a lake that fills up all at once gets walled in down there. */
	private Hands.Result walkDry() {
		Predicate<BlockPos> bounds = terrain.bounds;
		terrain.bounds = bounds.and(pos -> {
			BlockPos down = pos;
			while (terrain.passable(down) && pos.getY() - down.getY() <= terrain.maxDrop) {
				down = down.below();
			}
			return !terrain.liquid(down);
		});
		try {
			return walker.tick();
		} finally {
			terrain.bounds = bounds;
		}
	}

	private boolean deepInWater() {
		return terrain.player.isInWater() && terrain.liquid(terrain.feet().above());
	}

	/** Lakes fill up from the edges, so this goes wherever any of the liquid can be plugged from. aimed: the ordinary way, with a view of it. */
	private void walkToLiquid(List<BlockPos> liquids, boolean aimed) {
		Vec3 from = terrain.player.position();
		liquidsAhead = liquids.stream().sorted(Comparator.comparingDouble(pos -> pos.distToCenterSqr(from))).limit(LIQUIDS_AT_ONCE).toList();
		keepDry = !aimed;
		hunting = false;
		if (++liquidWalks > LIQUID_WALKS) {
			liquidWalks = 0;
			unfillable.addAll(liquidsAhead);
			return;
		}
		PathSearch.Goal goal = aimed ? PathSearch.fill(terrain, liquidsAhead)
				: PathSearch.near(liquidsAhead, liquidWalks == 1 ? AMONG_LIQUID : BESIDE_LIQUID);
		walker.start(goal, true, Bag::scaffold);
	}

	/**
	 * All the liquid that can be plugged without looking at it, in this layer and the one below: also what is under other
	 * blocks, so that digging never uncovers any. Sources first, because the rest may dry up without them. Lava before water.
	 */
	private List<BlockPos> plugs() {
		if (terrain.mason == null) {
			return List.of();
		}
		record Plug(BlockPos pos, int rank, double distance) { }
		List<Plug> found = new ArrayList<>();
		Vec3 from = terrain.player.position();
		AABB wayUp = terrain.player.isInWater() ? terrain.player.getBoundingBox().expandTowards(0, RAILING + LOOK_BACK, 0) : null;
		for (BlockPos pos : BlockPos.betweenClosed(minX - OVERLAP, Math.max(bottom, layer - (layers() ? LAYERS : 1)), minZ - OVERLAP, maxX + OVERLAP, layer + RAILING + 1, maxZ + OVERLAP)) {
			FluidState fluid = terrain.state(pos).getFluidState();
			// The railing towards a finished pit is dug later, so water in it turns up higher than the rest.
			if (fluid.isEmpty() || !inColumn(pos) || (pos.getY() > layer && !area.railing(pos.getX(), pos.getZ(), rank)) || !terrain.state(pos).canBeReplaced()
					|| skipped.contains(pos) || unfillable.contains(pos) || terrain.mason.gaveUp(pos) || (wayUp != null && pos.getY() > from.y && wayUp.intersects(new AABB(pos)))) {
				continue;
			}
			int first = (fluid.isSource() ? 0 : 4) + (pos.getY() < layer ? 2 : 0) + (fluid.is(FluidTags.LAVA) ? 0 : 1);
			found.add(new Plug(pos.immutable(), first, pos.distToCenterSqr(from)));
		}
		found.sort(Comparator.comparingInt(Plug::rank).thenComparingDouble(Plug::distance));
		return found.stream().map(Plug::pos).toList();
	}

	/** A squid or fish in this space. Placing around it goes so fast that it ends up in a space of its own, and keeps that open. */
	private LivingEntity swimmer(BlockPos pos) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, new AABB(pos), e -> e.isAlive() && !e.hasCustomName()
				&& (e instanceof Squid || e instanceof AbstractFish)).stream().findFirst().orElse(null);
	}

	/** Gets rid of the ones that are in the way of the last few blocks. Returns false when it can't, or not before the next layer. */
	private boolean hunt(List<BlockPos> plugs) {
		BlockPos cell = nearest(plugs.stream().filter(pos -> pos.getY() >= layer && swimmer(pos) != null).toList());
		if (cell == null || ++huntTicks > HUNT_LIMIT) {
			return false;
		}
		if (!pilot.guard.strike(swimmer(cell))) {
			huntTicks += LOST_SIGHT;
			liquidsAhead = List.of(cell);
			hunting = true;
			keepDry = true;
			walker.start(PathSearch.near(liquidsAhead, AT_SWIMMER), true, Bag::scaffold);
		}
		return true;
	}

	private boolean removable(BlockPos pos) {
		return inside(pos) && !skipped.contains(pos) && terrain.mayBreak(pos);
	}

	/**
	 * The stairs stand a block away from the walls, so in a cave a step needs something between it and the wall to be
	 * attached to. Null when there is no wall here either. The helper gets dug again with the rest of its layer.
	 */
	private BlockPos helper(BlockPos step) {
		BlockPos before = stairs.stepAt(step.getY() + 1);
		if (before == null || !solidStep(before) || terrain.feet().getY() <= step.getY()) {
			// Only carries on stairs that lead down to here. From below, or with a gap above, they would be no use.
			return null;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = step.relative(side);
			if (inside(beside) && !skipped.contains(beside) && terrain.passable(beside) && canHold(beside)) {
				return beside;
			}
		}
		return null;
	}

	/** Whether there is anything to place a block here against. */
	private boolean canHold(BlockPos step) {
		if (terrain.floor(step)) {
			return true;
		}
		for (Direction side : Direction.values()) {
			if (terrain.supports(step.relative(side))) {
				return true;
			}
		}
		return false;
	}

	/** Liquid in this layer or just below it, where the player could reach it or fall in. */
	private List<BlockPos> liquids() {
		List<BlockPos> found = new ArrayList<>();
		// The railing towards a finished pit is dug later, so water in it turns up higher than the rest.
		for (int y = layer + RAILING + 1; y >= layer - 1; y--) {
			for (int x = minX - OVERLAP; x <= maxX + OVERLAP; x++) {
				for (int z = minZ - OVERLAP; z <= maxZ + OVERLAP; z++) {
					BlockPos pos = new BlockPos(x, y, z);
					if (!inColumn(x, z) || !terrain.liquid(pos) || terrain.liquid(pos.above()) || (y > layer && !area.railing(x, z, rank))) {
						continue;
					}
					if (!terrain.passable(pos.above())) {
						if (openBeside(pos)) {
							addLiquid(found, pos);
						}
						continue;
					}
					BlockPos bed = pos;
					while (terrain.liquid(bed.below()) && pos.getY() - bed.getY() < LOOK_BACK) {
						bed = bed.below();
					}
					if (edge(pos)) {
						while (!addLiquid(found, bed) && bed.getY() < pos.getY()) {
							bed = bed.above();
						}
						continue;
					}
					addLiquid(found, pos);
					if (bed != pos) {
						addLiquid(found, bed);
					}
				}
			}
		}
		return found;
	}

	/** A plug here has to stay as long as there is water on the other side, so it must not cover any more water. */
	private boolean edge(BlockPos pos) {
		if (area.railing(pos.getX(), pos.getZ(), rank)) {
			return true;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos next = pos.relative(side);
			if (!inColumn(next) || area.railing(next.getX(), next.getZ(), rank)) {
				return true;
			}
		}
		return false;
	}

	private boolean openBeside(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos next = pos.relative(side);
			if (inside(next) && (terrain.passable(next) || (terrain.liquid(next) && terrain.passable(next.above())))) {
				return true;
			}
		}
		return false;
	}

	private boolean addLiquid(List<BlockPos> found, BlockPos pos) {
		return inside(pos) && !skipped.contains(pos) && !unfillable.contains(pos) && canHold(pos) && found.add(pos);
	}

	/** Everything that may go now in the layers that go together. */
	private List<BlockPos> dueTogether() {
		List<BlockPos> due = new ArrayList<>();
		// Along the rows it also takes what stands higher beside a finished pit, or is left over up there.
		for (int y = onRows() ? Math.min(top, layer + RAILING + 1) : wave; y >= (wave == layer ? Math.min(deep, layer) : wave); y--) {
			due.addAll(due(y));
		}
		return due;
	}

	/** Several layers only go together where there is firm ground below all of them. */
	private Map<BlockPos, Integer> hanging() {
		return several ? Map.of() : overCave(wave);
	}

	private boolean layers() {
		return terrain.digger != null && !secondPass && leavesDue && pilot.tricks.on(Tricks.Kind.LAYERS);
	}

	/** How far down it can clear everything from here at once: only where nothing flows, no cave is too wide, and the stairs are good. */
	private int deepest(int y) {
		apart = "";
		if (!layers()) {
			return y;
		}
		int low = Math.max(bottom, y - LAYERS + 1);
		while (low < y && !plain(low, y)) {
			low++;
		}
		return low;
	}

	private boolean plain(int low, int high) {
		if (wet(low)) {
			apart = "water or lava";
			return false;
		}
		for (int y = low; stairs != null && y <= Math.min(high, stairs.landing.getY()); y++) {
			if (!solidStep(stairs.stepAt(y))) {
				apart = "no step at " + y;
				return false;
			}
		}
		Set<BlockPos> hanging = new HashSet<>();
		Set<BlockPos> firm = new HashSet<>();
		for (int x = minX - OVERLAP; x <= maxX + OVERLAP; x++) {
			for (int z = minZ - OVERLAP; z <= maxZ + OVERLAP; z++) {
				if (inColumn(x, z) && !area.railing(x, z, rank)) {
					BlockPos pos = new BlockPos(x, low, z);
					(terrain.groundWithin(pos, Terrain.SAFE_DROP) ? firm : hanging).add(pos);
				}
			}
		}
		int over = hanging.size();
		for (int i = 0; i < FROM_AFAR && !hanging.isEmpty(); i++) {
			List<BlockPos> next = hanging.stream().filter(pos -> Direction.Plane.HORIZONTAL.stream().anyMatch(side -> firm.contains(pos.relative(side)))).toList();
			firm.addAll(next);
			next.forEach(hanging::remove);
		}
		if (!hanging.isEmpty()) {
			apart = "a cave below " + over + " blocks, " + hanging.size() + " of them too far out";
			return false;
		}
		return true;
	}

	/** Water or lava from the layer it is in down to right below this one. */
	private boolean wet(int low) {
		for (BlockPos pos : BlockPos.betweenClosed(minX - OVERLAP, low - 1, minZ - OVERLAP, maxX + OVERLAP, layer + 1, maxZ + OVERLAP)) {
			if (inColumn(pos) && terrain.liquid(pos)) {
				return true;
			}
		}
		return false;
	}

	/** Looks a few layers back up too, for blocks that could not be dug until the water or lava beside them was gone. */
	private BlockPos nextDig() {
		for (int y = Math.min(top, layer + RAILING + 1); y >= layer; y--) {
			BlockPos dig = nextDig(y);
			if (dig != null) {
				return dig;
			}
		}
		return null;
	}

	/** Everything in a layer that may go now. */
	private List<BlockPos> due(int y) {
		List<BlockPos> due = new ArrayList<>();
		// The railing is as high as it has to be from where it stands.
		int floor = onRows() ? Math.clamp(terrain.feet().getY(), Math.min(deep, layer), layer) : layer;
		for (int x = minX - OVERLAP; x <= maxX + OVERLAP; x++) {
			for (int z = minZ - OVERLAP; z <= maxZ + OVERLAP; z++) {
				if (!inColumn(x, z) || (!secondPass && y < floor + RAILING && area.railing(x, z, rank))) {
					continue;
				}
				BlockPos pos = new BlockPos(x, y, z);
				if (terrain.state(pos).isAir() || pos.equals(terrain.box) || skipped.contains(pos) || !terrain.mayBreak(pos) || wouldWaste(pos) || (terrain.digger != null && waves.floods(pos))) {
					continue;
				}
				if (!leavesDue && y > groundTop && terrain.state(pos).is(BlockTags.LEAVES)) {
					continue;
				}
				due.add(pos);
			}
		}
		return due;
	}

	private BlockPos nextDig(int y) {
		Map<BlockPos, Integer> overCave = several ? Map.of() : overCave(y);
		BlockPos best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos pos : due(y)) {
			if (terrain.digger != null && terrain.digger.pending(pos)) {
				continue;
			}
			// Close to the player, close to the last block to save turning, and the block underfoot last.
			double score = Math.sqrt(pos.distToCenterSqr(terrain.player.position()));
			if (last != null) {
				score += 0.4 * Math.sqrt(pos.distSqr(last));
			}
			if (terrain.underfoot(pos)) {
				score += 100;
			}
			// Over a cave the furthest go first, whatever the distance, so it never cuts itself off.
			score -= 1000 * overCave.getOrDefault(pos, 0);
			if (score < bestScore) {
				bestScore = score;
				best = pos;
			}
		}
		return best;
	}

	/**
	 * The blocks of this layer with a deep drop below them, and how many steps they are from firm ground: the stairs, a
	 * ledge or a part with something underneath. Digging the furthest first keeps the rest connected to it.
	 */
	private Map<BlockPos, Integer> overCave(int y) {
		Map<BlockPos, Integer> steps = new HashMap<>();
		ArrayDeque<BlockPos> next = new ArrayDeque<>();
		Set<BlockPos> hanging = new HashSet<>();
		for (int x = minX - 1; x <= maxX + 1; x++) {
			for (int z = minZ - 1; z <= maxZ + 1; z++) {
				BlockPos pos = new BlockPos(x, y, z);
				if (!terrain.floor(pos) || !terrain.passable(pos.above()) || !terrain.passable(pos.above(2)) || !nearRegion(pos)) {
					continue;
				}
				if (inColumn(pos) && !isStep(pos) && !terrain.groundWithin(pos, Terrain.SAFE_DROP)) {
					hanging.add(pos);
				} else {
					steps.put(pos, 0);
					next.add(pos);
				}
			}
		}
		if (hanging.isEmpty()) {
			return Map.of();
		}
		if (next.isEmpty()) {
			// Nothing firm to go back to, so it picks a spot and sticks to it.
			if (lastSpot == null || !hanging.contains(lastSpot)) {
				lastSpot = terrain.feet().below();
			}
			steps.put(lastSpot, 0);
			next.add(lastSpot);
		}
		while (!next.isEmpty()) {
			BlockPos pos = next.poll();
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos beside = pos.relative(side);
				if (hanging.contains(beside) && !steps.containsKey(beside)) {
					steps.put(beside, steps.get(pos) + 1);
					next.add(beside);
				}
			}
		}
		return steps;
	}

	/** Ore that needs a better pickaxe than there is waits until there is one. */
	private boolean wouldWaste(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return Terrain.ore(state) && bag.pickaxeUses() > 0 && !bag.canHarvest(state);
	}

	private void work() {
		BlockPos pos = job.pos;
		switch (job.kind) {
			case FILL -> {
				if (terrain.mason != null && terrain.mason.lay(plugs())) {
					pilot.controls.jump |= deepInWater();
					return;
				}
				if (!terrain.liquid(pos)) {
					liquidWalks = 0;
					moved();
					job = null;
				} else {
					fill(pos);
				}
			}
			case STEP -> {
				if (solidStep(pos)) {
					moved();
					job = null;
				} else {
					fill(pos);
				}
			}
			case MEND -> mend(pos);
			case DIG -> dig(pos);
		}
	}

	/**
	 * Puts back a step from the one below it, across open space: leans over the edge while sneaking to place a block beside
	 * the good step, and puts the missing one on top of that.
	 */
	private void mend(BlockPos step) {
		if (solidStep(step)) {
			moved();
			job = null;
			if (stairsWhole() && home.supplies() != null) {
				home.supplies().tryAgain();
			}
			return;
		}
		BlockPos good = stairs.stepAt(step.getY() - 1);
		BlockPos strut = step.below();
		if (!solidStep(good) || bag.count(Bag::scaffold) == 0) {
			giveUp();
			return;
		}
		if (!terrain.underfoot(good) || Math.abs(terrain.player.getY() - good.getY() - 1) > 0.1) {
			if (!approach(step, PathSearch.at(good.above()), true, Bag::scaffold)) {
				giveUp();
			}
			return;
		}
		pilot.controls.sneak = true;
		if (!terrain.floor(strut)) {
			Direction side = Direction.getApproximateNearest(strut.getX() - good.getX(), 0, strut.getZ() - good.getZ());
			if (terrain.aimAt(good, side) == null) {
				pilot.controls.forward = Controls.turn(terrain.player, side.toYRot(), 30f);
			} else {
				struts.add(strut);
				hands.useOn(good, side, Bag::scaffold);
			}
		} else if (walker.center(good.above(), 0.15)) {
			if (!terrain.passable(step)) {
				if (hands.dig(step) == Hands.Result.FAILED) {
					giveUp();
				}
			} else if (hands.useOn(strut, Direction.UP, Bag::scaffold) == Hands.Result.FAILED) {
				giveUp();
			}
		}
	}

	private void fill(BlockPos pos) {
		if (bag.count(Bag::scaffold) == 0) {
			giveUp();
			return;
		}
		boolean clearFirst = !terrain.state(pos).canBeReplaced() || terrain.occupied(pos);
		Hands.Result result = clearFirst ? hands.dig(pos) : hands.fill(pos, Bag::scaffold);
		if (result == Hands.Result.FAILED) {
			if (job.kind == Kind.FILL && !clearFirst) {
				giveUp();
				return;
			}
			PathSearch.Goal goal = clearFirst ? PathSearch.see(terrain, pos, null, true) : PathSearch.fill(terrain, List.of(pos));
			if (!approach(pos, goal, true, Bag::scaffold)) {
				giveUp();
			}
		}
	}

	private void dug(BlockPos pos) {
		mined++;
		missesInARow = 0;
		last = pos;
		moved();
		job = null;
	}

	private void dig(BlockPos pos) {
		if (terrain.state(pos).isAir()) {
			dug(pos);
			return;
		}
		if (!terrain.mayBreak(pos)) {
			// Something changed, for example water flowed in next to it. It gets picked again once that is dealt with.
			job = null;
			return;
		}
		boolean underfoot = terrain.underfoot(pos);
		if (wave != NO_WAVE) {
			boolean inWave = together.contains(pos);
			if (tripDue() || (inRow ? terrain.digger.asked(pos) : terrain.digger.pending(pos) && (inWave || !terrain.digger.busyWith(pos)))) {
				job = null;
				return;
			}
			if (inRow && onRows() && follow(pos, inWave) || inWave) {
				return;
			}
			if (bag.pickaxeUses() == 0 && terrain.state(pos).requiresCorrectToolForDrops()) {
				// The last pickaxe wore out on the blocks before.
				job = null;
				return;
			}
			// On a pillar it goes down with it. Looking for another place first would mean jumping down and climbing up again.
			if ((underfoot ? !standOn.contains(pos) && !pillar.stuck() : !terrain.digger.reaches(pos)) && goTo(pos)) {
				return;
			}
		}
		if (terrain.digger != null && logs.contains(pos)) {
			terrain.digger.want(logs.stream().filter(log -> terrain.digger.reaches(log) && terrain.mayBreak(log) && !terrain.underfoot(log)).toList());
		}
		if (underfoot && (standOn.contains(pos) || pillar.stuck())) {
			underfoot = !terrain.groundWithin(pos, terrain.maxDrop);
			if (underfoot) {
				giveUp();
				return;
			}
		}
		if (underfoot || hands.dig(pos) == Hands.Result.FAILED) {
			if (!approach(pos, PathSearch.see(terrain, pos, null, true), true, Bag::scaffold)) {
				giveUp();
			}
		}
	}

	// ---- Getting around ----

	private void enter(Stage next) {
		Pilot.debug("stage " + next + " at " + terrain.feet());
		trek.cancel();
		if (passage != null) {
			passage.cancel();
		}
		walker.cancel();
		job = null;
		wave = NO_WAVE;
		stripping = false;
		stage = next;
		starting = false;
		bedTicks = 0;
		if (next == Stage.REMOVE_STAIRS) {
			skipped.clear();
		}
		boolean trip = next == Stage.SUPPLY || next == Stage.TO_BED || next == Stage.CLAIM || next == Stage.BACK;
		BlockPos bed = home.deepBed();
		boolean in = passage != null && passage.standingIn();
		boolean here = !in && home.atDeep(terrain.feet());
		direct = next == Stage.TO_BASE || (next == Stage.BACK && here) || (next == Stage.TO_BED && bed != null && terrain.feet().getY() <= bed.getY() + 1);
		if (next == Stage.BACK && here) {
			floorLeft = Deep.floor(terrain, minX, minZ, maxX, maxZ);
		}
		walker.highest = direct ? CLIMB_TO_CHESTS : Walker.HIGHEST;
		boolean back = next == Stage.BACK && !direct;
		boolean cave = passage == null ? terrain.feet().getY() < stairs.landing.getY() - CAVE_DEPTH
				: !in && !inColumn(terrain.feet()) && terrain.feet().getY() < passage.ground() - CAVE_DEPTH;
		fromCave = back && cave;
		byPassage = back && passage != null && !cave && !inColumn(terrain.feet())
				&& (in || (!soft() && passage.ground() - floor() > Terrain.SAFE_DROP + 1));
		if (byPassage) {
			passage.down(floor() + 1);
		}
		terrain.use(direct ? directWay() : fromCave ? wayIn() : trip ? home.trip() : workRules());
		if (next == Stage.DESCEND) {
			lookForWay();
		}
	}

	private void travel(PathSearch.Goal goal, BlockPos around, Stage next) {
		if (!trek.active()) {
			// Inside the pit it may stack blocks to get up. It only digs when there is no other way.
			trek.start(goal, around, stage == Stage.TO_STAIRS || (direct && stage != Stage.BACK), true);
		}
		Hands.Result result = trek.tick();
		if (result == Hands.Result.DONE) {
			if (stage == Stage.BACK) {
				arrived();
			} else {
				enter(next);
			}
		} else if (result == Hands.Result.FAILED) {
			if (direct && stage == Stage.BACK) {
				if (soft() && !terrain.soft) {
					// First it looked for the blocks it came up on, to take them away on its way down.
					terrain.maxDrop = ANY_DROP;
					terrain.soft = true;
				} else {
					direct = false;
					fromCave = true;
					terrain.use(wayIn());
				}
				return;
			}
			if (fromCave) {
				Pilot.debug("no way into the pit from here, trying over the surface");
				fromCave = false;
				terrain.use(home.trip());
				return;
			}
			if (!terrain.feet().equals(rodeTo) && pillar.stuck()) {
				Pilot.debug("on a pillar at " + terrain.feet() + ", mining it down");
				riding = true;
				terrain.use(rideRules());
				return;
			}
			if (stage == Stage.TO_BASE || (stage == Stage.TO_BED && home.deepBed() != null)) {
				noWayDown(around);
				return;
			}
			if (stage == Stage.BACK && home.atDeep(terrain.feet())) {
				way = Way.AROUND;
				enter(Stage.DESCEND);
				return;
			}
			if (stage == Stage.BACK) {
				end(Outcome.BLOCKED, String.format("I couldn't find a way into the chunk at x %d, z %d. Stand in it and start again.", minX, minZ));
				return;
			}
			if (starting) {
				end(Outcome.STOPPED, "I can't get to the bed at " + around.toShortString() + ", so you wouldn't respawn there if something goes wrong."
						+ " I open wooden and copper doors, but not iron doors, trapdoors or fence gates. Make a way in and start again.");
				return;
			}
			if (stage == Stage.TO_STAIRS) {
				home.supplies().putOff();
			}
			if (stage == Stage.TO_BED) {
				pilot.say("I couldn't reach the bed to set your respawn point there.");
				home.bedClaimed();
			}
			enter(stage == Stage.TO_BED ? Stage.BACK : Stage.CLEAR);
		}
	}

	/** The bed or the chests down there can't be reached the way it tried. */
	private void noWayDown(BlockPos where) {
		if (stage == Stage.TO_BASE) {
			if (!onlyDirect && downInPit() && (passage != null || stairsWhole())) {
				if (passage != null) {
					goUp(Stage.SUPPLY);
				} else {
					enter(Stage.TO_STAIRS);
				}
				return;
			}
			if (!saidNoWay) {
				saidNoWay = true;
				pilot.say("I couldn't get to the chests at " + where.toShortString() + ". I'll try again later.");
			}
			home.supplies().putOff();
		} else if (direct) {
			if (!saidNoBed) {
				saidNoBed = true;
				pilot.say("I couldn't reach the bed at " + where.toShortString() + " to set your respawn point there. Going on without it.");
			}
		} else {
			pilot.say("The bed at " + where.toShortString() + " is down in the ground. I'll set your respawn point there when I get to it.");
		}
		enter(Stage.CLEAR);
	}

	private PathSearch.Goal wayBack() {
		if (stairs != null && layer <= stairs.landing.getY() && solidStep(stairs.landing)) {
			return PathSearch.at(stairs.landing.above());
		}
		return PathSearch.within(this::nearRegion, middle());
	}

	/** The bed is only there to respawn at. The first click sets that, at any time of day and even with monsters around. */
	private void claim() {
		BlockPos bed = home.bed();
		if (bed != null && home.claimBed() && ++bedTicks <= CLAIM_TICKS) {
			// Aim all the time, click once a second.
			hands.use(bed, bedTicks % 20 == 10);
			return;
		}
		if (bed != null) {
			home.bedClaimed();
		}
		// Started again with full boxes, or with one still standing here: that comes first.
		boolean unload = !begunDown && home.supplies() != null && (home.supplies().unloadDue() || home.supplies().unloads() && packer.stuffed());
		boolean look = !unload && !begunDown && home.hasChests() && packer.wantsBoxes() && home.supplies().onlyChests();
		enter(unload || look ? Stage.SUPPLY : Stage.BACK);
	}

	/** At night the click also puts the player to bed. Gets up again right away. */
	@Override
	void asleep() {
		home.bedClaimed();
		if (asleepTicks++ % GET_UP_AGAIN == 0) {
			terrain.player.connection.send(new ServerboundPlayerCommandPacket(terrain.player, ServerboundPlayerCommandPacket.Action.STOP_SLEEPING));
		}
	}

	@Override
	void awake() {
		asleepTicks = 0;
	}

	// ---- Finishing ----

	/** Climbs out while taking down the steps below. */
	private void removeStairs() {
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				skipped.add(removing);
			}
			return;
		}
		BlockPos target = nextRemoval();
		if (target == null) {
			if (triedLeaving || !inColumn(terrain.feet()) || terrain.feet().getY() > stairs.landing.getY()) {
				finishUp();
			} else {
				enter(Stage.LEAVE);
			}
			return;
		}
		if (!target.equals(removing) && removed.merge(target, 1, Integer::sum) > TIMES_REMOVED) {
			Pilot.debug("leaving " + target.toShortString() + " alone, it was taken away " + TIMES_REMOVED + " times already");
			skipped.add(target);
			return;
		}
		removing = target;
		if (clearOf(terrain.feet(), target) && !terrain.underfoot(target) && terrain.aimAt(target, null) != null
				&& hands.dig(target) != Hands.Result.FAILED) {
			return;
		}
		PathSearch.Goal view = PathSearch.see(terrain, target, null, true);
		PathSearch.Goal goal = new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return clearOf(pos, target) && view.reached(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return view.estimate(pos);
			}
		};
		if (!approach(target, goal, false, Bag::scaffold)) {
			skipped.add(target);
		}
	}

	/** Gets out of the pit when the stairs did not lead all the way up, then takes away what it can from there. */
	private void leave() {
		if (!walker.active()) {
			triedLeaving = true;
			walker.start(PathSearch.at(stairs.landing.above()), true, Bag::scaffold);
		}
		Hands.Result result = walker.tick();
		if (result == Hands.Result.DONE) {
			enter(Stage.REMOVE_STAIRS);
		} else if (result == Hands.Result.FAILED) {
			finishUp();
		}
	}

	/** The lowest step or climbing block still there. What holds a step up can only be reached once that step is gone. */
	private BlockPos nextRemoval() {
		BlockPos lowest = null;
		for (int y = bottom; y <= stairs.landing.getY() + 1 && lowest == null; y++) {
			BlockPos pos = stairs.stepAt(y);
			BlockPos under = stairs.stepAt(y - 1);
			BlockPos strut = under == null ? null : under.below();
			if (strut != null && struts.contains(strut) && removable(strut) && !solidStep(under)) {
				lowest = strut;
			} else if (pos != null && removable(pos)) {
				lowest = pos;
			}
		}
		for (BlockPos pos : terrain.placed) {
			if (removable(pos) && (lowest == null || pos.getY() < lowest.getY())) {
				lowest = pos;
			}
		}
		return lowest;
	}

	/**
	 * Standing higher up the stairs, or outside the chunk, so removing the step does not cut off the way out. Outside but further
	 * down is a cave or another pit: from there it would build itself a way back to the stairs, take that away again, and so on.
	 */
	private boolean clearOf(BlockPos feet, BlockPos step) {
		return inColumn(feet) ? isStep(feet.below()) && feet.getY() > step.getY() + 1 : feet.getY() >= stairs.landing.getY();
	}

	private void finishUp() {
		for (BlockPos pos : blocks()) {
			if (inColumn(pos) && counts(pos, terrain.state(pos), true)) {
				if (++left <= 40) {
					Pilot.debug("left behind " + pos.toShortString() + " " + Terrain.id(terrain.state(pos)) + (isStep(pos) ? " (step)" : ""));
				}
			}
		}
		end(Outcome.CLEARED, (left == 0 ? "Done: the chunk is cleared."
				: String.format("Done, except for %,d %s that I couldn't reach or that hold back water or lava.", left, left == 1 ? "block" : "blocks"))
				+ (downInPit() ? " I'm still down in the pit." : ""));
	}
}
