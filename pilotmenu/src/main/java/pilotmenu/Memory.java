package pilotmenu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import net.fabricmc.loader.api.FabricLoader;

/** What the menu keeps from one time to the next, in config/pilotmenu.json. */
final class Memory {
	/** Something done before, to do again with one click. */
	record Done(String side, String title, String item, String command, String form) {
	}

	private static final int MOST = 6;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static Memory current;

	private List<Done> done = new ArrayList<>();
	/** The last choice for each option, such as how many logs. */
	private Map<String, String> chosen = new HashMap<>();
	boolean display = true;
	/** 0 top left, 1 top right, 2 bottom left, 3 bottom right. The minimap is usually at the top left. */
	int corner = 1;
	String page = Page.HOME.name();

	static Memory get() {
		if (current == null) {
			try {
				current = GSON.fromJson(Files.readString(file()), Memory.class);
			} catch (IOException | JsonParseException e) {
				current = null;
			}
			if (current == null) {
				current = new Memory();
			}
			current.done = current.done == null ? new ArrayList<>() : new ArrayList<>(current.done);
			current.done.removeIf(d -> d == null || d.command() == null || d.side() == null || d.title() == null);
			current.chosen = current.chosen == null ? new HashMap<>() : new HashMap<>(current.chosen);
			current.corner = Math.clamp(current.corner, 0, 3);
		}
		return current;
	}

	/** Another version may have written the file meanwhile. */
	static void again() {
		current = null;
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("pilotmenu.json");
	}

	void save() {
		try {
			Files.writeString(file(), GSON.toJson(this));
		} catch (IOException e) {
			// Then it starts afresh next time, which harms nobody.
			System.out.println("[PilotMenu] could not save: " + e);
		}
	}

	List<Done> done() {
		return done;
	}

	void remember(Done what) {
		done.removeIf(d -> d.command().equals(what.command()));
		done.addFirst(what);
		while (done.size() > MOST) {
			done.removeLast();
		}
		save();
	}

	void forget() {
		done.clear();
		save();
	}

	String chosen(String key) {
		return chosen.get(key);
	}

	void choose(String key, String value) {
		chosen.put(key, value);
	}
}
