package schematicpilot;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import com.mojang.datafixers.DataFixer;
import com.mojang.serialization.Dynamic;

import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtAccounterException;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Reads a .litematic file: gzipped NBT with named regions, each holding a palette of block states and one packed
 * index per block. The layout follows Litematica's own LitematicaSchematic and LitematicaBitArray.
 */
final class Litematic {
	static final long MAX_BLOCKS = 20_000_000L;
	private static final long MAX_NBT_BYTES = 1L << 29;
	private static final long MIN_NBT_BYTES = 1L << 26;
	/** The newest layout this reader was checked against. */
	private static final int NEWEST_VERSION = 7;
	/** Litematica takes files that do not say which Minecraft they are from for 1.12 ones. */
	private static final int MINECRAFT_1_12 = 1139;
	private static final int MINECRAFT_1_13 = 1451;
	/** From here on the game writes "id" and "properties" for blocks. Litematica stayed with "Name" and "Properties". */
	private static final int LOWER_CASE_NAMES = 5006;
	private static final int MAX_POSITION = 30_000_000;
	private static final int MAX_NAMES = 12;
	private static final String DAMAGED = "the file is damaged, or it is not a .litematic file";

	/** min is the region's lowest corner relative to the schematic's origin. Null palette entries are unknown blocks. */
	record Region(String name, BlockPos min, int sizeX, int sizeY, int sizeZ, List<BlockState> palette, char[] blocks) {
		BlockState at(int x, int y, int z) {
			return palette.get(blocks[(y * sizeZ + z) * sizeX + x]);
		}
	}

	final String name;
	final String author;
	final int version;
	final int dataVersion;
	final List<Region> regions = new ArrayList<>();
	/** Block names this version of the game does not have, with how many blocks use them. */
	final Map<String, Integer> unknown = new TreeMap<>();
	/** What the build leaves out or may get wrong, in words for the player. */
	final List<String> notes = new ArrayList<>();
	/** Paintings, item frames, armour stands and so on, which are not blocks. */
	private final Map<String, Integer> entities = new TreeMap<>();
	/** Things inside blocks, which are placed without them. */
	private final Map<String, Integer> contents = new LinkedHashMap<>();
	private final Map<String, Integer> odd = new TreeMap<>();
	private int pending;

	private Litematic(CompoundTag root, CompoundTag regions) {
		CompoundTag meta = root.getCompoundOrEmpty("Metadata");
		name = meta.getStringOr("Name", "");
		author = meta.getStringOr("Author", "");
		version = root.getIntOr("Version", 0);
		int saved = root.getIntOr("MinecraftDataVersion", 0);
		if (saved > 0) {
			dataVersion = Math.max(saved, MINECRAFT_1_12);
		} else {
			dataVersion = version >= 1 && version < 5 || !current(regions) ? MINECRAFT_1_12 : SharedConstants.getCurrentVersion().dataVersion().version();
		}
	}

	/** Whether this version of the game knows every block just as the file has it. */
	private static boolean current(CompoundTag regions) {
		for (String key : regions.keySet()) {
			ListTag palette = regions.getCompoundOrEmpty(key).getListOrEmpty("BlockStatePalette");
			for (int i = 0; i < palette.size(); i++) {
				CompoundTag entry = palette.getCompoundOrEmpty(i);
				if (parse(entry) == null || !unknownDetails(entry).isEmpty()) {
					return false;
				}
			}
		}
		return true;
	}

	static Litematic read(Path file, DataFixer fixer) throws IOException {
		try {
			return read(open(file), fixer);
		} catch (NbtAccounterException | OutOfMemoryError e) {
			throw new IOException("it takes more memory to open than Minecraft has to spare", e);
		} catch (RuntimeException e) {
			throw new IOException(DAMAGED, e);
		}
	}

