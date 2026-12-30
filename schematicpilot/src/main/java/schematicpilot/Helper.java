package schematicpilot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

/**
 * Lets someone outside the game follow a build that runs unattended: writes what happens into a file of its own, and carries out a
 * few plain orders from another one. Off unless the player switches it on. Files are only touched on a thread of their own, and
 * nothing here waits for an answer, so the build goes on the same with nobody listening.
 */
final class Helper {
	static final String SAID = "SAID";
	static final String PROBLEM = "PROBLEM";
	static final String STOPPED = "STOPPED";
	static final String ERROR = "ERROR";
	static final String DIED = "DIED";
	static final String DONE = "DONE";
	private static final String STATUS = "STATUS";
	private static final String ANSWER = "ANSWER";

	private static final int STATUS_EVERY = 600;
	private static final int READ_EVERY = 20;
	/** Without any progress for this long something is wrong. Clearing up has longer ways to go for every block. */
	private static final int STILL = 2400;
	private static final int STILL_CLEARING = 6000;
	private static final int STILL_AGAIN = 12000;
	private static final float LOW = 10;
	private static final float RECOVERED = 14;
	private static final int MANY_FAILURES = 3;
	private static final long FULL = 1 << 20;
	/** Orders from before the game was started may have been overtaken by events. */
	private static final long STALE = 120_000;
	private static final int LONGEST = 1500;
	private static final int MOST_ORDERS = 1 << 16;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
	private static final Pattern ORDER = Pattern.compile("\\s*(\\d{1,9})\\s+(\\S.*?)\\s*");

