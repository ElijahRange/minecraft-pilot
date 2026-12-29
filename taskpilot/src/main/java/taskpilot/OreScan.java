package taskpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Remembers where one kind of ore is in the chunks the game has loaded. It reads block states, so it does not matter
 * which resource pack is on. Only a little is read each tick, nearest chunks first, and everything is read again now and
 * then to notice changes.
 */
final class OreScan {
	private static final long NANOS_PER_TICK = 2_000_000;
	private static final int LOOK_FOR_CHUNKS = 20;
	private static final int NEARBY = 8;
	/** Servers that hide ore can send thousands of fakes, so there is a limit on how many are remembered. */
	private static final int MAX_PER_SECTION = 256;
	private static final int MAX_TOTAL = 100_000;
	/** No ore, but found and dug like one. In an ice cave a quarter of all rock is calcite. */
	static final String CALCITE = "calcite";
	private static final int ALL_OF_SECTION = 4096;

	private final Terrain terrain;
	private final int most;
	private final Set<Block> kinds = new HashSet<>();
	/** Chunk to the ore in each of its sections. The chunk that was read longest ago comes first. */
	private final Map<Long, List<List<BlockPos>>> known = new LinkedHashMap<>();
	private final ArrayDeque<Long> unread = new ArrayDeque<>();
	private int total;
	private int ticks;
	private int changes;
	private long slowest;

	OreScan(Terrain terrain, String ore) {
		this.terrain = terrain;
		this.most = ore.equals(CALCITE) ? ALL_OF_SECTION : MAX_PER_SECTION;
		for (Block block : BuiltInRegistries.BLOCK) {
			String id = BuiltInRegistries.BLOCK.getKey(block).getPath();
			if (matches(id, ore)) {
				kinds.add(block);
			}
		}
	}

	/** Covers the deepslate and nether variants too. Netherite comes from ancient debris. */
	static boolean matches(String id, String ore) {
		return ore.equals(CALCITE) ? id.equals(CALCITE) : id.equals(ore + "_ore") || id.endsWith("_" + ore + "_ore") || (ore.equals(MineTask.NETHERITE) && id.equals("ancient_debris"));
	}

	boolean isOre(BlockState state) {
		return kinds.contains(state.getBlock());
	}

	void tick() {
		long start = System.nanoTime();
		if (ticks % LOOK_FOR_CHUNKS == 0) {
			findChunks();
		}
		if (ticks % NEARBY == 0) {
			readNearby();
		}
		if (unread.isEmpty()) {
			// Everything has been read once, so go over the oldest one again.
			if (ticks % 2 == 0 && !known.isEmpty()) {
				read(known.keySet().iterator().next());
			}
		}
		while (!unread.isEmpty() && System.nanoTime() - start < NANOS_PER_TICK) {
			read(unread.poll());
		}
		ticks++;
		slowest = Math.max(slowest, System.nanoTime() - start);
	}

	/** Every chunk that was loaded when it last looked has been read. */
	boolean finished() {
		return ticks > 0 && unread.isEmpty();
	}

	/** The chunks closest to the player have been read. */
	boolean started() {
		return finished() || known.size() >= 49;
	}

	/** Goes up whenever ore is found or disappears. */
	int changes() {
		return changes;
	}

	int total() {
		return total;
	}

	int chunks() {
		return known.size();
	}

	/** The longest any tick has taken so far, in milliseconds. */
	double slowestMillis() {
		return slowest / 1e6;
	}

	void forEach(Consumer<BlockPos> action) {
		for (List<List<BlockPos>> sections : known.values()) {
			for (List<BlockPos> section : sections) {
				section.forEach(action);
			}
		}
	}

	/** Known ore at most this many blocks away along each axis. */
	List<BlockPos> within(BlockPos middle, int distance) {
		List<BlockPos> near = new ArrayList<>();
		for (int x = (middle.getX() - distance) >> 4; x <= (middle.getX() + distance) >> 4; x++) {
			for (int z = (middle.getZ() - distance) >> 4; z <= (middle.getZ() + distance) >> 4; z++) {
				for (List<BlockPos> section : known.getOrDefault(ChunkPos.pack(x, z), List.of())) {
					for (BlockPos pos : section) {
						if (pos.distChessboard(middle) <= distance) {
							near.add(pos);
						}
					}
				}
			}
		}
		return near;
	}

