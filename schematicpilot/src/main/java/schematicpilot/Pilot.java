package schematicpilot;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.GameType;

/** Runs the current task, and stops it when the player is in danger. */
final class Pilot {
	private static final float MIN_HEALTH = 8f;
	private static final int SLOW_MS = 40;
	private static final int GET_OFF_LIMIT = 200;
	private static final int LATE = 600;
	/** With another answer on its way, it waits this long after the last click before it touches anything in a window. */
	private static final int OWED = 100;
	private static final int LOST = 100;
	private static final String WRONG_MODE = "I can only build in survival mode. Change the game mode and type /builder start to carry on.";
	private static final boolean DEBUG = Boolean.getBoolean("schematicpilot.debug");

	/** The fixed part of the mod, or null in one that has been replaced for good. */
	static pilotlive.Host host;

	private static Pilot active;
	private static String lastResult = "";
	private static String lastSaid = "";
	private static Method rival;
	private static boolean rivalChecked;
	/** The class these are from. When TaskPilot has been replaced, there is another one. */
	private static Class<?> rivalType;
	/** Set as well while TaskPilot is only counting down to leaving the world, which does not count as running. */
	private static Field rivalActive;
	private static Method rivalStop;
	/** The player's own setting while this mod has it switched off, and whether it is time to put it back. */
	private static Boolean pauseSetting;
	private static boolean pauseOwed;

	final Minecraft mc;
	final Terrain terrain;
	final Bag bag;
	final Hands hands;
	final Walker walker;
	final Controls controls = new Controls();
	final Tricks tricks;
	final FarDig far;
	final Wings wings;
	/** The building site, which gathering has to leave alone. */
	Predicate<BlockPos> site = p -> false;
	/** Crafting tables and furnaces that could not be opened. */
	final java.util.Set<BlockPos> unusable = new java.util.HashSet<>();
	/** From here even a long search found no way to a chest. */
	BlockPos maze;
	/** Trees it stood at without getting a single log. The next job would go straight back to them. */
	final java.util.Set<BlockPos> spurned = new java.util.HashSet<>();
	/** Where chests of the list have disappeared, and when. */
	final java.util.Map<BlockPos, Integer> spilled = new java.util.HashMap<>();
	/** Furnaces that go on by themselves while the build does, too. */
	final java.util.Map<BlockPos, SmeltTask.Load> burning = new java.util.LinkedHashMap<>();

	private final LocalPlayer player;
	private final Survival survival;
	private final Buried buried;
	private Task task;
	private int ticks;
	private int aloft;
	private static final int MENU_TICKS = 100;
	/** Longer for the chat or the bag, where something may be half done. */
	private static final int SCREEN_TICKS = 1200;
	private int left;
	/** Only for the scenes: whether the game counts as the window in front. */
	static Boolean front;
	/** Clicks the server has not answered with a window yet: those of the station it is at, and earlier ones. They outlive the job. */
	private static int asked;
	private static int late;
	private static long askedAt = Long.MIN_VALUE / 2;
	private static long lateSince;
	private static Station asker;
	/** Another world never answers what was clicked in the last one. */
	private static Object link;
	/** The window that was open in the last tick, and the last one that answered a click of this mod and not one of the player's. */
	private static int seen;
	private static int answered;
	/** When something was last put against a block such as a hopper. If the server sees an empty hand by then, that opens the block instead. */
	private static long leanedAt = Long.MIN_VALUE / 2;
	private static final int LEANS = 100;

	static void leans(long now) {
		leanedAt = now;
	}

	/** A job that ended in mid-air. The fall still has to go well. */
	private static Tricks landing;
	/** The same for one that ended in flight. */
	private static Wings descent;
	/** Its job, for what is still to be put back once it is down. */
	private static Pilot aground;

	/** Sees the last flight through. Returns true as long as the player is up there. */
	private static boolean descends() {
		if (descent != null && !descent.comeDown()) {
			descent = null;
			if (aground != null) {
				aground.survival.tidy();
				aground = null;
			}
		}
		if (landing != null) {
			landing.airborne = descent != null;
		}
		return descent != null;
	}

