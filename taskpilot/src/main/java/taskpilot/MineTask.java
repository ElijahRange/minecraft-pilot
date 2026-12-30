package taskpilot;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Digs a staircase to a good height for the ore, then tunnels. Normally it only goes for ore that is in view, the same as
 * a player would. With xray it digs straight to ore anywhere in the loaded chunks, and tunnels only when it knows of none.
 */
final class MineTask extends Task {
	static final String NETHERITE = "netherite";
	/** Ore name to a good height, in the overworld for all but netherite. Diamond and redstone stay just above the common lava level. */
	static final Map<String, Integer> HEIGHTS = Map.of("coal", 45, "copper", 48, "iron", 16, "lapis", 0, "gold", -16,
			"redstone", -53, "diamond", -53, "emerald", 100, "quartz", 15, NETHERITE, 15);
	private static final int VIEW = 14;
	private static final int TUNNEL_LENGTH = 48;
	private static final int TUNNEL_GAP = 4;
	private static final int STEP = 4;
	/** With the digger, which works ahead of the player and would have nothing to do at the end of each short way. */
	private static final int LONG_STEP = 8;
	/** Ore around the one it mines that the digger takes along. */
	private static final int AROUND = 2;
	private static final int STILL_LIMIT = 200;
	private static final int DETOUR = 6;
	private static final int MAX_DETOURS = 6;
	/** Far enough for what falls out of the roof of a cave. */
	private static final int XRAY_COLLECT = 9;
	/** Time to come down before it unpacks a shulker box. */
	private static final int LAND = 5;
	/** How far away its own shulker box can be for it to go back for it. */
	private static final int BOX_NEAR = 16;
	private static final int LOOK_OPEN = 6;
	private static final int DROPS_LAND = 10;
	/** With lag the last drop, or the ore itself when the server puts it back, shows up later than that. */
	private static final int LAST_DROPS = 40;
	/** Shut in on all sides, it tries again this much higher up. */
	private static final int RISE = 7;
	private static final int MAX_RISES = 3;
	private static final BlockState DEBRIS = Blocks.ANCIENT_DEBRIS.defaultBlockState();
	/** With lag, a pickaxe that changes slots can be gone for a moment. After so many ticks it is worn out. */
	private static final int SURELY = 40;

	private final String ore;
	private final int wanted;
	private final Set<BlockPos> ignored = new HashSet<>();
	private final Integer height;
	private Direction heading;
	private Direction shift;
	private BlockPos target;
	private int mined;
	private int tunnelled;
	private int failures;
	/** Segments left to tunnel before going back to the ore's height, so it does not return to the same dead end. */
	private int detour;
	private int detours;
	/** Where it has already been, so that walking to and fro in a dead end does not count as getting on. */
	private final Set<BlockPos> been = new HashSet<>();
	private int rises;
	/** Where the ore was that it has counted. */
	private final Set<BlockPos> dug = new HashSet<>();
	private int settle;
	private int scanDelay;
	private boolean targetInReach;
	/** Finds and digs to hidden ore. Null when only going for ore in view. */
	private OreHunt hunt;
	private final Packer packer;
	private boolean saidNone;
	/** Ore the digger was told to take besides the target. Each counts once it is gone. */
	private final Set<BlockPos> besides = new HashSet<>();
	/** The digger, while it is out of use because nothing moved with it. */
	private Digger benched;
	private Vec3 stillAt = Vec3.ZERO;
	private int still;
	private int slowest;
	private final boolean nether;
	/** In the Nether, how much rubble to keep when making room. */
	private final Map<String, Integer> ownRubble;
	private Float throwTo;
	/** Debris the player brought along. */
	private final int brought;
	/** Ticks without a pickaxe for debris. Dug with any other it is gone for nothing. */
	private int without;
	/** In the Nether, for the way back to the portal. */
	private PortalMemory memory;

	MineTask(Pilot pilot, String ore, int wanted) {
		this(pilot, ore, wanted, false);
	}

