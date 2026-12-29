package pilotmenu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.MapColor;

/** A schematic to look at: its size, what it is made of, and pictures of it. Read beside the game, because big ones take a moment. */
final class Model {
	/** Of the picture from the side, wide and high. Three times what the page shows, for the usual size of the menus. */
	static final int WIDE = 288;
	static final int HIGH = 192;
	private static final int MOST_CELLS = 24_000_000;
	private static final long MOST_BYTES = 1L << 28;
	private static final Map<String, Model> KEPT = new HashMap<>();

	/** Not read yet, or could not be read, in which case it says why. */
	volatile boolean ready;
	volatile String problem;
	int sizeX;
	int sizeY;
	int sizeZ;
	int blocks;
	/** How many of each block, most first. */
	Map<String, Integer> kinds = Map.of();
	int[] picture;
	/** From above, one pixel for each block, see-through where nothing is. */
	private int[] above;
	private int[] aboveTurned;
	private int turned = -1;

	private Model() {
	}

	/** By the name the builder knows it by. Starts reading the first time somebody asks. */
	static Model of(String name) {
		Path file = Bots.folder().resolve(name + ".litematic");
		String key;
		try {
			key = file + "@" + Files.getLastModifiedTime(file).toMillis();
		} catch (IOException e) {
			key = file.toString();
		}
		return KEPT.computeIfAbsent(key, k -> {
			Model model = new Model();
			Util.backgroundExecutor().execute(() -> {
				try {
					model.read(file);
				} catch (IOException | RuntimeException | OutOfMemoryError e) {
					model.problem = "Could not read this file";
				}
				model.ready = true;
			});
			return model;
		});
	}