	/** Whether the flight goes on after the job has ended, and the elytra out of the other hand if not. */
	private void land() {
		if (wings.busy() && player == mc.player) {
			wings.release();
		}
		descent = wings.busy() ? wings : null;
		aground = descent == null ? null : this;
		if (descent == null && player == mc.player) {
			survival.tidy();
			wings.tidy();
		}
	}

	Pilot(Minecraft mc) {
		this.mc = mc;
		this.player = mc.player;
		Mending.asked = false;
		Mending.look(player, Project.current(mc).mending());
		this.terrain = new Terrain(mc.level, player);
		this.tricks = new Tricks(mc, Project.current(mc).tricks(), landing);
		terrain.soft = tricks.on(Tricks.Kind.FALL);
		terrain.rides = tricks.on(Tricks.Kind.WATER);
		this.bag = new Bag(mc, player);
		this.far = new FarDig(terrain, bag, tricks.on(Tricks.Kind.DIG));
		this.hands = new Hands(terrain, bag, controls);
		hands.far = far;
		this.walker = new Walker(terrain, bag, controls, hands);
		walker.strides = tricks.on(Tricks.Kind.PACE);
		this.wings = new Wings(mc, terrain, bag, tricks.on(Tricks.Kind.FLY));
		walker.wings = wings;
		terrain.flies = wings::ready;
		this.survival = new Survival(this);
		this.buried = new Buried(mc, terrain, bag, controls, tricks);
	}

	static void start(Minecraft mc, Function<Pilot, Task> factory) {
		start(mc, factory, false);
	}

	/** onward: the same job goes on, on the other side of a portal, and has been announced already. */
	static void start(Minecraft mc, Function<Pilot, Task> factory, boolean onward) {
		stop("Switching tasks.");
		if (rivalRunning()) {
			report(mc, "TaskPilot is busy, and only one of us can hold the controls. Stop it first with /pilot stop.");
			return;
		}
		String trouble = mc.player.isDeadOrDying() ? "You are dead. Respawn first." : mc.gameMode.getPlayerMode() != GameType.SURVIVAL ? "I only work in survival mode." : null;
		if (trouble != null) {
			report(mc, trouble);
			return;
		}
		keepRivalHere();
		settlePause(mc);
		if (mc.player.containerMenu != mc.player.inventoryMenu) {
			// Or it would be taken for a chest this mod opened.
			mc.player.closeContainer();
		}
		Pilot pilot = new Pilot(mc);
		pilot.task = factory.apply(pilot);
		String problem = wrongMode(mc.player) ? WRONG_MODE : pilot.task.check();
		if (problem != null) {
			report(mc, problem);
			return;
		}
		keepRunning(mc, true);
		active = pilot;
		if (!onward) {
			say(mc, "Started. Press the stop key or type /builder stop to end it.");
		}
	}

	static boolean stop(String reason) {
		boolean recovering = Recovery.cancel() | Crossing.cancel();
		if (active == null) {
			if (recovering) {
				report(Minecraft.getInstance(), reason);
			}
			return recovering;
		}
		Pilot pilot = active;
		active = null;
		if (pilot.watching) {
			// How the job ended has been said already.
			pilot.controls.releaseAll();
			pilot.tricks.stop();
			landing = pilot.tricks;
			pilot.land();
			keepRunning(pilot.mc, false);
			if (!reason.equals(CHANGING)) {
				say(pilot.mc, reason.startsWith("You died") ? reason : "I no longer keep watch.");
			}
			return true;
		}
		pilot.controls.releaseAll();
		pilot.tricks.stop();
		landing = pilot.tricks;
		// One that opened in this very tick has not been counted yet, and would be waited for at every chest of the next job.
		answers(pilot.mc);
		pilot.close();
		pilot.land();
		pilot.task.stopped();
		String left = pilot.mc.level == pilot.terrain.level && !reason.equals(CHANGING) ? pilot.task.leftBehind() : null;
		if (left != null) {
			trouble(pilot.mc, left);
		}
		report(pilot.mc, reason);
		return true;
	}

