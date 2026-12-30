package schematicpilot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;

/**
 * Keeps the player on top of water instead of in it. There, walking, digging and placing are the same as on the ground. How fast
 * the player moves is for the client to say, and the server doesn't take somebody right above water to be flying.
 */
final class Afloat {
	/** So far above the water, or a rounding error would count as being in it. */
	private static final double DRY = 0.005;
	private static final double NEAR = 0.02;
	private static final double RISE = 0.35;
	/** Falling faster than this, the player goes in and comes up again. */
	private static final double SOFTLY = 0.6;
	private static final double DRIFT = 0.1;
	private static final int DEEP = 64;
	/** Ticks without anything to do down there before it comes up. */
	private static final int STAY_DOWN = 30;
	/** Ticks in the same place, neither standing nor in water, after which something must be wrong here. */
	private static final int HANG = 60;
	/** As fast as one gets along in still water. Running water pushes nearly as hard as the player swims, and held it at the corner of a narrow opening for good. */
	private static final double WADE = 0.1;
	private static final double[][] BODY = {{0, 0}, {0.29, 0.29}, {0.29, -0.29}, {-0.29, 0.29}, {-0.29, -0.29}};

	private final Minecraft mc;
	private final LocalPlayer player;
	private final boolean on;
	/** Standing on nothing but water. */
	private boolean riding;
	/** The last move up or down came from here, and not from a jump or a hit. */
	private boolean ours;
	/** Where to stay under water as long as there is something to do. */
	private Vec3 below;
	private int idle;
	private Vec3 last = Vec3.ZERO;
	private int hanging;

	Afloat(Minecraft mc, boolean on) {
		this.mc = mc;
		this.player = mc.player;
		this.on = on;
	}

	boolean on() {
		return on;
	}

	boolean riding() {
		return riding;
	}

	/** Start of a tick. Whoever stands on water counts as standing. */
	boolean begin() {
		riding = stands();
		if (riding) {
			player.setOnGround(true);
		}
		return riding;
	}

	private boolean stands() {
		if (!on || player.isPassenger() || player.isInWater() || player.getDeltaMovement().y > 0 && !ours) {
			return false;
		}
		double top = Math.floor(player.getY() + NEAR);
		return Math.abs(player.getY() - top) <= NEAR && carries(top);
	}

	/**
	 * On a bank with one foot over the water, the ground is what carries. Held up a hair above that, the player would never count as
	 * standing, and everything that waits for the ground would wait for ever.
	 */
	private boolean carries(double top) {
		return wet(top) && player.level().noCollision(player, player.getBoundingBox().move(0, top - 0.06 - player.getY(), 0));
	}

	/** Forgets about staying down. */
	void up() {
		below = null;
	}

