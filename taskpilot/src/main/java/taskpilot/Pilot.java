package taskpilot;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import pilotlive.Host;

/** Runs the current task, and stops it when the player is in danger. */
final class Pilot {
	private static final float MIN_HEALTH = 8f;
	private static final float LONG_MIN_HEALTH = 4f;
	/** In a hole that only has to be closed yet. */
	private static final float DUG_IN_MIN_HEALTH = 2f;
	private static final float REST_BELOW = 10f;
	private static final float RESTED = 16f;
	private static final int REST_LIMIT = 1200;
	private static final int EAT_BELOW = 14;
	private static final int EAT_LIMIT = 80;
	/** Down to here it waits for something better than rotten meat. */
	private static final int EAT_ANYTHING = 6;
	/** Health only comes back with at least this much food. */
	static final int HEALS_FROM = 18;
	private static final int FULL = 20;
	private static final boolean DEBUG = Boolean.getBoolean("taskpilot.debug");

	/** Set when the game starts, or when this version takes over. */
	static Host host;
	private static Pilot active;
	private static String lastResult = "";
	/** The player's own setting, while a task has it switched off. */
	private static Boolean pauseSetting;
	/** From the last task, for when it ended in mid-air. */
	private static Tricks landing;
	/** The same for one that ended in flight. */
	private static Wings descent;
	/** The last one in charge. Gravel may still come down after the last ore. */
	private static Pilot watching;
	private static final int WATCH = 600;
	/** Whether leaving a world on this computer pauses it instead. */
	static boolean pauseAlone = true;

	final Terrain terrain;
	final Bag bag;
	final Hands hands;
	final Walker walker;
	final Guard guard;
	final Boxes boxes;
	final Tricks tricks;
	final Wings wings;
	private final Buried buried;
	private final Shelter shelter;

	private final Minecraft mc;
	private final LocalPlayer player;
	final Controls controls = new Controls();
	private Task task;
	private int ticks;
	/** Ticks that a window has been open here with the player busy in another one. */
	private int leftOpen;
	/** Tests decide for themselves whether the game is in front. */
	static Predicate<Minecraft> inFront = Minecraft::isWindowActive;
	private static final int MENU_OPEN = 100;
	/** The chat or the player's own bag. Somebody may be about to paste something. */
	private static final int OTHER_OPEN = 1200;
	private boolean fighting;
	private int eating;
	private int resting;
	private int watched;
	/** How many items the player had with them a moment ago. */
	private int carried;

	private Pilot(Minecraft mc) {
		this.mc = mc;
		this.player = mc.player;
		this.terrain = new Terrain(mc.level, player);
		this.bag = new Bag(mc, player);
		this.hands = new Hands(terrain, bag, controls);
		this.walker = new Walker(terrain, bag, controls, hands);
		// Halfway down a fall, only the one that saw it begin knows how far it was.
		this.tricks = new Tricks(mc, kinds(terrain), landing);
		terrain.rides = tricks.on(Tricks.Kind.WATER);
		terrain.mason = tricks.on(Tricks.Kind.PLACE) ? new Mason(terrain, bag) : null;
		terrain.strides = tricks.on(Tricks.Kind.PACE);
		this.wings = new Wings(mc, terrain, bag, tricks.on(Tricks.Kind.FLY));
		walker.wings = wings;
		this.buried = new Buried(mc, terrain, bag, controls, tricks);
		this.guard = new Guard(mc, terrain, bag, new Walker(terrain, bag, controls, hands), controls, tricks);
		this.shelter = new Shelter(terrain, bag, controls, guard, this::canHeal, this::eat, this::meal);
		this.boxes = new Boxes(mc, terrain, hands, walker);
	}

	/** There is no water in the Nether, so nothing has to look out for it there. */
	private static Set<Tricks.Kind> kinds(Terrain terrain) {
		Set<Tricks.Kind> kinds = Tricks.chosen();
		if (terrain.nether()) {
			kinds.remove(Tricks.Kind.WATER);
		}
		return kinds;
	}

