package pilotmenu;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import net.minecraft.world.item.Item;

/**
 * What the two bots are doing and how they are set, read out of them by the names of their methods. Both change every few hours and
 * neither knows of this menu, so whatever isn't there any more only leaves a gap here: nothing in this class ever fails.
 */
final class Bots {
	/** The part is -1 when nobody knows how much is left. */
	record State(boolean there, boolean running, boolean busy, String status, String last, float part, String count) {
	}

	/** The build that is set up. The corner is null as long as it has no place in this world. */
	record Plan(String file, BlockPos corner, int sizeX, int sizeY, int sizeZ, int turns, Map<String, String> swaps, Map<BlockPos, Map<Item, Integer>> chests) {
	}

	/** For the test games: as if a new version had renamed everything in there. */
	static boolean blind;

	private static final long FRESH = 200;
	private static final String IDLE = "Nothing running.";
	/** One of several chunks: how many are done counts too, not only how far this one is. */
	private static final Pattern CHUNKS = Pattern.compile("Chunk (\\d+) of (\\d+):(?:.*?(\\d+)%)?.*");
	private static final Pattern PERCENT = Pattern.compile("(\\d+(?:[.,]\\d+)?) ?%");
	private static final Pattern PARTS = Pattern.compile("(\\d[\\d,.]*) ?(?:/|of) ?(\\d[\\d,.]*)");

	private static final Map<Side, State> STATES = new EnumMap<>(Side.class);
	private static final Map<Side, Long> READ = new EnumMap<>(Side.class);
	private static final Map<Side, Long> SINCE = new EnumMap<>(Side.class);
	private static final Map<Side, Float> PARTS_KNOWN = new EnumMap<>(Side.class);
	private static final Map<String, Method> METHODS = new HashMap<>();
	private static final Map<String, Object[]> KEPT = new HashMap<>();

	private Bots() {
	}

	static boolean there(Side side) {
		return FabricLoader.getInstance().isModLoaded(side.id);
	}

	/** Whether the installed one is at least this new. */
	static boolean since(Side side, String version) {
		try {
			return there(side) && net.fabricmc.loader.api.Version.parse(version(side)).compareTo(net.fabricmc.loader.api.Version.parse(version)) >= 0;
		} catch (net.fabricmc.loader.api.VersionParsingException e) {
			return false;
		}
	}

	static String version(Side side) {
		if (live("pilotlive:version", side.id) instanceof String version) {
			return version;
		}
		return FabricLoader.getInstance().getModContainer(side.id).map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("not installed");
	}

	static State state(Side side) {
		long now = Util.getMillis();
		State state = STATES.get(side);
		if (state == null || now - READ.get(side) > FRESH) {
			state = read(side);
			// On an errand, such as to the chests, a job does not say how far it is. It has not gone back to nothing, though.
			if (!state.running()) {
				PARTS_KNOWN.remove(side);
			} else if (state.part() >= 0) {
				PARTS_KNOWN.put(side, state.part());
			} else if (PARTS_KNOWN.containsKey(side)) {
				state = new State(true, true, true, state.status(), state.last(), PARTS_KNOWN.get(side), state.count());
			}
			STATES.put(side, state);
			READ.put(side, now);
			if (!state.running()) {
				SINCE.remove(side);
			} else {
				SINCE.putIfAbsent(side, now);
			}
		}
		return state;
	}

	/** After a command, so that the next look sees what it did. */
	static void stale() {
		STATES.clear();
		KEPT.clear();
	}

	/** Since when each bot has been at work, for another version of the menu. */
	static void handOver(Map<String, Object> left) {
		Map<String, Long> since = new HashMap<>();
		SINCE.forEach((side, at) -> since.put(side.id, at));
		left.put("since", since);
	}

	static void takeOver(Map<String, Object> left) {
		stale();
		if (left.get("since") instanceof Map<?, ?> since) {
			SINCE.clear();
			for (Side side : Side.values()) {
				if (since.get(side.id) instanceof Long at) {
					SINCE.put(side, at);
				}
			}
		}
	}

	static long seconds(Side side) {
		return SINCE.containsKey(side) ? (Util.getMillis() - SINCE.get(side)) / 1000 : 0;
	}

