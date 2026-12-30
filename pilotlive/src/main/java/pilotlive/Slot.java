package pilotlive;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.tree.CommandNode;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.VersionParsingException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * One mod and the version of it that is in. Others come only from the folder pilot-live of this game: a jar named after the mod, and
 * beside it an order with the jar's checksum. Nothing here opens a connection or fetches anything.
 */
final class Slot {
	/** For so long after a change a mistake counts as the fault of the new version. */
	private static final int PROBATION = 1200;
	private static final int LOOK_EVERY = 20;
	/** After so long it says that it still waits. */
	private static final int LONG_WAIT = 1200;
	private static final int TRIES = 5;
	private static final long PATIENCE = 30_000_000_000L;

	/** Files are only touched on this thread, so no slow disk ever holds up the game. */
	private static final ExecutorService FILES = Executors.newSingleThreadExecutor(job -> {
		Thread thread = new Thread(job, "Pilot Live");
		thread.setDaemon(true);
		return thread;
	});

	/** What came of a look at the folder: a version to change to, or why not. */
	private record Found(Version version, String problem) { }

	private final String mod;
	private final String title;
	private Version now;
	/** The one before, kept whole to go back to. */
	private Version before;
	private Version next;
	private int waited;
	private int probation;
	/** What the version on probation was given to do. One that has failed no longer knows. */
	private Map<String, Object> given = Map.of();
	private CompletableFuture<Found> looking;
	private int ticks;
	/** The last order it has seen to. Belongs to the thread for the files, which others may read. */
	private volatile String obeyed;
	/** When that order was written. The same one given again counts, for example after going back. */
	private long orderedAt;
	/** An order that cannot be carried out yet, and since when. */
	private String unmet;
	private long unmetSince;

	Slot(String mod, Work first) {
		this.mod = mod;
		var container = FabricLoader.getInstance().getModContainer(mod).orElseThrow();
		title = container.getMetadata().getName();
		now = new Version(container.getMetadata().getVersion().getFriendlyString(), "", first.getClass().getClassLoader(), first);
		register();
	}

	private static Path folder() {
		return FabricLoader.getInstance().getGameDir().resolve("pilot-live");
	}

	Version now() {
		return now;
	}

	String status() {
		return title + " " + now.name + (now.sum.isEmpty() ? ", from the mods folder" : ", put in while the game runs") + (before == null ? "" : ", before that " + before.name)
				+ (next == null ? "" : ". " + next.name + " waits for a good moment");
	}