	static void start(Minecraft mc, Function<Pilot, Task> factory) {
		stop("Switching tasks.");
		Comeback.forget();
		Pilot pilot = new Pilot(mc);
		pilot.task = factory.apply(pilot);
		String problem = pilot.task.check();
		if (problem != null) {
			lastResult = problem;
			say(mc, problem);
			return;
		}
		if (!(pilot.task instanceof AreaTask)) {
			pilot.terrain.extraBreakable = pilot.task.breakable();
		}
		active = pilot;
		landing = null;
		watching = null;
		neverPause(mc);
		say(mc, "Started. Press the stop key or type /pilot stop to end it.");
		String warning = pilot.task.warning();
		if (warning != null) {
			say(mc, warning);
		}
	}

	/** Puts a task in charge without asking the player anything. */
	static void carryOn(Minecraft mc, Function<Pilot, Task> factory) {
		Pilot pilot = new Pilot(mc);
		pilot.task = factory.apply(pilot);
		active = pilot;
		landing = null;
		watching = null;
		neverPause(mc);
	}

	/** Lets the player switch to another window without the game pausing. */
	private static void neverPause(Minecraft mc) {
		if (pauseSetting == null) {
			pauseSetting = mc.options.pauseOnLostFocus;
		}
		mc.options.pauseOnLostFocus = false;
	}

	static void restorePause(Minecraft mc) {
		if (pauseSetting != null) {
			mc.options.pauseOnLostFocus = pauseSetting;
		}
		pauseSetting = null;
	}

	static boolean stop(String reason) {
		if (active == null) {
			if (!Comeback.active()) {
				return false;
			}
			Minecraft mc = Minecraft.getInstance();
			Comeback.forget();
			restorePause(mc);
			lastResult = reason;
			say(mc, reason);
			return true;
		}
		Pilot pilot = active;
		pilot.letGo();
		restorePause(pilot.mc);
		if (pilot.task instanceof SafeExit) {
			say(pilot.mc, "All right, I won't leave.");
			return true;
		}
		lastResult = reason;
		say(pilot.mc, reason);
		if (Packer.reminder() != null) {
			say(pilot.mc, Packer.reminder());
		}
		return true;
	}

	// ---- Another version of this mod, while the game runs

	/** Nothing in the air, nothing open, nobody to fight, and a job that can go on elsewhere. */
	static boolean calm(Minecraft mc) {
		if (Comeback.active() || descent != null || landing != null || Awake.ducked() || Boxes.waits()) {
			return false;
		}
		Pilot pilot = active;
		if (pilot == null) {
			return watching == null || !watching.buried.busy();
		}
		return pilot.player == mc.player && mc.level == pilot.terrain.level && !pilot.player.isDeadOrDying() && pilot.player.onGround() && !pilot.player.isUsingItem() && !pilot.player.isSleeping()
				&& !pilot.player.isPassenger() && pilot.player.containerMenu == pilot.player.inventoryMenu && !pilot.boxes.isOpen() && !pilot.wings.busy() && !pilot.buried.busy()
				&& pilot.shelter.status() == null && !pilot.fighting && pilot.resting == 0 && pilot.eating == 0 && pilot.task.resumes() != null;
	}

	private static void letGoQuietly(Minecraft mc) {
		if (active != null) {
			active.letGo();
		}
		Comeback.forget();
		watching = null;
		restorePause(mc);
	}

	static Map<String, Object> handOver(Minecraft mc) {
		Map<String, Object> left = new HashMap<>();
		Map<String, Object> job = active == null ? null : active.task.resumes();
		if (job != null) {
			left.putAll(job);
			left.put("placed", new HashSet<>(active.terrain.placed));
		}
		letGoQuietly(mc);
		ByHand.letGo();
		// Neither may be null in a map that others look through.
		if (Packer.left() != null) {
			left.put("box", Packer.left());
		}
		if (Vault.left() != null) {
			left.put("chest", Vault.left());
		}
		left.put("chests", Depot.left());
		left.put("last", lastResult);
		left.put("busy", job != null);
		return left;
	}

