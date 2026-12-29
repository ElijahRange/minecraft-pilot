package taskpilot;

import net.minecraft.core.BlockPos;

/**
 * A closed spiral staircase, two blocks by two, in the rock beside the pit. Each step is one higher than the last and in
 * the next column clockwise, with three free blocks above it. Where each step is follows from the height alone, so the
 * corner is all there is to know, and the blocks themselves tell how much of it is there.
 */
record Well(int x, int z) {
	/** Free blocks above each step. The next step of the same column is on top of them. */
	static final int ROOM = 3;
	private static final int TURN = ROOM + 1;
	private static final int[] DX = {0, 1, 1, 0};
	private static final int[] DZ = {0, 0, 1, 1};

	/** The only staircase that has a step right under someone standing here. */
	static Well under(BlockPos feet) {
		int column = Math.floorMod(feet.getY() - 1, TURN);
		return new Well(feet.getX() - DX[column], feet.getZ() - DZ[column]);
	}

	int stepX(int y) {
		return x + DX[Math.floorMod(y, TURN)];
	}

	int stepZ(int y) {
		return z + DZ[Math.floorMod(y, TURN)];
	}

	BlockPos step(int y) {
		return new BlockPos(stepX(y), y, stepZ(y));
	}

	/** Where the player's feet are on the step at this height. */
	BlockPos stand(int y) {
		return step(y).above();
	}

	boolean isStep(BlockPos pos) {
		return pos.getX() == stepX(pos.getY()) && pos.getZ() == stepZ(pos.getY());
	}

	boolean column(BlockPos pos) {
		return pos.getX() >= x && pos.getX() <= x + 1 && pos.getZ() >= z && pos.getZ() <= z + 1;
	}

	/** Has to be free to walk through. */
	boolean open(BlockPos pos) {
		return column(pos) && !isStep(pos);
	}

	/** A step, or part of the rock around the staircase. */
	boolean shell(BlockPos pos) {
		boolean around = pos.getX() >= x - 1 && pos.getX() <= x + 2 && pos.getZ() >= z - 1 && pos.getZ() <= z + 2;
		return around && !open(pos);
	}

	/** The rock beside the column of a step, away from the middle of the staircase. */
	BlockPos wall(int step, int height, boolean alongX) {
		int column = Math.floorMod(step, TURN);
		int wx = x + DX[column] + (!alongX ? 0 : DX[column] == 0 ? -1 : 1);
		int wz = z + DZ[column] + (alongX ? 0 : DZ[column] == 0 ? -1 : 1);
		return new BlockPos(wx, height, wz);
	}

	double distance(BlockPos pos) {
		return Math.hypot(pos.getX() - x - 0.5, pos.getZ() - z - 0.5);
	}
}