	private static final String CHANGING = "Changing to another version of me.";

	/** Whether another version of this mod can take over now without leaving anything half done. */
	static boolean calm(Minecraft mc) {
		if (Recovery.active() || Crossing.active() || descent != null || landing != null && !mc.player.onGround()) {
			return false;
		}
		if (active == null) {
			// Until TaskPilot is done, only this version knows how the player had the pause set.
			return pauseSetting == null;
		}
		Pilot pilot = active;
		return pilot.player == mc.player && mc.level == pilot.terrain.level && mc.player.onGround() && !mc.player.isUsingItem() && !mc.player.isSleeping() && !mc.player.isPassenger()
				&& mc.player.containerMenu == mc.player.inventoryMenu && !Slots.loose(mc.player) && asked + late == 0 && !pilot.wings.busy()
				&& pilot.survival.status() == null && !rivalRunning() && !rivalLeaving() && (pilot.watching || pilot.task.resumes() != null);
	}

	/** Stops without a word of an end, because it isn't one. */
	static java.util.Map<String, Object> handOver(Minecraft mc) {
		java.util.Map<String, Object> job = new java.util.HashMap<>();
		if (active != null) {
			job.put("busy", !active.watching);
			// A build that waits for something begins again and finds out by itself what it still lacks.
			job.put("job", !active.watching ? active.task.resumes() : active.task.waitsFor() != null ? "build" : "watch");
			if (active.task instanceof BuildTask build) {
				job.putAll(build.handOver());
			}
			stop(CHANGING);
		}
		if (mc.level != null) {
			// The other version reads it from the file, such as what the player wore before a repair.
			Project.current(mc).save(mc);
		}
		return job;
	}

	static boolean goesOn() {
		return active != null;
	}

	/** The last word on a job. */
	static void report(Minecraft mc, String result) {
		keepRunning(mc, false);
		lastResult = result;
		say(mc, result, result.equals(CHANGING) ? Helper.SAID : result.startsWith("Done") ? Helper.DONE : result.startsWith("You died") ? Helper.DIED : Helper.STOPPED);
	}

	/** A station has clicked on its block. */
	void asks(Station station) {
		if (asker != station) {
			if (asked > 0) {
				// Not for older ones, or a click the server has thrown away would be waited for at every chest from now on.
				late += asked;
				lateSince = terrain.level.getGameTime();
			}
			asked = 0;
			asker = station;
		}
		asked++;
		askedAt = terrain.level.getGameTime();
	}

	/** Another answer is on its way. The server has opened that window already and drops every click in the first one without a word. */
	boolean owed() {
		return asked > 0 && terrain.level.getGameTime() - askedAt < OWED;
	}

	private static void forget(Minecraft mc) {
		if (mc.getConnection() != link) {
			link = mc.getConnection();
			asked = 0;
			late = 0;
			asker = null;
			seen = 0;
			answered = 0;
		}
	}

	/** Between two jobs the answers have to be counted too, or the next one takes the windows it opens for late ones. */
	private static void idle(Minecraft mc) {
		if (answers(mc) && Math.abs(mc.level.getGameTime() - askedAt) < OWED) {
			// The answer to a click just before the end. Nobody else would close it.
			debug("closing a window that opened after the end");
			mc.player.closeContainer();
			seen = 0;
		}
		long gone = mc.level == null ? -1 : mc.level.getGameTime() - ranAt;
		if (gone > 0 && gone < OWED && gone % 10 == 0 && mc.player != null && mc.gui.screen() == null && mc.player.containerMenu == mc.player.inventoryMenu && Slots.loose(mc.player)) {
			// At the end older news still showed it empty.
			debug("puts back what is in the grid after the end");
			mc.player.closeContainer();
		}
	}

	/** Counts a window that has just opened. Returns whether it answers a click of this mod. */
	private static boolean answers(Minecraft mc) {
		forget(mc);
		int id = mc.player == null || mc.player.containerMenu == mc.player.inventoryMenu ? 0 : mc.player.containerMenu.containerId;
		boolean ours = id != 0 && id != seen && late + asked > 0;
		if (ours && late > 0) {
			late--;
		} else if (ours) {
			asked--;
		}
		seen = id;
		return ours;
	}