	private void read(Path file) throws IOException {
		CompoundTag regions = NbtIo.readCompressed(file, NbtAccounter.create(MOST_BYTES)).getCompoundOrEmpty("Regions");
		int[] low = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE};
		int[] high = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
		for (String key : regions.keySet()) {
			int[][] box = box(regions.getCompoundOrEmpty(key));
			for (int i = 0; i < 3; i++) {
				low[i] = Math.min(low[i], box[0][i]);
				high[i] = Math.max(high[i], box[0][i] + box[1][i]);
			}
		}
		if (regions.isEmpty()) {
			throw new IOException("no regions");
		}
		sizeX = high[0] - low[0];
		sizeY = high[1] - low[1];
		sizeZ = high[2] - low[2];
		if ((long) sizeX * sizeY * sizeZ > MOST_CELLS) {
			problem = "Too big for a picture";
			return;
		}
		int[] cells = new int[sizeX * sizeY * sizeZ];
		Map<String, Integer> counts = new HashMap<>();
		for (String key : regions.keySet()) {
			fill(regions.getCompoundOrEmpty(key), low, cells, counts);
		}
		Map<String, Integer> sorted = new LinkedHashMap<>();
		counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey())).forEach(e -> sorted.put(e.getKey(), e.getValue()));
		kinds = sorted;
		blocks = sorted.values().stream().mapToInt(Integer::intValue).sum();
		above = above(cells);
		picture = view(cells);
	}

	/** Its lowest corner and its size. A size can be negative, and the position is then the other corner. */
	private static int[][] box(CompoundTag region) {
		CompoundTag at = region.getCompoundOrEmpty("Position");
		CompoundTag size = region.getCompoundOrEmpty("Size");
		int[][] box = new int[2][3];
		int i = 0;
		for (String axis : List.of("x", "y", "z")) {
			int length = size.getIntOr(axis, 0);
			box[0][i] = at.getIntOr(axis, 0) + (length < 0 ? length + 1 : 0);
			box[1][i++] = Math.abs(length);
		}
		return box;
	}

	private void fill(CompoundTag region, int[] low, int[] cells, Map<String, Integer> counts) {
		int[][] box = box(region);
		ListTag palette = region.getListOrEmpty("BlockStatePalette");
		long[] packed = region.getLongArray("BlockStates").orElse(new long[0]);
		int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.size()) - 1));
		String[] names = new String[palette.size()];
		int[] colors = new int[palette.size()];
		for (int i = 0; i < names.length; i++) {
			names[i] = Words.bare(palette.getCompoundOrEmpty(i).getStringOr("Name", "air"));
			colors[i] = color(names[i]);
		}
		int[] seen = new int[names.length];
		long index = 0;
		for (int y = 0; y < box[1][1]; y++) {
			for (int z = 0; z < box[1][2]; z++) {
				for (int x = 0; x < box[1][0]; x++, index++) {
					long bit = index * bits;
					int word = (int) (bit >>> 6);
					int shift = (int) (bit & 63);
					if (word >= packed.length) {
						return;
					}
					long value = packed[word] >>> shift;
					if (shift + bits > 64 && word + 1 < packed.length) {
						value |= packed[word + 1] << 64 - shift;
					}
					int kind = (int) (value & (1L << bits) - 1);
					if (kind < colors.length && colors[kind] != 0) {
						seen[kind]++;
						cells[((y + box[0][1] - low[1]) * sizeZ + z + box[0][2] - low[2]) * sizeX + x + box[0][0] - low[0]] = colors[kind];
					}
				}
			}
		}
		for (int i = 0; i < names.length; i++) {
			if (seen[i] > 0) {
				counts.merge(names[i], seen[i], Integer::sum);
			}
		}
	}

	/** 0 for air. */
	private static int color(String name) {
		if (name.equals("air") || name.endsWith("_air") || name.equals("structure_void")) {
			return 0;
		}
		Identifier id = Identifier.tryParse(name);
		Block block = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
		MapColor color = block == null ? MapColor.NONE : block.defaultBlockState().getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
		// Glass and the like have no colour on a map.
		return 0xFF000000 | (color == MapColor.NONE ? name.contains("glass") ? 0xBFE3EC : 0xB9BEC4 : color.col);
	}

	private int[] above(int[] cells) {
		int[] out = new int[sizeX * sizeZ];
		for (int z = 0; z < sizeZ; z++) {
			for (int x = 0; x < sizeX; x++) {
				for (int y = sizeY - 1; y >= 0; y--) {
					int cell = cells[(y * sizeZ + z) * sizeX + x];
					if (cell != 0) {
						out[z * sizeX + x] = shade(cell, 0.72f + 0.28f * y / Math.max(1, sizeY - 1));
						break;
					}
				}
			}
		}
		return out;
	}

	/** From above and turned by quarters to the right, as the builder will put it down. */
	int[] above(int turns) {
		if (above == null) {
			return null;
		}
		if (turned != turns) {
			turned = turns;
			int w = turns % 2 == 0 ? sizeX : sizeZ;
			int[] out = new int[above.length];
			for (int z = 0; z < sizeZ; z++) {
				for (int x = 0; x < sizeX; x++) {
					int tx = switch (turns) {
						case 1 -> sizeZ - 1 - z;
						case 2 -> sizeX - 1 - x;
						case 3 -> z;
						default -> x;
					};
					int tz = switch (turns) {
						case 1 -> x;
						case 2 -> sizeZ - 1 - z;
						case 3 -> sizeX - 1 - x;
						default -> z;
					};
					out[tz * w + tx] = above[z * sizeX + x];
				}
			}
			aboveTurned = out;
		}
		return aboveTurned;
	}

	private static int shade(int color, float light) {
		int r = Math.min(255, Math.round((color >> 16 & 0xFF) * light));
		int g = Math.min(255, Math.round((color >> 8 & 0xFF) * light));
		int b = Math.min(255, Math.round((color & 0xFF) * light));
		return 0xFF000000 | r << 16 | g << 8 | b;
	}

	/**
	 * Looks at it from the south-east and above. For every point of the picture a ray goes through the blocks until it hits one, which
	 * shows any size of build without holes, and each block with its three sides in different light.
	 */
	private int[] view(int[] cells) {
		// Where right and up of the picture point to in the world, and where it looks to.
		double c = Math.sqrt(0.5);
		double tilt = Math.toRadians(32);
		double[] right = {c, 0, -c};
		double[] into = {-c * Math.cos(tilt), -Math.sin(tilt), -c * Math.cos(tilt)};
		double[] up = {-c * Math.sin(tilt), Math.cos(tilt), -c * Math.sin(tilt)};
		double wide = (sizeX + sizeZ) * c;
		double high = (sizeX + sizeZ) * c * Math.sin(tilt) + sizeY * Math.cos(tilt);
		int over = 2;
		int w = WIDE * over;
		int h = HIGH * over;
		double unit = Math.max(wide / (w - 24.0), high / (h - 24.0));
		double far = sizeX + sizeY + sizeZ;
		int[] fine = new int[w * h];
		for (int py = 0; py < h; py++) {
			for (int px = 0; px < w; px++) {
				double a = (px + 0.5 - w / 2.0) * unit;
				double b = (h / 2.0 - py - 0.5) * unit;
				double x = sizeX / 2.0 + right[0] * a + up[0] * b - into[0] * far;
				double y = sizeY / 2.0 + right[1] * a + up[1] * b - into[1] * far;
				double z = sizeZ / 2.0 + right[2] * a + up[2] * b - into[2] * far;
				fine[py * w + px] = ray(cells, x, y, z, into[0], into[1], into[2]);
			}
		}
		int[] out = new int[WIDE * HIGH];
		for (int y = 0; y < HIGH; y++) {
			for (int x = 0; x < WIDE; x++) {
				int[] sum = new int[4];
				for (int i = 0; i < over * over; i++) {
					int color = fine[(y * over + i / over) * w + x * over + i % over];
					int alpha = color >>> 24;
					sum[0] += alpha;
					sum[1] += (color >> 16 & 0xFF) * alpha / 255;
					sum[2] += (color >> 8 & 0xFF) * alpha / 255;
					sum[3] += (color & 0xFF) * alpha / 255;
				}
				int alpha = sum[0] / (over * over);
				int there = Math.max(1, sum[0] / 255);
				out[y * WIDE + x] = alpha == 0 ? 0 : alpha << 24 | sum[1] / there << 16 | sum[2] / there << 8 | sum[3] / there;
			}
		}
		return out;
	}

	private int ray(int[] cells, double x, double y, double z, double dx, double dy, double dz) {
		// All three go down, so the ray comes in through one of the three far sides.
		double tx = (sizeX - x) / dx;
		double ty = (sizeY - y) / dy;
		double tz = (sizeZ - z) / dz;
		double t = Math.max(Math.max(tx, ty), Math.max(tz, 0));
		int side = t == ty ? 1 : t == tx ? 0 : 2;
		double e = 1e-7;
		int cx = (int) Math.floor(x + dx * (t + e));
		int cy = (int) Math.floor(y + dy * (t + e));
		int cz = (int) Math.floor(z + dz * (t + e));
		if (cx >= sizeX || cy >= sizeY || cz >= sizeZ) {
			return 0;
		}
		double nextX = (cx - x) / dx;
		double nextY = (cy - y) / dy;
		double nextZ = (cz - z) / dz;
		while (cx >= 0 && cy >= 0 && cz >= 0) {
			int cell = cells[(cy * sizeZ + cz) * sizeX + cx];
			if (cell != 0) {
				return shade(cell, side == 1 ? 1.06f : side == 0 ? 0.62f : 0.82f);
			}
			if (nextX <= nextY && nextX <= nextZ) {
				cx--;
				nextX -= 1 / dx;
				side = 0;
			} else if (nextY <= nextZ) {
				cy--;
				nextY -= 1 / dy;
				side = 1;
			} else {
				cz--;
				nextZ -= 1 / dz;
				side = 2;
			}
		}
		return 0;
	}

	static void forget() {
		KEPT.values().removeIf(m -> m.ready);
	}

	@Override
	public String toString() {
		return sizeX + " x " + sizeY + " x " + sizeZ + " " + Arrays.toString(kinds.keySet().stream().limit(3).toArray());
	}
}