	private static State read(Side side) {
		if (!there(side)) {
			return new State(false, false, false, "Not installed", "", -1, "");
		}
		String pilot = side.id + ".Pilot";
		if (type(pilot) == null) {
			return new State(true, false, false, "Can't be read, its stop key works", "", -1, "");
		}
		boolean running = Boolean.TRUE.equals(ask(pilot, "running"));
		String status = text(ask(pilot, "status"), running ? "Working" : IDLE);
		boolean busy = running || !status.equals(IDLE);
		String last = text(ask(pilot, "lastResult"), "");
		float part = -1;
		String count = "";
		if (busy) {
			Object build = side == Side.BUILDER ? ask(pilot, "building") : null;
			if (build != null && ask(build, "up") instanceof Integer up && ask(build, "total") instanceof Integer total && total > 0) {
				part = (float) up / total;
				count = Words.number(up) + " of " + Words.number(total);
			} else {
				part = part(status);
			}
		}
		return new State(true, running, busy, busy ? status : "Ready", last, part, count);
	}

	/** The mods write how far they are into their status, one as 40 %, another as 12/64. */
	static float part(String status) {
		Matcher chunks = CHUNKS.matcher(status);
		if (chunks.matches()) {
			float now = chunks.group(3) == null ? 0 : plain(chunks.group(3)) / 100;
			return Math.clamp((plain(chunks.group(1)) - 1 + now) / Math.max(1, plain(chunks.group(2))), 0f, 1f);
		}
		Matcher percent = PERCENT.matcher(status);
		if (percent.find()) {
			return Math.clamp(Float.parseFloat(percent.group(1).replace(',', '.')) / 100, 0f, 1f);
		}
		Matcher parts = PARTS.matcher(status);
		if (parts.find()) {
			float all = plain(parts.group(2));
			return all <= 0 ? -1 : Math.clamp(plain(parts.group(1)) / all, 0f, 1f);
		}
		return -1;
	}

	private static float plain(String number) {
		String digits = number.replaceAll("\\D", "");
		return digits.isEmpty() || digits.length() > 9 ? 0 : Integer.parseInt(digits);
	}

	private static String text(Object text, String otherwise) {
		return text instanceof String s && !s.isBlank() ? s : otherwise;
	}

	// ---- How they are set ----

	/** A switch of TaskPilot, or null when it can't be told. It reads a file for that, so not in every frame. */
	static Boolean setting(String name) {
		return kept("setting " + name, 500, () -> ask("taskpilot.Tricks", "setting", name)) instanceof Boolean on ? on : null;
	}

	private static Object project() {
		return ask("schematicpilot.Project", "current", Minecraft.getInstance());
	}

	static Boolean plan(String name) {
		return ask(project(), name) instanceof Boolean on ? on : null;
	}

	/** The builder's setting for tools with Mending and what comes of it, such as "auto on", or null for one that doesn't know it. */
	static String mending() {
		return kept("mending", FRESH, () -> ask("schematicpilot.Mending", "state", Minecraft.getInstance())) instanceof String state ? state : null;
	}

	static Boolean endFly() {
		return look(memory(), "fly") instanceof Boolean on ? on : null;
	}

	static Boolean endLoot() {
		return look(memory(), "loot") instanceof Boolean on ? on : null;
	}

	static boolean endSeed() {
		return look(memory(), "seed") != null;
	}

	static int endDone() {
		return look(memory(), "done") instanceof Collection<?> done ? done.size() : 0;
	}

	private static Object memory() {
		return kept("memory", 1000, () -> ask("taskpilot.EndMemory", "of", Minecraft.getInstance()));
	}

	static Boolean cheat(Side side, String name) {
		if (side == Side.PILOT) {
			return setting(name);
		}
		return ask(project(), "tricks") instanceof Collection<?> on ? on.stream().anyMatch(kind -> kind.toString().equalsIgnoreCase(name)) : null;
	}

	/** The mod's own words for what one of its cheats does. */
	static String cheatDoes(Side side, String name) {
		Class<?> kinds = type(side.id + ".Tricks$Kind");
		if (kinds != null && kinds.getEnumConstants() != null) {
			for (Object kind : kinds.getEnumConstants()) {
				if (kind.toString().equalsIgnoreCase(name)) {
					return text(look(kind, "does"), "");
				}
			}
		}
		return "";
	}

	static Plan plan() {
		return kept("plan", FRESH, Bots::readPlan) instanceof Plan plan ? plan : null;
	}