	/** After the keys are set, and before the game acts on them. controls: null when no job is running. */
	void act(Controls controls) {
		boolean jump = controls != null && controls.jump;
		boolean deep = controls != null && !Double.isNaN(controls.depth);
		ours = false;
		if (player.isPassenger()) {
			return;
		}
		if (controls != null && controls.dive && (player.isInWater() || riding)) {
			below = null;
			controls.jump(mc, false);
			if (on && !player.isUnderWater()) {
				move(-RISE);
			}
			return;
		}
		if (!on) {
			if (controls != null && !deep && player.isInWater() && !jump) {
				// Whatever it is doing, it doesn't sink meanwhile.
				controls.jump(mc, true);
			}
			return;
		}
		if (controls != null && controls.wade != null && player.isInWater()) {
			player.setDeltaMovement(Math.clamp(controls.wade.x - player.getX(), -WADE, WADE), player.getDeltaMovement().y, Math.clamp(controls.wade.z - player.getZ(), -WADE, WADE));
		}
		if (deep) {
			below = new Vec3(player.getX(), controls.depth, player.getZ());
			idle = 0;
			if (player.isInWater() || riding) {
				controls.jump(mc, false);
				move(controls.depth - player.getY());
			}
			return;
		}
		if (below != null && player.isInWater()) {
			idle = controls != null && (controls.attack || controls.use) ? 0 : idle + 1;
			if (idle <= STAY_DOWN) {
				if (controls != null) {
					controls.jump(mc, false);
				}
				move(below.y - player.getY());
				if (controls == null || !controls.forward) {
					drift(below.x, below.z);
				}
				return;
			}
		}
		below = null;
		if (riding) {
			if (!jump) {
				move(Math.floor(player.getY() + NEAR) + DRY - player.getY());
			}
			return;
		}
		if (player.isInWater()) {
			double top = top();
			if (Double.isNaN(top)) {
				if (controls != null) {
					controls.jump(mc, true);
				}
				return;
			}
			if (controls != null) {
				controls.jump(mc, false);
			}
			move(top + DRY - player.getY());
			return;
		}
		double speed = player.getDeltaMovement().y;
		hanging = !player.onGround() && player.position().distanceToSqr(last) < 1.0e-8 ? hanging + 1 : 0;
		last = player.position();
		if (hanging > HANG) {
			if (hanging == HANG + 1) {
				Pilot.debug("hanging in the air at " + last + ", so I let go");
			}
			return;
		}
		if (speed <= 0 && speed >= -SOFTLY) {
			for (double top = Math.floor(player.getY() + NEAR); top + DRY >= player.getY() + speed; top--) {
				if (carries(top)) {
					move(top + DRY - player.getY());
					return;
				}
			}
		}
	}

	private void move(double up) {
		Vec3 speed = player.getDeltaMovement();
		player.setDeltaMovement(speed.x, Math.clamp(up, -RISE, RISE), speed.z);
		ours = true;
	}

	private void drift(double x, double z) {
		player.setDeltaMovement(Math.clamp(x - player.getX(), -DRIFT, DRIFT), player.getDeltaMovement().y, Math.clamp(z - player.getZ(), -DRIFT, DRIFT));
	}

	/** Water with nothing on it right under this height, below some part of the player. */
	private boolean wet(double top) {
		for (double[] part : BODY) {
			BlockPos pos = BlockPos.containing(player.getX() + part[0], top - 0.5, player.getZ() + part[1]);
			if (water(pos) && player.level().getFluidState(pos.above()).isEmpty()) {
				return true;
			}
		}
		return false;
	}

	/** The top of the water the player is in, or NaN when there is no room for the player above it. */
	private double top() {
		double best = Double.NaN;
		for (double[] part : BODY) {
			BlockPos at = BlockPos.containing(player.getX() + part[0], player.getY() + DRY, player.getZ() + part[1]);
			if (!water(at)) {
				continue;
			}
			FluidState fluid = player.level().getFluidState(at);
			boolean falls = !fluid.isSource() && fluid.isFalling();
			for (int n = 0; water(at) && n < DEEP; n++) {
				at = at.above();
			}
			double top = at.getY();
			if (falls && top - player.getY() > 1.5 || !player.level().getFluidState(at).isEmpty()) {
				// Not up a waterfall.
				continue;
			}
			if (player.level().noCollision(player, player.getBoundingBox().move(0, top + DRY - player.getY(), 0))) {
				if (part == BODY[0]) {
					return top;
				}
				best = Double.isNaN(best) ? top : Math.min(best, top);
			} else if (part == BODY[0] && open(at) && open(at.above())) {
				// Only the edge of something is in the way.
				drift(at.getX() + 0.5, at.getZ() + 0.5);
				return top;
			}
		}
		return best;
	}

	private boolean open(BlockPos pos) {
		return player.level().getBlockState(pos).getCollisionShape(player.level(), pos).isEmpty();
	}

	private boolean water(BlockPos pos) {
		return water(player.level(), pos);
	}

	/** Water that the body fits into. */
	static boolean water(Level level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		return state.getFluidState().is(FluidTags.WATER) && state.getCollisionShape(level, pos).isEmpty();
	}
}
