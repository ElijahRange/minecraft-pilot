package taskpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;

/**
 * Finds end cities without the seed. The game puts at most one into every square of 20 x 20 chunks, and always into the
 * same corner of 9 x 9 chunks. So only those corners have to be looked at, and a city shows as soon as its land loads.
 */
final class EndSearch {
	private static final int SQUARE = 20;
	private static final int CORNER = 9;
	/** The foot of a city can reach a little out of its corner. */
	private static final int SHIFT = 5;
	private static final int VIEW = 14;
	private static final int AT_ONCE = 24;
	private static final int FAR = 5;
	private static final int GOALS = 8;
	/** No city is wider than this many chunks to one side. */
	private static final int WIDE = 9;
	/** The ship hangs in the air a few chunks away from its tower. */
	private static final int GAP = 3;
	private static final int ON_GROUND = 8;

	/** What there is of a city in one chunk. spot: the middle of its lowest layer. */
	private record Part(BlockPos spot, int top, boolean grounded, List<BlockPos> chests) {
	}

	private final Level level;
	private final EndMemory memory;
	/** Read by the thread that plans the way. */
	private final Map<Long, Boolean> land = new ConcurrentHashMap<>();
	private final Map<Long, Part> parts = new HashMap<>();
	private final Set<Long> scanned = new HashSet<>();
	private boolean settled;

	EndSearch(Level level, EndMemory memory) {
		this.level = level;
		this.memory = memory;
		memory.done.forEach(key -> {
			String[] n = key.split(",");
			memory.seen.add(square(Integer.parseInt(n[0]) >> 4, Integer.parseInt(n[1]) >> 4));
		});
	}

	private static String square(int chunkX, int chunkZ) {
		return Math.floorDiv(chunkX + SHIFT, SQUARE) + "," + Math.floorDiv(chunkZ + SHIFT, SQUARE);
	}

	private static String square(BlockPos pos) {
		return square(pos.getX() >> 4, pos.getZ() >> 4);
	}

	/** A place to look at, not a city that is there. */
	static boolean guess(EndMap.City city) {
		return city.box() == null;
	}

	void finished(EndMap.City city) {
		memory.seen.add(square(city.base()));
	}

	boolean open(EndMap.City city) {
		return !memory.seen.contains(square(city.base()));
	}

	/** Everything around that is loaded has been looked at. */
	boolean settled() {
		return settled;
	}

	int at(int cx, int cz) {
		Boolean known = land.get(ChunkPos.pack(cx, cz));
		return known == null ? 0 : known ? 1 : -1;
	}

	/** Every tick: takes in the land that has loaded since. */
	void scan(BlockPos from) {
		int left = AT_ONCE;
		for (int x = (from.getX() >> 4) - VIEW; x <= (from.getX() >> 4) + VIEW && left > 0; x++) {
			for (int z = (from.getZ() >> 4) - VIEW; z <= (from.getZ() >> 4) + VIEW && left > 0; z++) {
				if (scanned.contains(ChunkPos.pack(x, z))) {
					continue;
				}
				LevelChunk chunk = level.getChunkSource().getChunk(x, z, false);
				if (chunk != null) {
					scanned.add(ChunkPos.pack(x, z));
					take(chunk, x, z);
					left--;
				}
			}
		}
		settled = left == AT_ONCE;
	}