	static void takeOver(Minecraft mc, Map<String, Object> left) {
		Packer.left((BlockPos) left.get("box"));
		Vault.left((BlockPos) left.get("chest"));
		Depot.left(mc, left.get("chests") instanceof List<?> chests ? chests : List.of());
		landing = null;
		descent = null;
		watching = null;
		lastResult = left.get("last") instanceof String last ? last : "";
		if (!(left.get("job") instanceof String job)) {
			return;
		}
		if (mc.player == null || mc.level == null) {
			throw new IllegalStateException("There is no world to go on in.");
		}
		carryOn(mc, pilot -> {
			pilot.terrain.placed.addAll(Task.<BlockPos>set(left, "placed"));
			Task task = switch (job) {
				case "area" -> AreaTask.again(pilot, left);
				case "wood" -> new WoodTask(pilot, (Integer) left.get("wanted"), true);
				case "calcite" -> new CalciteTask(pilot, (Integer) left.get("wanted"));
				case "sand" -> new SandTask(pilot, (Integer) left.get("wanted"));
				case "enchant" -> new EnchantTask(pilot);
				case "mine" -> new MineTask(pilot, (String) left.get("ore"), (Integer) left.get("wanted"), (Boolean) left.get("xray"));
				default -> throw new IllegalStateException("This version doesn't know the job " + job + ".");
			};
			task.takeOver(left);
			return task;
		});
		if (!(active.task instanceof AreaTask)) {
			active.terrain.extraBreakable = active.task.breakable();
		}
		String problem = active.task instanceof AreaTask area ? area.problem() : active.task.check();
		if (problem != null) {
			letGoQuietly(mc);
			throw new IllegalStateException(problem);
		}
	}

	private void letGo() {
		active = null;
		controls.releaseAll();
		tricks.stop();
		if (terrain.digger != null) {
			terrain.digger.stop();
		}
		task.stopped();
		landing = tricks;
		watching = this;
		watched = 0;
		// Thrown out by the server, there is nothing left to click in.
		if (mc.player == player && mc.gameMode != null) {
			if (task.longRunning() && !player.isDeadOrDying()) {
				boxes.tidy();
			}
			boxes.close();
			land();
		}
	}

	/** Sees the last flight through. Returns true as long as the player is up there. */
	private static boolean descends() {
		if (descent != null && !descent.comeDown()) {
			descent = null;
		}
		if (landing != null) {
			landing.airborne = descent != null;
		}
		return descent != null;
	}

	/** Whether the flight goes on after the job has ended, and the elytra out of the other hand if not. */
	private void land() {
		if (mc.player == player && wings.busy()) {
			wings.release();
		}
		descent = wings.busy() ? wings : null;
		if (descent == null && mc.player == player) {
			wings.tidy();
		}
	}

	/** Ends a task for any reason other than the player asking for it. After a long one there may be nobody around. */
	private void ended(String reason) {
		stop(reason);
		if (task.longRunning() && mc.player != null && mc.level != null) {
			carryOn(mc, pilot -> new SafeExit(pilot, reason));
			say(mc, (pausesAlone(mc) ? "I'll pause the game" : "I'll leave the server") + " in " + ((SafeExit) active.task).secondsLeft()
					+ " seconds so nothing can hurt you while you're away. Press the stop key to stay.");
		}
	}

	private void leave(String reason) {
		letGo();
		leaveWorld(mc, reason);
	}

	/** After the job: gets the player out of whatever comes down on their head, unless they move themselves. Returns false once that is over. */
	private boolean watch() {
		if (mc.player != player || mc.level != terrain.level || player.isDeadOrDying() || ByHand.building() || ++watched > WATCH && !buried.busy()) {
			controls.releaseAll();
			return false;
		}
		if (!buried.busy() || mc.gui.overlay() != null || controls.steered(mc)) {
			controls.releaseAll();
			return true;
		}
		bag.tick();
		controls.begin();
		buried.tick();
		controls.apply(mc);
		return true;
	}

	private static boolean pausesAlone(Minecraft mc) {
		return pauseAlone && mc.hasSingleplayerServer() && !mc.getSingleplayerServer().isPublished();
	}

