package taskpilot;

import java.util.HashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Digs sand in a desert, patch by patch, and packs it into the shulker boxes the player carries, until there is enough or everything
 * is full. Which sand may go is up to Desert, and how it is dug and picked up in passing to Lanes. Without the digger, and
 * where nothing is wide enough for a lane, it goes the old way: block by block, and then it fetches every single one.
 */
final class SandTask extends Task {
	static final int ALL = Integer.MAX_VALUE;
	private static final BlockState SAND = Blocks.SAND.defaultBlockState();
	private static final ItemStack SAND_ITEM = new ItemStack(Items.SAND);
	private static final int RADIUS = 96;
	private static final int BOX_NEAR = 48;
	/** A patch with less than this isn't worth the way, and so little is left behind in one. */
	private static final int LEAST = 20;
	/** The same for digging in lanes. */
	private static final int LEAST_IN_LANES = 48;
	private static final int LEFT_OVER = 3;
	private static final int LOOKS = 3;
	/** With so few left in reach it walks on while the last ones go. */
	private static final int FEW = 8;
	/** How far below a block it may stand to dig it. */
	private static final int BELOW = 4;
	/** Around the player, for what has dropped. A patch is 32 wide. */
	private static final int AROUND = 45;
	private static final int HEIGHT = 12;
	/** After 6,000 ticks the game takes away what lies there. */
	private static final int LIES = 2400;
	/** With lag, what drops shows up so long after the block is gone. */
	private static final int SHOWS_UP = 25;
	/** Mostly it is there after this. */
	private static final int SHOWS_UP_SOON = 6;
	/** Nothing gained for so long, and it no longer counts on what lies ahead. */
	private static final int PATIENCE = 40;
	private static final int AGAIN = 3;
	/** So many places in a patch it can't get to, and it leaves the rest as well. */
	private static final int SHUT_OUT = 6;
	/** Without a block dug or anything picked up it tries another patch, and after a few of those it stops. */
	private static final int STUCK = 1200;
	private static final int STUCK_PATCHES = 3;
	private static final int STILL_LIMIT = 200;
	/** With lag, a shovel that changes slots can be gone for a moment. After so many ticks it is worn out. */
	private static final int SURELY = 40;
	private static final int THROW = 4;
	private static final int STACK = 64;
	/** A shovel this fast gets sand in a single tick. */
	private static final float INSTANT = 11;
	/** What the shelter takes for its lid and for getting up on blocks. */
	private static final int BLOCKS = 8;
	private static final Set<String> RUBBISH = Set.of("rotten_flesh", "stick", "bone", "cactus", "dead_bush", "sandstone");

	private enum Stage { START, CHOOSE, DIG, COLLECT, END }

	private final int wanted;
	private BlockPos start;
	private final Desert desert;
	private final Wave waves;
	private final Keepout keepout;
	private final Packer packer;
	/** What the player had with them. That is never thrown out. */
	private final Set<String> own = new HashSet<>();
	private Stage stage = Stage.START;
	private int ticks;
	private int startCount;
	/** Boxes in the bag when it last counted. */
	private int boxes;
	private int gained;
	private boolean packed;

	private final ArrayDeque<Desert.Square> next = new ArrayDeque<>();
	private final Set<Desert.Square> done = new HashSet<>();
	private boolean listed;
	/** How much it had when it last began to go through all patches. */
	private int before = -1;
	private Desert.Patch patch;
	private Lanes lanes;
	/** Nothing is left around here that is wide enough for a lane, so now it takes the rest one by one, and all that lies there. */
	private boolean crumbs;
	private int lastGain;
	/** How much more it could take when it began to pack. While a box is out, what fits in there is missing. */
	private int roomBefore;
	private final Set<BlockPos> givenUp = new HashSet<>();

	private BlockPos target;
	private PathSearch.Goal goal;
	private int again;
	private int tries;
	/** Off the ground it knows, so any way will do. */
	private boolean lost;
	private boolean anywhere;
	/** The one it digs with the attack key. */
	private BlockPos current;

