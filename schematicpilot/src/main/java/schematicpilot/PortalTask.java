package schematicpilot;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Walks into a portal and waits in it until it is on the other side, where the next task takes over. */
final class PortalTask extends Task {
	private static final int NEAR = 4;
	private static final int AROUND = 10;
	/** Four seconds in the portal, and what the server needs to make the land over there. */
	private static final int WAIT = 600;
	private static final int STEP_LIMIT = 100;
	private static final int TRIES = 4;
	private static final double IN = 0.28;

	private final BlockPos gate;
	private final Function<Pilot, Task> next;
	private final Recovery.Trip trip;
	private Task way;
	private boolean there;
	private BlockPos cell;
	private int inside;
	private int steering;
	private int tries;

	/** @param site what must stay as it is on the way there */
	PortalTask(Pilot pilot, BlockPos gate, Predicate<BlockPos> site, Function<Pilot, Task> next, Recovery.Trip trip) {
		super(pilot);
		this.gate = gate;
		this.next = next;
		this.trip = trip;
		pilot.site = site;
		terrain.forbidden = site;
	}

	@Override
	String status() {
		return "Stocking up: " + (inside > 0 ? "Waiting in the portal" : "Going to the portal at " + gate.toShortString() + (way == null ? "" : ": " + way.status()));
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	boolean hurries() {
		return true;
	}

	@Override
	Recovery.Trip trip() {
		return trip;
	}

	@Override
	Function<Pilot, Task> across() {
		return next;
	}

	@Override
	void tick() {
		if (terrain.state(terrain.feet()).is(Blocks.NETHER_PORTAL) && (cell == null || inside > 0 || terrain.feet().equals(cell))) {
			stay();
			return;
		}
		inside = 0;
		if (!there) {
			if (way == null) {
				way = new WalkTask(pilot, gate, NEAR);
			}
			way.tick();
			if (way.result() != null) {
				Pilot.debug("to the portal: " + way.result());
				there = true;
				way = null;
				walker.cancel();
			}
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				cell = null;
			}
			return;
		}
		if (cell != null && beside(terrain.feet(), cell)) {
			if (++steering > STEP_LIMIT) {
				steering = 0;
				cell = null;
				return;
			}
			steer(Vec3.atBottomCenterOf(cell));
			return;
		}
		List<BlockPos> cells = Portals.cells(terrain.level, gate, AROUND);
		if (cells.isEmpty() || tries++ >= TRIES) {
			finish(cells.isEmpty() ? "There is no portal at " + gate.toShortString() + " any more. Light it again, or walk past another one so that I see it."
					: "I cannot get into the portal at " + gate.toShortString() + ".");
			return;
		}
		cell = cells.get((tries - 1) % cells.size());
		steering = 0;
		BlockPos to = cell;
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return beside(pos, to);
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, Math.sqrt(pos.distSqr(to)) - 1);
			}
		}, true, Bag::scaffold);
	}

	private void stay() {
		if (++inside > WAIT) {
			inside = 0;
			finish("The portal at " + gate.toShortString() + " does not take me anywhere.");
			return;
		}
		walker.cancel();
		BlockPos in = terrain.feet();
		Vec3 off = Vec3.atBottomCenterOf(in).subtract(terrain.player.position());
		if (Math.hypot(off.x, off.z) > IN) {
			steer(Vec3.atBottomCenterOf(in));
		}
	}

	private boolean beside(BlockPos pos, BlockPos portal) {
		return pos.getY() == portal.getY() && pos.distManhattan(portal) == 1 && !terrain.state(pos).is(Blocks.NETHER_PORTAL);
	}

	private void steer(Vec3 to) {
		steer(pilot, to);
	}

	/** Straight there, for a step or two. */
	static void steer(Pilot pilot, Vec3 to) {
		if (Controls.lookAt(pilot.terrain.player, to.add(0, 1.2, 0)) || Math.abs(net.minecraft.util.Mth.wrapDegrees(pilot.terrain.player.getYRot() - (float) Math.toDegrees(Math.atan2(to.z - pilot.terrain.player.getZ(), to.x - pilot.terrain.player.getX())) + 90)) < 20) {
			pilot.controls.forward = true;
		}
	}

	/** A place to step out to, or null when it stands in no portal. */
	static BlockPos exit(Terrain terrain) {
		BlockPos feet = terrain.feet();
		if (!terrain.state(feet).is(Blocks.NETHER_PORTAL)) {
			return null;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos out = feet.relative(side);
			if (!terrain.state(out).is(Blocks.NETHER_PORTAL) && terrain.standable(out)) {
				return out;
			}
		}
		return feet;
	}
}