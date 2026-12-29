package schematicpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/** A schematic at a fixed place in the world: which block every position should hold. */
final class Blueprint {
	/** The corner with the lowest x, y and z. */
	final BlockPos corner;
	final int sizeX;
	final int sizeY;
	final int sizeZ;
	/** Entry 0 stands for "not part of the schematic". */
	private final List<BlockState> palette = new ArrayList<>();
	private final char[] cells;
	/** Cells where two regions want something different. */
	int overlaps;
	/** Halves of doors, beds and tall plants that were cut off from the half that would bring them along. */
	int orphans;
	/** Cells the file wants water in, when that is left to the player. */
	private final java.util.BitSet wet = new java.util.BitSet();

	Blueprint(Litematic file, BlockPos corner, Rotation rotation, UnaryOperator<BlockState> swap) {
		this(file, corner, rotation, swap, true);
	}

	/** water: whether the water in it is part of the build. */
	Blueprint(Litematic file, BlockPos corner, Rotation rotation, UnaryOperator<BlockState> swap, boolean water) {
		this.corner = corner.immutable();
		int minX = Integer.MAX_VALUE;
		int minY = Integer.MAX_VALUE;
		int minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE;
		int maxY = Integer.MIN_VALUE;
		int maxZ = Integer.MIN_VALUE;
		for (Litematic.Region r : file.regions) {
			minX = Math.min(minX, r.min().getX());
			minY = Math.min(minY, r.min().getY());
			minZ = Math.min(minZ, r.min().getZ());
			maxX = Math.max(maxX, r.min().getX() + r.sizeX());
			maxY = Math.max(maxY, r.min().getY() + r.sizeY());
			maxZ = Math.max(maxZ, r.min().getZ() + r.sizeZ());
		}
		int width = maxX - minX;
		int depth = maxZ - minZ;
		boolean quarter = rotation == Rotation.CLOCKWISE_90 || rotation == Rotation.COUNTERCLOCKWISE_90;
		sizeX = quarter ? depth : width;
		sizeY = maxY - minY;
		sizeZ = quarter ? width : depth;
		long volume = (long) sizeX * sizeY * sizeZ;
		if (volume > Litematic.MAX_BLOCKS * 2) {
			throw new IllegalArgumentException("the regions are too far apart to handle as one build");
		}
		cells = new char[(int) volume];
		palette.add(null);
		Map<BlockState, Character> known = new HashMap<>();
		for (Litematic.Region r : file.regions) {
			char[] mapped = new char[r.palette().size()];
			boolean[] dried = new boolean[mapped.length];
			for (int i = 0; i < mapped.length; i++) {
				BlockState state = r.palette().get(i);
				if (state != null && !state.is(Blocks.STRUCTURE_VOID)) {
					// Water makes its bubbles by itself.
					BlockState plain = state.is(Blocks.BUBBLE_COLUMN) ? Blocks.WATER.defaultBlockState() : state;
					BlockState turned = swap.apply(plain).rotate(rotation);
					BlockState kept = water ? turned : Rules.dried(turned);
					dried[i] = kept != turned;
					mapped[i] = known.computeIfAbsent(kept, s -> {
						palette.add(s);
						return (char) (palette.size() - 1);
					});
				}
			}
			for (int y = 0; y < r.sizeY(); y++) {
				for (int z = 0; z < r.sizeZ(); z++) {
					for (int x = 0; x < r.sizeX(); x++) {
						int block = r.blocks()[(y * r.sizeZ() + z) * r.sizeX() + x];
						char value = mapped[block];
						int ox = r.min().getX() - minX + x;
						int oz = r.min().getZ() - minZ + z;
						int rx = switch (rotation) {
							case CLOCKWISE_90 -> depth - 1 - oz;
							case CLOCKWISE_180 -> width - 1 - ox;
							case COUNTERCLOCKWISE_90 -> oz;
							default -> ox;
						};
						int rz = switch (rotation) {
							case CLOCKWISE_90 -> ox;
							case CLOCKWISE_180 -> depth - 1 - oz;
							case COUNTERCLOCKWISE_90 -> width - 1 - ox;
							default -> oz;
						};
						int index = index(rx, r.min().getY() - minY + y, rz);
						// Where regions overlap, a block wins over air.
						if (value != 0 && cells[index] != 0 && value != cells[index]) {
							overlaps++;
						}
						if (value != 0 && (cells[index] == 0 || !palette.get(value).isAir())) {
							cells[index] = value;
							wet.set(index, dried[block]);
						}
					}
				}
			}
		}
		dropOrphans();
	}

	private void dropOrphans() {
		Direction[] partners = new Direction[palette.size()];
		for (int i = 1; i < partners.length; i++) {
			partners[i] = Rules.partner(palette.get(i));
		}
		for (int i = 0; i < cells.length; i++) {
			Direction side = partners[cells[i]];
			if (side != null && !Rules.brings(want(pos(i).relative(side)), at(i))) {
				cells[i] = 0;
				orphans++;
			}
		}
	}

	private int index(int x, int y, int z) {
		return (y * sizeZ + z) * sizeX + x;
	}

	int volume() {
		return cells.length;
	}

	/** The number of the cell at a position inside. */
	int cell(BlockPos pos) {
		return index(pos.getX() - corner.getX(), pos.getY() - corner.getY(), pos.getZ() - corner.getZ());
	}

	/** The position of a cell number, from 0 to volume() - 1, going up layer by layer. */
	BlockPos pos(int cell) {
		int x = cell % sizeX;
		int z = cell / sizeX % sizeZ;
		return corner.offset(x, cell / sizeX / sizeZ, z);
	}

	BlockState at(int cell) {
		return palette.get(cells[cell]);
	}

	boolean inside(BlockPos pos) {
		int x = pos.getX() - corner.getX();
		int y = pos.getY() - corner.getY();
		int z = pos.getZ() - corner.getZ();
		return x >= 0 && y >= 0 && z >= 0 && x < sizeX && y < sizeY && z < sizeZ;
	}

	/** What the schematic wants here, or null when it has no opinion. */
	BlockState want(BlockPos pos) {
		return inside(pos) ? palette.get(cells[index(pos.getX() - corner.getX(), pos.getY() - corner.getY(), pos.getZ() - corner.getZ())]) : null;
	}

	/** Whether the file has water here that the player pours himself. It may be there already, and stays. */
	boolean wet(BlockPos pos) {
		return !wet.isEmpty() && inside(pos) && wet.get(cell(pos));
	}

	/** In how many places that is. */
	int leftDry() {
		return wet.cardinality();
	}

	/** Whether a solid or other real block belongs here. */
	boolean wantsBlock(BlockPos pos) {
		BlockState state = want(pos);
		return state != null && !state.isAir();
	}

	BlockPos far() {
		return corner.offset(sizeX - 1, sizeY - 1, sizeZ - 1);
	}

	BlockPos middle() {
		return corner.offset(sizeX / 2, 0, sizeZ / 2);
	}

	/** How many cells hold each block state. */
	Map<BlockState, Integer> totals() {
		int[] uses = new int[palette.size()];
		for (char cell : cells) {
			uses[cell]++;
		}
		Map<BlockState, Integer> totals = new HashMap<>();
		for (int i = 1; i < uses.length; i++) {
			if (uses[i] > 0) {
				totals.put(palette.get(i), uses[i]);
			}
		}
		return totals;
	}
}