	/** Counts the answers, and closes a window that belongs to an earlier click. Taken over from TaskPilot. */
	private void windows() {
		forget(mc);
		if (Math.abs(terrain.level.getGameTime() - askedAt) > LATE) {
			asked = 0;
			late = 0;
		}
		if (Math.abs(terrain.level.getGameTime() - lateSince) > LOST) {
			// Clicks the server has thrown away. Waiting for them any longer would close every window from now on.
			late = 0;
		}
		int id = player.containerMenu == player.inventoryMenu ? 0 : player.containerMenu.containerId;
		if (id != 0 && id != seen) {
			answered = late + asked > 0 || Math.abs(terrain.level.getGameTime() - leanedAt) < LEANS ? id : 0;
			if (late > 0) {
				debug("closing a window that opened too late");
				// The server closes whatever is open by then, so an answer that is still on its way is worth nothing either.
				late += asked - 1;
				asked = 0;
				player.closeContainer();
				id = 0;
				if (asker != null) {
					asker.refused();
				}
			} else if (asked > 0) {
				asked--;
			}
		}
		if (id != 0 && !owed()) {
			// The same for a click on this very block.
			asked = 0;
		}
		seen = id;
	}

	/** Lets the player switch to another window without the game pausing. */
	static void keepRunning(Minecraft mc, boolean on) {
		pauseOwed = !on;
		if (on && pauseSetting == null) {
			pauseSetting = mc.options.pauseOnLostFocus;
			mc.options.pauseOnLostFocus = false;
		}
		settlePause(mc);
	}
	/** Closes the chest or crafting table the task had open, and has the game put back what was on the cursor or in the grid. */
	private void close() {
		boolean window = player.containerMenu != player.inventoryMenu;
		boolean loose = !window && !(mc.gui.screen() instanceof InventoryScreen) && Slots.loose(player);
		if (player == mc.player && (window && task.usesScreen() || loose)) {
			player.closeContainer();
		}
	}

	/** Digging gives nothing in creative mode, so gathering would never end there, and the other modes allow no building. */
	private static boolean wrongMode(LocalPlayer player) {
		return !player.mayBuild() || player.isCreative();
	}

	/** The stop key, pressed while a chest or crafting window this mod opened is on the screen. */
	static boolean stopInWindow() {
		if (active == null || !active.task.usesScreen()) {
			return false;
		}
		active.player.closeContainer();
		return stop("Stopped.");
	}

	/** Puts the setting back, but not under the feet of TaskPilot, which needs it off as well. */
	private static void settlePause(Minecraft mc) {
		if (pauseOwed && pauseSetting != null && !rivalRunning() && !rivalLeaving()) {
			mc.options.pauseOnLostFocus = pauseSetting;
			pauseSetting = null;
		}
	}

	private static boolean rivalLeaving() {
		try {
			return !rivalRunning() && rivalActive != null && rivalActive.get(null) != null;
		} catch (ReflectiveOperationException e) {
			return false;
		}
	}

