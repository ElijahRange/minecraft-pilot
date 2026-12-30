package taskpilot;

import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * Digs to all calcite in the loaded chunks, nearest first, and packs it into the shulker boxes the player carries. For ice
 * caves, where a quarter of the rock is calcite, for Stony Peaks and for geodes, whose amethyst it leaves alone.
 */
final class CalciteTask extends Task {
	private static final ItemStack CALCITE = new ItemStack(Blocks.CALCITE);
	/** One piece takes a few ticks to dig, so none is worth a long way. */
	private static final int COLLECT = 8;
	private static final int COLLECT_HEIGHT = 4;
	/** What fell further, down a cliff or from the roof of a cave, waits until there is so much of it, or until the end. */
	private static final int WORTH_A_WAY = 32;
	private static final int FAR = 20;
	private static final int FAR_HEIGHT = 16;
	private static final int SWEEP_LIMIT = 300;
	private static final int SWEEP_AGAIN = 2400;
	/** So far down it jumps for that, as long as falling does no harm. */
	private static final int JUMP = 16;
	/** How often it looks again for a box that did not come back, and how long it waits in between. */
	private static final int RESCUES = 4;
	private static final int RESCUE_WAIT = 40;
	/** So many slots it tries to free by throwing out stone. */
	private static final int ROOM = 3;
	/** Stacks that are worth putting a box down for at the end of the job. */
	private static final int WORTH_IT_LAST = 2;
	private static final int BOX_NEAR = 24;
	/** Time to come down before it packs. */
	private static final int LAND = 5;
	private static final int LOOK_OPEN = 6;
	/** How far something let go on ice can slide. */
	private static final int SLIDES = 4;
	private static final int STILL_LIMIT = 200;
	private static final int BUSY_LIMIT = 2400;
	/** Ticks of work without a single piece. */
	private static final int NOTHING_LIMIT = 6000;
	/** So long it tries to throw things out, then it goes on without. */
	private static final int TOSS_LIMIT = 100;
	/** How often in a row it looks further away when there is no way to any it knows. */
	private static final int FURTHER = 6;

	private final int wanted;
	private final OreHunt hunt;
	private final Packer packer;
	/** Kinds of things the player had with them. Those stay. */
	private final Set<String> own = new HashSet<>();
	private boolean begun;
	private int brought;
	private int gained;
	/** The most boxes it has had at once. */
	private int boxes;
	private boolean packed;
	private int settle;
	private int busy;
	private int further;
	private int most;
	private int nothing;
	private int rescues;
	private int waited;
	private int tossing;
	private int clock;
	private boolean sweeping;
	private int sweepAt;
	/** What it had when the last sweep was over, and when it last got something in this one. */
	private int sweptWith = -1;
	private int sweptAt;
	/** Which way it throws things out when no side is open. */
	private Direction away = Direction.NORTH;
	/** The digger, while it is out of use because nothing moved with it. */
	private Digger benched;
	private Vec3 stillAt = Vec3.ZERO;
	private int still;
	private int slowest;

