package schematicpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ConcretePowderBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SculkSensorBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Builds a schematic from start to finish. It never keeps a list of what it did: the world is compared with the
 * schematic, and whatever differs is what is left to do. That is also how it carries on after a stop.
 */
final class BuildTask extends Task {
	private enum Stage { SURVEY, CHESTS, CLEAR, BUILD, CLEANUP, LEAVE }

	private enum Kind { DIG, PLACE, USE }

	/** What to do next at one position. use is set for USE, job for PLACE. */
	private record Step(Kind kind, Placer.Job job, Rules.Use use) { }

	private static final int SURVEY_PER_TICK = 40000;
	private static final int NEAREST = 200;
	private static final int TARGETS = 40;
	private static final int MAX_TRIES = 6;
	/** For so few it is worth looking first whether there is any place to stand at all, and for no longer than this. */
	private static final int FEW_TARGETS = 4;
	private static final long LOOK_NANOS = 30_000_000;
	/** Tuning a note block takes up to 24 clicks. */
	private static final int MAX_USES = 60;
	private static final int MAX_SUPPORTS = 12;
	private static final int MAX_CYCLES = 8;
	private static final int MAX_WALKS = 60;
	private static final int MAX_POCKET = 12;
	private static final int MAX_ROOM = 20000;
	private static final String UNSTABLE = "it does not stay the way it was placed";
	private static final String FLOODED = "water or lava I could not fill in";
	private static final String FALLS = "it would fall down, because nothing is meant to be under it";
	private static final String LISTENS = "it would hear me and set off the TNT, so put it there yourself at the very end";
	/** Reasons that stay true however often it tries. */
	private static final Set<String> FINAL = Set.of(UNSTABLE, FLOODED, FALLS, LISTENS);
	private static final int HEARING = 16;
	private static final int MAX_LEAVES = 2;
	private static final int MAX_STACKS = 18;
	private static final int MAX_SPARES = 8;
	/** Higher than this, climbing blocks are fetched before starting. */
	private static final int CLIMB_HEIGHT = 4;
	private static final int MIN_SCAFFOLD = 6;
	/** A climb higher than this needs more than the usual handful of blocks. */
	private static final int LONG_CLIMB = 40;
	/** How much lower than the top of a climbing column the way to it may lead. */
	private static final int HIGH_UP = 8;
	private static final int ONE_CLIMB = 6;
	private static final int ONE_GROUP = 8;
	private static final int ROOM_TO_TOP_UP = 10;
	/** So far above the ground that every trip down is worth avoiding. */
	private static final int ALOFT = 10;
	private static final int MAX_TOP_UPS = 40;
	private static final int MAX_CHEST_TRIES = 5;
	/** Free slots worth having before a load for a tall build is fetched. */
	private static final int ROOMY = 24;
	private static final int MAX_TOSSING = 100;
	private static final int MAX_CLIMB = 320;
	private static final double FAR = 40;
	/** The land this close is always sent, only not always at once. */
	private static final double CHUNK_NEAR = 30;
	private static final int LOADING_PAUSE = 10;
	private static final int MAX_LOADING = 30;
	private static final int TEMP_CHAIN = 40;
	private static final double REACH = 5.6;
	private static final double LONG_REACH = 6.2;
	private static final int ROUGH_DROP = 5;
	private static final float ROUGH_HEALTH = 12;
	private static final int MAX_CLEANUP_CLIMBS = 12;
	private static final int MAX_CLEANUP_WALKS = 40;
	private static final int MAX_CLEANUP_FETCHES = 8;
	private static final int HUNGRY = 14;
	private static final float HURT = 10;
	private static final int FOOD_LOAD = 16;

	private final Project project;
	private final Blueprint plan;
	private final Supply supply = new Supply();
	private final int total;
	/** Water dries up as soon as it is poured, as in the Nether. */
	private final boolean dry;

	private Stage stage = Stage.SURVEY;
	private int cursor;
	private boolean surveyed;
	private int cycles;
	private int lastLeft = Integer.MAX_VALUE;
	private boolean lookedInChests;
	private boolean lookedInFurnaces;

	/** Positions to work on by build order: main blocks layer by layer, then doors, switches, and water. */
	private final TreeMap<Integer, Set<BlockPos>> todo = new TreeMap<>();
	private final Map<BlockPos, Integer> todoKey = new HashMap<>();
	/** Positions to clear, highest first. */
	private final TreeMap<Integer, Set<BlockPos>> digs = new TreeMap<>(Comparator.reverseOrder());
	private final Set<BlockPos> digSet = new HashSet<>();
	/** Water and lava that has to go. It is filled in layer by layer with the rest, and the filling is dug out once it is dry around it. */
	private final Set<BlockPos> plugs = new LinkedHashSet<>();

	private final Set<BlockPos> fills = new HashSet<>();
	/** Should be air, but water or lava from outside the build runs in there. */
	private final Set<BlockPos> drowned = new HashSet<>();
	/** Concrete powder that water has turned to concrete, which is as close as the game lets it get. */
	private final Set<BlockPos> hardened = new HashSet<>();
	private final Map<BlockPos, Boolean> open = new HashMap<>();
	private final Set<BlockPos> unseen = new LinkedHashSet<>();
	/** Chests and other things with contents that stand in the way. They are never broken. */
	private final Set<BlockPos> kept = new HashSet<>();
	private final Set<BlockPos> deferred = new HashSet<>();
	private final Map<BlockPos, String> hopeless = new LinkedHashMap<>();
	private final Map<BlockPos, Integer> tries = new HashMap<>();
	/** How often a block of its own came out facing the wrong way. */
	private final Map<BlockPos, Integer> crooked = new HashMap<>();
	/** Blocks this run put down, which it may also take away again even if they can hold things. */
	private final Set<BlockPos> own = new HashSet<>();
	private final Map<Item, String> cannotGet = new LinkedHashMap<>();
	private final Set<Item> retried = new HashSet<>();
	private final Set<String> buried = new HashSet<>();
	private final Map<BlockState, Rules.Cost> costs = new HashMap<>();

	private BlockPos digging;
	private BlockPos current;
	private Step step;
	private Placer.Click click;
	private BlockState before;
	private Vec3 from;
	private int waited = -1;
	private BlockPos leanFrom;
	private Direction leanSide;
	private int idleArrivals;
	/** Places to stand that should have worked for the positions in hand and did not. */
	private final Set<BlockPos> badSpots = new HashSet<>();
	private final Set<BlockPos> uncovered = new HashSet<>();
	/** Extra rails that keep two tracks apart while they are laid. They count as scaffolding. */
	private final Set<BlockPos> stoppers = new HashSet<>();
	/** The whole track each rail of the drawing belongs to. */
	private final Map<BlockPos, Set<BlockPos>> tracks = new HashMap<>();
	private final Map<Set<BlockPos>, Boolean> startable = new IdentityHashMap<>();
	/** On which sides of a position a temporary block was tried since the last survey, and how many of them did not help. */
	private final Map<BlockPos, Set<Direction>> propped = new HashMap<>();
	private int uselessSupports;
	private final Map<BlockPos, Integer> uses = new HashMap<>();
	/** Blocks in place that are not quite as drawn in a way this mod does not set, by block and detail. */
	private final Map<String, Integer> details = new TreeMap<>();
	private final Map<String, BlockPos> detailAt = new HashMap<>();
	private BlockPos cleanupLast;
	private int cleanupArrivals;
	private int settling;
	private List<BlockPos> heading = List.of();
	private final ArrayDeque<BlockPos> temps = new ArrayDeque<>();
	/** 0: walk and climb. 1: also hold blocks up with temporary ones. 2: also dig a way through what is built. */
	private int effort;
	private boolean progressed;
	/** The layer the last walk was for. */
	private Integer picked;
	/** So wide that going over the whole site for every single layer takes most of the time. Then it is built piece by piece, a few layers at once. */
	private final boolean wide;
	private static final int BROAD = 24;
	private static final int TILE = 16;
	private static final int SLAB = 4;
	/** A floor over a good part of the site. What stands on it is built from on top of it. */
	private static final double DENSE = 0.35;
	private static final int COUNTABLE = 8_000_000;
	/** For each layer which few it belongs to, and which of those it is. */
	private final int[] slabs;
	private final int[] rungs;
	private int across;
	private int tiles;
	/** Places to work from do at least so many blocks, unless there is none like that close by. */
	private static final int COVER = 16;
	private static final int LOOKS = 6;
	/** With something lacking it only goes on elsewhere for so many blocks, or for what is close by. */
	private static final int WORTH_IT = 24;
	private static final double NEAR_BY = 10;
	private int least = 1;
	/** What it can do from where the walk ends. */
	private List<BlockPos> served = List.of();
	private BlockPos servedFrom;
	/** What it could still place from where it is. */
	private int placeable;
	private boolean scaffoldTried;
	private int placedCount;
	private int cleanupTries;
	private int cleanupClimbs;
	private int cleanupWalks;
	private int cleanupFetches;
	private int cleanupLeast = Integer.MAX_VALUE;
	private BlockPos farAway;
	private final Set<BlockPos> cleanupSkipped = new HashSet<>();
	private final Set<BlockPos> cleanupLater = new HashSet<>();
	private final Set<BlockPos> cleanupOld = new HashSet<>();
	private boolean cleanupHard;
	private final List<BlockPos> explosives = new ArrayList<>();
	private int leaves;
	private final Map<BlockState, Integer> stillWanted = new HashMap<>();
	private Map<Item, Integer> need;
	/** Null when blocks are placed one by one. */
	private final Fast fast;
	/** What was placed quickly and the server has not answered yet, with when that was. */
	private final Map<BlockPos, Integer> unsure = new LinkedHashMap<>();
	private Set<Item> parts;
	/** Things to make other things with, for the whole build and for the tools it takes. */
	private final Map<Item, Integer> planned = new HashMap<>();
	/** Items that are in a chest but did not come out of it. */
	private final Set<Item> stuckInChest = new HashSet<>();
	private final Map<Item, Integer> failures = new HashMap<>();
	private boolean triedHome;

	/** Climbing blocks of earlier runs that were not looked at yet, with what they were. */
	private final Map<BlockPos, String> earlier;
	private Set<BlockPos> noted = Set.of();

	private final Pools pools;
	/** How long a pool may take to fill up a little more. */
	private static final int SETTLING = 100;

	private Task sub;
	private Item subItem;
	private int subBefore;
	private int subPacked;
	private Runnable restore;

	BuildTask(Pilot pilot, Project project) {
		super(pilot);
		this.project = project;
		this.plan = project.blueprint(pilot.mc);
		this.dry = driesUp(pilot.mc);
		this.total = plan.totals().entrySet().stream().filter(e -> !e.getKey().isAir()).mapToInt(Map.Entry::getValue).sum();
		this.fast = project.fast() ? new Fast(pilot.mc, terrain, hands.placer, pilot.tricks.on(Tricks.Kind.REACH)) : null;
		this.earlier = new HashMap<>(project.scaffold);
		terrain.placed.addAll(project.scaffold.keySet());
		terrain.wanted = plan::wantsBlock;
		// Someone may have filled or emptied them since the last run.
		project.chests.replaceAll((pos, contents) -> null);
		// Whole stacks, and one more for the work at the top of something tall, where every trip takes minutes.
		bag.keepScaffold = Math.min((plan.sizeY + 24 + 63) / 64 * 64 + (plan.sizeY > LONG_CLIMB ? 64 : 0), MAX_CLIMB + 64);
		if (flies() && bag.keepScaffold > LIGHT) {
			unburdened = bag.keepScaffold - LIGHT;
			bag.keepScaffold = LIGHT;
		}
		if (plan.totals().keySet().stream().anyMatch(s -> s.is(Blocks.TNT))) {
			for (int i = 0; i < plan.volume(); i++) {
				if (plan.at(i) != null && plan.at(i).is(Blocks.TNT)) {
					explosives.add(plan.pos(i));
				}
			}
		}
		// Candles that hang in the air are put up from below, layer by layer. And tracks grow from one end to the other, which goes through several pieces.
		this.wide = fast != null && Math.max(plan.sizeX, plan.sizeZ) > BROAD && plan.totals().keySet().stream().noneMatch(Rails::is) && !hovers();
		// The froglight farm was not wide, and for its 32 walls it took deepslate out of the chest and put it back for ever.
		supply.shelvesFirst = true;
		this.slabs = new int[plan.sizeY];
		this.rungs = new int[plan.sizeY];
		slice();
		this.pools = new Pools(plan, terrain.level);
		if (pools.size() > 0) {
			Pilot.debug("pools of " + pools.size() + " take " + pools.seeds() + " buckets");
		}
		terrain.armed = !explosives.isEmpty();
		terrain.ground = plan.corner.getY();
		pilot.site = p -> p.getX() >= plan.corner.getX() - 1 && p.getY() >= plan.corner.getY() - 1 && p.getZ() >= plan.corner.getZ() - 1
				&& p.getX() <= plan.far().getX() + 1 && p.getY() <= plan.far().getY() + 1 && p.getZ() <= plan.far().getZ() + 1;
		buildPolicy();
		bag.reserve = item -> planned.getOrDefault(item, 0) + needed(item);
		// With a worn elytra as well. Without this it never looked at the map, and said nothing about it.
		abroad = flies() || pilot.wings.mendable() ? Abroad.of(pilot, project, plan.corner.offset(plan.sizeX / 2, 0, plan.sizeZ / 2)) : null;
		supply.abroad = abroad;
		if (abroad != null) {
			abroad.mends = true;
		}
		supply.stays = terrain.level.dimension() != net.minecraft.world.level.Level.OVERWORLD;
		supply.never = project.blacklist();
		measure();	}

	/** Climbing blocks it carries with an elytra, for the odd step, and how many fewer than without one. */
	private static final int LIGHT = 64;
	private int unburdened;
	/** Has flown down for the next trip already, and is still up there. */
	private boolean flown;

	/** Gets everywhere through the air. */
	private boolean flies() {
		return pilot.wings.ready();
	}

	/** The elytra does not last any longer, so from now on it takes blocks to climb with. */
	private void burden() {
		if (unburdened > 0 && !flies() && terrain.player.containerMenu == terrain.player.inventoryMenu) {
			bag.keepScaffold += unburdened;
			climbers += unburdened;
			unburdened = 0;
			scaffoldTried = false;
		}
	}

	/** Puts the layers into groups of a few that are built together. */
	private void slice() {
		across = (plan.sizeX + TILE - 1) / TILE;
		tiles = across * ((plan.sizeZ + TILE - 1) / TILE);
		int[] blocks = new int[plan.sizeY];
		int layer = plan.sizeX * plan.sizeZ;
		for (int i = 0; wide && plan.volume() <= COUNTABLE && i < plan.volume(); i++) {
			blocks[i / layer] += plan.at(i) != null && !plan.at(i).isAir() ? 1 : 0;
		}
		int start = 0;
		for (int y = 1; y < plan.sizeY; y++) {
			boolean floor = blocks[y] > DENSE * layer && y - start > 1;
			slabs[y] = slabs[y - 1];
			if (floor || y - start == SLAB) {
				slabs[y]++;
				start = y;
			}
			rungs[y] = y - start;
		}
		if (wide) {
			Pilot.debug("wide site of " + tiles + " pieces, layers in groups " + java.util.Arrays.toString(slabs) + ", blocks in them " + java.util.Arrays.toString(blocks));
		}
	}

	/** Where a position comes in the order of the work. */
	private int order(BlockPos pos, int group, int part) {
		int y = pos.getY() - plan.corner.getY();
		if (!wide) {
			return group << 24 | y << 2 | part;
		}
		int row = (pos.getZ() - plan.corner.getZ()) / TILE;
		int column = (pos.getX() - plan.corner.getX()) / TILE;
		// To and fro, and the next layers begin where the last ones ended.
		int tile = row * across + (row % 2 == 0 ? column : across - 1 - column);
		return group << 24 | (slabs[y] * tiles + (slabs[y] % 2 == 0 ? tile : tiles - 1 - tile)) << 4 | rungs[y] << 2 | part;
	}

	/** The same for everything that is built together. */
	private int bay(int key) {
		return wide ? (key >> 24) << 16 | ((key & 0xffffff) >> 4) / tiles : key;
	}

	/** The lowest layer of those a piece of work belongs to, for the ledger of the tests. */
	int layers(int key) {
		int slab = wide ? ((key & 0xffffff) >> 4) / tiles : (key & 0xffffff) >> 2;
		int low = 0;
		while (wide && low < slabs.length - 1 && slabs[low] != slab) {
			low++;
		}
		return (key >> 24) * 1000 + (wide ? low : slab);
	}

	/** Where the feet are on the land around the site, or UNKNOWN. */
	private int rim = UNKNOWN;
	private static final int UNKNOWN = Integer.MIN_VALUE;
	/** So far below the land around, the bottom of the site is a pit with no way out on foot. */
	private static final int PIT = 4;
	private static final int SIDES_LOOKED_AT = 4;

	/** Looks how high the land lies all around. The middle one of many places, because one may be a tree and another a hole. */
	private void measure() {
		if (rim != UNKNOWN) {
			return;
		}
		List<Integer> heights = new ArrayList<>();
		BlockPos near = plan.corner.offset(-3, 0, -3);
		BlockPos far = plan.far().offset(3, 0, 3);
		for (int i = 0; i <= SIDES_LOOKED_AT; i++) {
			int x = near.getX() + (far.getX() - near.getX()) * i / SIDES_LOOKED_AT;
			int z = near.getZ() + (far.getZ() - near.getZ()) * i / SIDES_LOOKED_AT;
			for (BlockPos at : List.of(near.atY(0).offset(x - near.getX(), 0, 0), far.atY(0).offset(x - far.getX(), 0, 0), near.atY(0).offset(0, 0, z - near.getZ()), far.atY(0).offset(0, 0, z - far.getZ()))) {
				if (terrain.loaded(at)) {
					heights.add(terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, at.getX(), at.getZ()));
				}
			}
		}
		if (heights.size() <= SIDES_LOOKED_AT) {
			return;
		}
		heights.sort(null);
		rim = heights.get(heights.size() / 2);
		if (sunken()) {
			// Every trip out of the pit takes some.
			if (unburdened > 0) {
				unburdened += 64;
			} else {
				bag.keepScaffold += 64;
			}
			Pilot.debug("the site goes down to " + plan.corner.getY() + ", the land around lies at " + rim);
		}
	}

	/** There are rooms under the ground. */
	private boolean sunken() {
		return rim != UNKNOWN && rim - plan.corner.getY() >= PIT;
	}

	/** Down in a pit. There climbing blocks may stand where the build wants a block, as there may be no other place for them. */
	private boolean inPit(BlockPos pos) {
		return sunken() && pos.getY() < rim && plan.inside(pos);
	}

	static boolean driesUp(net.minecraft.client.Minecraft mc) {
		return mc.level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, mc.player.position());
	}

	private int lodgedAt = -1;
	private boolean lodged;

	/** With an animal in the same hole nothing can be stacked up in there, so the only way out is through the wall. */
	private boolean aside(BlockPos pos) {
		BlockPos feet = terrain.feet();
		if (Math.abs(pos.getX() - feet.getX()) + Math.abs(pos.getZ() - feet.getZ()) != 1 || pos.getY() < feet.getY() || pos.getY() > feet.getY() + 1 || pilot.site.test(pos)) {
			return false;
		}
		if (lodgedAt != age) {
			lodgedAt = age;
			lodged = terrain.shared(feet);
		}
		return lodged;
	}

	/** While building, only what is in the way inside the schematic's bounds may be broken, and scaffolding. */
	private void buildPolicy() {
		terrain.bounds = p -> true;
		// Snow outside the bounds gives way to climbing blocks, like grass does.
		terrain.forbidden = p -> !digSet.contains(p) && !terrain.placed.contains(p) && !(effort >= 2 && ownBlock(p)) && !(terrain.deepSnow(p) && !plan.wantsBlock(p)) && !aside(p);
		terrain.extraBreakable = p -> digSet.contains(p) || (effort >= 2 && ownBlock(p));
		terrain.wetBreakable = p -> digSet.contains(p) && !soaked(p) || terrain.placed.contains(p);
		terrain.placeCost = p -> narrow(p) || falls(p) ? 400 : plan.wantsBlock(p) ? 60 : 0;
		terrain.digCost = p -> plan.wantsBlock(p) && !digSet.contains(p) && !terrain.placed.contains(p) ? glass(terrain.state(p)) ? 400 : 60 : 0;
		terrain.ownContainer = own::contains;
		terrain.doorway = plan::wantsBlock;
		terrain.noClimbing = p -> false;
		terrain.fleeting = p -> sweeps() && digSet.contains(p);
		walker.spared = this::opens;
		walker.far = null;
		walker.limit = this::spare;
	}

	/** Inside a shaft one block wide. A climbing block there hides what belongs below it, and taking it out again means going down with no way back. */
	private boolean narrow(BlockPos pos) {
		BlockState want = plan.want(pos);
		if (want == null || want.isCollisionShapeFullBlock(terrain.level, pos)) {
			return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = pos.relative(side);
			BlockState wall = plan.want(beside);
			if (wall == null || !wall.isCollisionShapeFullBlock(terrain.level, beside)) {
				return false;
			}
		}
		return true;
	}

	/** Is lost when it is dug, with most tools. */
	private static boolean glass(BlockState state) {
		return Terrain.id(state).contains("glass");
	}

	/**
	 * A finished block that can be taken out and put back without losing it. Glass is not one, but when it is shut in, the way out may
	 * lead through that as well: between new windows and old walls that are not in the plan, there was nothing else it could dig.
	 */
	private boolean ownBlock(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return plan.wantsBlock(pos) && !state.isAir() && !state.hasBlockEntity() && (stage == Stage.LEAVE || !glass(state))
				&& !Terrain.id(state).endsWith("ice") && bag.canHarvest(state) && (stage == Stage.LEAVE || !PRECIOUS.matcher(Terrain.id(state)).find());
	}

	/** What one drops may land where nobody gets at it, and these take a mine, the Nether or worse to replace. */
	private static final java.util.regex.Pattern PRECIOUS = java.util.regex.Pattern.compile("copper|iron|gold|diamond|emerald|lapis|redstone|netherite|quartz|amethyst|lamp|lantern|light|glowstone|prismarine|coral|wool|end_stone|purpur|beacon|obsidian|sponge|piston|observer");

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	Recovery.Trip trip() {
		return new Recovery.Trip(p -> new BuildTask(p, project), pilot.site);
	}

	/** A shulker box is out, and picking it up again takes only a moment. */
	@Override
	boolean hurries() {
		return sub instanceof BoxTask;
	}

	@Override
	boolean usesScreen() {
		return sub != null && sub.usesScreen();
	}

	@Override
	String leftBehind() {
		return terrain.placed.stream().filter(p -> BoxTask.box(terrain.state(p)) && !finished(p)).findFirst()
				.map(p -> "One of your shulker boxes is still at " + p.toShortString() + ". /builder start picks it up first.").orElse(null);
	}

	@Override
	void stopped() {
		Map<BlockPos, String> before = Map.copyOf(project.scaffold);
		boolean here = pilot.mc.level == terrain.level;
		project.scaffold.clear();
		for (BlockPos pos : terrain.placed) {
			BlockState state = terrain.state(pos);
			if (!here || !terrain.loaded(pos) || state.isAir()) {
				project.scaffold.put(pos, before.getOrDefault(pos, ""));
			} else if (!plan.wantsBlock(pos) || !Rules.same(state, plan.want(pos))) {
				project.scaffold.put(pos, Terrain.id(state));
			}
		}
		project.save(pilot.mc);
	}

	/** Something was written down the moment it was placed, before it could be seen what it is. */
	private boolean unnamed() {
		return project.scaffold.entrySet().stream().anyMatch(e -> e.getValue().isEmpty() && terrain.loaded(e.getKey()) && !terrain.state(e.getKey()).isAir());
	}

	/** Lets go of climbing blocks from an earlier run that someone has put something else in the place of. */
	private void recognise() {
		earlier.entrySet().removeIf(e -> {
			if (!terrain.loaded(e.getKey())) {
				return false;
			}
			if (!Project.stands(terrain.state(e.getKey()), e.getValue())) {
				terrain.placed.remove(e.getKey());
			}
			return true;
		});
	}

	int up() {
		return stage == Stage.SURVEY ? lastUp : (lastUp = total - Math.min(total, todoKey.size() + farBlocks + covered()));
	}

	private int lastUp;
	private int coveredOf = -1;
	private int covered;

	/** Places of the build that still have ground in them. They join the list only when that is gone. */
	private int covered() {
		if (coveredOf != digSet.size()) {
			coveredOf = digSet.size();
			covered = (int) digSet.stream().filter(p -> plan.wantsBlock(p) && !todoKey.containsKey(p)).count();
		}
		return covered;
	}

	int total() {
		return total;
	}

	int standing() {
		return terrain.placed.size();
	}

	boolean clearing() {
		return stage == Stage.CLEANUP;
	}

	/** Blocks of ground that are still in the way. */
	int inTheWay() {
		return digSet.size();
	}

	boolean waiting() {
		return waiting;
	}

	/** Comes down and stands there until it is told to go on. */
	void wait(boolean on) {
		waiting = on;
		downs = 0;
	}

	private static final String LEFT = "left for later, as I was told";
	private static final int MAX_DOWNS = 3;
	private boolean waiting;
	private int downs;
	private boolean again;
	/** Only between two pieces of work. On a trip or at a chest it would have to begin that again, maybe from another world. */
	@Override
	String resumes() {
		return sub == null && pilot.mc.level.dimension() == terrain.level.dimension() && project.away(pilot.mc) < AT_THE_SITE ? "build" : null;
	}

	private static final int AT_THE_SITE = 48;

	/** What it was told while it worked and what isn't in the project. */
	Map<String, Object> handOver() {
		return Map.of("waiting", waiting, "leave", Set.copyOf(leave));
	}

	@SuppressWarnings("unchecked")
	void takeOver(Map<String, Object> job) {
		waiting = Boolean.TRUE.equals(job.get("waiting"));
		leave.addAll((Set<Item>) job.getOrDefault("leave", Set.of()));
	}

	/** Not to be fetched or made for now. */
	private final Set<Item> leave = new HashSet<>();

	/** Does without what this block takes until it is told to try again. Returns false when the build has none of it. */
	boolean leave(net.minecraft.world.level.block.Block block) {
		Set<Item> items = plan.totals().keySet().stream().filter(s -> s.is(block)).flatMap(s -> cost(s).items().keySet().stream()).collect(Collectors.toSet());
		if (items.isEmpty()) {
			return false;
		}
		leave.addAll(items);
		items.forEach(item -> cannotGet.put(item, LEFT));
		if (sub instanceof DigTask || sub instanceof MineTask || sub instanceof WoodTask || sub instanceof CraftTask || sub instanceof StripTask || sub instanceof SoakTask || sub instanceof SmeltTask) {
			// It may be on its way to get just that, or something for it. What else needs it asks for it again.
			subItem = null;
			endSub("Done: left it, as I was told.");
		}
		return true;
	}

	private void forgetTrouble() {
		cannotGet.clear();
		leave.forEach(item -> cannotGet.put(item, LEFT));
	}

	/** Everything it had given up may be possible by now. */
	void retry() {
		waiting = false;
		pilot.spurned.clear();
		leave.clear();
		cannotGet.clear();
		stuckInChest.clear();
		failures.clear();
		supply.retryAll();
		told.clear();
		retried.clear();
		secondChance();
		reopen();
		project.chests.replaceAll((pos, contents) -> null);
		lookedInChests = false;
		scaffoldTried = false;
		storeFailed = false;
		chestsFull = false;
		crammed = false;
		saidFull = false;
		saidHungry = false;
		saidNoFood = false;
		flings = 0;
		boxTrouble = 0;
		restocks = 0;
		duds.clear();
		noShelves = false;
		brimming.clear();
		barrelTries = 0;
		fruitless = 0;
		journeysOut = 0;
		complained.clear();
		mends = 0;
		leastToGo = Integer.MAX_VALUE;
		strays.clear();
		// Or the next comparison finds the same as the last one and ends the job.
		lastLeft = Integer.MAX_VALUE;
		cycles = 0;
		again = true;
	}

	@Override
	String status() {
		if (waiting && sub == null) {
			return "Waiting, as I was told. /builder start goes on";
		}
		if (!stocked && stage == Stage.BUILD && leg == Leg.LOOK && abroad != null) {
			return "Stocking up: looking at the map";
		}
		if (stocking()) {
			return "Stocking up: " + (sub == null ? goals.values().stream().mapToInt(Integer::intValue).sum() + " pieces to go" : sub.status());
		}
		if (shop != Shop.REST) {
			return "Stocking up: " + (sub == null ? "working out what to make" : sub.status());
		}
		if (sub != null) {
			return stage == Stage.CLEANUP ? "Taking down scaffolding, " + terrain.placed.size() + " blocks: " + sub.status() : sub.status();
		}
		return switch (stage) {
			case SURVEY -> "Comparing the world with the schematic, " + (int) (100L * cursor / Math.max(1, plan.volume())) + "%";
			case CHESTS -> "Looking in chests";
			case CLEAR -> "Clearing the site, " + digSet.size() + " blocks to go";
			case BUILD -> "Building, " + up() + " of " + total + " blocks" + (temps.isEmpty() ? "" : " (putting up a support)");
			case CLEANUP -> "Taking down scaffolding, " + terrain.placed.size() + " blocks";
			case LEAVE -> "Getting out of the finished build";
		};
	}

	@Override
	void tick() {
		boolean check = age++ % 20 == 0;
		crouched = terrain.player.isShiftKeyDown() ? crouched + 1 : 0;
		if (check) {
			recognise();
			appear();
			burden();
			if (age % 40 == 1) {
				logs();
			}
		}
		// Written down as soon as something is added, so all scaffolding is still known after a crash.
		if (stage == Stage.CLEANUP && !noted.equals(terrain.placed)) {
			terrain.placed.stream().filter(p -> !noted.contains(p)).forEach(p -> Pilot.debug("puts up " + p.toShortString() + " on the way, from " + terrain.feet().toShortString()));
		}
		if (check && (!noted.equals(terrain.placed) || unnamed()) || !noted.containsAll(terrain.placed)) {
			noted = Set.copyOf(terrain.placed);
			stopped();
		}
		soon.values().removeIf(until -> age >= until);
		if (sub == null && stage == Stage.SURVEY && cursor == 0 && out() && ways++ < MAX_WAYS) {
			// Nothing of the site can be seen from here, as after fetching its things from where it died.
			startSub(null, () -> new WalkTask(pilot, nearestCorner(), 16));
			return;
		}
		if (sub != null) {
			stillSince = age;
			circlesSince = circlesSeen = terrain.player.tickCount;
			runSub();
			return;
		}
		if (letGo() || stuck()) {
			return;
		}
		boolean idle = digging == null && clearing == null && current == null && leanFrom == null && !walker.active() && !pilot.far.busy();
		if (stage != Stage.SURVEY && idle && !(stage == Stage.BUILD ? bag.sure() : bag.settled())) {
			// Don't decide anything while it is not certain what is in the bag.
			return;
		}
		if (waiting && idle) {
			if (aloft() && downs < MAX_DOWNS) {
				downs++;
				comeDown();
			}
			return;
		}
		if (again && idle) {
			again = false;
			stage = Stage.SURVEY;
			settle = 2 * answer();
			return;
		}
		if (stage != Stage.SURVEY && digging == null && clearing == null && current == null && !walker.active() && !pilot.far.busy() && (spill() || strayBox() || provide() || tidy())) {
			return;
		}
		if (baking != Baking.REST && idle && stage != Stage.SURVEY && (!bag.settled() || bake())) {
			return;
		}
		switch (stage) {
			case SURVEY -> survey();
			case CHESTS -> {
				Map<BlockPos, Map<Item, Integer>> furnaces = new HashMap<>();
				if (!lookedInFurnaces) {
					terrain.placed.stream().filter(p -> Terrain.id(terrain.state(p)).equals("furnace")).forEach(p -> furnaces.put(p, null));
				}
				lookedInFurnaces = true;
				if (!furnaces.isEmpty()) {
					startSub(null, () -> ChestTask.empty(pilot, project, furnaces));
					return;
				}
				// Others use the chests as well, and the player may have just put in what was missing.
				boolean lacks = !project.chests.isEmpty() && lacksMaterials();
				boolean look = !lookedInChests && (lacks || project.chests.containsValue(null));
				if (look && comeDown()) {
					return;
				}
				stage = Stage.CLEAR;
				measure();
				if (stocked && restocks++ < MAX_RESTOCKS) {
					stocked = false;
					leg = Leg.LOOK;
				}
				if (look) {
					startSub(null, () -> ChestTask.look(pilot, project, lacks));
				}
				lookedInChests = true;
			}
			case CLEAR -> clear();
			case BUILD -> build();
			case CLEANUP -> cleanup();
			case LEAVE -> {
				if (!collecting() && walker.tick() == Hands.Result.BUSY) {
					return;
				}
				// The next comparison finds the way it made and closes it from outside.
				effort = 0;
				if (collect(this::part, 4) || collect(s -> s.is(Items.FURNACE) || s.is(Items.CRAFTING_TABLE), 24)) {
					return;
				}
				if (!outside(terrain.feet()) && ++wayBacks <= MAX_WAY_BACKS) {
					// What it broke out of the wall lay inside. Closing the gap from in there would shut it in again.
					walkOut();
					return;
				}
				stage = Stage.SURVEY;
			}
		}
	}

	private static final int LET_GO_AGAIN = 40;
	private static final int MAX_LET_GO = 5;
	private int letGoAt = -LET_GO_AGAIN;
	private int letGoes;

	/** With something on the cursor the game throws nothing out of the bag, and with something in the grid it crafts something else. A craft that went wrong with a full bag leaves both. */
	private boolean letGo() {
		var menu = terrain.player.inventoryMenu;
		if (terrain.player.containerMenu != menu || menu.getCarried().isEmpty() && menu.slots.subList(1, 5).stream().noneMatch(net.minecraft.world.inventory.Slot::hasItem)) {
			letGoes = 0;
			return false;
		}
		if (letGoes >= MAX_LET_GO) {
			return false;
		}
		if (age - letGoAt >= LET_GO_AGAIN) {
			letGoAt = age;
			letGoes++;
			Pilot.debug("puts back " + menu.getCarried() + " from the cursor and what is in the grid");
			terrain.player.closeContainer();
			Slots.clicks++;
		}
		return true;
	}

	/** Without anything happening at all. Nothing it does by itself takes so long, but breaking one hard block by hand. */
	private static final int STILL = 400;
	private static final int STILL_DIGGING = 1000;
	private int stillSince;
	private int stillWith;

	/** Whatever holds it up, a comparison and another try for everything is better than standing there for the rest of the night. */
	private boolean stuck() {
		if (circles()) {
			anew();
			return true;
		}
		// While clearing up it may look for a way to one climbing block after the other from the same place, for a long time.
		int now = java.util.Objects.hash(placedCount, lastDig, terrain.feet(), stage, cursor, todoKey.size(), digSet.size(), terrain.placed.size(), effort,
				cleanupTries, cleanupLast, cleanupLater.size(), cleanupSkipped.size(), leftAlone.size());
		if (now != stillWith || waiting || mapping) {
			stillWith = now;
			stillSince = age;
			return false;
		}
		if (age - stillSince < (digging != null || clearing != null ? STILL_DIGGING : STILL)) {
			return false;
		}
		stillSince = age;
		String doing = stage + (current != null ? ", placing at " + current.toShortString() : "") + (digging != null ? ", digging at " + digging.toShortString() : "") + (walker.active() ? ", walking" : "")
				+ (pilot.far.busy() ? ", digging from afar" : "") + ", furnaces " + baking + ", " + bag.slots() + (bag.sure() ? "" : ", not sure of the bag") + ", in hand " + terrain.player.getMainHandItem();
		Pilot.debug("stood still for " + STILL + " ticks: " + doing);
		Helper.note(pilot.mc, Helper.PROBLEM, "I stood still, so I look at everything anew: " + doing);
		anew();
		return true;
	}

	/** To and fro for so long without anything coming of it. By the clock of the player, because in the air nothing in here gets a turn. */
	private static final int CIRCLES = 1800;
	/** Not here for so long, it was busy with something else, such as a fight. */
	private static final int ELSEWHERE = 400;
	private static final int STAY_DOWN = 6000;
	private int circlesSince;
	private int circlesSeen;
	private int circlesWith;

	/** Whether it is under way all the time and gets nothing done. */
	private boolean circles() {
		int now = terrain.player.tickCount;
		boolean away = now < circlesSeen || now - circlesSeen > ELSEWHERE;
		circlesSeen = now;
		if (away || waiting || mapping) {
			circlesSince = now;
			return false;
		}
		if (age % 5 != 0) {
			return false;
		}
		int done = java.util.Objects.hash(placedCount, lastDig, stage, cursor, todoKey.size(), digSet.size(), terrain.placed.size(), effort,
				cleanupTries, cleanupLast, cleanupLater.size(), cleanupSkipped.size(), leftAlone.size(), bag.counts());
		if (done != circlesWith) {
			circlesWith = done;
			circlesSince = now;
			return false;
		}
		if (now - circlesSince < CIRCLES) {
			return false;
		}
		circlesSince = now;
		String doing = stage + ", at " + terrain.feet().toShortString() + (walker.active() && walker.end() != null ? ", on the way to " + walker.end().toShortString() : "") + ", " + digSet.size() + " to dig, " + todoKey.size() + " to place";
		Pilot.debug("to and fro for " + CIRCLES + " ticks: " + doing);
		Helper.note(pilot.mc, Helper.PROBLEM, "I went to and fro without getting anything done, so I look at everything anew: " + doing);
		pilot.wings.rest(STAY_DOWN);
		return true;
	}

	/** Lets go of whatever it is at, and compares everything once more. */
	private void anew() {
		if (terrain.player.containerMenu != terrain.player.inventoryMenu) {
			terrain.player.closeContainer();
		}
		digging = null;
		clearing = null;
		current = null;
		leanFrom = null;
		waited = -1;
		walker.cancel();
		secondChance();
		again = false;
		stage = Stage.SURVEY;
		settle = 2 * answer();
	}

	// ---- Comparing

	private int answer() {
		return bag.answer();
	}

	private void survey() {
		if (cursor == 0 && settle > 0) {
			settle--;
			return;
		}
		if (cursor == 0) {
			todo.clear();
			todoKey.clear();
			digs.clear();
			digSet.clear();
			plugs.clear();
			drowned.clear();
			hardened.clear();
			open.clear();
			unseen.clear();
			farWanted.clear();
			farBlocks = 0;
			kept.clear();
			details.clear();
			propped.clear();
			unsure.clear();
			uselessSupports = 0;
			stillWanted.clear();
			need = null;
		}
		int end = (int) Math.min(plan.volume(), (long) cursor + SURVEY_PER_TICK);
		for (; cursor < end; cursor++) {
			if (plan.at(cursor) != null) {
				classify(plan.pos(cursor));
			}
		}
		if (cursor < plan.volume()) {
			return;
		}
		cursor = 0;

		int left = todoKey.size() + digSet.size();
		Pilot.debug("survey: " + (total - Math.min(total, todoKey.size() + farBlocks + covered())) + " of " + total + " up, " + todoKey.size() + " to place, " + digSet.size() + " to dig, " + plugs.size() + " to fill in, " + unseen.size() + " not loaded, "
				+ terrain.placed.size() + " scaffold");
		if (unseen.size() < fewestUnseen) {
			// Working its way along something longer than it can see is not going round in circles.
			fewestUnseen = unseen.size();
			cycles = 0;
		}
		if (up() > upAtRetry) {
			// As long as it gets on, there is always another try.
			upAtRetry = up();
			supply.renew();
		}
		if (surveyed && left > 0 && cannotGet.keySet().stream().anyMatch(i -> !leave.contains(i)) && !project.chests.isEmpty()
				&& (up() != upAtRelook && relooks++ < MAX_RELOOKS || left == lastLeft && !progressedSinceSurvey && up() != upAtLastLook)) {
			if (left == lastLeft && !progressedSinceSurvey) {
				// Once more before it gives up.
				upAtLastLook = up();
			}
			upAtRelook = up();
			// Somebody may have put it into a chest by now, or what it remembers of them is wrong.
			Pilot.debug("looking into all chests again for " + cannotGet.keySet());
			project.chests.replaceAll((pos, contents) -> null);
			lookedInChests = false;
			stuckInChest.clear();
			forgetTrouble();
			progressedSinceSurvey = true;
		}
		if (surveyed && left > 0 && !cannotGet.isEmpty() && (progressedSinceSurvey || left == lastLeft) && supply.retrySome()) {
			// It may have been shut in somewhere, or without anything to climb on.
			Pilot.debug("trying once more for " + cannotGet.keySet());
			buried.clear();
			cannotGet.keySet().removeIf(item -> !leave.contains(item));
			progressedSinceSurvey = true;
		}
		int standing = (int) terrain.placed.stream().filter(p -> !leftAlone.contains(p)).count();
		if (left == 0 && standing < leastStanding) {
			// Fewer climbing blocks than after the last round, so it goes on with those.
			leastStanding = standing;
			lastLeft = -1;
			cycles = 0;
		}
		boolean stuck = surveyed && left == lastLeft && !progressedSinceSurvey && !attainable();
		if (!unseen.isEmpty() && (left == 0 || stuck) && loading()) {
			settle = LOADING_PAUSE;
			return;
		}
		if (!unseen.isEmpty() && (left == 0 || stuck) && walks++ < MAX_WALKS) {
			// The rest is too far away to see. Go there and look again.
			lastLeft = Integer.MAX_VALUE;
			cycles = 0;
			startSub(null, () -> new WalkTask(pilot, nearest(unseen), 20));
			return;
		}
		surveyed = true;
		if (left < leastLeft) {
			leastLeft = left;
			cycles = 0;
		}
		if (!project.shut.isEmpty() && (progressedSinceSurvey || stuck && reopened++ < 2)) {
			// A moment without an answer from the server is enough for a chest to count as one that does not open.
			reopen();
			lookedInChests = false;
			forgetTrouble();
			stuckInChest.clear();
			stuck = false;
		}
		if (progressedSinceSurvey) {
			secondChance();
			forgetTrouble();
			stuckInChest.clear();
			failures.clear();
			boxTrouble = 0;
			strays.clear();
			pilot.far.forget();
			// Digging on may have uncovered something to climb with.
			scaffoldTried = false;
			supply.retryFull();
			crammed = false;
			chestsFull = false;
			flings = 0;
		}
		progressedSinceSurvey = false;
		if ((left == 0 && leftAlone.containsAll(terrain.placed)) || stuck || ++cycles > MAX_CYCLES) {
			if (leaves < MAX_LEAVES && shutIn()) {
				leaves++;
				leave();
				return;
			}
			report();
			return;
		}
		lastLeft = left;
		effort = 0;
		deferred.clear();
		stage = Stage.CHESTS;
	}

	/** Right after joining, or after a teleport, the game is still being sent the land around the player. No route leads through what is not there yet. */
	private boolean loading() {
		BlockPos feet = terrain.feet();
		boolean gap = nearest(unseen).closerToCenterThan(terrain.player.position(), CHUNK_NEAR);
		for (int dx = -16; dx <= 16; dx += 16) {
			for (int dz = -16; dz <= 16; dz += 16) {
				gap |= !terrain.loaded(feet.offset(dx, 0, dz));
			}
		}
		return gap && ++loadingChecks <= MAX_LOADING;
	}

	private int loadingChecks;
	private boolean progressedSinceSurvey;
	/** Ticks to wait before comparing, because the last clicks may not have had their effect yet, or be refused. */
	private int settle;
	private int lastDig;
	private int age;
	private int walks;
	/** How often it had to break out to fetch something. */
	private int outs;
	private int reopened;
	private int relooks;
	private static final int MAX_RELOOKS = 4;
	private int upAtRelook = -1;
	private int upAtLastLook = -1;
	private int leastLeft = Integer.MAX_VALUE;
	private int leastStanding = Integer.MAX_VALUE;
	private int fewestUnseen = Integer.MAX_VALUE;

	/** There is no way out of the build from where the player stands. */
	private boolean shutIn() {
		return shutIn(0);
	}

	/** Not even with what it has to climb with. An open pit only takes a few blocks. */
	private boolean trapped() {
		return shutIn(sunken() ? spare() : 0);
	}

	private boolean shutIn(int climb) {
		int highest = terrain.feet().getY() + climb;
		Set<BlockPos> seen = new HashSet<>(Set.of(terrain.feet()));
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(seen);
		while (!queue.isEmpty()) {
			BlockPos pos = queue.poll();
			if (!pilot.site.test(pos) || seen.size() > MAX_ROOM) {
				return false;
			}
			boolean up = !terrain.sticky(pos) && (terrain.standable(pos) || pos.getY() < highest) || terrain.state(pos).is(BlockTags.CLIMBABLE);
			for (Direction side : Direction.values()) {
				if (side == Direction.UP && !up) {
					continue;
				}
				BlockPos next = pos.relative(side);
				BlockState state = terrain.state(next);
				boolean open = terrain.passable(next) || terrain.step(next) || terrain.water(next) || terrain.door(next) || state.is(BlockTags.CLIMBABLE) || state.is(BlockTags.WOODEN_TRAPDOORS);
				if (open && seen.add(next)) {
					queue.add(next);
				}
			}
		}
		return true;
	}

	/** Goes out through a wall or the ceiling. */
	private void leave() {
		Pilot.debug("shut in at " + terrain.feet().toShortString() + ", making a way out");
		stage = Stage.LEAVE;
		effort = 2;
		progressedSinceSurvey = true;
		wayBacks = 0;
		// From in there it had no way to what lies outside.
		lookAgain();
		walkOut();
	}

	private static final int MAX_WAY_BACKS = 3;
	/** How often it has gone back in for what lay there, and out again. */
	private int wayBacks;

	private boolean outside(BlockPos pos) {
		BlockPos near = plan.corner.offset(-2, -1, -2);
		BlockPos far = plan.far().offset(2, 1, 2);
		return pos.getX() <= near.getX() || pos.getZ() <= near.getZ() || pos.getX() >= far.getX() || pos.getZ() >= far.getZ() || pos.getY() >= far.getY();
	}

	private void walkOut() {
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return outside(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return 0;
			}

			@Override
			public double span(BlockPos pos) {
				int side = Math.min(Math.min(pos.getX() - plan.corner.getX(), plan.far().getX() - pos.getX()), Math.min(pos.getZ() - plan.corner.getZ(), plan.far().getZ() - pos.getZ()));
				return Math.max(0, side + 2);
			}
		}, true, leaves < MAX_LEAVES && !(sunken() && !trapped()) ? null : this::scaffold);
	}

	/** Why the game would not leave this where it is put, or null when it would. */
	private String never(BlockPos pos, BlockState want) {
		if (want.getBlock() instanceof FallingBlock) {
			BlockPos below = pos.below();
			while (meant(below).getBlock() instanceof FallingBlock) {
				below = below.below();
			}
			if (FallingBlock.isFree(meant(below))) {
				return FALLS;
			}
		}
		if (want.getBlock() instanceof SculkSensorBlock && explosives.stream().anyMatch(p -> p.distSqr(pos) < HEARING * HEARING)) {
			return LISTENS;
		}
		return null;
	}

	/** What will be at a position once everything is finished. */
	private BlockState meant(BlockPos pos) {
		BlockState want = plan.want(pos);
		return want == null ? terrain.state(pos) : want;
	}

	private boolean hardens(BlockPos pos) {
		for (Direction side : Direction.values()) {
			BlockPos beside = pos.relative(side);
			BlockState state = terrain.state(beside);
			if (side != Direction.DOWN && state.getFluidState().is(FluidTags.WATER) && !state.isFaceSturdy(terrain.level, beside, side.getOpposite())) {
				return true;
			}
		}
		return Rules.water(terrain.state(pos));
	}

	/** Cells that were as drawn when they were last in sight. */
	private final java.util.BitSet right = new java.util.BitSet();
	/** What the places out of sight take that were not finished yet, as far as it knows. */
	private final Map<BlockState, Integer> farWanted = new HashMap<>();
	private int farBlocks;
	private static final int APPEAR_AT_ONCE = 20000;

	private void outOfSight(BlockPos pos, BlockState want, int change) {
		if (!want.isAir() && !right.get(plan.cell(pos))) {
			farWanted.merge(want, change, Integer::sum);
			farBlocks += change;
			need = null;
		}
	}

	/** A site can be wider than the game sees. The rest of it comes into view on the way, and belongs to the same layers. */
	private void appear() {
		if (unseen.isEmpty() || stage != Stage.CLEAR && stage != Stage.BUILD) {
			return;
		}
		List<BlockPos> now = unseen.stream().filter(terrain::loaded).limit(APPEAR_AT_ONCE).toList();
		now.forEach(this::classify);
		if (!now.isEmpty()) {
			Pilot.debug(now.size() + " more cells in sight, " + unseen.size() + " are not");
		}
	}

	/** Works out what a position still needs and files it under the right list. */
	private void classify(BlockPos pos) {
		if (unseen.remove(pos)) {
			outOfSight(pos, plan.want(pos), -1);
		}
		Integer key = todoKey.remove(pos);
		if (key != null) {
			Set<BlockPos> set = todo.get(key);
			set.remove(pos);
			if (set.isEmpty()) {
				todo.remove(key);
			}
			count(plan.want(pos), -1);
		}
		if (digSet.remove(pos)) {
			Set<BlockPos> set = digs.get(pos.getY());
			set.remove(pos);
			if (set.isEmpty()) {
				digs.remove(pos.getY());
			}
		}
		plugs.remove(pos);
		drowned.remove(pos);
		hardened.remove(pos);
		BlockState want = plan.want(pos);
		if (want == null) {
			return;
		}
		if (!terrain.loaded(pos)) {
			unseen.add(pos);
			outOfSight(pos, want, 1);
			return;
		}
		BlockState have = terrain.state(pos);
		boolean poured = plan.wet(pos) && Rules.water(have);
		if (poured && want.isAir()) {
			// The player has filled this one already.
			right.set(plan.cell(pos), true);
			return;
		}

		boolean crooked = crooked(pos, have, want);
		right.set(plan.cell(pos), Rules.same(have, want));
		if (Rules.same(have, want) && !crooked) {
			String detail = stage == Stage.SURVEY ? Rules.detail(have, want) : null;
			if (detail != null) {
				String name = Terrain.id(want) + " in place, but \"" + detail + "\" is not as drawn";
				details.merge(name, 1, Integer::sum);
				detailAt.putIfAbsent(name, pos.immutable());
			}
			return;
		}
		if (waitsForPartner(pos, have, want)) {
			return;
		}
		if (want.getBlock() instanceof ConcretePowderBlock && have.is(Rules.concrete(want)) && hardens(pos)) {
			hardened.add(pos);
			return;
		}
		boolean arm = Rules.moving(have);
		if (arm && (want.isAir() || Rules.secondary(want) || have.is(Blocks.MOVING_PISTON) && want.getBlock() instanceof PistonBaseBlock)) {
			// It goes back by itself, and breaking it would break the piston.
			return;
		}
		boolean scaffold = terrain.placed.contains(pos);
		if (Rules.secondary(want)) {
			if (!have.isAir() && !Rules.sameBlock(have, want) && !scaffold && !Rules.liquid(have)) {
				addDig(pos, have);
			}
			return;
		}
		if (Rules.source(have) && !poured && (want.isAir() || Rules.keepDry(want))) {
			if (!runsIn(pos)) {
				plugs.add(pos);
				file(pos, want, order(pos, 0, 1));
				return;
			}
			if (want.isAir()) {
				drowned.add(pos);
				return;
			}
		}
		if (want.isAir()) {
			if (!scaffold) {
				addDig(pos, have);
			}
			return;
		}
		Step next = next(pos);
		String never = never(pos, want);
		if (never != null) {
			hopeless.put(pos, never);
		}
		if (next.kind == Kind.DIG && !scaffold && !arm) {
			addDig(pos, have);
			return;
		}
		int group = next.kind == Kind.USE && next.use.item().test(new ItemStack(Items.WATER_BUCKET)) && next.use.itemName() != null ? 3 : Rules.group(want);
		boolean small = want.getCollisionShape(terrain.level, pos).isEmpty();
		// Before the rest of their layer, or walls around them keep it from getting at the blocks under them.
		boolean early = beforeWalls(pos, want) || hovering(pos);
		file(pos, want, order(pos, early ? 0 : group, early ? 0 : small ? 2 : 1));
	}

	private boolean hovers() {
		return plan.volume() <= COUNTABLE && plan.totals().keySet().stream().anyMatch(Rules::hovers)
				&& java.util.stream.IntStream.range(0, plan.volume()).anyMatch(i -> plan.at(i) != null && Rules.hovers(plan.at(i)) && hovering(plan.pos(i)));
	}

	/** Hangs in the air in the end, but has to be put on something: a prop, which is taken out from under it afterwards. */
	private boolean hovering(BlockPos pos) {
		BlockState want = plan.want(pos);
		return want != null && Rules.hovers(want) && meant(pos.below()).getCollisionShape(terrain.level, pos.below()).isEmpty();
	}

	/** What to use for that: the one that is dug out again fastest. */
	private Item propItem() {
		return bag.counts().keySet().stream().filter(i -> i instanceof net.minecraft.world.item.BlockItem block && !(block.getBlock() instanceof FallingBlock) && scaffold(new ItemStack(i)))
				.min(Comparator.comparingDouble((Item i) -> ((net.minecraft.world.item.BlockItem) i).getBlock().defaultDestroyTime()).thenComparing(Rules::name)).orElse(null);
	}

	private void file(BlockPos pos, BlockState want, int order) {
		todo.computeIfAbsent(order, k -> new LinkedHashSet<>()).add(pos);
		todoKey.put(pos, order);
		count(want, 1);
	}

	/** Water or lava from outside the bounds would run in here once everything is built. It goes sideways and down. */
	private boolean runsIn(BlockPos from) {
		Boolean known = open.get(from);
		if (known != null) {
			return known;
		}
		Map<BlockPos, BlockPos> parents = new LinkedHashMap<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(List.of(from));
		parents.put(from, from);
		while (!queue.isEmpty()) {
			BlockPos pos = queue.poll();
			for (Direction side : Direction.values()) {
				BlockPos next = pos.relative(side);
				if (side == Direction.DOWN || parents.containsKey(next)) {
					continue;
				}
				BlockState want = plan.want(next);
				if (want == null && terrain.liquid(next) || Boolean.TRUE.equals(open.get(next))) {
					for (BlockPos p = pos; !Boolean.TRUE.equals(open.put(p, true)) && !p.equals(from); ) {
						p = parents.get(p);
					}
					return true;
				}
				if (want != null && (want.isAir() || Rules.washes(want)) && !Boolean.FALSE.equals(open.get(next))) {
					parents.put(next, pos);
					queue.add(next);
				}
			}
		}
		parents.keySet().forEach(p -> open.put(p, false));
		return false;
	}

	/** Filling that still holds back water or lava which has no business there. */
	private boolean soaked(BlockPos pos) {
		return fills.contains(pos) && soaking(pos);
	}

	private boolean soaking(BlockPos pos) {
		for (Direction side : Direction.values()) {
			BlockPos beside = pos.relative(side);
			if (side != Direction.DOWN && terrain.liquid(beside) && (plan.want(beside) == null || plan.want(beside).getFluidState().isEmpty())) {
				return true;
			}
		}
		return false;
	}

	/** A rail that bent the wrong way, and would not if it was laid again now. While building it may still bend by itself. */
	private boolean crooked(BlockPos pos, BlockState have, BlockState want) {
		return stage == Stage.SURVEY && Rails.is(want) && have.getBlock() == want.getBlock() && tries.getOrDefault(pos, 0) < 3
				&& Rails.relay(terrain, plan, pos, want);
	}

	private Set<BlockPos> track(BlockPos pos) {
		Set<BlockPos> track = tracks.get(pos);
		if (track == null) {
			track = Rails.track(plan, pos);
			for (BlockPos rail : track) {
				tracks.put(rail, track);
			}
		}
		return track;
	}

	/** Two unfinished tracks side by side get in each other's way. So each one grows from a single rail, and the ones beside it wait. */
	private boolean mayStart(Set<BlockPos> track) {
		if (track.stream().anyMatch(p -> Rails.is(terrain.state(p)))) {
			return false;
		}
		Map<Set<BlockPos>, Boolean> others = new IdentityHashMap<>();
		track.forEach(p -> Rails.beside(plan, p).stream().filter(b -> !track.contains(b)).forEach(b -> others.put(track(b), true)));
		return others.keySet().stream().noneMatch(other -> {
			long laid = other.stream().filter(p -> Rails.is(terrain.state(p))).count();
			return laid > 0 && laid < other.size();
		});
	}

	/** A rail that would spoil others if it was laid now. */
	private boolean bends(BlockPos pos, Step next) {
		return next.kind == Kind.PLACE && Rails.is(plan.want(pos)) && !Rails.fits(terrain, plan, pos, plan.want(pos));
	}

	/** A wall on one side only decides which side a door's hinge is on. A door drawn the other way has to go in before the wall. */
	private boolean beforeWalls(BlockPos pos, BlockState want) {
		if (!(want.getBlock() instanceof DoorBlock)) {
			return false;
		}
		int walls = 0;
		for (BlockPos half : new BlockPos[] {pos, pos.above()}) {
			walls -= full(half.relative(want.getValue(DoorBlock.FACING).getCounterClockWise())) ? 1 : 0;
			walls += full(half.relative(want.getValue(DoorBlock.FACING).getClockWise())) ? 1 : 0;
		}
		return walls != 0 && walls < 0 != (want.getValue(DoorBlock.HINGE) == DoorHingeSide.LEFT);
	}

	/** Whether a full block will be here in the end. */
	private boolean full(BlockPos pos) {
		BlockState want = plan.want(pos);
		return want == null ? closed(pos) : want.isCollisionShapeFullBlock(terrain.level, pos);
	}

	/** This door would turn the hinge of the one that comes beside it the wrong way, and not the other way round. */
	private boolean spoilsDoor(BlockPos pos) {
		BlockState want = plan.want(pos);
		if (!(want.getBlock() instanceof DoorBlock)) {
			return false;
		}
		Direction facing = want.getValue(DoorBlock.FACING);
		for (Direction side : new Direction[] {facing.getClockWise(), facing.getCounterClockWise()}) {
			BlockPos beside = pos.relative(side);
			DoorHingeSide forced = side == facing.getClockWise() ? DoorHingeSide.RIGHT : DoorHingeSide.LEFT;
			BlockState other = plan.want(beside);
			if (other != null && other.getBlock() instanceof DoorBlock && other.getValue(DoorBlock.FACING) == facing && todoKey.containsKey(beside)
					&& !hopeless.containsKey(beside) && !(terrain.state(beside).getBlock() instanceof DoorBlock)
					&& other.getValue(DoorBlock.HINGE) != forced && want.getValue(DoorBlock.HINGE) != forced) {
				return true;
			}
		}
		return false;
	}

	/** Keeps track of how many of each block are still to do, to know which items must be kept. */
	private void count(BlockState want, int change) {
		stillWanted.merge(want, change, Integer::sum);
		need = null;
	}

	/** A cellar is tens of thousands of blocks, and nobody reads that many lines. */
	private static final int LISTED = 200;

	private void addDig(BlockPos pos, BlockState have) {
		if (have.hasBlockEntity() && !own.contains(pos)) {
			kept.add(pos);
			return;
		}
		if (own.contains(pos) && plan.want(pos) != null && Rules.sameBlock(have, plan.want(pos))) {
			crooked.merge(pos, 1, Integer::sum);
		}
		if (digSet.size() < LISTED) {
			Pilot.debug("to dig at " + pos.toShortString() + ": " + have + ", want " + plan.want(pos));
		}
		digs.computeIfAbsent(pos.getY(), k -> new LinkedHashSet<>()).add(pos);
		digSet.add(pos);
	}

	private void refresh(BlockPos pos) {
		classify(pos);
		for (Direction side : Direction.values()) {
			BlockPos next = pos.relative(side);
			if (plan.want(next) != null) {
				classify(next);
			}
		}
	}

	private Step next(BlockPos pos) {
		BlockState want = plan.want(pos);
		BlockState have = terrain.state(pos);
		if (!have.isAir() && !Rules.liquid(have)) {
			Rules.Use use = Rules.use(have, want);
			if (use != null) {
				Placer.Job tap = tap(pos, want, use);
				if (tooled(use) && terrain.player.getOffhandItem().has(net.minecraft.core.component.DataComponents.BLOCKS_ATTACKS)) {
					// With a shield in the other hand the game takes the click for blocking, unless the player sneaks.
					use = new Rules.Use(use.item(), use.itemName(), use.topOnly(), true);
				}
				return new Step(Kind.USE, tap, use);
			}
			if (!Rules.partial(have, want)) {
				return new Step(Kind.DIG, null, null);
			}
		}
		boolean first = !dry && Rules.waterFirst(want) && !(have.getFluidState().is(FluidTags.WATER) && have.getFluidState().isSource());
		if (want.getBlock() instanceof LiquidBlock || first) {
			Item bucket = first || Rules.water(want) ? Items.WATER_BUCKET : Items.LAVA_BUCKET;
			return new Step(Kind.PLACE, new Placer.Job(pos, want, s -> s.is(bucket), bucket, false), null);
		}
		// Plain logs in the bag are for something else, as long as stripped ones lie ready.
		BlockState goal = Rules.base(want, i -> bag.count(s -> s.is(i)) > 0 || Rules.unstripped(i) != null && !barked.contains(i));
		Item item = Rules.placeItem(goal);
		if (goal.getBlock() instanceof ConcretePowderBlock && hardens(pos)) {
			goal = Rules.concrete(goal).defaultBlockState();
		}
		return new Step(Kind.PLACE, new Placer.Job(pos, goal, s -> s.is(item), item, alone(pos, want)), null);
	}

	/** When it clicked with the tool in hand. */
	private final java.util.ArrayDeque<Integer> strokes = new java.util.ArrayDeque<>();
	/** For so many ticks the player has been sneaking. The server hears of it a moment later. */
	private int crouched;
	private static final int CROUCHED = 3;

	/** Clicks that have not worn the tool in hand down yet as far as is known here. It may be eight in one tick, and an axe would break before its last uses show. */
	private int strokes() {
		while (!strokes.isEmpty() && age - strokes.peek() > answer() + 2) {
			strokes.poll();
		}
		return strokes.size();
	}

	/** Done with an axe, a shovel or a hoe. */
	private static boolean tooled(Rules.Use use) {
		return use.itemName() != null && (use.itemName().startsWith("a ") || use.itemName().startsWith("an "));
	}

	/** For a click that comes out the same from everywhere. Null when it matters where from, or takes a bucket. */
	private Placer.Job tap(BlockPos pos, BlockState want, Rules.Use use) {
		String name = use.itemName();
		if (tooled(use) && !use.topOnly() && !use.sneak()) {
			ItemStack axe = terrain.player.getInventory().getNonEquipmentItems().stream().filter(use.item()).findFirst().orElse(null);
			return new Placer.Job(pos, want, use.item(), axe == null ? tool(use) : axe.getItem(), false);
		}
		return use.never() != null || use.topOnly() || use.sneak() || name != null && (name.contains(" ") || name.endsWith("bucket")) ? null
				: new Placer.Job(pos, want, use.item(), name == null ? Items.AIR : Rules.item(name), false);
	}

	private boolean alone(BlockPos pos, BlockState want) {
		BlockPos partner = Rules.partner(pos, want);
		return partner != null && terrain.state(partner).getBlock() != want.getBlock();
	}

	/** Two halves of a double chest join up by themselves, so a lone half must not be taken for a mistake. */
	private boolean waitsForPartner(BlockPos pos, BlockState have, BlockState want) {
		return have.getBlock() == want.getBlock() && alone(pos, want) && Rules.progress(null, have, want, true);
	}

	// ---- Digging

	private void clear() {
		if (collecting()) {
			collect(s -> needed(s.getItem()) > 0, 12);
			return;
		}
		if (digging == null && !walker.active() && !pilot.far.busy() && (outfit() || digSet.size() >= WORTH_A_TOOL && bakes(BAKE_AGAIN) && bake())) {
			return;
		}
		if (digging == null && !walker.active() && clearColumns()) {
			return;
		}
		if (digStep()) {
			return;
		}
		if (collect(s -> needed(s.getItem()) > 0, 12)) {
			return;
		}
		if (lastDig > 0 && age - lastDig < 2 * answer()) {
			// What was dug out last has not dropped yet.
			return;
		}
		if (!digSet.isEmpty() && spare() < MIN_SCAFFOLD && wantScaffold()) {
			// Out of reach so far. With something to climb on it may work.
			secondChance();
			deferred.clear();
			return;
		}
		stage = Stage.BUILD;
		progressed = false;
		effort = 0;
		picked = null;
		deferred.clear();
	}

	/** By hand a stone takes seven seconds. Below this it is not worth the walk. */
	private static final int WORTH_A_TOOL = 40;
	/** What it has no tool for and digs by hand, and when it looks for one again. The player may have put some into a chest by then. */
	private final Map<String, Integer> toolless = new HashMap<>();
	private final Map<String, Integer> toolWait = new HashMap<>();
	private static final int LOOK_AGAIN = 1200;
	private static final int LOOK_SELDOM = 9600;
	/** With fewer uses than this it goes for the next one, so that there is something left to dig with should that go wrong. */
	private static final int NEARLY_GONE = 40;
	/** Makes things only out of what the build does not need itself. */
	private boolean sparing;

	/** A new pickaxe or shovel when the last one is used up and there is much left to dig. Returns true while it gets one. */
	private boolean outfit() {
		for (String kind : List.of("pickaxe", "shovel")) {
			boolean early = wearsOut(kind);
			if (bag.equipped(kind) && !early) {
				if (bag.usesOf(kind) >= NEARLY_GONE) {
					trades.remove(kind);
					toolless.remove(kind);
					toolWait.remove(kind);
				}
				continue;
			}
			if (!worthTool(kind)) {
				continue;
			}
			if (toolless.getOrDefault(kind, Integer.MAX_VALUE) <= age) {
				toolless.remove(kind);
				trades.remove(kind);
				if (!project.chests.isEmpty()) {
					Pilot.debug("still no " + kind + ", looking into the chests again");
					startSub(null, () -> ChestTask.look(pilot, project, true));
					return true;
				}
			}
			if (newTool(kind)) {
				return true;
			}
			if (early || toolless.containsKey(kind)) {
				// Once is enough as long as the old one still works.
				trades.putIfAbsent(kind, 0);
				continue;
			}
			if (bag.full() && relieve()) {
				return true;
			}
			if (!pilot.mender().day() && mendTool(kind)) {
				return true;
			}
			Item simple = Rules.item("stone_" + kind);
			Map<Item, Integer> one = Map.of(simple, bag.counts().getOrDefault(simple, 0) + 1);
			// Digging slowly is better than a hole in the floor because the planks went into a shovel.
			sparing = true;
			boolean busy = plan(one, inChests(), table(), 1).missing.isEmpty() && fetch(one, 1);
			sparing = false;
			if (busy) {
				return true;
			}
			int wait = toolWait.merge(kind, LOOK_AGAIN, (before, first) -> Math.min(2 * before, LOOK_SELDOM));
			toolless.put(kind, age + wait);
			if (wait == LOOK_AGAIN) {
				pilot.trouble("I have no " + kind + " left for digging out the site, and cannot make one. It goes much slower without. Put some in a chest I know, I look there again every now and then.");
			}
		}
		return false;
	}

	/** The last one of this kind is almost used up, and it has not gone for another one yet. */
	private boolean wearsOut(String kind) {
		return bag.equipped(kind) && bag.usesOf(kind) < NEARLY_GONE && !trades.containsKey(kind);
	}

	/**
	 * Goes into the chest while it is there for a tool and has little room: rock out of the site that the build needs later. Nothing of
	 * that is ever thrown out, so the bag stayed full of it.
	 */
	private Set<Integer> cargo() {
		Set<Integer> slots = new java.util.TreeSet<>();
		int kept = 0;
		for (int i = 0; i < 36 && free() < ELBOW_ROOM; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (!stocks(stack) || !Bag.scaffold(stack) && !Bag.junk(stack)) {
				continue;
			}
			if (Bag.scaffold(stack) && kept < bag.keepScaffold) {
				// To get out of the pit on.
				kept += stack.getCount();
				continue;
			}
			slots.add(i);
		}
		return slots;
	}

	/** One out of a chest. Returns false when there is none that is of any use, or when that did not work a few times. */
	private boolean newTool(String kind) {
		if (trades.getOrDefault(kind, 0) >= MAX_TRADES) {
			return false;
		}
		for (String made : new String[] {"netherite", "diamond", "iron", "copper", "stone"}) {
			Item tool = Rules.item(made + "_" + kind);
			if (stored(tool) == 0 || needed(tool) > 0) {
				continue;
			}
			trades.merge(kind, 1, Integer::sum);
			if (!foreseen) {
				supply.scan(terrain, bag, pilot.site);
				foresee();
			}
			Map<Item, Integer> load = new HashMap<>(Map.of(tool, 1));
			if (stage == Stage.CLEAR) {
				// The way to the chests costs more than carrying a few spare ones.
				for (String other : List.of("pickaxe", "shovel")) {
					Item same = Rules.item(made + "_" + other);
					int more = Math.min(Math.min(SPARE_TOOLS, (free() + bag.usedUp().size() - 1) / 2), Math.min(stored(same), lacking(other, new ItemStack(same).getMaxDamage())));
					if (more > 0 && needed(same) == 0) {
						load.merge(same, more, Math::max);
					}
				}
			}
			Pilot.debug("the last " + kind + " is used up, taking " + load + " into " + free() + " free slots");
			// Without naming the tool. There may be as many of them afterwards as before, and that would count as a failure.
			startSub(null, () -> ChestTask.trade(pilot, project, load, this::cargo));
			return true;
		}
		return false;
	}
	private static final int SPARE_TOOLS = 4;
	private static final int MAX_TRADES = 3;
	/** How often it went to the chests for a tool of each kind since it last got one. */
	private final Map<String, Integer> trades = new HashMap<>();

	/** For the climbing blocks of the build that comes after the digging. */
	private static final int BUILD_USES = 400;

	/** How many more of a kind it takes to dig out all that is left. */
	private int lacking(String kind, int uses) {
		var suits = kind.equals("pickaxe") ? net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE : net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL;
		long left = digSet.stream().filter(p -> terrain.state(p).is(suits)).count() + BUILD_USES - bag.usesOf(kind);
		return left <= 0 ? 0 : (int) Math.ceil((double) left / Math.max(1, uses));
	}

	/** Fewer uses than this may not last until it is back on the ground. */
	private static final int LOW_USES = 100;
	/** For so many climbing blocks of stone it goes to the chests for a pickaxe. */
	private static final int FEW_STONES = 4;
	/** Dirt goes by hand as well, only four times as slowly. */
	private static final int MANY_CLODS = 12;
	private static final int MAX_ARMS = 3;
	private int armUses;
	private int arms;
	private int armedAt;

	/**
	 * A pickaxe for building and clearing up as well. By hand a climbing block of stone takes seven seconds, and nothing of it drops,
	 * so in the end it would stand in its own pit with nothing left to climb with.
	 */
	private boolean arm() {
		// What it is about to climb up on comes down again too.
		Integer key = stage == Stage.BUILD ? lowest() : null;
		boolean high = key != null && todo.get(key).iterator().next().getY() - terrain.feet().getY() > ALOFT;
		int uses = bag.pickaxeUses();
		if (uses > armUses || arms > 0 && age - armedAt > LOOK_SELDOM) {
			arms = 0;
			trades.remove("pickaxe");
		}
		armUses = uses;
		if (bag.usesOf("shovel") >= NEARLY_GONE) {
			trades.remove("shovel");
		} else if (!aloft() && !trades.containsKey("shovel") && terrain.placed.stream().filter(p -> terrain.loaded(p) && terrain.state(p).is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL)).limit(MANY_CLODS).count() == MANY_CLODS
				&& newTool("shovel")) {
			return true;
		}
		// One that it may not use, such as with Silk Touch, does not count. It would fetch those for ever.
		if (uses >= LOW_USES || arms >= MAX_ARMS || aloft()) {
			return false;
		}
		if (!high && terrain.placed.stream().filter(p -> terrain.loaded(p) && terrain.state(p).is(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE)).limit(FEW_STONES).count() < FEW_STONES) {
			return false;
		}
		if (!newTool("pickaxe") && (uses >= NEARLY_GONE || !carve())) {
			return false;
		}
		arms++;
		armedAt = age;
		return true;
	}

	/** A stone pickaxe out of what the build can spare. Returns false when there is not enough for that. */
	private boolean carve() {
		Item simple = Items.STONE_PICKAXE;
		Map<Item, Integer> one = Map.of(simple, bag.counts().getOrDefault(simple, 0) + 1);
		supply.scan(terrain, bag, pilot.site);
		if (!foreseen) {
			foresee();
		}
		sparing = true;
		boolean busy = plan(one, inChests(), table(), 1).missing.isEmpty() && fetch(one, 1);
		sparing = false;
		return busy;
	}

	/** Whether something that was missing can be had now, because climbing blocks are back in the bag. Tried once for each item. */
	private boolean attainable() {
		if (cannotGet.isEmpty()) {
			return false;
		}
		supply.scan(terrain, bag, pilot.site);
		return cannotGet.keySet().removeIf(item -> !retried.contains(item) && !leave.contains(item) && supply.plan(Map.of(item, 1), bag.counts(), Map.of(), Map.of(), table(), SmeltTask.available(pilot)).missing.isEmpty()
				&& retried.add(item));
	}

	private final Set<BlockPos> forgiven = new HashSet<>();
	/** It works its way out of a place where it has walled itself in. */
	private boolean breakout;

	/** Forgets what did not work, because things have changed since. */
	private void secondChance() {
		if (fast != null) {
			fast.forget();
		}
		hopeless.entrySet().removeIf(e -> {
			// It may have taken that block out itself, to get past. So this counts only the second time.
			boolean again = !FINAL.contains(e.getValue()) || UNSTABLE.equals(e.getValue()) && forgiven.add(e.getKey());
			if (again) {
				tries.remove(e.getKey());
			}
			return again;
		});
	}

	/** From so many blocks in a layer on it goes right up to them. */
	private static final int WIDE = 60;
	private static final int NO_STRIDES = 100;
	private static final int STRIDE_NODES = 2000;
	private static final int STRIDE_END = 2;
	private boolean striding;
	private int stridesAgain;

	/** So many layers go at once, from the floor of the lowest one. All of them are in reach from there. */
	private static final int LAYERS = 3;
	/** A layer much smaller than the one above it is a pit in there, and going through each pit on the way would be a climb each time. */
	private static final double SAME_SIZE = 0.6;
	/** As wide as it can clear in passing. */
	private static final int LANE = 9;
	private static final int NEAR = 6;
	/** So far beyond the next block it goes in one go. */
	private static final int FURTHER = 5;
	private static final double LEAVING = 4.2;
	private static final double BEHIND = 6;
	private static final double OTHER_LANE = 8;
	/** Without a block in that time it goes on the old way for a while. */
	private static final int SWEEP_LIMIT = 100;
	/** The same in the middle of a block, which can take long by hand. */
	private static final int SLOW_LIMIT = 300;
	private static final int A_JUMP = 12;
	/** When it last stood on something. */
	private int footing;
	/** Every so often it lets everything come in, so that it also gets to eat, to make room and to look after its tools. */
	private static final int REST_EVERY = 600;
	private int bandTop;
	private int bandLow = Integer.MAX_VALUE;
	private boolean sweeping;
	private BlockPos sweepTo;
	private int sweepBack = 1;
	/** Ticks spent standing there without anything coming out. */
	private int barren;
	private int barrenSince;
	/** How often it has set out since the last block came out. */
	private int legs;
	private static final int MAX_LEGS = 10;
	/** For the scenes: flies while it clears in passing, as 0.3.0 to 0.4.2 did. */
	static boolean soars;
	/** For the scenes: sets out as often as it likes. */
	static boolean tireless;
	private int rested;
	private int sweptAt;

	/**
	 * Digs out the site in lanes, without standing still for it as long as nothing gets left behind. Returns false when there is
	 * nothing it could do that way.
	 */
	private boolean sweep() {
		sweptAt = terrain.player.tickCount;
		sweeping &= walker.active();
		if (terrain.player.onGround() && !terrain.player.isInWater()) {
			// Bobbing in water it touches the bottom every now and then. Then its hands and this took turns with one block, and neither got through.
			footing = age;
		}
		if (walker.active() && !sweeping) {
			return false;
		}
		pilot.far.takeGone().stream().filter(p -> digSet.contains(p) && dugOut(p)).forEach(this::dug);
		if (sweeping && digSet.size() < WIDE && digSet.stream().allMatch(p -> pilot.far.asked(p) || !mayGo(p))) {
			// On to where the last one was it would end up standing in a place that the build wants a block in.
			walker.cancel();
			sweeping = false;
		}
		if (age < stridesAgain) {
			return false;
		}
		if (unarmed()) {
			// By hand the rest of the lane would take longer than the way to the chests.
			if (sweeping) {
				walker.cancel();
				sweeping = false;
			}
			return true;
		}
		if (lastDig != barrenSince) {
			barrenSince = lastDig;
			barren = 0;
			legs = 0;
		}
		if (legs > MAX_LEGS && !tireless) {
			legs = 0;
			return endSweep("set out " + MAX_LEGS + " times without a block coming out");
		}
		if (barren > (pilot.far.underWay() ? SLOW_LIMIT : SWEEP_LIMIT)) {
			return endSweep("nothing dug for " + barren + " ticks");
		}
		List<BlockPos> near = near();
		BlockPos next = null;
		boolean arriving = walker.active() && terrain.feet().distSqr(sweepTo) <= 4 && walker.inTheWay() == null;
		boolean rest = age - rested > REST_EVERY;
		if (!walker.active() || arriving) {
			if (rest && !walker.active()) {
				if (!pilot.far.busy()) {
					rested = age;
				}
				return true;
			}
			if (!inBand()) {
				if (pilot.far.busy()) {
					return true;
				}
				if (!nextBand()) {
					return false;
				}
				near = near();
			}
			next = rest ? null : nextInLane(near);
		}
		if (next != null && !setOut(next) && !walker.active() && near.isEmpty() && !pilot.far.busy()) {
			return endSweep("no place to dig " + next.toShortString() + " from");
		}
		if (walker.active()) {
			BlockPos way = walker.inTheWay();
			// On stairs down the next step counts as holding the one before, but it has to go all the same.
			boolean opens = way != null && opens(way);
			boolean stay = opens || firm() && walker.planned() && near.stream().anyMatch(p -> !walker.needs(p) && leaving(p));
			if (stay) {
				barren++;
			} else {
				barren = 0;
				boolean hands = walker.handsBusy();
				if (walker.tick() == Hands.Result.FAILED) {
					return endSweep("no way to " + sweepTo.toShortString());
				}
				if (hands) {
					return true;
				}
			}
			// It may have found its way only just now.
			List<BlockPos> wishes = new ArrayList<>(near);
			wishes.removeIf(p -> p.equals(way) || walker.needs(p));
			if (opens) {
				wishes.addFirst(way);
			}
			pilot.far.sweep(wishes);
			return true;
		}
		barren++;
		if (near.isEmpty()) {
			// All that is left is what it stands on.
			near = around(p -> terrain.holds(p) && terrain.groundWithin(p, terrain.safeDrop(p)));
		}
		if (near.isEmpty() && !pilot.far.busy()) {
			return endSweep("nothing in reach but what it stands on");
		}
		pilot.far.sweep(near);
		return true;
	}

	/** Is at it right now. For anybody else who looks for a way or walks meanwhile, a fight for example, nothing gets dug on the way. */
	private boolean sweeps() {
		return sweeping && sweptAt == terrain.player.tickCount;
	}

	/** Not swimming or falling. Without ground under its feet it can't dig, and then waiting for that would be no use. */
	private boolean firm() {
		return age - footing <= A_JUMP;
	}

	/** Whether outfit() has something to do. */
	private boolean unarmed() {
		return List.of("pickaxe", "shovel").stream().anyMatch(kind -> (!bag.equipped(kind) || wearsOut(kind)) && toolless.getOrDefault(kind, 0) <= age && worthTool(kind));
	}

	private boolean worthTool(String kind) {
		var suits = kind.equals("pickaxe") ? net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE : net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL;
		return digSet.size() >= WORTH_A_TOOL && digSet.stream().filter(p -> terrain.state(p).is(suits)).limit(WORTH_A_TOOL).count() == WORTH_A_TOOL;
	}

	/** Begun by hand, so it is finished by hand. */
	private BlockPos byHand;

	private boolean opens(BlockPos way) {
		if (way.equals(byHand) || !sweeps() || !digSet.contains(way) || !mayGo(way) || terrain.holds(way) || !pilot.far.sweeps(way)) {
			return false;
		}
		if (!firm()) {
			// Bobbing in running water it stands on the surface every now and then. Then its hands and this took turns with one block, for good.
			Pilot.debug("no firm ground here, so it digs out " + way.toShortString() + " by hand");
			byHand = way;
			return false;
		}
		return true;
	}

	private boolean endSweep(String why) {
		Pilot.debug("one after the other for now, at " + terrain.feet().toShortString() + ": " + why);
		if (sweeping) {
			walker.cancel();
		}
		sweeping = false;
		barren = 0;
		stridesAgain = age + NO_STRIDES;
		return false;
	}

	/** Not under gravel, which would come down into a place it has just cleared. */
	private boolean mayGo(BlockPos pos) {
		return !deferred.contains(pos) && !hopeless.containsKey(pos) && !soaked(pos) && !dugOut(pos)
				&& !(terrain.state(pos.above()).getBlock() instanceof FallingBlock && digSet.contains(pos.above()));
	}

	private boolean inBand() {
		return digs.values().stream().flatMap(Set::stream).filter(p -> p.getY() >= bandLow && p.getY() <= bandTop).anyMatch(p -> mayGo(p) && pilot.far.suits(p));
	}

	/** From the uppermost layer with something left in it down. Returns false when there is none. */
	private boolean nextBand() {
		for (Map.Entry<Integer, Set<BlockPos>> level : digs.entrySet()) {
			if (level.getValue().stream().noneMatch(p -> mayGo(p) && pilot.far.suits(p))) {
				continue;
			}
			bandTop = level.getKey();
			bandLow = bandTop;
			while (bandTop - bandLow < LAYERS - 1 && digs.containsKey(bandLow - 1) && digs.get(bandLow - 1).size() >= SAME_SIZE * digs.get(bandLow).size()) {
				bandLow--;
			}
			Pilot.debug("digging out layers " + bandLow + " to " + bandTop + ", " + digSet.size() + " blocks to go");
			return true;
		}
		return false;
	}

	/** What it can dig right now, the first to get out of reach first. */
	private List<BlockPos> near() {
		boolean walks = walker.active();
		List<BlockPos> near = around(p -> !terrain.holds(p) && !(walks && walker.needs(p)));
		Vec3 eye = terrain.player.getEyePosition();
		Vec3 way = walks ? Vec3.atCenterOf(sweepTo).subtract(eye) : Vec3.ZERO;
		near.sort(walks ? Comparator.comparingDouble(p -> (p.getX() + 0.5 - eye.x) * way.x + (p.getZ() + 0.5 - eye.z) * way.z)
				: Comparator.comparingDouble(p -> -FarDig.distance(eye, p)));
		return near;
	}

	private List<BlockPos> around(java.util.function.Predicate<BlockPos> wanted) {
		BlockPos feet = terrain.feet();
		List<BlockPos> found = new ArrayList<>();
		int low = Math.max(bandLow, feet.getY() - NEAR);
		int high = Math.min(bandTop, feet.getY() + NEAR + 1);
		if (low > high) {
			return found;
		}
		for (BlockPos at : BlockPos.betweenClosed(feet.getX() - NEAR, low, feet.getZ() - NEAR, feet.getX() + NEAR, high, feet.getZ() + NEAR)) {
			if (digSet.contains(at) && mayGo(at) && pilot.far.sweeps(at) && wanted.test(at)) {
				found.add(at.immutable());
			}
		}
		return found;
	}

	/** One more step, and it would have to come back for this. */
	private boolean leaving(BlockPos pos) {
		Vec3 eye = terrain.player.getEyePosition();
		return !pilot.far.asked(pos) && FarDig.distance(eye, pos) > LEAVING
				&& (pos.getX() + 0.5 - eye.x) * (sweepTo.getX() + 0.5 - eye.x) + (pos.getZ() + 0.5 - eye.z) * (sweepTo.getZ() + 0.5 - eye.z) < 0;
	}

	private int lane(BlockPos pos) {
		return Math.floorDiv(pos.getZ() - plan.corner.getZ(), LANE);
	}

	/** The next block that is out of reach: along the lane first, and what it has passed already or lies in another lane only when it is close. */
	private BlockPos nextInLane(List<BlockPos> near) {
		Set<BlockPos> here = new HashSet<>(near);
		Vec3 at = terrain.player.position();
		Vec3 eye = terrain.player.getEyePosition();
		int lane = lane(terrain.feet());
		BlockPos best = null;
		double least = Double.MAX_VALUE;
		for (int y = bandTop; y >= bandLow; y--) {
			for (BlockPos pos : digs.getOrDefault(y, Set.of())) {
				double dx = pos.getX() + 0.5 - at.x;
				double dz = pos.getZ() + 0.5 - at.z;
				double cost = Math.sqrt(dx * dx + dz * dz) + (dx * sweepBack < 0 ? BEHIND : 0) + (lane(pos) != lane ? OTHER_LANE : 0) + bandTop - y;
				if (cost < least && !here.contains(pos) && !pilot.far.asked(pos) && !terrain.underfoot(pos) && mayGo(pos) && pilot.far.suits(pos)
						// What it still walks on comes out once it is there.
						&& !(walker.active() && FarDig.distance(eye, pos) < LEAVING)) {
					best = pos;
					least = cost;
				}
			}
		}
		return best;
	}

	/** Walks on to where it gets at this block, and a little further if there is more. Returns false when it knows no such place. */
	private boolean setOut(BlockPos next) {
		BlockPos feet = terrain.feet();
		int dx = next.getX() - feet.getX();
		if (Math.abs(dx) > 1) {
			sweepBack = Integer.signum(dx);
		}
		int middle = plan.corner.getZ() + lane(next) * LANE + LANE / 2;
		BlockPos spot = null;
		for (int step = FURTHER; step >= 0 && spot == null; step--) {
			spot = stand(next.getX() + sweepBack * step, next.getY(), middle);
		}
		spot = spot == null ? stand(next.getX(), next.getY(), next.getZ()) : spot;
		if (spot == null || spot.distSqr(feet) <= 1) {
			if (!walker.active() && age >= wayOutAt) {
				wayOutAt = age + SWEEP_LIMIT;
				sweepTo = next;
				sweeping = true;
				stride(PathSearch.within(terrain, List.of(next)));
				return true;
			}
			return false;
		}
		if (walker.active() && spot.equals(sweepTo)) {
			return true;
		}
		sweepTo = spot;
		sweeping = true;
		stride(PathSearch.closer(spot, 1));
		return true;
	}

	private void stride(PathSearch.Goal goal) {
		legs++;
		if (soars) {
			walker.start(goal, true, null, STRIDE_NODES);
		} else {
			walker.stride(goal, STRIDE_NODES);
		}
	}

	private int wayOutAt;

	/** On the floor of these layers in a column that is dug out or will be, or null when nobody can stand there. */
	private BlockPos stand(int x, int y, int z) {
		BlockPos at = new BlockPos(x, y, z);
		if (!comesOut(at) || !terrain.loaded(at)) {
			return null;
		}
		while (at.getY() > bandLow && comesOut(at.below())) {
			at = at.below();
		}
		return terrain.floor(at.below()) && comesOut(at.above()) ? at : null;
	}

	private boolean comesOut(BlockPos pos) {
		return terrain.passable(pos) || digSet.contains(pos) && mayGo(pos) && pilot.far.suits(pos);
	}

	/** Takes out the blocks on the dig list from the top down. Returns false when there is nothing left it can reach. */
	private boolean digStep() {
		if (digging != null) {
			if (dugOut(digging)) {
				dug(digging);
				digging = null;
			} else if (hands.dig(digging) == Hands.Result.FAILED) {
				failDig(digging);
				digging = null;
			}
			return true;
		}
		if (stage == Stage.CLEAR && pilot.far.on() && sweep()) {
			return true;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				if (striding) {
					stridesAgain = age + NO_STRIDES;
				} else {
					heading.forEach(this::failDig);
				}
			} else if (!walker.handsBusy()) {
				// In a wide site it walks most of the time. What it still has to walk on stays.
				for (Set<BlockPos> level : digs.values()) {
					List<BlockPos> open = level.stream().filter(p -> pilot.far.can(p) && !terrain.holds(p) && !walker.needs(p) && !deferred.contains(p) && !hopeless.containsKey(p) && !soaked(p) && !dugOut(p))
							.sorted(Comparator.comparingDouble(p -> p.distToCenterSqr(terrain.player.position()))).toList();
					if (!open.isEmpty()) {
						pilot.far.tick(open);
						break;
					}
				}
			}
			return true;
		}
		pilot.far.takeGone().stream().filter(p -> digSet.contains(p) && dugOut(p)).forEach(this::dug);
		for (Set<BlockPos> level : digs.values()) {
			List<BlockPos> open = level.stream().filter(p -> !deferred.contains(p) && !hopeless.containsKey(p) && !soaked(p)).toList();
			if (open.isEmpty()) {
				continue;
			}
			List<BlockPos> late = open.stream().filter(this::dugOut).toList();
			if (!late.isEmpty()) {
				late.forEach(this::dug);
				return true;
			}
			if (pilot.far.tick(open.stream().filter(p -> !terrain.holds(p) && pilot.far.can(p))
					.sorted(Comparator.comparingDouble(p -> p.distToCenterSqr(terrain.player.position()))).toList())) {
				return true;
			}
			BlockPos here = open.stream().filter(p -> PathSearch.canReach(terrain, p) && terrain.mayBreak(p)
							&& !(terrain.underfoot(p) && !terrain.groundWithin(p, terrain.safeDrop(p))))
					.min(Comparator.comparingDouble(p -> p.distToCenterSqr(terrain.player.position()))).orElse(null);
			if (here != null) {
				digging = here;
				return true;
			}
			heading = closest(open, TARGETS);
			if (goThere(heading.getFirst())) {
				return true;
			}
			List<BlockPos> far = heading.stream().filter(pilot.far::suits).toList();
			// Already there and still not dug, it would set out for the same place for ever.
			striding = open.size() > WIDE && age >= stridesAgain && pilot.far.suits(heading.getFirst()) && terrain.feet().distSqr(heading.getFirst()) > STRIDE_END * STRIDE_END;
			if (striding) {
				// One step is enough to reach the next one, but then it stops for every few blocks.
				walker.start(PathSearch.closer(heading.getFirst(), STRIDE_END), true, null, STRIDE_NODES);
				return true;
			}
			if (!approach(heading.getFirst(), far.isEmpty() ? PathSearch.reach(terrain, heading) : PathSearch.within(terrain, far), true, this::scaffold)) {
				failDig(heading.getFirst());
			}
			return true;
		}
		return false;
	}

	private boolean dugOut(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return state.isAir() || state.getBlock() instanceof LiquidBlock;
	}

	private void dug(BlockPos pos) {
		lastDig = age;
		progressed = true;
		progressedSinceSurvey = true;
		terrain.gone(pos);
		own.remove(pos);
		fills.remove(pos);
		refresh(pos);
	}

	private void failDig(BlockPos pos) {
		if (!digSet.contains(pos)) {
			return;
		}
		deferred.add(pos);
		if (tries.merge(pos, 1, Integer::sum) > 3) {
			hopeless.put(pos, "in the way and I could not dig it out");
		}
	}

	// ---- Placing

	private void build() {
		confirm();
		if (clearing != null) {
			clearStep();
			return;
		}
		if (pools.size() > 0 && age % 10 == 0) {
			pools.look(terrain::loaded, p -> terrain.loaded(p) && terrain.state(p).getBlock() instanceof LiquidBlock && Rules.water(terrain.state(p)), terrain.feet());
		}
		if (!stocked && stock()) {
			return;
		}
		if (atPit) {
			atPit = false;
			if (farFromHome()) {
				// Straight on with what it came for. From down here the site is far enough away to walk back to first.
				working = true;
				gather(wants);
				working = false;
				return;
			}
		}
		if (finishing != null && finish()) {
			return;
		}
		if (shop != Shop.REST && workshop()) {
			return;
		}
		if (barrelling && (!bag.settled() || shelve())) {
			// Building first, it put the planks for the barrel up on the site, twelve at a time.
			return;
		}
		if (!equipping && fast()) {
			return;
		}
		if (place()) {
			return;
		}
		if (digging != null) {
			digStep();
			return;
		}
		// What is in which slot can still be old news. That is good enough for placing, but not for a trip.
		boolean settled = bag.settled();
		if (!settled && (equipping || cameDown || !errand.isEmpty() || !temps.isEmpty() || todoKey.isEmpty())) {
			return;
		}
		if (unprop()) {
			return;
		}
		boolean below = terrain.feet().getY() < plan.corner.getY() - 5 && terrain.covered(terrain.feet());
		climbs = below ? climbs : 0;
		if (terrain.feet().distSqr(nearestCorner()) > square(FAR) || below && climbs++ < MAX_CLIMBS) {
			startSub(null, () -> new WalkTask(pilot, nearestCorner(), 16));
			return;
		}
		if (temps.isEmpty() && clearColumns()) {
			return;
		}
		if (settled && goesOn()) {
			return;
		}
		if (!temps.isEmpty()) {
			support();
			return;
		}
		if (settled && arm()) {
			return;
		}
		if (drains()) {
			// Before a roof goes over it.
			stage = Stage.CLEAR;
			return;
		}
		if (settled && plan.sizeY > CLIMB_HEIGHT && !todoKey.isEmpty() && spare() < climb() && wantScaffold()) {
			return;
		}
		if (settled && plan.sizeY > LONG_CLIMB && (topUp() || clearOld())) {
			return;
		}
		boolean up = aloft();
		int ahead = 0;
		held = 0;
		Set<Item> waiting = new HashSet<>();
		if (wide && pieces(waiting)) {
			return;
		}
		// A copy, because positions that came right by themselves are taken off the list on the way.
		for (Integer key : wide ? List.<Integer>of() : List.copyOf(todo.keySet())) {
			Set<BlockPos> level = todo.get(key);
			if (level == null) {
				continue;
			}
			List<BlockPos> near = level.stream().filter(p -> p.distToCenterSqr(terrain.player.position()) < 100).toList();
			Boolean result = near.isEmpty() ? null : work(near);
			if (result == null && near.size() < level.size()) {
				result = work(closest(level, NEAREST));
			}
			if (result == null && level.size() > NEAREST) {
				result = work(List.copyOf(level));
			}
			if (result != null) {
				picked = key;
				return;
			}
			waiting.addAll(lacks);
			lacks.clear();
			if (waiting.isEmpty()) {
				if (level.stream().anyMatch(this::burns) && ++held > AHEAD) {
					break;
				}
				continue;
			}
			if (!up || ++ahead > AHEAD) {
				break;
			}
			if (ahead == 1 && (unpack(waiting) || craftHere(waiting))) {
				return;
			}
		}
		if (!settled) {
			return;
		}
		if (!waiting.isEmpty()) {
			gather(waiting);
			return;
		}
		if (held > 0) {
			// Nothing else is left to do meanwhile.
			Set<Item> items = Set.copyOf(soon.keySet());
			soon.clear();
			patient = true;
			gather(items);
			patient = false;
			return;
		}
		if (!dry && pools.size() > 0 && pools.filling(p -> todoKey.containsKey(p) && !Rules.same(terrain.state(p), plan.want(p)), p -> todoKey.containsKey(p) && !hopeless.containsKey(p)
				&& !Rules.same(terrain.state(p), plan.want(p)), age, SETTLING + answer())) {
			return;
		}
		endRound();
	}

	/** The same for a wide site: all layers of a piece together, and then the next piece. Returns true when it has started on something. */
	private boolean pieces(Set<Item> waiting) {
		int bay = -1;
		boolean gap = false;
		least = 1;
		held = 0;
		for (Integer first = todo.isEmpty() ? null : todo.firstKey(); first != null; ) {
			int from = first >> 4 << 4;
			if (bay(from) != bay) {
				held += gap ? 1 : 0;
				gap = false;
				if (!waiting.isEmpty() || held > BAYS_AHEAD) {
					// First what these layers lack. The next ones would shut some of them in.
					break;
				}
			}
			bay = bay(from);
			List<BlockPos> cells = new ArrayList<>();
			todo.subMap(from, from + 16).values().forEach(cells::addAll);
			Boolean result = work(closest(cells, NEAREST));
			if (result == null && cells.size() > NEAREST) {
				result = work(cells);
			}
			if (result != null) {
				picked = first;
				least = 1;
				return true;
			}
			waiting.addAll(lacks);
			lacks.clear();
			gap |= cells.stream().anyMatch(this::burns);
			least = waiting.isEmpty() ? 1 : WORTH_IT;
			first = todo.ceilingKey(from + 16);
		}
		held += gap ? 1 : 0;
		least = 1;
		return false;
	}

	/** Groups of layers with gaps for what is still in the furnaces. */
	private int held;
	/** So many of them get a next one on top of them before it waits for the furnaces. */
	private static final int BAYS_AHEAD = 1;

	/** From the middle of a block, with some room for not standing exactly there. */
	private static final double PROP_REACH = 4.9;
	private static final int MAX_PROP_WALKS = 12;
	private int propWalks;

	/** Takes the props out from under the candles that stand. Right away, because what comes next goes around and above them. */
	private boolean unprop() {
		if (fast == null || !pilot.far.on()) {
			return false;
		}
		List<BlockPos> props = terrain.placed.stream().filter(p -> terrain.loaded(p) && hovering(p.above())).toList();
		if (props.isEmpty()) {
			propWalks = 0;
			return false;
		}
		props.stream().filter(p -> terrain.state(p).isAir()).forEach(terrain::gone);
		List<BlockPos> done = props.stream().filter(p -> !terrain.state(p).isAir() && (!todoKey.containsKey(p.above()) || hopeless.containsKey(p.above()))).toList();
		if (done.stream().anyMatch(p -> unsure.containsKey(p.above()))) {
			// The server may still refuse one, and then it needs what is under it.
			return true;
		}
		List<BlockPos> near = done.stream().filter(p -> !terrain.underfoot(p) && pilot.far.can(p)).toList();
		if (!near.isEmpty() && pilot.far.tick(near)) {
			return true;
		}
		if (done.isEmpty() || propWalks >= MAX_PROP_WALKS || todoKey.keySet().stream().anyMatch(p -> hovering(p) && possible(p))) {
			return false;
		}
		propWalks++;
		Pilot.debug("to " + done.size() + " blocks under candles near " + done.getFirst().toShortString());
		heading = done;
		PathSearch.Goal goal = PathSearch.within(terrain, done);
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = stand(pos, null).add(0, hands.placer.eyeHeight(false), 0);
				return !props.contains(pos.below()) && done.stream().anyMatch(p -> FarDig.distance(eye, p) < PROP_REACH);
			}

			@Override
			public double estimate(BlockPos pos) {
				return goal.estimate(pos);
			}

			@Override
			public double span(BlockPos pos) {
				return goal.span(pos);
			}
		}, effort >= 1, this::scaffold);
		return true;
	}

	/** Layers it goes on with up there for as long as it has something for them, before it climbs all the way down for what the lowest one lacks. */
	private static final int AHEAD = 6;
	/** What the positions it looked at last cannot be done without. */
	private final Set<Item> lacks = new HashSet<>();

	/** Walks up from right below the site, one after the other. */
	private static final int MAX_CLIMBS = 3;
	private int climbs;
	private static final int MAX_EQUIPS = 20;

	/** In the middle of making pickaxes for a long dig. Otherwise it builds with the cobblestone meant for them, and starts all over. */
	private boolean equipping;
	private int equips;
	/** What it went to gather last. */
	private Set<Item> wants = Set.of();
	/** What it is on the way down for. */
	private Set<Item> errand = Set.of();
	/** Steps it has taken for that down here. */
	private int errands;
	private static final int MAX_ERRANDS = 60;
	private boolean cameDown;

	/**
	 * The column may end on a ledge that still counts as up on the build. Without this it forgot what it had come down for, saw
	 * something to do for what was left in the bag, and climbed all the way up again for a few blocks.
	 */
	private boolean goesOn() {
		if (equipping) {
			gather(wants);
			return true;
		}
		boolean down = cameDown;
		cameDown = false;
		Set<Item> items = errand.stream().filter(i -> bag.count(s -> s.is(i)) == 0 && !cannotGet.containsKey(i)).collect(Collectors.toSet());
		errand = Set.of();
		if (!items.isEmpty()) {
			boolean aloft = aloft();
			gather(items);
			if (!aloft && ++errands < MAX_ERRANDS) {
				// Sand out of a box, then a furnace, then the dye: it takes many steps, and after the first one it went up again without the glass.
				errand = items;
			}
			return true;
		}
		if (down && aloft() && terrain.feet().getY() - plan.corner.getY() <= 2 * ALOFT && plan.sizeY > LONG_CLIMB && !todoKey.isEmpty() && lacksMaterials()) {
			// From down there it can take the next load along.
			startSub(null, () -> new WalkTask(pilot, home(), 8));
			return true;
		}
		return false;
	}

	/** It is on the ground anyway, so it takes along what comes next. Or it would have to come down again for that right after the climb. */
	private boolean topUp() {
		if (aloft()) {
			waitedLong = false;
			toppedUp = false;
			topUps = 0;
			roomy = false;
			tossing = 0;
			loaded = false;
			loads = 0;
			return false;
		}
		Integer key = lowest();
		if (toppedUp || key == null || todo.get(key).iterator().next().getY() - terrain.feet().getY() <= ALOFT) {
			return false;
		}
		if (topUps == 0) {
			supply.scan(terrain, bag, pilot.site);
			foresee();
		}
		if (makeRoom() || loadBoxes()) {
			return true;
		}
		Map<Item, Integer> chests = inChests();
		Map<Item, Integer> list = enoughFor(shopping(Map.of()), chests);
		Supply.Plan steps = plan(list, chests, table(), 0);
		// What is in the bag already gets made in any case. Up there it would be of no use as it is.
		toppedUp = list.isEmpty() || steps.done() || !atHand(steps) || !steps.take.isEmpty() && free() < ROOM_TO_TOP_UP || ++topUps > MAX_TOP_UPS;
		if (toppedUp) {
			return false;
		}
		Pilot.debug("taking along " + describe(list));
		toppedUp = !fetch(list, 0);
		return !toppedUp;
	}

	/** Only what the chests and the bag are enough for. Everything else can wait until it is needed. */
	private Map<Item, Integer> enoughFor(Map<Item, Integer> wanted, Map<Item, Integer> chests) {
		boolean table = table();
		Map<Item, Integer> list = new LinkedHashMap<>(wanted);
		list.entrySet().removeIf(e -> !atHand(plan(Map.of(e.getKey(), e.getValue()), chests, table, 0)));
		while (list.size() > 1 && !atHand(plan(list, chests, table, 0))) {
			list.remove(List.copyOf(list.keySet()).getLast());
		}
		return list;
	}

	// ---- Stocking up

	/** Where the land of this world has what, or null when it doesn't know. */
	private final Abroad abroad;
	/** This trip goes further than one can see, by air. */
	private boolean away;
	private int journeysOut;
	private static final int MAX_JOURNEYS_OUT = 8;
	/** So many boxes it takes along for that, as long as this many slots stay free. */
	private static final int BOXES_OUT = 14;
	private static final int ROOM_OUT = 8;
	private static final int BYCATCH = 14;
	/** Further from the site than this it does nothing that has to do with the chests there. */
	private static final double OUT = 160;
	private static final int FAMISHED = 8;

	/** This trip goes to the Nether. */
	private boolean through;
	private ErrandTask.Errand offTo;

	private boolean beyond(Item item) {
		return abroad != null && distant(item) && abroad.beyond(Rules.name(item));
	}

	@Override
	java.util.function.Function<Pilot, Task> followedBy() {
		return offTo == null ? null : p -> new PortalTask(p, abroad.gate, pilot.site, q -> new ErrandTask(q, offTo), trip());
	}

	/** What was missing at the end, and how much of that and of what it is made of there was in the bag. */
	private Map<Item, Integer> lacked = Map.of();
	private final Map<Item, Integer> hadThen = new HashMap<>();
	private int usesThen;
	private int broughtBefore;
	/** Monsters leave these, so they don't mean that somebody has brought something. */
	private static final Set<String> LEFT_BY_MONSTERS = Set.of("string", "bone", "arrow", "gunpowder", "rotten_flesh", "spider_eye", "ender_pearl", "redstone", "stick", "glowstone_dust",
			"sugar", "glass_bottle", "iron_ingot", "potato", "carrot", "slime_ball", "phantom_membrane", "copper_ingot");

	private void remember(Map<Item, Integer> lacking) {
		lacked = lacking;
		hadThen.clear();
		Set<Item> useful = new HashSet<>(lacking.keySet());
		for (int deep = 0; deep < 3; deep++) {
			for (Item item : List.copyOf(useful)) {
				for (Recipes.Recipe recipe : Recipes.all().getOrDefault(item, List.of())) {
					recipe.grid().stream().filter(java.util.Objects::nonNull).forEach(i -> useful.addAll(i.items()));
				}
			}
		}
		useful.removeIf(i -> !lacking.containsKey(i) && (LEFT_BY_MONSTERS.contains(Rules.name(i)) || Bag.scaffold(new ItemStack(i)) || terrain.natural(Block.byItem(i).defaultBlockState())));
		useful.remove(Items.AIR);
		useful.forEach(i -> hadThen.put(i, carried(i)));
		usesThen = pilot.wings.uses();
		broughtBefore = 0;
	}

	@Override
	java.util.function.Function<Pilot, Task> again() {
		if (hadThen.isEmpty() && !complained.contains(WORN_WINGS)) {
			return null;
		}
		int brought = hadThen.entrySet().stream().mapToInt(e -> Math.max(0, carried(e.getKey()) - e.getValue())).sum();
		// Somebody may still be throwing it over.
		boolean all = brought > 0 && brought == broughtBefore;
		broughtBefore = brought;
		return all || complained.contains(WORN_WINGS) && pilot.wings.uses() - usesThen > MENDED_USES ? p -> new BuildTask(p, project) : null;
	}

	private static final int MENDED_USES = 150;

	@Override
	String waitsFor() {
		String what = lacked.entrySet().stream().sorted(Map.Entry.<Item, Integer>comparingByValue().reversed()).limit(5).map(e -> e.getValue() + " " + Rules.name(e.getKey())).collect(Collectors.joining(", "))
				+ (lacked.size() > 5 ? " and " + (lacked.size() - 5) + " more" : "");
		boolean worn = complained.contains(WORN_WINGS);
		return lacked.isEmpty() ? worn ? "a mended elytra" : null : what + (worn ? ", or a mended elytra so that I can fly there myself" : "");
	}

	private boolean distant(Item item) {
		return supply.distant.contains(item);
	}

	private boolean out() {
		BlockPos corner = nearestCorner();
		return Math.hypot(terrain.feet().getX() - corner.getX(), terrain.feet().getZ() - corner.getZ()) > OUT;
	}

	/** What is used up around here may be had from further away. Returns whether it is. */
	private boolean elsewhere(Item item) {
		String name = Rules.name(item);
		if (abroad == null || distant(item) || !abroad.ready() || abroad.best(name, 64, terrain.feet()) == null) {
			return false;
		}
		Pilot.debug("no more " + name + " around here, so it comes from further away from now on");
		abroad.usedUp.add(name);
		return true;
	}

	/** The next thing to get out there: the one with the shortest way from here. */
	private Item nearestOut() {
		Item best = null;
		double way = Double.MAX_VALUE;
		for (Item item : goals.keySet()) {
			if (passed.contains(item) || left(item) <= 0) {
				continue;
			}
			Abroad.Spot spot = abroad.best(Rules.name(item), left(item), terrain.feet());
			if (spot == null) {
				passed.add(item);
				duds.put(item, MAX_DUDS);
				return nearestOut();
			}
			double far = spot.place().distance(terrain.feet());
			if (!pilot.wings.lasts(far + spot.place().distance(plan.corner))) {
				// There, and home from there.
				if (!out()) {
					// It does not get there from home, so the next trip is for something else.
					duds.put(item, MAX_DUDS);
				}
				continue;
			}
			if (far < way) {
				way = far;
				best = item;
			}
		}
		return best;
	}

	private int ways;
	private static final int MAX_WAYS = 3;

	/** Why it cannot set out for something far away, or null when it can. */
	private String grounded(Item item) {
		if (!distant(item)) {
			return null;
		}
		if (starving() && meal() == null) {
			return HUNGER;
		}
		if (beyond(item)) {
			return pilot.wings.mendable() ? WORN_WINGS : null;
		}
		Abroad.Spot spot = abroad == null ? null : abroad.best(Rules.name(item), 64, plan.corner);
		// There, and home from there.
		return spot == null || pilot.wings.lasts(2 * spot.place().distance(plan.corner)) ? null : WORN_WINGS;
	}

	/** Repairs that came to nothing. After those it does without, until it is told to try again. */
	private static final int MAX_MENDS = 2;
	private int mends;
	/** So far it has to fly for what is missing, and the elytra is too worn for that. Otherwise 0. */
	private double flight;
	private Set<String> flightFor = Set.of();

	/** The longest way out there that the elytra would only last for once it is mended, or 0. */
	private double flight(Set<Item> items) {
		double most = 0;
		flightFor = new java.util.LinkedHashSet<>();
		if (!Mending.on() || abroad == null || mends >= MAX_MENDS || starving()) {
			return 0;
		}
		for (Item item : items) {
			double way = distant(item) ? abroad.way(Rules.name(item), plan.corner) : -1;
			if (way >= 0 && !pilot.wings.lasts(way) && pilot.wings.wouldLast(way)) {
				most = Math.max(most, way);
				flightFor.add(Rules.name(item));
			}
		}
		return most;
	}

	/** Returns false when it can't be done, and the count goes on without. */
	private boolean mendWings() {
		String what = flightFor.stream().limit(3).collect(Collectors.joining(", "));
		// A bit more than needed, or it would be too short again after the first turn.
		boolean begun = mend(Mender.Order.wings(pilot.wings, MARGIN * flight), "My elytra is too worn for the long way to the " + what);
		flight = 0;
		if (!begun) {
			mends = MAX_MENDS;
		}
		return begun;
	}

	private static final double MARGIN = 1.1;

	/** A pickaxe or the like with Mending is down to its reserve, and there is no other. Returns true while it is repaired. */
	private boolean mendTool(String kind) {
		if (!Mending.on() || mends >= MAX_MENDS || Mender.things(terrain.player).stream().noneMatch(s -> Mending.spares(s) && Rules.isTool(s, kind) && Bag.uses(s) <= 0)) {
			return false;
		}
		return mend(Mender.Order.tools(kind), "My " + kind + " is worn down to its reserve, and I have no other for this");
	}

	private boolean mend(Mender.Order order, String why) {
		RepairTask repair = RepairTask.first(pilot, order, why);
		String problem = repair.check();
		if (problem != null) {
			if (complained.add(problem)) {
				pilot.trouble(why + ". " + problem);
			}
			return false;
		}
		mends++;
		startSub(null, () -> repair);
		return true;
	}

	private static final String HUNGER = "I am hungry and have nothing to eat for such a long way";
	private static final String WORN_WINGS = "my elytra has too few uses left for the way there and back";

	/** Says once for each reason what it does not set out for. */
	private void complain(Set<Item> items) {
		for (String why : List.of(HUNGER, WORN_WINGS)) {
			List<Item> kept = items.stream().filter(i -> why.equals(grounded(i))).toList();
			if (!kept.isEmpty() && complained.add(why)) {
				pilot.trouble("I do not set out for " + kept.stream().limit(6).map(Rules::name).collect(Collectors.joining(", ")) + ": " + why + ". "
						+ (why.equals(HUNGER) ? "Give me food, or put some in a chest I know." : "Give me a mended one."));
			}
		}
	}

	private final Set<String> complained = new HashSet<>();

	/** Food in one of the chests, or null. */
	private Item meal() {
		return project.chests.values().stream().filter(c -> c != null).flatMap(c -> c.keySet().stream())
				.filter(i -> Bag.food(new ItemStack(i)) && !stuckInChest.contains(i)).findFirst().orElse(null);
	}

	private boolean starving() {
		return terrain.player.getFoodData().getFoodLevel() <= FAMISHED && bag.meals(Bag::food) == 0;
	}

	/** Better tools out of the chests than none at all. Returns true while it is busy. */
	private boolean kit() {
		for (String kind : new String[] {"_shovel", "_axe"}) {
			if (bag.count(s -> Bag.id(s).endsWith(kind) && Bag.uses(s) > 0) > 0 || free() <= LITTLE_ROOM) {
				continue;
			}
			for (String of : new String[] {"netherite", "diamond", "iron", "copper", "stone"}) {
				Item tool = Rules.item(of + kind);
				if (stored(tool) > 0 && needed(tool) == 0 && !stuckInChest.contains(tool)) {
					startSub(tool, () -> ChestTask.take(pilot, project, Map.of(tool, 1)));
					return true;
				}
			}
		}
		return false;
	}
	/** Where it is in fetching things: look whether that is worth it, back to the site, count, put away, get ready, go. */
	private enum Leg { LOOK, HOME, COUNT, STORE, EQUIP, TRIP }

	/** For fewer pieces than this no trip is made before the first block goes up. */
	private static final int WORTH_STOCKING = 128;
	private static final int MAX_RESTOCKS = 3;
	private static final int MAX_JOURNEYS = 60;
	private static final int MAX_RETURNS = 3;
	/** Trips in a row for the same thing that bring none of it. */
	private static final int MAX_DUDS = 2;
	private static final int MAX_BARRELS = 16;
	private static final int MAX_EQUIPPING = 40;
	/** A handful is not worth starting for. */
	private static final int HANDFUL = 16;
	/** Dug on the way there and back. */
	private static final int WAY_DIGS = 200;
	/** The ways over there lead through rock as well, and are long. */
	private static final int NETHER_DIGS = 1500;
	/** Uses left on all pickaxes together when new ones are due, and when it has to go home. */
	private static final int FEW_USES = 60;
	private static final int LAST_USES = 20;
	private static final int ONE_PICKAXE = 131;
	private static final int CLIMBERS = 64;
	private static final int PROVISIONS = 8;
	/** Things for its own work, which stay in the bag. */
	private static final Set<Item> TOOLING = Set.of(Items.STICK, Items.CRAFTING_TABLE, Items.BARREL, Items.BUCKET, Items.WATER_BUCKET);

	private boolean stocked;
	private Leg leg = Leg.LOOK;
	private int restocks;
	private int climbers;
	/** What this trip is for, in the order in which it goes for it, and how much of each there was at the start. */
	private final Map<Item, Integer> goals = new LinkedHashMap<>();
	private final Map<Item, Integer> had = new HashMap<>();
	private final Set<Item> passed = new HashSet<>();
	private final Map<Item, Integer> duds = new HashMap<>();
	/** This trip goes underground. */
	private boolean below;
	/** Nothing more to fetch, only to put away. */
	private boolean ending;
	private int journeys;
	private int returns;
	private int fruitless;
	/** The last trip brought all it was for, or at least a handful. */
	private boolean paid;
	private int leastToGo = Integer.MAX_VALUE;
	private int fittings;
	private boolean dirtTried;
	private boolean kitTried;
	private boolean shelfTried;
	private boolean unloaded;
	private int emptied;
	private int rearmed;
	private Item going;
	private int goingBefore;
	private String ended = "";
	/** Chests that had no room for the stock. */
	private final Set<BlockPos> brimming = new HashSet<>();
	private boolean shelving;
	private boolean noShelves;
	private int barrels;
	private int barrelTries;

	private boolean stocking() {
		return !stocked && stage == Stage.BUILD && leg != Leg.LOOK;
	}

	/**
	 * Fetches what the whole rest of the build takes and puts it into the chests, before the first block goes up. Going down into the
	 * mine for the next few layers only took most of the time of a build. Returns false once there is nothing left worth a trip.
	 */
	private boolean stock() {
		if (!project.stock() && abroad == null || terrain.level.dimension() != net.minecraft.world.level.Level.OVERWORLD) {
			stockedUp();
			return false;
		}
		switch (leg) {
			case LOOK -> {
				if (abroad != null && !abroad.looked()) {
					if (!mapping) {
						supply.scan(terrain, bag, pilot.site);
						foresee();
						mapping = lacking;
					}
					if (mapping) {
						return true;
					}
				}
				mapping = false;
				supply.scan(terrain, bag, pilot.site);
				foresee();
				if (raw.keySet().stream().noneMatch(this::distant) && (!project.stock() || raw.values().stream().mapToInt(Integer::intValue).sum() < WORTH_STOCKING)) {
					stockedUp();
					return false;
				}
				climbers = bag.keepScaffold;
				bag.keepScaffold = Math.min(climbers, CLIMBERS);
				bag.hoards = true;
				leg = Leg.HOME;
			}
			case HOME -> {
				cameDown = false;
				if (comeDown()) {
					return true;
				}
				boolean under = terrain.feet().getY() < plan.corner.getY() - 5 && terrain.covered(terrain.feet());
				if ((under || farFromHome()) && returns++ < MAX_RETURNS) {
					startSub(null, () -> new WalkTask(pilot, nearestCorner(), 16));
					return true;
				}
				returns = 0;
				leg = Leg.COUNT;
			}
			case COUNT -> {
				ending = !count();
				if (flight > 0) {
					if (mendWings()) {
						return true;
					}
					ending = !count();
				}
				leg = Leg.STORE;
			}
			case STORE -> {
				if ((ending ? free() < ELBOW_ROOM : free() < ROOMY && stacks(goals) > free() - LITTLE_ROOM) && putAway()) {
					return true;
				}
				if (ending) {
					stockedUp();
					return false;
				}
				fittings = 0;
				kitTried = false;
				hoeSteps = 0;
				dirtTried = false;
				shelfTried = false;
				unloaded = false;
				emptied = 0;
				leg = Leg.EQUIP;
			}
			case EQUIP -> {
				if (!unloaded && bakes(0) && bake()) {
					return true;
				}
				if (!unloaded && equip() || stacks(goals) > free() - LITTLE_ROOM && unload()) {
					return true;
				}
				if (journeys++ == 0) {
					pilot.say("First I fetch what the whole build still takes: " + describe(goals) + ". Then I build. /builder stock off skips that.");
				}
				Pilot.debug("trip " + journeys + " for " + describe(goals) + ", with " + bag.slots());
				goals.keySet().forEach(item -> had.put(item, carried(item)));
				thrown = 0;
				if (through) {
					offTo = new ErrandTask.Errand(goals, pilot.site, p -> new BuildTask(p, project));
					finish("Off to the Nether for " + describe(goals) + ", and then I go on.");
					return true;
				}
				replans = 0;
				if (away) {
					bag.travels(s -> needed(s.getItem()) > 0 || planned.containsKey(s.getItem()) || raw.containsKey(s.getItem()) || TOOLING.contains(s.getItem()));
				}
				leg = Leg.TRIP;
			}
			case TRIP -> {
				if (!travel()) {
					bag.home();
					paid = goals.keySet().stream().allMatch(i -> left(i) <= 0) || goals.keySet().stream().mapToInt(i -> Math.max(0, carried(i) - had.get(i))).sum() >= HANDFUL;
					Pilot.debug("back with " + goals.keySet().stream().map(i -> carried(i) - had.get(i) + " of " + goals.get(i) + " " + Rules.name(i)).collect(Collectors.joining(", ")) + ", " + ended);
					leg = Leg.HOME;
				}
			}
		}
		return true;
	}

	private void stockedUp() {
		if (bag.hoards) {
			bag.hoards = false;
			bag.keepScaffold = climbers;
		}
		if (leg != Leg.LOOK && journeys > 0) {
			pilot.say("That is all I can fetch for now, so I build.");
		}
		Pilot.debug("stocked up after " + journeys + " trips, still to be fetched: " + describe(raw));
		stocked = true;
		leg = Leg.LOOK;
	}

	/** In the mine, or what it takes tunnels to get at. Everything else lies about on the surface. */
	private boolean deep(Item item) {
		String name = Rules.name(item);
		return !distant(item) && (Supply.ORES.containsKey(name) || name.equals("cobblestone") || name.equals("cobbled_deepslate") || supply.hidden.contains(item));
	}

	/** Down in one go, past the ores from the highest to the lowest, with the rock that fills the bag after those it would crowd out. */
	private static int height(Item item) {
		String name = Rules.name(item);
		return name.equals("cobblestone") ? 10 : name.equals("cobbled_deepslate") ? -17 : name.equals("tuff") ? -10 : MineTask.HEIGHTS.getOrDefault(Supply.ORES.getOrDefault(name, ""), 100);
	}

	/** Works out what the next trip is for. Returns false when none is worth it. */
	private boolean count() {
		supply.settle(terrain, bag, pilot.site);
		foresee();
		goals.clear();
		had.clear();
		passed.clear();
		going = null;
		Map<Item, Integer> rest = new HashMap<>(raw);
		rest.keySet().removeIf(item -> duds.getOrDefault(item, 0) >= MAX_DUDS || beyond(item) && ErrandTask.useless(item));
		flight = flight(rest.keySet());
		if (flight > 0) {
			// First that, and then it counts again.
			return true;
		}
		int all = rest.values().stream().mapToInt(Integer::intValue).sum();
		// Five flowers were all it went for, and it has them. That is a small trip, but not one in vain.
		fruitless = !paid && all > leastToGo - HANDFUL ? fruitless + 1 : 0;
		paid = false;
		leastToGo = Math.min(leastToGo, all);
		// What is out of reach must not keep it from fetching the rest.
		complain(rest.keySet());
		rest.keySet().removeIf(item -> grounded(item) != null);
		int left = rest.values().stream().mapToInt(Integer::intValue).sum();
		Pilot.debug("to stock up: " + describe(rest) + ", in the chests " + describe(inChests()));
		if (left < WORTH_STOCKING || !project.stock()) {
			// A handful from around here can wait until it builds. What lies far away can't, a few of each at a time.
			rest.keySet().removeIf(item -> !distant(item));
		}
		if (rest.isEmpty() || journeys >= MAX_JOURNEYS || fruitless >= MAX_DUDS) {
			return false;
		}
		away = rest.keySet().stream().allMatch(this::distant);
		through = away && rest.keySet().stream().allMatch(this::beyond);
		below = !away && rest.keySet().stream().allMatch(item -> deep(item) || distant(item));
		rest.entrySet().stream().filter(e -> distant(e.getKey()) == away && (away ? beyond(e.getKey()) == through : deep(e.getKey()) == below)).sorted(Comparator.comparingInt(e -> -height(e.getKey()))).forEach(e -> goals.put(e.getKey(), e.getValue()));
		return true;
	}

	private int carried(Item item) {
		return bag.counts().getOrDefault(item, 0) + bag.packed().getOrDefault(item, 0);
	}

	private int left(Item item) {
		return goals.getOrDefault(item, 0) + had.getOrDefault(item, 0) - carried(item);
	}

	/** What the build is made of, now or later on. It goes into the chests, and into shulker boxes on the way. */
	private boolean stocks(ItemStack stack) {
		Item item = stack.getItem();
		return !stack.isEmpty() && Bag.material(stack) && !stack.isDamageableItem() && !Bag.food(stack) && !BoxTask.box(stack) && !TOOLING.contains(item)
				&& (needed(item) > 0 || planned.containsKey(item) || raw.containsKey(item));
	}

	/** A box with nothing in it but stock, or nothing at all. */
	private boolean crate(ItemStack stack) {
		return BoxTask.box(stack) && needed(stack.getItem()) == 0 && !stack.has(net.minecraft.core.component.DataComponents.CUSTOM_NAME) && Bag.contents(stack).allMatch(this::stocks);
	}

	private Set<Integer> stockSlots() {
		Set<Integer> slots = new java.util.TreeSet<>();
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (stocks(stack) || boxes() && crate(stack) && Bag.contents(stack).findAny().isPresent()) {
				slots.add(i);
			}
		}
		return slots;
	}

	/** Into the chests with it, and into barrels of its own once those are full. Returns true while it is busy. */
	private boolean putAway() {
		if (noShelves || stockSlots().isEmpty()) {
			shelving = false;
			return false;
		}
		if (shelving) {
			shelving = false;
			brimming.addAll(project.chests.keySet());
		}
		if (project.chests.keySet().stream().anyMatch(p -> !brimming.contains(p) && !project.shut.contains(p))) {
			shelving = true;
			startSub(null, () -> ChestTask.store(pilot, project, this::stockSlots, brimming));
			return true;
		}
		if (barrel()) {
			return true;
		}
		noShelves = true;
		pilot.trouble("There is no room for the stock in the chests I may use, and I cannot make more barrels. Show me a chest with room: /builder chest add. Until then I fetch what I can carry.");
		return false;
	}

	/** Before a trip: every slot with leaves, planks or a fourth pickaxe in it is one stack less to bring home. Returns true while it is busy. */
	private boolean unload() {
		if (emptied++ < MAX_TOSSING && bag.toss(terrain.player.getYRot(), s -> needed(s.getItem()) == 0 && !planned.containsKey(s.getItem()) && !TOOLING.contains(s.getItem()))) {
			return true;
		}
		if (unloaded || noShelves || luggage().isEmpty() || project.chests.keySet().stream().allMatch(p -> brimming.contains(p) || project.shut.contains(p))) {
			return false;
		}
		unloaded = true;
		startSub(null, () -> ChestTask.store(pilot, project, this::luggage, brimming));
		return true;
	}

	private Set<Integer> luggage() {
		Set<Integer> slots = new java.util.TreeSet<>(stockSlots());
		slots.addAll(bag.surplus(BuildTask::handy));
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (!stack.isEmpty() && (Bag.spentPickaxe(stack) || !handy(stack) && !Bag.personal(stack) && !stack.isDamageableItem() && !Bag.food(stack) && !Bag.scaffold(stack))) {
				slots.add(i);
			}
		}
		return slots;
	}

	private static boolean handy(ItemStack stack) {
		return TOOLING.contains(stack.getItem()) || BoxTask.box(stack);
	}

	/** One more barrel to put the stock in. Returns false when it cannot make any. */
	private boolean barrel() {
		if (barrels >= MAX_BARRELS || barrelTries++ >= MAX_BARRELS * 8) {
			return false;
		}
		if (bag.count(s -> s.is(Items.BARREL)) > 0) {
			if (toShelves()) {
				return true;
			}
			carriedOver = false;
			barrels++;
			startSub(null, () -> new StoreTask(pilot, project, Items.BARREL));
			return true;
		}
		return fetch(Map.of(Items.BARREL, 1), 1);
	}

	private boolean carriedOver;

	/** Goes to the chests with a new barrel. They ended up in a cave below the site, beside the old crafting table there, and it carried everything down to them. */
	private boolean toShelves() {
		BlockPos chest = project.chests.keySet().stream().min(Comparator.comparingDouble(p -> p.distSqr(terrain.feet()))).orElse(null);
		if (!wide || carriedOver || chest == null || chest.distSqr(terrain.feet()) <= square(8)) {
			return false;
		}
		carriedOver = true;
		visiting = true;
		startSub(null, () -> new WalkTask(pilot, chest, 4));
		return true;
	}

	/** Slots that are free in the chests, as far as it knows. */
	private int shelfRoom() {
		return project.chests.entrySet().stream().filter(e -> !brimming.contains(e.getKey()) && !project.shut.contains(e.getKey()))
				.mapToInt(e -> Math.max(0, 27 - (e.getValue() == null ? 0 : stacks(e.getValue())))).sum();
	}

	/** Pickaxes, something to climb with, food and empty shulker boxes, before it goes down. Returns true while it is busy. */
	private boolean equip() {
		if (fittings++ > MAX_EQUIPPING) {
			return false;
		}
		// With a full bag it is too late to make one.
		if (!noShelves && !shelfTried && shelfRoom() < Math.min(stacks(goals), free()) && stacks(goals) > free() - LITTLE_ROOM) {
			if (barrel()) {
				return true;
			}
			shelfTried = true;
		}
		if (!below && !away) {
			return false;
		}
		for (Item item : List.copyOf(goals.keySet())) {
			Item tool = toolFor(item);
			if (tool == null) {
				continue;
			}
			if (fetch(Map.of(tool, bag.counts().getOrDefault(tool, 0) + 1), 1)) {
				return true;
			}
			Pilot.debug("no pickaxe for " + Rules.name(item));
			goals.remove(item);
			duds.put(item, MAX_DUDS);
		}
		if (free() > LITTLE_ROOM && bag.meals(Bag::food) < PROVISIONS) {
			Item meal = meal();
			if (meal != null) {
				startSub(meal, () -> ChestTask.take(pilot, project, Map.of(meal, FOOD_LOAD)));
				return true;
			}
		}
		if (!dirtTried && bag.extra(Bag::scaffold) < CLIMBERS / 2 && supply.diggable(Items.DIRT)) {
			dirtTried = true;
			startSub(null, () -> new DigTask(pilot, "dirt", CLIMBERS));
			return true;
		}
		int slots = free() + SLOTS_IN_BOX * (int) terrain.player.getInventory().getNonEquipmentItems().stream().filter(this::crate).filter(s -> Bag.contents(s).findAny().isEmpty()).count();
		// Out there the bag fills up with other things as well.
		if (boxes() && free() > (away ? ROOM_OUT : LITTLE_ROOM) && carriedBoxes() < (away ? BOXES_OUT : MAX_BOXES) && stacks(goals) + (away ? BYCATCH : 0) > slots) {
			Item box = project.chests.values().stream().filter(c -> c != null).flatMap(c -> c.keySet().stream())
					.filter(i -> BoxTask.box(new ItemStack(i)) && needed(i) == 0 && !stuckInChest.contains(i)).findFirst().orElse(null);
			if (box != null) {
				startSub(box, () -> ChestTask.take(pilot, project, Map.of(box, 1)));
				return true;
			}
		}
		if (away && kit()) {
			return true;
		}
		if (away && shovels()) {
			return true;
		}
		if (away && hoes()) {
			return true;
		}
		int digs = Math.min(goals.entrySet().stream().filter(e -> !away || takesPickaxe(e.getKey())).mapToInt(Map.Entry::getValue).sum(), slots * 64) * (through ? 2 : 1) + (through ? NETHER_DIGS : away ? 0 : WAY_DIGS);
		if (bag.pickaxeUses() >= digs) {
			return false;
		}
		// Those in the chests are better than what it can make up here, and there is no digging speed like that of diamond.
		for (String kind : new String[] {"netherite", "diamond", "iron", "copper", "stone"}) {
			Item tool = Rules.item(kind + "_pickaxe");
			if (free() > LITTLE_ROOM && stored(tool) > 0 && needed(tool) == 0 && !stuckInChest.contains(tool)) {
				startSub(tool, () -> ChestTask.take(pilot, project, Map.of(tool, 1)));
				return true;
			}
		}
		if (through && bag.pickaxeUses() >= NETHER_DIGS / 2) {
			return false;
		}
		if (!kitTried) {
			// With these it makes new ones down there, from what it digs.
			int sticks = Math.clamp(2 * (digs - bag.pickaxeUses()) / ONE_PICKAXE + 2, 8, 64);
			if (bag.count(s -> s.is(Items.STICK)) < sticks && fetch(Map.of(Items.STICK, sticks), 1)) {
				return true;
			}
			if (bag.count(s -> s.is(Items.CRAFTING_TABLE)) == 0 && fetch(Map.of(Items.CRAFTING_TABLE, 1), 1)) {
				return true;
			}
			kitTried = true;
		}
		int pickaxes = Math.clamp((Math.min(digs, 3 * ONE_PICKAXE) - bag.pickaxeUses() + ONE_PICKAXE - 1) / ONE_PICKAXE, 0, 3);
		return pickaxes > 0 && fetch(Map.of(Items.STONE_PICKAXE, bag.counts().getOrDefault(Items.STONE_PICKAXE, 0) + pickaxes), 1);
	}

	/** Sand and the like go so fast that one plain shovel is used up in a single trip, and by hand it takes six times as long. */
	private boolean shovels() {
		int digs = goals.entrySet().stream().filter(e -> takesShovel(e.getKey())).mapToInt(Map.Entry::getValue).sum();
		if (digs < WORTH_STOCKING || bag.usesOf("shovel") >= digs) {
			return false;
		}
		for (String kind : new String[] {"netherite", "diamond", "iron"}) {
			Item tool = Rules.item(kind + "_shovel");
			if (free() > LITTLE_ROOM && stored(tool) > 0 && needed(tool) == 0 && !stuckInChest.contains(tool)) {
				startSub(tool, () -> ChestTask.take(pilot, project, Map.of(tool, 1)));
				return true;
			}
		}
		return false;
	}

	/** Shroomlight and the caps of the big fungi take six times as long by hand. One out of a chest, or else it makes one. */
	private boolean hoes() {
		int digs = goals.entrySet().stream().filter(e -> takesHoe(e.getKey())).mapToInt(Map.Entry::getValue).sum();
		if (digs < WORTH_HOEING || bag.usesOf("hoe") >= Math.min(digs, ONE_HOE) || free() <= LITTLE_ROOM) {
			return false;
		}
		for (String kind : new String[] {"netherite", "diamond", "iron"}) {
			Item tool = Rules.item(kind + "_hoe");
			if (stored(tool) > 0 && needed(tool) == 0 && !stuckInChest.contains(tool)) {
				startSub(tool, () -> ChestTask.take(pilot, project, Map.of(tool, 1)));
				return true;
			}
		}
		if (hoeSteps++ >= MAX_HOE_STEPS) {
			return false;
		}
		// Iron that the build does not need, or else stone, which is everywhere.
		Item kind = bag.count(s -> s.is(Items.IRON_INGOT)) + stored(Items.IRON_INGOT) - needed(Items.IRON_INGOT) >= 2 ? Items.IRON_HOE : Items.STONE_HOE;
		return fetch(Map.of(kind, bag.counts().getOrDefault(kind, 0) + 1), 1);
	}

	/** Table, sticks and stone come first, one after the other. */
	private int hoeSteps;
	private static final int MAX_HOE_STEPS = 12;
	private static final int WORTH_HOEING = 16;
	/** What a stone one lasts for, with a bit to spare. */
	private static final int ONE_HOE = 100;

	private boolean takesHoe(Item item) {
		Abroad.Spot spot = abroad == null ? null : abroad.best(Rules.name(item), 64, terrain.feet());
		return spot != null && Sources.digsWithHoe(spot.source().block());
	}

	private boolean takesShovel(Item item) {
		Abroad.Spot spot = abroad == null ? null : abroad.best(Rules.name(item), 64, terrain.feet());
		return spot != null && Sources.digsWithShovel(spot.source().block());
	}

	private boolean takesPickaxe(Item item) {
		Abroad.Spot spot = abroad == null ? null : abroad.best(Rules.name(item), 64, terrain.feet());
		return spot != null && Sources.level(spot.source().block()) >= 0;
	}

	private static final int SLOTS_IN_BOX = BoxTask.SLOTS;

	/** The next thing of this trip. Returns false when it is time to go home. */
	private boolean travel() {
		if (going != null) {
			judge();
		}
		if (below) {
			// The table stays down there for the next time. It is no climbing block to be fetched at the end.
			terrain.placed.removeIf(p -> terrain.loaded(p) && terrain.state(p).is(Blocks.CRAFTING_TABLE) && p.getY() < plan.corner.getY() - DEEP);
			if (rearm()) {
				return true;
			}
			if (bag.pickaxeUses() < LAST_USES) {
				Pilot.debug("the pickaxes are used up");
				return false;
			}
		}
		if (away && starving()) {
			Pilot.debug("hungry, and nothing to eat along");
			return false;
		}
		Item next = away ? nearestOut() : goals.keySet().stream().filter(i -> !passed.contains(i) && left(i) > 0).findFirst().orElse(null);
		if (next == null && away && otherwise()) {
			next = nearestOut();
		}
		if (next == null) {
			return false;
		}
		Item chosen = next;
		// A slot for each of the other things, and one for what comes up on the way.
		int others = (int) goals.keySet().stream().filter(i -> i != chosen && left(i) > 0 && bag.count(s -> s.is(i)) == 0).count();
		int room = bag.room(next) - (1 + Math.min(others, 3)) * next.getDefaultMaxStackSize();
		int count = Math.min(left(next), room);
		if (count < Math.min(left(next), HANDFUL)) {
			if (throwsOut()) {
				return true;
			}
			return pack();
		}
		BlockPos pit = below ? pits.remove(next) : null;
		if (pit != null && pit.distSqr(terrain.feet()) > 100) {
			// The way down and the tunnel are still there.
			visiting = true;
			startSub(null, () -> new WalkTask(pilot, pit, 2));
			return true;
		}
		going = next;
		goingBefore = carried(next);
		String name = Rules.name(next);
		if (deep(next) && !Supply.ORES.containsKey(name) && !supply.hidden.contains(next)) {
			buried.add(name);
		}
		startSub(null, () -> {
			Task task = gatherTask(chosen, count);
			return task instanceof MineTask mine ? mine.with(this::alongTheWay) : task;
		});
		return true;
	}

	private int replans;
	private static final int MAX_REPLANS = 3;

	/** Something was not to be had out here. It may be made of something else that is, and the way there is short now. Returns whether there is anything new to go for. */
	private boolean otherwise() {
		if (passed.stream().noneMatch(i -> left(i) > 0) || replans++ >= MAX_REPLANS) {
			return false;
		}
		supply.recost(abroad.costs(terrain.feet()), passed);
		foresee();
		boolean more = false;
		for (Map.Entry<Item, Integer> e : raw.entrySet()) {
			if (distant(e.getKey()) && !beyond(e.getKey()) && !passed.contains(e.getKey()) && (!goals.containsKey(e.getKey()) || left(e.getKey()) < e.getValue())) {
				goals.put(e.getKey(), e.getValue());
				had.put(e.getKey(), carried(e.getKey()));
				more = true;
			}
		}
		if (more) {
			Pilot.debug("goes for something else instead: " + describe(goals));
		}
		return more;
	}

	private static final String NO_MORE = "No more";
	private float behind;
	private int thrown;

	/** Granite, tuff and dirt out of the tunnel take a slot each, and for one slot too few it came home without the last stack. Returns true while it is busy. */
	private boolean throwsOut() {
		if (thrown == 0) {
			// Ahead it would walk over it and have it in the bag again.
			behind = terrain.player.getDirection().getOpposite().toYRot();
		}
		return ++thrown < MAX_TOSSING && bag.toss(behind, s -> needed(s.getItem()) == 0 && !planned.containsKey(s.getItem()) && !TOOLING.contains(s.getItem()));
	}

	/** An ore it would have to look for later on. */
	private boolean alongTheWay(String ore) {
		return goals.keySet().stream().anyMatch(i -> ore.equals(Supply.ORES.get(Rules.name(i))) && left(i) > 0);
	}

	private void judge() {
		Item item = going;
		going = null;
		int gained = carried(item) - goingBefore;
		if (gained > 0) {
			duds.remove(item);
			if (below && rock(item)) {
				pits.put(item, terrain.feet());
			}
		} else {
			duds.merge(item, 1, Integer::sum);
		}
		if (gained <= 0 || !ended.startsWith("Done") && !ended.contains(FULL) && !ended.startsWith(DigTask.WORN)) {
			passed.add(item);
			if (left(item) > 0 && ended.startsWith(NO_MORE) && elsewhere(item)) {
				duds.remove(item);
			}
		}
	}

	/** Into a shulker box with what it carries, down in the mine. Returns false when there is none with room. */
	private boolean pack() {
		ItemStack box = !boxes() ? null : terrain.player.getInventory().getNonEquipmentItems().stream().filter(s -> crate(s) && Bag.contents(s).count() < BoxTask.SLOTS)
				.max(Comparator.comparingLong(s -> Bag.contents(s).count())).orElse(null);
		if (box == null || terrain.player.getInventory().getNonEquipmentItems().stream().filter(this::stocks).count() < WORTH_PACKING) {
			return false;
		}
		startSub(null, () -> BoxTask.store(pilot, box, this::stocks));
		return true;
	}

	/** New stone pickaxes from what it has just dug. */
	private boolean rearm() {
		if (bag.pickaxeUses() >= FEW_USES) {
			rearmed = 0;
			return false;
		}
		int stones = bag.count(s -> s.is(net.minecraft.tags.ItemTags.STONE_TOOL_MATERIALS));
		int most = Math.min(3, Math.min(bag.count(s -> s.is(Items.STICK)) / 2, stones / 3));
		if (most <= 0 || rearmed++ >= 3 || !table()) {
			return false;
		}
		Supply.Plan steps = supply.plan(Map.of(Items.STONE_PICKAXE, bag.counts().getOrDefault(Items.STONE_PICKAXE, 0) + most), bag.counts(), Map.of(), Map.of(), true, 0);
		if (!atHand(steps) || steps.make.isEmpty()) {
			return false;
		}
		startSub(null, () -> new CraftTask(pilot, steps.make.getFirst()));
		return true;
	}

	// ---- Shulker boxes

	private static final int MAX_BOX_TROUBLE = 3;
	private static final int MAX_LOADS = 80;
	private static final int MAX_BOXES = 6;
	/** Fewer stacks than this are not worth putting a box down for. */
	private static final int WORTH_PACKING = 4;

	/** How often in a row using a box came to nothing. */
	private int boxTrouble;
	private boolean loaded;
	private int loads;
	private final Map<BlockPos, Integer> strays = new HashMap<>();
	private boolean lostBox;

	private boolean boxes() {
		return project.boxes() && boxTrouble < MAX_BOX_TROUBLE;
	}

	/** What it carries in shulker boxes. */
	private Map<Item, Integer> packed() {
		return boxes() ? bag.packed() : Map.of();
	}

	/** Things that lie around are gone after five minutes. */
	private static final int SPILL_LASTS = 6000;
	private static final int MAX_SPILLS = 60;
	private static final int GONE_FOR = 60;
	private final Map<BlockPos, Integer> goneSince = new HashMap<>();
	private int spills;

	/**
	 * A creeper has blown up a chest, and all that was in it lies there. In a test game that was a sixth of the materials, and it walked past
	 * them. Fetches it, and puts it into the other chests whenever the bag is full. Returns true while it is busy.
	 */
	private boolean spill() {
		int now = terrain.player.tickCount;
		if (now % 20 == 0) {
			for (BlockPos chest : project.chests.keySet()) {
				if (!terrain.loaded(chest) || ChestTask.holds(terrain.state(chest))) {
					goneSince.remove(chest);
				} else if (now - goneSince.computeIfAbsent(chest, p -> now) == GONE_FOR) {
					Pilot.debug("the chest at " + chest.toShortString() + " is gone");
					pilot.spilled.putIfAbsent(chest, now);
				}
			}
		}
		pilot.spilled.values().removeIf(since -> now - since > SPILL_LASTS);
		if (pilot.spilled.isEmpty() || aloft() || spills >= MAX_SPILLS || out()) {
			return false;
		}
		if (free() > 1) {
			spills++;
			startSub(null, () -> new SpillTask(pilot));
			return true;
		}
		Set<BlockPos> full = crowded();
		if (goods().isEmpty() || full.containsAll(project.chests.keySet())) {
			return false;
		}
		spills++;
		startSub(null, () -> ChestTask.store(pilot, project, this::goods, full));
		return true;
	}

	/** One that was put down when something ended the job, or was not to be had just then. */
	private boolean strayBox() {
		BlockPos box = terrain.placed.stream().filter(p -> terrain.loaded(p) && BoxTask.box(terrain.state(p)) && !finished(p) && strays.getOrDefault(p, 0) < 2).findFirst().orElse(null);
		if (box == null && lostBox && !bag.full()) {
			// The server was slow, and the box dropped when nobody was waiting for it any more.
			box = BoxTask.lying(terrain).filter(p -> strays.getOrDefault(p, 0) < 2).orElse(null);
		}
		if (box == null) {
			return false;
		}
		strays.merge(box, 1, Integer::sum);
		BlockPos at = box;
		startSub(null, () -> BoxTask.fetch(pilot, at));
		return true;
	}

	/** Fills shulker boxes before a long climb. Each of them saves a trip or two all the way down. */
	private boolean loadBoxes() {
		if (loaded || !boxes() || ++loads > MAX_LOADS) {
			return false;
		}
		Map<Item, Integer> chests = inChests();
		Map<Item, Integer> list = enoughFor(shopping(packed()), chests);
		Supply.Plan steps = plan(list, chests, table(), 0);
		ItemStack box = list.isEmpty() || steps.done() || !atHand(steps) ? null : roomyBox();
		if (box != null && free() < ROOM_TO_TOP_UP && terrain.player.getInventory().getNonEquipmentItems().stream().filter(this::packs).count() >= WORTH_PACKING) {
			startSub(null, () -> BoxTask.store(pilot, box, this::packs));
			return true;
		}
		if (box != null && free() > 2) {
			Pilot.debug("for the boxes: " + describe(list));
			loaded = !fetch(list, 0);
			return !loaded;
		}
		// Whatever is left fits into the bag as it is, or there is no box with room. Then an empty one from a chest will do.
		Item empty = list.isEmpty() || steps.done() || !atHand(steps) || box != null || free() <= 2 || carriedBoxes() >= MAX_BOXES ? null
				: project.chests.values().stream().filter(c -> c != null).flatMap(c -> c.keySet().stream())
						.filter(i -> BoxTask.box(new ItemStack(i)) && needed(i) == 0 && !stuckInChest.contains(i)).findFirst().orElse(null);
		// The list only goes as far as there is room in the bag. What counts is how much there is to come after that.
		int more = 0;
		for (Item item : list.keySet()) {
			more += Math.max(0, needed(item) - bag.count(s -> s.is(item)) - packed().getOrDefault(item, 0)) / item.getDefaultMaxStackSize();
		}
		Pilot.debug("shulker boxes: " + more + " stacks to come after this, " + (empty == null ? "no empty box" : "an empty box in a chest"));
		if (empty == null || more < WORTH_PACKING) {
			loaded = true;
			return false;
		}
		startSub(empty, () -> ChestTask.take(pilot, project, Map.of(empty, 1)));
		return true;
	}

	private int carriedBoxes() {
		return (int) terrain.player.getInventory().getNonEquipmentItems().stream().filter(BoxTask::box).count();
	}

	/** Goes into a box: finished parts of the build. */
	private boolean packs(ItemStack stack) {
		return !stack.isEmpty() && Bag.material(stack) && !stack.isDamageableItem() && !Bag.food(stack) && !BoxTask.box(stack) && needed(stack.getItem()) > 0;
	}

	/** The fullest one with room, but none that the build wants, or that has a name or anything else in it. */
	private ItemStack roomyBox() {
		return terrain.player.getInventory().getNonEquipmentItems().stream()
				.filter(s -> BoxTask.box(s) && needed(s.getItem()) == 0 && !s.has(net.minecraft.core.component.DataComponents.CUSTOM_NAME)
						&& Bag.contents(s).count() < BoxTask.SLOTS && Bag.contents(s).allMatch(this::packs))
				.max(Comparator.comparingLong(s -> Bag.contents(s).count())).orElse(null);
	}

	/** What it carries in shulker boxes is closer than any chest. */
	private boolean unpack(Set<Item> lacking) {
		Map<Item, Integer> packed = packed();
		Map<Item, Integer> out = new LinkedHashMap<>();
		lacking.stream().filter(packed::containsKey).forEach(i -> out.put(i, 1));
		if (out.isEmpty()) {
			return false;
		}
		if (!foreseen) {
			supply.scan(terrain, bag, pilot.site);
			foresee();
		}
		if (free() < 3 && bag.toss(terrain.player.getYRot(), s -> needed(s.getItem()) == 0 && !planned.containsKey(s.getItem()))) {
			return true;
		}
		// While it is open, everything for the next layers comes out as well.
		shopping(Map.of()).forEach((item, count) -> {
			if (packed.containsKey(item)) {
				out.merge(item, count - bag.count(s -> s.is(item)), Math::max);
			}
		});
		startSub(out.keySet().iterator().next(), () -> BoxTask.take(pilot, out, lacking));
		return true;
	}

	private static boolean atHand(Supply.Plan steps) {
		return steps.gather.isEmpty() && steps.missing.isEmpty();
	}

	private boolean toppedUp;
	private int topUps;

	private int free() {
		return (int) terrain.player.getInventory().getNonEquipmentItems().stream().filter(ItemStack::isEmpty).count();
	}

	/** With so many of them it is worth the walk to a chest. */
	private static final int PAILS = 6;
	private int pailsBefore = Integer.MAX_VALUE;

	/** Every bucket of powder snow leaves an empty one in a slot of its own. With the bag full of those, two blocks were all that fitted in for each trip. */
	private boolean emptied() {
		int pails = pails().size();
		if (pails < PAILS) {
			pailsBefore = Integer.MAX_VALUE;
			return false;
		}
		if (aloft() || project.chests.isEmpty() || needed(Items.WATER_BUCKET) > 0 || pails >= pailsBefore) {
			// The last one means that the chests had no room for them.
			return false;
		}
		pailsBefore = pails;
		startSub(null, () -> ChestTask.store(pilot, project, this::pails));
		return true;
	}

	private Set<Integer> pails() {
		Set<Integer> slots = new java.util.TreeSet<>();
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (stack.is(Items.BUCKET) && !Bag.personal(stack)) {
				slots.add(i);
			}
		}
		return slots;
	}

	/** Down on the ground, before the next load for a tall build. With little room it would be back after every few blocks. */
	private boolean makeRoom() {
		if (sunken() && roomy && age - roomySince > ROOMY_AGAIN) {
			// It walks over what it threw out before, and digging brings in more.
			roomy = false;
			tossing = 0;
		}
		if (roomy || aloft() || plan.sizeY <= LONG_CLIMB && !sunken() || free() >= ROOMY) {
			return false;
		}
		if (!foreseen) {
			supply.scan(terrain, bag, pilot.site);
			foresee();
		}
		if (sunken() && !stashed && stash()) {
			return true;
		}
		if (++tossing < MAX_TOSSING && bag.toss(terrain.player.getYRot(), s -> sunken() || held(s.getItem()) == 0 && !planned.containsKey(s.getItem()))) {
			return true;
		}
		roomy = true;
		roomySince = age;
		if (store()) {
			return true;
		}
		if (project.chests.isEmpty() || chestsFull || bag.surplus(this::wanted).size() < TIDY_SUM) {
			return false;
		}
		// Every slot with a spare tool in it is one stack less for each climb.
		startSub(null, () -> ChestTask.store(pilot, project, () -> bag.surplus(this::wanted)));
		return true;
	}

	/** Put into the chests out of what it has dug, to climb with later. */
	private static final int STASH = 256;
	private boolean stashed;

	/** It threw all of the spoil away, and for the upper part it then dug holes into the lawn beside the build. Returns false when there is nothing to put away. */
	private boolean stash() {
		stashed = true;
		int floor = Math.max(bag.keepScaffold, spoil(0).stream().mapToInt(i -> terrain.player.getInventory().getItem(i).getCount()).sum() - STASH);
		if (project.chests.isEmpty() || spoil(floor).isEmpty()) {
			return false;
		}
		Pilot.debug("putting " + spoil(floor).size() + " stacks of what it has dug into the chests, to climb with later");
		startSub(null, () -> ChestTask.store(pilot, project, () -> spoil(floor)));
		return true;
	}

	/** Slots with dirt and stone to climb with, as long as so much of it stays in the bag. Dirt first, it needs no pickaxe. */
	private Set<Integer> spoil(int floor) {
		var inventory = terrain.player.getInventory();
		List<Integer> slots = new ArrayList<>();
		int left = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = inventory.getItem(i);
			if ((stack.is(Items.DIRT) || stack.is(Items.COBBLESTONE)) && !Bag.personal(stack) && needed(stack.getItem()) == 0 && !planned.containsKey(stack.getItem())) {
				slots.add(i);
				left += stack.getCount();
			}
		}
		slots.sort(Comparator.<Integer>comparingInt(i -> inventory.getItem(i).is(Items.DIRT) ? 0 : 1).thenComparingInt(i -> -inventory.getItem(i).getCount()));
		Set<Integer> away = new java.util.TreeSet<>();
		for (int i : slots) {
			int count = inventory.getItem(i).getCount();
			if (left - count >= floor) {
				left -= count;
				away.add(i);
			}
		}
		return away;
	}

	private boolean roomy;
	private int roomySince;
	private static final int ROOMY_AGAIN = 1200;
	private int tossing;

	/** Takes along the columns it climbed out of the pit on. Later they would stand in the finished rooms, and holes in the floor below them. */
	private boolean clearColumns() {
		if (!sunken() || !terrain.soft || bag.full()) {
			return false;
		}
		List<BlockPos> gone = terrain.placed.stream().filter(p -> inPit(p) && terrain.loaded(p) && dugOut(p)).toList();
		for (BlockPos pos : gone) {
			terrain.gone(pos);
			deferred.remove(pos);
			refresh(pos);
		}
		List<BlockPos> columns = terrain.placed.stream().filter(p -> inPit(p) && !plugs.contains(p) && !temps.contains(p) && !stoppers.contains(p) && !terrain.underfoot(p) && !finished(p)
				&& Bag.scaffold(terrain.state(p).getBlock().asItem().getDefaultInstance()) && pilot.far.can(p)).toList();
		// Asked with nothing, it would drop the block of the site it is in the middle of.
		return !columns.isEmpty() && pilot.far.tick(columns);
	}

	/** Takes out the small bridges and steps of the layers before, while they are within reach. Later they would be shut in. */
	private boolean clearOld() {
		Integer key = lowest();
		if (key == null || !aloft() || !terrain.soft) {
			// Without the trick against falls these may be its only way down.
			return false;
		}
		int below = Math.min(todo.get(key).iterator().next().getY(), terrain.feet().getY()) - 2;
		List<BlockPos> gone = terrain.placed.stream().filter(p -> terrain.loaded(p) && terrain.state(p).isAir()).toList();
		gone.forEach(terrain.placed::remove);
		gone.forEach(this::refresh);
		if (pilot.far.tick(terrain.placed.stream().filter(p -> p.getY() <= below && !terrain.underfoot(p) && pilot.far.can(p) && leftover(p)).toList())) {
			return true;
		}
		clearing = terrain.placed.stream().filter(p -> p.getY() <= below && p.distSqr(terrain.feet()) <= (terrain.farHand() ? 36 : 25) && !stubborn.contains(p) && !terrain.underfoot(p) && leftover(p)
				&& PathSearch.canReach(terrain, p)).max(Comparator.comparingInt(BlockPos::getY)).orElse(null);
		return clearing != null;
	}

	/** Of no more use while the build is still going on. */
	private boolean leftover(BlockPos pos) {
		return !plugs.contains(pos) && !temps.contains(pos) && !stoppers.contains(pos) && Bag.scaffold(terrain.state(pos).getBlock().asItem().getDefaultInstance())
				&& !finished(pos) && !DownTask.column(terrain, pos);
	}

	private void clearStep() {
		BlockPos pos = clearing;
		if (terrain.state(pos).isAir() || terrain.state(pos).getBlock() instanceof LiquidBlock) {
			terrain.gone(pos);
			clearing = null;
			refresh(pos);
		} else if (hands.dig(pos) == Hands.Result.FAILED) {
			stubborn.add(pos);
			clearing = null;
		}
	}

	private BlockPos clearing;
	private final Set<BlockPos> stubborn = new HashSet<>();

	/** Some of the filling is ready to be dug out again. */
	private boolean drains() {
		return fills.stream().anyMatch(p -> digSet.contains(p) && !deferred.contains(p) && !hopeless.containsKey(p) && !soaking(p));
	}

	/** Ticks to wait for the server when a click on a lever or a log does not show at once, besides its usual answer time. */
	private static final int TAP_WAIT = 20;
	/** Clicked without anything to see yet, and when. */
	private final Map<BlockPos, Integer> tapped = new HashMap<>();

	private static final int MAX_PENDING = 200;

	/** Looks again at what was placed quickly. What the server refused is gone by now, and nothing else would notice before the next comparison. */
	private void confirm() {
		for (BlockPos pos : tapped.keySet().stream().filter(p -> Rules.same(terrain.state(p), plan.want(p)) || age - tapped.get(p) > 2 * TAP_WAIT + answer()).toList()) {
			tapped.remove(pos);
			if (todoKey.containsKey(pos) && Rules.same(terrain.state(pos), plan.want(pos))) {
				own.add(pos);
				counted(pos, false);
				refresh(pos);
				idleArrivals = 0;
				badSpots.clear();
			}
		}
		// The answer may take longer than the ping says. When there is nothing left of a block, that is the answer.
		int wait = 2 * answer();
		for (BlockPos pos : unsure.entrySet().stream().filter(e -> age - e.getValue() > wait || terrain.state(e.getKey()).isAir()).map(Map.Entry::getKey).toList()) {
			if (fast != null && !terrain.state(pos).isAir() && age - unsure.get(pos) < MAX_PENDING && fast.pending(pos)) {
				// Taken for done, a refused block would be missed until the next comparison, and what it is made of would count as spare.
				continue;
			}
			unsure.remove(pos);
			if (Rules.same(terrain.state(pos), plan.want(pos))) {
				continue;
			}
			refresh(pos);
			if (UNSTABLE.equals(hopeless.get(pos))) {
				// Or it would never be looked at again.
				hopeless.put(pos, "the server did not accept it");
			}
			if (tries.getOrDefault(pos, 0) > 2 + Rules.amount(plan.want(pos))) {
				// Something may stand there for a moment. Trying over and over would use up all its tries.
				putOff(pos);
			}
		}
	}

	/**
	 * Puts down everything within reach that belongs to the lowest unfinished layer. While walking only what is below the
	 * feet, so nothing ends up in the way. Returns true while there is more to do from here.
	 */
	private boolean fast() {
		if (fast == null || current != null || leanFrom != null || digging != null || !temps.isEmpty() || walker.handsBusy() || drains()) {
			return false;
		}
		boolean walking = walker.active();
		Integer lowest = lowest();
		Map<BlockPos, Placer.Job> first = lowest == null ? Map.of() : fastJobs(lowest, walking);
		// Nothing below can be done after all, or it would not have come here for this.
		Map<BlockPos, Placer.Job> jobs = first.isEmpty() && lowest != null && picked != null && picked > lowest ? fastJobs(picked, walking) : first;
		placeable = jobs.size();
		if (jobs.isEmpty()) {
			return false;
		}
		// What is in hand first, and then what lies ready to hand.
		Set<Item> kinds = new java.util.LinkedHashSet<>();
		for (int i = -1; i < net.minecraft.world.entity.player.Inventory.getSelectionSize(); i++) {
			Item item = i < 0 ? terrain.player.getMainHandItem().getItem() : terrain.player.getInventory().getItem(i).getItem();
			if (jobs.values().stream().anyMatch(j -> j.sample() == item)) {
				kinds.add(item);
			}
		}
		jobs.values().forEach(j -> kinds.add(j.sample()));
		int count = 0;
		for (Item item : kinds) {
			if (count >= fast.perTick) {
				break;
			}
			// Of several of a kind the first may be used up.
			boolean tool = item.getDefaultInstance().isDamageableItem();
			if (item == Items.AIR) {
				Boolean blunt = bag.blunt(s -> jobs.values().stream().allMatch(j -> j.sample() != Items.AIR || j.item().test(s)));
				if (blunt == null) {
					jobs.values().stream().filter(j -> j.sample() == Items.AIR).forEach(j -> fast.refuse(j.cell()));
				}
				if (blunt == null || !blunt) {
					continue;
				}
			} else if (tool ? !bag.equip(jobs.values().stream().filter(j -> j.sample() == item).findFirst().orElseThrow().item()) : !bag.hold(item)) {
				continue;
			}
			for (Placer.Job job : jobs.values()) {
				if (count >= fast.perTick || item != Items.AIR && !tool && !bag.holds(item)) {
					break;
				}
				if (job.sample() != item || fast.onto(job) != null && unsure.containsKey(fast.onto(job))) {
					// Without the wall it would end up in the place of the wall.
					continue;
				}
				if (!todoKey.containsKey(job.cell())) {
					// Something for a candle to stand on for a moment.
					count++;
					if (fast.place(job)) {
						bag.spent();
						terrain.placed.add(job.cell());
						idleArrivals = 0;
						badSpots.clear();
					}
					continue;
				}
				Step click = next(job.cell());
				if (click.kind == Kind.USE) {
					if (tooled(click.use) && !job.item().test(terrain.player.getMainHandItem())) {
						// Another of its kind, and that one is about to break.
						fast.refuse(job.cell());
						continue;
					}
					if (tool && strokes() >= Bag.uses(terrain.player.getMainHandItem())) {
						break;
					}
					if (click.use.sneak()) {
						if (walking) {
							continue;
						}
						pilot.controls.sneak = true;
						if (crouched < CROUCHED) {
							continue;
						}
					}
					Boolean changed = fast.tap(job, TAP_WAIT + answer(), click.use.sneak());
					if (changed == null) {
						continue;
					}
					count++;
					if (tool) {
						strokes.add(age);
					}
					if (uses.merge(job.cell(), 1, Integer::sum) > MAX_USES) {
						hopeless.put(job.cell(), UNSTABLE);
					}
					if (!changed) {
						tapped.put(job.cell(), age);
					} else {
						if (item != Items.AIR && !tooled(click.use)) {
							bag.spent();
						}
						own.add(job.cell());
						counted(job.cell(), false);
						refresh(job.cell());
						unsure.put(job.cell(), age);
						idleArrivals = 0;
						badSpots.clear();
					}
					continue;
				}
				count++;
				if (fast.place(job)) {
					bag.spent();
					own.add(job.cell());
					counted(job.cell(), true);
					refresh(job.cell());
					unsure.put(job.cell(), age);
					idleArrivals = 0;
					badSpots.clear();
				}
			}
		}
		fast.finish();
		placeable -= count;
		if (walking) {
			BlockPos end = walker.end();
			if (end != null && !end.equals(servedFrom)) {
				servedFrom = end;
				served = heading.stream().filter(p -> spotWorks(end, List.of(p))).toList();
			}
			if (terrain.player.onGround() && (end == null || served.isEmpty() ? heading : served).stream().noneMatch(todoKey::containsKey)) {
				walker.cancel();
			}
			return false;
		}
		// With the last ones out of the hand it can set off in the same tick.
		return count == 0 || count < jobs.size() || fast.shooing();
	}
	private Integer lowest() {
		Integer layer = front();
		return layer != null && railsAgain(layer) ? front() : layer;
	}

	private static final int MAX_RAILS_AGAIN = 2;
	private final Map<BlockPos, Integer> railTries = new HashMap<>();

	/** One missed click on a rail holds up all tracks beside it. Going on with the next layer then would put a ceiling over them. */
	private boolean railsAgain(int layer) {
		return deferred.removeIf(p -> todoKey.getOrDefault(p, layer) < layer && plan.want(p) != null && Rails.is(plan.want(p)) && railTries.merge(p, 1, Integer::sum) <= MAX_RAILS_AGAIN);
	}

	private Integer front() {
		int gaps = 0;
		int bay = -1;
		boolean gap = false;
		for (Map.Entry<Integer, Set<BlockPos>> entry : todo.entrySet()) {
			if (bay(entry.getKey()) != bay) {
				bay = bay(entry.getKey());
				gaps += gap ? 1 : 0;
				gap = false;
				if (gaps > (wide ? BAYS_AHEAD : AHEAD)) {
					return null;
				}
			}
			if (entry.getValue().stream().anyMatch(this::possible)) {
				return entry.getKey();
			}
			gap |= !soon.isEmpty() && entry.getValue().stream().anyMatch(this::burns);
		}
		return null;
	}

	/** Only lacks what is in the furnaces right now. */
	private boolean burns(BlockPos pos) {
		if (soon.isEmpty() || hopeless.containsKey(pos)) {
			return false;
		}
		Item item = item(stepFor(pos));
		return item != null && soon.containsKey(item) && bag.count(s -> s.is(item)) == 0;
	}

	/** What can be placed from here right now, nearest first. */
	private Map<BlockPos, Placer.Job> fastJobs(Integer layer, boolean walking) {
		Vec3 feet = terrain.player.position();
		List<BlockPos> near = new ArrayList<>();
		int bay = bay(layer);
		for (BlockPos pos : BlockPos.betweenClosed(BlockPos.containing(feet).offset(-6, -5, -6), BlockPos.containing(feet).offset(6, 7, 6))) {
			Integer key = todoKey.get(pos);
			if (key != null && bay(key) == bay && !(walking && walker.crosses(pos))) {
				near.add(pos.immutable());
			}
		}
		if (effort < 2 && low(terrain.feet())) {
			near.removeIf(p -> p.getY() > terrain.feet().getY());
		}
		near.sort(Comparator.comparingInt((BlockPos p) -> wide ? p.getY() : 0).thenComparingDouble(p -> p.distToCenterSqr(feet)));
		Map<BlockPos, Placer.Job> jobs = new LinkedHashMap<>();
		for (BlockPos pos : near) {
			if (Rules.same(terrain.state(pos), plan.want(pos))) {
				classify(pos);
				continue;
			}
			if (deferred.contains(pos) || hopeless.containsKey(pos) || plugs.contains(pos)) {
				// Placed straight into the water, a stair or fence would soak it up and leak.
				continue;
			}
			Step next = next(pos);
			if (hovering(pos) && quick(next) && !next.job.goal().canSurvive(terrain.level, pos)) {
				Item block = propItem();
				if (block != null && bag.count(s -> s.is(next.job.sample())) > jobs.size() && terrain.yields(pos.below()) && fast.reaches(feet, next.job, false)) {
					Placer.Job prop = new Placer.Job(pos.below(), ((net.minecraft.world.item.BlockItem) block).getBlock().defaultBlockState(), s -> s.is(block), block, false);
					if (fast.handles(prop) && fast.reaches(feet, prop, false)) {
						jobs.put(prop.cell(), prop);
					}
				}
				continue;
			}
			if (quick(next) && fast.reaches(feet, next.job, false) && (next.job.sample() == Items.AIR || bag.count(next.job.item()) > 0) && supported(pos, next) && !spoilsDoor(pos) && !(wide && holdsUp(pos))) {
				jobs.put(pos, next.job);
				if (boxed(jobs.keySet())) {
					// This one from outside, once it stands somewhere else.
					jobs.remove(pos);
				}
			}
		}
		if (!wide) {
			if (jobs.isEmpty() || !ceiling(terrain.feet()) || !shutsIn(terrain.feet(), jobs.keySet()) || shutsIn(terrain.feet(), Set.of())) {
				return jobs;
			}
			Map<BlockPos, Placer.Job> kept = new LinkedHashMap<>();
			jobs.forEach((pos, job) -> {
				kept.put(pos, job);
				if (shutsIn(terrain.feet(), kept.keySet())) {
					// The last way out has to be closed from the other side.
					kept.remove(pos);
				}
			});
			return kept;
		}
		if (effort > 0 || jobs.isEmpty() || !cramped(jobs.keySet()) || cramped(Set.of())) {
			return jobs;
		}
		// Whichever would close the last way out is left for later, from outside.
		Map<BlockPos, Placer.Job> safe = new LinkedHashMap<>();
		jobs.forEach((pos, job) -> {
			safe.put(pos, job);
			if (cramped(safe.keySet())) {
				safe.remove(pos);
			}
		});
		return safe;
	}

	/** With several layers at once: something below has to be aimed at and would be hidden, or a door has to come first. */
	private boolean holdsUp(BlockPos pos) {
		BlockPos below = pos;
		for (int rung = rungs[pos.getY() - plan.corner.getY()]; rung > 0; rung--) {
			below = below.below();
			if (due(below) && !quick(stepFor(below))) {
				return true;
			}
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = pos.relative(side);
			BlockState want = plan.want(beside);
			if (want == null || !(want.getBlock() instanceof DoorBlock) || plan.want(pos).getBlock() instanceof DoorBlock) {
				continue;
			}
			// A wall beside the upper half turns the hinge as well.
			BlockPos foot = want.getValue(DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER ? beside.below() : beside;
			if (due(foot) && beforeWalls(foot, want)) {
				return true;
			}
		}
		return false;
	}

	/** Still to be placed, and nothing speaks against that. */
	private boolean due(BlockPos pos) {
		if (!todoKey.containsKey(pos) || deferred.contains(pos) || hopeless.containsKey(pos)) {
			return false;
		}
		Step next = stepFor(pos);
		return !skipped(pos, next) && !cannotGet.containsKey(item(next)) && supported(pos, next);
	}

	/** In the end there is something at head height here, such as the candles over the room of the frogs. So there will be no climbing out either. */
	private boolean ceiling(BlockPos feet) {
		BlockState over = plan.want(feet.above());
		return over != null && !over.getCollisionShape(terrain.level, feet.above()).isEmpty();
	}

	private static final int BIG_ROOM = 400;

	/** Whether nobody can walk out from under such a ceiling any more once these stand too. Climbing blocks do not count, they come out again. */
	private boolean shutsIn(BlockPos feet, Set<BlockPos> more) {
		Set<BlockPos> seen = new HashSet<>(Set.of(feet));
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(seen);
		while (!queue.isEmpty()) {
			BlockPos pos = queue.poll();
			if (!ceiling(pos) || seen.size() > BIG_ROOM) {
				return false;
			}
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos next = pos.relative(side);
				if (!clear(next.above(), more)) {
					continue;
				}
				if (clear(next, more)) {
					if (seen.add(next)) {
						queue.add(next);
					}
					if (clear(next.below(), more) && seen.add(next.below())) {
						queue.add(next.below());
					}
				} else if (!terrain.sticky(pos) && clear(pos.above(2), more) && clear(next.above(2), more) && seen.add(next.above())) {
					queue.add(next.above());
				}
			}
		}
		return true;
	}

	private boolean clear(BlockPos pos, Set<BlockPos> more) {
		if (terrain.placed.contains(pos)) {
			BlockState want = plan.want(pos);
			return want == null || !more.contains(pos) || want.getCollisionShape(terrain.level, pos).isEmpty();
		}
		return open(pos, more);
	}

	/** On rails or the like with a ceiling right above them in the end. It cannot climb out of there, so the ceiling has to be placed from somewhere else. */
	private boolean low(BlockPos feet) {
		BlockState want = plan.want(feet);
		BlockState over = plan.want(feet.above());
		return want != null && !want.isAir() && over != null && !over.getCollisionShape(terrain.level, feet.above()).isEmpty();
	}

	/** Not given up on, and there is something to place it with or a way to get that. */
	private boolean possible(BlockPos pos) {
		if (deferred.contains(pos) || hopeless.containsKey(pos)) {
			return false;
		}
		Step next = stepFor(pos);
		Item item = item(next);
		if (skipped(pos, next)) {
			return false;
		}
		boolean tool = next.kind == Kind.USE && next.use.itemName() != null && bag.count(next.use.item()) == 0;
		Item lacking = tool || item != null && bag.count(s -> s.is(item)) == 0 ? item != null ? item : tool(next.use) : null;
		if (lacking != null && (cannotGet.containsKey(lacking) || soon.containsKey(lacking))) {
			return false;
		}
		if (next.kind == Kind.PLACE && Rails.is(plan.want(pos)) && (bends(pos, next) || effort == 0 && !Rails.joins(terrain, plan, pos) && !mayStart(track(pos)))) {
			return false;
		}
		// What cannot stay up yet must not hold back the layers after it, one of which may be what it hangs on.
		return supported(pos, next) && !spoilsDoor(pos) && (effort == 2 || quick(next) || !seals(pos));
	}

	/** Left out of the work without a word, so it must not hold back the layers after it either. */
	private boolean skipped(BlockPos pos, Step next) {
		Item item = item(next);
		return next.kind == Kind.DIG || item == Items.AIR || item == Items.WATER_BUCKET && (dry || pools.fills(pos)) || cost(plan.want(pos)).impossible() != null
				|| plugs.contains(pos) && spare() == 0;
	}

	/** Whether this can be placed without aiming, and so also without anything to hold on to. */
	private boolean quick(Step step) {
		if (fast != null && step.kind == Kind.USE) {
			return step.job != null && fast.taps(step.job);
		}
		return fast != null && step.kind == Kind.PLACE && !step.job.floats() && step.job.goal() != null && !Rails.is(step.job.goal()) && fast.handles(step.job);
	}

	/** How far apart, whatever the height. */
	private static double flat(BlockPos a, BlockPos b) {
		return square(a.getX() - b.getX()) + square(a.getZ() - b.getZ());
	}

	private static double square(double value) {
		return value * value;
	}

	private BlockPos nearestCorner() {
		BlockPos feet = terrain.feet();
		return new BlockPos(Math.clamp(feet.getX(), plan.corner.getX(), plan.far().getX()), Math.clamp(feet.getY(), plan.corner.getY(), plan.far().getY()),
				Math.clamp(feet.getZ(), plan.corner.getZ(), plan.far().getZ()));
	}

	/** Whether the player cannot take a single step once these stand too, not even up on a climbing block, because of a ceiling. */
	private boolean boxed(Set<BlockPos> more) {
		BlockPos feet = terrain.feet();
		if (open(feet.above(2), more)) {
			return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos next = feet.relative(side);
			if (open(next.above(), more) && (open(next, more) || terrain.step(next) && !more.contains(next))) {
				return false;
			}
		}
		return true;
	}

	private static final int ROOM = 40;

	/** Whether only a niche is left around the player once these stand too. Several layers go up at once, so one free step is not enough. */
	private boolean cramped(Set<BlockPos> more) {
		Set<BlockPos> seen = new HashSet<>(Set.of(terrain.feet()));
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(seen);
		while (!queue.isEmpty()) {
			BlockPos pos = queue.poll();
			for (Direction side : Direction.values()) {
				BlockPos next = pos.relative(side);
				if (!seen.contains(next) && open(next.above(), more) && (open(next, more) || terrain.step(next) && !more.contains(next))) {
					seen.add(next);
					queue.add(next);
				}
			}
			if (seen.size() >= ROOM) {
				return false;
			}
		}
		return true;
	}

	private boolean open(BlockPos pos, Set<BlockPos> more) {
		return (terrain.passable(pos) || terrain.water(pos) || terrain.door(pos)) && (!more.contains(pos) || plan.want(pos).getCollisionShape(terrain.level, pos).isEmpty());
	}

	/** Starts on one of these positions. Returns null when none can be done now, and notes what they need. */
	private Boolean work(List<BlockPos> cells) {
		List<BlockPos> ready = new ArrayList<>();
		Set<Item> lacking = new HashSet<>();
		startable.clear();
		for (BlockPos pos : cells) {
			if (deferred.contains(pos) || hopeless.containsKey(pos)) {
				continue;
			}
			if (Rules.same(terrain.state(pos), plan.want(pos))) {
				// Came right by itself, such as water that filled up from two sides.
				classify(pos);
				continue;
			}
			Step next = stepFor(pos);
			Item item = item(next);
			if (skipped(pos, next)) {
				continue;
			}
			if (item != null && bag.count(s -> s.is(item)) == 0 || next.kind == Kind.USE && bag.count(next.use.item()) == 0 && next.use.itemName() != null) {
				Item missing = item != null ? item : tool(next.use);
				if (!cannotGet.containsKey(missing) && !soon.containsKey(missing)) {
					lacking.add(missing);
				}
				continue;
			}
			if (effort == 0 && next.kind == Kind.PLACE && Rails.is(plan.want(pos)) && !Rails.joins(terrain, plan, pos)
					&& !startable.computeIfAbsent(track(pos), this::mayStart)) {
				continue;
			}
			if (bends(pos, next)) {
				BlockPos stopper = bag.count(s -> s.is(Items.RAIL)) > (item == Items.RAIL ? 1 : 0) ? Rails.stopper(terrain, plan, pos, plan.want(pos)) : null;
				if (stopper != null && !deferred.contains(stopper) && !hopeless.containsKey(stopper)) {
					stoppers.add(stopper);
					ready.add(stopper);
				}
				continue;
			}
			if (supported(pos, next) && !spoilsDoor(pos) && (effort == 2 || quick(next) || !seals(pos)) && !(wide && quick(next) && holdsUp(pos))) {
				ready.add(pos);
			}
		}
		if (!ready.isEmpty() && (ready.size() >= least || ready.stream().anyMatch(p -> p.closerToCenterThan(terrain.player.position(), NEAR_BY)))) {
			lacks.clear();
			aim(ready);
			return true;
		}
		lacks.addAll(lacking);
		return null;
	}

	private static Item item(Step step) {
		if (step.kind == Kind.PLACE) {
			return step.job.goal() == null ? null : step.job.sample();
		}
		String name = step.use == null ? null : step.use.itemName();
		return name == null || name.contains(" ") ? null : Rules.item(name);
	}

	private Item tool(Rules.Use use) {
		return switch (use.itemName()) {
			case "a hoe" -> Items.WOODEN_HOE;
			case "a shovel" -> Items.WOODEN_SHOVEL;
			case "flint and steel" -> Items.FLINT_AND_STEEL;
			default -> axe();
		};
	}

	/** The axe to get next: one out of a chest, or else one to make. A wooden one is used up after 59 logs. */
	private Item axe() {
		for (String made : new String[] {"diamond", "iron", "netherite", "copper"}) {
			Item axe = Rules.item(made + "_axe");
			if (stored(axe) > 0 && !stuckInChest.contains(axe)) {
				return axe;
			}
		}
		return STONES.stream().anyMatch(stone -> bag.count(s -> s.is(stone)) + stored(stone) >= 3 || supply.diggable(stone)) ? Items.STONE_AXE : Items.WOODEN_AXE;
	}

	/**
	 * Stripped logs of which there are too few. Plain ones go up in their place, and are stripped where they stand. That takes a click
	 * each, and nobody has to do it beforehand.
	 */
	private final Set<Item> barked = new HashSet<>();

	/** Looks which logs to build with. Plain ones come first, and stripped ones once those are used up. */
	private void logs() {
		Set<Item> now = new HashSet<>();
		Map<Item, Integer> there = null;
		for (BlockState state : plan.totals().keySet()) {
			Item item = state.getBlock().asItem();
			Item log = Rules.unstripped(item);
			if (log == null || now.contains(item)) {
				continue;
			}
			if (there == null) {
				there = new HashMap<>(inChests());
				for (Map<Item, Integer> more : List.of(bag.counts(), packed())) {
					for (Map.Entry<Item, Integer> entry : more.entrySet()) {
						there.merge(entry.getKey(), entry.getValue(), Integer::sum);
					}
				}
			}
			int ready = there.getOrDefault(item, 0);
			if (there.getOrDefault(log, 0) > 0 ? ready < remaining(item) : ready == 0 && supply.diggable(log)) {
				now.add(item);
			}
		}
		if (now.equals(barked)) {
			return;
		}
		Pilot.debug("to be stripped in place from now on: " + now.stream().map(Rules::name).toList());
		barked.clear();
		barked.addAll(now);
		supply.spared = barked.stream().map(Rules::unstripped).collect(Collectors.toSet());
		costs.clear();
		need = null;
		parts = null;
		for (BlockState state : plan.totals().keySet()) {
			Item log = Rules.unstripped(state.getBlock().asItem());
			if (log != null) {
				cannotGet.remove(state.getBlock().asItem());
				cannotGet.remove(log);
			}
		}
	}

	/** How many blocks of a kind are still to be placed. */
	private int remaining(Item item) {
		int count = 0;
		for (Map<BlockState, Integer> wanted : List.of(stillWanted, farWanted)) {
			for (Map.Entry<BlockState, Integer> entry : wanted.entrySet()) {
				count += entry.getKey().getBlock().asItem() == item ? Math.max(0, entry.getValue()) : 0;
			}
		}
		for (BlockPos pos : digSet) {
			count += plan.wantsBlock(pos) && plan.want(pos).getBlock().asItem() == item ? 1 : 0;
		}
		return count;
	}

	/** What the build takes itself and nothing else is made of. Logs to be stripped don't count: with too few of them planks could never be made. */
	private Map<Item, Integer> reserve() {
		Map<Item, Integer> reserve = new HashMap<>(need);
		barked.forEach(item -> reserve.remove(Rules.unstripped(item)));
		return reserve;
	}

	/** It would hang on something that still gets replaced, such as a climbing block, and fall off with it. */
	private boolean slips(BlockPos pos, BlockState goal) {
		Direction side = Rules.hold(goal);
		if (side == null) {
			return false;
		}
		BlockPos wall = pos.relative(side);
		BlockState want = plan.want(wall);
		BlockState have = terrain.state(wall);
		return want != null && !hopeless.containsKey(wall) && !Rules.sameBlock(have, want) && !Rules.partial(have, want) && Rules.use(have, want) == null;
	}

	/** The block would stay where it is put, and there is something to put it against. */
	private boolean supported(BlockPos pos, Step next) {
		if (next.kind == Kind.USE) {
			return !next.use.topOnly() || terrain.state(pos.above()).isAir();
		}
		BlockState goal = next.job.goal();
		if (next.job.bucket()) {
			return true;
		}
		if (goal != null && goal.getBlock() instanceof FallingBlock && FallingBlock.isFree(terrain.state(pos.below()))) {
			return false;
		}
		if (goal != null && !goal.canSurvive(terrain.level, pos) && hovering(pos)) {
			return quick(next) && terrain.yields(pos.below()) && propItem() != null;
		}
		if (goal != null && (!goal.canSurvive(terrain.level, pos) || Rules.washes(goal) && soaking(pos))) {
			return false;
		}
		if (goal != null && effort < 2 && slips(pos, goal)) {
			return false;
		}
		if (Rules.needsWater(plan.want(pos)) && !wet(pos)) {
			return false;
		}
		if (next.job.floats()) {
			return true;
		}
		if (quick(next) || !terrain.state(pos).isAir() && !(terrain.state(pos).getBlock() instanceof LiquidBlock)) {
			return true;
		}
		for (Direction side : Direction.values()) {
			BlockState beside = terrain.state(pos.relative(side));
			if (!beside.isAir() && !beside.canBeReplaced()) {
				return true;
			}
		}
		return false;
	}

	private boolean wet(BlockPos pos) {
		boolean wet = terrain.state(pos).getFluidState().is(FluidTags.WATER);
		for (Direction side : Direction.values()) {
			wet |= terrain.state(pos.relative(side)).getFluidState().is(FluidTags.WATER);
		}
		return wet;
	}

	/** Picks a position to work on from here, or goes to where one can be worked on. */
	private void aim(List<BlockPos> ready) {
		Vec3 at = terrain.player.position();
		boolean afloat = terrain.player.isInWater() && !terrain.player.onGround();
		if (afloat) {
			// Bobbing up and down is no way to aim. Find somewhere to stand first.
			idleArrivals++;
		} else if (terrain.player.onGround()) {
			// What can be placed without aiming and is still here is too close to the player.
			List<BlockPos> close = ready.stream().filter(p -> p.distToCenterSqr(at.x, at.y + 1.4, at.z) < square(farthest()) && (fast == null || !quick(stepFor(p))))
					.sorted(Comparator.comparingDouble((BlockPos p) -> -p.distToCenterSqr(at))).toList();
			if ((!close.isEmpty() || terrain.player.isShiftKeyDown()) && terrain.player.getDeltaMovement().horizontalDistanceSqr() > 1.0e-4 && ++settling < 10) {
				// Letting go of sneak while leaning over an edge would mean falling off it.
				pilot.controls.sneak = true;
				return;
			}
			settling = 0;
			for (BlockPos pos : close) {
				Placer.Click found = clickFor(pos, at, false);
				if (found != null) {
					current = pos;
					step = stepFor(pos);
					click = found;
					before = terrain.state(pos);
					from = at;
					waited = -1;
					idleArrivals = 0;
					badSpots.clear();
					return;
				}
			}
			BlockPos feet = terrain.feet();
			if (idleArrivals > 0) {
				badSpots.add(feet);
			}
			if (idleArrivals < 3) {
				for (Direction side : Direction.Plane.HORIZONTAL) {
					if (leanable(feet, side) && close.stream().anyMatch(p -> clickFor(p, stand(feet, side), true) != null)) {
						leanFrom = feet;
						leanSide = side;
						idleArrivals++;
						return;
					}
				}
			}
		} else {
			return;
		}
		if (++idleArrivals > 5) {
			// Standing in the right place did not help, so leave these for later.
			closest(ready, 3).forEach(this::putOff);
			idleArrivals = 0;
			badSpots.clear();
			return;
		}
		terrain.maxDrop = effort >= 1 && terrain.player.getHealth() > ROUGH_HEALTH ? ROUGH_DROP : Terrain.SAFE_DROP;
		List<BlockPos> targets = closest(ready, TARGETS);
		if (goThere(targets.getFirst())) {
			idleArrivals = 0;
			return;
		}
		// The bottom of a lake three deep is only just in reach.
		hands.placer.stretch = effort >= 1 || terrain.liquid(targets.getFirst());
		if (!anywhere(targets)) {
			Pilot.debug("nowhere to stand for " + targets.size() + " positions near " + targets.getFirst() + ", effort " + effort);
			targets.forEach(this::putOff);
			badSpots.clear();
			idleArrivals = 0;
			return;
		}
		if (!(flies() && effort == 0) && toFoot(targets.getFirst())) {
			return;
		}
		heading = targets;
		servedFrom = null;
		served = List.of();
		Map<BlockPos, Placer.Job> jobs = new LinkedHashMap<>();
		for (BlockPos pos : fast == null ? List.<BlockPos>of() : targets) {
			Step next = stepFor(pos);
			if (quick(next)) {
				jobs.put(pos, next.job);
			}
		}
		walker.start(PathSearch.build(targets, good(targets, jobs)), effort >= 1, this::scaffold);
		walker.loose = jobs.size() == targets.size();
		// Without losing a tick, or it would come to a halt every time.
		place();
	}

	/** Places from where a good part of them can be done at once. The longer it has to look for one, the less it asks for. */
	private Predicate<BlockPos> good(List<BlockPos> targets, Map<BlockPos, Placer.Job> jobs) {
		int most = Math.min(jobs.size(), COVER);
		int[] looked = {0};
		return spot -> {
			if (most < 2) {
				return spotWorks(spot, targets);
			}
			if (terrain.water(spot) || badSpots.contains(spot)) {
				return false;
			}
			Vec3 middle = stand(spot, null);
			int covers = (int) jobs.values().stream().filter(j -> fast.reaches(middle, j, true)).count();
			if (covers == 0) {
				return jobs.size() < targets.size() && spotWorks(spot, targets);
			}
			return covers >= most - looked[0]++ / LOOKS;
		};
	}

	private static final int OUT_OF_SIGHT = 48;
	private BlockPos wentFor;

	/** A search for a way over such a distance takes long, and finds nothing where the land is not loaded. So first it gets closer. */
	private boolean goThere(BlockPos target) {
		if (flat(target, terrain.feet()) < square(OUT_OF_SIGHT) && terrain.loaded(target) || target.equals(wentFor)) {
			return false;
		}
		wentFor = target;
		startSub(null, () -> new WalkTask(pilot, target, 24));
		return true;
	}

	/** From here on a climb is planned from the ground up. */
	private static final int LONG_RISE = 14;
	private static final int FOOT_RADIUS = 6;

	/** What it last walked to the foot of. */
	private BlockPos footFor;

	/**
	 * Before a long climb it walks to right below the place. The search for a route goes there in a slanting line, and a column
	 * that moves sideways on the way up takes more blocks and cannot be climbed down again.
	 */
	private boolean toFoot(BlockPos target) {
		BlockPos feet = terrain.feet();
		if (target.getY() - feet.getY() < LONG_RISE || target.equals(footFor)) {
			return false;
		}
		footFor = target;
		BlockPos best = null;
		for (BlockPos at : BlockPos.betweenClosed(target.offset(-FOOT_RADIUS, 0, -FOOT_RADIUS), target.offset(FOOT_RADIUS, 0, FOOT_RADIUS))) {
			if (flat(at, target) > square(FOOT_RADIUS) || best != null && (flat(at, target) > flat(best, target) || flat(at, target) == flat(best, target) && flat(at, feet) >= flat(best, feet))) {
				continue;
			}
			BlockPos ground = shaft(at.immutable(), feet.getY());
			if (ground != null && outwards(ground)) {
				best = ground;
			}
		}
		if (best == null || flat(best, feet) <= 1) {
			return false;
		}
		BlockPos foot = best;
		Pilot.debug("climbing to " + target.toShortString() + " from " + foot.toShortString());
		startSub(null, () -> new WalkTask(pilot, foot, 0));
		return true;
	}

	/** The ground straight below, when there is nothing in between and the build wants nothing there either. */
	private BlockPos shaft(BlockPos top, int level) {
		for (BlockPos pos = top; pos.getY() >= level - 6; pos = pos.below()) {
			if (!terrain.loaded(pos) || plan.wantsBlock(pos)) {
				return null;
			}
			if (!terrain.passable(pos)) {
				return terrain.floor(pos) && Math.abs(pos.getY() + 1 - level) <= 6 ? pos.above() : null;
			}
		}
		return null;
	}

	/** Whether there is any place at all to do this from. The search for a route asks the same of every place it gets to, and takes seconds to run out of them. */
	private boolean anywhere(List<BlockPos> targets) {
		if (targets.size() > FEW_TARGETS) {
			return true;
		}
		long end = System.nanoTime() + LOOK_NANOS;
		for (BlockPos pos : targets) {
			for (BlockPos spot : BlockPos.withinBoxByManhattanDistance(pos, 6, 7, 6)) {
				if ((effort > 0 || terrain.headroom(spot.above()) || terrain.door(spot.above())) && spotWorks(spot.immutable(), targets) || System.nanoTime() > end) {
					return true;
				}
			}
		}
		return false;
	}

	private void putOff(BlockPos pos) {
		deferred.add(pos);
	}

	private Step stepFor(BlockPos pos) {
		if (stoppers.contains(pos) && !Rails.is(terrain.state(pos))) {
			return new Step(Kind.PLACE, new Placer.Job(pos, null, s -> s.is(Items.RAIL), Items.RAIL, false), null);
		}
		return temps.contains(pos) || plugs.contains(pos)
				? new Step(Kind.PLACE, new Placer.Job(pos, null, this::scaffold, Items.STONE, false), null) : next(pos);
	}

	private Placer.Click clickFor(BlockPos pos, Vec3 feet, boolean planning) {
		Step todo = stepFor(pos);
		return switch (todo.kind) {
			case PLACE -> hands.placer.find(feet, todo.job, planning);
			case USE -> hands.placer.findUse(feet, pos, todo.use, planning);
			case DIG -> null;
		};
	}

	/** From about the eyes to the middle of a block. Further away nothing can be in reach. */
	private double farthest() {
		return terrain.farHand() ? LONG_REACH : REACH;
	}

	private boolean spotWorks(BlockPos spot, List<BlockPos> targets) {
		if (terrain.water(spot) || badSpots.contains(spot)) {
			return false;
		}
		Vec3 middle = stand(spot, null);
		List<Direction> leans = null;
		boolean low = effort < 2 && low(spot);
		boolean under = ceiling(spot);
		for (BlockPos pos : targets) {
			if (low && pos.getY() > spot.getY() || under && shutsIn(spot, Set.of(pos)) && !shutsIn(spot, Set.of())) {
				continue;
			}
			if (pos.distToCenterSqr(middle.x, middle.y + 1.4, middle.z) > square(farthest())) {
				continue;
			}
			if (pos.equals(spot.below()) && !terrain.floor(pos)) {
				// Up there it would stand on a climbing block in that very place.
				continue;
			}
			Step next = fast == null ? null : stepFor(pos);
			if (next != null && quick(next)) {
				if (fast.reaches(middle, next.job, true)) {
					return true;
				}
				continue;
			}
			if (clickFor(pos, middle, true) != null) {
				return true;
			}
			if (leans == null) {
				leans = Direction.Plane.HORIZONTAL.stream().filter(side -> leanable(spot, side)).toList();
			}
			for (Direction side : leans) {
				if (clickFor(pos, stand(spot, side), true) != null) {
					return true;
				}
			}
		}
		return false;
	}

	/** There is an edge on this side that the player can look over while sneaking. */
	private boolean leanable(BlockPos spot, Direction side) {
		BlockPos next = spot.relative(side);
		return !terrain.step(spot) && !terrain.afloat(spot) && terrain.passable(next) && terrain.headroom(next.above()) && !terrain.floor(next.below());
	}

	private Vec3 stand(BlockPos spot, Direction lean) {
		double x = spot.getX() + 0.5;
		double z = spot.getZ() + 0.5;
		return lean == null ? new Vec3(x, terrain.standY(spot), z)
				: new Vec3(x + lean.getStepX() * Walker.LEAN, spot.getY(), z + lean.getStepZ() * Walker.LEAN);
	}

	/** Carries on with the position in hand, or with getting to one. Returns false when there is neither. */
	private boolean place() {
		if (current != null) {
			press();
			return true;
		}
		if (leanFrom != null) {
			if (walker.lean(leanFrom, leanSide) || ++waited > 60) {
				leanFrom = null;
				waited = -1;
			}
			return true;
		}
		if (walker.active()) {
			boolean loose = walker.loose;
			Hands.Result result = walker.tick();
			if (result == Hands.Result.DONE && loose && placeable == 0) {
				// On to the next ones in the same tick.
				return false;
			}
			if (result == Hands.Result.FAILED) {
				Pilot.debug("no way to " + heading.size() + " positions near " + heading.getFirst() + ", effort " + effort);
				heading.forEach(this::putOff);
				badSpots.clear();
				idleArrivals = 0;
			}
			return true;
		}
		return false;
	}

	private void press() {
		if (waited >= 0) {
			BlockState now = terrain.state(current);
			waited++;
			if (!now.equals(before)) {
				// Which way a rail bends is only known when the server has answered.
				if (!Rails.is(now) || waited > answer()) {
					done();
				}
			} else if (waited > (step.kind == Kind.USE || step.job.bucket() ? 25 + answer() : 10)) {
				failed("the server did not accept it");
			}
			return;
		}
		Predicate<ItemStack> item = step.kind == Kind.USE ? step.use.item() : step.job.item();
		Predicate<BlockHitResult> check = step.kind == Kind.USE ? hit -> true
				: hit -> step.job.bucket() || hands.placer.works(step.job, hit, terrain.player.getYRot(), terrain.player.getXRot(), click.sneak());
		boolean directional = step.kind == Kind.PLACE && step.job.goal() != null && Rules.directional(step.job.goal());
		// The server moves the head along once a tick. When the line stutters, the turn and the click arrive in the same one, and it faces the old way.
		int hold = directional ? 3 + 5 * Math.min(4, crooked.getOrDefault(current, 0)) : 1;
		switch (hands.press(click, item, hold, check)) {
			case DONE -> {
				waited = 0;
				if (step.kind == Kind.PLACE && step.job.bucket() || step.kind == Kind.USE && step.use.item().test(new ItemStack(Items.WATER_BUCKET))) {
					Pilot.debug("pours at " + current.toShortString() + ", standing at " + terrain.feet().toShortString() + ", " + bag.count(s -> s.is(Items.WATER_BUCKET)) + " full ones");
				}
				if (temps.contains(current) || stoppers.contains(current)) {
					terrain.placed.add(current);
				}
			}
			case FAILED -> failed("I could not aim at it");
			default -> { }
		}
	}

	private void done() {
		if (terrain.placed.contains(current) || temps.contains(current) || plugs.contains(current) || stoppers.contains(current)) {
			terrain.placed.add(current);
		} else {
			own.add(current);
			counted(current, step.kind == Kind.PLACE);
			if (step.kind == Kind.PLACE) {
				unsure.put(current, age);
			}
			if (step.kind == Kind.USE && uses.merge(current, 1, Integer::sum) > MAX_USES) {
				hopeless.put(current, UNSTABLE);
			}
		}
		BlockPos pos = current;
		boolean wasPlug = plugs.contains(pos) && !terrain.liquid(pos);
		current = null;
		waited = -1;
		refresh(pos);
		if (wasPlug) {
			terrain.placed.remove(pos);
			own.add(pos);
			fills.add(pos);
			progressed = true;
			progressedSinceSurvey = true;
			classify(pos);
		}
	}

	private void counted(BlockPos pos, boolean placed) {
		placedCount++;
		if (breakout) {
			// Out again. Going on through walls, it would take out in turns what it has just placed.
			breakout = false;
			effort = 0;
			deferred.clear();
		}
		progressed = true;
		progressedSinceSurvey = true;
		lostWays = 0;
		// A block that keeps changing back is not worth trying for ever.
		if (placed && tries.merge(pos, 1, Integer::sum) > MAX_TRIES + Rules.amount(plan.want(pos))) {
			hopeless.put(pos, UNSTABLE);
		}
	}

	private void removeTodo(BlockPos pos) {
		Integer key = todoKey.remove(pos);
		if (key != null) {
			todo.get(key).remove(pos);
			if (todo.get(key).isEmpty()) {
				todo.remove(key);
			}
			count(plan.want(pos), -1);
		}
	}

	private void failed(String reason) {
		BlockPos pos = current;
		current = null;
		waited = -1;
		Pilot.debug("failed at " + pos.toShortString() + ": " + reason + ", moved " + (from == null ? "?" : terrain.player.position().subtract(from)));
		if (tries.merge(pos, 1, Integer::sum) > MAX_TRIES) {
			hopeless.put(pos, reason);
		} else {
			putOff(pos);
		}
	}

	private static final int MAX_CLEANUPS = 3;

	private int cleanups;

	/** Every position was tried once. Go round again if that helped, otherwise try harder. */
	private void endRound() {
		if (!unsure.isEmpty()) {
			// Some of it may still come back as refused.
			return;
		}
		picked = null;
		List<BlockPos> inTheWay = todoKey.keySet().stream().filter(p -> terrain.placed.contains(p) && !hopeless.containsKey(p) && !BoxTask.box(terrain.state(p))
				&& stepFor(p).kind == Kind.DIG).toList();
		if (!inTheWay.isEmpty()) {
			for (BlockPos pos : inTheWay) {
				removeTodo(pos);
				digs.computeIfAbsent(pos.getY(), k -> new LinkedHashSet<>()).add(pos);
				digSet.add(pos);
			}
			stage = Stage.CLEAR;
			deferred.clear();
			return;
		}
		if (!digSet.isEmpty() && progressed) {
			stage = Stage.CLEAR;
			deferred.clear();
			progressed = false;
			return;
		}
		if (progressed) {
			progressed = false;
			effort = 0;
			deferred.clear();
			return;
		}
		if (effort < 2 && !todoKey.isEmpty() && boxed(Set.of())) {
			// No use in trying anything else from in here.
			Pilot.debug("walled in at " + terrain.feet().toShortString() + ", breaking out");
			breakout = true;
			effort = 2;
			deferred.clear();
			return;
		}
		if (effort < 2 && !todoKey.isEmpty()) {
			if (spare() < MIN_SCAFFOLD && doable() && wantScaffold()) {
				return;
			}
			if (effort == 1 && uncover()) {
				return;
			}
			if (effort == 1 && ++uselessSupports <= MAX_SUPPORTS) {
				// The last support did not help, so try another side, or the next block that needs one.
				BlockPos next = planSupports();
				if (next != null) {
					deferred.remove(next);
					deferred.removeAll(temps);
					return;
				}
			}
			effort++;
			deferred.clear();
			Pilot.debug("nothing more to do the easy way, effort " + effort + ", " + todoKey.size() + " left");
			if (effort == 1) {
				planSupports();
			}
			return;
		}
		effort = 0;
		planned.clear();
		foreseen = false;
		if (!cannotGet.isEmpty() && progressedSinceSurvey && !todoKey.isEmpty()) {
			// What it could not get a while ago may be there now. The climbing blocks are still of use for that.
			stage = Stage.SURVEY;
			settle = 2 * answer();
			walker.cancel();
			return;
		}

		stage = Stage.CLEANUP;
		cleanupTries = 0;
		cleanupClimbs = 0;
		cleanupWalks = 0;
		cleanupFetches = 0;
		cleanupLeast = Integer.MAX_VALUE;
		if (++cleanups <= MAX_CLEANUPS) {
			// Later it stays with what turned out to be out of reach, or it would try all of that for ever.
			cleanupSkipped.clear();
		}
		cleanupLater.clear();
		cleanupOld.clear();
		cleanupHard = false;
		noClimb.clear();
		noColumn.clear();
		stubborn.clear();
		cleanupLast = null;
		farAway = null;
		badSpots.clear();
	}

	private boolean closed(BlockPos pos) {
		return terrain.state(pos).isCollisionShapeFullBlock(terrain.level, pos);
	}

	/** A block here would shut in a neighbour that still has to be placed. */
	private boolean seals(BlockPos pos) {
		if (!plan.want(pos).isCollisionShapeFullBlock(terrain.level, pos)) {
			return false;
		}
		for (Direction side : Direction.values()) {
			BlockPos beside = pos.relative(side);
			if (!todoKey.containsKey(beside) || hopeless.containsKey(beside) || closed(beside) || cost(plan.want(beside)).impossible() != null) {
				continue;
			}
			Item item = item(next(beside));
			if (item != null && cannotGet.containsKey(item) && bag.count(s -> s.is(item)) == 0) {
				continue;
			}
			boolean open = false;
			for (Direction way : Direction.values()) {
				BlockPos past = beside.relative(way);
				open |= !past.equals(pos) && !closed(past);
			}
			if (!open) {
				return true;
			}
		}
		return false;
	}

	/** Something is missing where blocks on every side hide it. Takes one of them out, to be put back afterwards. */
	private boolean uncover() {
		for (BlockPos pos : List.copyOf(todoKey.keySet())) {
			Step next = stepFor(pos);
			if (next.kind == Kind.DIG || plugs.contains(pos) || quick(next) || hopeless.containsKey(pos) || item(next) != null && bag.count(s -> s.is(item(next))) == 0) {
				continue;
			}
			Set<BlockPos> pocket = pocket(pos);
			if (pocket == null || !uncovered.add(pos)) {
				continue;
			}
			BlockPos lid = null;
			for (Direction side : new Direction[] {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN}) {
				for (BlockPos cell : pocket) {
					BlockPos wall = cell.relative(side);
					BlockState state = terrain.state(wall);
					if (lid == null && !pocket.contains(wall) && plan.wantsBlock(wall) && !state.hasBlockEntity()
							&& state.getDestroySpeed(terrain.level, wall) >= 0) {
						lid = wall;
					}
				}
			}
			if (lid != null) {
				Pilot.debug("uncovering " + pos.toShortString() + " by taking out " + lid.toShortString());
				removeTodo(lid);
				digs.computeIfAbsent(lid.getY(), k -> new LinkedHashSet<>()).add(lid);
				digSet.add(lid);
				stage = Stage.CLEAR;
				deferred.clear();
				return true;
			}
		}
		return false;
	}

	/** The space around a position when it is small and shut in on all sides, otherwise null. */
	private Set<BlockPos> pocket(BlockPos from) {
		Set<BlockPos> seen = new LinkedHashSet<>(List.of(from));
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(seen);
		while (!queue.isEmpty()) {
			BlockPos pos = queue.poll();
			for (Direction side : Direction.values()) {
				BlockPos next = pos.relative(side);
				if (!closed(next) && seen.add(next)) {
					queue.add(next);
				}
			}
			if (seen.size() > MAX_POCKET) {
				return null;
			}
		}
		return seen;
	}

	/** Whether anything is left that only needs a better place to stand or something to hold on to. */
	private boolean doable() {
		return todoKey.keySet().stream().anyMatch(p -> {
			Step next = stepFor(p);
			Item item = item(next);
			return !hopeless.containsKey(p) && cost(plan.want(p)).impossible() == null && next.kind != Kind.DIG && (item == null || bag.count(s -> s.is(item)) > 0);
		});
	}

	// ---- Temporary supports

	/** For blocks with nothing to click against, finds a chain of temporary blocks that gives them something. Returns the first such block. */
	private BlockPos planSupports() {
		List<BlockPos> lowest = todoKey.keySet().stream().filter(p -> !hopeless.containsKey(p) && stepFor(p).kind == Kind.PLACE && !quick(stepFor(p))
						&& (propped.get(p) == null || propped.get(p).size() < 6)
						&& bag.count(stepFor(p).job.item()) > 0 && terrain.state(p).canBeReplaced() && !bends(p, stepFor(p)))
				.sorted(Comparator.comparingInt((BlockPos p) -> todoKey.get(p)).thenComparingDouble(p -> p.distSqr(terrain.feet()))).limit(6).toList();
		List<BlockPos> best = null;
		Direction bestSide = null;
		for (BlockPos pos : lowest) {
			Set<Direction> tried = propped.computeIfAbsent(pos, p -> EnumSet.noneOf(Direction.class));
			for (Direction side : hands.placer.usefulSides(stepFor(pos).job)) {
				BlockPos beside = pos.relative(side);
				if (!terrain.yields(beside) || armSpace(beside) || tried.contains(side)) {
					continue;
				}
				List<BlockPos> dry = chain(beside, pos, true);
				List<BlockPos> chain = dry == null ? chain(beside, pos, false) : dry;
				if (chain != null && (best == null || chain.size() < best.size())) {
					best = chain;
					bestSide = side;
				}
			}
			if (best != null) {
				Pilot.debug("support of " + best.size() + " blocks for " + pos + " " + bestSide);
				tried.add(bestSide);
				temps.addAll(best);
				return pos;
			}
			tried.addAll(List.of(Direction.values()));
		}
		return null;
	}

	/** A piston will push out its arm here, and anything in its way with it. */
	private boolean armSpace(BlockPos pos) {
		return plan.want(pos) != null && Rules.moving(plan.want(pos));
	}

	/** Where the water of a fountain falls. It runs out over a block in there, and what has run out once keeps going after the block is gone. */
	private boolean falls(BlockPos pos) {
		return plan.want(pos) != null && Rules.flowing(plan.want(pos));
	}

	/** The top of a fence or wall is enough for a block that goes right on it. */
	private boolean post(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return !state.isAir() && !state.canBeReplaced() && !state.hasBlockEntity() && !state.getShape(terrain.level, pos).isEmpty()
				&& (state.getBlock() instanceof net.minecraft.world.level.block.FenceBlock || state.getBlock() instanceof net.minecraft.world.level.block.WallBlock);
	}

	/** The shortest line of empty positions from something solid to here, starting at the solid end. dry: past falling water. */
	private List<BlockPos> chain(BlockPos from, BlockPos avoid, boolean dry) {
		Map<BlockPos, BlockPos> parents = new HashMap<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();
		parents.put(from, null);
		queue.add(from);
		while (!queue.isEmpty() && parents.size() < 20000) {
			BlockPos pos = queue.poll();
			for (Direction side : new Direction[] {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP}) {
				BlockPos next = pos.relative(side);
				if (next.equals(avoid) || armSpace(next) || dry && falls(next)) {
					continue;
				}
				if (terrain.anchor(next) || side == Direction.DOWN && post(next)) {
					List<BlockPos> chain = new ArrayList<>();
					for (BlockPos p = pos; p != null; p = parents.get(p)) {
						chain.add(p);
					}
					return chain.size() > TEMP_CHAIN ? null : chain;
				}
				if (terrain.yields(next) && !parents.containsKey(next)) {
					parents.put(next, pos);
					queue.add(next);
				}
			}
		}
		return null;
	}

	private void support() {
		BlockPos next = temps.peek();
		if (!terrain.state(next).canBeReplaced()) {
			temps.poll();
			return;
		}
		if (deferred.contains(next) || hopeless.containsKey(next) || spare() == 0) {
			Pilot.debug("could not finish the support at " + next);
			hopeless.remove(next);
			temps.clear();
			return;
		}
		aim(List.of(next));
	}

	// ---- Taking scaffolding down

	private static final int MAX_CENTERING = 100;
	/** Without climbing a way is found soon, or there is none. */
	private static final int EASY_NODES = 8000;
	/** Into a large building, down to its cellar and up again inside a dome is a long way round. */
	private static final int LONG_NODES = 250000;
	private static final int MAX_LONG_LOOKS = 20;
	/** Climbing blocks for which it has looked that far. */
	private final Set<BlockPos> longLooks = new HashSet<>();
	private boolean lookingFar;
	private static final int SOME_MORE = 24;

	/**
	 * How often a climbing block has been put up anew while clearing up. In a hole beside the build it takes the column out, and to
	 * get out of there it needs the same one again, on and on. So in the end that one stays.
	 */
	private final Map<BlockPos, Integer> rebuilt = new HashMap<>();
	private final Set<BlockPos> stoodBefore = new HashSet<>();
	private static final int MAX_REBUILT = 3;
	/** On the way up to a column that still stands, to take it out from below. */
	private boolean upRight;
	/** Columns it could not get below. By x and z. */
	private final Set<BlockPos> noColumn = new HashSet<>();
	/** How many climbing blocks are enough for now, or 0 for as many as it usually takes along. */
	private int enough;

	private int centering;

	private static final int MAX_HOMEWARD = 2;
	private int homeward;

	/** Takes down the last block first, which is the order that never cuts off the way back. */
	private void cleanup() {
		// Where one was taken out, the next climb may put a new one. Taken for an old one, it would be dug away right under the player.
		for (Set<BlockPos> known : List.of(cleanupSkipped, cleanupLater, cleanupOld)) {
			known.removeIf(p -> terrain.loaded(p) && terrain.passable(p));
		}
		if (digging == null && !pilot.burning.isEmpty()) {
			Map<BlockPos, Map<Item, Integer>> furnaces = new HashMap<>();
			pilot.burning.keySet().forEach(p -> furnaces.put(p, null));
			pilot.burning.clear();
			startSub(null, () -> ChestTask.empty(pilot, project, furnaces));
			return;
		}
		if (digging != null) {
			BlockState state = terrain.state(digging);
			if (state.isAir() || state.getBlock() instanceof LiquidBlock) {
				terrain.gone(digging);
				digging = null;
				centering = 0;
				cleanupTries = 0;
			} else if (terrain.underfoot(digging) && !walker.center(digging, 0.25)) {
				if (++centering > MAX_CENTERING) {
					cleanupSkipped.add(digging);
					digging = null;
					centering = 0;
				}
				return;
			} else if (!terrain.underfoot(digging) && pilot.far.can(digging)) {
				pilot.far.tick(List.of(digging));
			} else if (hands.dig(digging) == Hands.Result.FAILED) {
				cleanupSkipped.add(digging);
				digging = null;
			}
			return;
		}
		if (collecting()) {
			collect(this::worthTaking, 6);
			return;
		}
		if (walker.active()) {
			// It stands still for that. On the move it was out of reach before the block was gone.
			if (!stepsBehind() && walker.tick() == Hands.Result.FAILED) {
				if (upRight) {
					noColumn.add(cleanupLast.atY(0));
				} else if (!lookingFar) {
					cleanupTries++;
				}
			}
			return;
		}
		terrain.bounds = p -> true;
		if (!terrain.player.onGround() && !terrain.player.isInWater()) {
			return;
		}
		// What it broke to get in here would be shut in when the gap is closed.
		if (!bag.full() && collect(s -> part(s) && !Bag.scaffold(s), 4)) {
			return;
		}
		if (arm()) {
			return;
		}
		forgetGone();
		for (BlockPos pos : terrain.placed.stream().filter(this::underground).toList()) {
			terrain.placed.remove(pos);
			leftBelow.add(pos);
		}
		leftAlone.retainAll(terrain.placed);
		terrain.placed.stream().filter(p -> offSite(p) > FAR_OFF).forEach(leftAlone::add);
		terrain.placed.stream().filter(p -> !stoodBefore.contains(p)).forEach(p -> rebuilt.merge(p, 1, Integer::sum));
		stoodBefore.clear();
		stoodBefore.addAll(terrain.placed);
		terrain.placed.stream().filter(p -> rebuilt.getOrDefault(p, 0) >= (offSite(p) > 0 ? MAX_REBUILT : 3 * MAX_REBUILT) && !(p.getY() < terrain.feet().getY() && !terrain.underfoot(p) && pilot.far.can(p))).forEach(leftAlone::add);
		// A shulker box it could not get back stays where it is. Dug out from here, it might land where nobody gets at it.
		List<BlockPos> left = terrain.placed.stream().filter(p -> !cleanupSkipped.contains(p) && !cleanupLater.contains(p) && !leftAlone.contains(p) && !BoxTask.box(terrain.state(p))).toList();
		BlockPos column = flies() ? DownTask.summit(terrain, stranded) : null;
		if (column != null) {
			// Onto the top of it and down through it, which takes all of it along.
			stranded.add(column);
			startSub(null, () -> new DownTask(pilot, column, p -> !finished(p) && !BoxTask.box(terrain.state(p))));
			return;
		}
		if (pilot.far.on() && !cleanupHard && !aloft() && !flies()) {
			// What stands high up needs a climb, and one is enough for much of it. First what is to be had from the ground.
			int level = terrain.feet().getY();
			List<BlockPos> high = left.stream().filter(p -> p.getY() > level + EASY_HEIGHT && !pilot.far.can(p)).toList();
			if (!high.isEmpty()) {
				cleanupLater.addAll(high);
				return;
			}
		}
		if (left.isEmpty() && !cleanupLater.isEmpty()) {
			if (climbUp()) {
				return;
			}
			cleanupOld.addAll(cleanupLater);
			cleanupLater.clear();
			cleanupHard = true;
			cleanupLeast = Integer.MAX_VALUE;
			return;
		}
		if (left.isEmpty()) {
			// Crafting tables, furnaces and climbing blocks are worth taking along.
			if (!bag.full() && (collect(this::worthTaking, 6) || collect(s -> s.is(Items.FURNACE) || s.is(Items.CRAFTING_TABLE), 24))) {
				return;
			}
			// What the last one drops shows up a moment after it is gone.
			if (++calm <= 10 + 2 * answer()) {
				return;
			}
			calm = 0;
			if (flies() && aloft() && ++homeward <= MAX_HOMEWARD) {
				// Nothing up here has led it down, and nobody wants to come back to a player on top of a tower.
				BlockPos base = base();
				startSub(null, () -> new WalkTask(pilot, base, base.equals(home()) ? 8 : BESIDE));
				return;
			}
			stage = Stage.SURVEY;
			settle = 2 * answer();
			terrain.maxDrop = Terrain.SAFE_DROP;
			walker.cancel();
			return;
		}
		if (left.stream().anyMatch(this::lostByHand)) {
			Item stored = storedPickaxe(0);
			if (!fetch(Map.of(stored == null ? Items.WOODEN_PICKAXE : stored, 1), 1)) {
				left.stream().filter(this::lostByHand).forEach(cleanupSkipped::add);
			}
			return;
		}
		BlockPos feet = terrain.feet();
		// Anything level with the player or higher cannot be part of the way down.
		if (pilot.far.tick(left.stream().filter(p -> p.getY() >= feet.getY() && !terrain.underfoot(p) && pilot.far.can(p)).toList())) {
			cleanupTries = 0;
			return;
		}
		BlockPos high = left.stream().filter(p -> p.getY() >= feet.getY() && !terrain.underfoot(p) && PathSearch.canReach(terrain, p))
				.max(Comparator.comparingInt(BlockPos::getY)).orElse(null);
		if (high != null) {
			digging = high;
			return;
		}
		// Every climb puts up a column that has to come down again. So it goes up once, past everything from the lowest to the highest, and only then down.
		List<BlockPos> old = left.stream().filter(cleanupOld::contains).toList();
		if (old.isEmpty() && !cleanupOld.isEmpty()) {
			cleanupOld.clear();
			cleanupLeast = Integer.MAX_VALUE;
			cleanupTries = 0;
		}
		int count = old.isEmpty() ? left.size() : old.size();
		if (count < cleanupLeast) {
			cleanupLeast = count;
			cleanupClimbs = 0;
			cleanupWalks = 0;
		}
		// Blocks put up on the way here now come last. Taking those first would lead back to where it started.
		if (cleanupTries >= 2 && cleanupLast != null && left.contains(cleanupLast) && !terrain.underfoot(cleanupLast) && inReach(cleanupLast)) {
			digging = cleanupLast;
			return;
		}
		// Sticks to one until it is done with it, or two at the same distance would have it walk back and forth between them.
		// Those around this climb first, or it would go back and forth between two columns, a few blocks higher each time.
		Comparator<BlockPos> order = Comparator.<BlockPos>comparingInt(p -> flat(p, feet) > square(ONE_CLIMB) ? 1 : 0).thenComparingInt(p -> p.getY()).thenComparingDouble(p -> p.distSqr(feet));
		// Only what stands around here. Crossing over to the next group up in the air leaves this column behind and puts up another one.
		List<BlockPos> up = !aloft() ? List.of() : (old.isEmpty() ? left.stream().filter(p -> !DownTask.column(terrain, p)) : old.stream())
				.filter(p -> p.getY() > feet.getY() - HIGH_UP && flat(p, feet) <= square(ONE_GROUP)).toList();
		if (up.isEmpty() && !flies() && comeDown()) {
			// Takes along everything beside the column.
			return;
		}
		// Not the lowest of all while there is something up here. It would jump off for that and leave the column standing that it came up by.
		List<BlockPos> pool = up.isEmpty() ? old : up;
		// Without a pool the nearest one, at the build before anything further off. The last one put down may be at the other end of the site.
		BlockPos last = cleanupLast != null && (pool.isEmpty() ? left : pool).contains(cleanupLast) ? cleanupLast
				: pool.isEmpty() ? left.stream().min(Comparator.<BlockPos>comparingInt(p -> offSite(p) > CLOSE_BY ? 1 : 0).thenComparingDouble(p -> p.distSqr(feet))).get()
				: pool.stream().min(order).get();
		if (cleanupTries < 2 && last.getY() > feet.getY() + (old.isEmpty() ? 6 : 4) && (!old.isEmpty() || pilot.far.on()) && !flies()) {
			// No way up without climbing blocks, and looking for one takes long.
			cleanupTries = 2;
		}
		if (flat(last, feet) > square(FAR)) {
			if (last.equals(farAway)) {
				left.stream().filter(p -> flat(p, feet) > square(FAR)).forEach(cleanupSkipped::add);
				return;
			}
			farAway = last;
			stroll(foot(last), 16);
			return;
		}
		boolean under = terrain.underfoot(last);
		// A slightly longer fall costs half a heart or two, which beats being stuck up there.
		int drop = cleanupTries >= 1 && terrain.player.getHealth() > ROUGH_HEALTH ? ROUGH_DROP : Terrain.SAFE_DROP;
		// Even when a deep fall does no harm, it leaves the rest standing up here, and it would have to climb up to it again.
		int fall = cleanupTries == 0 && left.size() > 1 ? drop : Math.max(drop, terrain.safeDrop(last));
		if (inReach(last) && (!under || terrain.groundWithin(last, fall))) {
			digging = last;
			return;
		}
		if (cleanupTries == 2 && !cleanupHard && last.getY() > feet.getY() + HIGH_UP) {
			// Up there needs a climb of its own, or a way through a wall. First everything that is easier to get at from down here.
			cleanupLater.add(last);
			left.stream().filter(p -> p.getX() == last.getX() && p.getZ() == last.getZ() && p.getY() > feet.getY() + 4).forEach(cleanupLater::add);
			cleanupTries = 0;
			return;
		}
		boolean farLook = false;
		if (cleanupTries == 3 && pilot.far.on()) {
			if (leaves < MAX_LEAVES && shutIn()) {
				leaves++;
				leave();
				return;
			}
			if (last.getY() < plan.corner.getY() && offSite(last) == 0) {
				// From a cave below the site, which the floor of the build has closed since. Nobody sees it, and from down there it would have to dig its way out.
				terrain.placed.remove(last);
				leftBelow.add(last);
				cleanupTries = 0;
				return;
			}
			if (!cleanupHard) {
				// Not from here. From the ground outside there may be a way up to it, and to the rest of its column.
				Pilot.debug("the climbing block at " + last.toShortString() + " is behind a wall from " + feet.toShortString() + ", a climb of its own may get at it");
				cleanupLater.add(last);
				left.stream().filter(p -> p.getX() == last.getX() && p.getZ() == last.getZ() && p.getY() > feet.getY() + 4).forEach(cleanupLater::add);
				cleanupTries = 0;
				effort = 0;
				return;
			}
			if (longLooks.size() < MAX_LONG_LOOKS && !longLooks.contains(last)) {
				farLook = true;
			}
		}
		if (cleanupTries == 3 && pilot.far.on() && !farLook) {
			// Only through a wall that is finished, and that would have to be closed again from up there. In here nobody sees it.
			Pilot.debug("leaving the climbing block at " + last.toShortString() + " inside, standing at " + feet.toShortString());
			leftAlone.add(last);
			left.stream().filter(p -> p.getX() == last.getX() && p.getZ() == last.getZ() && p.getY() > feet.getY() + 4).forEach(leftAlone::add);
			cleanupTries = 0;
			effort = 0;
			return;
		}
		if (cleanupTries >= 4 || cleanupTries == 2 && ++cleanupClimbs > MAX_CLEANUP_CLIMBS || ++cleanupWalks > MAX_CLEANUP_WALKS) {
			Pilot.debug("leaving the climbing block at " + last + ", standing at " + feet + ", try " + cleanupTries + ", " + left.size() + " left");
			cleanupSkipped.add(last);
			// The rest of the same column is no easier to get at, except for its foot.
			left.stream().filter(p -> p.getX() == last.getX() && p.getZ() == last.getZ() && p.getY() > feet.getY() + 4).forEach(cleanupSkipped::add);
			// Giving up is no progress, so the next one gets half as much patience.
			cleanupLeast = (int) (old.isEmpty() ? left : old).stream().filter(p -> !cleanupSkipped.contains(p)).count();
			cleanupClimbs = MAX_CLEANUP_CLIMBS / 2;
			cleanupWalks = MAX_CLEANUP_WALKS / 2;
			cleanupTries = 0;
			effort = 0;
			return;
		}
		int climb = Math.max(last.getY() - feet.getY() - 3, (int) Math.sqrt(flat(last, feet)) - 4);
		if (cleanupTries >= 2 && climb > spare() && cleanupFetches++ < MAX_CLEANUP_FETCHES) {
			enough = climb + SOME_MORE;
			boolean fetching = wantScaffold();
			enough = 0;
			if (fetching) {
				// A column it once jumped off is only to be had by climbing up beside it.
				cleanupTries = 0;
				return;
			}
		}
		if (!last.equals(cleanupLast)) {
			cleanupLast = last;
			cleanupArrivals = 0;
			badSpots.clear();
		} else if (++cleanupArrivals > 4) {
			// Being where it should be in reach did not help.
			cleanupArrivals = 0;
			cleanupTries++;
			badSpots.clear();
			return;
		} else {
			badSpots.add(feet);
		}
		if (cleanupTries >= 2 && toFoot(last)) {
			return;
		}
		terrain.maxDrop = drop;
		// Shut in with no door: go through a wall. The next comparison finds the gap and closes it.
		effort = cleanupTries == 3 && !farLook ? 2 : 0;
		lookingFar = farLook;
		if (farLook) {
			longLooks.add(last);
		}
		PathSearch.Goal reach = pilot.far.suits(last) ? PathSearch.within(terrain, List.of(last)) : PathSearch.reach(terrain, List.of(last));
		// Up to right below what is left of a column, and then on inside it. There the blocks fall on the player and serve for the
		// next step, several at once. From beside it they fall all the way down, and it would have to come back for more.
		upRight = cleanupTries == 2 && pilot.far.on() && last.getY() > feet.getY() && terrain.placed.contains(last.above()) && terrain.placed.contains(last.above(2))
				&& !noColumn.contains(last.atY(0));
		boolean inside = upRight && terrain.passable(last.below()) && terrain.passable(last.below(2));
		boolean level = upRight;
		int lowest = Math.min(feet.getY(), last.getY()) - HIGH_UP;
		terrain.bounds = aloft() ? p -> p.getY() >= lowest : p -> true;
		Pilot.debug("to the climbing block at " + last.toShortString() + " from " + feet.toShortString() + ", try " + cleanupTries + ", " + up.size() + " up here, " + old.size() + " old, " + left.size() + " in all");
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				if (level && (pos.getY() < last.getY() - 2 || inside && (pos.getX() != last.getX() || pos.getZ() != last.getZ()))) {
					return false;
				}
				return !pos.below().equals(last) && !badSpots.contains(pos) && reach.reached(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return reach.estimate(pos);
			}

			@Override
			public double span(BlockPos pos) {
				return reach.span(pos);
			}
		}, cleanupTries == 3 && !farLook, cleanupTries < 2 ? null : this::scaffold, cleanupTries < 2 ? EASY_NODES : farLook ? LONG_NODES : 0);
	}

	/**
	 * Takes out the steps it has put up on the way as soon as it is past them. Coming back for one from the other side of a wall
	 * took a new column, and coming back for that another step, on and on. Columns stay, because it may have to go down by them.
	 */
	private boolean stepsBehind() {
		if (!pilot.far.on() || walker.handsBusy() || terrain.placed.contains(terrain.feet().below())) {
			return false;
		}
		// Two on top of each other are a step as well. Over the wall of a gallery it takes that many, and the lower one stayed in there every time.
		List<BlockPos> steps = terrain.placed.stream().filter(p -> pilot.far.can(p) && !walker.needs(p) && !terrain.underfoot(p) && step(p)
				&& !leftAlone.contains(p) && !BoxTask.box(terrain.state(p))).toList();
		return !steps.isEmpty() && pilot.far.tick(steps);
	}

	private static final int STEP_HEIGHT = 3;

	private boolean step(BlockPos pos) {
		int count = 1;
		for (BlockPos p = pos.above(); terrain.placed.contains(p) && count <= STEP_HEIGHT; p = p.above()) {
			count++;
		}
		for (BlockPos p = pos.below(); terrain.placed.contains(p) && count <= STEP_HEIGHT; p = p.below()) {
			count++;
		}
		return count <= STEP_HEIGHT;
	}

	/** Up from the ground beside what stands high, at the place where one climb gets at most of it. */
	private boolean climbUp() {
		if (!pilot.far.on()) {
			return false;
		}
		if (comeDown()) {
			return true;
		}
		List<BlockPos> high = cleanupLater.stream().filter(p -> terrain.loaded(p) && pilot.far.suits(p)).toList();
		Predicate<BlockPos> free = p -> !plan.wantsBlock(p) && !narrow(p);
		// From a ledge of the build only when there is no other way, because getting up there takes a climb of its own.
		Predicate<BlockPos> ground = p -> outwards(p) && (p.getY() <= plan.corner.getY() + EASY_HEIGHT || !plan.wantsBlock(p.below()));
		ClimbTask.Way way = ClimbTask.best(terrain, high, noClimb, free, ground, MAX_CLIMB);
		if (way == null) {
			way = ClimbTask.best(terrain, high, noClimb, free, this::outwards, MAX_CLIMB);
		}
		if (way != null && way.height() > spare() && cleanupFetches++ < MAX_CLEANUP_FETCHES) {
			enough = way.height() + SOME_MORE;
			boolean fetching = wantScaffold();
			enough = 0;
			if (fetching) {
				return true;
			}
		}
		int most = bag.count(Bag::scaffold);
		if (way != null && way.height() > most) {
			way = ClimbTask.best(terrain, high, noClimb, free, this::outwards, most);
		}
		if (way == null) {
			return false;
		}
		if (flat(way.foot(), terrain.feet()) > square(NEAR_CLIMB) && !way.foot().equals(farAway)) {
			// Too far for a single look for the way.
			farAway = way.foot();
			stroll(farAway, NEAR_CLIMB / 2);
			return true;
		}
		// Whatever comes of it, not from the same place again. If it worked, there is nothing left to do there.
		noClimb.add(way.foot().atY(0));
		ClimbTask.Way there = way;
		Pilot.debug("climbing " + way.height() + " up from " + way.foot().toShortString() + ", " + high.size() + " climbing blocks stand high up");
		startSub(null, () -> new ClimbTask(pilot, there, p -> !finished(p) && !BoxTask.box(terrain.state(p))));
		return true;
	}

	/** How far it is from the build, seen from above. 0 is inside its outline. */
	private int offSite(BlockPos pos) {
		BlockPos far = plan.far();
		return Math.max(0, Math.max(Math.max(plan.corner.getX() - pos.getX(), pos.getX() - far.getX()), Math.max(plan.corner.getZ() - pos.getZ(), pos.getZ() - far.getZ())));
	}

	/** A walk while clearing up. For what stands deep down it dug a shaft into the lawn beside the site, and could not clear up the column it came out by. */
	private void stroll(BlockPos target, double distance) {
		startSub(null, () -> {
			Predicate<BlockPos> usual = terrain.forbidden;
			boolean above = sunken() && terrain.feet().getY() >= plan.corner.getY();
			terrain.forbidden = p -> usual.test(p) || above && p.getY() < rim - 1 && offSite(p) <= CLOSE_BY && !terrain.placed.contains(p);
			return new WalkTask(pilot, target, distance);
		});
	}

	/** The ground below a climbing block. Straight to one high up it would lay a bridge through the air, all of which has to come down again. */
	private BlockPos foot(BlockPos pos) {
		BlockPos at = pos;
		while (terrain.loaded(at) && at.getY() > terrain.level.getMinY() && (terrain.passable(at) || terrain.placed.contains(at))) {
			at = at.below();
		}
		return terrain.loaded(pos) ? at.above() : pos.atY(Math.min(pos.getY(), plan.corner.getY()));
	}

	private boolean inReach(BlockPos pos) {
		return pilot.far.can(pos) || PathSearch.canReach(terrain, pos);
	}

	/** Climbing blocks that are gone, or that the build itself wants just there. */
	private void forgetGone() {
		terrain.placed.removeIf(p -> terrain.loaded(p) && finished(p));
		terrain.placed.stream().filter(p -> terrain.loaded(p) && (terrain.state(p).isAir() || terrain.state(p).getBlock() instanceof LiquidBlock)).toList().forEach(terrain::gone);
	}

	/** In a mine or a cave. Nobody sees that, and going down there for it takes longer than a layer of the build. */
	private boolean underground(BlockPos pos) {
		boolean there = terrain.loaded(pos);
		if ((there ? Terrain.id(terrain.state(pos)) : project.scaffold.getOrDefault(pos, "")).endsWith("shulker_box")) {
			return false;
		}
		if (wide && sunken() && offSite(pos) == 0 && pos.getY() < plan.corner.getY()) {
			// Below the lowest floor of rooms that lie in the ground themselves. Beside a small one it can still get at them.
			return true;
		}
		if (pilot.site.test(pos)) {
			return false;
		}
		int off = offSite(pos);
		if (off <= CLOSE_BY && pos.getY() >= plan.corner.getY() - DEEP) {
			// Right beside the build. It may stand in a cave itself.
			return false;
		}
		if (pos.getY() < plan.corner.getY() - DEEP && (off == 0 || off > CLOSE_BY || !there)) {
			// Also in a ravine, where daylight gets at it.
			return true;
		}
		if (!there || !terrain.covered(pos)) {
			return false;
		}
		int top = terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ());
		boolean roof = false;
		for (BlockPos p = pos.above(); p.getY() < top && !roof; p = p.above()) {
			BlockState state = terrain.state(p);
			roof = !terrain.placed.contains(p) && !terrain.passable(p) && terrain.natural(state) && !state.is(BlockTags.LOGS);
		}
		if (!roof) {
			return false;
		}
		for (Direction side : Direction.values()) {
			if (terrain.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos.relative(side)) >= OPEN_SKY) {
				// Under an overhang or in the mouth of a cave.
				return false;
			}
		}
		return true;
	}

	private static final int DEEP = 4;
	private static final int OPEN_SKY = 12;
	/** Around the build, where what is left standing spoils the look of it. */
	private static final int CLOSE_BY = 8;
	private static final int FAR_OFF = 32;
	private static final int NEAR_CLIMB = 24;
	/** To be had without a climb. */
	private static final int EASY_HEIGHT = 5;
	/** Climbing blocks that stay under the ground. */
	private final Set<BlockPos> leftBelow = new HashSet<>();
	/** Others that stay, further off or shut in inside the build. Still known as its own, or the next comparison would dig its way to them. */
	private final Set<BlockPos> leftAlone = new HashSet<>();
	/** Where it has climbed up already. By x and z. */
	private final Set<BlockPos> noClimb = new HashSet<>();
	private boolean finished(BlockPos pos) {
		return plan.wantsBlock(pos) && Rules.same(terrain.state(pos), plan.want(pos));
	}

	/** Something the build is made of. */
	private boolean part(ItemStack stack) {
		if (parts == null) {
			parts = plan.totals().keySet().stream().filter(s -> !s.isAir()).flatMap(s -> cost(s).items().keySet().stream()).collect(Collectors.toSet());
		}
		return parts.contains(stack.getItem());
	}

	/** Not down into a ravine under the site, or a hole beside it. A few blocks are not worth the climb. */
	@Override
	protected boolean fetches(BlockPos lies) {
		return plan.want(lies) != null || lies.getY() >= (sunken() ? rim - 1 - DEEP : plan.corner.getY() - 2 * DEEP);
	}

	private int calm;

	/** Without a pickaxe a furnace breaks and is gone. */
	private boolean lostByHand(BlockPos pos) {
		return terrain.state(pos).is(Blocks.FURNACE) && !bag.canHarvest(terrain.state(pos));
	}

	/** Not what tidy() would throw out again. */
	private boolean worthTaking(ItemStack stack) {
		return needed(stack.getItem()) > 0 || !Bag.junk(stack) && (!Bag.scaffold(stack) || bag.count(Bag::scaffold) < bag.keepScaffold);
	}

	/** How many climbing blocks there are beyond what the build itself still takes. */
	private int spare() {
		return bag.counts().entrySet().stream().filter(e -> Bag.scaffold(new ItemStack(e.getKey()))).mapToInt(e -> Math.max(0, e.getValue() - held(e.getKey()))).sum();
	}

	/** Needed, or needed once more should the server refuse what has just been placed. */
	private int held(Item item) {
		return needed(item) + unsure.keySet().stream().filter(plan::wantsBlock).mapToInt(p -> cost(plan.want(p)).items().getOrDefault(item, 0)).sum();
	}

	/** Blocks for climbing that the build itself does not need. */
	private boolean scaffold(ItemStack stack) {
		if (!Bag.scaffold(stack)) {
			return false;
		}
		int needed = held(stack.getItem());
		return needed == 0 || bag.count(s -> s.is(stack.getItem())) > needed;
	}

	// ---- Materials

	private int needed(Item item) {
		if (need == null) {
			need = new HashMap<>();
			// Blocks on the dig list are often in the way of something, so their places count as well.
			stillWanted.forEach((state, count) -> {
				if (count > 0) {
					cost(state).items().forEach((i, each) -> need.merge(i, each * count, Integer::sum));
					need.merge(state.getBlock().asItem(), 0, Integer::sum);
				}
			});
			farWanted.forEach((state, count) -> {
				if (count > 0) {
					cost(state).items().forEach((i, each) -> need.merge(i, each * count, Integer::sum));
				}
			});
			for (BlockPos pos : digSet) {
				if (plan.wantsBlock(pos)) {
					cost(plan.want(pos)).items().forEach((i, each) -> need.merge(i, each, Integer::sum));
				}
			}
		}
		return need.getOrDefault(item, 0);
	}

	private Rules.Cost cost(BlockState state) {
		return costs.computeIfAbsent(state, s -> barked.contains(s.getBlock().asItem()) ? Rules.barked(s) : Rules.cost(s));
	}

	/** Adds what a position still takes, less what is in place. */
	private void add(Map<Item, Integer> items, BlockPos pos) {
		Step next = next(pos);
		BlockState want = plan.want(pos);
		if (next.kind == Kind.USE) {
			Item item = item(next);
			if (item != null) {
				items.merge(item, 1, Integer::sum);
			} else if (next.use.itemName() != null && bag.count(next.use.item()) == 0) {
				// One that is used up may still be in the bag.
				Item tool = tool(next.use);
				items.put(tool, 1 + bag.count(s -> s.is(tool)));
			}
			return;
		}
		Rules.Cost cost = cost(want);
		if (cost.impossible() != null) {
			return;
		}
		int there = Rules.partial(terrain.state(pos), want) ? Rules.amount(terrain.state(pos)) : 0;
		cost.items().forEach((item, count) -> items.merge(item, Math.max(1, count - there), Integer::sum));
		for (String tool : cost.tools()) {
			if (tool.equals("axe")) {
				if (bag.count(Bag::strips) == 0) {
					Item axe = axe();
					items.put(axe, 1 + bag.count(s -> s.is(axe)));
				}
			} else if (bag.count(s -> Rules.isTool(s, tool) && Bag.sound(s)) == 0) {
				items.put(Rules.tool(tool), 1);
			}
		}
	}

	/**
	 * The next load: as much as fits in the bag, in the order it will be used.
	 *
	 * @param packed what is taken care of already without being in the bag itself
	 */
	private Map<Item, Integer> shopping(Map<Item, Integer> packed) {
		if (wide) {
			return load(packed);
		}
		Map<Item, Integer> list = new LinkedHashMap<>();
		Map<Item, Integer> whole = Map.of();
		int free = 0;
		for (int i = 0; i < 36; i++) {
			free += terrain.player.getInventory().getItem(i).isEmpty() ? 1 : 0;
		}
		int room = Math.clamp(free - (sunken() ? FEW_FREE : LITTLE_ROOM), 2, MAX_STACKS);
		for (Set<BlockPos> level : todo.values()) {
			for (BlockPos pos : level) {
				if (!hopeless.containsKey(pos)) {
					add(list, pos);
				}
			}
			int stacks = 0;
			for (Map.Entry<Item, Integer> entry : list.entrySet()) {
				int missing = entry.getValue() - bag.count(s -> s.is(entry.getKey())) - packed.getOrDefault(entry.getKey(), 0);
				stacks += missing <= 0 ? 0 : (missing + entry.getKey().getDefaultMaxStackSize() - 1) / entry.getKey().getDefaultMaxStackSize();
			}
			if (stacks >= room) {
				break;
			}
			whole = new LinkedHashMap<>(list);
		}
		if (dry) {
			whole = new LinkedHashMap<>(whole);
			whole.remove(Items.WATER_BUCKET);
			list.remove(Items.WATER_BUCKET);
		}
		int stacks = 0;
		Map<Item, Integer> capped = new LinkedHashMap<>();
		// First all there is for the layers that fit as a whole. Or ten stacks of bricks for the last one crowd out the four blocks
		// of something else that come before, and it has to come down again just for those.
		for (Map<Item, Integer> part : List.of(whole, list)) {
			for (Map.Entry<Item, Integer> entry : part.entrySet()) {
				Item item = entry.getKey();
				if (cannotGet.containsKey(item)) {
					continue;
				}
				int have = bag.count(s -> s.is(item));
				int size = item.getDefaultMaxStackSize();
				int before = capped.containsKey(item) ? capped.get(item) - have : 0;
				int taken = (before + size - 1) / size;
				// The same buckets are filled again and again.
				int missing = (item == Items.WATER_BUCKET ? 1 : entry.getValue()) - have - packed.getOrDefault(item, 0);
				missing = Math.min(missing, Math.max(capped.isEmpty() ? 1 : 0, room - stacks + taken) * size);
				if (missing <= before) {
					continue;
				}
				stacks += (missing + size - 1) / size - taken;
				capped.put(item, have + missing);
			}
		}
		return capped;
	}

	/** Kinds the last load is made of, and how many slots each of them gets. */
	private Map<Item, Integer> cargo = Map.of();
	/** What has to be made for that load is made of these, and how many slots of each it takes. */
	private Map<Item, Integer> stuff = Map.of();

	/**
	 * The next load for a wide site: everything for as many pieces as there are slots for, and then those slots filled up
	 * with what comes later. Dozens of kinds go into every piece, and a few of one take as much room as a whole stack.
	 */
	private Map<Item, Integer> load(Map<Item, Integer> packed) {
		var inventory = terrain.player.getInventory();
		int room = rubble().size() - FEW_FREE;
		for (int i = 0; i < 36; i++) {
			room += inventory.getItem(i).isEmpty() || carries(inventory.getItem(i)) ? 1 : 0;
		}
		// Whenever it had to make room by force and placed nothing since, it goes for less. Only until then, or it goes for two kinds at a time for good.
		room = Math.max(squeezedAt == placedCount ? room >> squeezed : room, 2);
		Map<Item, Integer> there = inChests();
		Map<Item, Integer> list = new LinkedHashMap<>();
		Map<Item, Integer> whole = Map.of();
		for (Integer first = todo.isEmpty() ? null : todo.firstKey(); first != null; ) {
			int from = first >> 4 << 4;
			todo.subMap(from, from + 16).values().forEach(cells -> cells.stream().filter(p -> !hopeless.containsKey(p)).forEach(p -> add(list, p)));
			// What is still in the furnaces takes no slot of this load.
			list.keySet().removeIf(i -> cannotGet.containsKey(i) || dry && i == Items.WATER_BUCKET || soon.containsKey(i) && bag.count(s -> s.is(i)) == 0);
			if (stacks(list) + making(list, there) > room) {
				break;
			}
			whole = new LinkedHashMap<>(list);
			first = todo.ceilingKey(from + 16);
		}
		room = Math.max(room - making(list, there), 2);
		Map<Item, Integer> slots = new LinkedHashMap<>();
		for (Map<Item, Integer> part : List.of(whole, list)) {
			for (Map.Entry<Item, Integer> entry : part.entrySet()) {
				int before = slots.getOrDefault(entry.getKey(), 0);
				int more = Math.min(room, stacks(Map.of(entry.getKey(), entry.getValue())) - before);
				if (more > 0) {
					slots.put(entry.getKey(), before + more);
					room -= more;
				}
			}
		}
		cargo = Map.copyOf(slots);
		Map<Item, Integer> load = new LinkedHashMap<>();
		slots.forEach((item, count) -> {
			int have = bag.count(s -> s.is(item));
			int fits = count * item.getDefaultMaxStackSize();
			// Asked for more than there is, it would take the whole kind for something it cannot get.
			int later = Math.min(needed(item), have + there.getOrDefault(item, 0));
			int most = Math.min(Math.max(later, list.getOrDefault(item, 0)), fits) - packed.getOrDefault(item, 0);
			if (most > have) {
				load.put(item, most);
			}
		});
		int strips = barked.stream().map(Rules::unstripped).mapToInt(log -> load.getOrDefault(log, 0)).sum();
		Item axe = strips > bag.strips() ? axe() : null;
		if (axe != null && stored(axe) > 0) {
			// Before it runs out halfway through this load.
			load.putIfAbsent(axe, 1 + bag.count(s -> s.is(axe)));
		}
		return load;
	}

	private static final int MAX_MAKING = 6;
	private int squeezed;
	private int squeezedAt = -1;

	/** Slots for the logs and stones of what does not lie ready anywhere. Many kinds are made of the same. */
	private int making(Map<Item, Integer> list, Map<Item, Integer> there) {
		return (int) list.entrySet().stream().filter(e -> bag.count(s -> s.is(e.getKey())) + there.getOrDefault(e.getKey(), 0) < e.getValue()).limit(MAX_MAKING).count();
	}

	/** Building material that may just as well lie in a chest for now. */
	private boolean carries(ItemStack stack) {
		return !stack.isEmpty() && Bag.material(stack) && !stack.isDamageableItem() && !Bag.food(stack) && !handy(stack) && !Bag.personal(stack)
				&& !stack.is(Items.FURNACE) && !stack.is(Items.COAL) && !stack.is(Items.CHARCOAL)
				&& !(Bag.scaffold(stack) && needed(stack.getItem()) == 0);
	}

	/**
	 * Slots with dirt and rock beyond what a climb takes. After digging out the site the bag is full of it, and as it counted neither
	 * as building material nor as something to throw out, it stayed there: two stacks for each trip, ten times as many trips.
	 */
	private Set<Integer> rubble() {
		Set<Integer> slots = new java.util.TreeSet<>();
		if (stuffed) {
			return slots;
		}
		var inventory = terrain.player.getInventory();
		int climb = 0;
		// To climb with, first what nothing gets made of.
		for (boolean later : new boolean[] {false, true}) {
			for (int i = 0; i < 36; i++) {
				ItemStack stack = inventory.getItem(i);
				if (stack.isEmpty() || !Bag.scaffold(stack) || Bag.personal(stack) || needed(stack.getItem()) > 0 || planned.containsKey(stack.getItem()) != later) {
					continue;
				}
				if (climb >= bag.keepScaffold && !(fetchedAt == placedCount && fetched.contains(stack.getItem()))) {
					slots.add(i);
				}
				climb += stack.getCount();
			}
		}
		return slots;
	}

	/** The chests had no room for the rubble, so for a while its slots don't count as free ones. */
	private boolean stuffed;
	private int stuffedAt;
	private static final int STUFFED = 500;
	private int rubbleBefore;

	/**
	 * Slots with things that the next pieces don't take. Raw material counts too, unless something for this load is made of it: ten stacks of
	 * calcite stayed in the bag for bricks that come later, and there was room for two kinds at a time next to them.
	 */
	private Set<Integer> notNow() {
		Set<Integer> slots = rubble();
		slots.addAll(bag.usedUp());
		var inventory = terrain.player.getInventory();
		Map<Item, Integer> kept = new HashMap<>();
		java.util.stream.IntStream.range(0, 36).boxed().sorted(Comparator.comparingInt(i -> -inventory.getItem(i).getCount())).forEach(i -> {
			ItemStack stack = inventory.getItem(i);
			Item item = stack.getItem();
			if (carries(stack) && !(fetchedAt == placedCount && fetched.contains(item)) && kept.merge(item, 1, Integer::sum) > cargo.getOrDefault(item, 0) + stuff.getOrDefault(item, 0)) {
				slots.add(i);
			}
		});
		return slots;
	}

	/** What the things of a load that are not there yet get made of. */
	private Map<Item, Integer> stuffOf(Map<Item, Integer> load) {
		needed(Items.AIR);
		Map<Item, Integer> items = new HashMap<>();
		supply.plan(load, bag.counts(), inChests(), reserve(), table(), SmeltTask.available(pilot)).make
				.forEach(batch -> batch.options().stream().filter(java.util.Objects::nonNull).forEach(item -> items.merge(item, batch.times(), Integer::sum)));
		items.replaceAll((item, count) -> stacks(Map.of(item, count)));
		return items;
	}

	/** Free slots in all chests together below which there is no use in putting things back. */
	private static final int LOW_SHELVES = 9;
	private static final int ROOMY_BAG = 14;
	/** For a stack of logs, and for the planks, slabs and the barrel made of it. */
	private static final int BARREL_ROOM = 4;
	private static final int MAX_SHELVED = 8;
	private static final int SHELVE_AGAIN = 100;
	private boolean barrelling;
	private int shelved;
	private int shelveSteps;
	private int shelveAt = -SHELVE_AGAIN;

	/**
	 * With every chest full it could not put anything back. The bag stayed full of rock for later, and it walked a hundred blocks to and fro
	 * with one stack at a time. A barrel takes 27 stacks and costs three logs. Returns true while it is busy.
	 */
	private boolean shelve() {
		if (!barrelling) {
			if (project.chests.isEmpty() || shelved >= MAX_SHELVED || placedCount - shelveAt < SHELVE_AGAIN || free() >= ROOMY_BAG || shelfRoom() >= LOW_SHELVES) {
				return false;
			}
			if (free() < BARREL_ROOM) {
				return ++tossing < MAX_TOSSING && bag.toss(terrain.player.getYRot(), s -> held(s.getItem()) == 0 && !planned.containsKey(s.getItem()));
			}
			barrelling = true;
			shelveSteps = 0;
			Pilot.debug("the chests have " + shelfRoom() + " free slots and the bag " + free() + ", so one more barrel");
			BlockPos chest = project.chests.keySet().stream().min(Comparator.comparingDouble(p -> p.distSqr(terrain.feet()))).orElseThrow();
			if (chest.distSqr(terrain.feet()) > square(8)) {
				visiting = true;
				startSub(null, () -> new WalkTask(pilot, chest, 4));
				return true;
			}
		}
		int had = barrels;
		if (++shelveSteps > 20 || !barrel()) {
			Pilot.debug("no barrel");
			barrelling = false;
			shelveAt = placedCount;
			return false;
		}
		if (barrels > had) {
			if (shelved++ == 0) {
				pilot.say("The chests are full, so I put barrels next to them. Each takes three logs. More chests with room would do as well: /builder chest add.");
			}
			barrelling = false;
			chestsFull = false;
			crammed = false;
			stuffed = false;
		}
		return true;
	}

	/** Puts back what only comes later, when its slots are needed for this load. Returns true while it is busy. */
	private boolean putBack(Map<Item, Integer> load) {
		Map<Item, Integer> bagged = bag.counts();
		if (putBackAt != placedCount) {
			putBackAt = placedCount;
			putBacks = 0;
		}
		if (putBack || putBacks >= MAX_PUT_BACKS || project.chests.isEmpty() || newSlots(load, bagged) + making(load, inChests()) <= free() - FEW_FREE) {
			putBack = false;
			return false;
		}
		stuff = stuffOf(load);
		if (notNow().isEmpty()) {
			return false;
		}
		rubbleBefore = rubble().size();
		putBack = true;
		putBacks++;
		Pilot.debug("putting back " + notNow().size() + " stacks that are for later");
		Map<Item, Integer> now = cargo;
		startSub(null, () -> ChestTask.store(pilot, project, () -> {
			cargo = now;
			return notNow();
		}));
		return true;
	}

	private boolean putBack;
	/** As often as that without placing a block in between. */
	private static final int MAX_PUT_BACKS = 3;
	private int putBacks;
	private int putBackAt = -1;
	/** Came out of the chests since the last block was placed, to make something of it. Put back, it would only be fetched again. */
	private final Set<Item> fetched = new HashSet<>();
	private int fetchedAt = -1;

	/** Empty slots it takes to have so many of each. */
	private static int newSlots(Map<Item, Integer> asked, Map<Item, Integer> have) {
		int slots = 0;
		for (Map.Entry<Item, Integer> entry : asked.entrySet()) {
			int there = have.getOrDefault(entry.getKey(), 0);
			slots += Math.max(0, stacks(Map.of(entry.getKey(), Math.max(there, entry.getValue()))) - stacks(Map.of(entry.getKey(), there)));
		}
		return slots;
	}

	// ---- Workshop

	private enum Shop { REST, CLEAR, PLAN, MAKE }

	private Shop shop = Shop.REST;
	/** What this round makes, and how many of each the bag holds then. */
	private final Map<Item, Integer> wares = new LinkedHashMap<>();
	private final ArrayDeque<Item> kinds = new ArrayDeque<>();
	/** Could not be made although the plan said so. */
	private final Set<Item> dull = new HashSet<>();
	private int shoppedAt = -SHOP_AGAIN;
	private int shopSteps;
	private int rounds;
	private int finished;
	private boolean laidOut;
	private int shopRoom;
	private long shopSince;
	/** Blocks placed before it looks again whether more can be made by now, such as out of what the furnaces brought. */
	private static final int SHOP_AGAIN = 400;
	/** Fewer stacks than that are no reason to begin. */
	private static final int WORTH_SHOP = 4;
	/** Slots for what lies in the grid and for stacks that are not full. */
	private static final int BENCH_ROOM = 3;
	private static final int SHOP_STEPS = 60;
	/** Visits to the chests in one round. */
	private static final int MAX_TAKES = 6;
	private int takes;
	/** What a chest did not give before the workshop opened. What it did not give meanwhile says nothing about building. */
	private Set<Item> stuckBefore = Set.of();
	private static final int MAX_ROUNDS = 200;
	/** Nanoseconds in one tick for working things out. */
	private static final long SHOP_TIME = 6_000_000;

	private boolean opens() {
		return wide && project.workshop() && stage == Stage.BUILD && !working && !aloft() && !shelves().isEmpty() && placedCount - shoppedAt >= SHOP_AGAIN;
	}

	/**
	 * Makes everything that can be made of what lies in the chests, whole stacks at a time, and puts it back in there. With raw materials
	 * half of every load was logs and rock, and it went to the chests seven times as often as with blocks that are ready to place.
	 * Returns true while it is busy.
	 */
	private boolean workshop() {
		if (!bag.settled()) {
			return true;
		}
		while (true) {
			switch (shop) {
				case REST -> {
					shoppedAt = placedCount;
					rounds = 0;
					dull.clear();
					laidOut = false;
					finished = -1;
					shopSince = terrain.level.getGameTime();
					stuckBefore = Set.copyOf(stuckInChest);
					shop = Shop.CLEAR;
				}
				case CLEAR -> {
					Set<Integer> slots = goods();
					if (!slots.isEmpty()) {
						if (!laidOut && !crowded().containsAll(project.chests.keySet())) {
							laidOut = true;
							Set<BlockPos> full = crowded();
							startSub(null, () -> ChestTask.store(pilot, project, this::goods, full));
							return true;
						}
						// There was no room for all of it. Until the barrel stands, it would only put back what it is made of.
						int had = barrels;
						if ((barrels < MAX_SHELVED || timber()) && barrel()) {
							laidOut = barrels == had;
							return true;
						}
						Pilot.debug("the chests are full, so the rest gets made on the way");
						close();
						return false;
					}
					laidOut = false;
					int made = ready();
					if (finished >= 0 && made <= finished) {
						Pilot.debug("made nothing of " + describe(wares));
						dull.addAll(wares.keySet());
					}
					finished = made;
					wares.clear();
					kinds.clear();
					if (rounds++ >= MAX_ROUNDS) {
						close();
						return false;
					}
					Set<Item> all = new LinkedHashSet<>();
					todo.values().forEach(cells -> cells.forEach(p -> all.addAll(cost(plan.want(p)).items().keySet())));
					kinds.addAll(all);
					shopRoom = free() - BENCH_ROOM;
					shop = Shop.PLAN;
				}
				case PLAN -> {
					long until = System.nanoTime() + SHOP_TIME;
					while (!kinds.isEmpty() && stacks(wares) < shopRoom) {
						consider(kinds.poll());
						if (System.nanoTime() > until) {
							return true;
						}
					}
					if (wares.isEmpty() || rounds == 1 && stacks(wares) < WORTH_SHOP) {
						close();
						return false;
					}
					Pilot.debug("round " + rounds + " in the workshop: " + describe(wares));
					if (rounds == 1 && shoppedAt == 0) {
						pilot.say("First I make what I can out of the things in the chests, whole stacks at a time. Then I build. /builder workshop off skips that.");
					}
					shopSteps = 0;
					takes = 0;
					shop = Shop.MAKE;
				}
				case MAKE -> {
					Supply.Plan steps = ++shopSteps > SHOP_STEPS ? null : bench(wares);
					if (steps == null || steps.make.isEmpty() || free() <= 1 || !steps.take.isEmpty() && ++takes > MAX_TAKES) {
						shop = Shop.CLEAR;
						continue;
					}
					if (!steps.take.isEmpty()) {
						startSub(steps.take.keySet().iterator().next(), () -> ChestTask.take(pilot, project, steps.take));
						return true;
					}
					return make(steps, steps, 0);
				}
				default -> throw new IllegalStateException();
			}
		}
	}

	private void close() {
		Pilot.debug("the workshop is closed after " + rounds + " rounds and " + (terrain.level.getGameTime() - shopSince) + " ticks");
		shop = Shop.REST;
		stuckInChest.retainAll(stuckBefore);
		wares.clear();
		kinds.clear();
	}

	/** Whether there is wood for a barrel that nothing of the build is made of. Two logs for each, and at the end just those were lacking. */
	private boolean timber() {
		if (bag.count(s -> s.is(Items.BARREL)) > 0) {
			return true;
		}
		foresee();
		needed(Items.AIR);
		Map<Item, Integer> spoken = new HashMap<>(need);
		planned.forEach((item, count) -> spoken.merge(item, count, Integer::sum));
		return supply.plan(Map.of(Items.BARREL, 1), bag.counts(), shelves(), spoken, table(), 0).missing.isEmpty();
	}

	/** Slots that all of it takes at the fullest moment, with everything of a kind made in one go. */
	private int peak(Supply.Plan steps) {
		Map<Item, Integer> held = new HashMap<>(steps.take);
		int most = stacks(held);
		List<Supply.Batch> done = new ArrayList<>();
		for (Supply.Batch batch : steps.make) {
			if (done.stream().anyMatch(b -> b.recipe() == batch.recipe() && b.options().equals(batch.options()))) {
				continue;
			}
			done.add(batch);
			int times = steps.make.stream().filter(b -> b.recipe() == batch.recipe() && b.options().equals(batch.options())).mapToInt(Supply.Batch::times).sum();
			batch.options().stream().filter(java.util.Objects::nonNull).forEach(o -> held.merge(o, -times, (a, b) -> Math.max(0, a + b)));
			held.merge(batch.recipe().result(), times * batch.recipe().count(), Integer::sum);
			held.values().removeIf(count -> count <= 0);
			most = Math.max(most, stacks(held));
		}
		return most;
	}

	/** Slots with anything the build is made of, sooner or later. */
	private Set<Integer> goods() {
		Set<Integer> slots = new java.util.TreeSet<>();
		for (int i = 0; i < 36; i++) {
			if (carries(terrain.player.getInventory().getItem(i))) {
				slots.add(i);
			}
		}
		return slots;
	}

	/** Pieces that are ready to be placed, here and in the chests. */
	private int ready() {
		needed(Items.AIR);
		Map<Item, Integer> there = shelves();
		return need.entrySet().stream().mapToInt(e -> Math.min(e.getValue(), bag.counts().getOrDefault(e.getKey(), 0) + there.getOrDefault(e.getKey(), 0))).sum();
	}

	/** Puts as many of this on the list for the next round as are lacking, as there is room for and as can be made. */
	private void consider(Item item) {
		int most = item.getDefaultMaxStackSize();
		int have = bag.counts().getOrDefault(item, 0);
		int lack = needed(item) - have - shelves().getOrDefault(item, 0) - SmeltTask.burning(pilot, item);
		if (lack <= 0 || most < 16 || dull.contains(item)) {
			return;
		}
		Map<Item, Integer> asked = new LinkedHashMap<>(wares);
		asked.put(item, have + 1);
		if (bench(asked) == null) {
			return;
		}
		int fits = 0;
		int over = Math.min(lack, (shopRoom - stacks(wares)) * most) + 1;
		for (int tries = 0; tries < 8 && over - fits > 1; tries++) {
			int more = tries == 0 ? over - 1 : (fits + over) / 2;
			asked.put(item, have + more);
			Supply.Plan steps = bench(asked);
			if (steps != null && peak(steps) <= shopRoom) {
				fits = more;
			} else {
				over = more;
			}
		}
		if (fits < lack && fits > most) {
			fits -= fits % most;
		}
		if (fits > 0) {
			wares.put(item, have + fits);
		}
	}

	/** The steps for having so many of these in the bag, out of the chests and with nothing but a crafting table and an axe. Null when that is not enough for it. */
	private Supply.Plan bench(Map<Item, Integer> asked) {
		Map<Item, Integer> there = shelves();
		// It is about making new ones.
		asked.keySet().forEach(there::remove);
		needed(Items.AIR);
		Map<Item, Integer> reserve = reserve();
		// What stays as it is stays in the chests. Taken off what is in the bag first, it went for one more stack of the same again and again.
		reserve.replaceAll((item, count) -> {
			int kept = Math.min(count, there.getOrDefault(item, 0));
			there.merge(item, -kept, Integer::sum);
			return count - kept;
		});
		Supply.Plan steps = supply.plan(asked, bag.counts(), there, reserve, table(), 0);
		return steps.missing.isEmpty() && steps.gather.isEmpty() && smelting(steps).isEmpty() ? steps : null;
	}

	/** Goes and gets the next load. When nothing can be done for the items that are needed right now, says so once and moves on. */
	private void gather(Set<Item> lacking) {
		boolean resumed = equipping;
		equipping = false;
		wants = Set.copyOf(lacking);
		Set<Item> before = Set.copyOf(barked);
		logs();
		if (!before.equals(barked)) {
			// It lacks something else now.
			return;
		}
		if (unpack(lacking)) {
			return;
		}
		// Under a ceiling no number of blocks to climb with helps, and from in there every chest would count as one that does not open.
		if (outs < MAX_LEAVES && (spare() < plan.far().getY() + 2 - terrain.feet().getY() && trapped() || wide && cramped(Set.of()))) {
			outs++;
			leave();
			return;
		}
		if (!resumed && craftHere(lacking)) {
			return;
		}
		if (comeDown()) {
			errand = Set.copyOf(lacking);
			errands = 0;
			return;
		}
		if (emptied() || makeRoom()) {
			return;
		}
		if (!resumed && !patient && bakes(0) && bake()) {
			return;
		}
		if (!project.shut.isEmpty() && chestTries++ < MAX_CHEST_TRIES) {
			// Or it would go and mine what lies in there.
			reopen();
		}
		// Forgets an earlier walk home once it is there.
		farFromHome();
		if (wide && !resumed && (shop == Shop.REST && shelve() || opens() && workshop())) {
			return;
		}
		if (noRoom.removeIf(item -> bag.room(item) > 0 && supply.allow(item, FULL))) {
			cannotGet.values().removeIf(why -> why.contains(FULL));
		}
		if (stuffed && placedCount - stuffedAt > STUFFED) {
			stuffed = false;
		} else if (putBack && rubbleBefore > 0 && rubble().size() >= rubbleBefore) {
			Pilot.debug("no room in the chests for " + rubbleBefore + " stacks of rock");
			stuffed = true;
			stuffedAt = placedCount;
			tossing = 0;
		}
		if (stuffed && ++tossing < MAX_TOSSING && bag.toss(terrain.player.getYRot(), s -> held(s.getItem()) == 0 && !planned.containsKey(s.getItem()))) {
			return;
		}
		Map<Item, Integer> list = shopping(Map.of());
		if (wide && lacking.stream().anyMatch(list::containsKey)) {
			// As many kinds as there is room for. With more it would cut everything down to one of each. The rest comes with the next load.
			lacking = new LinkedHashSet<>(lacking);
			lacking.retainAll(list.keySet());
		}
		for (Item item : lacking) {
			list.putIfAbsent(item, 1);
		}
		if (wide && putBack(list)) {
			return;
		}
		if (!wide && free() < LITTLE_ROOM) {
			// First what it is waiting for. Things for later would take the last slots.
			list.keySet().retainAll(lacking);
		}
		supply.scan(terrain, bag, pilot.site);
		Pilot.debug("gathering " + describe(list) + (wide ? ", with " + free() + " slots free" + (free() < LITTLE_ROOM ? ": " + bag.slots() : "") : ""));
		foresee();
		if (!fetch(list, 0)) {
			effort = 0;
			deferred.clear();
			for (Item item : lacking) {
				if (cannotGet.getOrDefault(item, "").contains(FULL) && bag.full()) {
					sayFull();
				} else if (cannotGet.putIfAbsent(item, "no way to get it here") == null || told.add(item)) {
					pilot.trouble("I cannot get " + Rules.name(item) + " by myself: " + cannotGet.get(item) + ". I will do the rest first.");
					told.add(item);
				}
			}
		}
	}

	private void reopen() {
		project.shut.forEach(p -> project.chests.replace(p, null));
		project.shut.clear();
	}

	private static final int LITTLE_ROOM = 6;
	/** Slots left free by a load when the site is dug out already, so that little comes up on the way. Beds take one each. */
	private static final int FEW_FREE = 3;

	private int chestTries;
	private final Set<Item> told = new HashSet<>();

	/** Many things only take hands and what is in the bag. Going down to the ground for that would take minutes. */
	private boolean craftHere(Set<Item> lacking) {
		if (!aloft()) {
			return false;
		}
		for (Item item : lacking) {
			int have = bag.count(s -> s.is(item));
			for (int more = Math.min(needed(item), 2 * item.getDefaultMaxStackSize()); more > 0; more /= 2) {
				Supply.Plan steps = plan(Map.of(item, have + more), packed(), false, 0);
				if (atHand(steps) && !steps.make.isEmpty() && !wasteful(item, steps)
						&& steps.make.stream().noneMatch(b -> b.recipe().needsTable() || b.recipe().kind() != Recipes.Kind.CRAFT)) {
					if (!steps.take.isEmpty()) {
						startSub(steps.take.keySet().iterator().next(), () -> BoxTask.take(pilot, steps.take));
						return true;
					}
					Supply.Batch batch = together(steps.make.getFirst(), steps);
					startSub(batch.recipe().result(), () -> new CraftTask(pilot, batch));
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * It lies ready in a chest below, and making it up here would take what the rest of the build is made of. In a whole tower that turned
	 * 288 bricks into tiles nobody needed, and at the end it had to go mining for those bricks.
	 */
	private boolean wasteful(Item item, Supply.Plan steps) {
		if (stored(item) == 0 || stuckInChest.contains(item)) {
			return false;
		}
		Map<Item, Integer> used = new HashMap<>();
		steps.make.forEach(batch -> {
			used.merge(batch.recipe().result(), -batch.times() * batch.recipe().count(), Integer::sum);
			batch.options().stream().filter(o -> o != null).forEach(o -> used.merge(o, batch.times(), Integer::sum));
		});
		return used.entrySet().stream().anyMatch(e -> e.getValue() > 0 && bag.count(s -> s.is(e.getKey())) + stored(e.getKey()) - e.getValue() < needed(e.getKey()));
	}

	/** Works out what everything that is left will be made of, so that none of it is thrown out on the way. */
	private void foresee() {
		foreseen = true;
		planned.clear();
		needed(Items.AIR);
		Map<Item, Integer> chests = inChests();
		packed().forEach((item, count) -> chests.merge(item, count, Integer::sum));
		Supply.Plan steps = supply.plan(inOrder(), bag.counts(), chests, Map.of(), true, 1);
		remember(steps);
		forFurnaces.clear();
		steps.make.stream().filter(b -> b.recipe().result() == Items.FURNACE).forEach(b -> b.options().stream().filter(o -> o != null).forEach(o -> forFurnaces.merge(o, b.times(), Integer::sum)));
		raw.clear();
		raw.putAll(steps.gather);
		lacking = !steps.missing.isEmpty();
		smelts.clear();
		smelts.putAll(smelting(steps));
	}

	/** There is no way to get some of it around here. */
	private boolean lacking;
	/** Waits for the map, because something has to come from further away. */
	private boolean mapping;

	/** The part of planned that only goes into furnaces. Nobody has to save that up for later. */
	private final Map<Item, Integer> forFurnaces = new HashMap<>();
	/** What has to go through a furnace for everything that is left. */
	private final Map<Item, Integer> smelts = new LinkedHashMap<>();
	/** One load for the furnaces. */
	private static final int LOAD = 128;
	/** Two for each furnace, or three when a long climb lies ahead. */
	private static final int SHORT_WAIT = 440;
	private static final int LONG_WAIT = 640;
	/** The furnace it has walked back to. */
	private BlockPos headed;

	private static Map<Item, Integer> smelting(Supply.Plan steps) {
		Map<Item, Integer> all = new LinkedHashMap<>();
		steps.make.stream().filter(b -> b.recipe().kind() == Recipes.Kind.SMELT).forEach(b -> all.merge(b.recipe().result(), b.times(), Integer::sum));
		return all;
	}

	/**
	 * When a furnace is lit anyway, it burns for the whole rest of the build, as far as there is stone and fuel for that. With little
	 * room in the bag the next load is a few bricks only, and each of those took a trip for cobblestone and a wait of its own.
	 */
	private Supply.Plan ahead(Map<Item, Integer> asked, Supply.Plan steps, Map<Item, Integer> chests) {
		Map<Item, Integer> now = smelting(steps);
		for (int load = LOAD; load >= 16 && !now.isEmpty(); load /= 2) {
			Map<Item, Integer> more = new LinkedHashMap<>(asked);
			int most = load;
			now.forEach((item, count) -> {
				int extra = Math.min(most, smelts.getOrDefault(item, 0)) - count;
				if (extra > 0) {
					more.merge(item, extra, Integer::sum);
				}
			});
			if (more.equals(asked)) {
				break;
			}
			Supply.Plan bigger = thrifty(more, chests, reserve(), table(), SmeltTask.available(pilot), false);
			if (steps.missing.keySet().containsAll(bigger.missing.keySet()) && (!wide || waits(steps) || !waits(bigger)) && stacks(bigger.take) + stacks(bigger.gather) <= Math.max(1, free() - 2)
					&& bigger.gather.entrySet().stream().allMatch(e -> e.getValue() <= steps.gather.getOrDefault(e.getKey(), 0) || cheap(e.getKey(), steps))) {
				Pilot.debug("smelting ahead: " + describe(smelting(bigger)) + " instead of " + describe(now));
				return bigger;
			}
		}
		return steps;
	}

	/** Ores are not worth a longer trip down. Fuel is, when it has to go for some already. */
	private static boolean cheap(Item item, Supply.Plan steps) {
		return Supply.DIGS.containsKey(Rules.name(item)) || steps.gather.containsKey(item) && !Rules.name(item).startsWith("raw_");
	}

	private static final int FUEL_NEAR = 12;
	private static final int MAX_FURNACES = 8;
	private static final int FUEL_AGAIN = 12000;
	private int fuelLook = -FUEL_AGAIN;

	/** Before it goes for coal or wood to burn, it looks into the furnaces around its chests. */
	private boolean fuel(Supply.Plan steps, Map<Item, Integer> chests) {
		int times = smelting(steps).values().stream().mapToInt(Integer::intValue).sum();
		int coal = bag.count(s -> ChestTask.burns(s.getItem())) + chests.entrySet().stream().filter(e -> ChestTask.burns(e.getKey())).mapToInt(Map.Entry::getValue).sum();
		int wanted = Math.max(times, Math.min(LOAD, smelts.values().stream().mapToInt(Integer::intValue).sum()));
		boolean none = steps.why.values().stream().anyMatch(w -> w.contains("coal"));
		if (!none && (times == 0 || coal * 8 >= wanted) || age - fuelLook < FUEL_AGAIN || bag.full()) {
			return false;
		}
		fuelLook = age;
		Map<BlockPos, Map<Item, Integer>> furnaces = new HashMap<>();
		Set<BlockPos> around = new HashSet<>(project.chests.keySet());
		around.add(terrain.feet());
		for (BlockPos chest : around) {
			for (BlockPos pos : BlockPos.betweenClosed(chest.offset(-FUEL_NEAR, -4, -FUEL_NEAR), chest.offset(FUEL_NEAR, 4, FUEL_NEAR))) {
				if (furnaces.size() < MAX_FURNACES && Terrain.id(terrain.state(pos)).equals("furnace") && !plan.wantsBlock(pos) && !pilot.burning.containsKey(pos) && !pilot.unusable.contains(pos)) {
					furnaces.put(pos.immutable(), null);
				}
			}
		}
		if (furnaces.isEmpty()) {
			return false;
		}
		visiting = true;
		startSub(null, () -> ChestTask.fuel(pilot, project, furnaces));
		return true;
	}

	private int patience(int depth) {
		return depth > 0 ? Integer.MAX_VALUE : hasty() ? SHORT_WAIT : LONG_WAIT;
	}

	/** No long climb lies ahead, so a few bricks are worth going back for. Or it has waited for more than that already. */
	private boolean hasty() {
		Integer key = lowest();
		return waitedLong || key == null || todo.get(key).iterator().next().getY() - terrain.feet().getY() <= ALOFT;
	}

	/** Since it was last up on the build. */
	private boolean waitedLong;

	/** The part of a list that needs nothing which is still in the furnaces, so that it works with what is ready instead of waiting for the rest. */
	private Map<Item, Integer> ready(Map<Item, Integer> asked, Map<Item, Integer> chests) {
		Map<Item, Integer> soon = new HashMap<>();
		pilot.burning.values().stream().map(SmeltTask.Load::result).distinct().filter(chests::containsKey).forEach(item -> soon.put(item, SmeltTask.burning(pilot, item) - (patient || enough(item) == 0 ? SmeltTask.ready(pilot, item) : 0)));
		soon.values().removeIf(count -> count <= 0);
		if (soon.isEmpty()) {
			return asked;
		}
		Map<Item, Integer> stock = new HashMap<>(chests);
		soon.forEach((item, count) -> stock.merge(item, -count, Integer::sum));
		needed(Items.AIR);
		Map<Item, Integer> bagged = bag.counts();
		Map<Item, Integer> reserve = reserve();
		int furnaces = SmeltTask.available(pilot);
		Map<Item, Integer> part = new LinkedHashMap<>();
		asked.forEach((item, count) -> {
			Supply.Plan whole = supply.plan(Map.of(item, count), bagged, chests, reserve, table(), furnaces);
			if (soon.keySet().stream().allMatch(i -> whole.take.getOrDefault(i, 0) <= stock.get(i))) {
				part.put(item, count);
				return;
			}
			int have = bagged.getOrDefault(item, 0);
			for (int more = count - have; more > 0; more /= 2) {
				Supply.Plan some = supply.plan(Map.of(item, have + more), bagged, stock, reserve, table(), furnaces);
				if (atHand(some) && smelting(some).isEmpty()) {
					part.put(item, have + more);
					return;
				}
			}
		});
		return part;
	}

	private void remember(Supply.Plan steps) {
		steps.make.forEach(batch -> {
			planned.merge(batch.recipe().result(), batch.times() * batch.recipe().count(), Integer::sum);
			batch.options().stream().filter(o -> o != null).forEach(o -> planned.merge(o, batch.times(), Integer::sum));
		});
	}

	private Map<Item, Integer> inChests() {
		Map<Item, Integer> chests = shelves();
		pilot.burning.values().stream().map(SmeltTask.Load::result).distinct().forEach(item -> chests.merge(item, SmeltTask.burning(pilot, item), Integer::sum));
		return chests;
	}

	private Map<Item, Integer> shelves() {
		Map<Item, Integer> chests = new HashMap<>();
		project.chests.values().forEach(contents -> {
			if (contents != null) {
				contents.forEach((item, count) -> chests.merge(item, count, Integer::sum));
			}
		});
		if (boxes()) {
			project.crates.values().forEach(contents -> contents.forEach((item, count) -> chests.merge(item, count, Integer::sum)));
		}
		chests.keySet().removeAll(stuckInChest);
		return chests;
	}

	private boolean foreseen;

	// ---- Smelting on the side

	/** Where a round of the furnaces is: nowhere, on the way there, emptying them, putting that away, filling them again. */
	private enum Baking { REST, WALK, EMPTY, STORE, FILL }

	/** What goes into the furnaces next: how many there will be in the bag once all of it is done, and in how many furnaces. */
	private record Tray(int goal, int furnaces) { }

	private static final int BAKE_AGAIN = 600;
	/** For less than this it does not come back from digging. */
	private static final int WORTH_BAKING = 32;
	private static final int BAKE_STEPS = 20;
	/** Measured in a whole hall. */
	private static final int PLACE_TICKS = 3;
	private static final int DIG_TICKS = 1;
	private static final int MAX_BURNT = 4;
	private static final double KITCHEN = 20;
	private Baking baking = Baking.REST;
	private int bakeLook = -BAKE_AGAIN;
	/** When it last found nothing to put into the furnaces that are free. */
	private int bakeNone = -BAKE_AGAIN;
	/** Free ones that are worth a round while others still burn. */
	private static final int FEW_IDLE = 3;
	private int bakeSteps;
	/** Rounds that did not light a single furnace. */
	private int burnt;
	private boolean litOne;
	private final Map<Item, Tray> trays = new LinkedHashMap<>();
	private final Map<Item, Integer> baked = new HashMap<>();
	/** What it lacks only until a furnace is done, and when to look there again. It goes on with everything else meanwhile. */
	private final Map<Item, Integer> soon = new HashMap<>();
	/** Nothing else is left to do, so it waits at the furnace. */
	private boolean patient;

	/** What is still needed, with what the lowest layers take first. */
	private Map<Item, Integer> inOrder() {
		Map<Item, Integer> order = new LinkedHashMap<>();
		for (Set<BlockPos> level : todo.values()) {
			if (order.size() >= need.size()) {
				break;
			}
			for (BlockPos pos : level) {
				for (Item item : cost(plan.want(pos)).items().keySet()) {
					if (need.containsKey(item)) {
						order.putIfAbsent(item, need.get(item));
					}
				}
			}
		}
		need.forEach(order::putIfAbsent);
		return order;
	}

	/** Nobody has to stand beside a furnace. Whether a round is worth it now: there is something to put in, and one that is free or done. */
	private boolean bakes(int pause) {
		if (baking != Baking.REST) {
			return true;
		}
		if (burnt >= MAX_BURNT || age - bakeLook < Math.max(pause, answer()) || aloft() || project.chests.isEmpty() && pause > 0 || foreseen && smelts.isEmpty() && pilot.burning.isEmpty()) {
			return false;
		}
		long time = terrain.level.getGameTime();
		boolean burns = !pilot.burning.isEmpty() && !pilot.burning.values().stream().allMatch(load -> load.over(time));
		if (burns && (smelts.isEmpty() || idle() < FEW_IDLE || age - bakeNone < BAKE_AGAIN)) {
			// All of them take about as long, so one trip does for all.
			return false;
		}
		bakeLook = age;
		if (!foreseen) {
			supply.scan(terrain, bag, pilot.site);
		}
		layOut();
		int pieces = trays.entrySet().stream().mapToInt(e -> e.getValue().goal - bag.counts().getOrDefault(e.getKey(), 0)).sum();
		trays.clear();
		boolean pays = pieces >= (pause > 0 && !pilot.burning.isEmpty() ? WORTH_BAKING : burns ? WORTH_BAKING / 2 : 1);
		bakeNone = pays ? bakeNone : age;
		return pays;
	}

	/** Shares the furnaces out so that everything in them is done at about the same time. */
	private void layOut() {
		foresee();
		trays.clear();
		Map<Item, Integer> pieces = new LinkedHashMap<>();
		smelts.forEach((item, count) -> {
			Supply.Plan steps = leave.contains(item) ? null : tray(item, bag.counts().getOrDefault(item, 0), Math.min(count, SmeltTask.MAX_FURNACES * 64), 1);
			if (steps != null) {
				pieces.put(item, smelting(steps).get(item));
			}
		});
		int all = pieces.values().stream().mapToInt(Integer::intValue).sum();
		// Done well before the rest of the build is, but no furnace for a few pieces.
		int time = todoKey.size() * PLACE_TICKS + digSet.size() * DIG_TICKS;
		int left = Math.clamp(Math.max(all * 200L / Math.max(1600, time / 2), all / 64) + 1, 1, Math.max(SmeltTask.worth(all), Math.min(pieces.size(), SmeltTask.MAX_FURNACES)));
		Map<Item, Integer> furnaces = new LinkedHashMap<>();
		for (; left > 0 && !pieces.isEmpty(); left--) {
			// Always to what would take longest.
			Item longest = pieces.keySet().stream().max(Comparator.comparingInt(i -> furnaces.containsKey(i) ? pieces.get(i) / furnaces.get(i) : pieces.get(i) * 64)).orElseThrow();
			furnaces.merge(longest, 1, Integer::sum);
		}
		Pilot.debug("to smelt: " + describe(smelts) + ", of that " + describe(pieces) + " now, furnaces " + describe(furnaces));
		pieces.forEach((item, count) -> {
			int share = furnaces.getOrDefault(item, 0);
			if (share > 0) {
				trays.put(item, new Tray(bag.counts().getOrDefault(item, 0) + Math.min(count, share * 64), share));
			}
		});
	}

	/** The steps for smelting as many of these as there is stone and coal for, without going anywhere to get more. Null when it is not even one. */
	private Supply.Plan tray(Item item, int have, int most, int furnaces) {
		Map<Item, Integer> all = shelves();
		packed().forEach((i, count) -> all.merge(i, count, Integer::sum));
		// It is about making new ones.
		all.remove(item);
		needed(Items.AIR);
		supply.ovens = furnaces;
		supply.made = furnaces;
		try {
			if (!atHand(thrifty(Map.of(item, have + 1), all, reserve(), table(), idle(), true))) {
				return null;
			}
			for (int more = most; more > 0; more /= 2) {
				Supply.Plan steps = thrifty(Map.of(item, have + more), all, reserve(), table(), idle(), true);
				if (atHand(steps) && smelting(steps).keySet().equals(Set.of(item)) && stacks(steps.take) <= Math.max(1, free() - 2)) {
					return steps;
				}
			}
			return null;
		} finally {
			supply.ovens = SmeltTask.MAX_FURNACES;
			supply.made = SmeltTask.USUAL;
		}
	}

	/** What furnaces are made of. */
	private static final List<Item> STONES = List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.BLACKSTONE);

	/**
	 * Furnaces only out of what the whole build has no use for. Sixteen of them once took the deepslate that 86 slabs were made of at the
	 * end. The first one it makes in any case. strict: nor does it burn anything the build is made of.
	 */
	private Supply.Plan thrifty(Map<Item, Integer> asked, Map<Item, Integer> chests, Map<Item, Integer> reserve, boolean table, int furnaces, boolean strict) {
		Map<Item, Integer> bagged = bag.counts();
		Supply.Plan steps = supply.plan(asked, bagged, chests, reserve, table, furnaces);
		if (smelting(steps).isEmpty()) {
			return steps;
		}
		Map<Item, Integer> kept = new HashMap<>(reserve);
		if (strict) {
			SmeltTask.FUELS.keySet().forEach(name -> hold(Rules.item(name), steps, bagged, chests, kept));
		}
		Map<Item, Integer> loose = new HashMap<>(kept);
		STONES.forEach(stone -> hold(stone, steps, bagged, chests, kept));
		if (kept.equals(reserve)) {
			return steps;
		}
		Supply.Plan less = supply.plan(asked, bagged, chests, kept, table, furnaces);
		if (less.lacks() <= steps.lacks() && less.gather.keySet().equals(steps.gather.keySet())) {
			return less;
		}
		int made = supply.made;
		supply.made = 1;
		try {
			return supply.plan(asked, bagged, chests, loose, table, furnaces);
		} finally {
			supply.made = made;
		}
	}

	/** Sets aside what the rest of the build takes of this, but for what goes into these steps. */
	private void hold(Item item, Supply.Plan steps, Map<Item, Integer> bagged, Map<Item, Integer> chests, Map<Item, Integer> kept) {
		int used = steps.make.stream().filter(b -> b.recipe().result() != Items.FURNACE).mapToInt(b -> b.times() * (int) b.options().stream().filter(o -> o == item).count()).sum();
		int there = bagged.getOrDefault(item, 0) + chests.getOrDefault(item, 0);
		int keep = Math.min(there, needed(item) + planned.getOrDefault(item, 0) - forFurnaces.getOrDefault(item, 0)) - used;
		if (keep > kept.getOrDefault(item, 0)) {
			kept.put(item, keep);
		}
	}

	/** Furnaces of its own that can be filled, wherever it stands right now. */
	private int idle() {
		if (baking == Baking.FILL) {
			return SmeltTask.available(pilot);
		}
		long time = terrain.level.getGameTime();
		return bag.count(s -> s.is(Items.FURNACE)) + (int) terrain.placed.stream().filter(p -> close(p) && Terrain.id(terrain.state(p)).equals("furnace") && !pilot.unusable.contains(p)
				&& !(pilot.burning.containsKey(p) && !pilot.burning.get(p).over(time))).count();
	}

	/** Beside the site or one of the chests. What an earlier build left standing somewhere else is too far to go to and fro for. */
	private boolean close(BlockPos pos) {
		BlockPos far = plan.far();
		int x = Math.max(0, Math.max(plan.corner.getX() - pos.getX(), pos.getX() - far.getX()));
		int z = Math.max(0, Math.max(plan.corner.getZ() - pos.getZ(), pos.getZ() - far.getZ()));
		return Math.max(x, z) <= NEAR_SITE || project.chests.keySet().stream().anyMatch(chest -> chest.distSqr(pos) <= square(NEAR_SITE));
	}

	private static final int NEAR_SITE = 24;

	/** Where the furnaces are, or the chest with what goes into them. */
	private BlockPos kitchen() {
		BlockPos feet = terrain.feet();
		Comparator<BlockPos> closest = Comparator.comparingDouble(p -> p.distSqr(feet));
		return java.util.stream.Stream.concat(pilot.burning.keySet().stream(), terrain.placed.stream().filter(p -> close(p) && Terrain.id(terrain.state(p)).equals("furnace"))).filter(p -> !pilot.unusable.contains(p)).min(closest)
				.orElseGet(() -> project.chests.keySet().stream().filter(p -> !project.shut.contains(p)).min(closest).orElse(feet));
	}

	/** One step of a round: empties the furnaces that are done, puts that into the chests while there is no use for it yet, and fills them again. Returns true while it is busy. */
	private boolean bake() {
		while (true) {
			switch (baking) {
				case REST -> {
					baked.clear();
					bakeSteps = 0;
					litOne = false;
					baking = Baking.WALK;
				}
				case WALK -> {
					baking = Baking.EMPTY;
					BlockPos kitchen = kitchen();
					if (kitchen.distSqr(terrain.feet()) > square(KITCHEN)) {
						visiting = true;
						startSub(null, () -> new WalkTask(pilot, kitchen, 6));
						return true;
					}
				}
				case EMPTY -> {
					long time = terrain.level.getGameTime();
					Item done = pilot.burning.entrySet().stream().filter(e -> e.getValue().over(time) && !pilot.unusable.contains(e.getKey()) && Station.near(terrain.feet(), e.getKey())).map(e -> e.getValue().result())
							.filter(i -> !baked.containsKey(i) && bag.room(i) > 0).findFirst().orElse(null);
					if (done == null || bakeSteps++ > BAKE_STEPS) {
						baking = Baking.STORE;
						continue;
					}
					baked.put(done, bag.count(s -> s.is(done)));
					startSub(done, () -> SmeltTask.collect(pilot, done, i -> 0, SmeltTask.ready(pilot, done), 0));
					return true;
				}
				case STORE -> {
					baking = Baking.FILL;
					layOut();
					bakeSteps = 0;
					Set<BlockPos> full = crowded();
					if (!baked.isEmpty() && (stage == Stage.CLEAR || stocking() || free() < ROOMY) && !full.containsAll(project.chests.keySet())) {
						startSub(null, () -> ChestTask.store(pilot, project, () -> slotsOf(baked.keySet()), full));
						return true;
					}
				}
				case FILL -> {
					if (litOne && smelts.isEmpty()) {
						// What burns by now needs nothing set aside any more.
						foresee();
					}
					if (trays.isEmpty()) {
						burnt = litOne ? 0 : burnt + 1;
						Pilot.debug("furnaces: " + pilot.burning.values().stream().map(l -> l.count() + " " + Rules.name(l.result())).collect(Collectors.joining(", ")) + (litOne ? "" : ", nothing lit in this round"));
						baking = Baking.REST;
						bakeLook = age;
						return false;
					}
					Item item = trays.keySet().iterator().next();
					Tray tray = trays.get(item);
					int have = bag.counts().getOrDefault(item, 0);
					Supply.Plan steps = tray.goal <= have || bakeSteps++ > BAKE_STEPS ? null : tray(item, have, tray.goal - have, tray.furnaces);
					if (steps == null) {
						trays.remove(item);
						bakeSteps = 0;
						continue;
					}
					if (!steps.take.isEmpty()) {
						Map<Item, Integer> shelves = shelves();
						Item stored = steps.take.keySet().stream().filter(shelves::containsKey).findFirst().orElse(null);
						Item first = stored == null ? steps.take.keySet().iterator().next() : stored;
						startSub(first, () -> stored == null ? BoxTask.take(pilot, steps.take) : ChestTask.take(pilot, project, steps.take));
						return true;
					}
					Supply.Batch batch = steps.make.getFirst();
					if (batch.recipe().kind() == Recipes.Kind.STRIP || batch.recipe().kind() == Recipes.Kind.SIFT || batch.recipe().kind() == Recipes.Kind.SOAK) {
						return make(steps, steps, 0);
					}
					if (batch.recipe().kind() != Recipes.Kind.SMELT) {
						startSub(batch.recipe().result(), () -> new CraftTask(pilot, batch));
						return true;
					}
					trays.remove(item);
					bakeSteps = 0;
					litOne = true;
					smelts.clear();
					startSub(item, () -> SmeltTask.light(pilot, together(batch, steps), steps::keep, tray.furnaces));
					return true;
				}
			}
		}
	}

	private Set<Integer> slotsOf(Set<Item> items) {
		Set<Integer> slots = new java.util.TreeSet<>();
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (items.contains(stack.getItem()) && Bag.material(stack)) {
				slots.add(i);
			}
		}
		return slots;
	}

	/** Chests without a free slot, as far as it knows. */
	private Set<BlockPos> crowded() {
		return project.chests.entrySet().stream().filter(e -> project.shut.contains(e.getKey()) || e.getValue() != null
				&& stacks(e.getValue()) >= ("single".equals(Rules.value(terrain.state(e.getKey()), "type")) || !(terrain.state(e.getKey()).getBlock() instanceof net.minecraft.world.level.block.ChestBlock) ? 27 : 54))
				.map(Map.Entry::getKey).collect(Collectors.toSet());
	}

	/** Fewer pieces than this are not worth the way back to a furnace while there is something else to do. */
	private static final int HANDFUL_BAKED = 24;

	/** Ticks until so much of it is done that it pays to go there, or 0. */
	private int enough(Item item) {
		return SmeltTask.until(pilot, item, Math.min(HANDFUL_BAKED, SmeltTask.burning(pilot, item)));
	}

	/** How long until the first furnace is through, or 0. */
	private int untilFree() {
		long time = terrain.level.getGameTime();
		return pilot.burning.values().stream().mapToInt(load -> (int) (load.since() + 200L * load.count() + 20 - time)).min().stream().map(t -> Math.max(1, t)).findFirst().orElse(0);
	}

	/**
	 * All furnaces are lit, and there is no cobblestone for one more. That does not make what is left to smelt impossible, it only comes later.
	 * Returns true while it is busy with that.
	 */
	private boolean crowdedOut(Supply.Plan steps, Map<Item, Integer> asked, Map<Item, Integer> all) {
		if (steps.none.isEmpty() || pilot.burning.isEmpty()) {
			return false;
		}
		needed(Items.AIR);
		int furnaces = SmeltTask.available(pilot) + pilot.burning.size();
		List<Item> held = steps.none.stream().filter(item -> asked.containsKey(item)
				&& !supply.plan(Map.of(item, asked.get(item)), bag.counts(), all, reserve(), table(), furnaces).none.contains(item)).toList();
		if (held.isEmpty()) {
			return false;
		}
		int until = untilFree();
		held.forEach(item -> soon.put(item, age + until));
		Pilot.debug("no furnace is free for " + held.stream().map(Rules::name).collect(Collectors.joining(", ")) + " for " + until + " ticks");
		if (!steps.done()) {
			return false;
		}
		if (patient) {
			Item first = pilot.burning.values().stream().min(Comparator.comparingLong(load -> load.since() + 200L * load.count())).orElseThrow().result();
			startSub(null, () -> SmeltTask.collect(pilot, first, steps::keep, SmeltTask.burning(pilot, first), SHORT_WAIT));
		}
		return true;
	}

	/** It would have to stand at a furnace for this. */
	private boolean waits(Supply.Plan steps) {
		Map<Item, Integer> shelved = shelves();
		return steps.take.entrySet().stream().anyMatch(e -> SmeltTask.burning(pilot, e.getKey()) > 0
				&& e.getValue() > shelved.getOrDefault(e.getKey(), 0) + (enough(e.getKey()) == 0 ? SmeltTask.ready(pilot, e.getKey()) : 0));
	}

	/** Everything it could go for is in the furnaces. Returns false when it has to wait for that because nothing else is left to do. */
	private boolean postpone(Map<Item, Integer> asked, Map<Item, Integer> part) {
		if (patient || stage != Stage.BUILD || pilot.burning.isEmpty() || !hasty()) {
			return false;
		}
		List<Item> held = wants.stream().filter(i -> asked.containsKey(i) && !part.containsKey(i)).toList();
		if (held.isEmpty()) {
			return false;
		}
		int until = pilot.burning.values().stream().map(SmeltTask.Load::result).distinct().mapToInt(this::enough).filter(t -> t > 0).min().orElse(0);
		if (until == 0) {
			return false;
		}
		held.forEach(item -> soon.put(item, age + until));
		Pilot.debug("goes on without " + held.stream().map(Rules::name).collect(Collectors.joining(", ")) + " for " + until + " ticks, " + pilot.burning.size() + " furnaces are lit");
		return true;
	}

	private static String describe(Map<Item, Integer> items) {
		return items.entrySet().stream().map(e -> e.getValue() + " " + Rules.name(e.getKey())).collect(Collectors.joining(", "));
	}

	/** How many climbing blocks it takes to get from here to the lowest layer that is left. */
	private int climb() {
		Integer key = lowest();
		int rise = key == null ? 0 : todo.get(key).iterator().next().getY() - terrain.feet().getY();
		if (rise <= 0 && aloft()) {
			// Most of it can be done from up here without. If not, endRound() sees to it, and that is early enough for a trip all the way down.
			return 0;
		}
		if (sunken()) {
			// What it goes down with has to be enough to get out again.
			rise = flies() ? 0 : Math.max(rise, rim - Math.min(terrain.feet().getY(), key == null ? rim : todo.get(key).iterator().next().getY()));
		}
		if (flies()) {
			rise = 0;
		}
		int props = key == null ? 0 : (int) todo.get(key).stream().filter(this::hovering).limit(MAX_PROPS).count();
		return Math.clamp(rise, 0, MAX_CLIMB) + MIN_SCAFFOLD + props;
	}

	/** Under so many candles at a time. */
	private static final int MAX_PROPS = 40;
	private static final int MAX_ESCAPES = 6;
	private int escapes;

	/** Gets something to climb with. Returns false when there is nothing around to use. */
	private boolean wantScaffold() {
		if (scaffoldTried) {
			return false;
		}
		if (!foreseen && !packed().isEmpty()) {
			supply.scan(terrain, bag, pilot.site);
			foresee();
		}
		for (Map.Entry<Item, Integer> entry : packed().entrySet()) {
			if (Bag.scaffold(new ItemStack(entry.getKey())) && needed(entry.getKey()) == 0 && !planned.containsKey(entry.getKey()) && entry.getValue() >= MIN_SCAFFOLD) {
				startSub(entry.getKey(), () -> BoxTask.take(pilot, Map.of(entry.getKey(), bag.keepScaffold), Set.of(entry.getKey())));
				return true;
			}
		}
		if (comeDown()) {
			return true;
		}
		if (escapes < MAX_ESCAPES && trapped()) {
			// Nothing to dig in here, and it would give up on all of it for good.
			escapes++;
			leave();
			return true;
		}
		farFromHome();
		if (aloft() && !triedHome) {
			// None of it is in sight from up here.
			triedHome = true;
			startSub(null, () -> new WalkTask(pilot, home(), 8));
			return true;
		}
		supply.scan(terrain, bag, pilot.site);
		// Or what the build is made of is thrown out to make room for the dirt.
		foresee();
		for (String id : new String[] {"dirt", "netherrack", "cobblestone"}) {
			// What lies in a chest anyway is quicker to get than what has to be dug, unless the build is made of it.
			Item item = Rules.item(id);
			int there = Math.min(stored(item) - Math.max(needed(item), planned.getOrDefault(item, 0)), bag.keepScaffold - bag.count(s -> s.is(item)));
			if (there >= MIN_SCAFFOLD && fetch(Map.of(item, bag.count(s -> s.is(item)) + there), 0)) {
				return true;
			}
		}
		for (String id : new String[] {"dirt", "cobblestone", "netherrack", "cobbled_deepslate"}) {
			Item item = Rules.item(id);
			if (supply.diggable(item) && fetch(Map.of(item, needed(item) + (enough > 0 ? enough : plan.sizeY > LONG_CLIMB || sunken() ? bag.keepScaffold : Math.clamp(plan.sizeY * 3, 12, 48))), 0)) {
				return true;
			}
		}
		scaffoldTried = true;
		return false;
	}

	/** So many trips for the same thing without a block placed. */
	private static final int MAX_TRIPS = 4;
	private static final int MAX_LOOKS = 3;
	private final Map<Item, Integer> trips = new HashMap<>();
	private int upAtRetry;
	private int looks;
	private int pardons;
	private int upThen;
	/** Room has to be made although the bag is not quite full. */
	private boolean squeeze;

	/** Going for the same thing again and again without building means that something is not as it thinks. Does what a new start would do. */
	private boolean stale(Item item) {
		if (up() > upThen) {
			upThen = up();
			trips.clear();
			looks = 0;
			pardons = 0;
		}
		if (stage != Stage.BUILD || project.chests.isEmpty() || trips.merge(item, 1, Integer::sum) <= MAX_TRIPS || looks >= MAX_LOOKS) {
			return false;
		}
		looks++;
		trips.clear();
		String what = "I went for " + Rules.name(item) + " " + MAX_TRIPS + " times without placing a block, so I look into the chests again.";
		Pilot.debug(what + " In the bag: " + bag.slots());
		Helper.note(pilot.mc, Helper.PROBLEM, what + " In the bag: " + bag.slots());
		stuckInChest.clear();
		failures.clear();
		supply.retryFull();
		crammed = false;
		stuffed = false;
		chestsFull = false;
		storeFailed = false;
		roomy = false;
		tossing = 0;
		squeeze = true;
		startSub(null, () -> ChestTask.look(pilot, project, true));
		return true;
	}

	/** Starts the next step towards a list of items. Returns false when nothing more can be done for it. */
	private boolean fetch(Map<Item, Integer> list, int depth) {
		if (depth > 8) {
			return false;
		}
		if (depth == 0 && relieve()) {
			return true;
		}
		Map<Item, Integer> asked = new LinkedHashMap<>(list);
		boolean water = false;
		boolean dryHere = false;
		// Full ones out of the chests first where there is no water yet, or an empty one in the bag would keep them there.
		boolean full = stored(Items.WATER_BUCKET) > 0 && !stuckInChest.contains(Items.WATER_BUCKET) && pools.spring(terrain.feet()) == null && WaterTask.find(pilot, Set.of()) == null;
		if (asked.containsKey(Items.WATER_BUCKET) && bag.count(s -> s.is(Items.WATER_BUCKET)) == 0 && !full) {
			int empty = bag.count(s -> s.is(Items.BUCKET));
			int spare = Math.min(Math.min(stored(Items.BUCKET), BUCKETS - empty), needed(Items.WATER_BUCKET) - empty);
			if (empty > 0 && spare > 0 && !aloft() && needed(Items.WATER_BUCKET) > BUCKETS && !stuckInChest.contains(Items.BUCKET) && bucketTrips++ < 2) {
				// With several of them it does not have to go back for every single one.
				asked.remove(Items.WATER_BUCKET);
				asked.put(Items.BUCKET, empty + spare);
			} else if (empty > 0) {
				BlockPos spring = pools.spring(terrain.feet());
				if (spring != null && WaterTask.find(pilot, Set.of()) == null && spring.distSqr(terrain.feet()) > square(16) && springTrip != placedCount) {
					// At the other end of a wide site. Once for every block placed, or it would go there for ever.
					springTrip = placedCount;
					startSub(null, () -> new WalkTask(pilot, spring, 8));
					return true;
				}
				if (WaterTask.find(pilot, Set.of()) == null) {
					asked.remove(Items.WATER_BUCKET);
					// Down in a mine no pond is in sight. Then it looks again at the site.
					dryHere = farFromHome() && !triedHome;
					if (!dryHere) {
						cannotGet.put(Items.WATER_BUCKET, "there is no water near here to fill the bucket");
					}
				} else {
					// Last, when nothing else is to be had.
					asked.remove(Items.WATER_BUCKET);
					water = true;
				}
			} else if (stored(Items.WATER_BUCKET) == 0) {
				asked.remove(Items.WATER_BUCKET);
				asked.put(Items.BUCKET, 1);
			}
		}
		Map<Item, Integer> chests = inChests();
		Map<Item, Integer> all = new HashMap<>(chests);
		packed().forEach((item, count) -> all.merge(item, count, Integer::sum));
		note();
		if (wide && depth == 0 && free() <= TIGHT) {
			// With what is in the bag first. One more stack out of a chest would fill it up, and then all of that goes back again.
			Supply.Plan here = plan(asked, packed(), table(), depth);
			if (here.take.isEmpty() && here.gather.isEmpty() && !here.make.isEmpty() && smelting(here).isEmpty() && inHand(here.make.getFirst())) {
				return make(here, here, depth);
			}
		}
		Map<Item, Integer> able = depth == 0 && hasty() ? ready(asked, all) : asked;
		Supply.Plan now = plan(able, all, table(), depth);
		if (wide && depth == 0 && !patient && stage == Stage.BUILD && hasty() && waits(now)) {
			// Each of them could be had by itself. All together take more than lies in the chests.
			Map<Item, Integer> bagged = bag.counts();
			Map<Item, Integer> reserve = reserve();
			able = new LinkedHashMap<>(able);
			able.entrySet().removeIf(e -> supply.plan(Map.of(e.getKey(), e.getValue()), bagged, all, reserve, table(), SmeltTask.available(pilot)).take.keySet().stream().anyMatch(i -> SmeltTask.burning(pilot, i) > 0));
			now = plan(able, all, table(), depth);
		}
		if (depth == 0 && now.done() && postpone(asked, able)) {
			return true;
		}
		// With nothing else left to do it waits after all.
		Supply.Plan first = now.done() && !pilot.burning.isEmpty() ? plan(asked, all, table(), depth) : now;
		if (!aloft() && fuel(first, chests)) {
			return true;
		}
		Supply.Plan steps = depth == 0 ? ahead(wide && first == now ? able : asked, first, all) : first;
		if (!steps.none.isEmpty() && farFromHome() && !triedHome) {
			// There may be more to find where the build is.
			triedHome = true;
			startSub(null, () -> new WalkTask(pilot, home(), 8));
			return true;
		}
		if (depth == 0 && crowdedOut(steps, asked, all)) {
			return true;
		}
		steps.missing.forEach((item, count) -> {
			if (soon.containsKey(item)) {
				return;
			}
			Pilot.debug("cannot get " + count + " " + Rules.name(item) + ": " + steps.why.get(item));
			// When there is a way to some of them, those come first.
			if (depth == 0 && steps.none.contains(item)) {
				cannotGet.put(item == Items.BUCKET && list.containsKey(Items.WATER_BUCKET) ? Items.WATER_BUCKET : item, steps.why.get(item));
			}
		});
		if (depth > 0) {
			remember(steps);
		}
		if (!steps.take.isEmpty()) {
			Map<Item, Integer> shelved = shelves();
			Item baked = steps.take.keySet().stream().filter(i -> SmeltTask.burning(pilot, i) > 0 && !(wide && steps.take.get(i) <= shelved.getOrDefault(i, 0))).findFirst().orElse(null);
			if (baked != null) {
				if (depth == 0 && enough(baked) > 0) {
					Pilot.debug("waits at a furnace for " + steps.take.get(baked) + " " + Rules.name(baked) + ": " + shelved.getOrDefault(baked, 0) + " in the chests, " + SmeltTask.ready(pilot, baked) + " of "
							+ SmeltTask.burning(pilot, baked) + " done, it wants " + wants.stream().map(Rules::name).collect(Collectors.joining(", ")) + (patient ? ", nothing else is left" : hasty() ? "" : ", before a long climb"));
				}
				BlockPos oven = SmeltTask.nearest(pilot, baked);
				if (oven.distSqr(terrain.feet()) > square(24) && !oven.equals(headed)) {
					headed = oven;
					visiting = true;
					startSub(null, () -> new WalkTask(pilot, oven, 8));
					return true;
				}
				headed = null;
				// With enough of them done it takes those and comes back for the rest.
				int patience = wide && depth == 0 && !patient && enough(baked) == 0 ? 0 : patience(depth);
				waitedLong |= depth == 0;
				startSub(baked, () -> SmeltTask.collect(pilot, baked, steps::keep, steps.take.get(baked), patience));
				return true;
			}
			Item stored = steps.take.keySet().stream().filter(chests::containsKey).findFirst().orElse(null);
			if (stored == null) {
				startSub(steps.take.keySet().iterator().next(), () -> BoxTask.take(pilot, steps.take));
				return true;
			}
			if (fetchedAt != placedCount) {
				fetched.clear();
				fetchedAt = placedCount;
			}
			fetched.addAll(steps.take.keySet());
			if (wide && depth == 0 && stage == Stage.BUILD && !steps.make.isEmpty()) {
				finishing = Map.copyOf(asked);
				finishes = 0;
			}
			startSub(stored, () -> ChestTask.take(pilot, project, steps.take));
			return true;
		}
		for (Map.Entry<Item, Integer> entry : steps.gather.entrySet()) {
			Item item = entry.getKey();
			if (distant(item)) {
				String why = grounded(item);
				if (why != null) {
					flight = flight(Set.of(item));
					if (flight > 0 && mendWings()) {
						return true;
					}
					complain(Set.of(item));
					supply.giveUp(item, why);
					return fetch(list, depth);
				}
				if (journeysOut++ >= MAX_JOURNEYS_OUT) {
					supply.giveUp(item, "could not get " + Rules.name(item) + " from far away");
					return fetch(list, depth);
				}
				// Not a few at a time. All of it, and whatever else lies out there.
				Pilot.debug("sets out again, for " + Rules.name(item));
				stocked = false;
				leg = Leg.LOOK;
				return true;
			}
			Item tool = toolFor(item);
			if (tool != null) {
				// One more than there are: a worn-out one still counts as carried.
				if (fetch(Map.of(tool, bag.counts().getOrDefault(tool, 0) + 1), depth + 1)) {
					return true;
				}
				if (Rules.isTool(new ItemStack(tool), "pickaxe") && mendTool("pickaxe")) {
					return true;
				}
				supply.giveUp(item, Rules.name(item) + (tool == Items.SHEARS ? " takes shears, and I have no iron for them" : " needs a better pickaxe than I have or can make"));
				return fetch(list, depth);
			}
			if ((aloft() || !Supply.ORES.containsKey(Rules.name(item)) && !rock(item)) && farFromHome() && !triedHome) {
				triedHome = true;
				startSub(null, () -> new WalkTask(pilot, home(), 8));
				return true;
			}
			if (depth == 0 && bag.room(item) <= 0) {
				// It would only find out down there. What it carries has to be used up first.
				Pilot.debug("no room for " + Rules.name(item) + ", with " + bag.slots());
				supply.giveUp(item, "could not get " + Rules.name(item) + " (I" + FULL + ")");
				noRoom.add(item);
				return fetch(list, depth);
			}
			int count = load(item, entry.getValue());
			if (depth == 0 && Math.min(count, bag.room(item)) < WORTH && !working && buried.contains(Rules.name(item)) && !(farFromHome() && terrain.covered(terrain.feet()))) {
				// Minutes on the way for a handful. What can be made of the rest goes up first, and that makes room for a bigger load too.
				Supply.Plan part = supply.without(item, () -> plan(asked, all, table(), depth));
				int lacking = part.missing.values().stream().mapToInt(Integer::intValue).sum();
				int open = asked.entrySet().stream().mapToInt(e -> Math.max(0, e.getValue() - bag.count(s -> s.is(e.getKey())))).sum();
				if (part.take.isEmpty() && part.gather.isEmpty() && !part.make.isEmpty() && smelting(part).isEmpty() && open - lacking >= Math.min(count, bag.room(item))) {
					Pilot.debug("no trip for " + count + " " + Rules.name(item) + " yet, " + (open - lacking) + " can be made without");
					return make(part, part, depth);
				}
			}
			int spares = depth == 0 && !aloft() && !(farFromHome() && terrain.covered(terrain.feet())) ? spares(item, count) : 0;
			if (spares > 0 && equips++ < MAX_EQUIPS && fetch(Map.of(Items.STONE_PICKAXE, bag.counts().getOrDefault(Items.STONE_PICKAXE, 0) + spares), depth + 1)) {
				equipping = true;
				return true;
			}
			equips = 0;
			if (depth == 0 && Rules.name(item).equals("mangrove_log") && spare() < 2 * MIN_SCAFFOLD && wantScaffold()) {
				// These stand on their roots, so the lowest log can be out of reach from the ground.
				return true;
			}
			if (!stuckInChest.isEmpty() && free() > 0 && pardons++ < 2) {
				// With a full bag it could not take them out. Trying once more is quicker than digging for them.
				stuckInChest.clear();
				failures.clear();
				return fetch(list, depth);
			}
			BlockPos pit = pits.remove(item);
			if (pit != null && pit.distSqr(terrain.feet()) > 100) {
				// The way down and the tunnel are still there.
				visiting = true;
				toPit = true;
				pitItem = item;
				pitAt = pit;
				pitGoal = bag.count(s -> s.is(item)) + count;
				startSub(null, () -> new WalkTask(pilot, pit, 2));
				return true;
			}
			if (stale(item)) {
				return true;
			}
			startSub(item, () -> gatherTask(item, count));
			return true;
		}
		if (!steps.make.isEmpty()) {
			return make(steps, first, depth);
		}
		if (dryHere && !triedHome) {
			triedHome = true;
			startSub(null, () -> new WalkTask(pilot, home(), 8));
			return true;
		}
		if (water) {
			startSub(Items.WATER_BUCKET, () -> new WaterTask(pilot));
		}
		return water;
	}

	/** What it is going to make of the things it has just taken out of a chest. */
	private Map<Item, Integer> finishing;
	private int finishes;
	private static final int MAX_FINISHES = 12;

	/**
	 * Rock for the polished blocks and planks came out of the chests together. It went off to place the planks, and the rock was in the
	 * way and went back into the chest, for every stack of planks. So all that can be made gets made first. Returns true while it is busy.
	 */
	private boolean finish() {
		if (!bag.settled()) {
			return true;
		}
		boolean table = table();
		// Every kind begun takes one more slot, and with a full bag nothing can be made, and what lies around is not picked up.
		boolean enough = ++finishes > MAX_FINISHES || free() <= TIGHT;
		for (Map.Entry<Item, Integer> entry : enough ? Set.<Map.Entry<Item, Integer>>of() : finishing.entrySet()) {
			int have = bag.count(s -> s.is(entry.getKey()));
			for (int more = entry.getValue() - have; more > 0; more /= 2) {
				Supply.Plan here = plan(Map.of(entry.getKey(), have + more), packed(), table, 0);
				if (here.missing.isEmpty() && here.take.isEmpty() && here.gather.isEmpty() && !here.make.isEmpty() && smelting(here).isEmpty() && inHand(here.make.getFirst())) {
					return make(here, here, 0);
				}
			}
		}
		finishing = null;
		return false;
	}

	private static final int BUCKETS = 8;
	private int bucketTrips;
	private int springTrip = -1;

	private static final int TIGHT = 2;

	/** A crafting table of its own that stands somewhere around the site, too far away to be used from here. */
	private BlockPos ownTable() {
		BlockPos own = terrain.placed.stream().filter(p -> terrain.loaded(p) && close(p) && terrain.state(p).is(Blocks.CRAFTING_TABLE) && !pilot.site.test(p) && !pilot.unusable.contains(p))
				.min(Comparator.comparingDouble(p -> p.distSqr(terrain.feet()))).orElse(null);
		return own != null && wide && own.distSqr(terrain.feet()) > square(FAR_TABLE) && atShelves() && newTable() ? null : own;
	}

	/** An old one below the site was 75 blocks from the chests, and it went there and back for everything it made. A new one costs a log. */
	private static final int FAR_TABLE = 32;
	private static final int TABLE_LOOK = 40;
	private int tableLook = -TABLE_LOOK;
	private boolean newTable;

	private boolean atShelves() {
		return project.chests.keySet().stream().anyMatch(p -> p.distSqr(terrain.feet()) <= square(12));
	}

	/** Whether there is wood for one that the build can spare. */
	private boolean newTable() {
		if (age - tableLook >= TABLE_LOOK) {
			tableLook = age;
			needed(Items.AIR);
			newTable = supply.plan(Map.of(Items.CRAFTING_TABLE, 1), bag.counts(), shelves(), reserve(), false, 0).missing.isEmpty();
		}
		return newTable;
	}

	private boolean tableHere() {
		return bag.count(s -> s.is(Items.CRAFTING_TABLE)) > 0
				|| Station.nearest(terrain, p -> Terrain.id(terrain.state(p)).equals("crafting_table") && !pilot.site.test(p) && !pilot.unusable.contains(p)) != null;
	}

	private boolean inHand(Supply.Batch batch) {
		return batch.options().stream().filter(java.util.Objects::nonNull).distinct().allMatch(o -> bag.count(s -> s.is(o) && Bag.material(s))
				>= batch.times() * batch.options().stream().filter(p -> p == o).count());
	}

	/** The first of the things to make for a plan. */
	private boolean make(Supply.Plan steps, Supply.Plan first, int depth) {
		Supply.Batch batch = steps.make.getFirst();
		BlockPos table = batch.recipe().needsTable() && !tableHere() ? ownTable() : null;
		if (table != null && !table.equals(headed)) {
			headed = table;
			visiting = true;
			startSub(null, () -> new WalkTask(pilot, table, 6));
			return true;
		}
		headed = null;
		if (table != null) {
			// It has been there, and that was no use.
			pilot.unusable.add(table);
			return true;
		}
		if (depth == 0 && (batch.recipe().needsTable() || batch.recipe().kind() != Recipes.Kind.CRAFT) && farFromHome() && !triedHome) {
			// Tables and furnaces would stay behind down in the mine.
			triedHome = true;
			startSub(null, () -> new WalkTask(pilot, home(), 8));
			return true;
		}
		if (batch.recipe().kind() == Recipes.Kind.SIFT) {
			startSub(batch.recipe().result(), () -> new StripTask(pilot, together(batch, steps)));
			return true;
		}
		if (batch.recipe().kind() == Recipes.Kind.SOAK) {
			soak(batch, steps);
			return true;
		}
		if (batch.recipe().kind() == Recipes.Kind.STRIP) {
			if (bag.count(Bag::strips) == 0) {
				Item axe = axe();
				if (!fetch(Map.of(axe, 1 + bag.counts().getOrDefault(axe, 0)), depth + 1)) {
					supply.giveUpMaking(batch.recipe().result(), "I have no axe to strip logs with and cannot make one");
				}
				return true;
			}
			startSub(batch.recipe().result(), () -> new StripTask(pilot, together(batch, steps)));
			return true;
		}
		startSub(batch.recipe().result(), () -> batch.recipe().kind() == Recipes.Kind.SMELT
				? new SmeltTask(pilot, together(batch, steps), steps::keep, depth == 0 && stage == Stage.BUILD && hasty() && !patient ? 0 : smelting(first).getOrDefault(batch.recipe().result(), batch.times()), patience(depth))
				: new CraftTask(pilot, together(batch, steps)));
		if (batch.recipe().kind() == Recipes.Kind.SMELT) {
			// Out of date until it has counted again.
			smelts.clear();
			waitedLong |= depth == 0;
		}
		return true;
	}

	private final Set<BlockPos> waters = new HashSet<>();

	/** Concrete needs a pond, and that may be some way off. */
	private void soak(Supply.Batch batch, Supply.Plan steps) {
		if (WaterTask.find(pilot, Set.of()) == null) {
			BlockPos feet = terrain.feet();
			BlockPos water = abroad == null || !abroad.ready() ? null : abroad.water(feet, waters);
			if (water == null) {
				supply.giveUpMaking(batch.recipe().result(), "there is no water near here to harden the powder in");
				return;
			}
			waters.add(water);
			Pilot.debug("to the water at " + water.toShortString() + " for concrete");
			startSub(null, () -> WalkTask.over(pilot, water, 24));
			return;
		}
		startSub(batch.recipe().result(), () -> new SoakTask(pilot, together(batch, steps)));
	}

	/** A plan lists the stone for the next bricks and the stone for later ones apart. It all goes into the furnaces or onto the table at once, or it would make four at a time. */
	private Supply.Batch together(Supply.Batch batch, Supply.Plan steps) {
		int all = steps.make.stream().filter(b -> b.recipe() == batch.recipe() && b.options().equals(batch.options())).mapToInt(Supply.Batch::times).sum();
		int there = batch.options().stream().filter(java.util.Objects::nonNull).distinct()
				.mapToInt(o -> bag.count(s -> s.is(o)) / (int) batch.options().stream().filter(p -> p == o).count()).min().orElse(0);
		return new Supply.Batch(batch.recipe(), batch.options(), Math.max(batch.times(), Math.min(all, there)));
	}

	/** Pieces of rock that are worth a trip into the mine while there is still something to build with. */
	private static final int WORTH = 64;

	/** The way down into the mine and back takes minutes, so it brings along what the rest of the build takes too, as far as there is room. */
	private int load(Item item, int count) {
		if (!buried.contains(Rules.name(item))) {
			return count;
		}
		int size = item.getDefaultMaxStackSize();
		int more = working && item == pitItem ? Math.min(pitGoal - bag.count(s -> s.is(item)), bag.room(item) - size)
				: Math.min(Math.min(raw.getOrDefault(item, 0), TRIP), bag.room(item) - KEEP_FREE * size);
		if (more > count) {
			Pilot.debug("on this trip " + more + " " + Rules.name(item) + " instead of " + count);
		}
		return Math.max(count, more);
	}

	private static final int TRIP = 2048;
	/** Slots for what comes up on the way and what is made of the load. */
	private static final int KEEP_FREE = 3;
	/** What has to be dug or mined for everything that is left. */
	private final Map<Item, Integer> raw = new HashMap<>();

	/** Stone pickaxes to take along for a long dig, as there is no wood for new ones down there. */
	private int spares(Item item, int count) {
		boolean ore = Supply.ORES.containsKey(Rules.name(item));
		boolean hidden = supply.hidden.contains(item);
		if (!ore && !rock(item) && !hidden || count < (ore ? 8 : 64) && !buried.contains(Rules.name(item)) && !hidden) {
			return 0;
		}
		// Several blocks of stone go for every ore, and some for the way down. The old way there is not free of rock everywhere either.
		int digs = (ore ? count * 8 : count) + (pits.containsKey(item) ? 100 : 200);
		return Math.clamp((digs - bag.pickaxeUses() + 130) / 131, 0, MAX_SPARES);
	}

	/** Plans for as much of a list as there is room for. */
	private Supply.Plan plan(Map<Item, Integer> asked, Map<Item, Integer> chests, boolean table, int depth) {
		needed(Items.AIR);
		Map<Item, Integer> reserve = reserve();
		if (depth > 0 && !sparing) {
			// For a tool, what can be dug up again may be used.
			reserve.keySet().removeIf(supply::diggable);
		}
		Map<Item, Integer> bagged = bag.counts();
		int furnaces = SmeltTask.available(pilot);
		Supply.Plan steps = depth > 0 ? supply.plan(asked, bagged, chests, reserve, table, furnaces) : thrifty(asked, chests, reserve, table, furnaces, false);
		if (depth > 0 && !sparing && !steps.missing.isEmpty()) {
			steps = supply.plan(asked, bagged, chests, Map.of(), table, furnaces);
		}
		Map<Item, Integer> part = asked;
		int free = Math.max(1, free() - (wide && depth == 0 ? 1 : 0));
		while ((wide ? fresh(steps.take, bagged) : stacks(steps.take)) + stacks(steps.gather) > free) {
			part = half(part, bagged);
			if (part == null) {
				break;
			}
			Pilot.debug("too much for " + free + " free slots, so first " + describe(part));
			Supply.Plan smaller = depth > 0 ? supply.plan(part, bagged, chests, reserve, table, furnaces) : thrifty(part, chests, reserve, table, furnaces, false);
			if (smaller.done()) {
				break;
			}
			steps = smaller;
		}
		return steps;
	}

	/** Empty slots it takes for so many more of each, when what is begun gets filled up first. */
	private static int fresh(Map<Item, Integer> more, Map<Item, Integer> have) {
		Map<Item, Integer> all = new HashMap<>();
		more.forEach((item, count) -> all.put(item, count + have.getOrDefault(item, 0)));
		return newSlots(all, have);
	}

	private static int stacks(Map<Item, Integer> items) {
		return items.entrySet().stream().mapToInt(e -> (e.getValue() + e.getKey().getDefaultMaxStackSize() - 1) / e.getKey().getDefaultMaxStackSize()).sum();
	}

	/** Asks for half as much, or for one thing less when there is only one of each. Null when it cannot be less. */
	private static Map<Item, Integer> half(Map<Item, Integer> asked, Map<Item, Integer> have) {
		Map<Item, Integer> part = new LinkedHashMap<>();
		asked.forEach((item, count) -> {
			int there = Math.min(count, have.getOrDefault(item, 0));
			if (count > there) {
				part.put(item, there + (count - there + 1) / 2);
			}
		});
		if (part.isEmpty() || part.equals(asked) && part.size() == 1) {
			return null;
		}
		if (part.equals(asked)) {
			part.remove(List.copyOf(part.keySet()).getLast());
		}
		return part;
	}

	/** Dug with a pickaxe, so underground is as good a place for it as any. */
	private static boolean rock(Item item) {
		List<String> blocks = Supply.DIGS.get(Rules.name(item));
		return blocks != null && Block.byItem(Rules.item(blocks.getFirst())).defaultBlockState().requiresCorrectToolForDrops();
	}

	/** Nothing of the build stands between here and the outside, in one direction at least. The foot of a column in a shaft is a trap. */
	private boolean outwards(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos next = pos.relative(side);
			while (pilot.site.test(next) && !plan.wantsBlock(next)) {
				next = next.relative(side);
			}
			if (!pilot.site.test(next)) {
				return true;
			}
		}
		return false;
	}

	/** Climbing columns it could not get onto. */
	private final Set<BlockPos> stranded = new HashSet<>();

	/** Before a trip: down through its own climbing column, if there is one close by. */
	private boolean comeDown() {
		if (!aloft()) {
			walkedDown = false;
			getDowns = 0;
			flown = false;
			return false;
		}
		if (flies() && !flown) {
			// If that does not get it down there, it goes the way it would go without an elytra.
			flown = true;
			BlockPos base = base();
			startSub(null, () -> new WalkTask(pilot, base, base.equals(home()) ? 8 : BESIDE));
			return true;
		}
		forgetGone();
		stranded.removeIf(p -> !terrain.placed.contains(p));
		// At the end it gets out of the finished build in any case.
		Predicate<BlockPos> way = stage == Stage.CLEANUP ? p -> true : this::outwards;
		BlockPos top = DownTask.find(terrain, stranded, way);
		if (top == null) {
			Pilot.debug("no column to go down from " + terrain.feet().toShortString() + ": " + DownTask.why(terrain, stranded, way));
			return stage != Stage.CLEANUP && getDown();
		}
		stranded.add(top);
		startSub(null, () -> new DownTask(pilot, top, stage == Stage.CLEANUP ? p -> !finished(p) && !BoxTask.box(terrain.state(p)) : this::leftover));
		return true;
	}

	/** From so close it opens a chest without another step. */
	private static final double BESIDE = 3.5;

	/** Where it flies down to: the chest that is closest to the foot of the build, as nearly every trip begins there. */
	private BlockPos base() {
		BlockPos home = home();
		return project.chests.keySet().stream().filter(p -> !project.shut.contains(p) && terrain.loaded(p) && !pilot.site.test(p) && flat(p, home) < square(FAR) && Math.abs(p.getY() - home.getY()) < ALOFT && terrain.airy(p.above()))
				.min(Comparator.comparingDouble(p -> p.distSqr(home))).orElse(home);
	}

	private static final int MAX_GET_DOWN = 3;

	private boolean walkedDown;
	/** How often in a row it had to break out to get down. */
	private int getDowns;

	/**
	 * Without a column: on foot, over the edge if need be. If that fails there are walls all around, too high to climb, and only a
	 * hole in one of them helps. Without this it stood up there and wrote off everything that lies in the chests below.
	 */
	private boolean getDown() {
		if (getDowns >= MAX_GET_DOWN) {
			return false;
		}
		if (walkedDown) {
			walkedDown = false;
			getDowns++;
			leave();
			return true;
		}
		walkedDown = true;
		startSub(null, () -> new WalkTask(pilot, home(), 8));
		return true;
	}

	/** Up on the build, from where the ground is out of sight. */
	private boolean aloft() {
		return terrain.feet().getY() - (sunken() ? rim - 1 : plan.corner.getY()) > ALOFT;
	}

	/** At the foot of the build when up on it, because there walking home would mean staying where it is. */
	private BlockPos home() {
		if (!aloft()) {
			return nearestCorner();
		}
		BlockPos feet = terrain.feet();
		int x = feet.getX() * 2 < plan.corner.getX() + plan.far().getX() ? plan.corner.getX() - 3 : plan.far().getX() + 3;
		int z = feet.getZ() * 2 < plan.corner.getZ() + plan.far().getZ() ? plan.corner.getZ() - 3 : plan.far().getZ() + 3;
		if (!terrain.loaded(new BlockPos(x, feet.getY(), z))) {
			return nearestCorner();
		}
		return new BlockPos(x, terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
	}

	/** So deep down or far off that what grows and lies around the site is out of sight. */
	private boolean farFromHome() {
		BlockPos feet = terrain.feet();
		BlockPos corner = nearestCorner();
		boolean far = aloft() || Math.abs(feet.getY() - corner.getY()) > 10 || Math.max(Math.abs(feet.getX() - corner.getX()), Math.abs(feet.getZ() - corner.getZ())) > 24;
		triedHome &= far;
		return far;
	}

	private boolean lacksMaterials() {
		needed(Items.AIR);
		Map<Item, Integer> packed = packed();
		return need.entrySet().stream().anyMatch(e -> e.getValue() > bag.count(s -> s.is(e.getKey())) + packed.getOrDefault(e.getKey(), 0));
	}

	/** Remembers where things are that it can see but not use. */
	private void note() {
		supply.notes.clear();
		String why = project.boxes() ? "I had no luck with opening it" : "/builder boxes is off";
		if (!boxes()) {
			project.crates.forEach((pos, contents) -> contents.keySet().forEach(item -> supply.notes.put(item, "there is " + Rules.name(item) + " in a shulker box in the chest at "
					+ pos.toShortString() + ", but " + why)));
		}
		for (ItemStack stack : terrain.player.getInventory().getNonEquipmentItems()) {
			boolean box = BoxTask.box(stack);
			if (!box || !boxes()) {
				Bag.contents(stack).forEach(s -> supply.notes.put(s.getItem(), "you carry " + Rules.name(s.getItem()) + (box ? " in a shulker box, but " + why : " in a bundle, but I do not unpack those")));
			}
			if (!stack.isEmpty() && Bag.personal(stack) && !stack.isDamageableItem() && !(box && boxes())) {
				supply.notes.put(stack.getItem(), "the " + Rules.name(stack.getItem()) + " you carry has a name or something in it, so I will not use it");
			}
		}
		stuckInChest.forEach(item -> supply.notes.put(item, bag.full() ? "there is " + Rules.name(item) + " in a chest, but my inventory is full"
				: "I could not take the " + Rules.name(item) + " out of the chest"));
	}

	private boolean table() {
		return tableHere() || ownTable() != null;
	}

	private int stored(Item item) {
		return project.chests.values().stream().filter(c -> c != null).mapToInt(c -> c.getOrDefault(item, 0)).sum();
	}

	private Task gatherTask(Item item, int count) {
		String name = Rules.name(item);
		if (distant(item)) {
			return new FarTask(pilot, abroad, name, count);
		}
		if (Supply.ORES.containsKey(name)) {
			return new MineTask(pilot, Supply.ORES.get(name), count, null);
		}
		if (Supply.DIGS.containsKey(name)) {
			return buried.contains(name) ? new MineTask(pilot, Supply.DIGS.get(name).getFirst(), count, name) : new DigTask(pilot, name, count);
		}
		if (Supply.SILK.containsKey(name) || Supply.sheared(name)) {
			return new DigTask(pilot, name, count);
		}
		return new WoodTask(pilot, name, count);
	}

	/** One in a chest that is good enough, or null. */
	private Item storedPickaxe(int level) {
		for (String kind : new String[] {"iron", "diamond", "copper", "stone", "netherite", "wooden", "golden"}) {
			Item tool = Rules.item(kind + "_pickaxe");
			if (Bag.pickaxeLevel(kind + "_pickaxe") >= level && stored(tool) > 0 && !stuckInChest.contains(tool)) {
				return tool;
			}
		}
		return null;
	}

	/** The pickaxe to get before digging for this, or null when the one at hand is good enough. */
	private Item toolFor(Item item) {
		String name = Rules.name(item);
		int level = switch (name) {
			case "diamond", "emerald", "redstone", "raw_gold" -> 2;
			case "raw_iron", "raw_copper", "lapis_lazuli" -> 1;
			case "cobblestone", "cobbled_deepslate", "coal", "quartz", "andesite", "diorite", "granite", "tuff", "calcite", "sandstone",
					"red_sandstone", "netherrack", "blackstone", "basalt", "end_stone" -> 0;
			// The way there leads through rock.
			default -> supply.hidden.contains(item) ? 0 : -1;
		};
		Abroad.Spot spot = distant(item) ? abroad.best(name, 64, terrain.feet()) : null;
		if (spot != null) {
			// Down to what grows in a cave it has to dig.
			level = Math.max(Sources.level(spot.source().block()), spot.source().surface() ? -1 : 0);
		}
		if (spot != null ? spot.source().tool().equals("shears") : Supply.sheared(name)) {
			return bag.count(Bag::cuts) > 0 ? null : Items.SHEARS;
		}		if (level < 0 || bag.pickaxeLevel() >= level) {
			return null;
		}
		// One from a chest is quicker than making one.
		Item stored = storedPickaxe(level);
		if (stored != null) {
			return stored;
		}
		// Lasts twice as long as a wooden one.
		if (level == 0 && bag.count(s -> s.is(net.minecraft.tags.ItemTags.STONE_TOOL_MATERIALS) && (needed(s.getItem()) == 0 || supply.diggable(s.getItem()))) >= 3) {
			return Items.STONE_PICKAXE;
		}
		return Rules.item(List.of("wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond_pickaxe").get(level));
	}

	/** Gets something to eat out of a chest while there is still time for the walk. */
	private boolean provide() {
		if (out()) {
			// It comes home for that.
			return false;
		}
		int level = terrain.player.getFoodData().getFoodLevel();
		if (!saidNoFood && (lookedInChests || project.chests.isEmpty()) && bag.meals(Bag::food) == 0 && meal() == null && terrain.level.getDifficulty() != net.minecraft.world.Difficulty.PEACEFUL) {
			// Said while there is still time. It used to speak up only when it was starving, hours into the build and far from home.
			saidNoFood = true;
			pilot.trouble("I have no food along, and there is none in the chests I know. A long build takes a stack or two. Without it I don't heal, and I make no long trips once I am hungry.");
		}
		// Wounds only heal from 18 up.
		if (level >= (terrain.player.getHealth() <= HURT ? 18 : HUNGRY) || bag.meals(Bag::food) > 0 || bag.full()) {
			return false;
		}
		for (Map<Item, Integer> contents : project.chests.values()) {
			for (Item item : contents == null ? Set.<Item>of() : contents.keySet()) {
				if (Bag.food(new ItemStack(item)) && !cannotGet.containsKey(item)) {
					if (comeDown()) {
						return true;
					}
					startSub(item, () -> ChestTask.take(pilot, project, Map.of(item, FOOD_LOAD)));
					return true;
				}
			}
		}
		if (level <= HUNGRY / 2 && !saidHungry && (lookedInChests || project.chests.isEmpty())) {
			saidHungry = true;
			pilot.trouble("I am hungry and have nothing to eat. Bring food, or put some in a chest I know.");
		}
		return false;
	}

	private boolean saidHungry;
	private boolean saidNoFood;

	/** Makes room when the bag is full: throws out common stone and dirt, or puts spare things in a chest. */
	private boolean tidy() {
		if (!bag.full()) {
			return false;
		}
		if (!foreseen) {
			supply.scan(terrain, bag, pilot.site);
			foresee();
		}
		// Towards the end it picks up what the build is made of, so throwing that out would go on for ever.
		boolean over = stage == Stage.CLEANUP || stage == Stage.LEAVE;
		// A few of something that is planned for may be the three pieces for the next pickaxe.
		if (bag.tossJunk(terrain.player.getYRot(), s -> held(s.getItem()) == 0 && !(over && part(s)) && !(s.getCount() < 16 && planned.containsKey(s.getItem())))) {
			return true;
		}
		// Not all the way up from the mine for that.
		return !(stocking() && leg == Leg.TRIP) && store();
	}

	private boolean store() {
		if (!project.chests.isEmpty() && bag.count(this::useless) > 0 && !storeFailed) {
			if (comeDown()) {
				return true;
			}
			int there = bag.count(this::useless);
			startSub(null, () -> ChestTask.store(pilot, project, this::uselessSlots));
			storeFailed = there == lastSpare;
			lastSpare = there;
			return true;
		}
		return false;
	}

	private boolean storeFailed;
	private int lastSpare;
	/** Free slots to work with, once it has to make room by force. */
	private static final int ELBOW_ROOM = 8;
	private static final int TIDY_SUM = 3;
	private static final int MAX_FLINGS = 60;
	private static final String FULL = "nventory is full";
	/** What it did not go for because it had no slot for it. */
	private final Set<Item> noRoom = new HashSet<>();
	/** Tried everything, so what the bag has no room for is left for later. */
	private boolean crammed;
	private boolean chestsFull;
	private boolean storing;
	private boolean saidStoring;
	private boolean saidFull;
	private int flings;

	private boolean useless(ItemStack stack) {
		return needed(stack.getItem()) == 0 && !planned.containsKey(stack.getItem()) && !Bag.personal(stack) && !stack.isDamageableItem() && !Bag.food(stack)
				&& !Bag.scaffold(stack) && !stack.is(Items.BUCKET) && !(BoxTask.box(stack) && project.boxes());
	}

	private boolean wanted(ItemStack stack) {
		return needed(stack.getItem()) > 0 || planned.containsKey(stack.getItem()) || stack.is(Items.BUCKET) || BoxTask.box(stack) && project.boxes();
	}

	private Set<Integer> uselessSlots() {
		Set<Integer> slots = new java.util.TreeSet<>();
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (!stack.isEmpty() && useless(stack)) {
				slots.add(i);
			}
		}
		return slots;
	}

	/** What can go into a chest for now: what is of no use, spare tools, food and climbing blocks, and then what there is most of. */
	private Set<Integer> spareSlots() {
		Set<Integer> spare = uselessSlots();
		spare.addAll(bag.surplus(this::wanted));
		Map<Item, Deque<Integer>> rest = new HashMap<>();
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			if (!stack.isEmpty() && !spare.contains(i) && wanted(stack) && Bag.material(stack) && !stack.isDamageableItem() && !BoxTask.box(stack)) {
				rest.computeIfAbsent(stack.getItem(), item -> new ArrayDeque<>()).add(i);
			}
		}
		if (wide && free() + spare.size() < ELBOW_ROOM) {
			spare.addAll(notNow());
		}
		while (free() + spare.size() < ELBOW_ROOM) {
			Deque<Integer> most = rest.values().stream().max(Comparator.comparingInt(Deque::size)).orElse(null);
			if (most == null || most.size() < 2) {
				break;
			}
			spare.add(most.removeLast());
		}
		return spare;
	}

	/** With a full bag nothing can be made or fetched. So more has to go than what is of no use. Returns true while it is busy. */
	private boolean relieve() {
		if (!bag.full() && !(squeeze && free() < ELBOW_ROOM)) {
			crammed = false;
			squeeze = false;
			return false;
		}
		if (crammed) {
			return false;
		}
		if (!foreseen) {
			supply.scan(terrain, bag, pilot.site);
			foresee();
		}
		if (!project.chests.isEmpty() && !chestsFull && !spareSlots().isEmpty()) {
			if (comeDown()) {
				return true;
			}
			if (!saidStoring) {
				saidStoring = true;
				pilot.say("My bag is full, so I put spare tools, food and blocks into the chests I may use.");
			}
			squeeze = false;
			startSub(null, () -> ChestTask.store(pilot, project, this::spareSlots));
			storing = true;
			return true;
		}
		squeeze = false;
		if (!bag.full()) {
			return false;
		}
		if (++flings <= MAX_FLINGS && bag.tossPlenty(terrain.player.getYRot(), s -> true)) {
			return true;
		}
		crammed = true;
		Pilot.debug("no way to make room, with " + bag.slots());
		return false;
	}

	/** Says it once and plainly, instead of naming one thing after the other that it has no room for. */
	private void sayFull() {
		if (saidFull) {
			return;
		}
		saidFull = true;
		int own = bag.ownSlots();
		pilot.trouble("My bag is full" + (project.chests.isEmpty() ? ", and I know no chest to put things in" : ", and there is no room for it in the chests I may use")
				+ ". Empty it, or show me a chest with room: /builder chest add." + (own > 6 ? " " + own + " slots hold things with a name, an enchantment or something in them, which I leave alone." : "")
				+ " Until then I do what I can without.");
	}

	// ---- Smaller jobs

	private void startSub(Item item, java.util.function.Supplier<Task> factory) {
		Predicate<BlockPos> bounds = terrain.bounds;
		Predicate<BlockPos> wet = terrain.wetBreakable;
		var cost = terrain.placeCost;
		restore = () -> {
			buildPolicy();
			terrain.bounds = bounds;
			terrain.wetBreakable = wet;
			terrain.wade = false;
			terrain.placeCost = cost;
		};
		// Away from the site the usual care applies: natural blocks only, and never the build itself.
		// Its own climbing blocks may go, and new ones may be put up, or it could not get down from a tall build.
		// So may what gets dug out anyway. From a cave under the site it dug a stair beside it before.
		terrain.forbidden = p -> pilot.site.test(p) && !terrain.placed.contains(p) && !digSet.contains(p);
		terrain.noClimbing = p -> plan.wantsBlock(p) && !inPit(p) || narrow(p);
		terrain.extraBreakable = p -> false;
		terrain.wetBreakable = p -> false;
		terrain.maxDrop = Terrain.SAFE_DROP;
		walker.cancel();
		walker.limit = null;
		// On the site it keeps a list of its own of what may come out when.
		walker.far = pilot.far.on() ? pilot.far : null;
		subItem = item;
		subBefore = item == null ? 0 : bag.count(s -> s.is(item));
		subPacked = item == null ? 0 : bag.packed().getOrDefault(item, 0);
		sub = factory.get();
		String problem = sub.check();
		if (problem != null) {
			endSub(problem);
		}
	}

	private void runSub() {
		if (toPit && bag.pickaxeLevel() < 0) {
			// By hand, every block of deepslate on the way takes a quarter of a minute.
			pits.put(pitItem, pitAt);
			endSub("My last pickaxe is used up on the way down");
			return;
		}
		sub.tick();
		if (sub != null && sub.result() != null) {
			endSub(sub.result());
		}
	}

	private void endSub(String result) {
		if (sub instanceof RepairTask && result.startsWith("Done")) {
			mends = 0;
			// What it had written off for the worn elytra or pickaxe is possible again.
			duds.keySet().removeIf(this::distant);
			complained.clear();
			fruitless = 0;
		}
		Pilot.debug("sub task: " + result);
		ended = result;
		Helper.part(pilot.mc, result.startsWith("Done") || subItem != null && bag.count(s -> s.is(subItem)) > subBefore, result);
		// A chest may give a whole box with it.
		int boxed = subItem != null && sub instanceof ChestTask ? Math.max(0, bag.packed().getOrDefault(subItem, 0) - subPacked) : 0;
		if (sub instanceof BoxTask) {
			boxTrouble = result.startsWith("Done") ? 0 : boxTrouble + 1;
			lostBox = result.startsWith(BoxTask.LOST) || lostBox && !result.startsWith("Done");
			if (boxTrouble == MAX_BOX_TROUBLE) {
				pilot.trouble("My shulker boxes are no use here, so I do without them for now: " + result);
			}
		} else if (subItem != null && bag.count(s -> s.is(subItem)) + boxed <= subBefore && !(sub instanceof SmeltTask oven && oven.lit())) {
			String name = Rules.name(subItem);
			boolean dug = sub instanceof DigTask;
			int failed = failures.merge(subItem, 1, Integer::sum);
			if (sub instanceof ChestTask && failed > (bag.full() ? 4 : 1)) {
				stuckInChest.add(subItem);
			}
			if (result.startsWith(DigTask.WORN) && ++wornOut <= 5) {
				Pilot.debug("a new pickaxe is needed first");
			} else if (result.contains(FULL) && !crammed && failed <= 3) {
				Pilot.debug("room has to be made first, with " + bag.slots());
			} else if (dug && (name.equals("cobblestone") || name.equals("cobbled_deepslate"))) {
				buried.add(name);
			} else if (sub instanceof MineTask && rock(subItem) && failed <= MAX_EMPTY && !result.contains(FULL)) {
				// There is rock everywhere down there. Without it most of a build would be written off for one bad tunnel.
				Pilot.debug("nothing on that trip, so once more from somewhere else");
			} else if (sub instanceof CraftTask || sub instanceof StripTask || sub instanceof SoakTask || sub instanceof SmeltTask) {
				if (failed > 1) {
					supply.giveUpMaking(subItem, "could not make " + name + " (" + result.replaceAll("\\.$", "") + ")");
				}
			} else if (result.startsWith(NO_MORE) && elsewhere(subItem)) {
				failures.remove(subItem);
			} else if (!(sub instanceof ChestTask)) {
				supply.giveUp(subItem, "could not get " + name + " (" + result.replaceAll("\\.$", "") + ")");
				if (sub instanceof WaterTask) {
					cannotGet.put(Items.WATER_BUCKET, "could not fill the bucket");
				}
			}
		} else if (subItem != null) {
			failures.remove(subItem);
			wornOut = 0;
			if (sub instanceof MineTask) {
				pits.put(subItem, terrain.feet());
			}
		}
		if (terrain.player.containerMenu != terrain.player.inventoryMenu) {
			terrain.player.closeContainer();
		}
		if (storing) {
			storing = false;
			chestsFull = free() < 3;
			squeezed = squeezedAt == placedCount ? Math.min(squeezed + 1, 5) : 0;
			squeezedAt = placedCount;
			Pilot.debug("made room: " + free() + " slots are free" + (squeezed > 0 ? ", for the " + (squeezed + 1) + ". time without placing anything" : ""));
			if (!chestsFull) {
				supply.retryFull();
				stuckInChest.clear();
				cannotGet.values().removeIf(why -> why.contains(FULL));
			}
		}
		cameDown = sub instanceof DownTask && result.startsWith("Done") && stage == Stage.BUILD;
		boolean way = sub instanceof WalkTask && !visiting && stage != Stage.CLEANUP;
		boolean lost = way && !result.startsWith("Done");
		if (way && !lost) {
			lostWays = 0;
		}
		visiting = false;
		atPit = toPit && result.startsWith("Done");
		toPit = false;
		sub = null;
		bag.bare = s -> false;
		bag.silky = s -> false;
		bag.sheared = s -> false;
		bag.lucky = s -> false;
		bag.lent = s -> false;
		terrain.abroad = false;
		walker.cancel();
		restore.run();
		if (lost && lostWays >= 2 && leaves < MAX_LEAVES && !outside(terrain.feet())) {
			// Shut in by what it has built itself, most likely.
			leaves++;
			lostWays = 0;
			leave();
			return;
		}
		if (lost && ++lostWays >= 3) {
			finish("I could not find a way back to the building site. Go there and type /builder start again.");
		}
	}

	private int wornOut;
	/** Trips for rock that bring nothing, one after the other, before it does without for now. */
	private static final int MAX_EMPTY = 2;
	/** Where it stopped tunnelling for something. */
	private final Map<Item, BlockPos> pits = new HashMap<>();
	private boolean visiting;
	/** On the way back to where it stopped digging, and there. */
	private boolean toPit;
	private boolean atPit;
	private Item pitItem;
	private BlockPos pitAt;
	/** How much of it there should be in the bag at the end. What came up on the way there made the load smaller and smaller. */
	private int pitGoal;
	private boolean working;

	private int lostWays;

	private List<BlockPos> closest(Collection<BlockPos> cells, int limit) {
		if (cells.size() <= limit && cells instanceof List<BlockPos> list && cells.size() < 2) {
			return list;
		}
		Vec3 at = terrain.player.position();
		return cells.stream().sorted(Comparator.comparingDouble(p -> p.distToCenterSqr(at))).limit(limit).toList();
	}

	// ---- The end

	/** An animal, villager or monster that keeps a block from being placed. */
	private String guest(BlockPos pos) {
		return terrain.level.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class, new net.minecraft.world.phys.AABB(pos), e -> e != terrain.player && e.isAlive())
				.stream().map(e -> net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().replace('_', ' ')).findFirst().orElse(null);
	}

	private void report() {
		List<String> lines = new ArrayList<>();
		Map<String, Integer> reasons = new LinkedHashMap<>();
		Map<Item, Integer> lacking = new LinkedHashMap<>();
		Map<String, Integer> impossible = new LinkedHashMap<>();
		int left = 0;
		int dried = 0;
		Map<String, BlockPos> examples = new HashMap<>();
		for (BlockPos pos : todoKey.keySet()) {
			left++;
			Rules.Cost cost = cost(plan.want(pos));
			if (plugs.contains(pos)) {
				reasons.merge(FLOODED, 1, Integer::sum);
				examples.putIfAbsent(FLOODED, pos);
				continue;
			}
			Step next = next(pos);
			Item item = item(next);
			if (dry && item == Items.WATER_BUCKET) {
				dried++;
			} else if (cost.impossible() != null) {
				impossible.merge(Terrain.id(plan.want(pos)) + " cannot be placed: " + cost.impossible(), 1, Integer::sum);
			} else if (item != null && bag.count(s -> s.is(item)) == 0) {
				BlockState have = terrain.state(pos);
				lacking.merge(item, next.kind == Kind.USE ? 1 : Rules.amount(plan.want(pos)) - (Rules.partial(have, plan.want(pos)) ? Rules.amount(have) : 0), Integer::sum);
			} else if (next.kind == Kind.USE && next.use.itemName() != null && bag.count(next.use.item()) == 0) {
				lacking.put(tool(next.use), 1);
			} else {
				String guest = guest(pos);
				String reason = guest != null ? "a " + guest + " is standing there" : hopeless.getOrDefault(pos, reason(pos, next));
				reasons.merge(reason, 1, Integer::sum);
				examples.putIfAbsent(reason, pos);
			}
		}
		if (left == 0 && digSet.isEmpty() && kept.isEmpty() && plugs.isEmpty() && unseen.isEmpty()) {
			lines.add("Done: all " + total + " blocks " + (details.isEmpty() ? "match the schematic." : "are in place."));
			if (plan.leftDry() > 0) {
				pilot.say("The water is yours to pour, in " + plan.leftDry() + " places.");
			}
		} else {
			long missing = digSet.stream().filter(plan::wantsBlock).count() + unseen.stream().filter(plan::wantsBlock).count()
					+ kept.stream().filter(plan::wantsBlock).count();
			for (BlockPos pos : todoKey.keySet()) {
				missing += plan.want(pos).isAir() ? 0 : Rules.hasPartner(plan.want(pos)) ? 2 : 1;
			}
			lines.add("Finished what I could: " + (total - Math.min(total, missing)) + " of " + total
					+ " blocks are in place.");
			if (!unseen.isEmpty()) {
				lines.add(unseen.size() + " positions are too far away to check from here. Go closer and type /builder start again.");
			}
			remember(lacking);
			lacking.forEach((item, count) -> lines.add("Still needs " + count + " " + Rules.name(item)
					+ (cannotGet.containsKey(item) ? ": " + cannotGet.get(item) : "") + "."));
			impossible.forEach((name, count) -> lines.add(name.startsWith("nether_portal") ? "Light the portal yourself, with flint and steel."
					: count + " " + name + "."));
			if (dried > 0) {
				lines.add(dried + " blocks are or hold water, which is impossible here: it dries up at once.");
			}
			reasons.forEach((reason, count) -> lines.add(count + " blocks not placed: " + reason + " (for example at " + examples.get(reason).toShortString() + ")."));
			if (!digSet.isEmpty()) {
				lines.add(digSet.size() + " blocks are in the way that I could not get to or dig out, such as at " + digSet.iterator().next().toShortString()
						+ ". I do not dig outside the bounds, so start me where I can walk to the site.");
			}
			if (!kept.isEmpty()) {
				lines.add(kept.size() + " chests or similar are in the way. I left them alone, such as at " + kept.iterator().next().toShortString() + ".");
			}
			if (!lacking.isEmpty()) {
				lines.add("Bring what is missing, or put it in a chest I know, and type /builder start again.");
			}
		}
		if (!hardened.isEmpty()) {
			lines.add(hardened.size() + " concrete powder turned into concrete, because water touches it.");
		}
		if (!drowned.isEmpty()) {
			lines.add(drowned.size() + " positions that should be air stay under water or lava, because it runs in from outside the bounds.");
		}
		if (trapped()) {
			lines.add("I ended up inside, and the build has no way out that I can use.");
		}
		details.forEach((name, count) -> lines.add(count + " " + name + ", which I could not set (for example at " + detailAt.get(name).toShortString() + ")."));
		List<BlockPos> ovens = terrain.placed.stream().filter(this::lostByHand).toList();
		if (!ovens.isEmpty()) {
			lines.add("I left " + (ovens.size() == 1 ? "a furnace standing at " : ovens.size() + " furnaces standing, such as at ") + ovens.getFirst().toShortString()
					+ ", because without a pickaxe it would be lost.");
		}
		List<BlockPos> standing = terrain.placed.stream().filter(p -> !ovens.contains(p) && !leftAlone.contains(p)).toList();
		if (!standing.isEmpty()) {
			lines.add(standing.size() + " climbing blocks are still standing, such as at " + standing.getFirst().toShortString() + ".");
		}
		lines.subList(1, lines.size()).forEach(pilot::trouble);
		if (!leftBelow.isEmpty()) {
			pilot.say("I left " + leftBelow.size() + " climbing blocks under the ground, such as at " + leftBelow.iterator().next().toShortString() + ".");
		}
		List<BlockPos> inside = leftAlone.stream().filter(p -> offSite(p) <= FAR_OFF).toList();
		if (!inside.isEmpty()) {
			pilot.say(inside.size() + " climbing blocks stay shut in by the build, such as at " + inside.getFirst().toShortString() + ", because I would have to break a wall to get at them.");
		}
		List<BlockPos> away = leftAlone.stream().filter(p -> offSite(p) > FAR_OFF).toList();
		if (!away.isEmpty()) {
			pilot.say(away.size() + " climbing blocks are still standing further off, such as at " + away.getFirst().toShortString() + ".");
		}
		finish(lines.getFirst());
	}

	private String reason(BlockPos pos, Step next) {
		BlockState want = plan.want(pos);
		String name = Terrain.id(want);
		if (Rules.moving(terrain.state(pos))) {
			return "a piston's arm is where " + name + " belongs";
		}
		if (bends(pos, next)) {
			return "this rail would bend the ones beside it. A few more plain rails to put at the ends of the tracks for a moment would help";
		}
		if (Rules.needsWater(want) && !wet(pos)) {
			return name + " would die without water beside it";
		}
		boolean falls = next.kind == Kind.PLACE && !next.job.bucket() && next.job.goal() != null && (!next.job.goal().canSurvive(terrain.level, pos)
				|| next.job.goal().getBlock() instanceof FallingBlock && FallingBlock.isFree(terrain.state(pos.below())));
		return falls ? "the game does not let " + name + " stay there with what is around it"
				: terrain.liquid(pos) ? "it is too far under water or lava for me to reach" : "I found no way to place it";
	}
}