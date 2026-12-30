package schematicpilot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

/** The build being worked on. Kept in a small file so it can be picked up again after a restart. */
final class Project {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String ENDING = ".litematic";
	private static Project current;

	/** The part that is saved. */
	private static final class Saved {
		String file;
		String world;
		int[] corner;
		int turns;
		Map<String, String> swaps = new LinkedHashMap<>();
		/** Places blocks one by one and looks at each, like a player would. */
		boolean careful;
		/** Leaves shulker boxes alone. */
		boolean closed;
		/** Fetches materials for a few layers at a time, instead of all of them before it builds. */
		boolean bitByBit;
		/** Pours the water of the build. Otherwise that is left to the player. */
		boolean pours;
		/** How it treats tools with Mending, see there. Not there means that the bag decides, as in files from before 0.5.0. */
		String mending;
		/** What the player wore and held before a repair, and where, as long as it is not back in its place. See Outfit. */
		Map<String, String> wore;
		String woreIn;
		/** Writes a log for someone outside the game and takes orders from a file, with the number of the last one. */
		boolean helper;
		int helperDone;
		/** What the player brings, and the builder neither fetches nor makes. */
		Set<String> blacklist = new java.util.TreeSet<>();
		/** The tricks that are switched off. */
		Set<String> off = new java.util.TreeSet<>();
		/** By world and dimension, because the same position means something else in another world. */
		Map<String, List<int[]>> chests = new LinkedHashMap<>();
		/** The lowest block of each portal it has seen. */
		Map<String, List<int[]>> portals = new LinkedHashMap<>();
		Map<String, List<int[]>> scaffold = new LinkedHashMap<>();
		/** What stood at each of those scaffold positions, in the same order. */
		Map<String, List<String>> scaffoldBlocks = new LinkedHashMap<>();
		/** Every build that has a place, by world, the latest one last. */
		Map<String, List<Plan>> plans = new LinkedHashMap<>();
		/** Tells a new world from a deleted one of the same name. */
		Map<String, Long> seeds = new LinkedHashMap<>();

		/** Fills in or drops what makes no sense, as in a file from another version. */
		void mend() {
			turns &= 3;
			off = off == null ? new java.util.TreeSet<>() : off;
			blacklist = blacklist == null ? new java.util.TreeSet<>() : blacklist;
			corner = world != null && corner != null && corner.length == 3 ? corner : null;
			swaps = known(swaps);
			chests = positions(chests);
			portals = positions(portals);
			scaffold = positions(scaffold);
			scaffoldBlocks = scaffoldBlocks == null ? new LinkedHashMap<>() : scaffoldBlocks;
			seeds = seeds == null ? new LinkedHashMap<>() : seeds;
			Map<String, List<Plan>> read = plans == null ? Map.of() : plans;
			plans = new LinkedHashMap<>();
			read.forEach((place, list) -> {
				List<Plan> good = new ArrayList<>(list == null ? List.of() : list);
				good.removeIf(p -> p == null || p.file == null || p.corner == null || p.corner.length != 3);
				good.forEach(p -> p.swaps = known(p.swaps));
				plans.put(place, good);
			});
		}

		private static Map<String, List<int[]>> positions(Map<String, List<int[]>> read) {
			Map<String, List<int[]>> good = new LinkedHashMap<>();
			if (read != null) {
				read.forEach((place, list) -> good.put(place, list == null ? List.of() : list.stream().filter(p -> p != null && p.length == 3).toList()));
			}
			return good;
		}

		/** An unknown block would count as air, and swap all of that. */
		private static Map<String, String> known(Map<String, String> read) {
			Map<String, String> good = new LinkedHashMap<>();
			if (read != null) {
				read.forEach((from, to) -> {
					if (block(from) && block(to)) {
						good.put(from, to);
					}
				});
			}
			return good;
		}

		private static boolean block(String name) {
			Identifier id = name == null || name.contains(":") ? null : Identifier.tryParse(name);
			return id != null && BuiltInRegistries.BLOCK.containsKey(id);
		}
	}

