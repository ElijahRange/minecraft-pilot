package taskpilot;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.levelgen.Heightmap;

/** The bed, and the chests, crafting table and furnace around it. Without a bed, a chest marks the spot. */
final class Base {
	private static final int AROUND = 8;
	private static final int AROUND_Y = 4;
	private static final int BELOW_SURFACE = 14;
	/** Down beside the pit, only this much above and below it belongs to the base. */
	private static final int STOREY = 5;

	final BlockPos middle;
	/** Down in the wall of the pit, so the way there doesn't lead over the surface. */
	final boolean deep;
	final List<BlockPos> chests = new ArrayList<>();
	/** Chests with a solid block on top. The game doesn't open those. */
	private int covered;
	BlockPos bed;
	/** The same for the bed. It can be down there while the chests are at the surface. */
	boolean bedDeep;
	BlockPos table;
	BlockPos furnace;
	private final Terrain terrain;
	private final Area area;

	private Base(Terrain terrain, BlockPos middle, Area area) {
		this.terrain = terrain;
		this.middle = middle;
		this.area = area;
		this.deep = Deep.is(terrain, area, middle);
		scan();
	}

	/**
	 * The bed near the surface closest to the area, or else one further down with chests around it, or else the closest
	 * chest near the surface, or else just the bed further down. Null when there is none of them.
	 */
	static Base find(Terrain terrain, Area area, int margin) {
		BlockPos around = area.middle();
		BlockPos bed = null;
		BlockPos chest = null;
		for (int x = area.minX - margin; x <= area.maxX() + margin; x++) {
			for (int z = area.minZ - margin; z <= area.maxZ() + margin; z++) {
				if (area.contains(new BlockPos(x, 0, z))) {
					continue;
				}
				int y = terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1;
				for (int down = 0; down < BELOW_SURFACE; down++) {
					BlockPos pos = new BlockPos(x, y - down, z);
					BlockState state = terrain.state(pos);
					if (state.is(BlockTags.BEDS) && closer(pos, bed, around)) {
						bed = pos;
					} else if (chest(state) && closer(pos, chest, around)) {
						chest = pos;
					}
				}
			}
		}
		BlockPos below = bed != null ? null : Deep.bed(terrain, area);
		if (below != null) {
			Base base = new Base(terrain, below, area);
			if (chest == null || !base.chests.isEmpty()) {
				return base;
			}
		}
		BlockPos middle = bed != null ? bed : chest;
		return middle == null ? null : new Base(terrain, middle, area);
	}

	private static boolean closer(BlockPos pos, BlockPos best, BlockPos to) {
		return best == null || pos.distSqr(to) < best.distSqr(to);
	}

	private static boolean chest(BlockState state) {
		String id = Terrain.id(state);
		return id.equals("chest") || id.equals("barrel");
	}

	/** Looks again at what is there. Does nothing from too far away to see it. */
	void scan() {
		if (!terrain.loaded(middle)) {
			return;
		}
		bed = null;
		table = null;
		furnace = null;
		chests.clear();
		covered = 0;
		for (BlockPos spot : BlockPos.betweenClosed(middle.offset(-AROUND, -AROUND_Y, -AROUND), middle.offset(AROUND, AROUND_Y, AROUND))) {
			if (area.contains(spot)) {
				continue;
			}
			BlockPos pos = spot.immutable();
			BlockState state = terrain.state(pos);
			String id = Terrain.id(state);
			if (state.is(BlockTags.BEDS) && closer(pos, bed, middle)) {
				bed = pos;
			} else if (id.equals("crafting_table") && closer(pos, table, middle)) {
				table = pos;
			} else if (id.equals("furnace") && closer(pos, furnace, middle)) {
				furnace = pos;
			} else if (chest(state) && covered(pos, state)) {
				covered++;
			} else if (chest(state) && !otherHalfListed(pos, state)) {
				chests.add(pos);
			}
		}
		chests.sort((a, b) -> Double.compare(a.distSqr(middle), b.distSqr(middle)));
		if (bed == null) {
			bed = Deep.bed(terrain, area);
		}
		bedDeep = bed != null && Deep.is(terrain, area, bed);
	}

	/** Whether this is the ground it stands on. */
	boolean holds(BlockPos pos, int radius) {
		return holds(pos, middle, deep, radius) || (bedDeep && holds(pos, bed, true, radius));
	}

	private static boolean holds(BlockPos pos, BlockPos spot, boolean deep, int radius) {
		return PathSearch.flat(pos, spot) <= radius && (!deep || Math.abs(pos.getY() - spot.getY()) <= STOREY);
	}

	private boolean covered(BlockPos pos, BlockState state) {
		if (!(state.getBlock() instanceof ChestBlock)) {
			return false;
		}
		return ChestBlock.isChestBlockedAt(terrain.level, pos)
				|| state.getValue(ChestBlock.TYPE) != ChestType.SINGLE && ChestBlock.isChestBlockedAt(terrain.level, pos.relative(ChestBlock.getConnectedDirection(state)));
	}

	private boolean otherHalfListed(BlockPos pos, BlockState state) {
		return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
				&& chests.contains(pos.relative(ChestBlock.getConnectedDirection(state)));
	}

	/** Slots of all the chests. A double chest has twice as many. */
	int slots() {
		return chests.stream().mapToInt(pos -> terrain.state(pos).getBlock() instanceof ChestBlock && terrain.state(pos).getValue(ChestBlock.TYPE) != ChestType.SINGLE ? 54 : 27).sum();
	}

	boolean hasBed() {
		return bed != null && (!terrain.loaded(bed) || terrain.state(bed).is(BlockTags.BEDS));
	}

	String describe() {
		List<String> parts = new ArrayList<>();
		parts.add(bed != null ? "bed at " + bed.toShortString() : "no bed");
		parts.add((chests.isEmpty() ? "no chest" : chests.size() + (chests.size() == 1 ? " chest" : " chests")) + (covered > 0 ? " (others can't be opened, because of the block on top of them)" : ""));
		parts.add(table != null ? "a crafting table" : "no crafting table (it makes one when needed)");
		parts.add(furnace != null ? "a furnace" : "no furnace");
		return "Base: " + String.join(", ", parts) + ".";
	}
}