	private void take(LevelChunk chunk, int x, int z) {
		for (int dx = 0; dx < 16; dx += EndMap.CELL) {
			for (int dz = 0; dz < 16; dz += EndMap.CELL) {
				int height = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, dx + EndMap.CELL / 2, dz + EndMap.CELL / 2);
				land.put(EndMap.cell(new BlockPos((x << 4) + dx, 0, (z << 4) + dz)), height > 16);
			}
		}
		Part part = part(chunk, x << 4, z << 4);
		if (part != null) {
			parts.put(ChunkPos.pack(x, z), part);
		}
	}

	private static boolean purpur(BlockState state) {
		return state.is(Blocks.PURPUR_BLOCK) || state.is(Blocks.PURPUR_PILLAR);
	}

	private Part part(LevelChunk chunk, int x0, int z0) {
		int low = Integer.MAX_VALUE;
		int top = 0;
		int sumX = 0;
		int sumZ = 0;
		int count = 0;
		LevelChunkSection[] sections = chunk.getSections();
		for (int i = 0; i < sections.length; i++) {
			if (sections[i].hasOnlyAir() || !sections[i].maybeHas(EndSearch::purpur)) {
				continue;
			}
			int y0 = level.getSectionYFromSectionIndex(i) << 4;
			for (int y = 0; y < 16; y++) {
				for (int x = 0; x < 16; x++) {
					for (int z = 0; z < 16; z++) {
						if (!purpur(sections[i].getBlockState(x, y, z))) {
							continue;
						}
						top = Math.max(top, y0 + y);
						if (y0 + y < low) {
							low = y0 + y;
							sumX = 0;
							sumZ = 0;
							count = 0;
						}
						if (y0 + y == low) {
							sumX += x;
							sumZ += z;
							count++;
						}
					}
				}
			}
		}
		if (count == 0) {
			return null;
		}
		BlockPos spot = new BlockPos(x0 + sumX / count, low, z0 + sumZ / count);
		boolean grounded = false;
		for (int down = 1; down <= ON_GROUND && !grounded; down++) {
			grounded = level.getBlockState(spot.below(down)).is(Blocks.END_STONE);
		}
		List<BlockPos> chests = new ArrayList<>();
		for (BlockPos pos : chunk.getBlockEntities().keySet()) {
			BlockState state = level.getBlockState(pos);
			// The city's own chests all stand alone. Two side by side are somebody's.
			if (state.is(Blocks.CHEST) && state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
				chests.add(pos.immutable());
			}
		}
		return new Part(spot, top, grounded, chests);
	}

	/** Cities in sight that are not finished. If there are none, the places nearby where one could be. */
	List<EndMap.City> goals(BlockPos from) {
		int sx = Math.floorDiv((from.getX() >> 4) + SHIFT, SQUARE);
		int sz = Math.floorDiv((from.getZ() >> 4) + SHIFT, SQUARE);
		List<EndMap.City> cities = new ArrayList<>();
		List<EndMap.City> guesses = new ArrayList<>();
		for (int x = sx - FAR; x <= sx + FAR; x++) {
			for (int z = sz - FAR; z <= sz + FAR; z++) {
				if (memory.seen.contains(x + "," + z)) {
					continue;
				}
				BlockPos middle = new BlockPos((x * SQUARE + CORNER / 2) * 16 + 8, 0, (z * SQUARE + CORNER / 2) * 16 + 8);
				if (Math.hypot(middle.getX(), middle.getZ()) < EndMap.OUTER + 100) {
					continue;
				}
				int looked = 0;
				Part foot = null;
				for (int cx = x * SQUARE - 1; cx <= x * SQUARE + CORNER; cx++) {
					for (int cz = z * SQUARE - 1; cz <= z * SQUARE + CORNER; cz++) {
						boolean inside = cx >= x * SQUARE && cx < x * SQUARE + CORNER && cz >= z * SQUARE && cz < z * SQUARE + CORNER;
						looked += inside && scanned.contains(ChunkPos.pack(cx, cz)) ? 1 : 0;
						Part part = parts.get(ChunkPos.pack(cx, cz));
						if (part != null && part.grounded() && (foot == null || part.spot().getY() < foot.spot().getY())) {
							foot = part;
						}
					}
				}
				if (foot != null) {
					cities.add(look(foot.spot()));
				} else if (looked == CORNER * CORNER) {
					memory.seen.add(x + "," + z);
				} else {
					guesses.add(new EndMap.City(middle, List.of(), List.of(), List.of(), null, null));
				}
			}
		}
		List<EndMap.City> goals = cities.isEmpty() ? guesses : cities;
		goals.sort(Comparator.comparingDouble(c -> guess(c) ? EndMap.detour(from, c.base()) : c.distance(from)));
		return List.copyOf(goals.subList(0, Math.min(GOALS, goals.size())));
	}

	/** A city as far as it has loaded. In place of the shulkers it has a spot in every part, so that all of it gets a visit. */
	EndMap.City look(BlockPos base) {
		int x0 = base.getX() >> 4;
		int z0 = base.getZ() >> 4;
		Set<Long> seen = new HashSet<>();
		ArrayDeque<int[]> open = new ArrayDeque<>();
		open.add(new int[] {x0, z0});
		seen.add(ChunkPos.pack(x0, z0));
		List<BlockPos> spots = new ArrayList<>();
		List<BlockPos> chests = new ArrayList<>();
		BoundingBox box = new BoundingBox(base);
		while (!open.isEmpty()) {
			int[] at = open.poll();
			Part part = parts.get(ChunkPos.pack(at[0], at[1]));
			if (part != null) {
				spots.add(part.spot());
				chests.addAll(part.chests());
				box = BoundingBox.encapsulating(box, BoundingBox.fromCorners(new BlockPos(at[0] << 4, part.spot().getY(), at[1] << 4),
						new BlockPos((at[0] << 4) + 15, part.top(), (at[1] << 4) + 15)));
			} else if (at[0] != x0 || at[1] != z0) {
				continue;
			}
			for (int dx = -GAP; dx <= GAP; dx++) {
				for (int dz = -GAP; dz <= GAP; dz++) {
					int x = at[0] + dx;
					int z = at[1] + dz;
					if (Math.max(Math.abs(x - x0), Math.abs(z - z0)) <= WIDE && seen.add(ChunkPos.pack(x, z))) {
						open.add(new int[] {x, z});
					}
				}
			}
		}
		BlockPos elytra = level.getEntitiesOfClass(ItemFrame.class, AABB.of(box).inflate(2), f -> Bag.id(f.getItem()).equals("elytra")).stream()
				.findFirst().map(f -> f.blockPosition().immutable()).orElse(null);
		return new EndMap.City(base, List.copyOf(spots), List.copyOf(chests), List.of(), elytra, box);
	}
}