	private void findChunks() {
		int middleX = terrain.player.getBlockX() >> 4;
		int middleZ = terrain.player.getBlockZ() >> 4;
		int radius = Minecraft.getInstance().options.getEffectiveRenderDistance() + 1;
		known.entrySet().removeIf(entry -> {
			if (chunk(entry.getKey()) != null) {
				return false;
			}
			count(entry.getValue(), -1);
			return true;
		});
		List<Long> fresh = new ArrayList<>();
		for (int x = middleX - radius; x <= middleX + radius; x++) {
			for (int z = middleZ - radius; z <= middleZ + radius; z++) {
				long key = ChunkPos.pack(x, z);
				if (!known.containsKey(key) && chunk(key) != null) {
					fresh.add(key);
				}
			}
		}
		fresh.sort(Comparator.comparingInt(key -> Math.max(Math.abs(ChunkPos.getX(key) - middleX), Math.abs(ChunkPos.getZ(key) - middleZ))));
		unread.clear();
		unread.addAll(fresh);
	}

	private LevelChunk chunk(long key) {
		return Minecraft.getInstance().level.getChunkSource().getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), ChunkStatus.FULL, false);
	}

	private void read(long key) {
		LevelChunk chunk = chunk(key);
		List<List<BlockPos>> before = known.remove(key);
		if (before != null) {
			count(before, -1);
		}
		if (chunk == null) {
			return;
		}
		List<List<BlockPos>> sections = new ArrayList<>();
		for (int i = 0; i < chunk.getSectionsCount(); i++) {
			sections.add(total < MAX_TOTAL ? readSection(chunk, i) : List.of());
		}
		known.put(key, sections);
		count(sections, 1);
		if (!sections.equals(before)) {
			changes++;
		}
	}

	/** Digging uncovers things, and servers may only send the real blocks then, so the surroundings are read often. */
	private void readNearby() {
		BlockPos feet = terrain.player.blockPosition();
		for (int x = (feet.getX() >> 4) - 1; x <= (feet.getX() >> 4) + 1; x++) {
			for (int z = (feet.getZ() >> 4) - 1; z <= (feet.getZ() >> 4) + 1; z++) {
				long key = ChunkPos.pack(x, z);
				LevelChunk chunk = chunk(key);
				List<List<BlockPos>> sections = known.get(key);
				if (chunk == null || sections == null) {
					continue;
				}
				int middle = chunk.getSectionIndex(feet.getY());
				for (int i = Math.max(0, middle - 1); i <= Math.min(sections.size() - 1, middle + 1); i++) {
					List<BlockPos> before = sections.get(i);
					List<BlockPos> now = readSection(chunk, i);
					if (!now.equals(before)) {
						sections.set(i, now);
						total += now.size() - before.size();
						changes++;
					}
				}
			}
		}
	}

	private List<BlockPos> readSection(LevelChunk chunk, int index) {
		LevelChunkSection section = chunk.getSections()[index];
		// The section's list of block kinds rules most of them out without reading every block.
		if (section.hasOnlyAir() || !section.maybeHas(this::isOre)) {
			return List.of();
		}
		List<BlockPos> ore = new ArrayList<>();
		int minX = chunk.getPos().getMinBlockX();
		int minY = chunk.getSectionYFromSectionIndex(index) << 4;
		int minZ = chunk.getPos().getMinBlockZ();
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					if (isOre(section.getBlockState(x, y, z)) && ore.size() < most) {
						ore.add(new BlockPos(minX + x, minY + y, minZ + z));
					}
				}
			}
		}
		return ore;
	}

	private void count(List<List<BlockPos>> sections, int sign) {
		for (List<BlockPos> section : sections) {
			total += sign * section.size();
		}
	}
}