	private static CompoundTag open(Path file) throws IOException {
		if (Files.isDirectory(file)) {
			throw new IOException("that is a folder");
		}
		byte[] head;
		try (InputStream in = Files.newInputStream(file)) {
			head = in.readNBytes(2);
		}
		if (head.length < 2) {
			throw new IOException("the file is empty");
		}
		if (head[0] == 'P' && head[1] == 'K') {
			throw new IOException("it is a zip archive. Unpack it and use the .litematic file inside");
		}
		// Half of what is free, because the blocks take room as well once they are unpacked.
		Runtime memory = Runtime.getRuntime();
		long free = memory.maxMemory() - memory.totalMemory() + memory.freeMemory();
		NbtAccounter limit = NbtAccounter.create(Math.clamp(free / 2, MIN_NBT_BYTES, MAX_NBT_BYTES));
		try {
			if (head[0] == 0x1f && head[1] == (byte) 0x8b) {
				return NbtIo.readCompressed(file, limit);
			}
			// Litematica reads files that were never compressed too.
			try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
				return NbtIo.read(in, limit);
			}
		} catch (EOFException | ReportedException e) {
			// The game wraps what goes wrong inside a tag into a crash report.
			boolean cut = e instanceof EOFException || e.getCause() instanceof EOFException;
			throw new IOException(cut ? "the file is cut short. Download or copy it again" : DAMAGED, e);
		} catch (IOException e) {
			throw new IOException(DAMAGED, e);
		}
	}

	static Litematic read(CompoundTag root, DataFixer fixer) throws IOException {
		CompoundTag regions = root.getCompound("Regions").orElseThrow(() -> new IOException("this is not a .litematic file" + otherFormat(root)));
		Litematic result = new Litematic(root, regions);
		long total = 0;
		// Regions come out in the order Litematica puts them down, since both keep them in a HashMap by name.
		for (String key : regions.keySet()) {
			CompoundTag region = regions.getCompoundOrEmpty(key);
			total += volume(region);
			if (total > MAX_BLOCKS) {
				throw tooBig();
			}
			result.readRegion(key, region, fixer);
		}
		if (result.regions.isEmpty()) {
			throw new IOException("the schematic has no regions with blocks in them");
		}
		result.checkSpread();
		result.writeNotes();
		return result;
	}

	private static String otherFormat(CompoundTag root) {
		String convert = ". Litematica can load it and save it as .litematic";
		if (root.contains("Schematic") || root.contains("BlockData") || root.contains("Palette")) {
			return " but a WorldEdit one (.schem) with another name" + convert;
		}
		if (root.contains("Blocks") && root.contains("Width")) {
			return " but an old .schematic one with another name" + convert;
		}
		if (root.contains("blocks") && root.contains("size")) {
			return " but a structure block one (.nbt) with another name" + convert;
		}
		return ", it has no regions";
	}

	private static IOException tooBig() {
		return new IOException("the schematic is too big, more than " + MAX_BLOCKS / 1_000_000 + " million blocks");
	}

	/** Checked side by side, because three huge sides multiplied can come out as a small number. */
	private static long volume(CompoundTag region) throws IOException {
		CompoundTag size = region.getCompoundOrEmpty("Size");
		long total = 1;
		for (String axis : new String[] {"x", "y", "z"}) {
			total *= Math.abs((long) size.getIntOr(axis, 0));
			if (total > MAX_BLOCKS) {
				throw tooBig();
			}
		}
		return total;
	}

	/** All regions together are handled as one box, gaps included. */
	private void checkSpread() throws IOException {
		long box = 1;
		for (net.minecraft.core.Direction.Axis axis : net.minecraft.core.Direction.Axis.values()) {
			long min = regions.stream().mapToLong(r -> r.min().get(axis)).min().orElse(0);
			long max = regions.stream().mapToLong(r -> r.min().get(axis) + axis.choose(r.sizeX(), r.sizeY(), r.sizeZ())).max().orElse(0);
			box *= max - min;
			if (box > MAX_BLOCKS * 2) {
				throw new IOException("its " + regions.size() + " regions are too far apart to handle as one build");
			}
		}
	}

	private void writeNotes() {
		int now = SharedConstants.getCurrentVersion().dataVersion().version();
		if (version > NEWEST_VERSION) {
			notes.add("The file has layout version " + version + ", and I know them up to " + NEWEST_VERSION + ". Check the size and the materials before you start.");
		}
		if (dataVersion > now) {
			notes.add("The file is from a newer Minecraft than this one.");
		}
		if (dataVersion < MINECRAFT_1_13) {
			notes.add("The file is from before Minecraft 1.13. Beds come out red and banners white, and heads are skipped, because it names them another way.");
		}
		if (!unknown.isEmpty()) {
			notes.add("Blocks this version of the game does not have, which will be skipped: " + list(unknown));
		}
		if (!odd.isEmpty()) {
			notes.add("Placed the usual way, because this version of the game does not know the details in the file: " + list(odd));
		}
		if (!entities.isEmpty()) {
			notes.add("Left for you to place, because these are not blocks: " + list(entities));
		}
		if (!contents.isEmpty()) {
			notes.add("Placed without what is in or on them: " + list(contents));
		}
		if (pending > 0) {
			notes.add(pending + " blocks were about to change when the file was saved, such as repeaters or water. That is left out.");
		}
	}

	private static String list(Map<String, Integer> counts) {
		String text = counts.entrySet().stream().limit(MAX_NAMES).map(e -> e.getValue() + " " + e.getKey()).collect(Collectors.joining(", "));
		return counts.size() > MAX_NAMES ? text + " and " + (counts.size() - MAX_NAMES) + " more kinds" : text;
	}

	private void readRegion(String key, CompoundTag tag, DataFixer fixer) throws IOException {
		CompoundTag position = tag.getCompoundOrEmpty("Position");
		CompoundTag size = tag.getCompoundOrEmpty("Size");
		int sx = size.getIntOr("x", 0);
		int sy = size.getIntOr("y", 0);
		int sz = size.getIntOr("z", 0);
		int count = (int) volume(tag);
		if (count == 0) {
			return;
		}
		ListTag paletteTag = tag.getListOrEmpty("BlockStatePalette");
		if (paletteTag.isEmpty() || paletteTag.size() > Character.MAX_VALUE) {
			throw new IOException("region " + key + " has a palette of " + paletteTag.size() + " blocks");
		}
		List<BlockState> palette = new ArrayList<>();
		List<String> names = new ArrayList<>();
		List<String> details = new ArrayList<>();
		for (int i = 0; i < paletteTag.size(); i++) {
			CompoundTag saved = paletteTag.getCompoundOrEmpty(i);
			CompoundTag entry = update(saved, fixer);
			BlockState state = parse(entry);
			// What an old name turns into can be a placeholder that means nothing to the player.
			names.add(Identifier.tryParse(blockName(entry)) == null ? blockName(saved) : blockName(entry));
			details.add(state == null ? "" : unknownDetails(entry));
			palette.add(state);
		}
		char[] blocks = unpack(tag.getLongArray("BlockStates").orElse(new long[0]), count, bits(palette.size()), palette.size(), key);
		int[] uses = new int[palette.size()];
		for (char index : blocks) {
			uses[index]++;
		}
		for (int i = 0; i < uses.length; i++) {
			if (palette.get(i) == null && uses[i] > 0) {
				unknown.merge(names.get(i), uses[i], Integer::sum);
			}
			if (!details.get(i).isEmpty() && uses[i] > 0) {
				odd.merge(names.get(i) + " (" + details.get(i) + ")", uses[i], Integer::sum);
			}
		}
		ListTag mobs = tag.getListOrEmpty("Entities");
		for (int i = 0; i < mobs.size(); i++) {
			CompoundTag mob = mobs.getCompoundOrEmpty(i);
			// The first layout kept the entity in a box of its own.
			String id = mob.getCompound("EntityData").orElse(mob).getStringOr("id", "unknown entity");
			entities.merge(id.replace("minecraft:", ""), 1, Integer::sum);
		}
		ListTag tiles = tag.getListOrEmpty("TileEntities");
		for (int i = 0; i < tiles.size(); i++) {
			CompoundTag tile = tiles.getCompoundOrEmpty(i);
			String what = contents(tile.getCompound("TileNBT").orElse(tile));
			if (what != null) {
				contents.merge(what, 1, Integer::sum);
			}
		}
		pending += tag.getListOrEmpty("PendingBlockTicks").size() + tag.getListOrEmpty("PendingFluidTicks").size();
		// A negative size means the region runs from Position towards lower coordinates.
		BlockPos min = new BlockPos(lowest(key, position.getIntOr("x", 0), sx), lowest(key, position.getIntOr("y", 0), sy), lowest(key, position.getIntOr("z", 0), sz));
		regions.add(new Region(key, min, Math.abs(sx), Math.abs(sy), Math.abs(sz), palette, blocks));
	}

	private static int lowest(String region, int position, int size) throws IOException {
		if (Math.abs((long) position) > MAX_POSITION) {
			throw new IOException("region " + region + " is damaged, it lies outside of any world");
		}
		return position + Math.min(0, size + 1);
	}

	/** What a block had in or on it that an empty new one has not, or null for nothing. */
	private static String contents(CompoundTag tile) {
		if (filled(tile, "Items") || filled(tile, "Book") || filled(tile, "RecordItem") || filled(tile, "item") || tile.contains("LootTable")) {
			return "chests or similar with items";
		}
		if (written(tile.getCompoundOrEmpty("front_text").getListOrEmpty("messages")) || written(tile.getCompoundOrEmpty("back_text").getListOrEmpty("messages"))
				|| written(tile, "Text1") || written(tile, "Text2") || written(tile, "Text3") || written(tile, "Text4")) {
			return "signs with writing";
		}
		if (filled(tile, "patterns") || filled(tile, "Patterns")) {
			return "banners with a pattern";
		}
		if (tile.contains("profile") || tile.contains("SkullOwner") || tile.contains("Owner")) {
			return "heads of a certain player";
		}
		if (filled(tile, "bees") || filled(tile, "Bees")) {
			return "beehives with bees";
		}
		return filled(tile, "sherds") ? "pots with sherds" : null;
	}

	private static boolean filled(CompoundTag tile, String key) {
		return !tile.getListOrEmpty(key).isEmpty() || !tile.getCompoundOrEmpty(key).isEmpty();
	}

	private static boolean written(ListTag lines) {
		return lines.stream().anyMatch(Litematic::written);
	}

	private static boolean written(CompoundTag tile, String key) {
		return tile.contains(key) && written(tile.get(key));
	}

	/** Empty lines are saved as "", as "\"\"" or as {"text":""}, depending on the version. */
	private static boolean written(Tag line) {
		String text = line.asString().orElseGet(line::toString);
		return !text.replaceAll("[\\s\"{}:]|text|null", "").isEmpty();
	}

	static int bits(int paletteSize) {
		return Math.max(2, Integer.SIZE - Integer.numberOfLeadingZeros(paletteSize - 1));
	}

	/** Indexes are packed tightly, so one can start at the end of a long and finish in the next. */
	private static char[] unpack(long[] data, int count, int bits, int paletteSize, String region) throws IOException {
		long needed = ((long) count * bits + 63) / 64;
		if (data.length < needed) {
			throw new IOException("region " + region + " is cut short, it has " + data.length + " of " + needed + " block groups");
		}
		char[] blocks = new char[count];
		long mask = (1L << bits) - 1;
		for (int i = 0; i < count; i++) {
			long start = (long) i * bits;
			int first = (int) (start >> 6);
			int offset = (int) (start & 63);
			long value = data[first] >>> offset;
			if (offset + bits > 64) {
				value |= data[first + 1] << (64 - offset);
			}
			value &= mask;
			if (value >= paletteSize) {
				throw new IOException("region " + region + " is damaged, block " + i + " points outside the palette");
			}
			blocks[i] = (char) value;
		}
		return blocks;
	}

	/** Renames blocks from files saved in older versions, the same way the game updates old worlds. */
	private CompoundTag update(CompoundTag state, DataFixer fixer) {
		int now = SharedConstants.getCurrentVersion().dataVersion().version();
		if (fixer == null || dataVersion >= now) {
			return state;
		}
		Tag updated = fixer.update(References.BLOCK_STATE, new Dynamic<Tag>(NbtOps.INSTANCE, spelled(state)), dataVersion, now).getValue();
		return updated instanceof CompoundTag compound ? compound : state;
	}

	/** The same block with the field names the game used at the time, which are the ones it looks for when updating. */
	private CompoundTag spelled(CompoundTag state) {
		boolean lower = dataVersion >= LOWER_CASE_NAMES;
		if (!state.contains(lower ? "Name" : "id")) {
			return state;
		}
		CompoundTag copy = new CompoundTag();
		copy.putString(lower ? "id" : "Name", blockName(state));
		CompoundTag properties = properties(state);
		if (!properties.isEmpty()) {
			copy.put(lower ? "properties" : "Properties", properties);
		}
		return copy;
	}

	private static CompoundTag properties(CompoundTag state) {
		return state.getCompound("properties").or(() -> state.getCompound("Properties")).orElseGet(CompoundTag::new);
	}

	private static String value(CompoundTag properties, String key) {
		return properties.getString(key).orElseGet(() -> String.valueOf(properties.get(key)));
	}

	/** Properties of a known block that it does not have here, or that cannot be what the file says. */
	private static String unknownDetails(CompoundTag tag) {
		Block block = block(tag);
		CompoundTag properties = properties(tag);
		return block == null ? "" : properties.keySet().stream().sorted().filter(key -> {
			Property<?> property = block.getStateDefinition().getProperty(key);
			return property == null || property.getValue(value(properties, key)).isEmpty();
		}).map(key -> key + "=" + value(properties, key)).collect(Collectors.joining(", "));
	}

	/** The game now writes "id" and "properties". Older files, and mods that kept the old layout, use "Name" and "Properties". */
	private static String blockName(CompoundTag state) {
		return state.getString("id").or(() -> state.getString("Name")).orElse("?");
	}

	private static Block block(CompoundTag tag) {
		Identifier id = Identifier.tryParse(blockName(tag));
		return id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
	}

	private static BlockState parse(CompoundTag tag) {
		Block block = block(tag);
		if (block == null) {
			return null;
		}
		BlockState state = block.defaultBlockState();
		CompoundTag properties = properties(tag);
		for (String key : properties.keySet()) {
			Property<?> property = block.getStateDefinition().getProperty(key);
			if (property != null) {
				state = with(state, property, value(properties, key));
			}
		}
		return state;
	}

	private static <T extends Comparable<T>> BlockState with(BlockState state, Property<T> property, String value) {
		return property.getValue(value).map(v -> state.setValue(property, v)).orElse(state);
	}
}