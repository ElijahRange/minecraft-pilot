package pilotmenu;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.tree.ArgumentCommandNode;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/**
 * All commands of both mods, in one place.
 *
 * TO ADD A COMMAND, add one line to {@link #ALL}: which bot, which page, the kind, a title, an item for the picture, the form of the
 * command, a sentence in plain words, and an option for each value in the form. In a form, <name> is a value, [..] can be left out, and
 * a|b is one or the other. That is all: the page, the search and "do it again" find it there. An installed version that does not have
 * the command shows it greyed out.
 *
 * A command nobody added here still turns up on the page "Commands" under "More", with the sliders and choices the command itself tells of.
 */
final class Entries {
	private Entries() {
	}

	static final List<Entry> ALL = List.of(
			// ---- TaskPilot: gathering ----
			job(Side.PILOT, Page.GATHER, "Chop trees", Items.OAK_LOG, "pilot wood [<logs>]",
					"Fells the trees around you, picks up the logs, replants, and packs into the shulker boxes you carry. Leaves log houses alone.",
					Option.count("logs", "Logs", 1, 20736, 64)),
			job(Side.PILOT, Page.GATHER, "Dig sand", Items.SAND, "pilot sand [<count>]",
					"Start it in a desert. It fills your bag and the shulker boxes you carry.",
					Option.count("count", "Sand", 1, 20736, 0, "Until everything is full")),
			job(Side.PILOT, Page.GATHER, "Dig calcite", Items.CALCITE, "pilot calcite [<count>]",
					"Takes the calcite around you and packs it into the shulker boxes you carry. Best in an ice cave, or beside a geode.",
					Option.count("count", "Calcite", 1, 20736, 0, "Until everything is full")),
			// New in TaskPilot 1.12.0.
			job(Side.PILOT, Page.GATHER, "Dig obsidian", Items.OBSIDIAN, "pilot obsidian [<count>]",
					"In the End, on the main island: hollows out the big pillars and packs the obsidian into the shulker boxes you carry. Needs a diamond or netherite pickaxe, best with an elytra. Not while the dragon lives.",
					Option.count("count", "Obsidian", 1, 20736, 0, "Until everything is full")),
			job(Side.PILOT, Page.GATHER, "Harvest crops", Items.WHEAT, "pilot harvest",
					"Picks the ripe crops nearby and plants them again. That is your food."),
			job(Side.PILOT, Page.GATHER, "Build a farm", Items.DIAMOND_HOE, "pilot farm <width> <length> [<crop>]",
					"Builds a farm around you, with water in the middle. Needs a hoe, a water bucket and seeds.",
					Option.count("width", "Width", 3, 9, 9), Option.count("length", "Length", 3, 9, 9), Option.pick("crop", "Crop")),

			// New in 1.8.7. Older versions show it greyed out.
			job(Side.PILOT, Page.GATHER, "To the surface", Items.LADDER, "pilot up", "Gets you out from deep down: straight up, digging and stacking blocks, and never into lava."),
			// New in TaskPilot 1.13.0.
			job(Side.PILOT, Page.GATHER, "Back to the portal", Items.CRYING_OBSIDIAN, "pilot portal",
					"In the Nether, after mining: goes back along the way you came, to the portal nearest to where you started. Stops in front of it."),

			// ---- TaskPilot: mining ----
			job(Side.PILOT, Page.MINE, "Mine ore", Items.DIAMOND_PICKAXE, "pilot mine <ore> [<count>] [xray]",
					"Digs down to where this ore is and mines it. Bring pickaxes and food.",
					Option.pick("ore", "Ore"), Option.count("count", "Pieces", 1, 2304, 16), Option.flag("xray", "X-ray for hidden ore")),

			// ---- TaskPilot: chunks. The page has a map of its own ----
			ask(Side.PILOT, Page.DIG, "Look at this chunk", Items.SPYGLASS, "pilot chunk", "What clearing the chunk you stand in would take. Changes nothing."),
			job(Side.PILOT, Page.DIG, "Dig out this chunk", Items.DIAMOND_SHOVEL, "pilot chunk start [<lowest>]", "Clears the chunk you stand in.",
					Option.count("lowest", "Down to", -64, 320, 0, "Bedrock")),
			ask(Side.PILOT, Page.DIG, "Look at several chunks", Items.SPYGLASS, "pilot area <x1> <z1> <x2> <z2>", "What clearing the marked chunks would take. Changes nothing."),
			job(Side.PILOT, Page.DIG, "Dig out several chunks", Items.DIAMOND_SHOVEL, "pilot area <x1> <z1> <x2> <z2> start [<lowest>]", "Clears every marked chunk, one after the other.",
					Option.count("lowest", "Down to", -64, 320, 0, "Bedrock")),

			// ---- TaskPilot: the End ----
			job(Side.PILOT, Page.END, "Start a trip", Items.SHULKER_SHELL, "pilot end start [<cities>]",
					"Goes from city to city, always further out, kills the shulkers and stores shells and elytra. Start it in the End.",
					Option.count("cities", "Cities", 1, 100, 0, "Until you stop it")),
			job(Side.PILOT, Page.END, "Go home", Items.OAK_DOOR, "pilot end home", "Back to where the trip began. It never goes back by itself."),
			ask(Side.PILOT, Page.END, "Cities it knows", Items.FILLED_MAP, "pilot end", "The next cities and what has been cleared."),
			set(Side.PILOT, Page.END, "World seed", Items.WHEAT_SEEDS, "pilot end seed <seed>", "With the seed it knows where the cities are. It stays on this computer.",
					Option.text("seed", "Seed of the world")),
			toggle(Side.PILOT, Page.END, "Open chests", Items.CHEST, "pilot end loot on|off", "Takes the loot of the cities along, not only shells.", Bots::endLoot),
			toggle(Side.PILOT, Page.END, "Fly between cities", Items.ELYTRA, "pilot end fly on|off", "With an elytra. Off: it builds bridges. For these trips only.", Bots::endFly),
			set(Side.PILOT, Page.END, "Forget cities", Items.BARRIER, "pilot end forget", "Forgets which cities are cleared, so it goes to every one again."),

			// ---- TaskPilot: switches ----
			// New in TaskPilot 1.12.1.
			toggle(Side.PILOT, Page.PILOT_SETTINGS, "Stay online when idle", Items.CLOCK, "pilot afk on|off",
					"A quick sneak on the spot every few minutes, so that a Realm doesn't throw you out.", () -> Bots.setting("afk")),
			toggle(Side.PILOT, Page.PILOT_SETTINGS, "Pack into shulker boxes", Items.SHULKER_BOX, "pilot pack on|off",
					"What it digs goes into the shulker boxes you carry.", () -> Bots.setting("pack")),
			toggle(Side.PILOT, Page.PILOT_SETTINGS, "Dig faster by hand", Items.GOLDEN_PICKAXE, "pilot fastbreak on|off",
					"For your own digging, while no bot works. A key switches it too.", () -> Bots.setting("fastbreak")),

			// ---- SchematicPilot: building ----
			ask(Side.BUILDER, Page.BUILD, "Check materials", Items.SPYGLASS, "builder preview", "What it needs, what you have, and about how long it takes. Changes nothing."),
			look(Side.BUILDER, Page.BUILD, "Show the outline", Items.GLOWSTONE_DUST, "builder show", "Marks the place with particles for half a minute."),
			job(Side.BUILDER, Page.BUILD, "Start building", Items.BRICKS, "builder start", "Gathers, crafts and builds, or carries on with a half-finished build."),
			set(Side.BUILDER, Page.SCHEMATICS, "Choose a schematic", Items.FILLED_MAP, "builder load <name>", "From the schematics folder, the same one Litematica uses."),
			set(Side.BUILDER, Page.PLACE, "Put it where I stand", Items.PLAYER_HEAD, "builder here", "Its lowest corner goes to your feet."),
			set(Side.BUILDER, Page.PLACE, "Put it there", Items.RECOVERY_COMPASS, "builder at <x> <y> <z>", "Its corner with the lowest x, y and z goes there."),
			set(Side.BUILDER, Page.PLACE, "Turn it", Items.CLOCK, "builder rotate 0|90|180|270", "Turns the build."),

			// ---- SchematicPilot: materials ----
			set(Side.BUILDER, Page.CHESTS, "Add the chest I look at", Items.CHEST, "builder chest add", "The builder may take from it and store in it."),
			set(Side.BUILDER, Page.CHESTS, "Take it off the list", Items.BARRIER, "builder chest remove", "The chest you look at. Nothing in it is touched."),
			job(Side.BUILDER, Page.CHESTS, "Look into all chests", Items.ENDER_EYE, "builder chest scan", "Walks to every chest on the list and opens it, so that it knows what is in there."),
			ask(Side.BUILDER, Page.CHESTS, "What is in them", Items.WRITABLE_BOOK, "builder chest list", "All chests on the list with their contents."),
			set(Side.BUILDER, Page.SWAPS, "Use another block", Items.CHERRY_PLANKS, "builder swap <from> <to>", "Instead of one that is hard to get. Choosing the same block again undoes it."),

			// ---- SchematicPilot: switches ----
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Place several at once", Items.BRICKS, "builder fast on|off",
					"Much faster. Off: one block at a time, like a player.", () -> Bots.plan("fast")),
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Use shulker boxes", Items.SHULKER_BOX, "builder boxes on|off",
					"Those you carry and those in the chests.", () -> Bots.plan("boxes")),
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Gather everything first", Items.BARREL, "builder stock on|off",
					"Off: only what the next layers take.", () -> Bots.plan("stock")),
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Craft ahead", Items.CRAFTING_TABLE, "builder workshop on|off",
					"On a wide site it makes all it can from the chests before it builds.", () -> Bots.plan("workshop")),
			// New in SchematicPilot 0.5.0.
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Mending tools", Items.EXPERIENCE_BOTTLE, "builder mending auto|on|off",
					"Spares what has Mending and repairs it by fighting monsters nearby. Never named, penned or peaceful ones.", () -> Bots.mending() == null ? null : Bots.mending().endsWith(" on")),
			// New in SchematicPilot 0.6.0.
			job(Side.BUILDER, Page.BUILDER_SETTINGS, "Repair my gear", Items.ANVIL, "builder repair",
					"Hunts hostile monsters nearby until all you have with Mending is nearly full. Best at night, with food, armour and a sword."),
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Pour the water", Items.WATER_BUCKET, "builder water on|off",
					"Off: it leaves the water of the build to you.", () -> Bots.plan("water")),
			toggle(Side.BUILDER, Page.BUILDER_SETTINGS, "Let Claude help", Items.WRITABLE_BOOK, "builder helper on|off",
					"Writes what happens into a log and takes orders from a file.", () -> Bots.plan("helper")));

	/** What a command does that is not in the list, because something else in the menu does the same. */
	static final Map<String, String> SAME = same();

	private static Map<String, String> same() {
		Map<String, String> same = new LinkedHashMap<>();
		for (Side side : Side.values()) {
			same.put(side.command, "only lists the commands");
			same.put(side.command + " help", "only lists the commands");
			same.put(side.command + " stop", "the stop buttons");
			same.put(side.command + " status", "the status on Home and at the bottom");
			same.put(side.command + " cheat", "the switches on the settings page");
		}
		same.put("pilot farm", "a farm of 9 by 9 with wheat");
		same.put("pilot surface", "another name for up");
		same.put("pilot pack", "its switch shows whether it is on");
		same.put("pilot end fly", "its switch shows whether it is on");
		same.put("pilot fastbreak", "its switch shows whether it is on");
		same.put("pilot afk", "its switch shows whether it is on");
		same.put("pilot chunks <wide> <deep>", "the map on Dig out, with its buttons for 2 x 2 and 3 x 3");
		same.put("builder mending", "its buttons show how it is set");
		same.put("builder list", "the page Schematics");
		same.put("builder resume", "the same as start");
		same.put("builder cheat all on", "the button on the settings page");
		same.put("builder cheat all off", "the button on the settings page");
		return same;
	}

	/** Where every word below it is a switch. They are asked for in the game, so a new cheat needs nothing here. */
	private static final Map<String, Page> SWITCHES = Map.of("pilot cheat", Page.PILOT_SETTINGS, "builder cheat", Page.BUILDER_SETTINGS);

	private record Known(String title, Item icon) {
	}

	private static final Map<String, Known> CHEATS = Map.ofEntries(
			Map.entry("fly", new Known("Fly with the elytra", Items.ELYTRA)),
			Map.entry("dig", new Known("Dig faster", Items.DIAMOND_PICKAXE)),
			Map.entry("many", new Known("Dig several at once", Items.TNT)),
			Map.entry("layers", new Known("Three layers at a time", Items.STONE_SLAB)),
			Map.entry("fall", new Known("No fall damage", Items.FEATHER)),
			Map.entry("place", new Known("Place several at once", Items.COBBLESTONE)),
			Map.entry("push", new Known("No knockback", Items.ANVIL)),
			Map.entry("aura", new Known("Hit monsters early", Items.DIAMOND_SWORD)),
			Map.entry("pace", new Known("Walk faster", Items.LEATHER_BOOTS)),
			Map.entry("reach", new Known("Longer reach", Items.LEAD)),
			Map.entry("lava", new Known("Out of lava", Items.LAVA_BUCKET)),
			Map.entry("water", new Known("Walk on water", Items.LILY_PAD)));

	/** What is on a page: the list above, and the switches the game knows of. */
	static List<Entry> on(Page page) {
		List<Entry> all = new ArrayList<>(ALL.stream().filter(e -> e.page() == page).toList());
		SWITCHES.forEach((path, where) -> {
			var node = Commands.node(path);
			if (where != page || node == null) {
				return;
			}
			Side side = path.startsWith(Side.PILOT.command) ? Side.PILOT : Side.BUILDER;
			for (var child : node.getChildren()) {
				String name = child.getName();
				if (name.equals("all") || child.getChild("on") == null || child.getChild("off") == null) {
					continue;
				}
				Known known = CHEATS.getOrDefault(name, new Known(Words.title(name), Items.NETHER_STAR));
				all.add(toggle(side, page, known.title(), known.icon(), path + " " + name + " on|off", Words.sentence(Bots.cheatDoes(side, name)), () -> Bots.cheat(side, name)));
			}
		});
		return all;
	}

	static Entry of(String form) {
		return ALL.stream().filter(e -> e.form().equals(form)).findFirst().orElseThrow();
	}

	/** The commands of an installed mod that nothing above knows, ready to use. Empty as long as this list is kept up. */
	static List<Entry> others() {
		List<Entry> others = new ArrayList<>();
		for (Side side : Side.values()) {
			List<String> known = new ArrayList<>(SAME.keySet());
			for (Entry entry : ALL) {
				known.addAll(Commands.forms(entry.form()));
			}
			for (Page page : List.of(Page.PILOT_SETTINGS, Page.BUILDER_SETTINGS)) {
				on(page).forEach(e -> known.addAll(Commands.forms(e.form())));
			}
			List<String> all = Commands.all(side);
			for (String path : all) {
				if (known.contains(path) || Words.usage(side, path)) {
					continue;
				}
				if (path.endsWith(" off") && all.contains(path.substring(0, path.length() - 3) + "on")) {
					continue;
				}
				String rest = path.substring(side.command.length() + 1);
				String what = Bots.help(side, rest);
				if (path.endsWith(" on") && all.contains(path.substring(0, path.length() - 2) + "off")) {
					String base = path.substring(0, path.length() - 3);
					others.add(new Entry(side, Page.OTHER, Entry.Kind.SWITCH, Words.title(rest.substring(0, rest.length() - 3)), Items.LEVER, base + " on|off", what, List.of(), () -> null));
					continue;
				}
				others.add(new Entry(side, Page.OTHER, Entry.Kind.ASK, Words.title(rest.replaceAll(" ?<[^>]*>", "")), Items.PAPER, path, what, options(path), null));
			}
		}
		return others;
	}

	private static List<Option> options(String path) {
		List<Option> options = new ArrayList<>();
		String begun = "";
		// The same with something in the place of each value, because only then the game says what can follow.
		String tried = "";
		for (String word : path.split(" ")) {
			String before = tried;
			begun += (begun.isEmpty() ? "" : " ") + word;
			if (!word.startsWith("<")) {
				tried += (tried.isEmpty() ? "" : " ") + word;
				continue;
			}
			String name = word.substring(1, word.length() - 1);
			if (Commands.node(begun) instanceof ArgumentCommandNode<?, ?> node && node.getType() instanceof IntegerArgumentType number) {
				int min = Math.max(number.getMinimum(), -30_000_000);
				int max = Math.min(number.getMaximum(), 30_000_000);
				options.add(Option.count(name, Words.title(name), min, max, Math.clamp(1, min, max)));
				tried += " " + min;
			} else {
				List<String> choices = Commands.choices(before);
				options.add(choices.isEmpty() ? Option.text(name, Words.title(name)) : Option.pick(name, Words.title(name)));
				tried += " " + (choices.isEmpty() ? "stone" : choices.getFirst());
			}
		}
		return options;
	}

	private static Entry job(Side side, Page page, String title, Item icon, String form, String what, Option... options) {
		return new Entry(side, page, Entry.Kind.JOB, title, icon, form, what, List.of(options), null);
	}

	private static Entry ask(Side side, Page page, String title, Item icon, String form, String what, Option... options) {
		return new Entry(side, page, Entry.Kind.ASK, title, icon, form, what, List.of(options), null);
	}

	private static Entry set(Side side, Page page, String title, Item icon, String form, String what, Option... options) {
		return new Entry(side, page, Entry.Kind.SET, title, icon, form, what, List.of(options), null);
	}

	private static Entry look(Side side, Page page, String title, Item icon, String form, String what) {
		return new Entry(side, page, Entry.Kind.LOOK, title, icon, form, what, List.of(), null);
	}

	private static Entry toggle(Side side, Page page, String title, Item icon, String form, String what, Supplier<Boolean> state) {
		return new Entry(side, page, Entry.Kind.SWITCH, title, icon, form, what, List.of(), state);
	}
}