	private static final class Plan {
		String file;
		int[] corner;
		int turns;
		Map<String, String> swaps = new LinkedHashMap<>();
	}

	private Saved saved = new Saved();
	private Litematic schematic;
	private Blueprint blueprint;
	/** What each chest held when it was last open, or null when nobody has looked yet. */
	final Map<BlockPos, Map<Item, Integer>> chests = new LinkedHashMap<>();
	/** Chests that could not be opened just now. */
	final Set<BlockPos> shut = new java.util.HashSet<>();
	/** What the shulker boxes in each chest hold. */
	final Map<BlockPos, Map<Item, Integer>> crates = new java.util.HashMap<>();
	/** Climbing blocks that are still standing, with what they are, or an empty name when that is not known. */
	final Map<BlockPos, String> scaffold = new LinkedHashMap<>();
	private String stamp = "";
	private String unreadable = "";
	private boolean saveFailed;
	/** The world that chests and scaffold belong to. */
	private String here = "";

	/** Reads everything again, because another version of the mod has been at it. A schematic whose file is gone is only left in here. */
	static void again(Minecraft mc) {
		Project old = current;
		if (old == null) {
			return;
		}
		current = null;
		Project fresh = current(mc);
		if (old.schematic != null && java.util.Objects.equals(old.saved.file, fresh.saved.file) && fresh.gone(mc)) {
			fresh.schematic = old.schematic;
			fresh.stamp = old.stamp;
		}
	}

	static Project current(Minecraft mc) {
		if (current == null) {
			current = new Project();
			current.load(mc);
		}
		if (mc.level != null && !world(mc).equals(current.here)) {
			current.enter(mc, world(mc));
		}
		return current;
	}

	/** Puts away the positions of the world the player left and gets out those of this one. */
	private void enter(Minecraft mc, String world) {
		keep();
		here = world;
		chests.clear();
		scaffold.clear();
		shut.clear();
		crates.clear();
		if (mc.getSingleplayerServer() != null) {
			long seed = mc.getSingleplayerServer().getWorldGenSettings().options().seed();
			Long before = saved.seeds.put(here, seed);
			if (before != null && before != seed) {
				// Another world with the name of one that was deleted.
				saved.chests.remove(here);
				saved.scaffold.remove(here);
				saved.plans.remove(here);
				saved.corner = here.equals(saved.world) ? null : saved.corner;
			}
		}
		List<Plan> plans = saved.plans.getOrDefault(here, List.of());
		Plan same = plan(saved.file);
		if (here.equals(saved.world)) {
			if (saved.corner == null && same != null) {
				take(same);
			}
		} else if (!plans.isEmpty()) {
			take(plans.getLast());
		} else {
			saved.corner = null;
			blueprint = null;
		}
		saved.chests.getOrDefault(here, List.of()).forEach(p -> chests.put(new BlockPos(p[0], p[1], p[2]), null));
		portals.clear();
		saved.portals.getOrDefault(here, List.of()).forEach(p -> portals.add(new BlockPos(p[0], p[1], p[2])));
		List<int[]> standing = saved.scaffold.getOrDefault(here, List.of());
		List<String> blocks = saved.scaffoldBlocks.getOrDefault(here, List.of());
		for (int i = 0; i < standing.size(); i++) {
			int[] p = standing.get(i);
			scaffold.put(new BlockPos(p[0], p[1], p[2]), blocks.size() == standing.size() && blocks.get(i) != null ? blocks.get(i) : "");
		}
	}

	/** The build of this file in this world, or null. */
	private Plan plan(String file) {
		return saved.plans.getOrDefault(here, List.of()).stream().filter(p -> p.file.equals(file)).findFirst().orElse(null);
	}

	private void take(Plan plan) {
		if (!plan.file.equals(saved.file)) {
			schematic = null;
		}
		saved.file = plan.file;
		saved.world = here;
		saved.corner = plan.corner;
		saved.turns = plan.turns & 3;
		saved.swaps = new LinkedHashMap<>(plan.swaps);
		blueprint = null;
	}