	/** Nothing can hurt a player who isn't there. A world on this computer is paused instead. */
	static void leaveWorld(Minecraft mc, String reason) {
		restorePause(mc);
		lastResult = reason;
		String at = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
		if (pausesAlone(mc)) {
			say(mc, "Paused at " + at + " to keep you safe. " + reason);
			mc.pauseGame(false);
		} else {
			String text = "TaskPilot left the server at " + at + " to keep you safe. " + reason;
			System.out.println("[TaskPilot] " + text);
			mc.level.disconnect(Component.literal(text));
		}
	}

	/** Only prints when the game is started with -Dtaskpilot.debug=true. */
	static void debug(String message) {
		if (DEBUG) {
			System.out.println("[TaskPilot debug] " + message);
		}
	}

	static boolean running() {
		return Comeback.active() || (active != null && !(active.task instanceof SafeExit));
	}

	/** Nothing of this mod presses keys, not even to leave the world. */
	static boolean idle() {
		return active == null && !Comeback.active();
	}

	static String lastResult() {
		return lastResult;
	}

	static String status() {
		return Comeback.active() ? "Respawning" : active == null ? "Nothing running." : active.doing();
	}

	private String doing() {
		return shelter.status() == null ? task.status() : task.status() + ", " + shelter.status();
	}

	static void say(Minecraft mc, String message) {
		if (mc.player != null) {
			mc.player.sendSystemMessage(Component.literal("[TaskPilot] " + message));
		}
	}

	void say(String message) {
		say(mc, message);
	}

	/** Prints what clearing an area would take, without starting it. */
	static void preview(Minecraft mc, Function<Pilot, AreaTask> factory) {
		if (running()) {
			say(mc, "Stop the current task first.");
			return;
		}
		AreaTask task = factory.apply(new Pilot(mc));
		String problem = task.check();
		if (problem != null) {
			say(mc, problem);
		}
		task.preview().forEach(line -> say(mc, line));
	}

	/** The same for anything that has something to say before its start. */
	static void show(Minecraft mc, Function<Pilot, List<String>> lines) {
		if (running()) {
			say(mc, "Stop the current task first.");
			return;
		}
		lines.apply(new Pilot(mc)).forEach(line -> say(mc, line));
	}

