package taskpilot;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;

/**
 * Brings the player back to the portal nearest to where they started mining in the Nether. It goes along the trail that mining left,
 * because that way is known to be open, and leaves out its loops. Without a trail, or where it is cut off, it digs straight there.
 */
final class PortalTask extends Task {
	/** How far ahead along the trail it goes in one go, and at least. */
	private static final int LEG = 24;
	private static final int SHORTEST = 6;
	/** This close to the portal it tries without the trail first. */
	private static final int CLOSE = 32;
	/** Off the trail, how much closer it gets at a time, and at least. */
	private static final int STRIDE = 16;
	private static final int LEAST = 4;
	/** So close to where it started a portal would be in sight. */
	private static final int THERE = 8;
	private static final int TRIES = 4;

	private final LocalPlayer player;
	private final Keepout keepout;
	private final PortalMemory memory;
	/** The place on the trail it has come back to. It only ever goes to earlier ones. */
	private int at;
	/** The place on the trail it is going to, or -1 off the trail. */
	private int heading = -1;
	private int reach = LEG;
	private int stride = STRIDE;
	/** The short way to the portal didn't work, so it takes the trail even close by. */
	private boolean blocked;
	/** The first place on the trail there was no way to from here. */
	private int unreachable;
	/** The trail can't be followed from here, so it goes straight on until it comes by an earlier place. */
	private boolean lost;
	private int tries;
	/** The digger, while it is out of use after a way that didn't work. */
	private Digger benched;
	private boolean over;

	PortalTask(Pilot pilot) {
		super(pilot);
		player = terrain.player;
		keepout = new Keepout(terrain);
		memory = PortalMemory.of(Minecraft.getInstance());
		if (pilot.tricks.on(Tricks.Kind.MANY)) {
			terrain.digger = new Digger(terrain, bag);
			terrain.digger.ahead = true;
		}
		walker.digAhead = true;
		walker.haste = true;
		terrain.wary = true;
		// Many a portal stands in a hut.
		terrain.doorway = pos -> true;
		terrain.forbidden = this::keeps;
	}

	/** Buildings, whatever makes piglins angry, and debris, which may be gone for nothing. Air is not dug, so blocks may be stacked in it anywhere. */
	@Override
	boolean keeps(BlockPos pos) {
		return !terrain.passable(pos) && (terrain.state(pos).is(BlockTags.GUARDED_BY_PIGLINS) || terrain.state(pos).is(Blocks.ANCIENT_DEBRIS)
				|| keepout.holdsUpLiquid(pos) || keepout.touchesBuilding(pos));
	}

	@Override
	String check() {
		if (!terrain.nether()) {
			return "This brings you back to your portal in the Nether, and you aren't there.";
		}
		if (player.isPassenger()) {
			return "Get off what you are riding first.";
		}
		if (player.getY() >= terrain.level.dimensionType().minY() + terrain.level.dimensionType().logicalHeight()) {
			return "You are on the roof of the Nether, and there is no way down through the bedrock. Go below it first.";
		}
		BlockPos feet = terrain.feet();
		boolean trip = memory.near(feet) || memory.gate != null && PathSearch.flat(memory.gate, feet) <= PortalMemory.KNOWN;
		if (!trip) {
			// What it remembers is from somewhere else.
			memory.gate = PortalMemory.nearest(terrain.level, feet);
			memory.start = null;
			memory.trail.clear();
		}
		at = memory.trail.size();
		if (memory.gate == null && memory.start == null) {
			return "I don't know of a portal around here. I remember one when you start /pilot mine netherite close to it.";
		}
		if (terrain.state(player.blockPosition()).is(Blocks.NETHER_PORTAL) || memory.gate != null && terrain.loaded(memory.gate)
				&& PathSearch.before(terrain, PortalMemory.cells(terrain.level, memory.gate)).reached(feet)) {
			return "You are at the portal already.";
		}
		return null;
	}

	/** Heals and digs in like the jobs that take hours. But the player is sitting there, so once it is over nothing leaves the world. */
	@Override
	boolean longRunning() {
		return !over;
	}

	@Override
	void stopped() {
		over = true;
	}

	@Override
	String status() {
		BlockPos to = target();
		return "Going back to " + (memory.gate == null ? "where you started" : "the portal")
				+ (to == null ? "" : ", " + Math.round(Math.sqrt(to.distSqr(player.blockPosition()))) + " blocks away");
	}

	private BlockPos target() {
		return memory.gate != null ? memory.gate : memory.start;
	}

	@Override
	void tick() {
		if (terrain.digger != null) {
			// Nobody here asks what it dug.
			terrain.digger.takeGone();
		}
		if (walker.active()) {
			switch (walker.tick()) {
				case DONE -> arrived();
				case FAILED -> failed();
				default -> { }
			}
		} else if (player.onGround() || player.isInWater()) {
			next();
		}
	}