	private void keep() {
		if (!here.isEmpty()) {
			keep(saved.chests, chests.keySet());
			keep(saved.portals, portals);
			keep(saved.scaffold, scaffold.keySet());
			saved.scaffoldBlocks.put(here, List.copyOf(scaffold.values()));
		}
		if (saved.file != null && saved.corner != null && saved.world != null) {
			Plan plan = new Plan();
			plan.file = saved.file;
			plan.corner = saved.corner;
			plan.turns = saved.turns;
			plan.swaps = new LinkedHashMap<>(saved.swaps);
			List<Plan> plans = saved.plans.computeIfAbsent(saved.world, w -> new ArrayList<>());
			plans.removeIf(p -> p.file.equals(plan.file));
			plans.add(plan);
		}
	}

	/** Lets go of climbing blocks that are taken away between runs, so that whatever comes there later is left alone. */
	static void watch(Minecraft mc) {
		if (mc.level == null || mc.player == null || Pilot.running()) {
			return;
		}
		Project project = current(mc);
		if (project.scaffold.entrySet().removeIf(e -> mc.level.isLoaded(e.getKey()) && !stands(mc.level.getBlockState(e.getKey()), e.getValue()))) {
			project.save(mc);
		}
	}

	/** Whether a climbing block is still what it was. Grass may have grown over dirt. */
	static boolean stands(BlockState state, String block) {
		String id = Terrain.id(state);
		if (block.isEmpty()) {
			return Bag.scaffold(id) || id.equals("grass_block") || id.equals("crafting_table") || id.equals("furnace") || state.is(BlockTags.LOGS);
		}
		return id.equals(block) || block.equals("dirt") && id.equals("grass_block");
	}

	private void keep(Map<String, List<int[]>> all, Set<BlockPos> positions) {
		if (positions.isEmpty()) {
			all.remove(here);
		} else {
			all.put(here, positions.stream().map(Project::numbers).toList());
		}
	}

	static Path folder(Minecraft mc) {
		return mc.gameDirectory.toPath().resolve("schematics");
	}

	private static Path settings(Minecraft mc) {
		return mc.gameDirectory.toPath().resolve("config").resolve("schematicpilot.json");
	}

	static List<String> files(Minecraft mc) {
		Path folder = folder(mc);
		if (!Files.isDirectory(folder)) {
			return List.of();
		}
		try (Stream<Path> files = Files.walk(folder, 4)) {
			return files.filter(f -> named(f.toString()) && Files.isRegularFile(f)).map(f -> bare(folder.relativize(f).toString().replace('\\', '/'))).sorted().toList();
		} catch (IOException | java.io.UncheckedIOException e) {
			return List.of();
		}
	}

	private static boolean named(String file) {
		return file.toLowerCase(Locale.ROOT).endsWith(ENDING);
	}

	private static String bare(String file) {
		return named(file) ? file.substring(0, file.length() - ENDING.length()) : file;
	}

	Set<String> blacklist() {
		return saved.blacklist;
	}

	/** The number the land of this world was made from, or null when nobody has said. In single player the game knows it. */
	Long seed(Minecraft mc) {
		if (mc.getSingleplayerServer() != null) {
			return mc.getSingleplayerServer().getWorldGenSettings().options().seed();
		}
		Long told = saved.seeds.get(place(mc));
		return told != null ? told : seedOfTaskPilot(mc);
	}

	void seed(Minecraft mc, long seed) {
		saved.seeds.put(place(mc), seed);
	}

	/** Said there with /pilot end seed. It keeps what it knows about each world in a file named after it. */
	private static Long seedOfTaskPilot(Minecraft mc) {
		Path file = mc.gameDirectory.toPath().resolve("config").resolve("taskpilot-end-" + Integer.toHexString(place(mc).hashCode()) + ".properties");
		if (!Files.exists(file)) {
			return null;
		}
		java.util.Properties stored = new java.util.Properties();
		try (var in = Files.newBufferedReader(file)) {
			stored.load(in);
			String text = stored.getProperty("seed");
			return text == null ? null : Long.valueOf(text);
		} catch (IOException | IllegalArgumentException e) {
			Pilot.debug("could not read " + file.getFileName() + ": " + e);
			return null;
		}
	}