	/** When something was last dug, when the first thing dropped since it last picked up, and when it last got anything done. */
	private int lastGone;
	/** When the last ones went. What came out of them may not show yet. */
	private final ArrayDeque<Integer> justGone = new ArrayDeque<>();
	private int firstDrop = -1;
	private int progress;
	private int stuckPatches;
	private int had;

	/** On the way to where a box can stand, and whether it has already looked for that. */
	private boolean seeking;
	private boolean sought;

	private int bare;
	private boolean saidBare;
	private boolean hadShovel;

	/** The digger, while it is out of use because nothing moved with it. */
	private Digger benched;
	private Vec3 stillAt = Vec3.ZERO;
	private int still;

	SandTask(Pilot pilot, int wanted) {
		super(pilot);
		this.wanted = wanted;
		this.start = terrain.player.blockPosition();
		this.desert = new Desert(terrain);
		this.waves = new Wave(terrain, walker);
		this.keepout = new Keepout(terrain);
		this.thorough = true;
		if (pilot.tricks.on(Tricks.Kind.MANY)) {
			terrain.digger = new Digger(terrain, bag);
			terrain.digger.steps = true;
		}
		terrain.forbidden = pos -> keeps(pos) || desert.holds(pos);
		terrain.bounds = pos -> anywhere || desert.walks(pos);
		terrain.wary = true;
		// Also keeps a worn shovel from being used up when there is no other.
		bag.fortuneFirst = true;
		bag.keeps = SandTask::sand;
		for (int i = 0; i < 36; i++) {
			own.add(Bag.id(terrain.player.getInventory().getItem(i)));
		}
		// Whole stacks of sand, as for clearing chunks.
		pilot.boxes.quick = true;
		this.packer = new Packer(pilot, this, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return pos.closerThan(terrain.player.blockPosition(), BOX_NEAR);
			}

			@Override
			public boolean free(BlockPos pos) {
				return desert.safe(pos) && (terrain.digger == null || !terrain.digger.pending(pos.below())) && (lanes == null || !lanes.goes(pos.below()));
			}

			@Override
			public float away() {
				return openSide();
			}
		}, SandTask::sand, "sand", 0);
	}

	private static boolean sand(ItemStack stack) {
		return stack.is(Items.SAND);
	}

	/** Where nothing burns, floats away or falls into a hole when it is thrown there. */
	private float openSide() {
		BlockPos feet = terrain.feet();
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (desert.clear(feet, side.getStepX(), side.getStepZ(), THROW)) {
				return side.toYRot();
			}
		}
		return terrain.player.getYRot();
	}

	@Override
	String check() {
		if (terrain.player.isPassenger()) {
			return "Get off what you are riding first.";
		}
		if (desert.around(start, start, RADIUS).isEmpty()) {
			return "I see no sand under the open sky around here. Start me in a desert.";
		}
		return null;
	}

	@Override
	String warning() {
		List<String> missing = new ArrayList<>();
		if (bag.bestTool(SAND) < 0) {
			missing.add("You have no shovel, or only worn ones. By hand it takes a lot longer.");
		}
		if (packer.space() == 0) {
			missing.add("You have no shulker box that is empty or has only sand in it, so I'll stop when your inventory is full.");
		}
		if (bag.count(Bag::scaffold) < BLOCKS) {
			missing.add("Without a few blocks of dirt or cobblestone I can't close a hole over my head when monsters come at night.");
		}
		if (bag.count(Bag::food) == 0) {
			missing.add("You have nothing to eat with you.");
		}
		return missing.isEmpty() ? null : String.join(" ", missing);
	}

	@Override
	String status() {
		return "Sand " + Math.max(0, gained()) + (wanted == ALL ? "" : "/" + wanted) + (packer.busy() ? ", packing a shulker box" : "");
	}

	/** Eats, heals and digs in at night. */
	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	boolean keeps(BlockPos pos) {
		return keepout.holdsUpLiquid(pos) || keepout.touchesBuilding(pos);
	}

	// ---- Counting ----

	private int inBoxes() {
		int inside = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			inside += Packer.box(stack) ? Packer.inside(stack, SandTask::sand) : 0;
		}
		return inside;
	}

	@Override
	Map<String, Object> resumes() {
		if (stage != Stage.CHOOSE && stage != Stage.DIG || packer.busy()) {
			return null;
		}
		return new HashMap<>(Map.of("job", "sand", "wanted", wanted, "gained", gained(), "own", new HashSet<>(own), "start", start, "givenUp", new HashSet<>(givenUp), "packed", packed));
	}

	@Override
	void takeOver(Map<String, Object> left) {
		gained = (Integer) left.get("gained");
		packed = (Boolean) left.get("packed");
		start = (BlockPos) left.get("start");
		own.clear();
		own.addAll(Task.<String>set(left, "own"));
		givenUp.addAll(Task.<BlockPos>set(left, "givenUp"));
	}

	private int gained() {
		// While a box stands somewhere, what is in it is missing.
		if (stage != Stage.START && !packer.busy()) {
			int all = bag.count(SandTask::sand) + inBoxes();
			int now = bag.count(Packer::box);
			if (now != boxes) {
				// One that lay there since last time, or one that got lost. What is in it wasn't dug just now.
				boxes = now;
				startCount = all - gained;
			}
			gained = all - startCount;
		}
		return gained;
	}

	/** How much more the player can take, in the bag and in the boxes. */
	private int room() {
		if (bag.full() && !bag.stacks(SAND_ITEM) && !packer.helps()) {
			// Full of other things. An empty box doesn't help when no sand gets into the bag.
			return 0;
		}
		int stacks = bag.freeSlots() + bag.stacks(SandTask::sand);
		return stacks * STACK - bag.count(SandTask::sand) + packer.space();
	}

	private String summary() {
		int boxes = bag.stacks(s -> Packer.box(s) && Packer.inside(s, SandTask::sand) > 0);
		return "Gathered " + Math.max(0, gained()) + " sand." + (packed ? " " + inBoxes() + " sand is in " + (boxes == 1 ? "one shulker box" : boxes + " shulker boxes") + " now." : "");
	}

	/** What it goes to pick up. With a full bag it would only stand on it. */
	private boolean fetches(ItemStack stack) {
		return (sand(stack) || Packer.box(stack)) && (!bag.full() || bag.stacks(stack));
	}

	private boolean rubbish(ItemStack stack) {
		String id = Bag.id(stack);
		return RUBBISH.contains(id) && !own.contains(id) && (!Bag.lastResort(stack) || bag.count(Bag::food) > 0);
	}

	// ---- Every tick ----

	@Override
	void tick() {
		ticks++;
		anywhere = lost || lanes != null && lanes.lost() || !desert.stands(terrain.feet());
		watchDigger();
		watchShovels();
		if (packer.busy()) {
			if (terrain.digger != null && lanes != null && packer.handsFree() && terrain.player.onGround()) {
				lanes.digOn(budget());
			}
			packer.tick();
			progress = ticks;
			if (!packer.busy() && stage != Stage.START) {
				// Something may lie there that there was no room for, or that had to go to get the box back in.
				walker.cancel();
				stage = Stage.COLLECT;
			}
			return;
		}
		if (gained() != had) {
			had = gained();
			lastGain = ticks;
			progress = ticks;
			stuckPatches = 0;
		}
		if (stage != Stage.START && ticks - progress > STUCK) {
			Pilot.debug("nothing done for " + STUCK + " ticks at " + terrain.feet() + ", " + stage);
			progress = ticks;
			leavePatch();
			if (++stuckPatches >= STUCK_PATCHES) {
				finish("I'm not getting any further here. " + summary() + " Try starting somewhere else.");
				return;
			}
		}
		switch (stage) {
			case START -> {
				// A box from last time is no sand of this time.
				if (!packer.recover()) {
					startCount = bag.count(SandTask::sand) + inBoxes() - gained;
					boxes = bag.count(Packer::box);
					stage = Stage.CHOOSE;
				}
			}
			case CHOOSE -> choose();
			case DIG -> {
				if (terrain.digger == null || lanes == null) {
					dig();
				} else {
					along();
				}
			}
			case COLLECT -> gather();
			case END -> end();
		}
	}

	/** The net below the digger, as for mining: after a while with nothing dug and no step taken it goes on with the attack key. */
	private void watchDigger() {
		int dug = terrain.digger == null ? 0 : terrain.digger.takeGone().size();
		for (int i = 0; i < dug; i++) {
			justGone.add(ticks);
		}
		while (!justGone.isEmpty() && ticks - justGone.peek() > SHOWS_UP) {
			justGone.poll();
		}
		boolean gone = dug > 0;
		if (gone) {
			lastGone = ticks;
			progress = ticks;
			stuckPatches = 0;
		}
		boolean stepped = terrain.player.position().distanceToSqr(stillAt) > 0.8;
		if (stepped) {
			stillAt = terrain.player.position();
		}
		if (stepped || gone || stage != Stage.DIG || packer.busy()) {
			still = 0;
			if (benched != null && stepped) {
				terrain.digger = benched;
				benched = null;
				current = null;
			}
		} else if (++still >= STILL_LIMIT && terrain.digger != null) {
			Pilot.debug("nothing has moved for " + still + " ticks at " + terrain.feet() + ", digging the old way");
			terrain.digger.stop();
			benched = terrain.digger;
			terrain.digger = null;
		}
	}

	private void watchShovels() {
		if (bag.bestTool(SAND) >= 0) {
			hadShovel = true;
			saidBare = false;
			bare = 0;
			return;
		}
		if (++bare > SURELY && hadShovel && !saidBare) {
			saidBare = true;
			pilot.say("The last shovel is about to break, so I put it away and go on by hand. That is a lot slower.");
		}
		// By hand means with nothing in it that sand would wear out.
		if (stage == Stage.DIG && !packer.busy() && terrain.player.getInventory().getSelectedItem().isDamageableItem()) {
			bag.putAway();
		}
	}

	/** What was out of reach from where it stood last time may not be any more. */
	private void beginCollecting() {
		walker.cancel();
		lost = false;
		retrySkippedItems();
		sought = false;
		stage = Stage.COLLECT;
	}

	private void leavePatch() {
		if (patch != null) {
			done.add(patch.square());
		}
		patch = null;
		lanes = null;
		walker.haste = false;
		givenUp.clear();
		target = null;
		current = null;
		beginCollecting();
	}

	// ---- Where ----

	/** The bag is full, or there is enough. */
	private boolean over() {
		return gained() >= wanted || room() <= 0;
	}

	private void choose() {
		if (over()) {
			stage = Stage.END;
			return;
		}
		if (!listed) {
			listed = true;
			next.clear();
			desert.around(terrain.player.blockPosition(), start, RADIUS).stream().filter(square -> !done.contains(square)).forEach(next::add);
		}
		for (int i = 0; i < LOOKS && !next.isEmpty(); i++) {
			Desert.Patch found = desert.look(next.poll());
			lanes = terrain.digger == null || crumbs ? null : Lanes.plan(pilot, desert, found, bag.toolSpeed(SAND) >= INSTANT);
			int sand = lanes == null ? desert.due(found, givenUp::contains).size() : lanes.total();
			if (sand >= (lanes == null ? LEAST : LEAST_IN_LANES)) {
				Pilot.debug("patch " + found.square() + " with " + sand + (lanes == null ? " to begin with" : ""));
				patch = found;
				listed = false;
				stage = Stage.DIG;
				return;
			}
			lanes = null;
			done.add(found.square());
		}
		if (!next.isEmpty()) {
			return;
		}
		listed = false;
		if (gained() > before && !done.isEmpty()) {
			// The slopes that were left between the patches can go now.
			before = gained();
			done.clear();
			return;
		}
		if (!crumbs && terrain.digger != null) {
			Pilot.debug("no more lanes around here");
			crumbs = true;
			before = gained();
			done.clear();
			return;
		}
		finish("No more sand around here that I can dig safely. " + summary());
	}

	// ---- Digging ----

	/** How many more blocks it may dig, with everything that is on its way already taken off. */
	private int budget() {
		int room = packer.busy() ? roomBefore : room();
		int ahead = ticks - lastGain > PATIENCE && !packer.busy() ? 0 : lanes.ahead();
		int soon = (int) justGone.stream().filter(at -> ticks - at <= SHOWS_UP_SOON).count();
		return Math.min(room, wanted - Math.max(0, gained())) - ahead - soon - lanes.underWay();
	}

	/** Along the lanes, and packs whenever there is not a single slot left. */
	private void along() {
		if (over()) {
			walker.cancel();
			walker.haste = false;
			stage = Stage.END;
			return;
		}
		if (seeks()) {
			return;
		}
		if (lies(Packer::box, AROUND)) {
			walker.cancel();
			stage = Stage.COLLECT;
			return;
		}
		if (bag.full()) {
			if (bag.throwOut(this::rubbish, openSide()) || packer.ready() && pack(1)) {
				return;
			}
			if (packer.helps()) {
				// The place was not right for a box, or the last one is only just back.
				lanes.digOn(budget());
				return;
			}
		}
		if (!lanes.tick(budget())) {
			leavePatch();
		}
	}

	private boolean waiting() {
		return terrain.digger != null && terrain.digger.waiting();
	}

	private void dig() {
		List<BlockPos> due = desert.due(patch, givenUp::contains);
		int lying = lying(SandTask::sand, AROUND, HEIGHT);
		firstDrop = lying == 0 ? -1 : firstDrop < 0 ? ticks : firstDrop;
		int left = Math.min(room(), wanted - Math.max(0, gained())) - lying;
		// Counts what is on its way already, so that it doesn't dig more than it can take.
		int coming = justGone.size() + (terrain.digger == null ? 0 : (int) due.stream().filter(terrain.digger::asked).count());
		int more = left - coming;
		if (left > 0 && more <= 0) {
			return;
		}
		if (more <= 0 || due.size() <= LEFT_OVER || givenUp.size() >= SHUT_OUT || firstDrop >= 0 && ticks - firstDrop > LIES) {
			if (due.size() <= LEFT_OVER || givenUp.size() >= SHUT_OUT) {
				leavePatch();
			} else {
				beginCollecting();
			}
			return;
		}
		List<BlockPos> near = List.of();
		if (terrain.digger != null) {
			near = waves.inReach(due, Map.of());
			near.removeIf(terrain.digger::asked);
			if (near.size() >= more) {
				// Enough from here. The one it has begun comes first: it starts all over when it isn't asked for in every tick.
				near.sort(Comparator.comparing(pos -> !terrain.digger.busyWith(pos)));
				terrain.digger.want(near.subList(0, more));
				walker.cancel();
				return;
			}
			terrain.digger.want(near);
		} else if (!walker.active() && digOne(due)) {
			return;
		}
		if (walker.active()) {
			walk();
			return;
		}
		if (near.size() > FEW) {
			return;
		}
		List<BlockPos> close = near;
		BlockPos far = nearest(due.stream().filter(pos -> !close.contains(pos) && (terrain.digger == null || !terrain.digger.pending(pos))).toList());
		if (far != null) {
			go(far, due);
		}
	}

	/** With the attack key. Returns false when there is nothing to dig from here. */
	private boolean digOne(List<BlockPos> due) {
		if (current != null && (!due.contains(current) || terrain.underfoot(current))) {
			if (!due.contains(current)) {
				lastGone = ticks;
				justGone.add(ticks);
			}
			current = null;
		}
		if (current == null) {
			current = nearest(due.stream().filter(pos -> !terrain.underfoot(pos) && terrain.aimAt(pos, null) != null).toList());
		}
		if (current == null) {
			return false;
		}
		if (hands.dig(current) == Hands.Result.FAILED) {
			givenUp.add(current);
			current = null;
		}
		return true;
	}

	private void go(BlockPos pos, List<BlockPos> due) {
		again = pos.equals(target) ? again + 1 : 0;
		target = pos;
		if (again > AGAIN) {
			Pilot.debug("can't get at the sand at " + pos);
			givenUp.add(pos);
			return;
		}
		BlockPos spot = terrain.digger == null ? null : waves.spot(pos, due, pos.getY() - BELOW, desert::stands);
		goal = spot == null ? PathSearch.see(terrain, pos, null, true) : PathSearch.at(spot);
		tries = 0;
		lost = false;
		walker.start(goal, false, null);
	}

	/** Over the open ground first, then with a block or two to climb on, and at last any way there is. */
	private void walk() {
		if (terrain.digger != null && terrain.digger.holds()) {
			return;
		}
		if (walker.tick() != Hands.Result.FAILED) {
			lost = lost && walker.active();
			return;
		}
		if (++tries > 2) {
			lost = false;
			givenUp.add(target);
			return;
		}
		lost = tries == 2;
		anywhere = anywhere || lost;
		walker.start(goal, true, Bag::scaffold);
	}

	// ---- Picking up and packing ----

	/** Not in the air or in water. */
	private boolean grounded() {
		return terrain.player.onGround() && Terrain.ground(terrain.state(terrain.feet().below()));
	}

	/** Room for a box within reach that can be seen from here. */
	private boolean boxFits() {
		BlockPos feet = terrain.feet();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-2, -1, -2), feet.offset(2, 1, 2))) {
			if (desert.safe(pos) && terrain.state(pos).isAir() && terrain.state(pos.above()).isAir() && !terrain.player.getBoundingBox().intersects(new AABB(pos))
					&& terrain.aimAt(pos.below(), Direction.UP) != null) {
				return true;
			}
		}
		return false;
	}

	private boolean openGround(BlockPos feet) {
		return desert.stands(feet) && Direction.Plane.HORIZONTAL.stream().anyMatch(side -> desert.safe(feet.relative(side)) && terrain.supports(feet.relative(side).below()));
	}

	/** Still walking to where a box can stand. */
	private boolean seeks() {
		if (seeking && (!walker.active() || walker.tick() == Hands.Result.FAILED)) {
			seeking = false;
			walker.cancel();
		}
		return seeking;
	}

	private boolean pack(int worth) {
		if (!grounded()) {
			return false;
		}
		if (!sought && packer.ready() && bag.stacks(SandTask::sand) >= worth && !boxFits()) {
			sought = true;
			seeking = true;
			walker.start(PathSearch.within(this::openGround, terrain.feet()), false, null);
			return true;
		}
		roomBefore = room();
		if (!packer.due(worth)) {
			return false;
		}
		sought = false;
		walker.cancel();
		packed = true;
		return true;
	}

	private void gather() {
		if (seeks()) {
			return;
		}
		if (terrain.digger != null && !crumbs) {
			// Only its own boxes. The sand comes along by itself.
			if (!collect(Packer::box, AROUND, HEIGHT)) {
				stage = over() ? Stage.END : patch == null ? Stage.CHOOSE : Stage.DIG;
			}
			return;
		}
		if (bag.full() && bag.throwOut(this::rubbish, openSide())) {
			return;
		}
		if (bag.full() && pack(1)) {
			return;
		}
		if (collect(this::fetches, AROUND, HEIGHT) || waiting() || ticks - lastGone < SHOWS_UP) {
			return;
		}
		if (bag.full() && packer.helps()) {
			// The place wasn't right for a box, or the last one is only just back.
			return;
		}
		firstDrop = -1;
		stage = over() ? Stage.END : patch == null ? Stage.CHOOSE : Stage.DIG;
	}

	private void end() {
		if (seeks()) {
			return;
		}
		if (packer.recover() || bag.full() && pack(1) || !terrain.player.onGround()) {
			return;
		}
		boolean boxesFull = packer.active() && packer.space() == 0;
		finish((gained() >= wanted ? "Done. " : "Done: your inventory is full" + (boxesFull ? ", and so are the shulker boxes. " : ". ")) + summary());
	}
}
