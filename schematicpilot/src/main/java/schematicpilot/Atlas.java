package schematicpilot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Stream;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;

/**
 * What the land of a seed is like, worked out with the game's own generator and without a server. Slow, so only on its own thread.
 * The way it is done comes from the map of end cities in TaskPilot.
 */
final class Atlas {
	/** So far it looks for land of every kind. */
	static final int FARTHEST = 6400;
	private static final int STEP = 64;
	/** A place counts for more with the same kind of land around it. */
	private static final int AROUND = 48;
	private static final double ROOMY = 60;
	/** Of every kind it knows this many places, so far apart. */
	private static final int PLACES = 4;
	private static final int APART = 320;
	/** So many more rings it goes on after it has found the first few, for a better one. */
	private static final int HIGH = 200;
	/** Where the kinds of land are that lie under others. */
	private static final int[] DEPTHS = {40, 8, -24, -48};
	private static final ExecutorService WORK = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "SchematicPilot atlas");
		thread.setDaemon(true);
		return thread;
	});
	/** This version of the mod is not used any more. */
	static void end() {
		WORK.shutdown();
	}

	/** Only used on that thread. */
	private static final Map<String, Atlas> known = new HashMap<>();

	/** kind: a biome or a structure. y: about where, or how high the land is thought to be. */
	record Place(String kind, BlockPos pos, List<BoundingBox> parts) {
		Place(String kind, BlockPos pos) {
			this(kind, pos, List.of());
		}

		double distance(BlockPos from) {
			return Math.hypot(pos.getX() - from.getX(), pos.getZ() - from.getZ());
		}
	}

	/** The nearest places of every kind there is, around one spot. */
	record Survey(BlockPos centre, Map<String, List<Place>> places) {
		List<Place> of(String kind) {
			return places.getOrDefault(kind, List.of());
		}
	}

	private final long seed;
	private final ResourceKey<Level> dimension;
	private final HolderLookup.Provider lookup;
	private final ChunkGenerator generator;
	private final RandomState random;
	private final LevelHeightAccessor height;
	private final Climate.Sampler sampler;
	private final NoiseBiomeResolver biomes;
	private final ChunkGeneratorStructureState state;
	private StructureTemplateManager templates;
	private final Map<BlockPos, Survey> surveys = new HashMap<>();

	private Atlas(long seed, ResourceKey<Level> dimension) {
		this.seed = seed;
		this.dimension = dimension;
		boolean nether = dimension == Level.NETHER;
		lookup = registries();
		height = nether ? LevelHeightAccessor.create(0, 128) : LevelHeightAccessor.create(-64, 384);
		generator = WorldPresets.createNormalWorldDimensions(lookup).get(nether ? LevelStem.NETHER : LevelStem.OVERWORLD).orElseThrow().generator();
		random = RandomState.createForGenerator(lookup.lookupOrThrow(Registries.NOISE), seed, generator, height);
		sampler = random.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
		biomes = generator.getBiomeSource().createUncachedResolver(random);
		state = ChunkGeneratorStructureState.createForNormal(random, seed, new ChunkPos(0, 0), generator.getBiomeSource(), lookup.lookupOrThrow(Registries.STRUCTURE_SET));
	}

	/** The way the server reads them when it opens a world. The ready-made ones don't know which land a structure goes with. */
	private static HolderLookup.Provider registries() {
		var data = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(ServerPacksSource.createVanillaPackSource().fullResources()));
		var layers = RegistryLayer.createRegistryAccess();
		// Not applied to the game's own lists, those belong to the server it plays on.
		var tags = TagLoader.loadTagsForExistingRegistries(data, layers.getLayer(RegistryLayer.STATIC));
		List<HolderLookup.RegistryLookup<?>> fixed = TagLoader.buildUpdatedLookups(layers.getAccessForLoading(RegistryLayer.WORLD), tags);
		RegistryAccess.Frozen world = RegistryDataLoader.load(data, fixed, RegistryDataLoader.WORLD_REGISTRIES, Runnable::run).join();
		return HolderLookup.Provider.create(Stream.concat(fixed.stream(), world.registries().map(RegistryAccess.RegistryEntry::value)));
	}

	/** Runs something with the map of a seed, away from the game's own thread. */
	static <T> CompletableFuture<T> ask(long seed, ResourceKey<Level> dimension, Function<Atlas, T> question) {
		return CompletableFuture.supplyAsync(() -> {
			// Those of another seed only take up memory.
			known.keySet().removeIf(other -> !other.startsWith(seed + " "));
			String name = seed + " " + dimension.identifier();
			Atlas atlas = known.get(name);
			if (atlas == null) {
				atlas = new Atlas(seed, dimension);
				known.put(name, atlas);
			}
			return question.apply(atlas);
		}, WORK);
	}

	private static String name(Holder<Biome> biome) {
		return biome.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
	}

	/** The land as one sees it from above, not a cave below it. */
	String land(int x, int z) {
		return name(biomes.getNoiseBiome(x >> 2, dimension == Level.NETHER ? 16 : HIGH >> 2, z >> 2));
	}

	private String below(int x, int y, int z) {
		return name(biomes.getNoiseBiome(x >> 2, y >> 2, z >> 2));
	}

	private static boolean sea(String land) {
		return land.endsWith("ocean") || land.endsWith("river");
	}

	/** Where to find every kind of land, the best places first. */
	Survey survey(BlockPos centre) {
		return surveys.computeIfAbsent(new BlockPos(Math.floorDiv(centre.getX(), 256) * 256 + 128, 64, Math.floorDiv(centre.getZ(), 256) * 256 + 128), middle -> {
			long began = System.nanoTime();
			Map<String, List<Place>> all = new HashMap<>();
			Map<String, Integer> closed = new HashMap<>();
			boolean caves = dimension != Level.NETHER;
			for (int ring = 0; ring <= FARTHEST / STEP; ring++) {
				for (int i = -ring; i <= ring; i++) {
					for (int j = -ring; j <= ring; j += Math.abs(i) == ring ? 1 : Math.max(1, 2 * ring)) {
						int x = middle.getX() + i * STEP;
						int z = middle.getZ() + j * STEP;
						String top = land(x, z);
						look(all, closed, ring, top, x, 64, z);
						if (caves && (ring + i + j & 1) == 0 && !sea(top)) {
							for (int y : DEPTHS) {
								String kind = below(x, y, z);
								if (!kind.equals(top)) {
									look(all, closed, ring, kind, x, y, z);
								}
							}
						}
					}
				}
			}
			all.values().forEach(list -> list.sort(Comparator.comparingDouble(p -> p.distance(middle) - room(p))));
			all.replaceAll((kind, list) -> apart(list));
			Pilot.debug("atlas: " + all.size() + " kinds of land around " + middle.toShortString() + " in " + dimension.identifier().getPath() + " after " + (System.nanoTime() - began) / 1_000_000 + " ms");
			return new Survey(middle, all);
		});
	}

	/** A kind is through a few rings after there were enough of it. */
	private void look(Map<String, List<Place>> all, Map<String, Integer> closed, int ring, String kind, int x, int y, int z) {
		if (ring > closed.getOrDefault(kind, Integer.MAX_VALUE)) {
			return;
		}
		List<Place> list = all.computeIfAbsent(kind, k -> new ArrayList<>());
		list.add(new Place(kind, new BlockPos(x, y, z)));
		if (list.size() >= 60 && !closed.containsKey(kind)) {
			closed.put(kind, ring + Math.max(4, ring / 3));
		}
	}

	/** How much of the same there is around a place, in blocks it may lie further away for that. */
	private double room(Place place) {
		int same = 0;
		boolean top = place.kind.equals(land(place.pos.getX(), place.pos.getZ()));
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				int x = place.pos.getX() + dx * AROUND;
				int z = place.pos.getZ() + dz * AROUND;
				// Nobody gets down into a cave through the bottom of the sea.
				same += top ? place.kind.equals(land(x, z)) ? 1 : 0 : sea(land(x, z)) ? -1 : place.kind.equals(below(x, place.pos.getY(), z)) ? 1 : 0;
			}
		}
		return same * ROOMY;
	}

	private static List<Place> apart(List<Place> list) {
		List<Place> kept = new ArrayList<>();
		for (Place place : list) {
			if (kept.size() < PLACES && kept.stream().noneMatch(k -> k.distance(place.pos) < APART)) {
				kept.add(place);
			}
		}
		return List.copyOf(kept);
	}

	// ---- Structures ----

	/** The nearest of some structures, with the parts they are made of. */
	List<Place> structures(BlockPos from, Collection<String> kinds, int count, int radius) {
		List<Place> found = new ArrayList<>();
		long began = System.nanoTime();
		for (Holder<StructureSet> set : state.possibleStructureSets()) {
			if (set.value().structures().stream().noneMatch(e -> kinds.contains(name(e))) || !(set.value().placement() instanceof RandomSpreadStructurePlacement spread)) {
				continue;
			}
			int step = spread.spacing();
			int here = Math.floorDiv(from.getX() >> 4, step);
			int there = Math.floorDiv(from.getZ() >> 4, step);
			int rings = Math.max(1, radius / 16 / step);
			int hits = 0;
			for (int ring = 0; ring <= rings && hits < count; ring++) {
				for (int i = -ring; i <= ring; i++) {
					for (int j = -ring; j <= ring; j += Math.abs(i) == ring ? 1 : Math.max(1, 2 * ring)) {
						ChunkPos chunk = spread.getPotentialStructureChunk(seed, (here + i) * step, (there + j) * step);
						if (!spread.isStructureChunk(state, chunk.x(), chunk.z())) {
							continue;
						}
						StructureStart start = set.value().tryGenerateStartInChunk(generator, lookup, state, chunk, height, templates(), dimension, sampler);
						if (start == null || start.getPieces().isEmpty()) {
							continue;
						}
						String kind = lookup.lookupOrThrow(Registries.STRUCTURE).listElements().filter(s -> s.value() == start.getStructure()).map(s -> s.key().identifier().getPath()).findFirst().orElse("");
						if (kinds.contains(kind)) {
							found.add(new Place(kind, start.getBoundingBox().getCenter(), start.getPieces().stream().map(StructurePiece::getBoundingBox).toList()));
							hits++;
						}
					}
				}
			}
		}
		found.sort(Comparator.comparingDouble(p -> p.distance(from)));
		Pilot.debug("atlas: " + found.stream().map(p -> p.kind + " at " + p.pos.toShortString()).toList() + " after " + (System.nanoTime() - began) / 1_000_000 + " ms");
		return found.size() <= count ? found : List.copyOf(found.subList(0, count));
	}

	private static String name(StructureSet.StructureSelectionEntry entry) {
		Holder<Structure> structure = entry.structure();
		return structure.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
	}

	/** The game only reads building parts for a saved world, so it gets an empty one that is gone right away. */
	private StructureTemplateManager templates() {
		if (templates == null) {
			try {
				Path folder = Files.createTempDirectory("schematicpilot-atlas");
				try (LevelStorageSource.LevelStorageAccess access = LevelStorageSource.createDefault(folder).createAccess("none")) {
					var data = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(ServerPacksSource.createVanillaPackSource().fullResources()));
					templates = new StructureTemplateManager(data, access, DataFixers.getDataFixer(), BuiltInRegistries.BLOCK);
				}
				try (Stream<Path> files = Files.walk(folder)) {
					for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
						Files.deleteIfExists(file);
					}
				}
			} catch (IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		}
		return templates;
	}

	// ---- Whether a seed is the right one ----

	/** What kind of land the game says there is, at places around the player. */
	static Map<BlockPos, String> seen(Level level, BlockPos from) {
		Map<BlockPos, String> seen = new HashMap<>();
		for (int dx = -6; dx <= 6; dx++) {
			for (int dz = -6; dz <= 6; dz++) {
				BlockPos pos = new BlockPos((from.getX() >> 2) + dx * 4 << 2, dimensionTop(level), (from.getZ() >> 2) + dz * 4 << 2);
				if (level.isLoaded(pos)) {
					seen.put(pos, name(level.getChunk(pos).getBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2)));
				}
			}
		}
		return seen;
	}

	private static int dimensionTop(Level level) {
		return level.dimension() == Level.NETHER ? 64 : HIGH;
	}

	/** Whether the land looks like this seed made it. Null when there is too little of it to tell, or only one kind that is everywhere. */
	Boolean agrees(Map<BlockPos, String> seen) {
		long same = seen.entrySet().stream().filter(e -> land(e.getKey().getX(), e.getKey().getZ()).equals(e.getValue())).count();
		Pilot.debug("seed: " + same + " of " + seen.size() + " places have the land it says" + seen.entrySet().stream().filter(e -> !land(e.getKey().getX(), e.getKey().getZ()).equals(e.getValue())).limit(4)
				.map(e -> ", " + e.getKey().toShortString() + " " + e.getValue() + " instead of " + land(e.getKey().getX(), e.getKey().getZ())).collect(java.util.stream.Collectors.joining()));
		// Of another seed hardly any place is right, unless there is one kind of land as far as it sees.
		return seen.size() < 40 ? null : same > seen.size() * 0.5;
	}
}
