package schematicpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Walks up to a chest, crafting table or furnace and opens it, putting one down first if there is none. */
final class Station {
	enum State { BUSY, OPEN, FAILED }

	private static final int RADIUS = 24;
	private static final int OPEN_WAIT = 40;
	private static final int TRIES = 4;
	private static final int SETTLE = 6;
	private static final int BLANK = 100;
	private static final int NUDGES = 20;
	private static final Rules.Use CLICK = new Rules.Use(s -> true, null, false, false);

	private final Pilot pilot;
	private final Terrain terrain;
	private final Hands hands;
	private final Walker walker;
	/** Which block to look for, or null when the position is given. */
	private final Predicate<BlockPos> known;
	private final Item item;
	BlockPos pos;
	private BlockPos spot;
	private int waiting;
	private int tries;
	/** Where it stood and could not click on the block after all, although the way there promised that. */
	private final Set<BlockPos> blind = new HashSet<>();
	private int nudges;
	private int moves;
	private int open;
	private int window;
	private boolean asked;
	/** Out of the rooms of a finished build there may be a single way, up through its entrance. The usual search ends long before that. */
	private static final int LONG_WAY = 250000;
	private boolean longLook;
	/** Opens it from where it is, without turning to it. */
	private final boolean far;
	private static final double FAR_CLICK = 5.2;

