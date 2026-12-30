package taskpilot;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** Where mining in the Nether began, the portal nearest to that, and the way it went from there. In a file, so it is still known after a restart. */
final class PortalMemory {
	private static final int SAVE_EVERY = 100;
	private static final int LOOK_EVERY = 100;
	/** Between two places of the trail. */
	private static final int STEP = 4;
	/** Mining that begins this close to the trail goes on with it. */
	static final int JOINS = 48;
	/** A portal further away than this belongs to some other trip. */
	static final int KNOWN = 1000;
	/** As far as anybody can see. */
	private static final int CHUNKS = 32;
	/** The widest portal there can be. */
	private static final int WIDEST = 21;

	private final Path file;
	private final String world;
	BlockPos start;
	/** One of the lowest blocks of the portal, or null when none was in sight. */
	BlockPos gate;
	final List<BlockPos> trail = new ArrayList<>();
	private int clock;
	private boolean unsaved;

	private PortalMemory(String world, Path folder) {
		this.world = world;
		this.file = folder.resolve("taskpilot-nether-" + Integer.toHexString(world.hashCode()) + ".properties");
	}

	static PortalMemory of(Minecraft mc) {
		PortalMemory memory = new PortalMemory(EndMemory.world(mc) + ", " + mc.level.dimension(), FabricLoader.getInstance().getConfigDir());
		memory.load();
		return memory;
	}

	private void load() {
		if (!Files.exists(file)) {
			return;
		}
		Properties stored = new Properties();
		try (Reader in = Files.newBufferedReader(file)) {
			stored.load(in);
			start = stored.getProperty("start") == null ? null : EndMemory.place(stored.getProperty("start"));
			gate = stored.getProperty("gate") == null ? null : EndMemory.place(stored.getProperty("gate"));
			EndMemory.parts(stored.getProperty("trail")).forEach(p -> trail.add(EndMemory.place(p)));
		} catch (IOException | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
			System.out.println("[TaskPilot] cannot read " + file + ": " + e);
		}
	}

	void save() {
		unsaved = false;
		Properties stored = new Properties();
		stored.setProperty("world", world);
		if (start != null) {
			stored.setProperty("start", EndMemory.text(start));
		}
		if (gate != null) {
			stored.setProperty("gate", EndMemory.text(gate));
		}
		stored.setProperty("trail", String.join(";", trail.stream().map(EndMemory::text).toList()));
		EndMemory.write(file, stored, "TaskPilot: the way back to the portal");
	}

	/** Mining begins here. Started again far down the tunnel, it is still the same trip. */
	void begin(Level level, BlockPos feet) {
		BlockPos seen = nearest(level, feet);
		boolean same = seen == null || gate != null && seen.closerThan(gate, WIDEST);
		if (same && start != null && !start.closerThan(feet, JOINS) && near(feet)) {
			return;
		}
		if (seen != null) {
			gate = seen;
		} else if (gate != null && PathSearch.flat(gate, feet) > KNOWN) {
			gate = null;
		}
		start = feet.immutable();
		trail.clear();
		trail.add(start);
		save();
	}

	/** Whether the trail comes by here. */
	boolean near(BlockPos feet) {
		return trail.stream().anyMatch(p -> p.closerThan(feet, JOINS));
	}

	/** Called every tick with the block it stands on. */
	void walked(Level level, BlockPos feet) {
		clock++;
		// Right after coming through a portal the land around it is still on its way.
		if (gate == null && clock % LOOK_EVERY == 0 && level.isLoaded(start)) {
			gate = nearest(level, start);
			unsaved |= gate != null;
		}
		if (trail.isEmpty() || !trail.getLast().closerThan(feet, STEP)) {
			trail.add(feet.immutable());
			unsaved = true;
		}
		if (unsaved && clock % SAVE_EVERY == 0) {
			save();
		}
	}

	/** Back at the portal. */
	void arrived() {
		trail.clear();
		save();
	}

	/** The nearest portal to a place among those the game has loaded, or null. Whole sections say at once that they have none. */
	static BlockPos nearest(Level level, BlockPos around) {
		List<BlockPos> seen = new ArrayList<>();
		ChunkPos middle = ChunkPos.containing(around);
		for (int cx = -CHUNKS; cx <= CHUNKS; cx++) {
			for (int cz = -CHUNKS; cz <= CHUNKS; cz++) {
				ChunkAccess chunk = level.getChunkSource().getChunk(middle.x() + cx, middle.z() + cz, ChunkStatus.FULL, false);
				if (chunk != null) {
					look(level, chunk, seen);
				}
			}
		}
		return seen.stream().min(Comparator.comparingDouble(p -> p.distSqr(around))).orElse(null);
	}

	private static void look(Level level, ChunkAccess chunk, List<BlockPos> seen) {
		LevelChunkSection[] sections = chunk.getSections();
		for (int i = 0; i < sections.length; i++) {
			if (sections[i].hasOnlyAir() || !sections[i].maybeHas(s -> s.is(Blocks.NETHER_PORTAL))) {
				continue;
			}
			int bottom = level.getMinSectionY() + i << 4;
			for (int n = 0; n < 4096; n++) {
				if (sections[i].getBlockState(n & 15, n >> 8, n >> 4 & 15).is(Blocks.NETHER_PORTAL)) {
					BlockPos pos = new BlockPos(chunk.getPos().getMinBlockX() + (n & 15), bottom + (n >> 8), chunk.getPos().getMinBlockZ() + (n >> 4 & 15));
					if (lowest(level, pos)) {
						seen.add(pos);
					}
				}
			}
		}
	}

	private static boolean lowest(Level level, BlockPos pos) {
		return level.getBlockState(pos).is(Blocks.NETHER_PORTAL) && !level.getBlockState(pos.below()).is(Blocks.NETHER_PORTAL);
	}

	/** The lowest blocks of the portal that this one belongs to. */
	static List<BlockPos> cells(Level level, BlockPos gate) {
		List<BlockPos> cells = new ArrayList<>();
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (BlockPos pos = gate; cells.size() <= WIDEST && lowest(level, pos); pos = pos.relative(side)) {
				if (!cells.contains(pos)) {
					cells.add(pos);
				}
			}
		}
		return cells;
	}
}