	/** After a long task TaskPilot leaves the world unless the player says otherwise. Starting a build says otherwise. */
	private static void keepRivalHere() {
		if (rivalLeaving()) {
			try {
				rivalStop.invoke(null, "Stopped.");
			} catch (ReflectiveOperationException e) {
				debug("could not keep TaskPilot from leaving: " + e);
			}
		}
	}
	/** Whether the TaskPilot mod is installed and pressing keys at the moment. */
	private static boolean rivalRunning() {
		Class<?> live = pilotlive.Live.type("taskpilot.Pilot");
		if (!rivalChecked || live != null && live != rivalType) {
			rivalChecked = true;
			try {
				Class<?> pilot = live != null ? live : Class.forName("taskpilot.Pilot");
				rivalType = pilot;
				rival = pilot.getDeclaredMethod("running");
				rival.setAccessible(true);
				rivalStop = pilot.getDeclaredMethod("stop", String.class);
				rivalStop.setAccessible(true);
				rivalActive = pilot.getDeclaredField("active");
				rivalActive.setAccessible(true);
			} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
				debug("no TaskPilot: " + e);
			}
		}
		try {
			return rival != null && (boolean) rival.invoke(null);
		} catch (ReflectiveOperationException e) {
			return false;
		}
	}

	/** Only prints when the game is started with -Dschematicpilot.debug=true. */
	static void debug(String message) {
		if (DEBUG) {
			System.out.println("[SchematicPilot debug] " + message);
		}
	}

	/** Keeping watch after the work is not work: whoever starts something else may do so. */
	static boolean running() {
		return active != null && !active.watching || Recovery.active() || Crossing.active();
	}

	/** The work is done, and it defends the player until they take over. */
	static boolean watches() {
		return active != null && active.watching;
	}

	static String lastResult() {
		return lastResult;
	}

	static String status() {
		return active != null ? active.doing() : Recovery.active() ? "Waiting to respawn" : Crossing.active() ? "Stocking up: Coming out of the portal" : "Nothing running.";
	}

	private String doing() {
		return survival.status() != null ? survival.status() : watching ? "Keeping watch until you take over" : task.status();
	}

	Mender mender() {
		return survival.mender;
	}

	/** The build under way, or null. */
	static BuildTask building() {
		return active != null && active.task instanceof BuildTask build ? build : null;
	}

	/** Busy with a wound, a monster or the night instead of the job. */
	static boolean resting() {
		return active != null && active.survival.status() != null;
	}

	static String lastSaid() {
		return lastSaid;
	}

	static void say(Minecraft mc, String message) {
		say(mc, message, Helper.SAID);
	}

	/** Something it cannot do, or not by itself. */
	static void trouble(Minecraft mc, String message) {
		say(mc, message, Helper.PROBLEM);
	}

	void trouble(String message) {
		trouble(mc, message);
	}

	private static void say(Minecraft mc, String message, String word) {
		lastSaid = message;
		Helper.note(mc, word, message);
		if (mc.player != null) {
			mc.player.sendSystemMessage(Component.literal("[SchematicPilot] " + message));
		}
	}

	void say(String message) {
		say(mc, message);
	}

	/** A window was open while a job was running. */
	private static boolean window;
	/** When a job was last running. */
	private static long ranAt = -1000;

	/** After every window the bag is compared, also when the job has ended with it. */
	private static void compare(Minecraft mc) {
		boolean open = mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu;
		if (window && !open) {
			Slots.doubt();
		}
		window = open && active != null;
		if (active != null && mc.level != null) {
			ranAt = mc.level.getGameTime();
		}
		if (mc.player != null) {
			Slots.ask(mc.player);
		}
	}

	static void onTick(Minecraft mc) {
		compare(mc);
		if (descends() && active != null) {
			// The next job waits until it stands.
			active.controls.releaseAll();
			return;
		}
		if (active == null) {
			settlePause(mc);
			idle(mc);
			if (descent == null && !rivalRunning() && !Recovery.active() && !Crossing.active()) {
				Outfit.settle(mc);
			}
			if (landing != null && !landing.landing(rivalRunning())) {
				landing = null;
			}
			return;
		}
		long begin = System.nanoTime();
		String doing = DEBUG ? active.task.status() : "";
		try {
			Pilot pilot = active;
			if (pilot.player == mc.player) {
				pilot.tricks.airborne = pilot.wings.busy();
				pilot.tricks.begin();
			}
			pilot.tick();
			if (active == pilot) {
				pilot.tricks.airborne = pilot.wings.busy();
				pilot.tricks.act(pilot.controls);
			}
			long ms = (System.nanoTime() - begin) / 1_000_000;
			if (ms > SLOW_MS) {
				debug("slow tick: " + ms + " ms while " + doing);
			}
		} catch (RuntimeException | LinkageError e) {
			// A mistake in this mod should end the task, not the game.
			System.out.println("[SchematicPilot] stopped by an error");
			e.printStackTrace(System.out);
			Helper.error(mc, e);
			if (host != null) {
				host.failed(e);
			}
			stop(e instanceof LinkageError ? "Stopped: the mod's file changed while the game was open. Restart Minecraft."
					: "Stopped by an error in the mod: " + e + ". The details are in the game log.");
		}
	}

	/** After the game has moved the player and before the server's news come in. */
	static void afterTick(Minecraft mc) {
		Tricks.giveBack(mc);
		if (active != null && active.player == mc.player) {
			active.tricks.end();
		} else if (active == null && landing != null) {
			landing.end();
		}
	}

	private void tick() {
		if (player.isDeadOrDying()) {
			Recovery.Trip trip = task.trip();
			stop("You died at " + player.blockPosition().toShortString() + "." + (trip == null ? "" : " I will respawn, fetch your things and carry on."));
			Recovery.died(mc, terrain.level, player, trip);
			return;
		}
		if (mc.player != player || mc.level != terrain.level) {
			Function<Pilot, Task> next = mc.level != null && mc.level.dimension() != terrain.level.dimension() ? task.across() : null;
			if (next != null) {
				stop("Through the portal.");
				keepRunning(mc, true);
				Crossing.begin(next);
				return;
			}
			stop("Stopped because you changed worlds or respawned. Type /builder start to carry on.");
			return;
		}
		// Stopping with the head in a block would not help. That goes on hurting.
		if (!task.longRunning() && player.getHealth() <= MIN_HEALTH && !buried.hopeful()) {
			Recovery.Trip trip = task.trip();
			stop("Stopped because your health is low.");
			Recovery.watch(trip);
			return;
		}
		Recovery.remember(player);
		if (watching && takenOver()) {
			stop("Stopped.");
			return;
		}
		if (wrongMode(player)) {
			stop(WRONG_MODE);
			return;
		}
		if (rivalRunning()) {
			stop("Stopped because TaskPilot started, and only one of us can hold the controls.");
			return;
		}
		if (player.isSleeping()) {
			controls.releaseAll();
			return;
		}
		if (mc.gui.screen() instanceof AbstractSignEditScreen sign) {
			// Putting a sign down opens its editor. Closing it leaves the sign blank.
			controls.releaseAll();
			sign.onClose();
			return;
		}
		Mending.look(player, Project.current(mc).mending());
		windows();
		terrain.comeBack();
		buried.watch();
		if (wings.busy() && !buried.busy()) {
			// Nothing else gets a turn up there, and neither the chat nor a menu may leave the player hanging.
			controls.begin();
			if (wings.aloft()) {
				survival.snack();
			}
			wings.tick();
			if (wings.busy()) {
				controls.apply(mc);
				showStatus();
				return;
			}
		}
		wings.tend();
		if (buried.busy() && mc.gui.overlay() == null) {
			// Also behind the chat or another screen. It cannot wait for the player to close that.
			if (player.containerMenu != player.inventoryMenu) {
				player.closeContainer();
			}
			controls.begin();
			if (!buried.tick()) {
				walker.again();
			}
			controls.apply(mc);
			showStatus();
			return;
		}
		if (forgotten()) {
			return;
		}
		if (mc.gui.screen() != null || mc.gui.overlay() != null) {
			controls.releaseAll();
			// The player's own bag is a container as well, but not one the task opened.
			if (task.usesScreen() && mc.gui.overlay() == null && mc.gui.screen() instanceof AbstractContainerScreen<?>
					&& player.containerMenu != player.inventoryMenu) {
				if (survival.urgent(task)) {
					player.closeContainer();
				} else {
					controls.begin();
					task.tick();
					showStatus();
				}
			} else if (mc.gui.overlay() == null && mc.gui.screen() instanceof AbstractContainerScreen<?> && player.containerMenu != player.inventoryMenu
					&& player.containerMenu.containerId == answered) {
				// With lag a click can open something long after the task has moved on, and nobody would ever close that again.
				// What the player opens stays open.
				debug("closing a window that opened too late");
				player.closeContainer();
			}
			end();
			return;
		}
		controls.begin();
		if (player.isPassenger() || player.getAbilities().flying) {
			// Sneaking gets off a boat or horse, and down to the ground.
			controls.sneak = true;
			controls.apply(mc);
			if (++aloft > GET_OFF_LIMIT) {
				stop("I cannot get off what you are riding, or down to the ground. Do that first and type /builder start again.");
			}
			return;
		}
		aloft = 0;
		if (!survival.tick(task) && task.result() == null) {
			task.tick();
		}
		if (active != this) {
			return;
		}
		survival.avertEyes();
		controls.apply(mc);
		showStatus();
		end();
	}

	/**
	 * Whoever has gone to another window may have left a menu open, and behind it nobody digs, eats or defends the player.
	 * With the game in front it stays open, so that one can still pause.
	 */
	private boolean forgotten() {
		var screen = mc.gui.screen();
		if (screen == null || mc.gui.overlay() != null || !screen.shouldCloseOnEsc() || (front == null ? mc.isWindowActive() : front)
				|| task.usesScreen() && player.containerMenu != player.inventoryMenu) {
			left = 0;
			return false;
		}
		if (++left < (screen instanceof net.minecraft.client.gui.screens.PauseScreen ? MENU_TICKS : SCREEN_TICKS)) {
			return false;
		}
		left = 0;
		controls.releaseAll();
		screen.onClose();
		say("There was a menu open and the game is not in front, so I closed it to go on.");
		return true;
	}

	private void showStatus() {
		if (ticks++ % 20 == 0) {
			player.sendOverlayMessage(Component.literal(doing()));
		}
	}

	private void end() {
		if (watching) {
			if (!survival.exposed()) {
				stop("Stopped.");
			} else if (++watched % LOOK_AGAIN == 0 && !survival.fighting()) {
				Function<Pilot, Task> again = task.again();
				if (again != null) {
					say("There is something new to build with, so I go on.");
					start(mc, again, true);
				}
			}
			return;
		}
		if (task.result() != null && !survival.fighting()) {
			Function<Pilot, Task> next = task.followedBy();
			if (next == null && task.longRunning() && survival.exposed()) {
				Task repair = task instanceof BuildTask && task.waitsFor() != null ? RepairTask.meanwhile(this, task) : null;
				if (repair == null) {
					watch();
					return;
				}
				Task build = task;
				stop(task.result());
				say("I can't go on with the build until I have " + build.waitsFor() + ". Meanwhile I repair my things, and I go on by myself as soon as there is some of it in my bag.");
				start(mc, p -> RepairTask.meanwhile(p, build) instanceof RepairTask r ? r : RepairTask.all(p), true);
				return;
			}
			stop(task.result());
			if (next != null) {
				start(mc, next, true);
			}
		}
	}

	/** The work is done. Until the player takes over it stays here and fights whatever comes, or nobody would. By day as well: it was hit down to half a heart at dusk, hours after the end. */
	boolean watching;
	private int watched;
	/** Twice a few seconds without a change means that all of it has been handed over. */
	static final int LOOK_AGAIN = 60;

	private void watch() {
		close();
		task.stopped();
		String left = task.leftBehind();
		if (left != null) {
			trouble(left);
		}
		report(mc, task.result());
		watching = true;
		keepRunning(mc, true);
		String missing = task.waitsFor();
		say(missing == null ? "I keep watch here and defend myself until you take over. Just walk, or press the stop key."
				: "I can't go on until I have " + missing + ". Give me some, and I go on by myself. Until then I defend myself here. Just walk to take over, or press the stop key.");
	}

	/** Somebody at the keyboard wants to walk, or has got on a horse or into a boat. */
	private boolean takenOver() {
		if (player.isPassenger() || player.getAbilities().flying) {
			return true;
		}
		if (mc.gui.screen() != null) {
			return false;
		}
		for (net.minecraft.client.KeyMapping key : new net.minecraft.client.KeyMapping[] {mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight, mc.options.keyJump}) {
			if (key.isDown() && !controls.holds(key)) {
				return true;
			}
		}
		return false;
	}
}
