package pilotmenu;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

/** The land from above, as far as the game has it loaded. One pixel stands for one block, or for two or four. */
final class GroundMap {
	private static final int UNSEEN = 0xFF1B2027;
	private static final int UNSEEN_LINE = 0xFF222831;
	/** While it is looked at, a chunk may still come in. */
	private static final long AGAIN = 3000;

	private final String name;
	private int[] pixels;
	private int size;
	int blocks = 1;
	/** The block at the top left corner. */
	int left;
	int top;
	private long made;
	private String of = "";

	GroundMap(String name) {
		this.name = name;
	}

	/** Shows this many pixels each way around a block, starting at a multiple of the step so that the lines of the chunks fall on whole pixels. */
	Identifier around(int x, int z, int size, int blocks, int step) {
		int newLeft = Math.floorDiv(x - size * blocks / 2 + step / 2, step) * step;
		int newTop = Math.floorDiv(z - size * blocks / 2 + step / 2, step) * step;
		String now = newLeft + " " + newTop + " " + size + " " + blocks;
		if (!now.equals(of) || net.minecraft.util.Util.getMillis() - made > AGAIN) {
			of = now;
			made = net.minecraft.util.Util.getMillis();
			left = newLeft;
			top = newTop;
			this.size = size;
			this.blocks = blocks;
			pixels = paint();
		}
		return Pictures.of(name, pixels, size, size);
	}

	int x(int block) {
		return Math.floorDiv(block - left, blocks);
	}

	int z(int block) {
		return Math.floorDiv(block - top, blocks);
	}

	private int[] paint() {
		int[] out = new int[size * size];
		ClientLevel level = Minecraft.getInstance().level;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int px = 0; px < size; px++) {
			int above = Integer.MIN_VALUE;
			for (int pz = 0; pz < size; pz++) {
				int x = left + px * blocks;
				int z = top + pz * blocks;
				if (level == null || !level.hasChunk(x >> 4, z >> 4)) {
					out[pz * size + px] = (px + pz & 7) == 0 ? UNSEEN_LINE : UNSEEN;
					above = Integer.MIN_VALUE;
					continue;
				}
				int y = surface(level, pos, x, z);
				MapColor color = level.getBlockState(pos.set(x, y, z)).getMapColor(level, pos);
				// As on the game's maps: lighter where it goes up towards the south, darker where it goes down.
				MapColor.Brightness light = above == Integer.MIN_VALUE || y == above ? MapColor.Brightness.NORMAL : y > above ? MapColor.Brightness.HIGH : MapColor.Brightness.LOW;
				above = y;
				out[pz * size + px] = color == MapColor.NONE ? UNSEEN : color.calculateARGBColor(light) | 0xFF000000;
			}
		}
		return out;
	}

	private static int surface(ClientLevel level, BlockPos.MutableBlockPos pos, int x, int z) {
		int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
		int lowest = Math.max(level.getMinY(), y - 24);
		while (y > lowest && level.getBlockState(pos.set(x, y, z)).getMapColor(level, pos) == MapColor.NONE) {
			y--;
		}
		return y;
	}

	/** How high the ground is there, or null when it is not loaded. */
	static Integer height(int x, int z) {
		ClientLevel level = Minecraft.getInstance().level;
		return level == null || !level.hasChunk(x >> 4, z >> 4) ? null : level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
	}
}