	MineTask(Pilot pilot, String ore, int wanted, boolean xray) {
		super(pilot);
		this.ore = ore;
		this.wanted = wanted;
		this.heading = terrain.player.getDirection();
		this.shift = heading.getClockWise();
		this.height = netherite() || terrain.level.dimension() == Level.OVERWORLD ? HEIGHTS.get(ore) : null;
		this.nether = terrain.nether();
		this.ownRubble = nether ? bag.ownRubble() : null;
		this.brought = bag.count(s -> OreScan.matches(Bag.id(s), NETHERITE));
		this.hunt = xray ? new OreHunt(pilot, ore) : null;
		walker.digAhead = xray;
		if (pilot.tricks.on(Tricks.Kind.MANY)) {
			terrain.digger = new Digger(terrain, bag);
			terrain.digger.ahead = true;
		}
		Keepout keepout = new Keepout(terrain);
		// Digging to ore anywhere can lead right past someone's base, so xray also keeps a block away from buildings.
		// In the Nether tunnels are dug by players more often than not, and piglins don't forgive anybody who digs up gold.
		terrain.forbidden = nether ? pos -> keepout.holdsUpLiquid(pos) || keepout.touchesBuilding(pos) || (isOre(terrain.state(pos)) ? terrain.fallsInLava(pos.below())
				: terrain.state(pos).is(BlockTags.GUARDED_BY_PIGLINS)) : xray ? pos -> keepout.holdsUpLiquid(pos) || keepout.touchesBuilding(pos) : keepout::holdsUpLiquid;
		terrain.wary = true;
		bag.fortuneFirst = true;
		this.packer = new Packer(pilot, this, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return pos.closerThan(terrain.player.blockPosition(), BOX_NEAR);
			}

			@Override
			public boolean free(BlockPos pos) {
				// What falls into lava when the box is picked up again is gone, with everything in it.
				return !terrain.forbidden.test(pos) && !terrain.besideLava(pos);
			}

			@Override
			public float away() {
				return openSide();
			}
		}, true);
	}

	/** Back down the tunnel, because that is where it isn't going next. */
	private float openSide() {
		BlockPos feet = terrain.feet();
		Direction best = heading.getOpposite();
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
		return best.toYRot();
	}

	private boolean netherite() {
		return ore.equals(NETHERITE);
	}

	/** What to call it in messages. */
	private String name() {
		return netherite() ? "ancient debris" : ore + " ore";
	}

	private boolean isOre(BlockState state) {
		return OreScan.matches(Terrain.id(state), ore);
	}

	private static boolean drop(ItemStack stack) {
		String id = Bag.id(stack);
		return id.startsWith("raw_") || Set.of("coal", "diamond", "emerald", "redstone", "lapis_lazuli", "quartz", "gold_nugget", "ancient_debris").contains(id)
				|| id.endsWith("_ore");
	}

	/** Not in the Nether, where only this version knows the way back to the portal. */
	@Override
	Map<String, Object> resumes() {
		if (nether || packer.busy() || target != null || settle > 0 || hunt != null && hunt.busy()) {
			return null;
		}
		return new HashMap<>(Map.of("job", "mine", "ore", ore, "wanted", wanted, "gained", mined, "xray", hunt != null, "heading", heading, "ignored", new HashSet<>(ignored), "been", new HashSet<>(been)));
	}

	@Override
	void takeOver(Map<String, Object> left) {
		mined = (Integer) left.get("gained");
		heading = (Direction) left.get("heading");
		shift = heading.getClockWise();
		ignored.addAll(Task.<BlockPos>set(left, "ignored"));
		been.addAll(Task.<BlockPos>set(left, "been"));
	}

	@Override
	String check() {
		if (bag.count(s -> Bag.id(s).endsWith("_pickaxe")) == 0) {
			return "You need a pickaxe in your inventory.";
		}
		if (terrain.player.isPassenger()) {
			return "Get off what you are riding first.";
		}
		if (netherite() && !nether) {
			return "Netherite comes from ancient debris, which is only in the Nether. Go there first.";
		}
		if (nether && terrain.player.getY() >= terrain.level.dimensionType().minY() + terrain.level.dimensionType().logicalHeight()) {
			return "You are on the roof of the Nether, and there is no way down through the bedrock. Go below it first.";
		}
		if (netherite() && !bag.canHarvest(DEBRIS)) {
			return "You need a diamond or netherite pickaxe for ancient debris, one that isn't about to break.";
		}
		return null;
	}

	@Override
	String warning() {
		return !nether || Guard.wearsGold(terrain.player) ? null : "Piglins attack you when you aren't wearing any gold armour. One piece is enough.";
	}

	@Override
	String status() {
		return "Mining " + ore + " " + mined + "/" + wanted + " (y " + terrain.player.getBlockY() + (hunt == null ? "" : hunt.status()) + ")" + (packer.busy() ? ", packing a shulker box" : "");
	}

	/**
	 * The net below the digger, as in ChunkTask: after a while with nothing dug and no step taken it goes on the old way, one
	 * block at a time with the attack key, until something moves again.
	 */
	private void watchDigger() {
		Set<BlockPos> gone = terrain.digger == null ? Set.of() : terrain.digger.takeGone();
		if (hunt != null) {
			hunt.dug(gone);
		}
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

	private boolean many() {
		return terrain.digger != null;
	}

	/** Leaves a trail for /pilot portal. */
	private void remember() {
		if (memory == null) {
			memory = PortalMemory.of(Minecraft.getInstance());
			memory.begin(terrain.level, terrain.feet());
			pilot.say(memory.gate == null ? "I see no portal around here. /pilot portal brings you back to where you are now, and looks for one there."
					: "/pilot portal brings you back to the portal at " + memory.gate.toShortString() + ".");
		} else if (terrain.player.onGround()) {
			memory.walked(terrain.level, terrain.feet());
		}
	}

	@Override
	void stopped() {
		if (memory != null) {
			memory.save();
		}
	}

	@Override
	void tick() {
		if (nether) {
			remember();
		}
		watchDigger();
		countBesides();
		if (packer.busy()) {
			mined += hunt == null ? 0 : hunt.watch();
			packer.tick();
			return;
		}
		without = netherite() && !bag.canHarvest(DEBRIS) ? without + 1 : 0;
		if (clearRubble()) {
			return;
		}
		if (hunt != null && hunting()) {
			return;
		}
		if (target != null && without > SURELY && isOre(terrain.state(target))) {
			target = null;
			walker.cancel();
			settle = LAST_DROPS;
		}
		if (target != null) {
			if (without == 0 || !isOre(terrain.state(target))) {
				mineTarget();
			}
			return;
		}
		if (settle > 0) {
			settle--;
			return;
		}
		if (hunt != null && hunt.waitForDrops()) {
			hunt.prepare(wanted - mined);
			return;
		}
		// Without a free slot nothing that lies there can come along.
		if (bag.full() && makeRoom()) {
			return;
		}
		if (collect(s -> (drop(s) || Packer.box(s)) && (!bag.full() || bag.stacks(s)), hunt != null ? XRAY_COLLECT : terrain.farHand() ? 7 : 6)) {
			return;
		}
		if (hunt != null) {
			checkVein();
		} else {
			int counted = dug.size();
			dug.removeIf(pos -> isOre(terrain.state(pos)));
			mined -= counted - dug.size();
			if (netherite() && !packer.active()) {
				// Every block drops one. What fell into lava or a hole doesn't count.
				mined = Math.min(mined, Math.max(0, bag.count(s -> OreScan.matches(Bag.id(s), NETHERITE)) - brought));
			}
		}
		if (makeRoom()) {
			return;
		}
		if (mined >= wanted) {
			finish("Done: mined " + mined + " " + name() + ".");
			return;
		}
		String problem = problem();
		if (problem != null) {
			finish(problem);
			return;
		}
		if (without > 0) {
			return;
		}
		if (hunt != null) {
			if (nextVein()) {
				return;
			}
		} else if (--scanDelay <= 0) {
			scanDelay = 8;
			target = visibleOre();
			if (target != null) {
				if (!bag.canHarvest(terrain.state(target))) {
					finish("Found " + name() + ", but you need a better pickaxe for it.");
					return;
				}
				targetInReach = false;
				walker.cancel();
				return;
			}
		}
		if (walker.active()) {
			switch (walker.tick()) {
				case DONE -> arrived();
				case FAILED -> turn();
				default -> { }
			}
			return;
		}
		advance();
	}

	/** With shulker boxes along, throws out spare stone or packs the ore. Returns true while it is busy. */
	private boolean makeRoom() {
		// In the Nether clearRubble does it, which keeps what the player brought.
		if ((!nether && packer.active() && bag.tossJunk(openSide())) || packer.due()) {
			walker.cancel();
			return true;
		}
		return false;
	}

	/** No slot is free and that won't get better, or it is worth stopping to make room. */
	private boolean cramped() {
		return packed() && (!packer.helps() || packer.ready());
	}

	/** Full, and not of rubble that can go. */
	private boolean packed() {
		return bag.full() && (!nether || bag.spareRubble(ownRubble).isEmpty());
	}

	private String problem() {
		if (packed() && !packer.helps()) {
			return "Inventory is full" + (packer.active() && bag.count(Packer::usable) == 0 ? ", and so are the shulker boxes" : "") + ". Mined " + mined + " " + name() + ".";
		}
		if (bag.pickaxeUses() == 0 || without > SURELY) {
			return "Your pickaxe is about to break. Mined " + mined + " " + name() + ".";
		}
		return null;
	}

	/** The Nether fills up the inventory with netherrack long before it gives any ore worth having. Throws it back down the tunnel. */
	private boolean clearRubble() {
		if (!nether || !terrain.player.onGround() || (throwTo == null && !bag.full())) {
			return false;
		}
		if (throwTo == null) {
			throwTo = openSide();
		}
		if (bag.full() && bag.throwOut(bag.spareRubble(ownRubble), throwTo)) {
			return true;
		}
		throwTo = null;
		return false;
	}

	/** Keeps count, and works on the vein it is going for. Returns false when there is none right now. */
	private boolean hunting() {
		mined += hunt.watch();
		if (hunt.busy()) {
			if (mined >= wanted || cramped() || problem() != null) {
				hunt.leave();
				settle = cramped() ? LAND : settle;
			} else if (without > 0) {
				return true;
			} else if (hunt.tick(wanted - mined)) {
				return true;
			}
		}
		return false;
	}

	/** Once the drops of a vein are in, finds out whether the ore was real. */
	private void checkVein() {
		mined -= hunt.checkDrops();
		if (hunt.fooled()) {
			pilot.say("This server sends fake ore: " + hunt.fooledBy() + " veins I dug to were not there. Going back to normal mining.");
			hunt = null;
		}
	}

	/** Returns false when it knows of no ore to dig to, so tunnelling has to turn some up. */
	private boolean nextVein() {
		switch (hunt.next(wanted - mined)) {
			case BUSY -> {
				return true;
			}
			case FOUND -> {
				walker.cancel();
				saidNone = false;
				if (!bag.canHarvest(hunt.sample())) {
					finish("Found " + name() + ", but you need a better pickaxe for it.");
				}
				return true;
			}
			default -> {
				if (!saidNone) {
					saidNone = true;
					pilot.say("No " + name() + " that I can get to safely in the loaded chunks. Tunnelling until some turns up.");
				}
				return false;
			}
		}
	}

	private void mineTarget() {
		if (!isOre(terrain.state(target))) {
			mined++;
			dug.add(target.immutable());
			detours = 0;
			target = null;
			walker.cancel();
			settle = mined >= wanted ? LAST_DROPS : DROPS_LAND;
			scanDelay = 0;
			return;
		}
		if (!targetInReach) {
			// Digging this out from on top of it would be a long way down, or into lava.
			boolean overDrop = nether && terrain.underfoot(target) && !terrain.groundWithin(target, Terrain.SAFE_DROP);
			if (!walker.active()) {
				boolean far = terrain.farHand() && landsHere(target);
				if (!overDrop && PathSearch.canReach(terrain, target, far)) {
					targetInReach = true;
				} else if (!approach(target, overDrop ? PathSearch.see(terrain, target, null, true) : PathSearch.reach(terrain, List.of(target), far), true, Bag::scaffold)) {
					skipTarget();
				}
				return;
			}
			if (walker.tick() == Hands.Result.FAILED) {
				skipTarget();
			}
			return;
		}
		if (hands.dig(target) == Hands.Result.FAILED) {
			skipTarget();
		} else if (many()) {
			takeAlong();
		}
	}

	/** What drops from it comes down about as high as the player stands. Over a hole it goes closer, as without the longer reach. */
	private boolean landsHere(BlockPos pos) {
		return terrain.groundWithin(pos, Terrain.SAFE_DROP + Math.max(0, pos.getY() - terrain.feet().getY()));
	}

	/** Has the digger mine the rest of the vein at the same time, as far as it is in view. */
	private void takeAlong() {
		Set<BlockPos> more = new HashSet<>();
		for (BlockPos pos : BlockPos.betweenClosed(target.offset(-AROUND, -AROUND, -AROUND), target.offset(AROUND, AROUND, AROUND))) {
			if (!pos.equals(target) && isOre(terrain.state(pos)) && !ignored.contains(pos) && terrain.digger.reaches(pos) && terrain.digger.can(pos)
					&& terrain.mayBreak(pos) && !(terrain.underfoot(pos) && !terrain.groundWithin(pos, Terrain.SAFE_DROP)) && inView(pos)) {
				more.add(pos.immutable());
			}
		}
		terrain.digger.want(more);
		besides.addAll(more);
	}

	private void countBesides() {
		for (Iterator<BlockPos> each = besides.iterator(); each.hasNext();) {
			BlockPos pos = each.next();
			if (pos.equals(target)) {
				// Counted as the target, like any other.
				each.remove();
			} else if (!isOre(terrain.state(pos))) {
				each.remove();
				mined++;
				settle = Math.max(settle, 10);
			} else if (!pos.closerThan(terrain.player.blockPosition(), VIEW)) {
				each.remove();
			}
		}
	}

	private void skipTarget() {
		ignored.add(target);
		target = null;
		walker.cancel();
	}

	private BlockPos visibleOre() {
		BlockPos feet = terrain.feet();
		Set<BlockPos> visible = new HashSet<>();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-VIEW, -VIEW, -VIEW), feet.offset(VIEW, VIEW, VIEW))) {
			if (isOre(terrain.state(pos)) && !ignored.contains(pos) && (!nether || terrain.mayBreak(pos)) && inView(pos)) {
				visible.add(pos.immutable());
			}
		}
		return nearest(visible);
	}

	/** Exposed to open air and not hidden behind other blocks from where the player stands. */
	private boolean inView(BlockPos pos) {
		for (Direction side : Direction.values()) {
			BlockPos open = pos.relative(side);
			if (!terrain.passable(open)) {
				continue;
			}
			var face = net.minecraft.world.phys.Vec3.atCenterOf(pos).relative(side, 0.45);
			var hit = terrain.clip(terrain.player.getEyePosition(), face);
			if (hit == null || hit.getBlockPos().equals(pos)) {
				return true;
			}
		}
		return false;
	}

	private void advance() {
		BlockPos feet = terrain.feet();
		int level = height == null ? 0 : height + rises * RISE;
		if (height != null && Math.abs(feet.getY() - level) > 2 && failures < 4 && detour == 0) {
			int most = many() ? LONG_STEP : STEP;
			int step = Math.clamp(level - feet.getY(), -most, most);
			// Shut in, the only way on may be straight up.
			walker.start(PathSearch.height(feet.getY() + step), true, rises > 0 ? Bag::scaffold : null);
			return;
		}
		if (tunnelled >= TUNNEL_LENGTH) {
			tunnelled = 0;
			heading = heading.getOpposite();
			walker.start(PathSearch.at(feet.relative(shift, TUNNEL_GAP)), true, null);
			return;
		}
		// Only while nothing is in the way, because a short way finds its end more often.
		int step = many() && failures == 0 ? LONG_STEP : STEP;
		tunnelled += step;
		if (failures < 4) {
			walker.start(PathSearch.at(feet.relative(heading, step)), true, null);
		} else {
			// In a cave the exact spot can be open air, so anywhere further on will do.
			walker.start(PathSearch.ahead(feet, heading, STEP), true, Bag::scaffold);
		}
	}

	private void arrived() {
		if (!been.add(terrain.feet()) && failures > 0) {
			return;
		}
		if (failures >= 4) {
			detour = DETOUR;
			if (++detours > MAX_DETOURS) {
				finish("I keep running into dead ends here. Mined " + mined + " " + name() + ". Try starting somewhere else.");
			}
		} else if (detour > 0) {
			detour--;
		}
		failures = 0;
	}

	/** Something is in the way, usually water, lava or a cave edge. Try another direction. */
	private void turn() {
		if (++failures > 8 && height != null && rises < MAX_RISES) {
			rises++;
			failures = 0;
			detour = 0;
			Pilot.debug("shut in here, so on to y " + (height + rises * RISE));
		} else if (failures > 8) {
			finish("Blocked by water, lava or built blocks. Mined " + mined + " " + name() + ".");
			return;
		}
		heading = heading.getClockWise();
		shift = heading.getClockWise();
		tunnelled = 0;
	}
}
