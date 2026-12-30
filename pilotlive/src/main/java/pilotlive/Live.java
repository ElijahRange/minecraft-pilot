package pilotlive;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import net.fabricmc.loader.api.FabricLoader;

/** Where a mod signs up to be replaceable, and where the others ask for the classes of the version that is in. */
public final class Live {
	/** What {@link Host} and {@link Work} offer. A mod that needs more says so in its fabric.mod.json and then waits for a restart. */
	public static final int LEVEL = 2;

	static final Map<String, Slot> SLOTS = new LinkedHashMap<>();

	private Live() {
	}

	/** From the mod's client entrypoint. first: the version the game has loaded itself. */
	public static void run(String mod, Work first) {
		if (SLOTS.isEmpty()) {
			// Not every mod knows this class, so the others find it under these names, or don't.
			Function<String, Class<?>> type = Live::type;
			Function<String, String> version = Live::version;
			FabricLoader.getInstance().getObjectShare().put("pilotlive:type", type);
			FabricLoader.getInstance().getObjectShare().put("pilotlive:version", version);
		}
		SLOTS.put(mod, new Slot(mod, first));
	}

	/** A class of one of the mods, from the version that is in now, or null if it isn't one of theirs. Don't keep it. */
	public static Class<?> type(String name) {
		Slot slot = SLOTS.get(name.substring(0, Math.max(0, name.indexOf('.'))));
		try {
			return slot == null ? null : Class.forName(name, true, slot.now().loader);
		} catch (ClassNotFoundException | LinkageError e) {
			return null;
		}
	}

	/** The version of a mod that is in now, or null. */
	static String version(String mod) {
		Slot slot = SLOTS.get(mod);
		return slot == null ? null : slot.now().name;
	}
}