	/** wanted: Integer.MAX_VALUE to go on until everything is full. */
	CalciteTask(Pilot pilot, int wanted) {
		super(pilot);
		this.wanted = wanted;
		this.hunt = new OreHunt(pilot, OreScan.CALCITE);
		for (int i = 0; i < 36; i++) {
			own.add(Bag.id(terrain.player.getInventory().getItem(i)));
		}
		walker.digAhead = true;
		if (pilot.tricks.on(Tricks.Kind.MANY)) {
			terrain.digger = new Digger(terrain, bag);
			terrain.digger.ahead = true;
		}
		Keepout keepout = new Keepout(terrain);
		terrain.forbidden = pos -> keepout.holdsUpLiquid(pos) || keepout.touchesBuilding(pos) || holdsIcicle(pos);
		terrain.wary = true;
		terrain.icy = true;
		bag.keeps = CalciteTask::calcite;
		this.packer = new Packer(pilot, this, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return pos.closerThan(terrain.player.blockPosition(), BOX_NEAR);
			}

			@Override
			public boolean free(BlockPos pos) {
				return !terrain.forbidden.test(pos) && !terrain.besideLava(pos) && !terrain.risky(pos) && stays(pos);
			}

			@Override
			public float away() {
				return openSide();
			}

			@Override
			public boolean digs() {
				return true;
			}
		}, CalciteTask::calcite, OreScan.CALCITE, 0);
	}

	private static boolean calcite(ItemStack stack) {
		return stack.is(CALCITE.getItem());
	}

	/** Picked up by the way: what monsters leave, and the ice around the calcite when the pickaxe has Silk Touch. One stick can take the last slot. */
	private boolean litter(ItemStack stack) {
		return found(stack) && !Bag.treasure(stack) && !Bag.food(stack) && !stack.isDamageableItem();
	}

	/** Goes too when nothing else makes room. */
	private boolean ordinary(ItemStack stack) {
		return found(stack) && (Bag.ordinary(stack) || stack.isDamageableItem() && !stack.isEnchanted());
	}

	private boolean found(ItemStack stack) {
		return !own.contains(Bag.id(stack)) && !calcite(stack) && !Packer.box(stack) && !Bag.scaffold(stack) && !Bag.loose(stack);
	}

	/** Without what it hangs from it comes down, and that can kill. */
	private boolean holdsIcicle(BlockPos pos) {
		return terrain.state(pos.below()).is(Blocks.ICICLE);
	}

	/** A box that is mined on ice slides away, so nothing it could fall down or burn in may be near. */
	private boolean stays(BlockPos box) {
		if (terrain.state(box.below()).getBlock().getFriction() < 0.9f) {
			return true;
		}
		for (BlockPos pos : BlockPos.betweenClosed(box.offset(-SLIDES, 0, -SLIDES), box.offset(SLIDES, 0, SLIDES))) {
			if (terrain.lava(pos) || terrain.passable(pos) && !terrain.groundWithin(pos, Terrain.SAFE_DROP)) {
				return false;
			}
		}
		return true;
	}

	private float openSide() {
		BlockPos feet = terrain.feet();
		Direction best = away;
		int farthest = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int open = 0;
			while (open < LOOK_OPEN && terrain.passable(feet.relative(side, open + 1)) && terrain.passable(feet.relative(side, open + 1).above())) {
				open++;
			}
			if (open > farthest) {
				farthest = open;
				best = side;
			}
		}
		away = best;
		return best.toYRot();
	}

	// ---- What it has ----

	private int inBoxes() {
		int inside = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			inside += Packer.box(stack) ? Packer.inside(stack, CalciteTask::calcite) : 0;
		}
		return inside;
	}

	private int total() {
		return bag.count(CalciteTask::calcite) + inBoxes();
	}

	@Override
	Map<String, Object> resumes() {
		if (!begun || packer.busy() || hunt.busy() || settle > 0) {
			return null;
		}
		return new HashMap<>(Map.of("job", "calcite", "wanted", wanted, "gained", gained(), "own", new HashSet<>(own), "packed", packed));
	}

	@Override
	void takeOver(Map<String, Object> left) {
		gained = (Integer) left.get("gained");
		packed = (Boolean) left.get("packed");
		own.clear();
		own.addAll(Task.<String>set(left, "own"));
	}

	private int gained() {
		// While a box stands somewhere, what is in it is missing.
		if (begun && !packer.busy()) {
			int now = bag.count(Packer::box);
			if (now > boxes) {
				// One that lay there since last time. What is in it wasn't dug just now.
				boxes = now;
				brought = total() - gained;
			}
			gained = Math.max(0, total() - brought);
		}
		return gained;
	}

	private int left() {
		return Math.max(1, wanted - gained());
	}

	private boolean endless() {
		return wanted == Integer.MAX_VALUE;
	}

	private boolean fits() {
		return !bag.full() || bag.stacks(CALCITE);
	}

	// ---- Start ----

	@Override
	String check() {
		if (bag.count(s -> Bag.id(s).endsWith("_pickaxe")) == 0) {
			return "You need a pickaxe in your inventory.";
		}
		if (bag.count(Bag::usablePickaxe) == 0) {
			return "Your pickaxe is about to break. Bring another one.";
		}
		if (terrain.player.isPassenger()) {
			return "Get off what you are riding first.";
		}
		return null;
	}

	@Override
	String warning() {
		int boxed = packer.space();
		int room = boxed + bag.freeSlots() * CALCITE.getMaxStackSize();
		String text = endless() ? String.format("I'll go on until everything is full. There is room for about %,d calcite, %,d of that in your shulker boxes.", room, boxed)
				: room < wanted ? String.format("There is only room for about %,d calcite, %,d of that in your shulker boxes.", room, boxed) : null;
		if (bag.pickaxeUses() < Math.min(room, wanted)) {
			text = (text == null ? "" : text + " ") + "Your pickaxes may not last that long.";
		}
		return text;
	}

	/** After hours there may be nobody around, so it heals and digs in, and leaves the world at the end. */
	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	String status() {
		return "Calcite " + gained() + (endless() ? "" : "/" + wanted) + " (y " + terrain.player.getBlockY() + hunt.status().replace(", xray", "") + ")"
				+ (packer.busy() ? ", packing a shulker box" : "");
	}

	// ---- Work ----

	@Override
	void tick() {
		watchDigger();
		hunt.watch();
		if (packer.busy()) {
			packer.tick();
			return;
		}
		if (!begun) {
			// A box from last time is no calcite of this time.
			if (packer.recover()) {
				return;
			}
			brought = total() - gained;
			boxes = bag.count(Packer::box);
			begun = true;
		}
		if (rescue()) {
			return;
		}
		clock++;
		nothing = gained() > most ? 0 : nothing + 1;
		most = Math.max(most, gained());
		if (hunt.busy()) {
			if (worn() || crammed()) {
				hunt.leave();
				settle = LAND;
			} else if (hunt.tick(left())) {
				return;
			}
		}
		if (settle > 0) {
			settle--;
			return;
		}
		if (nothing > NOTHING_LIMIT) {
			over("I haven't got any more for a while, so I stop here. Got " + gained() + " calcite.");
			return;
		}
		if (hunt.waitForDrops()) {
			hunt.prepare(left());
			return;
		}
		// Without a free slot nothing that lies there can come along.
		if (bag.full() && makeRoom()) {
			return;
		}
		if (!sweeping && collect(this::fetches, COLLECT, COLLECT_HEIGHT) || sweep(Math.min(WORTH_A_WAY, left()))) {
			return;
		}
		hunt.checkDrops();
		if (makeRoom()) {
			return;
		}
		if (gained() >= wanted) {
			over("Done: got " + gained() + " calcite.");
		} else if (worn()) {
			if (sweep(1)) {
				return;
			}
			over("Your pickaxes are used up. Got " + gained() + " calcite.");
		} else if (!fits() && !packer.helps()) {
			over("Inventory is full" + (packer.stuffed() ? ", and so are the shulker boxes" : "") + ". Got " + gained() + " calcite.");
		} else {
			next();
		}
	}

	/** What it dug out of a roof lies below, and there may be nothing but holes around it. */
	@Override
	protected Predicate<ItemStack> bridge() {
		return sweeping || packer.busy() || packer.lost() != null ? Bag::scaffold : null;
	}

	private void jumps(boolean on) {
		terrain.soft = on && pilot.tricks.on(Tricks.Kind.FALL);
		terrain.maxDrop = terrain.soft ? JUMP : Terrain.SAFE_DROP;
	}

	/** A box can hold hours of work, so nothing else goes on until it has really tried. Returns true while it is busy. */
	private boolean rescue() {
		if (packer.lost() == null) {
			rescues = 0;
			waited = 0;
			return false;
		}
		if (rescues >= RESCUES) {
			return false;
		}
		if (waited == 0) {
			Pilot.debug("looking for the box again, " + rescues);
			retrySkippedItems();
			jumps(true);
		}
		if (packer.recover()) {
			jumps(false);
			return true;
		}
		waited++;
		if (!collect(Packer::box, FAR, FAR_HEIGHT) && waited > RESCUE_WAIT) {
			waited = 0;
			rescues++;
			jumps(false);
		}
		return true;
	}

	/** Goes for what lies further away. Returns true while it is busy with that. */
	private boolean sweep(int worth) {
		if (!sweeping) {
			if (gained() == sweptWith || worth > 1 && clock < sweepAt || lying(this::fetches, FAR, FAR_HEIGHT) < worth && lying(Packer::box, FAR, FAR_HEIGHT) == 0) {
				return false;
			}
			Pilot.debug("sweeping up " + lying(this::fetches, FAR, FAR_HEIGHT) + " calcite around " + terrain.feet());
			sweeping = true;
			jumps(true);
			sweptWith = gained();
			sweptAt = clock;
		}
		if (gained() > sweptWith) {
			sweptWith = gained();
			sweptAt = clock;
		}
		if (clock - sweptAt <= SWEEP_LIMIT && collect(this::fetches, FAR, FAR_HEIGHT)) {
			return true;
		}
		sweeping = false;
		jumps(false);
		sweepAt = clock - sweptAt > SWEEP_LIMIT ? clock + SWEEP_AGAIN : 0;
		return false;
	}

	private boolean fetches(ItemStack stack) {
		return (calcite(stack) || Packer.box(stack)) && (!bag.full() || bag.stacks(stack));
	}

	private boolean worn() {
		return bag.pickaxeUses() == 0;
	}

	/** Nothing fits any more, and that won't get better, or it is worth stopping to make room. */
	private boolean crammed() {
		return !fits() && (!packer.helps() || packer.ready());
	}

	/** Throws out spare stone or packs the calcite. Returns true while it is busy. */
	private boolean makeRoom() {
		if (bag.freeSlots() > Packer.LOW) {
			tossing = 0;
			return false;
		}
		if (!terrain.player.onGround()) {
			return false;
		}
		float away = openSide();
		if (tossing < TOSS_LIMIT && (bag.throwOut(this::litter, away) || bag.makeRoom(away, ROOM) || !fits() && !packer.helps() && bag.throwOut(this::ordinary, away))) {
			tossing++;
			walker.cancel();
			return true;
		}
		return pack(packer.due());
	}

	private boolean pack(boolean due) {
		if (due) {
			walker.cancel();
			packed = true;
		}
		return due;
	}

	private void next() {
		switch (hunt.next(left())) {
			case BUSY -> {
				if (++busy > BUSY_LIMIT) {
					over("I can't work out a way to the next calcite. Got " + gained() + " calcite.");
				}
			}
			case FOUND -> {
				busy = 0;
				further = 0;
				walker.cancel();
			}
			case NONE -> {
				if ((++further > FURTHER || !hunt.further()) && !sweep(1)) {
					over(hunt.known() == 0 ? "There is " + (gained() == 0 ? "no" : "no more") + " calcite in the land around here. Got " + gained() + "."
							: "There is no safe way to any more calcite around here. Got " + gained() + ".");
				}
			}
		}
	}

	/** Packs the rest when that is worth it, and is done. Called again until it is. */
	private void over(String why) {
		if (terrain.player.onGround() && pack(packer.due(packed ? 1 : WORTH_IT_LAST))) {
			return;
		}
		BlockPos lost = packer.lost();
		finish(why + (packed ? " " + inBoxes() + " calcite are in your shulker boxes." : "")
				+ (lost == null ? "" : " One of your shulker boxes is missing. It should be near " + lost.toShortString() + "."));
	}

	/**
	 * The net below the digger, as in MineTask: after a while with nothing dug and no step taken it goes on the old way, one
	 * block at a time with the attack key, until something moves again.
	 */
	private void watchDigger() {
		Set<BlockPos> gone = terrain.digger == null ? Set.of() : terrain.digger.takeGone();
		hunt.dug(gone);
		boolean stepped = (terrain.player.onGround() || terrain.player.isInWater()) && terrain.player.position().distanceToSqr(stillAt) > 0.8;
		if (stepped) {
			stillAt = terrain.player.position();
		}
		if (stepped || !gone.isEmpty()) {
			still = 0;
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
		if (++still >= STILL_LIMIT + slowest && terrain.digger != null) {
			Pilot.debug("nothing has moved for " + still + " ticks at " + terrain.feet() + ", " + status() + ", digging the old way");
			terrain.digger.stop();
			benched = terrain.digger;
			terrain.digger = null;
		}
	}
}