	private void register() {
		ClientTickEvents.START_CLIENT_TICK.register(mc -> {
			change(mc);
			guard(() -> now.startTick.forEach(run -> run.accept(mc)));
		});
		ClientTickEvents.END_CLIENT_TICK.register(mc -> guard(() -> now.endTick.forEach(run -> run.accept(mc))));
		ClientLifecycleEvents.CLIENT_STARTED.register(mc -> Version.started = true);
		ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> now.stopping.forEach(run -> run.accept(mc)));
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> now.commands.forEach(tree -> dispatcher.register(tree.get())));
		// The game does not tell key bindings about keys pressed while a chest or crafting window is open.
		ScreenEvents.AFTER_INIT.register((mc, screen, width, height) -> {
			if (screen instanceof AbstractContainerScreen<?>) {
				ScreenKeyboardEvents.allowKeyPress(screen).register((window, key) -> now.windowKey.stream().allMatch(allow -> allow.test(key)));
			}
		});
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) {
				guard(() -> now.heard.forEach(run -> run.accept(message)));
			}
		});
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("pilotlive", mod), graphics -> guard(() -> now.hud.forEach(draw -> draw.accept(graphics))));
	}

	/** A mistake in a new version leads back to the old one, not out of the game. */
	private void guard(Runnable run) {
		try {
			run.run();
		} catch (RuntimeException | LinkageError e) {
			if (before == null || probation == 0) {
				throw e;
			}
			now.failed(e);
		}
	}

	/** Between two ticks nothing of a mod is running, so this is where versions change. */
	private void change(Minecraft mc) {
		Throwable failure = now.failure;
		now.failure = null;
		if (failure != null && probation > 0 && before != null) {
			failure.printStackTrace(System.out);
			back(mc, given, "made a mistake (" + failure + ")");
		}
		if (probation > 0 && --probation == 0) {
			now.proven = true;
			now.trial = false;
			keep(now.sum);
			say(mc, "OK", title + " " + now.name + " has worked for a minute without a mistake.");
		}
		if (looking != null && looking.isDone()) {
			Found found = looking.join();
			looking = null;
			if (found != null && found.version == null) {
				say(mc, "REFUSED", "I did not take the new " + title + ": " + found.problem + ". " + now.name + " goes on.");
			} else if (found != null) {
				if (next != null) {
					next.work.end();
				}
				next = found.version;
				waited = 0;
			}
		} else if (looking == null && ++ticks % LOOK_EVERY == 0) {
			looking = CompletableFuture.supplyAsync(this::look, FILES);
		}
		if (next != null) {
			if (mc.player == null || now.work.calm(mc)) {
				Version to = next;
				next = null;
				String from = now.name;
				if (swap(mc, to, null, true) && now.failure == null) {
					say(mc, "CHANGED", title + " is " + to.name + " now, " + from + " before. " + (Boolean.TRUE.equals(given.get("busy")) ? "The job goes on." : ""));
				}
			} else if (++waited == LONG_WAIT) {
				say(mc, "WAITING", title + " " + next.name + " is ready. It goes in as soon as nothing is half done, such as a trip or a fight.");
			}
		}
	}

	// ---- The folder

	/** Null when there is nothing new. A file that is still being copied has another checksum than the order, so it waits for the rest. */
	private Found look() {
		try {
			Path file = folder().resolve(mod + ".order");
			boolean first = obeyed == null;
			String text = Files.isRegularFile(file) ? text(Files.readAllBytes(file)).strip() : "";
			if (text.isEmpty()) {
				obeyed = first ? "" : obeyed;
				unmet = null;
				return null;
			}
			String order = checksum(text);
			long at = Files.getLastModifiedTime(file).toMillis();
			if (order.equals(obeyed) && at == orderedAt) {
				return null;
			}
			if (first && !order.equals(kept())) {
				// From an earlier game, and it never proved itself there.
				obeyed = order;
				orderedAt = at;
				return null;
			}
			Path jarFile = folder().resolve(mod + ".jar");
			byte[] jar = order.isEmpty() || !Files.isRegularFile(jarFile) ? null : Files.readAllBytes(jarFile);
			if (jar == null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar)).equals(order)) {
				obeyed = first ? "" : obeyed;
				return patience(order, at, order.isEmpty() ? "there is no SHA-256 checksum in " + mod + ".order, 64 digits and letters from a to f"
						: jar == null ? "there is no " + mod + ".jar in the folder pilot-live" : mod + ".jar has another checksum than the order says");
			}
			unmet = null;
			obeyed = order;
			orderedAt = at;
			return load(jar, order, first);
		} catch (IOException e) {
			// Another program has it open at this moment, as happens on Windows. The next look is in a second.
			return null;
		} catch (NoSuchAlgorithmException e) {
			return new Found(null, e.toString());
		}
	}

	/** A copy may still be on its way, but nobody should wait for an answer that never comes. */
	private Found patience(String order, long at, String problem) {
		String asked = order + " " + at;
		if (!asked.equals(unmet)) {
			unmet = asked;
			unmetSince = System.nanoTime();
		}
		if (System.nanoTime() - unmetSince < PATIENCE) {
			return null;
		}
		unmet = null;
		obeyed = order;
		orderedAt = at;
		return new Found(null, problem + ". Put it right and write the order again");
	}

	private static final Pattern CHECKSUM = Pattern.compile("(?<![0-9a-zA-Z])[0-9a-fA-F]{64}(?![0-9a-zA-Z])");

	/** PowerShell writes checksums in capitals. */
	private static String checksum(String text) {
		Matcher found = CHECKSUM.matcher(text);
		return found.find() ? found.group().toLowerCase(Locale.ROOT) : "";
	}

	/** Windows PowerShell puts a mark in front, or writes two bytes for every letter. */
	private static String text(byte[] file) {
		if (file.length >= 2 && (file[0] == (byte) 0xFF && file[1] == (byte) 0xFE || file[0] == (byte) 0xFE && file[1] == (byte) 0xFF)) {
			return new String(file, StandardCharsets.UTF_16);
		}
		String text = new String(file, StandardCharsets.UTF_8);
		return text.startsWith("\uFEFF") ? text.substring(1) : text;
	}

	private Found load(byte[] jar, String sum, boolean first) {
		try {
			WorkLoader loader = new WorkLoader(mod + " " + sum.substring(0, 8), jar);
			JsonObject about = JsonParser.parseString(loader.text("fabric.mod.json")).getAsJsonObject();
			if (!about.get("id").getAsString().equals(mod)) {
				return new Found(null, "the file is " + about.get("id").getAsString());
			}
			String version = about.get("version").getAsString();
			if (first && !newer(version)) {
				return null;
			}
			JsonObject live = about.getAsJsonObject("custom").getAsJsonObject("pilotlive");
			if (live.get("level").getAsInt() > Live.LEVEL) {
				return new Found(null, version + " needs a newer fixed part, so it has to go into the mods folder, with a restart");
			}
			loader.verify();
			Work work = (Work) Class.forName(live.get("work").getAsString(), true, loader).getDeclaredConstructor().newInstance();
			return new Found(new Version(version, sum, loader, work), null);
		} catch (Exception | LinkageError e) {
			e.printStackTrace(System.out);
			return new Found(null, e.getMessage() == null ? e.toString() : e.getMessage());
		}
	}

	/** After a restart the mods folder may have caught up or be ahead. */
	private boolean newer(String version) {
		try {
			return net.fabricmc.loader.api.Version.parse(version).compareTo(FabricLoader.getInstance().getModContainer(mod).orElseThrow().getMetadata().getVersion()) > 0;
		} catch (VersionParsingException e) {
			return false;
		}
	}

	private String kept() throws IOException {
		Path file = folder().resolve(mod + ".kept");
		return Files.isRegularFile(file) ? Files.readString(file).strip() : "";
	}

	/** The one to go on with after a restart. */
	private void keep(String sum) {
		write(".kept", sum);
	}

	private void write(String ending, String text) {
		FILES.execute(() -> {
			Path file = folder().resolve(mod + ending);
			Path fresh = folder().resolve(mod + ending + ".new");
			for (int i = 0; i < TRIES; i++) {
				try {
					Files.createDirectories(folder());
					Files.writeString(fresh, text + "\n", StandardCharsets.UTF_8);
					Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING);
					return;
				} catch (IOException e) {
					try {
						Thread.sleep(100);
					} catch (InterruptedException e2) {
						return;
					}
				}
			}
		});
	}

	// ---- The change

	/** instead: what it is to do, if the version that goes no longer knows. */
	private boolean swap(Minecraft mc, Version to, Map<String, Object> instead, boolean onTrial) {
		Map<String, Object> left = Map.of();
		try {
			left = now.work.handOver(mc);
		} catch (RuntimeException | LinkageError e) {
			e.printStackTrace(System.out);
			if (onTrial) {
				to.work.end();
				say(mc, "REFUSED", title + " " + now.name + " could not let go (" + e + "), so it stays.");
				return false;
			}
		}
		given = instead == null ? left : instead;
		Version last = onTrial ? before : now;
		before = onTrial ? now : null;
		now = to;
		probation = onTrial ? PROBATION : 0;
		now.trial = onTrial;
		if (last != null && last != to) {
			last.work.end();
		}
		try {
			commands(mc);
			now.work.takeOver(mc, given);
		} catch (RuntimeException | LinkageError e) {
			now.failed(e);
			if (!onTrial) {
				e.printStackTrace(System.out);
				say(mc, "PROBLEM", title + " " + now.name + " is back but could not go on with the job: " + e.getMessage());
			}
		}
		return true;
	}

	/** Returns false when there is nothing to go back to. */
	boolean back(Minecraft mc) {
		if (before == null) {
			return false;
		}
		back(mc, null, "goes, as you asked");
		return true;
	}

	private void back(Minecraft mc, Map<String, Object> job, String why) {
		String bad = now.name;
		keep(before.proven ? before.sum : "");
		swap(mc, before, job, false);
		say(mc, "BACK", title + " " + bad + " " + why + ". I went back to " + now.name + ".");
	}

	/** Puts the commands of the version that is in now in place of the others. The game's library has no way to take one out. */
	private void commands(Minecraft mc) {
		if (mc.getConnection() == null) {
			return;
		}
		var root = ClientCommands.getActiveDispatcher().getRoot();
		try {
			for (var tree : now.commands) {
				var node = tree.get().build();
				for (String name : new String[] {"children", "literals", "arguments"}) {
					Field field = CommandNode.class.getDeclaredField(name);
					field.setAccessible(true);
					((Map<?, ?>) field.get(root)).remove(node.getName());
				}
				root.addChild(node);
			}
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("the commands can't be replaced", e);
		}
		ClientCommands.refreshCommandCompletions();
	}

	/** To the player, and to whoever gave the order, who reads it from a file. */
	private void say(Minecraft mc, String word, String text) {
		System.out.println("[Pilot Live] " + word + " " + text);
		write(".answer", word + " " + obeyed + " " + text);
		if (mc.player != null) {
			mc.player.sendSystemMessage(Component.literal("[Pilot Live] " + text.strip()));
		}
	}
}