	/** Portals in this world and dimension. */
	final Set<BlockPos> portals = new java.util.LinkedHashSet<>();
	private static final double PORTAL_NEAR = 2000;

	/** The nearest portal that is not a day's march away, or null. */
	BlockPos portal(BlockPos from) {
		return portals.stream().filter(p -> p.closerThan(from, PORTAL_NEAR)).min(java.util.Comparator.comparingDouble(p -> p.distSqr(from))).orElse(null);
	}

	/** Where one comes out in the Nether, as far as that is known. */
	BlockPos beyond(Minecraft mc, BlockPos portal) {
		BlockPos over = new BlockPos(Math.floorDiv(portal.getX(), 8), 64, Math.floorDiv(portal.getZ(), 8));
		return saved.portals.getOrDefault(place(mc) + ", minecraft:the_nether", List.of()).stream().map(p -> new BlockPos(p[0], p[1], p[2]))
				.filter(p -> Math.hypot(p.getX() - over.getX(), p.getZ() - over.getZ()) < 24).min(java.util.Comparator.comparingDouble(p -> p.distSqr(over))).orElse(over);
	}

	private static String place(Minecraft mc) {
		return mc.getCurrentServer() != null ? mc.getCurrentServer().isRealm() ? "realm, " + mc.getCurrentServer().name : mc.getCurrentServer().ip
				: mc.getSingleplayerServer() != null ? "single player, " + mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize().getFileName() : "unknown";
	}

	/** The world and dimension, so a build is not carried on in the wrong place. */
	static String world(Minecraft mc) {
		// A Realm can get another address every time it starts, but keeps its name.
		String place = mc.getCurrentServer() != null ? mc.getCurrentServer().isRealm() ? "realm, " + mc.getCurrentServer().name : mc.getCurrentServer().ip
				// Its folder, because two worlds can have the same name.
				: mc.getSingleplayerServer() != null ? "single player, " + mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize().getFileName() : "unknown";
		return place + ", " + mc.level.dimension().identifier();
	}