	private void next() {
		BlockPos feet = terrain.feet();
		if (!look(feet)) {
			return;
		}
		List<BlockPos> cells = memory.gate != null && terrain.loaded(memory.gate) ? PortalMemory.cells(terrain.level, memory.gate) : List.of();
		PathSearch.Goal before = cells.isEmpty() ? null : PathSearch.before(terrain, cells);
		if (before != null && before.reached(feet)) {
			String where = memory.gate.toShortString();
			memory.arrived();
			finish("You are back at the portal at " + where + ". Walk in to go through.");
			return;
		}
		BlockPos to = target();
		heading = along(feet, to);
		if (heading >= 0) {
			walker.start(PathSearch.near(memory.trail.get(heading)), true, Bag::scaffold);
			return;
		}
		straight(feet, joins(feet, to), before);
	}

	/** Keeps up with which portal it is. Returns false when there is nowhere left to go. */
	private boolean look(BlockPos feet) {
		if (memory.gate != null && terrain.loaded(memory.gate) && !terrain.state(memory.gate).is(Blocks.NETHER_PORTAL)) {
			String gone = "The portal at " + memory.gate.toShortString() + " is gone";
			memory.gate = PortalMemory.nearest(terrain.level, memory.start == null ? memory.gate : memory.start);
			if (memory.gate == null && memory.start == null) {
				finish(gone + ", and I see no other one.");
				return false;
			}
			pilot.say(gone + ". " + (memory.gate == null ? "I'll go to where you started." : "I'll go to the one at " + memory.gate.toShortString() + "."));
		}
		if (memory.gate == null && terrain.loaded(memory.start)) {
			memory.gate = PortalMemory.nearest(terrain.level, memory.start);
		}
		if (memory.gate == null && memory.start.closerThan(feet, THERE)) {
			finish("You are back where you started, but I see no portal around here.");
			return false;
		}
		return true;
	}

	/** The earliest place on the trail that isn't far from here, or -1 to go without the trail. */
	private int along(BlockPos feet, BlockPos to) {
		if (!blocked && to.closerThan(feet, CLOSE)) {
			return -1;
		}
		for (int i = 0; i < at; i++) {
			if (memory.trail.get(i).closerThan(feet, reach)) {
				return i;
			}
		}
		return -1;
	}

	/** Where to go when the trail isn't right here: to the nearest place on it, unless the portal is closer. */
	private BlockPos joins(BlockPos feet, BlockPos to) {
		if (lost || at == 0 || !blocked && to.closerThan(feet, CLOSE)) {
			return to;
		}
		BlockPos trail = nearest(memory.trail.subList(0, at));
		return trail.distSqr(feet) < to.distSqr(feet) ? trail : to;
	}

	/** Every stretch ends closer than it began, so this can't go to and fro. */
	private void straight(BlockPos feet, BlockPos to, PathSearch.Goal before) {
		double left = Math.sqrt(to.distSqr(feet));
		PathSearch.Goal last = before != null && to.equals(memory.gate) ? before : PathSearch.near(to);
		walker.start(left > LEG ? PathSearch.closer(to, left - stride) : last, true, Bag::scaffold);
	}

	private void arrived() {
		if (benched != null) {
			terrain.digger = benched;
			benched = null;
		}
		tries = 0;
		stride = STRIDE;
		if (heading >= 0) {
			at = heading;
			reach = LEG;
			lost = false;
		}
	}

	private void failed() {
		if (terrain.digger != null) {
			// The next try goes the old way, one block at a time with the attack key.
			terrain.digger.stop();
			benched = terrain.digger;
			terrain.digger = null;
		}
		if (heading >= 0) {
			unreachable = reach == LEG ? heading : unreachable;
			reach /= 2;
			Pilot.debug("no way along the trail to " + memory.trail.get(heading) + " from " + terrain.feet());
			if (reach < SHORTEST) {
				lost = true;
				at = unreachable;
				reach = LEG;
			}
			return;
		}
		if (!blocked && !lost && at > 0) {
			blocked = true;
			return;
		}
		stride = Math.max(LEAST, stride / 2);
		if (++tries >= TRIES) {
			giveUp();
		}
	}

	private void giveUp() {
		BlockPos to = target();
		finish("I can't get any further from here. " + (memory.gate == null ? "You started at " : "The portal is at ") + to.toShortString() + ", "
				+ Math.round(Math.sqrt(to.distSqr(player.blockPosition()))) + " blocks away. Walk around what is in the way and type /pilot portal again.");
	}
}
