package taskpilot;

import net.minecraft.core.BlockPos;

/** Walks long distances in stretches, so that each one is quick to plan and stays within loaded chunks. */
final class Trek {
	private static final int STRETCH = 40;

	private final Terrain terrain;
	private final Walker walker;
	private PathSearch.Goal goal;
	private BlockPos target;
	private boolean climb;
	private boolean mayDig;
	private boolean harder;
	private boolean last;

	Trek(Terrain terrain, Walker walker) {
		this.terrain = terrain;
		this.walker = walker;
	}

	/** climb: may stack blocks. mayDig: may do that and dig natural ground when plain walking does not work. */
	void start(PathSearch.Goal newGoal, BlockPos around, boolean mayClimb, boolean digIfStuck) {
		walker.cancel();
		goal = newGoal;
		target = around;
		climb = mayClimb;
		mayDig = digIfStuck;
		harder = false;
	}

	boolean active() {
		return goal != null;
	}

	void cancel() {
		if (goal != null) {
			walker.cancel();
		}
		goal = null;
	}

	Hands.Result tick() {
		if (goal == null) {
			return Hands.Result.DONE;
		}
		if (!walker.active()) {
			double far = PathSearch.flat(terrain.feet(), target);
			double stretch = harder ? STRETCH : walker.stretch(target, STRETCH);
			last = far <= stretch * 1.5;
			walker.fly(last ? goal : PathSearch.toward(target, far - stretch), harder, climb || harder ? Bag::scaffold : null);
		}
		Hands.Result result = walker.tick();
		if (result == Hands.Result.DONE) {
			harder = false;
			if (last) {
				goal = null;
				return Hands.Result.DONE;
			}
		} else if (result == Hands.Result.FAILED) {
			if (harder || !mayDig) {
				goal = null;
				return Hands.Result.FAILED;
			}
			harder = true;
		}
		return Hands.Result.BUSY;
	}
}