	/** What goes wrong with a file is nobody's problem but this one's: a full queue or a locked file costs a line, never a tick. */
	private static final ThreadPoolExecutor FILES = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(500), job -> {
		Thread thread = new Thread(job, "SchematicPilot helper");
		thread.setDaemon(true);
		return thread;
	}, new ThreadPoolExecutor.DiscardPolicy());

	/** Another version may have written the file and carried out orders meanwhile, so it begins anew with what the project says. */
	static void again() {
		on = false;
		orders.clear();
	}

	static void end() {
		FILES.shutdown();
	}

	private record Order(int number, String command, String refused) { }

	private static final Queue<Order> orders = new ConcurrentLinkedQueue<>();
	private static final AtomicBoolean reading = new AtomicBoolean();
	/** The highest number that is taken care of. Only the reading thread counts it up. */
	private static volatile int last;
	private static volatile boolean first = true;
	/** Lines that made no sense, so that each is only complained about once. Belongs to the reading thread. */
	private static final Set<String> refused = new HashSet<>();
	private static String read = "";

	private static boolean on;
	private static int ticks;
	private static boolean low;
	private static int failures;
	private static int still;
	private static int up;
	private static int standing;
	private static int dirt;
	private static int carried;
	private static boolean clearing;

	private Helper() {
	}

	/** Switched on or off by the player. Orders that are in the file already are taken as done. */
	static void turn(Minecraft mc, Project project, boolean to) {
		project.helper(to);
		if (to) {
			begin(project);
			first = true;
			skipping = true;
			write(mc, SAID, "The helper is on. Orders that are in the file by now are left alone.");
		} else {
			write(mc, SAID, "The helper is off.");
			on = false;
			orders.clear();
		}
	}

	private static volatile boolean skipping;

	private static void begin(Project project) {
		on = true;
		last = Math.max(last, project.helperDone());
		forget();
	}

	/** Everything the mod tells the player, and what comes of a job. */
	static void note(Minecraft mc, String word, String text) {
		if (on) {
			write(mc, word, text);
		}
	}

	static void error(Minecraft mc, Throwable e) {
		if (on) {
			StringBuilder text = new StringBuilder(e.toString());
			for (StackTraceElement line : e.getStackTrace()) {
				text.append(" | ").append(line);
			}
			write(mc, ERROR, text.toString());
		}
	}

	/** How a part of the job went, such as a trip to a chest. */
	static void part(Minecraft mc, boolean good, String result) {
		failures = good ? 0 : failures + 1;
		if (failures > 0 && failures % MANY_FAILURES == 0) {
			note(mc, PROBLEM, failures + " things in a row did not work, the last one: " + result);
		}
	}

	private static boolean broken;

	/** Whatever goes wrong in here, the game and the build go on. */
	static void tick(Minecraft mc) {
		if (mc.player == null || mc.level == null || broken) {
			return;
		}
		try {
			follow(mc);
		} catch (RuntimeException e) {
			broken = true;
			e.printStackTrace(System.out);
			error(mc, e);
			on = false;
		}
	}

	private static void follow(Minecraft mc) {
		Project project = Project.current(mc);
		if (!project.helper()) {
			on = false;
			return;
		}
		if (!on) {
			begin(project);
		}
		ticks++;
		if (ticks % READ_EVERY == 0) {
			read(mc);
		}
		for (Order order = orders.poll(); order != null; order = orders.poll()) {
			obey(mc, project, order);
		}
		if (!Pilot.running()) {
			boolean was = low;
			forget();
			if (Pilot.watches()) {
				// Nobody else would see that the player is in danger.
				low = was;
				health(mc);
			}
			return;
		}
		if (ticks % STATUS_EVERY == 0) {
			write(mc, STATUS, figures(mc));
		}
		health(mc);
		progress(mc);
	}

	private static void forget() {
		low = false;
		failures = 0;
		still = 0;
		up = 0;
		standing = Integer.MAX_VALUE;
		carried = 0;
		clearing = false;
	}

	private static void health(Minecraft mc) {
		float health = mc.player.getHealth();
		if (health < LOW && !low && health > 0) {
			low = true;
			write(mc, PROBLEM, "Low health. " + figures(mc));
		} else if (health >= RECOVERED) {
			low = false;
		}
	}

	/** Blocks that go up, ground that is dug out, climbing blocks that come down and things that are gathered count. Walking in circles does not. */
	private static void progress(Minecraft mc) {
		BuildTask build = Pilot.building();
		if (build == null || Pilot.resting() || build.waiting()) {
			still = 0;
			return;
		}
		int items = 0;
		for (int i = 0; i < 36; i++) {
			items += mc.player.getInventory().getItem(i).getCount();
		}
		if (build.clearing() != clearing) {
			clearing = build.clearing();
			standing = Integer.MAX_VALUE;
			still = 0;
		}
		boolean some = build.up() > up || build.inTheWay() < dirt || (clearing ? build.standing() < standing : items > carried + 3);
		// It may find more to dig later on, and has to get on with that as well.
		dirt = build.inTheWay();
		if (some) {
			up = Math.max(up, build.up());
			standing = Math.min(standing, build.standing());
			carried = items;
			still = 0;
			return;
		}
		carried = Math.min(carried, items);
		int limit = clearing ? STILL_CLEARING : STILL;
		if (++still == limit || still > limit && (still - limit) % STILL_AGAIN == 0) {
			write(mc, PROBLEM, "No progress for " + still / 1200 + " minutes. " + figures(mc));
		}
	}

	private static String figures(Minecraft mc) {
		BuildTask build = Pilot.building();
		int free = 0;
		for (int i = 0; i < 36; i++) {
			free += mc.player.getInventory().getItem(i).isEmpty() ? 1 : 0;
		}
		return Pilot.status() + (build == null ? "" : ", " + build.up() + " of " + build.total() + " blocks up, " + build.standing() + " climbing blocks standing")
				+ ", at " + mc.player.blockPosition().toShortString() + ", health " + Math.round(mc.player.getHealth() * 10) / 10f + ", food " + mc.player.getFoodData().getFoodLevel()
				+ ", " + free + " free slots";
	}

	// ---- Orders

	private static void obey(Minecraft mc, Project project, Order order) {
		if (order.refused != null) {
			write(mc, ANSWER, (order.number < 0 ? "?" : order.number) + " refused: " + order.refused);
			return;
		}
		// Written down first. If the game ends in the middle of it, the order is not carried out again.
		project.helperDone(order.number);
		project.save(mc);
		String answer;
		try {
			answer = carryOut(mc, project, order.command.toLowerCase(Locale.ROOT).split("\\s+"));
		} catch (RuntimeException e) {
			error(mc, e);
			answer = "went wrong: " + e;
		}
		if (!answer.startsWith("refused")) {
			// The player should know who it was.
			Pilot.say(mc, "My helper asked for: " + order.command);
		}
		write(mc, ANSWER, order.number + " " + answer);
	}

	private static String carryOut(Minecraft mc, Project project, String[] words) {
		BuildTask build = Pilot.building();
		String key = words[0] + " " + words.length;
		return switch (key) {
			case "status 1" -> (Pilot.running() ? "" : "Nothing is running. Last: " + Pilot.lastResult() + " ") + figures(mc);
			case "stop 1" -> Pilot.stop("Stopped, as my helper asked.") ? "done" : "nothing was running";
			case "start 1" -> {
				if (build != null && build.waiting()) {
					build.wait(false);
					yield "done, it goes on";
				}
				if (Pilot.running()) {
					yield "it is running already";
				}
				SchematicPilotClient.start(mc, project);
				yield Pilot.running() ? "done" : "it did not start: " + Pilot.lastSaid();
			}
			case "skip 2" -> {
				Identifier id = words[1].contains(":") ? null : Identifier.tryParse(words[1]);
				if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
					yield "refused: there is no such block";
				}
				if (build == null) {
					yield "nothing is being built";
				}
				yield build.leave(Rules.block(words[1])) ? "done, it is left for later" : "refused: the build does not need that";
			}
			case "retry 1" -> {
				if (build == null) {
					yield "nothing is being built";
				}
				build.retry();
				yield "done, it tries everything again";
			}
			case "down 1" -> {
				if (build == null) {
					yield "nothing is being built";
				}
				build.wait(true);
				yield "done, it comes down and waits for start";
			}
			case "boxes 2", "fast 2", "stock 2", "workshop 2" -> {
				Boolean to = toggle(words[1]);
				if (to == null) {
					yield "refused: on or off";
				}
				yield change(mc, project, build, words[0].equals("boxes") ? () -> project.boxes(to) : words[0].equals("stock") ? () -> project.stock(to) : words[0].equals("workshop") ? () -> project.workshop(to) : () -> project.fast(to));
			}
			case "mending 2" -> {
				if (java.util.Arrays.stream(Mending.Mode.values()).noneMatch(m -> m.id().equals(words[1]))) {
					yield "refused: auto, on or off";
				}
				project.mending(Mending.Mode.of(words[1]));
				project.save(mc);
				yield "done, now it is " + Mending.state(mc);
			}
			case "cheat 3" -> {
				Boolean to = toggle(words[2]);
				Tricks.Kind kind = java.util.Arrays.stream(Tricks.Kind.values()).filter(k -> k.id().equals(words[1])).findFirst().orElse(null);
				if (to == null || kind == null) {
					yield "refused: cheat <name> on or off";
				}
				yield change(mc, project, build, () -> project.trick(kind, to));
			}
			default -> "refused: I only take status, start, stop, skip <block>, retry, down, boxes, fast, stock, workshop and cheat <name> with on or off, and mending with auto, on or off";
		};
	}

	private static Boolean toggle(String word) {
		return word.equals("on") ? Boolean.TRUE : word.equals("off") ? Boolean.FALSE : null;
	}

	/** Settings are looked at when a job begins, so it begins again where it is. */
	private static String change(Minecraft mc, Project project, BuildTask build, Runnable setting) {
		if (build == null && Pilot.running()) {
			return "not now, it is not building at the moment";
		}
		if (build != null) {
			Pilot.stop("Stopped for a moment to change a setting.");
		}
		setting.run();
		project.save(mc);
		if (build != null) {
			SchematicPilotClient.start(mc, project);
			return Pilot.running() ? "done, and it goes on" : "done, but it did not start again: " + Pilot.lastSaid();
		}
		return "done";
	}

	// ---- Files

	private static void read(Minecraft mc) {
		if (!reading.compareAndSet(false, true)) {
			return;
		}
		Path file = mc.gameDirectory.toPath().resolve("config").resolve("schematicpilot-helper.txt");
		// A full queue would drop this without a word, and then nothing would ever be read again.
		if (FILES.getQueue().remainingCapacity() < 10) {
			reading.set(false);
			return;
		}
		FILES.execute(() -> {
			try {
				look(file);
			} catch (IOException | RuntimeException e) {
				// Being written just now. There is another look in a second.
				Pilot.debug("could not read the orders: " + e);
			} finally {
				reading.set(false);
			}
		});
	}

	private static void look(Path file) throws IOException {
		boolean begins = first;
		boolean skip = skipping;
		if (!Files.exists(file)) {
			first = false;
			skipping = false;
			return;
		}
		String now = Files.size(file) + " " + Files.getLastModifiedTime(file);
		if (now.equals(read) && !begins) {
			return;
		}
		if (Files.size(file) > MOST_ORDERS) {
			if (!now.equals(read)) {
				orders.add(new Order(-1, "", "the file is too long"));
			}
			read = now;
			return;
		}
		boolean stale = begins && System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() > STALE;
		String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("\uFEFF", "");
		// Half a line may still be on its way.
		String whole = text.substring(0, text.lastIndexOf('\n') + 1);
		for (String line : whole.split("\r?\n")) {
			if (line.isBlank()) {
				continue;
			}
			Matcher order = ORDER.matcher(line);
			if (!order.matches()) {
				if (refused.add(line) && !skip) {
					orders.add(new Order(-1, "", "a line is <number> <order>, not " + shorten(line, 80)));
				}
				continue;
			}
			int number = Integer.parseInt(order.group(1));
			if (number <= last) {
				continue;
			}
			last = number;
			if (!skip) {
				orders.add(new Order(number, order.group(2), stale ? "it is older than this game" : null));
			}
		}
		read = now;
		first = false;
		skipping = false;
	}

	private static void write(Minecraft mc, String word, String text) {
		Path folder = mc.gameDirectory.toPath().resolve("logs");
		String line = LocalDateTime.now().format(TIME) + " " + word + " " + shorten(decent(mc, text), word.equals(ERROR) ? 4 * LONGEST : LONGEST) + "\n";
		FILES.execute(() -> {
			Path file = folder.resolve("schematicpilot.log");
			try {
				Files.createDirectories(folder);
				if (Files.exists(file) && Files.size(file) > FULL) {
					Files.move(file, folder.resolve("schematicpilot-old.log"), StandardCopyOption.REPLACE_EXISTING);
				}
			} catch (IOException e) {
				Pilot.debug("could not put the helper's log aside: " + e);
			}
			try {
				Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			} catch (IOException e) {
				Pilot.debug("could not write the helper's log: " + e);
			}
		});
	}

	private static String shorten(String text, int most) {
		return text.length() > most ? text.substring(0, most) + " ..." : text;
	}

	/** One line, without the names of players, the server or the world. */
	private static String decent(Minecraft mc, String text) {
		String plain = text.replaceAll("\\s*\\R\\s*", " | ").replace(System.getProperty("user.home"), "~");
		if (mc.level != null) {
			plain = hide(plain, Project.world(mc), "this world");
		}
		if (mc.getCurrentServer() != null) {
			plain = hide(hide(plain, mc.getCurrentServer().name, "the server"), mc.getCurrentServer().ip, "the server");
		}
		if (mc.getConnection() != null) {
			for (var info : mc.getConnection().getOnlinePlayers()) {
				plain = hide(plain, info.getProfile().name(), "a player");
			}
		}
		return plain;
	}

	/** A Realm may have no address, and a very short name would be found in the middle of everything. */
	private static String hide(String text, String name, String instead) {
		return name == null || name.length() < 3 ? text : text.replaceAll("(?<!\\w)" + Pattern.quote(name) + "(?!\\w)", instead);
	}

	/** For the scenes: waits until everything so far is on the disk. */
	static void settle() {
		try {
			FILES.submit(() -> { }).get(5, TimeUnit.SECONDS);
		} catch (InterruptedException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
			throw new IllegalStateException(e);
		}
	}
}
