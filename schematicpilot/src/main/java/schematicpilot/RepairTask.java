package schematicpilot;

import java.util.List;
import java.util.stream.Collectors;

import net.minecraft.world.Difficulty;

/**
 * Repairs what has Mending until it is nearly full: everything when the player asks for it, or only what a build can't go on without.
 * The hunt itself, and what is worn and held for it, is the business of Mender. This gives the order, waits in between and has the last
 * word. While it waits it is a job like any other, so Guard defends the player.
 */
final class RepairTask extends Task {
	/** What a common monster is good for: five points of experience, two uses each. */
	private static final int EACH = 10;
	private static final int DAY = 24000;
	/** From here on it is dark enough for them, by the clock. */
	private static final int DARK = 13200;
	private static final int A_MINUTE = 1200;
	/** So long nobody comes at night before it says so, and before it gives up. */
	private static final int QUIET = 1200;
	private static final int TOO_QUIET = 6000;
	private static final int REPORT = 6000;
	private static final float FIT = 14;
	/** Fewer meals than this are soon gone. */
	private static final int MEALS = 6;

	private final Mender.Order order;
	/** For a build, which goes on afterwards. */
	private final boolean part;
	private final String why;
	private final Mender mender;
	/** A build that has run out of things to do. It goes on as soon as it can. */
	private Task waiting;
	private java.util.function.Function<Pilot, Task> next;
	private boolean begun;
	private int ticks;
	private int quiet;
	private int missing;
	private int began;
	private int reported;
	private boolean saidDay;
	private boolean saidQuiet;

	private RepairTask(Pilot pilot, Mender.Order order, boolean part, String why) {
		super(pilot);
		this.order = order;
		this.part = part;
		this.why = why;
		this.mender = pilot.mender();
	}

	/** Everything, because the player says so. */
	static RepairTask all(Pilot pilot) {
		return new RepairTask(pilot, Mender.Order.all(), false, "");
	}

	/** For the time in which a build waits for something, or null when there is nothing to repair or nobody to do it. */
	static RepairTask meanwhile(Pilot pilot, Task waiting) {
		RepairTask repair = new RepairTask(pilot, Mender.Order.all(), false, "");
		repair.waiting = waiting;
		return Mending.on() && repair.check() == null && repair.order.due(pilot.terrain.player).stream().anyMatch(s -> Mending.part(s) < WORTH_IT) ? repair : null;
	}

	private static final double WORTH_IT = 0.5;

	@Override
	java.util.function.Function<Pilot, Task> followedBy() {
		return next;
	}

	@Override
	java.util.function.Function<Pilot, Task> again() {
		return waiting == null ? null : waiting.again();
	}

	@Override
	String waitsFor() {
		return waiting == null ? null : waiting.waitsFor();
	}

	/** Part of a build. why: begins a sentence, such as "My elytra is too worn for the long way to the shroomlight". */
	static RepairTask first(Pilot pilot, Mender.Order order, String why) {
		return new RepairTask(pilot, order, true, why);
	}

	/** After a death: only gets everything back in its place. */
	private static RepairTask over(Pilot pilot) {
		return new RepairTask(pilot, null, false, "");
	}

	@Override
	String check() {
		if (order == null) {
			return null;
		}
		if (order.due(terrain.player).isEmpty()) {
			return "There is nothing to repair: whatever has Mending on you is nearly full, or you carry nothing with Mending.";
		}
		if (terrain.level.getDifficulty() == Difficulty.PEACEFUL) {
			return "There are no hostile monsters on this difficulty, so there is no experience to repair anything with.";
		}
		if (!terrain.level.dimensionType().hasSkyLight()) {
			return "The monsters I hunt live in the Overworld, so I can't repair anything here.";
		}
		if (!bag.armed()) {
			return "I need a sword or an axe with some uses left to hunt monsters. Then I can repair your things.";
		}
		if (!Mender.fed(terrain.player, bag)) {
			return "I have nothing to eat, so my wounds would not heal. Give me some food first, then I repair your things.";
		}
		if (terrain.player.getHealth() < FIT && bag.meals(Bag::food) == 0) {
			return "I am hurt and have no food to get well with. Give me some first, then I repair your things.";
		}
		return null;
	}

	@Override
	boolean longRunning() {
		return true;
	}

	/** Behind one that only fills the time until a build can go on, there is that build. It finds out by itself what it still lacks. */
	@Override
	String resumes() {
		return order == null ? null : waiting != null ? "build" : "repair";
	}

	@Override
	String status() {
		String status = mender.status();
		return status == null ? Mender.STATUS + "getting ready" : status;
	}