	/** The folder of the world, because two worlds can have the same name. */
	private static String save(net.minecraft.server.MinecraftServer server) {
		return server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).normalize().getFileName().toString();
	}

	private void load(Minecraft mc) {
		Path file = settings(mc);
		if (!Files.exists(file)) {
			return;
		}
		try {
			Saved read = GSON.fromJson(Files.readString(file), Saved.class);
			if (read != null) {
				read.mend();
				saved = read;
				saved.turns &= 3;
				if (saved.world == null || saved.corner != null && saved.corner.length != 3) {
					saved.corner = null;
				}
			}
		} catch (IOException | RuntimeException e) {
			Pilot.debug("could not read " + file + ": " + e);
			Path aside = file.resolveSibling(file.getFileName() + ".bad");
			try {
				Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
			} catch (IOException e2) {
				Pilot.debug("could not put it aside: " + e2);
			}
			Pilot.trouble(mc, "I could not read my settings, so I start with empty ones. The old file is now " + aside.getFileName()
					+ " in the config folder. Load the schematic, choose its place and add the chests again. Take down climbing blocks that are still standing yourself.");
		}
	}

	void save(Minecraft mc) {
		keep();
		Path file = settings(mc);
		Path fresh = file.resolveSibling(file.getFileName() + ".new");
		try {
			Files.createDirectories(file.getParent());
			// Written beside it first, so that a crash never leaves half a file.
			Files.writeString(fresh, GSON.toJson(saved));
			try {
				Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException e) {
				// Windows refuses this while another program, such as a virus scanner, has the old file open.
				Files.writeString(file, GSON.toJson(saved));
				Files.deleteIfExists(fresh);
			}
			saveFailed = false;
		} catch (IOException e) {
			Pilot.debug("could not save the project: " + e);
			try {
				Files.deleteIfExists(fresh);
			} catch (IOException e2) {
				Pilot.debug("could not remove " + fresh + ": " + e2);
			}
			if (!saveFailed) {
				saveFailed = true;
				Pilot.trouble(mc, "I could not save my settings in " + file + ". When the game closes I forget this build's place, the chests and which climbing blocks are mine. Is the file write-protected?");
			}
		}
	}

	private static int[] numbers(BlockPos pos) {
		return new int[] {pos.getX(), pos.getY(), pos.getZ()};
	}

	String file() {
		return saved.file;
	}

	/** Reads a schematic by name. One that was not built in this world before starts without a position. */
	void open(Minecraft mc, String name) throws IOException {
		Path folder = folder(mc).normalize();
		Path file;
		name = name.strip();
		if (name.length() > 1 && name.startsWith("\"") && name.endsWith("\"")) {
			name = name.substring(1, name.length() - 1);
		}
		try {
			file = folder.resolve(name + ENDING).normalize();
			if (named(name) && !Files.exists(file)) {
				name = bare(name);
				file = folder.resolve(name + ENDING).normalize();
			}
		} catch (InvalidPathException e) {
			throw new IOException("a file cannot have that name");
		}
		if (!file.startsWith(folder)) {
			throw new IOException("the file has to be in the schematics folder");
		}
		if (!Files.exists(file)) {
			for (String other : new String[] {".schem", ".schematic", ".nbt"}) {
				if (Files.exists(folder.resolve(name + other)) || name.endsWith(other) && Files.exists(folder.resolve(name))) {
					throw new IOException("it is a " + other + " file, and I only read .litematic. Litematica can load it and save it as .litematic");
				}
			}
			throw new IOException("there is no " + folder.relativize(file) + " in " + folder);
		}
		String read = stamp(file);
		schematic = Litematic.read(file, mc.getFixerUpper());
		stamp = read;
		if (!name.equals(saved.file)) {
			keep();
			saved.file = name;
			saved.world = here.isEmpty() ? null : here;
			saved.corner = null;
			saved.turns = 0;
			saved.swaps = new LinkedHashMap<>();
			if (plan(name) != null) {
				take(plan(name));
			}
		}
		blueprint = null;
	}

	/** Changes when the file does. Empty when there is none. */
	private static String stamp(Path file) {
		try {
			return Files.size(file) + " " + Files.getLastModifiedTime(file);
		} catch (IOException e) {
			return "";
		}
	}

	/** The file has been deleted or renamed since it was read. */
	boolean gone(Minecraft mc) {
		return stamp(folder(mc).resolve(saved.file + ".litematic")).isEmpty();
	}

	/** The schematic, read again from its file after a restart or when the file has changed. Null when none was chosen or it cannot be read. */
	Litematic schematic(Minecraft mc) {
		if (saved.file != null && (schematic == null || !gone(mc) && !stamp(folder(mc).resolve(saved.file + ".litematic")).equals(stamp))) {
			schematic = null;
			blueprint = null;
			try {
				open(mc, saved.file);
			} catch (IOException | RuntimeException e) {
				Pilot.debug("could not read " + saved.file + ": " + e);
				unreadable = e.getMessage() == null ? e.toString() : e.getMessage();
			}
		}
		return schematic;
	}

	void place(Minecraft mc, BlockPos corner) {
		saved.corner = numbers(corner);
		saved.world = world(mc);
		blueprint = null;
	}

	void turn(int quarters) {
		saved.turns = quarters & 3;
		blueprint = null;
	}

	boolean helper() {
		return saved.helper;
	}

	void helper(boolean on) {
		saved.helper = on;
	}

	int helperDone() {
		return saved.helperDone;
	}

	void helperDone(int number) {
		saved.helperDone = Math.max(saved.helperDone, number);
	}

	/** May open shulker boxes, take materials out and put some in. */
	boolean boxes() {
		return !saved.closed;
	}

	void boxes(boolean on) {
		saved.closed = !on;
	}

	/** Gathers everything the build takes before it places the first block. */
	boolean stock() {
		return !saved.bitByBit;
	}

	void stock(boolean on) {
		saved.bitByBit = !on;
	}

	Mending.Mode mending() {
		return Mending.Mode.of(saved.mending);
	}

	void mending(Mending.Mode mode) {
		saved.mending = mode == Mending.Mode.AUTO ? null : mode.id();
	}

	/** Null when there is nothing to put back in this world. The dimension does not matter. */
	Map<String, String> wore(Minecraft mc) {
		return saved.wore == null || saved.woreIn == null || !saved.woreIn.equals(place(mc)) ? null : saved.wore;
	}

	/** Saved at once, because nobody knows when the connection goes. */
	void wore(Minecraft mc, Map<String, String> wore) {
		saved.wore = wore;
		saved.woreIn = wore == null ? null : place(mc);
		save(mc);
	}

	private static final String WORKSHOP = "workshop";

	/** Makes what it can out of the things in the chests before it builds, whole stacks at a time. It gathers nothing for that, so stock() has no say in it. */
	boolean workshop() {
		return !saved.off.contains(WORKSHOP);
	}

	void workshop(boolean on) {
		if (on) {
			saved.off.remove(WORKSHOP);
		} else {
			saved.off.add(WORKSHOP);
		}
	}

	/** Whether the water in the file is part of the work. */
	boolean water() {
		return saved.pours;
	}

	void water(boolean on) {
		saved.pours = on;
		blueprint = null;
	}

	boolean fast() {
		return !saved.careful;
	}

	void fast(boolean on) {
		saved.careful = !on;
	}

	Set<Tricks.Kind> tricks() {
		Set<Tricks.Kind> on = java.util.EnumSet.allOf(Tricks.Kind.class);
		on.removeIf(kind -> saved.off.contains(kind.id()));
		return on;
	}

	void trick(Tricks.Kind kind, boolean on) {
		if (on) {
			saved.off.remove(kind.id());
		} else {
			saved.off.add(kind.id());
		}
	}

	int turns() {
		return saved.turns;
	}

	Map<String, String> swaps() {
		return saved.swaps;
	}

	void swap(String from, String to) {
		if (from.equals(to)) {
			saved.swaps.remove(from);
		} else {
			saved.swaps.put(from, to);
		}
		blueprint = null;
	}

	/** Why building cannot start, or null when a schematic is loaded and has a position in this world. */
	String problem(Minecraft mc) {
		if (saved.file == null) {
			return "Load a schematic first: /builder load <name>";
		}
		if (schematic(mc) == null) {
			return "Could not read " + saved.file + ".litematic: " + unreadable;
		}
		if (saved.world != null && !world(mc).equals(saved.world)) {
			return "This build belongs to another place (" + saved.world + "). Use /builder here to put it in this one.";
		}
		if (saved.corner == null) {
			return "Choose where it goes first: /builder here, or /builder at <x> <y> <z>";
		}
		Blueprint plan = blueprint(mc);
		if (plan.corner.getY() < mc.level.getMinY() || (long) plan.corner.getY() + plan.sizeY - 1 > mc.level.getMaxY()) {
			return "It does not fit between the bottom and the top of the world at this height.";
		}
		if (!mc.level.getWorldBorder().isWithinBounds(plan.corner) || !mc.level.getWorldBorder().isWithinBounds(plan.far())) {
			return "It does not fit inside the world border there.";
		}
		return null;
	}

	/** The plan as it was last worked out, or null when something has changed since. */
	Blueprint placed() {
		return blueprint;
	}

	/** How far the player is from the nearest part of the build. */
	double away(Minecraft mc) {
		Blueprint plan = blueprint(mc);
		return Math.sqrt(new net.minecraft.world.phys.AABB(Vec3.atLowerCornerOf(plan.corner), Vec3.atLowerCornerOf(plan.far()).add(1, 1, 1))
				.distanceToSqr(mc.player.position()));
	}

	Blueprint blueprint(Minecraft mc) {
		if (blueprint == null) {
			blueprint = new Blueprint(schematic(mc), new BlockPos(saved.corner[0], saved.corner[1], saved.corner[2]),
					Rotation.values()[saved.turns], Rules.swapper(saved.swaps), saved.pours);
		}
		return blueprint;
	}
}