	/** known: positions that may be used as they are. item: what to put down when there is none, or null. */
	Station(Pilot pilot, Predicate<BlockPos> known, Item item) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.hands = pilot.hands;
		this.walker = pilot.walker;
		this.known = known;
		this.item = item;
		this.far = terrain.farHand() && Project.current(pilot.mc).fast();
	}

	Station(Pilot pilot, BlockPos pos) {
		this(pilot, null, null);
		this.pos = pos;
	}

	static boolean near(BlockPos feet, BlockPos pos) {
		return Math.abs(pos.getX() - feet.getX()) <= RADIUS && Math.abs(pos.getZ() - feet.getZ()) <= RADIUS && Math.abs(pos.getY() - feet.getY()) <= 8;
	}

	static BlockPos nearest(Terrain terrain, Predicate<BlockPos> wanted) {
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		for (BlockPos p : BlockPos.betweenClosed(feet.offset(-RADIUS, -8, -RADIUS), feet.offset(RADIUS, 8, RADIUS))) {
			if ((best == null || p.distSqr(feet) < best.distSqr(feet)) && !terrain.state(p).isAir() && wanted.test(p)) {
				best = p.immutable();
			}
		}
		return best;
	}

	/** Close enough for nearest() to find it. */
	static boolean near(Terrain terrain, BlockPos pos) {
		BlockPos away = pos.subtract(terrain.feet());
		return Math.abs(away.getX()) <= RADIUS && Math.abs(away.getZ()) <= RADIUS && Math.abs(away.getY()) <= 8;
	}

	/** The window that was closed may have been the right one, so that was no failure of this block. */
	void refused() {
		tries = Math.max(0, tries - 1);
	}

	State tick() {
		if (terrain.player.containerMenu != terrain.player.inventoryMenu) {
			if (!asked) {
				// The late answer to a click on something else.
				Pilot.debug("closing a window that opened too late");
				terrain.player.closeContainer();
				return State.BUSY;
			}
			if (pilot.owed()) {
				return State.BUSY;
			}
			// The contents arrive just after the window opens. The game numbers what it sends, from 1 on, so with 0 nothing has come yet.
			var menu = terrain.player.containerMenu;
			if (menu.containerId != window) {
				window = menu.containerId;
				open = 0;
			}
			pilot.maze = null;
			// Something in it means that all of it has come. An empty one gets a moment longer.
			boolean filled = far && menu.getStateId() != 0 && menu.slots.stream().anyMatch(s -> s.hasItem() && !(s.container instanceof net.minecraft.world.entity.player.Inventory));
			return ++open > (filled ? 0 : SETTLE) && (menu.getStateId() != 0 || open > BLANK) ? State.OPEN : State.BUSY;
		}
		open = 0;
		if (pos == null) {
			// One that was just put down here has to go through place(), which remembers to take it back.
			pos = spot != null ? null : nearest(terrain, p -> known.test(p) && !pilot.unusable.contains(p));
			if (pos == null) {
				return place();
			}
		}
		if (waiting > 0) {
			waiting--;
			return State.BUSY;
		}
		if (far && tries <= TRIES && within(terrain.player.getEyePosition(), FAR_CLICK) && terrain.player.onGround()) {
			walker.cancel();
			return reach();
		}
		if (walker.active()) {
			if (walker.tick() != Hands.Result.FAILED) {
				return State.BUSY;
			}
			if (longLook) {
				pilot.maze = terrain.feet();
				longLook = false;
			}
			return ++tries > TRIES ? failed() : State.BUSY;
		}
		if (tries > TRIES) {
			// Only now, because the last click needs time for its answer as well.
			return failed();
		}
		Placer.Click click = hands.placer.findUse(terrain.player.position(), pos, CLICK, false);
		if (click == null) {
			// Ways end up to 0.2 beside the middle of a block. Past a corner that is enough to lose sight of a chest, and every new
			// way ended right here again, until it gave up within a second without having taken a step.
			BlockPos feet = terrain.feet();
			if (clickable(feet) && nudges++ < NUDGES && !walker.center(feet, 0.05)) {
				return State.BUSY;
			}
			nudges = 0;
			blind.add(feet);
			if (++tries > TRIES) {
				Pilot.debug("nothing of " + pos.toShortString() + " to click on from " + terrain.player.position() + ", tried " + blind);
				return failed();
			}
			BlockPos to = pos;
			// Only once from the same place, or it would look that long for every single chest.
			longLook = far && tries > 2 && (pilot.maze == null || !pilot.maze.closerThan(feet, 4));
			walker.start(PathSearch.build(List.of(to), p -> !blind.contains(p) && clickable(p)), true, Bag::scaffold, longLook ? LONG_WAY : 0);
			return State.BUSY;
		}
		if (hands.press(click, s -> true, 0, hit -> true) == Hands.Result.DONE) {
			waiting = OPEN_WAIT;
			asked = true;
			pilot.asks(this);
			tries++;
		}
		return State.BUSY;
	}

	/** The server asks how far away it is, but not whether the player looks at it or could see it. So it opens in passing. */
	private State reach() {
		if (terrain.player.isShiftKeyDown()) {
			// With something in hand it would try to place that.
			return State.BUSY;
		}
		Minecraft mc = pilot.mc;
		mc.gameMode.useItemOn(terrain.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(pos).add(0, 0.3, 0), Direction.UP, pos, false));
		waiting = OPEN_WAIT;
		asked = true;
		pilot.asks(this);
		tries++;
		return State.BUSY;
	}

	private boolean within(Vec3 eye, double reach) {
		return new AABB(pos).distanceToSqr(eye) < reach * reach;
	}

	/** The same test as for the click itself, for somebody in the middle of a block. */
	private boolean clickable(BlockPos feet) {
		if (far) {
			return within(new Vec3(feet.getX() + 0.5, terrain.standY(feet) + 1.62, feet.getZ() + 0.5), FAR_CLICK - 0.4);
		}
		return hands.placer.findUse(new Vec3(feet.getX() + 0.5, terrain.standY(feet), feet.getZ() + 0.5), pos, CLICK, true) != null;
	}

	/** One that was only the nearest may be shut in somewhere. Then another will do, or one put down here. */
	private State failed() {
		if (known == null) {
			return State.FAILED;
		}
		pilot.unusable.add(pos);
		pos = null;
		blind.clear();
		tries = 0;
		waiting = 0;
		return State.BUSY;
	}

	private State place() {
		if (spot != null) {
			if (!terrain.state(spot).isAir()) {
				terrain.placed.add(spot);
				pos = spot;
				spot = null;
				return State.BUSY;
			}
			if (waiting > 0) {
				waiting--;
				return State.BUSY;
			}
		}
		if (item == null || pilot.bag.count(s -> s.is(item)) == 0) {
			return State.FAILED;
		}
		if (walker.active()) {
			walker.tick();
			return State.BUSY;
		}
		if (spot == null) {
			spot = freeSpot();
		}
		Placer.Click click = spot == null ? null : hands.placer.find(terrain.player.position(), job(spot), false);
		if (click == null) {
			spot = null;
			if (++moves > TRIES) {
				return State.FAILED;
			}
			// Nothing may stand on the site. In the middle of a wide one a few steps to one side and to the other lead nowhere.
			PathSearch.Goal away = PathSearch.away(terrain.feet(), 5);
			walker.start(moves % 2 == 1 ? PathSearch.outside(away, pilot.site) : away, true, Bag::scaffold);
			return State.BUSY;
		}
		if (hands.press(click, s -> s.is(item), 0, hit -> true) == Hands.Result.DONE) {
			terrain.placed.add(spot);
			waiting = 10;
		}
		return State.BUSY;
	}

	private Placer.Job job(BlockPos cell) {
		return new Placer.Job(cell, null, s -> s.is(item), item, false);
	}

	private BlockPos freeSpot() {
		BlockPos feet = terrain.feet();
		Vec3 at = terrain.player.position();
		List<BlockPos> spots = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(feet.offset(-3, -1, -3), feet.offset(3, 1, 3))) {
			if (terrain.state(p).isAir() && terrain.state(p.above()).isAir() && terrain.anchor(p.below()) && !terrain.lid(p) && !pilot.site.test(p)
					&& !p.equals(feet) && hands.placer.find(at, job(p.immutable()), false) != null) {
				spots.add(p.immutable());
			}
		}
		return spots.stream().min(Comparator.comparingDouble(p -> p.distSqr(feet))).orElse(null);
	}
}