	@SuppressWarnings("unchecked")
	private static Plan readPlan() {
		Object project = project();
		if (project == null) {
			return null;
		}
		BlockPos corner = null;
		int[] size = new int[3];
		Object placed = ask(project, "placed");
		if (placed != null) {
			corner = look(placed, "corner") instanceof BlockPos pos ? pos : null;
			size = new int[] {number(look(placed, "sizeX")), number(look(placed, "sizeY")), number(look(placed, "sizeZ"))};
		} else {
			// It works its place out only when somebody asks for it. Until then the corner stands in what it saved, with the world it belongs to.
			Object saved = look(project, "saved");
			if (look(saved, "corner") instanceof int[] at && at.length == 3 && String.valueOf(look(saved, "world")).equals(String.valueOf(ask("schematicpilot.Project", "world", Minecraft.getInstance())))) {
				corner = new BlockPos(at[0], at[1], at[2]);
			}
		}
		Map<String, String> swaps = ask(project, "swaps") instanceof Map<?, ?> map ? (Map<String, String>) map : Map.of();
		Map<BlockPos, Map<Item, Integer>> chests = look(project, "chests") instanceof Map<?, ?> map ? (Map<BlockPos, Map<Item, Integer>>) map : Map.of();
		return new Plan(ask(project, "file") instanceof String file ? file : null, corner, size[0], size[1], size[2], number(ask(project, "turns")), new HashMap<>(swaps), new java.util.LinkedHashMap<>(chests));
	}

	@SuppressWarnings("unchecked")
	static List<String> schematics() {
		return kept("files", 2000, () -> ask("schematicpilot.Project", "files", Minecraft.getInstance())) instanceof List<?> files ? (List<String>) files : List.of();
	}

	static java.nio.file.Path folder() {
		return ask("schematicpilot.Project", "folder", Minecraft.getInstance()) instanceof java.nio.file.Path path ? path : Minecraft.getInstance().gameDirectory.toPath().resolve("schematics");
	}

	/** What the mod's own help says about a command, for those this menu doesn't know. */
	static String help(Side side, String rest) {
		Object help = look(type(side.id + "." + side.title + "Client"), null, "HELP");
		if (help instanceof String[] lines) {
			String word = rest.split(" ")[0];
			for (String line : lines) {
				if (line.contains("/" + side.command + " " + word) && line.contains(" - ")) {
					return Words.sentence(line.substring(line.indexOf(" - ") + 3));
				}
			}
		}
		return "";
	}

	private static int number(Object number) {
		return number instanceof Integer i ? i : 0;
	}

	// ---- Reading by name ----

	private interface Reader {
		Object read();
	}

	private static Object kept(String key, long millis, Reader reader) {
		long now = Util.getMillis();
		Object[] kept = KEPT.get(key);
		if (kept == null || now - (long) kept[0] > millis) {
			kept = new Object[] {now, reader.read()};
			KEPT.put(key, kept);
		}
		return kept[1];
	}

	/** A bot can be replaced while the game runs. Then there are several classes by one name, and the mod that does it knows the right one. */
	@SuppressWarnings("unchecked")
	private static Object live(String what, String name) {
		return FabricLoader.getInstance().getObjectShare().get(what) instanceof java.util.function.Function<?, ?> known ? ((java.util.function.Function<String, Object>) known).apply(name) : null;
	}

	private static Class<?> type(String name) {
		if (blind) {
			return null;
		}
		if (live("pilotlive:type", name) instanceof Class<?> now) {
			return now;
		}
		try {
			return Class.forName(name, false, Bots.class.getClassLoader());
		} catch (ClassNotFoundException | LinkageError e) {
			return null;
		}
	}

	private static Object ask(String type, String method, Object... with) {
		return ask(type(type), null, method, with);
	}

	private static Object ask(Object target, String method, Object... with) {
		return target == null ? null : target instanceof String type ? ask(type(type), null, method, with) : ask(target.getClass(), target, method, with);
	}

	private static Object ask(Class<?> type, Object target, String name, Object... with) {
		if (type == null) {
			return null;
		}
		try {
			String key = type.getName() + "." + name + "/" + with.length;
			if (METHODS.containsKey(key) && METHODS.get(key).getDeclaringClass() != type) {
				METHODS.remove(key);
			}
			Method method = METHODS.computeIfAbsent(key, k -> {
				for (Method m : type.getDeclaredMethods()) {
					// A switch has a method with the same name that sets it, which takes one more.
					if (m.getName().equals(name) && m.getParameterCount() == with.length && !m.isSynthetic()) {
						m.setAccessible(true);
						return m;
					}
				}
				return null;
			});
			return method == null ? null : method.invoke(target, with);
		} catch (InvocationTargetException | IllegalAccessException | RuntimeException | LinkageError e) {
			return null;
		}
	}

	private static Object look(Object target, String field) {
		return target == null ? null : look(target.getClass(), target, field);
	}

	private static Object look(Class<?> type, Object target, String name) {
		if (type == null) {
			return null;
		}
		try {
			Field field = type.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(target);
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return null;
		}
	}
}
