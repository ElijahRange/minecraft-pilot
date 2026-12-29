package schematicpilot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Finds patches of rock and soil inside the ground, and plants that grow too far away to stumble on. Tuff only lies below height 0 and
 * calcite in geodes, so from the surface none is ever in the open, but the game knows every block of what is loaded.
 */
final class Veins {
	/** What comes in patches. For stone and deepslate any tunnel will do. */
	static final Set<String> KINDS = Set.of("tuff", "andesite", "diorite", "granite", "calcite", "gravel", "clay");
	/** What it walks further for. */
	static final Set<String> PLANTS = Set.of("sugar_cane", "dead_bush");
	/** What it also flies for, as far as the game sees. All of it lies or grows in the open. */
	static final Set<String> OPEN = Set.of("sand", "red_sand", "sandstone", "red_sandstone", "cactus", "pumpkin", "moss_block", "mud", "dandelion", "poppy", "blue_orchid", "allium",
			"azure_bluet", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip", "oxeye_daisy", "cornflower", "lily_of_the_valley", "lilac", "rose_bush", "peony", "sunflower");
	/** With so many of them close by there is no need to look at the rest of a desert. */
	private static final int MANY = 3000;
	private static final int CHUNKS = 4;
	/** A geode is only in every 24th chunk, and plants take no digging to get to. */
	private static final int FAR_CHUNKS = 8;
	/** For a forest, as far as the game sees. */
	private static final int WOOD_CHUNKS = 12;
	/** Trees stand on the ground, and looking for all kinds of them takes time. So far below the sea there is none. */
	private static final int UNDER_SEA = 15;
	/** Below this lies the lava. */
	private static final int LOWEST = -50;
	/** Fewer than this in one place are not worth the way. */
	private static final int FEW = 6;
	private static final int LOOKED_AT = 60;
	private static final int APART = 6;
	/** What the way there costs besides its length. */
	private static final int SETTING_OUT = 30;

	record Patch(BlockPos middle, List<BlockPos> blocks) { }

	private record Cell(BlockPos middle, double cost) { }

	private Veins() {
	}

	/** Goes through all blocks of a kind around the player, until the visitor has seen enough. Returns whether it has. */
	private static boolean visit(Terrain terrain, Block kind, Predicate<BlockPos> enough) {
		boolean open = OPEN.contains(Rules.name(kind.asItem()));
		boolean plant = open || PLANTS.contains(Rules.name(kind.asItem()));
		boolean tree = kind.defaultBlockState().is(BlockTags.LOGS);
		int far = tree || open || plant && terrain.flies.getAsBoolean() ? WOOD_CHUNKS : plant || kind == Blocks.CALCITE ? FAR_CHUNKS : CHUNKS;
		int lowest = tree || open ? terrain.level.getSeaLevel() - UNDER_SEA : plant ? Integer.MIN_VALUE : LOWEST;
		return visit(terrain, kind, far, lowest, enough);
	}

	private static boolean visit(Terrain terrain, Block kind, int far, int lowest, Predicate<BlockPos> enough) {
		ChunkPos here = ChunkPos.containing(terrain.feet());
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();		for (int ring = 0; ring <= far; ring++) {
			for (int cx = -ring; cx <= ring; cx++) {
				for (int cz = -ring; cz <= ring; cz++) {
					if (Math.max(Math.abs(cx), Math.abs(cz)) != ring) {
						continue;
					}
					ChunkAccess chunk = terrain.level.getChunkSource().getChunk(here.x() + cx, here.z() + cz, ChunkStatus.FULL, false);
					if (chunk == null) {
						continue;
					}
					LevelChunkSection[] sections = chunk.getSections();
					for (int i = 0; i < sections.length; i++) {
						int bottom = terrain.level.getMinSectionY() + i << 4;
						if (bottom + 15 < lowest || sections[i].hasOnlyAir() || !sections[i].maybeHas(s -> s.is(kind))) {
							continue;
						}
						for (int n = 0; n < 4096; n++) {
							int x = n & 15;
							int y = n >> 8;
							int z = n >> 4 & 15;
							if (bottom + y >= lowest && sections[i].getBlockState(x, y, z).is(kind)
									&& enough.test(pos.set((here.x() + cx << 4) + x, bottom + y, (here.z() + cz << 4) + z))) {
								return true;
							}
						}
					}
				}
			}
		}
		return false;
	}

	/** Whether there is any worth going for. Stops at the first few, so that it can be asked often. */
	static boolean any(Terrain terrain, String kind, Predicate<BlockPos> keepOut) {
		int[] count = {0};
		boolean open = OPEN.contains(kind);
		int few = PLANTS.contains(kind) || open ? 1 : FEW;
		return visit(terrain, block(kind), pos -> !keepOut.test(pos) && (!open || Supply.exposed(terrain, pos)) && ++count[0] >= few);
	}

	/**
	 * The patch that costs the least way for what it gives, or null.
	 * @param usable whether a block may be dug and has not been given up yet
	 * @param done where it has been already
	 */
	static Patch best(Terrain terrain, String kind, int wanted, Predicate<BlockPos> usable, Collection<BlockPos> done) {
		Map<BlockPos, List<BlockPos>> cells = new HashMap<>();
		boolean open = OPEN.contains(kind);
		int[] count = {0};
		visit(terrain, block(kind), pos -> {
			if (open && !Supply.exposed(terrain, pos)) {
				return false;
			}
			cells.computeIfAbsent(new BlockPos(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2), c -> new ArrayList<>()).add(pos.immutable());
			return open && ++count[0] >= MANY;
		});
		return best(terrain, cells, wanted, PLANTS.contains(kind) || open ? 1 : FEW, usable, done);
	}

	/** The same far from home, for whatever there is to be had from that land. */
	static Patch best(Terrain terrain, Sources.Source source, int wanted, Predicate<BlockPos> usable, Collection<BlockPos> done) {
		Map<BlockPos, List<BlockPos>> cells = new HashMap<>();
		int[] count = {0};
		visit(terrain, Sources.block(source.block()), source.surface() ? WOOD_CHUNKS : FAR_CHUNKS, Math.max(LOWEST, source.surface() ? terrain.level.getSeaLevel() - UNDER_SEA : source.low() - 16), pos -> {
			if (source.surface() && !Supply.exposed(terrain, pos) || !source.fits(terrain.state(pos))) {
				return false;
			}
			cells.computeIfAbsent(new BlockPos(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2), c -> new ArrayList<>()).add(pos.immutable());
			return ++count[0] >= MANY * 3;
		});
		return best(terrain, cells, wanted, 1, usable, done);
	}

	private static Patch best(Terrain terrain, Map<BlockPos, List<BlockPos>> cells, int wanted, int few, Predicate<BlockPos> usable, Collection<BlockPos> done) {
		BlockPos feet = terrain.feet();
		List<Cell> order = new ArrayList<>();
		cells.keySet().forEach(cell -> {
			BlockPos middle = new BlockPos((cell.getX() << 2) + 2, (cell.getY() << 2) + 1, (cell.getZ() << 2) + 2);
			if (done.stream().noneMatch(d -> d.distSqr(middle) < APART * APART)) {
				int there = around(cell).stream().mapToInt(c -> cells.getOrDefault(c, List.of()).size()).sum();
				order.add(new Cell(middle, way(feet, middle) / Math.min(wanted, there)));
			}
		});
		order.sort(Comparator.comparingDouble(Cell::cost));
		for (Cell cell : order.subList(0, Math.min(order.size(), LOOKED_AT))) {
			BlockPos at = new BlockPos(cell.middle.getX() >> 2, cell.middle.getY() >> 2, cell.middle.getZ() >> 2);
			List<BlockPos> blocks = around(at).stream().flatMap(c -> cells.getOrDefault(c, List.of()).stream()).filter(usable).toList();
			if (blocks.size() >= Math.min(wanted, few)) {
				return new Patch(cell.middle, blocks);
			}
		}
		return null;
	}

	/** Part of a tree that grew there, and not of a house: with leaves around it that nobody has placed. */
	static boolean grown(Terrain terrain, BlockPos log) {
		for (BlockPos pos : BlockPos.betweenClosed(log.offset(-2, 0, -2), log.offset(2, 4, 2))) {
			BlockState state = terrain.state(pos);
			if (state.is(BlockTags.LEAVES) && terrain.natural(state)) {
				return true;
			}
		}
		return false;
	}

	/** Gravel or sand right on top of it comes down after it. */
	static boolean loose(Terrain terrain, BlockPos pos) {
		return terrain.state(pos.above()).getBlock() instanceof FallingBlock;
	}

	private static double way(BlockPos from, BlockPos to) {
		double dx = Math.abs(from.getX() - to.getX());
		double dz = Math.abs(from.getZ() - to.getZ());
		// A step down is a step ahead as well.
		return SETTING_OUT + Math.max(Math.max(dx, dz) + 0.4 * Math.min(dx, dz), 1.5 * Math.abs(from.getY() - to.getY()));
	}

	private static List<BlockPos> around(BlockPos cell) {
		List<BlockPos> around = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(cell.offset(-1, -1, -1), cell.offset(1, 1, 1))) {
			around.add(pos.immutable());
		}
		return around;
	}

	private static Block block(String kind) {
		return Block.byItem(Rules.item(kind));
	}
}
