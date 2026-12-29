package taskpilot;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

/**
 * One of the ten obsidian pillars on the End's main island. They stand at the same places in every world, only which one is how big
 * differs, and they go down to the bottom of the world. Each is hollowed out from the inside: with the outermost ring left standing
 * nothing can fall over an edge, nobody gets in, and below the island it keeps the void out.
 */
final class Spike {
	private static final int COUNT = 10;
	private static final double CIRCLE = 42;
	private static final int LOWEST_TOP = 76;
	private static final int HIGHER = 3;
	private static final int THINNEST = 2;
	private static final int THICKEST = 5;
	/** Layers left as a floor above the void. */
	private static final int FLOOR = 3;
	/** Below this there may be no island around it any more, so a hole in the wall would lead into the void. */
	static final int DEEP = 48;
	/** Over the crystal on the highest one. */
	static final int OVER_ALL = 109;
	/** Where the ground of the island can be. */
	private static final int GROUND_LOW = 45;
	private static final int GROUND_HIGH = 75;

	/** Falling doesn't hurt. */
	static boolean falls = true;

	final int x;
	final int z;
	final int radius;
	/** Of the bedrock on top. The obsidian ends one below. */
	final int height;
	private final Terrain terrain;
	private final List<BlockPos> inside = new ArrayList<>();
	private final List<BlockPos> wall = new ArrayList<>();

	private Spike(Terrain terrain, int x, int z, int radius, int height) {
		this.terrain = terrain;
		this.x = x;
		this.z = z;
		this.radius = radius;
		this.height = height;
		for (int dx = -radius; dx <= radius; dx++) {
			for (int dz = -radius; dz <= radius; dz++) {
				if (round(dx, dz)) {
					boolean open = round(dx - 1, dz) && round(dx + 1, dz) && round(dx, dz - 1) && round(dx, dz + 1);
					(open ? inside : wall).add(new BlockPos(x + dx, 0, z + dz));
				}
			}
		}
	}

	private boolean round(int dx, int dz) {
		return dx * dx + dz * dz <= radius * radius + 1;
	}

	/** Those in the land the player can see. */
	static List<Spike> find(Terrain terrain) {
		List<Spike> spikes = new ArrayList<>();
		for (int i = 0; i < COUNT; i++) {
			// Calculated the way the game does it, down to the rounding.
			double angle = 2 * (-Math.PI + Math.PI / 10 * i);
			int x = (int) Math.floor(CIRCLE * Math.cos(angle));
			int z = (int) Math.floor(CIRCLE * Math.sin(angle));
			Spike spike = terrain.loaded(new BlockPos(x, 0, z)) ? at(terrain, x, z) : null;
			if (spike != null) {
				spikes.add(spike);
			}
		}
		return spikes;
	}

	private static Spike at(Terrain terrain, int x, int z) {
		for (int size = 0; size < COUNT; size++) {
			if (terrain.state(new BlockPos(x, LOWEST_TOP + HIGHER * size, z)).is(Blocks.BEDROCK)) {
				return new Spike(terrain, x, z, THINNEST + size / 3, LOWEST_TOP + HIGHER * size);
			}
		}
		return null;
	}

	/** In this column and between the bottom of the world and the top of the pillar. */
	boolean holds(BlockPos pos) {
		return round(pos.getX() - x, pos.getZ() - z) && pos.getY() < height && pos.getY() >= terrain.level.getMinY();
	}

	/** Not in the wall, whatever the height. */
	boolean within(BlockPos pos) {
		return inside.contains(pos.atY(0));
	}

	boolean middle(BlockPos pos) {
		return pos.getX() == x && pos.getZ() == z;
	}

	/** The player is on it or in it, and can go on from there. */
	boolean has(BlockPos feet) {
		return within(feet) && feet.getY() <= height && feet.getY() > terrain.level.getMinY();
	}

	int perLayer() {
		return inside.size();
	}

	boolean obsidian(BlockPos pos) {
		return terrain.state(pos).is(Blocks.OBSIDIAN);
	}

