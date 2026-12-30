package taskpilot;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.storage.LevelResource;

/** What it knows about the End of one world, kept in a file so it can go on after a restart. */
final class EndMemory {
	private static final int SAVE_EVERY = 100;

	private final Path file;
	private final String world;
	Long seed;
	boolean loot = true;
	final Set<String> done = new LinkedHashSet<>();
	/** Squares of the map without a city, or with one that is finished. Only for the search without a seed. */
	final Set<String> seen = new LinkedHashSet<>();
	/** Parts of the map with a way through, so no bridge is built twice. */
	final Set<Long> paved = new HashSet<>();
	/** Where the trip began, or null when none is under way. */
	BlockPos home;
	/** Where it was last. */
	BlockPos at;
	int citiesLeft;
	/** Places it stood on since home, close enough together to walk back along. */
	final List<BlockPos> trail = new ArrayList<>();
	/** Those of them where the land is thick enough to dig for blocks. */
	final Set<BlockPos> ground = new HashSet<>();
	/** A shulker box it has put down and not taken along again yet, and an ender chest. */
	BlockPos box;
	BlockPos chest;
	/** Whether it may fly, and whether it has flown on this trip, so that there is no way back over the ground. */
	boolean fly = true;
	boolean flown;
	/** Slots of the ender chest with loot that is in no box yet, and what is in them. All else in there is the player's. */
	final Map<Integer, String> loose = new HashMap<>();
	/** The one of its boxes in the ender chest that has room left, by what is in it, or empty. */
	String boxed = "";
	/** The weapons, tools, armour and filled boxes the player brought along, and how many of each. Those it finds are loot. */
	final Map<String, Integer> own = new HashMap<>();
	private int unsaved;

	private EndMemory(String world, Path folder) {
		this.world = world;
		this.file = folder.resolve("taskpilot-end-" + Integer.toHexString(world.hashCode()) + ".properties");
	}

	static EndMemory of(Minecraft mc) {
		EndMemory memory = new EndMemory(world(mc), FabricLoader.getInstance().getConfigDir());
		memory.load();
		return memory;
	}

	/** A Realm can get another address every time it starts, but keeps its name. */
	static String world(Minecraft mc) {
		if (mc.getCurrentServer() != null) {
			return mc.getCurrentServer().isRealm() ? "realm, " + mc.getCurrentServer().name : mc.getCurrentServer().ip;
		}
		return mc.getSingleplayerServer() == null ? "unknown" : "single player, " + mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).normalize().getFileName();
	}

	private void load() {
		if (!Files.exists(file)) {
			return;
		}
		Properties stored = new Properties();
		try (Reader in = Files.newBufferedReader(file)) {
			stored.load(in);
			String text = stored.getProperty("seed");
			seed = text == null ? null : Long.valueOf(text);
			loot = !"off".equals(stored.getProperty("loot"));
			parts(stored.getProperty("done")).forEach(done::add);
			parts(stored.getProperty("seen")).forEach(seen::add);
			parts(stored.getProperty("paved")).forEach(p -> paved.add(Long.valueOf(p)));
			parts(stored.getProperty("trail")).forEach(p -> trail.add(place(p)));
			parts(stored.getProperty("ground")).forEach(p -> ground.add(place(p)));
			home = stored.getProperty("home") == null ? null : place(stored.getProperty("home"));
			at = stored.getProperty("at") == null ? null : place(stored.getProperty("at"));
			citiesLeft = Integer.parseInt(stored.getProperty("citiesLeft", "0"));
			box = stored.getProperty("box") == null ? null : place(stored.getProperty("box"));
			chest = stored.getProperty("chest") == null ? null : place(stored.getProperty("chest"));
			fly = !"off".equals(stored.getProperty("fly"));
			flown = "yes".equals(stored.getProperty("flown"));
			boxed = stored.getProperty("boxed", "");
			parts(stored.getProperty("loose")).forEach(p -> loose.put(Integer.valueOf(p.split("=")[0]), p.split("=")[1]));
			parts(stored.getProperty("own")).forEach(p -> own.put(p.split("=")[0], Integer.valueOf(p.split("=")[1])));
		} catch (IOException | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
			System.out.println("[TaskPilot] cannot read " + file + ": " + e);
		}
	}

	static List<String> parts(String text) {
		return text == null || text.isBlank() ? List.of() : List.of(text.split(";"));
	}

	private static String pairs(Map<?, ?> map) {
		return String.join(";", map.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList());
	}

	static BlockPos place(String text) {
		String[] n = text.split(",");
		return new BlockPos(Integer.parseInt(n[0]), Integer.parseInt(n[1]), Integer.parseInt(n[2]));
	}

	static String text(BlockPos pos) {
		return pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}

	/** Returns false when it could not be written. */
	boolean save() {
		unsaved = 0;
		Properties stored = new Properties();
		if (seed != null) {
			stored.setProperty("seed", seed.toString());
		}
		stored.setProperty("world", world);
		stored.setProperty("loot", loot ? "on" : "off");
		stored.setProperty("done", String.join(";", done));
		stored.setProperty("seen", String.join(";", seen));
		stored.setProperty("paved", String.join(";", paved.stream().map(String::valueOf).toList()));
		stored.setProperty("trail", String.join(";", trail.stream().map(EndMemory::text).toList()));
		stored.setProperty("ground", String.join(";", ground.stream().map(EndMemory::text).toList()));
		if (home != null) {
			stored.setProperty("home", text(home));
		}
		if (at != null) {
			stored.setProperty("at", text(at));
		}
		stored.setProperty("citiesLeft", String.valueOf(citiesLeft));
		if (box != null) {
			stored.setProperty("box", text(box));
		}
		if (chest != null) {
			stored.setProperty("chest", text(chest));
		}
		stored.setProperty("fly", fly ? "on" : "off");
		stored.setProperty("flown", flown ? "yes" : "no");
		stored.setProperty("boxed", boxed);
		stored.setProperty("loose", pairs(loose));
		stored.setProperty("own", pairs(own));
		return write(file, stored, "TaskPilot: the End of one world");
	}

	/** Returns false when it could not be written. */
	static boolean write(Path file, Properties stored, String title) {
		Path fresh = file.resolveSibling(file.getFileName() + ".new");
		try {
			// A crash halfway through writing must not lose the way home.
			try (Writer out = Files.newBufferedWriter(fresh)) {
				stored.store(out, title);
			}
			Files.move(fresh, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			return true;
		} catch (IOException e) {
			System.out.println("[TaskPilot] cannot write " + file + ": " + e);
			return false;
		}
	}

	/** The trip is over, or there never was one. */
	void arrived() {
		home = null;
		at = null;
		flown = false;
		trail.clear();
		ground.clear();
		// Until the next trip the player may put things of their own in there.
		loose.clear();
		citiesLeft = 0;
	}

	/** Called every tick with the block it stands on. Returns true when that is a new place. */
	boolean walked(BlockPos feet) {
		boolean fresh = trail.isEmpty() || !trail.getLast().closerThan(feet, 4);
		if (fresh) {
			trail.add(feet.immutable());
			paved.add(EndMap.cell(feet));
			unsaved++;
		}
		if (unsaved > 0 && ++unsaved > SAVE_EVERY) {
			save();
		}
		return fresh;
	}
}
