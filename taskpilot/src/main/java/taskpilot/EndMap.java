package taskpilot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;

/** Where the end cities of a seed are and how to get to them, worked out with the game's own generator. Slow, so only on its own thread. */
final class EndMap {
	/** Closer to the middle there is nothing but the dragon's island and the void around it. */
	static final int OUTER = 1000;
	static final int CELL = 8;
	/** Crossing the void takes blocks that have to be dug first. */
	private static final double VOID_COST = 5;
	private static final double UNKNOWN_COST = 2.5;
	private static final int MAX_CELLS = 60000;
	/** What a block further away from the middle of the End is worth, in blocks of the way there. */
	private static final double OUTWARD = 0.6;
	/** A city this close is done first, wherever it is. */
	private static final int BESIDE = 250;
	/** So far back towards the middle it only goes when there is nothing else. */
	private static final int BACK = 100;
	/** How far it looks for a city when there is none closer. */
	static final int FARTHEST = 6400;
	private static final LevelHeightAccessor HEIGHT = LevelHeightAccessor.create(0, 256);
	private static final ExecutorService WORK = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "TaskPilot end map");
		thread.setDaemon(true);
		return thread;
	});
	/** Only used on that thread. */
	private static EndMap last;

	/** vaults: ender chests. elytra: where the frame hangs in the ship, or null when there is no ship. */
	record City(BlockPos base, List<BlockPos> shulkers, List<BlockPos> chests, List<BlockPos> vaults, BlockPos elytra, BoundingBox box) {
		String key() {
			return base.getX() + "," + base.getZ();
		}

		double distance(BlockPos from) {
			return Math.hypot(base.getX() - from.getX(), base.getZ() - from.getZ());
		}
	}

	/** way: places to pass, at height 0. blocks: how many it takes to get there. */
	record Leg(City city, List<BlockPos> way, int blocks, int length) {
	}

	/** What is in a cell: 1 for land, -1 for void, 0 when nobody has seen it. */
	interface Ground {
		int at(int cx, int cz);
	}

	private record Spot(int x, int z, double cost, long from) {
	}

	private final long seed;
	private final HolderLookup.Provider lookup;
	private final ChunkGenerator generator;
	private final RandomState random;
	private final Climate.Sampler sampler;
	private final NoiseBiomeResolver biomes;
	private final StructureTemplateManager templates;
	private final Structure structure;
	private final RandomSpreadStructurePlacement placement;
	private final Map<Long, Optional<City>> known = new HashMap<>();
	private final Map<Long, Boolean> land = new HashMap<>();

	private EndMap(long seed) throws IOException {
		this.seed = seed;
		lookup = VanillaRegistries.createWorldLookup();
		generator = WorldPresets.createNormalWorldDimensions(lookup).get(LevelStem.END).orElseThrow().generator();
		random = RandomState.createForGenerator(lookup.lookupOrThrow(Registries.NOISE), seed, generator, HEIGHT);
		sampler = random.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
		biomes = generator.getBiomeSource().createUncachedResolver(random);
		structure = lookup.lookupOrThrow(Registries.STRUCTURE).getOrThrow(BuiltinStructures.END_CITY).value();
		placement = (RandomSpreadStructurePlacement) lookup.lookupOrThrow(Registries.STRUCTURE_SET).getOrThrow(BuiltinStructureSets.END_CITIES).value().placement();
		// The game only reads building parts for a saved world, so it gets an empty one that is gone right away.
		Path folder = Files.createTempDirectory("taskpilot-end");
		try (LevelStorageSource.LevelStorageAccess access = LevelStorageSource.createDefault(folder).createAccess("none")) {
			var data = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(ServerPacksSource.createVanillaPackSource().fullResources()));
			templates = new StructureTemplateManager(data, access, DataFixers.getDataFixer(), BuiltInRegistries.BLOCK);
		}
		try (Stream<Path> files = Files.walk(folder)) {
			for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(file);
			}
		}
	}

	/** Runs something with the map of a seed, away from the game's own thread. */
	/** Another version of the mod has taken over. */
	static void end() {
		WORK.shutdownNow();
	}

	static <T> CompletableFuture<T> ask(long seed, Function<EndMap, T> question) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				if (last == null || last.seed != seed) {
					last = new EndMap(seed);
				}
			} catch (IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
			return question.apply(last);
		}, WORK);
	}

	/** Something that needs no seed, on the same thread. */
	static <T> CompletableFuture<T> work(Supplier<T> question) {
		return CompletableFuture.supplyAsync(question, WORK);
	}

	/** All cities within a distance, the nearest first. */
	List<City> around(BlockPos from, int radius) {
		int step = placement.spacing();
		int left = Math.floorDiv((from.getX() - radius) >> 4, step);
		int right = Math.floorDiv((from.getX() + radius) >> 4, step);
		int top = Math.floorDiv((from.getZ() - radius) >> 4, step);
		int bottom = Math.floorDiv((from.getZ() + radius) >> 4, step);
		List<City> found = new ArrayList<>();
		for (int x = left; x <= right; x++) {
			for (int z = top; z <= bottom; z++) {
				ChunkPos chunk = placement.getPotentialStructureChunk(seed, x * step, z * step);
				known.computeIfAbsent(chunk.pack(), k -> Optional.ofNullable(city(chunk)))
						.filter(c -> c.distance(from) <= radius).ifPresent(found::add);
			}
		}
		found.sort(Comparator.comparingDouble(c -> c.distance(from)));
		return found;
	}

	/** How far out in the End a place is. */
	static double out(BlockPos pos) {
		return Math.hypot(pos.getX(), pos.getZ());
	}

	/** What speaks against going there next: the way, less what it gets further out by it. */
	static double detour(BlockPos from, BlockPos to) {
		double far = Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ());
		return far < BESIDE ? far / 100 : far - OUTWARD * (out(to) - out(from));
	}

	/** The same for a search over the ground, in cells and never below 0. */
	static double inward(BlockPos from, BlockPos to, int radius) {
		double far = Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ());
		return far < BESIDE ? 0 : OUTWARD * Math.max(0, out(from) + radius - out(to)) / CELL;
	}

	/** The next city for somebody who flies and never comes back: always further out. reach: how far they can fly. One beyond that only if there is no other. */
	City onward(BlockPos from, Set<String> done, double reach) {
		for (int radius = EndTask.RADIUS; ; radius *= 2) {
			List<City> open = around(from, radius).stream().filter(c -> !done.contains(c.key())).sorted(Comparator.comparingDouble(c -> detour(from, c.base()))).toList();
			List<City> near = open.stream().filter(c -> c.distance(from) <= reach).toList();
			City best = near.stream().filter(c -> c.distance(from) < BESIDE || out(c.base()) > out(from) - BACK).findFirst().orElse(null);
			if (best != null) {
				return best;
			}
			if (radius >= FARTHEST || radius >= reach) {
				return !near.isEmpty() ? near.getFirst() : open.isEmpty() ? null : open.stream().min(Comparator.comparingDouble(c -> c.distance(from))).orElse(null);
			}
		}
	}

	/** Several cities in a row for somebody who flies. */
	List<Leg> flights(BlockPos from, Set<String> done, double reach, int count) {
		Set<String> skip = new HashSet<>(done);
		List<Leg> flights = new ArrayList<>();
		BlockPos at = from;
		while (flights.size() < count) {
			City city = onward(at, skip, reach);
			if (city == null) {
				break;
			}
			flights.add(new Leg(city, List.of(), 0, (int) city.distance(at)));
			skip.add(city.key());
			at = city.base();
		}
		return flights;
	}

	private City city(ChunkPos chunk) {
		var context = new Structure.GenerationContext(lookup, generator, generator.getBiomeSource(), sampler, random, templates, seed, chunk, HEIGHT, EndMap::fits);
		List<StructurePiece> pieces = structure.findValidGenerationPoint(context).map(stub -> stub.getPiecesBuilder().build().pieces()).orElse(List.of());
		if (pieces.isEmpty()) {
			return null;
		}
		List<BlockPos> shulkers = new ArrayList<>();
		List<BlockPos> chests = new ArrayList<>();
		List<BlockPos> vaults = new ArrayList<>();
		BlockPos elytra = null;
		for (StructurePiece piece : pieces) {
			if (!(piece instanceof TemplateStructurePiece part)) {
				continue;
			}
			part.template().filterBlocks(part.templatePosition(), part.placeSettings(), Blocks.ENDER_CHEST).forEach(info -> vaults.add(info.pos()));
			for (StructureTemplate.StructureBlockInfo info : part.template().filterBlocks(part.templatePosition(), part.placeSettings(), Blocks.STRUCTURE_BLOCK)) {
				String mark = info.nbt() == null ? "" : info.nbt().getStringOr("metadata", "");
				if (mark.startsWith("Sentry")) {
					shulkers.add(info.pos());
				} else if (mark.startsWith("Chest")) {
					chests.add(info.pos().below());
				} else if (mark.startsWith("Elytra")) {
					elytra = info.pos();
				}
			}
		}
		BoundingBox box = BoundingBox.encapsulatingBoxes(pieces.stream().map(StructurePiece::getBoundingBox).toList()).orElseThrow();
		BoundingBox first = pieces.getFirst().getBoundingBox();
		BlockPos base = new BlockPos((first.minX() + first.maxX()) / 2, first.minY(), (first.minZ() + first.maxZ()) / 2);
		return new City(base, List.copyOf(shulkers), List.copyOf(chests), List.copyOf(vaults), elytra, box);
	}

	private static boolean fits(Holder<Biome> biome) {
		return biome.is(Biomes.END_HIGHLANDS) || biome.is(Biomes.END_MIDLANDS);
	}

	/** x, z and the height of the ground, -1 for void, at places around the player. For checking a seed. */
	static List<int[]> ground(Level level, BlockPos from) {
		List<int[]> ground = new ArrayList<>();
		for (int dx = -5; dx <= 5; dx++) {
			for (int dz = -5; dz <= 5; dz++) {
				BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(from.getX() + 7 * dx, 0, from.getZ() + 7 * dz);
				if (!level.isLoaded(pos)) {
					continue;
				}
				int y = 150;
				while (y >= 0 && !level.getBlockState(pos.setY(y)).is(Blocks.END_STONE)) {
					y--;
				}
				if (y > 1 && !level.getBlockState(pos.setY(y - 1)).is(Blocks.END_STONE)) {
					// Only one block thick, so it is a bridge somebody has built, and says nothing about the seed.
					continue;
				}
				ground.add(new int[] {pos.getX(), pos.getZ(), y});
			}
		}
		return ground;
	}

	/** Whether the land looks like this seed made it. Null when there is too little of it to tell. */
	Boolean agrees(List<int[]> ground) {
		int land = 0;
		int same = 0;
		for (int[] place : ground) {
			int height = Math.max(-1, generator.getFirstOccupiedHeight(place[0], place[1], Heightmap.Types.WORLD_SURFACE_WG, HEIGHT, random));
			if (height > 0 || place[2] > 0) {
				land++;
				same += Math.abs(height - place[2]) <= 1 ? 1 : 0;
			}
		}
		Pilot.debug("end seed: " + same + " of " + land + " places on land agree");
		return land < 12 ? null : same > land * 0.6;
	}

	/** Whether there is an island in the middle of a cell. */
	boolean land(int cx, int cz) {
		return land.computeIfAbsent(key(cx, cz), k -> {
			int x = cx * CELL + CELL / 2;
			int z = cz * CELL + CELL / 2;
			// Asking for the biome is far quicker, and most of the End is void.
			return !biomes.getNoiseBiome(x >> 2, 16, z >> 2).is(Biomes.SMALL_END_ISLANDS)
					&& generator.getFirstOccupiedHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, HEIGHT, random) > 16;
		});
	}

	private static long key(int cx, int cz) {
		return ChunkPos.pack(cx, cz);
	}

	/** The part of the map a place is in, for remembering where bridges stand. */
	static long cell(BlockPos pos) {
		return key(Math.floorDiv(pos.getX(), CELL), Math.floorDiv(pos.getZ(), CELL));
	}

	/** The next city to go to on foot: one that is cheap to reach, counting blocks and distance, and further out. Null when there is none. */
	Leg next(BlockPos from, Set<String> done, Set<Long> paved, int radius) {
		List<City> open = around(from, radius).stream().filter(c -> !done.contains(c.key())).sorted(Comparator.comparingDouble(c -> detour(from, c.base()))).limit(8).toList();
		return open.isEmpty() ? null : reach(from, open, paved, (x, z) -> land(x, z) ? 1 : -1, c -> inward(from, c.base(), radius));
	}

	/** Several cities in a row, each time the cheapest one from the last. */
	List<Leg> tour(BlockPos from, Set<String> done, Set<Long> paved, int radius, int count) {
		Set<String> skip = new HashSet<>(done);
		Set<Long> bridges = new HashSet<>(paved);
		List<Leg> tour = new ArrayList<>();
		BlockPos at = from;
		while (tour.size() < count) {
			Leg leg = next(at, skip, bridges, radius);
			if (leg == null) {
				break;
			}
			tour.add(leg);
			skip.add(leg.city().key());
			leg.way().forEach(p -> bridges.add(cell(p)));
			at = leg.city().base();
		}
		return tour;
	}

	/** The way to whichever of these is cheapest to reach. extra: what else speaks against one, in parts of the map to walk. */
	static Leg reach(BlockPos from, Collection<City> cities, Set<Long> paved, Ground ground, ToDoubleFunction<City> extra) {
		Map<Long, City> goals = new HashMap<>();
		cities.forEach(c -> goals.putIfAbsent(cell(c.base()), c));
		Map<Long, Spot> settled = new HashMap<>();
		Map<Long, Double> best = new HashMap<>();
		PriorityQueue<Spot> open = new PriorityQueue<>(Comparator.comparingDouble(Spot::cost));
		int sx = Math.floorDiv(from.getX(), CELL);
		int sz = Math.floorDiv(from.getZ(), CELL);
		open.add(new Spot(sx, sz, 0, key(sx, sz)));
		City chosen = null;
		Spot end = null;
		double least = Double.MAX_VALUE;
		while (!open.isEmpty() && settled.size() < MAX_CELLS && open.peek().cost() < least) {
			Spot spot = open.poll();
			long here = key(spot.x(), spot.z());
			if (settled.putIfAbsent(here, spot) != null) {
				continue;
			}
			City city = goals.get(here);
			if (city != null && spot.cost() + extra.applyAsDouble(city) < least) {
				least = spot.cost() + extra.applyAsDouble(city);
				chosen = city;
				end = spot;
			}
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					int x = spot.x() + dx;
					int z = spot.z() + dz;
					long there = key(x, z);
					if (there == here || settled.containsKey(there)) {
						continue;
					}
					int kind = paved.contains(there) ? 1 : ground.at(x, z);
					double cost = spot.cost() + Math.hypot(dx, dz) * (kind > 0 ? 1 : kind < 0 ? VOID_COST : UNKNOWN_COST);
					if (cost < best.getOrDefault(there, Double.MAX_VALUE)) {
						best.put(there, cost);
						open.add(new Spot(x, z, cost, here));
					}
				}
			}
		}
		return chosen == null ? null : leg(chosen, end, settled, paved, ground);
	}

	private static Leg leg(City city, Spot end, Map<Long, Spot> settled, Set<Long> paved, Ground ground) {
		List<BlockPos> way = new ArrayList<>();
		int blocks = 0;
		double length = 0;
		for (Spot spot = end; ; spot = settled.get(spot.from())) {
			way.addFirst(new BlockPos(spot.x() * CELL + CELL / 2, 0, spot.z() * CELL + CELL / 2));
			if (!paved.contains(key(spot.x(), spot.z()))) {
				int kind = ground.at(spot.x(), spot.z());
				blocks += kind > 0 ? 0 : kind < 0 ? CELL : CELL / 2;
			}
			if (way.size() > 1) {
				length += Math.hypot(way.get(0).getX() - way.get(1).getX(), way.get(0).getZ() - way.get(1).getZ());
			}
			if (key(spot.x(), spot.z()) == spot.from()) {
				return new Leg(city, List.copyOf(way), blocks, (int) length);
			}
		}
	}
}