	/** What there is to dig in one layer. */
	List<BlockPos> layer(int y) {
		List<BlockPos> left = new ArrayList<>();
		for (BlockPos column : inside) {
			BlockPos pos = column.atY(y);
			// Nothing goes that has a hole below it down there. Somebody may have been at it from the outside. Higher up it falls into the hollow part.
			if (obsidian(pos) && (falls && y > DEEP || !terrain.passable(pos.below()))) {
				left.add(pos);
			}
		}
		return left;
	}

	/** The last layer that may go. */
	int lowest() {
		int lowest = terrain.level.getMinY() + FLOOR;
		for (int y = Math.min(DEEP, height - 1); y >= lowest - 1; y--) {
			for (BlockPos column : wall) {
				if (terrain.passable(column.atY(y))) {
					return y + 2;
				}
			}
		}
		return lowest;
	}

	/** Blocks it still gives, from this height down. */
	int left(int from) {
		int left = 0;
		for (int y = lowest(); y <= Math.min(from, height - 1); y++) {
			left += layer(y).size();
		}
		return left;
	}

	boolean crystal() {
		return !terrain.level.getEntitiesOfClass(EndCrystal.class, new AABB(x - radius, height - 2, z - radius, x + radius + 1, height + 5, z + radius + 1)).isEmpty();
	}

	/** The way down to it is free from above. */
	private boolean open(BlockPos column, int down) {
		for (int y = height + 3; y >= down; y--) {
			if (!terrain.airy(column.atY(y))) {
				return false;
			}
		}
		return true;
	}

	/** Where to come down from the air, beside the highest block that is left, or null: two of them wear a cage of iron bars. */
	BlockPos landing() {
		BlockPos best = null;
		for (BlockPos column : inside) {
			// Over the middle there is bedrock, and often a fire on it.
			if (middle(column)) {
				continue;
			}
			int y = Math.min(height, terrain.level.getMaxY());
			while (y > terrain.level.getMinY() && terrain.passable(column.atY(y - 1))) {
				y--;
			}
			BlockPos feet = column.atY(y);
			if (terrain.lands(feet) && has(feet) && open(column, y) && (best == null || y > best.getY() || y == best.getY() && away(feet) < away(best))) {
				best = feet;
			}
		}
		return best;
	}

	private int away(BlockPos pos) {
		return Math.abs(pos.getX() - x) + Math.abs(pos.getZ() - z);
	}

	/** The highest layer to begin with from there: with a ceiling of obsidian over the head it is the one below that. */
	int top(BlockPos feet) {
		for (int y = feet.getY() + 2; y < height; y++) {
			if (layer(y).size() == inside.size()) {
				return y - 1;
			}
		}
		return height - 1;
	}

	/** On the ground right outside, the side closest to the player, or null. */
	BlockPos foot(BlockPos from) {
		BlockPos best = null;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos column = new BlockPos(x, 0, z).relative(side, radius + 1);
			for (int y = GROUND_HIGH; y >= GROUND_LOW; y--) {
				BlockPos feet = column.atY(y);
				if (terrain.floor(feet.below())) {
					if (terrain.passable(feet) && terrain.passable(feet.above()) && (best == null || feet.distSqr(from) < best.distSqr(from))) {
						best = feet;
					}
					break;
				}
			}
		}
		return best;
	}

	/** The block of the inside straight behind the wall from there. */
	BlockPos behind(BlockPos foot) {
		int steps = radius + 1 - 2;
		int dx = Integer.signum(foot.getX() - x);
		int dz = Integer.signum(foot.getZ() - z);
		return new BlockPos(x + dx * (steps), foot.getY(), z + dz * (steps));
	}

	/** One of the few columns between the middle and that side, or right outside. */
	boolean beside(BlockPos foot, BlockPos pos) {
		int dx = Integer.signum(foot.getX() - x);
		int dz = Integer.signum(foot.getZ() - z);
		int along = (pos.getX() - x) * dx + (pos.getZ() - z) * dz;
		int across = (pos.getX() - x) * dz + (pos.getZ() - z) * dx;
		return Math.abs(across) <= 1 && along >= radius - 2 && along <= radius + 2;
	}

	@Override
	public String toString() {
		return x + " " + z + ", radius " + radius + ", top " + height;
	}
}
