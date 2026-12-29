package taskpilot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** For when the player stands on a pillar with a deep drop all round: digs the block underfoot and rides it down. */
final class Pillar {
	private final Terrain terrain;
	private final Hands hands;
	private final Walker walker;

	Pillar(Pilot pilot) {
		this.terrain = pilot.terrain;
		this.hands = pilot.hands;
		this.walker = pilot.walker;
	}

	/** There is no step to take in any direction, only a drop that would hurt. */
	boolean stuck() {
		BlockPos feet = terrain.feet();
		if (!terrain.floor(feet.below())) {
			return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = feet.relative(side);
			if (!open(beside) || terrain.water(beside.below()) || terrain.groundWithin(beside, Terrain.SAFE_DROP + 1)) {
				return false;
			}
			BlockPos corner = beside.relative(side.getClockWise());
			if (open(corner) && terrain.floor(corner.below())) {
				return false;
			}
		}
		return true;
	}

	private boolean open(BlockPos feet) {
		return terrain.passable(feet) && terrain.passable(feet.above());
	}

	/** Call every tick. DONE once there is somewhere to walk to, FAILED when the next block has to stay or the drop below it is too deep. */
	Hands.Result tick(int maxDrop) {
		if (!terrain.player.onGround()) {
			return Hands.Result.BUSY;
		}
		if (!stuck()) {
			return Hands.Result.DONE;
		}
		BlockPos feet = terrain.feet();
		if (!walker.center(feet, 0.2)) {
			return Hands.Result.BUSY;
		}
		BlockPos block = feet.below();
		if (!terrain.mayBreak(block) || !terrain.groundWithin(block, maxDrop)) {
			return Hands.Result.FAILED;
		}
		return hands.dig(block) == Hands.Result.FAILED ? Hands.Result.FAILED : Hands.Result.BUSY;
	}
}