	static void onTick(Minecraft mc) {
		Depot.watch(mc);
		if (descends() && active != null) {
			// The next job waits until it stands.
			active.controls.releaseAll();
			return;
		}
		Pilot pilot = active;
		if (pilot == null && landing != null && !landing.landing(ByHand.building())) {
			landing = null;
		}
		if (Comeback.active()) {
			watching = null;
		}
		if (pilot == null && watching == null && !Comeback.active()) {
			return;
		}
		try {
			if (pilot == null && watching != null) {
				if (!watching.watch()) {
					watching = null;
				}
			} else if (pilot == null) {
				Comeback.tick(mc);
			} else {
				if (pilot.player == mc.player) {
					pilot.tricks.airborne = pilot.wings.busy();
					pilot.tricks.begin();
				}
				pilot.tick();
				if (active == pilot) {
					pilot.tricks.airborne = pilot.wings.busy();
					pilot.tricks.act(pilot.controls);
					if (pilot.terrain.digger != null) {
						pilot.terrain.digger.act(pilot.controls, pilot.tricks.onWater());
					}
					pilot.guard.aura.act(pilot.controls);
				}
			}
		} catch (RuntimeException | LinkageError e) {
			// A mistake in this mod should end the task, not the game.
			System.out.println("[TaskPilot] stopped by an error");
			e.printStackTrace(System.out);
			watching = null;
			if (host != null) {
				host.failed(e);
				if (host.onTrial()) {
					// The version before takes the job back in a moment. Nobody has to leave the world for that.
					letGoQuietly(mc);
					return;
				}
			}
			String reason = e instanceof LinkageError ? "Stopped: the mod's file changed while the game was open. Restart Minecraft."
					: "Stopped by an error in the mod: " + e + ". The details are in the game log.";
			if (pilot == null) {
				stop(reason);
			} else {
				pilot.ended(reason);
			}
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

	/**
	 * Esc is the usual way to get the mouse back for another window, and it leaves the menu open. On a server the game goes on behind it, and
	 * the player would stand there until somebody comes back, not even defended. With the game in front the menu stays.
	 */
	private void closeForgotten() {
		Screen screen = mc.gui.screen();
		leftOpen = screen == null || inFront.test(mc) ? 0 : leftOpen + 1;
		if (leftOpen > (screen instanceof PauseScreen ? MENU_OPEN : OTHER_OPEN)) {
			leftOpen = 0;
			screen.onClose();
			say("You are in another window and left a menu open here. I closed it and go on.");
		}
	}

	/** Below this it is better to be gone. In a closed hole nothing can happen any more. */
	private float least() {
		if (task.healthLimit() >= 0) {
			return task.healthLimit();
		}
		return !task.longRunning() ? MIN_HEALTH : shelter.closed() ? 0 : shelter.dugIn() ? DUG_IN_MIN_HEALTH : LONG_MIN_HEALTH;
	}

	private void tick() {
		if (mc.player != player || mc.level != terrain.level) {
			stop("Stopped because you changed worlds or respawned.");
			return;
		}
		if (player.isDeadOrDying()) {
			died();
			return;
		}
		// Whoever leaves in mid-air comes back in mid-air.
		// Nor would it help to stop with the head in a block. That goes on hurting.
		if (player.getHealth() <= least() && !tricks.dropping() && !buried.hopeful() && !wings.busy()) {
			if (task instanceof SafeExit exit) {
				leave(exit.reason);
			} else if (task.longRunning() || buried.busy()) {
				leave("Your health was down to " + Math.round(player.getHealth()) + " at " + player.blockPosition().toShortString() + ".");
			} else {
				stop("Stopped because your health is low.");
			}
			return;
		}
		bag.tick();
		if (ticks % 20 == 0) {
			carried = Fetch.everything(player.getInventory());
		}
		if (player.isSleeping()) {
			controls.releaseAll();
			task.asleep();
			return;
		}
		task.awake();
		if (wings.busy() && !buried.busy()) {
			// Nothing else gets a turn up there, and neither the chat nor a menu may leave the player hanging.
			controls.begin();
			wings.tick();
			if (wings.busy()) {
				controls.apply(mc);
				if (ticks++ % 20 == 0) {
					player.sendOverlayMessage(Component.literal(doing()));
				}
				return;
			}
		}
		wings.tend();
		boxes.tick();
		if (boxes.isOpen()) {
			controls.releaseAll();
			if (player.hurtTime > 0) {
				// Deals with whatever is attacking first, and opens the chest again afterwards.
				boxes.close();
			} else {
				task.tick();
			}
			if (task.result() != null) {
				ended(task.result());
			}
			return;
		}
		// Not on a bridge over the void, where a step to the side is worse.
		if (!task.selfReliant() && buried.busy() && mc.gui.overlay() == null) {
			// Also behind the chat or another screen. It can't wait for the player to close that.
			controls.begin();
			if (!buried.tick()) {
				walker.planAnew();
			}
			controls.apply(mc);
			ticks++;
			return;
		}
		if (task.aloft()) {
			// Nobody else holds it up there while the player has the chat or their bag open.
			controls.begin();
			task.tick();
			controls.apply(mc);
			if (ticks++ % 20 == 0) {
				player.sendOverlayMessage(Component.literal(doing()));
			}
			return;
		}
		if (mc.gui.screen() != null || mc.gui.overlay() != null) {
			controls.releaseAll();
			closeForgotten();
			return;
		}
		leftOpen = 0;
		if (task instanceof SafeExit exit && exit.due() && !tricks.dropping()) {
			leave(exit.reason);
			return;
		}
		controls.begin();
		// The End mode looks after itself.
		boolean alone = task.selfReliant();
		if (!alone && pressed()) {
			controls.apply(mc);
			ticks++;
			return;
		}
		fighting = !alone && !shelter.dugIn() && !shelter.up() && !shelter.swarmed(task) && guard.tick(shelter.needed(task));
		if (alone || !fighting && !shelter.tick(task) && !eat() && !rest()) {
			task.tick();
		}
		controls.apply(mc);
		if (ticks++ % 20 == 0) {
			player.sendOverlayMessage(Component.literal(doing()));
		}
		if (task instanceof Fetch fetch && fetch.end() != null) {
			if (fetch.end() == Fetch.End.LEAVE) {
				leave(fetch.result());
			} else {
				backToWork(fetch.area);
			}
		} else if (task.result() != null) {
			ended(task.result());
		}
	}

	private void backToWork(Area area) {
		letGo();
		carryOn(mc, pilot -> new AreaTask(pilot, area.again()));
		AreaTask work = (AreaTask) active.task;
		// It respawned there a moment ago, so there is no need to go back up to it.
		work.bedClaimed();
		String problem = work.problem();
		if (problem != null) {
			active.ended(problem);
		}
	}

	private void died() {
		BlockPos at = player.blockPosition();
		letGo();
		if (task instanceof AreaTask work) {
			Comeback.begin(mc, work.area, at, carried);
		} else if (task instanceof Fetch fetch) {
			Comeback.begin(mc, fetch.area, fetch.things(at), Math.max(carried, fetch.lost()));
		} else if (task instanceof SafeExit exit) {
			leaveWorld(mc, "I died at " + at.toShortString() + ". Your things are there. " + exit.reason);
		} else if (task.selfReliant()) {
			// Things on the ground only last while somebody is there.
			leaveWorld(mc, "I died at " + at.toShortString() + ". What did not fall into the void lies there.");
		} else if (task.longRunning()) {
			leaveWorld(mc, "I died at " + at.toShortString() + ". Your things lie there, and they only last while nobody is near them.");
		} else {
			restorePause(mc);
			lastResult = "I died at " + at.toShortString() + ".";
			say(mc, lastResult);
		}
	}

	/** Without food, waiting would only make it worse. */
	boolean canHeal() {
		return player.getFoodData().getFoodLevel() >= HEALS_FROM || bag.hasMeal();
	}

	/** On long jobs, stands still to heal when badly hurt. */
	private boolean rest() {
		boolean covered = guard.tookCover();
		if (!task.longRunning() || task instanceof Fetch || !canHeal() || (resting == 0 && !covered && player.getHealth() > REST_BELOW)) {
			resting = 0;
			return false;
		}
		if (player.getHealth() >= RESTED || ++resting > REST_LIMIT) {
			resting = 0;
			return false;
		}
		return true;
	}

	/**
	 * In the middle of a fight. On a full stomach the player heals about as fast as a crowd hurts, and that uses it up within
	 * seconds, so waiting to get hungry is too late then.
	 */
	private boolean meal() {
		return bag.count(Bag::food) > 0 && eat(FULL);
	}

	/** Surrounded, badly hurt and nowhere to dig in: a meal is worth more than the hits it would land meanwhile. */
	private boolean pressed() {
		return Shelter.holdsOut && task.longRunning() && shelter.status() == null && !shelter.needed(task) && guard.many()
				&& (player.isUsingItem() || player.getHealth() <= REST_BELOW) && meal();
	}

	private boolean eat() {
		return eat(0);
	}

	private boolean eat(int atLeast) {
		boolean healing = task.longRunning() && player.getHealth() < player.getMaxHealth();
		boolean good = bag.count(Bag::food) > 0;
		int below = !good && player.getHealth() > REST_BELOW ? EAT_ANYTHING + 1 : healing ? HEALS_FROM : EAT_BELOW;
		boolean hungry = player.getFoodData().getFoodLevel() < Math.max(below, atLeast) && bag.hasMeal();
		if (!hungry && !player.isUsingItem()) {
			eating = 0;
			return false;
		}
		if (++eating > EAT_LIMIT) {
			eating = 0;
			return false;
		}
		if (!player.onGround() && !player.isUsingItem()) {
			return false;
		}
		// Looks up so the food is eaten instead of being used on a block.
		if (bag.equip(good ? Bag::food : Bag::lastResort) && Controls.turn(player, player.getYRot(), -60f)) {
			controls.use = true;
		}
		return true;
	}
}