	@Override
	Recovery.Trip trip() {
		return new Recovery.Trip(RepairTask::over, p -> false);
	}

	@Override
	void stopped() {
		mender.order(null);
	}

	/** Said when the player ends it, who may be about to go away. */
	@Override
	String leftBehind() {
		return result() == null && begun && !mender.day() ? "It is night, and from now on I no longer defend you." : null;
	}

	@Override
	void tick() {
		if (order == null) {
			finish("You died while I was hunting monsters, so I have stopped repairing. What was left of your things is with you again.");
			return;
		}
		if (!begun) {
			begin();
			return;
		}
		ticks++;
		if (waiting != null && ticks % Pilot.LOOK_AGAIN == 0) {
			next = waiting.again();
			if (next != null) {
				mender.order(null);
				finish("There is something new to build with, so I go on.");
				return;
			}
		}
		int now = order.missing(terrain.player);
		if (now < missing) {
			quiet = 0;
			saidQuiet = false;
		}
		missing = now;
		if (mender.met()) {
			over("Done: " + (order.alone ? "that will do. " : "everything with Mending is repaired. ") + list(true));
		} else if (mender.late()) {
			over("That is as long as I hunt in one go. " + left());
		} else if (mender.pestered()) {
			over(mender.pest() + " keeps attacking me. I do not hit those, and it wears my armour down as fast as I can mend it. Lead it away or shut it in, then I can go on. " + left());
		} else if (terrain.level.getDifficulty() == Difficulty.PEACEFUL) {
			over("There are no hostile monsters any more on this difficulty. " + left());
		} else if (!Mender.fed(terrain.player, bag)) {
			over("I have nothing left to eat, so my wounds no longer heal. I stop before it gets dangerous. " + left());
		} else if (!bag.armed()) {
			over("I have nothing left to fight with. " + left());
		} else {
			waits();
		}
	}

	private void begin() {
		begun = true;
		mender.order(order);
		missing = order.missing(terrain.player);
		began = missing;
		int monsters = Math.max(1, (missing + EACH - 1) / EACH);
		pilot.say((part ? why + ". So I repair it first" : "I repair") + " with experience from hostile monsters around here: " + list(false) + ". " + missing + " uses are missing, that is about " + monsters
				+ (monsters == 1 ? " monster" : " monsters") + ". I leave named, penned and peaceful ones alone. The stop key ends it.");
		if (bag.meals(Bag::food) < MEALS) {
			pilot.say("I have very little food with me. When it is gone, I stop.");
		}
	}

	/** Nobody to hunt right now. */
	private void waits() {
		quiet++;
		if (missing > 0 && ticks - reported >= REPORT && missing < began) {
			reported = ticks;
			pilot.say("Repaired so far: " + (int) (100 * mender.done()) + " percent of what was missing. Now: " + list(false) + ".");
		}
		if (mender.day()) {
			quiet = 0;
			if (!saidDay) {
				saidDay = true;
				int minutes = Math.max(1, (int) (Math.floorMod(DARK - terrain.level.getOverworldClockTime(), (long) DAY) / A_MINUTE));
				pilot.say("It is day, and most monsters come out at night. I wait here for them, about " + minutes + (minutes == 1 ? " minute" : " minutes") + " more, and defend myself meanwhile. If one turns up before that, I take it.");
			}
			return;
		}
		saidDay = false;
		if (quiet == QUIET && !saidQuiet) {
			saidQuiet = true;
			pilot.say("No monster that I may hunt is within " + Mender.FAR + " blocks. I wait a few more minutes.");
		} else if (quiet >= TOO_QUIET) {
			over("For five minutes no monster that I may hunt has come within " + Mender.FAR + " blocks. Somewhere dark and open, away from lights, houses and farms, there are more. " + left());
		}
	}

	private String left() {
		return "Still not full: " + list(false) + ".";
	}

	/** The worst first. all: the ones that are done as well, for the last word. */
	private String list(boolean all) {
		List<String> names = (all ? Mender.things(terrain.player).stream().filter(s -> Mending.mends(s) && order.wanted.test(s)) : order.due(terrain.player).stream())
				.map(s -> Mending.called(s) + " " + Mending.percent(s) + " percent").toList();
		return names.stream().limit(6).collect(Collectors.joining(", ")) + (names.size() > 6 ? " and " + (names.size() - 6) + " more" : "") + (all ? "." : "");
	}

	private void over(String result) {
		mender.order(null);
		if (part) {
			// A build does not repeat what its parts have to say.
			pilot.say(result + (result.startsWith("Done") ? " I carry on with the build." : " I go on with the build as far as I can."));
		}
		finish(result);
	}
}
