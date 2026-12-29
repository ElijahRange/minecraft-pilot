package schematicpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** Remembers the portals to and from the Nether that come into sight, whoever has built them. */
final class Portals {
	private static final int OFTEN = 200;
	private static final int CHUNKS = 10;
	/** Blocks of the same portal lie closer together than this. */
	private static final int ONE = 6;
	private static int clock;

	private Portals() {
	}

	static void tick(Minecraft mc) {
		if (mc.level == null || mc.player == null || ++clock % OFTEN != 0 || mc.level.dimension() != Level.OVERWORLD && mc.level.dimension() != Level.NETHER) {
			return;
		}
		look(mc);
	}

	/** Goes through everything that is loaded around the player. Whole sections say at once that they have none. */
	static void look(Minecraft mc) {
		Project project = Project.current(mc);
		List<BlockPos> seen = new ArrayList<>();
		ChunkPos here = ChunkPos.containing(mc.player.blockPosition());
		for (int cx = -CHUNKS; cx <= CHUNKS; cx++) {
			for (int cz = -CHUNKS; cz <= CHUNKS; cz++) {
				ChunkAccess chunk = mc.level.getChunkSource().getChunk(here.x() + cx, here.z() + cz, ChunkStatus.FULL, false);
				if (chunk != null) {
					look(mc.level, chunk, seen);
				}
			}
		}
		Set<BlockPos> known = new HashSet<>(project.portals);
		project.portals.removeIf(p -> mc.level.isLoaded(p) && !mc.level.getBlockState(p).is(Blocks.NETHER_PORTAL));
		for (BlockPos pos : seen) {
			if (project.portals.stream().noneMatch(p -> p.closerThan(pos, ONE))) {
				project.portals.add(pos);
			}
		}
		if (!known.equals(project.portals)) {
			Pilot.debug("portals here: " + project.portals);
			project.save(mc);
		}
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
					if (!level.getBlockState(pos.below()).is(Blocks.NETHER_PORTAL)) {
						seen.add(pos);
					}
				}
			}
		}
	}

	/** The lowest blocks of the portal around here, the nearest first. */
	static List<BlockPos> cells(Level level, BlockPos around, int radius) {
		List<BlockPos> cells = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(around.offset(-radius, -radius, -radius), around.offset(radius, radius, radius))) {
			if (level.getBlockState(pos).is(Blocks.NETHER_PORTAL) && !level.getBlockState(pos.below()).is(Blocks.NETHER_PORTAL)) {
				cells.add(pos.immutable());
			}
		}
		cells.sort(Comparator.comparingDouble(p -> p.distSqr(around)));
		return cells;
	}
}